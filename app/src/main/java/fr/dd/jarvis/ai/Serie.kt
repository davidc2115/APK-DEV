package fr.dd.jarvis.ai

import fr.dd.jarvis.JarvisApp
import fr.dd.jarvis.voice.VoixNaturelle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * SÉRIES en épisodes, façon « fruit story » : un espace à part, avec sa BIBLE.
 *
 * La bible fixe une fois pour toutes, comme un MÉTA-PROMPT recopié dans chaque plan : le style visuel de la série, ses
 * lieux récurrents et chaque personnage (méta-prompt d'apparence en anglais + fiche image + voix). Tant que la série
 * n'est pas terminée, la distribution est VERROUILLÉE : mêmes visages, mêmes tenues, mêmes voix, mêmes décors à chaque
 * épisode. Chaque épisode suit l'arc prévu, reprend le cliffhanger du précédent et finit sur un nouveau ; le dernier
 * dénoue tout. Une fois la série terminée (ou abandonnée), une nouvelle série peut être créée avec de nouveaux
 * personnages — et reprendre ceux d'une ancienne série si tu le demandes.
 *
 * Les personnages d'une série ne vont pas dans « Personnages » : ils ne servent que dans leur série.
 */
object Serie {
    const val EN_PREPARATION = "preparation"
    /** Bible prête, aucun épisode lancé : un personnage peut encore être redessiné. */
    const val CASTING = "casting"
    /** Au moins un épisode lancé : distribution verrouillée jusqu'au final. */
    const val EN_COURS = "en_cours"
    const val TERMINEE = "terminee"
    const val ABANDONNEE = "abandonnee"
    private const val NOTIF = 7340

    /** Un personnage de la série ; [espece] : sa nature (humain, renne, lutin, fraise, diamant, manette, planète…). */
    data class Membre(val nom: String, val espece: String, val role: String, val caractere: String, val meta: String, val voix: String,
                      val image: String = "", val reference: String = "") {
        fun json() = JSONObject().put("nom", nom).put("espece", espece).put("role", role).put("caractere", caractere).put("meta", meta)
            .put("voix", voix).put("image", image).put("reference", reference)
        /** Le personnage tel que le montage le connaît : son méta-prompt sert de description, sa fiche d'image de référence. */
        fun personnage() = Personnages.Personnage(nom, meta, "série", "", image, reference, resume = listOf(role, caractere).filter { it.isNotBlank() }.joinToString(". "), voix = voix)
        companion object {
            fun de(o: JSONObject) = Membre(o.optString("nom").trim(), o.optString("espece").ifBlank { o.optString("fruit") }.trim(), o.optString("role").trim(), o.optString("caractere").trim(),
                o.optString("meta").trim(), o.optString("voix").trim(), o.optString("image"), o.optString("reference"))
        }
    }

    data class Episode(val numero: Int, val titre: String, val resume: String, val cliffhanger: String, val texte: String, val finale: Boolean,
                       val video: String = "", /** montage | pret | echec */ val etat: String = "montage", val creeLe: Long = System.currentTimeMillis()) {
        fun json() = JSONObject().put("numero", numero).put("titre", titre).put("resume", resume).put("cliffhanger", cliffhanger).put("texte", texte)
            .put("finale", finale).put("video", video).put("etat", etat).put("creeLe", creeLe)
        companion object {
            fun de(o: JSONObject) = Episode(o.optInt("numero"), o.optString("titre"), o.optString("resume"), o.optString("cliffhanger"), o.optString("texte"),
                o.optBoolean("finale"), o.optString("video"), o.optString("etat", "montage"), o.optLong("creeLe"))
        }
    }

    data class Bible(val id: String, val titre: String, val pitch: String, val style: String, val lieux: Map<String, String>, val arc: List<String>,
                     val membres: List<Membre>, val episodes: List<Episode> = emptyList(), val statut: String = CASTING, val dureeS: Int = 50,
                     val sousTitres: Boolean = false, val idee: String = "", val creeLe: Long = System.currentTimeMillis(),
                     /** Chaque scène est un plan continu d'environ 10 s (au lieu de plans de 2 à 5 s). */
                     val scenesLongues: Boolean = false) {
        val prochain: Int get() = (episodes.maxOfOrNull { it.numero } ?: 0) + 1
        val total: Int get() = maxOf(arc.size, episodes.size)
        val active: Boolean get() = statut == CASTING || statut == EN_COURS
        val verrouillee: Boolean get() = statut != CASTING
        fun json() = JSONObject().put("id", id).put("titre", titre).put("pitch", pitch).put("style", style)
            .put("lieux", JSONObject().apply { lieux.forEach { (k, v) -> put(k, v) } }).put("arc", JSONArray(arc))
            .put("membres", JSONArray().apply { membres.forEach { put(it.json()) } }).put("episodes", JSONArray().apply { episodes.forEach { put(it.json()) } })
            .put("statut", statut).put("dureeS", dureeS).put("sousTitres", sousTitres).put("idee", idee).put("creeLe", creeLe).put("scenesLongues", scenesLongues)
        companion object {
            fun de(o: JSONObject): Bible {
                fun liste(k: String) = o.optJSONArray(k)?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } }.orEmpty()
                return Bible(o.optString("id"), o.optString("titre"), o.optString("pitch"), o.optString("style"),
                    o.optJSONObject("lieux")?.let { j -> j.keys().asSequence().associateWith { j.optString(it) } }.orEmpty(),
                    o.optJSONArray("arc")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty(),
                    liste("membres").map { Membre.de(it) }, liste("episodes").map { Episode.de(it) }, o.optString("statut", CASTING),
                    o.optInt("dureeS", 50), o.optBoolean("sousTitres"), o.optString("idee"), o.optLong("creeLe"), o.optBoolean("scenesLongues"))
            }
        }
    }

    // ------------------------------------------------------------------ intention (sans IA)

    /**
     * Que demande la phrase ? creer | episode | finale | refaire | etat | abandonner | ecran — null : pas une affaire de
     * série. [active] : une série est en cours ; [autresPersonnages] : la phrase nomme des personnages de « Personnages »
     * hors série (« épisode 2 avec Bluet » est alors une histoire classique).
     */
    internal fun intention(texte: String, active: Boolean, autresPersonnages: Boolean = false): String? {
        val n = fr.dd.jarvis.societe.core.normaliser(texte)
        val fruit = Regex("\\bfruits? ?stor(y|ies|ys)\\b|\\bfruit ?drama\\b|\\b(histoire|serie|saga|feuilleton)s? (de|avec des|sur des) fruits\\b").containsMatchIn(n)
        val serie = Regex("\\b(series?|saga|feuilleton)\\b").containsMatchIn(n)
        val ecran = Regex("\\b(ouvre|affiche|montre)\\b.{0,20}\\b(mes|les|l ecran des?) series\\b").containsMatchIn(n)
        if (ecran) return "ecran"
        if ((serie || fruit) && Regex("\\b(supprime[rsz]?|supprimer|suppression|efface[rsz]?|effacer|detrui[st]|detruire|jette[rsz]?)\\b").containsMatchIn(n)) return "supprimer"
        if ((serie || fruit) && Regex("\\b(abandonne[rsz]?|abandon|laisse[rsz]? tomber|ferme[rsz]?|annule[rsz]?|annuler|arrete[rsz]?)\\b").containsMatchIn(n)) return "abandonner"
        val creer = Regex("\\b(cree[rsz]?|creation|nouvelle|nouveau|lance[rsz]?|commence[rsz]?|demarre[rsz]?|fais|faire|invente[rsz]?|imagine[rsz]?|prepare[rsz]?)\\b").containsMatchIn(n)
        val finale = Regex("\\b(dernier episode|episode final|grand final|finale|termine[rsz]? (l histoire|la serie|ma serie)|fin de (l histoire|la serie|ma serie)|conclus?|conclure)\\b").containsMatchIn(n)
        val refaire = Regex("\\b(refai[st]|refaire|relance[rsz]?|recommence[rsz]?)\\b.{0,25}\\bepisode\\b").containsMatchIn(n)
        val suite = Regex("\\b(episode suivant|prochain episode|episode d apres|nouvel episode|episode \\d+|(premier|1er|deuxieme|2e|second|troisieme|3e|quatrieme|4e|cinquieme|5e) episode)\\b").containsMatchIn(n) ||
            creer && Regex("\\bepisodes?\\b").containsMatchIn(n) ||
            Regex("\\b(suite|continue[rsz]?|continuer|poursui[st]|poursuivre)\\b").containsMatchIn(n) && Regex("\\b(serie|histoire|episodes?|saga)\\b").containsMatchIn(n) ||
            Regex("^(et )?(la )?suite( (s il te plait|stp|please))?$").matches(n.trim())
        if ((serie || fruit) && !creer && Regex("\\b(ou en est|ou en sont|etat|bible|recap|recapitulatif|resume|episodes? (deja )?(faits|sortis))\\b").containsMatchIn(n)) return "etat"
        if (active && !autresPersonnages) {
            if (refaire) return "refaire"
            if (finale && (serie || fruit || Regex("\\b(episode|histoire)\\b").containsMatchIn(n))) return "finale"
            if (suite) return "episode"
        }
        // « une série de 3 vidéos sur les pompiers » : plusieurs vidéos, pas une série en épisodes.
        val plusieursVideos = Regex("\\bseries? (de|d) (\\d+ |plusieurs |quelques |trois |deux |cinq )?(videos?|tiktoks?|clips?|shorts?|reels?|images?|photos?|montages?)\\b").containsMatchIn(n)
        if (creer && (fruit || serie && !plusieursVideos && Regex("\\b(episodes?|histoire|personnages?|videos?|tiktok|fruits?|legumes?)\\b").containsMatchIn(n))) return "creer"
        return null
    }

    /**
     * La phrase vise un épisode de ta série JARVIS plutôt que la télécommande Plex : une série est en cours, la phrase est
     * une demande de série, elle ne parle ni de Plex ni de la télé, et — si Plex est configuré — elle désigne bien la série
     * (« de la série », « ma série », « crée / lance l'épisode », « premier épisode ») et pas seulement « épisode suivant ».
     */
    internal fun prioritaireSurPlex(texte: String, plexConfigure: Boolean, active: Boolean): Boolean {
        if (!active || intention(texte, true) == null) return false
        val n = fr.dd.jarvis.societe.core.normaliser(texte)
        if (Regex("\\b(plex|tele|televiseur|tv|chromecast|salon|chambre)\\b").containsMatchIn(n)) return false
        if (!plexConfigure) return true
        return Regex("\\b(series?|saga|feuilleton|bible|cree[rsz]?|creer|creation|lance[rsz]?|lancer|ecri[st]|ecrire|genere[rsz]?|fais|faire|" +
            "premier|1er|deuxieme|2e|second|troisieme|3e|dernier|final|finale|refai[st]|refaire|ou en est|abandonne[rsz]?|supprime[rsz]?)\\b").containsMatchIn(n)
    }

    /** Nombre d'épisodes (« en 6 épisodes ») et durée d'un épisode (« de 1 minute », « 40 s ») demandés ; null : non précisé. */
    /** « Scènes de 10 secondes », « 10 s par scène », « scènes longues » : chaque scène est un plan continu d'environ 10 s. */
    internal fun scenesLonguesDemandees(texte: String): Boolean {
        val n = fr.dd.jarvis.societe.core.normaliser(texte)
        if (Regex("\\bsans (les |des )?scenes? (de 10|longues?)").containsMatchIn(n)) return false
        return Regex(SCENES_10).containsMatchIn(n) || Regex("\\bscenes? longues?\\b").containsMatchIn(n)
    }

    /** « Scènes courtes », « sans les scènes de 10 secondes » : retour aux plans de 2 à 5 s. */
    internal fun scenesCourtesDemandees(texte: String): Boolean {
        val n = fr.dd.jarvis.societe.core.normaliser(texte)
        return Regex("\\bscenes? (courtes?|normales?)\\b|\\bsans (les |des )?scenes? (de 10|longues?)|\\b(desactive[rsz]?|enleve[rsz]?|retire[rsz]?|arrete[rsz]?) (les )?scenes? (de 10|longues?)").containsMatchIn(n)
    }

    private const val SCENES_10 = "\\b(scenes?|plans?|sequences?) (de |d )?(environ )?10 ?(s|sec|secondes?)\\b|\\b10 ?(s|sec|secondes?) par (scene|plan)\\b"

    /** Active (ou non) les scènes de 10 s de la série en cours, pour ses prochains épisodes. */
    fun definirScenesLongues(app: JarvisApp, oui: Boolean): String {
        val b = active(app) ?: return "Aucune série en cours : dis « crée une série … avec des scènes de 10 secondes »."
        sauver(app, b.copy(scenesLongues = oui))
        return if (oui) "🎬 « ${b.titre} » : les prochains épisodes seront en scènes continues de 10 s (chaque scène animée sur toute sa durée)."
        else "🎬 « ${b.titre} » : retour aux plans courts (2 à 5 s) pour les prochains épisodes."
    }

    internal fun parametres(idee: String): Pair<Int?, Int?> {
        // « scènes de 10 secondes » n'est pas la durée de l'épisode.
        val n = fr.dd.jarvis.societe.core.normaliser(idee).replace(Regex(SCENES_10), " ")
        val episodes = Regex("\\b(\\d{1,2}) episodes?\\b").find(n)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(2, 12)
        val duree = Regex("\\b(\\d{1,3}) ?(s|sec|secondes?|min|minutes?)\\b").find(n)?.let { m ->
            val v = m.groupValues[1].toInt(); if (m.groupValues[2].startsWith("m")) v * 60 else v
        } ?: if (Regex("\\b(une|1) minute( et demie)?\\b").containsMatchIn(n)) (if (n.contains("et demie")) 90 else 60) else null
        return episodes to duree?.coerceIn(10, 90)   // 10 s : épisodes éclair
    }

    // ------------------------------------------------------------------ méta-prompts et consignes

    /** Style visuel par défaut d'une série (méta-prompt du rendu), quelle que soit la nature des personnages. */
    const val STYLE_DEFAUT = "premium 3D animated feature film render (Pixar / Illumination quality), clean appealing character design, expressive faces " +
        "with big readable eyes, detailed real materials and textures, bright warm cinematic lighting with practical lights, detailed lived-in sets " +
        "full of props, vivid saturated colours, emotional dramatic mood"

    /**
     * Le MÉTA-PROMPT complet de la série (anglais) : style, personnages et lieux, tels qu'ils restent jusqu'au dernier
     * épisode — à copier aussi dans un autre générateur (Grok, Sora…) pour garder les mêmes personnages.
     */
    fun metaPrompt(b: Bible): String = buildString {
        append("SERIES META PROMPT — \"${b.titre}\" (repeat in every shot, never change until the end of the series)\n")
        append("STYLE: ${b.style}\n")
        append("CHARACTERS (fixed appearance and outfit, each shown once per shot):\n")
        b.membres.forEach { append("- ${it.nom}${if (it.espece.isNotBlank()) " (${it.espece})" else ""}: ${it.meta}\n") }
        if (b.lieux.isNotEmpty()) {
            append("PLACES:\n")
            b.lieux.forEach { (k, v) -> append("- $k: $v\n") }
        }
        append("RULES: same faces, colours, outfits and proportions in every shot; vertical 9:16; no text, no letters, no logo.")
    }

    private fun catalogueVoix() = VoixNaturelle.PERSONNAGES.joinToString("\n") { "- ${it.voix} : ${it.nom} (${it.groupe.lowercase()})" }

    /** Consigne de la BIBLE (showrunner). [reprises] : personnages d'une ancienne série repris tels quels. */
    internal fun consigneBible(episodes: Int, reprises: List<Membre>): String = """
Tu es showrunner de séries TikTok en épisodes, au format « fruit story » : de courtes histoires en épisodes, pleines d'émotion (amour, jalousie, trahison, secrets, rivalité, entraide, magie, aventure…), en rendu de film d'animation 3D, avec des répliques courtes et percutantes, un rebondissement et un cliffhanger par épisode.
ATTENTION : « fruit story » désigne ce FORMAT, PAS la nature des personnages.
NATURE DES PERSONNAGES = exactement celle que la DEMANDE donne ou suggère : humains, animaux, lutins, fruits, légumes, diamants, manettes de jeu, planètes, objets, robots… — chacun peut avoir la sienne (le Père Noël est un humain, ses rennes des rennes, ses lutins des lutins). Des fruits SEULEMENT si la demande parle de fruits. Si la demande ne dit rien de leur nature, ce sont des humains (ou ce que l'histoire implique).
Un personnage non humain (fruit, diamant, manette, planète…) est anthropomorphe : la vraie matière de ce qu'il est (peau du fruit, facettes du diamant, plastique et boutons de la manette, surface de la planète…), un visage très expressif, des bras et des jambes.
« HUMANOÏDE » dans la demande (« humanoïdes camions », « fraises humanoïdes »…) = un CORPS HUMANOÏDE debout sur deux jambes, avec deux bras et des mains, habillé, dont la tête et la peau sont faites de cette matière (comme les fruit stories : une tête de fraise sur un corps humain habillé) — jamais l'objet tel quel posé sur ses roues ou ses pieds avec un visage. Pour un humanoïde fait d'un objet ou d'un véhicule, le « meta » dit EXPLICITEMENT que sa TÊTE est cet objet et que son corps est fait de ses pièces, par exemple : « a living little red truck come to life as a cartoon creature standing on two legs; his head IS the front of a small red truck cab, with big round cartoon eyes on the front panel and a wide grille mouth; torso made of red truck bodywork, arms are chrome pistons ending in black rubber gloves, sturdy chunky legs clearly visible, ending in big tyre boots ». Des jambes ÉPAISSES et bien visibles (pas de fines tiges) pour qu'il marche, coure et saute de façon lisible. Ce n'est JAMAIS une personne humaine (visage humain, cheveux, peau) en armure, en combinaison ou en costume de l'objet. Style dessin animé doux, rond et chaleureux.
Designs ORIGINAUX seulement, jamais l'allure d'une franchise d'animation ou de jouets connue : visage d'un véhicule sur son avant (phares, calandre, pare-chocs) ou un conducteur ; décris-le de façon positive.

Crée la BIBLE de la série d'après la DEMANDE. Elle sert de MÉTA-PROMPT : elle sera recopiée telle quelle dans chaque plan de chaque épisode, jusqu'au dernier, sans jamais changer.
- « titre » : court et accrocheur ; « pitch » : 2 phrases en français.
- « style » EN ANGLAIS (35 à 50 mots) : le rendu visuel unique de toute la série (matières, lumière, palette, ambiance), assorti à l'univers de la demande, SANS y imposer une nature de personnage. Par défaut : « $STYLE_DEFAUT ».
- « lieux » : 2 à 4 lieux récurrents, VARIÉS et propres à l'histoire (bijouterie de luxe, cellule de prison, salle de mariage, hôpital, rooftop de nuit… plutôt que deux salons) ; clé = identifiant court sans espace (ex. "villa-salon"), valeur = décor en anglais, RICHE et précis : 8 à 12 éléments de décor et accessoires qui racontent l'histoire, matières, couleurs, sources de lumière visibles (lustres, lampes, néons, fenêtre et rayons de soleil), ambiance lumineuse.
- « personnages » : ${if (reprises.isEmpty()) "2 à 5 (ce que la demande impose, sinon 3 ou 4)" else "les personnages REPRIS ci-dessous, plus ceux que la demande ajoute (5 au total au plus)"}. Pour chacun :
  « nom » original et facile à dire (un jeu de mots sur sa nature est bienvenu), « espece » (sa nature en français : humain, renne, lutin, fraise, diamant, manette, planète… — celle de la demande), « role » (en français : qui il est dans l'histoire), « caractere » (en français, 1 phrase), « voix » (une de la liste ci-dessous, assortie à son âge, son genre et son caractère ; deux personnages n'ont jamais la même voix),
  « meta » EN ANGLAIS, 35 à 60 mots, qui COMMENCE par sa nature (« a jolly elderly human man… », « a young reindeer… », « an anthropomorphic diamond… », « a humanoid truck character standing upright on two legs… » si la demande dit humanoïde) : son APPARENCE FIXE pour toute la série — matière ou peau, couleurs exactes, visage (yeux, sourcils, bouche), cheveux ou haut de la tête, silhouette et taille, UNE tenue précise qu'il garde dans tous les épisodes, accessoires distinctifs. Aucune action, aucun décor, aucun nom d'œuvre.
  Design qui accroche comme les fruit stories à succès : silhouette nette et reconnaissable, visage lisible et expressif (grands yeux, sourcils marqués), la MATIÈRE bien visible sur le visage et le corps (peau de fruit texturée, facettes taillées d'une pierre précieuse façon low-poly poli, nacre d'une perle…), tenue moderne et tendance avec accessoires (bijoux, montre, casquette, baskets, veste…) — sans aucune marque ni logo.
- « arc » : EXACTEMENT $episodes synopsis en français (2 à 3 phrases chacun), un par épisode, dans l'ordre : mise en place, tensions qui montent, révélations, et le DERNIER dénoue toute l'histoire (fin claire).
- Tout public : pas de nudité, pas de contenu sexuel, pas de violence graphique.
- Originalité absolue : aucun personnage, aucune série ni marque existants (ni nom, ni combinaison de traits reconnaissable), aucune personne réelle.
${if (reprises.isNotEmpty()) "\nPERSONNAGES REPRIS (garde EXACTEMENT leur nom, leur nature, leur voix et leur « meta », mot pour mot) :\n" + reprises.joinToString("\n") { "- ${it.nom} (${it.espece}) — ${it.role} — voix ${it.voix} — meta : ${it.meta}" } + "\n" else ""}
Voix disponibles :
${catalogueVoix()}

Réponds UNIQUEMENT par ce JSON :
{"titre": "...", "pitch": "...", "style": "...", "lieux": {"villa-salon": "..."}, "personnages": [{"nom": "...", "espece": "...", "role": "...", "caractere": "...", "voix": "Kore", "meta": "..."}], "arc": ["...", "..."]}
""".trim()

    /** La demande veut des personnages HUMANOÏDES (« humanoïdes camions », « fraises humanoïdes », « humanoid »). */
    internal fun humanoidesDemandes(idee: String): Boolean = Regex("(?i)\\bhumano[iï]d").containsMatchIn(idee)

    /**
     * Filet de sécurité : humanoïdes demandés mais méta-prompt d'un objet posé tel quel (« a red semi-truck with… ») → le
     * corps humanoïde est écrit en tête, sinon la fiche dessinait un vrai camion sur ses roues.
     */
    internal fun humanoide(m: Membre, idee: String): Membre {
        if (!humanoidesDemandes(idee)) return m
        // La tête est déjà décrite comme l'objet lui-même : rien à ajouter.
        if (Regex("(?i)\\b(its|his|her|their) head (is|=)|\\bhead is (the|a|an)\\b").containsMatchIn(m.meta)) return m
        // Sinon le générateur dessinait une PERSONNE en armure rouge : la tête et le corps faits de l'objet, écrits en tête.
        val objet = Regex("(?i)humano[iï]de?s?").replace(m.espece, " ").replace(Regex("[\\s,-]+"), " ").trim().ifBlank { "object" }
        return m.copy(meta = "a living $objet come to life as a cartoon creature standing upright on two legs with two arms and hands; " +
            "its head IS a $objet with a big expressive cartoon face on its front, its body is made of $objet parts, sturdy chunky legs clearly visible; " + m.meta)
    }

    /** Bible lue dans la réponse du showrunner ; null si inexploitable (moins de 2 personnages complets, rien de protégé). */
    internal fun lireBible(brut: String, id: String, idee: String, episodes: Int, dureeS: Int, sousTitres: Boolean, reprises: List<Membre> = emptyList()): Bible? = runCatching {
        val o = JSONObject(brut.substring(brut.indexOf('{'), brut.lastIndexOf('}') + 1))
        val a = o.optJSONArray("personnages") ?: return null
        val lus = (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { Membre.de(it) }
            .filter { it.nom.isNotBlank() && it.meta.length >= 60 && Personnages.proteges("${it.nom} ${it.meta} ${it.role}").isEmpty() }
        // Un personnage repris garde sa bible d'origine (méta-prompt, fiche, voix), quoi qu'ait écrit le showrunner.
        val membres = (reprises + lus.filter { m -> reprises.none { Personnages.slug(it.nom) == Personnages.slug(m.nom) } }.map { humanoide(it, idee) })
            .distinctBy { Personnages.slug(it.nom) }.take(6)
        if (membres.size < 2) return null
        val lieux = o.optJSONObject("lieux")?.let { j -> j.keys().asSequence().associate { Personnages.slug(it) to j.optString(it).trim() } }.orEmpty()
            .filter { (k, v) -> k.isNotBlank() && v.length >= 15 }.entries.take(5).associate { it.key to it.value }
        val arc = o.optJSONArray("arc")?.let { l -> (0 until l.length()).map { l.optString(it).trim() } }.orEmpty().filter { it.isNotBlank() }.take(12)
        val titre = o.optString("titre").trim().ifBlank { "Ma série" }
        if (Personnages.proteges("$titre ${o.optString("pitch")}").isNotEmpty()) return null
        Bible(id, titre.take(60), o.optString("pitch").trim(), o.optString("style").trim().takeIf { it.length >= 30 } ?: STYLE_DEFAUT, lieux,
            arc.ifEmpty { List(episodes) { i -> if (i == episodes - 1) "Dénouement : toutes les intrigues se résolvent." else "L'intrigue avance, nouveau rebondissement." } },
            voixDistinctes(membres), statut = CASTING, dureeS = dureeS, sousTitres = sousTitres, idee = idee)
    }.getOrNull()

    /** Une voix valide et différente pour chaque personnage (même genre que celle proposée quand il faut en changer). */
    internal fun voixDistinctes(membres: List<Membre>): List<Membre> {
        val prises = mutableSetOf<String>()
        return membres.map { m ->
            val proposee = m.voix.takeIf { it in VoixNaturelle.CATALOGUE }
            val genre = proposee?.let { VoixNaturelle.CATALOGUE[it]?.first }
                ?: if (Regex("(?i)\\b(elle|femme|fille|mère|mere|sœur|soeur|reine|copine|épouse|epouse|she|her|woman|girl|lady)\\b").containsMatchIn("${m.role} ${m.meta}")) "femme" else "homme"
            val v = proposee?.takeIf { it !in prises }
                ?: VoixNaturelle.CATALOGUE.entries.firstOrNull { it.key !in prises && it.value.first == genre }?.key
                ?: VoixNaturelle.CATALOGUE.keys.first { it !in prises }
            prises += v
            m.copy(voix = v)
        }
    }

    /** Consigne d'un ÉPISODE : le scénariste de la série, la bible sous les yeux. */
    internal fun consigneEpisode(b: Bible, numero: Int, finale: Boolean): String = """
Tu es le scénariste de la série TikTok « ${b.titre} » (format fruit story : émotion, rebondissements, répliques courtes et percutantes). Écris l'ÉPISODE $numero${if (b.total > 0) " sur ${b.total}" else ""}${if (finale) " — c'est l'ÉPISODE FINAL" else ""}.

BIBLE (ne change jamais) :
Pitch : ${b.pitch}
Personnages — les SEULS personnages nommés de la série ; écris EXACTEMENT ces noms :
${b.membres.joinToString("\n") { "- ${it.nom} (${it.espece}) : ${it.role}. ${it.caractere}" }}
Lieux récurrents : ${b.lieux.keys.joinToString(", ").ifBlank { "libres" }}

RÈGLES
- ${if (b.dureeS <= 15) "ÉPISODE ÉCLAIR d'environ ${b.dureeS} s : ${if (b.scenesLongues) "UNE seule scène continue de 10 s (une action qui se déroule, au plus une réplique de 25 mots)" else "2 ou 3 répliques très courtes (3 à 8 mots)"}, une seule situation choc dans un seul lieu, et une chute ou un cliffhanger immédiat." else if (b.scenesLongues) "Environ ${b.dureeS} s à l'écran en ${(b.dureeS / 10).coerceIn(3, 9)} SCÈNES CONTINUES d'environ 10 s : chacune dans un seul lieu, une action qui se déroule du début à la fin (entrer, s'approcher, poser un objet, se retourner…) et au plus UNE réplique (jusqu'à 25 mots), en français oral, vivant, plein d'émotion ; la réponse d'un autre personnage est la scène suivante." else "Environ ${b.dureeS} s à l'écran : 8 à ${(b.dureeS / 4).coerceIn(10, 20)} répliques de 3 à 12 mots, en français oral, vivant, plein d'émotion."}
- ${if (numero == 1) "Ouverture : une accroche forte dès la première réplique, qui pose les personnages et l'enjeu." else "Commence en reprenant EXACTEMENT là où le cliffhanger précédent s'est arrêté."}
- ${if (finale) "FINAL : résous TOUTES les intrigues ouvertes, une révélation ou un retournement puis une vraie fin, claire et satisfaisante (pas de cliffhanger)." else "Un rebondissement au milieu, et termine sur un CLIFFHANGER (révélation, menace, question brûlante) qui donne envie de voir la suite."}
- Uniquement les personnages de la bible ; un figurant sans nom (serveur, passant) seulement s'il est indispensable, et il parle peu.
- Construction de micro-drama (ce qui fait les vues des fruit stories) : on entre EN PLEINE SITUATION (accusation, découverte, arrivée fracassante), puis un déni ou un mensonge qui aggrave tout, une preuve ou une RÉVÉLATION, et la chute. ${if (b.dureeS > 15) "Change de lieu au moins une fois ; un" else "Un"} lieu propre à l'intrigue de l'épisode (bijouterie, prison, mariage, hôpital…) est bienvenu, décris-le dans la ligne d'action (« [bijouterie] Vitrines de bagues, lustres dorés, roses rouges. »). Indique les réactions fortes en gros plan : « [villa-salon, gros plan] Nom fond en larmes. »
- Format du « texte » : une ligne par réplique « Nom (ton) : « réplique » », et les actions entre crochets sur leur propre ligne avec le lieu : « [villa-salon] Nom entre en claquant la porte. »
- Tout public : pas de nudité, pas de contenu sexuel, pas de violence graphique.

Réponds UNIQUEMENT par ce JSON :
{"titre": "titre de l'épisode", "resume": "2 phrases en français : ce qui s'est passé (servira pour la suite)", "cliffhanger": "${if (finale) "" else "la situation exacte à la fin de l'épisode"}", "texte": "le script complet"}
""".trim()

    /** Ce que le scénariste sait de la série au moment d'écrire l'épisode [numero]. */
    internal fun demandeEpisode(b: Bible, numero: Int, finale: Boolean, consigne: String): String = buildString {
        val deja = b.episodes.filter { it.numero < numero }.sortedBy { it.numero }
        if (deja.isNotEmpty()) {
            append("DÉJÀ DIFFUSÉ :\n")
            deja.forEach { append("Épisode ${it.numero} « ${it.titre} » : ${it.resume}\n") }
            deja.last().cliffhanger.takeIf { it.isNotBlank() }?.let { append("CLIFFHANGER DU DERNIER ÉPISODE : $it\n") }
            append("\n")
        }
        val prevu = b.arc.getOrNull(numero - 1)
        append(when {
            finale && prevu != null && numero >= b.arc.size -> "SYNOPSIS PRÉVU DU FINAL : $prevu\n"
            finale -> "C'est le FINAL : dénoue l'histoire maintenant (arc prévu : ${b.arc.joinToString(" / ").take(900)}).\n"
            prevu != null -> "SYNOPSIS PRÉVU DE CET ÉPISODE : $prevu\n"
            else -> "Arc prévu (déjà dépassé) : ${b.arc.joinToString(" / ").take(900)} — fais avancer l'intrigue vers la fin.\n"
        })
        b.arc.getOrNull(numero)?.takeIf { !finale }?.let { append("(Épisode suivant prévu, à préparer sans le dévoiler : $it)\n") }
        val c = consigneUtile(consigne)
        if (c.isNotBlank()) append("\nCONSIGNE DE L'UTILISATEUR (prioritaire sur le synopsis) : ${c.take(800)}\n")
    }

    /** Ce que la phrase ajoute à « épisode suivant » / « épisode final » (vide si rien). */
    internal fun consigneUtile(phrase: String): String =
        phrase.trim().replace(Regex("(?iu)^(jarvis\\W+)?(et )?(lance |fais |écris |ecris |crée |cree )?(l[ae'’] ?|le )?(la suite|[ée]pisode suivant|prochain [ée]pisode|nouvel [ée]pisode|[ée]pisode final|dernier [ée]pisode|grand final|finale?|[ée]pisode \\d+)" +
            "( de (la|ma) (s[ée]rie|histoire))?( [«\"][^»\"]{1,60}[»\"])?\\s*[:,.!—-]*\\s*"), "").trim()

    /** Épisode lu dans la réponse du scénariste ; null si le script est vide ou trop court. */
    internal fun lireEpisode(brut: String, numero: Int, finale: Boolean): Episode? = runCatching {
        val o = JSONObject(brut.substring(brut.indexOf('{'), brut.lastIndexOf('}') + 1))
        val texte = o.optString("texte").trim()
        if (texte.length < 120 || Personnages.proteges(texte).isNotEmpty()) return null
        Episode(numero, o.optString("titre").trim().ifBlank { "Épisode $numero" }.take(70), o.optString("resume").trim().take(500),
            if (finale) "" else o.optString("cliffhanger").trim().take(300), texte.take(6000), finale)
    }.getOrNull()

    /** Fiche de référence d'un personnage : seul, en pied, de face, dans le style de la série. */
    internal fun promptFiche(b: Bible, m: Membre): String =
        // Sans le NOM du personnage : le générateur l'écrivait sur lui (« PISTON » peint sur la carrosserie).
        "Character reference sheet for an animated TikTok series. ${b.style}. The character: ${m.meta}. Plain unmarked surfaces without any writing. " +
            "Premium 3D animated feature film character (Pixar / Illumination quality): clean appealing design, readable expressive face with large eyes, " +
            "its material clearly visible on face and body, bright soft studio lighting. " +
            "Full body, standing, front view, friendly neutral expression, mouth closed, plain light studio background, alone, nobody else. " +
            "Vertical 9:16. Original design. No text, no letters, no logo."

    /** Nom de la vidéo dans le message de fin de montage (« [▶ Lire la vidéo](jarvis-video-ia:x.mp4) »). */
    internal fun videoDe(message: String): String? = Regex("jarvis-video-ia:([^)\\s]+)").find(message)?.groupValues?.get(1)

    // ------------------------------------------------------------------ stockage

    private fun racine(app: JarvisApp) = File(app.filesDir, "series").apply { mkdirs() }
    fun dossier(app: JarvisApp, id: String) = File(racine(app), id).apply { mkdirs() }
    /** Décors des lieux récurrents, dessinés une fois puis gardés d'un épisode à l'autre. */
    fun dossierDecors(app: JarvisApp, id: String) = File(dossier(app, id), "decors").apply { mkdirs() }

    @Synchronized
    fun sauver(app: JarvisApp, b: Bible) { File(dossier(app, b.id), "serie.json").writeText(b.json().toString()) }

    fun charger(app: JarvisApp, id: String): Bible? = runCatching { Bible.de(JSONObject(File(dossier(app, id), "serie.json").readText())) }.getOrNull()

    fun toutes(app: JarvisApp): List<Bible> = racine(app).listFiles()?.filter { it.isDirectory }?.mapNotNull { d ->
        runCatching { Bible.de(JSONObject(File(d, "serie.json").readText())) }.getOrNull()
    }.orEmpty().sortedByDescending { it.creeLe }

    /** La série en cours (casting ou épisodes lancés) ; une seule à la fois. */
    fun active(app: JarvisApp): Bible? = toutes(app).firstOrNull { it.active }

    /** Distribution d'une série, prête pour le montage (personnages dont la fiche existe). */
    fun distribution(app: JarvisApp, id: String): List<Personnages.Personnage> =
        charger(app, id)?.membres?.filter { File(it.reference).isFile }?.map { it.personnage() }.orEmpty()

    /** Nom de l'aperçu d'un personnage dans les images de JARVIS (affichable dans le chat). */
    fun apercu(b: Bible, m: Membre) = "serie_${b.id}_${Personnages.slug(m.nom)}.jpg"

    // ------------------------------------------------------------------ travail en arrière-plan

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var job: Job? = null
    @Volatile private var etape = ""
    @Volatile private var debut = 0L
    @Volatile private var notif = NOTIF

    fun enCours() = job?.isActive == true

    private fun progres(app: JarvisApp, texte: String) {
        etape = texte
        if (notif == fr.dd.jarvis.work.MontageService.NOTIF) fr.dd.jarvis.work.MontageService.texte = texte
        fr.dd.jarvis.work.SuiviTaches.enCours(app, notif, "🍓 Série", texte, Montage.avancement(texte), debut)
    }

    /** Lance [travail] en arrière-plan ; son message final arrive dans le chat. */
    private fun lancerTravail(app: JarvisApp, premier: String, travail: suspend () -> String) {
        debut = System.currentTimeMillis()
        val service = !fr.dd.jarvis.work.MontageService.actif
        if (service) {
            fr.dd.jarvis.work.MontageService.titre = "🍓 Série"
            fr.dd.jarvis.work.MontageService.texte = premier
            fr.dd.jarvis.work.MontageService.debut = debut
        }
        notif = if (service && fr.dd.jarvis.work.MontageService.demarrer(app)) fr.dd.jarvis.work.MontageService.NOTIF else NOTIF
        progres(app, premier)
        job = scope.launch {
            val msg = try { travail() }
            catch (e: kotlinx.coroutines.CancellationException) { "⏹️ Arrêté." }
            catch (e: Throwable) { "❌ Série : ${e.message ?: e.javaClass.simpleName}" }
            withContext(Dispatchers.Main) { app.chatAjouter(ChatMsg(false, msg)) }
            val n = notif
            etape = ""
            if (n == fr.dd.jarvis.work.MontageService.NOTIF) {
                fr.dd.jarvis.work.MontageService.titre = "🎬 Montage vidéo en cours"
                if (!Montage.occupe() && !Chanson.enCours() && !Retouche.enCours()) fr.dd.jarvis.work.MontageService.arreter(app)
            }
            fr.dd.jarvis.work.SuiviTaches.termine(app, NOTIF, "🍓 Série", msg.lineSequence().first().take(120))
        }
    }

    private fun occupe(): String? = if (enCours()) "⏳ Je travaille déjà sur ta série (${etape.ifBlank { "…" }}). Attends la fin, puis redis-le-moi." else null

    // ------------------------------------------------------------------ création de la bible

    /**
     * Crée une nouvelle série d'après [idee] : bible écrite par l'IA, fiche dessinée pour chaque personnage. Refusé tant
     * qu'une série est en cours (ses personnages sont verrouillés jusqu'au final). [reprendre] : noms de personnages d'une
     * série terminée à faire revenir tels quels.
     */
    fun lancerCreation(app: JarvisApp, idee: String, reprendre: List<String> = emptyList()): String {
        occupe()?.let { return it }
        active(app)?.let { b ->
            return "🔒 La série « ${b.titre} » est en cours (${b.episodes.size} épisode${if (b.episodes.size > 1) "s" else ""} sur ${b.total}) : ses personnages restent " +
                "verrouillés jusqu'à la fin de l'histoire. Dis « épisode final » pour la conclure (ou « abandonne la série »), puis tu pourras créer une nouvelle série " +
                "avec de nouveaux personnages.\n[🍓 Ouvrir mes séries](jarvis://ecran/series)"
        }
        if (idee.isBlank()) return "Dis-moi l'idée de la série et la nature de ses personnages (ex. « le Père Noël et ses lutins en 3 épisodes », « une fraise trompée par son mari banane »…)."
        if (!ImageGen.disponible(app)) return "❌ Pour dessiner les personnages, ajoute un compte Cloudflare (ou ton jeton Hugging Face gratuit) dans Réglages › IA › Images & vidéo."
        val anciennes = toutes(app).filter { !it.active }
        // Personnages repris : ceux d'une série terminée, sinon tes personnages enregistrés (Plus › Personnages).
        val reprises = reprendre.mapNotNull { nom ->
            anciennes.flatMap { it.membres }.firstOrNull { Personnages.slug(it.nom) == Personnages.slug(nom) }
                ?: Personnages.trouver(app, nom)?.let { p -> Membre(p.nom, "", p.resume.take(160), "", p.description, p.voix, p.image, p.reference) }
        }.distinctBy { Personnages.slug(it.nom) }
        val manquants = reprendre.filter { nom -> reprises.none { Personnages.slug(it.nom) == Personnages.slug(nom) } }
        lancerTravail(app, "✍️ Écriture de la bible de la série…") { creerBible(app, idee, reprises) }
        return "🍓 C'est parti : j'écris la BIBLE de ta série — le méta-prompt qui fixe le style, les lieux et chaque personnage jusqu'au dernier épisode — " +
            "puis je dessine la fiche de chaque personnage. Une à deux minutes : je t'envoie tout ici." +
            (if (reprises.isNotEmpty()) "\n♻️ Repris tels quels : ${reprises.joinToString { it.nom }}." else "") +
            (if (manquants.isNotEmpty()) "\n⚠️ Introuvable(s) dans tes séries terminées : ${manquants.joinToString()} (je crée de nouveaux personnages à la place)." else "")
    }

    private suspend fun creerBible(app: JarvisApp, idee: String, reprises: List<Membre>): String {
        val (nbEpisodes, duree) = parametres(idee)
        val episodes = nbEpisodes ?: 5
        val sousTitres = Regex("(?i)sous[- ]?titr").containsMatchIn(idee) && !Regex("(?i)sans sous[- ]?titr").containsMatchIn(idee)
        val id = "s" + System.currentTimeMillis().toString(36)
        val consigne = consigneBible(episodes, reprises)
        val demande = "DEMANDE : ${Personnages.remplacerProteges(idee).take(1500)}\nNombre d'épisodes : $episodes"
        var bible: Bible? = null
        for (essai in 1..2) {
            val brut = runCatching { app.llm.agent(consigne, demande, temperature = 0.9, maxTokens = 4000) }.getOrDefault("")
            bible = lireBible(brut, id, idee, episodes, duree ?: 50, sousTitres, reprises)?.copy(scenesLongues = scenesLonguesDemandees(idee))
            if (bible != null) break
        }
        val b0 = bible ?: throw IllegalStateException("la bible de la série n'a pas pu être écrite (agent IA indisponible ou réponse illisible) : réessaie dans un instant")
        val dossier = dossier(app, id)
        val echecs = mutableListOf<String>()
        val membres = b0.membres.mapIndexed { i, m ->
            if (File(m.reference).isFile) return@mapIndexed m   // personnage repris : sa fiche d'origine
            progres(app, "🎨 Fiche de ${m.nom} (${i + 1}/${b0.membres.size})…")
            runCatching { dessinerFiche(app, b0, m, dossier) }.getOrElse { echecs += "${m.nom} : ${it.message?.take(140)}"; m }
        }
        val b = b0.copy(membres = membres)
        sauver(app, b)
        noteCoffre(app, b)
        return presentation(app, b, echecs)
    }

    /** Dessine la fiche de référence de [m] (Cloudflare d'abord : le quota Hugging Face est gardé pour l'animation). */
    private suspend fun dessinerFiche(app: JarvisApp, b: Bible, m: Membre, dossier: File): Membre {
        val d = File(dossier, "persos/${Personnages.slug(m.nom)}").apply { mkdirs() }
        val prompt = Personnages.remplacerProteges(promptFiche(b, m))
        // La fiche donne son visage au personnage pour TOUTE la série : le modèle le plus fin (klein-9b, ~1 400 neurones Cloudflare)
        // pour ces quelques images, puis le rapide si le quota du jour ne suffit pas.
        val brut = runCatching { ImageGen.generate(app, prompt, "flux-2-klein-9b", 768, 1344, huggingFace = false, coffre = false).first }
            .recoverCatching { ImageGen.generate(app, prompt, "flux-2-klein-4b", 768, 1344, huggingFace = false, coffre = false).first }
            .recoverCatching { ImageGen.generate(app, prompt, "flux-2-klein-4b", 768, 1344, huggingFace = true, coffre = false).first }.getOrThrow()
        val image = File(d, "image.jpg").also { brut.copyTo(it, overwrite = true) }
        val ref = ImageGen.reference(image, File(d, "reference.jpg")) ?: throw IllegalStateException("fiche illisible")
        runCatching { image.copyTo(File(File(app.filesDir, "images").apply { mkdirs() }, apercu(b, m)), overwrite = true) }
        return m.copy(image = image.absolutePath, reference = ref.absolutePath)
    }

    /** La bible présentée dans le chat : personnages (fiche, nature, rôle, voix), épisodes prévus, et la suite. */
    private fun presentation(app: JarvisApp, b: Bible, echecs: List<String>): String = buildString {
        append("🍓 **Bible de « ${b.titre} »** — ${b.arc.size} épisodes prévus, ~${b.dureeS} s chacun\n\n${b.pitch}\n\n")
        append("**Personnages** (méta-prompt fixe : mêmes visages, tenues et voix jusqu'au dernier épisode)\n")
        b.membres.forEach { m ->
            if (File(m.image).isFile && File(File(app.filesDir, "images"), apercu(b, m)).isFile) append("![${m.nom}](jarvis-img:${apercu(b, m)})\n")
            append("**${m.nom}**${if (m.espece.isNotBlank()) " (${m.espece})" else ""} — ${m.role} · voix ${m.voix}\n")
        }
        append("\n**Épisodes prévus**\n")
        b.arc.forEachIndexed { i, s -> append("${i + 1}. ${s.take(220)}\n") }
        if (echecs.isNotEmpty()) append("\n⚠️ Fiches pas dessinées : ${echecs.joinToString(" ; ")} — dis « redessine <nom> » avant le premier épisode.\n")
        append("\nUn personnage ne te plaît pas ? AVANT le premier épisode, dis « change ${b.membres.first().nom} : … ». Sinon dis « épisode suivant » pour lancer l'épisode 1.\n")
        append("[🍓 Ouvrir mes séries](jarvis://ecran/series)")
    }

    /** La bible dans le coffre (JARVIS/Séries), avec le méta-prompt complet. */
    private fun noteCoffre(app: JarvisApp, b: Bible) = runCatching {
        app.obsidian.saveIn("JARVIS/Séries", b.titre, "---\njarvis: serie\nstatut: ${b.statut}\n---\n# ${b.titre}\n\n${b.pitch}\n\n## Personnages\n" +
            b.membres.joinToString("\n") { "- **${it.nom}** (${it.espece}) — ${it.role}. ${it.caractere} _Voix : ${it.voix}_" } +
            "\n\n## Épisodes prévus\n" + b.arc.mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n") +
            "\n\n## Épisodes\n" + b.episodes.joinToString("\n") { "${it.numero}. **${it.titre}** — ${it.resume}" }.ifBlank { "(aucun pour l'instant)" } +
            "\n\n## Méta-prompt\n```\n${metaPrompt(b)}\n```\n")
    }

    // ------------------------------------------------------------------ casting : redessiner un personnage

    /** Avant le premier épisode seulement : applique [changement] au méta-prompt de [nom] et redessine sa fiche. */
    fun lancerChangement(app: JarvisApp, nom: String, changement: String): String {
        occupe()?.let { return it }
        val b = active(app) ?: return "Aucune série en cours : dis « crée une fruit story … » pour en lancer une."
        val m = b.membres.firstOrNull { Personnages.slug(it.nom) == Personnages.slug(nom) }
            ?: Personnages.cites(b.membres.map { it.personnage() }, nom).firstOrNull()?.let { p -> b.membres.first { it.nom == p.nom } }
            ?: return "Pas de personnage « $nom » dans « ${b.titre} » (${b.membres.joinToString { it.nom }})."
        // Verrouillé après l'épisode 1 — sauf une fiche qui n'a jamais pu être dessinée (même méta-prompt, redessinée).
        val sansFiche = !File(m.reference).isFile
        if (b.verrouillee && !sansFiche) return "🔒 « ${b.titre} » a déjà commencé : ses personnages restent identiques jusqu'à la fin de l'histoire. " +
            "Tu pourras en créer de nouveaux pour la prochaine série, une fois celle-ci terminée."
        lancerTravail(app, "🎨 Nouveau design de ${m.nom}…") {
            val meta = if (changement.isBlank() || b.verrouillee) m.meta else runCatching {
                app.llm.agent("Tu réécris le méta-prompt d'apparence d'un personnage de série (anglais, 35 à 60 mots, qui commence par sa nature ; apparence fixe : matière, couleurs, visage, " +
                    "tête, silhouette, tenue, accessoires ; aucune action ni décor). Applique EXACTEMENT le changement demandé, garde tout le reste. Réponds uniquement par le méta-prompt.",
                    "MÉTA-PROMPT ACTUEL : ${m.meta}\nCHANGEMENT DEMANDÉ : ${changement.take(600)}", temperature = 0.3, maxTokens = 400)
            }.getOrDefault("").trim().trim('"').takeIf { it.length >= 60 && Personnages.proteges(it).isEmpty() } ?: throw IllegalStateException("le nouveau méta-prompt n'a pas pu être écrit")
            val nouveau = dessinerFiche(app, b, m.copy(meta = meta), dossier(app, b.id))
            val b2 = (charger(app, b.id) ?: b).let { x -> x.copy(membres = x.membres.map { if (it.nom == m.nom) nouveau else it }) }
            sauver(app, b2)
            noteCoffre(app, b2)
            "🎨 Nouveau design de **${m.nom}** :\n" + (if (File(File(app.filesDir, "images"), apercu(b2, nouveau)).isFile) "![${m.nom}](jarvis-img:${apercu(b2, nouveau)})\n" else "") +
                "_${meta}_\n\nÇa te va ? Dis « épisode suivant » pour lancer l'épisode 1 (les personnages seront alors verrouillés jusqu'au final)."
        }
        return "🎨 Je redessine ${m.nom} avec ce changement : le nouveau design arrive ici."
    }

    // ------------------------------------------------------------------ épisodes

    /**
     * Écrit puis monte l'épisode suivant de la série en cours ([finale] : le dernier, qui conclut l'histoire). Le
     * premier épisode verrouille la distribution ; le final termine la série (de nouveaux personnages deviennent possibles).
     */
    fun lancerEpisode(app: JarvisApp, consigne: String = "", finale: Boolean = false): String {
        occupe()?.let { return it }
        val b = active(app) ?: return toutes(app).firstOrNull()?.let { "La série « ${it.titre} » est terminée. Dis « crée une nouvelle fruit story … » pour en commencer une autre (nouveaux personnages, ou reprends-en : « avec ${it.membres.first().nom} »)." }
            ?: "Aucune série en cours : dis « crée une fruit story … » pour en lancer une."
        if (b.membres.none { File(it.reference).isFile }) return "❌ Aucun personnage de « ${b.titre} » n'a de fiche dessinée : dis « redessine ${b.membres.first().nom} » d'abord."
        val numero = b.prochain
        val fin = finale || (b.arc.isNotEmpty() && numero >= b.arc.size)
        lancerTravail(app, "✍️ Écriture de l'épisode $numero de « ${b.titre} »…") { ecrireEtMonter(app, b, numero, fin, consigne) }
        return "✍️ J'écris l'épisode $numero${if (fin) " — le FINAL" else ""} de « ${b.titre} » (même distribution, mêmes décors, même style), puis je lance son montage."
    }

    private suspend fun ecrireEtMonter(app: JarvisApp, b: Bible, numero: Int, finale: Boolean, consigne: String): String {
        var e: Episode? = null
        for (essai in 1..2) {
            val brut = runCatching { app.llm.agent(consigneEpisode(b, numero, finale), demandeEpisode(b, numero, finale, consigne), temperature = 0.85, maxTokens = 3000) }.getOrDefault("")
            e = lireEpisode(brut, numero, finale)
            if (e != null) break
        }
        val ep = e ?: throw IllegalStateException("l'épisode $numero n'a pas pu être écrit (agent IA indisponible) : redis « épisode suivant » dans un instant")
        val maj = (charger(app, b.id) ?: b).let { x ->
            x.copy(episodes = x.episodes.filter { it.numero != numero } + ep, statut = if (finale) TERMINEE else EN_COURS)
        }
        sauver(app, maj)
        noteCoffre(app, maj)
        val lance = Montage.lancer(app, demandeMontage(maj, ep))
        return "📺 **« ${maj.titre} » — épisode $numero${if (finale) " (FINAL)" else "/${maj.total}"} : ${ep.titre}**\n${ep.resume}\n\n$lance" +
            (if (numero == 1 && !finale) "\n🔒 Distribution verrouillée jusqu'à la fin de l'histoire." else "") +
            (if (finale) "\n🏁 Série terminée après cet épisode : tu peux en créer une nouvelle, avec de nouveaux personnages." else "")
    }

    /** Montage d'un épisode : script de l'épisode, distribution et méta-prompt de la série, vertical TikTok. */
    internal fun demandeMontage(b: Bible, e: Episode) = Montage.Demande(
        sujet = "${b.titre} — épisode ${e.numero} : ${e.titre}", dureeS = b.dureeS, format = "vertical", tiktok = true, histoire = e.texte,
        demande = "Épisode ${e.numero}${if (e.finale) " (final)" else ""} de la série « ${b.titre} »", personnages = b.membres.map { it.nom },
        sousTitres = b.sousTitres, serie = b.id, episode = e.numero, plansLongs = b.scenesLongues)

    /** Remonte un épisode déjà écrit (le dernier par défaut), sans le réécrire : vidéo ratée, quota revenu… */
    fun refaireEpisode(app: JarvisApp, numero: Int? = null): String {
        val b = active(app) ?: toutes(app).firstOrNull() ?: return "Aucune série."
        val e = (numero?.let { n -> b.episodes.firstOrNull { it.numero == n } } ?: b.episodes.maxByOrNull { it.numero })
            ?: return "Aucun épisode de « ${b.titre} » à refaire : dis « épisode suivant »."
        sauver(app, b.copy(episodes = b.episodes.map { if (it.numero == e.numero) it.copy(etat = "montage", video = "") else it }))
        return "🔁 Je remonte l'épisode ${e.numero} « ${e.titre} » (même script).\n" + Montage.lancer(app, demandeMontage(b, e))
    }

    /** Fin du montage d'un épisode : sa vidéo est rangée dans la série ; renvoie la ligne à ajouter au message. */
    fun episodeMonte(app: JarvisApp, id: String, numero: Int, message: String): String {
        val b = charger(app, id) ?: return ""
        val video = videoDe(message)
        sauver(app, b.copy(episodes = b.episodes.map { if (it.numero == numero) it.copy(video = video.orEmpty(), etat = if (video != null) "pret" else "echec") else it }))
        val e = b.episodes.firstOrNull { it.numero == numero }
        return when {
            video == null -> "\n\n🍓 Épisode $numero de « ${b.titre} » raté : dis « refais l'épisode $numero » (même script)."
            e?.finale == true || b.statut == TERMINEE && numero >= (b.episodes.maxOfOrNull { it.numero } ?: 0) ->
                "\n\n🏁 Fin de « ${b.titre} ». Envie d'une nouvelle série ? Dis « crée une fruit story … » (nouveaux personnages, ou reprends-en : « avec ${b.membres.first().nom} »)."
            else -> "\n\n🍓 Épisode $numero/${b.total} de « ${b.titre} ». Dis « épisode suivant » pour la suite" +
                (if (numero + 1 >= b.total) " (ce sera le final)" else "") + ".\n[🍓 Ouvrir mes séries](jarvis://ecran/series)"
        }
    }

    // ------------------------------------------------------------------ état, abandon

    fun etat(app: JarvisApp): String {
        val b = active(app) ?: toutes(app).firstOrNull() ?: return "Aucune série pour l'instant. Dis « crée une fruit story : … » pour en lancer une."
        return buildString {
            append("🍓 **« ${b.titre} »** — ${when (b.statut) { CASTING -> "casting (personnages encore modifiables)"; EN_COURS -> "en cours, distribution verrouillée"; TERMINEE -> "terminée"; else -> "abandonnée" }}\n")
            append("${b.pitch}\n\nPersonnages : ${b.membres.joinToString { "${it.nom} (${it.espece})" }}\n")
            if (b.episodes.isNotEmpty()) {
                append("\n**Épisodes**\n")
                b.episodes.sortedBy { it.numero }.forEach { e ->
                    append("${e.numero}. ${e.titre}${if (e.finale) " (final)" else ""} — " +
                        (if (e.video.isNotBlank()) "[▶ Voir](jarvis-video-ia:${e.video})" else if (e.etat == "echec") "❌ raté (« refais l'épisode ${e.numero} »)" else "⏳ en montage") + "\n")
                }
            }
            if (b.active) append("\nProchain : épisode ${b.prochain}/${b.total}${if (b.prochain >= b.total) " (final)" else ""} — dis « épisode suivant ».\n")
            if (enCours()) append("⏳ ${etape}\n")
            append("[🍓 Ouvrir mes séries](jarvis://ecran/series)")
        }
    }

    /** La série dont la phrase cite le titre ; sinon celle en cours ; sinon la plus récente. */
    fun designee(app: JarvisApp, phrase: String): Bible? {
        val l = toutes(app)
        val n = " " + Personnages.slug(phrase).replace('-', ' ') + " "
        return l.firstOrNull { b -> Personnages.slug(b.titre).replace('-', ' ').let { t -> t.length >= 3 && n.contains(" $t ") } } ?: l.firstOrNull { it.active } ?: l.firstOrNull()
    }

    /**
     * SUPPRIME complètement une série : bible, personnages, fiches, décors et épisodes (les vidéos déjà sorties restent dans
     * ta galerie). Ses personnages peuvent ensuite être recréés autrement.
     */
    fun supprimer(app: JarvisApp, id: String): String {
        val b = charger(app, id) ?: return "Aucune série à supprimer."
        if (enCours()) return "⏳ Attends que je finisse le travail en cours sur la série, puis redis-le-moi."
        runCatching { dossier(app, id).deleteRecursively() }
        File(app.filesDir, "images").listFiles()?.filter { it.name.startsWith("serie_${id}_") }?.forEach { runCatching { it.delete() } }
        return "🗑️ Série « ${b.titre} » supprimée (bible, personnages, décors, épisodes). Les vidéos déjà montées restent dans ta galerie."
    }

    /** Met fin à la série en cours sans final (ses personnages ne sont plus verrouillés). */
    fun abandonner(app: JarvisApp): String {
        val b = active(app) ?: return "Aucune série en cours."
        sauver(app, b.copy(statut = ABANDONNEE))
        return "⏹️ Série « ${b.titre} » mise de côté (${b.episodes.size} épisode${if (b.episodes.size > 1) "s" else ""}). Tu peux créer une nouvelle série, " +
            "avec de nouveaux personnages ou en reprenant ceux-ci (« crée une série avec ${b.membres.first().nom} … »).\n" +
            "Pour l'effacer complètement : « supprime la série ${b.titre} » (ou 🗑️ dans Plus › Séries)."
    }
}
