package fr.dd.jarvis.ai

import fr.dd.jarvis.JarvisApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import kotlin.math.abs
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Personnages RÉCURRENTS des vidéos : enregistrés une fois (nom, description, image de référence), ils gardent la même
 * apparence dans tous les montages — chaque plan qui les nomme reçoit leur image comme modèle (FLUX.2).
 *
 * Trois origines possibles :
 *  - ORIGINAL : personnage inventé, dessiné par JARVIS d'après ta description (fiche de référence) ;
 *  - IMAGE : ton personnage, depuis une image que tu fournis (bouton +, galerie, coffre) ;
 *  - DOMAINE PUBLIC : personnage historique ou œuvre ancienne (Vercingétorix, Jeanne d'Arc, Marianne…) cherché sur
 *    Wikimedia Commons, UNIQUEMENT parmi les images du domaine public ou CC0 (réutilisables sans autorisation).
 *
 * Les personnages protégés par le droit d'auteur (héros de BD, de dessins animés, de films, de jeux : Astérix, Tintin,
 * Mickey, Pikachu…) ne sont jamais recherchés ni reproduits : TikTok retire ces vidéos et peut sanctionner le compte.
 */
object Personnages {
    data class Personnage(
        val nom: String, val description: String, val origine: String, val credit: String = "",
        val image: String, val reference: String, val creeLe: Long = System.currentTimeMillis(),
        /** Qui il est, en une phrase en français (la description, elle, sert au dessin). */
        val resume: String = "",
        /** Sa voix quand il parle en avatar (voix Gemini : « Puck », « Kore »…) ; vide = choisie d'après son caractère. */
        val voix: String = ""
    ) {
        fun json() = JSONObject().put("nom", nom).put("description", description).put("origine", origine).put("credit", credit)
            .put("image", image).put("reference", reference).put("creeLe", creeLe).put("resume", resume).put("voix", voix)
    }

    data class Candidat(val titre: String, val url: String, val page: String, val licence: String, val auteur: String, val largeur: Int, val hauteur: Int)

    private val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    /** Wikimedia demande un User-Agent qui identifie l'appli (aucune donnée personnelle). */
    private const val AGENT = "JARVIS-Android/1.0 (assistant personnel ; recherche d'images du domaine public)"

    // ------------------------------------------------------------------ personnages protégés

    /**
     * Personnages et univers protégés par le droit d'auteur les plus courants (liste indicative : l'IA a la même consigne
     * pour tous les autres). Les noms communs (Thor, Hercule : mythologie, domaine public) n'y sont pas.
     */
    private val PROTEGES = Regex("(?i)\\b(" + listOf(
        "ast[ée]rix", "ob[ée]lix", "id[ée]fix", "panoramix", "abraracourcix", "assurancetourix", "c[ée]tautomatix", "agecanonix", "ordralfab[ée]tix",
        "dogmatix", "getafix", "vitalstatistix", "tintin", "capitaine haddock", "professeur tournesol", "schtroumpfs?", "smurfs?", "gargamel",
        "lucky luke", "rantanplan", "spirou", "marsupilami", "gaston lagaffe", "titeuf", "boule et bill", "iznogoud", "largo winch",
        "blake et mortimer", "kid paddle", "corto maltese", "thorgal", "mickey", "minnie", "donald duck", "picsou", "reine des neiges",
        "lilo et stitch", "buzz l'[ée]clair", "spider.?man", "iron.?man", "captain america", "hulk", "batman", "superman", "wonder woman", "deadpool",
        "avengers", "pok[ée]mon", "pikachu", "super mario", "sonic the hedgehog", "pac.?man", "son goku", "goku",
        "dragon ball", "naruto", "luffy", "one piece", "sailor moon", "totoro", "doraemon", "hello kitty", "bob l'[ée]ponge", "spongebob",
        "simpsons?", "homer simpson", "shrek", "minions", "garfield", "snoopy", "bugs bunny", "scooby.?doo", "peppa pig", "pat'? ?patrouille",
        "paw patrol", "harry potter", "dark vador", "darth vader", "yoda", "star wars", "james bond", "gollum", "gandalf", "frodon?",
        "barbie", "wall.?e", "kung fu panda", "tom et jerry"
    ).joinToString("|") + ")\\b")

    /** Univers d'Astérix : remplacé par des guerriers gaulois originaux ; les autres par des personnages originaux. */
    private val GAULOIS = Regex("(?i)ast[ée]rix|ob[ée]lix|id[ée]fix|panoramix|abraracourcix|assurancetourix|c[ée]tautomatix|agecanonix|ordralfab[ée]tix|dogmatix|getafix|vitalstatistix")

    /** Personnages protégés remplacés dans un prompt d'image (« Astérix et Obélix » → des guerriers gaulois originaux). */
    fun remplacerProteges(texte: String): String =
        Regex(PROTEGES.pattern + "(\\s*(,|et|and|&)\\s*" + PROTEGES.pattern.removePrefix("(?i)") + ")*", RegexOption.IGNORE_CASE).replace(texte) { m ->
            if (GAULOIS.containsMatchIn(m.value)) "original ancient Gaulish warriors of our own design" else "original characters of our own design"
        }

    /** Noms de personnages protégés cités dans [texte] (sans doublon, dans l'ordre). */
    fun proteges(texte: String): List<String> = PROTEGES.findAll(texte).map { m ->
        m.value.trim().split(' ').joinToString(" ") { it.replaceFirstChar(Char::titlecase) }
    }.distinctBy { it.lowercase() }.toList()

    /** Explication courte quand un personnage protégé est demandé, et ce que JARVIS fait à la place. */
    fun refusProteges(noms: List<String>): String {
        if (noms.isEmpty()) return ""
        val l = if (noms.size == 1) noms[0] else noms.dropLast(1).joinToString(", ") + " et " + noms.last()
        val gaulois = noms.any { GAULOIS.containsMatchIn(it) }
        val plusieurs = noms.size > 1
        return "ℹ️ $l ${if (plusieurs) "sont des personnages protégés" else "est un personnage protégé"} par le droit d'auteur : je ne peux ni " +
            "${if (plusieurs) "les" else "le"} reproduire ni chercher ${if (plusieurs) "leurs" else "ses"} images (TikTok retire ces vidéos et peut sanctionner le compte). " +
            (if (gaulois) "À la place : des guerriers gaulois ORIGINAUX. " else "À la place : des personnages originaux. ") +
            "Pour retrouver les mêmes personnages d'une vidéo à l'autre, crée les tiens (« crée le personnage Brennos, un vieux chef gaulois… ») " +
            "ou utilise un personnage historique du domaine public (« cherche le personnage Vercingétorix »)."
    }

    // ------------------------------------------------------------------ enregistrement

    private fun dossier(app: JarvisApp) = File(app.filesDir, "personnages").apply { mkdirs() }
    private fun fichierListe(app: JarvisApp) = File(app.filesDir, "personnages.json")

    internal fun slug(nom: String) = java.text.Normalizer.normalize(nom.lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
        .replace(Regex("[^a-z0-9]+"), "-").trim('-').take(40).ifBlank { "personnage" }

    @Synchronized
    fun tous(app: JarvisApp): List<Personnage> = runCatching {
        val a = JSONArray(fichierListe(app).takeIf { it.isFile }?.readText() ?: "[]")
        (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { o ->
            Personnage(o.optString("nom"), o.optString("description"), o.optString("origine"), o.optString("credit"),
                o.optString("image"), o.optString("reference"), o.optLong("creeLe"), o.optString("resume"), o.optString("voix"))
        }.filter { it.nom.isNotBlank() && File(it.reference).isFile }
    }.getOrDefault(emptyList())

    @Synchronized
    private fun ecrire(app: JarvisApp, liste: List<Personnage>) {
        fichierListe(app).writeText(JSONArray().apply { liste.forEach { put(it.json()) } }.toString())
    }

    fun trouver(app: JarvisApp, nom: String): Personnage? = tous(app).firstOrNull { slug(it.nom) == slug(nom) }

    /** Personnages enregistrés que [texte] nomme (mot entier, sans tenir compte des accents ni des majuscules). */
    fun cites(app: JarvisApp, texte: String): List<Personnage> = cites(tous(app), texte)

    internal fun cites(liste: List<Personnage>, texte: String): List<Personnage> {
        val t = " " + slug(texte).replace('-', ' ') + " "
        val exacts = liste.filter { p -> slug(p.nom).replace('-', ' ').let { n -> n.isNotBlank() && t.contains(" $n ") } }
        // Nom approché (dictée vocale : « Vercingétorix » pour Vercingérix, « bleuet » pour Bluet) : accepté seulement
        // s'il est désigné comme un personnage — majuscule, ou juste après « avec », « et », « personnage »…
        val mots = Regex("[\\p{L}0-9]+").findAll(texte).map { it.value }.toList()
        val normes = mots.map { slug(it).replace("-", "") }
        val parPersonnage = Regex("(?i)\\bpersonnages?\\b").containsMatchIn(texte)
        val approches = (liste - exacts.toSet()).filter { p ->
            val n = slug(p.nom).split('-').filter { it.isNotBlank() }
            val cible = phonetique(n.joinToString(""))
            if (n.isEmpty() || cible.length < 5) return@filter false
            val tolerance = if (cible.length >= 8) 2 else 1
            (0..normes.size - n.size).any { i ->
                val fenetre = phonetique(normes.subList(i, i + n.size).joinToString(""))
                abs(fenetre.length - cible.length) <= tolerance && distance(fenetre, cible) <= tolerance &&
                    (parPersonnage || mots[i].first().isUpperCase() || normes.getOrNull(i - 1) in DESIGNATIONS)
            }
        }
        return liste.filter { it in exacts || it in approches }
    }

    /** Mots qui annoncent un personnage juste après eux. */
    private val DESIGNATIONS = setOf("avec", "et", "personnage", "personnages", "utilise", "utiliser", "reprends", "reprendre", "mets", "mettre", "ajoute", "ajouter")

    /** Écriture simplifiée pour comparer des noms dictés : ph → f, y → i, lettres doublées → simples. */
    private fun phonetique(s: String) = s.replace("ph", "f").replace('y', 'i').replace(Regex("(.)\\1+"), "$1")

    /** Distance d'édition (insertions, suppressions, remplacements). */
    internal fun distance(a: String, b: String): Int {
        var prec = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cour = IntArray(b.length + 1); cour[0] = i
            for (j in 1..b.length) cour[j] = minOf(prec[j] + 1, cour[j - 1] + 1, prec[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            prec = cour
        }
        return prec[b.length]
    }

    /** Noms d'espèce ou de rôle (anglais et français) : « a phoenix » dans un plan désigne le phénix demandé. */
    private val ESPECES = listOf(
        "phoenix", "bird", "eagle", "owl", "rooster", "cockerel", "dragon", "griffin", "unicorn", "horse", "cat", "kitten", "dog", "puppy", "fox",
        "wolf", "bear", "lion", "tiger", "rabbit", "mouse", "squirrel", "creature", "monster", "robot", "chief", "chieftain", "warrior", "knight",
        "king", "queen", "princess", "prince", "girl", "boy", "wizard", "witch", "fairy", "elf", "gnome", "dwarf", "bard", "soldier", "spirit",
        "ghost", "mascot", "pirate", "viking", "druid",
        "phénix", "phenix", "oiseau", "aigle", "hibou", "coq", "licorne", "cheval", "chat", "chien", "renard", "loup", "ours", "tigre", "lapin",
        "souris", "écureuil", "créature", "monstre", "chef", "guerrier", "chevalier", "roi", "reine", "princesse", "fille", "garçon", "sorcier",
        "sorcière", "fée", "lutin", "nain", "barde", "soldat", "esprit", "fantôme", "mascotte", "gaulois", "druide"
    )

    /** Espèce ou rôle principal du personnage : le PREMIER de ces noms dans sa description (« a majestic phoenix bird… » → phoenix). */
    internal fun espece(p: Personnage): String? {
        val d = " " + (p.description + " " + p.resume).lowercase().take(260) + " "
        return ESPECES.mapNotNull { e -> Regex("(?<![\\p{L}])${Regex.escape(e)}(s|es)?(?![\\p{L}])").find(d)?.let { it.range.first to e } }.minByOrNull { it.first }?.second
    }

    /** Personnages d'un plan : nommés, ou désignés par leur espèce (« the phoenix flies… » = le phénix demandé). */
    internal fun duPlan(liste: List<Personnage>, visuel: String): List<Personnage> = cites(liste, visuel).ifEmpty {
        val v = " " + visuel.lowercase() + " "
        liste.filter { p -> espece(p)?.let { e -> Regex("(?<![\\p{L}])${Regex.escape(e)}(s|es)?(?![\\p{L}])").containsMatchIn(v) } == true }
    }

    /**
     * Description du personnage glissée dans le prompt d'un plan, à la place de son seul nom (le modèle d'image ne
     * connaît pas « Brennos ») : « Brennos (an old Gaulish chief…) ».
     */
    internal fun decrire(visuel: String, personnages: List<Personnage>): String = personnages.fold(visuel) { v, p ->
        val r = Regex("(?i)\\b${Regex.escape(p.nom)}\\b")
        val e = espece(p)?.let { Regex("(?i)(?<![\\p{L}])(the |a |an |le |la |un |une )?${Regex.escape(it)}(?![\\p{L}])") }
        when {
            r.containsMatchIn(v) -> r.replaceFirst(v, "${p.nom} (${p.description.take(560)})")
            e != null && e.containsMatchIn(v) -> e.replaceFirst(v, "${p.nom} (${p.description.take(560)})")
            else -> "$v, with ${p.nom} (${p.description.take(560)})"
        }
    }

    private fun garder(app: JarvisApp, nom: String, description: String, origine: String, credit: String, image: File, resume: String = ""): Personnage {
        val d = File(dossier(app), slug(nom)).apply { mkdirs() }
        val ext = image.extension.lowercase().ifBlank { "jpg" }
        val original = File(d, "image.$ext").also { if (it.absolutePath != image.absolutePath) image.copyTo(it, overwrite = true) }
        val ref = ImageGen.reference(original, File(d, "reference.jpg")) ?: throw IllegalStateException("image illisible")
        // Copie dans les images de JARVIS : affichable dans le chat (jarvis-img:) et ouverte dans la visionneuse.
        runCatching { original.copyTo(File(File(app.filesDir, "images").apply { mkdirs() }, apercu(nom, ext)), overwrite = true) }
        val p = Personnage(nom.trim(), description.trim(), origine, credit, original.absolutePath, ref.absolutePath, resume = resume.trim())
        ecrire(app, tous(app).filterNot { slug(it.nom) == slug(nom) } + p)
        // Fiche dans le coffre (image intégrée : elle est reliée dans le graphe).
        runCatching {
            val nomImage = "${nom.trim()}.${ext}"
            app.obsidian.saveBytes("JARVIS/Personnages", nomImage, original.readBytes(), if (ext == "png") "image/png" else "image/jpeg")
            app.obsidian.saveIn("JARVIS/Personnages", nom.trim(), "---\njarvis: personnage\norigine: $origine\n---\n# ${nom.trim()}\n\n![[JARVIS/Personnages/$nomImage]]\n\n" +
                (if (resume.isNotBlank()) "$resume\n\n" else "") + "$description\n" + (if (credit.isNotBlank()) "\n_Source : ${credit}_\n" else "") +
                "\nRepris dans une vidéo seulement quand tu le demandes (en citant son nom).\n")
        }
        return p
    }

    /** Retient la voix de l'avatar (elle reste la même d'une vidéo à l'autre). */
    fun definirVoix(app: JarvisApp, nom: String, voix: String) {
        val l = tous(app)
        if (l.none { slug(it.nom) == slug(nom) }) return
        ecrire(app, l.map { if (slug(it.nom) == slug(nom)) it.copy(voix = voix) else it })
    }

    /** Texte entre guillemets dans ta phrase (« … » ou "…") : c'est lui que l'avatar récite, mot pour mot. */
    internal fun texteCite(phrase: String): String =
        Regex("«\\s*([^»]{3,})\\s*»|\"([^\"]{3,})\"|“([^”]{3,})”").findAll(phrase).map { m -> m.groupValues.drop(1).first { it.isNotBlank() }.trim() }
            .maxByOrNull { it.length }.orEmpty()

    /** Durée de la vidéo d'avatar (s) d'après la longueur du texte : ≈ 2,3 mots par seconde, plus une respiration. */
    internal fun dureeAvatar(texte: String): Int = (texte.trim().split(Regex("\\s+")).count { it.isNotBlank() } / 2.3 + 1.5).toInt().coerceIn(6, 180)

    /** Nom de l'aperçu dans les images de JARVIS (« perso_brennos.png »). */
    fun apercu(nom: String, ext: String) = "perso_${slug(nom)}.$ext"
    fun apercu(p: Personnage) = apercu(p.nom, File(p.image).extension.lowercase().ifBlank { "jpg" })

    /** Supprime le personnage (et sa fiche dans le coffre). À appeler hors du fil principal. */
    fun supprimer(app: JarvisApp, nom: String): Boolean {
        val p = trouver(app, nom) ?: return false
        ecrire(app, tous(app).filterNot { slug(it.nom) == slug(nom) })
        File(dossier(app), slug(p.nom)).deleteRecursively()
        File(File(app.filesDir, "images"), apercu(p)).delete()
        runCatching {
            app.obsidian.supprimerFichier("JARVIS/Personnages", "${p.nom}.${File(p.image).extension.lowercase().ifBlank { "jpg" }}")
            app.obsidian.supprimer("JARVIS/Personnages", p.nom)
        }
        return true
    }

    // ------------------------------------------------------------------ création

    /** Personnage ORIGINAL dessiné d'après [description] : fiche de référence en pied, fond neutre. */
    suspend fun creerOriginal(app: JarvisApp, nom: String, description: String): Personnage {
        if (description.isBlank()) throw IllegalStateException("décris le personnage (âge, allure, vêtements, couleurs, caractère)")
        val (f, _) = ImageGen.generate(app, prompt(nom, description), "flux-2-klein-4b", 768, 1024, huggingFace = true, coffre = false)
        return garder(app, nom, description, "original", "", f)
    }

    /** Prompt de la fiche de référence d'un personnage original. */
    /** Fiche de référence : le personnage ENTIER bien visible (créature, animal ou humain), dans le décor demandé ou sur fond neutre. */
    internal fun prompt(nom: String, description: String, scene: String = "") = "Character design of ONE original character named ${nom.trim()}: ${description.trim()}. " +
        "The whole character is clearly visible and centered, " + (if (scene.isNotBlank()) "${scene.trim().trimEnd('.')}, " else "plain light neutral background, ") +
        "consistent design, original design that does not resemble any existing cartoon, comic, film or video game character, no text, no letters, no logo, no watermark"

    // ------------------------------------------------------------------ créateur : plusieurs designs au choix

    /** Design proposé (pas encore enregistré) : tu choisis, JARVIS l'enregistre. */
    data class Proposition(val numero: Int, val nom: String, val resume: String, val description: String, val image: String)

    /** Design écrit par l'IA : [description] contient tout ce que ta demande impose + la variante ; [scene] : décor demandé. */
    internal data class Design(val nom: String, val resume: String, val description: String, val scene: String)

    private const val CREATEUR = """Tu es directeur artistique et créateur de personnages pour une chaîne TikTok française.
ÉTAPE 1 — Lis la DEMANDE EXACTE de l'utilisateur et relève tout ce qu'elle IMPOSE : nature du personnage (animal, créature, humain, objet…), couleurs,
accessoires, vêtements, attitude, et le décor ou la scène s'il en décrit un.
ÉTAPE 2 — Propose des variantes :
- Demande PRÉCISE (ex. « un phénix tricolore avec un bonnet de Noël ») : TOUTES les propositions sont CE personnage-là, avec TOUT ce qui est imposé
  (même nature, mêmes couleurs, mêmes accessoires). Elles ne varient que sur ce que la demande laisse libre : style de dessin (animation 3D, illustration
  peinte, réaliste, dessin animé 2D, aquarelle…), pose, expression, détails, caractère. Ne remplace JAMAIS une créature ou un animal par un humain, ne
  change JAMAIS une couleur ou un accessoire imposés, n'invente pas d'autres personnages.
- Demande OUVERTE (ex. « un duo de Gaulois drôles ») : varie librement (silhouette, âge, couleurs, costume, style).
- La niche de la chaîne n'est qu'un contexte : elle ne remplace jamais ce que la demande impose.
ORIGINALITÉ (règle absolue) : aucun design ne doit ressembler à un personnage existant (BD, dessin animé, film, série, jeu vidéo, manga, mascotte de
marque) — ni par son nom, ni par une combinaison de traits qui le rendrait reconnaissable ; évite les clichés visuels associés à un personnage célèbre.
Aucun nom d'œuvre ou de franchise existante.
Réponds UNIQUEMENT en JSON :
{"imposes":"en anglais : tout ce que la demande impose au personnage (nature, couleurs, accessoires) ; vide si la demande est ouverte",
 "scene":"en anglais : le décor ou la scène demandés (ex. flying above Santa Claus's sleigh in a snowy night sky) ; vide si aucun",
 "personnages":[{"nom":"nom court et original, facile à dire","resume":"une phrase en français : qui il est, son caractère",
 "description":"en anglais, pour un générateur d'images : la variante (style de dessin, pose, expression, détails) ; pour une demande ouverte, l'apparence complète"}]}"""

    private const val VERIFICATION = """Tu contrôles des designs de personnages avant leur publication sur TikTok. On te donne la demande de l'utilisateur et les designs numérotés.
Pour chacun, dis s'il RESSEMBLE TROP à un personnage existant protégé (BD, dessin animé, film, série, jeu vidéo, manga, mascotte de marque) au point
d'être reconnaissable, et s'il NE RESPECTE PAS la demande (autre nature de personnage, couleur ou accessoire imposés absents ou changés).
Réponds UNIQUEMENT en JSON : {"trop_proches":[numéros], "hors_demande":[numéros]}"""

    private fun dossierPropositions(app: JarvisApp) = File(app.filesDir, "personnages_propositions").apply { mkdirs() }

    /** Lecture tolérante des designs écrits par l'IA ; ceux qui citent un personnage protégé sont écartés. */
    internal fun lireDesigns(brut: String, max: Int): List<Design> = runCatching {
        val j = JSONObject(brut.substring(brut.indexOf('{'), brut.lastIndexOf('}') + 1))
        val imposes = j.optString("imposes").trim().trimEnd('.')
        val scene = j.optString("scene").trim()
        if (proteges("$imposes $scene").isNotEmpty()) return@runCatching emptyList()
        val a = j.optJSONArray("personnages") ?: return@runCatching emptyList()
        (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { o ->
            val variante = o.optString("description").trim()
            // Ce que la demande impose est TOUJOURS dans la description (et donc dans l'image), quelle que soit la variante.
            Design(o.optString("nom").trim(), o.optString("resume").trim(), listOf(imposes, variante).filter { it.isNotBlank() }.joinToString(". "), scene)
        }.filter { d -> d.nom.isNotBlank() && d.description.length >= 20 && proteges("${d.nom} ${d.resume} ${d.description}").isEmpty() }
            .distinctBy { slug(it.nom) }.take(max)
    }.getOrDefault(emptyList())

    /** Numéros (1…) à écarter d'après le contrôle : trop proches d'un personnage existant, ou hors de la demande. */
    internal fun lireControle(brut: String): Set<Int> = runCatching {
        val j = JSONObject(brut.substring(brut.indexOf('{'), brut.lastIndexOf('}') + 1))
        listOf("trop_proches", "hors_demande").flatMap { k -> j.optJSONArray(k)?.let { a -> (0 until a.length()).map { a.optInt(it) } }.orEmpty() }.toSet()
    }.getOrDefault(emptySet())

    /**
     * Propose [nombre] designs pour [idee] : fidèles à ce que la demande impose (une demande précise donne des variantes du
     * MÊME personnage), originaux, contrôlés par une seconde lecture de l'IA, chacun avec son image. Rien n'est enregistré
     * avant ton choix ([choisir]). Renvoie les propositions et les échecs.
     */
    suspend fun proposer(app: JarvisApp, idee: String, nombre: Int = 4): Pair<List<Proposition>, List<String>> {
        val n = nombre.coerceIn(2, 4)
        // Nom d'un personnage protégé dans l'idée : retiré (on ne part pas de lui), seul l'esprit est gardé.
        val brief = remplacerProteges(idee).replace("original ancient Gaulish warriors of our own design", "des Gaulois").replace("original characters of our own design", "des personnages")
        val contexte = "DEMANDE EXACTE DE L'UTILISATEUR : $brief\nNombre de propositions : $n" +
            (app.store.tiktokNiche.value.takeIf { it.isNotBlank() }?.let { "\nNiche de la chaîne (simple contexte) : $it" } ?: "")
        // Toujours PLUSIEURS designs au choix : tant qu'il en manque (l'IA n'en écrit qu'un, le contrôle en écarte), on en
        // redemande — 3 tours au plus.
        val designs = mutableListOf<Design>()
        for (essai in 1..3) {
            if (designs.size >= n) break
            val manque = n - designs.size
            val brut = runCatching { app.llm.agent(CREATEUR, contexte.replace("Nombre de propositions : $n", "Nombre de propositions : $manque (toutes DIFFÉRENTES les unes des autres)") +
                (if (designs.isNotEmpty()) "\nDéjà proposés (n'en refais aucun, change de variante) : ${designs.joinToString { "${it.nom} — ${it.description.take(80)}" }}" else "") +
                (if (essai > 1 && designs.isEmpty()) "\nATTENTION : les propositions précédentes ne respectaient pas la demande ou rappelaient un personnage " +
                    "existant. Respecte STRICTEMENT ce que la demande impose et reste 100 % original." else "")) }.getOrDefault("")
            val lus = lireDesigns(brut, manque + 1).filter { d -> designs.none { slug(it.nom) == slug(d.nom) } }
            if (lus.isEmpty()) continue
            // Seconde lecture : écarte ce qui rappelle un personnage existant ou s'éloigne de la demande.
            val ecartes = runCatching {
                lireControle(app.llm.agent(VERIFICATION, "Demande : $brief\n\n" + lus.mapIndexed { i, d -> "${i + 1}. ${d.nom} — ${d.resume} — ${d.description}" }.joinToString("\n")))
            }.getOrDefault(emptySet())
            designs += lus.filterIndexed { i, _ -> (i + 1) !in ecartes }.take(manque)
        }
        if (designs.isEmpty()) throw IllegalStateException("aucun design fidèle à ta demande et original n'a été trouvé : réessaie en précisant ce que tu veux voir")
        val dossier = dossierPropositions(app)
        dossier.listFiles()?.forEach { it.delete() }
        val erreurs = mutableListOf<String>()
        val faites = mutableListOf<Proposition>()
        for ((k, d) in designs.withIndex()) {
            runCatching { ImageGen.generate(app, prompt(d.nom, d.description, d.scene), "flux-2-klein-4b", 768, 1024, huggingFace = true, coffre = false).first }
                .onSuccess { f -> faites += Proposition(k + 1, d.nom, d.resume, d.description, f.absolutePath) }
                .onFailure { erreurs += "${d.nom} : ${it.message?.take(140)}" }
        }
        File(dossier, "propositions.json").writeText(JSONArray().apply {
            faites.forEach { put(JSONObject().put("numero", it.numero).put("nom", it.nom).put("resume", it.resume).put("description", it.description).put("image", it.image)) }
        }.toString())
        return faites to erreurs
    }

    /** Dernières propositions (avant ton choix). */
    fun propositions(app: JarvisApp): List<Proposition> = runCatching {
        val a = JSONArray(File(dossierPropositions(app), "propositions.json").readText())
        (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { Proposition(it.optInt("numero"), it.optString("nom"), it.optString("resume"), it.optString("description"), it.optString("image")) }
            .filter { File(it.image).isFile }
    }.getOrDefault(emptyList())

    /** Enregistre la proposition n° [numero] (sous [nom] si tu le renommes) comme personnage récurrent. */
    fun choisir(app: JarvisApp, numero: Int, nom: String = ""): Personnage {
        val l = propositions(app)
        if (l.isEmpty()) throw IllegalStateException("aucune proposition en cours : demande d'abord « propose-moi des personnages … »")
        val p = l.firstOrNull { it.numero == numero } ?: throw IllegalStateException("pas de proposition n° $numero (choix : ${l.joinToString { "${it.numero}" }})")
        val final = nom.trim().ifBlank { p.nom }
        if (proteges(final).isNotEmpty()) throw IllegalStateException(refusProteges(proteges(final)))
        // Choix fait : les autres propositions ne restent pas « en attente » (elles réapparaissaient à chaque fois).
        return garder(app, final, p.description, "original", "", File(p.image), resume = p.resume).also { effacerPropositions(app) }
    }

    /** Oublie les propositions en attente (après un choix, ou si aucune ne te plaît). */
    fun effacerPropositions(app: JarvisApp) { runCatching { File(dossierPropositions(app), "propositions.json").delete() } }

    /** Ton personnage, depuis une image (pièce jointe, image JARVIS, chemin du téléphone ou du coffre). */
    suspend fun depuisImage(app: JarvisApp, nom: String, description: String, fichier: String): Personnage = withContext(Dispatchers.IO) {
        val f = trouverImage(app, fichier) ?: throw IllegalStateException("image « $fichier » introuvable (joins-la avec le bouton + ou donne son chemin)")
        garder(app, nom, description.ifBlank { nom }, "image", "", f)
    }

    private fun trouverImage(app: JarvisApp, s: String): File? {
        val n = s.trim().trim('"', '\'', '«', '»', ' ')
        if (n.isBlank()) return null
        val images = setOf("png", "jpg", "jpeg", "webp", "bmp", "heic", "heif")
        DocumentStore.find(app, n)?.takeIf { it.extension.lowercase() in images }?.let { return it }
        ImageGen.fichier(app, n)?.let { return it }
        runCatching { File(Stockage.racine(), n.trim('/')).takeIf { it.isFile && it.canRead() && it.extension.lowercase() in images } }.getOrNull()?.let { return it }
        return runCatching { app.obsidian.resoudre(n)?.let { app.obsidian.versFichierLocal(it, File(app.cacheDir, "personnages_import")) } }.getOrNull()
            ?.takeIf { it.extension.lowercase() in images }
    }

    // ------------------------------------------------------------------ domaine public (Wikimedia Commons)

    /** Licence réutilisable sans autorisation ni attribution obligatoire : domaine public ou CC0. */
    internal fun licenceLibre(licence: String, courte: String): Boolean {
        val l = licence.trim().lowercase(); val c = courte.trim().lowercase()
        return l == "pd" || l.startsWith("pd-") || l == "cc0" || l.startsWith("cc0") ||
            Regex("public domain|domaine public|^cc0|^pd\\b|pdm").containsMatchIn(c)
    }

    internal fun sansHtml(s: String) = s.replace(Regex("<[^>]+>"), " ").replace("&amp;", "&").replace("&quot;", "\"").replace("&#039;", "'").replace(Regex("\\s+"), " ").trim()

    /** Lecture de la réponse de l'API Commons (formatversion=2) : seulement les images libres, dans l'ordre de pertinence. */
    internal fun candidats(reponse: JSONObject): List<Candidat> {
        val pages = reponse.optJSONObject("query")?.optJSONArray("pages") ?: return emptyList()
        return (0 until pages.length()).mapNotNull { pages.optJSONObject(it) }.sortedBy { it.optInt("index", 999) }.mapNotNull { p ->
            val ii = p.optJSONArray("imageinfo")?.optJSONObject(0) ?: return@mapNotNull null
            val m = ii.optJSONObject("extmetadata") ?: JSONObject()
            val licence = m.optJSONObject("License")?.optString("value").orEmpty()
            val courte = m.optJSONObject("LicenseShortName")?.optString("value").orEmpty()
            if (!licenceLibre(licence, courte)) return@mapNotNull null
            if (ii.optString("mime") !in setOf("image/jpeg", "image/png", "image/webp")) return@mapNotNull null
            if (ii.optInt("width") < 300 || ii.optInt("height") < 300) return@mapNotNull null
            Candidat(p.optString("title").removePrefix("File:").substringBeforeLast('.'), ii.optString("thumburl").ifBlank { ii.optString("url") },
                ii.optString("descriptionurl"), courte.ifBlank { licence }, sansHtml(m.optJSONObject("Artist")?.optString("value").orEmpty()).take(80),
                ii.optInt("width"), ii.optInt("height"))
        }
    }

    /** Images du domaine public de [nom] sur Wikimedia Commons (tableaux, gravures, statues anciennes…). */
    suspend fun chercherDomainePublic(nom: String, max: Int = 6): List<Candidat> = withContext(Dispatchers.IO) {
        if (proteges(nom).isNotEmpty()) throw IllegalStateException(refusProteges(proteges(nom)))
        val url = "https://commons.wikimedia.org/w/api.php?action=query&format=json&formatversion=2&generator=search" +
            "&gsrsearch=" + java.net.URLEncoder.encode("filetype:bitmap $nom", "UTF-8") + "&gsrnamespace=6&gsrlimit=30&prop=imageinfo" +
            "&iiprop=url%7Cmime%7Csize%7Cextmetadata&iiurlwidth=1024&iiextmetadatafilter=License%7CLicenseShortName%7CArtist"
        val texte = http.newCall(Request.Builder().url(url).header("User-Agent", AGENT).build()).execute().use { r ->
            if (!r.isSuccessful) throw IllegalStateException("Wikimedia Commons a répondu ${r.code}")
            r.body?.string().orEmpty()
        }
        candidats(JSONObject(texte)).take(max)
    }

    /** Personnage du domaine public : la [choix]-ième image trouvée (1 = la plus pertinente). */
    suspend fun depuisDomainePublic(app: JarvisApp, nom: String, description: String, choix: Int = 1): Pair<Personnage, Candidat> = withContext(Dispatchers.IO) {
        val c = chercherDomainePublic(nom, 8).getOrNull((choix - 1).coerceAtLeast(0))
            ?: throw IllegalStateException("aucune image du domaine public trouvée pour « $nom » sur Wikimedia Commons")
        val tmp = File(app.cacheDir, "personnage_${slug(nom)}.jpg")
        http.newCall(Request.Builder().url(c.url).header("User-Agent", AGENT).build()).execute().use { r ->
            if (!r.isSuccessful) throw IllegalStateException("téléchargement refusé (${r.code})")
            tmp.outputStream().use { o -> r.body!!.byteStream().copyTo(o) }
        }
        val credit = "« ${c.titre} »" + (if (c.auteur.isNotBlank()) " — ${c.auteur}" else "") + " · ${c.licence} · Wikimedia Commons (${c.page})"
        val p = garder(app, nom, description.ifBlank { nom }, "domaine public", credit, tmp)
        tmp.delete()
        p to c
    }

    /**
     * L'image générée montre-t-elle bien CE personnage ? Gemini compare la fiche (à gauche) et l'image (à droite) :
     * même espèce, mêmes couleurs, mêmes accessoires. null si la vérification est impossible (pas de clé, erreur).
     */
    private const val CONSIGNE_SIGNALEMENT = "This is the reference sheet of a recurring cartoon character. Describe ONLY its fixed visual identity, in English, " +
        "as one compact line of comma-separated traits, max 45 words: type of being and body build, face shape, eye colour and shape, " +
        "HAIRSTYLE (exact shape, length, colour) or what replaces hair, skin colour/material/texture, outfit with its colours, distinctive accessories. " +
        "No pose, no expression, no background, no story, no name. Answer with the line only."

    /**
     * SIGNALEMENT d'un personnage : ses traits fixes (coiffure, visage, teint ou matière, tenue…) lus sur SA FICHE par la vision,
     * en anglais. Ajouté à sa description dans chaque plan : le générateur d'images, qui réinterprète sinon le méta-prompt
     * (coiffure ou visage qui changent d'un plan à l'autre), a ainsi les mêmes repères écrits que sur la fiche. Gardé à côté
     * de la fiche (refait si la fiche change) ; null sans vision disponible.
     */
    suspend fun signalement(app: JarvisApp, p: Personnage): String? = withContext(Dispatchers.IO) {
        val fiche = File(p.reference).takeIf { it.isFile } ?: File(p.image).takeIf { it.isFile } ?: return@withContext null
        val cache = File(fiche.parentFile, "signalement_${slug(p.nom)}.txt")
        if (cache.isFile && cache.lastModified() >= fiche.lastModified()) cache.readText().trim().takeIf { it.length >= 20 }?.let { return@withContext it }
        if (app.store.geminiKeys.none { it.isNotBlank() }) return@withContext null
        val t = runCatching { app.llm.gemini.analyserImage(fiche.readBytes(), "image/jpeg", CONSIGNE_SIGNALEMENT) }.getOrNull()
            ?.let { nettoyerSignalement(it) }?.takeIf { it.length >= 20 } ?: return@withContext null
        runCatching { cache.writeText(t) }
        t
    }

    /** Une ligne, sans guillemets ni puces, 320 caractères au plus (coupée sur une virgule). */
    internal fun nettoyerSignalement(brut: String): String {
        val l = brut.replace(Regex("[\\r\\n]+"), " ").replace(Regex("^[\\s\"'*•-]+|[\\s\"'*]+$"), "").replace(Regex("\\s+"), " ").trim()
        if (l.length <= 320) return l.trimEnd('.', ',', ' ')
        val coupe = l.take(320)
        return coupe.substringBeforeLast(',', coupe).trimEnd('.', ',', ' ')
    }

    /** Description de dessin d'un personnage, signalement en tête (repères lus sur la fiche) quand il existe. */
    internal fun avecSignalement(p: Personnage, signalement: String?): Personnage =
        if (signalement.isNullOrBlank() || p.description.contains(signalement)) p
        else p.copy(description = "exact look: $signalement; ${p.description}")

    suspend fun memePersonnage(app: JarvisApp, fiche: File, image: File, nom: String? = null): Boolean? = withContext(Dispatchers.IO) {
        if (app.store.geminiKeys.none { it.isNotBlank() }) return@withContext null
        val octets = runCatching {
            val g = android.graphics.BitmapFactory.decodeFile(fiche.absolutePath) ?: return@withContext null
            val d = android.graphics.BitmapFactory.decodeFile(image.absolutePath) ?: return@withContext null
            val h = 512
            val gw = g.width * h / g.height; val dw = d.width * h / d.height
            val plan = android.graphics.Bitmap.createBitmap(gw + dw + 16, h, android.graphics.Bitmap.Config.RGB_565)
            android.graphics.Canvas(plan).apply {
                drawColor(android.graphics.Color.WHITE)
                drawBitmap(android.graphics.Bitmap.createScaledBitmap(g, gw, h, true), 0f, 0f, null)
                drawBitmap(android.graphics.Bitmap.createScaledBitmap(d, dw, h, true), (gw + 16).toFloat(), 0f, null)
            }
            java.io.ByteArrayOutputStream().also { plan.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
        }.getOrNull() ?: return@withContext null
        val question = if (nom == null) "À gauche : la fiche d'un personnage. À droite : une image générée. Le personnage principal de " +
                "l'image de droite est-il le MÊME personnage que celui de gauche (même espèce ou type de créature, mêmes couleurs principales, mêmes " +
                "accessoires distinctifs), bien visible ? Un humain à la place d'un animal ou d'une créature = NON. Réponds uniquement OUI ou NON."
            // Plan d'une histoire : on vérifie aussi ce qui dérive d'un plan à l'autre (coiffure, visage, teint, tenue).
            else "À gauche : la fiche du personnage « $nom ». À droite : une image d'un film d'animation où « $nom » doit apparaître " +
                "(parfois avec d'autres personnages). « $nom » y est-il présent et IDENTIQUE à sa fiche : même type de créature, même forme de " +
                "visage, MÊME COIFFURE (forme, longueur et couleur des cheveux), même teint ou matière de la peau, mêmes couleurs, même tenue et " +
                "mêmes accessoires ? Une pose, une expression, un angle ou une lumière différents sont normaux. Un humain ordinaire à la place " +
                "d'une créature = NON. Réponds uniquement OUI ou NON."
        val r = runCatching { app.llm.gemini.analyserImage(octets, "image/jpeg", question) }.getOrNull() ?: return@withContext null
        val t = r.trim().uppercase()
        when { t.startsWith("OUI") -> true; t.startsWith("NON") -> false; else -> null }
    }

    /**
     * Image d'un plan ratée par le générateur : un même personnage dessiné deux fois (clone, jumeau au second plan) ou
     * collé sans s'intégrer au décor (taille ou lumière incohérentes). true = à refaire ; null = pas de vision disponible.
     */
    suspend fun planRate(app: JarvisApp, image: File, noms: List<String>): Boolean? = withContext(Dispatchers.IO) {
        if (app.store.geminiKeys.none { it.isNotBlank() } || noms.isEmpty()) return@withContext null
        val octets = runCatching {
            val b = android.graphics.BitmapFactory.decodeFile(image.absolutePath) ?: return@withContext null
            val h = 768
            val r = android.graphics.Bitmap.createScaledBitmap(b, b.width * h / b.height, h, true)
            java.io.ByteArrayOutputStream().also { r.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
        }.getOrNull() ?: return@withContext null
        val r = runCatching {
            app.llm.gemini.analyserImage(octets, "image/jpeg", "Image d'un film d'animation où doivent apparaître UNE SEULE FOIS : ${noms.joinToString(", ")}. " +
                "Y a-t-il un défaut grave : le même personnage dessiné deux fois ou plus (clone, jumeau, copie plus petite au second plan), " +
                "ou un personnage visiblement collé sur l'image (taille absurde, lumière ou netteté différentes du décor) ? Réponds uniquement OUI ou NON.")
        }.getOrNull() ?: return@withContext null
        val t = r.trim().uppercase()
        when { t.startsWith("OUI") -> true; t.startsWith("NON") -> false; else -> null }
    }

    // ------------------------------------------------------------------ montage

    /** Consigne du scénario : personnages enregistrés que la demande nomme (ils doivent apparaître, sous ce nom exact). */
    fun consigneScenario(liste: List<Personnage>): String = if (liste.isEmpty()) "" else
        "PERSONNAGE${if (liste.size > 1) "S" else ""} DEMANDÉ${if (liste.size > 1) "S" else ""} — ${if (liste.size > 1) "ce sont les HÉROS" else "c'est le HÉROS"} de la vidéo : " +
            "${if (liste.size > 1) "ils apparaissent" else "il apparaît"} dans au moins les deux tiers des plans, en action (pas seulement posé), et " +
            "son NOM EXACT est écrit dans « visuel » de chaque plan où il est visible (son apparence est fixée par une image de référence, ne la redécris pas autrement) ; " +
            "l'histoire tourne autour de lui :\n" + liste.joinToString("\n") { "- ${it.nom} : ${it.resume.ifBlank { it.description }.take(200)}" } + "\n"

    fun ligne(p: Personnage) = "- **${p.nom}** (${p.origine}) — ${p.resume.ifBlank { p.description }.take(120)}" + (if (p.credit.isNotBlank()) "\n  _${p.credit.take(160)}_" else "")
}
