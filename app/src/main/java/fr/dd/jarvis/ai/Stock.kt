package fr.dd.jarvis.ai

import fr.dd.jarvis.JarvisApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Plans vidéo libres de droits et GRATUITS pour les montages : Pexels (200 recherches/heure, 20 000/mois) puis Pixabay
 * (100 recherches/minute). Clés gratuites à créer sur pexels.com/api et pixabay.com/api/docs. Les auteurs sont crédités
 * dans la note du montage, comme le demandent les deux services.
 */
object Stock {
    data class Clip(val id: String, val url: String, val source: String, val auteur: String, val page: String, val dureeS: Int)

    private val http = OkHttpClient.Builder().connectTimeout(12, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()

    fun disponible(app: JarvisApp) = clesPexels(app).isNotEmpty() || clesPixabay(app).isNotEmpty()

    /** Toutes les clés (principale d'abord, puis les supplémentaires), sans celles mises de côté (limite atteinte, refusée). */
    fun clesPexels(app: JarvisApp) = cles(listOf(app.store.pexelsKey.value) + app.store.pexelsKeysSupp.toList())
    fun clesPixabay(app: JarvisApp) = cles(listOf(app.store.pixabayKey.value) + app.store.pixabayKeysSupp.toList())
    private val pauses = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private fun cles(l: List<String>) = l.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        .let { tous -> tous.filter { (pauses[it] ?: 0L) <= System.currentTimeMillis() }.ifEmpty { tous } }

    /**
     * Requête avec chaque clé tour à tour : limite atteinte (429) → la clé est mise de côté 1 h (Pexels : 200 recherches
     * par heure) ou 1 min (Pixabay : 100 par minute) et la suivante prend le relais ; clé refusée (401 / 403) → 24 h.
     */
    internal fun avecCles(cles: List<String>, pixabay: Boolean, appel: (String) -> Pair<Int, JSONObject?>): JSONObject? {
        for (c in cles) {
            val (code, j) = appel(c)
            when {
                code in 200..299 -> return j
                code == 429 -> pauses[c] = System.currentTimeMillis() + if (pixabay) 60_000L else 3_600_000L
                code == 401 || code == 403 || (pixabay && code == 400 && j == null) -> pauses[c] = System.currentTimeMillis() + 86_400_000L
                else -> return null   // panne du service : inutile d'user les autres clés
            }
        }
        return null
    }

    private val VIDES = setOf("a", "an", "the", "of", "in", "on", "with", "and", "at", "to", "for", "by", "from", "shot", "camera", "close", "up",
        "cinematic", "realistic", "lighting", "light", "style", "scene", "view", "angle", "different", "slow", "motion", "vertical", "frame")

    private val VIDES_FR = setOf("les", "des", "une", "dans", "avec", "pour", "sur", "par", "aux", "son", "ses", "leur", "leurs", "est", "sont", "qui", "que",
        "niche", "compte", "video", "vidéo", "tiktok", "lien", "direct", "mon", "ma", "mes", "ton", "ta", "tes", "du", "de", "la", "le", "et", "en")

    /** Mots-clés français d'un sujet (« niche du compte : patriotisme, hommage aux forces vives ») pour une recherche en français. */
    fun motsClesFr(sujet: String, max: Int = 3): List<String> = sujet.lowercase().split(Regex("[^\\p{L}0-9]+"))
        .filter { it.length > 3 && it !in VIDES_FR }.distinct().take(max)

    private fun sansAccents(t: String) = java.text.Normalizer.normalize(t.lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")

    /**
     * Le plan trouvé montre-t-il ce qu'on cherche ? Ses étiquettes (Pixabay) ou son adresse descriptive (Pexels) doivent
     * contenir au moins un mot de la recherche : « phoenix fire » ne donne plus un rouge à lèvres.
     */
    internal fun pertinent(requete: String, descripteur: String): Boolean {
        val d = sansAccents(descripteur)
        if (d.none { it.isLetter() }) return true
        val mots = sansAccents(requete).split(Regex("[^a-z0-9]+")).filter { it.length >= 3 && it !in VIDES && it !in VIDES_FR }
        if (mots.isEmpty()) return true
        return mots.any { m -> d.contains(m.take(5)) }
    }

    /** Équivalences anglais / français des étiquettes (« french » ↔ « france »). */
    private fun racine(m: String) = when (m) { "french" -> "france"; "francais", "francaise" -> "france"; else -> m }

    /**
     * Version exigeante pour les IMAGES de secours : le sujet principal (premier mot significatif) doit être dans les
     * étiquettes, ou au moins deux mots de la recherche. « phoenix fire » ne donne plus une femme aux cheveux de feu.
     */
    internal fun pertinentStrict(requete: String, descripteur: String): Boolean {
        val d = sansAccents(descripteur).split(Regex("[^a-z0-9]+")).filter { it.length >= 3 }.map { racine(it).take(5) }.toSet()
        if (d.isEmpty()) return false
        val mots = sansAccents(requete).split(Regex("[^a-z0-9]+")).filter { it.length >= 3 && it !in VIDES && it !in VIDES_FR }.map { racine(it).take(5) }.distinct()
        if (mots.isEmpty()) return false
        val trouves = mots.count { it in d }
        return mots.first() in d || trouves >= 2
    }

    /** Mots-clés de recherche tirés d'un prompt de plan (en anglais) quand le scénario n'en donne pas. */
    fun motsCles(visuel: String, max: Int = 4): String = visuel.lowercase().replace(Regex("[^a-z0-9 ]"), " ").split(' ')
        .filter { it.length > 2 && it !in VIDES }.distinct().take(max).joinToString(" ")

    /** Fichier Pexels le plus adapté : mp4, bonne orientation, hauteur proche de 1280 (vertical) ou de 720 (horizontal). */
    internal fun choisirPexels(v: JSONObject, vertical: Boolean): String? {
        val fichiers = v.optJSONArray("video_files") ?: return null
        val cible = if (vertical) 1280 else 720
        return (0 until fichiers.length()).mapNotNull { fichiers.optJSONObject(it) }
            .filter { it.optString("file_type") == "video/mp4" && it.optInt("width") > 0 && it.optString("link").startsWith("https://") }
            .filter { f -> if (vertical) f.optInt("height") >= f.optInt("width") else f.optInt("width") >= f.optInt("height") }
            .filter { f -> minOf(f.optInt("width"), f.optInt("height")) in 480..1440 }
            .minByOrNull { f -> kotlin.math.abs(maxOf(f.optInt("width"), f.optInt("height")) - cible) }?.optString("link")
    }

    /** Fichier Pixabay : « medium » (≈ 1280 px), sinon « small », sinon « large ». */
    internal fun choisirPixabay(h: JSONObject): String? {
        val v = h.optJSONObject("videos") ?: return null
        return listOf("medium", "small", "large").firstNotNullOfOrNull { k -> v.optJSONObject(k)?.optString("url")?.takeIf { it.startsWith("https://") } }
    }

    /** Code HTTP et réponse JSON (null si erreur). */
    private fun lire(url: String, entete: Pair<String, String>? = null): Pair<Int, JSONObject?> = runCatching {
        val b = Request.Builder().url(url)
        if (entete != null) b.header(entete.first, entete.second)
        http.newCall(b.build()).execute().use { r -> r.code to (if (r.isSuccessful) JSONObject(r.body?.string().orEmpty()) else null) }
    }.getOrDefault(0 to null)

    /** Premier plan libre de droits pour [requete] (anglais), pas encore utilisé dans ce montage ([pris]). */
    /** [strict] : le sujet principal doit être dans les étiquettes (TikTok : plus de plan sans rapport). */
    suspend fun chercher(app: JarvisApp, requete: String, vertical: Boolean, pris: MutableSet<String>, francais: Boolean = false, strict: Boolean = false): Clip? = withContext(Dispatchers.IO) {
        val ok = { q: String, desc: String -> if (strict) pertinentStrict(q, desc) else pertinent(q, desc) }
        val q = java.net.URLEncoder.encode(requete.trim().ifBlank { return@withContext null }, "UTF-8")
        val pexels = clesPexels(app)
        if (pexels.isNotEmpty()) {
            val j = avecCles(pexels, false) { cle -> lire("https://api.pexels.com/videos/search?query=$q&orientation=${if (vertical) "portrait" else "landscape"}&size=medium&per_page=15" +
                (if (francais) "&locale=fr-FR" else ""), "Authorization" to cle) }
            val vids = j?.optJSONArray("videos")
            if (vids != null) for (i in 0 until vids.length()) {
                val v = vids.optJSONObject(i) ?: continue
                val id = "pexels:" + v.optLong("id")
                if (id in pris || v.optInt("duration") < 3) continue
                val etiquettes = v.optJSONArray("tags")?.let { t -> (0 until t.length()).joinToString(" ") { t.optString(it) } }.orEmpty()
                if (!ok(requete, v.optString("url").substringAfter("/video/").replace('-', ' ') + " " + etiquettes)) continue
                val lien = choisirPexels(v, vertical) ?: continue
                pris += id
                return@withContext Clip(id, lien, "Pexels", v.optJSONObject("user")?.optString("name").orEmpty(), v.optString("url"), v.optInt("duration"))
            }
        }
        val pixabay = clesPixabay(app)
        if (pixabay.isNotEmpty()) {
            val j = avecCles(pixabay, true) { cle -> lire("https://pixabay.com/api/videos/?key=${java.net.URLEncoder.encode(cle, "UTF-8")}&q=$q&per_page=20&safesearch=true" + (if (francais) "&lang=fr" else "")) }
            val hits = j?.optJSONArray("hits")
            if (hits != null) for (i in 0 until hits.length()) {
                val h = hits.optJSONObject(i) ?: continue
                val id = "pixabay:" + h.optLong("id")
                if (id in pris || h.optInt("duration") < 3) continue
                if (!ok(requete, h.optString("tags") + " " + h.optString("pageURL").substringAfter("/videos/").replace('-', ' '))) continue
                val lien = choisirPixabay(h) ?: continue
                pris += id
                return@withContext Clip(id, lien, "Pixabay", h.optString("user"), h.optString("pageURL"), h.optInt("duration"))
            }
        }
        null
    }

    /** Image Pixabay la plus grande disponible (« largeImageURL », 1280 px), sinon l'aperçu « webformatURL ». */
    internal fun imagePixabay(h: JSONObject): String? =
        listOf("largeImageURL", "webformatURL").firstNotNullOfOrNull { k -> h.optString(k).takeIf { it.startsWith("https://") } }

    /** Photo Pexels en grand (« large2x », ≈ 1 880 px), sinon « large » ou l'original. */
    internal fun imagePexels(p: JSONObject): String? = p.optJSONObject("src")?.let { s ->
        listOf("large2x", "large", "original").firstNotNullOfOrNull { k -> s.optString(k).takeIf { it.startsWith("https://") } }
    }

    /**
     * Photo ou illustration libre de droits pour [requete] (anglais, ou français si [francais]) : le secours des images
     * générées quand l'IA d'images n'a plus de quota. Pexels puis Pixabay, orientation voulue, jamais deux fois la même.
     */
    /** [illustration] : un symbole (phénix, allégorie) → illustrations ; sinon des photos. Jamais de vecteurs (fond transparent = noir). */
    suspend fun chercherImage(app: JarvisApp, requete: String, vertical: Boolean, pris: MutableSet<String>, francais: Boolean = false,
                              illustration: Boolean = false, exige: Regex? = null): Clip? = withContext(Dispatchers.IO) {
        val q = java.net.URLEncoder.encode(requete.trim().ifBlank { return@withContext null }, "UTF-8")
        val pexels = clesPexels(app)
        if (pexels.isNotEmpty()) {
            val j = avecCles(pexels, false) { cle -> lire("https://api.pexels.com/v1/search?query=$q&orientation=${if (vertical) "portrait" else "landscape"}&per_page=15" +
                (if (francais) "&locale=fr-FR" else ""), "Authorization" to cle) }
            val photos = j?.optJSONArray("photos")
            if (photos != null) for (i in 0 until photos.length()) {
                val p = photos.optJSONObject(i) ?: continue
                val id = "pexels-img:" + p.optLong("id")
                if (id in pris) continue
                val descP = p.optString("alt") + " " + p.optString("url").substringAfter("/photo/").replace('-', ' ')
                if (!pertinentStrict(requete, descP) || (exige != null && !exige.containsMatchIn(descP))) continue
                val lien = imagePexels(p) ?: continue
                pris += id
                return@withContext Clip(id, lien, "Pexels", p.optString("photographer"), p.optString("url"), 0)
            }
        }
        val pixabay = clesPixabay(app)
        if (pixabay.isNotEmpty()) {
            val j = avecCles(pixabay, true) { cle -> lire("https://pixabay.com/api/?key=${java.net.URLEncoder.encode(cle, "UTF-8")}&q=$q&image_type=${if (illustration) "illustration" else "photo"}" +
                "&orientation=${if (vertical) "vertical" else "horizontal"}" +
                "&per_page=30&safesearch=true&order=popular" + (if (francais) "&lang=fr" else "")) }
            val hits = j?.optJSONArray("hits")
            if (hits != null) for (i in 0 until hits.length()) {
                val h = hits.optJSONObject(i) ?: continue
                val id = "pixabay-img:" + h.optLong("id")
                if (id in pris) continue
                if (h.optString("type").contains("vector", ignoreCase = true)) continue
                val descH = h.optString("tags") + " " + h.optString("pageURL").substringAfter(".com/").replace('-', ' ').replace('/', ' ')
                if (!pertinentStrict(requete, descH) || (exige != null && !exige.containsMatchIn(descH))) continue
                val lien = imagePixabay(h) ?: continue
                pris += id
                return@withContext Clip(id, lien, "Pixabay", h.optString("user"), h.optString("pageURL"), 0)
            }
        }
        null
    }

    /** Télécharge le plan (40 Mo au plus) ; null en cas d'échec. */
    suspend fun telecharger(clip: Clip, dest: File): File? = withContext(Dispatchers.IO) {
        runCatching {
            http.newCall(Request.Builder().url(clip.url).build()).execute().use { r ->
                val corps = r.body ?: return@use null
                if (!r.isSuccessful || corps.contentLength() > 40L * 1024 * 1024) return@use null
                dest.outputStream().use { out -> corps.byteStream().copyTo(out) }
                dest.takeIf { it.length() > 10_000 }
            }
        }.getOrNull()
    }
}
