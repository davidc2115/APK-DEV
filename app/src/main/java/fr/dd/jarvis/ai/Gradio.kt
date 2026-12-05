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

    /** Configuration du Space (composants et points d'appel), gardée 30 min. */
    fun config(base: String, token: String?): JSONObject {
        configs[base]?.let { (t, j) -> if (System.currentTimeMillis() - t < 30 * 60_000L) return j }
        http.newCall(req("$base/config", token).build()).execute().use { r ->
            val brut = r.body?.string().orEmpty()
            if (r.code == 401 || r.code == 403) throw ApiException(r.code, "jeton Hugging Face refusé")
            if (!r.isSuccessful) throw ApiException(r.code, "service ${nom(base)} indisponible (${r.code}) : il redémarre peut-être, réessaie dans quelques minutes")
            val j = runCatching { JSONObject(brut) }.getOrNull() ?: throw ApiException(0, "configuration illisible du service ${nom(base)}")
            configs[base] = System.currentTimeMillis() to j
            return j
        }
    }
    private val configs = ConcurrentHashMap<String, Pair<Long, JSONObject>>()

    /**
     * Données complètes d'un point d'appel pour la file d'attente : les valeurs de l'API ([data]) aux composants visibles,
     * null aux composants « state » (internes, absents de l'API). null si le point d'appel n'existe pas.
     */
    internal fun entreesFile(cfg: JSONObject, point: String, data: JSONArray): Triple<Int, Int?, JSONArray>? {
        val deps = cfg.optJSONArray("dependencies") ?: return null
        val dep = (0 until deps.length()).mapNotNull { deps.optJSONObject(it) }.firstOrNull { it.optString("api_name") == point } ?: return null
        val composants = cfg.optJSONArray("components")
        val types = HashMap<Int, String>()
        if (composants != null) for (i in 0 until composants.length()) composants.optJSONObject(i)?.let { types[it.optInt("id")] = it.optString("type") }
        val entrees = dep.optJSONArray("inputs") ?: JSONArray()
        val complet = JSONArray()
        var j = 0
        for (i in 0 until entrees.length()) complet.put(if (types[entrees.optInt(i)] == "state") JSONObject.NULL else data.opt(j++) ?: JSONObject.NULL)
        val declencheur = dep.optJSONArray("targets")?.optJSONArray(0)?.opt(0)?.let { (it as? Number)?.toInt() }
        return Triple(dep.optInt("id", deps.length()), declencheur, complet)
    }

    /**
     * Appel d'un point du Space par sa file d'attente (protocole de l'interface web), suivi jusqu'au bout ; renvoie les
     * sorties (tableau JSON). Contrairement à l'API « call », la file donne le VRAI motif d'un refus (quota GPU du compte,
     * aucun GPU libre, paramètre refusé…) : un compte n'est plus déclaré épuisé sur une supposition.
     * Quota épuisé : ApiException 429 ([HfJetons.avec] passe au compte suivant) ; aucun GPU libre : deux nouveaux essais.
     */
    /**
     * Résultat d'un appel : les sorties finales, et les fichiers vus pendant le calcul (un générateur comme ACE-Step
     * envoie la musique dans un message intermédiaire, puis une sortie finale qui ne la contient plus).
     */
    class Sortie(val data: JSONArray, val vus: List<String>) {
        /** Premier fichier son des sorties [indices] (y compris dans une mise à jour ou une liste), sinon ([vusPermis]) vu pendant le calcul. */
        fun son(base: String, indices: IntRange, vusPermis: Boolean = false): String? =
            indices.asSequence().flatMap { fichiers(base, data.opt(it)).asSequence() }.firstOrNull { estSon(it) }
                ?: if (vusPermis) vus.lastOrNull { estSon(it) } else null
    }

    /** Valeur initiale d'un champ texte de la page (par son libellé), ex. le « Status » du chargement du modèle ; vide sinon. */
    internal fun valeurInitiale(cfg: JSONObject, libelle: String): String {
        val c = cfg.optJSONArray("components") ?: return ""
        return (0 until c.length()).asSequence().mapNotNull { c.optJSONObject(it)?.optJSONObject("props") }
            .firstOrNull { it.optString("label") == libelle && it.opt("value") is String }?.optString("value").orEmpty()
    }

    /** Texte d'une sortie (texte simple, mise à jour {"value": "…"} ou différence d'un générateur) ; vide sinon. */
    internal fun texte(v: Any?): String = when (v) {
        is String -> v
        is JSONObject -> (v.opt("value") as? String).orEmpty()
        // Différence envoyée par un générateur : [["replace", [], "texte"]].
        is JSONArray -> (0 until v.length()).asSequence().mapNotNull { (v.opt(it) as? JSONArray)?.opt(2) as? String }.lastOrNull().orEmpty()
        else -> ""
    }

    /** Fichier son d'après son adresse (extension). */
    internal fun estSon(url: String) = Regex("(?i)\\.(mp3|wav|flac|m4a|ogg|opus|aac)(\\?|$)").containsMatchIn(url)

    /** Tous les fichiers décrits dans une valeur de sortie : FileData, mise à jour {"value": …}, liste de fichiers. */
    internal fun fichiers(base: String, v: Any?): List<String> = when (v) {
        is JSONObject -> {
            val direct = if (v.has("path") || v.optString("url").startsWith("http")) url(base, v) else null
            if (direct != null) listOf(direct)
            else v.keys().asSequence().toList().flatMap { k -> fichiers(base, v.opt(k)) }
        }
        is JSONArray -> (0 until v.length()).flatMap { fichiers(base, v.opt(it)) }
        else -> emptyList()
    }

    fun appeler(base: String, point: String, data: JSONArray, token: String?, attente: (String) -> Unit = {}): Sortie {
        var essai = 0
        while (true) {
            try { return appelerUneFois(base, point, data, token, attente) }
            catch (e: ApiException) {
                if (e.code != 503 || ++essai > 2) throw e
                attente("aucun GPU libre sur ${nom(base)}, nouvel essai dans 30 s")
                Thread.sleep(30_000)
            }
        }
    }

    private fun appelerUneFois(base: String, point: String, data: JSONArray, token: String?, attente: (String) -> Unit): Sortie {
        val cfg = config(base, token)
        val prefixe = cfg.optString("api_prefix").ifBlank { "/gradio_api" }
        val (fn, declencheur, complet) = entreesFile(cfg, point, data) ?: throw ApiException(0, "${nom(base)} : point d'appel « $point » introuvable (le service a changé)")
        val session = (1..11).map { "abcdefghijklmnopqrstuvwxyz0123456789".random() }.joinToString("")
        val corps = JSONObject().put("data", complet).put("fn_index", fn).put("trigger_id", declencheur ?: JSONObject.NULL)
            .put("session_hash", session).put("event_data", JSONObject.NULL).toString().toRequestBody("application/json".toMediaType())
        http.newCall(req("$base$prefixe/queue/join", token).post(corps).build()).execute().use { r ->
            val brut = r.body?.string().orEmpty()
            when {
                r.code == 401 || r.code == 403 -> throw ApiException(r.code, "jeton Hugging Face refusé")
                r.code == 429 || r.code == 503 -> throw ApiException(503, "file d'attente de ${nom(base)} pleine")
                !r.isSuccessful -> throw ApiException(r.code, "${nom(base)} refuse la demande (${r.code}) : ${brut.take(160)}")
            }
        }
        http.newCall(req("$base$prefixe/queue/data?session_hash=$session", token).build()).execute().use { r ->
            if (!r.isSuccessful) throw ApiException(r.code, "suivi refusé par ${nom(base)} (${r.code})")
            val lecteur = r.body?.charStream()?.buffered() ?: throw ApiException(0, "réponse vide de ${nom(base)}")
            val vus = LinkedHashSet<String>()
            while (true) {
                val ligne = lecteur.readLine() ?: break
                if (!ligne.startsWith("data:")) continue
                val m = runCatching { JSONObject(ligne.removePrefix("data:").trim()) }.getOrNull() ?: continue
                when (m.optString("msg")) {
                    "estimation" -> if (m.optInt("rank", 0) > 0) attente("file d'attente de ${nom(base)} : position ${m.optInt("rank") + 1}")
                    "process_starts" -> attente("${nom(base)} au travail")
                    "process_generating" -> vus += fichiers(base, m.optJSONObject("output")?.opt("data"))
                    "progress" -> m.optJSONArray("progress_data")?.optJSONObject(0)?.let { p ->
                        val n = p.optInt("index", -1); val t = p.optInt("length", 0)
                        if (n >= 0 && t > 0) attente("${nom(base)} : ${n + 1}/$t")
                    }
                    "process_completed" -> {
                        val sortie = m.optJSONObject("output") ?: JSONObject()
                        if (m.optBoolean("success")) return Sortie(sortie.optJSONArray("data") ?: JSONArray(), vus.toList())
                        throw classer(base, sortie.optString("error").takeIf { it != "null" }, sortie.optString("title").ifBlank { m.optString("title") })
                    }
                    "unexpected_error" -> throw classer(base, m.optString("message"), "")
                    "close_stream" -> break
                }
            }
        }
        throw ApiException(0, "${nom(base)} a coupé la connexion sans résultat (service surchargé ?)")
    }

    /**
     * Motif d'un refus → ApiException : 429 = quota GPU du compte (« 120s requested vs. 40s left », « runs limit »),
     * 503 = aucun GPU libre pour l'instant (à réessayer, le compte n'y est pour rien), 500 = autre erreur du service.
     */
    internal fun classer(base: String, erreur: String?, titre: String?): ApiException {
        val m = listOfNotNull(titre?.takeIf { it.isNotBlank() }, erreur?.takeIf { it.isNotBlank() }).distinct().joinToString(" : ")
            .replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()
        return when {
            Regex("(?i)quota|runs limit|exceeded your|requested vs").containsMatchIn(m) -> ApiException(429, "quota GPU gratuit épuisé pour ce compte sur ${nom(base)} (${m.take(200)})")
            Regex("(?i)no gpu (was |is )?available|gpu task aborted|queue is full|too many requests|try again later|retry later|overloaded").containsMatchIn(m) ->
                ApiException(503, "${nom(base)} : aucun GPU libre pour l'instant (${m.take(160)})")
            m.isBlank() -> ApiException(500, "${nom(base)} a échoué sans donner de raison")
            else -> ApiException(500, "${nom(base)} : ${m.take(240)}")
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
        "api-inference.modelscope" in base -> "ModelScope (Wan 2.2)"
        "ltx-2-3" in base -> "LTX-2.3 (Lightricks)"
        "ltx-video" in base -> "LTX Video Fast (Lightricks)"
        else -> base.removePrefix("https://").substringBefore(".hf.space")
    }
}
