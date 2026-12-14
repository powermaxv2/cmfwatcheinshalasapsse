package tools.fmc.companion.hub

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import tools.fmc.companion.DevLog
import tools.fmc.companion.MainActivity
import tools.fmc.companion.R

private const val TAG = "CmfCapture"
private const val CH_CAP = "cmf_hub_capture"
private const val ACTION_START = "tools.fmc.companion.CAPTURE_START"
private const val ACTION_STOP = "tools.fmc.companion.CAPTURE_STOP"
private const val EXTRA_CODE = "code"
private const val EXTRA_DATA = "data"

/**
 * Foreground service (`mediaProjection`) capturing Android playback audio (Spotify, YouTube, Chrome, VLC...)
 * via AudioPlaybackCaptureConfiguration and streaming it live to the Watch Pro 2 speaker through SpeakerDsp + ADPCM.
 */
class HubCaptureService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var projection: MediaProjection? = null
    private var audioRecord: AudioRecord? = null
    private var job: Job? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCapture()
            stopSelf()
            return START_NOT_STICKY
        }
        val code = intent?.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>(EXTRA_DATA)
        if (code != Activity.RESULT_OK || data == null) {
            status.value = "Autorisation de capture annulée"
            stopSelf()
            return START_NOT_STICKY
        }

        if (!startAsForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        startCapture(code, data)
        return START_NOT_STICKY
    }

    private fun startAsForeground(): Boolean {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CH_CAP, "CMF Hub Diffusion Audio", NotificationManager.IMPORTANCE_LOW))
        val stopPi = PendingIntent.getService(
            this, 44, Intent(this, HubCaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(this, CH_CAP)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Diffusion vers la montre active")
            .setContentText("Le son du téléphone est envoyé sur le haut-parleur de la montre")
            .addAction(0, "Arrêter", stopPi)
            .setOngoing(true)
            .build()
        return runCatching {
            startForeground(4401, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            true
        }.onFailure {
            Log.w(TAG, "startForeground mediaProjection failed: $it")
            status.value = "Erreur service capture : ${it.message}"
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    private fun startCapture(code: Int, data: Intent) {
        stopCapture()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            status.value = "Permission micro (RECORD_AUDIO) requise pour AudioPlaybackCapture"
            stopSelf()
            return
        }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = runCatching { mpm.getMediaProjection(code, data) }.getOrNull()
        if (mp == null) {
            status.value = "Impossible d'ouvrir MediaProjection"
            stopSelf()
            return
        }
        projection = mp
        mp.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    DevLog.log(this@HubCaptureService, "MediaProjection stopped by system")
                    stopCapture()
                    stopSelf()
                }
            },
            Handler(Looper.getMainLooper()),
        )

        val cfg = AudioPlaybackCaptureConfiguration.Builder(mp)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val rate = 16000
        val fmt = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(rate)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(3200)
        val rec = runCatching {
            AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(cfg)
                .build()
        }.getOrElse {
            status.value = "AudioRecord erreur : ${it.message}"
            stopCapture()
            stopSelf()
            return
        }

        audioRecord = rec
        active.value = true
        status.value = "Diffusion en direct vers la montre…"
        DevLog.log(this, "capture started (16 kHz mono -> 10.67 kHz ADPCM)")

        job = scope.launch {
            try {
                HubService.openLiveCapture("Son telephone")
                rec.startRecording()
                val inBuf = ShortArray(480)
                val outPcm = ShortArray(240)
                var np = 0
                val dsp = SpeakerDsp(10667.0)
                val enc = Adpcm()
                val ratio = 16000.0 / 10667.0
                var phase = 0.0
                var last = 0.0
                while (isActive) {
                    val n = rec.read(inBuf, 0, inBuf.size)
                    if (n <= 0) continue
                    for (i in 0 until n) {
                        val v = dsp.preFilter(inBuf[i].toDouble(), 16000)
                        while (phase < 1.0) {
                            outPcm[np++] = dsp.process(last + (v - last) * phase)
                            if (np == 240) {
                                np = 0
                                val ok = HubService.sendLiveAudioBlock(enc.encode(outPcm, 0, 240))
                                if (!ok) return@launch
                            }
                            phase += ratio
                        }
                        phase -= 1.0
                        last = v
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "capture loop: $e")
                status.value = "Capture interrompue : ${e.message}"
            } finally {
                HubService.closeLiveCapture()
                active.value = false
                stopSelf()
            }
        }
    }

    private fun stopCapture() {
        job?.cancel()
        job = null
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        runCatching { projection?.stop() }
        projection = null
        active.value = false
        status.value = ""
    }

    override fun onDestroy() {
        stopCapture()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        val active = mutableStateOf(false)
        val status = mutableStateOf("")

        fun start(ctx: Context, resultCode: Int, data: Intent) {
            val i = Intent(ctx, HubCaptureService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_CODE, resultCode)
                .putExtra(EXTRA_DATA, data)
            ContextCompat.startForegroundService(ctx, i)
        }

        fun stop(ctx: Context) {
            if (!active.value) return
            runCatching { ctx.startService(Intent(ctx, HubCaptureService::class.java).setAction(ACTION_STOP)) }
        }

        /** Called when the watch taps "Son du telephone" while capture isn't armed yet: shows a 1-tap notification to open the consent prompt. */
        fun notifyConsentNeeded(ctx: Context) {
            runCatching {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.createNotificationChannel(NotificationChannel(CH_CAP, "CMF Hub Diffusion Audio", NotificationManager.IMPORTANCE_HIGH))
                val open = Intent(ctx, MainActivity::class.java)
                    .putExtra("apps", true)
                    .putExtra("app", "hub")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                val pi = PendingIntent.getActivity(ctx, 45, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                val n = NotificationCompat.Builder(ctx, CH_CAP)
                    .setSmallIcon(R.drawable.ic_launcher_foreground)
                    .setContentTitle("Diffuser le son vers la montre")
                    .setContentText("Touchez pour autoriser la capture audio système dans CMF Hub")
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .build()
                nm.notify(4402, n)
            }
        }
    }
}
