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
                    val ecran: String = "")
    data class Scenario(val titre: String, val legende: String, val style: String, val lieux: Map<String, String>,
                        val figurants: Map<String, String>, val voix: Map<String, String>, val plans: List<Plan>)

    const val NARRATEUR = "narrateur"
    private const val STYLE_DEFAUT = "3D animated feature film style, expressive characters, soft cinematic lighting, rich colours, highly detailed"

    /**
     * Ta phrase demande-t-elle une HISTOIRE (scènes, dialogues entre personnages) plutôt qu'une vidéo classique ?
     * « histoire », « épisode », « court-métrage », « dialogue »… avec au moins un de tes personnages, ou des répliques
     * entre guillemets avec un personnage. « Une vidéo sur l'histoire de France » (sans personnage) : non.
     */
    fun demandee(phrase: String, personnagesCites: Int): Boolean {
        val p = phrase.lowercase()
        val motCle = Regex("\\b(histoires?|[ée]pisodes?|courts?[- ]?m[ée]trages?|dessins? anim[ée]s?|dialogues?|répliques?|sc[èe]nes?|saga|conte)\\b").containsMatchIn(p)
        val repliques = Regex("«[^»]{3,}»|\"[^\"]{3,}\"|“[^”]{3,}”").findAll(phrase).count()
        val creation = Regex("\\b(cr[ée]e|cr[ée]er|fais|faire|raconte|raconter|imagine|imaginer|invente|inventer|produis|produire|adapte|adapter|recr[ée]e|refais|transforme)\\b").containsMatchIn(p)
        val demandePersonnagesLibres = Regex("\\b(personnages?|h[ée]ros|h[ée]ro[ïi]ne|duo|famille|animaux|cr[ée]atures?)\\b").containsMatchIn(p)
        val demandeVideo = Regex("\\b(vid[ée]os?|tiktok|film|[ée]pisode|court[- ]m[ée]trage|dessin anim[ée])\\b").containsMatchIn(p)
        // Une histoire avec des personnages inventés est un vrai mode histoire même si aucun personnage du catalogue
        // n'est cité. Les simples sujets documentaires (« histoire de France ») restent des vidéos classiques.
        val histoireLibre = creation && motCle && (demandePersonnagesLibres || repliques >= 1 || demandeVideo)
        return personnagesCites > 0 && (motCle || repliques >= 2) ||
            Regex("\\b([ée]pisodes?|courts?[- ]?m[ée]trages?)\\b").containsMatchIn(p) && repliques >= 1 ||
            histoireLibre
    }

    /** Nombre de plans visé pour [dureeS] secondes (un plan toutes les ~3,5 s, de 6 à 20). */
    fun nbPlans(dureeS: Int) = (dureeS / 3.5).toInt().coerceIn(6, 20)

    /** Voix proposées au scénariste : celles du catalogue de JARVIS, avec leur caractère. */
    private fun catalogueVoix() = VoixNaturelle.PERSONNAGES.joinToString("\n") { "- ${it.voix} : ${it.nom} (${it.groupe.lowercase()})" }

    fun consigne(personnages: List<Personnages.Personnage>, dureeS: Int, referenceFidele: Boolean = false): String = """
Tu es scénariste et réalisateur de courts-métrages d'animation pour TikTok : rendu de film d'animation 3D, personnages très expressifs, dialogues vivants et drôles, rythme rapide.
L'utilisateur te donne une HISTOIRE : adapte-la fidèlement en une suite de PLANS, comme le découpage d'un vrai court-métrage, sans en changer le sens ni la fin.

PERSONNAGES ENREGISTRÉS (écris EXACTEMENT ces noms ; leur apparence ne change jamais d'un plan à l'autre) :
${personnages.joinToString("\n") { "- ${it.nom} : ${it.description.take(260)}" }.ifBlank { "(aucun : invente les personnages dont l'histoire a besoin, dans « figurants »)" }}
PERSONNAGES ORIGINAUX NON ENREGISTRÉS : si l'utilisateur n'a nommé aucun personnage du catalogue, invente les personnages PRINCIPAUX nécessaires à l'histoire. Décris chacun en anglais dans « figurants » (même style que le film), avec une apparence distinctive et précise. Réutilise exactement le même nom et la même apparence dans tous les plans ; ils peuvent parler et auront chacun une voix différente.
Personnages secondaires (serveur, passant, voisin…) : invente-les aussi si nécessaire, avec une description visuelle dans « figurants ».

RÈGLES
- Environ ${nbPlans(dureeS)} plans pour ~$dureeS s ; chaque plan dure 2 à 5 s.
- ${if (referenceFidele) "Ne crée pas d’accroche, de tension, de chute ou de rebondissement absents de la vidéo source." else "Premier plan = accroche (situation intrigante ou drôle dès la 1re seconde), tension qui monte, chute ou rebondissement à la fin."}
- ${if (referenceFidele) "Ne crée aucune parole si elle n’est pas audible dans la source ; les champs « parle » et « replique » restent vides dans les plans silencieux." else "Une seule voix par plan : « parle » = le nom de celui qui parle, « replique » = ce qu’il dit, en français oral et naturel, 3 à 12 mots, avec de l’émotion. Pas de narration descriptive ; le narrateur seulement si indispensable."}
- ${if (referenceFidele) "Respecte la vidéo source : si aucune parole n’y est audible, tous les champs « parle » et « replique » restent vides ; n’invente aucune voix, narration, commentaire ou chant. Si des paroles sont audibles, ne conserve que celles présentes dans la scène correspondante, sans en ajouter." else "Les personnages parlent presque tout le temps : au plus un plan sur cinq sans parole (« parle »: \"\", « replique »: \"\"), et il dure 2 s au plus. Une action longue est commentée par celui qui la fait."}
- Découpage de VRAI film : alterne plans larges (action, les deux personnages), plans moyens et champ / contrechamp pendant un dialogue (celui qui parle cadré en plan rapproché, l'autre de dos ou de profil au bord de l'image, ou absent).
- « visuel » EN ANGLAIS : qui est dans le plan (par son nom), ce qu'il fait, son expression, le cadrage (close-up, medium shot, wide shot), l'angle et un mouvement visible (gestes, marche, vent dans les cheveux…). Chaque personnage n'apparaît qu'UNE fois dans l'image. Celui qui parle est tourné vers la caméra ou de trois quarts, visage bien visible et grand, BOUCHE FERMÉE (sa bouche est animée ensuite). Jamais de texte dans l'image.
- « personnages » : les personnages ENREGISTRÉS visibles dans le plan. Les personnages inventés sont nommés dans « visuel » et « parle » ; leur fiche reste dans « figurants ».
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
 "voix": {"Nom": "Puck"}, "plans": [{"lieu": "rue", "visuel": "...", "personnages": ["Nom"], "parle": "Nom", "replique": "...", "ton": "...", "action": false, "duree": 3, "ecran": ""}]}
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
        return n
    }

    /** Scénario lu dans la réponse du scénariste ; null s'il est inexploitable. */
    fun lire(reponse: String, personnages: List<Personnages.Personnage>): Scenario? = runCatching {
        val o = JSONObject(reponse.substring(reponse.indexOf('{'), reponse.lastIndexOf('}') + 1))
        fun dico(k: String): Map<String, String> = o.optJSONObject(k)?.let { j -> j.keys().asSequence().associateWith { j.optString(it).trim() } }.orEmpty()
        val figurants = dico("figurants").filterKeys { it.isNotBlank() }
        val lieux = dico("lieux")
        val a = o.optJSONArray("plans") ?: return null
        val plans = (0 until a.length()).mapNotNull { i ->
            val p = a.optJSONObject(i) ?: return@mapNotNull null
            val visuel = p.optString("visuel").trim()
            if (visuel.isBlank()) return@mapNotNull null
            var parle = canonique(p.optString("parle"), personnages, figurants.keys)
            var replique = p.optString("replique").trim().trim('"', '«', '»', '“', '”').trim()
            if (parle.isBlank() || replique.isBlank()) { parle = ""; replique = "" }
            val noms = p.optJSONArray("personnages")?.let { l -> (0 until l.length()).map { l.optString(it) } }.orEmpty()
            val presents = (noms + parle).map { canonique(it, personnages, figurants.keys) }.filter { n -> personnages.any { it.nom == n } }.distinct()
            Plan(p.optString("lieu").trim().ifBlank { "lieu" }, visuel, presents, parle, replique, p.optString("ton").trim(),
                p.optBoolean("action", false) && replique.isBlank(), p.optDouble("duree", 3.0).let { if (it.isNaN()) 3.0 else it }.coerceIn(1.5, 6.0),
                p.optString("ecran").trim().trim('"', '«', '»').trim().take(80))
        }.take(24)
        if (plans.isEmpty()) return null
        val voix = dico("voix").mapKeys { (k, _) -> canonique(k, personnages, figurants.keys) }.filterKeys { it.isNotBlank() }
        Scenario(o.optString("titre").trim().ifBlank { "Histoire" }, o.optString("legende").trim(), o.optString("style").trim().ifBlank { STYLE_DEFAUT },
            lieux, figurants, voix, plans)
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
        val prevue = (p.dureeS * 1000).toLong().coerceIn(1_800L, 6_000L)
        return if (repliqueMs != null && repliqueMs > 0) maxOf(repliqueMs + 450L, if (p.action) prevue else 1_600L) else prevue.coerceAtMost(MUET_MAX_MS)
    }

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
                "expressive face${if (p.ton.isNotBlank()) " (${p.ton})" else ""}, natural hand gestures and head movements" +
                (if (autres.isNotEmpty()) ", ${autres.joinToString(" and ")} listening and reacting" else "") + ". "
        else "Lively natural motion of the characters. "
        return "Animate this exact image: $jeu${p.visuel}. Keep exactly the same characters, faces, colours, style and decor; subtle camera movement; no text."
    }

    /** Référence de décor d'un plan : aucune, le décor VIDE du lieu (dessiné une fois), ou un plan précédent du même lieu. */
    enum class Decor { AUCUN, VIDE, PLAN_PRECEDENT }

    /**
     * Prompt de l'image d'un plan : style du film, lieu, action, et apparence exacte des personnages présents — chacun
     * UNE seule fois (un plan précédent donné en référence de décor faisait apparaître des clones : deux Bluet…).
     */
    fun prompt(sc: Scenario, p: Plan, personnages: List<Personnages.Personnage>, vertical: Boolean, decor: Decor, strict: Boolean = false, transformationDemandee: String = ""): String {
        val presents = personnages.filter { it.nom in p.personnages }
        val figurants = sc.figurants.filterKeys { Regex("(?i)\\b${Regex.escape(it)}\\b").containsMatchIn(p.visuel) || it == p.parle }
        val noms = (presents.map { it.nom } + figurants.keys).distinct()
        return buildString {
            if (strict && noms.isNotEmpty()) append("IMPORTANT: each character appears ONLY ONCE in the picture — no duplicate, no clone, no twin, no second copy in the background. ")
            append("Frame of an animated short film. ${sc.style}. ")
            sc.lieux[p.lieu]?.takeIf { it.isNotBlank() }?.let { append("Place: $it. ") }
            append(Personnages.decrire(p.visuel, presents)).append(". ")
            if (noms.isNotEmpty()) append(if (transformationDemandee.isNotBlank()) "Apply ONLY the user-requested visual transformation, exactly as specified here: ${transformationDemandee.take(500)}. Change only the visual attributes explicitly named in that request; do not infer or add any other transformation. Keep every unmentioned character attribute, identity cues, role, personality, relationships, pose, action and the entire scene unchanged. Apply the same requested transformation consistently to this character in every shot. " else "Every character with a generated reference image must look EXACTLY the same in this shot (species, body shape, face, colours, clothes, accessories). ")
            when (decor) {
                Decor.VIDE -> append("The last reference image is the EMPTY decor of this place: set the scene in exactly this decor (same layout, colours and lighting), with a camera angle that fits the action. ")
                Decor.PLAN_PRECEDENT -> append("The last reference image is a previous shot of the same place: reuse ONLY its decor, colours and lighting with a NEW camera angle; " +
                    "do NOT copy the characters of that image (they come from the other reference images). ")
                Decor.AUCUN -> {}
            }
            figurants.forEach { (n, desc) -> if (desc.isNotBlank()) append("$n: $desc. ") }
            if (noms.isNotEmpty()) append(effectif(noms))
            if (p.parle.isNotBlank() && p.parle != Histoire.NARRATEUR) append("${p.parle} is speaking: face large and clearly visible, mouth CLOSED. ")
            append(if (vertical) "Vertical 9:16 composition. " else "Horizontal 16:9 composition. ")
            append("Characters fully integrated in the scene (same lighting, shadows and perspective, natural relative sizes). No text, no letters, no subtitles.")
        }
    }

    /** « Exactement 2 personnages : A et B, chacun une seule fois. » */
    internal fun effectif(noms: List<String>): String =
        if (noms.size == 1) "Exactly ONE character in the picture: ${noms[0]}, shown once; nobody else. "
        else "Exactly ${noms.size} characters in the picture: ${noms.joinToString(", ")} — each one shown ONCE; no duplicates, no extra characters. "

    /** Décor vide d'un lieu (sans personnage) : référence commune à tous les plans de ce lieu. */
    fun promptDecor(sc: Scenario, lieu: String, vertical: Boolean): String =
        "Background plate of an animated short film. ${sc.style}. ${sc.lieux[lieu]?.takeIf { it.isNotBlank() } ?: lieu}. " +
            "Empty scene: NO character, no person, no animal, no creature. Wide establishing shot, cinematic lighting. " +
            (if (vertical) "Vertical 9:16 composition. " else "Horizontal 16:9 composition. ") + "No text, no letters."
}
