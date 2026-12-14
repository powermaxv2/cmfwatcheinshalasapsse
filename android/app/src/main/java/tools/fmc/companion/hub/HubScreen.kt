package tools.fmc.companion.hub

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tools.fmc.companion.AppModel
import tools.fmc.companion.BuildConfig
import tools.fmc.companion.RpcService
import tools.fmc.companion.kInstall
import tools.fmc.companion.wire.InstallError

/** CMF Hub's page: self-updater, live BLE link status, watch installer, Phone Remote (#1), Hotspot + QR (#2), Audio Capture (#3). */
@Composable
fun HubScreen(model: AppModel, back: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { ctx.getSharedPreferences("hub", 0) }
    var progress by remember { mutableStateOf<Double?>(null) }
    var msg by remember { mutableStateOf<String?>(null) }
    var wav by remember { mutableStateOf(prefs.getBoolean("wav", false)) }
    var cutoff by remember { mutableStateOf(prefs.getBoolean("cutoff", false)) }
    var limMb by remember { mutableStateOf(prefs.getLong("limit_mb", 0).toString()) }
    var limMin by remember { mutableStateOf(prefs.getLong("limit_min", 0).toString()) }
    var manualSsid by remember { mutableStateOf(prefs.getString("hs_ssid", "") ?: "") }
    var manualPass by remember { mutableStateOf(prefs.getString("hs_pass", "") ?: "") }
    var autoSsid by remember { mutableStateOf(prefs.getString("hs_auto_ssid", "") ?: "") }

    val audioPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        model.switchServices(true)
    }
    val captureLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val data = res.data
        if (res.resultCode == Activity.RESULT_OK && data != null) {
            HubCaptureService.start(ctx, res.resultCode, data)
        } else {
            HubCaptureService.status.value = "Capture audio annulée"
        }
    }
    val micForCapture = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            val mpm = ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            captureLauncher.launch(mpm.createScreenCaptureIntent())
        } else {
            HubCaptureService.status.value = "Permission micro requise par Android pour capturer le son système"
        }
    }

    val link by HubLink.state
    val snap by Hotspot.snapshot
    val phone by PhoneRemote.snapshot
    val capActive by HubCaptureService.active
    val capStatus by HubCaptureService.status

    LaunchedEffect(Unit) {
        if (!model.services) model.switchServices(true) else RpcService.start(ctx)
        PhoneRemote.register(ctx)
        withContext(Dispatchers.IO) {
            Hotspot.resolveWifiCreds(ctx)?.let { autoSsid = it.ssid }
        }
        while (true) {
            withContext(Dispatchers.IO) {
                Hotspot.refreshLocal(ctx)
                PhoneRemote.refresh(ctx)
            }
            delay(2000)
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TextButton(back) { Text("← Retour") }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("CMF Hub", fontSize = 28.sp, fontWeight = FontWeight.Bold)
            OutlinedButton({ scope.launch { HubUpdater.check() } }, enabled = !HubUpdater.checking && HubUpdater.progress == null) {
                Text(if (HubUpdater.hasUpdate) "MAJ dispo !" else "Vérifier MAJ")
            }
        }

        // ---- Self-Update Card ----
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Mise à jour · v${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})", fontWeight = FontWeight.Bold)
                HubUpdater.status?.let { Text(it, fontSize = 13.sp) }
                HubUpdater.remote?.takeIf { it.notes.isNotEmpty() && HubUpdater.hasUpdate }?.let {
                    Text(it.notes, fontSize = 13.sp, color = Color(0xFF1565C0))
                }
                HubUpdater.progress?.let { p ->
                    LinearProgressIndicator({ p }, Modifier.fillMaxWidth())
                    if (HubUpdater.progressText.isNotEmpty()) Text(HubUpdater.progressText, fontSize = 12.sp)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        { scope.launch { HubUpdater.check() } },
                        enabled = !HubUpdater.checking && HubUpdater.progress == null,
                    ) { Text(if (HubUpdater.checking) "Vérification…" else "Vérifier les mises à jour") }
                    if (HubUpdater.hasUpdate) {
                        Button(
                            { scope.launch { HubUpdater.downloadAndInstall(ctx) } },
                            enabled = HubUpdater.progress == null,
                        ) { Text("Installer la MAJ") }
                    }
                }
            }
        }

        // ---- Live BLE Watch Link Status Card ----
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    if (link.bleConnected) "● Liaison montre : CONNECTÉE"
                    else if (link.serviceRunning) "● Liaison montre : ${link.status}"
                    else "● Liaison montre : ÉTEINTE",
                    fontWeight = FontWeight.Bold,
                    color = if (link.bleConnected) Color(0xFF2E7D32) else Color(0xFFD32F2F),
                )
                Text("Messages reçus de la montre : ${link.rxCount}" + if (link.lastEvent.isNotEmpty()) " (${link.lastEvent})" else "")
                if (!link.bleConnected) {
                    OutlinedButton({ notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS); RpcService.start(ctx) }) {
                        Text("Activer / Reconnecter la liaison")
                    }
                }
            }
        }

        // ---- Install Watch App Button ----
        Button({
            scope.launch {
                progress = 0.0; msg = null
                try {
                    val pkg = ctx.assets.open("cmf-hub.wp2app").readBytes()
                    kInstall(ctx, model, pkg) { progress = it }
                    msg = "CMF Hub v8 installé sur la montre ! Liaison réactivée."
                    model.switchServices(true)
                    model.check()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: InstallError.Busy) {
                    msg = "Fermez l'app ouverte sur la montre (retour au cadran), puis réessayez."
                } catch (e: InstallError.NoFreeSlot) {
                    msg = "Aucun emplacement libre sur la montre (${e.slots} pris). Supprimez une app."
                } catch (e: Exception) {
                    msg = "Échec de l'envoi : ${e.message}"
                } finally {
                    progress = null
                }
            }
        }, Modifier.fillMaxWidth().height(60.dp), enabled = progress == null && model.loader != null) {
            Text("Envoyer à la montre (v8)", fontSize = 19.sp, fontWeight = FontWeight.Bold)
        }
        progress?.let { LinearProgressIndicator({ it.toFloat() }, Modifier.fillMaxWidth()) }
        if (model.loader == null) Text("Connectez d'abord la montre dans l'onglet Montre (loader FMC requis).")
        msg?.let { Text(it, fontWeight = FontWeight.Medium) }

        HorizontalDivider()

        // ---- #1 Phone Remote Section (PRIORITY) ----
        Text("Télécommande Téléphone", fontWeight = FontWeight.Bold, fontSize = 18.sp)
        val ringerTxt = when (phone.ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> "Silence"
            AudioManager.RINGER_MODE_VIBRATE -> "Vibreur"
            else -> "Sonnerie"
        }
        Text(
            "Batterie : ${phone.level}%${if (phone.charging) " ⚡" else ""} (${phone.tempDeciC / 10.0}°C) · Torche ${if (phone.torchOn) "ON" else "OFF"} · $ringerTxt${if (phone.dndOn) " · DND" else ""}",
            fontWeight = FontWeight.Medium,
        )
        Text("Alerte vibration/notif à la charge :", fontSize = 13.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(0 to "Off", 80 to "80%", 85 to "85%", 90 to "90%", 100 to "100%").forEach { (pct, label) ->
                FilterChip(
                    selected = phone.alertPct == pct,
                    onClick = { PhoneRemote.setAlertPct(ctx, pct) },
                    label = { Text(label) },
                )
            }
        }
        if (phone.lastInfo.isNotEmpty()) Text("Dernière action : ${phone.lastInfo}", fontSize = 13.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({
                runCatching { ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }) { Text(if (phone.dndAccess) "Accès DND ✓" else "Autoriser DND") }
            OutlinedButton({
                scope.launch { PhoneRemote.perform(ctx, Hub.ACT_RING_LOUD) }
            }) { Text(if (phone.ringing) "Arrêter sonnerie" else "Tester sonnerie") }
        }

        HorizontalDivider()

        // ---- #2 Hotspot + Wi-Fi QR Code Section ----
        Text("Point d'accès & QR Code Wi-Fi", fontWeight = FontWeight.Bold, fontSize = 18.sp)
        Text(
            "État actuel : " + if (snap.on) {
                "ACTIF (${snap.iface ?: "wifi"}) · ${snap.durSec}s · ${snap.sharedKb / 1024} Mo (${snap.counterSrc}) · ${snap.clients.size} appareil(s)"
            } else {
                "Inactif"
            },
            fontWeight = FontWeight.Medium,
        )
        Text(
            when {
                snap.shizuku -> "✓ Shizuku actif : ON/OFF silencieux écran éteint + verrouillage + lecture auto du QR Wi-Fi."
                snap.writeSettings -> "✓ Paramètres système autorisés (ajoutez Shizuku si Android 13+ refuse le code 14)."
                else -> "Autorisez « Modifier les paramètres système » + Shizuku pour le contrôle silencieux en veille :"
            },
        )
        if (snap.lastInfo.isNotEmpty()) Text("Résultat : ${snap.lastInfo}", fontSize = 13.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({
                runCatching {
                    ctx.startActivity(
                        Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${ctx.packageName}"))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
            }) { Text(if (snap.writeSettings) "Param. système ✓" else "Param. système") }
            Button({
                Hotspot.requestShizuku()
                scope.launch(Dispatchers.IO) { Hotspot.refreshLocal(ctx) }
            }) { Text(if (snap.shizuku) "Shizuku ✓" else "Autoriser Shizuku") }
        }
        OutlinedButton({
            scope.launch {
                Hotspot.toggle(ctx, 2)
                withContext(Dispatchers.IO) { Hotspot.refreshLocal(ctx) }
            }
        }) { Text("Tester ON/OFF (silencieux)") }

        Text(
            if (autoSsid.isNotEmpty()) "QR Code Wi-Fi détecté auto : $autoSsid (champs ci-dessous en secours)"
            else "QR Code Wi-Fi (si la lecture auto Shizuku est bloquée par le téléphone) :",
            fontSize = 13.sp,
        )
        OutlinedTextField(
            manualSsid,
            { manualSsid = it; prefs.edit().putString("hs_ssid", it).apply() },
            label = { Text("Nom du Wi-Fi Hotspot (SSID)") },
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            manualPass,
            { manualPass = it; prefs.edit().putString("hs_pass", it).apply() },
            label = { Text("Mot de passe Hotspot") },
            modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
            limMb,
            { limMb = it.filter(Char::isDigit); prefs.edit().putLong("limit_mb", limMb.toLongOrNull() ?: 0).apply() },
            label = { Text("Alerte à partir de (Mo, 0 = aucune)") },
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            limMin,
            { limMin = it.filter(Char::isDigit); prefs.edit().putLong("limit_min", limMin.toLongOrNull() ?: 0).apply() },
            label = { Text("… ou après (minutes, 0 = aucune)") },
            modifier = Modifier.fillMaxWidth(),
        )
        Row {
            Switch(cutoff, { cutoff = it; prefs.edit().putBoolean("cutoff", it).apply() })
            Spacer(Modifier.width(8.dp))
            Text("Couper automatiquement au dépassement")
        }

        HorizontalDivider()

        // ---- #3 Music & Live Phone Audio Capture Section ----
        Text("Musique & Son du téléphone", fontWeight = FontWeight.Bold, fontSize = 18.sp)
        Text("Diffusez Spotify, YouTube ou les fichiers locaux directement sur le haut-parleur de la montre.", fontSize = 13.sp)
        if (capStatus.isNotEmpty()) Text(capStatus, fontSize = 13.sp, color = Color(0xFF1565C0))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({
                if (capActive) {
                    HubCaptureService.stop(ctx)
                } else if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    val mpm = ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    captureLauncher.launch(mpm.createScreenCaptureIntent())
                } else {
                    micForCapture.launch(Manifest.permission.RECORD_AUDIO)
                }
            }) { Text(if (capActive) "Arrêter la diffusion" else "Diffuser le son du tel") }
            OutlinedButton({ audioPerm.launch(Manifest.permission.READ_MEDIA_AUDIO) }) { Text("Fichiers locaux") }
        }

        HorizontalDivider()

        // ---- Recorder Section ----
        Text("Dictaphone", fontWeight = FontWeight.Bold, fontSize = 18.sp)
        Text("Enregistré dans Enregistrements/CMFWatch/.")
        Row {
            Switch(wav, { wav = it; prefs.edit().putBoolean("wav", it).apply() })
            Spacer(Modifier.width(8.dp))
            Text(if (wav) "Format WAV" else "Format M4A (AAC)")
        }
        HubService.lastSaved.value?.let { Text("Dernier : $it") }
    }
}
