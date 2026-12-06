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
 * La vidéo est coupée à chaque CHANGEMENT DE PLAN, puis en morceaux de 3,7 s au plus (89 images à 24 i/s), chacun
 * retouché par JoyAI Video Edit (Space Hugging Face, ~40 s de GPU par morceau) avec la même consigne et la même graine.
 * Les plans sans personnage (écran de fin, objets seuls) restent d'origine. Pour que les personnages restent LES MÊMES
 * d'un plan à l'autre : le morceau où les visages se voient le mieux est retouché d'abord (l'« ancre ») ; une de ses
 * images sert ensuite de référence à tous les plans, et l'apparence de ses personnages (lue par la vision) est ajoutée à
 * la consigne ; dans un même plan, la fin du morceau précédent sert de référence au suivant. Les morceaux sont recollés
 * sur le téléphone et le son d'origine est remis tel quel.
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

    /**
     * Morceau de la vidéo : [debutMs, finMs[ retouché, envoyé jusqu'à [envoiMs] (marge pour avoir toutes les images), dans
     * le plan [scene] ; [garder] : laissé d'origine (plan sans personnage, ou trop court pour le modèle).
     */
    internal data class Morceau(val debutMs: Long, val finMs: Long, val envoiMs: Long, val scene: Int = 0, val garder: Boolean = false) {
        val dureeMs get() = finMs - debutMs
    }

    /** Images à faire rendre au modèle pour couvrir [dureeMs] : il travaille par paquets de 8 (1 + 8k images, 89 au plus). */
    internal fun imagesEnvoyees(dureeMs: Long): Int {
        val voulues = Math.round(dureeMs * 24 / 1000.0).toInt().coerceAtLeast(1)
        return (1 + 8 * ceil((voulues - 1) / 8.0).toInt()).coerceAtMost(89)
    }

    /**
     * Découpage PLAN PAR PLAN : la vidéo est coupée à chaque changement de plan [coupes] (ms), puis chaque plan en morceaux
     * égaux de 3,7 s au plus. Un morceau ne mélange donc jamais deux plans (le modèle retouchait sinon le 2e plan avec ce
     * qu'il avait compris du 1er). Moins d'une demi-seconde : laissé d'origine.
     */
    internal fun decouperScenes(dureeMs: Long, coupes: List<Long>): List<Morceau> {
        val total = min(dureeMs, MAX_MS)
        // Un plan de moins de 0,6 s est rattaché au précédent (sinon un éclair d'image non retouchée).
        val bornes = mutableListOf(0L)
        for (c in coupes.filter { it in 600L..total - 600L }.sorted()) if (c - bornes.last() >= 600) bornes += c
        bornes += total
        val out = mutableListOf<Morceau>()
        for ((s, ab) in bornes.zipWithNext().withIndex()) {
            val (a, b) = ab
            val n = ceil((b - a) / MORCEAU_MS).toInt().coerceAtLeast(1)
            val pas = (b - a).toDouble() / n
            for (k in 0 until n) {
                val d = a + (k * pas).roundToLong()
                val f = if (k == n - 1) b else a + ((k + 1) * pas).roundToLong()
                val envoi = min(d + imagesEnvoyees(f - d) * 1000L / 24 + 40, dureeMs)
                out += Morceau(d, f, envoi, s, garder = f - d < 500)
            }
        }
        return out
    }

    /**
     * Écart entre deux vignettes (pixels ARGB) : histogramme des couleurs (4×4×4) et luminosité point à point, de 0
     * (identiques) à 1. Un mouvement de caméra reste bas ; un changement de plan dépasse [SEUIL_COUPE].
     */
    internal fun ecart(a: IntArray, b: IntArray): Double {
        val n = min(a.size, b.size)
        if (n == 0) return 0.0
        val ha = DoubleArray(64); val hb = DoubleArray(64)
        var diff = 0.0
        for (i in 0 until n) {
            val p = a[i]; val q = b[i]
            ha[((p shr 22 and 3) shl 4) or ((p shr 14 and 3) shl 2) or (p shr 6 and 3)] += 1.0
            hb[((q shr 22 and 3) shl 4) or ((q shr 14 and 3) shl 2) or (q shr 6 and 3)] += 1.0
            val la = (p shr 16 and 255) * 0.299 + (p shr 8 and 255) * 0.587 + (p and 255) * 0.114
            val lb = (q shr 16 and 255) * 0.299 + (q shr 8 and 255) * 0.587 + (q and 255) * 0.114
            diff += kotlin.math.abs(la - lb)
        }
        var l1 = 0.0
        for (k in 0 until 64) l1 += kotlin.math.abs(ha[k] - hb[k])
        return 0.5 * (l1 / (2.0 * n)) + 0.5 * (diff / n / 255.0)
    }

    /** Réglé sur un dessin animé aux couleurs proches d'un plan à l'autre : mouvements ≤ 0,14, coupes ≥ 0,15. */
    internal const val SEUIL_COUPE = 0.145

    /**
     * Changements de plan d'après des vignettes prises aux instants [temps] : instant de la 1re vignette du nouveau plan.
     * Deux sauts à 0,4 s ou moins (transition, mouvement brusque juste après la coupe) n'en font qu'un : le plus fort.
     */
    internal fun coupes(temps: List<Long>, vignettes: List<IntArray>, seuil: Double = SEUIL_COUPE): List<Long> {
        val out = mutableListOf<Pair<Long, Double>>()
        for (i in 1 until min(temps.size, vignettes.size)) {
            val e = ecart(vignettes[i - 1], vignettes[i])
            if (e <= seuil) continue
            val dernier = out.lastOrNull()
            if (dernier != null && temps[i] - dernier.first <= 400) { if (e > dernier.second) out[out.size - 1] = temps[i] to e }
            else out += temps[i] to e
        }
        return out.map { it.first }
    }

    /** Réponse de la vision sur une image de plan : (personnage visible, visages de 0 à 10) ; personnage par défaut. */
    internal fun lirePlan(reponse: String?): Pair<Boolean, Int> {
        val r = fr.dd.jarvis.societe.core.normaliser(reponse.orEmpty())
        val personnes = !Regex("\\bpersonnes?\\s*=?\\s*non\\b").containsMatchIn(r)
        val visages = Regex("\\bvisages?\\s*=?\\s*(\\d{1,2})").find(r)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 10) ?: 5
        return personnes to if (personnes) visages else 0
    }

    /** Morceau retouché en premier (l'« ancre ») : celui du plan où les visages se voient le mieux ; ses personnages servent ensuite partout. */
    internal fun ancre(morceaux: List<Morceau>, visages: Map<Int, Int>): Int? {
        val candidats = morceaux.withIndex().filter { !it.value.garder }
        if (candidats.isEmpty()) return null
        val meilleur = candidats.maxOf { visages[it.value.scene] ?: 0 }
        val duPlan = candidats.filter { (visages[it.value.scene] ?: 0) == meilleur }
        // Le morceau le plus long du meilleur plan (le plus d'images de ces visages).
        return duPlan.maxByOrNull { it.value.dureeMs }?.index
    }

    /** Consigne d'un morceau : celle de la demande, plus l'apparence des personnages lue sur l'ancre retouchée. */
    internal fun consigneAvecApparence(consigne: String, apparence: String?): String =
        if (apparence.isNullOrBlank()) consigne
        else "$consigne The main characters must look exactly the same in every shot: ${apparence.trim().trimEnd('.')}."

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
        if (!HfJetons.configure(app)) return "❌ La retouche utilise un service gratuit de Hugging Face : ajoute ton jeton gratuit dans Réglages › IA › Images & vidéo (huggingface.co/settings/tokens)."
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
        } else {
            source = File(dossier, reprise.optString("source"))
            if (!source.isFile) throw IllegalStateException("la vidéo de la dernière retouche n'est plus là : renvoie-la")
            consigne = reprise.optString("consigne"); graine = reprise.optInt("graine", 42)
        }
        val inf = withContext(Dispatchers.IO) { infos(source) }
        if (inf.dureeMs < 600) throw IllegalStateException("vidéo illisible ou trop courte")
        val etatFichier = File(dossier, "etat.json")
        val etat = reprise ?: JSONObject().put("source", source.name).put("consigne", consigne).put("graine", graine).put("demande", demande)

        // 1. Plans : changements de plan repérés, puis, pour chaque plan, y a-t-il un personnage et ses visages se voient-ils ?
        val morceaux: List<Morceau>
        if (reprise != null && !etat.has("morceaux")) {
            // Retouche commencée avec l'ancien découpage fixe : on le garde, pour réutiliser les morceaux déjà faits.
            morceaux = decouper(inf.dureeMs)
        } else if (etat.has("morceaux")) {
            val a = etat.getJSONArray("morceaux")
            morceaux = (0 until a.length()).map { k -> a.getJSONArray(k).let { m -> Morceau(m.getLong(0), m.getLong(1), m.getLong(2), m.getInt(3), m.getBoolean(4)) } }
        } else {
            progres("🔎 Repérage des changements de plan…")
            val coupes = withContext(Dispatchers.IO) { runCatching { reperer(source, min(inf.dureeMs, MAX_MS)) }.getOrDefault(emptyList()) }
            val bruts = decouperScenes(inf.dureeMs, coupes)
            val nbScenes = (bruts.maxOfOrNull { it.scene } ?: 0) + 1
            val visages = HashMap<Int, Int>()
            val sansPersonne = HashSet<Int>()
            if (app.store.geminiKeys.any { it.isNotBlank() }) for (s in 0 until nbScenes) {
                kotlinx.coroutines.yield()
                progres("🔎 Plan ${s + 1}/$nbScenes : qui est à l'écran ?")
                val dansLePlan = bruts.filter { it.scene == s }
                val milieu = (dansLePlan.first().debutMs + dansLePlan.last().finMs) / 2
                val img = withContext(Dispatchers.IO) { imageA(source, milieu, 512) } ?: continue
                val (personnes, v) = lirePlan(runCatching { app.llm.gemini.analyserImage(img, "image/jpeg", QUESTION_PLAN) }.getOrNull())
                if (!personnes) sansPersonne += s else visages[s] = v
            }
            morceaux = bruts.map { if (it.scene in sansPersonne) it.copy(garder = true) else it }
            etat.put("morceaux", org.json.JSONArray().apply { morceaux.forEach { m -> put(org.json.JSONArray().put(m.debutMs).put(m.finMs).put(m.envoiMs).put(m.scene).put(m.garder)) } })
            ancre(morceaux, visages)?.let { etat.put("ancre", it) }
            etatFichier.writeText(etat.toString())
        }
        val aRetoucher = morceaux.indices.filter { !morceaux[it].garder }
        if (aRetoucher.isEmpty()) throw IllegalStateException("aucun personnage repéré dans la vidéo : rien à retoucher")

        // 2. Retouche : l'ANCRE d'abord (le plan où les visages se voient le mieux) ; ses personnages retouchés deviennent la
        // référence de tous les autres plans, avec leur apparence écrite dans la consigne. Dans un même plan, la dernière
        // image retouchée sert de référence au morceau suivant (continuité).
        val (wEnvoi, hEnvoi) = dimensions(inf.largeur, inf.hauteur, 1280)
        val refGlobale = File(dossier, "reference.jpg")
        val ancre = etat.optInt("ancre", aRetoucher.first())
        val ordre = listOf(ancre) + aRetoucher.filter { it != ancre }
        val raisons = mutableListOf<String>()
        var quotaEpuise = false
        for ((rang, i) in ordre.withIndex()) {
            kotlinx.coroutines.yield()   // annulation de la retouche
            val m = morceaux[i]
            val retouche = File(dossier, "retouche_$i.mp4")
            if (retouche.isFile && retouche.length() > 10_000) continue   // déjà fait (reprise)
            if (quotaEpuise) continue
            val etiquette = "🎨 Retouche du morceau ${rang + 1}/${ordre.size}" + if (i == ancre) " (personnages de référence)" else ""
            progres("$etiquette (JoyAI, Hugging Face)…")
            val brut = File(dossier, "morceau_$i.mp4")
            if (!brut.isFile) exporterMorceau(app, source, m, brut, wEnvoi, hEnvoi)
            // Référence : la fin du morceau précédent du MÊME plan s'il est fait, sinon les personnages de l'ancre.
            val refPlan = File(dossier, "ref_plan_${m.scene}.jpg")
            val reference = refPlan.takeIf { it.isFile } ?: refGlobale.takeIf { it.isFile }
            val c = consigneAvecApparence(consigne, etat.optString("apparence").takeIf { it.isNotBlank() })
            val essai = runCatching {
                withContext(Dispatchers.IO) {
                    HfJetons.avec(app) { tok -> retoucher(tok, brut, c, imagesEnvoyees(m.dureeMs) / 24.0, graine, reference, retouche) { progres("$etiquette : $it") } }
                }
            }
            essai.exceptionOrNull()?.let { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (e is ApiException && e.code == 429) quotaEpuise = true
                raisons += "morceau ${rang + 1} : ${e.message?.take(160)}"
            }
            if (!retouche.isFile) continue
            withContext(Dispatchers.IO) { imageA(retouche, Long.MAX_VALUE, 832)?.let { refPlan.writeBytes(it) } }
            if (!refGlobale.isFile) {
                // Ancre faite : ses personnages retouchés deviennent la référence, et leur apparence est décrite une fois pour toutes.
                withContext(Dispatchers.IO) { imageA(retouche, -1, 832)?.let { refGlobale.writeBytes(it) } }
                if (refGlobale.isFile && app.store.geminiKeys.any { it.isNotBlank() }) {
                    progres("🔎 Apparence des personnages retouchés…")
                    runCatching { app.llm.gemini.analyserImage(refGlobale.readBytes(), "image/jpeg", QUESTION_APPARENCE) }.getOrNull()
                        ?.replace(Regex("\\s+"), " ")?.trim()?.trim('"')?.take(320)?.takeIf { it.length > 15 }
                        ?.let { etat.put("apparence", it) }
                }
            }
            etatFichier.writeText(etat.toString())
        }
        val faits = aRetoucher.count { File(dossier, "retouche_$it.mp4").let { f -> f.isFile && f.length() > 10_000 } }
        if (faits == 0) throw IllegalStateException(raisons.firstOrNull() ?: "aucun morceau n'a pu être retouché")
        if (quotaEpuise && faits < aRetoucher.size)
            return "⏸️ Retouche arrêtée à $faits morceau${if (faits > 1) "x" else ""} sur ${aRetoucher.size} : quota GPU gratuit épuisé sur tes comptes Hugging Face " +
                "(${raisons.lastOrNull()?.substringAfter(" : ")?.take(140)}).\nDis « reprends la retouche » quand le quota sera revenu : je continuerai sans refaire ce qui est fait."

        // 3. Recollage : morceaux retouchés (l'original pour un plan sans personnage ou un morceau raté), son d'origine.
        progres("🎞️ Recollage de la vidéo et du son d'origine…")
        val (w, h) = dimensions(inf.largeur, inf.hauteur, 1280)
        val items = mutableListOf<EditedMediaItem>()
        val places = mutableListOf<Pair<Long, Long>>()   // [début, durée] de chaque morceau dans la vidéo d'origine
        var totalMs = 0L
        for ((i, m) in morceaux.withIndex()) {
            val brut = File(dossier, "morceau_$i.mp4")
            val f = File(dossier, "retouche_$i.mp4").takeIf { it.isFile && it.length() > 10_000 }
                ?: brut.takeIf { it.isFile } ?: run { exporterMorceau(app, source, m, brut, wEnvoi, hEnvoi); brut.takeIf { it.isFile } } ?: continue
            val d = min(m.dureeMs, withContext(Dispatchers.IO) { runCatching { infos(f).dureeMs }.getOrDefault(m.dureeMs) })
            if (d < 100) continue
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
        val rates = aRetoucher.size - faits
        val gardes = morceaux.count { it.garder }
        if (rates == 0) dossier.listFiles()?.forEach { it.deleteRecursively() }   // tout est fait : place libérée
        return "🎨 Ta vidéo recréée avec le changement demandé (${"%.1f".format(totalMs / 1000.0)} s, son d'origine) :\n\n[▶ Lire la vidéo](jarvis-video-ia:$nom)\n\n" +
            "✏️ Consigne de retouche : « $consigne »" +
            (etat.optString("apparence").takeIf { it.isNotBlank() }?.let { "\n👥 Personnages gardés identiques d'un plan à l'autre : « $it »" } ?: "") +
            (if (gardes > 0) "\n🎞️ $gardes morceau${if (gardes > 1) "x" else ""} sans personnage (ou trop court${if (gardes > 1) "s" else ""}) laissé${if (gardes > 1) "s" else ""} tel${if (gardes > 1) "s" else ""} quel${if (gardes > 1) "s" else ""}." else "") +
            (if (inf.dureeMs > MAX_MS) "\n⚠️ Seule la première minute a été retouchée (limite du quota gratuit)." else "") +
            (if (rates > 0) "\n⚠️ $rates morceau${if (rates > 1) "x" else ""} sur ${aRetoucher.size} laissé${if (rates > 1) "s" else ""} d'origine (${raisons.firstOrNull()?.take(140)})." else "") +
            "\n📂 Aussi dans ta galerie (Films › JARVIS)."
    }

    private const val QUESTION_PLAN = "Image extraite d'une vidéo. Réponds sur UNE ligne, exactement au format : " +
        "PERSONNES=OUI ou NON ; VISAGES=<0 à 10>. PERSONNES : au moins une personne ou un personnage (humain, dessiné ou animé) est visible. " +
        "VISAGES : 10 = visages de face, grands et nets ; 0 = aucun visage visible (de dos, trop petit, flou)."

    private const val QUESTION_APPARENCE = "Describe in English the fixed look of each main person visible in this frame, as ONE line, max 55 words, " +
        "in the form 'the man: ...; the woman: ...': hair (colour, length, style), facial hair, skin tone, clothes and their colours. " +
        "No pose, no expression, no background, no names. Answer with the line only."

    /** Exporte le morceau [m] de [source] (sans le son), ramené à l'envoi. */
    private suspend fun exporterMorceau(app: JarvisApp, source: File, m: Morceau, dest: File, w: Int, h: Int) =
        exporter(app, Composition.Builder(listOf(EditedMediaItemSequence(listOf(
            EditedMediaItem.Builder(MediaItem.Builder().setUri(Uri.fromFile(source)).setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder().setStartPositionMs(m.debutMs).setEndPositionMs(m.envoiMs).build()).build())
                .setRemoveAudio(true).setEffects(Effects(emptyList(), listOf(Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_SCALE_TO_FIT)))).build()
        )))).build(), dest, 6_000_000)

    /**
     * Changements de plan de [source] sur ses [dureeMs] premières ms : vignettes toutes les 200 ms, puis, autour de chaque
     * saut, toutes les 40 ms pour placer la coupe à l'image près.
     */
    private fun reperer(source: File, dureeMs: Long): List<Long> {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(source.absolutePath)
            val temps = (0L until dureeMs step 200L).toList()
            val vignettes = temps.map { vignette(r, it) ?: IntArray(0) }
            return coupes(temps, vignettes).map { t1 ->
                val t0 = t1 - 200
                val fins = (t0..t1 step 40L).toList()
                val v = fins.map { vignette(r, it) ?: IntArray(0) }
                (1 until fins.size).maxByOrNull { k -> ecart(v[k - 1], v[k]) }?.let { fins[it] } ?: t1
            }
        } finally { runCatching { r.release() } }
    }

    /** Vignette 32 px de l'image à [ms] (pixels ARGB). */
    private fun vignette(r: MediaMetadataRetriever, ms: Long): IntArray? {
        val b = (if (android.os.Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST, 32, 32)
            else r.getFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST)?.let { g ->
                android.graphics.Bitmap.createScaledBitmap(g, 32, maxOf(1, 32 * g.height / maxOf(1, g.width)), true).also { if (it !== g) g.recycle() }
            }) ?: return null
        return IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height); b.recycle() }
    }

    /** Image de [video] en JPEG ([cote] px au plus) : à [ms], au milieu si -1, la dernière si Long.MAX_VALUE. */
    private fun imageA(video: File, ms: Long, cote: Int): ByteArray? {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(video.absolutePath)
            val d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val t = when (ms) { -1L -> d / 2; Long.MAX_VALUE -> (d - 60).coerceAtLeast(0); else -> ms.coerceIn(0, d) }
            val b = r.getFrameAtTime(t * 1000, MediaMetadataRetriever.OPTION_CLOSEST) ?: return null
            val k = cote.toDouble() / maxOf(b.width, b.height)
            val s = if (k < 1) android.graphics.Bitmap.createScaledBitmap(b, (b.width * k).toInt(), (b.height * k).toInt(), true) else b
            val o = java.io.ByteArrayOutputStream()
            s.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, o)
            if (s !== b) s.recycle()
            b.recycle()
            return o.toByteArray()
        } catch (_: Exception) { return null } finally { runCatching { r.release() } }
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
