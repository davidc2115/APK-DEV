package fr.dd.jarvis.ai

import fr.dd.jarvis.voice.VoixNaturelle
import org.json.JSONObject

/**
 * HISTOIRE : un vrai court-métrage d'animation à partir de l'histoire que tu donnes, avec tes personnages enregistrés.
 * Le scénario est découpé en plans (lieu, cadrage, qui parle, réplique) ; chaque personnage a SA voix, sa bouche bouge
 * quand il parle, ses ailes / sa queue bougent, les plans d'action sont animés par IA quand le quota le permet.
 * Ici : la logique pure (consigne, lecture du scénario, voix, durées, prompts) ; le montage est dans [Montage].
 */
object Histoire {
    data class Plan(val lieu: String, val visuel: String, val personnages: List<String>, val parle: String, val replique: String,
                    val ton: String, val action: Boolean, val dureeS: Double,
                    /** Texte à afficher à l'écran dans ce plan : seulement quand ton histoire le demande (« Texte à l'écran : … »). */
                    val ecran: String = "",
                    /** Ce qui bouge pendant le plan (anglais), pour l'animation IA ; vide = déduit du visuel. */
                    val animation: String = "",
                    /** Durée imposée par TON découpage (« Plan 3 – 5 à 7 secondes ») : gardée telle quelle. */
                    val fixe: Boolean = false,
                    /** SCÈNE DE 10 S (option des séries) : un plan continu d'environ 10 s, animé sur toute sa durée. */
                    val long: Boolean = false)
    data class Scenario(val titre: String, val legende: String, val style: String, val lieux: Map<String, String>,
                        val figurants: Map<String, String>, val voix: Map<String, String>, val plans: List<Plan>,
                        /** Musique de fond instrumentale (anglais) quand le film n'a pas de dialogue. */
                        val musique: String = "")

    /** Plan tel que TU l'as écrit dans ton découpage : numéro, scène, décor, minutage, description. */
    data class PlanEcrit(val numero: Int, val scene: String, val decor: String, val debutS: Double, val finS: Double, val texte: String) {
        val dureeS: Double get() = (finS - debutS).takeIf { it > 0 } ?: 3.0
        /**
         * Une réplique entre guillemets dans ce plan : la seule chose qui peut être dite. Au moins deux mots, ou annoncée
         * par « : » — un mot seul entre guillemets décrit un geste (« un geste de « chut » »), pas une réplique.
         */
        val aDesRepliques: Boolean get() = REPLIQUE.containsMatchIn(texte)
    }

    private val REPLIQUE = Regex("«\\s*[^»\\s]+(?:\\s+[^»\\s]+)+\\s*»|\"\\s*[^\"\\s]+(?:\\s+[^\"\\s]+)+\\s*\"|“\\s*[^”\\s]+(?:\\s+[^”\\s]+)+\\s*”|:\\s*[«\"“][^»\"”]{2,}[»\"”]")
    private val SCENE = Regex("(?iu)^\\s*sc[èeé]ne\\s*\\d+\\s*[–—:\\-.]?\\s*(.*)$")
    private val PLAN = Regex("(?iu)^\\s*plan\\s*(\\d+)\\b\\s*[–—:\\-(.]*\\s*(?:de\\s*)?(?:(\\d+(?:[.,]\\d+)?)\\s*(?:s|sec(?:ondes?)?)?\\s*(?:à|a|-|–|—)\\s*(\\d+(?:[.,]\\d+)?)\\s*(?:s|sec(?:ondes?)?)\\b)?[)\\s:.–—-]*(.*)$")
    private val MINUTAGE = Regex("(?iu)^\\s*(\\d+(?:[.,]\\d+)?)\\s*(?:s|sec(?:ondes?)?)?\\s*(?:à|a|-|–|—)\\s*(\\d+(?:[.,]\\d+)?)\\s*(?:s|sec(?:ondes?)?)\\b\\s*(?:\\(([^)]*)\\))?\\s*[:–—-]?\\s*(.*)$")

    /**
     * Ton DÉCOUPAGE plan par plan (« SCÈNE 1 – … », « Décor : … », « Plan 3 – 5 à 7 secondes » ou « 0-3s : … ») ; null s'il
     * n'y en a pas (moins de 3 plans). Avec un découpage, la vidéo le suit À LA LETTRE : chaque plan, dans l'ordre, avec
     * sa durée — rien d'ajouté (ni réplique, ni narration), rien de retiré.
     */
    fun decoupage(texte: String): List<PlanEcrit>? {
        val plans = mutableListOf<PlanEcrit>()
        var scene = ""; var decor = ""
        var enDecor = false
        var courant: Triple<Int, Pair<Double?, Double?>, StringBuilder>? = null
        fun nombre(s: String?) = s?.replace(',', '.')?.toDoubleOrNull()
        fun clore() {
            val c = courant ?: return
            plans += PlanEcrit(c.first, scene, decor.trim(), c.second.first ?: -1.0, c.second.second ?: -1.0, c.third.toString().trim())
            courant = null
        }
        for (brute in texte.replace("\r", "").lines()) {
            val l = brute.trim()
            if (l.isEmpty()) { enDecor = false; continue }
            if (Regex("^-{3,}$|^_{3,}$|^\\*{3,}$").matches(l)) { clore(); enDecor = false; continue }
            val titre = SCENE.find(l)
            if (titre != null) { clore(); scene = titre.groupValues[1].trim(); decor = ""; enDecor = false; continue }
            if (Regex("(?i)^d[ée]cor\\s*:").containsMatchIn(l)) { clore(); decor = l.substringAfter(':').trim(); enDecor = true; continue }
            if (Regex("(?i)^dur[ée]e\\s*:").containsMatchIn(l)) { enDecor = false; continue }
            val plan = PLAN.find(l)
            val minutage = if (plan == null) MINUTAGE.find(l) else null
            when {
                plan != null -> { clore(); enDecor = false
                    courant = Triple(plan.groupValues[1].toInt(), nombre(plan.groupValues[2]) to nombre(plan.groupValues[3]), StringBuilder(plan.groupValues[4].trim())) }
                minutage != null -> { clore(); enDecor = false
                    courant = Triple(plans.size + 1, nombre(minutage.groupValues[1]) to nombre(minutage.groupValues[2]),
                        StringBuilder(listOf(minutage.groupValues[3], minutage.groupValues[4]).filter { it.isNotBlank() }.joinToString(" : "))) }
                courant != null -> courant!!.third.append(if (courant!!.third.isEmpty()) "" else "\n").append(l)
                enDecor || decor.isNotEmpty() -> decor += (if (decor.isEmpty()) "" else " ") + l   // suite du décor (« le chien est visible… »)
            }
        }
        clore()
        val utiles = plans.filter { it.texte.isNotBlank() }
        if (utiles.size < 3) return null
        // Minutage manquant : à la suite du précédent (3 s par défaut).
        var t = 0.0
        return utiles.map { p ->
            val debut = if (p.debutS >= 0) p.debutS else t
            val fin = if (p.finS > debut) p.finS else debut + 3.0
            t = fin
            p.copy(debutS = debut, finS = fin)
        }.take(40)
    }

    const val NARRATEUR = "narrateur"
    private const val STYLE_DEFAUT = "high-end 3D animated feature film render, expressive faces with big readable eyes, hyper-detailed realistic materials " +
        "and textures, cinematic lighting with rim light, shallow depth of field, rich saturated colours, emotional dramatic mood"

    /**
     * Rendu des micro-dramas « fruit story » qui marchent (Pixar / DreamWorks, matières réelles, lumière de cinéma), ajouté à
     * CHAQUE plan quel que soit le style du film ou de la série : images moins plastiques et moins sombres.
     */
    internal const val QUALITE = "Premium 3D animated feature film still (Pixar / Illumination quality): clean, appealing character design with " +
        "readable faces, large expressive eyes and strong eyebrows; bright, well-exposed image with a soft key light on every face, warm practical " +
        "lights and volumetric light beams; detailed lived-in set full of story props, depth with foreground and background elements; rich, " +
        "vivid colours. Non-human characters keep the real material of what they are, visible on face and body with clear human-like features: " +
        "natural fruit skin texture, cut-gemstone facets (crisp, clean polished low-poly facets with a dry satin finish and subtle sparkle), " +
        "pearl lustre, glass, metal… Fashionable modern outfits and accessories, plain unmarked surfaces without writing. " +
        "Original character designs only. "

    /** Gros plan (visage, réaction) : cadré serré, dessiné sans la plaque du décor, qui imposait le plan large du lieu. */
    internal fun grosPlan(p: Plan): Boolean =
        Regex("(?i)\\b(extreme close|close-up|closeup|close up|gros plan|tight shot|face shot|portrait shot)").containsMatchIn(p.visuel)

    /** Émotion qui mérite des larmes à l'image (« en larmes », « triste », « bouleversé »…). */
    internal fun emu(p: Plan): Boolean =
        Regex("(?i)(larme|pleur|sanglot|triste|bris[ée]|d[ée]sesp[ée]r|boulevers|[ée]mu|tears|crying|sob)").containsMatchIn("${p.ton} ${p.visuel}")

    /**
     * Ta phrase demande-t-elle une HISTOIRE (scènes, dialogues entre personnages) plutôt qu'une vidéo classique ?
     * « histoire », « épisode », « court-métrage », « dialogue »… avec au moins un de tes personnages, ou des répliques
     * entre guillemets avec un personnage. « Une vidéo sur l'histoire de France » (sans personnage) : non.
     */
    fun demandee(phrase: String, personnagesCites: Int): Boolean {
        if (decoupage(phrase) != null) return true   // découpage plan par plan : toujours un film fidèle
        val p = phrase.lowercase()
        val motCle = Regex("\\b(histoires?|[ée]pisodes?|courts?[- ]?m[ée]trages?|dessins? anim[ée]s?|dialogues?|r[ée]pliques?|sc[èe]nes?|saga|conte)\\b").containsMatchIn(p)
        val repliques = Regex("«[^»]{3,}»|\"[^\"]{3,}\"|“[^”]{3,}”").findAll(phrase).count()
        return personnagesCites > 0 && (motCle || repliques >= 2) ||
            Regex("\\b([ée]pisodes?|courts?[- ]?m[ée]trages?)\\b").containsMatchIn(p) && repliques >= 1
    }

    /** Nombre de plans visé pour [dureeS] secondes (un plan toutes les ~3,5 s, de 6 à 20). */
    fun nbPlans(dureeS: Int) = (dureeS / 3.5).toInt().coerceIn(if (dureeS < 20) 2 else 6, 20)   // épisode éclair de 10 s : 2 ou 3 plans

    /** Voix proposées au scénariste : celles du catalogue de JARVIS, avec leur caractère. */
    private fun catalogueVoix() = VoixNaturelle.PERSONNAGES.joinToString("\n") { "- ${it.voix} : ${it.nom} (${it.groupe.lowercase()})" }

    fun consigne(personnages: List<Personnages.Personnage>, dureeS: Int): String = """
Tu es scénariste et réalisateur de courts-métrages d'animation pour TikTok : rendu de film d'animation 3D, personnages très expressifs, dialogues vivants et drôles, rythme rapide.
L'utilisateur te donne une HISTOIRE : adapte-la fidèlement en une suite de PLANS, comme le découpage d'un vrai court-métrage, sans en changer le sens ni la fin.

PERSONNAGES ENREGISTRÉS (écris EXACTEMENT ces noms ; leur apparence ne change jamais d'un plan à l'autre) :
${personnages.joinToString("\n") { "- ${it.nom} : ${it.description.take(420)}" }.ifBlank { "(aucun : invente les personnages dont l'histoire a besoin, dans « figurants »)" }}
Personnages secondaires (serveur, passant, voisin…) : invente-les si l'histoire en a besoin, décris leur apparence en anglais dans « figurants » (même style que le film) ; ils peuvent parler.

RÈGLES
- Environ ${nbPlans(dureeS)} plans pour ~$dureeS s ; chaque plan dure 2 à 5 s.
- Premier plan = accroche (situation intrigante ou drôle dès la 1re seconde), tension qui monte, chute ou rebondissement à la fin.
- Une seule voix par plan : « parle » = le nom de celui qui parle, « replique » = ce qu'il dit, en français oral et naturel, 3 à 12 mots, avec de l'émotion (une réplique plus longue = DEUX plans qui se suivent : la première moitié, puis la suite dans un autre cadrage). Pas de narration descriptive ; « parle »: "$NARRATEUR" seulement si c'est indispensable.
- Les personnages parlent presque tout le temps : au plus un plan sur cinq sans parole (« parle »: "", « replique »: ""), et il dure 2 s au plus. Une action longue (examiner la terre, marcher…) est COMMENTÉE par celui qui la fait (« Regarde ce que j'ai trouvé ! »). « action »: true quand quelque chose bouge vraiment (courir, tomber, voler, manger…).
- Découpage de VRAI film : alterne plans larges (action, les deux personnages), plans moyens et champ / contrechamp pendant un dialogue (celui qui parle cadré en plan rapproché, l'autre de dos ou de profil au bord de l'image, ou absent).
- Rythme de micro-drama TikTok (fruit story) : on entre EN PLEINE SITUATION (accusation, découverte, arrivée fracassante), puis déni ou mensonge qui aggrave tout, preuve ou RÉVÉLATION, et chute ou cliffhanger. Au moins un plan sur trois est un GROS PLAN (« close-up » dans le visuel) sur une réaction forte : choc, larmes, colère, sourire en coin ; varie les angles (plongée, contre-plongée, par-dessus l'épaule). Si l'histoire le permet, au moins 2 lieux pour 30 s ou plus.
- « visuel » EN ANGLAIS : qui est dans le plan (par son nom), ce qu'il fait, son expression, le cadrage (close-up, medium shot, wide shot), l'angle et un mouvement visible (gestes, marche, vent dans les cheveux…). Chaque personnage n'apparaît qu'UNE fois dans l'image. Celui qui parle est tourné vers la caméra ou de trois quarts, visage bien visible et grand, BOUCHE FERMÉE (sa bouche est animée ensuite). Jamais de texte dans l'image.
- « animation » EN ANGLAIS : ce qui bouge PENDANT le plan, dans l'ordre et concrètement (« he storms in, slams the box on the table and points at her; she jumps back »), mouvement de caméra compris. Au moins UNE ACTION DU CORPS bien visible mais MESURÉE par plan, à vitesse modérée et sur place (faire un ou deux pas, se tourner vers l'autre, se pencher, prendre / ouvrir / poser un objet, un geste ample des bras, reculer d'un pas) — pas seulement une expression du visage. PAS d'action rapide ou violente : saut, course, chute, coup de pied, lancer, tourbillon, ni personnage qui fonce vers la caméra (les moteurs vidéo gratuits les transforment en taches floues et en corps déformés).
- « personnages » : les personnages ENREGISTRÉS visibles dans le plan.
- « lieu » : identifiant court ; tous les plans d'un même lieu ont le même identifiant (même décor). Décris chaque lieu une seule fois dans « lieux », en anglais (décor, époque, lumière, couleurs).
- « style » EN ANGLAIS : un seul rendu pour tout le film (ex. « $STYLE_DEFAUT »).
- « voix » : pour chaque personnage qui parle (et "$NARRATEUR" s'il parle), une voix de cette liste ; des voix DIFFÉRENTES pour des personnages différents, assorties à leur âge et leur caractère :
${catalogueVoix()}
- « ton » : comment la réplique est dite (étonné, chuchoté, en colère, mort de rire, fier…).
- Si l'histoire donne des répliques entre guillemets, garde-les MOT POUR MOT ; si elle donne un minutage (0-3 s, 3-20 s…), respecte-le.
- « ecran » : texte à afficher à l'écran dans ce plan UNIQUEMENT si l'histoire le demande explicitement (« Texte à l'écran : … ») ; sinon "".
- Aucun personnage, marque ou œuvre existants protégés : seulement tes personnages et des figurants originaux.

Réponds UNIQUEMENT par ce JSON :
{"titre": "...", "legende": "légende TikTok accrocheuse + 3 à 5 hashtags", "style": "...", "lieux": {"rue": "..."}, "figurants": {"Le serveur": "..."},
 "voix": {"Nom": "Puck"}, "plans": [{"lieu": "rue", "visuel": "...", "animation": "...", "personnages": ["Nom"], "parle": "Nom", "replique": "...", "ton": "...", "action": false, "duree": 3, "ecran": ""}]}
""".trim()

    private fun cle(s: String) = Personnages.slug(s)

    /** Nom canonique d'un personnage du scénario : enregistré, narrateur, figurant, ou tel quel. */
    internal fun canonique(nom: String, personnages: List<Personnages.Personnage>, figurants: Collection<String>): String {
        val n = nom.trim().trim('"', '«', '»').trim()
        if (n.isBlank()) return ""
        if (cle(n) in setOf("narrateur", "narrator", "voix-off", "voix-off-narrateur")) return NARRATEUR
        personnages.firstOrNull { cle(it.nom) == cle(n) }?.let { return it.nom }
        Personnages.cites(personnages, n).firstOrNull()?.let { return it.nom }
        figurants.firstOrNull { cle(it) == cle(n) }?.let { return it }
        // Prénom seul (« Gérard » pour « Gérard Nöel ») : le personnage enregistré, s'il est le seul à le porter.
        cle(n).split('-').first().takeIf { it.length >= 3 && '-' !in cle(n) }?.let { prenom ->
            personnages.filter { cle(it.nom).split('-').first() == prenom }.singleOrNull()?.let { return it.nom }
        }
        return n
    }

    /** Scénario lu dans la réponse du scénariste ; null s'il est inexploitable. */
    fun lire(reponse: String, personnages: List<Personnages.Personnage>): Scenario? = runCatching {
        val o = JSONObject(reponse.substring(reponse.indexOf('{'), reponse.lastIndexOf('}') + 1))
        fun dico(k: String): Map<String, String> = o.optJSONObject(k)?.let { j -> j.keys().asSequence().associateWith { j.optString(it).trim() } }.orEmpty()
        val figurants = dico("figurants").filterKeys { it.isNotBlank() }
        val lieux = dico("lieux")
        val a = o.optJSONArray("plans") ?: return null
        val plans = (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { planDe(it, personnages, figurants) } }.take(40)
        if (plans.isEmpty()) return null
        val voix = dico("voix").mapKeys { (k, _) -> canonique(k, personnages, figurants.keys) }.filterKeys { it.isNotBlank() }
        Scenario(o.optString("titre").trim().ifBlank { "Histoire" }, o.optString("legende").trim(), o.optString("style").trim().ifBlank { STYLE_DEFAUT },
            lieux, figurants, voix, plans)
    }.getOrNull()

    /** Un plan du JSON du scénariste ; null sans visuel. */
    private fun planDe(p: JSONObject, personnages: List<Personnages.Personnage>, figurants: Map<String, String>): Plan? {
        val visuel = p.optString("visuel").trim()
        if (visuel.isBlank()) return null
        var parle = canonique(p.optString("parle"), personnages, figurants.keys)
        var replique = p.optString("replique").trim().trim('"', '«', '»', '“', '”').trim()
        if (parle.isBlank() || replique.isBlank()) { parle = ""; replique = "" }
        val noms = p.optJSONArray("personnages")?.let { l -> (0 until l.length()).map { l.optString(it) } }.orEmpty()
        // Présents : ceux que le scénariste a listés, celui qui parle, et tout personnage enregistré que le visuel nomme (sans
        // cela, sa fiche et sa description n'étaient pas données au dessin : il était réinventé).
        val presents = (noms + parle + Personnages.cites(personnages, visuel).map { it.nom })
            .map { canonique(it, personnages, figurants.keys) }.filter { n -> personnages.any { it.nom == n } }.distinct()
        return Plan(p.optString("lieu").trim().ifBlank { "lieu" }, visuel, presents, parle, replique, p.optString("ton").trim(),
            p.optBoolean("action", false) && replique.isBlank(), p.optDouble("duree", 3.0).let { if (it.isNaN()) 3.0 else it }.coerceIn(1.5, 6.0),
            p.optString("ecran").trim().trim('"', '«', '»').trim().take(80), p.optString("animation").trim().take(700))
    }

    // ------------------------------------------------------------------ découpage fidèle

    /**
     * Consigne quand TU as écrit le découpage plan par plan : le scénariste ne réécrit rien, il TRADUIT chaque plan pour
     * le dessin et l'animation (anglais), un pour un, et fixe l'apparence des personnages non enregistrés.
     */
    fun consigneFidele(personnages: List<Personnages.Personnage>, n: Int, avecRepliques: Boolean): String = """
Tu es réalisateur de films d'animation. L'utilisateur a écrit lui-même le DÉCOUPAGE EXACT de sa vidéo : $n plans numérotés, avec leur décor, leurs gestes, leurs expressions et leurs mouvements de caméra. Ta seule mission : le TRADUIRE fidèlement, plan par plan, pour le générateur d'images et l'animateur IA.

PERSONNAGES ENREGISTRÉS (écris EXACTEMENT ces noms ; leur apparence ne change jamais) :
${personnages.joinToString("\n") { "- ${it.nom} : ${it.description.take(420)}" }.ifBlank { "(aucun)" }}

RÈGLES ABSOLUES
- EXACTEMENT $n plans, dans le même ordre, avec SON numéro (« n ») : n'en ajoute, n'en retire, n'en fusionne aucun. Le dernier plan est aussi important que le premier.
- Rien d'inventé : aucune réplique, aucune narration, aucun personnage, objet, lieu ou péripétie qu'il n'a pas écrits. ${if (avecRepliques) "« parle » / « replique » : seulement les répliques qu'il a écrites entre guillemets, MOT POUR MOT, dans le plan où il les a mises ; sinon vides." else "« parle » et « replique » restent VIDES partout (il n'a écrit aucune réplique)."}
- « visuel » EN ANGLAIS : l'image de DÉBUT du plan avec TOUT ce qu'il décrit : décor, qui est où, posture, gestes, expression du visage, objets, cadrage (close-up, medium shot, wide shot) et angle de caméra. Nomme chaque personnage à chaque fois (son nom enregistré, ou toujours le même nom court de figurant).
- « animation » EN ANGLAIS : ce qui bouge PENDANT le plan, dans l'ordre et concrètement (« she turns around quickly, frowns and points the wooden spoon at him; he steps back and raises both hands »), y compris le mouvement de caméra. C'est ce que l'animateur IA va jouer : rien d'abstrait. Chaque plan contient au moins UNE ACTION DU CORPS bien visible mais MESURÉE, à vitesse modérée et sur place (un ou deux pas, se tourner, se pencher, prendre / ouvrir / poser un objet, un geste ample) — pas seulement une expression du visage ; PAS de saut, course, chute, coup, lancer, ni personnage qui fonce vers la caméra (déformations garanties avec les moteurs gratuits).
- « personnages » : les personnages ENREGISTRÉS visibles dans le plan. Ses personnages enregistrés jouent les rôles qu'il leur donne dans sa demande (ex. « l'homme, c'est David ; le chien, c'est Athos ») ; un rôle sans personnage enregistré devient un figurant.
- « figurants » : chaque personnage NON enregistré (la femme, l'homme, un animal…) avec UNE apparence fixe en anglais d'après son texte (âge, cheveux, yeux, morphologie, race de l'animal, couleurs) et une tenue précise que tu choisis si elle n'est pas décrite — identique dans TOUS les plans. Exemple : {"Emma": "young woman, long wavy blond hair, blue eyes, slim, light green cardigan over a white t-shirt, jeans"}.
- « lieu » : un identifiant par décor (le même pour tous les plans de ce décor) ; « lieux » : chaque décor décrit en anglais d'après son texte (couleurs, meubles, matières, lumière).
- « musique » EN ANGLAIS : musique de fond instrumentale (sans voix) qui suit l'ambiance de l'histoire : genre, instruments, tempo (ex. « playful romantic comedy score, pizzicato strings, warm piano, 100 bpm »).
- « ecran » : texte à afficher seulement s'il le demande (« Texte à l'écran : … ») ; sinon "".
- « style » EN ANGLAIS : un seul rendu pour tout le film (ex. « $STYLE_DEFAUT »).
- Aucun personnage, marque ou œuvre existants protégés.

Réponds UNIQUEMENT par ce JSON :
{"titre": "...", "legende": "légende TikTok + 3 à 5 hashtags", "style": "...", "musique": "...", "lieux": {"cuisine": "..."}, "figurants": {"Emma": "..."}, "voix": {},
 "plans": [{"n": 1, "lieu": "cuisine", "visuel": "...", "animation": "...", "personnages": [], "parle": "", "replique": "", "ton": "", "action": true, "ecran": ""}]}
""".trim()

    /** Ton découpage, plan par plan, tel que le scénariste doit le traduire. */
    fun demandeFidele(ecrits: List<PlanEcrit>, demande: String): String = buildString {
        if (demande.isNotBlank()) append("SA DEMANDE : ${demande.take(600)}\n\n")
        append("SON DÉCOUPAGE (${ecrits.size} plans, ${"%.0f".format(ecrits.last().finS)} s) :\n")
        var scene = ""
        for (e in ecrits) {
            if (e.scene != scene) { scene = e.scene; append("\n=== SCÈNE : ${e.scene}${if (e.decor.isNotBlank()) " — Décor : ${e.decor}" else ""}\n") }
            append("PLAN ${e.numero} (${"%.1f".format(e.debutS)} → ${"%.1f".format(e.finS)} s) :\n${e.texte.take(1200)}\n")
        }
    }

    /**
     * Scénario d'un découpage : chaque plan écrit → un plan traduit (par son numéro, sinon dans l'ordre), avec SA durée ;
     * aucune réplique hors guillemets. null si moins de 80 % des plans sont traduits (nouvel essai).
     */
    fun lireFidele(reponse: String, personnages: List<Personnages.Personnage>, ecrits: List<PlanEcrit>): Scenario? = runCatching {
        val base = lire(reponse, personnages) ?: return null
        val o = JSONObject(reponse.substring(reponse.indexOf('{'), reponse.lastIndexOf('}') + 1))
        val a = o.optJSONArray("plans") ?: return null
        val parNumero = HashMap<Int, Plan>()
        val dansLOrdre = mutableListOf<Plan>()
        for (i in 0 until a.length()) {
            val j = a.optJSONObject(i) ?: continue
            val p = planDe(j, personnages, base.figurants) ?: continue
            dansLOrdre += p
            j.optInt("n", 0).takeIf { it > 0 }?.let { parNumero[it] = p }
        }
        val traduits = ecrits.mapIndexed { i, e ->
            (parNumero[e.numero] ?: dansLOrdre.getOrNull(i)?.takeIf { dansLOrdre.size == ecrits.size })?.let { p ->
                p.copy(dureeS = e.dureeS.coerceIn(1.0, 8.0), fixe = true, action = true,
                    parle = if (e.aDesRepliques) p.parle else "", replique = if (e.aDesRepliques) p.replique else "")
            }
        }
        if (traduits.count { it != null } < ecrits.size * 0.8) return null
        val lieuParDefaut = dansLOrdre.firstOrNull()?.lieu ?: "lieu"
        base.copy(plans = traduits.mapIndexed { i, p ->
            p ?: Plan(lieuParDefaut, ecrits[i].texte.replace("\n", " ").take(600), emptyList(), "", "", "", true, ecrits[i].dureeS.coerceIn(1.0, 8.0), fixe = true)
        }, musique = o.optString("musique").trim().take(300))
    }.getOrNull()

    /**
     * Voix de chaque personnage qui parle : celle retenue pour un personnage enregistré, sinon celle proposée par le
     * scénariste, sinon d'après sa description — et jamais la même voix pour deux personnages (même genre si possible).
     */
    fun voix(sc: Scenario, personnages: List<Personnages.Personnage>, narrateur: String = "Alnilam"): Map<String, String> {
        val parlants = sc.plans.map { it.parle }.filter { it.isNotBlank() }.distinct()
        val prises = mutableSetOf<String>()
        val out = LinkedHashMap<String, String>()
        fun valide(v: String?) = v?.trim()?.takeIf { it in VoixNaturelle.CATALOGUE }
        for (qui in parlants) {
            val p = personnages.firstOrNull { it.nom == qui }
            val description = p?.let { it.resume + " " + it.description } ?: sc.figurants[qui].orEmpty()
            val voulue = valide(p?.voix) ?: valide(sc.voix[qui]) ?: (if (qui == NARRATEUR) narrateur else null)
                ?: VoixNaturelle.trouver("$qui $description")?.voix?.let { valide(it) } ?: "Achird"
            val genre = VoixNaturelle.CATALOGUE[voulue]?.first
            val choisie = if (voulue !in prises) voulue
                else VoixNaturelle.CATALOGUE.entries.firstOrNull { it.key !in prises && it.value.first == genre }?.key
                    ?: VoixNaturelle.CATALOGUE.keys.firstOrNull { it !in prises } ?: voulue
            prises += choisie
            out[qui] = choisie
        }
        return out
    }

    /** Consigne d'interprétation d'une réplique pour la voix Gemini. */
    fun styleReplique(qui: String, description: String, ton: String, voix: String): String {
        val caractere = VoixNaturelle.PERSONNAGES.firstOrNull { it.voix == voix }?.style.orEmpty()
        return (if (qui == NARRATEUR) "Tu es le narrateur d'un court-métrage d'animation. " else "Tu es $qui${if (description.isNotBlank()) " (${description.take(160)})" else ""}, personnage d'un court-métrage d'animation. ") +
            "Dis cette réplique${if (ton.isNotBlank()) " sur un ton $ton" else ""}, de façon très vivante, naturelle et expressive, comme un comédien de doublage. " +
            caractere + " Parle en français ; dis exactement le texte, sans rien ajouter ; ne prononce jamais la ponctuation ni les symboles."
    }

    /**
     * Durée d'un plan (ms) : sa réplique entière + une respiration ; un plan SANS parole est bref (1,8 à 2,8 s) — un long
     * plan muet donnait l'impression que les paroles avaient disparu.
     */
    fun dureePlan(p: Plan, repliqueMs: Long?): Long {
        // Scène de 10 s : la durée prévue (8 à 10 s), allongée seulement si la réplique est plus longue.
        if (p.long) return maxOf((p.dureeS * 1000).toLong().coerceIn(SCENE_LONGUE_MS - 2_000L, SCENE_LONGUE_MS), (repliqueMs ?: 0L) + 600L)
        // Durée de TON découpage : exacte (allongée seulement si une réplique écrite est plus longue).
        if (p.fixe) return maxOf((p.dureeS * 1000).toLong().coerceIn(800L, 8_000L), (repliqueMs ?: 0L) + 300L)
        val prevue = (p.dureeS * 1000).toLong().coerceIn(1_800L, 6_000L)
        return if (repliqueMs != null && repliqueMs > 0) maxOf(repliqueMs + 450L, if (p.action) prevue else 1_600L) else prevue.coerceAtMost(MUET_MAX_MS)
    }

    /** Durée d'une scène longue (option « scènes de 10 secondes » des séries). */
    const val SCENE_LONGUE_MS = 10_000L

    /** Règles du scénariste quand chaque plan est une scène continue de 10 s. */
    internal const val REGLES_SCENES_LONGUES = """
SCÈNES DE 10 SECONDES (prioritaire sur la durée des plans ci-dessus) : chaque plan est une SCÈNE CONTINUE d'environ 10 s (« duree »: 10), dans un seul lieu, filmée d'un seul tenant comme dans un vrai film.
- Une action qui se déroule du début à la fin de la scène (entrer, traverser la pièce, s'approcher, poser un objet, se retourner, éclater en sanglots…), avec un mouvement de caméra qui l'accompagne.
- Au plus UNE réplique par scène (jusqu'à 25 mots), dite pendant l'action ; si un autre personnage répond, c'est la scène suivante (son contrechamp).
- « animation » EN ANGLAIS : le déroulé de la scène sur 10 s, dans l'ordre (« at first…, then…, finally… »), mouvement de caméra compris.
- Nombre de scènes : la durée visée divisée par 10 (une scène peut durer 8 à 10 s)."""

    /** Durée maximale d'un plan sans parole. */
    const val MUET_MAX_MS = 2_800L

    /**
     * Consigne d'ANIMATION IA d'un plan : le personnage qui parle parle vraiment (bouche, visage, gestes), tourné vers
     * celui à qui il parle ; un plan d'action bouge ; personnages, style et décor gardés à l'identique.
     */
    fun promptAnimation(p: Plan): String {
        val autres = p.personnages.filter { it != p.parle }
        val jeu = if (p.parle.isNotBlank() && p.parle != NARRATEUR)
            "${p.parle} is talking${if (autres.isNotEmpty()) " to ${autres.joinToString(" and ")}" else ""}: mouth opening and closing naturally as if speaking, " +
                "expressive face${if (p.ton.isNotBlank()) " (${p.ton})" else ""}, broad expressive hand gestures, leaning and turning the whole body while talking" +
                (if (autres.isNotEmpty()) ", ${autres.joinToString(" and ")} listening and reacting" else "") + ". "
        else "Lively natural motion of the characters. "
        // Mouvements écrits plan par plan (ton découpage) : c'est eux que l'animation doit jouer.
        if (p.animation.isNotBlank()) return "Animate this exact image: ${p.animation.trimEnd('.')}. ${if (jeu.startsWith("Lively")) "" else jeu}" +
            "Scene: ${p.visuel.trimEnd('.')}. Smooth, natural, clearly visible body and face movements; keep exactly the same characters, faces, " +
            "clothes, colours, style and decor; ${camera(p)}. $VIVANT No text."
        return "Animate this exact image: $jeu${p.visuel}. Keep exactly the same characters, faces, colours, style and decor; ${camera(p)}. $VIVANT No text."
    }

    /**
     * Jeu d'acteur de film d'animation, pour TOUS les moteurs (Hugging Face, NVIDIA, Kaggle) : sans lui, les clips restaient
     * presque figés, comme une photo qui respire.
     */
    internal const val VIVANT = "Cinematic animated feature film shot with Pixar-style acting: the characters perform the action clearly, " +
        "with readable, controlled body movements at a moderate, deliberate pace (a step or two, turning, leaning, reaching), staying in place " +
        "within the frame, plus natural secondary motion (blinks, breathing, hair and clothes reacting); the background stays alive (lights flicker, " +
        "steam, snow, dust or leaves drift when present). Smooth, steady, coherent motion; solid bodies and faces keep their exact shape and proportions."

    /** Mouvement de caméra selon le cadrage : avancée sur un gros plan, travelling sur un plan large, suivi sur une action. */
    internal fun camera(p: Plan): String = when {
        grosPlan(p) -> "slow dramatic push-in on the face" + (if (emu(p)) ", tears rolling down the cheeks, trembling lips" else "")
        p.action -> "the camera follows the action smoothly"
        Regex("(?i)\\b(wide|establishing|plan large|plan d'ensemble|full shot)").containsMatchIn(p.visuel) -> "slow cinematic dolly-in or gentle lateral pan"
        else -> "gentle handheld drift, as in a live-action film"
    }

    /** Référence de décor d'un plan : aucune, le décor VIDE du lieu (dessiné une fois), ou un plan précédent du même lieu. */
    enum class Decor { AUCUN, VIDE, PLAN_PRECEDENT }

    /**
     * Prompt de l'image d'un plan : style du film, lieu, action, et apparence exacte des personnages présents — chacun
     * UNE seule fois (un plan précédent donné en référence de décor faisait apparaître des clones : deux Bluet…).
     */
    fun prompt(sc: Scenario, p: Plan, personnages: List<Personnages.Personnage>, vertical: Boolean, decor: Decor, strict: Boolean = false,
               figurantsAvecReference: Set<String> = emptySet(),
               /** Personnages des images de référence, dans leur ordre (pour que chacun soit relié à SA fiche). */
               nomsReferences: List<String> = emptyList(),
               /** Personnages à corriger (dessinés différents de leur fiche au premier essai). */
               aCorriger: List<String> = emptyList()): String {
        val presents = personnages.filter { it.nom in p.personnages }
        val figurants = sc.figurants.filterKeys { Regex("(?i)\\b${Regex.escape(it)}\\b").containsMatchIn(p.visuel) || it == p.parle }
        val noms = (presents.map { it.nom } + figurants.keys).distinct()
        return buildString {
            if (aCorriger.isNotEmpty()) append("IMPORTANT: ${aCorriger.joinToString(" and ")} must look EXACTLY like ${if (aCorriger.size > 1) "their reference images" else "the reference image"} " +
                "(same face, same hairstyle, same skin colour and material, same outfit and accessories) — only the pose and expression change. ")
            if (strict && noms.isNotEmpty()) append("IMPORTANT: each character appears ONLY ONCE in the picture — no duplicate, no clone, no twin, no second copy in the background. ")
            append("Frame of an animated short film. ${sc.style}. ").append(QUALITE)
            sc.lieux[p.lieu]?.takeIf { it.isNotBlank() }?.let { append("Place: $it. ") }
            append(Personnages.decrire(p.visuel, presents)).append(". ")
            if (planEnVol(sc, p)) append(EN_VOL)
            if (presents.isNotEmpty() || figurants.keys.any { it in figurantsAvecReference }) {
                if (nomsReferences.isNotEmpty()) append(nomsReferences.withIndex().joinToString(" ") { (k, n) -> "Reference image ${k + 1} shows $n." }).append(" ")
                append("The characters from the reference images must look EXACTLY the same (species, body shape, face, hair, colours, clothes, accessories). ")
            }
            when (decor) {
                Decor.VIDE -> append("The last reference image is the EMPTY decor of this place: set the scene in exactly this decor (same layout, colours and lighting), with a camera angle that fits the action. ")
                Decor.PLAN_PRECEDENT -> append("The last reference image is a previous shot of the same place: reuse ONLY its decor, colours and lighting with a NEW camera angle; " +
                    "do NOT copy the characters of that image (they come from the other reference images). ")
                Decor.AUCUN -> {}
            }
            figurants.forEach { (n, desc) -> if (desc.isNotBlank()) append("$n: $desc. ") }
            if (noms.isNotEmpty()) append(effectif(noms))
            if (p.parle.isNotBlank() && p.parle != Histoire.NARRATEUR) append("${p.parle} is speaking: face large and clearly visible, mouth CLOSED. ")
            // Groupe, convoi, foule : les autres silhouettes sont des figurants DIFFÉRENTS (sinon des clones du personnage).
            if (presents.isNotEmpty() && Regex("(?i)\\b(convoy|crowd|group|army|team|fleet|others|everyone|line of|row of|several|many|convoi|foule|groupe|troupe)\\b").containsMatchIn(p.visuel))
                append("Any other figure in the background is a generic extra with a clearly different shape, colour and face from the main characters. ")
            if (grosPlan(p)) append("Close-up: the face fills a large part of the frame, extremely detailed eyes and skin texture" +
                (if (emu(p)) ", glistening tears on the cheeks" else "") + "; background softly out of focus (bokeh). ")
            append(if (vertical) "Vertical 9:16 composition. " else "Horizontal 16:9 composition. ")
            append("Characters fully integrated in the scene (same lighting, shadows and perspective, natural relative sizes). No text, no letters, no subtitles.")
        }
    }

    /** « Exactement 2 personnages : A et B, chacun une seule fois. » */
    internal fun effectif(noms: List<String>): String =
        if (noms.size == 1) "Exactly ONE character in the picture: ${noms[0]}, shown once; nobody else. "
        else "Exactly ${noms.size} characters in the picture: ${noms.joinToString(", ")} — each one shown ONCE; no duplicates, no extra characters. "

    /** Figurants présents dans un plan (nommés dans son visuel ou qui parlent). */
    fun figurantsDe(sc: Scenario, p: Plan): Map<String, String> =
        sc.figurants.filterKeys { Regex("(?i)\\b${Regex.escape(it)}\\b").containsMatchIn(p.visuel) || it == p.parle }

    /** Figurants qui reviennent dans plusieurs plans : dessinés une fois (fiche de référence) pour rester identiques. */
    fun figurantsRecurrents(sc: Scenario): List<String> =
        sc.figurants.keys.filter { n -> sc.plans.count { p -> n in figurantsDe(sc, p) } >= 2 }
            .sortedByDescending { n -> sc.plans.count { p -> n in figurantsDe(sc, p) } }

    /** Fiche de référence d'un figurant : en pied, de face, fond neutre, seul. */
    fun promptFiche(sc: Scenario, nom: String, vertical: Boolean): String =
        "Character reference sheet for an animated film. ${sc.style}. $nom: ${sc.figurants[nom].orEmpty()}. Full body, standing, front view, " +
            "relaxed neutral expression, plain light grey studio background, alone, nobody else. " + (if (vertical) "Vertical 9:16. " else "") + "No text, no letters."

    /** Décor vide d'un lieu (sans personnage) : référence commune à tous les plans de ce lieu. */
    /** La scène se passe EN L'AIR (vol du traîneau, au-dessus des nuages…) : rien ne doit être posé au sol. */
    fun enVol(texte: String): Boolean = Regex("(?i)(\\ben vol\\b|\\bs'envol|\\bd[ée]coll|\\bvol(e|ent|ait|aient|er)? (dans|au[- ]dessus|haut|vers le ciel|[àa] travers)|" +
        "\\bplan(e|ent|er) (dans|au[- ]dessus)|\\bsurvol|\\bdans les airs\\b|\\bau[- ]dessus des? (nuages|toits|villes?|for[eê]ts?|montagnes?|maisons?)|" +
        "\\b(en|haute) altitude\\b|\\bpique du nez\\b|\\bchute libre\\b|\\ble vide (est )?(immense )?sous\\b|" +
        "\\bfly(ing)?\\b|\\bflies\\b|\\bairborne\\b|\\bmid-?air\\b|\\babove the clouds\\b)").containsMatchIn(texte)

    /** Le lieu lui-même est le ciel (décor vu depuis les airs, sans sol). */
    fun lieuAerien(sc: Scenario, lieu: String): Boolean =
        enVol("$lieu ${sc.lieux[lieu].orEmpty()}") || Regex("(?i)\\b(ciel|sky|nuages|clouds)\\b").containsMatchIn(lieu)

    /** Plan qui se passe en l'air (son visuel, son animation ou sa réplique le disent). */
    fun planEnVol(sc: Scenario, p: Plan): Boolean = lieuAerien(sc, p.lieu) || enVol("${p.visuel} ${p.animation} ${p.replique}")

    private const val EN_VOL = "The action happens IN FLIGHT, high in the night sky: everything is airborne, the clouds and the landscape are far BELOW; " +
        "no ground, no snow, no floor in the foreground — nobody stands on the ground. "

    fun promptDecor(sc: Scenario, lieu: String, vertical: Boolean): String =
        "Background plate of an animated short film. ${sc.style}. ${sc.lieux[lieu]?.takeIf { it.isNotBlank() } ?: lieu}. " +
            (if (lieuAerien(sc, lieu)) "Seen from mid-air, high in the sky: clouds and the landscape far BELOW, no ground and nothing to stand on in the foreground. " else "") +
            "Empty scene: NO character, no person, no animal, no creature. Wide establishing shot, cinematic lighting. " +
            "Premium 3D animated feature film set: detailed and lived-in, full of props and set dressing that tell the story, visible light sources " +
            "(lamps, chandeliers, neon signs, windows with light beams), bright and inviting unless the place is described as dark; depth with " +
            "foreground, midground and background; no sign with readable text. " +
            (if (vertical) "Vertical 9:16 composition. " else "Horizontal 16:9 composition. ") + "No text, no letters."
}
