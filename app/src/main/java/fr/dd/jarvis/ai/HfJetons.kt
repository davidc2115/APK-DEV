package fr.dd.jarvis.ai

import fr.dd.jarvis.JarvisApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap

/**
 * Plusieurs comptes Hugging Face (jeton principal + jetons supplémentaires des Réglages) utilisés à tour de rôle : le
 * quota gratuit ZeroGPU d'un compte est petit (≈ 3 utilisations et 5 min de GPU par jour). Un compte refusé pour quota
 * est mis de côté quelques heures et le suivant prend le relais ; une autre erreur (Space en panne) n'est pas retentée
 * sur les autres comptes, car elle ne dépend pas du compte (et chaque essai, même raté, consomme du quota).
 */
object HfJetons {

    /**
     * Vérifie le quota ZeroGPU officiel avant tout envoi au Space.
     * Échec fermé si le token ne peut pas lire la facturation, si la réponse est incomplète,
     * si un dépassement a déjà été utilisé ou si la réserve de sécurité est insuffisante.
     */
    private const val ZERO_GPU_QUOTA_URL = "https://huggingface.co/api/spaces/zero-gpu/quota"
    private const val RESERVE_GPU_SECONDS = 60.0
    private val quotaHttp = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    internal suspend fun verifierQuotaZeroGpu(token: String, reserveSeconds: Double = RESERVE_GPU_SECONDS) = withContext(Dispatchers.IO) {
        if (token.isBlank()) throw ApiException(401, "Jeton Hugging Face absent : contrôle du quota impossible. Aucun envoi effectué.")
        val request = Request.Builder()
            .url(ZERO_GPU_QUOTA_URL)
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        quotaHttp.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val detail = if (response.code == 401 || response.code == 403)
                    "Le jeton Hugging Face doit autoriser la lecture de la facturation et du quota (Read billing usage / read-billing)."
                else "Lecture du quota ZeroGPU impossible (HTTP ${response.code})."
                throw ApiException(response.code, "$detail Aucun clip n'a été envoyé.")
            }
            val quota = runCatching { JSONObject(raw) }.getOrElse {
                throw ApiException(0, "Réponse du quota ZeroGPU illisible. Aucun clip n'a été envoyé.")
            }
            val remaining = quota.optDouble("remaining", Double.NaN)
            val overquotaRaw = quota.opt("overquota_used")
            val overquota = when (overquotaRaw) {
                is Number -> overquotaRaw.toDouble()
                is Boolean -> if (overquotaRaw) 1.0 else 0.0
                is String -> overquotaRaw.toDoubleOrNull() ?: Double.NaN
                else -> Double.NaN
            }
            if (!remaining.isFinite() || !overquota.isFinite()) {
                throw ApiException(0, "Le quota ZeroGPU ne fournit pas toutes les informations nécessaires (remaining / overquota_used). Aucun clip n'a été envoyé.")
            }
            if (overquota > 0.0) {
                throw ApiException(429, "Hugging Face indique une utilisation au-delà du quota gratuit. Par sécurité, JARVIS bloque toute nouvelle génération vidéo.")
            }
            if (remaining < reserveSeconds) {
                throw ApiException(429, "Quota ZeroGPU insuffisant : ${remaining.toInt()} s restantes, ${reserveSeconds.toInt()} s de réserve requises. Aucun clip n'a été envoyé.")
            }
        }
    }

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

    private fun mettreDeCote(jeton: String, heures: Int) { pauses[jeton] = System.currentTimeMillis() + heures * 3_600_000L }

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
            try {
                verifierQuotaZeroGpu(j)
                return bloc(j)
            }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                derniere = e
                val m = e.message.orEmpty()
                when {
                    e is ApiException && (e.code == 401 || e.code == 403) -> mettreDeCote(j, 24)
                    // « 120s requested vs. 45s left » : le compte garde du quota pour un appel plus court (pas mis de côté).
                    e is HfImage.QuotaEpuise || refusDuCompte(m) -> if ((secondesRestantes(m) ?: 0) < 20) mettreDeCote(j, heuresAvantRetour(m) ?: 6)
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
