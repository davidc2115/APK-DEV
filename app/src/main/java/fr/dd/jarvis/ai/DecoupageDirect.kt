package fr.dd.jarvis.ai

import fr.dd.jarvis.JarvisApp

/**
 * TON DÉCOUPAGE PLAN PAR PLAN reconnu dès son arrivée — collé dans le chat ou joint en fichier texte — et envoyé tel
 * quel au montage fidèle (chaque plan, dans l'ordre, avec sa durée). Avant, il passait par l'IA (ou Hermès), qui le
 * résumait en quelques lignes… ou écrivait l'appel de l'outil en texte au lieu de lancer la vidéo.
 */
object DecoupageDirect {
    private const val JOINTS = "Fichiers joints à cette conversation"
    private val TEXTES = setOf("txt", "md", "text", "markdown", "rtf", "doc", "docx", "odt", "pdf")

    /** Noms des fichiers joints au message (« Fichiers joints à cette conversation : « a.txt », « b.pdf ». »). */
    internal fun fichiersJoints(message: String): List<String> =
        Regex("$JOINTS : (.+?)\\. Utilise").find(message)?.groupValues?.get(1)
            ?.let { l -> Regex("« ([^»]+) »").findAll(l).map { it.groupValues[1].trim() }.toList() }.orEmpty()

    /** Les mots de l'utilisateur, sans la mention des fichiers joints ajoutée par le chat. */
    internal fun motsDe(message: String): String = message.substringBefore(JOINTS).trim()

    /** Ce qui précède le découpage (« crée cette vidéo : » …), vide s'il commence directement. */
    internal fun preambule(texte: String): String = texte.replace("\r", "").lines()
        .takeWhile { !Regex("(?iu)^\\s*(sc[èeé]ne|plan)\\s*\\d|^\\s*\\d+(?:[.,]\\d+)?\\s*(?:s|sec)?\\s*(?:à|a|-|–|—)\\s*\\d+(?:[.,]\\d+)?\\s*(?:s|sec|secondes?)\\b").containsMatchIn(it) }
        .joinToString("\n").trim()

    /** La phrase demande autre chose qu'une vidéo (améliorer, analyser, traduire, garder le texte…). */
    internal fun autreDemande(mots: String): Boolean = Regex("\\b(ameliore[rsz]?|corrige[rsz]?|analyse[rsz]?|tradui[st]|traduire|reecri[st]|reecrire|reformule[rsz]?|" +
        "explique[rsz]?|resume[rsz]?|critique[rsz]?|avis|penses|optimise[rsz]?|redige[rsz]?|relis|relire|verifie[rsz]?|enregistre[rsz]?|sauvegarde[rsz]?|" +
        "envoie[rsz]?|partage[rsz]?|imprime[rsz]?|script seul|juste le texte)\\b").containsMatchIn(fr.dd.jarvis.societe.core.normaliser(mots))

    /** Fichier joint : tes mots demandent bien une vidéo. */
    internal fun demandeVideo(mots: String): Boolean = Regex("\\b(videos?|clips?|montages?|tiktoks?|film|court metrage|anime[rsz]?|animation|" +
        "cree[rsz]?|creer|creation|fais|faire|genere[rsz]?|realise[rsz]?|lance[rsz]?|prompt)\\b").containsMatchIn(fr.dd.jarvis.societe.core.normaliser(mots))

    /** Le découpage du message (collé) ou d'un fichier texte joint ; null s'il n'y en a pas. */
    fun source(app: JarvisApp, message: String): String? {
        if (Histoire.decoupage(message) != null) return message
        for (nom in fichiersJoints(message)) {
            val f = DocumentStore.find(app, nom) ?: continue
            if (f.extension.lowercase() !in TEXTES) continue
            val t = runCatching { if (f.extension.lowercase() in setOf("txt", "md", "text", "markdown")) f.readText() else DocumentStore.extract(app, nom) }.getOrNull() ?: continue
            if (Histoire.decoupage(t) != null) return t
        }
        return null
    }

    /**
     * Le découpage à monter maintenant, ou null : collé, il suffit qu'aucune autre demande ne l'accompagne ; joint en
     * fichier, tes mots doivent demander la vidéo (« crée la vidéo avec ce prompt »).
     */
    fun aMonter(app: JarvisApp, message: String): String? {
        if (Histoire.decoupage(message) != null) return message.takeUnless { autreDemande(preambule(message)) }
        val mots = motsDe(message)
        if (fichiersJoints(message).isEmpty() || !demandeVideo(mots) || autreDemande(mots)) return null
        return source(app, message)
    }

    /** Titre du film : la première scène (« LA CUISINE : LE DÉBUT DES PROBLÈMES »), sinon la première ligne. */
    internal fun titre(decoupage: String): String = Histoire.decoupage(decoupage)?.firstOrNull()?.scene?.takeIf { it.isNotBlank() }
        ?: decoupage.lineSequence().map { it.trim() }.firstOrNull { it.isNotBlank() }.orEmpty().take(120)
}
