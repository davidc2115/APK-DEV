package fr.dd.jarvis.ai

import fr.dd.jarvis.JarvisApp
import java.util.concurrent.ConcurrentHashMap

/**
 * Plusieurs comptes Hugging Face (jeton principal + jetons supplémentaires des Réglages) utilisés à tour de rôle : le
 * quota gratuit ZeroGPU d'un compte est petit (≈ 3 utilisations et 5 min de GPU par jour). Un compte refusé pour quota
 * est mis de côté quelques heures et le suivant prend le relais ; une autre erreur (Space en panne) n'est pas retentée
 * sur les autres comptes, car elle ne dépend pas du compte (et chaque essai, même raté, consomme du quota).
 */
object HfJetons {
    private val pauses = ConcurrentHashMap<String, Long>()

    /** Tous les jetons enregistrés, le principal d'abord. */
    fun tous(app: JarvisApp): List<String> =
        (listOf(app.store.huggingFaceToken.value) + app.store.hfTokensSupp.toList()).map { it.trim() }.filter { it.isNotBlank() }.distinct()

    fun configure(app: JarvisApp) = tous(app).isNotEmpty()

    /** Jetons pas en pause en ce moment. */
    fun disponibles(app: JarvisApp): List<String> = tous(app).filter { (pauses[it] ?: 0L) <= System.currentTimeMillis() }

    /** Refus lié au compte (quota épuisé, jeton refusé) : changer de compte peut marcher. */
    internal fun refusDuCompte(message: String): Boolean =
        Regex("(?i)quota|épuisé|exceeded|runs limit|jeton hugging face refusé|token hugging face refusé").containsMatchIn(message)

    /** Secondes de GPU qu'il reste au compte d'après le refus ZeroGPU (« 120s requested vs. 45s left ») ; null si non dit. */
    internal fun secondesRestantes(message: String): Int? = Regex("(\\d+)\\s*s left").find(message)?.groupValues?.get(1)?.toIntOrNull()

    /** Heures avant le retour du quota d'après le refus (« Try again in 5:12:03 ») ; null si non dit. */
    internal fun heuresAvantRetour(message: String): Int? = Regex("(?i)try again in (\\d+):(\\d+):(\\d+)").find(message)?.let { m ->
        val (h, mn, sec) = m.destructured
        (h.toInt() + if (mn.toInt() > 0 || sec.toInt() > 0) 1 else 0).coerceIn(1, 24)
    }

    private fun mettreDeCote(jeton: String, heures: Int, raison: String) {
        pauses[jeton] = System.currentTimeMillis() + heures * 3_600_000L
        refus[jeton] = raison.replace(Regex("\\s+"), " ").trim().take(200)
    }

    /** Dernier refus de Hugging Face pour chaque jeton (affiché dans « état des moteurs »). */
    private val refus = ConcurrentHashMap<String, String>()
    /** Jeton → nom du compte Hugging Face (plusieurs jetons d'un même compte partagent SON quota). */
    private val comptes = ConcurrentHashMap<String, String>()

    /** Remet tous les comptes en service (« remets en service les moteurs vidéo »). */
    fun reprendre() { pauses.clear(); refus.clear() }

    private val http by lazy {
        okhttp3.OkHttpClient.Builder().connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS).build()
    }

    /** Nom du compte d'un jeton (api/whoami-v2), gardé en mémoire ; « refusé » si le jeton est invalide, null si injoignable. */
    internal fun compte(jeton: String): String? = comptes[jeton] ?: runCatching {
        http.newCall(okhttp3.Request.Builder().url("https://huggingface.co/api/whoami-v2").header("Authorization", "Bearer $jeton").build()).execute().use { r ->
            if (r.code == 401 || r.code == 403) "refusé"
            else if (!r.isSuccessful) null
            else org.json.JSONObject(r.body?.string().orEmpty()).optString("name").takeIf { it.isNotBlank() }
        }
    }.getOrNull()?.also { if (it != "refusé") comptes[jeton] = it }

    /** Jetons regroupés par compte (ordre des jetons gardé) ; les jetons injoignables restent à part. */
    internal fun parCompte(noms: List<Pair<String, String?>>): LinkedHashMap<String, MutableList<Int>> {
        val g = LinkedHashMap<String, MutableList<Int>>()
        noms.forEachIndexed { i, (_, nom) -> g.getOrPut(nom ?: "jeton ${i + 1} (compte non lu)") { mutableListOf() } += i + 1 }
        return g
    }

    /**
     * État des comptes Hugging Face pour le rapport des moteurs : à quel compte appartient chaque jeton (deux jetons du
     * même compte ne doublent pas le quota), lesquels sont en pause et jusqu'à quand, avec le dernier refus de HF mot pour mot.
     */
    fun etat(app: JarvisApp): String {
        val tous = tous(app)
        if (tous.isEmpty()) return "Hugging Face : aucun jeton enregistré."
        val noms = tous.map { it to compte(it) }
        val groupes = parCompte(noms)
        val heure = java.text.SimpleDateFormat("HH:mm", java.util.Locale.FRANCE)
        val maintenant = System.currentTimeMillis()
        val lignes = mutableListOf<String>()
        val reels = groupes.keys.count { !it.startsWith("jeton ") && it != "refusé" }
        lignes += "Hugging Face : ${tous.size} jeton${if (tous.size > 1) "s" else ""} → $reels compte${if (reels > 1) "s" else ""} différent${if (reels > 1) "s" else ""}" +
            " (chaque compte gratuit : ≈ 5 min de GPU et quelques générations par jour, rechargées 24 h après la première utilisation)"
        for ((nom, idx) in groupes) {
            val jetons = idx.map { tous[it - 1] }
            val pause = jetons.mapNotNull { pauses[it] }.filter { it > maintenant }.maxOrNull()
            val etat = when {
                nom == "refusé" -> "❌ jeton refusé par Hugging Face (supprimé ou expiré) : remplace-le"
                pause != null -> "⏳ en pause jusqu'à ${heure.format(java.util.Date(pause))}" + (jetons.firstNotNullOfOrNull { refus[it] }?.let { " — HF : « $it »" } ?: "")
                else -> "✅ disponible"
            }
            val doublon = if (idx.size > 1 && nom != "refusé" && !nom.startsWith("jeton ")) " ⚠️ ${idx.size} jetons du MÊME compte (un seul quota)" else ""
            lignes += "• ${if (nom.startsWith("jeton ") || nom == "refusé") "jeton ${idx.joinToString(", ")}" else "$nom (jeton ${idx.joinToString(", ")})"} : $etat$doublon"
        }
        return lignes.joinToString("\n")
    }

    /**
     * Exécute [bloc] avec chaque compte disponible tour à tour jusqu'à un succès. Un refus pour quota ou jeton passe au
     * compte suivant (le compte refusé est mis de côté) ; toute autre erreur est remontée telle quelle.
     */
    suspend fun <T> avec(app: JarvisApp, bloc: suspend (String) -> T): T {
        val tous = tous(app)
        if (tous.isEmpty()) throw ApiException(401, "aucun jeton Hugging Face : ajoute-le dans Réglages › IA › Images & vidéo (gratuit, huggingface.co/settings/tokens)")
        val liste = disponibles(app)
        if (liste.isEmpty()) throw ApiException(429, "quota GPU gratuit épuisé sur ${if (tous.size > 1) "tes ${tous.size} comptes" else "ton compte"} Hugging Face " +
            "(quelques minutes de GPU par jour et par compte ; il se recharge au fil des heures — redémarrer JARVIS refait un essai sur tous les comptes)")
        var derniere: Exception? = null
        for (j in liste) {
            try { return bloc(j) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                derniere = e
                val m = e.message.orEmpty()
                when {
                    e is ApiException && (e.code == 401 || e.code == 403) -> mettreDeCote(j, 24, m)
                    // « 120s requested vs. 45s left » : le compte garde du quota pour un appel plus court (pas mis de côté).
                    e is HfImage.QuotaEpuise || refusDuCompte(m) -> if ((secondesRestantes(m) ?: 0) < 20) mettreDeCote(j, heuresAvantRetour(m) ?: 6, m)
                    else -> throw e
                }
            }
        }
        // Tous les comptes sont maintenant épuisés (certains l'étaient déjà avant cet essai) : le dire clairement.
        if (disponibles(app).isEmpty() && tous.size > 1)
            throw ApiException(429, "quota GPU gratuit épuisé sur tes ${tous.size} comptes Hugging Face (quelques minutes de GPU par jour et par compte, rechargées au fil des heures ; " +
                "dernier refus : ${derniere?.message?.take(220)})")
        val n = liste.size
        throw ApiException(429, (derniere?.message ?: "refus de Hugging Face") + if (n > 1) " (essayé sur tes $n comptes)" else "")
    }
}
