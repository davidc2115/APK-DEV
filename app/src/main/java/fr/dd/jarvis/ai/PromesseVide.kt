package fr.dd.jarvis.ai

/**
 * PROMESSE VIDE : l'IA (ou Hermès) répond « C'est parti, je génère les plans… le résultat arrive dans un instant » sans
 * avoir appelé l'outil — aucune création n'est en cours, aucune notification, rien n'arrive. JARVIS le signale au lieu
 * de laisser attendre.
 */
object PromesseVide {
    const val AVERTISSEMENT = "⚠️ Attention : rien n'a réellement été lancé (aucun montage, épisode ou chanson en cours, donc aucune notification). " +
        "Redis ta demande — par exemple « épisode suivant » pour ta série — et vérifie la notification de suivi."

    private val ANNONCE = Regex("\\b(c est parti|je (genere|lance|monte|cree|prepare|assemble|dessine|compose|realise)|je m en occupe|" +
        "en cours de (creation|generation|montage|preparation)|en arriere plan|arrive(ra)? (dans un instant|bientot|d ici|sous peu|dans quelques minutes)|" +
        "le resultat arrive|tu (le |la )?recevras)\\b")
    private val OBJET = Regex("\\b(videos?|episodes?|montages?|clips?|chansons?|plans|tiktoks?|series?|retouche)\\b")

    /** La réponse annonce une création en cours alors qu'aucune n'est lancée ([enCours] faux). */
    fun detectee(reponse: String, enCours: Boolean): Boolean {
        if (enCours || reponse.length > 1500) return false
        val n = fr.dd.jarvis.societe.core.normaliser(reponse)
        // Un lien vers un résultat déjà là, ou une erreur : ce n'est pas une promesse.
        if (Regex("jarvis-video-ia:|jarvis-file:|❌").containsMatchIn(reponse)) return false
        return ANNONCE.containsMatchIn(n) && OBJET.containsMatchIn(n)
    }
}
