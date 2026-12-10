package tools.fmc.companion.hub

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.TrafficStats
import android.net.wifi.WifiManager
import android.provider.Settings
import android.util.Log
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.Dispatchers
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
private val IFACE_RE = Regex("^(ap|softap|swlan|sap|wlan[1-9]|ap_br_wlan|tether|rndis).*")

/**
 * Phone hotspot control & statistics.
 * - Reading ON/OFF and shared bytes works WITHOUT Shizuku (NetworkInterface + WifiManager + TrafficStats) and is
 *   enriched WITH Shizuku (/proc/net/dev, ip neigh, dumpsys tethering).
 * - Toggling ON/OFF from the watch requires Shizuku; without it, a clickable notification opens Hotspot settings
 *   (Android 12+ blocks silent background startActivity).
 */
object Hotspot {
    data class Snapshot(
        val on: Boolean = false,
        val iface: String? = null,
        val shizuku: Boolean = false,
        val durSec: Long = 0,
        val sharedKb: Long = 0,
        val clients: List<Client> = emptyList(),
        val lastInfo: String = "",
    )

    class Client(val mac: String, val ip: String, val secs: Long)

    val snapshot = mutableStateOf(Snapshot())

    private var startedAt = 0L
    private var baseBytes = 0L
    private var alert = 0
    private val seen = mutableMapOf<String, Long>() // mac -> first seen
    private fun prefs(c: Context) = c.getSharedPreferences("hub", 0)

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

    fun backend(): Int = if (shizukuReady()) 1 else 0

    /** Finds the active hotspot network interface (works both with and without Shizuku). */
    private fun activeIface(): String? {
        // 1. Standard Java NetworkInterface (no Shizuku required)
        runCatching {
            val en = NetworkInterface.getNetworkInterfaces() ?: return@runCatching null
            while (en.hasMoreElements()) {
                val ni = en.nextElement()
                val name = ni.name ?: continue
                if (!IFACE_RE.matches(name)) continue
                if (!ni.isUp) continue
                val hasV4 = ni.inetAddresses.toList().any { it is Inet4Address && !it.isLoopbackAddress }
                if (hasV4) return name
            }
        }
        // 2. Shizuku ip link (catches interfaces before/without IPv4 visibility)
        sh("ip -o link show")?.lineSequence()?.forEach { l ->
            val parts = l.split(':')
            if (parts.size >= 3) {
                val name = parts[1].trim().substringBefore('@')
                if (IFACE_RE.matches(name) && ("state UP" in l || "LOWER_UP" in l)) return name
            }
        }
        return null
    }

    /** True when the phone's Wi-Fi hotspot is active (works without Shizuku). */
    private fun isOn(ctx: Context): Pair<Boolean, String?> {
        val iface = activeIface()
        if (iface != null) return true to iface
        // Fallback: WifiManager hidden reflection (returns true on most Android OEMs without Shizuku)
        val wmOn = runCatching {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val m = wm.javaClass.getDeclaredMethod("isWifiApEnabled").apply { isAccessible = true }
            m.invoke(wm) as Boolean
        }.getOrDefault(false)
        if (wmOn) return true to null
        // Fallback 2: dumpsys tethering via Shizuku
        val dump = sh("dumpsys tethering")
        if (dump != null && ("Tethered" in dump || "active_tethering" in dump) && "wifi" in dump.lowercase()) {
            return true to null
        }
        return false to null
    }

    private fun bytesNow(iface: String?): Long {
        val candidates = if (iface != null) listOf(iface) else listOf("ap0", "swlan0", "softap0", "wlan2", "wlan1", "ap_br_wlan2", "ap_br_wlan1")
        // 1. /proc/net/dev via Shizuku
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
        // 2. Public TrafficStats API (works WITHOUT Shizuku!)
        var sum = 0L
        for (name in candidates) {
            val rx = runCatching { TrafficStats.getRxBytes(name) }.getOrDefault(-1L)
            val tx = runCatching { TrafficStats.getTxBytes(name) }.getOrDefault(-1L)
            if (rx > 0) sum += rx
            if (tx > 0) sum += tx
            if (sum > 0) return sum
        }
        return sum
    }

    private fun openSettingsFallback(ctx: Context) {
        val intent = Intent(Settings.ACTION_WIRELESS_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val tetherIntent = Intent("android.settings.TETHER_SETTINGS").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        // Try direct launch (works if app is foreground), AND post a notification (works from background on Android 12+)
        val launched = runCatching { ctx.startActivity(tetherIntent); true }.getOrDefault(false)
        if (!launched) runCatching { ctx.startActivity(intent) }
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
                .setContentText("Shizuku n'est pas actif. Touchez pour ouvrir les réglages.")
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
        if (want == on) return@withContext
        if (!shizukuReady()) {
            DevLog.log(ctx, "hotspot toggle: Shizuku inactif")
            openSettingsFallback(ctx)
            snapshot.value = snapshot.value.copy(lastInfo = "Shizuku inactif : réglages ouverts")
            return@withContext
        }
        val cmds = if (want) {
            listOf(
                "cmd tethering start-tethering wifi",
                "cmd connectivity start-tethering wifi",
                "cmd connectivity tether start wifi",
                "cmd wifi start-softap CMFHub open",
                "service call tethering 4 i32 0",
            )
        } else {
            listOf(
                "cmd tethering stop-tethering wifi",
                "cmd connectivity stop-tethering wifi",
                "cmd connectivity tether stop wifi",
                "cmd wifi stop-softap",
                "service call tethering 5 i32 0",
            )
        }
        var ok = false
        for (c in cmds) {
            val out = sh(c)?.trim().orEmpty()
            DevLog.log(ctx, "hs cmd '$c' -> $out")
            kotlinx.coroutines.delay(if (want) 1200 else 700)
            if (isOn(ctx).first == want) {
                ok = true
                break
            }
        }
        if (!ok) {
            // Last resort via Shizuku: open tether settings bypassing Android BAL
            sh("am start -a android.settings.TETHER_SETTINGS")
            snapshot.value = snapshot.value.copy(lastInfo = "Commande OEM non reconnue, réglages ouverts")
        } else {
            snapshot.value = snapshot.value.copy(lastInfo = if (want) "Hotspot activé" else "Hotspot coupé")
        }
        startedAt = 0
    }

    fun clients(iface: String?): List<Client> {
        val now = System.currentTimeMillis()
        val raw = sh("ip neigh show") ?: runCatching { java.io.File("/proc/net/arp").readText() }.getOrNull() ?: return emptyList()
        val list = mutableListOf<Client>()
        for (line in raw.lineSequence()) {
            val l = line.trim()
            if ("lladdr" in l) {
                // `ip neigh` format: 192.168.43.12 dev ap0 lladdr aa:bb:cc:dd:ee:ff REACHABLE
                val f = l.split(Regex("\\s+"))
                val devIdx = f.indexOf("dev")
                val llIdx = f.indexOf("lladdr")
                if (devIdx < 0 || llIdx < 0 || devIdx + 1 >= f.size || llIdx + 1 >= f.size) continue
                val dev = f[devIdx + 1]
                val matchDev = if (iface != null) dev == iface else IFACE_RE.matches(dev)
                if (!matchDev) continue
                if ("FAILED" in l || "INCOMPLETE" in l) continue
                list += Client(f[llIdx + 1], f[0], 0)
            } else if (l.startsWith("192.") || l.startsWith("10.") || l.startsWith("172.")) {
                // `/proc/net/arp` format: IP HWtype Flags MAC Mask Device
                val f = l.split(Regex("\\s+"))
                if (f.size >= 6 && f[2] != "0x0" && (iface == null && IFACE_RE.matches(f[5]) || f[5] == iface)) {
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
        val p = prefs(ctx)
        val (on, iface) = isOn(ctx)
        if (on && startedAt == 0L) {
            startedAt = System.currentTimeMillis()
            baseBytes = bytesNow(iface)
        }
        if (!on) {
            startedAt = 0
            baseBytes = 0
        }
        val dur = if (on) (System.currentTimeMillis() - startedAt) / 1000 else 0
        val curBytes = if (on) bytesNow(iface) else 0
        val kb = if (on) maxOf(0L, curBytes - baseBytes) / 1024 else 0
        val limKb = p.getLong("limit_mb", 0) * 1024
        val limSec = p.getLong("limit_min", 0) * 60
        val over = on && ((limKb > 0 && kb >= limKb) || (limSec > 0 && dur >= limSec))
        alert = if (over) 1 else 0
        val cl = if (on) clients(iface) else emptyList()
        val snap = Snapshot(
            on = on,
            iface = iface,
            shizuku = shizukuReady(),
            durSec = dur,
            sharedKb = kb,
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
            backend().toByte(),
            snap.clients.size.coerceAtMost(255).toByte(),
        ) + Hub.u32(snap.durSec) + Hub.u32(snap.sharedKb) + Hub.u32(limKb) + Hub.u32(limSec) + byteArrayOf(alert.toByte())
        kLock.withLock { s.send(Hub.frame(Hub.HS_STATE, body)) }
        snap.clients.take(8).forEachIndexed { i, c ->
            val name = (nicks.getString(c.mac, null) ?: "Appareil ${c.mac.takeLast(5)}").filter { it.code in 32..126 }.take(40)
            kLock.withLock {
                s.send(Hub.frame(Hub.HS_CLIENT, byteArrayOf(i.toByte(), snap.clients.size.toByte()), Hub.u32(c.secs), name.toByteArray()))
            }
        }
    }
}
