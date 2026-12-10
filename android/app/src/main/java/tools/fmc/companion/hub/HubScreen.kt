package tools.fmc.companion.hub

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import tools.fmc.companion.AppModel
import tools.fmc.companion.kInstall
import tools.fmc.companion.wire.InstallError

/** CMF Hub's page: the install button for the watch module, then the phone-side settings of its three tabs. */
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
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(back) { Text("← Retour") }
        Text("CMF Hub", fontSize = 28.sp, fontWeight = FontWeight.Bold)
        Text("Musique sur le haut-parleur de la montre, dictaphone envoyé au téléphone et point d'accès, dans une seule app montre.")

        Button({
            scope.launch {
                progress = 0.0; msg = null
                try {
                    val pkg = ctx.assets.open("cmf-hub.wp2app").readBytes()
                    kInstall(ctx, model, pkg) { progress = it }
                    msg = "CMF Hub est installé sur la montre."
                    model.check()
                } catch (e: kotlinx.coroutines.CancellationException) { throw e
                } catch (_: InstallError.Busy) { msg = "Fermez l'app ouverte sur la montre (retour au cadran), puis réessayez."
                } catch (e: InstallError.NoFreeSlot) { msg = "Aucun emplacement libre sur la montre (${e.slots} pris). Supprimez une app."
                } catch (e: Exception) { msg = "Échec de l'envoi : ${e.message}" }
                finally { progress = null }
            }
        }, Modifier.fillMaxWidth().height(64.dp), enabled = progress == null && model.loader != null) {
            Text("Envoyer à la montre", fontSize = 20.sp, fontWeight = FontWeight.Bold)
        }
        progress?.let { LinearProgressIndicator({ it.toFloat() }, Modifier.fillMaxWidth()) }
        if (model.loader == null) Text("Connectez d'abord la montre dans l'onglet Montre (loader FMC requis).")
        msg?.let { Text(it) }

        HorizontalDivider()
        Text("Musique", fontWeight = FontWeight.Bold, fontSize = 18.sp)
        Text("La montre liste les morceaux de ce téléphone et les diffuse sur son haut-parleur (Bluetooth).")
        OutlinedButton({ audioPerm.launch(Manifest.permission.READ_MEDIA_AUDIO) }) { Text("Autoriser l'accès à la musique") }

        HorizontalDivider()
        Text("Dictaphone", fontWeight = FontWeight.Bold, fontSize = 18.sp)
        Text("Enregistrements dans Enregistrements/CMFWatch/.")
        Row { Switch(wav, { wav = it; prefs.edit().putBoolean("wav", it).apply() }); Spacer(Modifier.width(8.dp)); Text(if (wav) "Format WAV" else "Format M4A (AAC)") }
        HubService.lastSaved.value?.let { Text("Dernier : $it") }

        HorizontalDivider()
        Text("Point d'accès", fontWeight = FontWeight.Bold, fontSize = 18.sp)
        val snap by Hotspot.snapshot
        LaunchedEffect(Unit) { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Hotspot.refreshLocal(ctx) } }
        Text(if (snap.shizuku) "Shizuku actif : contrôle ON/OFF + stats + appareils."
        else if (Hotspot.shizukuInstalled()) "Shizuku détecté mais non autorisé : cliquez ci-dessous."
        else "Shizuku inactif : les stats (durée / Mo) marchent quand même, mais ON/OFF ouvrira une notification réglages.")
        Text("État : ${if (snap.on) "ACTIF (${snap.iface ?: "wifi"})" else "Inactif"} · ${snap.sharedKb / 1024} Mo · ${snap.clients.size} appareil(s)")
        if (snap.lastInfo.isNotEmpty()) Text(snap.lastInfo)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({ Hotspot.requestShizuku(); scope.launch(kotlinx.coroutines.Dispatchers.IO) { Hotspot.refreshLocal(ctx) } }) { Text("Autoriser Shizuku") }
            OutlinedButton({ scope.launch { Hotspot.toggle(ctx, 2); kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Hotspot.refreshLocal(ctx) } } }) { Text("Tester ON/OFF") }
        }
        OutlinedTextField(limMb, { limMb = it.filter(Char::isDigit); prefs.edit().putLong("limit_mb", limMb.toLongOrNull() ?: 0).apply() },
            label = { Text("Alerte à partir de (Mo, 0 = aucune)") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(limMin, { limMin = it.filter(Char::isDigit); prefs.edit().putLong("limit_min", limMin.toLongOrNull() ?: 0).apply() },
            label = { Text("… ou après (minutes, 0 = aucune)") }, modifier = Modifier.fillMaxWidth())
        Row { Switch(cutoff, { cutoff = it; prefs.edit().putBoolean("cutoff", it).apply() }); Spacer(Modifier.width(8.dp)); Text("Couper automatiquement au dépassement") }
    }
}
