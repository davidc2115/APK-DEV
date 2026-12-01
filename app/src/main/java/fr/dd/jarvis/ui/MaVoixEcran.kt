package fr.dd.jarvis.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import fr.dd.jarvis.JarvisApp
import fr.dd.jarvis.ai.Chanson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Écran « Ma voix » : enregistrer ou importer ta voix pour les chansons, l'écouter, et lancer une chanson. */
@Composable
fun MaVoixEcran(app: JarvisApp, onFermer: () -> Unit, onDemander: (String) -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp)) {
        Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("🎤 MA VOIX · CHANSONS", color = LocalAccent.current, fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            HudButton("Fermer", onClick = onFermer)
        }
        MaVoixPanel(app, onDemander)
    }
}

/** Enregistrement / import / écoute de ta voix, et création d'une chanson (aussi dans Réglages › IA › Images & vidéo). */
@Composable
fun MaVoixPanel(app: JarvisApp, onDemander: ((String) -> Unit)? = null) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var duree by remember { mutableStateOf<Int?>(null) }
    var msg by remember { mutableStateOf("") }
    var enregistre by remember { mutableStateOf(Chanson.Micro.actif) }
    var niveau by remember { mutableFloatStateOf(0f) }
    var secondes by remember { mutableIntStateOf(0) }
    var occupe by remember { mutableStateOf(false) }
    var lecteur by remember { mutableStateOf<android.media.MediaPlayer?>(null) }
    var idee by remember { mutableStateOf("") }

    suspend fun relire() { duree = withContext(Dispatchers.IO) { Chanson.dureeVoix(ctx) } }
    LaunchedEffect(Unit) { relire() }
    LaunchedEffect(enregistre) {
        while (enregistre) {
            niveau = Chanson.Micro.niveau; secondes = Chanson.Micro.secondes
            if (!Chanson.Micro.actif) enregistre = false
            delay(100)
        }
    }
    DisposableEffect(Unit) { onDispose { lecteur?.release(); if (Chanson.Micro.actif) Chanson.Micro.arreter() } }

    fun demarrer() {
        msg = ""
        Chanson.Micro.demarrer(ctx, maxS = 30) { m -> scope.launch { msg = m; relire() } }
        enregistre = true
    }
    val micro = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) demarrer() else msg = "❌ Autorise le micro pour enregistrer ta voix." }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        occupe = true; msg = "⏳ Lecture du fichier…"
        scope.launch {
            msg = withContext(Dispatchers.IO) {
                runCatching {
                    val tmp = File(ctx.cacheDir, "voix_import").apply { delete() }
                    ctx.contentResolver.openInputStream(uri)?.use { i -> tmp.outputStream().use { i.copyTo(it) } }
                    Chanson.importerVoix(ctx, tmp).also { tmp.delete() }
                }.getOrElse { "❌ Import impossible : ${it.message}" }
            }
            relire(); occupe = false
        }
    }

    // La voix est conservée dans le stockage privé de JARVIS : l'export SAF la copie vers un emplacement choisi par l'utilisateur.
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        occupe = true; msg = "⏳ Export de ta voix…"
        scope.launch {
            msg = withContext(Dispatchers.IO) {
                runCatching {
                    val source = Chanson.voix(ctx)
                    check(source.isFile && source.length() > 1_000) { "Aucun enregistrement vocal à exporter." }
                    val sortie = ctx.contentResolver.openOutputStream(uri, "wt")
                        ?: error("Impossible d'ouvrir le fichier de destination.")
                    sortie.use { out -> source.inputStream().use { input -> input.copyTo(out) } }
                    "✅ Ta voix a été exportée en WAV. Tu peux maintenant la retrouver dans Fichiers et la partager."
                }.getOrElse { "❌ Export impossible : ${it.message}" }
            }
            occupe = false
        }
    }

    HudPanel(Modifier.fillMaxWidth(), title = "🎤 Ta voix pour tes chansons") {
        Text("JARVIS compose une chanson puis convertit la voix du chanteur avec ton timbre. Pour une ressemblance nettement meilleure, " +
            "enregistre 20 à 30 s en CHANTANT seul, avec plusieurs notes (grave et aiguë), en articulant, au calme et près du micro, sans musique derrière. " +
            "Un extrait parlé fonctionne comme référence, mais reproduit moins bien ta voix chantée. Tu peux aussi importer une vidéo ou un audio où tu chantes.",
            color = HudDim, fontSize = 12.sp)
        Spacer(Modifier.height(8.dp))
        Text(duree?.let { "✅ Voix enregistrée : $it s" } ?: "Aucune voix enregistrée pour l'instant.", color = HudText, fontSize = 13.sp)
        if (enregistre) {
            Spacer(Modifier.height(8.dp))
            Text("🔴 J'enregistre… $secondes s / 30 s", color = HudText, fontSize = 13.sp)
            Box(Modifier.fillMaxWidth().height(8.dp).clip(HudShapeSmall).background(LocalAccent.current.copy(alpha = 0.15f))) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(niveau.coerceIn(0.02f, 1f)).background(LocalAccent.current))
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (enregistre) HudButton("■ Arrêter", filled = true) { Chanson.Micro.arreter() }
            else HudButton("● Enregistrer", filled = true, enabled = !occupe) {
                if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) demarrer()
                else micro.launch(Manifest.permission.RECORD_AUDIO)
            }
            HudButton(if (lecteur != null) "■ Stop" else "▶ Écouter", enabled = duree != null && !enregistre) {
                lecteur?.let { it.release(); lecteur = null } ?: runCatching {
                    lecteur = android.media.MediaPlayer().apply {
                        setDataSource(Chanson.voix(ctx).absolutePath); prepare(); start()
                        setOnCompletionListener { p -> p.release(); lecteur = null }
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HudButton("📁 Importer (audio / vidéo)", enabled = !enregistre && !occupe) { importer.launch(arrayOf("audio/*", "video/*")) }
            HudButton("⬇ Exporter ma voix", enabled = duree != null && !enregistre && !occupe) {
                exporter.launch("jarvis-ma-voix.wav")
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HudButton("🗑 Supprimer ma voix", enabled = duree != null && !enregistre && !occupe) { Chanson.voix(ctx).delete(); duree = null; msg = "Voix supprimée." }
        }
        if (msg.isNotBlank()) { Spacer(Modifier.height(8.dp)); Text(msg, color = HudText, fontSize = 12.sp) }
    }
    if (onDemander != null) {
        Spacer(Modifier.height(10.dp))
        HudPanel(Modifier.fillMaxWidth(), title = "🎵 Créer une chanson avec ta voix") {
            Text("Thème, style, ambiance… (ex. « rock énergique sur mes vacances à la mer », « ballade piano pour l'anniversaire de ma fille »).", color = HudDim, fontSize = 12.sp)
            Spacer(Modifier.height(6.dp))
            HudTextField(idee, { idee = it }, Modifier.fillMaxWidth(), label = "Ta chanson", singleLine = false)
            Spacer(Modifier.height(8.dp))
            HudButton("Créer ma chanson", Modifier.fillMaxWidth(), filled = true, enabled = idee.isNotBlank() && duree != null) {
                onDemander("Crée une chanson avec ma voix : ${idee.trim()}")
            }
        }
    }
}

