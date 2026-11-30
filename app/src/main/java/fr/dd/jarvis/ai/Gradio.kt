package fr.dd.jarvis.ai

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Client minimal de l'API Gradio des Spaces Hugging Face (Gradio 4 à 6) : description des points d'appel
 * (/gradio_api/info), envoi de fichiers, appel suivi en flux (SSE) et téléchargement des fichiers produits.
 *
 * Les paramètres sont remplis d'après la description du Space (valeurs par défaut), puis seuls ceux qu'on nomme
 * (par libellé ou nom de paramètre) sont changés : un Space qui ajoute ou réordonne une option ne casse pas l'appel.
 * Bloquant : à appeler hors du fil principal.
 */
object Gradio {
    private val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(330, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS).build()
    private val infos = ConcurrentHashMap<String, Pair<Long, JSONObject>>()

    private fun req(url: String, token: String?) = Request.Builder().url(url).apply { if (!token.isNullOrBlank()) header("Authorization", "Bearer $token") }

    /** Description des points d'appel du Space (gardée 30 min). */
    fun info(base: String, token: String?): JSONObject {
        infos[base]?.let { (t, j) -> if (System.currentTimeMillis() - t < 30 * 60_000L) return j }
        http.newCall(req("$base/gradio_api/info", token).build()).execute().use { r ->
            val brut = r.body?.string().orEmpty()
            if (r.code == 401 || r.code == 403) throw ApiException(r.code, "jeton Hugging Face refusé")
            if (!r.isSuccessful) throw ApiException(r.code, "service ${nom(base)} indisponible (${r.code}) : il redémarre peut-être, réessaie dans quelques minutes")
            val j = runCatching { JSONObject(brut) }.getOrNull() ?: throw ApiException(0, "description illisible du service ${nom(base)}")
            infos[base] = System.currentTimeMillis() to j
            return j
        }
    }

    /** Paramètres d'un point d'appel (« /predict ») ; null s'il n'existe pas. */
    fun parametres(info: JSONObject, point: String): JSONArray? =
        info.optJSONObject("named_endpoints")?.optJSONObject("/" + point.trimStart('/'))?.optJSONArray("parameters")

    /** Premier point d'appel dont les paramètres portent tous ces libellés (les noms changent d'une version à l'autre). */
    fun pointAvec(info: JSONObject, vararg libelles: String): String? {
        val points = info.optJSONObject("named_endpoints") ?: return null
        return points.keys().asSequence().firstOrNull { k ->
            val ps = points.optJSONObject(k)?.optJSONArray("parameters") ?: return@firstOrNull false
            val noms = (0 until ps.length()).map { ps.optJSONObject(it)?.optString("label").orEmpty().lowercase() }
            libelles.all { l -> noms.any { it.contains(l.lowercase()) } }
        }?.removePrefix("/")
    }

    /**
     * Données d'un appel : la valeur par défaut de chaque paramètre, sauf ceux de [valeurs] (clé = libellé exact,
     * nom du paramètre, ou « #3 » pour la position). Clé [obligatoires] inconnue : ApiException (le Space a changé) ;
     * une clé facultative inconnue est ignorée.
     */
    internal fun donnees(parametres: JSONArray, valeurs: Map<String, Any?>, obligatoires: Set<String> = valeurs.keys): JSONArray {
        val out = JSONArray()
        val libelles = (0 until parametres.length()).map { parametres.optJSONObject(it) ?: JSONObject() }
        libelles.forEach { p -> out.put(if (p.has("parameter_default")) p.opt("parameter_default") else JSONObject.NULL) }
        for ((cle, v) in valeurs) {
            val i = cle.removePrefix("#").toIntOrNull()?.takeIf { cle.startsWith("#") && it < libelles.size }
                ?: libelles.indexOfFirst { it.optString("label").equals(cle, true) }.takeIf { it >= 0 }
                ?: libelles.indexOfFirst { it.optString("parameter_name").equals(cle, true) }.takeIf { it >= 0 }
            if (i == null) { if (cle in obligatoires) throw ApiException(0, "paramètre « $cle » introuvable : le service a changé d'interface") else continue }
            out.put(i, v ?: JSONObject.NULL)
        }
        return out
    }

    /** Envoie un fichier au Space ; renvoie l'objet FileData à passer en paramètre. */
    fun envoyer(base: String, token: String?, f: File, mime: String): JSONObject {
        val corps = MultipartBody.Builder().setType(MultipartBody.FORM).addFormDataPart("files", f.name, f.asRequestBody(mime.toMediaType())).build()
        http.newCall(req("$base/gradio_api/upload", token).post(corps).build()).execute().use { r ->
            val brut = r.body?.string().orEmpty()
            if (r.code == 401 || r.code == 403) throw ApiException(r.code, "jeton Hugging Face refusé")
            if (!r.isSuccessful) throw ApiException(r.code, "envoi du fichier à ${nom(base)} refusé (${r.code}) : ${brut.take(120)}")
            val chemin = runCatching { JSONArray(brut).getString(0) }.getOrNull() ?: throw ApiException(0, "réponse d'envoi inattendue de ${nom(base)}")
            return JSONObject().put("path", chemin).put("orig_name", f.name).put("meta", JSONObject().put("_type", "gradio.FileData"))
        }
    }

    /**
     * Appel d'un point du Space, suivi jusqu'au bout ; renvoie les sorties (tableau JSON). Refus pour quota GPU (ou sans
     * explication, presque toujours la même cause) : ApiException 429 — [HfJetons.avec] passe alors au compte suivant.
     */
    fun appeler(base: String, point: String, data: JSONArray, token: String?, attente: (String) -> Unit = {}): JSONArray {
        val corps = JSONObject().put("data", data).toString().toRequestBody("application/json".toMediaType())
        val eventId = http.newCall(req("$base/gradio_api/call/$point", token).post(corps).build()).execute().use { r ->
            val brut = r.body?.string().orEmpty()
            when {
                r.code == 401 || r.code == 403 -> throw ApiException(r.code, "jeton Hugging Face refusé")
                r.code == 429 -> throw ApiException(429, "file d'attente de ${nom(base)} pleine (réessaie dans quelques minutes)")
                !r.isSuccessful -> throw ApiException(r.code, "${nom(base)} refuse la demande (${r.code}) : ${brut.take(160)}")
            }
            runCatching { JSONObject(brut).getString("event_id") }.getOrNull() ?: throw ApiException(0, "réponse inattendue de ${nom(base)} : ${brut.take(160)}")
        }
        http.newCall(req("$base/gradio_api/call/$point/$eventId", token).build()).execute().use { r ->
            if (!r.isSuccessful) throw ApiException(r.code, "suivi refusé par ${nom(base)} (${r.code})")
            val lecteur = r.body?.charStream()?.buffered() ?: throw ApiException(0, "réponse vide de ${nom(base)}")
            var evenement = ""
            while (true) {
                val ligne = lecteur.readLine() ?: break
                if (ligne.startsWith("event:")) evenement = ligne.removePrefix("event:").trim()
                else if (ligne.startsWith("data:")) {
                    val donnee = ligne.removePrefix("data:").trim()
                    when (evenement) {
                        "complete" -> return runCatching { JSONArray(donnee) }.getOrNull() ?: throw ApiException(0, "résultat illisible de ${nom(base)}")
                        "error" -> throw erreur(base, token, donnee)
                        "generating" -> attente(donnee)
                    }
                }
            }
        }
        throw ApiException(0, "${nom(base)} a coupé la connexion sans résultat (service surchargé ?)")
    }

    private fun erreur(base: String, token: String?, donnee: String): ApiException {
        val detail = runCatching { JSONObject(donnee).let { it.optString("error").ifBlank { it.optString("title") } } }.getOrNull()
            ?: donnee.trim().trim('"')
        return when {
            HfImage.quota(detail) -> ApiException(429, "quota GPU gratuit du jour épuisé sur Hugging Face (${nom(base)})")
            detail.isBlank() || detail == "null" ->
                if (token.isNullOrBlank()) ApiException(429, "${nom(base)} refuse sans explication (quota GPU gratuit probablement épuisé)")
                else ApiException(429, HfImage.diagnosticRefus(token))
            else -> ApiException(500, "${nom(base)} : ${detail.take(220)}")
        }
    }

    /** Adresse du fichier décrit par une sortie (FileData, chemin ou lien) ; null si ce n'est pas un fichier. */
    fun url(base: String, v: Any?): String? = when (v) {
        is JSONObject -> v.optString("url").takeIf { it.startsWith("http") }
            ?: v.optString("path").takeIf { it.isNotBlank() }?.let { "$base/gradio_api/file=$it" }
            ?: v.optJSONObject("video")?.let { url(base, it) }
        is String -> when {
            v.startsWith("http") -> v
            v.startsWith("/") -> "$base/gradio_api/file=$v"
            else -> null
        }
        else -> null
    }

    /** Octets d'un fichier produit par le Space. */
    fun telecharger(url: String, token: String?): ByteArray =
        http.newCall(req(url, token).build()).execute().use { r ->
            if (!r.isSuccessful) throw ApiException(r.code, "téléchargement du résultat refusé (${r.code})")
            r.body?.bytes()?.takeIf { it.size > 1_000 } ?: throw ApiException(0, "résultat vide")
        }

    /** Nom lisible d'un Space d'après son adresse. */
    internal fun nom(base: String): String = when {
        "ace-step" in base -> "ACE-Step (musique)"
        "seed-vc" in base -> "Seed-VC (ta voix)"
        "separator" in base || "separation" in base -> "séparation voix / musique"
        "s2v" in base -> "Wan S2V (parole)"
        else -> base.removePrefix("https://").substringBefore(".hf.space")
    }
}
