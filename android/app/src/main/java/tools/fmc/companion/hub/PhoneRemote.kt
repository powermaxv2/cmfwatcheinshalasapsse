package tools.fmc.companion.hub

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import tools.fmc.companion.DevLog
import tools.fmc.companion.R
import tools.fmc.companion.kLock
import tools.fmc.companion.wire.KSession

private const val TAG = "CmfPhoneRemote"
private const val ACTION_STOP_RING = "tools.fmc.companion.HUB_STOP_RING"
private const val CH_PHONE = "cmf_hub_phone"

/**
 * Phone Remote backend (#1):
 * - Live battery %, charging status, temperature, and configurable charge alert (watch vibration + Android notification mirrored by Nothing X).
 * - Flashlight (CameraManager torch + TorchCallback, works screen-off with zero permissions).
 * - Ringer mode (Normal / Vibrate / Silent) & DND (NotificationManager or Shizuku UserService fallback).
 * - Find My Phone loud alarm (USAGE_ALARM bypasses Silent & DND, with stop button on watch + phone notification).
 * - Remote lock screen via Shizuku UserService (`input keyevent 223`).
 */
object PhoneRemote {
    data class Snapshot(
        val level: Int = 0,
        val charging: Boolean = false,
        val tempDeciC: Int = 0,
        val torchOn: Boolean = false,
        val ringerMode: Int = AudioManager.RINGER_MODE_NORMAL, // 0=silent, 1=vibrate, 2=normal
        val dndOn: Boolean = false,
        val ringing: Boolean = false,
        val alertPct: Int = 0,
        val alertFired: Boolean = false,
        val dndAccess: Boolean = false,
        val shizuku: Boolean = false,
        val lastInfo: String = "",
    )

    val snapshot = mutableStateOf(Snapshot())

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var registered = false
    private var appCtx: Context? = null
    private var backCameraId: String? = null
    @Volatile private var torchState = false
    @Volatile private var ringtone: Ringtone? = null
    @Volatile private var ringJob: Job? = null
    @Volatile private var savedAlarmVol: Int? = null
    @Volatile private var alertSentForCycle = false

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("hub", 0)

    fun register(ctx: Context) {
        val app = ctx.applicationContext
        appCtx = app
        if (registered) return
        registered = true

        // 1. Discover back camera with flash + observe live torch state
        runCatching {
            val cm = app.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            backCameraId = cm.cameraIdList.firstOrNull { id ->
                val c = cm.getCameraCharacteristics(id)
                val flash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val facing = c.get(CameraCharacteristics.LENS_FACING)
                flash && facing == CameraCharacteristics.LENS_FACING_BACK
            } ?: cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
            cm.registerTorchCallback(
                object : CameraManager.TorchCallback() {
                    override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                        if (cameraId == backCameraId) {
                            torchState = enabled
                            refresh(app)
                        }
                    }
                },
                Handler(Looper.getMainLooper()),
            )
        }.onFailure { Log.w(TAG, "torch callback: $it") }

        // 2. Listen to battery updates (for charge alert even when phone screen is off) + stop-ring action
        val rx = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_BATTERY_CHANGED -> onBatteryIntent(app, intent)
                    ACTION_STOP_RING -> {
                        stopLoudRing(app)
                        scope.launch { HubService.pushPhoneState(app) }
                    }
                }
            }
        }
        runCatching {
            val f = IntentFilter().apply {
                addAction(Intent.ACTION_BATTERY_CHANGED)
                addAction(ACTION_STOP_RING)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(rx, f, Context.RECEIVER_EXPORTED)
            } else {
                app.registerReceiver(rx, f)
            }
        }
        refresh(app)
    }

    fun getAlertPct(ctx: Context): Int = prefs(ctx).getInt("batt_alert_pct", 0)

    fun setAlertPct(ctx: Context, pct: Int) {
        prefs(ctx).edit().putInt("batt_alert_pct", pct).apply()
        alertSentForCycle = false
        refresh(ctx)
        scope.launch { HubService.pushPhoneState(ctx) }
    }

    private fun onBatteryIntent(ctx: Context, intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val pct = if (level >= 0) (level * 100) / scale else snapshot.value.level
        val st = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
        val temp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
        val target = getAlertPct(ctx)

        if (!charging) {
            alertSentForCycle = false
        } else if (target > 0 && pct >= target && !alertSentForCycle) {
            alertSentForCycle = true
            notifyBatteryReached(ctx, pct)
            scope.launch { HubService.pushPhoneState(ctx, forceAlert = true) }
        }
        refresh(ctx, overrideBatt = Triple(pct, charging, temp))
    }

    private fun notifyBatteryReached(ctx: Context, pct: Int) {
        runCatching {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(CH_PHONE, "CMF Hub Téléphone", NotificationManager.IMPORTANCE_HIGH))
            val n = NotificationCompat.Builder(ctx, CH_PHONE)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle("Batterie téléphone à $pct %")
                .setContentText("Seuil de charge atteint — vous pouvez débrancher votre téléphone.")
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            nm.notify(4301, n)
        }
    }

    fun refresh(ctx: Context, overrideBatt: Triple<Int, Boolean, Int>? = null): Snapshot {
        register(ctx)
        val (pct, charging, temp) = overrideBatt ?: readStickyBattery(ctx)
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val dndAccess = nm.isNotificationPolicyAccessGranted
        val dndOn = nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
        val ringer = am.ringerMode
        val alertPct = getAlertPct(ctx)
        val snap = Snapshot(
            level = pct,
            charging = charging,
            tempDeciC = temp,
            torchOn = torchState,
            ringerMode = ringer,
            dndOn = dndOn,
            ringing = ringtone?.isPlaying == true || ringJob?.isActive == true,
            alertPct = alertPct,
            alertFired = alertSentForCycle && charging && alertPct > 0 && pct >= alertPct,
            dndAccess = dndAccess,
            shizuku = Hotspot.shizukuReady(),
            lastInfo = snapshot.value.lastInfo,
        )
        snapshot.value = snap
        return snap
    }

    private fun readStickyBattery(ctx: Context): Triple<Int, Boolean, Int> {
        val i = runCatching {
            val f = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            if (Build.VERSION.SDK_INT >= 33) ctx.applicationContext.registerReceiver(null, f, Context.RECEIVER_EXPORTED)
            else ctx.applicationContext.registerReceiver(null, f)
        }.getOrNull() ?: return Triple(0, false, 0)
        val lvl = i.getIntExtra(BatteryManager.EXTRA_LEVEL, 0)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val st = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val chg = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
        val temp = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
        return Triple((lvl * 100) / scale, chg, temp)
    }

    suspend fun perform(ctx: Context, act: Int) = withContext(Dispatchers.IO) {
        register(ctx)
        val info: String = when (act) {
            Hub.ACT_TORCH -> toggleTorch(ctx)
            Hub.ACT_RINGER -> cycleRinger(ctx)
            Hub.ACT_DND -> toggleDnd(ctx)
            Hub.ACT_RING_LOUD -> toggleLoudRing(ctx)
            Hub.ACT_LOCK -> lockScreen(ctx)
            else -> "Action inconnue ($act)"
        }
        DevLog.log(ctx, "phone act $act -> $info")
        snapshot.value = refresh(ctx).copy(lastInfo = info)
    }

    private fun toggleTorch(ctx: Context): String {
        val id = backCameraId ?: return "Flash introuvable"
        val want = !torchState
        return runCatching {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            cm.setTorchMode(id, want)
            torchState = want
            if (want) "Lampe torche allumée" else "Lampe torche éteinte"
        }.getOrElse { "Torche : ${it.message}" }
    }

    private suspend fun cycleRinger(ctx: Context): String {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val next = when (am.ringerMode) {
            AudioManager.RINGER_MODE_NORMAL -> AudioManager.RINGER_MODE_VIBRATE
            AudioManager.RINGER_MODE_VIBRATE -> if (nm.isNotificationPolicyAccessGranted) AudioManager.RINGER_MODE_SILENT else AudioManager.RINGER_MODE_NORMAL
            else -> AudioManager.RINGER_MODE_NORMAL
        }
        return runCatching {
            if (next == AudioManager.RINGER_MODE_NORMAL && nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL) {
                if (nm.isNotificationPolicyAccessGranted) nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
                else if (Hotspot.shizukuReady()) TetherUserClient.setDnd(false)
            }
            am.ringerMode = next
            when (next) {
                AudioManager.RINGER_MODE_SILENT -> "Mode Silencieux"
                AudioManager.RINGER_MODE_VIBRATE -> "Mode Vibreur"
                else -> "Mode Sonnerie"
            }
        }.getOrElse { "Sonnerie : ${it.message}" }
    }

    private suspend fun toggleDnd(ctx: Context): String {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val wantOn = nm.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALL
        if (nm.isNotificationPolicyAccessGranted) {
            return runCatching {
                nm.setInterruptionFilter(
                    if (wantOn) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                    else NotificationManager.INTERRUPTION_FILTER_ALL,
                )
                if (wantOn) "Ne pas déranger activé" else "Ne pas déranger désactivé"
            }.getOrElse { "DND : ${it.message}" }
        }
        if (Hotspot.shizukuReady()) {
            val (ok, detail) = TetherUserClient.setDnd(wantOn)
            delay(250)
            return if (ok) (if (wantOn) "DND activé (Shizuku)" else "DND coupé (Shizuku)") else detail
        }
        return "Autorisez DND ou Shizuku dans CMF Hub"
    }

    private suspend fun lockScreen(ctx: Context): String {
        if (!Hotspot.shizukuReady()) return "Shizuku requis pour verrouiller l'écran"
        val (ok, detail) = TetherUserClient.lockScreen()
        return if (ok) "Écran verrouillé" else detail
    }

    fun toggleLoudRing(ctx: Context): String {
        return if (ringtone?.isPlaying == true || ringJob?.isActive == true) {
            stopLoudRing(ctx)
            "Sonnerie arrêtée"
        } else {
            startLoudRing(ctx)
            "Sonnerie forte en cours…"
        }
    }

    private fun startLoudRing(ctx: Context) {
        stopLoudRing(ctx)
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            savedAlarmVol = am.getStreamVolume(AudioManager.STREAM_ALARM)
            val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            am.setStreamVolume(AudioManager.STREAM_ALARM, maxVol, 0)

            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            val r = RingtoneManager.getRingtone(ctx, uri)
            r.audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            if (Build.VERSION.SDK_INT >= 28) r.isLooping = true
            r.play()
            ringtone = r

            // Notification on phone so user can silence it in 1 tap upon finding the phone
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(CH_PHONE, "CMF Hub Téléphone", NotificationManager.IMPORTANCE_HIGH))
            val pi = PendingIntent.getBroadcast(
                ctx, 43, Intent(ACTION_STOP_RING).setPackage(ctx.packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val n = NotificationCompat.Builder(ctx, CH_PHONE)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle("Trouver mon téléphone actif")
                .setContentText("Touchez pour arrêter la sonnerie")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            nm.notify(4302, n)

            // Safety timeout: stop automatically after 60 seconds
            ringJob = scope.launch {
                delay(60_000)
                stopLoudRing(ctx)
                HubService.pushPhoneState(ctx)
            }
        }.onFailure { Log.w(TAG, "startLoudRing: $it") }
    }

    fun stopLoudRing(ctx: Context) {
        ringJob?.cancel()
        ringJob = null
        runCatching { ringtone?.stop() }
        ringtone = null
        savedAlarmVol?.let { prev ->
            runCatching {
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                am.setStreamVolume(AudioManager.STREAM_ALARM, prev, 0)
            }
        }
        savedAlarmVol = null
        runCatching {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(4302)
        }
        refresh(ctx)
    }

    suspend fun report(ctx: Context, s: KSession, forceAlert: Boolean = false) {
        val snap = withContext(Dispatchers.IO) { refresh(ctx) }
        val flags = (if (snap.shizuku) 1 else 0) or (if (snap.dndAccess) 2 else 0)
        val body = byteArrayOf(
            snap.level.coerceIn(0, 100).toByte(),
            if (snap.charging) 1 else 0,
        ) + Hub.i16(snap.tempDeciC) + byteArrayOf(
            if (snap.torchOn) 1 else 0,
            snap.ringerMode.coerceIn(0, 2).toByte(),
            if (snap.dndOn) 1 else 0,
            if (snap.ringing) 1 else 0,
            snap.alertPct.coerceIn(0, 100).toByte(),
            if (forceAlert || snap.alertFired) 1 else 0,
            flags.toByte(),
        )
        kLock.withLock { s.send(Hub.frame(Hub.PHONE_STATE, body)) }
    }
}
