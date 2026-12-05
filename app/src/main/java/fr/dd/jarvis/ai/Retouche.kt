package fr.dd.jarvis.ai

import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import fr.dd.jarvis.JarvisApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * RETOUCHE : TA vidéo recréée presque à l'identique, avec seulement les changements demandés (barbe retirée, autre
 * tenue, une robe pour une femme…) — mêmes mouvements, même cadrage, même son.
 *
 * La vidéo est découpée en morceaux de 3,7 s (89 images à 24 i/s, la longueur que le modèle rend à l'image près), chacun
 * retouché par JoyAI Video Edit (Space Hugging Face, ~40 s de GPU par morceau) avec la même consigne et la même graine ;
 * dès le 2e morceau, une image retouchée du 1er sert de référence (la robe, la tenue restent les mêmes d'un morceau à
 * l'autre). Les morceaux sont recollés sur le téléphone et le son d'origine est remis tel quel.
 */
object Retouche {
    private const val JOYAI = "https://hugging-apps-jdopensource-joyai-video-edit.hf.space"
    /** Morceau retouché : 89 images à 24 i/s. */
    internal const val MORCEAU_MS = 89_000.0 / 24
    /** Au-delà, seule la première minute est retouchée (≈ 17 morceaux, le quota GPU gratuit de 2 à 3 comptes). */
    internal const val MAX_MS = 60_000L
    private const val NOTIF = 7330

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var job: Job? = null
    @Volatile private var etape = ""
    @Volatile private var debut = 0L
    @Volatile private var notif = NOTIF

    // ------------------------------------------------------------------ logique pure

    /** Morceau de la vidéo : [debutMs, finMs[ retouché, envoyé jusqu'à [envoiMs] (marge pour avoir les 89 images). */
    internal data class Morceau(val debutMs: Long, val finMs: Long, val envoiMs: Long) { val dureeMs get() = finMs - debutMs }

    /** Découpage en morceaux de 3,7 s (le dernier plus court ; moins d'une demi-seconde : laissé de côté). */
    internal fun decouper(dureeMs: Long): List<Morceau> {
        val total = min(dureeMs, MAX_MS)
        val n = ceil(total / MORCEAU_MS).toInt()
        return (0 until n).map { i ->
            val a = (i * MORCEAU_MS).roundToLong()
            val b = min(((i + 1) * MORCEAU_MS).roundToLong(), total)
            Morceau(a, b, min(b + 150, dureeMs))
        }.filter { it.dureeMs >= 500 }
    }

    /**
     * Ta phrase demande-t-elle de RETOUCHER une vidéo existante (la même vidéo avec des changements) — et non d'en créer
     * une nouvelle ? « recrée cette vidéo sans la barbe », « refais la vidéo en mettant une robe à la femme », « même
     * vidéo mais… », « dans cette vidéo, enlève… ».
     */
    internal fun demandee(phrase: String): Boolean {
        // Un découpage plan par plan ou un long texte, c'est un film à créer, pas une retouche.
        if (phrase.length > 800 || Histoire.decoupage(phrase) != null) return false
        val n = fr.dd.jarvis.societe.core.normaliser(phrase)
        val video = Regex("\\b(videos?|clips?|sequences?)\\b").containsMatchIn(n)
        val existante = Regex("\\b(cette|la|ma|ta|sa|celle ci|meme|dernier[e]?|jointe?|envoyee?|que je t ai (donne|envoye))\\b.{0,25}\\b(videos?|clips?)\\b|\\b(videos?|clips?)\\b.{0,25}\\b(ci jointe|jointe|que je t ai)").containsMatchIn(n)
        val refaire = Regex("\\b(recree[rsz]?|recreer|recreation|refai[st]|refaire|retouche[rsz]?|retoucher|modifie[rsz]?|modifier|transforme[rsz]?|change[rsz]?|edite[rsz]?|editer|remplace[rsz]?|enleve[rsz]?|retire[rsz]?|supprime[rsz]?|mets?|mettre|ajoute[rsz]?)\\b").containsMatchIn(n)
        val identique = Regex("\\b(a l identique|identique|meme video|en gardant|garde[rsz]? (tout|le reste|les memes)|seulement|juste|uniquement|simplement)\\b").containsMatchIn(n)
        val apparence = Regex("\\b(barbe|moustache|tenue|vetements?|habits?|robe|pantalon|jupe|chemise|t shirt|tee shirt|pull|veste|manteau|costume|chapeau|casquette|lunettes|cheveux|coiffure|couleur|blond|brun|roux|maquillage|tatouage|decor|fond|arriere plan|style|aspect|apparence|look)\\b").containsMatchIn(n)
        // « même vidéo mais avec les cheveux blonds » : pas de verbe, mais c'est bien une retouche.
        val memeVideo = Regex("\\bmeme (videos?|clips?)\\b").containsMatchIn(n)
        return video && (refaire || memeVideo) && existante && (apparence || identique)
    }

    /** Consigne pour l'agent : ta demande → une consigne de retouche en anglais (ou REFUS). */
    internal fun consigne(): String = """
Tu prépares la consigne d'une IA de RETOUCHE VIDÉO (instruction-guided video editing). L'utilisateur veut la MÊME vidéo, avec seulement les changements qu'il demande.
Écris UNE consigne en anglais, à l'impératif, courte et précise (moins de 45 mots) :
- chaque changement demandé, en nommant à qui il s'applique (« the man », « the woman on the left »…) et en le décrivant concrètement (« remove the man's beard », « dress the woman in a long flowing red dress »…) ;
- puis exactement : « Keep everything else identical: faces, identity, hair, body, background, motion, camera and lighting. »
N'ajoute AUCUN changement non demandé. Réponds uniquement par la consigne.
Si la demande déshabille quelqu'un, le rend sexuel, le fait ressembler à une personne réelle connue, ou ne dit pas quoi changer : réponds exactement REFUS: <raison en français, une phrase>.
""".trim()

    /** Consigne lue dans la réponse de l'agent ; null si vide, (refus) avec sa raison. */
    internal fun lireConsigne(reponse: String): Pair<String?, String?> {
        val r = reponse.trim().trim('"', '«', '»', '`').trim()
        if (r.isBlank()) return null to null
        if (r.startsWith("REFUS", true)) return null to r.substringAfter(':', "").trim().ifBlank { "changement non précisé" }
        return r.lines().first { it.isNotBlank() }.trim().take(400) to null
    }

    // ------------------------------------------------------------------ lancement et suivi

    fun enCours() = job?.isActive == true

    fun etat(): String = if (!enCours()) "Aucune retouche de vidéo en cours."
        else "🎨 Retouche en cours depuis ${((System.currentTimeMillis() - debut) / 60_000).let { if (it < 1) "moins d'une minute" else "$it min" }} : ${etape.ifBlank { "…" }}"

    fun annuler(): String {
        val j = job?.takeIf { it.isActive } ?: return "Aucune retouche de vidéo en cours."
        j.cancel()
        return "⏹️ Retouche annulée."
    }

    private fun dossierTravail(app: JarvisApp) = File(app.filesDir, "retouche").apply { mkdirs() }

    private fun progres(app: JarvisApp, texte: String) {
        etape = texte
        if (notif == fr.dd.jarvis.work.MontageService.NOTIF) fr.dd.jarvis.work.MontageService.texte = texte
        fr.dd.jarvis.work.SuiviTaches.enCours(app, notif, "🎨 Retouche de ta vidéo", texte, Montage.avancement(texte), debut)
    }

    /**
     * Lance la retouche de [video] en arrière-plan (résultat dans la conversation). [reprendre] : continue la dernière
     * retouche (quota épuisé en cours de route) sans refaire les morceaux déjà retouchés.
     */
    fun lancer(app: JarvisApp, video: File?, demande: String, reprendre: Boolean = false): String {
        if (enCours()) return etat() + "\nAttends qu'elle soit finie (ou dis « annule la retouche »)."
        if (!HfJetons.configure(app) && !MoteursVideo.configure(app, MoteursVideo.MODAL))
            return "❌ La retouche utilise JoyAI sur Hugging Face (gratuit) ou sur ton compte Modal : ajoute ton jeton Hugging Face (ou une clé Modal) dans Réglages › IA › Images & vidéo."
        val etatPrecedent = File(dossierTravail(app), "etat.json").takeIf { it.isFile }?.let { runCatching { JSONObject(it.readText()) }.getOrNull() }
        if (reprendre && etatPrecedent == null) return "Aucune retouche à reprendre : envoie-moi la vidéo et dis ce qu'il faut changer."
        if (!reprendre && (video == null || !video.isFile)) return "🎬 Joins la vidéo à retoucher à la conversation (bouton +), puis redis-moi ce qu'il faut changer (« enlève la barbe de l'homme », « mets une robe rouge à la femme »…)."
        if (!reprendre && demande.isBlank()) return "Dis-moi ce qu'il faut changer dans la vidéo (« enlève la barbe », « mets-lui un costume bleu »…)."
        debut = System.currentTimeMillis()
        etape = if (reprendre) "🎨 Reprise de la retouche…" else "✍️ Préparation de la retouche…"
        val service = !fr.dd.jarvis.work.MontageService.actif
        if (service) {
            fr.dd.jarvis.work.MontageService.titre = "🎨 Retouche de ta vidéo"
            fr.dd.jarvis.work.MontageService.texte = etape
            fr.dd.jarvis.work.MontageService.debut = debut
        }
        notif = if (service && fr.dd.jarvis.work.MontageService.demarrer(app)) fr.dd.jarvis.work.MontageService.NOTIF else NOTIF
        progres(app, etape)
        job = scope.launch {
            val msg = try {
                creer(app, if (reprendre) null else video, demande, etatPrecedent.takeIf { reprendre }) { progres(app, it) }
            } catch (e: kotlinx.coroutines.CancellationException) { "⏹️ Retouche annulée." }
            catch (e: Throwable) { "❌ Retouche impossible : ${e.message ?: e.javaClass.simpleName}" }
            withContext(Dispatchers.Main) { app.chatAjouter(ChatMsg(false, msg)) }
            val n = notif
            etape = ""
            if (n == fr.dd.jarvis.work.MontageService.NOTIF) {
                fr.dd.jarvis.work.MontageService.titre = "🎬 Montage vidéo en cours"
                if (!Montage.occupe() && !Chanson.enCours() && !Serie.enCours()) fr.dd.jarvis.work.MontageService.arreter(app)
            }
            fr.dd.jarvis.work.SuiviTaches.termine(app, NOTIF, "🎨 Retouche de ta vidéo", msg.lineSequence().first().take(120))
        }
        return if (reprendre) "🎨 Je reprends la retouche là où elle s'était arrêtée : résultat ici, suivi dans la notification."
        else "🎨 C'est parti : je recrée ta vidéo à l'identique avec seulement ce changement (mêmes mouvements, même cadrage, même son). " +
            "Elle est retouchée par morceaux de 3,7 s (environ 1 min par morceau) : résultat ici, suivi dans la notification."
    }

    // ------------------------------------------------------------------ fabrication

    private class Infos(val dureeMs: Long, val largeur: Int, val hauteur: Int, val son: Boolean)

    private fun infos(f: File): Infos {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(f.absolutePath)
            val duree = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            var w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            var h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rot == 90 || rot == 270) { val t = w; w = h; h = t }
            return Infos(duree, w, h, r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes")
        } finally { runCatching { r.release() } }
    }

    /** Dimensions (paires) de la vidéo ramenée à [cote] pixels sur son grand côté, proportions gardées. */
    internal fun dimensions(largeur: Int, hauteur: Int, cote: Int): Pair<Int, Int> {
        if (largeur <= 0 || hauteur <= 0) return 720 to 1280
        val k = cote.toDouble() / maxOf(largeur, hauteur)
        fun pair(v: Double) = (v.toInt() / 2 * 2).coerceAtLeast(2)
        return pair(largeur * k) to pair(hauteur * k)
    }

    private suspend fun creer(app: JarvisApp, video: File?, demande: String, reprise: JSONObject?, progres: (String) -> Unit): String {
        val dossier = dossierTravail(app)
        val source: File
        val consigne: String
        val graine: Int
        if (reprise == null) {
            dossier.listFiles()?.forEach { it.deleteRecursively() }
            source = File(dossier, "source.${video!!.extension.ifBlank { "mp4" }}").also { video.copyTo(it, overwrite = true) }
            progres("✍️ Préparation de la retouche (consigne)…")
            val (c, refus) = lireConsigne(runCatching { app.llm.agent(consigne(), "DEMANDE : ${demande.take(1200)}", temperature = 0.2, maxTokens = 300) }.getOrDefault(""))
            if (refus != null) return "❌ Je ne fais pas cette retouche : $refus"
            consigne = c ?: throw IllegalStateException("l'agent IA n'a pas pu préparer la consigne (réessaie dans un instant)")
            graine = (System.currentTimeMillis() % 2_000_000_000L).toInt()
            File(dossier, "etat.json").writeText(JSONObject().put("source", source.name).put("consigne", consigne).put("graine", graine).put("demande", demande).toString())
        } else {
            source = File(dossier, reprise.optString("source"))
            if (!source.isFile) throw IllegalStateException("la vidéo de la dernière retouche n'est plus là : renvoie-la")
            consigne = reprise.optString("consigne"); graine = reprise.optInt("graine", 42)
        }
        val inf = withContext(Dispatchers.IO) { infos(source) }
        if (inf.dureeMs < 600) throw IllegalStateException("vidéo illisible ou trop courte")
        val morceaux = decouper(inf.dureeMs)
        val (wEnvoi, hEnvoi) = dimensions(inf.largeur, inf.hauteur, 1280)
        val reference = File(dossier, "reference.jpg")
        val raisons = mutableListOf<String>()
        var quotaEpuise = false
        // Relais : Hugging Face d'abord (Space JoyAI, quota gratuit), puis le même modèle sur tes comptes Modal.
        var hfEpuise = !HfJetons.configure(app)
        val modal = MoteursVideo.configure(app, MoteursVideo.MODAL)
        var modalAppele = false
        for ((i, m) in morceaux.withIndex()) {
            kotlinx.coroutines.yield()   // annulation de la retouche
            val retouche = File(dossier, "retouche_$i.mp4")
            if (retouche.isFile && retouche.length() > 10_000) continue   // déjà fait (reprise)
            if (quotaEpuise) continue
            progres("🎨 Retouche du morceau ${i + 1}/${morceaux.size} (JoyAI, ${if (hfEpuise) "Modal" else "Hugging Face"})…")
            val brut = File(dossier, "morceau_$i.mp4")
            if (!brut.isFile) exporter(app, Composition.Builder(listOf(EditedMediaItemSequence(listOf(
                EditedMediaItem.Builder(MediaItem.Builder().setUri(Uri.fromFile(source)).setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder().setStartPositionMs(m.debutMs).setEndPositionMs(m.envoiMs).build()).build())
                    .setRemoveAudio(true).setEffects(Effects(emptyList(), listOf(Presentation.createForWidthAndHeight(wEnvoi, hEnvoi, Presentation.LAYOUT_SCALE_TO_FIT)))).build()
            )))).build(), brut, 6_000_000)
            var essai: Result<Any?> = if (hfEpuise) Result.failure(ApiException(429, "quota Hugging Face épuisé")) else runCatching {
                withContext(Dispatchers.IO) {
                    HfJetons.avec(app) { tok -> retoucher(tok, brut, consigne, m.dureeMs / 1000.0, graine, reference.takeIf { it.isFile }, retouche) {
                        progres("🎨 Retouche du morceau ${i + 1}/${morceaux.size} : $it")
                    } }
                }
            }
            (essai.exceptionOrNull() as? kotlinx.coroutines.CancellationException)?.let { throw it }
            if (essai.isFailure && (essai.exceptionOrNull() as? ApiException)?.code == 429) hfEpuise = true
            // Quota Hugging Face épuisé : le même modèle sur Modal (premier appel : chargement de quelques minutes).
            if (essai.isFailure && hfEpuise && modal) {
                progres("🎨 Retouche du morceau ${i + 1}/${morceaux.size} (JoyAI sur Modal${if (!modalAppele) " : chargement du modèle, quelques minutes" else ""})…")
                modalAppele = true
                val surModal = runCatching {
                    MoteursVideo.avecCles(app, MoteursVideo.MODAL) { cle ->
                        ModalVideo.retoucher(cle, brut, consigne, m.dureeMs / 1000.0, graine, reference.takeIf { it.isFile }, retouche)
                    }
                }
                (surModal.exceptionOrNull() as? kotlinx.coroutines.CancellationException)?.let { throw it }
                // Modal indisponible aussi : la retouche se met en pause (jamais un morceau d'origine collé à la place).
                essai = surModal.map { }.recoverCatching { e -> throw ApiException(429, "Modal : ${e.message?.take(160)}") }
            }
            essai.exceptionOrNull()?.let { e ->
                if (e is ApiException && e.code == 429) quotaEpuise = true
                raisons += "morceau ${i + 1} : ${e.message?.take(160)}"
            }
            // Image retouchée du 1er morceau : référence des suivants (même tenue, même robe partout).
            if (!reference.isFile && retouche.isFile) withContext(Dispatchers.IO) { imageAuMilieu(retouche, reference) }
        }
        val faits = morceaux.indices.count { File(dossier, "retouche_$it.mp4").let { f -> f.isFile && f.length() > 10_000 } }
        if (faits == 0) throw IllegalStateException(raisons.firstOrNull() ?: "aucun morceau n'a pu être retouché")
        if (quotaEpuise && faits < morceaux.size)
            return "⏸️ Retouche arrêtée à $faits morceau${if (faits > 1) "x" else ""} sur ${morceaux.size} : quota GPU gratuit épuisé sur tes comptes Hugging Face" +
                (if (modal) " et Modal indisponible" else " (ajoute une clé Modal pour continuer ailleurs : Réglages › IA › Images & vidéo)") +
                " (${raisons.lastOrNull()?.substringAfter(" : ")?.take(140)}).\nDis « reprends la retouche » quand le quota sera revenu : je continuerai sans refaire ce qui est fait."
        // Recollage : morceaux retouchés (l'original à la place d'un morceau raté), son d'origine.
        progres("🎞️ Recollage de la vidéo et du son d'origine…")
        val (w, h) = dimensions(inf.largeur, inf.hauteur, 1280)
        val items = mutableListOf<EditedMediaItem>()
        val places = mutableListOf<Pair<Long, Long>>()   // [début, durée] de chaque morceau dans la vidéo d'origine
        var totalMs = 0L
        for ((i, m) in morceaux.withIndex()) {
            val f = File(dossier, "retouche_$i.mp4").takeIf { it.isFile && it.length() > 10_000 } ?: File(dossier, "morceau_$i.mp4").takeIf { it.isFile } ?: continue
            val d = min(m.dureeMs, withContext(Dispatchers.IO) { runCatching { infos(f).dureeMs }.getOrDefault(m.dureeMs) })
            if (d < 200) continue
            totalMs += d
            places += m.debutMs to d
            items += EditedMediaItem.Builder(MediaItem.Builder().setUri(Uri.fromFile(f))
                .setClippingConfiguration(MediaItem.ClippingConfiguration.Builder().setEndPositionMs(d).build()).build())
                .setRemoveAudio(true).setEffects(Effects(emptyList(), listOf(Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP)))).build()
        }
        val sequences = mutableListOf(EditedMediaItemSequence(items))
        // Son d'origine : d'un seul tenant si chaque morceau a gardé sa durée ; sinon recalé morceau par morceau (lèvres synchro).
        fun son(debutMs: Long, dureeMs: Long) = EditedMediaItem.Builder(MediaItem.Builder().setUri(Uri.fromFile(source))
            .setClippingConfiguration(MediaItem.ClippingConfiguration.Builder().setStartPositionMs(debutMs).setEndPositionMs(debutMs + dureeMs).build()).build())
            .setRemoveVideo(true).build()
        val continu = places.firstOrNull()?.first == 0L && places.zipWithNext().all { (p, q) -> kotlin.math.abs(q.first - (p.first + p.second)) <= 40 }
        if (inf.son) sequences += EditedMediaItemSequence(if (continu) listOf(son(0, totalMs)) else places.map { (a, d) -> son(a, d) })
        val nom = "retouche_${System.currentTimeMillis() / 1000}.mp4"
        val sortie = File(Montage.dossier(app), nom)
        exporter(app, Composition.Builder(sequences).build(), sortie, 10_000_000)
        ranger(app, sortie)
        val rates = morceaux.size - faits
        if (rates == 0) dossier.listFiles()?.forEach { it.deleteRecursively() }   // tout est fait : place libérée
        return "🎨 Ta vidéo recréée avec le changement demandé (${"%.1f".format(totalMs / 1000.0)} s, son d'origine) :\n\n[▶ Lire la vidéo](jarvis-video-ia:$nom)\n\n" +
            "✏️ Consigne de retouche : « $consigne »" +
            (if (inf.dureeMs > MAX_MS) "\n⚠️ Seule la première minute a été retouchée (limite du quota gratuit)." else "") +
            (if (rates > 0) "\n⚠️ $rates morceau${if (rates > 1) "x" else ""} sur ${morceaux.size} laissé${if (rates > 1) "s" else ""} d'origine (${raisons.firstOrNull()?.take(140)})." else "") +
            "\n📂 Aussi dans ta galerie (Films › JARVIS)."
    }

    /** Un morceau retouché par JoyAI Video Edit (consigne, durée exacte, graine fixe, image de référence éventuelle). */
    private fun retoucher(token: String, morceau: File, consigne: String, secondes: Double, graine: Int, reference: File?, dest: File, attente: (String) -> Unit): File {
        val info = Gradio.info(JOYAI, token)
        val point = listOf("edit_video_1", "edit_video_submit").firstOrNull { Gradio.parametres(info, it) != null }
            ?: Gradio.pointAvec(info, "source video", "edit instruction") ?: throw ApiException(0, "JoyAI Video Edit a changé d'interface")
        val valeurs = linkedMapOf<String, Any?>("video_path" to Gradio.envoyer(JOYAI, token, morceau, "video/mp4"), "instruction" to consigne,
            "seconds" to secondes.coerceIn(0.5, 4.0), "seed" to graine, "randomize_seed" to false, "num_inference_steps" to 2)
        if (reference != null) valeurs["reference_image"] = Gradio.envoyer(JOYAI, token, reference, "image/jpeg")
        val data = Gradio.donnees(Gradio.parametres(info, point)!!, valeurs, obligatoires = setOf("video_path", "instruction"))
        val sortie = Gradio.appeler(JOYAI, point, data, token, attente)
        val url = Gradio.fichiers(JOYAI, sortie.data.opt(1)).firstOrNull { Regex("(?i)\\.(mp4|webm|mov)(\\?|$)").containsMatchIn(it) }
            ?: Gradio.fichiers(JOYAI, sortie.data).firstOrNull { Regex("(?i)\\.(mp4|webm|mov)(\\?|$)").containsMatchIn(it) }
            ?: throw ApiException(500, "JoyAI n'a rendu aucune vidéo (${Gradio.texte(sortie.data.opt(2)).take(120)})")
        return dest.apply { writeBytes(Gradio.telecharger(url, token)) }
    }

    private fun imageAuMilieu(video: File, dest: File) {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(video.absolutePath)
            val d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val b = r.getFrameAtTime(d * 1000 / 2, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return
            dest.outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, it) }
        } catch (_: Exception) {} finally { runCatching { r.release() } }
    }

    @OptIn(UnstableApi::class)
    private suspend fun exporter(app: JarvisApp, composition: Composition, sortie: File, debit: Int) {
        if (sortie.exists()) sortie.delete()
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<Unit> { cont ->
                val t = Transformer.Builder(app).setVideoMimeType(MimeTypes.VIDEO_H264).setAudioMimeType(MimeTypes.AUDIO_AAC)
                    .setEncoderFactory(DefaultEncoderFactory.Builder(app)
                        .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(debit).build()).build())
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(c: Composition, r: ExportResult) { if (cont.isActive) cont.resume(Unit) }
                        override fun onError(c: Composition, r: ExportResult, e: ExportException) { if (cont.isActive) cont.resumeWithException(e) }
                    }).build()
                cont.invokeOnCancellation { runCatching { t.cancel() } }
                t.start(composition, sortie.absolutePath)
            }
        }
    }

    /** Copie dans la galerie (Films › JARVIS), pour la publier où tu veux. */
    private fun ranger(app: JarvisApp, f: File) {
        if (android.os.Build.VERSION.SDK_INT < 29) return
        runCatching {
            val v = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Video.Media.DISPLAY_NAME, f.name)
                put(android.provider.MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(android.provider.MediaStore.Video.Media.RELATIVE_PATH, "Movies/JARVIS")
            }
            val uri = app.contentResolver.insert(android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v) ?: return
            app.contentResolver.openOutputStream(uri)?.use { out -> f.inputStream().use { it.copyTo(out) } }
        }
    }
}
