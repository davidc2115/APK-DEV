package fr.dd.jarvis.ai

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Typeface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.MatrixTransformation
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.OverlaySettings
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import com.google.common.collect.ImmutableList
import fr.dd.jarvis.JarvisApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Montages vidéo (TikTok ou autre) : un ou plusieurs films d'une DURÉE précise, faits de plans IA (fal.ai) et/ou de
 * vidéos et images existantes (coffre, vidéos déjà générées), avec texte à l'écran, voix off (synthèse vocale du
 * téléphone), musique (fichier existant, ou générée : instrumentale, ou chanson avec paroles chantées).
 * Tout le montage est fait sur le téléphone (androidx.media3 Transformer). Long : lancé en arrière-plan, le
 * résultat arrive dans le chat et en notification.
 */
object Montage {
    data class Demande(
        val sujet: String,
        val script: String = "",
        val dureeS: Int = 30,
        val format: String = "vertical",
        val nombre: Int = 1,
        /** auto | aucune | description de style | fichier (coffre, jarvis-…) */
        val musique: String = "auto",
        /** Paroles chantées : vide (instrumental), « auto » (écrites par l'IA) ou le texte. */
        val paroles: String = "",
        /** auto | aucune | texte à dire */
        val voixOff: String = "auto",
        val textes: Boolean = true,
        /** Vidéos / images existantes à monter (séparées par « ; »). */
        val sources: String = "",
        val garderSon: Boolean = false,
        val tiktok: Boolean = true,
        /** auto (plans libres de droits Pexels/Pixabay d'abord, IA pour le reste) | stock | ia */
        val plans: String = "auto",
        /** Sous-titres synchronisés avec la voix off. */
        val sousTitres: Boolean = false,
        /** Envoyer la vidéo terminée dans les brouillons TikTok du compte. */
        val brouillon: Boolean = false,
        /** Signature et ton de la chaîne (« phénix bleu blanc rouge en ouverture et en fin, ton engagé »). */
        val style: String = "",
        /** Images / vidéos de signature existantes pour l'ouverture et la fin (sinon image générée d'après [style]). */
        val signature: String = "",
        /**
         * Personnages récurrents à faire apparaître : ceux que TU as nommés dans ta demande (jamais repris d'office dans
         * les autres vidéos). null : ceux que nomment le sujet ou le script.
         */
        val personnages: List<String>? = null,
        /** Ta phrase exacte (prioritaire sur le sujet rédigé par l'IA, la niche et la signature de la chaîne). */
        val demande: String = "",
        /** Ta demande parle de ta chaîne (niche, phénix, « mon style »…) : signature, bandeau et symboles de la chaîne appliqués. */
        val suitLaChaine: Boolean = true,
        /** Format narratif de cette vidéo (voir [MontageCreatif.FORMATS]). */
        val formatCreatif: String = "",
        /** AVATAR : nom du personnage enregistré qui dit face caméra le texte de [voixOff] (mot pour mot). */
        val avatar: String = "",
        /** Avatar : voix Gemini (« Puck », « Kore »…) et façon de parler. */
        val voixAvatar: String = "",
        val styleAvatar: String = "",
        /** Avatar : décor (vide = fond simple assorti au personnage). */
        val decor: String = "",
        /** HISTOIRE : le récit à adapter en court-métrage d'animation avec tes personnages (voir [Histoire]). */
        val histoire: String = "",
        /** Identifiant persistant d’un projet d’histoire ; vide au premier lancement. */
        val projetId: String = "",
        /** Nombre de chapitres narratifs dans le projet. */
        val chapitres: Int = 1,
        /** Histoire depuis une image : montage d'images fixes, sans consommer de quota vidéo. */
        val imagesFixes: Boolean = false
    )

    /** Allongement (ms) pour que la voix off finisse 0,6 s avant la fin de la vidéo ; 0 si elle tient déjà, 12 s au plus. */
    internal fun allongement(dureeVoixMs: Long, dureeVideoMs: Long, maximum: Long = 12_000L): Long =
        if (dureeVoixMs <= 0 || dureeVoixMs + 600 <= dureeVideoMs) 0L else min(dureeVoixMs + 600 - dureeVideoMs, maximum)

    private const val POSES_AVATAR = 6

    /** Gestes variés de l'avatar d'un plan à l'autre (le personnage reste identique). */
    private val GESTES = listOf(
        "looking straight into the camera, friendly expression", "leaning slightly forward as if sharing a secret", "raising one hand (or wing) to emphasise a point",
        "smiling warmly, head slightly tilted", "serious and determined expression, chin up", "pointing towards the viewer", "laughing softly, eyes bright",
        "thoughtful expression, looking slightly aside then back at the camera", "arms (or wings) open wide, enthusiastic", "calm and confident, gentle nod"
    )

    /**
     * Scénario d'AVATAR : le personnage face caméra dans chaque plan (gestes variés, même décor), TON texte en voix off mot
     * pour mot, sous-titres ; aucun texte inventé.
     */
    private fun storyboardAvatar(d: Demande, p: Personnages.Personnage, nbPlans: Int): Storyboard {
        val decor = d.decor.ifBlank { "simple softly lit background that matches the character, slight depth of field" }
        // 6 poses au plus (réutilisées avec des cadrages différents) : chacune a sa jumelle « bouche ouverte ».
        val plans = (0 until min(nbPlans, POSES_AVATAR)).map { i ->
            Plan("${p.nom} facing the camera, ${GESTES[i % GESTES.size]}, medium close-up framed from the chest up, face large, well lit and centered, " +
                "mouth (or beak) CLOSED, $decor", "", source = "image")
        }
        val texte = d.voixOff.trim()
        val premiere = texte.split(Regex("(?<=[.!?…])\\s+")).firstOrNull().orEmpty()
        return Storyboard(titre = "${p.nom} — " + premiere.take(50), analyse = "avatar : ${p.nom} dit le texte de l'utilisateur face caméra", plans = plans,
            voixOff = texte, musique = "", paroles = "", legende = premiere.take(150))
    }

    /** Ajoute [enPlusMs] à la fin : la dernière image est tenue plus longtemps, sinon la dernière image du montage est reprise. */
    private fun allonger(segments: MutableList<Segment>, enPlusMs: Long) {
        if (segments.isEmpty() || enPlusMs <= 0) return
        val dernier = segments.last()
        if (dernier.image) { segments[segments.lastIndex] = dernier.copy(dureeMs = dernier.dureeMs + enPlusMs); return }
        val image = segments.lastOrNull { it.image }
        segments += image?.copy(dureeMs = enPlusMs) ?: dernier.copy(dureeMs = min(enPlusMs, dernier.dureeMs), debutMs = 0)
    }

    /** Personnages enregistrés à utiliser pour ce montage (voir [Demande.personnages]). */
    private fun personnagesDe(app: JarvisApp, d: Demande): List<Personnages.Personnage> = d.personnages?.let { noms ->
        Personnages.tous(app).filter { p -> noms.any { Personnages.slug(it) == Personnages.slug(p.nom) } }
    } ?: Personnages.cites(app, d.sujet + " " + d.script + " " + d.histoire)

    private data class Plan(val visuel: String, val texte: String, val recherche: String = "", val source: String = "")
    /** Un plan prêt : image (animée au montage) ou vidéo ; [i] = rang dans le scénario. */
    private data class Media(val i: Int, val fichier: File, val image: Boolean, val texte: String)
    private data class Storyboard(val titre: String, val analyse: String, val plans: List<Plan>, val voixOff: String, val musique: String, val paroles: String, val legende: String,
                                  val signature: String = "", val bandeau: String = "")
    /** Réglages du montage « pro » (voir [MontagePro]). */
    private class Pro(val enveloppe: FloatArray?, val niveauxBouche: ByteArray?, val bouches: Map<String, MontagePro.Bouche>, val avatar: Boolean, val effetsSonores: File?,
                      /** Parties qui bougent (ailes, queue, bonnet…) de chaque pose de l'avatar. */
                      val parties: Map<String, List<Parties.Partie>> = emptyMap())

    private const val CONSIGNE_BOUCHE = "Repère la BOUCHE du personnage principal de cette image (lèvres, gueule ou bec), fermée. Réponds en JSON : " +
        "{\"bouche\": [ymin, xmin, ymax, xmax]} — boîte serrée autour de la bouche seule : d'une commissure à l'autre, de la lèvre du haut " +
        "à la lèvre du bas ; pour un oiseau : le bec entier ; pour un animal : la ligne de la gueule sous la truffe (pas la truffe). " +
        "Coordonnées normalisées de 0 à 1000 par rapport à toute l'image. Si aucune bouche n'est visible (vu de dos, bouche cachée) : \"bouche\": null. " +
        "Ajoute " + Parties.CONSIGNE + " Réponds par un seul objet : {\"bouche\": [...], \"parties\": [...]}."

    /**
     * Gemini regarde la pose de l'avatar : sa bouche (ou son bec) en pixels de l'image — (x0, y0, x1, y1), null si cachée —
     * et ses parties qui peuvent bouger (ailes, queue, bonnet…), en un seul appel.
     */
    private suspend fun analyserPose(app: JarvisApp, pose: File, qui: String? = null): Pair<IntArray?, List<Parties.Partie>> = withContext(Dispatchers.IO) {
        val rien = null to emptyList<Parties.Partie>()
        if (app.store.geminiKeys.none { it.isNotBlank() }) return@withContext rien
        val b = runCatching { android.graphics.BitmapFactory.decodeFile(pose.absolutePath) }.getOrNull() ?: return@withContext rien
        val w = b.width; val h = b.height
        val octets = runCatching {
            val e = 1024f / max(w, h)
            val r = if (e < 1f) Bitmap.createScaledBitmap(b, max(1, (w * e).toInt()), max(1, (h * e).toInt()), true) else b
            java.io.ByteArrayOutputStream().also { r.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        }.getOrNull() ?: return@withContext rien
        val rep = runCatching {
            app.llm.gemini.visionJson("Tu repères précisément des éléments dans une image. Réponds uniquement par l'objet JSON demandé.", octets, "image/jpeg",
                // Plusieurs personnages (histoire) : la bouche de CELUI qui parle.
                if (qui == null) CONSIGNE_BOUCHE else CONSIGNE_BOUCHE.replace("la BOUCHE du personnage principal de cette image", "la BOUCHE de $qui dans cette image")
                    .replace("les parties du personnage principal", "les parties de $qui"))
        }.getOrNull() ?: return@withContext rien
        // Seulement la valeur de « bouche » (sinon la boîte d'une aile pourrait passer pour la bouche).
        val bouche = runCatching { org.json.JSONObject(rep.substring(rep.indexOf('{'), rep.lastIndexOf('}') + 1)).optJSONArray("bouche")?.toString() }
            .getOrNull() ?: if (rep.contains("\"parties\"")) "" else rep
        MontagePro.boiteBouche(bouche, w, h) to Parties.depuis(rep)
    }

    /** Un morceau de la timeline : vidéo (de [debutMs], rognée à [dureeMs]) ou image affichée [dureeMs]. */
    private data class Segment(val fichier: File, val image: Boolean, val dureeMs: Long, val texte: String, val debutMs: Long = 0)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private const val NOTIF = fr.dd.jarvis.work.MontageService.NOTIF
    private val VIDEO = setOf("mp4", "mov", "webm", "mkv", "3gp", "m4v")
    private val IMAGE = setOf("png", "jpg", "jpeg", "webp", "bmp", "heic")

    fun dossier(app: JarvisApp) = VideoGen.dossier(app)

    /** Un seul montage à la fois (fal.ai limite les générations simultanées) ; les suivants attendent leur tour. */
    private val unParUn = kotlinx.coroutines.sync.Mutex()
    private val enAttente = java.util.concurrent.atomic.AtomicInteger(0)
    private val montageEnCours = java.util.concurrent.atomic.AtomicBoolean(false)
    private val travaux = java.util.concurrent.CopyOnWriteArrayList<kotlinx.coroutines.Job>()
    /** Demande d'arrêt : vérifiée à chaque étape et pendant le suivi fal.ai. */
    private val annule = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Arrête le montage en cours et ceux en attente (les générations fal.ai en cours sont annulées). */
    fun annuler(app: JarvisApp): String {
        val n = travaux.count { it.isActive }
        if (n == 0) return "Aucun montage vidéo en cours."
        annule.set(true)
        travaux.forEach { it.cancel() }
        travaux.clear(); enAttente.set(0)
        etape = ""
        fr.dd.jarvis.work.MontageService.arreter(app)
        notifier(app, "⏹️ Montage annulé.", enCours = false)
        return "⏹️ Montage vidéo annulé" + (if (n > 1) " ($n montages)" else "") + "."
    }

    private fun verifierAnnulation() { if (annule.get()) throw kotlinx.coroutines.CancellationException("montage annulé") }

    /** Lance le(s) montage(s) en arrière-plan ; le résultat arrive dans le chat. Renvoie le message immédiat. */
    fun lancer(app: JarvisApp, demandeInitiale: Demande): String {
        val d = if (demandeInitiale.histoire.isNotBlank() && demandeInitiale.projetId.isBlank())
            demandeInitiale.copy(projetId = java.util.UUID.randomUUID().toString().take(12), chapitres = demandeInitiale.chapitres.coerceIn(1, 8))
        else demandeInitiale
        val sansIa = !ImageToVideoGen.disponible(app) && !HfJetons.configure(app) && !VideoProviderGen.disponible(app)
        // Une histoire peut être montée à partir d'images fixes : le quota vidéo ne doit pas bloquer
        // la génération des images ni l'assemblage du film.
        if (sansIa && d.sources.isBlank() && !Stock.disponible(app) && d.histoire.isBlank())
            return "❌ Pour créer des plans vidéo, configure Hugging Face, Gemini (si quota vidéo disponible) ou Dreamina dans Réglages › IA › Images & vidéo — ou donne-moi des vidéos/images existantes à monter (paramètre sources)."
        if (d.histoire.isNotBlank() && !ImageGen.disponible(app))
            return "❌ Le quota vidéo n'est pas nécessaire pour une histoire en images fixes, mais aucun générateur d'images n'est disponible. Configure un compte Cloudflare ou un jeton Hugging Face dans Réglages › IA › Images & vidéo."
        val duree = d.dureeS.coerceIn(5, 180)
        val n = d.nombre.coerceIn(1, 5)
        // Position dans la file : montages en attente + celui en cours.
        val position = enAttente.getAndIncrement() + (if (montageEnCours.get()) 1 else 0) + 1
        if (position == 1) {
            debutMontage = System.currentTimeMillis()
            // Service au premier plan : JARVIS n'est plus gelé par le téléphone pendant le montage, la barre reste affichée.
            fr.dd.jarvis.work.MontageService.titre = "🎬 Montage vidéo en cours"
            fr.dd.jarvis.work.MontageService.debut = debutMontage
            fr.dd.jarvis.work.MontageService.demarrer(app)
            notifier(app, "✍️ Préparation du scénario…", enCours = true)
        }
        val job = scope.launch {
          unParUn.withLock {
           montageEnCours.set(true)
           try {
            annule.set(false)
            if (System.currentTimeMillis() - debutMontage > 5_000) debutMontage = System.currentTimeMillis()   // montage qui attendait son tour
            fr.dd.jarvis.work.MontageService.debut = debutMontage
            fr.dd.jarvis.work.MontageService.demarrer(app)
            enAttente.updateAndGet { (it - 1).coerceAtLeast(0) }
            for (k in 1..n) {
                val prefixe = if (n > 1) "Vidéo $k/$n : " else ""
                val msg = try {
                    creer(app, d.copy(dureeS = duree), k, n) { etape -> notifier(app, prefixe + etape, enCours = true) }
                } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) {
                    "❌ ${prefixe}montage impossible : ${e.message ?: e.javaClass.simpleName}"
                }
                withContext(Dispatchers.Main) { app.chatAjouter(ChatMsg(false, msg)) }
                notifier(app, prefixe + msg.lineSequence().first().take(120), enCours = false)
            }
           } finally {
               montageEnCours.set(false)
               etape = ""
               // Une chanson en préparation garde le service au premier plan.
               if (enAttente.get() == 0 && !Chanson.enCours()) fr.dd.jarvis.work.MontageService.arreter(app)
           }
          }
        }
        travaux.removeAll { !it.isActive }
        travaux += job
        val plans = ceil(duree / 5.0).toInt()
        val agent = if (app.store.geminiKeys.isNotEmpty()) "l'agent Gemini" else "l'agent IA"
        if (d.histoire.isNotBlank() && position == 1) return "📖 Projet vidéo ${d.projetId} lancé en ${d.chapitres.coerceIn(1, 8)} chapitre(s) : je découpe ton récit en plans (environ ${Histoire.nbPlans(duree)}), " +
            "puis je dessine chaque plan avec tes personnages identiques et je donne à chacun SA voix ; " +
            (if (d.imagesFixes) "je monte directement les images fixes, sans utiliser de quota vidéo" else "j'anime par IA autant de plans que le quota gratuit Hugging Face le permet (celui qui parle parle vraiment, gestes, visage), les autres en images animées (bouche synchronisée sur sa voix, ailes…)") +
            (if (d.sousTitres) ", avec les sous-titres" else " (sans texte à l'écran — dis « avec sous-titres » si tu en veux)") +
            ". Ça prend plusieurs minutes : résultat ici (suivi dans la notification)."
        if (d.avatar.isNotBlank() && position == 1) return "🗣️ Avatar lancé : ${d.avatar} va dire ton texte face caméra (vidéo d'environ $duree s, avec sa voix" +
            (if (d.sousTitres) " et les sous-titres" else ", sans texte à l'écran — dis « avec sous-titres » si tu en veux") + "). " +
            "Je dessine ses poses, j'anime celles que le quota gratuit permet (bouche qui bouge), puis je monte le tout : quelques minutes, résultat ici."
        if (position > 1) return "⏳ Un montage vidéo est déjà en cours : celui-ci (${if (n > 1) "$n vidéos" else "1 vidéo"} de $duree s) démarrera juste après " +
            "(position $position dans la file). Les vidéos sont générées l'une après l'autre pour ne pas saturer fal.ai. Dis « annule la vidéo » pour tout arrêter."
        return "🎬 Montage lancé : ${if (n > 1) "$n vidéos" else "1 vidéo"} de $duree s" +
            (if (Stock.disponible(app) && d.plans.lowercase() != "ia") " (plans libres de droits Pexels / Pixabay)" else if (!sansIa) " (≈ $plans plans IA par vidéo)" else "") + ".\n" +
            "✍️ D'abord $agent analyse ta demande et écrit le scénario, puis un prompt précis pour chaque plan (mêmes personnages, décor et style d'un plan à l'autre) ; " +
            "ensuite les plans sont générés et montés à la durée exacte. Ça prend quelques minutes : je t'envoie le résultat ici (suivi dans la notification)." +
            (fr.dd.jarvis.work.SuiviTaches.bloquees(app)?.let { "\n$it" } ?: "")
    }

    /** Reprend un projet d'histoire sauvegardé, sans régénérer le scénario ni les images déjà produites. */
    fun reprendreHistoire(app: JarvisApp, id: String): String {
        val racine = File(app.filesDir, "projets_histoire")
        val identifiant = id.trim().ifBlank {
            racine.listFiles()?.filter { File(it, "projet.json").isFile }
                ?.sortedByDescending { File(it, "projet.json").lastModified() }
                ?.firstOrNull { dossier ->
                    runCatching { !org.json.JSONObject(File(dossier, "projet.json").readText()).optBoolean("termine", false) }.getOrDefault(false)
                }?.name.orEmpty()
        }
        if (identifiant.isBlank()) return "Aucun projet vidéo interrompu à reprendre."
        val dossier = File(racine, identifiant)
        val meta = File(dossier, "projet.json")
        if (!meta.isFile) return "❌ Aucun projet vidéo en attente avec l'identifiant « $id »."
        return runCatching {
            val o = org.json.JSONObject(meta.readText())
            val personnages = o.optJSONArray("personnages")?.let { a -> (0 until a.length()).map { a.optString(it) } }
            lancer(app, Demande(
                sujet = o.optString("titre", "Reprise du projet vidéo"),
                histoire = o.optString("histoire"),
                dureeS = o.optInt("dureeS", 45),
                format = "vertical", musique = o.optString("musique", "auto"), voixOff = "auto",
                tiktok = true, plans = "images", personnages = personnages,
                demande = o.optString("demande"), sousTitres = o.optBoolean("sousTitres", false),
                projetId = identifiant, chapitres = o.optInt("chapitres", 1),
                imagesFixes = o.optBoolean("imagesFixes", false)
            ))
        }.getOrElse { "❌ Impossible de reprendre le projet vidéo : ${it.message ?: "fichier de sauvegarde illisible"}." }
    }

    private fun notifier(app: JarvisApp, texte: String, enCours: Boolean) {
        if (enCours) {
            etape = texte
            fr.dd.jarvis.work.MontageService.texte = texte
            fr.dd.jarvis.work.SuiviTaches.enCours(app, NOTIF, "🎬 Montage vidéo en cours", texte, avancement(texte), debutMontage)
        } else fr.dd.jarvis.work.SuiviTaches.termine(app, NOTIF, "🎬 Montage vidéo terminé", texte)
    }

    /** Début du montage en cours et son étape (pour « où en est la vidéo ? » et le chronomètre de la notification). */
    @Volatile private var debutMontage = 0L
    @Volatile private var etape = ""

    /** « 🎨 Plan 3/9… » → (3, 9) pour la barre de progression (le dernier « n/N » du texte). */
    internal fun avancement(texte: String): Pair<Int, Int>? = Regex("(\\d+)\\s*/\\s*(\\d+)").findAll(texte).lastOrNull()?.let { m ->
        val a = m.groupValues[1].toInt(); val b = m.groupValues[2].toInt()
        if (b in 1..500 && a in 0..b) a to b else null
    }

    /** Un montage tourne ou attend son tour. */
    fun occupe() = montageEnCours.get() || enAttente.get() > 0

    /** Où en est le montage : étape en cours, depuis combien de temps, montages en attente. */
    fun etat(app: JarvisApp): String {
        if (!montageEnCours.get() && enAttente.get() == 0) return "Aucun montage vidéo en cours." + (if (travaux.none { it.isActive }) "" else " (un montage se termine)")
        val minutes = ((System.currentTimeMillis() - debutMontage) / 60_000).coerceAtLeast(0)
        return "🎬 Montage en cours depuis ${if (minutes < 1) "moins d'une minute" else "$minutes min"} : ${etape.ifBlank { "préparation…" }}" +
            (if (enAttente.get() > 0) "\n⏳ ${enAttente.get()} autre${if (enAttente.get() > 1) "s" else ""} en attente." else "") +
            (if (fr.dd.jarvis.work.MontageService.actif) "" else "\n" + (fr.dd.jarvis.work.SuiviTaches.bloquees(app)
                ?: "ℹ️ Le suivi au premier plan n'a pas pu démarrer : garde JARVIS ouvert ou autorise-le sans restriction de batterie pour que le montage ne soit pas mis en pause.")) +
            "\nDis « annule la vidéo » pour l'arrêter."
    }

    // ------------------------------------------------------------------ un montage complet

    /**
     * Fabrique la vidéo. ATTENTION : garder cette fonction découpée en fonctions locales (rassemblerPlans, preparerBouches,
     * essayerExports…) : d'un seul bloc elle dépassait 80 000 instructions et D8 la compilait de travers — Android la
     * refusait au lancement (« Verifier rejected class … Montage.creer »). tools/verif_dex.py le contrôle dans le build.
     */
    private suspend fun creer(app: JarvisApp, d: Demande, k: Int, n: Int, progres: (String) -> Unit): String {
        val ms = d.dureeS * 1000L
        // TikTok/Reels/Shorts sont toujours rendus en 9:16, même si le modèle transmet par erreur « horizontal ».
        val vertical = d.tiktok || !d.format.trim().lowercase().let { it.startsWith("hori") || it == "16:9" || it.startsWith("pays") }
        // TikTok : 1080 × 1920 (format recommandé par TikTok) ; sinon 720p. Repli en 720p si le téléphone refuse.
        val (largeur, hauteur) = if (d.tiktok) 1080 to 1920 else if (vertical) 720 to 1280 else 1280 to 720
        val travail = if (d.histoire.isNotBlank() && d.projetId.isNotBlank())
            File(File(app.filesDir, "projets_histoire"), d.projetId).apply { mkdirs() }
        else File(app.cacheDir, "montage_${System.currentTimeMillis()}").apply { mkdirs() }
        // Histoire : un court-métrage d'après TON récit, avec tes personnages (son propre découpage, mêmes finitions).
        if (d.histoire.isNotBlank()) return creerHistoire(app, d, travail, largeur, hauteur, vertical, progres)

        // 0. TikTok : niche, style, bandeau, concurrents et images modèles détectés depuis tes vidéos (chaque semaine).
        var d = d
        if (d.tiktok) {
            if (TikTokAuto.possible(app) && TikTokAuto.aRafraichir(app)) { progres("🔍 Analyse de ta chaîne TikTok…"); TikTokAuto.siBesoin(app) }
            val niche = app.store.tiktokNiche.value.trim()
            // Ta demande parle-t-elle de ta chaîne ? Sinon : ni signature, ni bandeau habituel, ni phénix imposés — ta demande seule.
            val suit = MontageCreatif.lieeALaChaine(d.demande.ifBlank { d.sujet + " " + d.script }, niche)
            d = d.copy(
                style = if (suit) d.style.ifBlank { app.store.tiktokStyle.value.trim() } else "",
                signature = if (suit) d.signature else "",
                suitLaChaine = suit,
                sujet = if (niche.isNotBlank() && Regex("(?i)\\bniche\\b").containsMatchIn(d.sujet) && !d.sujet.contains(niche)) d.sujet + " — niche du compte : $niche" else d.sujet
            )
        }
        // Avatar : le personnage dit TON texte face caméra — ni signature, ni bandeau, ni symboles de la chaîne.
        val avatar = if (d.avatar.isNotBlank()) Personnages.trouver(app, d.avatar) else null
        if (d.avatar.isNotBlank() && avatar == null) { travail.deleteRecursively(); return "❌ Aucun personnage « ${d.avatar} » enregistré (Plus › Personnages)." }
        if (avatar != null) d = d.copy(style = "", signature = "", suitLaChaine = false, personnages = listOf(avatar.nom), plans = "images")
        // Un format narratif différent des dernières vidéos (sauf variantes d'une même série : chacune le sien).
        else if (d.formatCreatif.isBlank()) d = d.copy(formatCreatif = MontageCreatif.choisirFormat(MontageCreatif.historique(app).map { it.format }))
        // 1. Scénario : plans (visuel + texte à l'écran), voix off, musique, paroles, légende.
        progres("✍️ Écriture du scénario…")
        val existants = resoudreSources(app, d.sources, travail)
        // TikTok : un plan toutes les ~4 s (rythme de tes vidéos, plans plus longs et plus lisibles) ; ailleurs toutes les ~5 s.
        val nbPlans = if (d.tiktok) ceil(d.dureeS / 4.0).toInt().coerceIn(3, 12) else max(2, ceil(d.dureeS / 5.0).toInt())
        val sb = if (avatar != null) storyboardAvatar(d, avatar, nbPlans) else storyboard(app, d, nbPlans, k, n, progres)
        // L'analyse éditoriale préalable est une étape obligatoire : ne dépense aucun crédit
        // et ne génère aucun plan si l'agent d'analyse n'a pas produit de résultat exploitable.
        if (sb.analyse.isBlank()) {
            travail.deleteRecursively()
            return "❌ Analyse préalable impossible : aucun plan vidéo n'a été généré. Réessaie lorsque l'agent d'analyse sera disponible."
        }

        // 2. Plans IA pour compléter la durée (en parallèle, 3 à la fois).
        val dureeExistants = existants.sumOf { (f, image) -> if (image) 3500L else dureeMs(f) ?: 0L }
        val manqueTotal = (ms - dureeExistants).coerceAtLeast(0)
        val echecs = mutableListOf<String>()
        // Personnages récurrents enregistrés que ta demande nomme, et si le scénario les a placés dans des plans (par leur
        // nom ou leur espèce : « the phoenix… » désigne le phénix demandé).
        val personnagesDemande = personnagesDe(app, d)
        val personnagesNommes = sb.plans.any { Personnages.duPlan(personnagesDemande, it.visuel).isNotEmpty() }
        val heros = personnagesDemande.firstOrNull()
        // 1b. Signature de la chaîne (ouverture et fin) : tes images / vidéos, sinon une image générée (Cloudflare, gratuit).
        // Personnage demandé : c'est LUI en ouverture et en fin (jamais un autre phénix de la chaîne).
        suspend fun faireSignature(): List<Pair<File, Boolean>> = when {
            heros != null && (d.signature.isNotBlank() || (d.style.isNotBlank() && sb.signature.isNotBlank())) -> {
                progres("🎨 Ouverture et fin avec ${heros.nom}…")
                val ref = File(heros.reference).takeIf { it.isFile }
                val prompt = "Use the character from the reference image: ${heros.nom} must look EXACTLY the same (same species, body shape, face, colours, " +
                    "clothes and accessories). " + Personnages.decrire(sansPersonnagesProteges(sb.signature.ifBlank { "${heros.nom} in an epic heroic pose" }), listOf(heros)) +
                    ", epic, highly detailed, ${if (vertical) "vertical portrait 9:16" else "horizontal 16:9"} composition, no text, no letters"
                val genere = if (ref != null && ImageGen.disponible(app)) runCatching {
                    ImageGen.generate(app, prompt, "flux-2-klein-4b", if (vertical) 768 else 1344, if (vertical) 1344 else 768, huggingFace = false,
                        references = listOf(ref), referencesObligatoires = true).first
                }.getOrNull() else null
                listOfNotNull((genere ?: File(heros.image).takeIf { it.isFile })?.let { it to true })
            }
            d.signature.isNotBlank() -> resoudreSources(app, d.signature, travail).take(2)
                .also { if (it.isEmpty()) echecs += "signature : rien trouvé dans « ${d.signature.take(60)} »" }
            d.style.isNotBlank() && sb.signature.isNotBlank() && ImageGen.disponible(app) -> {
                progres("🎨 Image de signature (${d.style.take(40)})…")
                runCatching { listOf(ImageGen.generate(app, sansPersonnagesProteges(sb.signature) + ", epic, highly detailed, ${if (vertical) "vertical portrait 9:16" else "horizontal 16:9"} composition, no text, no letters",
                    "flux-2-klein-4b", if (vertical) 768 else 1344, if (vertical) 1344 else 768, huggingFace = false).first to true) }
                    .recoverCatching { listOfNotNull(ImageGen.banque(app, sb.signature, emptySet()).firstOrNull()?.let { it to true }).ifEmpty { throw it } }
                    .getOrElse { echecs += "image de signature : ${it.message?.take(160)}"; emptyList() }
            }
            d.style.isNotBlank() && sb.signature.isNotBlank() -> { echecs += "image de signature : ajoute un compte Cloudflare ou ton jeton Hugging Face (Réglages › IA › Images & vidéo), ou tes images dans Réglages › TikTok"; emptyList() }
            else -> emptyList()
        }
        val signature = faireSignature()
        // 2a. Un média par plan du scénario, gratuit : image générée (Cloudflare) pour un symbole ou une allégorie (« phénix
        // tricolore au-dessus de Paris »), plan réel libre de droits (Pixabay / Pexels) pour une scène filmable.
        // « mixte » : images ET plans libres de droits demandés par toi (Pixabay accepté, pas de garde-fou hors sujet).
        val mixte = d.plans.trim().lowercase() == "mixte"
        val modePlans = if (mixte) "auto" else d.plans.trim().lowercase()
        val credits = mutableListOf<Stock.Clip>()
        // Images : Cloudflare (quota gratuit du jour), puis tes images IA déjà faites sur le même sujet (banque JARVIS),
        // puis photos libres de droits vraiment pertinentes. Hugging Face n'est pas utilisé ici : son petit quota gratuit
        // sert à animer les images.
        val cfOk = app.store.cfAccounts.any { it.contains(':') }
        fun veutImage(p: Plan) = (cfOk || Stock.disponible(app)) && when (modePlans) {
            "images" -> true
            "stock", "ia" -> false
            else -> p.source == "image" || !Stock.disponible(app)
        }
        val medias = mutableListOf<Media>()
        val pris = mutableSetOf<String>()
        val imagesParPlan = HashMap<Int, File>()
        val banqueUtilisee = mutableSetOf<String>()
        var depuisBanque = 0
        // Plans voulus en image (symbole, allégorie) mais remplis par une photo ou un plan libre de droits : hors sujet probable.
        var imagesVoulues = 0
        var horsSujet = 0
        // Comptes Cloudflare tous hors service dès le départ (quota du jour, jeton refusé) : la raison exacte, compte par compte.
        val cfHorsService = cfOk && ImageGen.cloudflareHorsService(app)
        var raisonImages = if (cfHorsService) ImageGen.etatCloudflare(app) else ""
        // Plus aucun compte Cloudflare utilisable aujourd'hui : inutile de redemander une image IA à chaque plan.
        var imagesIaEpuisees = !cfOk || cfHorsService
        // Images refusées par le filtre automatique de Cloudflare, et poses où le personnage était méconnaissable.
        var imagesFiltrees = 0
        var posesRatees = 0
        // Poses réussies du personnage dans CE montage : reprises à la place d'une pose ratée (plutôt que sa fiche).
        val posesPerso = mutableListOf<File>()
        // Images modèles : miniatures de tes vidéos les plus vues (même phénix, mêmes couleurs, même ambiance) et la
        // première image de ce montage (le même sujet d'un plan à l'autre).
        val modelesChaine = if (d.tiktok && d.suitLaChaine) TikTokAuto.references(app).take(3) else emptyList()
        var modeleMontage: File? = null
        // Sujet récurrent de la chaîne (le phénix tricolore…) imposé aux plans qui n'en montrent aucun symbole.
        val ancre = if (!d.tiktok || !d.suitLaChaine) "" else app.store.tiktokStyle.value.trim().takeIf { it.isNotBlank() && it.length <= 220 && Regex("(?i)[a-z]").containsMatchIn(it) }
            ?: if (Regex("(?i)ph[ée]nix|phoenix").containsMatchIn(d.sujet + " " + d.style)) ANCRE_PHENIX else ""
        suspend fun image(rang: Int, p: Plan): File? = imagesParPlan[rang] ?: if (imagesIaEpuisees) null else runCatching {
            // Personnages récurrents nommés dans ce plan (ou, si le scénario ne les a nommés nulle part, ceux de la demande) :
            // leur image de référence passe en premier, pour qu'ils aient la même apparence dans chaque plan et chaque vidéo.
            val perso = Personnages.duPlan(personnagesDemande, p.visuel).ifEmpty { if (personnagesNommes) emptyList() else personnagesDemande }.take(2)
            val refsPerso = perso.map { File(it.reference) }.filter { it.isFile }
            // Plan avec le personnage : SA fiche est le seul modèle (les miniatures de la chaîne, d'autres phénix, le
            // déformaient) ; plan sans lui : palette de la chaîne et de ce montage.
            val modeles = if (refsPerso.isNotEmpty()) refsPerso else (modelesChaine + listOfNotNull(modeleMontage)).take(4)
            val visuel = Personnages.decrire(sansPersonnagesProteges(p.visuel), perso)
            val prompt = (if (refsPerso.isNotEmpty()) "Use the character${if (refsPerso.size > 1) "s" else ""} from the reference image${if (refsPerso.size > 1) "s" else ""}: " +
                    "${perso.joinToString(" and ") { it.nom }} must look EXACTLY the same (same species, body shape, face, colours, clothes and accessories); " +
                    "only the pose, action, camera angle and setting change. " else "") +
                (if (refsPerso.isEmpty() && modeles.isNotEmpty()) "Keep the same color palette, lighting and mood as the reference images. " else "") +
                interdits(ancrer(visuel, ancre), avecPersonnages = perso.isNotEmpty()) +
                ", ${if (vertical) "vertical portrait 9:16" else "horizontal 16:9"} composition, cinematic lighting, highly detailed"
            // Image directement au bon format et nette (FLUX.2 klein 4B : ≈ 10 fois moins de quota que le 9B).
            suspend fun dessiner(pr: String) = ImageGen.generate(app, pr, "flux-2-klein-4b", if (vertical) 768 else 1344, if (vertical) 1344 else 768,
                huggingFace = false, references = modeles, referencesObligatoires = refsPerso.isNotEmpty()).first
            // Le filtre automatique de Cloudflare refuse parfois une image anodine (« flagged ») : un second essai, formulé autrement.
            val prudent = "$prompt, wholesome family-friendly cartoon illustration, different composition"
            // Seuls les refus qui persistent après le second essai sont comptés (un refus rattrapé n'est pas un problème).
            var f = runCatching { dessiner(prompt) }.recoverCatching { e ->
                if (ImageGen.refusFiltre(e.message.orEmpty())) { imagesFiltrees++; dessiner(prudent).also { imagesFiltrees-- } } else throw e
            }.getOrThrow()
            // Personnage redessiné méconnaissable (un humain à la place du phénix…) : refait une fois, sinon son image enregistrée.
            if (perso.isNotEmpty() && Personnages.memePersonnage(app, File(perso.first().image), f) == false) {
                progres("🔁 ${perso.first().nom} mal redessiné : nouvel essai…")
                f = dessiner("IMPORTANT: the main character is ${perso.first().nom}, exactly the ${Personnages.espece(perso.first()) ?: "character"} of the reference image, " +
                    "never a human. $prompt")
                if (Personnages.memePersonnage(app, File(perso.first().image), f) == false) { posesRatees++; throw IllegalStateException("personnage méconnaissable") }
            }
            if (perso.isNotEmpty()) posesPerso += f
            f.also { if (modeleMontage == null && refsPerso.isEmpty()) modeleMontage = ImageGen.reference(it, File(travail, "modele_montage.jpg")) }
        }.onFailure {
            if (it.message == "personnage méconnaissable") return@onFailure
            // Seulement quand AUCUN compte ne peut plus servir (pas sur un seul compte refusé : les autres continuent).
            if (ImageGen.cloudflareHorsService(app)) { imagesIaEpuisees = true; raisonImages = it.message?.take(400).orEmpty() }
            else if (raisonImages.isBlank()) raisonImages = it.message?.take(400).orEmpty()
        }.getOrNull()?.also { imagesParPlan[rang] = it }
        // Personnage demandé mais pas de nouvelle image possible (quota du jour) : son image enregistrée, plutôt qu'une image
        // de la banque où il n'est pas.
        var personnageFige = 0
        fun imagePersonnage(rang: Int, p: Plan): File? {
            if (personnagesDemande.isEmpty()) return null
            val perso = Personnages.duPlan(personnagesDemande, p.visuel).ifEmpty { if (personnagesNommes) emptyList() else personnagesDemande }.firstOrNull() ?: return null
            return File(perso.image).takeIf { it.isFile }?.also { imagesParPlan[rang] = it; personnageFige++ }
        }
        // Image IA déjà faite par JARVIS sur le même sujet (jamais deux fois la même dans une vidéo).
        fun banque(rang: Int, p: Plan): File? = imagesParPlan[rang] ?: ImageGen.banque(app, p.visuel, banqueUtilisee).firstOrNull()?.also {
            banqueUtilisee += it.name; imagesParPlan[rang] = it; depuisBanque++
        }
        // Photo ou illustration libre de droits (Pexels / Pixabay), seulement si elle montre vraiment le sujet.
        suspend fun photo(i: Int, p: Plan): File? {
            if (!Stock.disponible(app)) return null
            val requetes = listOf(p.recherche, Stock.motsCles(p.visuel), Stock.motsCles(p.visuel, 2)).filter { it.isNotBlank() }.distinct()
            // TikTok : la photo doit montrer un symbole de la niche (drapeau, monument, phénix…), pas seulement les mots du plan.
            val exige = if (d.tiktok && ancre.isNotBlank()) SYMBOLES else null
            val clip = requetes.firstNotNullOfOrNull { q -> Stock.chercherImage(app, q, vertical, pris, illustration = p.source == "image", exige = exige) }
                ?: Stock.motsClesFr(d.sujet).let { mots -> listOf(mots.joinToString(" "), mots.firstOrNull().orEmpty()) }
                    .filter { it.isNotBlank() }.distinct().firstNotNullOfOrNull { q -> Stock.chercherImage(app, q, vertical, pris, francais = true, illustration = p.source == "image", exige = exige) }
            val f = clip?.let { Stock.telecharger(it, File(travail, "photo_$i.jpg")) }?.takeIf { imageUtilisable(it) }
            if (clip != null && f != null) credits += clip
            return f
        }
        suspend fun reel(i: Int, p: Plan): File? {
            val requetes = listOf(p.recherche, Stock.motsCles(p.visuel), Stock.motsCles(p.visuel, 2)).filter { it.isNotBlank() }.distinct()
            val clip = requetes.firstNotNullOfOrNull { q -> Stock.chercher(app, q, vertical, pris, strict = d.tiktok) }
                // Rien en anglais : mots du sujet en français (Pixabay et Pexels cherchent aussi en français).
                ?: Stock.motsClesFr(d.sujet).let { mots -> listOf(mots.joinToString(" "), mots.firstOrNull().orEmpty()) }
                    .filter { it.isNotBlank() }.distinct().firstNotNullOfOrNull { q -> Stock.chercher(app, q, vertical, pris, francais = true, strict = d.tiktok) }
            val f = clip?.let { Stock.telecharger(it, File(travail, "stock_$i.mp4")) }
            if (clip != null && f != null) credits += clip
            return f
        }
        // (Fonction locale : compilée à part, pour que creer reste d'une taille que le vérificateur d'Android accepte.)
        suspend fun rassemblerPlans(): String? {
        if (manqueTotal > 0 && modePlans != "ia" && (Stock.disponible(app) || cfOk)) {
            val nb = if (d.tiktok) ceil(manqueTotal / 4000.0).toInt().coerceIn(1, 12) else max(1, ceil(manqueTotal / 4000.0).toInt())
            for (i in 0 until nb) {
                verifierAnnulation()
                val rang = (existants.size + i) % sb.plans.size
                val p = sb.plans[rang]
                val img = veutImage(p)
                progres(if (img) "🎨 Image ${i + 1}/$nb" + (if (imagesIaEpuisees) " (banque JARVIS / photo libre de droits)…" else "…") else "🎞️ Plan ${i + 1}/$nb libre de droits (Pixabay / Pexels)…")
                // Source préférée, puis les autres si elle ne donne rien (jamais de trou dans la vidéo) :
                // image IA → banque JARVIS → photo libre de droits → plan vidéo libre de droits.
                val m = if (img) {
                    imagesVoulues++
                    (image(rang, p) ?: imagePersonnage(rang, p) ?: banque(rang, p))?.let { Media(i, it, true, p.texte) }
                        ?: (photo(i, p)?.let { Media(i, it, true, p.texte) }
                            ?: (if (Stock.disponible(app) && modePlans != "images") reel(i, p)?.let { Media(i, it, false, p.texte) } else null))
                            ?.also { horsSujet++ }
                } else (if (Stock.disponible(app)) reel(i, p)?.let { Media(i, it, false, p.texte) } else null)
                    ?: (if (modePlans != "stock") (image(rang, p) ?: imagePersonnage(rang, p) ?: banque(rang, p) ?: photo(i, p))?.let { Media(i, it, true, p.texte) } else null)
                // TikTok : rien de pertinent pour ce plan → une image déjà retenue de CE montage (autre mouvement), jamais un plan hors sujet.
                val retenu = m ?: if (d.tiktok && img) medias.filter { it.image }.let { l -> l.getOrNull(i % maxOf(1, l.size)) }?.let { Media(i, it.fichier, true, p.texte) } else null
                if (retenu != null) medias += retenu
            }
            // Pose ratée ou refusée : une autre pose réussie de ce montage (autre cadrage au montage) plutôt que sa fiche
            // reprise telle quelle, si possible jamais la même image que le plan d'avant.
            val fiches = personnagesDemande.map { File(it.image) }.toSet()
            if (personnageFige > 0 && posesPerso.isNotEmpty()) {
                var k = 0
                for (idx in medias.indices) if (medias[idx].fichier in fiches) {
                    var choix = posesPerso[k++ % posesPerso.size]
                    if (posesPerso.size > 1 && idx > 0 && medias[idx - 1].fichier == choix) choix = posesPerso[k++ % posesPerso.size]
                    medias[idx] = medias[idx].copy(fichier = choix)
                }
                personnageFige = medias.count { it.fichier in fiches }
            }
            val noms = personnagesDemande.joinToString(" et ") { it.nom }
            if (personnageFige > 0) echecs += "$noms : son image enregistrée est reprise telle quelle dans $personnageFige plan${if (personnageFige > 1) "s" else ""} " + when {
                imagesIaEpuisees -> "(plus aucun compte Cloudflare utilisable pour de nouvelles poses aujourd'hui — détail ci-dessous)"
                posesRatees > 0 -> "(nouvelle pose ratée : il était redessiné méconnaissable)"
                else -> "(nouvelle pose refusée par le générateur d'images)"
            }
            if (imagesFiltrees > 0) echecs += "$imagesFiltrees image${if (imagesFiltrees > 1) "s" else ""} refusée${if (imagesFiltrees > 1) "s" else ""} par le filtre " +
                "automatique de Cloudflare même reformulée${if (imagesFiltrees > 1) "s" else ""} (faux positif fréquent) : remplacée${if (imagesFiltrees > 1) "s" else ""} par une autre image du montage"
            // Un refus ponctuel (filtre, pose ratée) n'est pas une panne : on ne signale « indisponibles » que pour un vrai blocage.
            if (raisonImages.isNotBlank() && !Regex("(?i)flagged|choose another prompt").containsMatchIn(raisonImages)) echecs += "images IA indisponibles (" + raisonImages + ")" +
                (if (depuisBanque > 0) " : $depuisBanque reprise${if (depuisBanque > 1) "s" else ""} de ta banque d'images JARVIS sur le même sujet" else "")
            if (medias.isEmpty()) echecs += "aucune image ni aucun plan libre de droits obtenu"
            // Garde-fou : les images IA étaient prévues mais la plupart ont dû être remplacées par des photos au hasard.
            // Mieux vaut ne pas livrer une vidéo hors sujet (dis « avec Pixabay » pour l'accepter quand même).
            if (cfOk && !mixte && modePlans != "stock" && imagesVoulues >= 2 && horsSujet * 2 > imagesVoulues) {
                travail.deleteRecursively()
                return horsSujetMessage(raisonImages, horsSujet, imagesVoulues, d.sujet)
            }
        }
        return null
        }
        rassemblerPlans()?.let { return it }
        // 2b. Vraie animation IA des images (Hugging Face Wan 2.2, quota GPU gratuit du jour : 3 images au plus, 10 min
        // en tout) ; une image non animée l'est au montage (zoom / travelling).
        // Avatar : pas d'animation IA (elle fait bouger la bouche au hasard) ; sa bouche suit la voix au montage.
        val aAnimer = if (avatar != null) emptyList() else medias.filter { it.image }.take(3)
        var animees = 0
        suspend fun animerImages() {
        if (aAnimer.isNotEmpty() && d.tiktok && modePlans != "stock") {
            if (!HfJetons.configure(app)) echecs += "animation IA des images : ajoute ton jeton Hugging Face gratuit (Réglages › IA › Images & vidéo) pour de vraies images animées"
            else {
                val limite = System.currentTimeMillis() + (if (avatar != null) 15 else 10) * 60_000L
                for ((k, m) in aAnimer.withIndex()) {
                    val reste = limite - System.currentTimeMillis()
                    if (reste < 60_000L) break
                    progres("🎥 Animation IA de l'image ${k + 1}/${aAnimer.size} (Hugging Face, quota gratuit)…")
                    val prompt = if (avatar != null) "Animate this exact image: ${avatar.nom} talks to the camera, its mouth (or beak) opens and closes in rhythm " +
                        "as if speaking, expressive face and eyes, small natural head movements and gestures, static camera, keep exactly the same character " +
                        "design, colours and background, no text."
                    else sansPersonnagesProteges(sb.plans.getOrNull((existants.size + m.i) % sb.plans.size)?.visuel.orEmpty()) +
                        ". Animate this exact image: flames flicker, feathers and smoke move, embers fly, slow epic camera push-in, keep the composition, no text."
                    val clip = withTimeoutOrNull(reste) {
                        runCatching { withContext(Dispatchers.IO) { VideoGen.genereClip(app, prompt, 4, vertical, image = m.fichier) } }
                            .onFailure { echecs += "animation IA de l'image ${k + 1} : ${it.message?.take(110)}" }.getOrNull()
                    }
                    if (clip == null || clip.size <= 10_000) break   // quota épuisé ou service indisponible : inutile d'insister
                    // Hugging Face rend 16 images/s : sous le minimum de TikTok (23) → converti en 30 images/s constants.
                    val brut = File(travail, "anime_${m.i}_16.mp4").apply { writeBytes(clip) }
                    val f = runCatching { en30ips(app, brut, travail) }.getOrNull() ?: brut
                    medias[medias.indexOf(m)] = m.copy(fichier = f, image = false)
                    animees++
                }
            }
        }
        }
        animerImages()
        // Plans trouvés (images ou réels) : ils couvrent toute la durée, sans compléter par une IA vidéo payante
        // (fal.ai) ou sans quota gratuit (Gemini). L'IA vidéo ne sert qu'en l'absence de tout plan.
        val clipsStock = medias
        val manque = if (modePlans == "stock" || modePlans == "images" || (modePlans == "auto" && medias.isNotEmpty())) 0L else manqueTotal
        val iaPossible = ImageToVideoGen.disponible(app) || HfJetons.configure(app) || VideoProviderGen.disponible(app)
        suspend fun plansIa(): List<Triple<Int, File, String>> = if (manque > 0 && iaPossible) {
            val nb = max(1, ceil(manque / 5000.0).toInt())
            val dureeClip = (manque / 1000.0 / nb).coerceIn(2.0, 5.0)
            // Les plans IA prennent la suite des médias existants et des plans libres de droits dans le scénario.
            val decalage = existants.size + clipsStock.size
            val plans = List(nb) { i -> sb.plans[(decalage + i) % sb.plans.size].let { p -> if (decalage + i >= sb.plans.size) p.copy(visuel = p.visuel + ", different camera angle") else p } }
            progres("✅ Scénario prêt : « ${sb.titre.take(50)} » — génération de $nb plans…")
            // Suivi par plan (file d'attente / en cours / terminé), résumé dans la notification au plus une fois par seconde.
            val etats = java.util.concurrent.ConcurrentHashMap<Int, String>()
            val debutPlans = System.currentTimeMillis()
            var derniereMaj = 0L
            val fileBloquee = java.util.concurrent.atomic.AtomicBoolean(false)
            var dernierEchec = ""
            fun resume(force: Boolean = false) {
                val t = System.currentTimeMillis()
                if (!force && t - derniereMaj < 1000) return
                derniereMaj = t
                val v = etats.values
                val ecoule = (t - debutPlans) / 1000
                val actuel = etats.entries.firstOrNull { it.value == "en cours" || it.value.startsWith("file") }
                progres("🎥 Plans IA : ${v.count { it == "ok" }}/$nb terminés" +
                    (actuel?.let { " · plan ${it.key + 1} " + (if (it.value == "en cours") "en génération" else "en file d'attente") } ?: "") +
                    v.count { it == "échec" }.let { if (it > 0) " · $it échec(s)" else "" } +
                    " · ${ecoule / 60} min ${"%02d".format(ecoule % 60)}" +
                    (if (dernierEchec.isNotBlank()) "\nDernier échec : ${dernierEchec.take(140)}" else ""))
            }
            // Un plan à la fois : fal.ai limite les générations simultanées par compte, les autres restaient en file.
            val sem = Semaphore(1)
            // Minuteur : la notification avance même quand fal.ai ne répond rien de nouveau.
            val minuteur = scope.launch { while (true) { kotlinx.coroutines.delay(5000); resume(force = true) } }
            coroutineScopeAsync(plans.mapIndexed { i, p ->
                suspend {
                    sem.withPermit {
                        suspend fun essai() = runCatching {
                            verifierAnnulation()
                            if (fileBloquee.get()) throw IllegalStateException("annulé : la file fal.ai ne démarre pas")
                            etats[i] = "file"; resume(force = true)
                            val bytes = if (ImageToVideoGen.disponible(app)) ImageToVideoGen.clipTexte(app, p.visuel, dureeClip, if (vertical) "9:16" else "16:9",
                                suivi = { e -> verifierAnnulation(); etats[i] = if (e.startsWith("file")) "file" else "en cours"; resume() },
                                limiteMs = 6 * 60_000L, limiteFileMs = 10 * 60_000L)
                            else try { VideoGen.genereClip(app, p.visuel, dureeClip.toInt(), vertical) }
                            catch (hf: Exception) { VideoProviderGen.genererClipSecours(app, p.visuel, dureeClip.toInt(), vertical) ?: throw hf }
                            File(travail, "plan_$i.mp4").apply { writeBytes(bytes) }
                        }
                        var r = essai()
                        // Erreur passagère (réseau, 5xx, génération trop longue) : un nouvel essai ; pas pour la file bloquée ou un refus.
                        val passagere = r.exceptionOrNull()?.let { e ->
                            e !is kotlinx.coroutines.CancellationException && !e.message.orEmpty().contains("file d'attente") && !annule.get() &&
                                (e !is ApiException || e.code >= 500 || e.code == 408 || e.code == 0)
                        } == true
                        if (passagere) r = essai()
                        r.exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) { minuteur.cancel(); throw it } }
                        r.onFailure {
                            dernierEchec = "plan ${i + 1} : ${it.message?.take(160)}"
                            echecs += dernierEchec
                            // Une demande jamais démarrée : inutile d'empiler les suivantes.
                            if (it.message.orEmpty().contains("file d'attente")) fileBloquee.set(true)
                        }
                        etats[i] = if (r.isSuccess) "ok" else "échec"; resume(force = true)
                        r.getOrNull()?.let { Triple(i, it, p.texte) }
                    }
                }
            }).filterNotNull().sortedBy { it.first }.also { minuteur.cancel() }
        } else emptyList()
        val clipsIa = plansIa()
        verifierAnnulation()

        // 3. Timeline exacte : existants puis plans IA, en boucle si besoin, dernier morceau rogné pour tomber juste.
        val briques = (existants.mapIndexed { i, (f, image) -> Triple(f, image, sb.plans.getOrNull(i)?.texte.orEmpty()) } +
            clipsStock.sortedBy { it.i }.map { Triple(it.fichier, it.image, it.texte) } + clipsIa.map { (_, f, t) -> Triple(f, false, t) })
            .ifEmpty { signature.map { (f, image) -> Triple(f, image, sb.plans.firstOrNull()?.texte.orEmpty()) } }
        if (briques.isEmpty()) return "❌ Aucun plan n'a pu être créé" + (if (echecs.isNotEmpty()) " :\n- " + regrouper(echecs).joinToString("\n- ") else ".")
        val segments = mutableListOf<Segment>()
        // Signature : ouverture (et fin dès 15 s), 2,5 s chacune ; le milieu est rempli par les plans.
        val ouverture = signature.firstOrNull()
        val fin = signature.lastOrNull()?.takeIf { ms >= 15_000 }
        val dureeSignature = 2_500L
        val milieu = ms - (if (ouverture != null) dureeSignature else 0) - (if (fin != null) dureeSignature else 0)
        if (ouverture != null) segments += Segment(ouverture.first, ouverture.second, dureeSignature, if (d.textes) sb.plans.firstOrNull()?.texte.orEmpty() else "")
        var total = 0L; var i = 0
        // TikTok : coupes de 3,5 s au plus ; un plan réutilisé reprend là où il s'était arrêté (pas deux fois la même image).
        val maxParMorceau = if (d.tiktok) 4_000L else if (briques.size >= 3) max(4000L, milieu / briques.size * 2) else milieu
        val consomme = HashMap<File, Long>()
        while (total < milieu && i < 400) {
            val (f, image, texte) = briques[i % briques.size]
            val naturel = if (image) min(4000L, milieu) else (dureeMs(f) ?: 5000L)
            val debut = if (image) 0L else (consomme[f] ?: 0L).let { if (it + 1_500 > naturel) 0L else it }
            val duree = min(min(naturel - debut, maxParMorceau), milieu - total)
            if (duree >= 300) { segments += Segment(f, image, duree, if (d.textes) texte else "", debut); consomme[f] = debut + duree }
            total += max(duree, 300L); i++
        }
        if (fin != null) segments += Segment(fin.first, fin.second, dureeSignature, if (d.textes) sb.plans.lastOrNull()?.texte.orEmpty() else "")

        // 4. Voix off (synthèse vocale du téléphone) et musique.
        // Une chanson n'est possible qu'avec un générateur de musique (fal.ai) : sinon, voix off (jamais une vidéo muette).
        val avecParoles = d.paroles.isNotBlank() && ImageToVideoGen.disponible(app)
        val texteVoix = when (d.voixOff.trim().lowercase()) {
            "aucune", "non", "false", "sans", "" -> ""
            // Scénario sans voix off : les textes des plans sont dits (jamais une vidéo muette sans raison).
            "auto", "oui", "true" -> if (avecParoles) "" else sb.voixOff.ifBlank {
                sb.plans.map { it.texte.trim().trimEnd('.', '!', '?') }.filter { it.isNotBlank() }.takeIf { it.size >= 2 }?.joinToString(". ", postfix = ".").orEmpty()
            }
            else -> d.voixOff
        }
        val phrases = SousTitres.phrases(texteVoix)
        // 1) Voix naturelle Gemini (narrateur grave et engagé), en une fois : les sous-titres suivent la longueur des phrases.
        suspend fun faireVoixNaturelle(): Pair<File, Long>? = if (phrases.isNotEmpty() && app.store.geminiKeys.any { it.isNotBlank() && !KeyRing.estCleOpenAi(it) }) {
            progres("🗣️ Voix off (voix naturelle)…")
            runCatching { withContext(Dispatchers.IO) { fr.dd.jarvis.voice.VoixNaturelle.enregistrement(app, phrases.joinToString(" "),
                d.voixAvatar.ifBlank { VOIX_MONTAGE }, if (d.avatar.isNotBlank() && d.styleAvatar.isNotBlank()) d.styleAvatar else styleVoix(d)) } }
                .onFailure { echecs += "voix naturelle Gemini : ${it.message?.take(110)} (voix du téléphone essayée)" }.getOrNull()
                ?.takeIf { it.pcm.size > 4_000 }?.let { a ->
                    val f = File(travail, "voix_naturelle.wav")
                    ecrireWav(a.pcm, a.frequence, a.canaux, f)
                    f to a.pcm.size * 1000L / (a.frequence.toLong() * a.canaux * 2)
                }
        } else null
        val voixNaturelle = faireVoixNaturelle()
        // 2) Sinon la synthèse vocale du téléphone, phrase par phrase (durée exacte de chaque phrase).
        suspend fun faireVoixPhrases() = if (voixNaturelle == null && phrases.isNotEmpty()) { progres("🗣️ Voix off…"); synthesePhrases(app, phrases, travail) } else emptyList()
        val voixPhrases = faireVoixPhrases()
        // 3) Dernier recours : voix de Google Traduction (gratuite), morceau par morceau.
        suspend fun faireVoixGoogle() = if (voixNaturelle == null && voixPhrases.isEmpty() && phrases.isNotEmpty()) { progres("🗣️ Voix off (Google)…"); voixGoogle(phrases, travail) } else emptyList()
        val voixGoogle = faireVoixGoogle()
        suspend fun faireVoix(): List<File> = voixNaturelle?.let { listOf(it.first) } ?: voixPhrases.map { it.first }.ifEmpty { voixGoogle.map { it.second } }.ifEmpty {
            if (texteVoix.isNotBlank()) listOfNotNull(synthese(app, texteVoix, File(travail, "voix.wav"))) else emptyList()
        }
        val voix = faireVoix()
        if (texteVoix.isNotBlank() && voix.isEmpty())
            echecs += "voix off : la synthèse vocale du téléphone n'a rien produit (vérifie Paramètres Android › Synthèse vocale : moteur Google et voix française installée)"
        // Voix off plus longue que la vidéo : la fin est allongée (dernier plan tenu plus longtemps) au lieu de couper la voix en
        // pleine phrase ; jusqu'à 12 s de plus.
        val dureeVoix = voix.sumOf { dureeMs(it) ?: 0L }
        val totalVideo = segments.sumOf { it.dureeMs }
        val enPlus = allongement(dureeVoix, totalVideo, if (avatar != null) 60_000L else 12_000L)
        if (enPlus > 0) {
            allonger(segments, enPlus)
            echecs += "vidéo allongée de ${"%.1f".format(java.util.Locale.FRANCE, enPlus / 1000.0)} s pour que la voix off ne soit pas coupée"
        }
        // Enveloppe de la voix (10 ms) : sous-titres calés sur ses vraies pauses, bouche de l'avatar, rebond.
        suspend fun faireEnveloppe() = if (voix.isNotEmpty()) withContext(Dispatchers.IO) { MontagePro.enveloppe(voix) } else null
        val enveloppe = faireEnveloppe()
        val reperes = when {
            !d.sousTitres || phrases.isEmpty() -> emptyList()
            voixNaturelle != null -> SousTitres.reperes(phrases, SousTitres.repartir(phrases, voixNaturelle.second).let { est ->
                if (enveloppe != null) MontagePro.alignerPhrases(est, MontagePro.pauses(enveloppe), voixNaturelle.second) else est
            }, motsMax = if (d.tiktok) 3 else 4)
            voixPhrases.size == phrases.size -> SousTitres.reperes(phrases, voixPhrases.map { it.second })
            voixGoogle.isNotEmpty() -> SousTitres.reperes(voixGoogle.map { it.first }, voixGoogle.map { it.third })
            else -> emptyList()
        }
        suspend fun faireMusique(): File? = when (d.musique.trim().lowercase()) {
            "aucune", "non", "false", "sans" -> null
            else -> {
                val existant = if (d.musique.isNotBlank() && d.musique.lowercase() != "auto") resoudreSources(app, d.musique, travail).firstOrNull()?.first else null
                // Pas de musique prise au hasard sur le téléphone : une musique donnée, ou générée (fal.ai), sinon aucune
                // (le son tendance s'ajoute dans TikTok, sous la voix off).
                existant ?: if (ImageToVideoGen.disponible(app)) {
                    progres(if (avecParoles) "🎤 Chanson avec paroles…" else "🎵 Musique…")
                    runCatching {
                        val desc = if (d.musique.isBlank() || d.musique.lowercase() == "auto") sb.musique else d.musique
                        val paroles = if (avecParoles) sb.paroles.takeIf { it.isNotBlank() && it.lowercase() != "auto" }.orEmpty() else ""
                        val etiquette = if (avecParoles) "🎤 Chanson avec paroles" else "🎵 Musique"
                        val (octets, ext) = ImageToVideoGen.musique(app, desc, d.dureeS + 2.0, paroles, suivi = { e -> progres("$etiquette : $e…") })
                        File(travail, "musique.$ext").apply { writeBytes(octets) }
                    }.onFailure { echecs += "musique : ${it.message?.take(120)}" }.getOrNull()
                } else null
            }
        }
        val musique = faireMusique()

        // 4b. Montage pro (TikTok) : bouche de l'avatar synchronisée, sons (impact, whoosh), nappe d'ambiance discrète.
        val bouches = HashMap<String, MontagePro.Bouche>()
        val partiesPoses = HashMap<String, List<Parties.Partie>>()
        val niveauxBouche = if (avatar != null && enveloppe != null) MontagePro.niveauxBouche(enveloppe) else null
        suspend fun preparerBouches() {
        if (avatar != null && niveauxBouche != null) {
            val poses = segments.filter { it.image }.map { it.fichier }.distinct().take(POSES_AVATAR)
            // 1. Bouche DESSINÉE par JARVIS sur la pose elle-même : Gemini repère la bouche (ou le bec), la mâchoire s'abaisse et
            //    l'intérieur apparaît, entrouverte ou grande ouverte selon la syllabe. Sans quota d'images, l'image reste
            //    exactement la même (aucun carré, aucune couleur qui change).
            // 2. Bouche introuvable : jumelle « bouche ouverte » dessinée par l'IA (Cloudflare), si un compte peut encore servir.
            var iaPossible = ImageGen.cloudflareUtilisable(app)
            var raisonIa = if (iaPossible) "" else ImageGen.etatCloudflare(app)
            var introuvables = 0
            for ((k, pose) in poses.withIndex()) {
                verifierAnnulation()
                progres("👄 Bouche de ${avatar.nom} : pose ${k + 1}/${poses.size}…")
                val (boite, mobiles) = analyserPose(app, pose)
                if (mobiles.isNotEmpty()) partiesPoses[pose.absolutePath] = mobiles
                var b: MontagePro.Bouche? = boite?.let { withContext(Dispatchers.IO) { MontagePro.boucheDessinee(pose, it) } }
                if (b == null && iaPossible) {
                    val ref = ImageGen.reference(pose, File(travail, "ref_bouche_$k.jpg"))
                    val ouverte = if (ref == null) null else runCatching {
                        ImageGen.generate(app, "Exact same image: same character, same pose, same framing, same background, same lighting and colours. " +
                            "The ONLY change: the mouth (or beak) is wide open as if saying « A ». Nothing else changes.",
                            "flux-2-klein-4b", if (vertical) 768 else 1344, if (vertical) 1344 else 768, huggingFace = false, references = listOf(ref),
                            coffre = false, referencesObligatoires = true).first
                    }.onFailure { e ->
                        if (!ImageGen.cloudflareUtilisable(app)) { iaPossible = false; raisonIa = e.message?.take(300).orEmpty() }
                    }.getOrNull()
                    b = ouverte?.let { withContext(Dispatchers.IO) { MontagePro.bouche(pose, it) } }
                }
                if (b == null && boite == null) introuvables++
                b?.let { bouches[pose.absolutePath] = it }
            }
            val sansGemini = app.store.geminiKeys.none { it.isNotBlank() }
            if (bouches.isEmpty()) echecs += "bouche de ${avatar.nom} : impossible de l'animer — " + when {
                sansGemini -> "pas de clé Gemini pour repérer sa bouche et la dessiner" + (if (raisonIa.isNotBlank()) ", ni d'image IA « bouche ouverte » ($raisonIa)" else "")
                introuvables > 0 -> "sa bouche n'a pas été repérée sur ses poses (vu de dos, bouche cachée ?)"
                else -> "aucune version « bouche ouverte » exploitable"
            } + " ; il bouge au rythme de sa voix, bouche fermée"
            else if (bouches.size < poses.size) echecs += "bouche de ${avatar.nom} synchronisée sur ${bouches.size} pose${if (bouches.size > 1) "s" else ""} sur ${poses.size}" +
                (if (introuvables > 0) " (bouche non repérée sur les autres)" else "")
        }
        }
        preparerBouches()
        return finirMontage(app, Fin(d, sb, segments, voix, reperes, musique, avecParoles, enveloppe, niveauxBouche, bouches, partiesPoses,
            avatar != null, avatar?.nom.orEmpty(), credits, echecs, animees, travail, largeur, hauteur, vertical), progres)
    }

    /** Ce qu'il faut pour finir un montage (sons, export vérifié, coffre, brouillon TikTok, message) : montage classique ou histoire. */
    private class Fin(
        val d: Demande, val sb: Storyboard, val segments: MutableList<Segment>, val voix: List<File>, val reperes: List<SousTitres.Repere>,
        val musique: File?, val avecParoles: Boolean, val enveloppe: FloatArray?, val niveauxBouche: ByteArray?,
        val bouches: Map<String, MontagePro.Bouche>, val partiesPoses: Map<String, List<Parties.Partie>>,
        /** Avatar face caméra (rebond sur la voix, cadrages alternés). */
        val avatar: Boolean, val nomAvatar: String,
        val credits: List<Stock.Clip>, val echecs: MutableList<String>, val animees: Int, val travail: File,
        val largeur: Int, val hauteur: Int, val vertical: Boolean
    )

    /**
     * Fin commune des montages : effets sonores, nappe, cadence, exports essayés l'un après l'autre (le meilleur gardé),
     * coffre, brouillon TikTok et message de fin. Fonction à part (et pas dans creer) : voir la note sur la taille de creer.
     */
    private suspend fun finirMontage(app: JarvisApp, f: Fin, progres: (String) -> Unit): String {
        val d = f.d; val sb = f.sb; val segments = f.segments; val voix = f.voix; val reperes = f.reperes; val musique = f.musique
        val avecParoles = f.avecParoles; val enveloppe = f.enveloppe; val niveauxBouche = f.niveauxBouche; val bouches = f.bouches
        val partiesPoses = f.partiesPoses; val credits = f.credits; val echecs = f.echecs; val animees = f.animees; val travail = f.travail
        val largeur = f.largeur; val hauteur = f.hauteur; val vertical = f.vertical
        val totalFinal = segments.sumOf { it.dureeMs }
        val coupes = segments.runningFold(0L) { acc, sg -> acc + sg.dureeMs }.drop(1).dropLast(1)
        suspend fun faireEffets(): File? = if (d.tiktok) runCatching {
            withContext(Dispatchers.IO) { MontagePro.ecrireMono(MontagePro.genererEffets(totalFinal, if (f.avatar) coupes.filterIndexed { i, _ -> i % 2 == 1 } else coupes), 44_100, File(travail, "effets.wav")) }
        }.getOrNull() else null
        val effetsSonores = faireEffets()
        suspend fun faireFond(): File? = musique ?: if (d.tiktok && d.musique.trim().lowercase() !in setOf("aucune", "non", "false", "sans")) runCatching {
            withContext(Dispatchers.IO) { MontagePro.ecrireMono(MontagePro.genererNappe(totalFinal), 22_050, File(travail, "nappe.wav")) }
        }.getOrNull() else null
        val fond = faireFond()

        // 5. Montage (avec repli progressif si le téléphone refuse un effet).
        val nom = (if (d.tiktok) "tiktok_" else "video_") + System.currentTimeMillis() + ".mp4"
        val sortie = File(dossier(app), nom)
        // Encodeur LOGICIEL d'Android d'abord : l'encodeur matériel de certains téléphones (Xiaomi / HyperOS notamment) rend
        // des images abîmées (blocs remis à zéro → bandes et images figées sur TikTok). Le réglage (portrait direct ou
        // paysage + rotation) est choisi d'après ce que l'encodeur accepte vraiment, pour garder la pleine résolution.
        // Chaque export est vérifié (images abîmées, résolution) ; sinon il est refait autrement, le meilleur gardé.
        // Cadence : tout plan vidéo sous 23 images/s (TikTok le refuse) est d'abord converti en 30 images/s constants.
        suspend fun mettreA30ips() {
            val convertis = HashMap<File, File>()
            for ((k, sg) in segments.withIndex()) {
                if (sg.image || (ipsVideo(sg.fichier) ?: 30.0) >= 23.0) continue
                progres("🎞️ Mise à 30 images/s d'un plan…")
                val c = convertis.getOrPut(sg.fichier) { runCatching { en30ips(app, sg.fichier, travail) }.getOrNull() ?: sg.fichier }
                segments[k] = sg.copy(fichier = c)
            }
        }
        mettreA30ips()
        data class Essai(val avecTexte: Boolean, val avecSon: Boolean, val l: Int, val h: Int, val libelle: String, val logiciel: Boolean = true, val portrait: Boolean = true,
                         val texteDansImages: Boolean = false, val hevc: Boolean = false, val pro: Boolean = true, val forcer: Boolean = false, val animer: Boolean = true)
        val (l720, h720) = if (vertical) 720 to 1280 else 1280 to 720
        // Encodeur logiciel (fiable) : la plus grande taille qu'il accepte ici ; sur certains téléphones, pas la HD.
        val tailleSw = tailleLogicielle(largeur, hauteur)
        val pleineSw = tailleSw?.takeIf { min(it.first, it.second) >= min(largeur, hauteur) * 9 / 10 }
        val essais = listOfNotNull(
            pleineSw?.let { Essai(true, true, it.first, it.second, "complet", portrait = it.third) },
            // L'encodeur logiciel annonce parfois une petite taille (sa limite en TEMPS RÉEL, 432p sur certains téléphones) ;
            // un montage n'est pas en temps réel : il encode plus grand, juste plus lentement. Taille imposée (sans le repli
            // de Media3 qui réduisait en silence), d'abord la pleine taille puis le 720p ; s'il refuse, on passe à la suite.
            if (pleineSw == null) Essai(true, true, largeur, hauteur, "pleine taille (encodeur logiciel)", forcer = true) else null,
            // Animation du personnage (ailes, queue…) refusée par la carte graphique : même vidéo, personnage immobile qui parle.
            if (partiesPoses.isEmpty()) null else pleineSw?.let { Essai(true, true, it.first, it.second, "sans animation du personnage", portrait = it.third, animer = false) }
                ?: Essai(true, true, largeur, hauteur, "sans animation du personnage", forcer = true, animer = false),
            if (pleineSw == null && min(largeur, hauteur) > 720) Essai(true, true, l720, h720, "en 720p (encodeur logiciel)", forcer = true) else null,
            Essai(true, true, largeur, hauteur, "encodeur matériel", logiciel = false),
            // Autre bloc d'encodage du téléphone (H.265, accepté par TikTok) quand le H.264 matériel abîme des images.
            Essai(true, true, largeur, hauteur, "encodeur matériel HEVC", logiciel = false, hevc = true),
            tailleSw?.takeIf { pleineSw == null }?.let { Essai(true, true, it.first, it.second, "en ${min(it.first, it.second)}p (encodeur logiciel)", portrait = it.third) },
            // Effets pro (transitions, bouche, sous-titres animés…) refusés par le téléphone : même vidéo, effets simples.
            (pleineSw ?: tailleSw)?.let { Essai(true, true, it.first, it.second, "sans effets visuels", portrait = it.third, pro = false) },
            Essai(false, true, largeur, hauteur, "avec le texte dessiné dans les images", logiciel = pleineSw != null, portrait = pleineSw?.third ?: true, texteDansImages = d.textes),
            Essai(false, true, l720, h720, "sans texte à l'écran", logiciel = false),
            Essai(false, false, l720, h720, "sans texte ni son", logiciel = false)
        )
        val complets = setOf("complet", "pleine taille (encodeur logiciel)", "sans animation du personnage", "encodeur matériel", "encodeur matériel HEVC", "avec le texte dessiné dans les images", "sans effets visuels")
        var abandons = ""
        var raisonAbandon = ""
        var ok = false
        var meilleur: File? = null
        var meilleurScore = Long.MIN_VALUE
        var meilleurAbimees = 0
        var meilleurLibelle = ""
        var meilleurCote = 0
        var meilleurComplet = false
        var sansAnimation = false
        var meilleurSansAnimation = false
        suspend fun essayerExports() {
        for (essai in essais) {
            val (avecTexte, avecSon, l, h, libelle, logiciel, portrait, texteDansImages, hevc) = essai
            val pro = essai.pro && d.tiktok && !texteDansImages && avecTexte
            val complet = avecSon && (avecTexte || texteDansImages || !d.textes)
            // Une version complète (texte + son) existe déjà : une version qui retire le texte ou le son ne peut pas être meilleure.
            if (meilleurComplet && !complet) continue
            progres("🎞️ Montage" + (if (libelle != "complet") " ($libelle)" else "") + "…")
            val r = runCatching {
                exporter(app, segments, if (avecSon) voix else emptyList(), if (avecSon) (if (pro) fond else musique) else null, avecTexte, d.garderSon && avecSon, l, h, avecParoles, sortie,
                    if (avecTexte && avecSon) reperes else emptyList(), tiktok = d.tiktok,
                    // Bandeau : du texte à l'écran, donc seulement quand tu as demandé du texte.
                    bandeau = if ((avecTexte || texteDansImages) && d.tiktok && d.textes) sb.bandeau.ifBlank { if (d.suitLaChaine) app.store.tiktokBandeau.value.trim() else "" } else "",
                    logiciel = logiciel, portrait = portrait, texteDansImages = texteDansImages, hevc = hevc, forcer = essai.forcer,
                    pro = if (pro) Pro(enveloppe, niveauxBouche, bouches, f.avatar, if (avecSon) effetsSonores else null,
                        parties = if (essai.animer) partiesPoses else emptyMap()) else null)
            }
            if (r.isFailure) {
                val raison = r.exceptionOrNull()?.let { e -> (e.message ?: e.javaClass.simpleName) + (e.cause?.message?.let { " ($it)" } ?: "") }.orEmpty()
                if (raisonAbandon.isBlank()) raisonAbandon = raison.take(160)
                echecs += "montage $libelle : ${raison.take(160)}"; continue
            }
            progres("🔎 Vérification de la vidéo…")
            val (abimees, cote) = withContext(Dispatchers.IO) { analyser(sortie) }
            val pleineTaille = cote == 0 || cote >= min(largeur, hauteur) * 9 / 10
            if (abimees == 0 && pleineTaille && complet) { ok = true; meilleur = null; sansAnimation = !essai.animer; break }
            val defaut = if (abimees > 0) "$abimees images abîmées par l'encodeur du téléphone" else "résolution réduite à ${cote}p par l'encodeur"
            if (raisonAbandon.isBlank()) raisonAbandon = defaut
            echecs += "montage $libelle : $defaut, refait autrement"
            val score = scoreExport(avecSon, avecTexte || texteDansImages || !d.textes, abimees, cote)
            if (score > meilleurScore) {
                meilleur = File(travail, "meilleur.mp4").also { sortie.copyTo(it, overwrite = true) }
                meilleurScore = score; meilleurAbimees = abimees; meilleurLibelle = libelle; meilleurCote = cote; meilleurComplet = complet
                meilleurSansAnimation = !essai.animer
            }
        }
        }
        essayerExports()
        val meilleurFichier = meilleur
        if (!ok && meilleurFichier != null) {
            meilleurFichier.copyTo(sortie, overwrite = true)
            ok = true
            sansAnimation = meilleurSansAnimation
            if (meilleurLibelle !in complets && !meilleurLibelle.startsWith("en ")) abandons = meilleurLibelle
            echecs += when {
                meilleurAbimees > 0 -> "vidéo gardée avec $meilleurAbimees image${if (meilleurAbimees > 1) "s" else ""} abîmée${if (meilleurAbimees > 1) "s" else ""} par l'encodeur vidéo du téléphone (bref défaut possible à l'image) : aucun export parfait n'était possible"
                else -> "vidéo en ${meilleurCote}p : seul l'encodeur logiciel du téléphone donne une image sans défaut, et il ne sait pas faire plus grand"
            }
        }
        travail.deleteRecursively()
        if (!ok) return "❌ Le montage a échoué sur ce téléphone :\n- " + regrouper(echecs).joinToString("\n- ")
        // Export réussi : les essais ratés en chemin ne sont plus des échecs à signaler.
        echecs.removeAll { it.startsWith("montage ") }
        if (sansAnimation && partiesPoses.isNotEmpty()) echecs += "animation de ${f.nomAvatar.ifBlank { "l'avatar" }} (ailes, queue…) refusée par la carte graphique du téléphone : il parle, mais sans bouger les ailes"

        val dossierCoffre = if (d.tiktok) "JARVIS/Vidéos TikTok" else "JARVIS/Vidéos"
        val loc = runCatching { app.obsidian.saveBytes(dossierCoffre, nom, sortie.readBytes(), "video/mp4") }.getOrDefault("")
        if (sb.analyse.isNotBlank() || sb.legende.isNotBlank() || sb.voixOff.isNotBlank()) runCatching {
            app.obsidian.saveIn(if (d.tiktok) "Scripts TikTok" else "JARVIS/Vidéos", nom.removeSuffix(".mp4"),
                "# ${sb.titre}\n\n**Durée** : ${d.dureeS} s\n\n## Analyse préalable\n${sb.analyse.ifBlank { "Analyse non disponible ; storyboard construit à partir du brief original." }}\n\n## Plans\n" + sb.plans.joinToString("\n") { "- ${it.texte.ifBlank { "—" }} _(${it.visuel})_" } +
                    (if (sb.voixOff.isNotBlank()) "\n\n## Voix off\n${sb.voixOff}" else "") +
                    (if (sb.paroles.isNotBlank()) "\n\n## Paroles\n${sb.paroles}" else "") +
                    (if (sb.legende.isNotBlank()) "\n\n## Légende\n${sb.legende}" else "") +
                    (if (credits.isNotEmpty()) "\n\n## Crédits des plans libres de droits\n" + credits.joinToString("\n") { "- ${it.source} · ${it.auteur.ifBlank { "auteur inconnu" }} · ${it.page}" } else ""))
        }
        // Brouillon TikTok : la vidéo part dans la boîte de réception TikTok (son tendance et publication dans l'appli).
        // TikTok exige 23 à 60 images/s : vérifié avant l'envoi (sinon refus « frame_rate_check_failed » après coup).
        suspend fun envoyerBrouillon(): String {
            val cadence = withContext(Dispatchers.IO) { cadenceMoyenne(sortie) }
            return when {
                !(d.tiktok && d.brouillon) -> ""
                cadence != null && (cadence < 23.0 || cadence > 60.5) -> "⚠️ Pas envoyée dans tes brouillons TikTok : la vidéo est à ${"%.1f".format(cadence)} images/s (TikTok exige 23 à 60)."
                else -> runCatching { TikTok.envoyerBrouillon(app, sortie) }.getOrElse { "❌ Envoi en brouillon TikTok impossible : ${it.message}" }
            }
        }
        val envoi = envoyerBrouillon()
        return buildString {
            append("🎬 « ${sb.titre} » — ${d.dureeS} s, ${segments.size} plans")
            val pistes = listOfNotNull(if (voix.isNotEmpty() && abandons.isBlank()) "voix off" else null,
                if (reperes.isNotEmpty() && abandons.isBlank()) "sous-titres" else null,
                if (musique != null && abandons != "sans texte ni son") (if (avecParoles) "chanson avec paroles" else "musique") else null,
                if (d.textes && abandons.isBlank()) "texte à l'écran" else null)
            if (animees > 0) append(" · $animees image${if (animees > 1) "s" else ""} animée${if (animees > 1) "s" else ""} par IA")
            if (pistes.isNotEmpty()) append(" · " + pistes.joinToString(", "))
            append("\n\n[▶ Lire la vidéo](jarvis-video-ia:$nom)")
            if (loc.isNotBlank()) append("\n📁 $loc")
            if (sb.analyse.isNotBlank()) append("\n✍️ Scénario et prompts des plans enregistrés dans la note « ${nom.removeSuffix(".mp4")} » du coffre.")
            if (sb.legende.isNotBlank()) append("\n\n📝 Légende : ${sb.legende}")
            if (credits.isNotEmpty()) append("\n🎞️ Plans libres de droits : " + credits.map { it.source }.distinct().joinToString(" et ") + " (auteurs crédités dans la note)")
            if (envoi.isNotBlank()) append("\n\n$envoi")
            if (abandons.isNotBlank()) append("\n⚠️ Montage fait $abandons (refusé par le téléphone" + (if (raisonAbandon.isNotBlank()) " : $raisonAbandon" else "") + ").")
            if (echecs.isNotEmpty()) append("\n⚠️ " + regrouper(echecs).joinToString("\n⚠️ "))
        }
    }

    // ------------------------------------------------------------------ histoire (court-métrage avec tes personnages)

    /**
     * HISTOIRE : ton récit découpé en plans par l'IA, une image par plan avec tes personnages identiques (images de
     * référence) et le même décor d'un plan à l'autre, chaque personnage avec SA voix, sa bouche qui bouge quand il parle,
     * ses ailes / sa queue qui bougent, les plans d'action animés par IA si le quota le permet ; puis les mêmes finitions
     * que les autres montages (sons, export vérifié, brouillon TikTok). Fonctions à part : creer doit rester petite.
     */
    private suspend fun creerHistoire(app: JarvisApp, d0: Demande, travail: File, largeur: Int, hauteur: Int, vertical: Boolean, progres: (String) -> Unit): String {
        var d = d0.copy(style = "", signature = "", suitLaChaine = false, textes = false)
        val echecs = mutableListOf<String>()
        val persos = personnagesDe(app, d)
        // Si l'utilisateur parle de « cette image », récupère la pièce jointe récente et l'utilise
        // comme source visuelle ; le scénario est aussi nourri par une analyse Gemini de cette image.
        val imageReference = imageReferenceHistoire(app, d, travail)
        if (imageReference != null) {
            progres("🖼️ Analyse de l'image fournie…")
            val description = analyserImageHistoire(app, imageReference)
            if (description.isNotBlank()) d = d.copy(histoire = d.histoire +
                "\n\nSOURCE VISUELLE À RESPECTER — image fournie par l'utilisateur :\n" + description.take(5000) +
                "\nConstruis l'histoire à partir de ce qui est réellement visible dans cette image ; conserve les personnages et leur apparence.")
        }
        progres("✍️ Découpage de ton histoire en plans…")
        val fichierScenario = File(travail, "scenario.json")
        val sc = (if (fichierScenario.isFile) Histoire.lire(fichierScenario.readText(), persos) else null)
            ?: ecrireHistoire(app, d, persos)?.also { scenario ->
                fichierScenario.writeText(serialiserScenario(scenario))
                File(travail, "projet.json").writeText(org.json.JSONObject()
                    .put("id", d.projetId).put("titre", scenario.titre).put("histoire", d.histoire)
                    .put("demande", d.demande).put("dureeS", d.dureeS).put("chapitres", d.chapitres)
                    .put("sousTitres", d.sousTitres).put("musique", d.musique)
                    .put("personnages", org.json.JSONArray(d.personnages ?: emptyList<String>()))
                    .put("imagesFixes", d.imagesFixes).toString())
            } ?: run {
            travail.deleteRecursively()
            return "❌ Le scénario de ton histoire n'a pas pu être écrit (agent IA indisponible ou réponse illisible). Réessaie dans un instant."
        }
        // Recréation d'une vidéo : extraire des images réelles de la source et les associer aux plans dans l'ordre.
        // Cela conserve le style et les personnages de la vidéo, au lieu de ne transmettre qu'un résumé textuel.
        val referencesVideo = imagesReferenceVideoHistoire(app, d, travail, sc.plans.size)
        val voixDe = Histoire.voix(sc, persos)
        val repliques = synthetiserRepliques(app, sc, persos, voixDe, travail, echecs, progres)
        val images = try {
            dessinerPlans(app, d, sc, persos, travail, vertical, imageReference, referencesVideo, echecs, progres)
        } catch (e: QuotaHistoireException) {
            return "⏸️ Projet vidéo sauvegardé (${d.projetId}). ${e.message}. ${sc.plans.size} plans prévus, les images déjà créées sont conservées. Quand le quota est revenu, dis « reprends le projet vidéo ${d.projetId} » ; je continuerai sans refaire le scénario ni les images terminées."
        }
        if (images.all { it == null }) {
            travail.deleteRecursively()
            return "❌ Aucune image de ton histoire n'a pu être dessinée :\n- " + regrouper(echecs).joinToString("\n- ")
        }
        val clips = if (d.imagesFixes) {
            progres("🖼️ Montage des images fixes (aucun quota vidéo utilisé)…")
            emptyMap()
        } else animerPlans(app, sc, images, repliques, travail, vertical, echecs, progres)
        // Timeline : chaque plan dure sa réplique entière (ou son action). Plan animé par IA : le clip, puis, si la réplique
        // est plus longue, sa dernière image (bouche synchronisée) jusqu'à la fin de la réplique.
        val segments = mutableListOf<Segment>()
        val planDuSegment = mutableListOf<Int>()
        val debutPlan = HashMap<Int, Long>()
        var t = 0L
        for ((i, p) in sc.plans.withIndex()) {
            val img = images.getOrNull(i) ?: continue
            val repliqueMs = repliques[i]?.let { (pcm, f) -> pcm.size * 1000L / f }
            val besoin = Histoire.dureePlan(p, repliqueMs)
            debutPlan[i] = t
            val clip = clips[i]?.takeIf { it.duree >= 1_200L }
            fun ajouter(f: File, image: Boolean, ms: Long) { segments += Segment(f, image, ms, p.ecran); planDuSegment += i; t += ms }
            when {
                clip == null -> ajouter(img, true, besoin)
                repliqueMs == null -> ajouter(clip.fichier, false, min(clip.duree, besoin))   // plan muet : bref
                else -> {
                    val dansClip = min(clip.duree, besoin)
                    ajouter(clip.fichier, false, dansClip)
                    if (besoin - dansClip >= 300) ajouter(clip.derniere ?: img, true, besoin - dansClip)
                }
            }
        }
        if (segments.any { it.texte.isNotBlank() }) d = d.copy(textes = true)
        val piste = pisteHistoire(repliques, debutPlan, t, File(travail, "voix_histoire.wav"))
        d = d.copy(dureeS = ((t + 500) / 1000).toInt().coerceAtLeast(1))
        val enveloppe = piste?.let { withContext(Dispatchers.IO) { MontagePro.enveloppe(listOf(it)) } }
        val niveaux = enveloppe?.let { MontagePro.niveauxBouche(it) }
        // Bouche de CELUI qui parle sur chaque image, et parties qui bougent (ailes, queue…).
        val bouches = HashMap<String, MontagePro.Bouche>()
        val parties = HashMap<String, List<Parties.Partie>>()
        bouchesHistoire(app, sc, persos, segments, planDuSegment, bouches, parties, progres)
        val reperes = if (!d.sousTitres) emptyList() else debutPlan.toSortedMap().flatMap { (i, debut) ->
            val r = repliques[i] ?: return@flatMap emptyList()
            val ms = r.first.size * 1000L / r.second
            SousTitres.reperes(listOf(sc.plans[i].replique), listOf(ms), motsMax = 3).map { it.copy(debutMs = it.debutMs + debut + DECALAGE_REPLIQUE, finMs = it.finMs + debut + DECALAGE_REPLIQUE) }
        }
        val musique = if (d.musique.isNotBlank() && d.musique.trim().lowercase() !in setOf("auto", "aucune", "non", "false", "sans"))
            resoudreSources(app, d.musique, travail).firstOrNull()?.first else null
        val sb = Storyboard(titre = sc.titre, analyse = "Histoire en ${segments.size} plans" + (if (persos.isNotEmpty()) " avec " + persos.joinToString(" et ") { it.nom } else "") +
                "\n\nVoix : " + voixDe.entries.joinToString(" · ") { "${it.key} = ${it.value}" } + "\n\nLieux :\n" + sc.lieux.entries.joinToString("\n") { "- ${it.key} : ${it.value}" },
            plans = sc.plans.map { Plan(it.visuel, if (it.replique.isNotBlank()) "${it.parle} : ${it.replique}" else "") },
            voixOff = sc.plans.filter { it.replique.isNotBlank() }.joinToString("\n") { "${it.parle} : ${it.replique}" }, musique = "", paroles = "", legende = sc.legende)
        val resultat = finirMontage(app, Fin(d, sb, segments, listOfNotNull(piste), reperes, musique, false, enveloppe, niveaux, bouches, parties,
            avatar = false, nomAvatar = persos.joinToString(" et ") { it.nom }, credits = emptyList(), echecs = echecs, animees = clips.size,
            travail = travail, largeur = largeur, hauteur = hauteur, vertical = vertical), progres)
        File(travail, "projet.json").takeIf { it.isFile }?.let { fichier ->
            runCatching { org.json.JSONObject(fichier.readText()).put("termine", true).also { fichier.writeText(it.toString()) } }
        }
        return resultat
    }

    private class QuotaHistoireException(message: String) : Exception(message)

    private fun serialiserScenario(sc: Histoire.Scenario): String {
        val lieux = org.json.JSONObject().apply { sc.lieux.forEach { (k, v) -> put(k, v) } }
        val figurants = org.json.JSONObject().apply { sc.figurants.forEach { (k, v) -> put(k, v) } }
        val voix = org.json.JSONObject().apply { sc.voix.forEach { (k, v) -> put(k, v) } }
        val plans = org.json.JSONArray().apply { sc.plans.forEach { p ->
            put(org.json.JSONObject().put("lieu", p.lieu).put("visuel", p.visuel)
                .put("personnages", org.json.JSONArray(p.personnages)).put("parle", p.parle)
                .put("replique", p.replique).put("ton", p.ton).put("action", p.action)
                .put("duree", p.dureeS).put("ecran", p.ecran))
        } }
        return org.json.JSONObject().put("titre", sc.titre).put("legende", sc.legende).put("style", sc.style)
            .put("lieux", lieux).put("figurants", figurants).put("voix", voix).put("plans", plans).toString()
    }

    /** La réplique commence un peu après la coupe (le temps de voir qui parle). */
    private const val DECALAGE_REPLIQUE = 120L

    /** Ne transmet au rendu visuel que les demandes qui décrivent explicitement une transformation d'apparence. */
    private fun transformationVisuelleDemandee(d: Demande): String {
        if (!d.demande.contains("MODE_REFERENCE_VIDEO_FIDELE")) return ""
        val demande = d.demande.substringAfter("MODIFICATIONS_DEMANDEES:").trim()
        val visuelExplicite = Regex("(?i)\\b(plus\\s+(?:adultes?|âg[ée]s?|jeunes?)|adultes?|diamants?|cristaux?|fruits?|v[êe]tements?|tenues?|couleurs?|coloris|mati[èe]re|texture|style|apparence|look|aspect|transform\\w*|remplac\\w*|habill\\w*|ressembl\\w*|robots?|animaux?|chevaliers?|pirates?|manga|dessin anim[ée]|3d|r[ée]aliste)\\b")
        return if (visuelExplicite.containsMatchIn(demande)) demande.take(500) else ""
    }

    /** Scénario de l'histoire (deux essais : une réponse illisible arrive parfois). */
    private suspend fun ecrireHistoire(app: JarvisApp, d: Demande, persos: List<Personnages.Personnage>): Histoire.Scenario? {
        val user = buildString {
            append("HISTOIRE DE L'UTILISATEUR (à adapter fidèlement) :\n${d.histoire.take(6000)}\n\n")
            if (d.demande.isNotBlank()) append("SA DEMANDE EXACTE : ${d.demande.take(800)}\n")
            append("Durée totale visée : environ ${d.dureeS.coerceIn(20, 120)} s.\n")
            if (d.demande.contains("MODE_REFERENCE_VIDEO_FIDELE")) {
                append("MODE RECRÉATION FIDÈLE D'UNE VIDÉO DE RÉFÉRENCE : le texte ci-dessus est un relevé chronologique à respecter, pas une simple inspiration. Reproduis chaque scène dans le même ordre et conserve les actions, lieux, causes, conséquences, relations et conclusion. N'invente aucun événement et ne supprime aucune étape importante. Applique uniquement les modifications explicitement demandées par l'utilisateur : ${d.demande.substringAfter("MODIFICATIONS_DEMANDEES:").take(500)}. Si la demande ne précise aucune transformation visuelle, conserve l'apparence de référence. Une transformation visuelle ne doit modifier que les attributs nommés et ne change jamais les scènes, actions, lieux, cadrages, rythme ou conclusion. Rends les gestes, réactions, décors et enchaînements crédibles. Reformule les dialogues sans changer leur sens. Si la vidéo de référence ne contient aucune parole audible, tous les champs « parle » et « replique » restent vides : aucun dialogue, narration, commentaire ou chant inventé. Si elle contient des paroles audibles, ne recrée que les prises de parole réellement présentes aux scènes correspondantes, sans ajouter de narrateur. Si une information manque, reste sobre et n'invente pas.\n")
            } else {
                append("Découpe impérativement le récit en ${d.chapitres.coerceIn(1, 8)} chapitres narratifs successifs. Chaque chapitre a sa mini-accroche, un enjeu et une transition naturelle vers le suivant ; le dernier conclut l'histoire. Les personnages, lieux et style restent identiques.")
            }
        }
        repeat(2) {
            val modeReference = d.demande.contains("MODE_REFERENCE_VIDEO_FIDELE")
            val consigne = Histoire.consigne(persos, d.dureeS.coerceIn(20, 120), referenceFidele = modeReference) +
                if (modeReference) "\n\nCONTRAINTE ABSOLUE DE FIDÉLITÉ : tu adaptes un découpage existant. Ne réécris pas l'histoire, ne crée pas d'accroche artificielle, de gag, de tension ajoutée ou de rebondissement. Garde le même ordre, les mêmes actions et la même fin. Chaque plan généré doit correspondre à une scène du relevé. La priorité est la fidélité et le réalisme, pas le rythme TikTok." else ""
            val r = runCatching { app.llm.agent(consigne, user, temperature = if (modeReference) 0.2 else 0.9, maxTokens = 8192) }.getOrDefault("")
            Histoire.lire(sansPersonnagesProteges(r), persos)?.let { return it }
        }
        return null
    }

    /** Chaque réplique dite par la voix de son personnage (Gemini) ; voix du téléphone en secours. Index du plan → (PCM mono, fréquence). */
    private suspend fun synthetiserRepliques(app: JarvisApp, sc: Histoire.Scenario, persos: List<Personnages.Personnage>, voixDe: Map<String, String>,
                                             travail: File, echecs: MutableList<String>, progres: (String) -> Unit): Map<Int, Pair<ShortArray, Int>> {
        val out = HashMap<Int, Pair<ShortArray, Int>>()
        val gemini = app.store.geminiKeys.any { it.isNotBlank() && !KeyRing.estCleOpenAi(it) }
        val lignes = sc.plans.withIndex().filter { it.value.replique.isNotBlank() }
        var secours = 0
        for ((n, iv) in lignes.withIndex()) {
            verifierAnnulation()
            val (i, p) = iv
            progres("🗣️ Voix : ${p.parle} (${n + 1}/${lignes.size})…")
            val voix = voixDe[p.parle] ?: "Achird"
            val description = persos.firstOrNull { it.nom == p.parle }?.let { it.resume.ifBlank { it.description } } ?: sc.figurants[p.parle].orEmpty()
            var audio: Pair<ShortArray, Int>? = null
            if (gemini) repeat(2) {
                if (audio == null) audio = runCatching {
                    withContext(Dispatchers.IO) { fr.dd.jarvis.voice.VoixNaturelle.enregistrement(app, p.replique, voix, Histoire.styleReplique(p.parle, description, p.ton, voix)) }
                }.getOrNull()?.takeIf { it.pcm.size > 2_000 }?.let { a -> MontagePro.pcmMono(a.pcm, a.canaux) to a.frequence }
            }
            if (audio == null) {
                audio = synthesePhrases(app, listOf(p.replique), File(travail, "tts_$i").apply { mkdirs() }).firstOrNull()?.first?.let { MontagePro.lireWav(it) }
                if (audio != null) secours++
            }
            audio?.let { out[i] = it } ?: run { echecs += "réplique de ${p.parle} « ${p.replique.take(40)} » : aucune voix n'a pu la dire" }
        }
        if (secours > 0) echecs += "$secours réplique${if (secours > 1) "s" else ""} dite${if (secours > 1) "s" else ""} par la voix du téléphone (voix Gemini indisponible" +
            (if (!gemini) " : ajoute une clé Gemini pour que chaque personnage ait sa voix" else "") + ")"
        return out
    }

    /** Image jointe explicitement évoquée par l'utilisateur, ou image nommée dans les sources. */
    private fun imageReferenceHistoire(app: JarvisApp, d: Demande, travail: File): File? {
        // La copie locale du projet survit à l'expiration des pièces jointes (48 h) et permet une reprise fidèle.
        travail.listFiles()?.firstOrNull { it.isFile && it.name.startsWith("image_reference_source.") }?.let { return it }
        val nommee = resoudreSources(app, d.sources, travail).firstOrNull { it.second }?.first
        val demandeImage = Regex("(?i)\\b(image|photo|photographie|illustration|dessin|capture)\\b|à partir de cette image|depuis cette photo")
            .containsMatchIn(d.demande)
        val source = nommee ?: if (demandeImage)
            DocumentStore.piecesJointes(app).firstOrNull { it.isFile && it.extension.lowercase() in IMAGE }
        else null
        source ?: return null
        val extension = source.extension.lowercase().ifBlank { "jpg" }
        val copie = File(travail, "image_reference_source.$extension")
        return if (runCatching { source.canonicalFile == copie.canonicalFile }.getOrDefault(false)) source
            else runCatching { source.copyTo(copie, overwrite = true) }.getOrNull() ?: source
    }

    /**
     * Extrait des images réparties dans la vidéo source. Chaque plan de la recréation reçoit une référence proche
     * de son emplacement chronologique ; les créations d'histoires originales ne passent jamais par cette branche.
     */
    private fun imagesReferenceVideoHistoire(app: JarvisApp, d: Demande, travail: File, nombrePlans: Int): List<File> {
        val source = resoudreSources(app, d.sources, travail).firstOrNull { !it.second }?.first?.takeIf { it.isFile } ?: return emptyList()
        if (source.extension.lowercase() !in setOf("mp4", "mov", "m4v", "webm", "mkv", "3gp")) return emptyList()
        val dossier = File(travail, "references_video").apply { mkdirs() }
        val n = min(nombrePlans.coerceAtLeast(1), 12)
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(source.absolutePath)
            val dureeMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: return emptyList()
            if (dureeMs <= 0) return emptyList()
            (0 until n).mapNotNull { i ->
                val f = File(dossier, "reference_%02d.jpg".format(i + 1))
                if (f.isFile && f.length() > 2_000) return@mapNotNull f
                val positionUs = (((i + 0.5) / n) * dureeMs * 1000.0).toLong().coerceIn(0L, (dureeMs * 1000L - 1).coerceAtLeast(0L))
                val bitmap = retriever.getFrameAtTime(positionUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return@mapNotNull null
                try {
                    f.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
                    f.takeIf { it.length() > 2_000 }
                } finally { bitmap.recycle() }
            }
        } catch (_: Exception) {
            emptyList()
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** Comprend le contenu de l'image pour que l'histoire parte réellement de ce qu'elle montre. */
    private suspend fun analyserImageHistoire(app: JarvisApp, image: File): String = withContext(Dispatchers.IO) {
        if (app.store.geminiKeys.none { it.isNotBlank() }) return@withContext ""
        val bitmap = runCatching { android.graphics.BitmapFactory.decodeFile(image.absolutePath) }.getOrNull()
            ?: return@withContext ""
        val octets = runCatching {
            val e = 1280f / max(bitmap.width, bitmap.height)
            val reduite = if (e < 1f) Bitmap.createScaledBitmap(bitmap, max(1, (bitmap.width * e).toInt()), max(1, (bitmap.height * e).toInt()), true) else bitmap
            val bytes = java.io.ByteArrayOutputStream().also { reduite.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
            if (reduite !== bitmap) reduite.recycle()
            bytes
        }.getOrNull()
        bitmap.recycle()
        if (octets == null) return@withContext ""
        runCatching {
            app.llm.gemini.visionJson(
                "Tu analyses une image pour préparer un court-métrage TikTok. Décris uniquement ce qui est réellement visible, sans inventer.",
                octets, "image/jpeg",
                "Décris précisément les personnages ou sujets visibles, leur apparence, leurs vêtements, leur posture, leurs expressions, les objets, le décor, les couleurs et l'ambiance. " +
                    "Puis propose une situation de départ et des pistes d'histoire cohérentes avec cette image. Réponds en français, sans supposer d'éléments invisibles."
            )
        }.getOrDefault("")
    }

    /**
     * Une image par plan : tes personnages en images de référence (identiques) et le DÉCOR VIDE du lieu (dessiné une fois
     * par lieu, sans personnage) en référence de décor — le plan précédent, qui contient déjà les personnages, faisait
     * apparaître des clones (deux Bluet). Clone, personnage collé ou méconnaissable : un second essai. Échec : l'image
     * précédente du même lieu (ou sa fiche).
     */
    private suspend fun dessinerPlans(app: JarvisApp, d: Demande, sc: Histoire.Scenario, persos: List<Personnages.Personnage>, travail: File, vertical: Boolean,
                                      imageReference: File?, referencesVideo: List<File>, echecs: MutableList<String>, progres: (String) -> Unit): List<File?> {
        val (w, h) = if (vertical) 768 to 1344 else 1344 to 768
        val parLieu = HashMap<String, File>()
        val decors = HashMap<String, File?>()
        val out = mutableListOf<File?>()
        var horsService = !ImageGen.disponible(app)
        var ratees = 0
        var clones = 0
        // Les personnages inventés pour CETTE histoire reçoivent une image de référence temporaire.
        // Elle reste dans le dossier de travail du montage et n'est jamais ajoutée à la bibliothèque.
        val referencesFigurants = LinkedHashMap<String, File>()
        if (!horsService) for ((nom, description) in sc.figurants) {
            verifierAnnulation()
            if (description.isBlank()) continue
            val ficheExistante = File(travail, "figurant_${Personnages.slug(nom)}.jpg").takeIf { it.isFile }
            if (ficheExistante != null) { referencesFigurants[nom] = ficheExistante; continue }
            val fiche = runCatching {
                val prompt = "Character design reference for an original animated film character named $nom. $description. " +
                    "Single character only, full body, neutral three-quarter view, clear face, simple plain light background, " +
                    "consistent distinctive clothing and colours, polished 3D animated feature-film style, no text, no labels."
                val image = ImageGen.generate(app, sansPersonnagesProteges(prompt), "flux-2-klein-4b", 768, 1024,
                    huggingFace = !ImageGen.cloudflareUtilisable(app), coffre = false).first
                ImageGen.reference(image, File(travail, "figurant_${Personnages.slug(nom)}.jpg"))
            }.onFailure {
                echecs += "référence du personnage temporaire $nom : ${it.message?.take(120)}"
                if (ImageGen.cloudflareHorsService(app)) horsService = true
            }.getOrNull()
            if (fiche != null) referencesFigurants[nom] = fiche
        }
        if (horsService && sc.figurants.isNotEmpty() && referencesFigurants.size < sc.figurants.size)
            throw QuotaHistoireException("quota d'images atteint pendant la création des personnages")
        for ((i, p) in sc.plans.withIndex()) {
            verifierAnnulation()
            val nbChapitres = File(travail, "projet.json").takeIf { it.isFile }?.let {
                runCatching { org.json.JSONObject(it.readText()).optInt("chapitres", 1) }.getOrNull()
            }?.coerceIn(1, 8) ?: 1
            val chapitre = ((i * nbChapitres) / sc.plans.size + 1).coerceAtMost(nbChapitres)
            progres("🎨 Chapitre $chapitre/$nbChapitres — plan ${i + 1}/${sc.plans.size}…")
            val presents = persos.filter { it.nom in p.personnages }
            val refs = mutableListOf<File>()
            val referenceVideo = referencesVideo.getOrNull((i * referencesVideo.size / sc.plans.size).coerceIn(0, referencesVideo.lastIndex.coerceAtLeast(0)))
            if (referenceVideo != null) {
                refs += ImageGen.reference(referenceVideo, File(travail, "reference_video_$i.jpg")) ?: referenceVideo
            } else imageReference?.let { source ->
                refs += ImageGen.reference(source, File(travail, "image_reference.jpg")) ?: source
            }
            refs += presents.mapNotNull { pr -> File(pr.reference).takeIf { it.isFile } }
            while (refs.size > 3) refs.removeAt(refs.lastIndex)
            val figurantsDuPlan = sc.figurants.keys.filter { nom ->
                nom == p.parle || Regex("(?i)\\b${Regex.escape(nom)}\\b").containsMatchIn(p.visuel)
            }
            figurantsDuPlan.mapNotNull { referencesFigurants[it] }.forEach { if (refs.size < 3) refs += it }
            // Décor vide du lieu (une seule fois par lieu) ; à défaut, le plan précédent du même lieu.
            if (!horsService && refs.isNotEmpty() && p.lieu !in decors) decors[p.lieu] = runCatching {
                val brut = ImageGen.generate(app, sansPersonnagesProteges(Histoire.promptDecor(sc, p.lieu, vertical)), "flux-2-klein-4b", w, h,
                    huggingFace = !ImageGen.cloudflareUtilisable(app), coffre = false).first
                ImageGen.reference(brut, File(travail, "decor_${Personnages.slug(p.lieu)}.jpg"))
            }.getOrNull()
            val vide = decors[p.lieu]
            val precedent = if (vide == null) parLieu[p.lieu]?.let { ImageGen.reference(it, File(travail, "decor_$i.jpg")) } else null
            val decor = when { refs.size >= 4 -> Histoire.Decor.AUCUN; vide != null -> Histoire.Decor.VIDE; precedent != null -> Histoire.Decor.PLAN_PRECEDENT; else -> Histoire.Decor.AUCUN }
            when (decor) { Histoire.Decor.VIDE -> refs += vide!!; Histoire.Decor.PLAN_PRECEDENT -> refs += precedent!!; Histoire.Decor.AUCUN -> {} }
            val promptBase = Histoire.prompt(sc, p, persos, vertical, decor, transformationDemandee = transformationVisuelleDemandee(d))
            val prompt = sansPersonnagesProteges(if (referenceVideo != null)
                "The first reference image is a real frame from the original film. Preserve its exact 3D animated-film visual style, character identities, faces, species, body proportions, clothing, colours, lighting and environment. Recreate the corresponding moment in the same visual world. Apply only the explicitly requested transformation; do not make the characters photorealistic or redesign them. $promptBase"
            else promptBase)
            suspend fun dessiner(pr: String): File {
                // Hugging Face sait générer une image fixe mais ne prend pas les images de référence.
                // Si Cloudflare n'a plus de quota image, on garde la description visuelle analysée et on bascule sans référence.
                val refsDisponibles = if (ImageGen.cloudflareUtilisable(app)) refs else emptyList()
                return try {
                    ImageGen.generate(app, pr, "flux-2-klein-4b", w, h, huggingFace = refsDisponibles.isEmpty(),
                        references = refsDisponibles, coffre = false, referencesObligatoires = refsDisponibles.isNotEmpty()).first
                } catch (e: Exception) {
                    // Si le dernier compte Cloudflare vient d'épuiser son quota pendant cet appel,
                    // retente le plan sur Hugging Face sans référence plutôt que de perdre ce plan.
                    if (refsDisponibles.isNotEmpty() && ImageGen.cloudflareHorsService(app) && HfJetons.configure(app))
                        ImageGen.generate(app, pr, "flux-2-klein-4b", w, h, huggingFace = true, coffre = false).first
                    else throw e
                }
            }
            val fichierPlan = File(travail, "plan_${i + 1}.jpg")
            var f: File? = fichierPlan.takeIf { it.isFile }
            if (f == null && !horsService) {
                f = runCatching { dessiner(prompt) }.recoverCatching { e ->
                    // Refus du filtre : la même scène décrite plus sobrement.
                    if (ImageGen.refusFiltre(e.message.orEmpty())) dessiner("Frame of an animated short film. ${sc.style}. " +
                        (sc.lieux[p.lieu]?.let { "Place: $it. " } ?: "") + "${p.personnages.joinToString(" and ").ifBlank { "The characters" }} in a calm, friendly scene. No text.")
                    else throw e
                }.onFailure { e ->
                    if (ImageGen.cloudflareHorsService(app) && !HfJetons.configure(app)) { horsService = true; echecs += "images de l'histoire : ${e.message?.take(220)}" }
                    else echecs += "image ${i + 1} : ${e.message?.take(160)}"
                }.getOrNull()?.also { image ->
                    ImageGen.reference(image, fichierPlan)
                }
                // Un personnage en double (clone au second plan) ou collé sans s'intégrer au décor : un second essai, plus strict.
                if (f != null && Personnages.planRate(app, f, p.personnages) == true) {
                    val strict = sansPersonnagesProteges(Histoire.prompt(sc, p, persos, vertical, decor, strict = true))
                    val autre = runCatching { dessiner(strict) }.getOrNull()
                    if (autre != null) f = autre
                    if (autre == null || Personnages.planRate(app, autre, p.personnages) == true) clones++
                }
                // Un seul personnage enregistré dans le plan : vérifie qu'il est reconnaissable, sinon un second essai.
                val seul = presents.singleOrNull()
                if (f != null && seul != null && Personnages.memePersonnage(app, File(seul.reference).takeIf { it.isFile } ?: File(seul.image), f) == false) {
                    f = runCatching { dessiner("IMPORTANT: ${seul.nom} must look EXACTLY like reference image 1 (same species, colours, clothes, accessories). $prompt") }.getOrNull() ?: f
                    if (Personnages.memePersonnage(app, File(seul.reference).takeIf { it.isFile } ?: File(seul.image), f) == false) ratees++
                }
            }
            if (f == null) f = parLieu[p.lieu] ?: out.lastOrNull { it != null } ?: presents.firstNotNullOfOrNull { pr -> File(pr.image).takeIf { it.isFile } }
            if (f != null) parLieu[p.lieu] = f
            out += f
            if (horsService && i < sc.plans.lastIndex)
                throw QuotaHistoireException("quota d'images atteint après le plan ${i + 1}")
        }
        if (ratees > 0) echecs += "$ratees plan${if (ratees > 1) "s" else ""} où un personnage reste peu ressemblant malgré un second essai"
        if (clones > 0) echecs += "$clones plan${if (clones > 1) "s" else ""} où un personnage reste dessiné en double malgré un second essai"
        return out
    }

    /** Plan animé par IA : le clip (30 images/s), sa durée, et sa dernière image (pour prolonger une longue réplique). */
    private class ClipPlan(val fichier: File, val duree: Long, val derniere: File?)

    /**
     * Les plans animés par IA (Hugging Face Wan, quota gratuit : ≈ 3 par jour et par compte Hugging Face) : dans l'ordre de
     * l'histoire, tant que le quota et le temps (20 min) le permettent — celui qui parle parle vraiment (visage, bouche,
     * gestes), les plans d'action bougent. Les autres restent des images animées au montage (bouche synchronisée, ailes…).
     */
    private suspend fun animerPlans(app: JarvisApp, sc: Histoire.Scenario, images: List<File?>, repliques: Map<Int, Pair<ShortArray, Int>>, travail: File,
                                    vertical: Boolean, echecs: MutableList<String>, progres: (String) -> Unit): Map<Int, ClipPlan> {
        // Utiliser en priorité le quota vidéo fal.ai déjà configuré ; Hugging Face reste le secours gratuit.
        val falDisponible = ImageToVideoGen.disponible(app)
        val hfDisponible = HfJetons.configure(app)
        if (!falDisponible && !hfDisponible) {
            echecs += "animation IA des plans : configure un quota vidéo fal.ai ou un jeton Hugging Face dans Réglages › IA › Images & vidéo"
            return emptyMap()
        }
        val out = HashMap<Int, ClipPlan>()
        val candidats = sc.plans.indices.filter { images.getOrNull(it) != null }
        val limite = System.currentTimeMillis() + 20 * 60_000L
        for ((n, i) in candidats.withIndex()) {
            verifierAnnulation()
            val reste = limite - System.currentTimeMillis()
            if (reste < 60_000L) { echecs += "animation IA : ${out.size} plan${if (out.size > 1) "s" else ""} animé${if (out.size > 1) "s" else ""} sur ${candidats.size} (20 min écoulées)"; break }
            val p = sc.plans[i]
            progres("🎥 Animation IA du plan ${n + 1}/${candidats.size} (${if (falDisponible) "quota vidéo" else "Hugging Face"})…")
            val repliqueMs = repliques[i]?.let { (pcm, f) -> pcm.size * 1000L / f }
            val secondes = if (repliqueMs != null) ceil((repliqueMs + 600) / 1000.0).toInt().coerceIn(2, 5)
                else ceil(Histoire.dureePlan(p, null) / 1000.0).toInt().coerceIn(2, 3)   // plan muet : court (et moins de quota)
            var raison = ""
            val clip = withTimeoutOrNull(reste) {
                runCatching {
                    val prompt = sansPersonnagesProteges(Histoire.promptAnimation(p))
                    if (falDisponible) {
                        // Le quota vidéo récent permet réellement d'animer chaque image du scénario (image → vidéo).
                        ImageToVideoGen.generate(app, images[i]!!, prompt, secondes.toDouble()).first.readBytes()
                    } else withContext(Dispatchers.IO) {
                        VideoGen.genereClip(app, prompt, secondes, vertical, image = images[i])
                    }
                }.recoverCatching { falError ->
                    // Si fal.ai échoue, tenter le quota Hugging Face configuré avant de figer le plan.
                    if (hfDisponible) withContext(Dispatchers.IO) {
                        VideoGen.genereClip(app, sansPersonnagesProteges(Histoire.promptAnimation(p)), secondes, vertical, image = images[i])
                    } else throw falError
                }.onFailure { raison = it.message?.take(160).orEmpty() }.getOrNull()
            }
            if (clip == null || clip.size <= 10_000) {
                // Quota du jour épuisé (ou service indisponible) : les plans suivants restent des images animées au montage.
                echecs += "animation IA : ${out.size} plan${if (out.size > 1) "s" else ""} sur ${candidats.size} animé${if (out.size > 1) "s" else ""} " +
                    "(les autres en images animées : bouche synchronisée, ailes…)" + if (raison.isNotBlank()) " — $raison" else ""
                break
            }
            val brut = File(travail, "plan_${i}_16.mp4").apply { writeBytes(clip) }
            // Réplique plus longue que le clip : le clip s'étire sur toute la réplique (jamais d'image figée).
            val f = runCatching { en30ips(app, brut, travail, repliqueMs?.let { Histoire.dureePlan(p, it) }) }.getOrNull() ?: brut
            out[i] = ClipPlan(f, dureeMs(f) ?: (secondes * 1000L), derniereImage(f, File(travail, "fin_plan_$i.png")))
        }
        return out
    }

    /** Dernière image d'une vidéo (PNG), pour enchaîner sur une image fixe sans saut. */
    private fun derniereImage(video: File, dest: File): File? = runCatching {
        val r = android.media.MediaMetadataRetriever()
        try {
            r.setDataSource(video.absolutePath)
            val us = (r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: return null) * 1000
            val b = r.getFrameAtTime((us - 60_000).coerceAtLeast(0), android.media.MediaMetadataRetriever.OPTION_CLOSEST) ?: return null
            dest.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
            dest
        } finally { r.release() }
    }.getOrNull()

    /** Piste de voix de toute l'histoire : chaque réplique au début de son plan, silence ailleurs (mono 24 kHz). */
    private fun pisteHistoire(repliques: Map<Int, Pair<ShortArray, Int>>, debutPlan: Map<Int, Long>, totalMs: Long, f: File): File? {
        if (repliques.isEmpty()) return null
        val freq = 24_000
        val piste = ShortArray((totalMs * freq / 1000).toInt())
        for ((i, debutMs) in debutPlan) {
            val (pcm, fr) = repliques[i] ?: continue
            val s = MontagePro.reechantillonner(pcm, fr, freq)
            val debut = ((debutMs + DECALAGE_REPLIQUE) * freq / 1000).toInt()
            for (j in s.indices) { val x = debut + j; if (x in piste.indices) piste[x] = s[j] }
        }
        return MontagePro.ecrireMono(piste, freq, f)
    }

    /** Bouche de celui qui parle (repérée par Gemini sur chaque image) et parties mobiles des personnages. */
    private suspend fun bouchesHistoire(app: JarvisApp, sc: Histoire.Scenario, persos: List<Personnages.Personnage>, segments: List<Segment>, parleurs: List<Int>,
                                        bouches: HashMap<String, MontagePro.Bouche>, parties: HashMap<String, List<Parties.Partie>>, progres: (String) -> Unit) {
        if (app.store.geminiKeys.none { it.isNotBlank() }) return
        for ((k, sg) in segments.withIndex()) {
            if (!sg.image) continue
            verifierAnnulation()
            val p = sc.plans[parleurs[k]]
            val chemin = sg.fichier.absolutePath
            if (chemin in parties || chemin in bouches) continue
            progres("👄 Animation des personnages : plan ${k + 1}/${segments.size}…")
            val qui = p.parle.takeIf { it.isNotBlank() && it != Histoire.NARRATEUR }?.let { n ->
                val desc = persos.firstOrNull { it.nom == n }?.description ?: sc.figurants[n].orEmpty()
                if (desc.isNotBlank()) "$n (${desc.take(160)})" else n
            }
            val (boite, mobiles) = analyserPose(app, sg.fichier, qui ?: p.personnages.firstOrNull())
            if (mobiles.isNotEmpty()) parties[chemin] = mobiles
            if (qui != null) boite?.let { withContext(Dispatchers.IO) { MontagePro.boucheDessinee(sg.fichier, it) } }?.let { bouches[chemin] = it }
        }
    }

    /**
     * Messages d'échec regroupés : « image 1 : quota… », « image 2 : quota… » → « images 1, 2 : quota… » (le même
     * refus n'est plus répété neuf fois et la vraie cause du problème reste visible).
     */
    internal fun regrouper(echecs: List<String>): List<String> {
        val motif = Regex("^(image|plan|animation IA de l'image) (\\d+) : (.*)$", RegexOption.DOT_MATCHES_ALL)
        val groupes = LinkedHashMap<Pair<String, String>, MutableList<String>>()
        for (e in echecs) {
            val m = motif.find(e)
            if (m == null) { groupes.getOrPut("" to e) { mutableListOf() }; continue }
            val (genre, n, raison) = m.destructured
            groupes.getOrPut(genre to raison) { mutableListOf() } += n
        }
        return groupes.map { (cle, nums) ->
            val (genre, raison) = cle
            when {
                genre.isEmpty() -> raison
                nums.size == 1 -> "$genre ${nums[0]} : $raison"
                else -> when (genre) { "image" -> "images"; "plan" -> "plans"; else -> "animation IA des images" } + " ${nums.joinToString(", ")} : $raison"
            }
        }
    }

    private suspend fun <T> coroutineScopeAsync(blocs: List<suspend () -> T>): List<T> = kotlinx.coroutines.coroutineScope {
        blocs.map { b -> async(Dispatchers.IO) { b() } }.awaitAll()
    }

    // ------------------------------------------------------------------ scénario

    private suspend fun storyboard(app: JarvisApp, d: Demande, nbPlans: Int, k: Int, n: Int, progres: (String) -> Unit = {}): Storyboard {
        val historique = MontageCreatif.historique(app)
        val user = buildString {
            // Ta phrase exacte d'abord : le sujet ci-dessous est un résumé rédigé par l'IA.
            if (d.demande.isNotBlank()) append("DEMANDE EXACTE DE L'UTILISATEUR (prioritaire sur tout le reste) : ${d.demande.take(600)}\n")
            append("Sujet : ${d.sujet.ifBlank { "(voir script)" }}\n")
            if (d.script.isNotBlank()) append("Script fourni (prioritaire) :\n${d.script}\n")
            append("Durée totale : ${d.dureeS} secondes\nNombre de plans : $nbPlans\n")
            append("Format : ${if (d.tiktok) "TikTok vertical 9:16" else d.format}\n")
            if (d.paroles.isNotBlank() && d.paroles.lowercase() != "auto") append("Paroles imposées par l'utilisateur :\n${d.paroles}\n")
            else if (d.paroles.lowercase() == "auto") append("L'utilisateur veut une CHANSON avec paroles chantées : écris les paroles.\n")
            if (d.musique.isNotBlank() && d.musique.lowercase() !in setOf("auto", "aucune")) append("Musique souhaitée : ${d.musique}\n")
            if (d.voixOff.isNotBlank() && d.voixOff.lowercase() !in setOf("auto", "aucune", "oui", "non")) append("Voix off imposée : ${d.voixOff}\n")
            if (n > 1) append("C'est la variante $k sur $n : choisis un angle, une accroche et des visuels DIFFÉRENTS des autres variantes.\n")
            if (d.style.isNotBlank()) append("Signature et ton de la chaîne (à respecter dans chaque plan, la voix off et l'image « signature ») : ${d.style}\n")
            append(Personnages.consigneScenario(personnagesDe(app, d)))
            if (d.formatCreatif.isNotBlank()) append("FORMAT CRÉATIF DE CETTE VIDÉO (sauf si la demande en impose un autre) : ${d.formatCreatif} — adapte-le à la demande.\n")
            if (d.tiktok) {
                if (d.suitLaChaine) {
                    // Demande dans la niche : ressembler aux vidéos de la chaîne, sans en recopier les textes.
                    append("Univers de la chaîne : garde LE MÊME sujet principal (même apparence, mêmes couleurs) d'un plan à l'autre ; chaque plan sert " +
                        "la demande et peut montrer un symbole de la niche quand c'est pertinent. Ni masque, ni portail magique, ni rue ou objet quelconque, " +
                        "ni texte écrit DANS l'image (vêtements, panneaux).\n")
                    app.store.tiktokBandeau.value.takeIf { it.isNotBlank() }?.let { append("Bandeau habituel (inspire-t'en, mais écris un bandeau PROPRE à cette vidéo) : $it\n") }
                } else {
                    append("Cette demande sort de la niche habituelle de la chaîne : suis UNIQUEMENT la demande. N'ajoute ni phénix, ni drapeau, ni symbole " +
                        "patriotique, ni ton de la chaîne qui n'y sont pas demandés ; invente librement autour de ce qui est demandé.\n")
                }
                append("Personnages protégés par le droit d'auteur (Astérix, Obélix, héros de BD, de films ou de jeux) : jamais ; à la place, des personnages " +
                    "ORIGINAUX, sans reprendre leur apparence.\n" +
                    "ORIGINALITÉ (obligatoire) : cette vidéo doit être UNIQUE — titre, accroche, textes à l'écran (1 à 5 mots, percutants), voix off et appel " +
                    "à l'action NEUFS, propres à CE sujet. Interdit : les formules passe-partout (« Tu en penses quoi ? », « Dis-moi en commentaire », " +
                    "« Partage si tu es fier », « Histoire de France », « Fierté éternelle », « Renaissance », « Héritage vivant »…).\n" +
                    "ACCROCHE ET ENGAGEMENT (obligatoires) : le texte du 1er plan et la 1re phrase de la voix off accrochent tout de suite (question, " +
                    "affirmation surprenante, mystère — 6 mots au plus) ; le DERNIER plan et la fin de la voix off posent une question PRÉCISE sur ce sujet, " +
                    "à laquelle on a envie de répondre en commentaire, puis invitent à liker et partager avec des mots à toi ; la légende reprend cette question.\n" +
                    "« bandeau » : 2 à 4 mots propres à CETTE vidéo (ou vide).\n")
            }
            append(MontageCreatif.consigneHistorique(historique))
        }

        // Passe 1 : comprendre le brief, les contraintes, le public et l'intention avant de rédiger les prompts.
        progres("🧠 Analyse de ta demande…")
        val analyseBrute = runCatching { app.llm.agent(Prompts.MONTAGE_ANALYSE, user, temperature = 0.8) }.getOrDefault("")
        val analyseJson = runCatching {
            JSONObject(analyseBrute.substring(analyseBrute.indexOf('{'), analyseBrute.lastIndexOf('}') + 1))
        }.getOrNull()
        val analyse = analyseJson?.takeIf { it.optString("brief_generation").isNotBlank() }?.let { j ->
            listOf("intention", "public", "idee_centrale", "angle_narratif", "ton", "structure", "accroche",
                "continuite", "direction_artistique", "brief_generation").mapNotNull { key ->
                j.optString(key).takeIf { it.isNotBlank() && it != "null" }?.let { "$key : $it" }
            }.plus(listOf("contraintes", "hypotheses").flatMap { key ->
                val a = j.optJSONArray(key) ?: return@flatMap emptyList()
                (0 until a.length()).map { index -> "$key : ${a.optString(index)}" }
            }).joinToString("\n")
        }.orEmpty()

        // Ne lance aucune génération si la première étape d’analyse n’a fourni aucun contenu exploitable.

        // Passe 2 : transformer l'analyse et le brief original en storyboard + prompts par plan.
        progres("✍️ Scénario et prompts des $nbPlans plans…")
        val contexte = buildString {
            append(user)
            if (analyse.isNotBlank()) append("\nANALYSE PRÉALABLE À RESPECTER :\n$analyse\n")
        }
        // Écriture créative (température haute) ; réécrite une fois si elle reprend les textes des dernières vidéos.
        fun lire(b: String) = runCatching { JSONObject(b.substring(b.indexOf('{'), b.lastIndexOf('}') + 1)) }.getOrNull()
        fun textes(x: JSONObject?) = x?.optJSONArray("plans")?.let { a -> (0 until a.length()).map { a.optJSONObject(it)?.optString("texte").orEmpty() } }.orEmpty()
        val premier = lire(runCatching { app.llm.agent(Prompts.MONTAGE, contexte, temperature = 0.95, maxTokens = 4096) }.getOrDefault(""))
        val j = if (premier != null && MontageCreatif.tropRepetitif(textes(premier), premier.optString("voix_off"), historique)) {
            progres("✍️ Scénario trop proche des vidéos précédentes : réécriture…")
            val repris = MontageCreatif.repetitions(textes(premier), premier.optString("voix_off"), historique)
            lire(runCatching { app.llm.agent(Prompts.MONTAGE, contexte + "\nTON PREMIER JET REPRENAIT DES TEXTES DES VIDÉOS PRÉCÉDENTES (" +
                repris.joinToString(" / ") { it.take(50) } + ") : réécris TOUT avec un angle, des textes et une voix off entièrement neufs.\n", temperature = 1.0, maxTokens = 4096) }
                .getOrDefault("")) ?: premier
        } else premier
        val plans = j?.optJSONArray("plans")?.let { a ->
            (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map {
                Plan(it.optString("visuel").ifBlank { d.sujet }, it.optString("texte").trim(), it.optString("recherche").trim(), it.optString("source").trim().lowercase())
            }
        }.orEmpty().ifEmpty {
            runCatching { app.llm.agent(Prompts.TIKTOK_PLANS, contexte) }.getOrDefault(d.sujet)
                .lines().map { it.trim().removePrefix("-").trim() }.filter { it.isNotBlank() }.map { Plan(it, "") }
        }.ifEmpty { listOf(Plan(d.sujet, "")) }
        MontageCreatif.memoriser(app, MontageCreatif.Trace(j?.optString("titre").orEmpty().ifBlank { d.sujet.take(60) }, d.formatCreatif,
            plans.map { it.texte }, j?.optString("voix_off").orEmpty(), j?.optString("bandeau").orEmpty().trim(), j?.optString("legende").orEmpty()))
        return Storyboard(
            titre = j?.optString("titre").orEmpty().ifBlank { d.sujet.take(60) },
            analyse = analyse,
            plans = plans,
            voixOff = j?.optString("voix_off").orEmpty(),
            musique = j?.optString("musique").orEmpty().ifBlank { "upbeat modern instrumental background music" },
            paroles = if (d.paroles.isNotBlank() && d.paroles.lowercase() != "auto") d.paroles else j?.optString("paroles").orEmpty(),
            legende = j?.optString("legende").orEmpty(),
            signature = j?.optString("signature").orEmpty().trim(),
            bandeau = j?.optString("bandeau").orEmpty().trim()
        )
    }

    // ------------------------------------------------------------------ médias existants

    /** Vidéos/images désignées par l'utilisateur : jarvis-video-ia:…, dernieres_videos:N, jarvis-img:…, coffre, stockage du téléphone. */
    private fun resoudreSources(app: JarvisApp, sources: String, travail: File): List<Pair<File, Boolean>> {
        if (sources.isBlank()) return emptyList()
        val out = mutableListOf<File>()
        sources.split(';', '\n').map { it.trim().trim('"', '\'') }.filter { it.isNotBlank() }.forEach { s ->
            val m = Regex("(?i)^derni[eè]res?_?(videos?|vid[ée]os?|images?):?(\\d*)$").find(s)
            when {
                m != null -> {
                    val nb = m.groupValues[2].toIntOrNull() ?: 5
                    if (m.groupValues[1].startsWith("im", true)) {
                        File(app.filesDir, "images").listFiles()?.filter { it.extension.lowercase() in IMAGE }?.sortedByDescending { it.lastModified() }?.take(nb)?.let { out += it }
                    } else dossier(app).listFiles()?.filter { it.extension.lowercase() in VIDEO }?.sortedByDescending { it.lastModified() }?.take(nb)?.let { out += it }
                }
                s.startsWith("jarvis-video-ia:") -> VideoGen.fichier(app, s)?.let { out += it }
                s.startsWith("jarvis-img:") -> ImageGen.fichier(app, s.removePrefix("jarvis-img:"))?.let { out += it }
                // Chemin absolu d'une vidéo privée déjà récupérée (ex. recréation TikTok) : la transmettre telle quelle.
                File(s).takeIf { it.isAbsolute && it.isFile && it.canRead() } != null -> out += File(s)
                // Fichier joint à la conversation (bouton +) ou importé dans la bibliothèque.
                DocumentStore.find(app, s)?.takeIf { it.extension.lowercase() in VIDEO + IMAGE } != null ->
                    out += DocumentStore.find(app, s)!!
                else -> {
                    val telephone = runCatching { File(Stockage.racine(), s.trim('/')).takeIf { it.isFile && it.canRead() } }.getOrNull()
                    if (telephone != null) out += telephone
                    else {
                        val o = app.obsidian
                        val chemins = o.resoudre(s)?.let { r -> if (r.substringAfterLast('/').contains('.')) listOf(r) else o.chercherFichiers("$r/*", limite = 200) }
                            ?: o.chercherFichiers(s, limite = 200)
                        chemins.filter { it.substringAfterLast('.', "").lowercase() in VIDEO + IMAGE }
                            .forEach { c -> o.versFichierLocal(c, File(travail, "sources"))?.let { out += it } }
                    }
                }
            }
        }
        return out.distinctBy { it.absolutePath }.map { it to (it.extension.lowercase() in IMAGE) }
    }

    /** Refus d'une vidéo hors sujet : pourquoi, quand ça repartira, et comment forcer. */
    internal fun horsSujetMessage(raison: String, horsSujet: Int, voulues: Int, sujet: String): String =
        "❌ Vidéo non créée : $horsSujet image${if (horsSujet > 1) "s" else ""} sur $voulues n'auraient pas montré « ${sujet.take(60)} » " +
            "(seules des photos libres de droits sans rapport étaient disponibles). Je préfère ne pas te livrer une vidéo hors sujet.\n" +
            "Cause : " + raison.ifBlank { "images IA indisponibles" } + ".\n" +
            "➡️ Relance après la remise à zéro du quota (1 h du matin), ajoute un 2e compte Cloudflare gratuit (Réglages › IA › Images & vidéo : " +
            "chaque compte = ≈ 60 images par jour), ou dis « avec Pixabay » pour accepter des photos libres de droits."

    /** Image téléchargée lisible et pas presque toute noire (une image transparente ou ratée donnait un écran noir). */
    private fun imageUtilisable(f: File): Boolean = runCatching {
        val o = android.graphics.BitmapFactory.Options().apply { inSampleSize = 8 }
        val b = android.graphics.BitmapFactory.decodeFile(f.absolutePath, o) ?: return@runCatching false
        try {
            var somme = 0L; var n = 0
            for (y in 0 until b.height step 4) for (x in 0 until b.width step 4) {
                val c = b.getPixel(x, y)
                somme += (((c shr 16) and 0xff) + ((c shr 8) and 0xff) + (c and 0xff)) * (((c ushr 24) and 0xff)) / 255
                n++
            }
            n > 0 && somme / (3L * n) >= 18
        } finally { b.recycle() }
    }.getOrDefault(true)

    /** Sujet récurrent des vidéos de la chaîne quand elle parle de phénix (repris dans chaque plan qui n'en montre aucun symbole). */
    internal const val ANCRE_PHENIX = "a majestic phoenix with blue, white and red flaming wings in the colours of the French flag"

    internal val SYMBOLES = Regex("(?i)ph[oeé]+ni|flag|drapeau|tricolo|marianne|rooster|\\bcoq|eiffel|triomphe|triumph|notre.?dame|mont.?saint|versailles|" +
        "firefighter|pompier|farmer|agricult|tractor|tracteur|soldier|soldat|\\bfrance|french|paris|chateau|château|cathedral")

    /**
     * Personnages protégés (Astérix, Obélix, héros de BD, de films, de jeux…) : jamais reproduits (droit d'auteur, retrait
     * possible par TikTok) ; ils deviennent des personnages ORIGINAUX (des guerriers gaulois pour l'univers d'Astérix).
     */
    internal fun sansPersonnagesProteges(visuel: String): String = Personnages.remplacerProteges(visuel)

    /** Plan sans aucun symbole de la chaîne : le sujet récurrent ([ancre]) y est ajouté. */
    internal fun ancrer(visuel: String, ancre: String): String =
        if (ancre.isBlank() || SYMBOLES.containsMatchIn(visuel)) visuel else "$ancre, $visuel"

    /** Interdits de l'image : jamais de texte (« Unité » sur un t-shirt), ni de personnage inventé quand le plan n'en demande pas. */
    internal fun interdits(visuel: String, avecPersonnages: Boolean = false): String {
        val personnes = avecPersonnages || Regex("(?i)firefighter|pompier|farmer|agricult|soldier|soldat|crowd|foule|people|person|\\bman\\b|woman|child|famil|marianne|warrior|guerrier|chief|chef|king|roi|queen|reine|knight|chevalier|character|personnage").containsMatchIn(visuel)
        return visuel + ", no text, no letters, no words, no writing on clothes or signs, no logo, no watermark" +
            if (personnes) ", no masks" else ", no people, no human figures, no masks"
    }

    /** Images de sortie pour chaque image source : [n] images à [source] i/s → [cible] i/s constants (1 ou 2 chacune). */
    internal fun repartitionTrames(n: Int, source: Double, cible: Double = 30.0): List<Int> =
        (0 until n).map { k -> (Math.round((k + 1) * cible / source) - Math.round(k * cible / source)).toInt().coerceAtLeast(1) }

    /** Cadence moyenne d'une vidéo (images / seconde) d'après ses premières secondes ; null si illisible. */
    private fun ipsVideo(f: File): Double? = runCatching {
        val ex = android.media.MediaExtractor()
        try {
            ex.setDataSource(f.absolutePath)
            val piste = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true } ?: return@runCatching null
            ex.selectTrack(piste)
            var n = 0; var premier = -1L; var dernier = 0L
            while (n < 240) {
                val t = ex.sampleTime
                if (t < 0) break
                if (premier < 0) premier = t
                dernier = t; n++
                if (!ex.advance()) break
            }
            if (n < 3 || dernier <= premier) null else (n - 1) * 1_000_000.0 / (dernier - premier)
        } finally { ex.release() }
    }.getOrNull()

    /**
     * Ordre des images d'un clip de [n] images à [ips] i/s pour durer [cibleMs] (null : sa durée naturelle) : (image, nombre
     * de trames à 30 i/s). Un peu plus long : léger ralenti (au plus ×1,4) ; bien plus long : aller-retour ralenti
     * (0 → fin → 0…) — le personnage continue de bouger au lieu de se figer sur la dernière image du clip.
     */
    internal fun ordreTrames(n: Int, ips: Double, cibleMs: Long?): List<Pair<Int, Int>> {
        val naturelMs = n * 1000.0 / ips
        if (n < 3 || cibleMs == null || cibleMs <= naturelMs * 1.05) return repartitionTrames(n, ips).mapIndexed { k, t -> k to t }
        val source = ips / (cibleMs / naturelMs).coerceAtMost(1.4)
        val besoin = ceil(cibleMs / 1000.0 * source - 1e-6).toInt()
        val ordre = ArrayList<Int>(besoin)
        var k = 0; var sens = 1
        while (ordre.size < besoin) {
            ordre += k
            if (k + sens !in 0 until n) sens = -sens
            k += sens
        }
        return repartitionTrames(ordre.size, source).mapIndexed { j, t -> ordre[j] to t }
    }

    /**
     * Clip à moins de 23 images/s (animation IA à 16 i/s, refusée par TikTok) → copie à 30 images/s CONSTANTES : chaque
     * image du clip est reprise 1 ou 2 fois, la durée et le mouvement restent identiques — ou, avec [cibleMs], étirés à cette
     * durée (ralenti, puis aller-retour : voir [ordreTrames]). null si impossible.
     */
    @OptIn(UnstableApi::class)
    private suspend fun en30ips(app: JarvisApp, clip: File, dossier: File, cibleMs: Long? = null): File? {
        if (android.os.Build.VERSION.SDK_INT < 28) return null
        val ips = ipsVideo(clip) ?: return null
        if (ips >= 23.0 && cibleMs == null) return clip
        val images = withContext(Dispatchers.IO) {
            val mmr = android.media.MediaMetadataRetriever()
            try {
                mmr.setDataSource(clip.absolutePath)
                val n = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toIntOrNull() ?: return@withContext emptyList<File>()
                val out = mutableListOf<File>()
                var k = 0
                while (k < n) {
                    val lot = runCatching { mmr.getFramesAtIndex(k, minOf(10, n - k)) }.getOrNull() ?: break
                    lot.forEach { b -> out += File(dossier, "${clip.nameWithoutExtension}_i${out.size}.jpg").also { f -> f.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 92, it) }; b.recycle() } }
                    k += lot.size
                    if (lot.isEmpty()) break
                }
                out
            } finally { runCatching { mmr.release() } }
        }
        if (images.size < 3) return null
        val items = ordreTrames(images.size, ips, cibleMs).map { (k, trames) ->
            val ms = trames * 1000L / 30
            EditedMediaItem.Builder(MediaItem.Builder().setUri(Uri.fromFile(images[k])).setImageDurationMs(ms).build())
                .setDurationUs(ms * 1000).setFrameRate(30).setRemoveAudio(true).build()
        }
        val sortie = File(dossier, clip.nameWithoutExtension.removeSuffix("_16") + "_30.mp4")
        if (sortie.exists()) sortie.delete()
        try {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine<Unit> { cont ->
                    val selecteur = androidx.media3.transformer.EncoderSelector { mime ->
                        val tous = androidx.media3.transformer.EncoderUtil.getSupportedEncoders(mime)
                        com.google.common.collect.ImmutableList.copyOf(tous.filter { encodeurLogiciel(it.name) }.ifEmpty { tous })
                    }
                    val transformer = Transformer.Builder(app).setVideoMimeType(androidx.media3.common.MimeTypes.VIDEO_H264)
                        .setPortraitEncodingEnabled(true)
                        .setEncoderFactory(androidx.media3.transformer.DefaultEncoderFactory.Builder(app).setVideoEncoderSelector(selecteur).setEnableFallback(true).build())
                        .addListener(object : Transformer.Listener {
                            override fun onCompleted(c: Composition, r: ExportResult) { if (cont.isActive) cont.resume(Unit) }
                            override fun onError(c: Composition, r: ExportResult, e: ExportException) { if (cont.isActive) cont.resumeWithException(e) }
                        }).build()
                    cont.invokeOnCancellation { runCatching { transformer.cancel() } }
                    transformer.start(Composition.Builder(listOf(EditedMediaItemSequence(items))).build(), sortie.absolutePath)
                }
            }
        } finally { images.forEach { it.delete() } }
        return sortie.takeIf { it.length() > 10_000 && (ipsVideo(it) ?: 0.0) >= 23.0 }
    }

    /** Image du plan avec son texte (et le bandeau) dessinés DEDANS, au format final : repli quand l'incrustation est refusée. */
    private fun imageAvecTexte(src: File, texte: String, bandeauTexte: String, largeur: Int, hauteur: Int, tiktok: Boolean, dest: File): File? = runCatching {
        val b = android.graphics.BitmapFactory.decodeFile(src.absolutePath) ?: return@runCatching null
        val sortie = Bitmap.createBitmap(largeur, hauteur, Bitmap.Config.ARGB_8888)
        val c = Canvas(sortie)
        val k = maxOf(largeur.toFloat() / b.width, hauteur.toFloat() / b.height)
        c.drawBitmap(b, null, android.graphics.RectF((largeur - b.width * k) / 2, (hauteur - b.height * k) / 2, (largeur + b.width * k) / 2, (hauteur + b.height * k) / 2),
            Paint(Paint.FILTER_BITMAP_FLAG))
        b.recycle()
        fun poser(bmp: Bitmap, ancreY: Float) { c.drawBitmap(bmp, 0f, (1f - (ancreY + 1f) / 2f) * hauteur - bmp.height / 2f, null); bmp.recycle() }
        if (texte.isNotBlank()) poser(if (tiktok) bandeau(texte.uppercase(), largeur, taille = 0.065f) else bandeau(texte, largeur), if (tiktok) -0.12f else -0.58f)
        if (bandeauTexte.isNotBlank()) poser(bandeau(bandeauTexte.uppercase(), largeur, taille = 0.038f), 0.9f)
        dest.outputStream().use { sortie.compress(Bitmap.CompressFormat.JPEG, 93, it) }
        sortie.recycle()
        dest
    }.getOrNull()

    /** Encodeurs logiciels d'Android (Google) : fiables partout, à la différence de certains encodeurs matériels. */
    internal fun encodeurLogiciel(nom: String) = nom.startsWith("c2.android.") || nom.startsWith("OMX.google.")

    /**
     * Image vidéo abîmée : au moins 16 octets nuls d'affilée, impossible dans une image H.264 / H.265 valide (le format
     * interdit plus de deux zéros de suite dans une image) mais typique d'un encodeur matériel défaillant.
     */
    internal fun echantillonAbime(octets: ByteArray, taille: Int = octets.size): Boolean {
        var suite = 0
        for (i in 0 until minOf(taille, octets.size)) {
            if (octets[i].toInt() == 0) { if (++suite >= 16) return true } else suite = 0
        }
        return false
    }

    /**
     * Note d'un export pour choisir le meilleur : le SON compte le plus (voix off), puis le texte (accroche), puis une
     * image sans défaut (1 ou 2 images abîmées valent mieux qu'une image floue en très basse résolution), puis la taille.
     */
    internal fun scoreExport(avecSon: Boolean, avecTexte: Boolean, abimees: Int, cote: Int): Long {
        val qualite = when {
            abimees == 0 -> if (cote == 0 || cote >= 540) 1_000L else 400L
            abimees <= 2 -> 600L - abimees * 50L
            abimees <= 6 -> 300L - abimees * 20L
            else -> -abimees.toLong()
        }
        return (if (avecSon) 4_000L else 0L) + (if (avecTexte) 2_000L else 0L) + qualite + cote / 10
    }

    /** Plus grande taille (même format) que l'encodeur logiciel accepte : (largeur, hauteur, portrait direct ?) ou null. */
    private fun tailleLogicielle(largeur: Int, hauteur: Int): Triple<Int, Int, Boolean>? {
        val vertical = hauteur >= largeur
        val cotes = listOf(1080, 720, 576, 540, 480, 432, 360).filter { it <= min(largeur, hauteur) }
        for (c in cotes) {
            val long = (c * 16 / 9 + 15) / 16 * 16
            val (l, h) = if (vertical) c to long else long to c
            reglageLogiciel(l, h)?.let { return Triple(l, h, it) }
        }
        return null
    }

    /**
     * Encodeur logiciel H.264 capable de [l] × [h] à 30 i/s : true = en portrait direct, false = en paysage + rotation,
     * null = aucun (taille refusée, ou pas d'encodeur logiciel sur ce téléphone).
     */
    private fun reglageLogiciel(l: Int, h: Int): Boolean? = runCatching {
        val encodeurs = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder && encodeurLogiciel(it.name) && it.supportedTypes.any { t -> t.equals("video/avc", ignoreCase = true) } }
        var paysage = false
        for (e in encodeurs) {
            val caps = e.getCapabilitiesForType("video/avc").videoCapabilities ?: continue
            if (caps.areSizeAndRateSupported(l, h, 30.0)) return@runCatching true
            if (caps.areSizeAndRateSupported(h, l, 30.0)) paysage = true
        }
        if (paysage) false else null
    }.getOrNull()

    /** Vidéo [f] : (images abîmées, côté court de l'image encodée) ; (0, 0) si la vérification échoue. */
    private fun analyser(f: File): Pair<Int, Int> = runCatching {
        val ex = android.media.MediaExtractor()
        try {
            ex.setDataSource(f.absolutePath)
            val piste = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                ?: return@runCatching 0 to 0
            val format = ex.getTrackFormat(piste)
            val cote = runCatching { min(format.getInteger(android.media.MediaFormat.KEY_WIDTH), format.getInteger(android.media.MediaFormat.KEY_HEIGHT)) }.getOrDefault(0)
            ex.selectTrack(piste)
            val tampon = java.nio.ByteBuffer.allocate(8 * 1024 * 1024)
            val octets = ByteArray(tampon.capacity())
            var n = 0
            while (true) {
                tampon.clear()
                val t = ex.readSampleData(tampon, 0)
                if (t < 0) break
                tampon.position(0)
                tampon.get(octets, 0, t)
                if (echantillonAbime(octets, t)) n++
                if (!ex.advance()) break
            }
            n to cote
        } finally { ex.release() }
    }.getOrDefault(0 to 0)

    /** Cadence moyenne de toute la vidéo (images / seconde), telle que TikTok la mesure ; null si illisible. */
    private fun cadenceMoyenne(f: File): Double? = runCatching {
        val ex = android.media.MediaExtractor()
        try {
            ex.setDataSource(f.absolutePath)
            val piste = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true } ?: return@runCatching null
            ex.selectTrack(piste)
            var n = 0; var max = 0L; var min = Long.MAX_VALUE
            while (true) {
                val t = ex.sampleTime
                if (t < 0) break
                n++; if (t > max) max = t; if (t < min) min = t
                if (!ex.advance()) break
            }
            if (n < 3 || max <= min) null else (n - 1) * 1_000_000.0 / (max - min)
        } finally { ex.release() }
    }.getOrNull()

    private fun dureeMs(f: File): Long? = runCatching {
        MediaMetadataRetriever().run {
            try { setDataSource(f.absolutePath); extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() } finally { release() }
        }
    }.getOrNull()?.takeIf { it > 0 } ?: if (f.extension.lowercase() == "wav") dureeWav(f) else null

    /** Durée d'un WAV lue dans son en-tête (certains téléphones ne la donnent pas via MediaMetadataRetriever). */
    internal fun dureeWav(f: File): Long? = runCatching {
        val b = f.inputStream().use { ins -> val t = ByteArray(4096); val n = ins.read(t).coerceAtLeast(0); t.copyOf(n) }
        fun le32(o: Int) = (b[o].toLong() and 0xff) or ((b[o + 1].toLong() and 0xff) shl 8) or ((b[o + 2].toLong() and 0xff) shl 16) or ((b[o + 3].toLong() and 0xff) shl 24)
        if (String(b, 0, 4) != "RIFF" || String(b, 8, 4) != "WAVE") return@runCatching null
        var o = 12; var octetsParSeconde = 0L; var donnees = -1L; var debutDonnees = 0
        while (o + 8 <= b.size) {
            val id = String(b, o, 4); val taille = le32(o + 4)
            if (id == "fmt ") octetsParSeconde = le32(o + 16)
            if (id == "data") { donnees = taille; debutDonnees = o + 8; break }
            o += 8 + taille.toInt() + (taille.toInt() and 1)
        }
        // Taille « data » absente ou invalide (écriture en flux) : le reste du fichier.
        if (donnees <= 0 || donnees > f.length()) donnees = f.length() - debutDonnees
        if (octetsParSeconde <= 0) null else donnees * 1000 / octetsParSeconde
    }.getOrNull()

    // ------------------------------------------------------------------ voix off

    /** Synthèse vocale française du téléphone vers un fichier WAV (gratuit, hors ligne selon le moteur). */
    private suspend fun synthese(app: JarvisApp, texte: String, sortie: File): File? = withTimeoutOrNull(90_000) {
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<File?> { cont ->
                var tts: TextToSpeech? = null
                tts = TextToSpeech(app) { st ->
                    val t = tts
                    if (st != TextToSpeech.SUCCESS || t == null) { if (cont.isActive) cont.resume(null); return@TextToSpeech }
                    t.language = Locale.FRANCE
                    t.setSpeechRate(1.05f)
                    t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(id: String?) {}
                        override fun onDone(id: String?) { t.shutdown(); if (cont.isActive) cont.resume(sortie.takeIf { it.length() > 1000 }) }
                        @Deprecated("Deprecated in Java")
                        override fun onError(id: String?) { t.shutdown(); if (cont.isActive) cont.resume(null) }
                    })
                    if (t.synthesizeToFile(texte.take(3900), Bundle(), sortie, "voix_off") != TextToSpeech.SUCCESS) { t.shutdown(); if (cont.isActive) cont.resume(null) }
                }
                cont.invokeOnCancellation { runCatching { tts?.shutdown() } }
            }
        }
    }

    /** Morceaux de 190 caractères au plus, coupés entre deux mots (limite de la voix Google Traduction). */
    internal fun morceaux(phrases: List<String>, max: Int = 190): List<String> = phrases.flatMap { p ->
        if (p.length <= max) listOf(p) else p.split(' ').fold(mutableListOf("")) { acc, mot ->
            if ((acc.last() + " " + mot).trim().length > max) acc += mot else acc[acc.size - 1] = (acc.last() + " " + mot).trim()
            acc
        }
    }.filter { it.isNotBlank() }

    /** Voix de Google Traduction (gratuite, non officielle) : (texte, fichier mp3, durée) par morceau, ou liste vide. */
    private suspend fun voixGoogle(phrases: List<String>, dossier: File): List<Triple<String, File, Long>> = withContext(Dispatchers.IO) {
        val http = okhttp3.OkHttpClient.Builder().connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS).readTimeout(20, java.util.concurrent.TimeUnit.SECONDS).build()
        val out = mutableListOf<Triple<String, File, Long>>()
        for ((i, m) in morceaux(phrases).withIndex()) {
            val url = "https://translate.google.com/translate_tts?ie=UTF-8&client=tw-ob&tl=fr&q=" + java.net.URLEncoder.encode(m, "UTF-8")
            val f = File(dossier, "voix_google_$i.mp3")
            val ok = runCatching {
                http.newCall(okhttp3.Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (Linux; Android 16)").build()).execute().use { r ->
                    val b = r.body?.bytes()
                    if (r.isSuccessful && b != null && b.size > 1_000) { f.writeBytes(b); true } else false
                }
            }.getOrDefault(false)
            val duree = if (ok) dureeMs(f) else null
            if (duree == null || duree <= 0) return@withContext emptyList()
            out += Triple(m, f, duree)
        }
        out
    }

    /** Voix Gemini des montages : narrateur de bande-annonce, grave et intense. */
    private const val VOIX_MONTAGE = "Alnilam"

    private fun styleVoix(d: Demande) = "Voix de narrateur de bande-annonce, profonde, intense et solennelle, ton engagé et habité, rythme soutenu avec de courtes pauses." +
        (if (d.style.isNotBlank()) " Ton de la chaîne : ${d.style.take(160)}." else "") +
        " Parle en français, débit naturel ; ne prononce jamais la ponctuation ni les symboles."

    /** PCM 16 bits → fichier WAV. */
    internal fun ecrireWav(pcm: ByteArray, frequence: Int, canaux: Int, f: File) {
        val b = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(canaux.toShort()).putInt(frequence).putInt(frequence * canaux * 2)
            .putShort((canaux * 2).toShort()).putShort(16)
        b.put("data".toByteArray()).putInt(pcm.size)
        f.outputStream().use { it.write(b.array()); it.write(pcm) }
    }

    /**
     * Voix off phrase par phrase (un fichier WAV par phrase, même moteur et même voix) : renvoie chaque fichier et sa
     * durée, ou une liste vide si la synthèse échoue (repli : une seule piste, sans sous-titres).
     */
    private suspend fun synthesePhrases(app: JarvisApp, phrases: List<String>, dossier: File): List<Pair<File, Long>> {
        val tts = withTimeoutOrNull(20_000) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine<TextToSpeech?> { cont ->
                    var t: TextToSpeech? = null
                    t = TextToSpeech(app) { st -> if (cont.isActive) cont.resume(if (st == TextToSpeech.SUCCESS) t else null) }
                }
            }
        } ?: return emptyList()
        return try {
            tts.language = Locale.FRANCE
            tts.setSpeechRate(1.05f)
            val out = mutableListOf<Pair<File, Long>>()
            for ((i, p) in phrases.withIndex()) {
                val f = File(dossier, "voix_$i.wav")
                val ok = withTimeoutOrNull(30_000) {
                    suspendCancellableCoroutine<Boolean> { cont ->
                        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(id: String?) {}
                            override fun onDone(id: String?) { if (cont.isActive) cont.resume(true) }
                            @Deprecated("Deprecated in Java")
                            override fun onError(id: String?) { if (cont.isActive) cont.resume(false) }
                        })
                        if (tts.synthesizeToFile(p.take(3900), Bundle(), f, "voix_$i") != TextToSpeech.SUCCESS && cont.isActive) cont.resume(false)
                    }
                } == true
                val duree = if (ok && f.length() > 1000) dureeMs(f) else null
                if (duree == null || duree <= 0) return emptyList()
                out += f to duree
            }
            out
        } finally { runCatching { tts.shutdown() } }
    }

    /**
     * Temps d'une incrustation : selon les versions d'Android/Media3, l'horodatage reçu par un effet est celui de la
     * vidéo finale ou celui du plan. Le premier horodatage reçu tranche ; renvoie le temps dans la vidéo finale (µs).
     */
    private class Horloge(private val debutUs: Long) {
        private var premier: Long? = null
        fun global(t: Long): Long {
            val p = premier ?: t.also { premier = it }
            return if (debutUs > 0 && p >= debutUs - 100_000) t else t + debutUs
        }
        fun local(t: Long): Long = global(t) - debutUs
    }

    /** Sous-titres d'un plan : le morceau de phrase dit à cet instant (aucun entre deux phrases). */
    @OptIn(UnstableApi::class)
    private class OverlaySousTitres(private val reperes: List<SousTitres.Repere>, private val debutUs: Long, private val largeur: Int) : BitmapOverlay() {
        private val horloge = Horloge(debutUs)
        private val vide = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        private val cache = HashMap<SousTitres.Repere, Bitmap>()
        private val reglages = OverlaySettings.Builder().setBackgroundFrameAnchor(0f, -0.5f).build()
        override fun getBitmap(presentationTimeUs: Long): Bitmap {
            val r = SousTitres.a(reperes, horloge.global(presentationTimeUs) / 1000) ?: return vide
            return cache.getOrPut(r) { bandeau(r.texte, largeur, sousTitre = true) }
        }
        override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings = reglages
    }

    // ------------------------------------------------------------------ rendu

    /** Bandeau de texte (blanc, contour noir, centré, sur plusieurs lignes) pour l'incrustation. */
    private fun bandeau(texte: String, largeur: Int, sousTitre: Boolean = false, taille: Float = 0f): Bitmap {
        val taille = largeur * (if (taille > 0f) taille else if (sousTitre) 0.075f else 0.07f)
        val fond = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = taille; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            style = Paint.Style.STROKE; strokeWidth = taille * 0.16f; color = Color.BLACK; strokeJoin = Paint.Join.ROUND
        }
        // Sous-titres en jaune (style TikTok) pour les distinguer du texte du plan.
        val plein = TextPaint(fond).apply { style = Paint.Style.FILL; color = if (sousTitre) Color.rgb(255, 221, 51) else Color.WHITE }
        val utile = (largeur * 0.88f).toInt()
        fun layout(p: TextPaint) = StaticLayout.Builder.obtain(texte, 0, texte.length, p, utile).setAlignment(Layout.Alignment.ALIGN_CENTER).setLineSpacing(0f, 1.05f).build()
        val lf = layout(fond); val lp = layout(plein)
        val marge = (taille * 0.4f).toInt()
        val bmp = Bitmap.createBitmap(largeur, lf.height + 2 * marge, Bitmap.Config.ARGB_8888)
        Canvas(bmp).apply {
            translate((largeur - utile) / 2f, marge.toFloat())
            lf.draw(this); lp.draw(this)
        }
        return bmp
    }

    /** Volume d'une piste audio (mono ou stéréo, sortie stéréo). */
    @OptIn(UnstableApi::class)
    private fun volume(v: Float): AudioProcessor = ChannelMixingAudioProcessor().apply {
        putChannelMixingMatrix(ChannelMixingMatrix.create(1, 2).scaleBy(v))
        putChannelMixingMatrix(ChannelMixingMatrix.create(2, 2).scaleBy(v))
    }

    @OptIn(UnstableApi::class)
    private suspend fun exporter(
        app: JarvisApp, segments: List<Segment>, voix: List<File>, musique: File?, avecTexte: Boolean, garderSon: Boolean,
        largeur: Int, hauteur: Int, chanson: Boolean, sortie: File, reperes: List<SousTitres.Repere> = emptyList(),
        tiktok: Boolean = false, bandeau: String = "", logiciel: Boolean = true, portrait: Boolean = true, texteDansImages: Boolean = false,
        hevc: Boolean = false, pro: Pro? = null,
        /** true : taille imposée à l'encodeur (pas de réduction silencieuse par Media3) ; s'il la refuse, l'export échoue. */
        forcer: Boolean = false
    ) {
        // Repli : texte et bandeau dessinés dans les images (sans incrustation Media3), les vidéos restent sans texte.
        val segments = if (!texteDansImages) segments else withContext(Dispatchers.IO) {
            segments.mapIndexed { k, s ->
                if (!s.image) s
                else imageAvecTexte(s.fichier, s.texte, bandeau, largeur, hauteur, tiktok, File(sortie.parentFile, ".texte_${k}_${sortie.nameWithoutExtension}.jpg"))
                    ?.let { s.copy(fichier = it) } ?: s
            }
        }
        val ipsSources = HashMap<File, Double?>()
        val presentation = Presentation.createForWidthAndHeight(largeur, hauteur, Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP)
        var debutMs = 0L
        val imageBandeau = if (bandeau.isNotBlank()) bandeau(bandeau.uppercase(), largeur, taille = 0.038f) else null
        // Montage pro : incrustations partagées par tous les plans.
        val vignette = if (pro != null) MontagePro.vignette(largeur, hauteur) else null
        val blanc = if (pro != null) Bitmap.createBitmap(largeur, hauteur, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) } else null
        val totalUs = segments.sumOf { it.dureeMs } * 1000
        val video = segments.mapIndexed { rang, s ->
            val debutUs = debutMs * 1000
            debutMs += s.dureeMs
            val effets = mutableListOf<Effect>()
            // Bouche de l'avatar : posée sur l'image d'origine, AVANT le cadrage et les mouvements (elle suit le zoom).
            if (pro?.niveauxBouche != null && s.image) pro.bouches[s.fichier.absolutePath]?.let { b ->
                effets += OverlayEffect(ImmutableList.of<androidx.media3.effect.TextureOverlay>(MontagePro.OverlayBouche(b, pro.niveauxBouche, debutUs)))
            }
            // Ailes, queue, bonnet… qui bougent (plus fort quand il parle) : APRÈS la bouche, pour que la tête et la bouche
            // bougent ensemble s'il respire.
            if (pro != null && s.image) pro.parties[s.fichier.absolutePath]?.takeIf { it.isNotEmpty() }?.let { effets += Parties.Effet(it, pro.enveloppe, debutUs) }
            effets += presentation
            // Étalonnage : un peu plus de contraste et de couleur (rendu « pro »).
            if (pro != null) { effets += androidx.media3.effect.Contrast(0.12f); effets += androidx.media3.effect.HslAdjustment.Builder().adjustSaturation(12f).build() }
            // Plans à 50 / 60 images/s ramenés à 30 : cadence régulière (TikTok mesure la cadence de la vidéo).
            if (!s.image && (ipsSources.getOrPut(s.fichier) { ipsVideo(s.fichier) } ?: 30.0) > 31.0)
                effets.add(0, androidx.media3.effect.FrameDropEffect.createDefaultFrameDropEffect(30f))
            if (pro != null) {
                // Mouvement de fond, transition d'entrée (punch, glissé), secousse de l'accroche, rebond sur la voix.
                val horloge = Horloge(debutUs)
                effets += MatrixTransformation { t ->
                    MontagePro.matrice(rang, horloge.local(t) / 1000, s.dureeMs, s.image, pro.avatar, if (pro.avatar) MontagePro.niveau(pro.enveloppe, horloge.global(t) / 1000) else 0f)
                }
            } else if (s.image) {
                // Image animée au montage, mouvement différent d'un plan à l'autre : zoom avant, zoom arrière,
                // travelling horizontal, travelling vertical (compté depuis le début de CE plan).
                val dureeUs = s.dureeMs * 1000f
                val horloge = Horloge(debutUs)
                val mouvement = rang % 4
                val ampleur = if (tiktok) 0.25f else 0.08f
                effets += MatrixTransformation { t ->
                    val p = (horloge.local(t) / dureeUs).coerceIn(0f, 1f)
                    Matrix().apply {
                        when (mouvement) {
                            0 -> { val z = 1f + ampleur * p; setScale(z, z) }
                            1 -> { val z = 1f + ampleur * (1f - p); setScale(z, z) }
                            2 -> { setScale(1f + ampleur * 0.8f, 1f + ampleur * 0.8f); postTranslate(ampleur * 0.5f * (2f * p - 1f), 0f) }
                            else -> { setScale(1f + ampleur * 0.8f, 1f + ampleur * 0.8f); postTranslate(0f, ampleur * 0.4f * (1f - 2f * p)) }
                        }
                    }
                }
            }
            val overlays = mutableListOf<androidx.media3.effect.TextureOverlay>()
            if (avecTexte && s.texte.isNotBlank()) {
                // TikTok : phrase-choc en MAJUSCULES au centre (sous-titres plus bas) ; ailleurs en bas, ou en haut s'il y a des sous-titres.
                val y = if (tiktok) -0.12f else if (reperes.isNotEmpty()) 0.62f else -0.58f
                val reglages = OverlaySettings.Builder().setBackgroundFrameAnchor(0f, y).build()
                overlays += BitmapOverlay.createStaticBitmapOverlay(if (tiktok) bandeau(s.texte.uppercase(), largeur, taille = 0.065f) else bandeau(s.texte, largeur), reglages)
            }
            if (imageBandeau != null) overlays += BitmapOverlay.createStaticBitmapOverlay(imageBandeau, OverlaySettings.Builder().setBackgroundFrameAnchor(0f, 0.9f).build())
            if (vignette != null) overlays.add(0, BitmapOverlay.createStaticBitmapOverlay(vignette))
            if (reperes.isNotEmpty()) overlays += if (pro != null) MontagePro.OverlayLegende(reperes, debutUs, largeur) else OverlaySousTitres(reperes, debutUs, largeur)
            if (pro != null) {
                overlays += MontagePro.OverlayProgression(debutUs, totalUs, largeur, max(4, hauteur / 220))
                if (blanc != null && rang > 0 && rang % 3 == 2) overlays += MontagePro.OverlayFlash(blanc, debutUs)
            }
            if (overlays.isNotEmpty()) effets += OverlayEffect(ImmutableList.copyOf(overlays))
            val item = if (s.image) MediaItem.Builder().setUri(Uri.fromFile(s.fichier)).setImageDurationMs(s.dureeMs).build()
            else MediaItem.Builder().setUri(Uri.fromFile(s.fichier))
                .setClippingConfiguration(MediaItem.ClippingConfiguration.Builder().setStartPositionMs(s.debutMs).setEndPositionMs(s.debutMs + s.dureeMs).build()).build()
            EditedMediaItem.Builder(item).apply {
                if (s.image) { setDurationUs(s.dureeMs * 1000); setFrameRate(30) }
                setRemoveAudio(s.image || !garderSon)
                setEffects(Effects(if (garderSon && !s.image) listOf(volume(if (musique != null || voix.isNotEmpty()) 0.5f else 1f)) else emptyList(), effets))
            }.build()
        }
        val totalMs = segments.sumOf { it.dureeMs }
        val sequences = mutableListOf(EditedMediaItemSequence(video))
        if (musique != null) {
            val niveau = if (voix.isNotEmpty()) 0.28f else if (chanson) 1f else 0.8f
            sequences += EditedMediaItemSequence(listOf(EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(musique)))
                .setRemoveVideo(true).setEffects(Effects(listOf(volume(niveau)), emptyList())).build()), true)
        }
        if (voix.isNotEmpty()) {
            // Phrases enchaînées ; celle qui dépasserait la fin de la vidéo est coupée.
            var cumul = 0L
            val pistes = voix.mapNotNull { f ->
                val reste = totalMs - cumul
                if (reste < 200) return@mapNotNull null
                val d = dureeMs(f) ?: reste
                cumul += min(d, reste)
                val item = MediaItem.Builder().setUri(Uri.fromFile(f))
                    .setClippingConfiguration(MediaItem.ClippingConfiguration.Builder().setEndPositionMs(min(d, reste)).build()).build()
                EditedMediaItem.Builder(item).setRemoveVideo(true).setEffects(Effects(listOf(volume(1f)), emptyList())).build()
            }
            if (pistes.isNotEmpty()) sequences += EditedMediaItemSequence(pistes)
        }
        // Sons du montage pro : impact de l'accroche et « whoosh » des coupes, sous la voix.
        pro?.effetsSonores?.let { f ->
            sequences += EditedMediaItemSequence(listOf(EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(f)))
                .setRemoveVideo(true).setEffects(Effects(listOf(volume(0.5f)), emptyList())).build()))
        }
        val composition = Composition.Builder(sequences).experimentalSetForceAudioTrack(true).build()
        if (sortie.exists()) sortie.delete()
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<Unit> { cont ->
                // Vrai portrait (pas une vidéo couchée + rotation, mal lue par TikTok), H.264, débit élevé (qualité TikTok).
                // Encodeur logiciel (Google) ou, en second essai, celui du téléphone.
                val selecteur = androidx.media3.transformer.EncoderSelector { mime ->
                    val tous = androidx.media3.transformer.EncoderUtil.getSupportedEncoders(mime)
                    if (!logiciel) tous
                    else com.google.common.collect.ImmutableList.copyOf(tous.filter { info ->
                        encodeurLogiciel(info.name) || (android.os.Build.VERSION.SDK_INT >= 29 && info.isSoftwareOnly)
                    })
                }
                val encodeur = androidx.media3.transformer.DefaultEncoderFactory.Builder(app)
                    .setVideoEncoderSelector(selecteur)
                    // Image clé chaque seconde : un éventuel défaut de l'encodeur ne se propage pas plus d'une seconde.
                    .setRequestedVideoEncoderSettings(androidx.media3.transformer.VideoEncoderSettings.Builder()
                        .setBitrate(if (largeur * hauteur >= 1080 * 1920) 12_000_000 else 8_000_000).setiFrameIntervalSeconds(1f).build())
                    .setEnableFallback(!forcer).build()
                val transformer = Transformer.Builder(app)
                    .setVideoMimeType(if (hevc) androidx.media3.common.MimeTypes.VIDEO_H265 else androidx.media3.common.MimeTypes.VIDEO_H264)
                    // Portrait direct, ou image couchée + rotation (comme les vidéos filmées) si l'encodeur n'accepte que le paysage.
                    .setPortraitEncodingEnabled(portrait)
                    .setEncoderFactory(encodeur)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(c: Composition, r: ExportResult) { if (cont.isActive) cont.resume(Unit) }
                        override fun onError(c: Composition, r: ExportResult, e: ExportException) { if (cont.isActive) cont.resumeWithException(e) }
                    }).build()
                cont.invokeOnCancellation { runCatching { transformer.cancel() } }
                transformer.start(composition, sortie.absolutePath)
            }
        }
    }
}
