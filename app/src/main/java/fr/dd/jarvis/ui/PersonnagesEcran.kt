package fr.dd.jarvis.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import fr.dd.jarvis.JarvisApp
import fr.dd.jarvis.ai.Personnages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Outils › Personnages : les personnages que tu as gardés (image, qui ils sont, origine), les designs proposés en attente
 * de ton choix, et de quoi en créer, les utiliser dans une vidéo ou les supprimer. Un personnage n'apparaît dans une
 * vidéo que si tu le demandes.
 */
@Composable
fun PersonnagesEcran(app: JarvisApp, onFermer: () -> Unit, onDemander: (String) -> Unit) {
    val ctx = LocalContext.current
    val accent = LocalAccent.current
    val portee = rememberCoroutineScope()
    var tour by remember { mutableStateOf(0) }
    var liste by remember { mutableStateOf<List<Personnages.Personnage>?>(null) }
    var propositions by remember { mutableStateOf<List<Personnages.Proposition>>(emptyList()) }
    var idee by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var aSupprimer by remember { mutableStateOf<Personnages.Personnage?>(null) }
    var pourVideo by remember { mutableStateOf<Personnages.Personnage?>(null) }
    var pourAvatar by remember { mutableStateOf<Personnages.Personnage?>(null) }
    var texteAvatar by remember { mutableStateOf("") }
    var avecSousTitres by remember { mutableStateOf(false) }
    var sujet by remember { mutableStateOf("") }
    var occupe by remember { mutableStateOf(false) }
    LaunchedEffect(tour) {
        val (l, p) = withContext(Dispatchers.IO) { Personnages.tous(app).sortedByDescending { it.creeLe } to Personnages.propositions(app) }
        liste = l; propositions = p
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp)) {
        Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("🧑‍🎨 PERSONNAGES", color = accent, fontSize = 16.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace,
                letterSpacing = 2.sp, modifier = Modifier.weight(1f))
            HudButton("Fermer", onClick = onFermer)
        }
        Text("Tes personnages gardés. Ils n'apparaissent dans une vidéo que si tu les nommes dans ta demande, avec toujours la même apparence. " +
            "« Avatar » : le personnage dit ton texte face caméra.",
            color = HudDim, fontSize = 12.sp)

        // Nouveau personnage : designs originaux au choix, ou personnage historique du domaine public.
        HudPanel(Modifier.fillMaxWidth().padding(top = 10.dp)) {
            HudTextField(idee, { idee = it }, Modifier.fillMaxWidth(), label = "Nouveau personnage",
                placeholder = "un duo de Gaulois drôles · une petite créature mascotte · Vercingétorix")
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HudButton("🎨 Proposer des designs", filled = true, enabled = idee.isNotBlank()) { onDemander("Propose-moi des personnages : ${idee.trim()}") }
                HudButton("🔎 Personnage historique", enabled = idee.isNotBlank()) { onDemander("Cherche le personnage ${idee.trim()} (domaine public)") }
                HudButton("↻") { tour++ }
            }
        }
        if (message.isNotBlank()) Text(message, color = HudText, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))

        // Designs proposés, pas encore gardés.
        if (propositions.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("En attente de ton choix (${propositions.size})", color = accent, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f))
                HudButton("🗑️ Aucune ne me plaît") {
                    portee.launch { withContext(Dispatchers.IO) { Personnages.effacerPropositions(app) }; message = "Propositions effacées."; tour++ }
                }
            }
            propositions.forEach { p ->
                HudPanel(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Vignette(File(p.image), Modifier.size(84.dp)) { ouvrirMedia(ctx, "jarvis-img", File(p.image).name) }
                        Column(Modifier.padding(start = 10.dp).weight(1f)) {
                            Text("${p.numero}. ${p.nom}", color = HudText, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            Text(p.resume, color = HudDim, fontSize = 12.sp)
                            HudButton("✅ Garder", Modifier.padding(top = 6.dp), filled = true, enabled = !occupe) {
                                occupe = true
                                portee.launch {
                                    message = withContext(Dispatchers.IO) {
                                        runCatching { "✅ « ${Personnages.choisir(app, p.numero).nom} » gardé." }.getOrElse { "❌ ${it.message}" }
                                    }
                                    occupe = false; tour++
                                }
                            }
                        }
                    }
                }
            }
        }

        Text("Gardés" + (liste?.let { " (${it.size})" } ?: ""), color = accent, fontSize = 13.sp, fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace, modifier = Modifier.padding(top = 14.dp, bottom = 6.dp))
        val l = liste
        when {
            l == null -> Text("Chargement…", color = HudDim, fontSize = 13.sp)
            l.isEmpty() -> Text("Aucun personnage gardé pour l'instant. Écris l'esprit voulu ci-dessus (ex. « un duo de Gaulois drôles et attachants ») " +
                "puis « Proposer des designs », ou dis-le à JARVIS.", color = HudDim, fontSize = 13.sp)
            else -> l.forEach { p ->
                HudPanel(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                    Row {
                        Vignette(File(p.image), Modifier.width(96.dp).height(128.dp)) { ouvrirMedia(ctx, "jarvis-img", Personnages.apercu(p)) }
                        Column(Modifier.padding(start = 10.dp).weight(1f)) {
                            Text(p.nom, color = HudText, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                            Text(when (p.origine) { "original" -> "✨ Original"; "domaine public" -> "🏛️ Domaine public"; else -> "🖼️ Ton image" } +
                                " · " + java.text.SimpleDateFormat("dd/MM/yyyy", java.util.Locale.FRENCH).format(java.util.Date(p.creeLe)),
                                color = accent, fontSize = 11.sp, modifier = Modifier.padding(top = 2.dp))
                            Text(p.resume.ifBlank { p.description }.take(220), color = HudDim, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                            if (p.credit.isNotBlank()) Text(p.credit.take(140), color = HudDim, fontSize = 10.sp, modifier = Modifier.padding(top = 2.dp))
                        }
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()).padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        HudChip("🎬 Vidéo avec ${p.nom}") { pourVideo = p; sujet = "" }
                        HudChip("🗣️ Avatar : lui faire dire…") { pourAvatar = p; texteAvatar = "" }
                        HudChip("🔍 Voir") { ouvrirMedia(ctx, "jarvis-img", Personnages.apercu(p)) }
                        HudChip("↗ Partager") { ouvrirMedia(ctx, "jarvis-img", Personnages.apercu(p), partager = true) }
                        HudChip("🗑️ Supprimer") { aSupprimer = p }
                    }
                }
            }
        }
        Spacer(Modifier.height(20.dp))
    }

    pourVideo?.let { p ->
        AlertDialog(
            onDismissRequest = { pourVideo = null },
            containerColor = Color(0xFF0B1424), titleContentColor = accent, textContentColor = HudText,
            title = { Text("🎬 Vidéo TikTok avec ${p.nom}") },
            text = { HudTextField(sujet, { sujet = it }, Modifier.fillMaxWidth(), label = "Sujet de la vidéo", placeholder = "le patriotisme français, avec le phénix tricolore", singleLine = false) },
            confirmButton = {
                TextButton({
                    pourVideo = null
                    onDemander("Fais une vidéo TikTok avec ${p.nom}" + (sujet.trim().takeIf { it.isNotBlank() }?.let { " : $it" } ?: ""))
                }) { Text("Lancer", color = accent) }
            },
            dismissButton = { TextButton({ pourVideo = null }) { Text("Annuler", color = HudDim) } }
        )
    }
    pourAvatar?.let { p ->
        AlertDialog(
            onDismissRequest = { pourAvatar = null },
            containerColor = Color(0xFF0B1424), titleContentColor = accent, textContentColor = HudText,
            title = { Text("🗣️ ${p.nom} dit…") },
            text = {
                Column {
                    HudTextField(texteAvatar, { texteAvatar = it }, Modifier.fillMaxWidth(), label = "Texte à dire, mot pour mot",
                        placeholder = "Salut à tous ! Aujourd'hui je vais vous raconter…", singleLine = false)
                    Text((if (avecSousTitres) "✅" else "⬜") + " Afficher les sous-titres", color = HudText, fontSize = 13.sp,
                        modifier = Modifier.padding(top = 8.dp).clickable { avecSousTitres = !avecSousTitres })
                    Text("Vidéo verticale : ${p.nom} face caméra, avec sa voix ; aucun texte à l'écran sauf si tu coches les sous-titres." +
                        if (p.voix.isNotBlank()) " Voix retenue : ${p.voix}." else " Tu peux préciser une voix dans le chat (« avec une voix grave »).",
                        color = HudDim, fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp))
                }
            },
            confirmButton = {
                TextButton({
                    pourAvatar = null
                    onDemander("Fais dire à ${p.nom}, en avatar face caméra" + (if (avecSousTitres) ", avec les sous-titres" else "") + " : « ${texteAvatar.trim()} »")
                }, enabled = texteAvatar.isNotBlank()) { Text("Créer la vidéo", color = accent) }
            },
            dismissButton = { TextButton({ pourAvatar = null }) { Text("Annuler", color = HudDim) } }
        )
    }
    aSupprimer?.let { p ->
        AlertDialog(
            onDismissRequest = { aSupprimer = null },
            containerColor = Color(0xFF0B1424), titleContentColor = accent, textContentColor = HudText,
            title = { Text("Supprimer ${p.nom} ?") },
            text = { Text("Son image et sa fiche (JARVIS/Personnages) seront effacées. Les vidéos déjà faites ne changent pas.") },
            confirmButton = {
                TextButton({
                    aSupprimer = null
                    portee.launch {
                        val ok = withContext(Dispatchers.IO) { runCatching { Personnages.supprimer(app, p.nom) }.getOrDefault(false) }
                        message = if (ok) "🗑️ « ${p.nom} » supprimé." else "❌ Suppression impossible."
                        tour++
                    }
                }) { Text("Supprimer", color = Color(0xFFFF6B6B)) }
            },
            dismissButton = { TextButton({ aSupprimer = null }) { Text("Annuler", color = HudDim) } }
        )
    }
}

/** Image d'un personnage, décodée hors du fil principal (réduite) ; toucher : l'ouvrir. */
@Composable
internal fun Vignette(f: File, modifier: Modifier, onClick: () -> Unit) {
    val accent = LocalAccent.current
    val image = produceState<ImageBitmap?>(null, f.path) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val bornes = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(f.absolutePath, bornes)
                var e = 1
                while (bornes.outWidth / (e * 2) >= 320) e *= 2
                BitmapFactory.decodeFile(f.absolutePath, BitmapFactory.Options().apply { inSampleSize = e })?.asImageBitmap()
            }.getOrNull()
        }
    }
    Box(modifier.clip(RoundedCornerShape(10.dp)).background(accent.copy(alpha = 0.08f)).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        image.value?.let { Image(it, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            ?: Text("🧑‍🎨", fontSize = 26.sp)
    }
}
