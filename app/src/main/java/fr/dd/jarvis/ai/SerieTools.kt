package fr.dd.jarvis.ai

import fr.dd.jarvis.JarvisApp
import org.json.JSONArray
import org.json.JSONObject

/** Outils « séries » (façon fruit story) : bible et méta-prompt, épisodes, distribution verrouillée jusqu'au final. */
class SerieTools(private val app: JarvisApp) {
    companion object {
        private val KEYWORDS = Regex("(?i)\\bs[ée]ries?\\b|fruits? ?stor|\\bsaga\\b|feuilleton|[ée]pisode|m[ée]ta[- ]?prompt|\\bbible\\b")
        fun concerned(t: String) = KEYWORDS.containsMatchIn(t)
        val NAMES = setOf("serie_creer", "serie_episode", "serie_personnage", "serie_suivi")
    }

    private fun prop(d: String) = JSONObject().put("type", "string").put("description", d)
    private fun tool(name: String, desc: String, props: Map<String, JSONObject>, required: List<String> = emptyList()): JSONObject {
        val p = JSONObject(); props.forEach { (k, v) -> p.put(k, v) }
        return JSONObject().put("type", "function").put("function", JSONObject().put("name", name).put("description", desc)
            .put("parameters", JSONObject().put("type", "object").put("properties", p).put("required", JSONArray(required))))
    }

    val schema: List<JSONObject> = listOf(
        tool("serie_creer", "CRÉE une SÉRIE vidéo en épisodes façon « fruit story » (format court en épisodes, émotion, cliffhangers ; personnages de la nature DEMANDÉE : humains, animaux, fruits, objets…) : " +
            "écrit sa BIBLE (méta-prompt fixe : style, lieux, apparence et voix de chaque personnage, arc des épisodes) et dessine la fiche de chaque personnage. " +
            "Une seule série à la fois : ses personnages restent verrouillés jusqu'au final.",
            mapOf("idee" to prop("Sa phrase exacte : idée, univers, personnages imposés, nombre d'épisodes, durée d'un épisode."),
                "reprendre" to prop("Personnages d'une série TERMINÉE à reprendre tels quels, noms séparés par des virgules (optionnel).")), listOf("idee")),
        tool("serie_episode", "Écrit et monte l'ÉPISODE SUIVANT de la série en cours (même distribution, mêmes décors, même style), ou le FINAL qui conclut l'histoire.",
            mapOf("consigne" to prop("Ce qu'il veut voir dans cet épisode, ses mots exacts (optionnel)."),
                "finale" to prop("oui : c'est le dernier épisode, il dénoue l'histoire.")), emptyList()),
        tool("serie_personnage", "AVANT le premier épisode seulement : change l'apparence d'un personnage de la série (son méta-prompt) et redessine sa fiche.",
            mapOf("nom" to prop("Nom du personnage."), "changement" to prop("Ce qu'il faut changer (tenue, couleur, accessoire…).")), listOf("nom")),
        tool("serie_suivi", "Série : etat (bible, épisodes, liens), refaire (remonte un épisode déjà écrit), abandonner (clôt la série sans final), supprimer (efface complètement une série).",
            mapOf("action" to prop("etat | refaire | abandonner | supprimer"), "numero" to prop("refaire : numéro de l'épisode (vide = le dernier)."),
                "titre" to prop("supprimer : titre de la série (vide = celle en cours, sinon la plus récente).")), listOf("action"))
    )

    fun execute(name: String, a: JSONObject): ToolResult = ToolResult(when (name) {
        "serie_creer" -> Serie.lancerCreation(app, a.optString("idee").trim(),
            a.optString("reprendre").split(',', ';', '/').map { it.trim() }.filter { it.isNotBlank() })
        "serie_episode" -> Serie.lancerEpisode(app, a.optString("consigne").trim(),
            finale = a.optString("finale").trim().lowercase() in setOf("oui", "true", "yes", "1"))
        "serie_personnage" -> Serie.lancerChangement(app, a.optString("nom").trim(), a.optString("changement").trim())
        "serie_suivi" -> when (a.optString("action").trim().lowercase()) {
            "refaire" -> Serie.refaireEpisode(app, a.optString("numero").trim().toIntOrNull())
            "abandonner" -> Serie.abandonner(app)
            "supprimer" -> Serie.designee(app, a.optString("titre"))?.let { Serie.supprimer(app, it.id) } ?: "Aucune série à supprimer."
            else -> Serie.etat(app)
        }
        else -> "Outil inconnu : $name"
    })
}
