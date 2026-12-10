package tools.fmc.companion.hub

import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.lang.reflect.Proxy

private const val TAG = "CmfSilentTether"
private const val DESCRIPTOR = "android.net.ITetheringConnector"
private const val LISTENER_DESC = "android.net.IIntResultListener"
private const val TETHERING_WIFI = 0
private const val CONNECTIVITY_SCOPE_GLOBAL = 1

// Stable AOSP Mainline ITetheringConnector.aidl transaction codes (API 30-36):
// 1=tether, 2=untether, 3=setUsbTethering, 4=startTethering, 5=stopTethering, ..., 10=stopAllTethering
private const val TX_START_TETHERING = IBinder.FIRST_CALL_TRANSACTION + 3 // 4
private const val TX_STOP_TETHERING = IBinder.FIRST_CALL_TRANSACTION + 4  // 5
private const val TX_STOP_ALL = IBinder.FIRST_CALL_TRANSACTION + 9        // 10

/**
 * Silent, screen-off Wi-Fi hotspot control via Android's system ITetheringConnector Binder.
 * - Uses 100% public Android Parcel + IBinder.transact() wrapped in ShizukuBinderWrapper (no HiddenApiBypass needed!),
 *   plus reflection fallback if ITetheringConnector$Stub is directly visible.
 * - Works silently even when the phone screen is locked/off, using the phone's existing hotspot SSID & password.
 */
object SilentTether {
    data class Result(val ok: Boolean, val code: Int, val detail: String)

    fun canWriteSettings(ctx: Context): Boolean = runCatching { Settings.System.canWrite(ctx) }.getOrDefault(false)

    suspend fun setHotspot(ctx: Context, enable: Boolean, useShizuku: Boolean): Result {
        val raw = getTetheringBinder() ?: return Result(false, -1, "Service système 'tethering' introuvable")
        val binder: IBinder = if (useShizuku) ShizukuBinderWrapper(raw) else raw
        val callerPkg = if (useShizuku) "com.android.shell" else ctx.packageName

        // 1. Primary path: 100% public-API raw Binder transact (never blocked by Hidden API policy on Android 12-16!)
        val rawRes = if (enable) {
            // Try Android 12-16 (4-arg with attributionTag), exempt=true then exempt=false
            val r1 = transactStart(binder, callerPkg, withAttrTag = true, exempt = true)
            if (r1.ok) return r1
            val r2 = transactStart(binder, callerPkg, withAttrTag = true, exempt = false)
            if (r2.ok) return r2
            // Try Android 11 (3-arg without attributionTag) only if 4-arg didn't even get a response
            if (r1.code < 0 && r2.code < 0) {
                val r3 = transactStart(binder, callerPkg, withAttrTag = false, exempt = true)
                if (r3.ok) return r3
            }
            if (r1.code >= 0) r1 else r2
        } else {
            val r1 = transactStop(binder, callerPkg, withAttrTag = true, stopAll = false)
            if (r1.ok) return r1
            val r2 = transactStop(binder, callerPkg, withAttrTag = true, stopAll = true)
            if (r2.ok) return r2
            if (r1.code < 0) {
                val r3 = transactStop(binder, callerPkg, withAttrTag = false, stopAll = false)
                if (r3.ok) return r3
            }
            r1
        }

        // 2. Fallback: framework reflection (if an OEM shifted transaction IDs and Stub is exposed)
        val refl = runCatching { setViaReflection(binder, callerPkg, enable) }.getOrNull()
        if (refl != null && refl.ok) return refl
        return rawRes
    }

    private fun getTetheringBinder(): IBinder? {
        runCatching { SystemServiceHelper.getSystemService("tethering") }.getOrNull()?.let { return it }
        return runCatching {
            val sm = Class.forName("android.os.ServiceManager")
            sm.getMethod("getService", String::class.java).invoke(null, "tethering") as? IBinder
        }.getOrNull()
    }

    private fun makeCallbackBinder(): Pair<Binder, CompletableDeferred<Int>> {
        val deferred = CompletableDeferred<Int>()
        val cb = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code == FIRST_CALL_TRANSACTION) {
                    runCatching {
                        data.enforceInterface(LISTENER_DESC)
                        deferred.complete(data.readInt())
                    }.onFailure {
                        Log.w(TAG, "callback parse: $it")
                        deferred.complete(-10)
                    }
                    return true
                }
                return super.onTransact(code, data, reply, flags)
            }
        }
        return cb to deferred
    }

    private suspend fun transactStart(
        binder: IBinder,
        callerPkg: String,
        withAttrTag: Boolean,
        exempt: Boolean,
    ): Result {
        val (cb, deferred) = makeCallbackBinder()
        val data = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR)
            // Stable AIDL TetheringRequestParcel (non-null = 1, then size-prefixed fields)
            data.writeInt(1)
            val startPos = data.dataPosition()
            data.writeInt(0) // placeholder for parcelable byte size
            data.writeInt(TETHERING_WIFI) // tetheringType = 0
            data.writeInt(0) // localIPv4Address = null
            data.writeInt(0) // staticClientAddress = null
            data.writeInt(if (exempt) 1 else 0) // exemptFromEntitlementCheck
            data.writeInt(0) // showProvisioningUi = false
            data.writeInt(CONNECTIVITY_SCOPE_GLOBAL) // connectivityScope = 1
            val endPos = data.dataPosition()
            data.setDataPosition(startPos)
            data.writeInt(endPos - startPos)
            data.setDataPosition(endPos)

            data.writeString(callerPkg)
            if (withAttrTag) data.writeString(null)
            data.writeStrongBinder(cb)

            val ok = binder.transact(TX_START_TETHERING, data, null, IBinder.FLAG_ONEWAY)
            if (!ok) return Result(false, -2, "transact startTethering refusé")
        } catch (t: Throwable) {
            Log.w(TAG, "transactStart failed", t)
            return Result(false, -3, "${t.javaClass.simpleName}: ${t.message}")
        } finally {
            data.recycle()
        }
        val code = withTimeoutOrNull(4_000) { deferred.await() }
            ?: return Result(false, -5, "Pas de réponse tethering")
        return Result(code == 0, code, errorLabel(code))
    }

    private suspend fun transactStop(
        binder: IBinder,
        callerPkg: String,
        withAttrTag: Boolean,
        stopAll: Boolean,
    ): Result {
        val (cb, deferred) = makeCallbackBinder()
        val data = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR)
            if (!stopAll) data.writeInt(TETHERING_WIFI)
            data.writeString(callerPkg)
            if (withAttrTag) data.writeString(null)
            data.writeStrongBinder(cb)

            val tx = if (stopAll) TX_STOP_ALL else TX_STOP_TETHERING
            val ok = binder.transact(tx, data, null, IBinder.FLAG_ONEWAY)
            if (!ok) return Result(false, -2, "transact stopTethering refusé")
        } catch (t: Throwable) {
            Log.w(TAG, "transactStop failed", t)
            return Result(false, -3, "${t.javaClass.simpleName}: ${t.message}")
        } finally {
            data.recycle()
        }
        val code = withTimeoutOrNull(4_000) { deferred.await() }
            ?: return Result(false, -5, "Pas de réponse tethering")
        return Result(code == 0, code, errorLabel(code))
    }

    private suspend fun setViaReflection(binder: IBinder, callerPkg: String, enable: Boolean): Result {
        val stubClass = Class.forName("android.net.ITetheringConnector\$Stub")
        val connector = stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            ?: return Result(false, -2, "ITetheringConnector null")
        val (cb, deferred) = makeCallbackBinder()
        val listenerIface = Class.forName(LISTENER_DESC)
        val proxy = Proxy.newProxyInstance(listenerIface.classLoader, arrayOf(listenerIface)) { _, method, args ->
            when (method.name) {
                "asBinder" -> cb
                "onResult" -> { (args?.firstOrNull() as? Int)?.let { deferred.complete(it) }; Unit }
                else -> null
            }
        }
        val name = if (enable) "startTethering" else "stopTethering"
        val methods = connector.javaClass.methods.filter { it.name == name }
        val firstArg: Any = if (enable) {
            val bc = Class.forName("android.net.TetheringManager\$TetheringRequest\$Builder")
            val b = bc.getConstructor(Int::class.javaPrimitiveType).newInstance(TETHERING_WIFI)
            runCatching { bc.getMethod("setExemptFromEntitlementCheck", Boolean::class.javaPrimitiveType).invoke(b, true) }
            val req = bc.getMethod("build").invoke(b)!!
            req.javaClass.getMethod("getParcel").invoke(req)!!
        } else {
            TETHERING_WIFI
        }
        val m4 = methods.firstOrNull { it.parameterTypes.size == 4 }
        val m3 = methods.firstOrNull { it.parameterTypes.size == 3 }
        when {
            m4 != null -> m4.invoke(connector, firstArg, callerPkg, null, proxy)
            m3 != null -> m3.invoke(connector, firstArg, callerPkg, proxy)
            else -> return Result(false, -4, "Méthode $name introuvable")
        }
        val code = withTimeoutOrNull(4_000) { deferred.await() } ?: return Result(false, -5, "Timeout $name")
        return Result(code == 0, code, errorLabel(code))
    }

    private fun errorLabel(code: Int): String = when (code) {
        0 -> "OK"
        5 -> "Erreur interne tethering (5)"
        14 -> "Permission refusée (14) — activez Shizuku"
        else -> "Code tethering $code"
    }
}
