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
 * Silent, screen-off phone hotspot control & statistics (NO Accessibility, NO screen wake).
 * - ON/OFF control:
 *   1. Shizuku UserService (HubTetherUserService at UID 2000 calling Android's real TetheringManager.startTethering /
 *      stopTethering + WifiManager.startTetheredHotspot fallback — proven on Android 11-16 even when locked/screen off).
 *   2. Direct ShizukuBinderWrapper / WRITE_SETTINGS fallback (SilentTether).
 * - State & stats: Shizuku UserService (dumpsys tethering + /proc/net/dev + ip neigh) when active, else
 *   WIFI_AP_STATE_CHANGED broadcast + NetworkInterface + TrafficStats (per-iface -> 4G/5G delta fallback).
 */

/** Tracks session-only shared KB starting strictly at 0 when a hotspot session begins (never reports lifetime interface totals). */
internal class SessionByteTracker {
    private var baseIfaceName: String? = null
    private var baseIfaceBytes = -1L
    private var baseMobileBytes = -1L

    fun reset() {
        baseIfaceName = null
        baseIfaceBytes = -1L
        baseMobileBytes = -1L
    }

    fun update(on: Boolean, iface: String?, ifaceBytes: Long, mobileBytes: Long): Pair<Long, String> {
        if (!on) {
            reset()
            return 0L to ""
        }
        if (iface != null && ifaceBytes > 0L) {
            if (baseIfaceBytes < 0L || baseIfaceName != iface || ifaceBytes < baseIfaceBytes) {
                baseIfaceName = iface
                baseIfaceBytes = ifaceBytes
            }
            return ((ifaceBytes - baseIfaceBytes) / 1024L) to iface
        }
        if (mobileBytes > 0L) {
            if (baseMobileBytes < 0L || mobileBytes < baseMobileBytes) {
                baseMobileBytes = mobileBytes
            }
            return ((mobileBytes - baseMobileBytes) / 1024L) to "4G/5G"
        }
        return 0L to ""
    }
}

object Hotspot {
    data class Snapshot(
        val on: Boolean = false,
        val iface: String? = null,
        val backend: Int = 0, // 0 = none, 1 = Shizuku UserService, 2 = WRITE_SETTINGS
        val shizuku: Boolean = false,
        val writeSettings: Boolean = false,
        val durSec: Long = 0,
        val sharedKb: Long = 0,
        val counterSrc: String = "",
        val clients: List<Client> = emptyList(),
        val lastInfo: String = "",
    )

    class Client(val mac: String, val ip: String, val secs: Long, val host: String? = null)

    val snapshot = mutableStateOf(Snapshot())

    @Volatile private var apBroadcastOn: Boolean? = null
    @Volatile private var lastToggleOn: Boolean? = null
    @Volatile private var lastToggleAt = 0L
    private var receiverRegistered = false
    private var startedAt = 0L
    private val bytes = SessionByteTracker()
    private var alert = 0
    private val seen = mutableMapOf<String, Long>()
    private fun prefs(c: Context) = c.getSharedPreferences("hub", 0)

    fun registerReceiver(ctx: Context) {
        if (receiverRegistered) return
        val appCtx = ctx.applicationContext
        val rx = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val st = intent.getIntExtra("wifi_state", -1)
                if (st == 13) {
                    apBroadcastOn = true
                    if (startedAt == 0L) {
                        startedAt = System.currentTimeMillis()
                        bytes.reset()
                    }
                } else if (st == 11) {
                    apBroadcastOn = false
                    startedAt = 0L
                    bytes.reset()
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

    fun backend(ctx: Context): Int = when {
        shizukuReady() -> 1
        SilentTether.canWriteSettings(ctx) -> 2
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

    private fun activeIfaceLocal(allowWlan0Gateway: Boolean): String? {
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
        return null
    }

    private fun isOnLocal(ctx: Context): Pair<Boolean, String?> {
        val sticky = stickyApState(ctx)
        val iface = activeIfaceLocal(sticky == true)
        if (iface != null) return true to iface
        if (sticky == true) return true to null
        val wmOn = runCatching {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val m = wm.javaClass.getDeclaredMethod("isWifiApEnabled").apply { isAccessible = true }
            m.invoke(wm) as Boolean
        }.getOrDefault(false)
        if (wmOn) return true to null
        return false to null
    }

    private fun localIfaceBytes(iface: String?): Long {
        val candidates = if (iface != null) listOf(iface) else listOf("ap0", "swlan0", "softap0", "wlan2", "wlan1", "ap_br_wlan2", "ap_br_wlan1")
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

    private fun notifyNeedPermission(ctx: Context, detail: String) {
        runCatching {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val chId = "cmf_hub_hotspot"
            nm.createNotificationChannel(NotificationChannel(chId, "CMF Hub Hotspot", NotificationManager.IMPORTANCE_HIGH))
            val tetherIntent = Intent("android.settings.TETHER_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val pi = PendingIntent.getActivity(
                ctx, 42, tetherIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val n = NotificationCompat.Builder(ctx, chId)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle("Point d'accès (CMF Hub)")
                .setContentText(detail)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            nm.notify(4201, n)
        }
    }

    /** Silent, screen-off toggle using Shizuku UserService (real TetheringManager) -> Shizuku Binder -> WRITE_SETTINGS. */
    suspend fun toggle(ctx: Context, mode: Int) = withContext(Dispatchers.IO) {
        val cur = refreshLocal(ctx)
        val want = when (mode) {
            0 -> false
            1 -> true
            else -> !cur.on
        }
        if (want == cur.on) {
            snapshot.value = snapshot.value.copy(lastInfo = if (cur.on) "Déjà actif" else "Déjà coupé")
            return@withContext
        }

        val errors = mutableListOf<String>()

        // 1. Shizuku UserService (runs real Android TetheringManager inside UID 2000 shell process!)
        if (shizukuReady()) {
            val (ok, detail) = if (want) TetherUserClient.startHotspot() else TetherUserClient.stopHotspot()
            DevLog.log(ctx, "UserService(want=$want) -> ok=$ok $detail")
            if (ok) {
                lastToggleOn = want
                lastToggleAt = System.currentTimeMillis()
                startedAt = if (want) System.currentTimeMillis() else 0L
                bytes.reset()
                snapshot.value = snapshot.value.copy(on = want, lastInfo = if (want) "Activé (Shizuku)" else "Coupé (Shizuku)")
                delay(250)
                refreshLocal(ctx)
                return@withContext
            }
            errors += "UserSvc: $detail"

            // 2. Fallback: ShizukuBinderWrapper raw transact
            val bRes = SilentTether.setHotspot(ctx, want, useShizuku = true)
            DevLog.log(ctx, "SilentTether(shizuku, want=$want) -> ok=${bRes.ok} ${bRes.detail}")
            if (bRes.ok) {
                delay(1000)
                startedAt = if (want) System.currentTimeMillis() else 0L
                bytes.reset()
                snapshot.value = snapshot.value.copy(lastInfo = if (want) "Activé (Binder)" else "Coupé (Binder)")
                refreshLocal(ctx)
                return@withContext
            }
            errors += "Binder: ${bRes.detail}"
        }

        // 3. Direct WRITE_SETTINGS Binder (when Shizuku isn't active)
        if (SilentTether.canWriteSettings(ctx)) {
            val wRes = SilentTether.setHotspot(ctx, want, useShizuku = false)
            DevLog.log(ctx, "SilentTether(writeSettings, want=$want) -> ok=${wRes.ok} ${wRes.detail}")
            if (wRes.ok) {
                delay(1000)
                startedAt = if (want) System.currentTimeMillis() else 0L
                bytes.reset()
                snapshot.value = snapshot.value.copy(lastInfo = if (want) "Activé (Param. système)" else "Coupé (Param. système)")
                refreshLocal(ctx)
                return@withContext
            }
            errors += "Param. système: ${wRes.detail}"
        }

        val msg = if (errors.isEmpty()) {
            "Démarrez Shizuku et autorisez-le dans CMF Hub"
        } else {
            errors.joinToString(" | ")
        }
        DevLog.log(ctx, "hotspot toggle failed: $msg")
        snapshot.value = snapshot.value.copy(lastInfo = msg)
        notifyNeedPermission(ctx, msg)
    }

    private fun localClients(iface: String?): List<Triple<String, String, String?>> {
        if (iface == null || !NetParsers.isDedicatedApIface(iface)) return emptyList()
        val raw = runCatching { java.io.File("/proc/net/arp").readText() }.getOrNull() ?: return emptyList()
        val out = mutableListOf<Triple<String, String, String?>>()
        for (line in raw.lineSequence()) {
            val l = line.trim()
            if (l.startsWith("192.") || l.startsWith("10.") || l.startsWith("172.")) {
                val f = l.split(Regex("\\s+"))
                if (f.size >= 6 && f[2] == "0x2" && f[5] == iface) {
                    out += Triple(f[3].lowercase(), f[0], null)
                }
            }
        }
        return out
    }

    suspend fun refreshLocal(ctx: Context): Snapshot = withContext(Dispatchers.IO) {
        registerReceiver(ctx)
        val p = prefs(ctx)
        val shiz = shizukuReady()
        val net = if (shiz) TetherUserClient.readStats() else null

        val (localOn, localIface) = isOnLocal(ctx)
        val recent = (System.currentTimeMillis() - lastToggleAt) < 8_000L
        val rawOn = (net?.on == true) || localOn
        val on = if (recent && lastToggleOn != null) (if (rawOn == lastToggleOn) { lastToggleOn = null; rawOn } else lastToggleOn!!) else rawOn
        val iface = net?.iface ?: localIface

        val curIfBytes = if (on) {
            val nb = net?.bytes ?: 0L
            if (nb > 0L) nb else localIfaceBytes(iface)
        } else 0L

        if (on && startedAt == 0L) {
            startedAt = System.currentTimeMillis()
        }
        if (!on) {
            startedAt = 0L
        }

        val dur = if (on) (System.currentTimeMillis() - startedAt) / 1000 else 0L
        val (kb, src) = bytes.update(on, iface, curIfBytes, mobileBytes())

        val now = System.currentTimeMillis()
        val rawClients = if (on) (net?.clients ?: localClients(iface)) else emptyList()
        val macs = rawClients.map { it.first }.toSet()
        seen.keys.retainAll(macs)
        val cl = rawClients.map { (mac, ip, host) ->
            val t = seen.getOrPut(mac) { now }
            Client(mac, ip, (now - t) / 1000, host)
        }

        val limKb = p.getLong("limit_mb", 0) * 1024
        val limSec = p.getLong("limit_min", 0) * 60
        val over = on && ((limKb > 0 && kb >= limKb) || (limSec > 0 && dur >= limSec))
        alert = if (over) 1 else 0

        val snap = Snapshot(
            on = on,
            iface = iface,
            backend = backend(ctx),
            shizuku = shiz,
            writeSettings = SilentTether.canWriteSettings(ctx),
            durSec = dur,
            sharedKb = kb,
            counterSrc = src,
            clients = cl,
            lastInfo = snapshot.value.lastInfo,
        )
        snapshot.value = snap
        snap
    }

    suspend fun report(ctx: Context, s: KSession) {
        val snap = refreshLocal(ctx)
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
            val name = (nicks.getString(c.mac, null) ?: c.host ?: "Appareil ${c.mac.takeLast(5)}").filter { it.code in 32..126 }.take(40)
            kLock.withLock {
                s.send(Hub.frame(Hub.HS_CLIENT, byteArrayOf(i.toByte(), snap.clients.size.toByte()), Hub.u32(c.secs), name.toByteArray()))
            }
        }
    }

    /** Reads hotspot SSID/password via Shizuku SoftApConfiguration first, falling back to manual prefs. */
    suspend fun resolveWifiCreds(ctx: Context): TetherUserClient.SoftApCreds? = withContext(Dispatchers.IO) {
        val p = prefs(ctx)
        val auto = if (shizukuReady()) TetherUserClient.readSoftApConfig() else null
        if (auto != null && auto.ssid.isNotBlank()) {
            // Cache detected SSID so HubScreen shows it even if Shizuku disconnects
            p.edit().putString("hs_auto_ssid", auto.ssid).apply()
            return@withContext auto
        }
        val ssid = p.getString("hs_ssid", "")?.trim().orEmpty()
        val pass = p.getString("hs_pass", "").orEmpty()
        if (ssid.isBlank()) null else TetherUserClient.SoftApCreds(ssid, pass, if (pass.isEmpty()) "nopass" else "WPA")
    }

    /** Encodes the hotspot Wi-Fi QR and sends it in compact BLE chunks (HS_QR_CHUNK) to the watch. */
    suspend fun sendQr(ctx: Context, s: KSession) {
        val creds = resolveWifiCreds(ctx)
        if (creds == null) {
            kLock.withLock { s.send(Hub.frame(Hub.HS_QR_CHUNK, byteArrayOf(0, 0, 0))) }
            return
        }
        val payload = QrEncoder.wifiPayload(creds.ssid, creds.pass, creds.sec)
        val matrix = QrEncoder.encode(payload)
        if (matrix == null) {
            kLock.withLock { s.send(Hub.frame(Hub.HS_QR_CHUNK, byteArrayOf(0, 0, 0))) }
            return
        }
        val bits = matrix.packBits()
        val maxData = 110
        val total = (bits.size + maxData - 1) / maxData
        for (seq in 0 until total) {
            val start = seq * maxData
            val end = minOf(start + maxData, bits.size)
            val chunk = bits.copyOfRange(start, end)
            kLock.withLock {
                s.send(Hub.frame(Hub.HS_QR_CHUNK, byteArrayOf(matrix.size.toByte(), seq.toByte(), total.toByte()), chunk))
            }
        }
        val asciiSsid = java.text.Normalizer.normalize(creds.ssid, java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "").map { if (it.code in 32..126) it else '?' }.joinToString("").take(32)
        kLock.withLock {
            s.send(Hub.frame(Hub.HS_QR_CHUNK, byteArrayOf(matrix.size.toByte(), 0xFF.toByte(), total.toByte()), asciiSsid.toByteArray()))
        }
        HubLink.update(lastEvent = "QR ${matrix.size}x${matrix.size} (${asciiSsid})")
    }
}
