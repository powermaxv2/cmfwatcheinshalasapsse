package tools.fmc.companion.hub

import android.content.Context
import android.net.TrafficStats
import kotlinx.coroutines.sync.withLock
import tools.fmc.companion.kLock
import tools.fmc.companion.wire.KSession

/** Phone hotspot control and statistics. Needs Shizuku (adb-level shell, no root); without it only the settings page can be opened. */
object Hotspot {
    private val IFACES = listOf("ap0", "swlan0", "softap0", "wlan1", "ap1")
    private var startedAt = 0L
    private var baseBytes = 0L
    private var alert = 0
    private val seen = mutableMapOf<String, Long>() // mac -> first seen
    private fun prefs(c: Context) = c.getSharedPreferences("hub", 0)

    // ---- Shizuku through reflection (works with the library or not) ----
    private val shizuku: Class<*>? by lazy { runCatching { Class.forName("rikka.shizuku.Shizuku") }.getOrNull() }
    fun shizukuReady(): Boolean = runCatching {
        val k = shizuku ?: return false
        k.getMethod("pingBinder").invoke(null) as Boolean && (k.getMethod("checkSelfPermission").invoke(null) as Int) == 0
    }.getOrDefault(false)

    fun requestShizuku() { runCatching { shizuku?.getMethod("requestPermission", Int::class.java)?.invoke(null, 0) } }

    fun sh(cmd: String): String? = runCatching {
        val k = shizuku ?: return null
        val m = k.getDeclaredMethod("newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java).apply { isAccessible = true }
        val p = m.invoke(null, arrayOf("sh", "-c", cmd), null, null) as Process
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor(); out
    }.getOrNull()

    fun backend(): Int = if (shizukuReady()) 1 else 0

    private fun bytesNow(): Long {
        sh("cat /proc/net/dev")?.lineSequence()?.forEach { l ->
            val name = l.substringBefore(':').trim()
            if (name in IFACES && ':' in l) {
                val f = l.substringAfter(':').trim().split(Regex("\\s+"))
                return (f.getOrNull(0)?.toLongOrNull() ?: 0) + (f.getOrNull(8)?.toLongOrNull() ?: 0)
            }
        }
        return IFACES.sumOf { runCatching { maxOf(0, TrafficStats.getRxBytes(it)) + maxOf(0, TrafficStats.getTxBytes(it)) }.getOrDefault(0L) }
    }

    private fun isOn(): Boolean {
        val out = sh("ip -o link show") ?: return false
        return out.lineSequence().any { l -> IFACES.any { " $it:" in l || l.contains(": $it@") } && "state UP" in l || "UP,LOWER_UP" in l && IFACES.any { ": $it:" in l } }
    }

    fun toggle(ctx: Context, mode: Int) {
        val on = isOn()
        val want = when (mode) { 0 -> false; 1 -> true; else -> !on }
        if (want == on) return
        if (!shizukuReady()) {
            runCatching {
                ctx.startActivity(android.content.Intent("android.settings.TETHER_SETTINGS").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            return
        }
        if (want) {
            // OEM dependent: the first command that works wins
            for (c in listOf("cmd connectivity start-tethering wifi", "cmd connectivity tether start wifi", "cmd wifi start-softap cmfhub open")) {
                sh(c); Thread.sleep(1500); if (isOn()) break
            }
        } else for (c in listOf("cmd connectivity stop-tethering wifi", "cmd connectivity tether stop wifi", "cmd wifi stop-softap")) {
            sh(c); Thread.sleep(800); if (!isOn()) break
        }
        startedAt = 0
    }

    class Client(val mac: String, val ip: String, val secs: Long)

    fun clients(): List<Client> {
        val now = System.currentTimeMillis()
        val out = sh("ip neigh show") ?: return emptyList()
        val list = out.lineSequence().filter { l -> IFACES.any { " dev $it " in l } && "lladdr" in l && !l.contains("FAILED") && !l.contains("STALE").and(false) }
            .map { l -> val f = l.trim().split(" "); Client(f[f.indexOf("lladdr") + 1], f[0], 0) }.toList()
        val macs = list.map { it.mac }.toSet()
        seen.keys.retainAll(macs)
        return list.map { seen.getOrPut(it.mac) { now }.let { t -> Client(it.mac, it.ip, (now - t) / 1000) } }
    }

    suspend fun report(ctx: Context, s: KSession) {
        val p = prefs(ctx)
        val on = isOn()
        if (on && startedAt == 0L) { startedAt = System.currentTimeMillis(); baseBytes = bytesNow() }
        if (!on) startedAt = 0
        val dur = if (on) (System.currentTimeMillis() - startedAt) / 1000 else 0
        val kb = if (on) maxOf(0, bytesNow() - baseBytes) / 1024 else 0
        val limKb = p.getLong("limit_mb", 0) * 1024
        val limSec = p.getLong("limit_min", 0) * 60
        val over = on && ((limKb > 0 && kb >= limKb) || (limSec > 0 && dur >= limSec))
        alert = if (over) 1 else 0
        if (over && p.getBoolean("cutoff", false)) toggle(ctx, 0)
        val cl = if (on) clients() else emptyList()
        val nicks = ctx.getSharedPreferences("hub_nicks", 0)
        val body = byteArrayOf(if (on) 1 else 0, backend().toByte(), cl.size.coerceAtMost(255).toByte()) + Hub.u32(dur) + Hub.u32(kb) +
            Hub.u32(limKb) + Hub.u32(limSec) + byteArrayOf(alert.toByte())
        kLock.withLock { s.send(Hub.frame(Hub.HS_STATE, body)) }
        cl.take(8).forEachIndexed { i, c ->
            val name = (nicks.getString(c.mac, null) ?: "Appareil ${c.mac.takeLast(5)}").filter { it.code in 32..126 }.take(40)
            kLock.withLock { s.send(Hub.frame(Hub.HS_CLIENT, byteArrayOf(i.toByte(), cl.size.toByte()), Hub.u32(c.secs), name.toByteArray())) }
        }
    }
}
