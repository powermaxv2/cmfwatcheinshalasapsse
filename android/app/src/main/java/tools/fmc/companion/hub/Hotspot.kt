package tools.fmc.companion.hub

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.TrafficStats
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import tools.fmc.companion.DevLog
import tools.fmc.companion.R
import tools.fmc.companion.kLock
import tools.fmc.companion.wire.KSession
import java.net.Inet4Address
import java.net.NetworkInterface

private const val TAG = "CmfHotspot"
private const val ACTION_WIFI_AP_STATE = "android.net.wifi.WIFI_AP_STATE_CHANGED"
private val IFACE_RE = Regex("^(ap|softap|swlan|sap|wlan[1-9]|ap_br_|tether|rndis).*")

/** Live BLE link diagnostics shown in HubScreen so the user always knows whether watch <-> phone is alive. */
object HubLink {
    data class State(
        val serviceRunning: Boolean = false,
        val bleConnected: Boolean = false,
        val status: String = "Arrêté",
        val rxCount: Int = 0,
        val lastEvent: String = "",
    )

    val state = mutableStateOf(State())

    fun update(
        serviceRunning: Boolean? = null,
        bleConnected: Boolean? = null,
        status: String? = null,
        lastEvent: String? = null,
        bumpRx: Boolean = false,
    ) {
        val cur = state.value
        state.value = cur.copy(
            serviceRunning = serviceRunning ?: cur.serviceRunning,
            bleConnected = bleConnected ?: cur.bleConnected,
            status = status ?: cur.status,
            rxCount = if (bumpRx) cur.rxCount + 1 else cur.rxCount,
            lastEvent = lastEvent ?: cur.lastEvent,
        )
    }
}

/**
 * Phone hotspot control & statistics.
 * - State detection: sticky/live WIFI_AP_STATE_CHANGED broadcast + NetworkInterface scan (incl. wlan0 AP gateway)
 *   + WifiManager reflection + Shizuku dumpsys. Works WITHOUT root or Shizuku.
 * - Shared data: /proc/net/dev (Shizuku) -> TrafficStats per-iface -> TrafficStats mobile data delta fallback.
 * - ON/OFF toggle: Accessibility Service (rootless, works even when Wi-Fi disconnects!) -> Shizuku -> notification fallback.
 */
object Hotspot {
    data class Snapshot(
        val on: Boolean = false,
        val iface: String? = null,
        val backend: Int = 0, // 0 = none, 1 = Shizuku, 2 = Accessibility
        val shizuku: Boolean = false,
        val a11y: Boolean = false,
        val durSec: Long = 0,
        val sharedKb: Long = 0,
        val counterSrc: String = "",
        val clients: List<Client> = emptyList(),
        val lastInfo: String = "",
    )

    class Client(val mac: String, val ip: String, val secs: Long)

    val snapshot = mutableStateOf(Snapshot())

    @Volatile private var apBroadcastOn: Boolean? = null
    private var receiverRegistered = false
    private var startedAt = 0L
    private var baseIfaceBytes = 0L
    private var baseMobileBytes = 0L
    private var alert = 0
    private val seen = mutableMapOf<String, Long>()
    private fun prefs(c: Context) = c.getSharedPreferences("hub", 0)

    /** Keeps hotspot start timestamp accurate even if toggled manually before opening the watch app. */
    fun registerReceiver(ctx: Context) {
        if (receiverRegistered) return
        val appCtx = ctx.applicationContext
        val rx = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val st = intent.getIntExtra("wifi_state", -1)
                // 13 = WIFI_AP_STATE_ENABLED, 11 = WIFI_AP_STATE_DISABLED
                if (st == 13) {
                    apBroadcastOn = true
                    if (startedAt == 0L) {
                        startedAt = System.currentTimeMillis()
                        baseIfaceBytes = ifaceBytes(activeIface(true))
                        baseMobileBytes = mobileBytes()
                    }
                } else if (st == 11) {
                    apBroadcastOn = false
                    startedAt = 0L
                    baseIfaceBytes = 0L
                    baseMobileBytes = 0L
                }
            }
        }
        runCatching {
            val f = IntentFilter(ACTION_WIFI_AP_STATE)
            if (Build.VERSION.SDK_INT >= 33) {
                appCtx.registerReceiver(rx, f, Context.RECEIVER_EXPORTED)
            } else {
                appCtx.registerReceiver(rx, f)
            }
            receiverRegistered = true
        }
    }

    fun shizukuInstalled(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun shizukuReady(): Boolean = runCatching {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun requestShizuku() {
        runCatching {
            if (Shizuku.pingBinder() && Shizuku.checkSelfPermission() != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(1001)
            }
        }
    }

    fun sh(cmd: String): String? {
        if (!shizukuReady()) return null
        return runCatching {
            val m = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java,
            ).apply { isAccessible = true }
            val p = m.invoke(null, arrayOf("sh", "-c", cmd), null, null) as Process
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            out
        }.onFailure { Log.w(TAG, "sh($cmd): $it") }.getOrNull()
    }

    /** 2 = Accessibility (preferred rootless ON/OFF), 1 = Shizuku, 0 = none. */
    fun backend(): Int = when {
        HubA11yService.isReady() -> 2
        shizukuReady() -> 1
        else -> 0
    }

    private fun stickyApState(ctx: Context): Boolean? {
        apBroadcastOn?.let { return it }
        val sticky = runCatching {
            val f = IntentFilter(ACTION_WIFI_AP_STATE)
            if (Build.VERSION.SDK_INT >= 33) ctx.applicationContext.registerReceiver(null, f, Context.RECEIVER_EXPORTED)
            else ctx.applicationContext.registerReceiver(null, f)
        }.getOrNull() ?: return null
        return when (sticky.getIntExtra("wifi_state", -1)) {
            12, 13 -> true
            10, 11 -> false
            else -> null
        }
    }

    private fun activeIface(allowWlan0Gateway: Boolean): String? {
        // 1. Standard Java NetworkInterface (works WITHOUT Shizuku or special permissions)
        runCatching {
            val en = NetworkInterface.getNetworkInterfaces() ?: return@runCatching null
            var wlan0Fallback: String? = null
            while (en.hasMoreElements()) {
                val ni = en.nextElement()
                val name = ni.name ?: continue
                if (!ni.isUp || ni.isLoopback) continue
                val addrs = ni.inetAddresses.toList().filterIsInstance<Inet4Address>().filter { !it.isLoopbackAddress }
                if (addrs.isEmpty()) continue
                if (IFACE_RE.matches(name)) return name
                // Many Qualcomm/Nothing/Xiaomi phones run SoftAP on wlan0 with gateway IP 192.168.*.1
                if (name == "wlan0" && addrs.any { ip ->
                        val h = ip.hostAddress.orEmpty()
                        h.startsWith("192.168.43.") || h.startsWith("192.168.137.") || (allowWlan0Gateway && h.endsWith(".1"))
                    }
                ) {
                    wlan0Fallback = name
                }
            }
            if (wlan0Fallback != null) return wlan0Fallback
        }
        // 2. Shizuku ip link
        sh("ip -o link show")?.lineSequence()?.forEach { l ->
            val parts = l.split(':')
            if (parts.size >= 3) {
                val name = parts[1].trim().substringBefore('@')
                if (IFACE_RE.matches(name) && ("state UP" in l || "LOWER_UP" in l)) return name
            }
        }
        return null
    }

    /** Reliably detects whether the Wi-Fi hotspot is ON (works without Shizuku or root). */
    private fun isOn(ctx: Context): Pair<Boolean, String?> {
        val sticky = stickyApState(ctx)
        val iface = activeIface(sticky == true)
        if (iface != null) return true to iface
        if (sticky == true) return true to null
        // WifiManager reflection (works on older/unrestricted OEMs)
        val wmOn = runCatching {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val m = wm.javaClass.getDeclaredMethod("isWifiApEnabled").apply { isAccessible = true }
            m.invoke(wm) as Boolean
        }.getOrDefault(false)
        if (wmOn) return true to null
        // Shizuku dumpsys tethering / wifi
        val dump = sh("dumpsys wifi | grep -i -m5 'SoftAp\\|mWifiApState'")
        if (dump != null && ("WIFI_AP_STATE_ENABLED" in dump || "Started" in dump)) return true to null
        return false to null
    }

    private fun ifaceBytes(iface: String?): Long {
        val candidates = if (iface != null) listOf(iface) else listOf("ap0", "swlan0", "softap0", "wlan2", "wlan1", "ap_br_wlan2", "ap_br_wlan1")
        sh("cat /proc/net/dev")?.lineSequence()?.forEach { l ->
            if (':' !in l) return@forEach
            val name = l.substringBefore(':').trim()
            if (name in candidates || (iface == null && IFACE_RE.matches(name))) {
                val f = l.substringAfter(':').trim().split(Regex("\\s+"))
                val rx = f.getOrNull(0)?.toLongOrNull() ?: 0L
                val tx = f.getOrNull(8)?.toLongOrNull() ?: 0L
                if (rx + tx > 0) return rx + tx
            }
        }
        for (name in candidates) {
            val rx = runCatching { TrafficStats.getRxBytes(name) }.getOrDefault(-1L)
            val tx = runCatching { TrafficStats.getTxBytes(name) }.getOrDefault(-1L)
            if (rx > 0 || tx > 0) return maxOf(0L, rx) + maxOf(0L, tx)
        }
        return 0L
    }

    private fun mobileBytes(): Long {
        val rx = runCatching { TrafficStats.getMobileRxBytes() }.getOrDefault(0L)
        val tx = runCatching { TrafficStats.getMobileTxBytes() }.getOrDefault(0L)
        return maxOf(0L, rx) + maxOf(0L, tx)
    }

    private fun openSettingsFallback(ctx: Context) {
        val tetherIntent = Intent("android.settings.TETHER_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val launched = runCatching { ctx.startActivity(tetherIntent); true }.getOrDefault(false)
        if (!launched) {
            runCatching { ctx.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
        runCatching {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val chId = "cmf_hub_hotspot"
            nm.createNotificationChannel(NotificationChannel(chId, "CMF Hub Hotspot", NotificationManager.IMPORTANCE_HIGH))
            val pi = PendingIntent.getActivity(
                ctx, 42, tetherIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val n = NotificationCompat.Builder(ctx, chId)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle("Point d'accès demandé depuis la montre")
                .setContentText("Activez l'Accessibilité dans CMF Hub ou touchez ici pour les réglages.")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            nm.notify(4201, n)
        }
    }

    suspend fun toggle(ctx: Context, mode: Int) = withContext(Dispatchers.IO) {
        val (on, _) = isOn(ctx)
        val want = when (mode) {
            0 -> false
            1 -> true
            else -> !on
        }
        if (want == on) {
            snapshot.value = snapshot.value.copy(lastInfo = if (on) "Déjà actif" else "Déjà coupé")
            return@withContext
        }

        // 1. Accessibility Service (works rootless, survives Wi-Fi disconnect!)
        if (HubA11yService.isReady()) {
            DevLog.log(ctx, "hotspot toggle($want) via Accessibilité")
            val clicked = HubA11yService.toggleHotspot(want)
            delay(1200)
            if (isOn(ctx).first == want) {
                startedAt = if (want) System.currentTimeMillis() else 0L
                baseIfaceBytes = if (want) ifaceBytes(activeIface(true)) else 0L
                baseMobileBytes = if (want) mobileBytes() else 0L
                snapshot.value = snapshot.value.copy(lastInfo = if (want) "Activé (Accessibilité)" else "Coupé (Accessibilité)")
                return@withContext
            }
            if (clicked) {
                snapshot.value = snapshot.value.copy(lastInfo = "Clic envoyé, en attente du système…")
                return@withContext
            }
        }

        // 2. Shizuku shell commands (fallback)
        if (shizukuReady()) {
            val cmds = if (want) {
                listOf("cmd wifi start-softap CMFHub open", "cmd tethering start-tethering wifi", "cmd connectivity start-tethering wifi")
            } else {
                listOf("cmd wifi stop-softap", "cmd tethering stop-tethering wifi", "cmd connectivity stop-tethering wifi")
            }
            for (c in cmds) {
                val out = sh(c)?.trim().orEmpty()
                DevLog.log(ctx, "hs shizuku '$c' -> $out")
                delay(1000)
                if (isOn(ctx).first == want) {
                    startedAt = if (want) System.currentTimeMillis() else 0L
                    snapshot.value = snapshot.value.copy(lastInfo = if (want) "Activé (Shizuku)" else "Coupé (Shizuku)")
                    return@withContext
                }
            }
        }

        // 3. Fallback: open settings + notification
        DevLog.log(ctx, "hotspot toggle($want): ni Accessibilité ni Shizuku disponible")
        openSettingsFallback(ctx)
        snapshot.value = snapshot.value.copy(lastInfo = "Activez l'Accessibilité CMF Hub pour ON/OFF auto")
    }

    fun clients(iface: String?): List<Client> {
        val now = System.currentTimeMillis()
        val raw = sh("ip neigh show") ?: runCatching { java.io.File("/proc/net/arp").readText() }.getOrNull() ?: return emptyList()
        val list = mutableListOf<Client>()
        for (line in raw.lineSequence()) {
            val l = line.trim()
            if ("lladdr" in l) {
                val f = l.split(Regex("\\s+"))
                val devIdx = f.indexOf("dev")
                val llIdx = f.indexOf("lladdr")
                if (devIdx < 0 || llIdx < 0 || devIdx + 1 >= f.size || llIdx + 1 >= f.size) continue
                val dev = f[devIdx + 1]
                val matchDev = if (iface != null) dev == iface else IFACE_RE.matches(dev)
                if (!matchDev || "FAILED" in l || "INCOMPLETE" in l) continue
                list += Client(f[llIdx + 1], f[0], 0)
            } else if (l.startsWith("192.") || l.startsWith("10.") || l.startsWith("172.")) {
                val f = l.split(Regex("\\s+"))
                if (f.size >= 6 && f[2] != "0x0" && (if (iface != null) f[5] == iface else IFACE_RE.matches(f[5]))) {
                    list += Client(f[3], f[0], 0)
                }
            }
        }
        val macs = list.map { it.mac }.toSet()
        seen.keys.retainAll(macs)
        return list.map { c ->
            val t = seen.getOrPut(c.mac) { now }
            Client(c.mac, c.ip, (now - t) / 1000)
        }
    }

    fun refreshLocal(ctx: Context): Snapshot {
        registerReceiver(ctx)
        val p = prefs(ctx)
        val (on, iface) = isOn(ctx)
        if (on && startedAt == 0L) {
            startedAt = System.currentTimeMillis()
            baseIfaceBytes = ifaceBytes(iface)
            baseMobileBytes = mobileBytes()
        }
        if (!on) {
            startedAt = 0L
            baseIfaceBytes = 0L
            baseMobileBytes = 0L
        }
        val dur = if (on) (System.currentTimeMillis() - startedAt) / 1000 else 0L
        var kb = 0L
        var src = ""
        if (on) {
            val curIf = ifaceBytes(iface)
            if (curIf > baseIfaceBytes && curIf > 0L) {
                kb = (curIf - baseIfaceBytes) / 1024L
                src = iface ?: "iface"
            } else {
                val curMob = mobileBytes()
                if (curMob >= baseMobileBytes) {
                    kb = (curMob - baseMobileBytes) / 1024L
                    src = "4G/5G"
                }
            }
        }
        val limKb = p.getLong("limit_mb", 0) * 1024
        val limSec = p.getLong("limit_min", 0) * 60
        val over = on && ((limKb > 0 && kb >= limKb) || (limSec > 0 && dur >= limSec))
        alert = if (over) 1 else 0
        val cl = if (on) clients(iface) else emptyList()
        val snap = Snapshot(
            on = on,
            iface = iface,
            backend = backend(),
            shizuku = shizukuReady(),
            a11y = HubA11yService.isReady(),
            durSec = dur,
            sharedKb = kb,
            counterSrc = src,
            clients = cl,
            lastInfo = snapshot.value.lastInfo,
        )
        snapshot.value = snap
        return snap
    }

    suspend fun report(ctx: Context, s: KSession) {
        val snap = withContext(Dispatchers.IO) { refreshLocal(ctx) }
        val p = prefs(ctx)
        val limKb = p.getLong("limit_mb", 0) * 1024
        val limSec = p.getLong("limit_min", 0) * 60
        if (alert != 0 && p.getBoolean("cutoff", false)) {
            toggle(ctx, 0)
        }
        val nicks = ctx.getSharedPreferences("hub_nicks", 0)
        val body = byteArrayOf(
            if (snap.on) 1 else 0,
            snap.backend.toByte(),
            snap.clients.size.coerceAtMost(255).toByte(),
        ) + Hub.u32(snap.durSec) + Hub.u32(snap.sharedKb) + Hub.u32(limKb) + Hub.u32(limSec) + byteArrayOf(alert.toByte())
        kLock.withLock { s.send(Hub.frame(Hub.HS_STATE, body)) }
        HubLink.update(lastEvent = "HS -> on=${snap.on} ${snap.sharedKb / 1024}Mo ${snap.clients.size}cl")
        snap.clients.take(8).forEachIndexed { i, c ->
            val name = (nicks.getString(c.mac, null) ?: "Appareil ${c.mac.takeLast(5)}").filter { it.code in 32..126 }.take(40)
            kLock.withLock {
                s.send(Hub.frame(Hub.HS_CLIENT, byteArrayOf(i.toByte(), snap.clients.size.toByte()), Hub.u32(c.secs), name.toByteArray()))
            }
        }
    }
}
