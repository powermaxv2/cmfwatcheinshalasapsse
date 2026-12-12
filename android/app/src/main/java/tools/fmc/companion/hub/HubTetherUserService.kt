package tools.fmc.companion.hub

import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

private const val TAG = "CmfTetherUserSvc"
private const val TETHERING_WIFI = 0
private const val WIFI_AP_STATE_ENABLING = 12
private const val WIFI_AP_STATE_ENABLED = 13

/**
 * Shizuku UserService running inside Shizuku's privileged shell process (UID 2000, com.android.shell).
 * - Fast (<2 ms) ON/OFF detection via WifiManager.getWifiApState() / isWifiApEnabled() + getTetheredIfaces().
 * - Silent screen-off ON/OFF via real Android TetheringManager.startTethering / stopTethering + WifiManager fallback.
 * - Exact bytes (/proc/net/dev) & connected clients (ip neigh) read directly for the real tethered interface.
 */
class HubTetherUserService : IHubTetherService.Stub {
    private val context: Context

    @Suppress("unused")
    constructor(context: Context) : super() {
        this.context = context
    }

    override fun destroy() {
        Log.i(TAG, "destroy requested")
        exitProcess(0)
    }

    override fun startHotspot(): String {
        val errors = mutableListOf<String>()

        val r1 = startViaTetheringManager(exempt = true)
        if (r1.first) return okJson(r1.second)
        errors += "tm(exempt): ${r1.second}"

        val r2 = startViaTetheringManager(exempt = false)
        if (r2.first) return okJson(r2.second)
        errors += "tm(plain): ${r2.second}"

        val r3 = startViaWifiManager()
        if (r3.first) return okJson(r3.second)
        errors += "wm: ${r3.second}"

        return errJson(errors.joinToString(" | "))
    }

    override fun stopHotspot(): String {
        val errors = mutableListOf<String>()
        var anyOk = false

        // 1. TetheringManager.stopTethering(TETHERING_WIFI)
        runCatching {
            val tm = context.getSystemService("tethering") ?: error("tethering null")
            val cls = Class.forName("android.net.TetheringManager")
            cls.getMethod("stopTethering", Int::class.javaPrimitiveType).invoke(tm, TETHERING_WIFI)
            anyOk = true
        }.onFailure {
            val root = it.cause ?: it
            errors += "tm.stop: ${root.javaClass.simpleName}: ${root.message}"
        }

        // 2. Wait briefly; if still ON, also invoke stopAllTethering() + WifiManager.stopSoftAp()
        if (anyOk) {
            for (k in 0 until 8) {
                if (!isWifiApOn()) return okJson("Hotspot coupé (TetheringManager)")
                Thread.sleep(150)
            }
        }

        runCatching {
            val tm = context.getSystemService("tethering")
            if (tm != null) {
                Class.forName("android.net.TetheringManager").getMethod("stopAllTethering").invoke(tm)
                anyOk = true
            }
        }.onFailure { errors += "stopAll: ${it.cause?.message ?: it.message}" }

        runCatching {
            val wm = context.getSystemService(Context.WIFI_SERVICE)
            if (wm != null) {
                val stopped = wm.javaClass.getMethod("stopSoftAp").invoke(wm) as? Boolean ?: false
                if (stopped) anyOk = true
            }
        }.onFailure { errors += "stopSoftAp: ${it.cause?.message ?: it.message}" }

        if (anyOk || !isWifiApOn()) return okJson("Hotspot coupé")
        return errJson(errors.joinToString(" | "))
    }

    /** Fast in-process state detection via WifiManager & ConnectivityManager/TetheringManager (no fork overhead!). */
    private fun isWifiApOn(): Boolean {
        // 1. WifiManager.getWifiApState() (12 = ENABLING, 13 = ENABLED)
        val state = runCatching {
            val wm = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wm.javaClass.getMethod("getWifiApState").invoke(wm) as Int
        }.getOrDefault(-1)
        if (state == WIFI_AP_STATE_ENABLED || state == WIFI_AP_STATE_ENABLING) return true

        // 2. WifiManager.isWifiApEnabled()
        val enabled = runCatching {
            val wm = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wm.javaClass.getMethod("isWifiApEnabled").invoke(wm) as Boolean
        }.getOrDefault(false)
        if (enabled) return true

        // 3. Tethered interfaces list
        if (tetheredIfaces().isNotEmpty()) return true
        return false
    }

    @Suppress("UNCHECKED_CAST")
    private fun tetheredIfaces(): List<String> {
        val out = mutableListOf<String>()
        runCatching {
            val tm = context.getSystemService("tethering")
            if (tm != null) {
                val arr = tm.javaClass.getMethod("getTetheredIfaces").invoke(tm) as? Array<String>
                if (arr != null) out += arr
            }
        }
        if (out.isEmpty()) {
            runCatching {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val arr = cm.javaClass.getMethod("getTetheredIfaces").invoke(cm) as? Array<String>
                if (arr != null) out += arr
            }
        }
        return out.filter { it.isNotBlank() }
    }

    override fun readNetSnapshot(): String = runCatching {
        val out = JSONObject()
        val ifaces = tetheredIfaces()
        val apOn = isWifiApOn()
        var iface: String? = ifaces.firstOrNull { !it.startsWith("rndis") && !it.startsWith("bt-") } ?: ifaces.firstOrNull()
        var on = apOn || iface != null

        var bytes = 0L
        val clients = JSONArray()

        if (on) {
            val ifaceRe = Regex("^(ap|softap|swlan|sap|wlan[1-9]|ap_br_|tether).*")

            // Read /proc/net/dev directly in-process (zero fork!)
            val devText = runCatching { File("/proc/net/dev").readText() }.getOrElse { execSh("cat /proc/net/dev") }
            if (iface == null) {
                // Find an UP AP interface from ip link only if getTetheredIfaces() didn't name one
                val links = execSh("ip -o link show")
                for (line in links.lineSequence()) {
                    val parts = line.split(':')
                    if (parts.size >= 3) {
                        val name = parts[1].trim().substringBefore('@')
                        if (ifaceRe.matches(name) && ("state UP" in line || "LOWER_UP" in line)) {
                            iface = name
                            break
                        }
                    }
                }
            }
            if (iface == null) iface = "wlan0"

            for (line in devText.lineSequence()) {
                if (':' !in line) continue
                val name = line.substringBefore(':').trim()
                if (name == iface) {
                    val f = line.substringAfter(':').trim().split(Regex("\\s+"))
                    val rx = f.getOrNull(0)?.toLongOrNull() ?: 0L
                    val tx = f.getOrNull(8)?.toLongOrNull() ?: 0L
                    bytes = rx + tx
                    break
                }
            }

            // Single fast shell call for connected hotspot clients (`ip neigh show dev <iface>`)
            val neigh = execSh(if (iface != null) "ip neigh show dev $iface" else "ip neigh show")
            val seenMacs = HashSet<String>()
            for (line in neigh.lineSequence()) {
                val l = line.trim()
                if ("lladdr" !in l || "FAILED" in l || "INCOMPLETE" in l) continue
                val f = l.split(Regex("\\s+"))
                val llIdx = f.indexOf("lladdr")
                if (llIdx < 0 || llIdx + 1 >= f.size) continue
                val ip = f[0]
                if (':' in ip) continue // skip IPv6 link-local duplicates
                val mac = f[llIdx + 1].lowercase()
                if (seenMacs.add(mac)) {
                    clients.put(JSONObject().put("mac", mac).put("ip", ip))
                }
            }
        }

        out.put("ok", true)
        out.put("on", on)
        out.put("iface", iface ?: "")
        out.put("bytes", bytes)
        out.put("clients", clients)
        out.toString()
    }.getOrElse { errJson("readNetSnapshot: ${it.message}") }

    private fun startViaTetheringManager(exempt: Boolean): Pair<Boolean, String> = runCatching {
        val tm = context.getSystemService("tethering") ?: return false to "tethering service null"
        val tmClass = Class.forName("android.net.TetheringManager")
        val builderClass = Class.forName("android.net.TetheringManager\$TetheringRequest\$Builder")
        val builder = builderClass.getConstructor(Int::class.javaPrimitiveType).newInstance(TETHERING_WIFI)
        runCatching { builderClass.getMethod("setShouldShowEntitlementUi", Boolean::class.javaPrimitiveType).invoke(builder, false) }
        if (exempt) {
            runCatching { builderClass.getDeclaredMethod("setExemptFromEntitlementCheck", Boolean::class.javaPrimitiveType).invoke(builder, true) }
        }
        val request = builderClass.getMethod("build").invoke(builder)!!
        val reqClass = Class.forName("android.net.TetheringManager\$TetheringRequest")
        val cbClass = Class.forName("android.net.TetheringManager\$StartTetheringCallback")

        val latch = CountDownLatch(1)
        val outcome = arrayOf("timeout")
        val cb = Proxy.newProxyInstance(cbClass.classLoader, arrayOf(cbClass)) { _, method, args ->
            when (method.name) {
                "onTetheringStarted" -> { outcome[0] = "OK"; latch.countDown() }
                "onTetheringFailed" -> {
                    val code = args?.firstOrNull() as? Int ?: -1
                    outcome[0] = "onTetheringFailed(code=$code)"
                    latch.countDown()
                }
            }
            null
        }
        val executor = Executor { cmd -> Handler(Looper.getMainLooper()).post(cmd) }
        tmClass.getMethod("startTethering", reqClass, Executor::class.java, cbClass)
            .invoke(tm, request, executor, cb)

        val done = latch.await(8, TimeUnit.SECONDS)
        (done && outcome[0] == "OK") to outcome[0]
    }.getOrElse {
        val root = it.cause ?: it
        false to "${root.javaClass.simpleName}: ${root.message}"
    }

    private fun startViaWifiManager(): Pair<Boolean, String> = runCatching {
        val wm = context.getSystemService(Context.WIFI_SERVICE) ?: return false to "wifi service null"
        val cfgClass = Class.forName("android.net.wifi.SoftApConfiguration")
        val accepted = wm.javaClass.getMethod("startTetheredHotspot", cfgClass).invoke(wm, null) as? Boolean ?: false
        accepted to "startTetheredHotspot=$accepted"
    }.getOrElse {
        val root = it.cause ?: it
        false to "${root.javaClass.simpleName}: ${root.message}"
    }

    private fun execSh(cmd: String): String = runCatching {
        val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
        val text = p.inputStream.bufferedReader().readText()
        p.waitFor(2, TimeUnit.SECONDS)
        text
    }.getOrDefault("")

    private fun okJson(detail: String) = JSONObject().put("ok", true).put("detail", detail).toString()
    private fun errJson(detail: String) = JSONObject().put("ok", false).put("detail", detail).toString()
}
