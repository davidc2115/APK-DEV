package fr.dd.jarvis.ai

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Pour que chaque vidéo soit UNIQUE et colle à TA demande :
 *  - la chaîne (niche, signature, bandeau, phénix) n'est imposée que si ta demande en parle ; sinon, seule ta demande compte ;
 *  - un format narratif différent à chaque vidéo (mini-histoire, POV, « et si… », quiz, bande-annonce…), jamais celui des
 *    dernières vidéos ;
 *  - l'historique des dernières vidéos (titres, textes à l'écran, débuts de voix off) est montré au scénariste comme
 *    INTERDIT, et un scénario qui les reprend est réécrit.
 */
object MontageCreatif {
    /**
     * Détecte si l'utilisateur a déjà fourni un découpage détaillé (scènes, plans, timings).
     * Dans ce cas on ne force PAS de format narratif aléatoire : on suit son brief.
     */
    fun estStructure(demande: String): Boolean {
        val t = sansAccents(demande)
        if (t.length < 180) return false
        val marqueurs = listOf(
            "scene", "scène", "plan ", "plan1", "plan 1", "duree", "durée",
            "0 a ", "0 à ", "0-", "secondes", "transition",
            "decor :", "décor :", "plan 1", "plan 2", "plan 3"
        )
        val hits = marqueurs.count { it in t }
        // Plusieurs scènes numérotées ou beaucoup de marqueurs de structure
        val scenesNumerotees = Regex("scene\\s*[0-9]+|scène\\s*[0-9]+|plan\\s*[0-9]+", RegexOption.IGNORE_CASE).findAll(demande).count()
        return hits >= 3 || scenesNumerotees >= 3
    }

    /** Formats narratifs : un par vidéo, tiré au hasard parmi ceux qui n'ont pas servi récemment. */
    val FORMATS = listOf(
        "mini-histoire avec un rebondissement final inattendu",
        "point de vue (POV) : le spectateur vit la scène à la première personne",
        "« Et si… » : une hypothèse surprenante explorée plan après plan",
        "compte à rebours (du n° 5 au n° 1) avec une révélation au n° 1",
        "lettre ou message adressé à quelqu'un, lu par la voix off",
        "face-à-face ou dialogue entre deux personnages",
        "légende ou conte raconté comme au coin du feu",
        "quiz : une question, des indices, la réponse à la fin",
        "avant / après : un contraste fort entre deux époques ou deux situations",
        "bande-annonce de film épique",
        "humour : une situation décalée et une chute drôle",
        "idée reçue démontée : « On croit que… mais en fait… »",
        "journal de bord du personnage, comme un vlog d'une autre époque",
        "défi lancé au spectateur",
        "secret ou anecdote méconnue révélée pas à pas",
    )

    private fun sansAccents(s: String) = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")

    private val EXPLICITE = Regex("ph[eé]nix|phoenix|ma niche|ma chaine|mon style|style de (ma|la) chaine|comme (mes|d'habitude|dhabitude)|habituel|ma signature")
    private val PATRIOTE = Regex("\\b(patrio\\w*|france|francais\\w*|tricolore|drapeau|marianne|republique|nation\\w*|pompiers?|agricult\\w*|paysans?|patrimoine|souverain\\w*)\\b")
    /** Mots de la niche trop vagues pour dire qu'une demande en parle (« forces de la nature », « symboles »…). */
    private val VAGUES = setOf("soutien", "forces", "vives", "defense", "symboles", "comme", "identite", "engage", "engagee", "enracine", "personnel")

    /**
     * Ta demande parle-t-elle de ta chaîne (phénix, niche, « mon style »…) ? Sinon, la chaîne n'est pas imposée : la vidéo
     * suit seulement ta demande, même si elle n'a rien à voir avec ta niche.
     */
    fun lieeALaChaine(demande: String, niche: String): Boolean {
        val t = sansAccents(demande)
        if (t.isBlank()) return true
        if (EXPLICITE.containsMatchIn(t)) return true
        val nicheSa = sansAccents(niche)
        if (PATRIOTE.containsMatchIn(t) && PATRIOTE.containsMatchIn(nicheSa)) return true
        val motsNiche = nicheSa.split(Regex("[^a-z0-9]+")).filter { it.length >= 6 && it !in VAGUES }.map { it.take(6) }.toSet()
        return t.split(Regex("[^a-z0-9]+")).any { it.length >= 6 && it.take(6) in motsNiche }
    }

    /** Format à suivre : au hasard parmi ceux qui n'ont pas servi dans les [recents] (les 4 derniers). */
    fun choisirFormat(recents: List<String>, hasard: kotlin.random.Random = kotlin.random.Random.Default): String {
        val evites = recents.takeLast(4).toSet()
        return FORMATS.filter { it !in evites }.ifEmpty { FORMATS }.random(hasard)
    }

    // ------------------------------------------------------------------ historique des dernières vidéos

    data class Trace(val titre: String, val format: String, val textes: List<String>, val voix: String, val bandeau: String, val legende: String)

    private fun fichier(ctx: Context) = File(ctx.filesDir, "montages_historique.json")

    @Synchronized
    fun historique(ctx: Context): List<Trace> = runCatching {
        val a = JSONArray(fichier(ctx).takeIf { it.isFile }?.readText() ?: "[]")
        (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { o ->
            Trace(o.optString("titre"), o.optString("format"), o.optJSONArray("textes")?.let { t -> (0 until t.length()).map { t.optString(it) } }.orEmpty(),
                o.optString("voix"), o.optString("bandeau"), o.optString("legende"))
        }
    }.getOrDefault(emptyList())

    @Synchronized
    fun memoriser(ctx: Context, t: Trace) {
        runCatching {
            val l = (historique(ctx) + t).takeLast(12)
            fichier(ctx).writeText(JSONArray().apply {
                l.forEach { x -> put(JSONObject().put("titre", x.titre).put("format", x.format).put("textes", JSONArray(x.textes)).put("voix", x.voix.take(220))
                    .put("bandeau", x.bandeau).put("legende", x.legende.take(160))) }
            }.toString())
        }
    }

    /** Ce que le scénariste ne doit PAS reprendre (les 6 dernières vidéos). */
    fun consigneHistorique(traces: List<Trace>): String {
        val l = traces.takeLast(6).filter { it.titre.isNotBlank() || it.textes.isNotEmpty() }
        if (l.isEmpty()) return ""
        return "DÉJÀ UTILISÉ dans les dernières vidéos — INTERDIT de reprendre ces titres, accroches, textes à l'écran, débuts de voix off, " +
            "formules d'appel à l'action ou ce même angle (invente du NEUF) :\n" + l.joinToString("\n") { t ->
            "- « ${t.titre} » · textes : ${t.textes.filter { it.isNotBlank() }.joinToString(" / ") { it.take(40) }}" +
                (if (t.voix.isNotBlank()) " · voix : « ${t.voix.take(110)}… »" else "") + (if (t.bandeau.isNotBlank()) " · bandeau : ${t.bandeau}" else "")
        } + "\n"
    }

    internal fun normaliser(s: String) = sansAccents(s).replace(Regex("[^a-z0-9]+"), " ").trim()

    /** Textes à l'écran du nouveau scénario déjà vus dans l'historique (mot pour mot, accents et ponctuation ignorés). */
    fun repetitions(textes: List<String>, voix: String, traces: List<Trace>): List<String> {
        val deja = traces.flatMap { it.textes }.map { normaliser(it) }.filter { it.length >= 4 }.toSet()
        val debutsVoix = traces.map { normaliser(it.voix).split(' ').take(6).joinToString(" ") }.filter { it.split(' ').size >= 4 }.toSet()
        val repris = textes.filter { normaliser(it).length >= 4 && normaliser(it) in deja }.toMutableList()
        val debut = normaliser(voix).split(' ').take(6).joinToString(" ")
        if (debut in debutsVoix) repris += "voix off : « ${voix.take(60)}… »"
        return repris.distinct()
    }

    /** Scénario trop proche des vidéos précédentes : au moins 2 textes repris, ou l'accroche (1er texte), ou le début de la voix. */
    fun tropRepetitif(textes: List<String>, voix: String, traces: List<Trace>): Boolean {
        val r = repetitions(textes, voix, traces)
        val premier = textes.firstOrNull { it.isNotBlank() }?.let { normaliser(it) }
        return r.size >= 2 || (premier != null && r.any { normaliser(it) == premier }) || r.any { it.startsWith("voix off") }
    }
}
