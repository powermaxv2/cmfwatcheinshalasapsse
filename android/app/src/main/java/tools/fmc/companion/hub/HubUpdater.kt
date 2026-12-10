package tools.fmc.companion.hub

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import tools.fmc.companion.BuildConfig
import java.net.HttpURLConnection
import java.net.URL

/**
 * Self-updater for CMF Hub: checks `dist/version.json` on GitHub (`main`), compares against BuildConfig.VERSION_CODE,
 * streams the new APK directly into Android's PackageInstaller, and opens the system "Update this app?" prompt.
 */
object HubUpdater {
    private const val REPO_RAW = "https://raw.githubusercontent.com/powermaxv2/cmfwatcheinshalasapsse/main/dist"
    private const val ACTION_INSTALL = "tools.fmc.companion.HUB_SELF_UPDATE"

    data class RemoteInfo(
        val versionCode: Int,
        val versionName: String,
        val watchVersion: Int,
        val notes: String,
        val apkUrl: String,
    )

    var checking by mutableStateOf(false)
        private set
    var remote by mutableStateOf<RemoteInfo?>(null)
        private set
    var upToDate by mutableStateOf(false)
        private set
    /** 0f..1f while downloading, null when idle. */
    var progress by mutableStateOf<Float?>(null)
        private set
    var progressText by mutableStateOf("")
        private set
    var status by mutableStateOf<String?>(null)
        private set

    private var listening = false

    val hasUpdate: Boolean
        get() = (remote?.versionCode ?: 0) > BuildConfig.VERSION_CODE

    suspend fun check() {
        if (checking || progress != null) return
        checking = true
        status = "Vérification sur GitHub…"
        upToDate = false
        try {
            val json = withContext(Dispatchers.IO) {
                val url = URL("$REPO_RAW/version.json?t=${System.currentTimeMillis()}")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10_000
                    readTimeout = 10_000
                    setRequestProperty("Cache-Control", "no-cache")
                }
                val code = conn.responseCode
                if (code !in 200..299) error("HTTP $code")
                conn.inputStream.bufferedReader().use { it.readText() }
            }
            val o = JSONObject(json)
            val info = RemoteInfo(
                versionCode = o.getInt("versionCode"),
                versionName = o.optString("versionName", "v${o.getInt("versionCode")}"),
                watchVersion = o.optInt("watchVersion", 0),
                notes = o.optString("notes", ""),
                apkUrl = o.optString("apkUrl", "$REPO_RAW/cmf-hub.apk"),
            )
            remote = info
            if (info.versionCode > BuildConfig.VERSION_CODE) {
                upToDate = false
                status = "Nouvelle version disponible : ${info.versionName} (build ${info.versionCode})"
            } else {
                upToDate = true
                status = "Vous avez déjà la dernière version (${BuildConfig.VERSION_NAME}, build ${BuildConfig.VERSION_CODE})."
            }
        } catch (e: Exception) {
            status = "Échec de vérification : ${e.message}"
        } finally {
            checking = false
        }
    }

    suspend fun downloadAndInstall(context: Context) {
        val info = remote ?: return
        if (progress != null) return

        // Ensure Android allows this app to install APKs ("Autoriser cette source")
        if (!context.packageManager.canRequestPackageInstalls()) {
            status = "Autorisez « Installer des applis inconnues » pour CMF Hub, puis relancez la mise à jour."
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            return
        }

        progress = 0f
        progressText = "Connexion…"
        status = "Téléchargement de ${info.versionName}…"
        try {
            withContext(Dispatchers.IO) {
                val url = URL("${info.apkUrl}?t=${System.currentTimeMillis()}")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 60_000
                    instanceFollowRedirects = true
                }
                val code = conn.responseCode
                if (code !in 200..299) error("HTTP $code")
                val total = conn.contentLengthLong

                val installer = context.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                    .apply {
                        setAppPackageName(context.packageName)
                        if (total > 0) setSize(total)
                    }
                val sessionId = installer.createSession(params)
                installer.openSession(sessionId).use { session ->
                    session.openWrite("cmf-hub.apk", 0, if (total > 0) total else -1L).use { out ->
                        conn.inputStream.use { inp ->
                            val buf = ByteArray(64 * 1024)
                            var done = 0L
                            var lastUi = 0L
                            while (true) {
                                val n = inp.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                done += n
                                val now = System.currentTimeMillis()
                                if (now - lastUi >= 150) {
                                    lastUi = now
                                    if (total > 0) {
                                        val pct = (done.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                                        progress = pct
                                        progressText = "%.1f / %.1f Mo (%d%%)".format(
                                            done / 1_048_576.0,
                                            total / 1_048_576.0,
                                            (pct * 100).toInt(),
                                        )
                                    } else {
                                        progressText = "%.1f Mo téléchargés".format(done / 1_048_576.0)
                                    }
                                }
                            }
                        }
                        session.fsync(out)
                    }
                    progress = 1f
                    progressText = "Lancement de l'installation…"
                    listen(context)
                    val intent = Intent(ACTION_INSTALL).setPackage(context.packageName)
                    val flags = PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    val pi = PendingIntent.getBroadcast(context, sessionId, intent, flags)
                    session.commit(pi.intentSender)
                }
            }
            status = "Confirmez la mise à jour dans la fenêtre Android."
        } catch (e: Exception) {
            status = "Échec du téléchargement : ${e.message}"
        } finally {
            progress = null
            progressText = ""
        }
    }

    private fun listen(context: Context) {
        if (listening) return
        listening = true
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                    PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                        val confirm = if (Build.VERSION.SDK_INT >= 33) {
                            i.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            i.getParcelableExtra(Intent.EXTRA_INTENT)
                        }
                        confirm?.let { c.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    }
                    PackageInstaller.STATUS_SUCCESS -> status = "Mise à jour installée !"
                    PackageInstaller.STATUS_FAILURE_ABORTED -> status = "Mise à jour annulée."
                    else -> {
                        val m = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "Erreur d'installation"
                        status = "Échec installation : $m"
                    }
                }
            }
        }
        val f = IntentFilter(ACTION_INSTALL)
        if (Build.VERSION.SDK_INT >= 33) {
            context.applicationContext.registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.applicationContext.registerReceiver(receiver, f)
        }
    }
}
