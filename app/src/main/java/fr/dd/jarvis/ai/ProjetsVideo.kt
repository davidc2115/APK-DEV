package fr.dd.jarvis.ai

import fr.dd.jarvis.JarvisApp
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream

/**
 * PROJETS DE MONTAGE (histoires et épisodes de série) : tout ce qu'il faut pour remonter la vidéo sans rien refaire —
 * scénario, images des plans, clips animés, répliques déjà dites, musique — gardé après chaque montage.
 *
 * Le « studio des plans » s'en sert : pour un plan resté en image fixe (ou un clip raté), tu génères l'animation toi-même
 * sur Google Flow ou Kling (quota gratuit du site), JARVIS récupère le clip et remonte la vidéo avec, à l'identique sinon.
 * Les 4 derniers projets sont gardés.
 */
object ProjetsVideo {
    data class Clip(val fichier: File, val dureeMs: Long, val derniere: File?)
    data class Projet(
        val id: String, val dossier: File, val titre: String, val creeLe: Long,
        val demande: Montage.Demande, val scenario: Histoire.Scenario,
        val images: List<File?>, val clips: Map<Int, Clip>, val imports: Map<Int, File>,
        val repliques: Map<Int, Pair<ShortArray, Int>>, val musique: File?,
    ) {
        /** Plans avec une image (les seuls qu'on peut animer). */
        val plans: List<Int> get() = images.indices.filter { images[it] != null }
        val fixes: List<Int> get() = plans.filter { it !in clips && it !in imports }
    }

    private const val GARDES = 4

    private fun racine(app: JarvisApp) = File(app.filesDir, "projets_video").apply { mkdirs() }

    /** Consigne d'animation (anglais) d'un plan, à coller dans Flow ou Kling. */
    fun prompt(p: Histoire.Plan): String = Montage.sansPersonnagesProteges(Histoire.promptAnimation(p))

    /** Durée conseillée du clip d'un plan (secondes, la réplique comprise). */
    fun secondes(pr: Projet, i: Int): Int {
        val p = pr.scenario.plans[i]
        val ms = pr.repliques[i]?.let { (pcm, f) -> pcm.size * 1000L / f }
        return ((Histoire.dureePlan(p, ms) + 999) / 1000).toInt().coerceIn(2, 10)
    }

    // ------------------------------------------------------------------ sauvegarde

    /** Garde le projet d'une histoire montée ; son identifiant (null si l'enregistrement a échoué). */
    fun sauver(app: JarvisApp, d: Montage.Demande, sc: Histoire.Scenario, images: List<File?>, clips: Map<Int, Clip>,
               repliques: Map<Int, Pair<ShortArray, Int>>, musique: File?): String? = runCatching {
        val id = "p" + System.currentTimeMillis()
        val dir = File(racine(app), id).apply { mkdirs() }
        fun copie(f: File?, nom: String): String? = f?.takeIf { it.isFile }?.let { src ->
            val dest = File(dir, nom + "." + src.extension.ifBlank { "bin" })
            src.copyTo(dest, overwrite = true); dest.name
        }
        val o = JSONObject().put("id", id).put("titre", sc.titre.ifBlank { d.sujet.take(60) }).put("creeLe", System.currentTimeMillis())
            .put("demande", demandeJson(d)).put("scenario", scenarioJson(sc))
            .put("images", JSONArray(images.mapIndexed { i, f -> copie(f, "image_$i") ?: JSONObject.NULL }))
            .put("clips", JSONObject().apply { for ((i, c) in clips) copie(c.fichier, "clip_$i")?.let { n ->
                put(i.toString(), JSONObject().put("fichier", n).put("duree", c.dureeMs).put("derniere", copie(c.derniere, "fin_$i") ?: JSONObject.NULL)) } })
            .put("repliques", JSONObject().apply { for ((i, r) in repliques) {
                val f = File(dir, "voix_$i.wav"); ecrireWav(r.first, r.second, f); put(i.toString(), f.name) } })
            .put("musique", copie(musique, "musique") ?: JSONObject.NULL)
        File(dir, "projet.json").writeText(o.toString())
        // Les plus anciens partent.
        racine(app).listFiles { f -> f.isDirectory }.orEmpty().sortedByDescending { it.name }.drop(GARDES).forEach { it.deleteRecursively() }
        id
    }.getOrNull()

    fun charger(app: JarvisApp, id: String, avecVoix: Boolean = true): Projet? = runCatching {
        val dir = File(racine(app), id.replace(Regex("[^A-Za-z0-9_-]"), ""))
        val o = JSONObject(File(dir, "projet.json").readText())
        fun f(n: Any?): File? = (n as? String)?.takeIf { it.isNotBlank() }?.let { File(dir, it) }?.takeIf { it.isFile }
        val ia = o.optJSONArray("images") ?: JSONArray()
        val clips = o.optJSONObject("clips")?.let { c -> c.keys().asSequence().mapNotNull { k ->
            val x = c.optJSONObject(k) ?: return@mapNotNull null
            val fichier = f(x.opt("fichier")) ?: return@mapNotNull null
            k.toInt() to Clip(fichier, x.optLong("duree"), f(x.opt("derniere")))
        }.toMap() }.orEmpty()
        val imports = dir.listFiles { x -> x.name.startsWith("import_") && x.length() > 10_000 }.orEmpty()
            .mapNotNull { x -> x.name.removePrefix("import_").substringBefore('.').toIntOrNull()?.let { it to x } }.toMap()
        val repliques = if (!avecVoix) emptyMap() else o.optJSONObject("repliques")?.let { r -> r.keys().asSequence().mapNotNull { k ->
            f(r.opt(k))?.let { lireWav(it) }?.let { k.toInt() to it } }.toMap() }.orEmpty()
        Projet(o.optString("id", id), dir, o.optString("titre"), o.optLong("creeLe"), demandeDe(o.getJSONObject("demande")),
            scenarioDe(o.getJSONObject("scenario")), (0 until ia.length()).map { f(ia.opt(it)) }, clips, imports, repliques, f(o.opt("musique")))
    }.getOrNull()

    /** Projets gardés, le plus récent d'abord (sans les voix, plus léger). */
    fun liste(app: JarvisApp): List<Projet> = racine(app).listFiles { f -> f.isDirectory }.orEmpty().sortedByDescending { it.name }
        .mapNotNull { charger(app, it.name, avecVoix = false) }

    fun supprimer(app: JarvisApp, id: String) { charger(app, id, false)?.dossier?.deleteRecursively() }

    /** Clip généré ailleurs (Flow, Kling…) pour le plan [i] : remplace l'animation de ce plan au prochain remontage. */
    fun importer(app: JarvisApp, id: String, i: Int, source: InputStream, extension: String = "mp4"): File {
        val pr = charger(app, id, false) ?: throw IllegalStateException("projet introuvable")
        pr.dossier.listFiles { x -> x.name.startsWith("import_$i.") }.orEmpty().forEach { it.delete() }
        val f = File(pr.dossier, "import_$i.${extension.lowercase().takeIf { it in setOf("mp4", "webm", "mov", "m4v") } ?: "mp4"}")
        source.use { ins -> f.outputStream().use { ins.copyTo(it) } }
        if (f.length() < 10_000) { f.delete(); throw IllegalStateException("fichier vidéo vide ou incomplet") }
        if (attente?.first == id && attente?.second == i) attente = null
        return f
    }

    fun retirerImport(app: JarvisApp, id: String, i: Int) {
        charger(app, id, false)?.dossier?.listFiles { x -> x.name.startsWith("import_$i.") }.orEmpty().forEach { it.delete() }
    }

    /** Remonte la vidéo du projet avec ses clips importés (même scénario, mêmes voix, même musique). */
    fun remonter(app: JarvisApp, id: String): String {
        val pr = charger(app, id, false) ?: return "❌ Projet introuvable (supprimé ?)."
        return Montage.lancer(app, pr.demande.copy(projet = pr.id, brouillon = false))
    }

    /** Anime sur Kaggle les plans restés en image fixe, puis remonte la vidéo avec (voir [Montage.Demande.reanimer]). */
    fun reanimer(app: JarvisApp, id: String): String {
        val pr = charger(app, id, false) ?: return "❌ Projet introuvable (supprimé ?)."
        if (pr.fixes.isEmpty()) return "✅ « ${pr.titre} » n'a plus de plan en image fixe : rien à réanimer."
        if (!MoteursVideo.configure(app, MoteursVideo.KAGGLE)) return "❌ Ajoute d'abord ta clé Kaggle (Réglages › IA › Images & vidéo) pour réanimer les plans."
        return Montage.lancer(app, pr.demande.copy(projet = pr.id, brouillon = false, reanimer = true))
    }

    /** Clip animé par Kaggle pour le plan [i] : rangé comme un clip importé (retirable dans le studio), marqué « kaggle ». */
    fun ajouterClipKaggle(app: JarvisApp, id: String, i: Int, octets: ByteArray) {
        val pr = charger(app, id, false) ?: return
        if (octets.size < 10_000) return
        pr.dossier.listFiles { x -> x.name.startsWith("import_$i.") }.orEmpty().forEach { it.delete() }
        File(pr.dossier, "import_$i.kaggle.mp4").writeBytes(octets)
    }

    /** Le clip du plan [i] vient d'une réanimation Kaggle (et non d'un import). */
    fun animeParKaggle(pr: Projet, i: Int): Boolean = pr.imports[i]?.name?.contains(".kaggle.") == true

    /** « Réanime les plans (de l'épisode / de la vidéo) avec Kaggle » : réanimation du projet le plus récent. */
    internal fun demandeReanimer(texte: String): Boolean {
        val n = fr.dd.jarvis.societe.core.normaliser(texte)
        return Regex("\\bre ?anim(e[rsz]?|ation)\\b").containsMatchIn(n) &&
            Regex("\\b(plans?|images? fixes?|episode|video|histoire|kaggle|projet)\\b").containsMatchIn(n)
    }

    // ------------------------------------------------------------------ clip partagé vers JARVIS

    /** Plan qui attend un clip (Flow ouvert dans Chrome, puis « Partager → JARVIS ») : (projet, plan). */
    @Volatile var attente: Pair<String, Int>? = null
        private set
    @Volatile private var attenteDepuis = 0L

    fun attendre(id: String, i: Int) { attente = id to i; attenteDepuis = System.currentTimeMillis() }

    /** Le plan en attente, s'il a été choisi il y a moins de 45 minutes. */
    fun enAttente(): Pair<String, Int>? = attente?.takeIf { System.currentTimeMillis() - attenteDepuis < 45 * 60_000L }

    // ------------------------------------------------------------------ JSON

    internal fun demandeJson(d: Montage.Demande): JSONObject = JSONObject()
        .put("sujet", d.sujet).put("script", d.script).put("dureeS", d.dureeS).put("format", d.format).put("nombre", d.nombre)
        .put("musique", d.musique).put("paroles", d.paroles).put("voixOff", d.voixOff).put("textes", d.textes).put("sources", d.sources)
        .put("garderSon", d.garderSon).put("tiktok", d.tiktok).put("plans", d.plans).put("sousTitres", d.sousTitres).put("brouillon", d.brouillon)
        .put("style", d.style).put("signature", d.signature).put("personnages", d.personnages?.let { JSONArray(it) } ?: JSONObject.NULL)
        .put("demande", d.demande).put("suitLaChaine", d.suitLaChaine).put("formatCreatif", d.formatCreatif).put("avatar", d.avatar)
        .put("voixAvatar", d.voixAvatar).put("styleAvatar", d.styleAvatar).put("decor", d.decor).put("histoire", d.histoire)
        .put("serie", d.serie).put("episode", d.episode).put("projet", d.projet).put("plansLongs", d.plansLongs)

    internal fun demandeDe(o: JSONObject): Montage.Demande {
        val v = Montage.Demande(sujet = "")
        return Montage.Demande(
            sujet = o.optString("sujet"), script = o.optString("script", v.script), dureeS = o.optInt("dureeS", v.dureeS),
            format = o.optString("format", v.format), nombre = o.optInt("nombre", v.nombre), musique = o.optString("musique", v.musique),
            paroles = o.optString("paroles", v.paroles), voixOff = o.optString("voixOff", v.voixOff), textes = o.optBoolean("textes", v.textes),
            sources = o.optString("sources", v.sources), garderSon = o.optBoolean("garderSon", v.garderSon), tiktok = o.optBoolean("tiktok", v.tiktok),
            plans = o.optString("plans", v.plans), sousTitres = o.optBoolean("sousTitres", v.sousTitres), brouillon = o.optBoolean("brouillon", v.brouillon),
            style = o.optString("style", v.style), signature = o.optString("signature", v.signature),
            personnages = o.optJSONArray("personnages")?.let { a -> (0 until a.length()).map { a.optString(it) } },
            demande = o.optString("demande", v.demande), suitLaChaine = o.optBoolean("suitLaChaine", v.suitLaChaine),
            formatCreatif = o.optString("formatCreatif", v.formatCreatif), avatar = o.optString("avatar", v.avatar),
            voixAvatar = o.optString("voixAvatar", v.voixAvatar), styleAvatar = o.optString("styleAvatar", v.styleAvatar),
            decor = o.optString("decor", v.decor), histoire = o.optString("histoire", v.histoire), serie = o.optString("serie", v.serie),
            episode = o.optInt("episode", v.episode), projet = o.optString("projet", v.projet), plansLongs = o.optBoolean("plansLongs", v.plansLongs),
        )
    }

    private fun mapJson(m: Map<String, String>) = JSONObject().apply { for ((k, x) in m) put(k, x) }
    private fun mapDe(o: JSONObject?): Map<String, String> = o?.let { j -> j.keys().asSequence().associateWith { j.optString(it) } }.orEmpty()

    internal fun scenarioJson(sc: Histoire.Scenario): JSONObject = JSONObject().put("titre", sc.titre).put("legende", sc.legende).put("style", sc.style)
        .put("lieux", mapJson(sc.lieux)).put("figurants", mapJson(sc.figurants)).put("voix", mapJson(sc.voix)).put("musique", sc.musique)
        .put("plans", JSONArray(sc.plans.map { p -> JSONObject().put("lieu", p.lieu).put("visuel", p.visuel).put("personnages", JSONArray(p.personnages))
            .put("parle", p.parle).put("replique", p.replique).put("ton", p.ton).put("action", p.action).put("dureeS", p.dureeS).put("ecran", p.ecran)
            .put("animation", p.animation).put("fixe", p.fixe).put("long", p.long) }))

    internal fun scenarioDe(o: JSONObject): Histoire.Scenario {
        val a = o.optJSONArray("plans") ?: JSONArray()
        return Histoire.Scenario(o.optString("titre"), o.optString("legende"), o.optString("style"), mapDe(o.optJSONObject("lieux")),
            mapDe(o.optJSONObject("figurants")), mapDe(o.optJSONObject("voix")),
            (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { p ->
                Histoire.Plan(p.optString("lieu"), p.optString("visuel"), p.optJSONArray("personnages")?.let { x -> (0 until x.length()).map { x.optString(it) } }.orEmpty(),
                    p.optString("parle"), p.optString("replique"), p.optString("ton"), p.optBoolean("action"), p.optDouble("dureeS", 3.0),
                    p.optString("ecran"), p.optString("animation"), p.optBoolean("fixe"), p.optBoolean("long")) },
            o.optString("musique"))
    }

    // ------------------------------------------------------------------ voix (WAV 16 bits mono)

    internal fun ecrireWav(pcm: ShortArray, frequence: Int, f: File) {
        val donnees = pcm.size * 2
        val b = java.nio.ByteBuffer.allocate(44 + donnees).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + donnees).put("WAVE".toByteArray()).put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(frequence).putInt(frequence * 2).putShort(2).putShort(16).put("data".toByteArray()).putInt(donnees)
        for (s in pcm) b.putShort(s)
        f.writeBytes(b.array())
    }

    internal fun lireWav(f: File): Pair<ShortArray, Int>? = runCatching {
        val b = java.nio.ByteBuffer.wrap(f.readBytes()).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val frequence = b.getInt(24)
        val n = (b.capacity() - 44) / 2
        b.position(44)
        ShortArray(n) { b.short } to frequence
    }.getOrNull()
}
