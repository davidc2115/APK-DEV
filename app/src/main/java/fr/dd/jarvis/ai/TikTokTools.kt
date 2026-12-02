package fr.dd.jarvis.ai

import fr.dd.jarvis.JarvisApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Outils TikTok (compte personnel) : connexion, profil, vidéos + statistiques, conseils d'amélioration. */
class TikTokTools(private val app: JarvisApp, private val confirm: suspend (String, Boolean) -> Boolean) {

    companion object {
        // « vid[ée]o » seul (pas seulement avec « tiktok ») : generer_image mis à part, c'est le seul outil capable de
        // VRAIMENT générer une vidéo (tiktok_video) — sans ce mot-clé large, une demande du type « crée-moi une vidéo
        // sur X » (sans dire « tiktok ») ne proposait pas l'outil au modèle, qui répondait alors en inventant un faux
        // succès au lieu d'appeler quoi que ce soit.
        val KEYWORDS = Regex("tiktok|tik tok|vid[ée]o|montage|clip|reels?|shorts?|niches?|concurren\\w*|hashtags?|tendances?|brouillons? tiktok|id[ée]es? de (vid[ée]os?|contenus?)|heures? (pour |de )?(poster|publier|publication)|moments? pour (poster|publier)|personnages?|avatar|r[ée]cite|fais[- ](le |la )?(parler|dire)|courts?[- ]?m[ée]trages?", RegexOption.IGNORE_CASE)
        fun concerned(t: String) = KEYWORDS.containsMatchIn(t)
        /** « les paroles à l'écran », « paroles affichées », « paroles en sous-titres » : du texte affiché, pas une chanson. */
        private val PAROLES_ECRAN = Regex("(?i)paroles? (à|a|sur) l['’ ]?[ée]cran|paroles? affich[ée]e?s?|paroles? en sous[- ]?titres?|paroles? écrites?")

        /** Ta phrase demande-t-elle une chanson chantée (avec paroles) plutôt qu'une voix off ? « sans chanson » : non. */
        internal fun chansonDemandee(phrase: String): Boolean {
            val p = PAROLES_ECRAN.replace(phrase, " ")
            return Regex("(?i)chanson|paroles|chant[ée]e|qui chante|lyrics").containsMatchIn(p) &&
                !Regex("(?i)(sans|pas de|aucune) (chanson|paroles)").containsMatchIn(p)
        }

        /** Sous-titres (texte de la voix off à l'écran) seulement si ta phrase les demande ; « sans sous-titres » : non. */
        internal fun sousTitresDemandes(phrase: String): Boolean =
            (Regex("(?i)sous[- ]?titr|subtitles?|captions?").containsMatchIn(phrase) || PAROLES_ECRAN.containsMatchIn(phrase)) &&
                !Regex("(?i)(sans|pas de|aucuns?|retire[rsz]?|enl[eè]ve[rsz]?) (les |des )?(sous[- ]?titr|paroles)").containsMatchIn(phrase)
        /**
         * Texte À L'ÉCRAN (phrases-chocs des plans, bandeau) seulement si ta phrase le demande : « avec du texte », « texte à
         * l'écran », « des phrases chocs », « écris … sur la vidéo »… ; « sans texte » : non.
         */
        internal fun texteDemande(phrase: String): Boolean =
            Regex("(?i)textes? (à|a|sur) l['’ ]?[ée]cran|avec (du |le |les |des |un )?(textes?|titres?|phrases?[- ]chocs?|slogans?)|phrases?[- ]chocs?|" +
                "[ée]cri[st]?\\b[^.?!]{0,40}(sur|dans) (la|les) vid[ée]o|incrust|textes? affich|titres? (à|a|sur) l['’ ]?[ée]cran|mots? (à|a|sur) l['’ ]?[ée]cran|bandeau")
                .containsMatchIn(phrase) &&
                !Regex("(?i)(sans|pas de|aucuns?|retire[rsz]?|enl[eè]ve[rsz]?) (les |le |du |de )?(textes?|titres?|[ée]critures?|phrases?)").containsMatchIn(phrase)

        val NAMES = setOf("tiktok_connexion", "tiktok_deconnexion", "tiktok_profil", "tiktok_mes_videos", "tiktok_analyse", "tiktok_script", "tiktok_video", "video_montage",
            "tiktok_tendances", "tiktok_niche", "tiktok_concurrents", "tiktok_propositions", "tiktok_brouillon", "tiktok_auto",
            "tiktok_video_recuperer", "tiktok_video_analyser", "tiktok_video_recreer", "tiktok_video_reprendre", "tiktok_horaires", "tiktok_idees_concurrents",
            "personnage_creer", "personnage_chercher", "personnages_liste", "personnage_supprimer", "personnage_proposer", "personnage_choisir", "personnage_avatar", "video_etat")
    }

    private fun prop(d: String) = JSONObject().put("type", "string").put("description", d)
    private fun tool(name: String, desc: String, props: Map<String, JSONObject> = emptyMap(), req: List<String> = emptyList()): JSONObject {
        val p = JSONObject(); props.forEach { (k, v) -> p.put(k, v) }
        return JSONObject().put("type", "function").put("function", JSONObject().put("name", name).put("description", desc)
            .put("parameters", JSONObject().put("type", "object").put("properties", p).put("required", JSONArray(req))))
    }

    val schema: List<JSONObject> = listOf(
        tool("tiktok_connexion", "TikTok : ouvre dans le navigateur la page de connexion du compte TikTok personnel (une seule fois, ou si la connexion a expiré/été révoquée). Nécessite que la Clé client et le Secret client TikTok soient renseignés dans Réglages › Comptes › TikTok."),
        tool("tiktok_deconnexion", "TikTok : déconnecte le compte TikTok (efface les jetons enregistrés)."),
        tool("tiktok_profil", "TikTok : informations du compte connecté (nom, abonnés, nombre de vidéos, total de likes)."),
        tool("tiktok_mes_videos", "TikTok : liste les dernières vidéos du compte connecté avec leurs statistiques (vues, likes, commentaires, partages).",
            mapOf("nombre" to prop("Nombre de vidéos à récupérer, 1 à 20 (optionnel, défaut 15)."))),
        tool("tiktok_analyse", "TikTok : analyse l'ENSEMBLE des vidéos du compte (statistiques réelles : médianes, engagement, jours, heures, durées, hashtags) pour dire ce qui marche, ce qui ne marche pas et comment améliorer les vues/likes. Pour UNE vidéo précise, utilise plutôt tiktok_video_analyser (qui la regarde en entier) ; pour les concurrents, tiktok_concurrents ou tiktok_idees_concurrents ; pour les heures, tiktok_horaires.",
            mapOf(
                "nombre" to prop("Nombre de vidéos à analyser, 1 à 60 (optionnel, défaut 40)."),
                "video" to prop("Titre ou mot-clé d'UNE vidéo : l'analyse complète (la vidéo regardée en entier) est alors faite sur elle seule (optionnel).")
            )),
        tool("tiktok_script", "TikTok : écrit un script complet et prêt à tourner pour une nouvelle vidéo à partir d'un sujet (accroche, découpage de plans minuté, textes à l'écran, appel à l'action, légende + hashtags). S'appuie sur les statistiques des vidéos précédentes du compte si connecté, pour repérer ce qui marche déjà. Enregistre le script dans le coffre Obsidian (dossier « Scripts TikTok »).",
            mapOf(
                "sujet" to prop("Le sujet ou l'idée de la vidéo."),
                "duree" to prop("Durée visée en secondes (optionnel, ex. 30)."),
                "objectif" to prop("Ce que la vidéo doit privilégier : vues, abonnés, ventes, notoriété… (optionnel).")
            ), listOf("sujet")),
        tool("tiktok_video", "TikTok : APPELLE-LE DIRECTEMENT, sans jamais demander « voulez-vous que je lance… ? » (le montage se lance en arrière-plan et peut être annulé). « En lien avec ma niche » : le sujet est pris dans la niche enregistrée. « Avec Pixabay / Pexels / plans libres de droits » : plans = stock. Crée VRAIMENT une ou plusieurs vidéos TikTok montées (pas juste un script), d'une durée précise : plans générés par IA (fal.ai) et/ou vidéos et images existantes, texte incrusté, voix off, musique ou chanson avec paroles. Le montage tourne en arrière-plan (quelques minutes) et le résultat arrive dans le chat. Ne demande pas de précisions inutiles : valeurs par défaut raisonnables. VRAIE HISTOIRE / court-métrage d'animation avec ses personnages (scènes, dialogues, chacun sa voix) : remplis « histoire ».",
            mapOf(
                "sujet" to prop("Le sujet / ce que doit raconter la vidéo."),
                "script" to prop("Script déjà écrit à suivre (optionnel, ex. sortie de tiktok_script)."),
                "duree" to prop("Durée TOTALE de chaque vidéo en secondes (5 à 180, défaut 30). Le montage enchaîne autant de plans que nécessaire pour l'atteindre exactement."),
                "nombre" to prop("Nombre de vidéos différentes à créer (1 à 5, défaut 1) — chacune avec un angle différent."),
                "format" to prop("vertical (9:16, défaut) ou horizontal (16:9)."),
                "musique" to prop("« auto » (défaut : musique générée selon le sujet), « aucune », un style (ex. « lo-fi calme », « rock énergique »), ou un fichier existant (chemin du coffre, Music/…)."),
                "paroles" to prop("Pour une CHANSON avec paroles chantées : « auto » (paroles écrites par l'IA) ou le texte des paroles. Vide = musique instrumentale."),
                "voix_off" to prop("« auto » (défaut : narration écrite par l'IA et lue par la synthèse vocale), « aucune », ou le texte exact à dire."),
                "textes" to prop("« true » seulement si l'utilisateur DEMANDE du texte à l'écran (phrases-chocs) ; par défaut aucun texte n'est affiché."),
                "sources" to prop("Vidéos/images EXISTANTES à monter, séparées par « ; » : chemins ou dossiers du coffre (ex. « JARVIS/Images/Coloriage pompier »), fichiers du téléphone (« DCIM/Camera/xxx.mp4 »), « dernieres_videos:5 », « dernieres_images:8 », jarvis-video-ia:… Des plans IA complètent si la durée n'est pas atteinte."),
                "garder_son" to prop("« true » pour garder le son d'origine des vidéos existantes (mixé sous la musique/voix).")
            )),
        tool("video_montage", "Crée une ou plusieurs vidéos (montage) de durée précise, pour n'importe quel usage (souvenir, présentation, publicité, réseaux…) : enchaîne des plans IA et/ou des vidéos/images existantes jusqu'à la durée voulue, avec texte à l'écran, voix off, musique (générée ou fichier) ou chanson avec paroles chantées. Tourne en arrière-plan ; le résultat arrive dans le chat. Utilise-le pour toute demande de vidéo montée, de clip musical, ou de « montage de plusieurs vidéos ».",
            mapOf(
                "sujet" to prop("Le sujet / ce que doit raconter la vidéo."),
                "script" to prop("Script déjà écrit à suivre (optionnel, ex. sortie de tiktok_script)."),
                "duree" to prop("Durée TOTALE de chaque vidéo en secondes (5 à 180, défaut 30). Le montage enchaîne autant de plans que nécessaire pour l'atteindre exactement."),
                "nombre" to prop("Nombre de vidéos différentes à créer (1 à 5, défaut 1) — chacune avec un angle différent."),
                "format" to prop("vertical (9:16, défaut) ou horizontal (16:9)."),
                "musique" to prop("« auto » (défaut : musique générée selon le sujet), « aucune », un style (ex. « lo-fi calme », « rock énergique »), ou un fichier existant (chemin du coffre, Music/…)."),
                "paroles" to prop("Pour une CHANSON avec paroles chantées : « auto » (paroles écrites par l'IA) ou le texte des paroles. Vide = musique instrumentale."),
                "voix_off" to prop("« auto » (défaut : narration écrite par l'IA et lue par la synthèse vocale), « aucune », ou le texte exact à dire."),
                "textes" to prop("« true » seulement si l'utilisateur DEMANDE du texte à l'écran (phrases-chocs) ; par défaut aucun texte n'est affiché."),
                "sources" to prop("Vidéos/images EXISTANTES à monter, séparées par « ; » : chemins ou dossiers du coffre (ex. « JARVIS/Images/Coloriage pompier »), fichiers du téléphone (« DCIM/Camera/xxx.mp4 »), « dernieres_videos:5 », « dernieres_images:8 », jarvis-video-ia:… Des plans IA complètent si la durée n'est pas atteinte."),
                "garder_son" to prop("« true » pour garder le son d'origine des vidéos existantes (mixé sous la musique/voix)."),
                "plans" to prop("« auto » (défaut : images générées pour les symboles comme le phénix, plans réels Pixabay/Pexels pour les scènes filmables), « images » (uniquement des images générées puis animées), « stock » (uniquement des plans réels libres de droits) ou « ia » (clips vidéo générés)."),
                "sous_titres" to prop("« false » (défaut). Les sous-titres (texte de la voix off) ne sont ajoutés que si l'utilisateur les demande lui-même."),
                "histoire" to prop("HISTOIRE / court-métrage : quand l'utilisateur veut une vraie histoire (scènes, dialogues) avec ses personnages, " +
                    "le récit à adapter — MOT POUR MOT s'il l'a écrit, sinon ce qu'il en a dit. Chaque personnage aura sa voix et sa bouche animée. " +
                    "Durée par défaut 45 s. Vide pour une vidéo classique."),
                "style" to prop("Signature et ton de la chaîne quand l'utilisateur les décrit (ex. « phénix bleu blanc rouge comme mes anciennes vidéos, ton engagé ») : retenu pour ses prochaines vidéos. Vide = signature enregistrée.")
            )),
        tool("tiktok_tendances", "TikTok : ce qui marche EN CE MOMENT en France (vidéos tendance réelles, hashtags, sons repris, durées, accroches), via tikwm (gratuit, non officiel), puis comment s'en servir dans la niche de l'utilisateur. Avec « theme », cherche les vidéos qui marchent sur ce thème.",
            mapOf("theme" to prop("Thème précis à chercher (optionnel, ex. « panneaux solaires »). Vide = tendances générales du pays."),
                "pays" to prop("Code pays des tendances (optionnel, défaut FR)."))),
        tool("tiktok_niche", "TikTok : analyse une NICHE avec des données réelles (tikwm) : hashtags et leur volume, créateurs qui dominent, vidéos qui marchent, formats ; puis taille, saturation, sous-niches et angles sous-exploités. Sans mots-clés, utilise la niche enregistrée.",
            mapOf("mots_cles" to prop("Mots-clés de la niche (ex. « maintenance photovoltaïque »). Optionnel si une niche est enregistrée."),
                "memoriser" to prop("« true » pour enregistrer ces mots-clés comme niche de l'utilisateur (propositions hebdomadaires)."))),
        tool("tiktok_concurrents", "TikTok : analyse des comptes CONCURRENTS (publics) avec leurs vrais chiffres (tikwm) : abonnés, vues médianes, engagement, rythme, durées, hashtags, accroches de leurs meilleures vidéos, comparés au compte de l'utilisateur. Sans comptes, utilise ceux enregistrés.",
            mapOf("comptes" to prop("Pseudos ou liens des comptes, séparés par des virgules (ex. « @solaire.pro, @elec_martin »). Optionnel si des concurrents sont enregistrés."),
                "nombre" to prop("Vidéos analysées par compte, 5 à 30 (défaut 20)."),
                "memoriser" to prop("« true » pour enregistrer ces comptes comme concurrents suivis."))),
        tool("tiktok_auto", "TikTok : DÉTECTE AUTOMATIQUEMENT la niche, le style visuel, le bandeau et les concurrents du compte à partir de SES vidéos (titres, hashtags, vues) et garde les miniatures de ses vidéos les plus vues comme modèles pour les images des montages. À utiliser pour « détecte ma niche », « trouve mes concurrents », « analyse ma chaîne et mets à jour ».",
            mapOf("remplacer" to prop("« true » pour remplacer aussi la niche et les concurrents écrits à la main par l'utilisateur (seulement s'il le demande)."),
                "pseudo" to prop("Pseudo TikTok de l'utilisateur, s'il le donne (utile quand le compte n'est pas connecté)."))),
        tool("tiktok_propositions", "TikTok : propose des idées de vidéos à poster (avec accroche, script minuté, texte à l'écran, son, légende, hashtags et moment de publication), fondées sur les statistiques du compte, les tendances France, la niche et les concurrents. Enregistrées dans le coffre (TikTok/Propositions).",
            mapOf("nombre" to prop("Nombre d'idées, 1 à 6 (défaut 3)."), "theme" to prop("Thème imposé (optionnel ; sinon la niche enregistrée)."))),
        tool("tiktok_brouillon", "TikTok : envoie une vidéo dans les BROUILLONS (boîte de réception) du compte TikTok connecté ; l'utilisateur ajoute le son et publie depuis l'appli TikTok. Par défaut, la dernière vidéo TikTok montée par JARVIS.",
            mapOf("fichier" to prop("Vidéo à envoyer (optionnel) : « derniere » (défaut), jarvis-video-ia:nom.mp4, tiktok_moi_….mp4 (vidéo récupérée par tiktok_video_recuperer), ou chemin du téléphone (DCIM/Camera/xxx.mp4)."))),
        tool("tiktok_video_recuperer", "TikTok : RÉCUPÈRE une vidéo directement depuis TikTok (sans filigrane) dans l'espace privé de JARVIS (jamais dans la galerie, gardée 2 jours). Renvoie le nom du fichier, à passer ensuite dans « sources » de tiktok_video pour la MODIFIER / la refaire (nouvelle accroche, textes, voix, coupes…), ou dans tiktok_brouillon pour la renvoyer en brouillon. Seules les vidéos de l'utilisateur peuvent être retravaillées ou renvoyées ; celle d'un concurrent ne sert qu'à l'analyse.",
            mapOf("video" to prop("La vidéo : « la dernière » (défaut), « la plus vue », « la moins vue », un numéro (1 = la plus récente), un mot de son titre, ou un lien TikTok."),
                "brouillon" to prop("« true » pour la renvoyer telle quelle dans les brouillons TikTok du compte (uniquement une vidéo de l'utilisateur)."))),
        tool("tiktok_video_analyser", "TikTok : analyse COMPLÈTE d'UNE vidéo (la sienne ou celle d'un concurrent) : JARVIS la télécharge et l'IA la REGARDE en entier (images, textes à l'écran, voix, musique, rythme), chiffres réels à l'appui (comparés aux vues médianes du compte) : accroche notée, structure, appel à l'action, pourquoi ces résultats, améliorations concrètes (ou mécanismes à reprendre si c'est un concurrent). Pour « analyse ma dernière vidéo », « pourquoi ma vidéo X a marché », « analyse cette vidéo : lien ».",
            mapOf("video" to prop("La vidéo : « la dernière » (défaut), « la plus vue », un numéro, un mot de son titre, ou un lien TikTok (n'importe quel compte)."))),
        tool("tiktok_video_recreer", "Vidéo : recrée fidèlement la vidéo fournie, scène par scène et dans le même ordre, sans inventer ni supprimer d’action. Applique UNIQUEMENT les modifications explicitement demandées par l'utilisateur, qu'elles concernent l'apparence (plus adultes, style diamant/cristal, personnages-fruits, vêtements, couleurs…), les personnages ou l'histoire. Ne transforme jamais les personnages en adultes, diamants, fruits ou autre style par défaut : chaque transformation doit être demandée. Une modification visuelle des personnages ne change ni les scènes, ni les actions, ni les lieux, ni le cadrage, ni le rythme, ni la conclusion. Toute caractéristique non mentionnée reste fidèle à la référence. La durée finale est celle du fichier fourni, sauf durée différente explicitement demandée. Reformule les dialogues protégés sans changer leur sens ; ne copie pas logos, marques ou personnages protégés. À utiliser pour « recrée cette vidéo » ou « refais cette vidéo ».",
            mapOf(
                "fichier" to prop("Nom ou chemin du fichier vidéo fourni dans la conversation, du coffre ou du téléphone. Obligatoire."),
                "modifications" to prop("Uniquement les changements explicitement demandés par l'utilisateur (ex. personnages un peu plus adultes, en diamant/cristal, en fruits, vêtements, couleurs, nouvelle fin…). Ne déduis aucune transformation non demandée. Vide = aucune modification supplémentaire : recréation fidèle."),
                "duree" to prop("Durée finale en secondes, 20 à 120 (défaut 45)."),
                "parties" to prop("Nombre de chapitres narratifs à intégrer au même film, 1 à 5 (défaut 1).")
            ), listOf("fichier")),

        tool("tiktok_video_reprendre", "Reprend un projet de court-métrage interrompu par un quota ou une pause. Réutilise le scénario, les personnages et les images déjà sauvegardées ; ne recommence pas le travail terminé. À utiliser pour « reprends le projet vidéo », « continue le chapitre » ou avec l'identifiant affiché lors de la pause.",
            mapOf("projet_id" to prop("Identifiant du projet vidéo sauvegardé. Si absent, reprendre le dernier projet interrompu."))),

        tool("tiktok_horaires", "TikTok : MEILLEURES HEURES et MEILLEURS JOURS pour publier, calculés sur les vraies dates de publication et les vues de ses vidéos ET de celles de ses concurrents (performance relative à chaque compte, heure de Paris), avec un conseil final."),
        tool("tiktok_idees_concurrents", "TikTok : repère les vidéos des concurrents qui SURPERFORMENT (bien au-dessus des vues habituelles de leur compte), regarde en entier le contenu des meilleures, en tire les mécanismes qui marchent (accroches, formats, durées, sons…) et propose des idées ORIGINALES adaptées à la niche et au style de l'utilisateur (jamais de copie). Pour « prends des idées chez mes concurrents », « qu'est-ce qui marche chez eux ».",
            mapOf("comptes" to prop("Pseudos ou liens des concurrents, séparés par des virgules (optionnel : ceux enregistrés, ou détectés automatiquement)."),
                "approfondir" to prop("Nombre de vidéos regardées en entier, 0 à 3 (défaut 2)."))),
        tool("personnage_proposer", "Vidéos : CRÉATEUR DE PERSONNAGES — propose 2 à 4 designs ORIGINAUX (chacun avec son image). Demande précise (« un phénix tricolore avec un bonnet de Noël au-dessus du traîneau du Père Noël ») : variantes du MÊME personnage, avec tout ce qui est imposé ; demande ouverte (« un duo de Gaulois drôles ») : designs vraiment différents. Passe la demande COMPLÈTE de l'utilisateur dans « idee », sans la résumer. Rien n'est enregistré : l'utilisateur choisit ensuite (personnage_choisir). Les designs ne ressemblent à aucun personnage existant ; si l'utilisateur cite un personnage protégé, seul l'esprit est gardé.",
            mapOf("idee" to prop("Esprit, rôle, ambiance voulus."), "nombre" to prop("Nombre de designs, 2 à 4 (défaut 4).")), listOf("idee")),
        tool("personnage_avatar", "Vidéos : AVATAR IA — un personnage enregistré dit face caméra le texte EXACT de l'utilisateur (sa voix, ses poses dessinées et animées, sous-titres), en vidéo verticale prête pour TikTok. Pour « fais dire à Bluet : … », « utilise Flamboël comme avatar pour réciter … ».",
            mapOf("nom" to prop("Nom du personnage enregistré."),
                "texte" to prop("Le texte à dire, MOT POUR MOT tel que l'utilisateur l'a donné (jamais résumé ni réécrit)."),
                "voix" to prop("Voix souhaitée en mots (« voix grave », « voix de jeune femme », « voix d'enfant », « robot »…) ; optionnel : sinon celle retenue pour ce personnage, ou d'après son caractère."),
                "decor" to prop("Décor souhaité, en anglais (optionnel : fond simple assorti au personnage)."),
                "sous_titres" to prop("« true » seulement si l'utilisateur demande les sous-titres (par défaut : aucun texte à l'écran).")),
            listOf("nom", "texte")),
        tool("personnage_choisir", "Vidéos : enregistre comme personnage récurrent le design n° X proposé par personnage_proposer (éventuellement sous un autre nom).",
            mapOf("numero" to prop("Numéro du design choisi."), "nom" to prop("Nouveau nom (optionnel, sinon celui proposé).")), listOf("numero")),
        tool("personnage_creer", "Vidéos : enregistre un PERSONNAGE RÉCURRENT (nom + apparence + image de référence) ; il n'apparaît dans une vidéo QUE si l'utilisateur le demande en citant son nom, et garde alors exactement la même apparence. « depuis » vide : personnage ORIGINAL dessiné par JARVIS d'après la description (invente une apparence qui ne ressemble à AUCUN personnage existant de BD, dessin animé, film ou jeu) ; « recherche » : personnage historique ou œuvre ancienne du DOMAINE PUBLIC (Vercingétorix, Jeanne d'Arc, Marianne…) trouvé sur Wikimedia Commons ; un nom de fichier : l'image fournie par l'utilisateur. Les personnages protégés par le droit d'auteur (Astérix, Obélix, Tintin, Mickey, Pikachu…) sont refusés.",
            mapOf("nom" to prop("Nom du personnage (celui que l'utilisateur dira dans ses demandes de vidéo)."),
                "description" to prop("Apparence précise, en anglais de préférence (âge, allure, visage, vêtements, couleurs, accessoires) — obligatoire pour un personnage original."),
                "depuis" to prop("Vide = original dessiné ; « recherche » ou « recherche:N » (N-ième image trouvée par personnage_chercher) = domaine public ; sinon nom ou chemin de l'image de l'utilisateur.")),
            listOf("nom")),
        tool("personnage_chercher", "Vidéos : CHERCHE des images d'un personnage historique ou d'une œuvre ancienne du DOMAINE PUBLIC (tableaux, gravures, statues anciennes) sur Wikimedia Commons, pour en faire un personnage récurrent (ensuite personnage_creer avec depuis=« recherche:N »). Refuse les personnages protégés par le droit d'auteur.",
            mapOf("nom" to prop("Personnage ou sujet à chercher (ex. « Vercingétorix », « Jeanne d'Arc », « guerrier gaulois gravure »).")), listOf("nom")),
        tool("personnages_liste", "Vidéos : liste les personnages récurrents enregistrés (nom, origine, description)."),
        tool("personnage_supprimer", "Vidéos : supprime un personnage récurrent enregistré.", mapOf("nom" to prop("Nom du personnage.")), listOf("nom")),
        tool("video_etat", "Vidéos : OÙ EN EST le montage vidéo en cours (étape, temps écoulé, montages en attente) — « où en est ma vidéo ? », « le montage tourne ? ».")
    )

    suspend fun execute(name: String, a: JSONObject): ToolResult = withContext(Dispatchers.IO) {
        try { run(name, a) } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { ToolResult("❌ ${e.message ?: e.javaClass.simpleName}") }
    }

    /** Dernière phrase de l'utilisateur (appli ou voiture, 15 min). */
    private fun derniereDemande(): String = runCatching {
        val limite = System.currentTimeMillis() - 15 * 60_000L
        (app.chat.toList() + fr.dd.jarvis.service.CarBridge.contexte()).filter { it.fromUser && it.ts >= limite }.maxByOrNull { it.ts }?.text
    }.getOrNull().orEmpty()

    private fun vraiArg(a: JSONObject, k: String) = a.optString(k).trim().lowercase() in setOf("true", "oui", "1", "yes")

    /** Les vidéos des autres comptes servent à l'analyse et aux idées, jamais à être republiées ou remontées. */
    private fun refusConcurrent(auteur: String) = "🚫 Cette vidéo appartient au compte @${auteur.ifBlank { "?" }}, pas au tien : je ne la remonte pas et ne la renvoie pas " +
        "sur ton compte (ce serait republier son travail, et TikTok sanctionne le contenu non original). Je peux l'analyser en entier pour en tirer des idées originales " +
        "pour ta chaîne (« analyse cette vidéo » ou « prends des idées chez mes concurrents »)."

    /** Durée réelle du fichier de référence ; évite d'imposer la durée par défaut de 45 s à un extrait plus court. */
    private fun dureeVideoSecondes(fichier: java.io.File): Int? = runCatching {
        val retriever = android.media.MediaMetadataRetriever()
        try {
            retriever.setDataSource(fichier.absolutePath)
            (retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                ?.div(1000L)?.toInt())?.takeIf { it in 5..180 }
        } finally { retriever.release() }
    }.getOrNull()

    /** Une durée différente n'est prioritaire que si l'utilisateur l'a réellement formulée. */
    private fun dureeExplicitementDemandee(phrase: String): Int? {
        val m = Regex("(?i)(?:dur[ée]e(?: finale)?|en|pendant|sur)\\s*(?:de\\s*)?(\\d{1,3})\\s*(?:s|sec(?:onde)?s?)\\b").find(phrase)
        return m?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it in 5..180 }
    }

    /** Vidéo à envoyer : la dernière montée par JARVIS (TikTok d'abord), un fichier jarvis-video-ia:…, ou un chemin du téléphone. */
    private fun fichierVideo(s: String): java.io.File? {
        if (s.isBlank() || s.lowercase().startsWith("derni")) {
            val l = VideoGen.dossier(app).listFiles()?.filter { it.extension.lowercase() == "mp4" && it.length() > 0 }.orEmpty()
            return (l.filter { it.name.startsWith("tiktok_") }.ifEmpty { l }).maxByOrNull { it.lastModified() }
        }
        if (s.startsWith("jarvis-video-ia:")) return VideoGen.fichier(app, s)
        // Vidéo récupérée depuis TikTok (tiktok_video_recuperer) ou jointe à la conversation.
        DocumentStore.find(app, s)?.takeIf { it.extension.lowercase() in setOf("mp4", "mov", "webm", "m4v") }?.let { return it }
        return runCatching { java.io.File(fr.dd.jarvis.ai.Stockage.racine(), s.trim('/')).takeIf { it.isFile && it.canRead() } }.getOrNull()
            ?: VideoGen.fichier(app, "jarvis-video-ia:" + s.substringAfterLast('/'))
    }

    private fun titre(o: JSONObject): String = o.optString("title").ifBlank { o.optString("video_description").take(50).ifBlank { "(sans titre)" } }

    private fun video(o: JSONObject): String {
        val date = runCatching { java.time.Instant.ofEpochSecond(o.optLong("create_time")).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString() }.getOrDefault("?")
        return "- « ${titre(o)} » ($date, ${o.optInt("duration")}s) — 👁️ ${o.optLong("view_count")} · ❤️ ${o.optLong("like_count")} · 💬 ${o.optLong("comment_count")} · 🔁 ${o.optLong("share_count")}"
    }

    private suspend fun run(name: String, a: JSONObject): ToolResult {
        fun configure() { if (!TikTok.configure(app)) throw IllegalStateException("Renseigne d'abord la Clé client et le Secret client TikTok dans Réglages › Comptes › TikTok (depuis ton app TikTok for Developers).") }
        return when (name) {
            "tiktok_connexion" -> {
                configure()
                if (!confirm("Ouvrir le navigateur pour connecter ton compte TikTok ?", true)) return ToolResult("Refusé par l'utilisateur.")
                val state = java.util.UUID.randomUUID().toString()
                app.store.tiktokOAuthState.set(state)
                val err = app.phone.start(android.content.Intent.ACTION_VIEW, TikTok.urlAutorisation(app, state), null)
                if (err.isNotBlank()) ToolResult("❌ Impossible d'ouvrir le navigateur : $err")
                else ToolResult("🔗 Page de connexion TikTok ouverte dans le navigateur — connecte-toi et autorise JARVIS.", direct = true)
            }
            "tiktok_deconnexion" -> { TikTok.deconnecter(app); ToolResult("✅ Compte TikTok déconnecté.") }
            "tiktok_profil" -> {
                if (!TikTok.connecte(app)) return ToolResult("Aucun compte TikTok connecté : utilise tiktok_connexion.")
                val u = TikTok.monProfil(app)
                if (u.optBoolean("sans_stats")) return ToolResult("# 🎵 ${u.optString("display_name")}\n- Vidéos : ${u.optInt("videos_listees")}\n- Likes sur ces vidéos : ${u.optLong("likes_videos")}\n" +
                    "- Abonnés : non disponibles — ajoute le scope user.info.stats à Jarvis21 (developers.tiktok.com), active « Abonnés et likes du profil » dans Réglages › TikTok, puis reconnecte le compte.", direct = true)
                ToolResult("# 🎵 ${u.optString("display_name")}\n- Abonnés : ${u.optLong("follower_count")}\n- Abonnements : ${u.optLong("following_count")}\n- Likes cumulés : ${u.optLong("likes_count")}\n- Vidéos : ${u.optLong("video_count")}", direct = true)
            }
            "tiktok_mes_videos" -> {
                if (!TikTok.connecte(app)) return ToolResult("Aucun compte TikTok connecté : utilise tiktok_connexion.")
                val n = (a.optString("nombre").toIntOrNull() ?: 15).coerceIn(1, 20)
                val vids = TikTok.mesVideos(app, n)
                if (vids.length() == 0) return ToolResult("Aucune vidéo trouvée sur ce compte.")
                ToolResult("# 🎬 Tes ${vids.length()} dernières vidéos\n" + (0 until vids.length()).joinToString("\n") { video(vids.getJSONObject(it)) }, direct = true)
            }
            "tiktok_analyse" -> {
                val filtre = a.optString("video").trim()
                // UNE vidéo : elle est téléchargée et regardée en entier (plus seulement ses chiffres).
                if (filtre.isNotBlank()) return ToolResult(TikTokEtude.analyser(app, filtre), direct = true)
                val n = (a.optString("nombre").toIntOrNull() ?: 40).coerceIn(1, 60)
                val vids = TikTokEtude.mesVideos(app, n)
                if (vids.isEmpty()) return ToolResult("Aucune vidéo trouvée sur ce compte : rien à analyser.")
                // Chiffres calculés par JARVIS (médianes, engagement, jours, heures, durées, hashtags) + la liste brute.
                val pubs = vids.map { TikTokAnalyse.depuisTikWm(it) }
                val med = TikTokAnalyse.mediane(vids.map { it.vues })
                val tableau = TikTokAnalyse.bilan(pubs) + "\n\nDétail :\n" + vids.joinToString("\n") { "- " + TikTokEtude.stats(it, med) + " — « ${TikTokAnalyse.accroche(it.titre, 12)} »" }
                // Les données renvoyées ici nourrissent l'analyse que fera le cerveau (second passage, pas de « direct »).
                ToolResult("Statistiques RÉELLES des vidéos du compte TikTok de l'utilisateur :\n$tableau\n\n" +
                    "Analyse ces statistiques (quelles vidéos marchent le mieux et pourquoi probablement — durée, sujet, accroche écrite, moment), et donne des conseils concrets pour améliorer les vues/likes " +
                    "(accroche des premières secondes, durée, fréquence, sons, appel à l'interaction, heures). Propose ensuite, si c'est utile : regarder une vidéo en entier (tiktok_video_analyser), " +
                    "les meilleures heures (tiktok_horaires) ou les idées qui marchent chez les concurrents (tiktok_idees_concurrents).")
            }
            "tiktok_script" -> {
                val sujet = a.optString("sujet").trim()
                if (sujet.isBlank()) return ToolResult("Précise le sujet de la vidéo.")
                val stats = if (TikTok.connecte(app)) runCatching {
                    val vids = TikTok.mesVideos(app, 15)
                    if (vids.length() == 0) "" else "\n\nStatistiques des vidéos précédentes de l'utilisateur (repère ce qui a déjà marché) :\n" +
                        (0 until vids.length()).joinToString("\n") { video(vids.getJSONObject(it)) }
                }.getOrDefault("") else ""
                val user = "Sujet : $sujet" +
                    (a.optString("duree").trim().takeIf { it.isNotBlank() }?.let { "\nDurée visée : ${it}s" } ?: "") +
                    (a.optString("objectif").trim().takeIf { it.isNotBlank() }?.let { "\nObjectif principal : $it" } ?: "") + stats
                val script = app.llm.agent(Prompts.TIKTOK_SCRIPT, user)
                val emplacement = runCatching { app.obsidian.saveIn("Scripts TikTok", sujet.take(60), script) }.getOrNull()
                ToolResult(script + (emplacement?.let { "\n\n📁 $it" } ?: ""), direct = true)
            }
            "tiktok_video", "video_montage" -> {
                // Première vidéo TikTok sans niche connue : niche, style, concurrents et images de référence sont d'abord
                // détectés depuis tes vidéos (ensuite mis à jour chaque semaine, en arrière-plan, au début des montages).
                if (name == "tiktok_video" && app.store.tiktokNiche.value.isBlank()) TikTokAuto.siBesoin(app)
                // « En lien avec ma niche » (ou aucun sujet) : la niche enregistrée donne le thème.
                val niche = app.store.tiktokNiche.value.trim()
                val brut = a.optString("sujet").trim()
                val sujet = when {
                    niche.isNotBlank() && (brut.isBlank() || Regex("(?i)\\bniche\\b").containsMatchIn(brut)) -> (if (brut.isBlank()) "" else "$brut — ") + "niche du compte : $niche"
                    else -> brut
                }
                // Une vidéo de concurrent récupérée pour l'analyse ne sert jamais de matière à un montage.
                a.optString("sources").split(';', '\n').firstNotNullOfOrNull { TikTokEtude.auteurConcurrent(it.trim().trim('"', '\'')) }
                    ?.let { return ToolResult(refusConcurrent(it)) }
                val script = a.optString("script").trim()
                if (sujet.isBlank() && script.isBlank() && a.optString("sources").isBlank() && a.optString("histoire").isBlank()) return ToolResult("Précise le sujet de la vidéo (ou enregistre ta niche dans Réglages › TikTok).")
                fun vrai(k: String, def: Boolean) = a.optString(k).trim().lowercase().let { if (it.isBlank()) def else it in setOf("true", "oui", "1", "yes") }
                // Histoire : TES mots (récit compris) priment sur le résumé de l'IA qui appelle l'outil.
                // Mode histoire aussi quand TA phrase (ou le script transmis) le demande et que l'IA a oublié le paramètre.
                val histoire = a.optString("histoire").trim().let { h ->
                    val phrase = derniereDemande()
                    when {
                        h.isNotBlank() -> phrase.takeIf { it.length > h.length + 40 }?.let { "$it\n\n(Résumé : $h)" } ?: h
                        Histoire.demandee(phrase, Personnages.cites(app, phrase).size) -> phrase
                        script.isNotBlank() && Histoire.demandee(script, Personnages.cites(app, script).size) -> script
                        else -> ""
                    }
                }
                val d = Montage.Demande(
                    sujet = sujet.ifBlank { script.take(80).ifBlank { histoire.take(80) } }, script = script, histoire = histoire,
                    dureeS = a.optString("duree").filter { it.isDigit() }.toIntOrNull() ?: if (histoire.isNotBlank()) 45 else 30,
                    format = if (name == "tiktok_video") "vertical" else a.optString("format").ifBlank { "vertical" },
                    nombre = a.optString("nombre").filter { it.isDigit() }.toIntOrNull() ?: 1,
                    musique = a.optString("musique").ifBlank { "auto" },
                    // TikTok : voix off + musique SANS paroles ; une chanson seulement si TA phrase la demande (sinon elle remplaçait
                    // la voix). Jamais d'après les arguments de l'IA : ils contiennent le champ « paroles » lui-même.
                    paroles = a.optString("paroles").trim().takeIf { name != "tiktok_video" || chansonDemandee(derniereDemande()) }.orEmpty(),
                    // TikTok : toujours une voix off, sauf si TU as dit « sans voix » (l'IA la retirait parfois d'elle-même).
                    // Aucune voix off ajoutée par défaut : uniquement si l’utilisateur la demande explicitement.
                    voixOff = if (Regex("(?i)voix[- ]?off|narration|commentaire parle|fais[- ]le parler|fais[- ]la parler|avec une voix|dialogue").containsMatchIn(derniereDemande()))
                        a.optString("voix_off").ifBlank { "auto" }.let { if (it.lowercase() in setOf("aucune", "non", "false", "sans")) "auto" else it }
                    else "aucune",
                    textes = derniereDemande().let { phrase -> if (phrase.isNotBlank()) texteDemande(phrase) else vrai("textes", false) },
                    sources = a.optString("sources").trim(),
                    garderSon = vrai("garder_son", false),
                    tiktok = name == "tiktok_video",
                    // « Avec Pixabay / Pexels / libres de droits » dans la demande : uniquement des plans libres de droits.
                    // « Avec Pixabay / Pexels / libres de droits » dans TA phrase (pas seulement dans le sujet rédigé par l'IA) :
                    // uniquement des plans libres de droits.
                    plans = (brut + " " + script + " " + derniereDemande()).let { demande ->
                        val images = Regex("(?i)images? (ia|g[ée]n[ée]r[ée]e?s?)|(à partir|depuis|avec) (d['e]s? |de |ces |mes )?images|illustrations?|comme (mon|l'|cet) ?exemple").containsMatchIn(demande)
                        // Plans libres de droits seulement si TU les demandes (l'IA écrit parfois « Pixabay » d'elle-même).
                        val stock = Regex("(?i)pixabay|pexels|libres? de droits|vraies? vid[ée]os?|vid[ée]os? r[ée]elles?").containsMatchIn(derniereDemande())
                        when {
                            images && stock -> "mixte"    // les deux demandés : images pour les symboles, plans réels pour le reste (Pixabay accepté)
                            stock -> "stock"
                            // TikTok de la chaîne : images IA dans le style de tes vidéos (plus de rue pavée ni de poignée de main au hasard).
                            images || name == "tiktok_video" -> "images"
                            else -> a.optString("plans").ifBlank { "auto" }
                        }
                    },
                    // Sous-titres seulement si TA phrase les demande (jamais d'après la seule décision de l'IA).
                    sousTitres = sousTitresDemandes(derniereDemande()),
                    // Brouillons TikTok : automatique dès que la publication est activée et autorisée sur le compte.
                    brouillon = name == "tiktok_video" && app.store.tiktokPublication.value && TikTok.envoiAutorise(app),
                    // Signature de la chaîne (TikTok) : celle donnée maintenant est retenue pour les prochaines vidéos.
                    style = if (name == "tiktok_video") a.optString("style").trim().also { if (it.isNotBlank()) app.store.tiktokStyle.set(it) }.ifBlank { app.store.tiktokStyle.value.trim() } else "",
                    signature = if (name == "tiktok_video") app.store.tiktokSignature.value.trim() else "",
                    // Personnages récurrents : ceux que TU nommes dans ta demande (jamais ajoutés d'office). Ta dernière phrase n'en
                    // nomme aucun (« oui vas-y » après une question) : ceux que nomment le sujet et le scénario tirés de la conversation.
                    personnages = derniereDemande().let { phrase -> Personnages.cites(app, phrase).map { it.nom }.ifEmpty { null } },
                    // Ta phrase exacte : elle prime sur le sujet résumé par l'IA, et décide si la chaîne (niche, phénix…) s'applique.
                    demande = derniereDemande(),
                    // À partir d'une image : montage d'images fixes, sans tentative d'animation vidéo.
                    // Toujours tenter l’animation vidéo lorsqu’un quota est disponible. Sans quota, animerPlans retombe proprement sur les images fixes.
                    imagesFixes = false
                )
                // Personnage protégé demandé (Astérix…) : dit clairement, au lieu de le remplacer en silence.
                val avis = Personnages.refusProteges(Personnages.proteges(brut + " " + script + " " + derniereDemande()))
                ToolResult(Montage.lancer(app, d) + if (avis.isNotBlank()) "\n\n$avis" else "", direct = true)
            }
            "tiktok_tendances" -> {
                val theme = a.optString("theme").trim()
                val pays = a.optString("pays").trim().uppercase().ifBlank { "FR" }
                val donnees = if (theme.isBlank()) TikTokAnalyse.tendances(TikWm.tendances(pays, 30), "Tendances du moment ($pays)")
                    else TikTokAnalyse.niche(theme, runCatching { TikWm.hashtags(theme, 12) }.getOrDefault(emptyList()), TikWm.recherche(theme, 30))
                val niche = app.store.tiktokNiche.value
                ToolResult("Données RÉELLES lues sur TikTok (tikwm) :\n$donnees\n\n" +
                    "Explique ce qui marche en ce moment (formats, durées, sons, hashtags, accroches) en t'appuyant UNIQUEMENT sur ces chiffres, puis donne 3 à 5 façons concrètes de s'en servir" +
                    (if (niche.isNotBlank()) " dans la niche de l'utilisateur (« $niche »)." else " pour le compte de l'utilisateur.") + " Cite les vidéos par leur lien quand c'est utile.")
            }
            "tiktok_niche" -> {
                // Aucune niche connue : elle est d'abord détectée automatiquement depuis tes vidéos.
                if (a.optString("mots_cles").isBlank() && app.store.tiktokNiche.value.isBlank() && TikTokAuto.possible(app)) runCatching { TikTokAuto.detecter(app) }
                val mots = a.optString("mots_cles").trim().ifBlank { app.store.tiktokNiche.value.trim() }
                if (mots.isBlank()) return ToolResult("Quelle est ta niche ? Donne 2 ou 3 mots-clés (ex. « maintenance photovoltaïque »).")
                if (vraiArg(a, "memoriser")) { app.store.tiktokNiche.set(mots); app.store.tiktokNicheAuto.set(false) }
                val donnees = TikTokAnalyse.niche(mots, runCatching { TikWm.hashtags(mots, 15) }.getOrDefault(emptyList()), TikWm.recherche(mots, 40))
                ToolResult("Données RÉELLES de la niche (tikwm) :\n$donnees\n\n" +
                    "Analyse cette niche avec ces chiffres uniquement : taille (vues des hashtags), saturation (créateurs qui dominent), formats et durées qui marchent, " +
                    "2 ou 3 sous-niches ou angles sous-exploités, et les comptes à suivre comme concurrents (propose de les enregistrer)." +
                    (if (vraiArg(a, "memoriser")) " Indique que la niche « $mots » est enregistrée pour les propositions du lundi." else ""))
            }
            "tiktok_auto" -> {
                TikWm.pseudo(a.optString("pseudo")).takeIf { it.isNotBlank() }?.let { app.store.tiktokPseudo.set(it) }
                if (!TikTokAuto.possible(app)) return ToolResult("Pour détecter ta niche et tes concurrents, connecte ton compte TikTok (Réglages › Comptes › TikTok) ou donne-moi ton pseudo TikTok.")
                ToolResult(TikTokAuto.detecter(app, force = vraiArg(a, "remplacer")), direct = true)
            }
            "tiktok_concurrents" -> {
                // Aucun concurrent connu : ils sont d'abord détectés automatiquement depuis tes vidéos.
                if (a.optString("comptes").isBlank() && app.store.tiktokConcurrents.value.isBlank() && TikTokAuto.possible(app)) runCatching { TikTokAuto.detecter(app) }
                val liste = TikTokPropositions.comptes(a.optString("comptes").ifBlank { app.store.tiktokConcurrents.value })
                if (liste.isEmpty()) return ToolResult("Quels comptes concurrents analyser ? Donne leurs pseudos (ex. « @solaire.pro, @elec_martin »).")
                if (vraiArg(a, "memoriser")) { app.store.tiktokConcurrents.set(liste.joinToString(", ") { "@$it" }); app.store.tiktokConcurrentsAuto.set(false) }
                val n = (a.optString("nombre").toIntOrNull() ?: 20).coerceIn(5, 30)
                val toutes = mutableListOf<TikWm.Video>()
                val fiches = liste.take(5).map { c ->
                    runCatching { val v = TikWm.videosDe(c, n); toutes += v; TikTokAnalyse.concurrent(TikWm.compte(c), v) }.getOrElse { "## @$c\n(indisponible : ${it.message?.take(140)})" }
                }
                // Les vidéos qui sortent du lot chez chacun (× ses vues médianes) : ce qui marche vraiment, pas seulement les gros comptes.
                val succes = TikTokEtude.surperformances(toutes).take(8).takeIf { it.isNotEmpty() }?.let { l ->
                    "## 🚀 Vidéos qui surperforment (× vues médianes de leur compte)\n" + l.joinToString("\n") { (v, r) ->
                        "- @${v.auteur} · ${"%.1f".format(java.util.Locale.FRANCE, r)}× · ${TikTokAnalyse.nombre(v.vues)} vues · ${v.dureeS} s · « ${TikTokAnalyse.accroche(v.titre, 12)} » ${v.lien}"
                    }
                }.orEmpty()
                val moi = runCatching {
                    val v = TikTokEtude.mesVideos(app, 40)
                    if (v.isEmpty()) "" else "## 🙋 Ton compte\n" + TikTokAnalyse.bilan(v.map { TikTokAnalyse.depuisTikWm(it) })
                }.getOrDefault("")
                ToolResult("Données RÉELLES des concurrents (tikwm)" + (if (moi.isNotBlank()) " et du compte de l'utilisateur" else "") + " :\n\n" +
                    (fiches + listOfNotNull(succes.ifBlank { null }, moi.ifBlank { null })).joinToString("\n\n") + "\n\n" +
                    "Compare avec ces chiffres uniquement : ce que chaque concurrent fait mieux (rythme, durées, accroches, hashtags, sons, moments de publication), " +
                    "ce qui fait décoller leurs vidéos qui surperforment, ce que l'utilisateur fait mieux, puis 5 actions concrètes à appliquer dès cette semaine. " +
                    "Termine en proposant de regarder en entier leurs meilleures vidéos pour en tirer des idées originales (tiktok_idees_concurrents) et de calculer les meilleures heures (tiktok_horaires)." +
                    (if (vraiArg(a, "memoriser")) " Indique que ces comptes sont enregistrés comme concurrents suivis." else ""))
            }
            "tiktok_propositions" -> {
                val n = (a.optString("nombre").toIntOrNull() ?: 3).coerceIn(1, 6)
                ToolResult(TikTokPropositions.generer(app, n, a.optString("theme").trim()), direct = true)
            }
            "tiktok_brouillon" -> {
                if (!TikTok.connecte(app)) return ToolResult("Aucun compte TikTok connecté : utilise tiktok_connexion.")
                val f = fichierVideo(a.optString("fichier").trim()) ?: return ToolResult("Aucune vidéo trouvée à envoyer (donne le nom de la vidéo ou monte-en une d'abord).")
                TikTokEtude.auteurConcurrent(f.name)?.let { return ToolResult(refusConcurrent(it)) }
                ToolResult(TikTok.envoyerBrouillon(app, f), direct = true)
            }
            "tiktok_video_recuperer" -> {
                val (c, f) = TikTokEtude.recuperer(app, a.optString("video").trim())
                val v = c.video
                val titreV = TikTokAnalyse.accroche(v.titre, 12).ifBlank { "vidéo ${v.id}" }
                if (vraiArg(a, "brouillon")) {
                    if (!c.aMoi) return ToolResult(refusConcurrent(v.auteur))
                    if (!TikTok.connecte(app)) return ToolResult("Vidéo récupérée (« ${f.name} »), mais aucun compte TikTok n'est connecté pour l'envoyer en brouillon : utilise tiktok_connexion.")
                    return ToolResult("📥 « $titreV » récupérée depuis TikTok.\n" + TikTok.envoyerBrouillon(app, f), direct = true)
                }
                val med = runCatching { TikTokAnalyse.mediane((if (c.aMoi) TikTokEtude.mesVideos(app, 30) else TikWm.videosDe(v.auteur, 25)).map { it.vues }) }.getOrNull()
                ToolResult("📥 Vidéo récupérée depuis TikTok, sans filigrane : « $titreV »\n${TikTokEtude.stats(v, med)}\n" +
                    "Fichier privé (pas dans la galerie, gardé 2 jours) : ${f.name} (${(f.length() / 1024 / 1024.0).let { "%.1f".format(java.util.Locale.FRANCE, it) }} Mo)\n\n" +
                    if (c.aMoi) "C'est une vidéo de l'utilisateur : pour la MODIFIER, appelle tiktok_video avec sources=« ${f.name} » (et garder_son=true pour garder sa voix d'origine) en décrivant les changements " +
                        "dans le sujet (nouvelle accroche, textes, coupes…) ; pour la renvoyer telle quelle en brouillon : tiktok_brouillon avec fichier=« ${f.name} » ; pour l'analyser en entier : tiktok_video_analyser."
                    else "C'est une vidéo du compte @${v.auteur} (pas celui de l'utilisateur) : elle peut seulement être ANALYSÉE (tiktok_video_analyser) pour s'en inspirer ; " +
                        "ne la monte pas, ne la modifie pas et ne la renvoie pas en brouillon.")
            }
            "tiktok_video_reprendre" -> {
                val idProjet = a.optString("projet_id").trim()
                ToolResult(Montage.reprendreHistoire(app, idProjet), direct = true)
            }
            "tiktok_video_recreer" -> {
                val nom = a.optString("fichier").trim()
                val fichier = fichierVideo(nom) ?: return ToolResult("❌ Vidéo introuvable : $nom. Vérifie la pièce jointe ou le chemin du fichier.")
                if (app.store.geminiKeys.none { it.isNotBlank() && !KeyRing.estCleOpenAi(it) })
                    return ToolResult("❌ Ajoute une clé Gemini dans Réglages › IA pour analyser la vidéo en entier.")
                val demande = a.optString("modifications").trim().ifBlank { derniereDemande() }
                val duree = dureeExplicitementDemandee(derniereDemande()) ?: dureeVideoSecondes(fichier) ?: a.optString("duree").toIntOrNull() ?: 45
                val parties = (a.optString("parties").toIntOrNull() ?: 1).coerceIn(1, 5)
                val consigne = "Tu es script-superviseur et réalisateur. Analyse la vidéo de référence intégralement, dans son ordre chronologique, du premier au dernier plan. " +
                    "Ne résume pas librement et ne transforme pas la vidéo en une histoire inspirée : reconstruis précisément son déroulement. " +
                    "Pour CHAQUE scène, relève dans l'ordre : timecode approximatif, lieu et éléments visibles, personnages présents, action concrète, réaction, cause et conséquence, cadrage, transition vers la scène suivante, dialogue ou information sonore utile. " +
                    "Conserve tous les événements importants, leur ordre, les relations entre personnages, les lieux, les objets déterminants, les gestes et la conclusion. N'ajoute aucune scène, aucun personnage, aucun rebondissement et aucune morale absents de la référence. " +
                    "MODIFICATIONS UTILISATEUR : $demande. Applique exclusivement les transformations et changements explicitement formulés dans cette demande. Pour une transformation visuelle, ne change que les attributs visuels nommés (par exemple maturité, matière diamant/cristal, apparence de fruit, vêtements ou couleurs) ; garde inchangés tous les autres attributs, les actions, les scènes, les lieux, le cadrage, le rythme et la conclusion. Si aucune transformation n'est demandée, n'en invente aucune et conserve l'apparence de référence, sous réserve des adaptations nécessaires pour ne pas reproduire un personnage protégé. " +
                    "Rends les situations, les gestes, les décors, les proportions et les réactions crédibles et cohérents ; évite les scènes fantaisistes, les poses artificielles et les changements inexpliqués de lieu ou de vêtements. " +
                    "Ne reproduis pas les dialogues mot pour mot, les logos, les marques ni les personnages protégés : reformule les dialogues en conservant leur sens et leur fonction. " +
                    "Demande utilisateur : $demande. Durée cible : $duree secondes. Si la durée impose de condenser, fusionne uniquement des actions secondaires sans supprimer ni inverser les événements majeurs. " +
                    "Découpe en $parties chapitres successifs uniquement si cela correspond à des parties naturelles du récit ; sinon garde un déroulement continu. " +
                    "Réponds avec un relevé chronologique scène par scène très détaillé, puis les fiches des personnages décrivant exactement les transformations demandées — et aucune autre — ainsi que les lieux. Chaque scène doit être autonome et ne contenir que ce qui est visible ou audible à ce moment."
                val brief = app.llm.gemini.analyserVideo(fichier, consigne)
                if (brief.isBlank()) return ToolResult("❌ L’analyse vidéo n’a pas fourni de scénario exploitable.")
                val personnages = Personnages.cites(app, demande).map { it.nom }.takeIf { it.isNotEmpty() }
                val d = Montage.Demande(sujet = "Adaptation originale d’une vidéo de référence", histoire = brief, dureeS = duree,
                    format = "vertical", musique = "auto", voixOff = "auto", tiktok = true, plans = "images", sources = fichier.absolutePath, personnages = personnages, demande = "MODE_REFERENCE_VIDEO_FIDELE: MODIFICATIONS_DEMANDEES:" + demande, chapitres = parties)
                ToolResult("🎬 Vidéo analysée : ${fichier.name}. Recréation lancée avec $parties chapitre(s), des personnages temporaires cohérents et une apparence conservée entre les scènes.\n\n" + Montage.lancer(app, d), direct = true)
            }
            "tiktok_video_analyser" -> ToolResult(TikTokEtude.analyser(app, a.optString("video").trim()), direct = true)
            "personnage_creer" -> {
                val nom = a.optString("nom").trim()
                if (nom.isBlank()) return ToolResult("Donne un nom au personnage.")
                val description = a.optString("description").trim()
                Personnages.proteges("$nom $description").takeIf { it.isNotEmpty() }?.let { return ToolResult(Personnages.refusProteges(it), direct = true) }
                val depuis = a.optString("depuis").trim()
                val r = Regex("(?i)^recherche(?::\\s*(\\d+))?$").find(depuis)
                when {
                    r != null -> {
                        val (p, c) = Personnages.depuisDomainePublic(app, nom, description, r.groupValues[1].toIntOrNull() ?: 1)
                        ToolResult("🧑‍🎨 Personnage « ${p.nom} » enregistré depuis une image du domaine public :\n« ${c.titre} »" +
                            (if (c.auteur.isNotBlank()) " — ${c.auteur}" else "") + " (${c.licence}, ${c.page})\n![${p.nom}](jarvis-img:${Personnages.apercu(p)})\n\n" +
                            "Il n'apparaîtra que dans les vidéos où tu le demandes, avec cette apparence (ex. « fais une vidéo TikTok avec ${p.nom} »)." + "\n\n[🧑‍🎨 Voir mes personnages](jarvis://ecran/personnages)", direct = true)
                    }
                    depuis.isNotBlank() -> {
                        val p = Personnages.depuisImage(app, nom, description, depuis)
                        ToolResult("🧑‍🎨 Personnage « ${p.nom} » enregistré depuis ton image.\n![${p.nom}](jarvis-img:${Personnages.apercu(p)})\n\nIl n'apparaîtra que dans les vidéos où tu le demandes." + "\n\n[🧑‍🎨 Voir mes personnages](jarvis://ecran/personnages)", direct = true)
                    }
                    else -> {
                        if (description.isBlank()) return ToolResult("Décris l'apparence du personnage (âge, allure, vêtements, couleurs) pour que je le dessine.")
                        val p = Personnages.creerOriginal(app, nom, description)
                        ToolResult("🧑‍🎨 Personnage original « ${p.nom} » créé :\n![${p.nom}](jarvis-img:${Personnages.apercu(p)})\n\n" +
                            "Il n'apparaîtra que dans les vidéos où tu le demandes, avec cette apparence. Pas satisfait ? Demande « recrée ${p.nom} avec … »." + "\n\n[🧑‍🎨 Voir mes personnages](jarvis://ecran/personnages)", direct = true)
                    }
                }
            }
            "personnage_chercher" -> {
                val nom = a.optString("nom").trim()
                Personnages.proteges(nom).takeIf { it.isNotEmpty() }?.let { return ToolResult(Personnages.refusProteges(it), direct = true) }
                val l = Personnages.chercherDomainePublic(nom)
                if (l.isEmpty()) return ToolResult("Aucune image du domaine public trouvée pour « $nom » sur Wikimedia Commons. Essaie un autre nom (ou en anglais), ou crée un personnage original.", direct = true)
                ToolResult("# 🔎 « $nom » — images du domaine public (Wikimedia Commons)\n" + l.mapIndexed { i, c ->
                    "${i + 1}. « ${c.titre} »" + (if (c.auteur.isNotBlank()) " — ${c.auteur}" else "") + " · ${c.licence} · [voir l'image](${c.page})"
                }.joinToString("\n") + "\n\nDis « garde la n° X comme personnage $nom » pour l'enregistrer.", direct = true)
            }
            "personnages_liste" -> {
                val l = Personnages.tous(app)
                ToolResult(if (l.isEmpty()) "Aucun personnage récurrent enregistré. Exemple : « crée le personnage Brennos, un vieux chef gaulois à la barbe grise ».\n" +
                    "Personnage historique : « cherche le personnage Vercingétorix »."
                    else "# 🧑‍🎨 Tes personnages récurrents\n" + l.joinToString("\n") { Personnages.ligne(it) } + "\n\n[🧑‍🎨 Voir mes personnages](jarvis://ecran/personnages)", direct = true)
            }
            "personnage_proposer" -> {
                val idee = a.optString("idee").trim()
                if (idee.isBlank()) return ToolResult("Quel esprit pour ces personnages ? (ex. « un duo de Gaulois drôles et attachants »)")
                val avis = Personnages.refusProteges(Personnages.proteges(idee))
                // TES mots exacts (l'IA qui appelle l'outil résume parfois la demande et en perd des détails).
                val phrase = derniereDemande()
                val brief = if (phrase.isNotBlank() && !idee.contains(phrase.take(60), ignoreCase = true)) "$idee\n(mots exacts de l'utilisateur : $phrase)" else idee
                val (l, erreurs) = Personnages.proposer(app, brief, a.optString("nombre").filter { it.isDigit() }.toIntOrNull() ?: 4)
                if (l.isEmpty()) return ToolResult("❌ Aucun design n'a pu être dessiné : ${erreurs.joinToString(" ; ").take(300)}", direct = true)
                ToolResult((if (avis.isNotBlank()) "ℹ️ Designs 100 % originaux : je ne pars d'aucun personnage existant.\n\n" else "") +
                    "# 🎨 Personnages proposés — « ${idee.take(60)} »\n\n" + l.joinToString("\n\n") { p ->
                        "**${p.numero}. ${p.nom}** — ${p.resume}\n![${p.nom}](jarvis-img:${java.io.File(p.image).name})"
                    } + (if (erreurs.isNotEmpty()) "\n\n⚠️ ${erreurs.size} design(s) non dessiné(s) : ${erreurs.joinToString(" ; ").take(200)}" else "") +
                    "\n\n➡️ Dis « je garde le 2 » (ou « garde le 2 et appelle-le … »). Rien n'est enregistré avant ton choix ; " +
                    "ensuite il n'apparaîtra que dans les vidéos où tu le demandes.", direct = true)
            }
            "personnage_avatar" -> {
                val p = Personnages.trouver(app, a.optString("nom").trim())
                    ?: Personnages.cites(app, derniereDemande()).firstOrNull()
                    ?: return ToolResult("Quel personnage ? Tes personnages : " + Personnages.tous(app).joinToString { it.nom }.ifBlank { "aucun (crée-en un d'abord)" })
                // Le texte entre guillemets de TA phrase prime (l'IA qui appelle l'outil le résume parfois).
                val texte = Personnages.texteCite(derniereDemande()).ifBlank { a.optString("texte").trim() }
                if (texte.length < 3) return ToolResult("Quel texte ${p.nom} doit-il dire ? (mets-le entre guillemets « … »)")
                // Voix : celle demandée (retenue pour la suite), sinon celle déjà retenue, sinon d'après son caractère.
                val demandee = a.optString("voix").trim()
                val profil = (if (demandee.isNotBlank()) fr.dd.jarvis.voice.VoixNaturelle.trouver(demandee) else null)
                    ?.also { Personnages.definirVoix(app, p.nom, it.voix) }
                val voix = profil?.voix ?: p.voix.ifBlank { fr.dd.jarvis.voice.VoixNaturelle.trouver(p.resume + " " + p.description)?.voix ?: "Achird" }
                val style = "Tu es ${p.nom}${if (p.resume.isNotBlank()) " : ${p.resume}" else ""}. Dis ce texte face caméra, de façon vivante et expressive, " +
                    "comme un personnage de dessin animé qui parle à son public. " + (profil?.style ?: fr.dd.jarvis.voice.VoixNaturelle.PERSONNAGES.firstOrNull { it.voix == voix }?.style.orEmpty()) +
                    " Parle en français, débit naturel ; dis le texte exactement, sans rien ajouter ; ne prononce jamais la ponctuation ni les symboles."
                val d = Montage.Demande(
                    sujet = "${p.nom} dit un texte face caméra", dureeS = Personnages.dureeAvatar(texte), format = "vertical",
                    musique = a.optString("musique").ifBlank { "aucune" }, voixOff = texte, textes = false,
                    // Sous-titres seulement si TU les demandes (« avec sous-titres »).
                    // (le texte à dire, entre guillemets, ne compte pas : « … les sous-titres … » n'en demande pas)
                    sousTitres = derniereDemande().replace(Regex("«[^»]*»|\"[^\"]*\"|“[^”]*”"), " ").let { phrase ->
                        if (phrase.isNotBlank()) sousTitresDemandes(phrase) else vraiArg(a, "sous_titres")
                    },
                    tiktok = true, plans = "images",
                    brouillon = app.store.tiktokPublication.value && TikTok.envoiAutorise(app), personnages = listOf(p.nom), demande = derniereDemande(),
                    avatar = p.nom, voixAvatar = voix, styleAvatar = style, decor = a.optString("decor").trim())
                ToolResult(Montage.lancer(app, d), direct = true)
            }
            "personnage_choisir" -> {
                val numero = a.optString("numero").filter { it.isDigit() }.toIntOrNull() ?: return ToolResult("Quel numéro gardes-tu ?")
                val p = Personnages.choisir(app, numero, a.optString("nom"))
                ToolResult("🧑‍🎨 Personnage « ${p.nom} » enregistré.\n![${p.nom}](jarvis-img:${Personnages.apercu(p)})\n\n" +
                    "Il n'apparaîtra que quand tu le demandes, avec exactement cette apparence : « fais une vidéo TikTok avec ${p.nom} … »." + "\n\n[🧑‍🎨 Voir mes personnages](jarvis://ecran/personnages)", direct = true)
            }
            "video_etat" -> ToolResult(Montage.etat(app), direct = true)
            "personnage_supprimer" -> ToolResult(if (Personnages.supprimer(app, a.optString("nom"))) "🗑️ Personnage « ${a.optString("nom").trim()} » supprimé." else "Aucun personnage « ${a.optString("nom").trim()} ».", direct = true)
            "tiktok_horaires" -> ToolResult(TikTokEtude.horaires(app), direct = true)
            "tiktok_idees_concurrents" -> ToolResult(TikTokEtude.ideesConcurrents(app, a.optString("comptes").trim(),
                a.optString("approfondir").filter { it.isDigit() }.toIntOrNull() ?: 2), direct = true)
            else -> ToolResult("Outil TikTok inconnu.")
        }
    }
}
