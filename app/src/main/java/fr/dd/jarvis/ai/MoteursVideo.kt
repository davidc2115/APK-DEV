package fr.dd.jarvis.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import fr.dd.jarvis.JarvisApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * MOTEURS VIDÉO GRATUITS : une image animée en clip de film, par le premier moteur gratuit disponible.
 *
 * Plusieurs réserves de quota indépendantes, chacune gratuite avec sa limite :
 *  - Hugging Face ZeroGPU (tes jetons hf_, à tour de rôle) : Wan 2.2 14B, LTX-2.3 et LTX Video Fast (Lightricks) — un
 *    même quota de GPU par compte, mais trois Spaces : si l'un est en panne, l'autre prend le relais ;
 *  - NVIDIA (build.nvidia.com, clé nvapi- gratuite) : Cosmos3 Nano, image → vidéo 720p ;
 *  - Kaggle (≈ 30 h de GPU par semaine) : LTX-Video dans un notebook, LENT — par lots de plans (voir [Kaggle]).
 *
 * (ModelScope et Zhipu ont été retirés : inscription réservée en pratique aux numéros de téléphone chinois.)
 *
 * Chaque réserve accepte PLUSIEURS clés (autres comptes gratuits), utilisées à tour de rôle comme les jetons Hugging Face :
 * une clé à court de quota (ou refusée) est mise de côté, la suivante prend le relais.
 *
 * Ordre : la plus belle animation d'abord. Toutes les clés d'une réserve épuisées : la réserve suivante prend le relais ;
 * panne d'un moteur : lui seul est mis de côté 15 min ; contenu refusé : le moteur suivant essaie.
 */
object MoteursVideo {
    /** [lent] : plusieurs minutes par clip (Kaggle) ; mieux employé par lots, voir [Kaggle.animerLot]. */
    data class Moteur(val id: String, val nom: String, val reserve: String, val lent: Boolean = false)

    const val HF = "hf"
    const val NVIDIA = "nvidia"
    const val KAGGLE = "kaggle"

    val TOUS = listOf(
        Moteur("wan14b", "Wan 2.2 14B (Hugging Face)", HF),
        Moteur("ltx23", "LTX-2.3 (Hugging Face)", HF),
        Moteur("cosmos", "Cosmos3 Nano (NVIDIA)", NVIDIA),
        Moteur("ltxfast", "LTX Video Fast (Hugging Face)", HF),
        Moteur("kaggle", "LTX-Video (Kaggle, lent)", KAGGLE, lent = true),
    )

    private const val LTX23 = "https://lightricks-ltx-2-3.hf.space"
    private const val LTXFAST = "https://lightricks-ltx-video-distilled.hf.space"
    private const val COSMOS = "https://ai.api.nvidia.com/v1/cosmos/nvidia/cosmos3-nano"
    private const val NVCF_STATUT = "https://api.nvcf.nvidia.com/v2/nvcf/pexec/status/"

    private val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(330, TimeUnit.SECONDS)
        .callTimeout(360, TimeUnit.SECONDS).build()
    private val JSON = "application/json".toMediaType()

    /** Mises de côté : « id » d'un moteur (panne) ou « k:… » d'une clé (quota, clé refusée) → jusqu'à quand. */
    private val pauses = ConcurrentHashMap<String, Long>()
    /** Dernier moteur qui a réussi (affiché dans les réglages). */
    @Volatile var dernier: String = ""
        private set
    private val derniersRefus = ConcurrentHashMap<String, String>()

    // ------------------------------------------------------------------ clés et disponibilité

    /** Toutes les clés d'une réserve (hors Hugging Face), la principale d'abord ; NVIDIA reprend aussi la clé des fournisseurs IA. */
    fun cles(app: JarvisApp, reserve: String): List<String> {
        val principales = when (reserve) {
            NVIDIA -> listOf(app.store.nvidiaVideoKey.value, app.store.externalProviderKey("nvidia"))
            else -> listOfNotNull(app.store.clePrincipaleVideo(reserve)?.value)
        }
        return (principales + app.store.clesVideoSupp[reserve].orEmpty()).map { it.trim() }.filter { it.isNotBlank() }.distinct()
    }

    /** Identifiant d'une clé pour sa mise de côté (la clé elle-même n'est jamais gardée en clair ici). */
    private fun idCle(cle: String) = "k:" + Integer.toHexString(cle.hashCode())

    /** Clés de [reserve] pas mises de côté en ce moment. */
    private fun clesLibres(app: JarvisApp, reserve: String, maintenant: Long = System.currentTimeMillis()) =
        cles(app, reserve).filter { (pauses[idCle(it)] ?: 0L) <= maintenant }

    /** Format d'une clé : message d'erreur, ou null si elle a la bonne forme. */
    fun formatCle(reserve: String, cle: String): String? = when {
        reserve == KAGGLE -> Kaggle.diagnostic(cle)
        cle.length < 16 || cle.any { it.isWhitespace() } -> "Clé incomplète : copie-la en entier."
        reserve == NVIDIA && !cle.startsWith("nvapi-") -> "Une clé NVIDIA commence par « nvapi- » (build.nvidia.com › API Keys)."
        else -> null
    }

    fun configure(app: JarvisApp, reserve: String): Boolean = if (reserve == HF) HfJetons.configure(app) else cles(app, reserve).isNotEmpty()

    /** Au moins un moteur gratuit est utilisable (une clé ou un jeton enregistré). */
    fun disponible(app: JarvisApp) = TOUS.any { configure(app, it.reserve) }

    /**
     * Moteurs à essayer maintenant, dans l'ordre : ceux dont la réserve a encore une clé libre ([utilisables] ; pour
     * Hugging Face, un compte pas à court de quota) et qui ne sont pas en panne.
     */
    internal fun aEssayer(utilisables: Set<String>, pausesActives: Map<String, Long>, maintenant: Long, lents: Boolean = true): List<Moteur> =
        TOUS.filter { m -> m.reserve in utilisables && (pausesActives[m.id] ?: 0L) <= maintenant && (lents || !m.lent) }

    /** Un compte Kaggle a encore du quota : les plans restants peuvent partir en lot (voir [Kaggle.animerLot]). */
    fun kaggleDisponible(app: JarvisApp) = clesLibres(app, KAGGLE).isNotEmpty() && (pauses["kaggle"] ?: 0L) <= System.currentTimeMillis()

    /** Échec d'un lot Kaggle : mise de côté du moteur (panne) comme pour un clip. */
    internal fun noterEchecKaggle(e: Throwable) {
        val msg = e.message.orEmpty()
        derniersRefus["kaggle"] = msg.take(200)
        // File GPU bloquée côté Kaggle : inutile de réessayer avant une heure.
        if (nature((e as? ApiException)?.code ?: 0, msg) == "panne")
            pauses["kaggle"] = System.currentTimeMillis() + (if (msg.contains("file bloquée")) 60 else 10) * 60_000L
    }

    /** Lot Kaggle réussi : la pause d'un échec précédent ne tient plus. */
    internal fun kaggleReussi() { pauses.remove("kaggle"); derniersRefus.remove("kaggle") }

    /** Réserves qui ont encore une clé (ou un compte Hugging Face) disponible maintenant. */
    private fun utilisables(app: JarvisApp, maintenant: Long): Set<String> = TOUS.map { it.reserve }.distinct().filter { r ->
        if (r == HF) HfJetons.disponibles(app).isNotEmpty() else clesLibres(app, r, maintenant).isNotEmpty()
    }.toSet()

    /**
     * Exécute [bloc] avec chaque clé libre de [reserve] tour à tour (comme les comptes Hugging Face) : une clé à court
     * de quota ou refusée est mise de côté et la suivante prend le relais ; une autre erreur (panne) est remontée.
     */
    internal suspend fun <T> avecCles(app: JarvisApp, reserve: String, bloc: suspend (String) -> T): T {
        val libres = clesLibres(app, reserve)
        if (libres.isEmpty()) throw ApiException(429, "toutes tes clés ${nomReserve(reserve)} sont à court de quota pour l'instant")
        var derniere: Exception? = null
        for (cle in libres) {
            try { return bloc(cle) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                val msg = e.message.orEmpty()
                when (nature((e as? ApiException)?.code ?: 0, msg)) {
                    "quota" -> pauses[idCle(cle)] = System.currentTimeMillis() + pauseQuota(reserve, msg)
                    "cle" -> pauses[idCle(cle)] = System.currentTimeMillis() + 24 * 3_600_000L
                    else -> throw e
                }
                derniere = e
            }
        }
        val e = derniere as? ApiException
        throw ApiException(e?.code ?: 429, (derniere?.message ?: "refus") + if (libres.size > 1) " (essayé sur tes ${libres.size} clés ${nomReserve(reserve)})" else "")
    }

    internal fun nomReserve(reserve: String) = when (reserve) { HF -> "Hugging Face"; NVIDIA -> "NVIDIA"; KAGGLE -> "Kaggle"; else -> reserve }

    /** Que faire d'un refus : « quota » (toute la réserve en pause), « cle » (clé refusée), « contenu » (refus du contenu : moteur suivant), « panne ». */
    internal fun nature(code: Int, message: String): String = when {
        code == 401 || code == 403 || Regex("(?i)jeton .* refusé|invalid api key|unauthori[sz]ed|authentication failed").containsMatchIn(message) -> "cle"
        code == 402 || code == 429 || Regex("(?i)quota|exceeded|runs limit|insufficient|rate limit|too many requests|crédits du mois|spend limit").containsMatchIn(message) -> "quota"
        code == 422 || Regex("(?i)safety|moderation|sensitive|refus|not allowed|policy|违规|敏感").containsMatchIn(message) -> "contenu"
        else -> "panne"
    }

    /** Le service lui-même est indisponible chez son fournisseur (pas une panne passagère). */
    internal fun horsService(message: String) = Regex("(?i)service indisponible chez").containsMatchIn(message)

    /** Raison courte d'un moteur, pour que toutes tiennent dans le compte rendu du montage. */
    internal fun court(message: String): String {
        val m = message.replace(Regex("\\s+"), " ").trim()
        return when {
            Regex("(?i)quota|exceeded|épuisé").containsMatchIn(m) ->
                "quota épuisé" + (Regex("sur tes (\\d+) comptes").find(m)?.let { " (${it.groupValues[1]} comptes)" } ?: "")
            horsService(m) -> m.substringAfter(" : ").substringBefore(" — ").take(120)
            else -> m.take(110)
        }
    }

    /** Erreur réseau passagère, qui mérite un second essai immédiat. */
    internal fun transitoire(message: String) = Regex("(?i)stream was reset|connection reset|unexpected end of stream|socket|broken pipe|timeout|timed out|failed to connect|EOF").containsMatchIn(message)

    /** Durée de mise de côté d'une clé à court de quota. */
    internal fun pauseQuota(reserve: String, message: String): Long = when (reserve) {
        NVIDIA -> if (Regex("(?i)rate limit|too many|per minute").containsMatchIn(message)) 10 * 60_000L else 12 * 3_600_000L
        KAGGLE -> 24 * 3_600_000L   // GPU de la semaine épuisé : nouvel essai le lendemain
        else -> 6 * 3_600_000L
    }

    // ------------------------------------------------------------------ animation

    /**
     * Anime [image] (premier plan de la vidéo) selon [prompt] (anglais) en un clip d'environ [secondes] s ; octets mp4.
     * [suivi] reçoit le nom du moteur en cours. Échec de tous les moteurs : ApiException (429 si tout est à court de quota).
     */
    suspend fun animer(app: JarvisApp, image: File, prompt: String, secondes: Int, vertical: Boolean, suivi: (String) -> Unit = {}, lents: Boolean = true): ByteArray {
        if (!disponible(app)) throw ApiException(401, "aucun moteur vidéo gratuit : ajoute ton jeton Hugging Face (ou une clé NVIDIA, Kaggle) " +
            "dans Réglages › IA › Images & vidéo")
        val raisons = mutableListOf<String>()
        var quotaPartout = true
        val essayes = mutableSetOf<String>()
        while (true) {
            val maintenant = System.currentTimeMillis()
            val m = aEssayer(utilisables(app, maintenant), pauses, maintenant, lents).firstOrNull { it.id !in essayes } ?: break
            essayes += m.id
            suivi(m.nom)
            try {
                // Coupure réseau passagère (« stream was reset », connexion interrompue) : un second essai tout de suite.
                val octets = try { withContext(Dispatchers.IO) { lancer(app, m, image, prompt, secondes, vertical) } }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Exception) { if (transitoire(e.message.orEmpty())) withContext(Dispatchers.IO) { lancer(app, m, image, prompt, secondes, vertical) } else throw e }
                if (octets.size < 10_000) throw ApiException(0, "clip vide")
                dernier = m.nom
                derniersRefus.remove(m.id)
                return octets
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                val code = (e as? ApiException)?.code ?: 0
                val msg = e.message.orEmpty().ifBlank { e.javaClass.simpleName }
                derniersRefus[m.id] = msg.take(200)
                raisons += "${m.nom} : ${court(msg)}"
                when (nature(code, msg)) {
                    // Chaque clé (et chaque compte Hugging Face) a déjà été mise de côté par avecCles / HfJetons.
                    "quota" -> {}
                    "cle" -> quotaPartout = false
                    "contenu" -> quotaPartout = false
                    // Service retiré ou en panne chez son fournisseur (404 de NVIDIA) : inutile de réessayer avant plusieurs heures.
                    else -> { pauses[m.id] = maintenant + (if (horsService(msg)) 6 * 3_600_000L else 15 * 60_000L); quotaPartout = false }
                }
            }
        }
        if (raisons.isEmpty()) throw ApiException(429, "aucun moteur vidéo gratuit disponible pour l'instant" + etatCourt(app, lents))
        throw ApiException(if (quotaPartout) 429 else 503, "aucun moteur vidéo gratuit n'a pu animer ce plan — " + raisons.joinToString(" · "))
    }

    private suspend fun lancer(app: JarvisApp, m: Moteur, image: File, prompt: String, secondes: Int, vertical: Boolean): ByteArray = when (m.id) {
        "wan14b" -> HfJetons.avec(app) { tok -> VideoGen.animer(tok, image, prompt, secondes) }
        "ltx23" -> HfJetons.avec(app) { tok -> ltx23(tok, image, prompt, secondes, vertical) }
        "ltxfast" -> HfJetons.avec(app) { tok -> ltxFast(tok, image, prompt, secondes, vertical) }
        "cosmos" -> avecCles(app, NVIDIA) { cle -> cosmos(cle, image, prompt, secondes, vertical) }
        "kaggle" -> Kaggle.animerLot(app, listOf(Kaggle.Plan(0, image, prompt, secondes)), vertical)[0] ?: throw ApiException(500, "Kaggle n'a rendu aucun clip")
        else -> throw ApiException(0, "moteur inconnu")
    }

    private fun mime(f: File) = if (f.extension.lowercase() == "png") "image/png" else "image/jpeg"
    private val VIDEO = Regex("(?i)\\.(mp4|webm|mov)(\\?|$)")

    /** Fichier vidéo d'une sortie Gradio (première sortie d'abord). */
    private fun videoDe(base: String, sortie: Gradio.Sortie): String =
        (Gradio.fichiers(base, sortie.data.opt(0)) + Gradio.fichiers(base, sortie.data) + sortie.vus).firstOrNull { VIDEO.containsMatchIn(it) }
            ?: throw ApiException(500, "${Gradio.nom(base)} n'a rendu aucune vidéo")

    // ---- Hugging Face : LTX-2.3 (Lightricks, 22B distillé, rendu cinéma)

    /** Dimensions LTX-2.3 « haute » : 1024 × 1536 en vertical. */
    internal fun dimensionsLtx23(vertical: Boolean) = if (vertical) 1024 to 1536 else 1536 to 1024

    private fun ltx23(token: String, image: File, prompt: String, secondes: Int, vertical: Boolean): ByteArray {
        val info = Gradio.info(LTX23, token)
        val params = Gradio.parametres(info, "generate_video") ?: throw ApiException(500, "LTX-2.3 a changé d'interface")
        val (w, h) = dimensionsLtx23(vertical)
        val data = Gradio.donnees(params, mapOf("input_image" to Gradio.envoyer(LTX23, token, image, mime(image)), "prompt" to prompt.take(1500),
            "duration" to secondes.toDouble().coerceIn(1.0, 10.0), "enhance_prompt" to false, "randomize_seed" to true, "height" to h, "width" to w),
            obligatoires = setOf("input_image", "prompt"))
        return Gradio.telecharger(videoDe(LTX23, Gradio.appeler(LTX23, "generate_video", data, token)), token)
    }

    // ---- Hugging Face : LTX Video Fast (0.9.8 distillé, très rapide)

    /** Dimensions LTX Video Fast : multiples de 32, 1280 au plus (704 × 1248 ≈ 9:16). */
    internal fun dimensionsLtxFast(vertical: Boolean) = if (vertical) 704 to 1248 else 1248 to 704

    private fun ltxFast(token: String, image: File, prompt: String, secondes: Int, vertical: Boolean): ByteArray {
        val info = Gradio.info(LTXFAST, token)
        val params = Gradio.parametres(info, "image_to_video") ?: throw ApiException(500, "LTX Video Fast a changé d'interface")
        val (w, h) = dimensionsLtxFast(vertical)
        val data = Gradio.donnees(params, mapOf("prompt" to prompt.take(1500), "input_image_filepath" to Gradio.envoyer(LTXFAST, token, image, mime(image)),
            "height_ui" to h, "width_ui" to w, "mode" to "image-to-video", "duration_ui" to secondes.toDouble().coerceIn(1.0, 8.0),
            "randomize_seed" to true, "improve_texture_flag" to true), obligatoires = setOf("prompt", "input_image_filepath"))
        return Gradio.telecharger(videoDe(LTXFAST, Gradio.appeler(LTXFAST, "image_to_video", data, token)), token)
    }

    // ---- NVIDIA : Cosmos3 Nano (image → vidéo 720p, 24 i/s)

    /** Images d'un clip Cosmos : 4k + 1, de 25 à 121 (5 s à 24 i/s). */
    internal fun imagesCosmos(secondes: Int): Int = (((secondes.coerceIn(1, 5) * 24) / 4) * 4 + 1).coerceIn(25, 121)

    /** Corps de la demande Cosmos3 Nano (image en data URI). */
    internal fun corpsCosmos(imageB64: String, prompt: String, secondes: Int, vertical: Boolean, avecPrompt: Boolean = true): JSONObject =
        JSONObject().put("model_mode", "image2video").put("input_reference", "data:image/jpeg;base64,$imageB64")
            .put("resolution", if (vertical) "720_9_16" else "720_16_9").put("num_frames", imagesCosmos(secondes)).put("num_inference_steps", 35).put("fps", 24)
            .apply { if (avecPrompt) put("prompt", prompt.take(1500)) }

    /** Vidéo d'une réponse Cosmos (« b64_video », éventuellement dans un sous-objet) ; null si absente. */
    internal fun videoCosmos(reponse: JSONObject): ByteArray? {
        fun cherche(o: JSONObject): String? = o.optString("b64_video").takeIf { it.isNotBlank() }
            ?: o.keys().asSequence().mapNotNull { k -> o.optJSONObject(k)?.let { cherche(it) } ?: o.optJSONArray(k)?.optJSONObject(0)?.let { cherche(it) } }.firstOrNull()
        return cherche(reponse)?.let { java.util.Base64.getMimeDecoder().decode(it) }
    }

    private suspend fun cosmos(cle: String, image: File, prompt: String, secondes: Int, vertical: Boolean): ByteArray {
        val b64 = java.util.Base64.getEncoder().encodeToString(jpegReduit(image, 1280))
        suspend fun envoyer(avecPrompt: Boolean): ByteArray {
            val req = Request.Builder().url(COSMOS).header("Authorization", "Bearer $cle").header("Accept", "application/json")
                .post(corpsCosmos(b64, prompt, secondes, vertical, avecPrompt).toString().toRequestBody(JSON)).build()
            var (code, corps, reqId) = withContext(Dispatchers.IO) { http.newCall(req).execute().use { r -> Triple(r.code, r.body?.string().orEmpty(), r.header("NVCF-REQID")) } }
            // File d'attente NVIDIA : 202 puis interrogation du statut jusqu'au résultat (10 min au plus).
            val limite = System.currentTimeMillis() + 10 * 60_000L
            while (code == 202 && reqId != null && System.currentTimeMillis() < limite) {
                delay(5_000)
                val s = Request.Builder().url(NVCF_STATUT + reqId).header("Authorization", "Bearer $cle").header("Accept", "application/json").build()
                val r2 = withContext(Dispatchers.IO) { http.newCall(s).execute().use { r -> Triple(r.code, r.body?.string().orEmpty(), r.header("NVCF-REQID") ?: reqId) } }
                code = r2.first; corps = r2.second; reqId = r2.third
            }
            if (code == 202) throw ApiException(503, "NVIDIA : génération trop longue (plus de 10 min)")
            if (code == 404) throw ApiException(503, "NVIDIA Cosmos : service indisponible chez NVIDIA (404, panne connue de leur API vidéo) — tes clés n'y sont pour rien")
            if (code !in 200..299) throw ApiException(code, "NVIDIA Cosmos (${code}) : ${erreurJson(corps).take(200)}")
            return runCatching { videoCosmos(JSONObject(corps)) }.getOrNull() ?: throw ApiException(500, "NVIDIA Cosmos n'a rendu aucune vidéo")
        }
        return try { envoyer(true) } catch (e: ApiException) {
            // Le mode image → vidéo refuse peut-être le texte : un essai sans lui.
            if (e.code == 422 && Regex("(?i)prompt").containsMatchIn(e.message.orEmpty())) envoyer(false) else throw e
        }
    }

    // ------------------------------------------------------------------ outils

    /** Message d'erreur lisible d'une réponse JSON (« error.message », « detail », « message »…). */
    internal fun erreurJson(corps: String): String = runCatching {
        val o = JSONObject(corps)
        o.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
            ?: o.optString("detail").takeIf { it.isNotBlank() } ?: o.optString("message").takeIf { it.isNotBlank() } ?: o.optString("title").takeIf { it.isNotBlank() }
            ?: corps
    }.getOrDefault(corps).replace(Regex("\\s+"), " ").trim()

    /** L'image en JPEG, réduite à [cote] pixels sur son grand côté (envoi plus léger). */
    private fun jpegReduit(f: File, cote: Int): ByteArray {
        val b = BitmapFactory.decodeFile(f.absolutePath) ?: return f.readBytes()
        val k = cote.toFloat() / maxOf(b.width, b.height)
        val r = if (k < 1f) Bitmap.createScaledBitmap(b, (b.width * k).toInt().coerceAtLeast(2), (b.height * k).toInt().coerceAtLeast(2), true) else b
        return ByteArrayOutputStream().also { r.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
    }

    private fun etatCourt(app: JarvisApp, lents: Boolean = true): String {
        val l = indisponibles(app, lents)
        return if (l.isEmpty()) "" else " (${l.joinToString(" ; ")})"
    }

    /**
     * Pourquoi chaque moteur configuré n'est pas essayé en ce moment : quota épuisé (par réserve) ou mis en pause après
     * un échec (jusqu'à quelle heure, et pourquoi) — sinon le compte rendu ne parlait que du quota de Hugging Face.
     */
    internal fun indisponibles(app: JarvisApp, lents: Boolean = true): List<String> {
        val n = System.currentTimeMillis()
        val heure = java.text.SimpleDateFormat("HH:mm", java.util.Locale.FRENCH)
        val dispo = utilisables(app, n)
        val vus = mutableSetOf<String>()
        return TOUS.filter { configure(app, it.reserve) && (lents || !it.lent) }.mapNotNull { m ->
            when {
                m.reserve !in dispo -> if (vus.add("q:" + m.reserve)) "${nomReserve(m.reserve)} : quota épuisé" +
                    (if (m.reserve == HF) " (${HfJetons.tous(app).size} comptes)" else "") else null
                (pauses[m.id] ?: 0L) > n -> "${m.nom} : en pause jusqu'à ${heure.format(java.util.Date(pauses[m.id]!!))}" +
                    (derniersRefus[m.id]?.let { " (${court(it)})" } ?: "")
                else -> null
            }
        }
    }

    /** Kaggle mis en pause après un échec : (jusqu'à quand, pourquoi), ou null. */
    fun pauseKaggle(): Pair<Long, String>? = (pauses["kaggle"] ?: 0L).takeIf { it > System.currentTimeMillis() }?.let { it to court(derniersRefus["kaggle"].orEmpty()) }

    /** État de chaque moteur, pour les réglages : prêt, en pause (jusqu'à quelle heure), clé à ajouter. */
    fun etat(app: JarvisApp): String {
        val n = System.currentTimeMillis()
        val heure = java.text.SimpleDateFormat("HH:mm", java.util.Locale.FRENCH)
        fun comptes(r: String): String = if (r == HF) HfJetons.tous(app).size.let { t -> "${HfJetons.disponibles(app).size}/$t compte${if (t > 1) "s" else ""} dispo" }
            else cles(app, r).size.let { t -> "${clesLibres(app, r, n).size}/$t clé${if (t > 1) "s" else ""} dispo" }
        return TOUS.joinToString("\n") { m ->
            val pause = pauses[m.id] ?: 0L
            m.nom + " : " + when {
                !configure(app, m.reserve) -> "⚙️ clé à ajouter"
                m.reserve !in utilisables(app, n) -> "⏳ quota épuisé sur toutes tes clés (${comptes(m.reserve)})"
                pause > n -> "⏸️ en panne, nouvel essai à ${heure.format(java.util.Date(pause))}" + (derniersRefus[m.id]?.let { " — ${it.take(90)}" } ?: "")
                else -> "✅ prêt, ${comptes(m.reserve)}" + (if (dernier == m.nom) " (dernier utilisé)" else "")
            }
        }
    }

    /** Vérification EN DIRECT des comptes Kaggle (clé acceptée, GPU restant). */
    suspend fun verifier(app: JarvisApp): String {
        val lignes = mutableListOf<String>()
        cles(app, KAGGLE).forEachIndexed { k, c ->
            lignes += "Kaggle, compte ${k + 1} : " + runCatching { Kaggle.identifiants(c)?.let { Kaggle.etat(it) } ?: ("❌ " + (Kaggle.diagnostic(c) ?: "clé illisible")) }
                .getOrElse { "❌ ${it.message ?: it.javaClass.simpleName}" }
        }
        return lignes.joinToString("\n")
    }

    /** La phrase demande l'état des moteurs vidéo ou un test des clés Kaggle (« teste mes clés Kaggle », « Kaggle marche ? »…). */
    internal fun demandeEtat(texte: String): Boolean {
        val n = fr.dd.jarvis.societe.core.normaliser(texte)
        val sujet = Regex("\\b(kaggle|moteurs? (video|gratuits?)|cles? (video|kaggle|des moteurs|hugging ?face)|cosmos|(comptes?|jetons?|quota) (de |d )?hugging ?face|hugging ?face)\\b").containsMatchIn(n) ||
            Regex("\\betat des moteurs\\b").containsMatchIn(n) || remiseEnService(texte)
        val verbe = Regex("\\b(teste[rsz]?|test|verifie[rsz]?|etat|marche(nt)?|fonctionne(nt)?|quota|restant(es)?|reste|statut|dispo(nible)?s?|valide[s]?)\\b").containsMatchIn(n)
        return sujet && verbe
    }

    /** « Remets en service les moteurs vidéo » : leurs pauses sont levées avant le rapport. */
    internal fun remiseEnService(texte: String): Boolean =
        Regex("\\bremet\\w* en service\\b.*\\bmoteurs?\\b").containsMatchIn(fr.dd.jarvis.societe.core.normaliser(texte))

    /** Rapport complet pour le chat : version installée, état de chaque moteur, puis vérification en direct de Kaggle. */
    suspend fun rapport(app: JarvisApp, remettre: Boolean = false): String {
        if (remettre) reprendre()
        val version = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull() ?: "?"
        val local = runCatching { etat(app) }.getOrElse { "❌ ${it.message ?: it.javaClass.simpleName}" }
        val direct = if (configure(app, KAGGLE))
            withContext(Dispatchers.IO) { runCatching { verifier(app) }.getOrElse { "❌ ${it.message ?: it.javaClass.simpleName}" } }
            else "Aucun compte Kaggle enregistré (Réglages › IA › Médias › Vidéo IA)."
        // Comptes Hugging Face : à qui appartient chaque jeton, lesquels sont en pause et le dernier refus de HF mot pour mot.
        val hf = withContext(Dispatchers.IO) { runCatching { HfJetons.etat(app) }.getOrElse { "Hugging Face : ❌ ${it.message ?: it.javaClass.simpleName}" } }
        return (if (remettre) "♻️ Moteurs vidéo remis en service.\n" else "") + "🎥 Moteurs vidéo — JARVIS $version\n\n$local\n\n🔎 Vérification en direct :\n$direct\n\n$hf\n" +
            "(Le quota Hugging Face sert aussi à la musique des montages, aux images de secours et aux retouches.)"
    }

    /** Remet tous les moteurs en service (après avoir ajouté une clé, par exemple). */
    fun reprendre() { pauses.clear(); derniersRefus.clear(); HfJetons.reprendre() }
}
