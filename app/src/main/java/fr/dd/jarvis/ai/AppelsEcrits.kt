package fr.dd.jarvis.ai

import org.json.JSONObject

/**
 * APPELS D'OUTILS ÉCRITS EN TEXTE : certains modèles (ou Hermès) répondent par le texte de l'appel au lieu de l'appeler
 * vraiment — « video_montage(sujet="…", duree="40", …) », « print(default_api.tiktok_video(…)) »,
 * « <tool_call>{"name": …, "arguments": {…}}</tool_call> », « <function=…>{…}</function> ». Tu voyais alors ce texte
 * et rien ne se lançait. Une réponse qui n'est QUE cet appel, pour un outil de création autorisé, est exécutée.
 */
object AppelsEcrits {
    /** Outils de création (rien d'irréversible) qu'un appel écrit peut déclencher. */
    val AUTORISES = setOf("video_montage", "tiktok_video", "generer_video", "chanson_creer", "serie_creer", "serie_episode", "video_retoucher")

    /** L'appel écrit qui constitue TOUTE la réponse : (outil, arguments) ; null sinon (texte normal, outil non autorisé). */
    fun lire(reponse: String, autorises: Set<String> = AUTORISES): Pair<String, JSONObject>? {
        var t = reponse.trim()
        if (t.isEmpty() || t.length > 20_000) return null
        // Enveloppes courantes : bloc de code, <tool_call>, <function=nom>{…}</function>, print(default_api.…).
        t = t.removePrefix("```tool_code").removePrefix("```python").removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        Regex("(?s)^<tool_call>\\s*(\\{.*\\})\\s*(</tool_call>)?$").find(t)?.let { m -> return json(m.groupValues[1], autorises) }
        Regex("(?s)^<function=([A-Za-z_]\\w*)>\\s*(\\{.*\\})\\s*(</function>)?$").find(t)?.let { m ->
            val nom = m.groupValues[1]
            if (nom !in autorises) return null
            return runCatching { nom to JSONObject(m.groupValues[2]) }.getOrNull()
        }
        if (t.startsWith("{")) return json(t, autorises)
        t = t.replace(Regex("^print\\s*\\(\\s*"), "").replace(Regex("^(default_api|functions|tools)\\."), "")
        val tete = Regex("^([A-Za-z_]\\w*)\\s*\\(").find(t) ?: return null
        val nom = tete.groupValues[1]
        if (nom !in autorises) return null
        val args = kwargs(t.substring(tete.range.last + 1)) ?: return null
        return nom to args
    }

    private fun json(t: String, autorises: Set<String>): Pair<String, JSONObject>? = runCatching {
        val o = JSONObject(t)
        val nom = o.optString("name").ifBlank { o.optString("tool") }.ifBlank { o.optString("function") }
        if (nom !in autorises) return null
        val a = o.opt("arguments") ?: o.opt("parameters") ?: o.opt("args")
        nom to when (a) { is JSONObject -> a; is String -> JSONObject(a); else -> JSONObject() }
    }.getOrNull()

    /**
     * Arguments nommés « cle="valeur", n=40, ok=True » jusqu'à la parenthèse fermante (ou la fin : réponse coupée, une
     * chaîne non terminée est close). Null si ce n'est pas une liste d'arguments nommés.
     */
    internal fun kwargs(s: String): JSONObject? {
        val o = JSONObject()
        var i = 0
        fun blancs() { while (i < s.length && (s[i].isWhitespace() || s[i] == ',')) i++ }
        while (true) {
            blancs()
            if (i >= s.length || s[i] == ')') break
            val cle = Regex("^[A-Za-z_]\\w*").find(s.substring(i))?.value ?: return null
            i += cle.length
            while (i < s.length && s[i].isWhitespace()) i++
            if (i >= s.length || (s[i] != '=' && s[i] != ':')) return null
            i++
            while (i < s.length && s[i].isWhitespace()) i++
            if (i >= s.length) { o.put(cle, ""); break }
            val c = s[i]
            if (c == '"' || c == '\'') {
                val triple = s.startsWith("$c$c$c", i)
                val fin = if (triple) "$c$c$c" else c.toString()
                i += fin.length
                val b = StringBuilder()
                while (i < s.length && !s.startsWith(fin, i)) {
                    if (s[i] == '\\' && i + 1 < s.length) {
                        b.append(when (val e = s[i + 1]) { 'n' -> '\n'; 't' -> '\t'; else -> e }); i += 2
                    } else { b.append(s[i]); i++ }
                }
                i += fin.length   // au-delà de la fin si la chaîne n'était pas terminée (réponse coupée)
                o.put(cle, b.toString())
            } else {
                val debut = i
                var prof = 0
                while (i < s.length) {
                    val x = s[i]
                    if (x == '(' || x == '[' || x == '{') prof++
                    if (x == ')' || x == ']' || x == '}') { if (prof == 0) break; prof-- }
                    if (x == ',' && prof == 0) break
                    i++
                }
                val v = s.substring(debut, i).trim()
                o.put(cle, when {
                    v.equals("true", true) -> true
                    v.equals("false", true) -> false
                    v == "None" || v == "null" -> ""
                    v.toLongOrNull() != null -> v.toLong()
                    v.toDoubleOrNull() != null -> v.toDouble()
                    else -> v
                })
            }
        }
        return o.takeIf { it.length() > 0 }
    }
}
