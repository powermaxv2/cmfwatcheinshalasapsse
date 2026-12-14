package tools.fmc.companion.hub

import android.content.ComponentName
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import rikka.shizuku.Shizuku
import tools.fmc.companion.BuildConfig

private const val TAG = "CmfTetherClient"
private const val CONTRACT_VER = 4

/** Binds and talks to HubTetherUserService inside Shizuku's UID 2000 shell process. */
object TetherUserClient {
    data class NetStats(
        val on: Boolean,
        val iface: String?,
        val bytes: Long,
        val clients: List<Triple<String, String, String?>>, // (mac, ip, hostname)
    )

    data class SoftApCreds(val ssid: String, val pass: String, val sec: String)

    private val lock = Mutex()
    @Volatile private var bound: IHubTetherService? = null
    @Volatile private var pending: CompletableDeferred<IHubTetherService?>? = null

    private val args by lazy {
        Shizuku.UserServiceArgs(ComponentName(BuildConfig.APPLICATION_ID, HubTetherUserService::class.java.name))
            .daemon(true)
            .tag("cmf-hub-tether")
            .processNameSuffix("tether")
            .debuggable(BuildConfig.DEBUG)
            .version(CONTRACT_VER)
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = binder?.let { IHubTetherService.Stub.asInterface(it) }
            bound = svc
            pending?.complete(svc)
            Log.i(TAG, "UserService connected: ${svc != null}")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bound = null
            Log.i(TAG, "UserService disconnected")
        }
    }

    private suspend fun getService(): IHubTetherService? = lock.withLock {
        val cur = bound
        if (cur != null && runCatching { cur.asBinder().pingBinder() }.getOrDefault(false)) return cur
        bound = null
        if (!Hotspot.shizukuReady()) return null
        val d = CompletableDeferred<IHubTetherService?>()
        pending = d
        runCatching { Shizuku.bindUserService(args, conn) }.onFailure {
            Log.w(TAG, "bindUserService: $it")
            return null
        }
        withTimeoutOrNull(6_000) { d.await() }
    }

    suspend fun warmUp() { runCatching { getService() } }

    suspend fun startHotspot(): Pair<Boolean, String> {
        val svc = getService() ?: return false to "Shizuku UserService indisponible"
        return runCatching {
            val o = JSONObject(svc.startHotspot())
            o.optBoolean("ok", false) to o.optString("detail", "")
        }.getOrElse {
            bound = null
            false to "UserService start: ${it.message}"
        }
    }

    suspend fun stopHotspot(): Pair<Boolean, String> {
        val svc = getService() ?: return false to "Shizuku UserService indisponible"
        return runCatching {
            val o = JSONObject(svc.stopHotspot())
            o.optBoolean("ok", false) to o.optString("detail", "")
        }.getOrElse {
            bound = null
            false to "UserService stop: ${it.message}"
        }
    }

    suspend fun lockScreen(): Pair<Boolean, String> {
        val svc = getService() ?: return false to "Shizuku requis pour verrouiller"
        return runCatching {
            val o = JSONObject(svc.lockScreen())
            o.optBoolean("ok", false) to o.optString("detail", "")
        }.getOrElse {
            bound = null
            false to "lockScreen: ${it.message}"
        }
    }

    suspend fun setDnd(enable: Boolean): Pair<Boolean, String> {
        val svc = getService() ?: return false to "Shizuku indisponible"
        return runCatching {
            val o = JSONObject(svc.setDnd(enable))
            o.optBoolean("ok", false) to o.optString("detail", "")
        }.getOrElse {
            bound = null
            false to "setDnd: ${it.message}"
        }
    }

    suspend fun readSoftApConfig(): SoftApCreds? {
        val svc = getService() ?: return null
        return runCatching {
            val o = JSONObject(svc.readSoftApConfig())
            if (!o.optBoolean("ok", false)) return null
            val ssid = o.optString("ssid", "")
            if (ssid.isBlank()) return null
            SoftApCreds(ssid, o.optString("pass", ""), o.optString("sec", "WPA"))
        }.getOrElse {
            bound = null
            null
        }
    }

    suspend fun readStats(): NetStats? {
        val svc = getService() ?: return null
        return runCatching {
            val o = JSONObject(svc.readNetSnapshot())
            if (!o.optBoolean("ok", false)) return null
            val arr = o.optJSONArray("clients")
            val cl = mutableListOf<Triple<String, String, String?>>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val c = arr.getJSONObject(i)
                    cl += Triple(c.optString("mac"), c.optString("ip"), c.optString("name", "").ifEmpty { null })
                }
            }
            NetStats(
                on = o.optBoolean("on", false),
                iface = o.optString("iface", "").ifEmpty { null },
                bytes = o.optLong("bytes", 0L),
                clients = cl,
            )
        }.getOrElse {
            bound = null
            null
        }
    }
}
