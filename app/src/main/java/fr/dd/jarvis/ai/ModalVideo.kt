package fr.dd.jarvis.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * MODAL : 30 $ de calcul GPU offerts chaque mois par compte (offre Starter). L'appli « jarvis-video » (dossier
 * modal_jarvis/ du dépôt) est déployée sur chaque compte par l'action GitHub « Déployer Modal » ; elle anime une image
 * avec LTX-Video 0.9.8 13B distillé (Lightricks) sur un GPU L40S, en 1 à 2 minutes (plus au premier appel du jour).
 *
 * Clé dans JARVIS : le nom de l'espace Modal (ou l'adresse …modal.run) + un jeton d'accès « wk-… » et son secret
 * « ws-… » (Modal › Settings › Proxy Auth Tokens) : l'adresse reste privée, seul JARVIS peut l'appeler.
 */
object ModalVideo {
    data class Acces(val url: String, val cle: String, val secret: String)

    private val WK = Regex("wk-[A-Za-z0-9]{4,}")
    private val WS = Regex("ws-[A-Za-z0-9]{4,}")
    /** Mots que Modal affiche autour des jetons (« Token ID », « Token secret »…) : jamais un nom d'espace. */
    private val MOTS = setOf("https", "http", "modal", "run", "token", "tokens", "id", "secret", "key", "proxy", "auth", "workspace", "espace", "name", "nom",
        "export", "modal_proxy_token", "token_id", "token_secret", "bearer", "authorization", "modal-key", "modal-secret", "com", "settings")

    /** Nom d'espace Modal trouvé dans le texte (hors jetons et adresse), ou null. */
    private fun espace(texte: String, wk: String?, ws: String?): String? =
        texte.let { t -> listOfNotNull(wk, ws).fold(t) { a, x -> a.replace(x, " ") } }.split(Regex("[\\s:;,|/.=\"']+"))
            .map { it.trim().lowercase() }.firstOrNull { Regex("^[a-z0-9][a-z0-9_-]{1,60}$").matches(it) && it !in MOTS }

    /**
     * Accès Modal lu dans une clé libre : le nom de l'espace (ou l'adresse …modal.run) et le jeton d'accès — séparé
     * (« wk-… » et « ws-… ») ou d'un seul bloc comme l'affiche Modal (« wk-….ws-… »). null si incomplet.
     */
    fun acces(texte: String): Acces? {
        val wk = WK.find(texte)?.value ?: return null
        val ws = WS.find(texte)?.value ?: return null
        val url = Regex("https://[A-Za-z0-9.-]+\\.modal\\.run").find(texte)?.value
            ?: espace(texte, wk, ws)?.let { "https://${it.replace('_', '-')}--jarvis-video.modal.run" }
            ?: return null
        return Acces(url.trimEnd('/'), wk, ws)
    }

    /** Ce qui manque dans une clé Modal collée (null si elle est complète). */
    fun diagnostic(texte: String): String? {
        if (acces(texte) != null) return null
        if (Regex("\\bak-[A-Za-z0-9]").containsMatchIn(texte) && !WK.containsMatchIn(texte))
            return "Ça, c'est le jeton d'API Modal (ak-…:as-…) : il va dans le secret GitHub MODAL_TOKENS. Ici, il faut un « Proxy Token » (modal.com › Settings › Proxy Tokens) : wk-….ws-…."
        val wk = WK.find(texte)?.value; val ws = WS.find(texte)?.value
        val manque = listOfNotNull(
            if (wk == null) "le jeton « wk-… »" else null,
            if (ws == null) "son secret « ws-… »" else null,
            if (Regex("https://[A-Za-z0-9.-]+\\.modal\\.run").containsMatchIn(texte) || espace(texte, wk, ws) != null) null
                else "le nom de ton espace Modal (en haut à gauche sur modal.com, ou dans l'adresse modal.com/apps/NOM/main)")
        return "Il manque " + manque.joinToString(" et ") + ". Exemple : « davidc2115 wk-….ws-… »."
    }

    /** Premier appel du jour : chargement du modèle (jusqu'à plusieurs minutes) ; Modal fait patienter par redirections. */
    private val http = OkHttpClient.Builder().connectTimeout(30, TimeUnit.SECONDS).readTimeout(200, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.MINUTES).followRedirects(true).build()
    private val JSON = "application/json".toMediaType()

    /** Adresse du point de contrôle léger (sans GPU) de l'appli déployée. */
    internal fun urlEtat(url: String): String = if (url.endsWith("--jarvis-video.modal.run")) url.removeSuffix("--jarvis-video.modal.run") + "--jarvis-video-etat.modal.run"
        else url.replace(".modal.run", "-etat.modal.run")

    private val rapide = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).callTimeout(90, TimeUnit.SECONDS).build()

    /** État en direct d'un compte : appli déployée et jeton accepté (sans démarrer de GPU). */
    suspend fun etat(cle: String): String {
        val a = acces(cle) ?: return "❌ " + (diagnostic(cle) ?: "clé incomplète")
        val espace = a.url.removePrefix("https://").substringBefore("--")
        val (code, corps) = withContext(Dispatchers.IO) {
            rapide.newCall(Request.Builder().url(urlEtat(a.url)).header("Modal-Key", a.cle).header("Modal-Secret", a.secret).build()).execute()
                .use { r -> r.code to r.body?.string().orEmpty() }
        }
        return when {
            code in 200..299 -> "✅ espace « $espace » : appli déployée, jeton accepté"
            code == 401 || code == 403 -> "❌ espace « $espace » : jeton d'accès refusé (vérifie le bloc wk-….ws-…, et qu'il est autorisé pour l'environnement « main »)"
            code == 404 -> "❌ rien de déployé sur l'espace « $espace » : vérifie le nom de l'espace, puis lance l'action GitHub « Déployer Modal » " +
                "(secret MODAL_TOKENS rempli ; à relancer aussi si tu l'avais déployée avant cette version)"
            else -> "⚠️ espace « $espace » : réponse $code ${MoteursVideo.erreurJson(corps).take(120)}"
        }
    }

    internal fun corps(imageB64: String, prompt: String, secondes: Int, vertical: Boolean): JSONObject =
        JSONObject().put("image", imageB64).put("prompt", prompt.take(1500)).put("secondes", secondes.coerceIn(2, 5)).put("vertical", vertical)

    suspend fun animer(cle: String, image: File, prompt: String, secondes: Int, vertical: Boolean): ByteArray {
        val a = acces(cle) ?: throw ApiException(401, "clé Modal incomplète (espace + wk-… + ws-…)")
        val req = Request.Builder().url(a.url).header("Modal-Key", a.cle).header("Modal-Secret", a.secret)
            .post(corps(jpeg(image), prompt, secondes, vertical).toString().toRequestBody(JSON)).build()
        return withContext(Dispatchers.IO) {
            http.newCall(req).execute().use { r ->
                val type = r.header("Content-Type").orEmpty()
                if (r.isSuccessful && type.startsWith("video/")) return@use r.body?.bytes() ?: ByteArray(0)
                val b = r.body?.string().orEmpty()
                val msg = MoteursVideo.erreurJson(b).take(200)
                throw when {
                    r.code == 401 || r.code == 403 -> ApiException(401, "Modal : jeton d'accès refusé (vérifie wk-… et ws-…)")
                    r.code == 404 -> ApiException(401, "Modal : appli « jarvis-video » introuvable sur cet espace — lance l'action GitHub « Déployer Modal » ($msg)")
                    r.code == 402 || r.code == 429 || Regex("(?i)spend|billing|credit|limit").containsMatchIn(msg) -> ApiException(429, "Modal : crédits du mois épuisés ($msg)")
                    else -> ApiException(r.code, "Modal (${r.code}) : $msg")
                }
            }
        }
    }

    /** Adresse d'un autre point de l'appli (« jarvis-retouche »…) sur le même espace. */
    internal fun urlPoint(url: String, label: String): String = if (url.endsWith("--jarvis-video.modal.run")) url.removeSuffix("--jarvis-video.modal.run") + "--$label.modal.run"
        else url.replace(".modal.run", "-${label.removePrefix("jarvis-video-").removePrefix("jarvis-")}.modal.run")

    /**
     * RETOUCHE d'un morceau de vidéo par JoyAI-Video-Edit sur Modal (même modèle que le Space Hugging Face, quand son
     * quota gratuit est épuisé). Premier appel : chargement du modèle (quelques minutes). Écrit le résultat dans [dest].
     */
    suspend fun retoucher(cle: String, morceau: File, consigne: String, secondes: Double, graine: Int, reference: File?, dest: File): File {
        val a = acces(cle) ?: throw ApiException(401, "clé Modal incomplète (espace + wk-… + ws-…)")
        val corps = JSONObject().put("video", java.util.Base64.getEncoder().encodeToString(morceau.readBytes())).put("consigne", consigne.take(1500))
            .put("secondes", secondes).put("graine", graine)
        reference?.takeIf { it.isFile }?.let { corps.put("reference", jpeg(it)) }
        val req = Request.Builder().url(urlPoint(a.url, "jarvis-retouche")).header("Modal-Key", a.cle).header("Modal-Secret", a.secret)
            .post(corps.toString().toRequestBody(JSON)).build()
        return withContext(Dispatchers.IO) {
            http.newCall(req).execute().use { r ->
                val type = r.header("Content-Type").orEmpty()
                if (r.isSuccessful && type.startsWith("video/")) return@use dest.apply { writeBytes(r.body?.bytes() ?: ByteArray(0)) }
                val msg = MoteursVideo.erreurJson(r.body?.string().orEmpty()).take(200)
                throw when {
                    r.code == 401 || r.code == 403 -> ApiException(401, "Modal : jeton d'accès refusé (vérifie wk-… et ws-…)")
                    r.code == 404 -> ApiException(401, "Modal : retouche introuvable sur cet espace — relance l'action GitHub « Déployer Modal » ($msg)")
                    r.code == 402 || r.code == 429 || Regex("(?i)spend|billing|credit|limit").containsMatchIn(msg) -> ApiException(429, "Modal : crédits du mois épuisés ($msg)")
                    else -> ApiException(r.code, "Modal (${r.code}) : $msg")
                }
            }
        }
    }

    /** L'image en JPEG (1024 px au plus), en base64. */
    private fun jpeg(f: File): String {
        val b = BitmapFactory.decodeFile(f.absolutePath) ?: return java.util.Base64.getEncoder().encodeToString(f.readBytes())
        val k = 1024.0 / maxOf(b.width, b.height)
        val r = if (k < 1) Bitmap.createScaledBitmap(b, (b.width * k).toInt(), (b.height * k).toInt(), true) else b
        val o = ByteArrayOutputStream()
        r.compress(Bitmap.CompressFormat.JPEG, 88, o)
        if (r !== b) r.recycle()
        b.recycle()
        return java.util.Base64.getEncoder().encodeToString(o.toByteArray())
    }
}
