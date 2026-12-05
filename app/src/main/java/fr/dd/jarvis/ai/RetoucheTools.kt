package fr.dd.jarvis.ai

import fr.dd.jarvis.JarvisApp
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Outils « retouche vidéo » : recréer TA vidéo à l'identique avec seulement les changements demandés. */
class RetoucheTools(private val app: JarvisApp) {
    companion object {
        private val KEYWORDS = Regex("(?i)retouch|recr[ée]e|refai[st]|m[êe]me vid[ée]o|[àa] l'identique|cette vid[ée]o|la vid[ée]o|barbe|robe|tenue")
        fun concerned(t: String) = KEYWORDS.containsMatchIn(t)
        val NAMES = setOf("video_retoucher", "video_retouche_suivi")
        private val VIDEOS = setOf("mp4", "mov", "webm", "3gp", "mkv", "m4v")
    }

    private fun prop(d: String) = JSONObject().put("type", "string").put("description", d)
    private fun tool(name: String, desc: String, props: Map<String, JSONObject>, required: List<String> = emptyList()): JSONObject {
        val p = JSONObject(); props.forEach { (k, v) -> p.put(k, v) }
        return JSONObject().put("type", "function").put("function", JSONObject().put("name", name).put("description", desc)
            .put("parameters", JSONObject().put("type", "object").put("properties", p).put("required", JSONArray(required))))
    }

    val schema: List<JSONObject> = listOf(
        tool("video_retoucher", "RECRÉE une vidéo EXISTANTE de l'utilisateur presque à l'identique (mêmes mouvements, même cadrage, même son) avec SEULEMENT " +
            "les changements d'apparence demandés : retirer une barbe, changer une tenue, mettre une robe, changer une couleur de cheveux… " +
            "À utiliser quand il donne une vidéo et dit « recrée-la / refais-la / même vidéo mais… ». Pas pour créer une nouvelle vidéo (tiktok_video).",
            mapOf("modification" to prop("Ce qu'il faut changer, avec ses mots exacts (sa phrase complète)."),
                "source" to prop("La vidéo : nom de la pièce jointe, « derniere » (dernière vidéo de JARVIS), ou chemin sur le téléphone. Vide = la dernière vidéo jointe à la conversation.")),
            listOf("modification")),
        tool("video_retouche_suivi", "Retouche de vidéo en cours : etat (où en est-elle), annuler, ou reprendre (continue après un quota épuisé, sans refaire ce qui est fait).",
            mapOf("action" to prop("etat | annuler | reprendre")), listOf("action"))
    )

    /** La vidéo à retoucher : celle nommée, sinon la dernière vidéo jointe à la conversation. */
    fun video(source: String): File? {
        val s = source.trim()
        if (s.isNotBlank()) {
            val nom = if (s.lowercase() in setOf("derniere", "dernière", "dernier", "last")) "dernieres_videos:1" else s
            Montage.resoudreSources(app, nom, File(app.cacheDir, "retouche_sources")).firstOrNull { !it.second }?.first?.let { return it }
        }
        // La dernière vidéo jointe à la conversation (dans les dernières 24 h : pas une vieille pièce jointe oubliée).
        return DocumentStore.piecesJointes(app).firstOrNull { it.extension.lowercase() in VIDEOS && System.currentTimeMillis() - it.lastModified() < 24 * 3_600_000L }
    }

    fun execute(name: String, a: JSONObject): ToolResult = ToolResult(when (name) {
        "video_retoucher" -> Retouche.lancer(app, video(a.optString("source")), a.optString("modification").trim())
        "video_retouche_suivi" -> when (a.optString("action").trim().lowercase()) {
            "annuler" -> Retouche.annuler()
            "reprendre" -> Retouche.lancer(app, null, "", reprendre = true)
            else -> Retouche.etat()
        }
        else -> "Outil inconnu : $name"
    })
}
