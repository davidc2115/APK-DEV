package fr.dd.jarvis.ai

import fr.dd.jarvis.JarvisApp
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Outils « chanson avec ma voix » : créer une chanson, gérer ta voix enregistrée, suivre / annuler / reprendre. */
class ChansonTools(private val app: JarvisApp) {
    companion object {
        private val KEYWORDS = Regex("(?i)chanson|chant(e|er|é|es)?\\b|ma (propre )?voix|mon timbre|\\bslam\\b|\\brap\\b|\\btube\\b|couplet|refrain")
        fun concerned(t: String) = KEYWORDS.containsMatchIn(t)
        val NAMES = setOf("chanson_creer", "chanson_voix", "chanson_suivi")
    }

    private fun prop(d: String) = JSONObject().put("type", "string").put("description", d)
    private fun tool(name: String, desc: String, props: Map<String, JSONObject>, required: List<String> = emptyList()): JSONObject {
        val p = JSONObject(); props.forEach { (k, v) -> p.put(k, v) }
        return JSONObject().put("type", "function").put("function", JSONObject().put("name", name).put("description", desc)
            .put("parameters", JSONObject().put("type", "object").put("properties", p).put("required", JSONArray(required))))
    }

    val schema: List<JSONObject> = listOf(
        tool("chanson_creer", "CRÉE une chanson ORIGINALE chantée avec la VOIX DE L'UTILISATEUR (sa voix enregistrée dans JARVIS) : paroles, musique " +
            "dans le style demandé, puis la voix du chanteur remplacée par la sienne. Utilise-le dès qu'il demande une chanson « avec ma voix » / « que je chante ». " +
            "Ne réponds JAMAIS par des paroles écrites à la place : appelle l'outil.",
            mapOf("demande" to prop("Sa phrase exacte, complète (thème, style, ambiance, paroles éventuelles)."),
                "theme" to prop("Thème ou sujet de la chanson (optionnel)."),
                "style" to prop("Style musical demandé : genre, ambiance, instruments, tempo (optionnel)."),
                "paroles" to prop("SES paroles s'il les donne, mot pour mot (optionnel)."),
                "duree" to prop("Durée en secondes, 30 à 180 (60 par défaut)."),
                "voix" to prop("auto | masculine | feminine : registre chanté (auto = d'après sa voix).")), listOf("demande")),
        tool("chanson_voix", "Voix de l'utilisateur pour ses chansons : etat (enregistrée ? durée), enregistrer (ouvre l'écran d'enregistrement au micro), " +
            "importer (depuis une note vocale, un fichier audio ou une vidéo joints à la conversation ou du téléphone), supprimer.",
            mapOf("action" to prop("etat | enregistrer | importer | supprimer"),
                "fichier" to prop("importer : nom de la pièce jointe ou chemin du fichier audio / vidéo.")), listOf("action")),
        tool("chanson_suivi", "Chanson en préparation : etat (où en est-elle), annuler, ou reprendre (repose sa voix sur la dernière chanson, par exemple après un quota épuisé ou une nouvelle voix enregistrée).",
            mapOf("action" to prop("etat | annuler | reprendre")), listOf("action"))
    )

    fun execute(name: String, a: JSONObject): ToolResult = ToolResult(when (name) {
        "chanson_creer" -> {
            val demande = a.optString("demande").trim()
            val duree = a.optString("duree").trim().toIntOrNull() ?: Chanson.dureeDans(demande) ?: 60
            Chanson.lancer(app, Chanson.Demande(demande = demande.ifBlank { a.optString("theme") }, theme = a.optString("theme").trim(), style = a.optString("style").trim(),
                paroles = a.optString("paroles").trim(), dureeS = duree.coerceIn(30, 180), voixChantee = a.optString("voix").trim()))
        }
        "chanson_voix" -> when (a.optString("action").trim().lowercase()) {
            "enregistrer" -> "🎤 [Ouvre l'écran « Ma voix »](jarvis://ecran/ma_voix) puis touche « Enregistrer » : parle ou chante 15 à 25 s, près du micro, dans un endroit calme. " +
                "Tu peux aussi m'envoyer une note vocale ou une vidéo où tu chantes et me dire « c'est ma voix »."
            "importer" -> {
                val nom = a.optString("fichier").trim()
                val f = DocumentStore.find(app, nom) ?: runCatching { File(Stockage.racine(), nom.trim('/')).takeIf { it.isFile && it.canRead() } }.getOrNull()
                    ?: DocumentStore.piecesJointes(app).filter { it.extension.lowercase() in setOf("mp3", "m4a", "aac", "wav", "ogg", "opus", "flac", "mp4", "mov", "3gp", "webm", "amr") }
                        .maxByOrNull { it.lastModified() }?.takeIf { nom.isBlank() }
                if (f == null) "❌ Fichier « $nom » introuvable : joins ta note vocale ou ta vidéo à la conversation (bouton +), puis redis « c'est ma voix »."
                else Chanson.importerVoix(app, f)
            }
            "supprimer" -> { Chanson.voix(app).delete(); "🗑️ Ta voix enregistrée est supprimée." }
            else -> Chanson.dureeVoix(app)?.let { "🎤 Ta voix est enregistrée ($it s). [Écouter ou refaire](jarvis://ecran/ma_voix)" }
                ?: "Pas encore de voix enregistrée : [enregistre-la ici](jarvis://ecran/ma_voix)."
        }
        "chanson_suivi" -> when (a.optString("action").trim().lowercase()) {
            "annuler" -> Chanson.annuler()
            "reprendre" -> Chanson.lancer(app, Chanson.Demande(""), reprendre = true)
            else -> Chanson.etat()
        }
        else -> "Outil inconnu : $name"
    })
}
