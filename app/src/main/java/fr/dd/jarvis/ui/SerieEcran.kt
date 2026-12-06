package fr.dd.jarvis.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import fr.dd.jarvis.JarvisApp
import fr.dd.jarvis.ai.Serie
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Plus › Séries : l'espace des séries en épisodes façon fruit story. La série en cours (bible, méta-prompt à copier,
 * personnages verrouillés, épisodes à regarder, épisode suivant ou final), et de quoi en créer une nouvelle une fois
 * la précédente terminée — avec de nouveaux personnages ou en reprenant ceux d'une ancienne série.
 */
@Composable
fun SerieEcran(app: JarvisApp, onFermer: () -> Unit, onDemander: (String) -> Unit) {
    val ctx = LocalContext.current
    val accent = LocalAccent.current
    val presse = LocalClipboardManager.current
    var tour by remember { mutableStateOf(0) }
    var series by remember { mutableStateOf<List<Serie.Bible>?>(null) }
    var idee by remember { mutableStateOf("") }
    var nbEpisodes by remember { mutableStateOf(5) }
    var duree by remember { mutableStateOf(50) }
    var sousTitres by remember { mutableStateOf(false) }
    var scenesLongues by remember { mutableStateOf(false) }
    var repris by remember { mutableStateOf(setOf<String>()) }
    var consigne by remember { mutableStateOf("") }
    var voirMeta by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var aChanger by remember { mutableStateOf<Serie.Membre?>(null) }
    var changement by remember { mutableStateOf("") }
    var abandon by remember { mutableStateOf(false) }
    var ouverte by remember { mutableStateOf("") }
    var aSupprimer by remember { mutableStateOf<Serie.Bible?>(null) }
    val portee = androidx.compose.runtime.rememberCoroutineScope()
    LaunchedEffect(tour) { series = withContext(Dispatchers.IO) { Serie.toutes(app) } }
    // Une bible ou un épisode en préparation : l'écran se met à jour tout seul.
    LaunchedEffect(Unit) {
        while (true) {
            delay(8_000)
            if (Serie.enCours() || series?.any { b -> b.episodes.any { it.etat == "montage" } } == true) tour++
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp)) {
        Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("🍓 SÉRIES", color = accent, fontSize = 16.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace,
                letterSpacing = 2.sp, modifier = Modifier.weight(1f))
            HudButton("🎬 Plans") {
                runCatching { ctx.startActivity(android.content.Intent(ctx, fr.dd.jarvis.MainActivity::class.java).putExtra("terrain", "plans")
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            Spacer(Modifier.width(6.dp))
            HudButton("↻") { tour++ }
            Spacer(Modifier.width(6.dp))
            HudButton("Fermer", onClick = onFermer)
        }
        Text("Séries en épisodes façon fruit story. La bible (méta-prompt) fixe le style, les décors, l'apparence et la voix de chaque personnage : " +
            "ils restent identiques jusqu'au dernier épisode. Une fois la série terminée, tu peux en créer une autre avec de nouveaux personnages.",
            color = HudDim, fontSize = 12.sp)
        if (message.isNotBlank()) Text(message, color = HudText, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
        if (Serie.enCours()) Text("⏳ Préparation en cours… (résultat dans le chat)", color = accent, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))

        val l = series
        val active = l?.firstOrNull { it.active }
        when {
            l == null -> Text("Chargement…", color = HudDim, fontSize = 13.sp, modifier = Modifier.padding(top = 12.dp))
            active != null -> {
                // ---------------------------------------------------------------- série en cours
                HudPanel(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                    Text(active.titre, color = HudText, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Text(if (active.verrouillee) "🔒 En cours — distribution verrouillée jusqu'au final" else "🎭 Casting — personnages encore modifiables avant l'épisode 1",
                        color = accent, fontSize = 11.sp, modifier = Modifier.padding(top = 2.dp))
                    Text(active.pitch, color = HudDim, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                    Row(Modifier.horizontalScroll(rememberScrollState()).padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        HudChip(if (active.scenesLongues) "🎬 Scènes de 10 s : oui" else "🎬 Scènes de 10 s : non", selected = active.scenesLongues) {
                            message = Serie.definirScenesLongues(app, !active.scenesLongues); tour++
                        }
                        HudChip("📋 Copier le méta-prompt") { presse.setText(AnnotatedString(Serie.metaPrompt(active))); message = "📋 Méta-prompt copié." }
                        HudChip(if (voirMeta) "Masquer" else "👁️ Voir le méta-prompt") { voirMeta = !voirMeta }
                    }
                    if (voirMeta) Text(Serie.metaPrompt(active), color = HudDim, fontSize = 10.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(top = 6.dp))
                }
                Titre("Personnages (${active.membres.size})")
                active.membres.forEach { m ->
                    HudPanel(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                        Row {
                            Vignette(File(m.image), Modifier.width(84.dp).height(130.dp)) {
                                if (File(m.image).isFile) ouvrirMedia(ctx, "jarvis-img", Serie.apercu(active, m))
                            }
                            Column(Modifier.padding(start = 10.dp).weight(1f)) {
                                Text(m.nom + (if (m.espece.isNotBlank()) " · ${m.espece}" else ""), color = HudText, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                Text("${m.role} · voix ${m.voix}", color = accent, fontSize = 11.sp, modifier = Modifier.padding(top = 2.dp))
                                Text(m.caractere, color = HudDim, fontSize = 12.sp, modifier = Modifier.padding(top = 2.dp))
                                Text(m.meta, color = HudDim, fontSize = 10.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(top = 4.dp))
                                if (!active.verrouillee) HudChip("✏️ Changer son apparence") { aChanger = m; changement = "" }
                            }
                        }
                    }
                }
                Titre("Épisodes (${active.episodes.size}/${active.total})")
                EpisodesListe(active, onVoir = { ouvrirMedia(ctx, "jarvis-video-ia", it) }, onRefaire = { onDemander("Refais l'épisode $it de ma série « ${active.titre} »") })
                active.arc.drop(active.episodes.size).takeIf { it.isNotEmpty() }?.let { reste ->
                    Text("À venir : " + reste.mapIndexed { i, s -> "${active.episodes.size + i + 1}. ${s.take(90)}" }.joinToString("  ·  "),
                        color = HudDim, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
                }
                HudPanel(Modifier.fillMaxWidth().padding(top = 10.dp)) {
                    val final = active.prochain >= active.total
                    HudTextField(consigne, { consigne = it }, Modifier.fillMaxWidth(), label = "Pour cet épisode (optionnel)",
                        placeholder = "Fraisette découvre le message de la pêche…", singleLine = false)
                    Row(Modifier.horizontalScroll(rememberScrollState()).padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        HudButton(if (final) "🏁 Épisode ${active.prochain} (final)" else "▶ Épisode ${active.prochain}", filled = true, enabled = !Serie.enCours()) {
                            onDemander((if (final) "Lance l'épisode final de ma série « ${active.titre} »" else "Lance l'épisode ${active.prochain} de ma série « ${active.titre} »") +
                                consigne.trim().takeIf { it.isNotBlank() }?.let { " : $it" }.orEmpty())
                            consigne = ""
                        }
                        if (!final) HudButton("🏁 Conclure maintenant", enabled = !Serie.enCours()) {
                            onDemander("Lance l'épisode final de ma série « ${active.titre} »" + consigne.trim().takeIf { it.isNotBlank() }?.let { " : $it" }.orEmpty()); consigne = ""
                        }
                        HudButton("⏹ Abandonner") { abandon = true }
                        HudButton("🗑️ Supprimer") { aSupprimer = active }
                    }
                }
            }
            else -> {
                // ---------------------------------------------------------------- nouvelle série
                HudPanel(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                    HudTextField(idee, { idee = it }, Modifier.fillMaxWidth(), label = "Nouvelle série",
                        placeholder = "une fraise découvre que son mari banane la trompe avec sa meilleure amie la pêche", singleLine = false)
                    Text("Épisodes", color = HudDim, fontSize = 11.sp, modifier = Modifier.padding(top = 8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { listOf(3, 5, 8).forEach { n -> HudChip("$n", selected = nbEpisodes == n) { nbEpisodes = n } } }
                    Text("Durée d'un épisode", color = HudDim, fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { listOf(10, 30, 50, 75).forEach { s -> HudChip("$s s", selected = duree == s) { duree = s } } }
                    Text((if (sousTitres) "✅" else "⬜") + " Sous-titres", color = HudText, fontSize = 13.sp,
                        modifier = Modifier.padding(top = 8.dp).clickable { sousTitres = !sousTitres })
                    Text((if (scenesLongues) "✅" else "⬜") + " Scènes de 10 s (plans continus, animés sur toute leur durée)", color = HudText, fontSize = 13.sp,
                        modifier = Modifier.padding(top = 6.dp).clickable { scenesLongues = !scenesLongues })
                    val anciens = l.filter { !it.active }.flatMap { it.membres }.distinctBy { it.nom.lowercase() }
                    if (anciens.isNotEmpty()) {
                        Text("Reprendre des personnages d'une série terminée (facultatif)", color = HudDim, fontSize = 11.sp, modifier = Modifier.padding(top = 8.dp))
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            anciens.forEach { m -> HudChip(m.nom, selected = m.nom in repris) { repris = if (m.nom in repris) repris - m.nom else repris + m.nom } }
                        }
                    }
                    HudButton("✨ Créer la bible et les personnages", Modifier.padding(top = 10.dp), filled = true, enabled = idee.isNotBlank() && !Serie.enCours()) {
                        onDemander("Crée une fruit story : ${idee.trim()} — en $nbEpisodes épisodes de $duree s" +
                            (if (repris.isNotEmpty()) ", avec ${repris.joinToString(" et ")}" else "") + (if (sousTitres) ", avec sous-titres" else "") +
                            (if (scenesLongues) ", avec des scènes de 10 secondes" else ""))
                        idee = ""; repris = emptySet()
                    }
                }
            }
        }

        // ---------------------------------------------------------------- séries passées
        val passees = l.orEmpty().filter { !it.active }
        if (passees.isNotEmpty()) {
            Titre("Séries terminées (${passees.size})")
            passees.forEach { b ->
                HudPanel(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                    Text(b.titre, color = HudText, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clickable { ouverte = if (ouverte == b.id) "" else b.id })
                    Text((if (b.statut == Serie.TERMINEE) "🏁 Terminée" else "⏹ Mise de côté") + " · ${b.episodes.size} épisode${if (b.episodes.size > 1) "s" else ""} · " +
                        b.membres.joinToString { it.nom }, color = HudDim, fontSize = 11.sp)
                    if (ouverte == b.id) {
                        EpisodesListe(b, onVoir = { ouvrirMedia(ctx, "jarvis-video-ia", it) }, onRefaire = null)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            HudChip("📋 Copier son méta-prompt") { presse.setText(AnnotatedString(Serie.metaPrompt(b))); message = "📋 Méta-prompt de « ${b.titre} » copié." }
                            HudChip("🗑️ Supprimer") { aSupprimer = b }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(20.dp))
    }

    aChanger?.let { m ->
        AlertDialog(
            onDismissRequest = { aChanger = null },
            containerColor = Color(0xFF0B1424), titleContentColor = accent, textContentColor = HudText,
            title = { Text("✏️ Changer ${m.nom}") },
            text = { HudTextField(changement, { changement = it }, Modifier.fillMaxWidth(), label = "Ce qui change", placeholder = "une robe rouge à paillettes, des lunettes de soleil", singleLine = false) },
            confirmButton = { TextButton({ aChanger = null; onDemander("Change ${m.nom} : ${changement.trim()}") }, enabled = changement.isNotBlank()) { Text("Redessiner", color = accent) } },
            dismissButton = { TextButton({ aChanger = null }) { Text("Annuler", color = HudDim) } }
        )
    }
    aSupprimer?.let { b ->
        AlertDialog(
            onDismissRequest = { aSupprimer = null },
            containerColor = Color(0xFF0B1424), titleContentColor = accent, textContentColor = HudText,
            title = { Text("Supprimer « ${b.titre} » ?") },
            text = { Text("La série est effacée complètement : bible, personnages, décors et épisodes. Les vidéos déjà montées restent dans ta galerie.") },
            confirmButton = { TextButton({
                aSupprimer = null
                portee.launch { message = withContext(Dispatchers.IO) { Serie.supprimer(app, b.id) }; ouverte = ""; tour++ }
            }) { Text("Supprimer", color = Color(0xFFFF6B6B)) } },
            dismissButton = { TextButton({ aSupprimer = null }) { Text("Annuler", color = HudDim) } }
        )
    }
    if (abandon) AlertDialog(
        onDismissRequest = { abandon = false },
        containerColor = Color(0xFF0B1424), titleContentColor = accent, textContentColor = HudText,
        title = { Text("Abandonner la série ?") },
        text = { Text("Elle s'arrête sans épisode final ; ses épisodes restent ici. Tu pourras créer une nouvelle série (et reprendre ces personnages si tu veux).") },
        confirmButton = { TextButton({ abandon = false; onDemander("Abandonne la série") }) { Text("Abandonner", color = Color(0xFFFF6B6B)) } },
        dismissButton = { TextButton({ abandon = false }) { Text("Annuler", color = HudDim) } }
    )
}

@Composable
private fun Titre(texte: String) {
    Text(texte, color = LocalAccent.current, fontSize = 13.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace,
        modifier = Modifier.padding(top = 14.dp, bottom = 6.dp))
}

/** Les épisodes d'une série : titre, résumé, vidéo à regarder ou à refaire. */
@Composable
private fun EpisodesListe(b: Serie.Bible, onVoir: (String) -> Unit, onRefaire: ((Int) -> Unit)?) {
    if (b.episodes.isEmpty()) { Text("Aucun épisode pour l'instant.", color = HudDim, fontSize = 12.sp); return }
    b.episodes.sortedBy { it.numero }.forEach { e ->
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            Text("${e.numero}. ${e.titre}${if (e.finale) " (final)" else ""}", color = HudText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text(e.resume, color = HudDim, fontSize = 11.sp)
            Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                when {
                    e.video.isNotBlank() -> HudChip("▶ Regarder") { onVoir(e.video) }
                    e.etat == "echec" -> Text("❌ Montage raté", color = Color(0xFFFF6B6B), fontSize = 11.sp)
                    else -> Text("⏳ En montage…", color = HudDim, fontSize = 11.sp)
                }
                if (onRefaire != null && e.etat != "montage") HudChip("🔁 Refaire") { onRefaire(e.numero) }
            }
        }
    }
}
