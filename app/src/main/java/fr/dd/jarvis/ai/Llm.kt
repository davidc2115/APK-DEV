package fr.dd.jarvis.ai

import fr.dd.jarvis.data.Store
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Façade des fournisseurs, chacun avec plusieurs clés en rotation :
 *  - cerveau (conversation + outils) : Groq → Gemini → Cloudflare ;
 *  - agents (planning, mails, contacts) : Gemini → Groq → Cloudflare.
 * L'Ollama du serveur de la maison n'est plus utilisé (ni en premier, ni en secours).
 * Une clé qui atteint son quota est mise en pause le temps indiqué par le fournisseur ; quand toutes les clés d'un
 * fournisseur sont en pause, on passe immédiatement au suivant.
 */
class Llm(private val store: Store) {
    val groqRing = KeyRing { store.groqKeys.toList() }
    private val geminiRing = KeyRing { store.geminiKeys.toList().filterNot(KeyRing::estCleOpenAi) }
    val openaiRing = KeyRing { store.openaiKeys.toList() }
    val groq = GroqClient(groqRing) { store.groqModel.value }
    val openai = OpenAiClient(openaiRing) { store.openaiModel.value }

    /** (clés, en pause, refus de quota dans la dernière heure) — tableau de santé. */
    fun etatGemini() = Triple(geminiRing.count(), geminiRing.pausedCount(), geminiRing.quotasDerniereHeure())
    fun etatGroq() = Triple(groqRing.count(), groqRing.pausedCount(), groqRing.quotasDerniereHeure())
    val gemini = GeminiClient(geminiRing) { store.geminiModel.value }
    /** Relais du cerveau (appel d'outils) quand TOUTES les clés Groq sont épuisées : mêmes clés que les agents. */
    val geminiChat = GeminiChatClient(geminiRing) { store.geminiModel.value }

    init {
        // Refus de localisation de Google : relais possible par la passerelle IA des comptes Cloudflare.
        GeminiPasserelle.comptes = { store.cfAccounts.toList() }
    }
    /** Dernier recours en ligne du cerveau, après Groq puis Gemini. */
    val cloudflare = CloudflareChatClient({ store.cfAccounts.toList() }) { store.cfChatModel.value }

    /** Fournisseur qui a répondu au dernier tour du cerveau (« Groq », « Gemini (relais) »…), et quand. */
    @Volatile var dernierFournisseur: String = ""
    @Volatile var dernierRelais: Long = 0L

    fun keyStatus(): String {
        val g = groqRing.count()
        val m = geminiRing.count()
        val c = store.cfAccounts.count { it.contains(':') }
        val o = openaiRing.count()
        return "Groq $g clé(s)" + (if (groqRing.pausedCount() > 0) " (${groqRing.pausedCount()} en pause)" else "") +
            " · Gemini $m clé(s)" + (if (geminiRing.pausedCount() > 0) " (${geminiRing.pausedCount()} en pause)" else "") +
            " · OpenAI $o clé(s)" + (if (openaiRing.pausedCount() > 0) " (${openaiRing.pausedCount()} en pause)" else "") +
            store.geminiKeys.count(KeyRing::estCleOpenAi).takeIf { it > 0 }?.let { "\n⚠️ $it clé(s) au format OpenAI (sk-…) sont enregistrées dans Gemini : conservées, mais exclues des appels Google." }.orEmpty() +
            " · Cloudflare $c compte(s)" + (cloudflare.etat().second.takeIf { it > 0 }?.let { " ($it en pause)" } ?: "") +
            groqRing.refuseesMasquees().takeIf { it.isNotEmpty() }?.let { "\n⚠️ Clé(s) Groq refusée(s) par Groq (invalides ou révoquées) : ${it.joinToString(", ")} — remplace-les" } .orEmpty() +
            geminiRing.refuseesMasquees().takeIf { it.isNotEmpty() }?.let { "\n⚠️ Clé(s) Gemini refusée(s) : ${it.joinToString(", ")}" }.orEmpty() +
            "\nOrdre : Groq → Gemini → OpenAI → Cloudflare" +
            (if (dernierRelais > 0 && System.currentTimeMillis() - dernierRelais < 3_600_000L) " · dernier relais : $dernierFournisseur à " +
                java.text.SimpleDateFormat("HH:mm", java.util.Locale.FRANCE).format(java.util.Date(dernierRelais)) else "")
    }

    /** Dernière erreur des agents (affichée quand un repli sans IA est utilisé). */
    @Volatile
    var lastError: String = ""

    /** Agent : Gemini d'abord (clés en rotation), puis Groq en secours. Échoue avec un message lisible. */
    /** Longue rédaction (site web, document complet) : Gemini avec une grande sortie, sinon la chaîne habituelle. */
    suspend fun redigerLong(system: String, user: String): String {
        if (geminiRing.count() > 0) runCatching { return gemini.generateLong(system, user).ifBlank { throw IllegalStateException("réponse vide") } }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        return agent(system, user)
    }

    /** [temperature] (Gemini) : 0,3 par défaut ; plus haut pour l'écriture créative (scénarios, idées). */
    suspend fun agent(system: String, user: String, temperature: Double = 0.3, maxTokens: Int = 2048): String {
        val errors = mutableListOf<String>()
        if (geminiRing.count() > 0) {
            try {
                return try {
                    gemini.generate(system, user, temperature, maxTokens)
                } catch (e: ApiException) {
                    // Le modèle choisi dans les Réglages n'est plus remplacé d'office : le repli se fait appel par appel.
                    throw e
                }.ifBlank { throw IllegalStateException("réponse vide") }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                errors += "Gemini : " + (e.message ?: e.javaClass.simpleName).take(160)
            }
        }
        if (openaiRing.count() > 0) {
            try {
                return openai.plain(system, user).ifBlank { throw IllegalStateException("réponse vide") }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { errors += "OpenAI : " + (e.message ?: e.javaClass.simpleName).take(160) }
        }
        if (groqRing.count() > 0) {
            try {
                return plainGroq(system, user).ifBlank { throw IllegalStateException("réponse vide") }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                errors += "Groq : " + (e.message ?: e.javaClass.simpleName).take(160)
            }
        }
        if (cloudflare.disponible()) {
            try {
                val msgs = JSONArray().put(JSONObject().put("role", "system").put("content", system)).put(JSONObject().put("role", "user").put("content", user))
                return cloudflare.chat(msgs, null).texteIA().trim().ifBlank { throw IllegalStateException("réponse vide") }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                errors += "Cloudflare : " + (e.message ?: e.javaClass.simpleName).take(160)
            }
        }
        lastError = errors.joinToString(" | ").ifBlank { "aucune clé configurée" }
        throw IllegalStateException(lastError)
    }

    private suspend fun plainGroq(system: String, user: String): String = try {
        groq.plain(system, user)
    } catch (e: ApiException) {
        if (e.code == 404 && autoFixGroq()) groq.plain(system, user) else throw e
    }

    /** Appel du cerveau ; si le modèle n'existe plus (404), choisit automatiquement un modèle disponible.
     *  [forceText] = interdit explicitement un appel d'outil ce tour-ci (reprise après un échec), en gardant les outils
     *  visibles pour le modèle plutôt que de les retirer (ce qui provoquait une erreur Groq, cf. Clients.kt).
     *
     *  La requête part COMPLÈTE (palier 0 : prompt, règles, notes, résultats d'outils) ; elle n'est compactée que si le
     *  compte Groq la refuse (413 / jetons par minute) — et la limite du compte, une fois apprise, est appliquée d'avance
     *  aux requêtes suivantes : plus d'aller-retour perdu à chaque demande, sans dégrader les comptes qui n'ont pas cette
     *  limite. [prioritaires] / [requete] : outils à garder en priorité au-delà de 128 (limite Groq). */
    suspend fun groqChat(messages: org.json.JSONArray, tools: org.json.JSONArray?, forceText: Boolean = false,
                         prioritaires: Set<String> = emptySet(), requete: String = ""): org.json.JSONObject {
        val outils = BudgetRequeteIA.outils(tools, 0, prioritaires, requete)
        val erreurGroq = try {
            return groqSeul(messages, outils, forceText).also { dernierFournisseur = "Groq" }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { e }
        // Toutes les clés Groq ont échoué (quota, pause, panne, aucune clé) : Gemini (toutes ses clés), puis Cloudflare.
        return relaisApresGroq(messages, outils, forceText, erreurGroq)
    }

    /** Limite de jetons par requête apprise du compte Groq (« Limit 12000, Requested 18765 »), 0 = inconnue. */
    @Volatile private var limiteJetonsGroq = 0
    private fun sortieGroq(niveau: Int) = when (niveau) { 0 -> 900; 1 -> 800; 2 -> 650; else -> 400 }

    /** Palier le plus doux qui tient dans la limite apprise (marge de 8 %). */
    private fun palierPour(messages: org.json.JSONArray, tools: org.json.JSONArray?, depuis: Int = 0): Int {
        val limite = limiteJetonsGroq
        if (limite <= 0) return depuis
        var n = depuis
        while (n < 3 && BudgetRequeteIA.jetons(BudgetRequeteIA.messages(messages, n), BudgetRequeteIA.outils(tools, n)) + sortieGroq(n) > limite * 0.92) n++
        return n
    }

    private fun apprendreLimite(e: ApiException) {
        // 413 « Request too large … Limit 12000, Requested 18765 » : la requête seule dépasse la limite du compte.
        if (e.code != 413 && !Regex("request too large", RegexOption.IGNORE_CASE).containsMatchIn(e.message.orEmpty())) return
        Regex("Limit (\\d+), Requested (\\d+)").find(e.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 2_000..2_000_000 }
            ?.let { limiteJetonsGroq = it }
    }

    private suspend fun groqSeul(messages: org.json.JSONArray, tools: org.json.JSONArray?, forceText: Boolean): org.json.JSONObject {
        var niveau = palierPour(messages, tools)
        var modeleCorrige = false
        while (true) {
            val m = BudgetRequeteIA.messages(messages, niveau)
            val t = BudgetRequeteIA.outils(tools, niveau)
            try {
                return groq.chat(m, t, sortieGroq(niveau), forceText)
            } catch (e: ApiException) {
                when {
                    e.code == 404 && !modeleCorrige && autoFixGroq() -> modeleCorrige = true
                    requeteTropGrosse(e) && niveau < 3 -> {
                        apprendreLimite(e)
                        niveau = palierPour(messages, tools, niveau + 1)
                        fr.dd.jarvis.voice.JournalVoix.noter("brain", "Groq : requête trop grosse → compactage palier $niveau" +
                            (if (limiteJetonsGroq > 0) " (limite du compte ${limiteJetonsGroq} jetons)" else ""))
                    }
                    else -> throw e
                }
            }
        }
    }

    /**
     * Relais quand Groq ne répond plus : Gemini (format OpenAI avec outils, clés en rotation) puis OpenAI, puis
     * Cloudflare (comptes en rotation). [cloudflareCompact] : requête déjà réduite réutilisée pour les relais ; sinon
     * l'originale. Gemini et OpenAI ont de grands contextes : requête complète d'abord, compactée seulement s'ils la
     * refusent ; Cloudflare (petits modèles) reçoit directement une version compacte. Si tout échoue, on remonte
     * l'erreur Groq d'origine, complétée des autres.
     */
    suspend fun relaisApresGroq(messages: org.json.JSONArray, tools: org.json.JSONArray?, forceText: Boolean, origine: Exception,
                                cloudflareCompact: Pair<org.json.JSONArray, org.json.JSONArray?>? = null, sansGemini: Boolean = false): org.json.JSONObject {
        val erreurs = mutableListOf("Groq : " + (origine.message ?: origine.javaClass.simpleName).take(140))
        if (sansGemini) erreurs += "Gemini : déjà essayé en premier"
        val source = cloudflareCompact ?: (messages to tools)
        val m0 = BudgetRequeteIA.messages(source.first, 0)
        val t0 = BudgetRequeteIA.outils(source.second, 0)
        if (geminiChat.disponible() && !sansGemini) {
            try {
                return try {
                    geminiChat.chat(m0, t0, 1000, forceText)
                } catch (e: ApiException) {
                    if (requeteTropGrosse(e)) geminiChat.chat(BudgetRequeteIA.messages(source.first, 2), BudgetRequeteIA.outils(source.second, 2), 650, forceText) else throw e
                }.also { noterRelais("Gemini") }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                erreurs += "Gemini : " + (e.message ?: e.javaClass.simpleName).take(140)
            }
        }
        if (openai.disponible()) {
            try {
                return try {
                    openai.chat(m0, t0, 1200, forceText)
                } catch (e: ApiException) {
                    if (requeteTropGrosse(e)) openai.chat(BudgetRequeteIA.messages(source.first, 2), BudgetRequeteIA.outils(source.second, 2), 650, forceText) else throw e
                }.also { noterRelais("OpenAI") }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                erreurs += "OpenAI : " + (e.message ?: e.javaClass.simpleName).take(140)
            }
        }
        if (cloudflare.disponible()) {
            try {
                return try {
                    cloudflare.chat(BudgetRequeteIA.messages(source.first, 1), if (forceText) null else BudgetRequeteIA.outils(source.second, 1))
                } catch (e: ApiException) {
                    if (requeteTropGrosse(e)) cloudflare.chat(BudgetRequeteIA.messages(source.first, 3), if (forceText) null else BudgetRequeteIA.outils(source.second, 3))
                    else throw e
                }.also { noterRelais("Cloudflare") }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                erreurs += "Cloudflare : " + (e.message ?: e.javaClass.simpleName).take(140)
            }
        }
        lastError = erreurs.joinToString(" | ")
        throw if (origine is ApiException) ApiException(origine.code, lastError) else IllegalStateException(lastError, origine)
    }

    private fun requeteTropGrosse(e: ApiException): Boolean {
        val m = e.message.orEmpty()
        return e.code == 413 ||
            (e.code == 429 && Regex("tokens per minute|token limit|input token", RegexOption.IGNORE_CASE).containsMatchIn(m)) ||
            (e.code == 400 && Regex("maximum number of items|context length|too many tokens|request too large|payload too large|input is too long", RegexOption.IGNORE_CASE).containsMatchIn(m))
    }

    private fun noterRelais(qui: String) { dernierFournisseur = "$qui (relais)"; dernierRelais = System.currentTimeMillis() }

    /** Fournisseur qui a répondu au dernier tour du moteur Hermès (affiché dans le diagnostic). */
    @Volatile var fournisseurHermes: String = ""
        private set
    fun noterFournisseurHermes(qui: String) { fournisseurHermes = qui }

    private fun compacter(messages: org.json.JSONArray, niveau: Int): org.json.JSONArray {
        val sys = if (niveau == 1) 5000 else 2800
        val txt = if (niveau == 1) 700 else 350
        val outil = if (niveau == 1) 1800 else 800
        val src = (0 until messages.length()).map { messages.getJSONObject(it) }
        val dernierUser = src.indexOfLast { it.optString("role") == "user" }
        // Messages simples (sans appel d'outil) trop anciens : on ne garde que les plus récents.
        val anciens = src.withIndex().filter { (i, m) -> i < dernierUser && m.optString("role") in setOf("user", "assistant") && !m.has("tool_calls") }.map { it.index }
        val aGarder = anciens.takeLast(if (niveau == 1) 6 else 2).toSet()
        val out = org.json.JSONArray()
        src.forEachIndexed { i, m ->
            val role = m.optString("role")
            if (i < dernierUser && role in setOf("user", "assistant") && !m.has("tool_calls") && i !in aGarder) return@forEachIndexed
            val c = org.json.JSONObject(m.toString())
            val limite = when (role) { "system" -> sys; "tool" -> outil; else -> txt }
            if (c.opt("content") is String) c.put("content", c.getString("content").let { if (it.length > limite) it.take(limite) + "…" else it })
            out.put(c)
        }
        return out
    }

    private fun compacterSchema(tools: org.json.JSONArray?, niveau: Int): org.json.JSONArray? {
        if (tools == null) return null
        val out = org.json.JSONArray()
        for (i in 0 until tools.length()) {
            val t = org.json.JSONObject(tools.getJSONObject(i).toString())
            val f = t.getJSONObject("function")
            f.put("description", f.optString("description").take(if (niveau == 1) 160 else 90))
            f.optJSONObject("parameters")?.optJSONObject("properties")?.let { p ->
                p.keys().forEach { k -> p.optJSONObject(k)?.let { o -> if (niveau == 2) o.remove("description") else o.put("description", o.optString("description").take(70)) } }
            }
            out.put(t)
        }
        return out
    }

    suspend fun listGroqModels(): List<String> = firstKey(store.groqKeys.toList()) { groq.listModels(it) }
    suspend fun listGeminiModels(): List<String> = firstKey(store.geminiKeys.toList().filterNot(KeyRing::estCleOpenAi)) { gemini.listModels(it) }
    suspend fun listOpenAiModels(): List<String> = firstKey(store.openaiKeys.toList()) { openai.listModels(it) }

    private suspend fun <T> firstKey(keys: List<String>, f: suspend (String) -> T): T {
        var last: Exception = IllegalStateException("Aucune clé configurée")
        for (k in keys) try { return f(k) } catch (e: Exception) { last = e }
        throw last
    }

    fun bestGroq(models: List<String>): String? {
        val pref = listOf("llama-3.3-70b-versatile", "openai/gpt-oss-120b", "openai/gpt-oss-20b", "llama-3.1-8b-instant")
        return pref.firstOrNull { it in models } ?: models.firstOrNull { it.startsWith("llama") && !it.contains("guard") }
    }

    fun bestGemini(models: List<String>): String? {
        val pref = listOf("gemini-3.8-flash", "gemini-3.6-flash", "gemini-flash-latest", "gemini-3.5-flash-lite", "gemini-2.5-flash")
        pref.firstOrNull { it in models }?.let { return it }
        return models.filter { it.contains("flash") && !it.contains("preview") && !it.contains("exp") }.maxOrNull()
    }

    suspend fun autoFixGroq(): Boolean = try {
        val m = bestGroq(listGroqModels())
        if (m != null && m != store.groqModel.value) { store.groqModel.set(m); true } else false
    } catch (e: Exception) { false }

    suspend fun autoFixGemini(): Boolean = try {
        val m = bestGemini(listGeminiModels())
        if (m != null && m != store.geminiModel.value) { store.geminiModel.set(m); true } else false
    } catch (e: Exception) { false }

    suspend fun testGroqKeys(): List<String> = store.groqKeys.toList().map { k ->
        mask(k) + " : " + try {
            val t0 = System.currentTimeMillis(); groq.ping(k); "✅ OK (${System.currentTimeMillis() - t0} ms)"
        } catch (e: Exception) {
            "❌ " + (e.message ?: "erreur").take(90)
        }
    }

    suspend fun testOpenAiKeys(): List<String> = store.openaiKeys.toList().map { k ->
        mask(k) + " : " + try {
            val t0 = System.currentTimeMillis(); openai.ping(k); "✅ OK (${System.currentTimeMillis() - t0} ms)"
        } catch (e: Exception) {
            "❌ " + (e.message ?: "erreur").take(90)
        }
    }

    suspend fun testGeminiKeys(): List<String> = store.geminiKeys.toList().map { k ->
        if (KeyRing.estCleOpenAi(k)) return@map mask(k) + " : ⚠️ CLÉ OPENAI — non envoyée à Gemini"
        mask(k) + " : " + testerGemini(k)
    }

    /** Test d'une clé Gemini sur le point d'accès du chat (celui de Jarvis et d'Hermès) ; succès = clé réhabilitée. */
    /**
     * Test d'une clé Gemini par CHAQUE voie (API native, compatible OpenAI avec Bearer ou en-tête), pour savoir laquelle
     * marche : les clés « AQ. » d'AI Studio passent par l'API native ; un refus de localisation sur toutes les voies vient
     * de l'adresse IP (la passerelle Cloudflare est alors essayée si un compte Cloudflare est enregistré).
     */
    private suspend fun testerGemini(k: String): String = try {
        val t0 = System.currentTimeMillis()
        val essais = geminiChat.diagnostic(k)
        val ok = essais.filter { it.second == null }.map { it.first }
        val modele = GeminiModeles.pour(k, store.geminiModel.value.ifBlank { "gemini-2.5-flash" }.removePrefix("models/"))
        val detail = essais.joinToString(" · ") { (v, e) -> v.libelle + " " + (if (e == null) "✅" else "❌ ${e.code}") }
        if (ok.isNotEmpty()) {
            geminiRing.effacer(k)
            "✅ OK (${System.currentTimeMillis() - t0} ms, $detail)" + (if (modele != store.geminiModel.value.trim().removePrefix("models/")) " — modèle « ${store.geminiModel.value} » non ouvert à cette clé : « $modele » utilisé à la place" else " — modèle « $modele »") +
                (if (GeminiPasserelle.etat.startsWith("passerelle Cloudflare OK")) " — par la passerelle Cloudflare (Google refuse l'adresse du téléphone)" else "")
        } else {
            val e = essais.first { it.second != null }.second!!
            val localisation = essais.all { Http.refusLocalisation(it.second?.message.orEmpty()) }
            "❌ " + KeyRing.motif(e.code, e.message.orEmpty()) + " ($detail)" + when {
                localisation && GeminiPasserelle.disponible() -> " → Google refuse l'adresse IP de cette connexion (pas la clé) sur toutes les voies, et la passerelle Cloudflare n'a pas pris le relais : ${GeminiPasserelle.etat.ifBlank { "pas de réponse" }}."
                localisation -> " → Google refuse l'adresse IP de cette connexion (pas la clé) sur toutes les voies. Ajoute un compte Cloudflare (Réglages › IA › Cloudflare, jeton avec les droits « AI Gateway ») : Jarvis fera passer Gemini par ta passerelle Cloudflare. En attendant, il se replie sur ses autres IA (Groq…)."
                else -> ""
            }
        }
    } catch (e: Exception) {
        "❌ " + (e.message ?: "erreur").take(120)
    }


    /**
     * Diagnostic des clés IA enregistrées dans JARVIS.
     * Les secrets ne sont jamais inclus dans les requêtes de sortie ni dans les messages d'erreur.
     * Les tests d'inférence utilisent au maximum un jeton lorsque le modèle est configuré.
     */
    suspend fun testerClesApi(fournisseurRaw: String = "tous"): String {
        val alias = mapOf("all" to "tous", "tout" to "tous", "toutes" to "tous", "google" to "gemini", "hf" to "huggingface", "hugging face" to "huggingface", "cloudflare workers ai" to "cloudflare", "workers ai" to "cloudflare", "z.ai" to "zai")
        val fournisseur = alias[fournisseurRaw.trim().lowercase()] ?: fournisseurRaw.trim().lowercase().ifBlank { "tous" }
        val connus = setOf("tous", "groq", "gemini", "openai", "cloudflare", "zai", "openrouter", "nvidia", "mistral", "huggingface")
        if (fournisseur !in connus) return "Fournisseur inconnu. Choix : tous, Groq, Gemini, Cloudflare, Z.ai, OpenRouter, NVIDIA, Mistral ou Hugging Face."

        val resultats = mutableListOf<Pair<Boolean, String>>()
        suspend fun verifier(label: String, action: suspend () -> String) {
            val debut = System.currentTimeMillis()
            val resultat = try {
                true to action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                false to statutErreurApi(e.code)
            } catch (e: IllegalArgumentException) {
                false to "CONFIGURATION INVALIDE"
            } catch (e: Exception) {
                false to "ERREUR RÉSEAU (${e.javaClass.simpleName})"
            }
            resultats.add(resultat.first to "$label — ${resultat.second} (${System.currentTimeMillis() - debut} ms)")
        }

        if (fournisseur == "tous" || fournisseur == "groq") {
            for ((i, key) in store.groqKeys.toList().withIndex()) {
                verifier("Groq #${i + 1} (${mask(key)})") {
                    val modele = store.groqModel.value
                    try {
                        groq.ping(key)
                        "✅ VALIDÉ — clé, modèle « $modele » et appel de test acceptés"
                    } catch (e: ApiException) {
                        if (e.code != 400 && e.code != 404) throw e
                        val modeles = groq.listModels(key)
                        "⚠️ CLÉ ACCEPTÉE — ${modeles.size} modèles accessibles, mais le modèle configuré « $modele » est refusé"
                    }
                }
            }
        }

        if (fournisseur == "tous" || fournisseur == "gemini") {
            for ((i, key) in store.geminiKeys.toList().withIndex()) {
                if (KeyRing.estCleOpenAi(key)) {
                    resultats.add(false to "Gemini #${i + 1} (${mask(key)}) — ⚠️ FORMAT OPENAI : clé conservée, exclue des appels Gemini")
                    continue
                }
                // Point d'accès réellement utilisé par Jarvis et Hermès ; le motif exact de Google est affiché en cas d'échec.
                val r = testerGemini(key)
                resultats.add(r.startsWith("✅") to "Gemini #${i + 1} (${mask(key)}) — " + r.replace("✅ OK", "✅ VALIDÉ"))
            }
        }

        if (fournisseur == "tous" || fournisseur == "openai") {
            for ((i, key) in store.openaiKeys.toList().withIndex()) {
                verifier("OpenAI #${i + 1} (${mask(key)})") {
                    val modele = store.openaiModel.value
                    try {
                        openai.ping(key)
                        "✅ VALIDÉ — clé, modèle « $modele » et appel de test acceptés"
                    } catch (e: ApiException) {
                        if (e.code != 400 && e.code != 404) throw e
                        val modeles = openai.listModels(key)
                        "⚠️ CLÉ ACCEPTÉE — ${modeles.size} modèles accessibles, mais le modèle configuré « $modele » est refusé"
                    }
                }
            }
        }

        if (fournisseur == "tous" || fournisseur == "cloudflare") {
            for ((i, entry) in store.cfAccounts.toList().withIndex()) {
                val parts = entry.split(":", limit = 2)
                if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                    verifier("Cloudflare #${i + 1} (compte masqué)") {
                        testerCloudflare(parts[0], parts[1])
                        "✅ VALIDÉ — accès Workers AI et appel de test acceptés"
                    }
                }
            }
        }

        val externes = listOf(
            "zai" to "Z.ai",
            "openrouter" to "OpenRouter",
            "nvidia" to "NVIDIA",
            "mistral" to "Mistral",
            "huggingface" to "Hugging Face"
        )
        for ((id, nom) in externes) {
            if (fournisseur == "tous" || fournisseur == id) {
                val key = store.externalProviderKey(id)
                if (key.isNotBlank()) verifier("$nom (${mask(key)})") {
                    testerFournisseurCompatible(id, key)
                    "✅ VALIDÉ — clé et accès API acceptés"
                }
            }
        }

        if (resultats.isEmpty()) {
            return if (fournisseur == "tous") "Aucune clé IA configurée dans les réglages de JARVIS."
            else "Aucune clé $fournisseur configurée dans les réglages de JARVIS."
        }
        val valides = resultats.count { it.first }
        val echecs = resultats.size - valides
        return "Diagnostic des clés API terminé : $valides validée(s), $echecs à vérifier.\n" +
            resultats.joinToString("\n") { it.second } +
            "\n\nLes clés complètes ne sont jamais affichées. Les appels de test d'inférence sont limités à un jeton lorsque le modèle est configuré."
    }

    private fun statutErreurApi(code: Int): String = when (code) {
        401 -> "❌ CLÉ REFUSÉE (HTTP 401)"
        403 -> "⚠️ ACCÈS REFUSÉ (HTTP 403) — vérifier les permissions du jeton"
        402 -> "⚠️ FACTURATION OU CRÉDITS INSUFFISANTS (HTTP 402)"
        429 -> "⏳ QUOTA ÉPUISÉ OU LIMITE DE DÉBIT (HTTP 429)"
        400, 404 -> "⚠️ REQUÊTE, MODÈLE OU ENDPOINT À VÉRIFIER (HTTP $code) — la clé n'est pas nécessairement invalide"
        in 500..599 -> "⚠️ FOURNISSEUR MOMENTANÉMENT INDISPONIBLE (HTTP $code)"
        else -> "❌ REFUS DU FOURNISSEUR (HTTP $code)"
    }

    private suspend fun testerFournisseurCompatible(provider: String, key: String) = withContext(Dispatchers.IO) {
        val defaults = mapOf(
            "zai" to "https://api.z.ai/api/paas/v4",
            "openrouter" to "https://openrouter.ai/api/v1",
            "nvidia" to "https://integrate.api.nvidia.com/v1",
            "mistral" to "https://api.mistral.ai/v1",
            "huggingface" to "https://router.huggingface.co/v1"
        )
        val base = store.externalProviderEndpoint(provider).ifBlank { defaults[provider].orEmpty() }.trimEnd('/')
        require(base.startsWith("https://")) { "Endpoint HTTPS requis" }
        val model = store.externalProviderModel(provider).trim()
        val endpoint = when {
            model.isNotBlank() -> "$base/chat/completions"
            provider == "openrouter" && store.externalProviderEndpoint(provider).isBlank() -> "https://openrouter.ai/api/v1/auth/key"
            provider == "huggingface" && store.externalProviderEndpoint(provider).isBlank() -> "https://huggingface.co/api/whoami-v2"
            else -> "$base/models"
        }
        val request = if (model.isBlank()) {
            Request.Builder().url(endpoint).header("Authorization", "Bearer $key").get().build()
        } else {
            val body = JSONObject()
                .put("model", model)
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "ping")))
                .put("max_tokens", 1)
            Request.Builder().url(endpoint)
                .header("Authorization", "Bearer $key")
                .post(body.toString().toRequestBody(Http.JSON)).build()
        }
        Http.fast.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw ApiException(response.code, "HTTP ${response.code}")
        }
    }

    private suspend fun testerCloudflare(accountId: String, token: String) = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("model", store.cfChatModel.value.ifBlank { "@cf/meta/llama-3.3-70b-instruct-fp8-fast" })
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "ping")))
            .put("max_tokens", 1)
        val request = Request.Builder()
            .url("https://api.cloudflare.com/client/v4/accounts/$accountId/ai/v1/chat/completions")
            .header("Authorization", "Bearer $token")
            .post(body.toString().toRequestBody(Http.JSON)).build()
        Http.fast.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw ApiException(response.code, "HTTP ${response.code}")
        }
    }

    companion object {
        fun mask(k: String) = if (k.length > 10) k.take(4) + "…" + k.takeLast(4) else "••••"
    }
}
