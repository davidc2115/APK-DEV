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

    /** Accès Modal lu dans une clé libre (« mon-espace wk-… ws-… », ou avec l'adresse complète). null si incomplet. */
    fun acces(texte: String): Acces? {
        val wk = Regex("wk-[A-Za-z0-9]{6,}").find(texte)?.value ?: return null
        val ws = Regex("ws-[A-Za-z0-9]{6,}").find(texte)?.value ?: return null
        val url = Regex("https://[A-Za-z0-9.-]+\\.modal\\.run").find(texte)?.value
            ?: texte.replace(wk, " ").replace(ws, " ").split(Regex("[\\s:;,|/]+"))
                .firstOrNull { Regex("^[a-z0-9][a-z0-9_-]{1,60}$").matches(it.lowercase()) && it.lowercase() !in setOf("https", "http", "modal", "run") }
                ?.let { "https://${it.lowercase().replace('_', '-')}--jarvis-video.modal.run" }
            ?: return null
        return Acces(url.trimEnd('/'), wk, ws)
    }

    /** Premier appel du jour : chargement du modèle (jusqu'à plusieurs minutes) ; Modal fait patienter par redirections. */
    private val http = OkHttpClient.Builder().connectTimeout(30, TimeUnit.SECONDS).readTimeout(200, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.MINUTES).followRedirects(true).build()
    private val JSON = "application/json".toMediaType()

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
