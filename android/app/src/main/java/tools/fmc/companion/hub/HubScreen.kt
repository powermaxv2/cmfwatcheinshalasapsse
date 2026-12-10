package tools.fmc.companion.hub

import android.Manifest
import android.content.Intent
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tools.fmc.companion.AppModel
import tools.fmc.companion.RpcService
import tools.fmc.companion.kInstall
import tools.fmc.companion.wire.InstallError

/** CMF Hub's page: live BLE link status, watch installer, and phone-side settings for all 3 tabs. */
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
    val audioPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        model.switchServices(true)
    }

    val link by HubLink.state
    val snap by Hotspot.snapshot

    // Auto-start RpcService when entering HubScreen if Bluetooth is already granted, and poll local hotspot state every 2s.
    LaunchedEffect(Unit) {
        if (!model.services) model.switchServices(true) else RpcService.start(ctx)
        while (true) {
            withContext(Dispatchers.IO) { Hotspot.refreshLocal(ctx) }
            delay(2000)
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TextButton(back) { Text("← Retour") }
        Text("CMF Hub", fontSize = 28.sp, fontWeight = FontWeight.Bold)

        // ---- Live BLE Watch Link Status Card (crucial!) ----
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
                    Text(
                        "Sans cette liaison active, la montre ne peut ni lire les stats, ni lancer le hotspot, ni lister la musique.",
                        fontSize = 13.sp,
                    )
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
                    msg = "CMF Hub v4 installé sur la montre ! Liaison réactivée."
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
            Text("Envoyer à la montre (v4)", fontSize = 19.sp, fontWeight = FontWeight.Bold)
        }
        progress?.let { LinearProgressIndicator({ it.toFloat() }, Modifier.fillMaxWidth()) }
        if (model.loader == null) Text("Connectez d'abord la montre dans l'onglet Montre (loader FMC requis).")
        msg?.let { Text(it, fontWeight = FontWeight.Medium) }

        HorizontalDivider()

        // ---- Hotspot Section ----
        Text("Point d'accès", fontWeight = FontWeight.Bold, fontSize = 18.sp)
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
                snap.a11y -> "✓ Accessibilité active : ON/OFF depuis la montre prêt (sans root, sans PC)."
                snap.shizuku -> "✓ Shizuku actif (recommandé : activez aussi l'Accessibilité car Shizuku Wi-Fi coupe parfois avec le hotspot)."
                else -> "Pour que le bouton 'Lancer' de la montre active/coupe le partage, activez le service d'Accessibilité CMF Hub ci-dessous :"
            },
        )
        if (snap.lastInfo.isNotEmpty()) Text("Dernière action : ${snap.lastInfo}", fontSize = 13.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({
                runCatching { ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }) { Text(if (snap.a11y) "Accessibilité ✓" else "Activer Accessibilité") }
            OutlinedButton({
                scope.launch {
                    Hotspot.toggle(ctx, 2)
                    withContext(Dispatchers.IO) { Hotspot.refreshLocal(ctx) }
                }
            }) { Text("Tester ON/OFF") }
        }
        OutlinedButton({ Hotspot.requestShizuku() }) {
            Text(if (snap.shizuku) "Shizuku autorisé ✓" else "Autoriser Shizuku (optionnel)")
        }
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

        // ---- Music Section ----
        Text("Musique (haut-parleur montre)", fontWeight = FontWeight.Bold, fontSize = 18.sp)
        OutlinedButton({ audioPerm.launch(Manifest.permission.READ_MEDIA_AUDIO) }) { Text("Autoriser l'accès à la musique") }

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
