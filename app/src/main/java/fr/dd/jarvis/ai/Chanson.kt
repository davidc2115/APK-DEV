package fr.dd.jarvis.ai

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import fr.dd.jarvis.JarvisApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.coroutines.resume

/**
 * Une chanson chantée avec TA voix, dans le style et sur le thème que tu demandes — gratuitement, avec ton jeton
 * Hugging Face (plusieurs comptes : chacun prend le relais quand le quota GPU du précédent est épuisé) :
 *  1. paroles originales écrites par l'agent IA (ou tes paroles, mot pour mot) ;
 *  2. musique complète, chant compris, composée par ACE-Step 1.5 dans un registre adapté à ta
 *     voix (masculin / féminin, d'après la hauteur de ton enregistrement) ;
 *  3. séparation voix / musique (UVR MDX, BS-RoFormer en secours) ;
 *  4. la voix chantée remplacée par TA voix (Seed-VC, conversion de voix chantée d'après ton enregistrement, mélodie et
 *     tonalité gardées : la voix reste juste sur la musique) ;
 *  5. mixage sur le téléphone (balance d'origine, sans saturation) → fichier m4a, aussi rangé dans Musique › JARVIS.
 * Ta voix vient d'un enregistrement fait dans JARVIS (écran « Ma voix ») ou d'un fichier audio / vidéo que tu donnes.
 */
object Chanson {
    /**
     * ACE-Step 1.5 : le Space officiel, puis des copies publiques identiques (même code, même interface) — l'officiel peut
     * tomber en panne (« Model not fully initialized » : son jeton Hugging Face a expiré, son modèle ne se charge plus).
     * Chacune est vérifiée avant usage (« Status » de sa page : ✅ modèle chargé / ❌ erreur). Ton quota GPU est le même
     * sur toutes.
     */
    internal val ACE15 = listOf(
        "https://ace-music-ace-step-v1-5.hf.space", "https://multimodalart-ace-step-v1-5.hf.space", "https://blursed-ace-step-v1-5.hf.space",
        "https://kansasfan-ace-step-v1-5.hf.space", "https://abelinoo-ace-step-v1-5.hf.space", "https://timmy2433-ace-step-v1-5.hf.space",
        "https://fiditenemini-ace-step-v1-5.hf.space", "https://agentllms-ace-step-v1-5.hf.space", "https://tech03-ace-step-v1-5.hf.space",
        "https://mblf-ace-step-1-5.hf.space", "https://akilleuz86-ace-step-v1-5.hf.space", "https://abramovichroman-ace-step-v1-5.hf.space")
    /** Copies d'ACE-Step trouvées en panne pendant cette session. */
    private val acePannes = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private const val SEPARATEUR = "https://hugging-apps-bs-roformer-leap-audio-separator.hf.space"
    private const val SEPARATEUR_2 = "https://mohamedrashad-audio-separator.hf.space"
    private const val SEED_VC = "https://plachta-seed-vc.hf.space"
    private const val NOTIF = 7320

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var job: Job? = null
    @Volatile private var etape = ""
    @Volatile private var debut = 0L
    @Volatile private var notif = NOTIF

    // ------------------------------------------------------------------ ta voix

    fun dossierVoix(ctx: Context) = File(ctx.filesDir, "ma_voix").apply { mkdirs() }
    fun voix(ctx: Context) = File(dossierVoix(ctx), "voix.wav")

    /** Durée de ta voix enregistrée (s) ; null s'il n'y en a pas. */
    fun dureeVoix(ctx: Context): Int? = voix(ctx).takeIf { it.length() > 1_000 }?.let { f ->
        runCatching { AudioOutils.decoder(f).dureeMs / 1000 }.getOrNull()?.toInt()?.takeIf { it >= 3 }
    }

    /** Garde la voix utile d'un enregistrement (30 s au plus, silences retirés) ; message pour toi. */
    fun garderVoix(ctx: Context, mono: ShortArray, frequence: Int): String {
        val utile = AudioOutils.voixUtile(mono, frequence, 30_000L)
        val s = utile.size / frequence.coerceAtLeast(1)
        if (s < 5) return "❌ Trop peu de voix entendue ($s s) : parle ou chante au moins 10 secondes, près du micro, dans un endroit calme."
        AudioOutils.ecrireWav(utile, frequence, 1, voix(ctx))
        val h = AudioOutils.hauteurMediane(utile, frequence)
        return "✅ Ta voix est enregistrée ($s s utiles" + (h?.let { ", voix ${if (it < 165) "grave / masculine" else "aiguë / féminine"} vers ${it.toInt()} Hz" } ?: "") + ")." +
            (if (s < 20) " Pour une meilleure ressemblance chantée, enregistre 20 à 30 s en chantant plusieurs notes, sans musique." else "") +
            "\nDemande-moi par exemple : « fais-moi une chanson pop sur l'été avec ma voix »."
    }

    /** Ta voix tirée d'un fichier audio ou vidéo (note vocale, vidéo où tu parles ou chantes…). Bloquant. */
    fun importerVoix(ctx: Context, f: File): String {
        val p = runCatching { AudioOutils.decoder(f, maxMs = 5 * 60_000L) }.getOrElse { return "❌ Je n'arrive pas à lire le son de ${f.name} : ${it.message}" }
        return garderVoix(ctx, AudioOutils.mono(p), p.frequence)
    }

    /** Enregistrement de ta voix au micro du téléphone (écran « Ma voix »). */
    object Micro {
        @Volatile var actif = false; private set
        @Volatile var niveau = 0f; private set
        @Volatile var secondes = 0; private set
        @Volatile private var arret = false

        /** Enregistre jusqu'à [maxS] s ou [arreter] ; [fini] reçoit le message (sur un fil d'arrière-plan). */
        @android.annotation.SuppressLint("MissingPermission")
        fun demarrer(ctx: Context, maxS: Int = 30, fini: (String) -> Unit) {
            if (actif) return
            actif = true; arret = false; secondes = 0; niveau = 0f
            Thread {
                val freq = 44_100
                var rec: android.media.AudioRecord? = null
                val tout = java.io.ByteArrayOutputStream()
                // Le détecteur « Jarvis » rend le micro le temps de l'enregistrement (sinon : silence enregistré).
                fr.dd.jarvis.service.JarvisService.suspendrePourAppli(true)
                runCatching { Thread.sleep(400) }
                val msg = try {
                    val min = android.media.AudioRecord.getMinBufferSize(freq, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT)
                    rec = android.media.AudioRecord(android.media.MediaRecorder.AudioSource.MIC, freq, android.media.AudioFormat.CHANNEL_IN_MONO,
                        android.media.AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 8192))
                    if (rec.state != android.media.AudioRecord.STATE_INITIALIZED) throw IllegalStateException("micro indisponible (autorise le micro pour JARVIS)")
                    rec.startRecording()
                    val buf = ShortArray(freq / 10)
                    var lus = 0L
                    while (!arret && lus < freq.toLong() * maxS) {
                        val n = rec.read(buf, 0, buf.size)
                        if (n <= 0) continue
                        var crete = 0
                        for (i in 0 until n) { val v = kotlin.math.abs(buf[i].toInt()); if (v > crete) crete = v; tout.write(buf[i].toInt() and 0xFF); tout.write((buf[i].toInt() shr 8) and 0xFF) }
                        niveau = crete / 32768f
                        lus += n
                        secondes = (lus / freq).toInt()
                    }
                    val b = tout.toByteArray()
                    val s = ShortArray(b.size / 2)
                    java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(s)
                    garderVoix(ctx, s, freq)
                } catch (e: Exception) { "❌ Enregistrement impossible : ${e.message}" }
                finally {
                    runCatching { rec?.stop() }; runCatching { rec?.release() }; actif = false; niveau = 0f
                    fr.dd.jarvis.service.JarvisService.suspendrePourAppli(false)
                }
                fini(msg)
            }.apply { name = "jarvis-ma-voix" }.start()
        }

        fun arreter() { arret = true }
    }

    // ------------------------------------------------------------------ demande et paroles

    data class Demande(val demande: String, val theme: String = "", val style: String = "", val paroles: String = "",
                       val dureeS: Int = 60, val voixChantee: String = "")

    data class Texte(val titre: String, val style: String, val paroles: String, val bpm: Int? = null, val tonalite: String = "") {
        fun json(): JSONObject = JSONObject().put("titre", titre).put("style", style).put("paroles", paroles).put("bpm", bpm ?: 0).put("tonalite", tonalite)
        companion object {
            fun de(j: JSONObject) = Texte(j.optString("titre"), j.optString("style"), j.optString("paroles"),
                j.optInt("bpm", 0).takeIf { it in 40..220 }, j.optString("tonalite"))
        }
    }

    /** Tonalités acceptées par ACE-Step (« A minor »…). */
    internal val TONALITES: List<String> = listOf("C", "C#", "Db", "D", "D#", "Eb", "E", "F", "F#", "Gb", "G", "G#", "Ab", "A", "A#", "Bb", "B")
        .flatMap { listOf("$it major", "$it minor") }

    internal fun consigne(dureeS: Int): String = """
Tu es parolier et compositeur. Tu écris une chanson ORIGINALE en français que l'utilisateur chantera avec sa propre voix.
Réponds UNIQUEMENT par ce JSON :
{"titre": "titre court", "style": "tags musicaux EN ANGLAIS séparés par des virgules : genre, sous-genre, ambiance, instruments, production (ex. « french pop, upbeat, acoustic guitar, piano, claps, bright mix »)", "bpm": tempo en battements par minute (entier, 60 à 180), "tonalite": "tonalité en anglais, ex. « A minor », « G major »", "paroles": "les paroles"}
RÈGLES
- Respecte le thème, le style, l'ambiance et le tempo demandés ; à défaut, choisis ce qui sert le mieux le thème.
- Durée visée : environ $dureeS s. ${structure(dureeS)}
- Balises de structure sur leur propre ligne : [Verse 1], [Chorus], [Verse 2], [Bridge], [Outro]. Lignes courtes (6 à 9 syllabes), rimes, refrain très accrocheur et facile à chanter.
- COHÉRENCE ET COMPRÉHENSION : une histoire claire du début à la fin, chaque ligne est une phrase simple et logique qui suit la précédente ; mots courants et concrets, faciles à prononcer en chantant ; pas d'images absurdes ni de mots rares, pas d'anglais, pas d'abréviations ni de chiffres (écris-les en lettres) ; le refrain résume l'idée en mots simples et revient à l'identique.
- Si l'utilisateur donne SES paroles, garde-les MOT POUR MOT (ajoute seulement les balises).
- Aucun artiste, groupe ni chanson existants : un artiste ou un titre cité devient un genre et une ambiance (jamais de nom propre dans « style »), et aucune parole existante n'est reprise.
""".trim()

    private fun structure(dureeS: Int) = when {
        dureeS <= 45 -> "Structure : [Verse 1] (4 lignes), [Chorus] (4 lignes)."
        dureeS <= 75 -> "Structure : [Verse 1], [Chorus], [Verse 2], [Chorus] (4 lignes chacun)."
        else -> "Structure : [Verse 1], [Chorus], [Verse 2], [Chorus], [Bridge], [Chorus], [Outro] (4 lignes chacun, 2 pour l'outro)."
    }

    /** Paroles et style rédigés par l'agent ; null s'ils sont inexploitables. */
    internal fun lire(reponse: String, d: Demande): Texte? = runCatching {
        val o = JSONObject(reponse.substring(reponse.indexOf('{'), reponse.lastIndexOf('}') + 1))
        val paroles = o.optString("paroles").trim().ifBlank { d.paroles.trim() }
        if (paroles.isBlank()) return null
        val tonalite = o.optString("tonalite").trim().let { k -> TONALITES.firstOrNull { it.equals(k, true) }.orEmpty() }
        Texte(o.optString("titre").trim().trim('"', '«', '»').trim().ifBlank { "Ma chanson" }.take(60),
            o.optString("style").trim().ifBlank { d.style.ifBlank { "french pop, catchy, warm, 110 bpm" } }.take(300),
            structurer(paroles), o.optInt("bpm", 0).takeIf { it in 40..220 }, tonalite)
    }.getOrNull()

    /** Paroles sans balises : couplet / refrain ajoutés d'après les strophes (séparées par une ligne vide). */
    internal fun structurer(paroles: String): String {
        val p = paroles.replace("\r", "").trim()
        if (Regex("(?m)^\\s*\\[[^\\]]+]\\s*$").containsMatchIn(p)) return p
        val strophes = p.split(Regex("\\n\\s*\\n")).map { it.trim() }.filter { it.isNotBlank() }
        if (strophes.size <= 1) return "[Verse 1]\n$p"
        var couplet = 0
        return strophes.mapIndexed { i, s -> (if (i % 2 == 1) "[Chorus]" else "[Verse ${++couplet}]") + "\n" + s }.joinToString("\n\n")
    }

    /** Registre de la voix chantée générée : celui demandé, sinon celui de ta voix (hauteur médiane). */
    internal fun registre(hauteur: Double?, demande: String): String {
        val n = demande.lowercase()
        return when {
            Regex("voix (f[ée]minine|de femme|aigu[eë])|chanteuse|\\bfemale\\b").containsMatchIn(n) -> "female"
            Regex("voix (masculine|d'homme|grave)|chanteur\\b|\\bmale\\b").containsMatchIn(n) -> "male"
            hauteur != null && hauteur >= 165 -> "female"
            else -> "male"
        }
    }

    /** Style musical avec la voix chantée du bon registre (une voix déjà décrite est remplacée). */
    internal fun avecVoix(style: String, registre: String, hauteur: Double? = null): String {
        val sans = style.split(',').map { it.trim() }.filter { it.isNotBlank() && !Regex("(?i)vocal|voice|singer|chant").containsMatchIn(it) }
        val rap = Regex("(?i)\\b(rap|hip ?hop|trap|drill|grime)\\b").containsMatchIn(style)
        // Le chanteur généré dans TA tessiture : sa voix se convertit mieux en la tienne (moins d'écart à combler).
        val voix = when {
            hauteur == null -> "$registre"
            registre == "male" && hauteur < 120 -> "deep baritone male"
            registre == "male" && hauteur < 150 -> "baritone male"
            registre == "female" && hauteur < 200 -> "female alto"
            else -> registre
        }
        return (sans + "$voix ${if (rap) "rap vocals" else "vocals"}" + if (rap) "clear confident rap flow" else "clear expressive lead vocal").joinToString(", ")
    }

    /** Durée demandée dans ta phrase (« 1 min 30 », « 45 secondes ») ; null sinon. */
    internal fun dureeDans(phrase: String): Int? {
        val n = phrase.lowercase()
        Regex("(\\d+)\\s*min(?:utes?)?\\s*(\\d+)?").find(n)?.let { m -> return m.groupValues[1].toInt() * 60 + (m.groupValues[2].toIntOrNull() ?: 0) }
        Regex("(\\d+)\\s*(s|sec|secondes?)\\b").find(n)?.let { return it.groupValues[1].toInt() }
        return null
    }

    /**
     * Ce que ta phrase demande à propos des chansons avec ta voix : creer, etat, annuler, reprendre, importer (« c'est
     * ma voix » avec une note vocale jointe), enregistrer ; null si elle ne parle pas de ça (une vidéo avec musique, une
     * chanson à écouter…).
     */
    internal fun intention(phrase: String): String? {
        val n = fr.dd.jarvis.societe.core.normaliser(phrase)
        val chanson = Regex("\\b(chansons?|chante[rsz]?|chantee?s?|chantant|morceaux?|musiques?|rap|slam|tubes?|single|refrain)\\b").containsMatchIn(n)
        val maVoix = Regex("\\b(ma (propre |vraie )?voix|mon timbre|moi qui chante|je chante|avec ma voix)\\b").containsMatchIn(n)
        return when {
            chanson && Regex("\\b(ou en est|ou en sont|avance|avancement|etat|toujours en cours|c est lance)\\b").containsMatchIn(n) &&
                !Regex("\\b(cree|creer|fais|genere|compose)\\b").containsMatchIn(n) -> "etat"
            chanson && Regex("\\b(annule[rsz]?|arrete[rsz]?|stoppe[rsz]?)\\b").containsMatchIn(n) -> "annuler"
            maVoix && Regex("\\b(remets?|reprends?|repose[rsz]?|refais|recommence)\\b").containsMatchIn(n) && chanson -> "reprendre"
            Regex("\\b(c est|voici|voila|prends|utilise|garde)\\b.{0,40}\\bma voix\\b|\\bma voix\\b.{0,25}\\b(dans|sur) (cette|ce|la|le) (note|vocal|audio|video|fichier|enregistrement)").containsMatchIn(n) &&
                !Regex("\\b(cree|creer|fais|genere|compose|ecris)\\b").containsMatchIn(n) -> "importer"
            Regex("\\b(enregistre[rsz]?|capte[rsz]?)\\b.{0,15}\\bma voix\\b").containsMatchIn(n) && !chanson -> "enregistrer"
            chanson && maVoix && Regex("\\b(cree[rsz]?|creation|fais|faire|genere[rsz]?|compose[rsz]?|ecris|ecrire|chante[rsz]?|produi[st]|produire|invente[rsz]?|veux|voudrais|aimerais|peux)\\b").containsMatchIn(n) -> "creer"
            else -> null
        }
    }

    // ------------------------------------------------------------------ lancement et suivi

    fun enCours() = job?.isActive == true

    fun etat(): String = if (!enCours()) "Aucune chanson en préparation."
        else "🎵 Chanson en préparation depuis ${((System.currentTimeMillis() - debut) / 60_000).let { if (it < 1) "moins d'une minute" else "$it min" }} : ${etape.ifBlank { "…" }}"

    fun annuler(): String {
        val j = job ?: return "Aucune chanson en préparation."
        if (!j.isActive) return "Aucune chanson en préparation."
        j.cancel()
        return "⏹️ Chanson annulée."
    }

    private fun progres(app: JarvisApp, texte: String) {
        etape = texte
        if (notif == fr.dd.jarvis.work.MontageService.NOTIF) fr.dd.jarvis.work.MontageService.texte = texte
        fr.dd.jarvis.work.SuiviTaches.enCours(app, notif, "🎵 Chanson avec ta voix", texte, Montage.avancement(texte), debut)
    }

    /** Lance la chanson en arrière-plan (résultat dans la conversation) ; [reprendre] : refait seulement ta voix + le mixage de la dernière. */
    fun lancer(app: JarvisApp, d: Demande, reprendre: Boolean = false): String {
        if (enCours()) return etat() + "\nAttends qu'elle soit finie (ou dis « annule la chanson »)."
        if (dureeVoix(app) == null) return "🎤 J'ai d'abord besoin de ta voix : [enregistre-la ici](jarvis://ecran/ma_voix) (15 à 25 s où tu parles ou chantes), " +
            "ou envoie-moi une note vocale / une vidéo où tu chantes et dis « c'est ma voix »."
        if (!HfJetons.configure(app)) return "❌ La chanson utilise des services gratuits de Hugging Face : ajoute ton jeton gratuit dans Réglages › IA › Images & vidéo (huggingface.co/settings/tokens)."
        if (reprendre && !File(dossierDerniere(app), "texte.json").isFile) return "Aucune chanson précédente à reprendre : demande-m'en une nouvelle."
        debut = System.currentTimeMillis()
        etape = if (reprendre) "🎤 Ta voix sur la dernière chanson…" else "✍️ Écriture des paroles…"
        // Service au premier plan (comme pour les montages) : le téléphone ne met pas JARVIS en pause pendant la chanson.
        val service = !fr.dd.jarvis.work.MontageService.actif
        if (service) {
            fr.dd.jarvis.work.MontageService.titre = "🎵 Chanson avec ta voix"
            fr.dd.jarvis.work.MontageService.texte = etape
            fr.dd.jarvis.work.MontageService.debut = debut
        }
        notif = if (service && fr.dd.jarvis.work.MontageService.demarrer(app)) fr.dd.jarvis.work.MontageService.NOTIF else NOTIF
        progres(app, etape)
        job = scope.launch {
            val msg = try {
                creer(app, d, reprendre) { progres(app, it) }
            } catch (e: kotlinx.coroutines.CancellationException) { "⏹️ Chanson annulée." }
            catch (e: Throwable) { "❌ Chanson impossible : ${e.message ?: e.javaClass.simpleName}" }
            withContext(Dispatchers.Main) { app.chatAjouter(ChatMsg(false, msg)) }
            val n = notif
            etape = ""
            if (n == fr.dd.jarvis.work.MontageService.NOTIF) {
                fr.dd.jarvis.work.MontageService.titre = "🎬 Montage vidéo en cours"
                if (!Montage.occupe() && !Retouche.enCours() && !Serie.enCours()) fr.dd.jarvis.work.MontageService.arreter(app)
            }
            fr.dd.jarvis.work.SuiviTaches.termine(app, NOTIF, "🎵 Chanson avec ta voix", msg.lineSequence().first().take(120))
        }
        return if (reprendre) "🎤 Je repose ta voix sur la dernière chanson (quelques minutes) : résultat ici, suivi dans la notification."
        else "🎵 C'est parti ! J'écris les paroles, je compose la musique dans le style demandé, puis je remplace la voix du chanteur par TA voix " +
            "(mélodie et tonalité gardées). Compte 3 à 10 minutes selon l'affluence des services gratuits : résultat ici, suivi dans la notification."
    }

    /** En dessous, la composition est refaite une fois (paroles chantées trop peu compréhensibles). */
    private const val SEUIL_COMPREHENSION = 0.5

    /** Part des mots des paroles retrouvés, dans l'ordre d'importance, dans ce qui est entendu (0 à 1) ; mots de 3 lettres et plus. */
    internal fun ressemblance(entendu: String, paroles: String): Double {
        fun mots(t: String) = fr.dd.jarvis.societe.core.normaliser(t.replace(Regex("\\[[^\\]]*]"), " ")).split(' ').filter { it.length >= 3 }
        val attendus = mots(paroles)
        if (attendus.isEmpty()) return 1.0
        val reste = HashMap<String, Int>()
        mots(entendu).forEach { reste[it] = (reste[it] ?: 0) + 1 }
        var trouves = 0
        for (m in attendus) { val n = reste[m] ?: 0; if (n > 0) { trouves++; reste[m] = n - 1 } }
        return trouves.toDouble() / attendus.size
    }

    /** Ce que Gemini comprend des paroles chantées (voix seule, 3 min au plus), comparé aux paroles ; null sans Gemini. */
    private suspend fun comprehension(app: JarvisApp, voix: File, paroles: String, dossier: File): Double? {
        if (app.store.geminiKeys.none { it.isNotBlank() && !KeyRing.estCleOpenAi(it) }) return null
        return runCatching {
            val wav = withContext(Dispatchers.Default) {
                val p = AudioOutils.decoder(voix)
                val m = MontagePro.reechantillonner(AudioOutils.mono(p), p.frequence, 16_000)
                AudioOutils.ecrireWav(m.copyOf(minOf(m.size, 16_000 * 180)), 16_000, 1, File(dossier, "controle.wav"))
            }
            val entendu = app.llm.gemini.analyserImage(wav.readBytes(), "audio/wav",
                "Écoute ce chant (voix seule, sans musique). Écris EXACTEMENT les paroles que tu entends, dans l'ordre, sans les corriger " +
                    "ni deviner ce qu'elles devraient dire : un passage incompréhensible s'écrit « … », un passage dans une autre langue est écrit " +
                    "tel quel. Réponds uniquement par les paroles entendues.")
            wav.delete()
            ressemblance(entendu, paroles)
        }.getOrNull()
    }

    private fun dossierDerniere(ctx: Context) = File(ctx.filesDir, "chansons/derniere").apply { mkdirs() }

    // ------------------------------------------------------------------ fabrication

    private suspend fun creer(app: JarvisApp, d: Demande, reprendre: Boolean, progres: (String) -> Unit): String {
        val dossier = dossierDerniere(app)
        val maVoix = withContext(Dispatchers.IO) { AudioOutils.decoder(voix(app)) }
        val monoVoix = AudioOutils.mono(maVoix)
        val hauteur = withContext(Dispatchers.Default) { AudioOutils.hauteurMediane(monoVoix, maVoix.frequence) }
        val texte: Texte
        var iaFichier: File
        if (reprendre) {
            val j = JSONObject(File(dossier, "texte.json").readText())
            texte = Texte.de(j)
            iaFichier = dossier.listFiles()?.firstOrNull { it.name.startsWith("ia.") } ?: throw IllegalStateException("la dernière chanson n'est plus disponible")
        } else {
            dossier.listFiles()?.forEach { it.delete() }
            // 1. Paroles et style.
            progres("✍️ Écriture des paroles (1/5)…")
            val brief = buildString {
                append("DEMANDE DE L'UTILISATEUR : ${d.demande.take(1500)}\n")
                if (d.theme.isNotBlank()) append("Thème : ${d.theme}\n")
                if (d.style.isNotBlank()) append("Style musical : ${d.style}\n")
                if (d.paroles.isNotBlank()) append("SES PAROLES (à garder mot pour mot) :\n${d.paroles.take(3000)}\n")
            }
            var t: Texte? = null
            repeat(2) { if (t == null) t = runCatching { app.llm.agent(consigne(d.dureeS), brief, temperature = 0.7, maxTokens = 2048) }.getOrNull()?.let { lire(it, d) } }
            if (t == null && d.paroles.isNotBlank()) t = Texte("Ma chanson", d.style.ifBlank { "french pop, catchy, 110 bpm" }, structurer(d.paroles))
            val ecrit = t ?: throw IllegalStateException("l'agent IA n'a pas pu écrire les paroles (réessaie dans un instant)")
            texte = ecrit.copy(style = avecVoix(ecrit.style, registre(hauteur, d.demande + " " + d.voixChantee), hauteur))
            File(dossier, "texte.json").writeText(texte.json().toString())
            // 2. Musique complète (chant compris).
            progres("🎼 Composition de la musique — ACE-Step (2/5)…")
            iaFichier = withContext(Dispatchers.IO) { composer(app, texte, d.dureeS.coerceIn(30, 180), dossier) }
        }
        // 3. Voix et musique séparées.
        progres("🎚️ Séparation de la voix et de la musique (3/5)…")
        var (voixIa, instru) = withContext(Dispatchers.IO) { HfJetons.avec(app) { tok -> separer(tok, iaFichier, dossier) } }
        // Contrôle de compréhension : Gemini écoute la voix chantée seule et écrit ce qu'il entend. Paroles mal prononcées
        // (mots avalés, passage en anglais…) : une seconde composition, gardée si elle se comprend mieux.
        var comprisIa = comprehension(app, voixIa, texte.paroles, dossier)
        if (!reprendre && comprisIa != null && comprisIa < SEUIL_COMPREHENSION) {
            progres("🔁 Paroles peu compréhensibles (${(comprisIa * 100).toInt()} %) : nouvelle composition…")
            runCatching {
                val essai = File(dossier, "essai2").apply { deleteRecursively(); mkdirs() }
                val autre = withContext(Dispatchers.IO) { composer(app, texte, d.dureeS.coerceIn(30, 180), essai) }
                val (v2, i2) = withContext(Dispatchers.IO) { HfJetons.avec(app) { tok -> separer(tok, autre, essai) } }
                val c2 = comprehension(app, v2, texte.paroles, dossier)
                if (c2 != null && c2 > (comprisIa ?: 0.0)) {
                    dossier.listFiles()?.filter { it.isFile && it.name.startsWith("ia.") }?.forEach { it.delete() }
                    iaFichier = File(dossier, autre.name).also { autre.copyTo(it, overwrite = true) }
                    voixIa = v2; instru = i2; comprisIa = c2
                }
            }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }   // quota… : la première version reste
        }
        // 4. La voix chantée devient la tienne.
        progres("🎤 Ta voix sur la mélodie — Seed-VC (4/5)…")
        val reference = withContext(Dispatchers.Default) {
            AudioOutils.ecrireWav(AudioOutils.preparerReference(AudioOutils.voixUtile(monoVoix, maVoix.frequence, 16_000L), maVoix.frequence),
                maVoix.frequence, 1, File(dossier, "reference.wav"))
        }
        // Le chanteur généré chante-t-il bien plus haut (ou bas) que toi ? Alors une octave de décalage (toujours juste).
        val octave = withContext(Dispatchers.Default) {
            runCatching {
                val ia = AudioOutils.decoder(voixIa).let { p -> AudioOutils.mono(p).let { m -> m.copyOfRange(m.size / 4, minOf(m.size, m.size / 4 + p.frequence * 30)) } to p.frequence }
                AudioOutils.decalageOctave(AudioOutils.hauteurMediane(ia.first, ia.second, fMax = 900), hauteur)
            }.getOrDefault(0)
        }
        var raison = ""
        val convertie = withContext(Dispatchers.IO) {
            runCatching { HfJetons.avec(app) { tok -> convertir(tok, voixIa, reference, File(dossier, "ta_voix.wav"), octave) } }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; raison = it.message?.take(200).orEmpty() }.getOrNull()
        }
        // 5. Mixage et fichier final.
        progres("🎛️ Mixage (5/5)…")
        val nom = "chanson_" + Personnages.slug(texte.titre).replace(Regex("[^a-z0-9]+"), "_").trim('_').take(40).ifBlank { "jarvis" } +
            "_" + System.currentTimeMillis() / 1000
        val exports = File(app.filesDir, "exports").apply { mkdirs() }
        val paroles = texte.paroles.lines().joinToString("\n") { l -> if (Regex("^\\s*\\[.+]\\s*$").matches(l)) "**${l.trim().trim('[', ']')}**" else l }
        if (convertie == null) {
            val secours = File(exports, "${nom}_voix_ia.${iaFichier.extension}").also { iaFichier.copyTo(it, overwrite = true) }
            ranger(app, secours, texte.titre + " (voix IA)")
            return "🎵 **${texte.titre}** — la musique est prête, mais ta voix n'a pas pu être posée dessus : $raison\n" +
                "[▶ Écouter la version chantée par l'IA](jarvis-file:${secours.name})\n" +
                "Dis « remets ma voix sur la chanson » plus tard (le quota gratuit se recharge) : je reprendrai seulement cette étape.\n\n$paroles"
        }
        val fichier = withContext(Dispatchers.Default) { mixer(app, instru, voixIa, convertie, File(exports, nom)) }
        ranger(app, fichier, texte.titre)
        val comprisMoi = comprehension(app, convertie, texte.paroles, dossier)
        val controle = comprisMoi?.let { c ->
            "📝 Paroles comprises à l'écoute : ${(c * 100).toInt()} %" + (comprisIa?.let { " (voix de l'IA : ${(it * 100).toInt()} %)" } ?: "") +
                (if (comprisIa != null && comprisIa - c > 0.2) " — ta voix perd en diction : refais-la en CHANTANT 20 s, bien articulé, au calme." else "") + "\n"
        }.orEmpty()
        return "🎵 **${texte.titre}** — ta chanson avec TA voix est prête !\n[▶ Écouter « ${texte.titre} »](jarvis-file:${fichier.name})\n\n" +
            "🎼 ${texte.style.replace(Regex(",[^,]*\\bvocals\\b.*$"), "").take(140)}\n" + controle +
            "📂 Aussi dans Musique › JARVIS sur ton téléphone. Une partie sonne faux ou ne te ressemble pas assez ? Refais ta voix avec 20 s de chant " +
            "([écran Ma voix](jarvis://ecran/ma_voix)) puis dis « remets ma voix sur la chanson ».\n\n$paroles"
    }

    /**
     * Musique complète via ACE-Step 1.5 : d'abord le modèle COMPLET (copies d'ACE-Step 1.5 XL, avec plan de la chanson :
     * paroles mieux prononcées et mieux suivies, mais 120 s de GPU demandées), puis « Song Maker » (même modèle en version
     * turbo allégée, ~27 s de GPU par minute) quand le compte n'a plus 2 min de quota ou que les copies sont en panne.
     * Le quota épuisé (même pour Song Maker) passe au compte suivant.
     */
    private suspend fun composer(app: JarvisApp, t: Texte, dureeS: Int, dossier: File): File =
        HfJetons.avec(app) { tok ->
            runCatching { composerAce15(tok, t, dureeS, dossier) }.getOrElse { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (e is ApiException && (e.code == 401 || e.code == 403)) throw e
                runCatching { composerSongMaker(tok, t, dureeS, dossier) }.getOrElse { e2 ->
                    if (e2 is ApiException && (e2.code == 429 || e2.code == 401 || e2.code == 403)) throw e2
                    throw ApiException(500, "${e2.message?.take(200)} (ACE-Step XL : ${e.message?.take(140)})")
                }
            }
        }

    /** Style donné au compositeur : chanté en français, diction claire (sinon il dérive parfois vers l'anglais). */
    internal fun styleFrancais(style: String) = "$style, French lyrics sung in French, clear French diction, every word intelligible"

    private const val SONG_MAKER = "https://yuknassty-ace-step-1-5-song-maker.hf.space"

    /**
     * Musique de fond INSTRUMENTALE (sans voix) dans le style donné, pour un film sans dialogue : Song Maker, ~15 s + 0,2 s
     * par seconde de musique de GPU. null si impossible (pas de jeton, quota épuisé…).
     */
    suspend fun instrumental(app: JarvisApp, style: String, dureeS: Int, dossier: File): File? {
        if (!HfJetons.configure(app)) return null
        return runCatching {
            withContext(Dispatchers.IO) {
                HfJetons.avec(app) { tok -> composerSongMaker(tok, Texte("Musique", "$style, instrumental, no vocals", "[Instrumental]"), dureeS.coerceIn(10, 180), dossier, chante = false) }
            }
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()
    }

    /** ACE-Step 1.5 turbo par « Song Maker » (style, paroles, durée, tempo, tonalité, langue, plan de la chanson). */
    private fun composerSongMaker(token: String, t: Texte, dureeS: Int, dossier: File, chante: Boolean = true): File {
        val info = Gradio.info(SONG_MAKER, token)
        val ps = Gradio.parametres(info, "generate") ?: throw ApiException(0, "Song Maker a changé d'interface")
        val valeurs = linkedMapOf<String, Any?>("tags" to if (chante) styleFrancais(t.style) else t.style, "lyrics" to t.paroles, "duration" to dureeS, "randomize_seed" to true,
            "language" to "fr", "plan_song" to true)
        t.bpm?.let { valeurs["bpm"] = it }
        if (t.tonalite in TONALITES) valeurs["keyscale"] = t.tonalite
        val data = Gradio.donnees(ps, valeurs, obligatoires = setOf("tags", "lyrics"))
        return telechargerAudio(SONG_MAKER, token, Gradio.appeler(SONG_MAKER, "generate", data, token), 0..0, vusPermis = true) { File(dossier, "ia.$it") }
    }

    private fun telechargerAudio(base: String, token: String, sortie: Gradio.Sortie, indices: IntRange, vusPermis: Boolean = false, dest: (String) -> File): File {
        val url = sortie.son(base, indices, vusPermis) ?: throw ApiException(0, "${Gradio.nom(base)} n'a rendu aucun fichier son")
        val ext = url.substringBefore('?').substringAfterLast('.', "mp3").lowercase().takeIf { it in setOf("mp3", "wav", "flac", "m4a", "ogg", "opus", "aac") } ?: "mp3"
        return dest(ext).apply { writeBytes(Gradio.telecharger(url, token)) }
    }

    /** Le mode « réflexion » d'ACE-Step (plan de la chanson par son modèle de langage) a dépassé le temps GPU : on s'en passe ensuite. */
    @Volatile private var sansReflexion = false

    /** Panne du service lui-même (modèle non chargé, dépôt introuvable…) : une autre copie fera l'affaire. */
    internal fun panneDuService(message: String) =
        Regex("(?i)not (fully )?initiali|missing components|repository ?not ?found|error initializing|introuvable|a changé d'interface").containsMatchIn(message)

    /** Musique via la première copie d'ACE-Step 1.5 en état de marche ; le quota épuisé passe au compte suivant. */
    private fun composerAce15(token: String, t: Texte, dureeS: Int, dossier: File): File {
        val erreurs = mutableListOf<String>()
        var essais = 0
        for (base in ACE15) {
            if (base in acePannes) continue
            // Page du Space : son « Status » dit si le modèle est chargé (✅) ou en erreur (❌).
            val cfg = runCatching { Gradio.config(base, token) }.getOrElse { e ->
                if (e is ApiException && (e.code == 401 || e.code == 403)) throw e
                null
            } ?: continue
            if (Gradio.valeurInitiale(cfg, "Status").trimStart().startsWith("❌")) { acePannes += base; continue }
            try { return composerSur(base, token, t, dureeS, dossier) }
            catch (e: ApiException) {
                if (e.code == 429 || e.code == 401 || e.code == 403) throw e
                if (panneDuService(e.message.orEmpty())) acePannes += base
                erreurs += "${base.removePrefix("https://").substringBefore(".hf.space")} : ${e.message?.take(120)}"
                // Au plus 3 essais qui ont tourné (chacun consomme du quota GPU).
                if (++essais >= 3) break
            }
        }
        throw ApiException(500, "aucune copie d'ACE-Step n'a pu composer la musique" + if (erreurs.isEmpty()) " (toutes en panne ou endormies, réessaie dans quelques minutes)" else " : " + erreurs.joinToString(" ; "))
    }

    private fun composerSur(base: String, token: String, t: Texte, dureeS: Int, dossier: File): File {
        val info = Gradio.info(base, token)
        val ps = Gradio.parametres(info, "generation_wrapper") ?: throw ApiException(0, "ACE-Step 1.5 a changé d'interface")
        fun essai(reflexion: Boolean): File {
            val data = Gradio.donnees(ps, linkedMapOf("generation_mode" to "custom", "simple_query_input" to "", "Prompt" to styleFrancais(t.style), "Lyrics" to t.paroles,
                "Vocal Language" to "fr", "Audio Duration (seconds)" to dureeS, "batch size" to 1, "Audio Format" to "mp3", "Thinking" to reflexion),
                obligatoires = setOf("Prompt", "Lyrics"))
            val sortie = Gradio.appeler(base, "generation_wrapper", data, token)
            // Les 8 lecteurs (souvent une simple mise à jour à la fin), puis la liste « tous les fichiers » (n° 8), puis le flux.
            if (sortie.son(base, 0..8, vusPermis = true) != null) return telechargerAudio(base, token, sortie, 0..8, vusPermis = true) { File(dossier, "ia.$it") }
            // Pas de musique : le service dit pourquoi dans « Generation Status » (n° 10).
            val statut = listOf(10, 9).map { Gradio.texte(sortie.data.opt(it)) }.firstOrNull { it.isNotBlank() && !it.startsWith("Clearing") }
            throw ApiException(500, "ACE-Step n'a pas produit de musique" + (statut?.let { " : ${it.replace(Regex("\\s+"), " ").take(220)}" } ?: " (aucune explication du service)"))
        }
        if (sansReflexion) return essai(false)
        return runCatching { essai(true) }.getOrElse { e ->
            if (e is kotlinx.coroutines.CancellationException || e !is ApiException || e.code !in setOf(500, 503) || panneDuService(e.message.orEmpty())) throw e
            // Le plan par le modèle de langage est l'étape la plus longue sur un GPU gratuit (temps dépassé) : sans elle.
            sansReflexion = true
            runCatching { essai(false) }.getOrElse { e2 -> if (e2 is ApiException && e2.code == 500) throw ApiException(500, "${e2.message} — 1er essai : ${e.message?.take(160)}") else throw e2 }
        }
    }

    private fun mime(f: File) = when (f.extension.lowercase()) { "wav" -> "audio/wav"; "flac" -> "audio/flac"; "m4a" -> "audio/mp4"; "ogg" -> "audio/ogg"; else -> "audio/mpeg" }

    /**
     * Voix seule et musique seule : UVR MDX (60 s de GPU demandées), puis BS-RoFormer (120 s) en secours — le quota GPU
     * gratuit d'un compte va plus loin. Le quota épuisé, lui, passe au compte suivant.
     */
    private fun separer(token: String, chanson: File, dossier: File): Pair<File, File> {
        val premier = runCatching {
            val info = Gradio.info(SEPARATEUR_2, token)
            val ps = Gradio.parametres(info, "audio_sep") ?: throw ApiException(0, "séparateur UVR changé")
            val data = Gradio.donnees(ps, mapOf("youtube_url" to "", "audio_path" to Gradio.envoyer(SEPARATEUR_2, token, chanson, mime(chanson)),
                "separation_model" to "UVR-MDX-NET-Voc_FT", "separation_mode" to JSONArray().put("Instrument").put("Vocal")), obligatoires = setOf("audio_path"))
            val s = Gradio.appeler(SEPARATEUR_2, "audio_sep", data, token)
            telechargerAudio(SEPARATEUR_2, token, s, 1..1) { File(dossier, "voix_ia.$it") } to telechargerAudio(SEPARATEUR_2, token, s, 0..0) { File(dossier, "instru.$it") }
        }
        premier.getOrNull()?.let { return it }
        val e = premier.exceptionOrNull()
        if (e is ApiException && (e.code == 429 || e.code == 401 || e.code == 403)) throw e
        val info = Gradio.info(SEPARATEUR, token)
        val point = Gradio.parametres(info, "separate")?.let { "separate" } ?: Gradio.pointAvec(info, "input audio")
            ?: throw ApiException(0, "séparation impossible : ${e?.message?.take(160)}")
        val data = Gradio.donnees(Gradio.parametres(info, point)!!, mapOf("#0" to Gradio.envoyer(SEPARATEUR, token, chanson, mime(chanson))))
        val s = Gradio.appeler(SEPARATEUR, point, data, token)
        return telechargerAudio(SEPARATEUR, token, s, 0..0) { File(dossier, "voix_ia.$it") } to telechargerAudio(SEPARATEUR, token, s, 1..1) { File(dossier, "instru.$it") }
    }

    /**
     * Voix chantée [source] convertie vers ta voix ([reference]) : modèle chanté (F0), mélodie gardée ([octave] : 0 ou ±12,
     * reste juste), 40 étapes de diffusion (plus fidèle à ton timbre que 30).
     */
    private fun convertir(token: String, source: File, reference: File, dest: File, octave: Int = 0): File {
        val info = Gradio.info(SEED_VC, token)
        val point = Gradio.pointAvec(info, "f0 conditioned") ?: throw ApiException(0, "Seed-VC a changé d'interface")
        val ps = Gradio.parametres(info, point)!!
        fun essai(pas: Int): File {
            val data = Gradio.donnees(ps, mapOf("source_audio_path" to Gradio.envoyer(SEED_VC, token, source, mime(source)),
                "target_audio_path" to Gradio.envoyer(SEED_VC, token, reference, "audio/wav"), "diffusion_steps" to pas, "length_adjust" to 1.0,
                "inference_cfg_rate" to 0.7, "f0_condition" to true, "auto_f0_adjust" to true, "pitch_shift" to octave))
            val s = Gradio.appeler(SEED_VC, point, data, token)
            // La version complète (n° 1) : le flux (n° 0) et les morceaux vus pendant le calcul sont partiels.
            val url = s.son(SEED_VC, 1..1) ?: s.son(SEED_VC, 0..0) ?: throw ApiException(0, "Seed-VC n'a rendu aucune voix")
            return dest.apply { writeBytes(Gradio.telecharger(url, token)) }
        }
        // Temps GPU dépassé sur une longue chanson : un second essai plus rapide (moins d'étapes).
        return runCatching { essai(40) }.getOrElse { e ->
            if (e is ApiException && e.code != 429 && Regex("(?i)abort|timeout|time limit|duration").containsMatchIn(e.message.orEmpty())) essai(20) else throw e
        }
    }

    /** Musique + ta voix (au niveau de la voix d'origine), en m4a (WAV si l'encodage échoue). */
    private suspend fun mixer(app: JarvisApp, instruF: File, voixIaF: File, convertieF: File, base: File): File {
        val instru = AudioOutils.decoder(instruF)
        val f = instru.frequence
        val st = AudioOutils.stereo(instru)
        fun monoA(src: File): ShortArray = AudioOutils.decoder(src).let { MontagePro.reechantillonner(AudioOutils.mono(it), it.frequence, f) }
        // Ta voix traitée comme en studio (passe-haut, compression, présence, petite réverbération) avant le mixage.
        val mix = AudioOutils.mixer(st, AudioOutils.traiterVoix(monoA(convertieF), f), runCatching { monoA(voixIaF) }.getOrNull())
        val wav = AudioOutils.ecrireWav(mix, f, 2, File(base.parentFile, base.name + ".wav"))
        val m4a = File(base.parentFile, base.name + ".m4a")
        return if (enM4a(app, wav, m4a)) { wav.delete(); m4a } else wav
    }

    @OptIn(UnstableApi::class)
    private suspend fun enM4a(app: JarvisApp, wav: File, sortie: File): Boolean = runCatching {
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<Boolean> { cont ->
                val t = Transformer.Builder(app).setAudioMimeType(MimeTypes.AUDIO_AAC).addListener(object : Transformer.Listener {
                    override fun onCompleted(c: Composition, r: ExportResult) { if (cont.isActive) cont.resume(true) }
                    override fun onError(c: Composition, r: ExportResult, e: ExportException) { if (cont.isActive) cont.resume(false) }
                }).build()
                t.start(EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(wav))).setRemoveVideo(true).build(), sortie.absolutePath)
                cont.invokeOnCancellation { runCatching { t.cancel() } }
            }
        } && sortie.length() > 10_000
    }.getOrDefault(false)

    /** Copie dans Musique › JARVIS (visible par tes lecteurs de musique). */
    private fun ranger(ctx: Context, f: File, titre: String) {
        if (android.os.Build.VERSION.SDK_INT < 29) return
        runCatching {
            val valeurs = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Audio.Media.DISPLAY_NAME, titre.replace(Regex("[\\\\/:*?\"<>|]"), " ").trim() + "." + f.extension)
                put(android.provider.MediaStore.Audio.Media.MIME_TYPE, mime(f))
                put(android.provider.MediaStore.Audio.Media.TITLE, titre)
                put(android.provider.MediaStore.Audio.Media.ARTIST, "Moi (JARVIS)")
                put(android.provider.MediaStore.Audio.Media.RELATIVE_PATH, "Music/JARVIS")
                put(android.provider.MediaStore.Audio.Media.IS_MUSIC, 1)
            }
            val uri = ctx.contentResolver.insert(android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, valeurs) ?: return
            ctx.contentResolver.openOutputStream(uri)?.use { out -> f.inputStream().use { it.copyTo(out) } }
        }
    }
}
