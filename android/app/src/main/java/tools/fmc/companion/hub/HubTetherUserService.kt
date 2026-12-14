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

/** Pure parsers for dumpsys / ip neigh output, unit-tested on the host. */
internal object NetParsers {
    data class ParsedClient(val mac: String, val ip: String, val name: String?)

    private val IFACE_RE = Regex("^(ap|softap|swlan|sap|wlan[1-9]|ap_br_|tether).*")
    private val MAC_RE = Regex("([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}")

    /** Extracts the real SoftAP interface name from dumpsys wifi / dumpsys tethering. */
    fun extractSoftApIface(wifiDump: String, tetherDump: String): String? {
        // dumpsys wifi: "mApInterfaceName: wlan2" or "mApInterfaceName=ap0" or "SoftApManager ... iface=swlan0"
        Regex("(?:mApInterfaceName|apInterfaceName|SoftApIface|interfaceName)\\s*[:=]\\s*([a-zA-Z0-9_.-]+)")
            .find(wifiDump)?.groupValues?.getOrNull(1)?.takeIf { it != "null" && it.isNotBlank() }?.let { return it }
        // dumpsys tethering: "Tethered: [ap0]" or "IpServer[wlan2]" in Tethered state
        Regex("Tethered:\\s*\\[([^\\]]+)\\]").find(tetherDump)?.groupValues?.getOrNull(1)?.let { inside ->
            inside.split(',').map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("rndis") && !it.startsWith("bt-") }
                ?.let { return it }
        }
        return null
    }

    /**
     * Parses actual associated SoftAp clients from `dumpsys tethering` / `dumpsys wifi`.
     * Returns null if neither dump contained a recognizable client section (so caller may fall back to subnet-filtered ip neigh).
     */
    fun extractDumpClients(wifiDump: String, tetherDump: String): List<ParsedClient>? {
        val byMac = LinkedHashMap<String, ParsedClient>()
        var sawSection = false

        // 1. dumpsys tethering: TetheredClient{macAddress=aa:bb:cc:dd:ee:ff, addresses=[AddressInfo{address=192.168.x.y/32, hostname=iPhone}]}
        for (line in tetherDump.lineSequence()) {
            if ("TetheredClient" in line) {
                sawSection = true
                val mac = MAC_RE.find(line)?.value?.lowercase() ?: continue
                val ip = Regex("(\\d+\\.\\d+\\.\\d+\\.\\d+)").find(line)?.value.orEmpty()
                val host = Regex("hostname=([^,}\\]]+)").find(line)?.groupValues?.getOrNull(1)?.trim()
                    ?.takeIf { it.isNotEmpty() && it != "null" }
                byMac[mac] = ParsedClient(mac, ip, host)
            }
        }

        // 2. dumpsys wifi: mConnectedClients / mConnectedClientWithApInfoMap / numAssociatedStations
        val numMatch = Regex("(?:mNumConnectedClients|numAssociatedStations|connectedClients)\\s*[:=]\\s*(\\d+)")
            .find(wifiDump)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (numMatch != null) {
            sawSection = true
            if (numMatch == 0 && byMac.isEmpty()) return emptyList()
        }
        for (line in wifiDump.lineSequence()) {
            if ("WifiClient{" in line || "Client{" in line) {
                sawSection = true
                val mac = MAC_RE.find(line)?.value?.lowercase() ?: continue
                if (mac !in byMac) byMac[mac] = ParsedClient(mac, "", null)
            }
        }

        // 3. Also enrich with DHCP lease hostnames from dumpsys tethering (e.g. "aa:bb:cc:dd:ee:ff 192.168.x.y hostname")
        if (byMac.isNotEmpty()) {
            for (line in tetherDump.lineSequence()) {
                val mac = MAC_RE.find(line)?.value?.lowercase() ?: continue
                val cur = byMac[mac] ?: continue
                if (cur.name == null) {
                    val host = Regex("hostname[=:]\\s*([^,}\\s]+)").find(line)?.groupValues?.getOrNull(1)
                        ?.takeIf { it.isNotEmpty() && it != "null" }
                    if (host != null) byMac[mac] = cur.copy(name = host)
                }
            }
        }

        return if (sawSection) byMac.values.toList() else null
    }

    /**
     * Parses `ip neigh show dev <iface>`, strictly keeping ONLY active entries (REACHABLE/DELAY/PROBE, NEVER STALE!)
     * whose IPv4 falls inside the hotspot interface's own subnet (eliminating all old home-Wi-Fi neighbors!).
     */
    fun parseActiveNeigh(neighOutput: String, selfIpv4: String?, iface: String): List<ParsedClient> {
        val selfPrefix = selfIpv4?.substringBefore('/')?.let { ip ->
            val parts = ip.split('.')
            if (parts.size == 4) "${parts[0]}.${parts[1]}.${parts[2]}." else null
        }
        val selfAddr = selfIpv4?.substringBefore('/')
        val out = LinkedHashMap<String, ParsedClient>()
        for (raw in neighOutput.lineSequence()) {
            val l = raw.trim()
            if ("lladdr" !in l) continue
            // Strictly require active reachability — NEVER STALE, FAILED, INCOMPLETE, PERMANENT
            val active = "REACHABLE" in l || "DELAY" in l || "PROBE" in l
            if (!active) continue
            val f = l.split(Regex("\\s+"))
            val ip = f.firstOrNull() ?: continue
            if (':' in ip) continue // skip IPv6 link-local duplicates
            if (selfAddr != null && ip == selfAddr) continue
            if (selfPrefix != null && !ip.startsWith(selfPrefix)) continue
            val devIdx = f.indexOf("dev")
            if (devIdx >= 0 && devIdx + 1 < f.size && f[devIdx + 1] != iface) continue
            val llIdx = f.indexOf("lladdr")
            if (llIdx < 0 || llIdx + 1 >= f.size) continue
            val mac = f[llIdx + 1].lowercase()
            if (mac == "00:00:00:00:00:00") continue
            out[mac] = ParsedClient(mac, ip, null)
        }
        return out.values.toList()
    }

    fun isDedicatedApIface(name: String): Boolean = IFACE_RE.matches(name)
}

/**
 * Shizuku UserService running inside Shizuku's privileged shell process (UID 2000, com.android.shell).
 * - Fast ON/OFF detection via WifiManager.getWifiApState() / isWifiApEnabled() + getTetheredIfaces().
 * - Silent screen-off ON/OFF via real Android TetheringManager.startTethering / stopTethering + WifiManager fallback.
 * - Accurate hotspot interface discovery, real associated clients (no STALE home-Wi-Fi phantoms!), and /proc/net/dev bytes.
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

        runCatching {
            val tm = context.getSystemService("tethering") ?: error("tethering null")
            Class.forName("android.net.TetheringManager")
                .getMethod("stopTethering", Int::class.javaPrimitiveType)
                .invoke(tm, TETHERING_WIFI)
            anyOk = true
        }.onFailure {
            val root = it.cause ?: it
            errors += "tm.stop: ${root.javaClass.simpleName}: ${root.message}"
        }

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

    private fun isWifiApOn(): Boolean {
        val state = runCatching {
            val wm = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wm.javaClass.getMethod("getWifiApState").invoke(wm) as Int
        }.getOrDefault(-1)
        if (state == WIFI_AP_STATE_ENABLED || state == WIFI_AP_STATE_ENABLING) return true

        val enabled = runCatching {
            val wm = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wm.javaClass.getMethod("isWifiApEnabled").invoke(wm) as Boolean
        }.getOrDefault(false)
        if (enabled) return true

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
        val on = apOn || iface != null

        var bytes = 0L
        val clients = JSONArray()

        if (on) {
            // Query dumpsys wifi (SoftAp section) & dumpsys tethering in ONE quick shell call
            val wifiDump = execSh("dumpsys wifi | grep -i -E 'mApInterfaceName|apInterfaceName|SoftAp|WifiClient|ConnectedClient|AssociatedStation' | head -60")
            val tetherDump = execSh("dumpsys tethering | grep -i -E 'Tethered|TetheredClient|IpServer|hostname' | head -60")

            if (iface == null) {
                iface = NetParsers.extractSoftApIface(wifiDump, tetherDump)
            }
            if (iface == null) {
                val links = execSh("ip -o link show")
                for (line in links.lineSequence()) {
                    val parts = line.split(':')
                    if (parts.size >= 3) {
                        val name = parts[1].trim().substringBefore('@')
                        if (NetParsers.isDedicatedApIface(name) && ("state UP" in line || "LOWER_UP" in line)) {
                            iface = name
                            break
                        }
                    }
                }
            }

            // Read exact rx+tx bytes from /proc/net/dev ONLY if we know the real SoftAP interface
            if (iface != null) {
                val devText = runCatching { File("/proc/net/dev").readText() }.getOrElse { execSh("cat /proc/net/dev") }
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
            }

            // Real connected hotspot clients: prefer Android's own dumpsys SoftAp/TetheredClient list!
            val dumpClients = NetParsers.extractDumpClients(wifiDump, tetherDump)
            val finalClients = if (dumpClients != null) {
                dumpClients
            } else if (iface != null) {
                // Fallback: subnet-filtered REACHABLE-only ip neigh on the real AP interface (zero STALE phantoms!)
                val selfAddrLine = execSh("ip -o -4 addr show dev $iface")
                val selfIpv4 = Regex("inet\\s+(\\d+\\.\\d+\\.\\d+\\.\\d+/\\d+)").find(selfAddrLine)?.groupValues?.getOrNull(1)
                val neigh = execSh("ip neigh show dev $iface")
                NetParsers.parseActiveNeigh(neigh, selfIpv4, iface)
            } else {
                emptyList()
            }

            for (c in finalClients) {
                clients.put(
                    JSONObject()
                        .put("mac", c.mac)
                        .put("ip", c.ip)
                        .put("name", c.name ?: ""),
                )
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

    override fun lockScreen(): String = runCatching {
        val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", "input keyevent 223"))
        val ok = p.waitFor(2, TimeUnit.SECONDS) && p.exitValue() == 0
        if (ok) okJson("Écran verrouillé") else errJson("keyevent 223 échoué")
    }.getOrElse { errJson("lockScreen: ${it.message}") }

    override fun setDnd(enable: Boolean): String = runCatching {
        val arg = if (enable) "on" else "off"
        val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", "cmd notification set_dnd $arg"))
        val ok = p.waitFor(2, TimeUnit.SECONDS) && p.exitValue() == 0
        if (ok) okJson("DND=$arg") else errJson("cmd notification set_dnd $arg échoué")
    }.getOrElse { errJson("setDnd: ${it.message}") }

    override fun readSoftApConfig(): String = runCatching {
        val wm = context.getSystemService(Context.WIFI_SERVICE) ?: return errJson("wifi service null")
        val cfg = runCatching { wm.javaClass.getMethod("getSoftApConfiguration").invoke(wm) }.getOrNull()
            ?: return errJson("getSoftApConfiguration indisponible")
        val ssid = runCatching { cfg.javaClass.getMethod("getSsid").invoke(cfg) as? String }.getOrNull()
            ?: runCatching {
                val wifiSsid = cfg.javaClass.getMethod("getWifiSsid").invoke(cfg)
                val bytes = wifiSsid?.javaClass?.getMethod("getBytes")?.invoke(wifiSsid) as? ByteArray
                bytes?.toString(Charsets.UTF_8)
            }.getOrNull()
            ?: ""
        val pass = runCatching { cfg.javaClass.getMethod("getPassphrase").invoke(cfg) as? String }.getOrNull() ?: ""
        val secType = runCatching { cfg.javaClass.getMethod("getSecurityType").invoke(cfg) as? Int }.getOrNull() ?: 1
        val sec = if (secType == 0 || pass.isEmpty()) "nopass" else "WPA"
        JSONObject()
            .put("ok", ssid.isNotBlank())
            .put("ssid", ssid)
            .put("pass", pass)
            .put("sec", sec)
            .toString()
    }.getOrElse {
        val root = it.cause ?: it
        errJson("readSoftApConfig: ${root.javaClass.simpleName}: ${root.message}")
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
