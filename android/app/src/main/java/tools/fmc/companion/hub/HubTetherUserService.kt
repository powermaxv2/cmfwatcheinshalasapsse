package tools.fmc.companion.hub

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

private const val TAG = "CmfTetherUserSvc"
private const val TETHERING_WIFI = 0

/**
 * Shizuku UserService running inside Shizuku's privileged shell process (UID 2000, com.android.shell).
 * Calls Android's real TetheringManager.startTethering / stopTethering (with WifiManager.startTetheredHotspot
 * fallback) — proven on Android 11-16, works silently even when the screen is off/locked, and uses the phone's
 * configured hotspot SSID & password. Also reads /proc/net/dev, ip link, and ip neigh directly at shell UID.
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

        // 1. TetheringManager.startTethering(TetheringRequest, Executor, StartTetheringCallback)
        val r1 = startViaTetheringManager(exempt = true)
        if (r1.first) return okJson(r1.second)
        errors += "tm(exempt): ${r1.second}"

        val r2 = startViaTetheringManager(exempt = false)
        if (r2.first) return okJson(r2.second)
        errors += "tm(plain): ${r2.second}"

        // 2. Fallback: WifiManager.startTetheredHotspot(null) (uses saved SoftApConfiguration)
        val r3 = startViaWifiManager()
        if (r3.first) return okJson(r3.second)
        errors += "wm: ${r3.second}"

        return errJson(errors.joinToString(" | "))
    }

    override fun stopHotspot(): String {
        val errors = mutableListOf<String>()

        // 1. TetheringManager.stopTethering(TETHERING_WIFI)
        val r1 = runCatching {
            val tm = context.getSystemService("tethering") ?: error("service tethering absent")
            val cls = Class.forName("android.net.TetheringManager")
            cls.getMethod("stopTethering", Int::class.javaPrimitiveType).invoke(tm, TETHERING_WIFI)
            true to "TetheringManager.stopTethering OK"
        }.getOrElse { false to "${it.cause?.javaClass?.simpleName ?: it.javaClass.simpleName}: ${it.cause?.message ?: it.message}" }
        if (r1.first) return okJson(r1.second)
        errors += "tm: ${r1.second}"

        // 2. Fallback: WifiManager.stopSoftAp()
        val r2 = runCatching {
            val wm = context.getSystemService(Context.WIFI_SERVICE) ?: error("wifi service absent")
            val ok = wm.javaClass.getMethod("stopSoftAp").invoke(wm) as? Boolean ?: false
            ok to "WifiManager.stopSoftAp=$ok"
        }.getOrElse { false to "${it.cause?.message ?: it.message}" }
        if (r2.first) return okJson(r2.second)
        errors += "wm: ${r2.second}"

        return errJson(errors.joinToString(" | "))
    }

    override fun readNetSnapshot(): String = runCatching {
        val out = JSONObject()
        val links = execSh("ip -o link show")
        val addrs = execSh("ip -o -4 addr show")
        val dev = execSh("cat /proc/net/dev")
        val neigh = execSh("ip neigh show")
        val tetherDump = execSh("dumpsys tethering")

        // Detect active Wi-Fi hotspot interface
        val ifaceRe = Regex("^(ap|softap|swlan|sap|wlan[1-9]|ap_br_|tether|rndis).*")
        var iface: String? = null
        var on = false

        // 1. Check dumpsys tethering for tethered wifi downstream
        for (line in tetherDump.lineSequence()) {
            val l = line.trim()
            if ("Tethered:" in l || "mTethered" in l) {
                val m = Regex("(ap\\d*|softap\\d*|swlan\\d*|sap\\d*|wlan\\d+|ap_br_\\w+)").find(l)
                if (m != null) {
                    iface = m.value
                    on = true
                    break
                }
            }
        }
        // 2. Check ip -o link show for UP AP interface
        if (!on) {
            for (line in links.lineSequence()) {
                val parts = line.split(':')
                if (parts.size >= 3) {
                    val name = parts[1].trim().substringBefore('@')
                    if (ifaceRe.matches(name) && ("state UP" in line || "LOWER_UP" in line)) {
                        iface = name
                        on = true
                        break
                    }
                }
            }
        }
        // 3. Check ip -4 addr for SoftAP gateway IP (192.168.43.1, 192.168.137.1, etc.)
        if (!on) {
            for (line in addrs.lineSequence()) {
                val f = line.trim().split(Regex("\\s+"))
                if (f.size >= 4) {
                    val name = f[1]
                    val cidr = f[3]
                    if (ifaceRe.matches(name) || (name == "wlan0" && (cidr.startsWith("192.168.43.") || cidr.startsWith("192.168.137.")))) {
                        iface = name
                        on = true
                        break
                    }
                }
            }
        }

        // Exact rx+tx bytes from /proc/net/dev
        var bytes = 0L
        if (on) {
            for (line in dev.lineSequence()) {
                if (':' !in line) continue
                val name = line.substringBefore(':').trim()
                if ((iface != null && name == iface) || (iface == null && ifaceRe.matches(name))) {
                    val f = line.substringAfter(':').trim().split(Regex("\\s+"))
                    val rx = f.getOrNull(0)?.toLongOrNull() ?: 0L
                    val tx = f.getOrNull(8)?.toLongOrNull() ?: 0L
                    if (rx + tx > 0) {
                        bytes = rx + tx
                        if (iface == null) iface = name
                        break
                    }
                }
            }
        }

        // Connected clients from `ip neigh show`
        val clients = JSONArray()
        if (on) {
            val seenMacs = HashSet<String>()
            for (line in neigh.lineSequence()) {
                val l = line.trim()
                if ("lladdr" !in l || "FAILED" in l || "INCOMPLETE" in l) continue
                val f = l.split(Regex("\\s+"))
                val devIdx = f.indexOf("dev")
                val llIdx = f.indexOf("lladdr")
                if (devIdx < 0 || llIdx < 0 || devIdx + 1 >= f.size || llIdx + 1 >= f.size) continue
                val d = f[devIdx + 1]
                val match = if (iface != null) d == iface else ifaceRe.matches(d)
                if (!match) continue
                val mac = f[llIdx + 1].lowercase()
                if (seenMacs.add(mac)) {
                    clients.put(JSONObject().put("mac", mac).put("ip", f[0]))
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

        val done = latch.await(10, TimeUnit.SECONDS)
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
        p.waitFor(3, TimeUnit.SECONDS)
        text
    }.getOrDefault("")

    private fun okJson(detail: String) = JSONObject().put("ok", true).put("detail", detail).toString()
    private fun errJson(detail: String) = JSONObject().put("ok", false).put("detail", detail).toString()
}
