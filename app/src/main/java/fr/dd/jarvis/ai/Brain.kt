package fr.dd.jarvis.ai

import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

data class ChatMsg(val fromUser: Boolean, val text: String, val ts: Long = System.currentTimeMillis())

/**
 * Point d'entrée conversationnel de Jarvis. Le routeur choisit entre Hermès (cerveau : tâches complexes, automatismes,
 * sous-agents Groq/Gemini) et Jarvis (exécution rapide sur le téléphone). Quand Hermès confie une action à Jarvis
 * (outil MCP jarvis_agent), [reply] tourne avec pourHermes = true : pas de renvoi vers Hermès, pas de boucle.
 */
class Brain(
    private val llm: Llm,
    private val tools: ToolBox,
    private val app: fr.dd.jarvis.JarvisApp,
    private val userName: () -> String
) {
    /** Chemin suivi par une réponse (pour décider si Hermès doit reprendre la main). */
    private class Suivi { var cerveauJarvis = false; var hermesEssaye = false; var hermesIndisponible = false }

    /**
     * Jarvis d'abord : réflexes, puis Hermès seulement pour ce qui le demande clairement, sinon le cerveau rapide de
     * Jarvis. Si Jarvis n'aboutit pas (pas d'outil, rien trouvé, information manquante, erreur), Hermès reprend
     * AUTOMATIQUEMENT la demande — avec sa mémoire, ses notes, skills et outils — sans que l'utilisateur ait à le nommer.
     */
    /** La réponse en cours vient d'un réflexe ou d'un résultat d'outil rendu tel quel (pas d'une rédaction de l'IA). */
    @Volatile private var sortieDirecte = false
    /** Consigne enregistrée pendant cette demande (confirmée à la fin de la réponse). */
    @Volatile private var consigneRetenue: ConsignesExplicites.Consigne? = null

    /** La réponse directe vient d'une LECTURE (état, liste, valeurs) : on peut la refaire sans rien exécuter deux fois. */
    @Volatile private var sortieLecture = false
    /** Refaire la demande par le cerveau (sans réflexe ni résultat brut), pour appliquer une consigne. */
    @Volatile private var forcerCerveau = false
    /** Consigne apprise en arrière-plan pendant cette demande / le modèle a lui-même appelé memoire_ajouter. */
    @Volatile private var consigneApprise: ConsignesExplicites.Consigne? = null
    @Volatile private var memoireAjouteeCeTour = false
    /** Réflexes seuls (actions d'une routine) : s'arrête avant le bavardage, Hermès et l'IA. */
    @Volatile private var reflexesSeuls = false
    private val fond = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    private fun consigneExigeUneSuite(texte: String): Boolean = forcerCerveau || runCatching { Restitution.exigeUneSuite(app.memo.all(), texte) }.getOrDefault(false)

    private val DECLARER = Regex("^(?:jarvis )?(?:(?:qu est ce que|que|qu) (?:je dois|dois je|j ai a|il faut) declarer(?: (?:ce mois ci|en ce moment|bientot|maintenant|a l urssaf|aux impots))?|" +
        "(?:quelles sont |montre moi |donne moi )?mes (?:declarations|echeances (?:fiscales|sociales|urssaf|de declaration))|quelles declarations (?:je dois faire|dois je faire|a faire)|" +
        "(?:combien|quel montant) (?:je dois |dois je )?declarer(?: a l urssaf| aux impots| ce mois ci)?|qu est ce que j ai a declarer|ce que je dois declarer)$")

    private fun estLecture(outil: String?) = outil != null && (outil in LECTURES || outil in LECTURES_DIRECTES || outil == "ha_entites")

    /**
     * Consigne que les règles fixes n'ont pas reconnue (formulation libre, correction « je t'avais demandé un tableau ») :
     * analyse IA en arrière-plan, la réponse n'attend pas. Résultat : la consigne enregistrée, ou null.
     */
    private fun lancerApprentissage(history: List<ChatMsg>): kotlinx.coroutines.Deferred<ConsignesExplicites.Consigne?>? {
        val texte = history.lastOrNull()?.takeIf { it.fromUser }?.text ?: return null
        if (ConsignesExplicites.detecter(texte) != null || !ConsignesIA.candidat(texte)) return null
        val avant = history.dropLast(1)
        val reponsePrecedente = avant.lastOrNull { !it.fromUser }?.text
        val demandePrecedente = avant.lastOrNull { it.fromUser }?.text
        return fond.async {
            val e = runCatching { ConsignesIA.extraire(app, texte, demandePrecedente, reponsePrecedente) }.getOrNull() ?: return@async null
            // Le modèle l'a déjà enregistrée lui-même pendant ce tour : pas de doublon.
            if (memoireAjouteeCeTour) return@async null
            val r = runCatching { app.memo.ajouterConsigne(e.rubrique, e.texte) }.getOrNull() ?: return@async null
            fr.dd.jarvis.voice.JournalVoix.noter("brain", "consigne apprise (IA) [${e.rubrique}] : ${e.texte.take(80)} ($r)")
            if (r == "déjà enregistrée" || r == "rien à enregistrer") null
            else ConsignesExplicites.Consigne(e.rubrique, e.texte).also { consigneApprise = it; ConsignesExplicites.derniere = it.rubrique to it.texte }
        }
    }

    /**
     * Réflexe seul, sans IA ni Hermès : la réponse si une commande directe sait faire [texte] (elle est alors exécutée),
     * sinon null. Sert aux routines, dont chaque action simple part ainsi tout de suite.
     */
    suspend fun reflexeSeul(texte: String, onStatus: (String) -> Unit = {}): String? {
        reflexesSeuls = true
        sortieDirecte = false; sortieLecture = false; forcerCerveau = false; captureConsignes = false
        return try {
            replyInterne(listOf(ChatMsg(true, texte)), false, null, onStatus).takeIf { it != SANS_REFLEXE }
        } finally { reflexesSeuls = false }
    }

    private fun confirmation(c: ConsignesExplicites.Consigne): String =
        (if (c.ponctuelle) "📌 Présentation retenue : je la reprendrai à chaque demande de ce type"
        else "📌 Consigne retenue (${c.rubrique}) : « ${c.texte.take(180)} » — je l'appliquerai à chaque fois") + " (« oublie cette consigne » pour l'annuler)."

    /** Faux pour un message que l'utilisateur n'a pas écrit lui-même (routine, automatisme) : ses mots ne sont pas des consignes. */
    @Volatile private var captureConsignes = true

    suspend fun reply(history: List<ChatMsg>, pourHermes: Boolean = false, onTexte: ((String) -> Unit)? = null, apprendre: Boolean = true,
                      vocal: Boolean = false, onStatus: (String) -> Unit): String {
        // Canal de la demande (voix ou écrit) : les consignes propres à l'un ou à l'autre ne s'appliquent qu'à lui.
        if (!pourHermes) CanalDemande.vocal = vocal
        // L'avatar montre que JARVIS réfléchit tant que la réponse se prépare.
        val debutTotal = System.currentTimeMillis()
        fr.dd.jarvis.voice.Presence.debutReflexion()
        // « Recommence / reprends là où tu en étais » après une demande interrompue (délai, coupure) : elle est relancée.
        val debutReprise = System.currentTimeMillis()
        // Anciennes réponses « null » (contenu vide d'un fournisseur) : retirées du fil, les modèles finissaient par les imiter.
        val propre = history.filter { it.fromUser || !estNul(it.text) }
        val h = runCatching { fr.dd.jarvis.hermes.Reprise.reecrire(app, propre) }.getOrNull()?.also { onStatus("🔁 Reprise de la demande interrompue…") } ?: propre
        fr.dd.jarvis.voice.JournalVoix.noter("brain", "vérification reprise en ${System.currentTimeMillis() - debutReprise} ms")
        try {
            sortieDirecte = false
            sortieLecture = false
            forcerCerveau = false
            consigneRetenue = null
            consigneApprise = null
            memoireAjouteeCeTour = false
            captureConsignes = apprendre && !pourHermes
            val apprentissage = if (!captureConsignes) null else runCatching { lancerApprentissage(h) }.getOrNull()
            val brut = replyInterne(h, pourHermes, onTexte, onStatus).let { r ->
                if (!estNul(r)) appelEcrit(h, r, onStatus) ?: r else {
                    fr.dd.jarvis.voice.JournalVoix.noter("brain", "réponse vide (« null ») évitée")
                    "Je n'ai pas obtenu de réponse exploitable pour cette demande (l'IA a renvoyé une réponse vide). Peux-tu la redire ?"
                }
            }
            // Réponse rendue sans l'IA (réflexe, résultat d'outil direct) : tes consignes de forme s'y appliquent aussi.
            var finale = brut
            // L'IA (ou Hermès) annonce une vidéo / un épisode / une chanson « en cours »… sans avoir rien lancé : dit clairement.
            if (!pourHermes && !sortieDirecte && PromesseVide.detectee(brut, Montage.occupe() || Serie.enCours() || Chanson.enCours() || Retouche.enCours()))
                finale = brut.trimEnd() + "\n\n" + PromesseVide.AVERTISSEMENT
            if (!pourHermes && sortieDirecte) {
                val demande = h.lastOrNull { it.fromUser }?.text.orEmpty()
                val remise = runCatching { Restitution.appliquer(app, demande, brut) }
                    .getOrElse { e -> if (e is kotlinx.coroutines.CancellationException) throw e; Restitution.Resultat(brut) }
                finale = remise.texte.takeUnless { estNul(it) } ?: brut
                // Une consigne demande une information que ce résultat brut n'a pas : le cerveau refait la demande (une
                // lecture seulement — une action n'est jamais exécutée deux fois) en appliquant la consigne.
                if (remise.incomplet && sortieLecture) {
                    onStatus("📌 J'applique tes consignes…")
                    forcerCerveau = true
                    val avant = finale
                    finale = try { replyInterne(h, pourHermes, onTexte, onStatus) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { avant } finally { forcerCerveau = false }
                    if (estNul(finale)) finale = avant
                }
            }
            if (pourHermes) return finale
            // La consigne dite dans cette demande est confirmée : l'utilisateur sait qu'elle est retenue (et comment l'annuler).
            val c = consigneRetenue ?: apprentissage?.let { a -> kotlinx.coroutines.withTimeoutOrNull(400) { a.await() } }
            consigneRetenue = null
            // Un appareil de la consigne est inconnu de Home Assistant ou porte le nom d'une autre pièce : dit tout de suite.
            if (c != null) return finale.trimEnd() + "\n\n" + confirmation(c) + (VerifConsigne.avertissement(app, c.texte)?.let { "\n$it" } ?: "")
            // Analyse encore en cours (réponse très rapide) : la confirmation arrivera juste après, en message séparé.
            if (apprentissage != null && !apprentissage.isCompleted) fond.launch {
                val tard = runCatching { apprentissage.await() }.getOrNull() ?: return@launch
                kotlinx.coroutines.delay(1_500)
                val avert = VerifConsigne.avertissement(app, tard.texte)?.let { "\n$it" } ?: ""
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { app.chatAjouter(ChatMsg(false, confirmation(tard) + avert)) }
            }
            return finale
        } finally {
            fr.dd.jarvis.voice.JournalVoix.noter("brain", "temps total cerveau ${System.currentTimeMillis() - debutTotal} ms")
            fr.dd.jarvis.voice.Presence.finReflexion()
        }
    }

    /**
     * La réponse n'est que l'appel d'un outil de création ÉCRIT en texte (« video_montage(sujet="…", …) ») : il est exécuté
     * au lieu d'être affiché — sinon rien ne se lançait. Pour une vidéo, TON découpage (collé ou joint) remplace le résumé
     * que le modèle en avait fait.
     */
    private suspend fun appelEcrit(history: List<ChatMsg>, reponse: String, onStatus: (String) -> Unit): String? {
        val (nom, args) = AppelsEcrits.lire(reponse) ?: return null
        if (nom in setOf("video_montage", "tiktok_video"))
            runCatching { DecoupageDirect.source(app, history.lastOrNull { it.fromUser }?.text.orEmpty()) }.getOrNull()?.let { args.put("histoire", it) }
        fr.dd.jarvis.voice.JournalVoix.noter("brain", "appel d'outil écrit en texte exécuté : $nom")
        onStatus("⚙️ Lancement…")
        sortieDirecte = true
        return runCatching { tools.execute(nom, args).text }.getOrElse { e -> if (e is kotlinx.coroutines.CancellationException) throw e; "❌ ${e.message}" }
    }

    private suspend fun replyInterne(history: List<ChatMsg>, pourHermes: Boolean, onTexte: ((String) -> Unit)?, onStatus: (String) -> Unit): String {
        // Anti-vol déclenché : JARVIS ne fait plus rien tant que l'alerte n'est pas arrêtée avec le code.
        if (app.store.antivolAlerte.value) return "🔒 Mode anti-vol actif : JARVIS est verrouillé. Arrête l'alerte avec ton code (écran d'alerte, Réglages › Sécurité › Anti-vol, ou SMS « JARVIS tonCode STOP »)."
        // Corrections de noms (« quand je dis bag je parle du serveur B&G », « non, c'est B&G » après un « introuvable ») :
        // le surnom est retenu dans la mémoire fiable et la demande précédente est refaite avec le bon nom.
        if (!pourHermes) history.lastOrNull()?.takeIf { it.fromUser }?.let { m ->
            val avant = history.dropLast(1)
            val precedent = avant.lastOrNull { !it.fromUser }?.text
            val demandePrecedente = avant.lastOrNull { it.fromUser }?.text
            runCatching { fr.dd.jarvis.device.Corrections.reflexe(app, m.text, precedent, demandePrecedente) { q ->
                replyInterne(avant.dropLastWhile { !it.fromUser }.dropLast(1) + ChatMsg(true, q), false, null, onStatus)
            } }.getOrNull()?.let { r ->
                fr.dd.jarvis.hermes.Routeur.derniere = fr.dd.jarvis.hermes.Routeur.Cible.JARVIS
                onStatus("🏷️ Surnom retenu")
                return r
            }
        }
        // Carnet de notes (« prends note… », « relis mes notes sur le poêle ») : enregistré tout de suite, sans IA, sans
        // Home Assistant ni autre application — quel que soit le sujet de la note.
        if (!pourHermes) history.lastOrNull()?.takeIf { it.fromUser }?.let { m ->
            val precedent = history.dropLast(1).lastOrNull { !it.fromUser }?.text
            (runCatching { fr.dd.jarvis.device.Carnet.reflexe(app, m.text, fr.dd.jarvis.hermes.Routeur.multiEtapes(m.text), precedent) }.getOrNull()
                ?: runCatching { fr.dd.jarvis.device.Echeancier.reflexe(app, m.text) }.getOrNull())?.let { r ->
                fr.dd.jarvis.hermes.Routeur.derniere = fr.dd.jarvis.hermes.Routeur.Cible.JARVIS
                onStatus(if (r.startsWith("# ⏰") || r.startsWith("Rien de programmé")) "⏰ Rappels et automatisations" else "📝 Carnet de notes")
                return r
            }
        }
        // Musique (« reprends la musique », « pause », « chanson suivante »…) : réflexe immédiat, sans IA ni Hermès.
        if (!pourHermes) history.lastOrNull()?.takeIf { it.fromUser }?.let { m ->
            fr.dd.jarvis.device.CommandeMedia.intention(m.text) { fr.dd.jarvis.device.CommandeMedia.musiqueOuverte(app) }?.let { a ->
                fr.dd.jarvis.hermes.Routeur.derniere = fr.dd.jarvis.hermes.Routeur.Cible.JARVIS
                onStatus("🎵 Musique")
                return fr.dd.jarvis.device.CommandeMedia.executer(app, a, app.enVoiture)
            }
        }
        // « Liste les actions du mode lever » : la routine telle qu'elle est enregistrée (avant : cherchée parmi les modes
        // de sécurité de JARVIS, « aucun mode nommé lever »).
        if (!pourHermes) history.lastOrNull()?.takeIf { it.fromUser }?.let { m ->
            fr.dd.jarvis.device.Routines.description(app, m.text)?.let { d -> onStatus("⚙️ Routine…"); return d }
        }
        // Routine déclenchée par une phrase (« Jarvis, je pars ») : toutes ses actions d'un coup.
        if (!pourHermes) history.lastOrNull()?.takeIf { it.fromUser }?.let { m ->
            fr.dd.jarvis.device.Routines.parPhrase(app, m.text)?.let { r ->
                onStatus("⚙️ Routine « ${r.nom} »…")
                return fr.dd.jarvis.device.Routines.executer(app, r, tools = tools)
            }
        }
        val suivi = Suivi()
        val r = try { repondre(history, pourHermes, onStatus, suivi, onTexte) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            if (!suivi.cerveauJarvis || !escaladePossible(pourHermes, suivi)) throw e
            "❌ ${e.message ?: e.javaClass.simpleName}"
        }
        // Hermès devait répondre mais n'a pas pu : on le dit, pour ne jamais faire passer Jarvis pour Hermès.
        if (suivi.hermesIndisponible) return r + "\n\n⚠️ " + when {
            fr.dd.jarvis.hermes.Hermes.degrade() -> "Hermès est saturé (quota de l'IA) pour quelques minutes"
            !fr.dd.jarvis.hermes.Hermes.enLigneConnu() -> "Hermès est hors ligne (il redémarre peut-être)"
            else -> "Hermès n'a pas répondu"
        } + " : réponse directe de Jarvis."
        if (!suivi.cerveauJarvis || !escaladePossible(pourHermes, suivi) || !fr.dd.jarvis.hermes.Routeur.jarvisABesoinDHermes(r)) return r
        // La maison (Home Assistant) reste à JARVIS : jamais confiée à Hermès, même si la première tentative a échoué.
        if (fr.dd.jarvis.hermes.Routeur.dernierChoixMaison || history.lastOrNull { it.fromUser }?.text?.let { MaisonDirecte.concerne(it) } == true) return r
        onStatus("🪽 Hermès prend le relais…")
        val h = fr.dd.jarvis.hermes.Hermes.repondre(app, history, tools, userName(), onStatus, tentativeJarvis = r, onTexte = onTexte) ?: return r
        fr.dd.jarvis.hermes.Routeur.derniere = fr.dd.jarvis.hermes.Routeur.Cible.HERMES
        return h
    }

    /** Réponse de conversation : prompt court, 10 derniers messages, aucun outil (Groq → Gemini → Cloudflare). */
    private suspend fun conversationRapide(history: List<ChatMsg>, onStatus: (String) -> Unit): String? {
        onStatus("💬 …")
        val ctx = runCatching { fr.dd.jarvis.device.Contexte.actuel(app) }.getOrNull()
        val maintenant = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("EEEE d MMMM yyyy, HH'h'mm", java.util.Locale.FRENCH))
        val memoirePartagee = (runCatching { fr.dd.jarvis.device.Faits.bloc(app) }.getOrDefault("") + runCatching { app.memo.pourPrompt() }.getOrDefault("") +
            runCatching { app.memo.hermesPourPrompt() }.getOrDefault("")).take(3000)
        val sys = "Tu es JARVIS, l'assistant personnel de ${userName().ifBlank { "l'utilisateur" }}, qui te tutoie. C'est un moment de conversation détendue : " +
            "réponds naturellement en français, chaleureux et vivant, avec une pointe d'humour quand ça s'y prête, en une à trois phrases courtes, " +
            "comme un ami attentionné ; relance parfois par une question. Pas de liste, pas de titre, pas d'emoji en excès. Garde le fil de la conversation et utilise la mémoire partagée sans la réciter. " +
            "Tu n'as consulté ni son agenda, ni ses mails, ni ses appareils : n'invente aucun fait sur sa journée ; s'il veut une info précise, propose de vérifier. " +
            "Nous sommes le $maintenant." + (ctx?.let { " Contexte : ${it.mode.libelle}." } ?: "") + (if (memoirePartagee.isNotBlank()) "\n\nMémoire partagée Jarvis/Hermès : $memoirePartagee" else "")
        val msgs = JSONArray().put(JSONObject().put("role", "system").put("content", sys))
        history.takeLast(10).filter { it.text.isNotBlank() }.forEach { m ->
            msgs.put(JSONObject().put("role", if (m.fromUser) "user" else "assistant").put("content", m.text.take(1200)))
        }
        // Gemini Nano/AICore est un accélérateur facultatif réservé au bavardage.
        // S'il n'est pas déjà prêt ou ne répond pas très vite, on conserve exactement le chemin cloud actuel.
        val promptNano = buildString {
            append(sys)
            append("\n\nHistorique récent :\n")
            history.takeLast(10).filter { it.text.isNotBlank() }.forEach { m ->
                append(if (m.fromUser) "Utilisateur : " else "Jarvis : ")
                append(m.text.take(350))
                append('\n')
            }
            append("\nRéponds au dernier message de l'utilisateur.")
        }.take(6500)
        GeminiNanoLocal.repondre(promptNano)?.let { return it }
        // Le bavardage ne doit jamais attendre toute la chaîne de secours réseau : Nano (1,6 s),
        // puis au plus 3 s pour Groq / ses relais. Ensuite, réponse locale immédiate.
        val cloud = kotlinx.coroutines.withTimeoutOrNull(3_000L) {
            try {
                app.llm.groqChat(msgs, null, forceText = true).texteIA().trim().takeIf { it.isNotBlank() }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
        }
        // Dernier recours strictement local : ne jamais laisser un bavardage simple tomber dans la chaîne Hermès.
        return cloud ?: "Ça va bien, merci ! Et toi, comment se passe ta journée ?"
    }

    // En voiture, pas de relais automatique vers Hermès (jusqu'à 35 s d'attente de plus au volant) : Jarvis répond.
    private fun escaladePossible(pourHermes: Boolean, suivi: Suivi) = !pourHermes && !suivi.hermesEssaye && !app.enVoiture &&
        app.store.hermesMode.value in setOf("auto", "tout") && !fr.dd.jarvis.hermes.Hermes.degrade()

    private suspend fun repondre(history: List<ChatMsg>, pourHermes: Boolean, onStatus: (String) -> Unit, suivi: Suivi, onTexte: ((String) -> Unit)? = null): String {
        // Sujet en cours inclus : une suite (« du coup regarde directement sur la Freebox ») garde les outils et consignes de ce sujet.
        val recent = history.takeLast(4).filter { it.fromUser }.joinToString(" ") { it.text } +
            FilConversation.sujet(history).let { if (it.isBlank()) "" else " " + it.take(1500) }
        val societeOn = fr.dd.jarvis.societe.SocieteTools.concerned(recent)
        val planningClientsSync = Regex("(planning|agenda).{0,100}(fiche|client)|(fiche|client).{0,100}(planning|agenda)", RegexOption.IGNORE_CASE).containsMatchIn(recent) &&
            Regex("analys|ajout|compl[eé]t|rendez|enregistr|synchron|mettre à jour", RegexOption.IGNORE_CASE).containsMatchIn(recent)
        // Recherche d'imprimante / scan du réseau : toujours par l'outil, jamais par le modèle (qui inventait des appareils).
        val dernier = history.lastOrNull { it.fromUser }?.text.orEmpty().lowercase()
        val outilDirect = when {
            Regex("imprimante").containsMatchIn(dernier) && Regex("cherch|trouv|d[ée]tect|recherch|list|scan|quelle|o[uù] est|y a.t.il").containsMatchIn(dernier)
                && !Regex("imprime[rz]? (ce|le|la|mon|ma|un|une|cette)|lance l.impression").containsMatchIn(dernier) -> "imprimantes_trouver"
            Regex("(scan|analys|d[ée]tect|list|cherch|affich).{0,25}(r[ée]seau|wi-?fi|appareils)|appareils connect").containsMatchIn(dernier) -> "reseau_scanner"
            else -> null
        }
        val texteUser = history.lastOrNull { it.fromUser }?.text.orEmpty()
        // RÉFLEXES : demandes simples et sans ambiguïté traitées instantanément et de façon fiable, avant tout modèle
        // (Hermès les voit ensuite dans l'historique). Jamais pour une demande à orchestrer, en plusieurs étapes, ou
        // adressée nommément à Hermès.
        val multi = fr.dd.jarvis.hermes.Routeur.multiEtapes(texteUser)
        val reflexes = pourHermes || !fr.dd.jarvis.hermes.Routeur.pourHermesSeul(texteUser)
        // Suite qui renvoie à l'échange précédent (« ça », « du coup », « directement »…) : les réflexes qui ne lisent que la
        // dernière phrase la comprendraient de travers ; elle va aux cerveaux, qui ont l'historique et le fil.
        val suite = !pourHermes && FilConversation.renvoie(texteUser) && FilConversation.fil(history)?.let { FilConversation.estSuite(it) } == true
        fun reflexe(r: String, lecture: Boolean = false) = r.also { sortieDirecte = true; sortieLecture = lecture; if (!pourHermes) fr.dd.jarvis.hermes.Routeur.derniere = fr.dd.jarvis.hermes.Routeur.Cible.JARVIS }
        /** Réflexe de la maison (Home Assistant) : la suite de la conversation reste aussi à JARVIS. */
        fun reflexeMaison(r: String, lecture: Boolean = false) = reflexe(r, lecture).also { if (!pourHermes) fr.dd.jarvis.hermes.Routeur.noterMaison() }
        // DÉCOUPAGE PLAN PAR PLAN (collé, ou fichier texte joint avec « crée la vidéo ») : une vidéo à monter fidèlement, tout de
        // suite — avant les consignes, l'analyse « plusieurs étapes » et Hermès, qui le résumaient (ou écrivaient l'appel en texte).
        runCatching { DecoupageDirect.aMonter(app, texteUser) }.getOrNull()?.let { decoupage ->
            onStatus("🎬 Découpage plan par plan reconnu : lancement de la vidéo…")
            return reflexe(tools.execute("tiktok_video", JSONObject().put("sujet", DecoupageDirect.titre(decoupage)).put("histoire", decoupage)).text)
        }
        // Consigne durable dite explicitement : enregistrée tout de suite (sans dépendre du modèle), puis la phrase suit son
        // cours normal (la réponse la confirme ; une demande jointe est traitée).
        if (!pourHermes && captureConsignes) ConsignesExplicites.detecter(texteUser)?.let { c ->
            runCatching { app.memo.ajouterConsigne(c.rubrique, c.texte) }.onSuccess { r ->
                fr.dd.jarvis.voice.JournalVoix.noter("brain", "consigne enregistrée [${c.rubrique}] : ${c.texte.take(80)} ($r)")
                if (r != "déjà enregistrée" && r != "rien à enregistrer") { consigneRetenue = c; ConsignesExplicites.derniere = c.rubrique to c.texte }
            }
        }
        // « Quelles sont mes consignes ? », « oublie cette consigne / la consigne sur les poêles » : sans IA.
        if (!pourHermes) GestionConsignes.demande(texteUser)?.let { a ->
            onStatus("📌 Consignes…")
            return reflexe(runCatching { GestionConsignes.executer(app, a) }.getOrElse { "Impossible de lire les consignes : ${it.message}" })
        }
        // Changement de profil énergétique : commande locale immédiate, sans appel à Groq/Gemini/Hermès.
        // Les trois profils sont persistés puis leurs planificateurs sont recalculés immédiatement.
        // Une consigne de l'utilisateur demande d'ajouter quelque chose à ce type de réponse : pas de réflexe brut, le
        // cerveau répond en appliquant la consigne.
        // Action d'une routine : son compte rendu tient en une ligne (✅ / ❌) — une consigne de réponse (« donne aussi… »)
        // n'a rien à y ajouter, et l'envoyer au cerveau la rendait lente et approximative (poêles, téléphone).
        // Itinéraire : TOUJOURS lancé directement, sans question ni passage par l'IA — même quand une consigne demande
        // d'ajouter une information à la réponse (avant, la demande partait alors à l'IA, qui demandait « veux-tu que je
        // lance l'itinéraire ? », et le « oui » ne lançait rien). « Oui » à une telle question : le guidage part.
        // Navigation : priorité absolue au chemin déterministe, y compris lorsque la demande est routée vers Hermès.
        // Sinon Hermès peut demander une confirmation conversationnelle ; le « oui » repart alors au modèle au lieu
        // d'exécuter l'itinéraire. Une demande explicite et un « oui » qui valide une question d'itinéraire déclenchent
        // directement le même outil, sans étape de confirmation supplémentaire.
        CommandesDirectes.suiteNavigation(texteUser, history)?.let { dest ->
            onStatus("🧭 Navigation…")
            return reflexe(tools.execute("naviguer", JSONObject().put("destination", dest)).text)
        }
        CommandesDirectes.intention(texteUser)?.takeIf { it.outil == "naviguer" }?.let { i ->
            onStatus(i.statut)
            executerDirecte(i)?.let { return reflexe(it) }
        }
        if (!pourHermes) {
            // « Lance la navigation vers mon (1er) rendez-vous / chez Dupont / de 14 h » : le bon rendez-vous de l'agenda,
            // puis le guidage vers son adresse — jamais seulement le planning.
            if (NavigationRdv.demande(texteUser) != null) {
                onStatus("🧭 Rendez-vous…")
                runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { NavigationRdv.preparer(app, texteUser) } }.getOrNull()?.let { (cible, echec) ->
                    if (echec != null) return reflexe(echec)
                    val (adresse, libelle) = cible ?: return@let
                    val n = fr.dd.jarvis.societe.core.normaliser(texteUser)
                    val appli = when { Regex("\\bwaze\\b").containsMatchIn(n) -> "Waze"; Regex("\\b(google maps|maps)\\b").containsMatchIn(n) -> "Google Maps"; else -> "" }
                    onStatus("🧭 Navigation…")
                    val r = tools.execute("naviguer", JSONObject().put("destination", adresse).put("appli", appli)).text
                    if (r.startsWith("CHOIX_REQUIS")) {
                        val dispo = runCatching { app.phone.navApps().keys.toList() }.getOrDefault(emptyList())
                        return reflexe("🧭 $libelle\n📍 $adresse\nAvec quelle application lancer le guidage : ${dispo.joinToString(" ou ")} ? " +
                            "(dis par exemple « toujours avec ${dispo.firstOrNull() ?: "Waze"} » pour la garder)")
                    }
                    return reflexe("🧭 $libelle\n📍 $adresse\n$r")
                }
            }
        }
        val consigneAjout = !pourHermes && !reflexesSeuls && consigneExigeUneSuite(texteUser)
        if (consigneAjout) fr.dd.jarvis.voice.JournalVoix.noter("brain", "consigne d'ajout : réflexes directs ignorés")
        if (!pourHermes && !consigneAjout) {
            // « Que sais-tu faire ? », « liste tous tes outils », « que sais-tu faire avec les mails ? » : la liste
            // complète, tirée du catalogue des capacités (sans IA).
            Capacites.demande(texteUser)?.let { d ->
                onStatus("🧰 Ce que je sais faire…")
                return reflexe(Capacites.repondre(app, d, tools.schemaAll()), lecture = true)
            }
            // « Passe en mode équilibré » : le mode de fonctionnement de JARVIS, sauf si la phrase parle du téléphone.
            modeEnergieDemande(fr.dd.jarvis.societe.core.normaliser(texteUser))?.let { (cible, mode) ->
                if (cible == "telephone") { onStatus("📱 Réglage du mode du téléphone…"); return reflexe(fr.dd.jarvis.device.ModeTelephone.appliquer(app, mode)) }
                onStatus("⚙️ Mode de fonctionnement de Jarvis…")
                return reflexe(appliquerModeJarvis(mode) + if (cible == "jarvis?") "\n(Le téléphone, lui, n'a pas changé : pour lui, dis « passe le téléphone en mode ${mode.replace("equilibre", "équilibré").replace("economie", "économie")} ».)" else "")
            }
            // « Quels appareils contrôles-tu ? » : appareils liés à Jarvis, en local et à distance.
            if (Regex("\\b(quels?|quelles?|liste|montre|donne)\\b.{0,30}\\b(appareils?|equipements?|services?)\\b.{0,30}\\b(controles?|pilotes?|geres?|lies?|associes?|relies?)\\b|\\bappareils? (lies|associes|relies) (a|avec) (toi|jarvis)\\b")
                    .containsMatchIn(fr.dd.jarvis.societe.core.normaliser(texteUser)) && !Regex("\\b(box|freebox|wi ?fi|reseau)\\b.{0,20}\\b(connectes?)\\b").containsMatchIn(fr.dd.jarvis.societe.core.normaliser(texteUser))) {
                onStatus("🔗 Appareils liés…")
                return reflexe(AppareilsLies.texte(app), lecture = true)
            }
            // « Annule (ça) » : la dernière création de JARVIS est défaite — sauf si JARVIS vient de poser une question
            // (« annule » répond alors à cette question).
            if (Annulation.demande(texteUser) && history.dropLast(1).lastOrNull { !it.fromUser }?.text?.trimEnd()?.endsWith("?") != true) {
                runCatching { Annulation.annuler(app, tools) }.getOrNull()?.let { onStatus("↩️ Annulation…"); return reflexe(it) }
            }
            // Calculs, pourcentages, conversions, jours avant une date : exact et instantané, sans IA.
            runCatching { Calculs.repondre(texteUser) }.getOrNull()?.let { return reflexe(it, lecture = true) }
            // Colis, documents reçus à traiter, rendez-vous détecté dans un SMS / mail.
            fr.dd.jarvis.device.Courrier.intention(texteUser)?.let { i ->
                if (i == fr.dd.jarvis.device.Courrier.Intention.AjouterRdv) {
                    fr.dd.jarvis.device.Courrier.dernierRdv(app)?.let { e ->
                        onStatus("📅 Ajout à l'agenda…")
                        val r = tools.execute("create_event", fr.dd.jarvis.device.Courrier.argsEvenement(e)).text
                        if (Regex("\\(#\\d+\\)").containsMatchIn(r)) fr.dd.jarvis.device.Courrier.marquer(app, e.id)
                        return reflexe(r)
                    }
                } else return reflexe(fr.dd.jarvis.device.Courrier.texte(app, i), lecture = true)
            }
            // Notes de frais (« ajoute une note de frais de 45 € chez Total », « mes notes de frais à traiter »).
            fr.dd.jarvis.societe.Frais.intention(texteUser)?.let { i ->
                onStatus("💶 Notes de frais…")
                return reflexe(fr.dd.jarvis.societe.Frais.executer(app, i), lecture = i is fr.dd.jarvis.societe.Frais.Intention.Lister)
            }
            // « Fais ma déclaration URSSAF » : JARVIS la fait sur le site officiel (navigateur intégré, accord avant l'envoi).
            runCatching { fr.dd.jarvis.societe.DeclarationEnLigne.intention(texteUser, app.societe.data) }.getOrNull()?.let { e ->
                onStatus("🤖 Déclaration en ligne…")
                return reflexe(fr.dd.jarvis.societe.DeclarationEnLigne.ouvrir(app, e))
            }
            // « Qu'est-ce que je dois déclarer ? » : échéances, montants et marche à suivre selon le statut.
            if (DECLARER.matches(fr.dd.jarvis.societe.core.normaliser(texteUser).replace(Regex("[?!.,;:]+"), " ").replace(Regex("\\s+"), " ").trim()))
                return reflexe(fr.dd.jarvis.societe.Declarations.texte(app.societe.data, app.societe.data.declarationsFaites.keys), lecture = true)
            // Rappel à l'arrivée / au départ d'un lieu (« rappelle-moi de … quand j'arrive chez Dupont »).
            fr.dd.jarvis.device.RappelsLieu.intention(texteUser)?.let { d ->
                onStatus("📍 Rappel à l'arrivée…")
                return reflexe(fr.dd.jarvis.device.RappelsLieu.creer(app, d))
            }
            // Anniversaires (« prochains anniversaires », « c'est quand l'anniversaire de Paul ? », « l'anniversaire de Marie c'est le 14 mars »).
            fr.dd.jarvis.device.Anniversaires.intention(texteUser)?.let { i ->
                onStatus("🎂 Anniversaires…")
                return reflexe(fr.dd.jarvis.device.Anniversaires.executer(app, i), lecture = i is fr.dd.jarvis.device.Anniversaires.Intention.Lister || i is fr.dd.jarvis.device.Anniversaires.Intention.DeQui)
            }
            // « Le rendez-vous est terminé (mets-le en vert) » : couleur + état terminé gardé dans JARVIS, sans annotation dans l'événement.
            fr.dd.jarvis.device.RdvTermines.intention(texteUser, dernierMarque = fr.dd.jarvis.device.RdvTermines.dernierMarquage(app.store))?.let { i ->
                onStatus("✅ Rendez-vous terminé…")
                return reflexe(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { fr.dd.jarvis.device.RdvTermines.executer(app, i) },
                    lecture = i is fr.dd.jarvis.device.RdvTermines.Intention.Lister)
            }
            // Mode rendez-vous (silencieux pendant les rendez-vous, SMS « je te rappelle »).
            fr.dd.jarvis.device.SilenceRdv.intention(texteUser)?.let { i ->
                onStatus("🔕 Mode rendez-vous…")
                return reflexe(fr.dd.jarvis.device.SilenceRdv.executer(app, i), lecture = i is fr.dd.jarvis.device.SilenceRdv.Intention.Etat)
            }
            // Listes à cocher (courses…) — avant le découpage en plusieurs actions (« du lait ET des œufs »).
            fr.dd.jarvis.device.Listes.intention(texteUser)?.let { i ->
                onStatus("🛒 Liste…")
                runCatching { fr.dd.jarvis.device.Listes.executer(app, i) { d, m -> tools.execute("envoyer_sms", JSONObject().put("destinataire", d).put("texte", m)).text } }
                    .getOrNull()?.let { return reflexe(it, lecture = i is fr.dd.jarvis.device.Listes.Intention.Lire || i is fr.dd.jarvis.device.Listes.Intention.Toutes) }
            }
            // Où est garée la voiture (« je suis garé ici », « où est ma voiture ? », « ramène-moi à ma voiture »).
            fr.dd.jarvis.device.Stationnement.intention(texteUser)?.let { i ->
                when (i) {
                    is fr.dd.jarvis.device.Stationnement.Intention.Noter -> { onStatus("🅿️ Je retiens l'endroit…"); return reflexe(fr.dd.jarvis.device.Stationnement.noter(app, i.precision)) }
                    fr.dd.jarvis.device.Stationnement.Intention.OuEst -> fr.dd.jarvis.device.Stationnement.ouEst(app)?.let { return reflexe(it, lecture = true) }
                    fr.dd.jarvis.device.Stationnement.Intention.Oublier -> return reflexe(fr.dd.jarvis.device.Stationnement.oublier(app))
                    fr.dd.jarvis.device.Stationnement.Intention.Guider -> fr.dd.jarvis.device.Stationnement.place(app)?.let { pl ->
                        onStatus("🅿️ Guidage vers la voiture…")
                        val maps = runCatching { app.phone.navApps().keys.firstOrNull { it.contains("Maps", true) } }.getOrNull().orEmpty()
                        val r = tools.execute("naviguer", JSONObject().put("destination", "${pl.lat},${pl.lon}").put("mode", "marche").put("appli", maps)).text
                        return reflexe("🅿️ Vers ta voiture${if (pl.adresse.isNotBlank()) " (${pl.adresse})" else ""} : $r")
                    }
                }
            }
            // Plusieurs actions simples dans la même phrase (« passe Jarvis en mode économie et le téléphone aussi »,
            // « allume la torche et mets en vibreur ») : toutes exécutées ici, sans IA ni Hermès.
            if (!fr.dd.jarvis.hermes.Routeur.orchestrationOuNomme(texteUser)) actionsCombinees(texteUser, onStatus)?.let { return reflexe(it) }
            val demandeMode = fr.dd.jarvis.societe.core.normaliser(texteUser)
            val commandeMode = Regex("\\b(passe|passer|mets|mettre|active|activer|bascule|choisis|choisir|regle|regler)\\b.{0,35}\\b(mode\\s*)?(eco(nomie)?|economique|haute\\s+performance|performance|equilibre|balanced)\\b").containsMatchIn(demandeMode)
            // Mode du TÉLÉPHONE (économiseur de batterie / équilibré / performance) : distinct du mode de Jarvis, réglé par le système.
            val cibleTelephone = Regex("\\b(telephone|smartphone|portable|mobile|xiaomi|redmi|hyperos|economiseur|batterie du tel\\w*|mode (d )?alimentation)\\b").containsMatchIn(demandeMode)
            val cibleJarvis = Regex("\\b(jarvis|application|appli|app|assistant)\\b").containsMatchIn(demandeMode)
            val commandeTelephone = cibleTelephone && !cibleJarvis && (commandeMode ||
                Regex("\\b(active|desactive|coupe|enleve|retire|allume|eteins|mets|passe)\\b.{0,25}\\beconomiseur\\b|\\b(quel|dans quel) mode\\b.{0,30}\\b(telephone|portable|smartphone)\\b|\\bmode (du|de mon) (telephone|portable|smartphone)\\b").containsMatchIn(demandeMode))
            if (fr.dd.jarvis.securite.TelephoneSecurise.estDemande(texteUser)) {
                return reflexe(when {
                    !fr.dd.jarvis.securite.TelephoneSecurise.verrouille(app) -> "🔓 Le téléphone est déjà déverrouillé."
                    fr.dd.jarvis.service.JarvisService.deverrouiller() -> "🎤 Je vérifie ta voix : dis « Jarvis, c'est bien moi »."
                    else -> { fr.dd.jarvis.securite.TelephoneSecurise.afficherDeverrouillage(app)
                        "🔓 J'affiche le déverrouillage (empreinte, visage ou code). Pour déverrouiller à la voix, active l'écoute « Jarvis » (le téléphone vérifie alors ta voix)." }
                })
            }
            // Factures / devis (payée, envoyée, acceptée…) : directement dans la base Société du TÉLÉPHONE (le coffre du
            // serveur n'est qu'une copie synchronisée après chaque modification) — jamais par SSH ni par Hermès.
            // Mails : trier (règle : non lus par défaut ; « tous » pour cette fois), changer la règle, marquer lus / traités.
            MailCommandes.intention(texteUser)?.let { (outil, args) ->
                onStatus("📧 Mails…")
                return reflexe(tools.execute(outil, args).text, lecture = estLecture(outil))
            }
            // Mode sonore du téléphone (ne pas déranger, vibreur, sonnerie + vibreur) : immédiat, sans IA.
            fr.dd.jarvis.device.ModeSonore.intention(texteUser)?.let { mode -> return reflexe(fr.dd.jarvis.device.ModeSonore.appliquer(app, mode)) }
            // « Où est Angeline ? » : position donnée par Home Assistant (person.* / device_tracker.*), jamais par SSH.
            if (PersonneOu.personne(texteUser) != null) {
                onStatus("📍 Position…")
                runCatching { PersonneOu.repondre(app, texteUser) }.getOrNull()?.let { return reflexe(it, lecture = true) }
            }
            // Annuler / supprimer des factures ou devis (une, plusieurs, toutes), gérer les fiches de paie : même chose.
            runCatching { fr.dd.jarvis.societe.SocieteTools.intentionGestion(app.societe.data, texteUser) }.getOrNull()?.let { (outil, args) ->
                onStatus("🧾 Société…")
                return reflexe(tools.execute(outil, args).text, lecture = estLecture(outil))
            }
            runCatching { fr.dd.jarvis.societe.SocieteTools.intentionDocument(app.societe.data, texteUser) }.getOrNull()?.let { args ->
                args.optString("question").takeIf { it.isNotBlank() }?.let { return reflexe(it) }
                onStatus("🧾 Société : ${args.optString("numero")}…")
                return reflexe(tools.execute("document_action", args).text)
            }
            // Accès à distance d'un appareil du Wi-Fi : bail fixe + redirection Freebox + adresse publique, par l'outil dédié.
            fr.dd.jarvis.ai.AccesDistant.intention(app, texteUser)?.let { args ->
                onStatus("🌍 Accès à distance…")
                return reflexe(tools.execute("appareil_acces_distant", args).text)
            }
            // Épisode de TA série JARVIS (« épisode suivant de la série », « lance le premier épisode ») AVANT Plex, qui prenait
            // « épisode suivant » pour la télécommande (« Plex : élément introuvable »). Plex garde la phrase qui le nomme
            // (« épisode suivant sur la télé / sur Plex ») et, s'il est configuré, le simple « épisode suivant ».
            if (!multi && Serie.prioritaireSurPlex(texteUser, app.store.plexToken.value.isNotBlank(), Serie.active(app) != null))
                serieDirecte(texteUser, onStatus)?.let { return reflexe(it) }
            // Plex (lancer un film sur la télé, pause, reprise…) : directement par l'API de Plex, sans Home Assistant ni Hermès.
            if (app.store.plexToken.value.isNotBlank()) PlexTools.intention(texteUser)?.let { (outilBrut, argsBruts) ->
                // Diagnostic du serveur Plex : par SSH s'il est configuré, sinon l'état donné par l'API de Plex.
                val (outil, args) = if (outilBrut == "serveur_diagnostic" && !Serveur.sshConfigure(app)) "plex_serveur" to JSONObject().put("action", "etat")
                    else outilBrut to argsBruts
                // « Lance X sur la télé » sans le mot film / série : seulement si X est bien dans la bibliothèque Plex.
                // Le média trouvé est passé par son identifiant : pas de seconde recherche.
                // Un lancement n'est fait par le raccourci que si le titre est VRAIMENT dans la bibliothèque ; sinon la demande
                // va à l'IA, qui comprend la phrase entière (avant : « Je ne trouve pas « pour le partage Freebox… » »).
                // Commande de la télé ou de la maison (« mets TF1 », « monte le son ») : pas de recherche Plex (lente) avant.
                val ok = outil != "plex_lancer" || (MaisonDirecte.analyser(texteUser) == null && runCatching {
                    Plex.trouver(app, args.optString("titre"), strict = true).meilleur?.optString("ratingKey")?.takeIf { it.isNotBlank() }?.also { args.put("titre", it) } != null
                }.getOrDefault(false))
                if (ok) {
                    onStatus("🎬 Plex…")
                    args.remove("verifier")
                    return reflexe(tools.execute(outil, args).text, lecture = estLecture(outil))
                }
            }
            // Sites web : créés, retrouvés, publiés et modifiés par l'outil dédié (jamais « à la main » par une IA).
            SitesWebTools.intention(app, texteUser)?.let { args ->
                onStatus("🌐 Site web…")
                return reflexe(tools.execute("site_web", args).text)
            }
            fr.dd.jarvis.securite.Systemes.intention(app, texteUser)?.let { args ->
                onStatus("🧩 " + when (args.optString("action")) { "creer" -> "Création du mode…"; "modifier" -> "Modification du mode…"; "supprimer" -> "Suppression du mode…"; else -> "Mes modes…" })
                return reflexe(tools.execute("modes_jarvis", args).text)
            }
            val modeTel = if (commandeTelephone && !Regex("securis").containsMatchIn(demandeMode)) fr.dd.jarvis.device.ModeTelephone.lire(texteUser) else null
            if (modeTel != null) {
                onStatus("📱 Réglage du mode du téléphone…")
                return reflexe(fr.dd.jarvis.device.ModeTelephone.appliquer(app, modeTel))
            }
            // Réponse à « Quel mode veux-tu activer : … ? » posée juste avant.
            history.dropLast(1).lastOrNull { !it.fromUser }?.text?.takeIf { it.startsWith("Quel mode veux-tu ") }?.let { q ->
                fr.dd.jarvis.securite.Systemes.choix(app, texteUser)?.let { s ->
                    val activer = q.startsWith("Quel mode veux-tu activer")
                    return reflexe(tools.execute("modes_jarvis", org.json.JSONObject().put("action", if (activer) "activer" else "desactiver").put("nom", s.nom)).text)
                }
            }
            fr.dd.jarvis.securite.Systemes.parPhrase(app, texteUser)?.let { (s, activer) ->
                onStatus(if (activer) "🛡️ Activation de « ${s.nom} »…" else "🛡️ Désactivation de « ${s.nom} »…")
                return reflexe(tools.execute("modes_jarvis", org.json.JSONObject().put("action", if (activer) "activer" else "desactiver").put("nom", s.nom)).text)
            }
            fr.dd.jarvis.securite.Systemes.ambigus(app, texteUser)?.let { (noms, activer) ->
                return reflexe("Quel mode veux-tu ${if (activer) "activer" else "désactiver"} : ${noms.joinToString(" ou ") { "« $it »" }} ?")
            }
            // Télé (chaîne, volume, sourdine, pause, source / appli), luminosité, scènes : Home Assistant directement, sans
            // IA ni Hermès (repli : connexion directe à la télé).
            val pourSociete = MaisonDirecte.societe(texteUser)   // panneaux / onduleur d'un client : pas la maison
            if (!pourSociete && MaisonDirecte.analyser(texteUser) != null) {
                onStatus("🏠 Maison…")
                runCatching { MaisonDirecte.executer(app, texteUser) }.getOrNull()?.let { return reflexeMaison(it) }
            }
            if (!pourSociete && MaisonDirecte.analyserLumiere(texteUser) != null) {
                onStatus("🏠 Maison…")
                runCatching { MaisonDirecte.executerLumiere(app, texteUser) }.getOrNull()?.let { return reflexeMaison(it) }
            }
            // « Les deux » / « tous » après « quel poêle ? » : la demande précédente, pour TOUS les poêles.
            if (!pourSociete) PoeleDirect.suiteTous(texteUser, history)?.let { d ->
                onStatus("🔥 Poêles…")
                runCatching { PoeleDirect.executerLecture(app, d) }.getOrNull()?.let { return reflexeMaison(it, lecture = true) }
            }
            // Température / état des poêles : les vraies valeurs (climate), pas la liste des entités « poêle ».
            if (!pourSociete && PoeleDirect.lecture(texteUser) != null) {
                onStatus("🔥 Poêle…")
                runCatching { PoeleDirect.executerLecture(app, texteUser) }.getOrNull()?.let { return reflexeMaison(it, lecture = true) }
            }
            // Réseau mobile (signal, 4G / 5G, APN, SMS qui n'arrivent pas, appels qui coupent) : diagnostic et réglages.
            (fr.dd.jarvis.device.ReseauMobile.intention(texteUser) ?: "optimiser".takeIf {
                fr.dd.jarvis.device.ReseauMobile.suiteAmelioration(texteUser, history.dropLast(1).lastOrNull { !it.fromUser }?.text.orEmpty())
            })?.let { action ->
                onStatus("📶 Réseau mobile…")
                return reflexe(tools.execute("reseau_mobile", JSONObject().put("action", action.substringBefore(':')).put("cible", action.substringAfter(':', ""))).text)
            }
            // Actions courantes reconnues sans IA (alarme, minuteur, appel, SMS, appli, météo, planning, rappel…).
            CommandesDirectes.intention(texteUser)?.let { i ->
                onStatus(i.statut)
                executerDirecte(i)?.let { return reflexe(it, lecture = i.local == null && i.appli == null && estLecture(i.outil)) }
            }
            // « Pourquoi Home Assistant redémarre ? » : relevés du serveur en lecture seule + causes probables, sans IA.
            if (CAUSES_REDEMARRAGE_HA.containsMatchIn(fr.dd.jarvis.societe.core.normaliser(texteUser))) {
                onStatus("🔁 Enquête sur les redémarrages de Home Assistant…")
                return reflexe(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { HaSur.causesRedemarrages(app) }.getOrElse { "❌ Enquête impossible : ${it.message}" } }, lecture = true)
            }
            // Serveur : « nettoie le disque du serveur » (remède, avec confirmation), « diagnostique le serveur », « le SSH
            // ne marche plus », « pourquoi le serveur rame » — bilan lu et expliqué, sans passer par l'IA.
            ServeurDiagnostic.demandeRemede(texteUser)?.let { r ->
                onStatus("🛠️ Dépannage du serveur…")
                return reflexe(tools.execute("serveur_depanner", JSONObject().put("action", r.name.lowercase())).text, lecture = true)
            }
            ServeurDiagnostic.demande(texteUser)?.let { c ->
                onStatus("🩺 Diagnostic du serveur (1 à 2 min)…")
                return reflexe(tools.execute("serveur_diagnostic", JSONObject().put("cible", c)).text, lecture = true)
            }
            // Poêle : « mets le poêle du salon en mode nuit » — préréglage, interrupteur ou sélecteur du mode, puis relu.
            if (!pourSociete && PoeleDirect.modeDemande(texteUser) != null) {
                onStatus("🔥 Poêle…")
                runCatching { PoeleDirect.executerMode(app, texteUser) }.getOrNull()?.let { return reflexeMaison(it) }
            }
            // Poêle : « règle le poêle du salon à 20 degrés », « monte le poêle d'un degré » — consigne réglée PUIS relue.
            if (!pourSociete && PoeleDirect.reglage(texteUser) != null) {
                onStatus("🔥 Poêle…")
                runCatching { PoeleDirect.executerReglage(app, texteUser) }.getOrNull()?.let { return reflexeMaison(it) }
            }
            // Poêle : marche / arrêt de l'appareil lui-même (entité climate), jamais un de ses interrupteurs de mode.
            if (!pourSociete && PoeleDirect.demande(texteUser) != null) {
                onStatus("🔥 Poêle…")
                runCatching { PoeleDirect.executer(app, texteUser) }.getOrNull()?.let { return reflexeMaison(it) }
            }
            // Lumières, volets, prises, télé : Home Assistant directement quand l'appareil est trouvé sans ambiguïté.
            if (!pourSociete && DomotiqueDirecte.commande(fr.dd.jarvis.societe.core.normaliser(texteUser)) != null) {
                onStatus("🏠 Maison…")
                runCatching { DomotiqueDirecte.executer(app, tools, texteUser) }.getOrNull()?.let { return reflexeMaison(it) }
            }
            if (commandeMode && !cibleTelephone) {
                onStatus("⚙️ Changement du mode énergétique…")
                return reflexe(appliquerModeJarvis(modeEnergieDans(demandeMode) ?: "equilibre"))
            }
        }
        // Une procédure qu'Hermès a apprise (skill ajouté) passe avant les raccourcis de Jarvis sur le même sujet.
        // Une commande simple est déjà reconnue localement : charger et parcourir les skills Hermès
        // (lecture de mémoire + comparaison de toutes les descriptions) ne peut rien lui apporter.
        val commandeSimple = !pourHermes && fr.dd.jarvis.hermes.Routeur.commandeSimple(texteUser)
        val competence = if (pourHermes || app.store.hermesMode.value == "off" || commandeSimple) null
            else runCatching { fr.dd.jarvis.hermes.Routeur.competence(texteUser, app.memo.skillsHermes()) }.getOrNull()
        // Mode « Hermès pour tout » : seules les commandes instantanées du téléphone (sans IA) passent avant Hermès ;
        // tout le reste (fichiers, Freebox, vidéos, position, installations…) est traité par Hermès avec les outils de Jarvis.
        // En mode normal (« auto »), Hermès reste le cerveau principal : Nano ne traite que le bavardage
        // et les réflexes sans IA restent instantanés. Les traitements directs (Freebox, fichiers, etc.)
        // ne doivent pas intercepter une demande avant Hermès. « Hermès rapide » conserve l'exception
        // explicite pour les commandes simples du téléphone.
        // Les traitements directs (position, recherche de fichiers, Freebox, vidéo…) sont des actions de Jarvis : ils
        // passent avant Hermès, sauf en mode « Hermès pour tout » avec « Actions par Jarvis » désactivé.
        val toutHermes = !pourHermes && app.store.hermesMode.value == "tout" && !app.store.hermesRapide.value &&
            !app.enVoiture && !fr.dd.jarvis.hermes.Hermes.degrade()
        if (reflexes) {
            if (!multi) commandeImmediate(texteUser, onStatus)?.let { return reflexe(it) }
        }
        // Systèmes à part de JARVIS — retouche d'une vidéo jointe, séries (bible, épisodes), chanson avec ta voix : toujours
        // par JARVIS, même en mode « Hermès pour tout ». Hermès ne connaît ni la bible d'une série ni la vidéo à retoucher :
        // il refaisait une vidéo ordinaire (personnages humains au lieu de ceux de la série).
        if (reflexes && !multi) {
            // « Réanime les plans » : les plans restés fixes du dernier projet vidéo partent sur Kaggle, puis remontage.
            if (ProjetsVideo.demandeReanimer(texteUser)) {
                onStatus("🎥 Réanimation des plans…")
                val pr = ProjetsVideo.liste(app).firstOrNull()
                return reflexe(pr?.let { ProjetsVideo.reanimer(app, it.id) } ?: "Aucun projet vidéo gardé à réanimer : crée d'abord une histoire ou un épisode.")
            }
            // « Teste mes clés Kaggle », « état des moteurs vidéo » : vérification en direct, sans passer par l'IA.
            if (MoteursVideo.demandeEtat(texteUser)) { onStatus("🔎 Vérification des moteurs vidéo…"); return reflexe(MoteursVideo.rapport(app, MoteursVideo.remiseEnService(texteUser))) }
            retoucheDirecte(texteUser)?.let { return reflexe(it) }
            serieDirecte(texteUser, onStatus)?.let { return reflexe(it) }
            chansonDirecte(texteUser, onStatus)?.let { return reflexe(it) }
            personnageDirect(texteUser, onStatus)?.let { return reflexe(it) }
        }
        if (reflexes && !toutHermes) {
            positionDirecte(dernier, history, onStatus)?.let { return reflexe(it) }
            if (competence == null) {
                rangementDirect(history, onStatus)?.let { return reflexe(it) }
                if (!multi && !suite) rechercheDirecte(texteUser, onStatus)?.let { return reflexe(it) }
                if (!multi && !suite) freeboxDirect(texteUser, onStatus)?.let { return reflexe(it) }
                // (Retouche, série et chanson passent plus haut, avant la vidéo : « recrée cette vidéo sans la barbe »,
                // « épisode suivant », « une chanson avec ma voix » ne sont pas des montages ordinaires.)
                if (!multi) videoDirecte(history, onStatus)?.let { return reflexe(it) }
                if (!multi && !suite) installationDirecte(texteUser, onStatus)?.let { return reflexe(it) }
            }
        }
        // Action de routine : aucun réflexe ne la connaît → elle ira à l'IA (ou Hermès) avec les autres.
        if (reflexesSeuls) return SANS_REFLEXE
        // Conversation simple (« salut », « comment ça va ? », « merci ») : réponse immédiate, un seul appel d'IA, sans outils ni Hermès.
        // Le bavardage utilisateur est prioritaire sur le mode « Hermès pour tout » :
        // une conversation sociale ne doit jamais être escaladée vers Hermès.
        val reponsePrecedente = history.dropLastWhile { it.fromUser }.lastOrNull()?.text
        if (!multi && (fr.dd.jarvis.hermes.Routeur.bavardage(texteUser) || (!suite && fr.dd.jarvis.hermes.Routeur.suiteBavardage(texteUser, reponsePrecedente)))) {
            val reponse = conversationRapide(history, onStatus) ?: "Ça va bien, merci ! Et toi, comment se passe ta journée ?"
            fr.dd.jarvis.hermes.Routeur.marquerBavardage()
            return reflexe(reponse)
        }
        // Lecture déterministe de l'état Home Assistant : une demande explicitement HA + indisponible
        // doit consulter /api/states, sans LLM, sans inventaire Wi-Fi et sans appareils enregistrés par Jarvis.
        if (!pourHermes && ServeurTools.prioriteHaDisponibilite(texteUser)) {
            onStatus("🏠 Vérification des appareils Home Assistant…")
            return try {
                tools.execute("ha_entites", JSONObject().put("etat", "indisponible")).text
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { "❌ Impossible de lire les états de Home Assistant : ${e.message ?: "erreur inconnue"}" }
        }
        // Hermès, cerveau principal (mode « tout » : toutes les autres demandes ; mode « auto » : les tâches complexes).
        // S'il est indisponible, Jarvis reprend la main avec ses outils. (Pendant une routine, ses outils d'administration
        // sont refusés : Routines.refus.)
        if (!pourHermes) {
            val precedent = history.dropLastWhile { it.fromUser }.lastOrNull()?.text
            val choix = fr.dd.jarvis.hermes.Routeur.choisir(app, texteUser, precedent)
            if (choix.cible == fr.dd.jarvis.hermes.Routeur.Cible.JARVIS && app.store.hermesMode.value in setOf("auto", "demande", "tout") && fr.dd.jarvis.hermes.Hermes.degrade()) suivi.hermesIndisponible = true
            if (choix.cible == fr.dd.jarvis.hermes.Routeur.Cible.HERMES) {
                suivi.hermesEssaye = true
                val r = fr.dd.jarvis.hermes.Hermes.repondre(app, history, tools, userName(), onStatus, onTexte = onTexte)
                if (r != null) return r
                fr.dd.jarvis.hermes.Routeur.derniere = fr.dd.jarvis.hermes.Routeur.Cible.JARVIS
                suivi.hermesIndisponible = true
                onStatus("⚠️ Hermès indisponible : Jarvis répond…")
            }
        }
        if (outilDirect != null) {
            onStatus("⚙️ $outilDirect…")
            val args = JSONObject(); if (dernier.contains("serveur")) args.put("via", "serveur")
            return try { tools.execute(outilDirect, args).text } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { "❌ ${e.message}" }
        }
        suivi.cerveauJarvis = true
        onStatus("🧠 Analyse de la demande…")
        val all = tools.schemaAll()
        // En voiture, éviter l'appel Gemini supplémentaire de planification : le cerveau Jarvis/Hermès et ses outils restent disponibles.
        val sansAnalyse = pourHermes || app.enVoiture || fr.dd.jarvis.hermes.Routeur.commandeSimple(texteUser)
        // Notes pertinentes et analyse de la demande EN MÊME TEMPS (avant : l'une après l'autre, jusqu'à 2,5 s de perdues).
        val debutContexte = System.currentTimeMillis()
        val (notesUtiles, plan) = kotlinx.coroutines.coroutineScope {
            // En voiture : on n'attend pas plus d'une demi-seconde les notes (chaque seconde compte au volant).
            val notes = async(kotlinx.coroutines.Dispatchers.IO) { runCatching {
                // En voiture : 0,35 s au plus pour le coffre Obsidian (consignes et mémoire, instantanées, toujours gardées).
                if (app.enVoiture) fr.dd.jarvis.device.NotesPertinentes.pour(app, texteUser, 350)
                else fr.dd.jarvis.device.NotesPertinentes.pour(app, texteUser)
            }.getOrDefault("") }
            val analyse = async {
                // L'analyse Gemini n'est utile que pour une vraie orchestration multiétape.
                // Pour une demande simple, schemaFor() sélectionne localement les outils : un appel IA complet économisé.
                if (sansAnalyse || !multi) null else try { Analyseur.analyser(app, history, all) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { null }
            }
            notes.await() to analyse.await()
        }
        fr.dd.jarvis.voice.JournalVoix.noter("brain", "notes + analyse en ${System.currentTimeMillis() - debutContexte} ms")
        // Pour une consigne de chauffage, le planificateur ne doit jamais retirer les outils nécessaires :
        // il faut pouvoir retrouver les correspondances dans Obsidian, vérifier les entités HA puis agir.
        val pilotageChauffage = Regex("po[eê]les?|poils?|pellets?|granul[eé]s?|chauffage|thermostats?|climate\\.|temp[eé]rature|consigne|degr[eé]s?", RegexOption.IGNORE_CASE).containsMatchIn(recent) &&
            Regex("r[eé]gl|mettre|passer|fixer|monter|baisser|augment|dimin|r[eé]gler|allum|[eé]teind|commande|sur \\d", RegexOption.IGNORE_CASE).containsMatchIn(recent)
        var schema: JSONArray
        var societeNeeded = societeOn || planningClientsSync
        // Domotique (chauffage, télé, lumières, volets…) : toujours de quoi relire les notes, trouver l'entité ET agir.
        val domotique = pilotageChauffage || (Regex("t[ée]l[ée]|\\btv\\b|t[ée]l[ée]vis|volume|lumi[èe]re|lampe|volet|store|prise|home ?assistant|domotique|enceinte", RegexOption.IGNORE_CASE).containsMatchIn(recent) &&
            ACTION_DOMOTIQUE.containsMatchIn(recent))
        // Une recherche d'appareils explicitement indisponibles dans Home Assistant doit toujours exposer
        // l'API HA et son filtre d'état, jamais substituer l'inventaire Wi-Fi du téléphone.
        val disponibiliteHa = ServeurTools.prioriteHaDisponibilite(recent)
        val indispensables = when {
            disponibiliteHa -> listOf("ha_entites")
            domotique -> listOf("notes_lire", "obsidian_chercher", "obsidian_lire", "ha_entites", "ha_etat", "ha_service")
            else -> emptyList()
        }
        if (plan != null && plan.outils.isNotEmpty()) {
            val reglageDirect = Regex("r[eé]glage|param[eè]tre|mode conversation|[eé]coute continue|annonce vocale|r[eé]ponse vocale|confirmation|agent autonome|bips|analyse gemini|gemini|agents? autonomes?|notifications banni[eè]re", RegexOption.IGNORE_CASE).containsMatchIn(recent)
            val keep = (plan.outils + indispensables + (if (reglageDirect) listOf("reglage_jarvis") else emptyList()) + (if (planningClientsSync) listOf("analyser_planning_clients") else emptyList()) + listOf("memoire_ajouter", "memoire_apprendre", "memoire_apprentissages", "memoire_lire", "memoire_oublier", "note_prendre", "notes_lire", "rappel_creer", "rappels_liste") + (if (societeOn || planningClientsSync) fr.dd.jarvis.societe.SocieteTools.NAMES else emptySet<String>()) +
                (if (fr.dd.jarvis.hermes.Hermes.enLigneConnu()) listOf("hermes_deleguer") else emptyList()) +
                (if (Regex("herm[eè]s|termux", RegexOption.IGNORE_CASE).containsMatchIn(recent)) listOf("hermes") else emptyList()) +
                (if (Regex("freebox|\\bbox\\b|vpn|wireguard|openvpn|redirection|ouvr\\w* (le|un|les) ports?|\\bdmz\\b|bail dhcp", RegexOption.IGNORE_CASE).containsMatchIn(recent)) listOf("freebox") else emptyList()) +
                (if (TikTokTools.concerned(recent)) listOf("video_montage", "tiktok_video", "generer_video") else emptyList()) +
                (if (ServeurTools.concerned(recent)) ServeurTools.NAMES.toList() else emptyList()) +
                (if (Regex("[ée]cran|appli|clique|appuie|tape sur|pilote|contr[ôo]le|v[ée]rifie|ouvre|lance|musique|joue|navigue|remplis|coche", RegexOption.IGNORE_CASE).containsMatchIn(recent))
                    listOf("voir_ecran", "piloter_telephone", "phone_action") else emptyList())).toSet()
            schema = JSONArray()
            for (i in 0 until all.length()) if (all.getJSONObject(i).getJSONObject("function").getString("name") in keep) schema.put(all.get(i))
            if (plan.outils.any { it in fr.dd.jarvis.societe.SocieteTools.NAMES }) societeNeeded = true
        } else {
            schema = tools.schemaFor(recent)
            val presents = (0 until schema.length()).mapNotNull { schema.optJSONObject(it)?.optJSONObject("function")?.optString("name") }.toSet()
            val manquants = indispensables.filter { it !in presents }.toSet()
            if (manquants.isNotEmpty()) schema = JSONArray(schema.toString()).also { s ->
                for (i in 0 until all.length()) if (all.getJSONObject(i).getJSONObject("function").getString("name") in manquants) s.put(all.get(i))
            }
        }
        // Outils retirés : ceux qui renverraient vers Hermès (quand c'est Hermès qui demande), et le SSH pour une demande
        // Home Assistant ordinaire — elle passe par l'API (ha_*) ; si l'API échoue, l'approfondissement prend le relais.
        val demandeStockageHote = Regex("stockage|volume|dossier|fichier|chemin|disque", RegexOption.IGNORE_CASE).containsMatchIn(recent)
        val outilsDebianAExclure = if (fr.dd.jarvis.hermes.Routeur.homeAssistantApi(texteUser)) {
            // Pour les demandes domotiques, ne laisse pas l'agent choisir le serveur Debian à la place de l'API HA.
            // Exception : demande explicite de stockage/volume, où serveur_service action=stockage est le bon outil.
            setOf("ssh_commande", "ssh_fichier", "ssh_script", "serveur_diagnostic", "serveur_depanner", "serveur_fichiers", "serveur_tache", "ha_sauvegarde") +
                (if (demandeStockageHote) emptySet() else setOf("serveur_service"))
        } else emptySet()
        val retires = (if (pourHermes || MaisonDirecte.concerne(texteUser) || (!pourHermes && fr.dd.jarvis.hermes.Routeur.dernierChoixMaison)) setOf("hermes", "hermes_deleguer", "tache_arriere_plan") else emptySet()) +
            outilsDebianAExclure
        val schemaFinal = if (retires.isEmpty()) schema else JSONArray().also { f ->
            for (i in 0 until schema.length()) {
                val nom = schema.optJSONObject(i)?.optJSONObject("function")?.optString("name")
                if (nom !in retires) f.put(schema.get(i))
            }
        }
        // Au-delà de 128 outils (limite Groq), garder d'abord ceux qui ont été ajoutés POUR cette demande (domaine
        // reconnu : Home Assistant, Société, musique…), les indispensables et le plan, puis les plus proches des mots.
        val outilsPrioritaires = run {
            val base = tools.nomsDeBase()
            (0 until schemaFinal.length()).mapNotNull { schemaFinal.optJSONObject(it)?.optJSONObject("function")?.optString("name") }
                .filter { it !in base }.toSet() + indispensables + (plan?.outils ?: emptyList()) +
                setOf("memoire_lire", "notes_lire", "note_prendre", "memoire_ajouter", "phone_action", "rappel_creer")
        }
        // Liste allégée (noyau + familles de la demande + outils généraux pertinents + recherche d'outils) : environ deux
        // fois moins de jetons par tour, donc des réponses plus rapides et des descriptions d'outils gardées complètes.
        val schemaEnvoye = SelectionOutils.compacte(schemaFinal, tools.nomsDeBase(), outilsPrioritaires, recent)
        val debutPrompt = System.currentTimeMillis()
        val messages = JSONArray()
        messages.put(JSONObject().put("role", "system").put("content",
            (if (pourHermes) "Tu es l'agent téléphone de JARVIS, missionné par Hermès (le cerveau) : exécute la consigne avec tes outils, puis rends un compte rendu factuel et complet (résultats réels, chemins, identifiants, erreurs exactes), sans poser de question sauf si une information indispensable manque.\n\n" else "") +
            // Partie stable d'abord (mise en cache par le fournisseur), puis le contexte propre à la demande.
            Prompts.brain(userName(), avecDate = false) + (if (societeNeeded) "\n\n" + fr.dd.jarvis.societe.SocieteTools.PROMPT else "") +
                app.memo.pourPrompt() + app.memo.hermesPourPrompt() + app.memo.capacitesPourPrompt() + notesUtiles +
                runCatching { fr.dd.jarvis.device.Faits.bloc(app) }.getOrDefault("").let { if (it.isBlank()) "" else "\n\n$it" } +
                // Personnages enregistrés : leur orthographe exacte, pour reconnaître un nom déformé par la dictée.
                (if (TikTokTools.concerned(recent)) runCatching { Personnages.tous(app).map { it.nom } }.getOrDefault(emptyList()).takeIf { it.isNotEmpty() }?.let { noms ->
                    "\n\nPersonnages enregistrés par l'utilisateur (orthographe exacte) : ${noms.joinToString(", ")}. S'il en nomme un, même déformé par la dictée " +
                        "(un nom proche, un mot courant qui y ressemble), c'est CE personnage : écris son nom exact dans le sujet et le script."
                } ?: "" else "") +
                (if (plan != null && plan.note.isNotBlank()) "\n\nAnalyse préalable de la demande (Gemini) — suis ce plan, avec les outils fournis : ${plan.note}" else "") +
                runCatching { fr.dd.jarvis.hermes.ServeurInventaire.bloc(app, texteUser) }.getOrDefault("") +
                runCatching { fr.dd.jarvis.device.Contexte.consigne(fr.dd.jarvis.device.Contexte.actuel(app)) }.getOrDefault("") +
                runCatching { app.memo.consignesPour(texteUser) }.getOrDefault("") +
                "\n\nDate et heure actuelles : ${Prompts.now()}." + runCatching { DatesFr.indice(texteUser) }.getOrDefault("") + CanalDemande.ligne()))
        // Réduction de tokens sans perte de précision : seuls les derniers échanges (où un détail précis — liste de fichiers,
        // de SMS, de permissions… — a des chances d'être encore repris par la demande en cours) gardent le plafond large de
        // 12000 caractères ; les tours plus anciens (qui ne servent plus qu'à garder le fil de la conversation) sont ramenés
        // à 4000 caractères — largement assez pour une trentaine de lignes (noms de fichiers, SMS, etc.) sans repayer en
        // entier, à chaque nouveau tour, le texte complet d'une réponse déjà ancienne et déjà traitée.
        // Les 3 derniers messages restent complets pour préserver les détails opérationnels.
        // Les 7 précédents servent uniquement à garder le fil et sont plafonnés à 1600 caractères.
        // La dernière demande porte le fil de la conversation (sujet en cours) quand elle prolonge l'échange.
        val recentHistory = (if (pourHermes) history else FilConversation.historiqueEnrichi(history)).takeLast(10)
        recentHistory.forEachIndexed { idx, m ->
            val cap = if (recentHistory.size - 1 - idx < 3) 12000 else 1600
            messages.put(JSONObject().put("role", if (m.fromUser) "user" else "assistant").put("content", m.text.take(cap)))
        }
        fr.dd.jarvis.voice.JournalVoix.noter("brain", "construction contexte + prompt + outils en ${System.currentTimeMillis() - debutPrompt} ms (messages ${messages.length()}, outils ${schemaEnvoye.length()} sur ${schemaFinal.length()})")

        // Budget d'orchestration élargi : chaque cycle peut consulter des outils, vérifier leur résultat,
        // corriger une action ou poursuivre le plan. Les demandes complexes ne doivent plus s'arrêter après
        // seulement 7 à 12 cycles. Le mode économie reste plus sobre, sans couper les tâches ni l'écoute.
        val modeRessources = app.store.modeEnergie.value
        val toursMax = when {
            fr.dd.jarvis.hermes.Routeur.commandeSimple(texteUser) -> 3
            modeRessources == "performance" -> if (multi) 24 else 12
            modeRessources == "eco" -> if (multi) 12 else 7
            multi -> 18
            else -> 10
        }
        repeat(toursMax) { tour ->
            val debutAppelIA = System.currentTimeMillis()
            val msg = try {
                llm.groqChat(messages, schemaEnvoye, prioritaires = outilsPrioritaires, requete = recent)
            } catch (e: ApiException) {
                // Llama/GPT-OSS génère parfois un appel d'outil mal formé : on réessaie en interdisant explicitement un
                // nouvel appel d'outil ce tour-ci (tool_choice=none), mais SANS retirer les définitions d'outils du
                // contexte. Ça réduit le risque mais ne l'élimine pas : le modèle peut encore insister pour appeler un
                // outil malgré la consigne, et Groq refuse alors la requête avec la MÊME erreur une seconde fois. On ne
                // retente donc pas une 3e fois (ça ne ferait que répéter l'échec) : on répond proprement à la place,
                // plutôt que de laisser cette erreur brute remonter jusqu'à l'utilisateur.
                if (e.code == 400 && (e.message ?: "").contains("tool_use_failed")) {
                    try {
                        val m2 = JSONArray(); for (k in 0 until messages.length()) m2.put(messages.get(k))
                        m2.put(JSONObject().put("role", "system").put("content", "L'appel d'outil a échoué pour ce tour. N'invente AUCUNE donnée (appareils, imprimantes, mails, événements, fichiers) : dis simplement que l'action n'a pas pu être lancée et demande de réessayer."))
                        llm.groqChat(m2, schemaEnvoye, forceText = true, prioritaires = outilsPrioritaires, requete = recent)
                    } catch (e2: kotlinx.coroutines.CancellationException) { throw e2 } catch (e2: Exception) {
                        return "Désolé, j'ai buté sur cette demande (le modèle n'a pas réussi à formuler l'appel d'outil correctement). Peux-tu reformuler ou réessayer ?"
                    }
                } else throw e
            }
            fr.dd.jarvis.voice.JournalVoix.noter("brain", "appel Groq tour ${tour + 1} en ${System.currentTimeMillis() - debutAppelIA} ms")
            val calls = msg.optJSONArray("tool_calls")
            if (calls == null || calls.length() == 0) {
                return msg.texteIA().trim().ifBlank { "Je n'ai pas obtenu de réponse exploitable de l'IA pour cette demande. Peux-tu la redire ?" }
            }

            messages.put(
                JSONObject().put("role", "assistant").put("content", JSONObject.NULL).put("tool_calls", calls)
            )
            val direct = StringBuilder()
            var directLecture = true
            // Plusieurs LECTURES demandées d'un coup (état de la télé + du poêle, météo + agenda…) : lancées en même
            // temps au lieu de l'une après l'autre. Dès qu'un appel agit (ou demande une confirmation), tout reste séquentiel.
            val enAvance: Map<Int, ToolResult> = lecturesEnParallele(calls, retires, onStatus)
            for (i in 0 until calls.length()) {
                val c = calls.getJSONObject(i)
                val fn = c.getJSONObject("function")
                val name = fn.getString("name")
                val args = try {
                    JSONObject(fn.optString("arguments", "{}").ifBlank { "{}" })
                } catch (e: Exception) {
                    null
                }
                if (i !in enAvance) onStatus("⚙️ $name…")
                val debutOutil = System.currentTimeMillis()
                val res = enAvance[i] ?: try {
                    // Arguments illisibles = réponse de l'IA coupée en plein appel : rien n'est exécuté (avant, l'outil
                    // partait avec des arguments vides ou incomplets — commandes SSH tronquées).
                    if (args == null) ToolResult("❌ Arguments incomplets ou illisibles (réponse coupée) : l'outil n'a PAS été exécuté. Renvoie l'appel avec des arguments JSON complets.")
                    else if (name in retires) ToolResult(if (name.startsWith("ssh") || name == "serveur_diagnostic") "Pour Home Assistant, utilise l'API (ha_entites, ha_etat, ha_service, ha_config, ha_dashboard, ha_admin), pas le SSH." else "Outil indisponible ici.")
                    else if (name == "ha_service" && PoeleDirect.modeNonDemande(app, args, texteUser) != null) ToolResult(PoeleDirect.modeNonDemande(app, args, texteUser)!!)
                    else if (name == "mode_sonore" && PoeleDirect.visePasLeTelephone(texteUser)) ToolResult(PoeleDirect.REFUS_MODE_TELEPHONE)
                    // Consigne de cette demande déjà enregistrée automatiquement (📌) : pas de doublon dans la mémoire.
                    else if (name == "memoire_ajouter" && !pourHermes && (consigneRetenue != null || consigneApprise != null) && args.optString("remplacer").trim().lowercase() !in setOf("oui", "true", "1"))
                        ToolResult("✅ Consigne déjà enregistrée automatiquement pour cette demande (📌) : rien à refaire, confirme-la simplement.")
                    else if (name == SelectionOutils.META) {
                        // Le modèle demande un outil absent de sa liste réduite : on l'ajoute pour les tours suivants.
                        val presents = (0 until schemaEnvoye.length()).map { schemaEnvoye.optJSONObject(it)?.optJSONObject("function")?.optString("name").orEmpty() }.toSet()
                        val besoin = args.optString("besoin")
                        val catalogue = tools.schemaAll()
                        val ajout = (SelectionOutils.rechercher(catalogue, besoin, presents + retires)
                            .ifEmpty { SelectionOutils.rechercher(catalogue, "$besoin $texteUser", presents + retires) })
                        ajout.forEach { schemaEnvoye.put(it) }
                        fr.dd.jarvis.voice.JournalVoix.noter("brain", "outils ajoutés à la demande du modèle (« ${besoin.take(60)} ») : ${ajout.joinToString { it.getJSONObject("function").getString("name") }}")
                        ToolResult(if (ajout.isEmpty()) "Aucun autre outil du catalogue ne correspond à « $besoin ». Fais avec ta liste actuelle, ou dis précisément ce qui manque."
                            else "Outils ajoutés à ta liste (appelle maintenant celui qui convient) :\n" + ajout.joinToString("\n") { o ->
                                val f = o.getJSONObject("function"); "- ${f.getString("name")} : ${f.optString("description").substringBefore(". ").take(160)}" })
                    }
                    else tools.execute(name, args).also { if (name == "memoire_ajouter") memoireAjouteeCeTour = true }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    // Ne jamais convertir une annulation en simple résultat d'outil : cela avalerait
                    // l'annulation structurée et laisserait le service croire que la demande travaille encore.
                    throw e
                } catch (e: ApiException) {
                    ToolResult("Erreur du service IA : ${e.message}")
                } catch (e: Exception) {
                    ToolResult("Erreur : ${e.message}")
                }
                fr.dd.jarvis.voice.JournalVoix.noter("brain", "outil $name en ${System.currentTimeMillis() - debutOutil} ms")
                // Mode d'un poêle réussi par l'IA (✅ relu) : retenu dans tes consignes, la commande directe le refera seule.
                if (!pourHermes && name == "ha_service" && args != null && res.text.startsWith("✅")) runCatching { PoeleDirect.retenir(app, texteUser, args) }
                // Un résultat « direct » (planning, SMS, liste d'entités, confirmation d'une action…) n'est rendu tel quel que
                // s'il RÉPOND à toute la demande. Si elle demandait autre chose — une action après cette lecture (« lis mes SMS
                // et réponds à Paul », « navigation vers mon rendez-vous », « supprime le réveil de 7 h »), ou une seconde
                // action (« mets un réveil et lance la musique ») —, le modèle continue jusqu'au bout au lieu de s'arrêter là.
                val finDirecte = res.direct && when (name) {
                    // Liste brute des entités : seulement si l'utilisateur voulait une LISTE ; pour une valeur ou une action,
                    // le modèle lit les vraies valeurs puis répond ; vide, il réessaie.
                    "ha_entites" -> !forcerCerveau && !res.text.startsWith("Aucune") && !ACTION_DOMOTIQUE.containsMatchIn(texteUser) && listeHaDemandee(texteUser) && !demandeComposee(texteUser)
                    else -> !suiteAttendue(texteUser, name) && !consigneExigeUneSuite(texteUser)
                }
                val contenu = if (res.direct && !finDirecte && name !in LECTURES_DIRECTES && name != "ha_entites")
                    res.text.take(11800) + "\n\n[Action déjà faite : ne la refais pas. Fais la suite de la demande, puis réponds en une phrase.]"
                    else res.text.take(12000)
                messages.put(JSONObject().put("role", "tool").put("tool_call_id", c.getString("id")).put("content", contenu))
                if (finDirecte) { direct.append(res.text).append("\n\n"); directLecture = directLecture && estLecture(name) }
            }
            if (direct.isNotEmpty()) { sortieDirecte = true; sortieLecture = directLecture; return direct.toString().trim() }
            onStatus("Réflexion…")
        }
        // Dernière passe sans nouvel outil : restitue les résultats réellement obtenus plutôt qu'un échec générique.
        // Les outils ont déjà disposé du budget complet ci-dessus ; cette synthèse ne doit rien inventer ni prétendre
        // qu'une action non confirmée a réussi.
        val synthese = JSONArray()
        for (i in 0 until messages.length()) synthese.put(messages.get(i))
        synthese.put(JSONObject().put("role", "system").put("content",
            "Tu as atteint le budget d'étapes disponible. Fais maintenant un bilan précis à partir des résultats d'outils présents dans l'historique. N'invente aucun résultat. Distingue ce qui est confirmé, ce qui reste à faire et l'erreur exacte éventuelle. Ne prétends pas qu'une action non confirmée a réussi."))
        val dernierTour = try { llm.groqChat(synthese, JSONArray(), forceText = true) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { null }
        return dernierTour.texteIA().trim().takeIf { it.isNotBlank() }
            ?: "La demande a atteint la limite d'étapes disponible. Je n'ai pas de confirmation suffisante pour annoncer sa réussite ; les résultats déjà obtenus restent dans le suivi."

    }

    /**
     * Appels d'outils du même tour exécutés EN MÊME TEMPS, seulement s'ils sont tous des lectures sans effet (liste
     * [LECTURES]) ; sinon rien n'est fait ici et la boucle les exécute dans l'ordre. Résultat : index de l'appel → résultat.
     */
    private suspend fun lecturesEnParallele(calls: JSONArray, retires: Set<String>, onStatus: (String) -> Unit): Map<Int, ToolResult> {
        if (calls.length() < 2) return emptyMap()
        val appels = (0 until calls.length()).map { i ->
            val fn = calls.optJSONObject(i)?.optJSONObject("function") ?: return emptyMap()
            val nom = fn.optString("name")
            val args = runCatching { JSONObject(fn.optString("arguments", "{}").ifBlank { "{}" }) }.getOrNull() ?: return emptyMap()
            if (nom !in LECTURES || nom in retires) return emptyMap()
            Triple(i, nom, args)
        }
        onStatus("⚙️ ${appels.map { it.second }.distinct().joinToString(" + ")}…")
        val debut = System.currentTimeMillis()
        val r = kotlinx.coroutines.coroutineScope {
            appels.map { (i, nom, args) ->
                i to async {
                    try { tools.execute(nom, args) }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: ApiException) { ToolResult("Erreur du service IA : ${e.message}") }
                    catch (e: Exception) { ToolResult("Erreur : ${e.message}") }
                }
            }.associate { (i, d) -> i to d.await() }
        }
        fr.dd.jarvis.voice.JournalVoix.noter("brain", "${appels.size} lectures en parallèle en ${System.currentTimeMillis() - debut} ms")
        return r
    }

    /**
     * « Où suis-je ? / ma localisation exacte » → l'outil ma_position, toujours (adresse précise + GPS) ;
     * « mets à jour la fiche X avec ma localisation » → client_ecrire avec la position et l'adresse du téléphone,
     * sans jamais redemander l'adresse à l'utilisateur.
     */
    private suspend fun positionDirecte(dernier: String, history: List<ChatMsg>, onStatus: (String) -> Unit): String? {
        val n = fr.dd.jarvis.societe.core.normaliser(dernier)
        val parlePosition = Regex("\\b(ma|mon) (localisation|position|geolocalisation|emplacement|point gps|adresse actuelle)|\\bou (je suis|suis je|est ce que je suis|je me trouve)\\b|\\b(ici meme|ou on est)\\b").containsMatchIn(n)
        val enAttente = attentePosition?.takeIf { System.currentTimeMillis() - it.second < 5 * 60_000 }
        val majFiche = Regex("\\b(a jour|mets?|met|mettre|maj|actualise|enregistre|ajoute|renseigne|complete|modifie|corrige)\\b").containsMatchIn(n) &&
            Regex("\\b(fiche|client|installation|site|chantier)").containsMatchIn(n)
        val clients = app.societe.data.clients
        if (enAttente != null && !parlePosition) {
            // Réponse à « laquelle de ses installations ? »
            val c = clients.firstOrNull { it.id == enAttente.first } ?: return null.also { attentePosition = null }
            val site = siteNomme(c, n) ?: if (Regex("\\b(toutes?|tous|les deux|les \\d+|chacune)\\b").containsMatchIn(n)) "toutes" else return null
            attentePosition = null
            return majPosition(c.nom, site, onStatus)
        }
        if (!parlePosition) return null
        if (majFiche) {
            val c = clients.filter { it.nom.isNotBlank() && Regex("\\b" + Regex.escape(fr.dd.jarvis.societe.core.normaliser(it.nom)) + "\\b").containsMatchIn(n) }
                .maxByOrNull { it.nom.length }
                ?: clients.filter { c -> fr.dd.jarvis.societe.core.normaliser(c.nom).split(" ").any { m -> m.length >= 4 && Regex("\\b$m\\b").containsMatchIn(n) } }.singleOrNull()
                ?: return null // client non reconnu : le cerveau s'en charge (avec les mêmes consignes)
            val site = siteNomme(c, n) ?: when {
                Regex("\\b(toutes?|tous|deux|les \\d+|ses installations|chaque installation|chacune)\\b").containsMatchIn(n) -> "toutes"
                c.sites.size <= 1 -> ""
                else -> {
                    attentePosition = c.id to System.currentTimeMillis()
                    return "📍 ${c.nom} a ${c.sites.size} installations : ${c.sites.joinToString { "« ${it.nom} »" }}. Laquelle se trouve ici ? Réponds par son nom, ou « toutes »."
                }
            }
            return majPosition(c.nom, site, onStatus)
        }
        // « envoie ma position à… », « trajet depuis ma position », météo… : le cerveau garde la main.
        if (Regex("\\b(envoie|envoyer|partage|sms|message|mail|agenda|rendez vous|itineraire|trajet|route|distance|meteo|temps qu il fait|emmene|guide)").containsMatchIn(n)) return null
        onStatus("📍 Localisation…")
        return tools.execute("ma_position", JSONObject()).text
    }

    /**
     * « Range / déplace tous les fichiers (images…) dont le nom contient X dans le (sous-)dossier Y » : la demande est
     * comprise par un agent (motif, type, destination, y compris sur plusieurs messages) puis exécutée d'un coup par
     * obsidian_fichiers/trier — sans jamais exiger les noms exacts des fichiers.
     */
    private suspend fun rangementDirect(history: List<ChatMsg>, onStatus: (String) -> Unit): String? {
        val users = history.filter { it.fromUser }.takeLast(3).map { fr.dd.jarvis.societe.core.normaliser(it.text) }
        val n = users.lastOrNull() ?: return null
        val verbe = Regex("\\b(deplace[rz]?|range[rz]?|mets|mettre|met|place[rz]?|trie[rz]?|classe[rz]?|bouge[rz]?|transfere[rz]?|regroupe[rz]?|organise[rz]?)\\b")
        val objet = Regex("\\b(fichiers?|images?|photos?|documents?|pdf|notes?|videos?|coloriages?)\\b")
        val critere = Regex("\\b(nomme|nommes|nommee|nommees|appele|appeles|appelee|appelees|comport|contien|contenant|comportant|dont le nom|leur nom|le nom|avec le mot|qui ont)")
        val direct = verbe.containsMatchIn(n) && objet.containsMatchIn(n) && (critere.containsMatchIn(n) || n.contains("dossier"))
        val suite = !direct && users.size >= 2 && users.dropLast(1).any { verbe.containsMatchIn(it) && objet.containsMatchIn(it) } &&
            (objet.containsMatchIn(n) || critere.containsMatchIn(n) || n.contains("dossier"))
        if (!direct && !suite) return null
        // Rangement du stockage du téléphone (Téléchargements, DCIM…) : ce n'est pas le coffre.
        if (Regex("telechargement|download|dcim|galerie|camera|whatsapp").containsMatchIn(n) && !Regex("coffre|obsidian|jarvis").containsMatchIn(n)) return null
        onStatus("🗂️ Analyse du rangement…")
        val contexte = history.takeLast(6).joinToString("\n") { (if (it.fromUser) "Utilisateur : " else "Jarvis : ") + it.text.take(400) }
        val sys = """Tu analyses une demande de RANGEMENT de fichiers dans le coffre Obsidian. Réponds UNIQUEMENT par un objet JSON :
{"ranger": true ou false, "motif": "mots que le NOM des fichiers doit contenir, sans article ni « dans leur nom »", "types": "images|pdf|notes|videos|audio|tous", "source": "dossier où chercher, ou vide", "destination": "dossier de destination tel que dit par l'utilisateur, ou vide", "sous_dossier": true ou false}
- ranger=false si la DERNIÈRE demande n'est pas de déplacer/ranger/trier des fichiers d'après leur nom.
- Tiens compte des messages précédents : une réponse courte peut compléter une demande antérieure (motif ou destination).
- sous_dossier=true si l'utilisateur parle d'un « sous-dossier » ou ne donne qu'un simple nom de dossier."""
        val brut = try { app.llm.agent(sys, contexte) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { return null }
        val j = runCatching { JSONObject(brut.substring(brut.indexOf('{'), brut.lastIndexOf('}') + 1)) }.getOrNull() ?: return null
        if (!j.optBoolean("ranger")) return null
        val motif = j.optString("motif").trim()
        val dest = j.optString("destination").trim()
        if (motif.isBlank()) return null
        if (dest.isBlank()) return "🗂️ Dans quel dossier du coffre dois-je ranger les fichiers « $motif » ? (par exemple « un sous-dossier $motif »)"
        onStatus("🗂️ Rangement des fichiers « $motif »…")
        return tools.execute("obsidian_fichiers", JSONObject().put("action", "trier").put("motif", motif).put("destination", dest)
            .put("types", j.optString("types").ifBlank { "tous" }).put("chemin", j.optString("source"))
            .put("sous_dossier", j.optBoolean("sous_dossier", true).toString())).text
    }

    /**
     * « Trouve-moi le dossier coloriage pompier », « où est le fichier facture Martin ? », « cherche les images de
     * dragon » : recherche RÉELLE dans le coffre Obsidian ET le stockage du téléphone (fichiers et dossiers), sans
     * passer par un modèle qui pourrait conclure trop vite que rien n'existe. Rien trouvé → le cerveau reprend la main.
     */
    private suspend fun rechercheDirecte(texte: String, onStatus: (String) -> Unit): String? {
        val n = fr.dd.jarvis.societe.core.normaliser(texte)
        val verbe = Regex("\\b(trouve[rsz]?|retrouve[rsz]?|cherche[rsz]?|recherche[rsz]?|localise[rsz]?|ou est|ou sont|ou se trouvent?|existe t il|il existe|as tu|tu as|montre[sz]?|affiche[sz]?|liste[sz]?|contenu|qu y a t il|que contient)\\b")
        val objet = Regex("\\b(dossiers?|sous dossiers?|fichiers?|images?|photos?|documents?|pdf|videos?|notes?)\\b")
        if (!verbe.containsMatchIn(n) || !objet.containsMatchIn(n)) return null
        // Ce n'est pas une recherche de fichier : imprimante, réseau, internet, client, agenda…
        if (Regex("\\b(imprimante|reseau|internet|web|google|client|agenda|rendez vous|mail|sms|contact)\\b").containsMatchIn(n)) return null
        val m = objet.find(n) ?: return null
        var q = n.substring(m.range.last + 1)
        q = q.replace(Regex("^\\s*(nomme|nommes|nommee|nommees|appele|appeles|appelee|appelees|intitule|qui s appelle|qui sappelle|qui contient|qui contiennent|qui comporte|qui comportent|contenant|comportant|avec|de|des|du|sur|la|le|les|l)\\b"), "")
        q = q.replace(Regex("\\b(dans|sur|de) (mon|le|ma|mes|mon) (telephone|smartphone|coffre( obsidian)?|obsidian|stockage|portable)\\b.*$"), "")
            .replace(Regex("\\b(stp|s il te plait|merci|svp|dans leur nom|dans le nom|en ce moment)\\b"), "").trim()
        if (q.length < 2 || q.split(' ').size > 8) return null
        onStatus("🔎 Recherche de « $q » dans le coffre et le téléphone…")
        val r = runCatching { tools.execute("stockage_telephone", JSONObject().put("action", "chercher").put("chemin", q)).text }.getOrNull() ?: return null
        return if (r.startsWith("Aucun résultat")) null else r
    }

    /**
     * « Crée une vidéo de 40 s sur… », « fais 3 TikToks… », « refais-la en 1 minute » : toute création de vidéo passe par
     * le montage (Montage) — scénario et prompts précis écrits d'abord par l'agent Gemini, puis plans générés et montés à
     * la durée exacte. Aucun modèle ne peut répondre « seulement 5 secondes ».
     */
    /** Retouche de vidéo : suivie, annulée, reprise, ou lancée sur la vidéo jointe — sans passer par le modèle. */
    private suspend fun retoucheDirecte(texte: String): String? {
        val n = fr.dd.jarvis.societe.core.normaliser(texte)
        if (Regex("\\bretouche\\b").containsMatchIn(n)) {
            when {
                Regex("\\b(ou en est|avance|etat|toujours en cours)\\b").containsMatchIn(n) -> return tools.execute("video_retouche_suivi", JSONObject().put("action", "etat")).text
                Regex("\\b(annule[rsz]?|arrete[rsz]?|stoppe[rsz]?)\\b").containsMatchIn(n) -> return tools.execute("video_retouche_suivi", JSONObject().put("action", "annuler")).text
                Regex("\\b(reprends?|reprendre|continue[rsz]?|relance[rsz]?)\\b").containsMatchIn(n) -> return tools.execute("video_retouche_suivi", JSONObject().put("action", "reprendre")).text
            }
        }
        if (!Retouche.demandee(texte)) return null
        return tools.execute("video_retoucher", JSONObject().put("modification", texte).put("source", "")).text
    }

    /** Série façon fruit story : créée, épisode suivant, final, état, abandon, changement de personnage (avant l'épisode 1) — sans passer par le modèle. */
    private suspend fun serieDirecte(texte: String, onStatus: (String) -> Unit): String? {
        val active = Serie.active(app)
        val autres = active != null && Personnages.cites(app, texte).any { p -> active.membres.none { Personnages.slug(it.nom) == Personnages.slug(p.nom) } }
        // « change Fraisette : une robe rouge » pendant le casting.
        if (active != null && (!active.verrouillee || active.membres.any { !java.io.File(it.reference).isFile })) {
            val n = fr.dd.jarvis.societe.core.normaliser(texte)
            val cible = active.membres.firstOrNull { m -> Regex("\\b${Regex.escape(Personnages.slug(m.nom).replace('-', ' '))}\\b").containsMatchIn(n) }
            if (cible != null && !Regex("\\bepisode").containsMatchIn(n) &&
                Regex("\\b(change[rsz]?|modifie[rsz]?|redessine[rsz]?|refai[st]|mets?|donne[rsz]?|enleve[rsz]?|retire[rsz]?|ajoute[rsz]?)\\b").containsMatchIn(n))
                return tools.execute("serie_personnage", JSONObject().put("nom", cible.nom).put("changement", texte)).text
        }
        // « passe la série en scènes de 10 secondes » (ou « scènes courtes ») : réglage des prochains épisodes.
        val intention = Serie.intention(texte, active != null, autres)
        if (active != null && intention != "creer" && (Serie.scenesLonguesDemandees(texte) || Serie.scenesCourtesDemandees(texte))) {
            val reglage = Serie.definirScenesLongues(app, !Serie.scenesCourtesDemandees(texte))
            if (intention == null) return reglage
            onStatus(reglage)
        }
        return when (intention) {
            "creer" -> { onStatus("🍓 Préparation de ta série…"); tools.execute("serie_creer", JSONObject().put("idee", texte).put("reprendre", reprisesDans(texte))).text }
            "episode" -> tools.execute("serie_episode", JSONObject().put("consigne", texte)).text
            "finale" -> tools.execute("serie_episode", JSONObject().put("consigne", texte).put("finale", "oui")).text
            "refaire" -> tools.execute("serie_suivi", JSONObject().put("action", "refaire").put("numero", Regex("\\d+").find(texte)?.value.orEmpty())).text
            "etat" -> tools.execute("serie_suivi", JSONObject().put("action", "etat")).text
            "abandonner" -> tools.execute("serie_suivi", JSONObject().put("action", "abandonner")).text
            "supprimer" -> tools.execute("serie_suivi", JSONObject().put("action", "supprimer").put("titre", texte)).text
            "ecran" -> "[🍓 Ouvrir mes séries](jarvis://ecran/series)"
            else -> null
        }
    }

    /**
     * Créateur de personnages sans passer par le modèle (qui en créait parfois UN seul, enregistré d'office) :
     * « propose-moi des personnages : … » → plusieurs designs au choix ; « je garde le 2 (appelle-le …) » ; « aucune ne me plaît ».
     */
    private suspend fun personnageDirect(texte: String, onStatus: (String) -> Unit): String? {
        val n = fr.dd.jarvis.societe.core.normaliser(texte)
        if (Personnages.propositions(app).isNotEmpty()) {
            Regex("^(?:jarvis )?(?:je )?(?:garde|prends|choisis|retiens|valide)\\w*\\s+(?:le\\s+|la\\s+|numero\\s+|n\\s*)?(\\d)\\b").find(n.trim())?.let { m ->
                val nom = Regex("(?iu)appelle[- ]?(?:le|la)\\s+([\\p{L}][\\p{L}' -]{1,39})").find(texte)?.groupValues?.get(1)?.trim()?.trimEnd('.', '!').orEmpty()
                return tools.execute("personnage_choisir", JSONObject().put("numero", m.groupValues[1]).put("nom", nom)).text
            }
            if (Regex("\\b(ignore[rsz]?|oublie[rsz]?|efface[rsz]?|supprime[rsz]?|annule[rsz]?|jette[rsz]?)\\b.{0,25}\\b(propositions?|designs?)\\b|aucune? ne me plai").containsMatchIn(n)) {
                Personnages.effacerPropositions(app)
                return "🗑️ Propositions effacées. Redis « propose-moi des personnages : … » pour en voir d'autres."
            }
        }
        val m = Regex("(?isu)^\\s*(?:jarvis\\W+)?propose[sz]?(?:[- ]?(?:moi|nous))?\\s+(?:\\d+\\s+|quelques\\s+|plusieurs\\s+)?(?:des\\s+|de nouveaux\\s+|d'autres\\s+|un\\s+|une\\s+)?" +
            "(?:nouveaux\\s+)?(?:personnages?|designs?(?:\\s+de\\s+personnages?)?|mascottes?)\\b\\s*[:,—–-]?\\s*(.*)$").find(texte) ?: return null
        val idee = m.groupValues[1].trim().ifBlank { return null }
        onStatus("🎨 Je dessine plusieurs designs au choix…")
        return tools.execute("personnage_proposer", JSONObject().put("idee", idee).put("nombre", "4")).text
    }

    /** Personnages d'anciennes séries que la phrase nomme (« avec Fraisette ») : repris tels quels dans la nouvelle série. */
    private fun reprisesDans(texte: String): String {
        val anciens = Serie.toutes(app).filter { !it.active }.flatMap { it.membres }.map { it.personnage() } + Personnages.tous(app)
        return Personnages.cites(anciens.distinctBy { Personnages.slug(it.nom) }, texte).joinToString(", ") { it.nom }
    }

    /** Chanson avec ta voix : créée, suivie, annulée, reprise, ou ta voix importée — sans passer par le modèle (qui écrivait des paroles à la place). */
    private suspend fun chansonDirecte(texte: String, onStatus: (String) -> Unit): String? {
        val action = Chanson.intention(texte) ?: return null
        return when (action) {
            "creer" -> { onStatus("🎵 Préparation de ta chanson…"); tools.execute("chanson_creer", JSONObject().put("demande", texte)).text }
            "etat", "annuler", "reprendre" -> tools.execute("chanson_suivi", JSONObject().put("action", action)).text
            else -> tools.execute("chanson_voix", JSONObject().put("action", action).put("fichier", "")).text
        }
    }

    private suspend fun videoDirecte(history: List<ChatMsg>, onStatus: (String) -> Unit): String? {
        val users = history.filter { it.fromUser }.takeLast(3)
        val dernier = users.lastOrNull()?.text ?: return null
        val n = fr.dd.jarvis.societe.core.normaliser(dernier)
        if (Regex("\\b(annule[rsz]?|arrete[rsz]?|stoppe[rsz]?|interromp\\w*)\\b.*\\b(videos?|montages?|tiktoks?|clips?)\\b").containsMatchIn(n)) return Montage.annuler(app)
        // « Où en est la vidéo ? », « le montage avance ? », « état du montage » : l'étape en cours, sans rien relancer.
        if (Regex("\\b(ou en est|ou en sont|avance|avancement|progression|etat|statut|toujours en cours|encore en cours|c ?est lance|bien lance|tourne)\\b").containsMatchIn(n) &&
            Regex("\\b(videos?|montages?|tiktoks?|clips?|histoire)\\b").containsMatchIn(n) && !Regex("\\b(cree[rsz]?|fais|genere[rsz]?|refais)\\b").containsMatchIn(n))
            return Montage.etat(app)
        val mot = Regex("\\b(videos?|clips?|montages?|tiktoks?|tik tok|reels?|shorts?|court metrage|film anime)\\b")
        val verbe = Regex("\\b(cree[rsz]?|creation|fais|faire|fait|genere[rsz]?|generation|realise[rsz]?|monte[rsz]?|produi[st]|produire|prepare[rsz]?|refais|refaire|recommence|transforme|rallonge)\\b")
        val duree = Regex("\\b\\d+ ?(s|sec|secondes?|min|minutes?)\\b")
        val direct = mot.containsMatchIn(n) && verbe.containsMatchIn(n)
        val suite = !direct && users.dropLast(1).any { mot.containsMatchIn(fr.dd.jarvis.societe.core.normaliser(it.text)) } &&
            (duree.containsMatchIn(n) || Regex("\\b(refais|refaire|recommence|rallonge|plus longue?|une autre)\\b").containsMatchIn(n))
        if (!direct && !suite) return null
        // Ni analyse, ni lecture, ni recherche, ni simple script : le cerveau garde la main.
        if (Regex("\\b(analyse|regarde|lis|lire|cherche|trouve|statistiques?|stats|vues|abonnes|script seul|juste le script)\\b").containsMatchIn(n)) return null
        // HISTOIRE avec tes personnages (« crée une vidéo histoire avec Bluet et Vercingérix : épisode 1… ») : mode histoire
        // directement, sans l'analyse ci-dessous (qui prenait parfois le récit pour une demande de script).
        if (direct && Histoire.demandee(dernier, Personnages.cites(app, dernier).size)) {
            onStatus("📖 Préparation de ton histoire…")
            return tools.execute("tiktok_video", JSONObject().put("sujet", dernier.take(200)).put("histoire", dernier)).text
        }
        onStatus("🎬 Préparation de la vidéo…")
        val contexte = history.takeLast(6).joinToString("\n") { (if (it.fromUser) "Utilisateur : " else "Jarvis : ") + it.text.take(600) }
        val sys = """Tu analyses une demande de CRÉATION DE VIDÉO pour le moteur de montage de JARVIS. Réponds UNIQUEMENT par un objet JSON :
{"creer": true ou false, "sujet": "ce que la vidéo doit montrer/raconter, fidèle et complet (personnages, lieu, actions, ambiance, style)", "script": "script ou texte fourni par l'utilisateur, sinon vide", "duree": secondes (entier), "nombre": nombre de vidéos (entier), "format": "vertical|horizontal|carre", "tiktok": true ou false, "musique": "auto|aucune|style demandé", "paroles": "vide, auto (chanson demandée) ou paroles fournies", "voix_off": "auto|aucune|texte exact à dire", "textes": true ou false, "sources": "médias existants à utiliser séparés par ; (liens jarvis-img:/jarvis-video-ia:, chemins ou dossiers du coffre cités), sinon vide", "garder_son": true ou false}
- creer=false si la DERNIÈRE demande n'est pas de produire maintenant une vidéo (question, analyse, publication, lecture d'un film, script seul…).
- Tiens compte des messages précédents : « refais-la en 40 secondes » reprend le sujet de la vidéo précédente avec la nouvelle durée.
- duree : la durée demandée (1 min 30 = 90). Si aucune durée n'est donnée : 30 pour TikTok/Reels/Shorts, 20 sinon.
- tiktok=true pour TikTok/Reels/Shorts (format vertical). format horizontal seulement si demandé (paysage, 16:9, YouTube…).
- musique « aucune », voix_off « aucune », textes false seulement si l'utilisateur le demande (« sans musique », « sans voix », « sans texte »)."""
        val brut = try { app.llm.agent(sys, contexte) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { return null }
        val j = runCatching { JSONObject(brut.substring(brut.indexOf('{'), brut.lastIndexOf('}') + 1)) }.getOrNull() ?: return null
        if (!j.optBoolean("creer")) return null
        val sujet = j.optString("sujet").trim().ifBlank { dernier }
        val format = j.optString("format").trim().lowercase().ifBlank { "vertical" }
        // TikTok : par l'outil TikTok, qui applique TES règles (texte et sous-titres seulement si demandés, tes personnages,
        // brouillon, images dans le style de la chaîne, mode histoire…).
        if (j.optBoolean("tiktok", false) && !format.startsWith("hori")) {
            val args = JSONObject().put("sujet", sujet).put("script", j.optString("script").trim())
                .put("duree", (j.optInt("duree", 0).takeIf { it > 0 } ?: 30).toString()).put("nombre", j.optInt("nombre", 1).coerceAtLeast(1).toString())
                .put("musique", j.optString("musique").trim().ifBlank { "auto" }).put("paroles", j.optString("paroles").trim())
                .put("voix_off", j.optString("voix_off").trim().ifBlank { "auto" }).put("sources", j.optString("sources").trim())
                .put("garder_son", j.optBoolean("garder_son", false).toString())
            return tools.execute("tiktok_video", args).text
        }
        val d = Montage.Demande(
            sujet = sujet, script = j.optString("script").trim(),
            dureeS = j.optInt("duree", 0).takeIf { it > 0 } ?: 20,
            format = format, nombre = j.optInt("nombre", 1).coerceAtLeast(1),
            musique = j.optString("musique").trim().ifBlank { "auto" },
            paroles = j.optString("paroles").trim(),
            voixOff = j.optString("voix_off").trim().ifBlank { "auto" },
            textes = j.optBoolean("textes", true),
            sources = j.optString("sources").trim(),
            garderSon = j.optBoolean("garder_son", false),
            tiktok = j.optBoolean("tiktok", false) && !format.startsWith("hori")
        )
        return Montage.lancer(app, d)
    }

    /**
     * Commandes du téléphone les plus courantes, exécutées immédiatement SANS modèle (une fraction de seconde) :
     * lampe torche, volume et luminosité chiffrés, Wi-Fi, Bluetooth, lecture/pause/suivant/précédent, verrouillage,
     * capture d'écran. Les confirmations habituelles (Wi-Fi coupé, verrouillage…) restent demandées par l'outil.
     */
    /** Mode de fonctionnement de JARVIS (économie / équilibré / performance) : réglé tout de suite, sans IA. */
    private fun appliquerModeJarvis(mode: String): String = fr.dd.jarvis.device.Energie.changerMode(app, mode)

    /**
     * Plusieurs actions simples dans une même phrase : chacune reconnue SANS IA (modes de Jarvis et du téléphone, mode
     * sonore, lampe, Wi-Fi, volume, musique…), puis toutes exécutées dans l'ordre. Si une seule partie n'est pas
     * reconnue, rien n'est exécuté et la phrase suit le chemin habituel.
     */
    private suspend fun actionsCombinees(texte: String, onStatus: (String) -> Unit): String? {
        val brut = texte.trim().replace(Regex("^(jarvis|ok|alors)[ ,]+", RegexOption.IGNORE_CASE), "")
        val parties = decouperActions(brut)
        if (parties.size !in 2..5) return null
        val modeGlobal = modeEnergieDans(fr.dd.jarvis.societe.core.normaliser(brut))
        val actions = parties.map { p -> actionLocale(p, modeGlobal) ?: return null }
        onStatus("⚡ ${actions.size} actions…")
        return actions.map { a -> runCatching { a() }.getOrElse { "❌ ${it.message}" } }.joinToString("\n")
    }

    /** Action locale reconnue dans une partie de phrase (rien n'est exécuté ici). */
    private fun actionLocale(partie: String, modeGlobal: String?): (suspend () -> String)? {
        val n = fr.dd.jarvis.societe.core.normaliser(partie)
        fr.dd.jarvis.device.ModeSonore.intention(partie)?.let { m -> return { fr.dd.jarvis.device.ModeSonore.appliquer(app, m) } }
        val jarvis = Regex("\\b(jarvis|application|appli|app|assistant|toi)\\b").containsMatchIn(n)
        val telephone = Regex("\\b(telephone|smartphone|portable|mobile|tel|xiaomi|redmi|economiseur)\\b").containsMatchIn(n)
        val parleMode = Regex("\\bmode\\b|\\beco(nomie)?\\b|economiseur|performance|equilibre").containsMatchIn(n)
        if ((jarvis || telephone) && (parleMode || modeGlobal != null)) {
            val m = modeEnergieDans(n) ?: modeGlobal ?: return null
            return when {
                telephone && !jarvis -> ({ fr.dd.jarvis.device.ModeTelephone.appliquer(app, m) })
                jarvis && !telephone -> ({ appliquerModeJarvis(m) })
                else -> null
            }
        }
        actionImmediate(partie)?.let { (outil, action, valeur) ->
            return { tools.execute(outil, if (outil == "controle_media") JSONObject().put("action", action) else JSONObject().put("action", action).put("value", valeur)).text }
        }
        fr.dd.jarvis.device.CommandeMedia.intention(partie) { fr.dd.jarvis.device.CommandeMedia.musiqueOuverte(app) }?.let { a ->
            return { fr.dd.jarvis.device.CommandeMedia.executer(app, a, app.enVoiture) }
        }
        // Actions courantes sans texte libre (un SMS ou un rappel ne se découpe jamais sur « et »).
        CommandesDirectes.intention(partie)?.takeIf { !it.texteLibre }?.let { i ->
            return { executerDirecte(i) ?: "❓ Application « ${i.appli} » introuvable sur le téléphone." }
        }
        // Appareil désigné par son seul nom : pas dans une suite d'actions (le cerveau garde la main sur ces parties).
        if (DomotiqueDirecte.commande(n)?.takeIf { !it.libre } != null) return {
            runCatching { DomotiqueDirecte.executer(app, tools, partie) }.getOrNull() ?: "❓ Je n'ai pas trouvé sans ambiguïté l'appareil de « $partie » dans Home Assistant."
        }
        if (MaisonDirecte.analyser(partie) != null) return {
            runCatching { MaisonDirecte.executer(app, partie) }.getOrNull() ?: "❓ La télé n'a pas pu faire « $partie » (Home Assistant)."
        }
        if (MaisonDirecte.analyserLumiere(partie) != null) return {
            runCatching { MaisonDirecte.executerLumiere(app, partie) }.getOrNull() ?: "❓ Je n'ai pas trouvé sans ambiguïté l'appareil de « $partie » dans Home Assistant."
        }
        return null
    }

    /** Exécute une action reconnue par [CommandesDirectes] ; null si l'application demandée n'est pas installée. */
    private suspend fun executerDirecte(i: CommandesDirectes.Intention): String? {
        i.local?.let { return CommandesDirectes.local(app, it) }
        val outil = i.outil ?: return null
        if (i.appli != null) {
            val (_, nom) = CommandesDirectes.appliInstallee(app, i.appli) ?: return null
            return tools.execute(outil, JSONObject(i.args.toString()).put("value", nom)).text
        }
        return tools.execute(outil, i.args).text
    }

    private suspend fun commandeImmediate(texte: String, onStatus: (String) -> Unit): String? {
        val (outil, action, valeur) = actionImmediate(texte) ?: return null
        val args = if (outil == "controle_media") JSONObject().put("action", action) else JSONObject().put("action", action).put("value", valeur)
        val r = tools.execute(outil, args).text
        onStatus("⚡ Commande exécutée")
        return r
    }

    /** Demandes Freebox courantes exécutées directement par l'outil (pas de modèle qui répondrait « impossible »). */
    private suspend fun freeboxDirect(texte: String, onStatus: (String) -> Unit): String? {
        val (action, args) = intentionFreebox(texte) ?: return null
        onStatus("📶 Freebox : $action…")
        val r = runCatching { tools.execute("freebox", args).text }.getOrElse { "❌ Freebox : ${it.message}" }
        // Disque : si l'API Freebox refuse (droit « explorer » non accordé…), essai par le partage réseau (SMB/FTP).
        if (action == "fichiers" && r.startsWith("❌")) {
            val partage = runCatching { tools.execute("box_disque", JSONObject().put("action", if (args.optString("chemin").isBlank()) "partages" else "lister").put("chemin", args.optString("chemin"))).text }.getOrNull()
            if (partage != null && partage.startsWith("📂") && Regex("^\\s*(📁|📄|\\S+/|d |- )", RegexOption.MULTILINE).containsMatchIn(partage.substringAfter('\n', "")))
                return "$r\n\nℹ️ Contenu lu par le partage réseau de la box (Réglages › Maison › Box Internet) :\n$partage"
        }
        return r
    }

    /** « Supprime l'installation Clairotte 3 (de Martin) » : outil dédié, jamais la suppression de toute la fiche client. */
    private suspend fun installationDirecte(texte: String, onStatus: (String) -> Unit): String? {
        val n = fr.dd.jarvis.societe.core.normaliser(texte)
        if (!Regex("\\b(supprim\\w*|effac\\w*|retir\\w*|enleve\\w*|enlever)\\b").containsMatchIn(n)) return null
        if (!Regex("\\b(installations?|sites?|centrales?|toitures?)\\b").containsMatchIn(n)) return null
        if (Regex("\\binterventions?\\b").containsMatchIn(n)) return null
        val clients = app.societe.data.clients
        val (client, site) = cibleInstallation(n, clients.map { c -> c.nom to c.sites.map { it.nom } }) ?: return null
        onStatus("🗑️ Installation « $site »…")
        return tools.execute("installation_supprimer", JSONObject().put("client", client).put("installation", site)).text
    }

    private fun siteNomme(c: fr.dd.jarvis.societe.core.Client, n: String): String? =
        c.sites.filter { it.nom.isNotBlank() && n.contains(fr.dd.jarvis.societe.core.normaliser(it.nom)) }.maxByOrNull { it.nom.length }?.nom

    private suspend fun majPosition(client: String, site: String, onStatus: (String) -> Unit): String {
        onStatus("📍 Relevé de la position et de l'adresse…")
        val args = JSONObject().put("nom", client).put("site_gps", "ma position").put("site_adresse", "ma position")
        if (site.isNotBlank()) args.put("site_nom", site)
        return tools.execute("client_ecrire", args).text
    }

    companion object {
        /** « Pourquoi Home Assistant redémarre (tout le temps) ? », « cause des redémarrages de HA », « HA redémarre en boucle ». */
        internal val CAUSES_REDEMARRAGE_HA = Regex("(pourquoi|cause|causes|raison|raisons|origine|enquete|analyse|diagnostique|diagnostic|cherche|regarde|comprendre|explique).{0,40}" +
            "(home ?assistant|\\bha\\b).{0,30}(redemarr|reboot|plant|crash|coup)|(home ?assistant|\\bha\\b).{0,20}(redemarre|reboot|plante|crashe?)\\w*.{0,20}" +
            "(tout le temps|souvent|sans arret|en boucle|regulierement|tous les|plusieurs fois|encore|toujours|recurren)|redemarrages?( recurrents?| repetes?)? (de |d )?(home ?assistant|\\bha\\b)")
        /** Réponse interne de [reflexeSeul] : aucun réflexe ne sait faire cette action. */
        private const val SANS_REFLEXE = "\u0000sans-reflexe"
        /** Demande d'AGIR après une lecture (planning, SMS, mails, réveils…) : la lecture n'est alors qu'une étape. Verbes seulement. */
        internal val ACTION_APRES_LECTURE = Regex("\\b(navigation|navigue|naviguer|gps|itineraire|emmene|amene|ramene|guide moi|conduis|waze|" +
            "appelle|appeler|telephone a|envoie|envoyer|transfere|transferer|ecris|ecrire|reponds|repondre|previens|prevenir|partage|partager|" +
            "rappelle moi (?:de|d|que|dans|a|demain)|mets un rappel|cree un rappel|programme (?:un|une|le|la|les)|ajoute|ajouter|cree|creer|supprime|supprimer|" +
            "efface|effacer|archive|archiver|marque|marquer|deplace|deplacer|decale|decaler|annule|annuler|modifie|modifier|range|ranger|imprime)\\b")

        /** Deux actions dans la même phrase (« lis mes SMS et réponds à Paul », « mets un réveil puis lance la musique »). */
        private val COMPOSEE = Regex("\\b(et|puis|ensuite|apres ca|et aussi|et apres)\\s+(?:(?:tu|me|m|moi|lui|leur|le|la|les|l|y|en|leur|aussi|ensuite|puis)\\s+)*" +
            "(appelle|envoie|ecris|reponds|transfere|mets|met|lance|joue|allume|eteins|ouvre|ferme|monte|baisse|coupe|active|desactive|cree|ajoute|" +
            "supprime|efface|archive|marque|enregistre|rappelle|programme|previens|dis|lis|resume|cherche|trouve|navigue|emmene|partage|imprime|range|" +
            "trie|deplace|decale|annule|modifie|change|regle|fais|donne|montre|affiche|calcule|compare|verifie|demarre|arrete|relance|reveille)\\b")

        internal fun demandeComposee(texte: String) = COMPOSEE.containsMatchIn(fr.dd.jarvis.societe.core.normaliser(texte))

        /** Outils de LECTURE dont le résultat est rendu tel quel quand il suffit (planning, SMS, mails, listes…). */
        internal val LECTURES_DIRECTES = setOf(
            "get_planning", "heure_depart", "itineraire", "agendas_liste", "alarmes_liste", "conversations", "document_lire", "factures_impayees",
            "journal_de_bord", "lire_notifications", "lire_sms", "memoire_apprentissages", "memoire_lire", "morning_briefing", "obsidian_fichiers",
            "phone_health_report", "bilan_sante", "plex_bibliotheques", "plex_playlists", "plex_sessions", "plex_serveur", "rechercher_mails",
            "rechercher_sms", "rechercher_videos_box", "societe_info_get", "societe_resultat", "stockage_telephone", "summarize_mails", "taches_lister",
            "discord_roles", "discord_salons", "discord_guildes", "discord_membre_info", "discord_diagnostic", "applis_musique", "agents_centre",
            "reserve_bilan", "analyser_planning_clients", "tournee_optimisee", "voir", "voir_ecran", "routines", "reseau_mobile",
        )

        /** La demande attend-elle autre chose après le résultat direct de [outil] ? */
        internal fun suiteAttendue(texte: String, outil: String): Boolean {
            val n = fr.dd.jarvis.societe.core.normaliser(texte)
            if (COMPOSEE.containsMatchIn(n)) return true
            return outil in LECTURES_DIRECTES && ACTION_APRES_LECTURE.containsMatchIn(n)
        }
        /** L'utilisateur veut une LISTE d'entités (inventaire), pas une valeur ni une action. */
        internal fun listeHaDemandee(texte: String): Boolean = Regex(
            "\\b(liste|lister|listes|inventaire|recense|recensement|quelles? (sont )?(les |mes )?entites|toutes? les entites|les entites|mes entites|" +
                "quels? (sont )?(les |mes )?(appareils|capteurs|interrupteurs|lumieres)|montre (moi )?(les|mes|toutes?)|affiche (les|mes|toutes?)|" +
                "indisponibles?|injoignables?|hors ligne|combien d (entites|appareils|capteurs))\\b"
        ).containsMatchIn(fr.dd.jarvis.societe.core.normaliser(texte))
        /** Outils de pure LECTURE (aucun effet, aucune confirmation) : plusieurs à la fois peuvent partir en parallèle. */
        internal val LECTURES = setOf(
            "get_planning", "agendas_liste", "rechercher_mails", "summarize_mails", "lire_sms", "rechercher_sms", "search_contacts",
            "meteo", "heure_depart", "itineraire", "alarmes_liste", "rappels_liste", "taches_lister", "lire_notifications",
            "obsidian_chercher", "obsidian_lire", "obsidian_lister", "obsidian_fichiers", "notes_lire", "memoire_lire",
            "ma_position", "ha_entites", "ha_etat", "ha_position", "documents_lister", "document_lire", "reseau_infos", "ip_publique",
        )
        /** Demande d'ACTION domotique (et non de simple liste) : le modèle doit agir après avoir trouvé l'entité. */
        internal val ACTION_DOMOTIQUE = Regex(
            "\\b(baisse|monte|augmente|diminue|coupe|r[ée]gle|mets?|allume|[ée]teins|ouvre|ferme|lance|arr[êe]te|active|d[ée]sactive|passe|change|mute|pause|reprends)\\b",
            RegexOption.IGNORE_CASE)
        /** Demande Freebox reconnue sans modèle : (action, arguments) pour l'outil freebox, ou null. */
        internal fun intentionFreebox(texte: String): Pair<String, JSONObject>? {
            val n = fr.dd.jarvis.societe.core.normaliser(texte)
            val box = Regex("\\b(freebox|box)\\b").containsMatchIn(n)
            val vpn = Regex("\\b(vpn|wireguard|openvpn)\\b").containsMatchIn(n)
            if (!box && !vpn && !Regex("redirections? de ports?|ouvr\\w* (le|un|les) ports?").containsMatchIn(n)) return null
            val active = Regex("\\b(active|activer|activez|allume|demarre|lance|mets en route|ouvre)\\b").containsMatchIn(n)
            val coupe = Regex("\\b(desactive|desactiver|coupe|couper|arrete|eteins|stoppe)\\b").containsMatchIn(n)
            val serveur = when { n.contains("openvpn") -> "openvpn_routed"; n.contains("ipsec") -> "ipsec"; n.contains("pptp") -> "pptp"; else -> "" }
            val args = JSONObject()
            // Appareils de la box : « supprime les appareils sans nom de la box », « retire les appareils hors ligne »,
            // « liste les appareils sans nom ».
            val appareils = Regex("\\b(appareils?|peripheriques?|equipements?|hotes?|machines?)\\b|\\bsans nom\\b").containsMatchIn(n) && !Regex("\\b(fichiers?|dossiers?|disques?|telechargements?)\\b").containsMatchIn(n)
            if (box && appareils) {
                val filtre = when {
                    Regex("\\bsans nom|\\binconnus?\\b|\\bnon nommes?\\b|\\banonymes?\\b").containsMatchIn(n) -> "sans_nom"
                    Regex("\\bhors ligne|\\bdeconnectes?\\b|\\binactifs?\\b|\\bqui ne sont (plus|pas) connectes\\b|\\banciens?\\b").containsMatchIn(n) -> "hors_ligne"
                    else -> ""
                }
                if (Regex("\\b(supprim\\w*|efface\\w*|retire\\w*|enleve\\w*|oublie\\w*|nettoie\\w*|vire\\w*|vide\\w*)\\b").containsMatchIn(n)) {
                    if (filtre.isBlank()) return null // appareil nommé : le cerveau le retrouve et appelle supprimer_appareil
                    return "supprimer_appareil" to args.put("action", "supprimer_appareil").put("filtre", filtre)
                }
                if (filtre.isNotBlank() && Regex("\\b(liste|montre|affiche|quels?|combien|donne|voir)\\b").containsMatchIn(n)) return "appareils" to args.put("action", "appareils").put("filtre", filtre)
            }
            // Disque dur de la box : « se connecter au disque », « dossier téléchargements », « mes films sur la box »…
            // Une MODIFICATION de fichiers (renommer, déplacer, supprimer, copier, envoyer, créer…) n'est jamais un simple
            // listage : elle part au cerveau, qui utilise les actions de fichiers de l'outil freebox.
            if (box && Regex("\\b(renomm\\w*|deplac\\w*|bouge\\w*|supprim\\w*|efface\\w*|copi\\w*|envoi\\w*|envoy\\w*|transfer\\w*|ajout\\w*|cree\\w*|creer|range\\w*|classe\\w*|mets?|recupere\\w*|telecharge (le|la|ce|cette|mon|ma)|organis\\w*)\\b").containsMatchIn(n)) return null
            val disque = box && Regex("\\b(disques?|dd|hdd|nas|stockage|fichiers?|dossiers?|telechargements?|films?|series?|videos?|musiques?|photos?)\\b").containsMatchIn(n)
            val action = when {
                Regex("redemarre|reboot").containsMatchIn(n) && box -> "redemarrer"
                box && Regex("telechargements? en cours|en cours de telechargement|gestionnaire de telechargement|file de telechargement|torrents?").containsMatchIn(n) -> "telechargements"
                disque -> {
                    val dossier = Regex("\\bdossiers? (?:nommes? |appeles? |de |des |du |d )?([a-z0-9][a-z0-9 _-]{1,40}?)(?= et | sur | de la | dans | du disque|$)").find(n)?.groupValues?.get(1)?.trim()
                    val chemin = when {
                        dossier != null && dossier !in setOf("la box", "ma box", "la freebox", "ma freebox") -> dossier
                        n.contains("telechargement") -> "Téléchargements"
                        Regex("\\bfilms?\\b").containsMatchIn(n) -> "Vidéos"
                        else -> ""
                    }
                    if (chemin.isNotBlank()) args.put("chemin", chemin)
                    "fichiers"
                }
                Regex("redirections?|ports? ouverts?|nat\\b").containsMatchIn(n) && Regex("liste|lister|quelles?|affiche|montre|voir|donne|y a t il|ai je").containsMatchIn(n) -> "redirections"
                vpn && Regex("utilisateurs?|comptes?|acces").containsMatchIn(n) && Regex("liste|quels?|affiche|montre|voir").containsMatchIn(n) -> "vpn_utilisateurs"
                vpn && coupe -> "desactiver_vpn"
                vpn && active -> "activer_vpn"
                vpn -> "vpn"
                Regex("\\b(appareils?|connectes|peripheriques?)\\b|qui est connecte|sont connectes").containsMatchIn(n) && box -> "appareils"
                Regex("\\bwi ?fi\\b").containsMatchIn(n) && box && coupe -> "wifi_desactiver"
                Regex("\\bwi ?fi\\b").containsMatchIn(n) && box && active -> "wifi_activer"
                Regex("\\bwi ?fi\\b").containsMatchIn(n) && box -> "wifi"
                Regex("journal|appels? (recus|manques|emis)|qui (m a|a) appele").containsMatchIn(n) && box -> "appels"
                Regex("\\bdmz\\b").containsMatchIn(n) -> return null // paramètres à préciser : le cerveau s'en charge avec l'outil
                box && Regex("etat|statut|debit|connexion|ip publique|fonctionne|marche").containsMatchIn(n) -> "etat"
                box && Regex("droits?|autorisations?|permissions?").containsMatchIn(n) -> "droits"
                else -> return null // ajout de redirection, création d'utilisateur VPN… : paramètres → cerveau + outil freebox
            }
            if (serveur.isNotBlank()) args.put("serveur", serveur) else if (n.contains("wireguard")) args.put("serveur", "wireguard")
            args.put("action", action)
            return action to args
        }

        /**
         * (client, installation) désignés dans [n] (texte normalisé) parmi [clients] (nom → noms d'installations) :
         * l'installation doit être nommée ; le client aussi s'il y a plusieurs installations du même nom. Null si ambigu.
         */
        internal fun cibleInstallation(n: String, clients: List<Pair<String, List<String>>>): Pair<String, String>? {
            fun dans(nom: String) = nom.isNotBlank() && Regex("\\b" + Regex.escape(fr.dd.jarvis.societe.core.normaliser(nom)) + "\\b").containsMatchIn(n)
            val candidats = clients.flatMap { (c, sites) -> sites.filter { dans(it) }.map { c to it } }
                // « Clairotte 3 » nommé : ne pas garder aussi « Clairotte » (nom contenu dans un autre nommé)
                .let { l -> l.filter { (_, s) -> l.none { (_, autre) -> autre != s && autre.length > s.length && fr.dd.jarvis.societe.core.normaliser(autre).contains(fr.dd.jarvis.societe.core.normaliser(s)) } } }
            if (candidats.size == 1) return candidats.first()
            val avecClient = candidats.filter { (c, _) -> dans(c) }
            return avecClient.singleOrNull()
        }

        /**
         * « Passe en mode équilibré » (phrase normalisée) → (« jarvis » | « jarvis? » sans précision | « telephone », mode), ou
         * null. Sans le mot téléphone / portable / batterie, c'est le mode de fonctionnement de JARVIS. Les phrases à
         * plusieurs actions (« … et le téléphone aussi ») restent au découpage habituel.
         */
        internal fun modeEnergieDemande(n: String): Pair<String, String>? {
            if (n.length > 120 || Regex("\\b(et|puis|ensuite)\\b|,").containsMatchIn(n) || Regex("securis").containsMatchIn(n)) return null
            // « Mets le poêle en mode éco » : le mode d'un appareil de la maison, pas celui de JARVIS ni du téléphone.
            if (Regex("\\b(poeles?|poiles?|poils?|granules?|pellets?|inserts?|chauffages?|radiateurs?|thermostats?|clim|climatisation|pac|chaudiere|chauffe eau|" +
                    "tele|tv|television|lave linge|lave vaisselle|seche linge|aspirateur|robot|four|ventilateur|vmc|voiture)\\b").containsMatchIn(n)) return null
            val niveau = "(eco|economie|economique|haute performance|performance|equilibre|balanced)"
            val ordre = Regex("\\b(passe|passer|mets|mettre|met|active|activer|bascule|basculer|choisis|choisir|regle|regler|change|changer|remets|remettre)\\b.{0,60}\\b(mode\\s*)?$niveau\\b").containsMatchIn(n) ||
                Regex("^(jarvis )?(en )?mode $niveau$").containsMatchIn(n) ||
                Regex("^(le |mon )?(telephone|portable|smartphone|jarvis)( qui passe| passe)?( en| sur| :)? (mode )?$niveau( d energie)?$|^mode $niveau (du|de|pour) (telephone|portable|jarvis)$").containsMatchIn(n)
            if (!ordre) return null
            val mode = modeEnergieDans(n) ?: return null
            val jarvis = Regex("\\b(jarvis|application|appli|app|assistant|toi|ton mode|ta configuration|mode de fonctionnement|fonctionnement)\\b").containsMatchIn(n)
            val tel = Regex("\\b(telephone|smartphone|portable|mobile|xiaomi|redmi|hyperos|economiseur|batterie|alimentation|tel)\\b").containsMatchIn(n)
            return when {
                jarvis && tel -> if (Regex("mode de fonctionnement (de |d )?(jarvis|l application|l appli)|\\bjarvis\\b").containsMatchIn(n) && !Regex("\\b(du|le|mon) (telephone|portable|smartphone)\\b").containsMatchIn(n)) "jarvis" to mode else null
                tel -> "telephone" to mode
                jarvis -> "jarvis" to mode
                else -> "jarvis?" to mode
            }
        }

        /** « économie » / « performance » / « equilibre » nommé dans la phrase (normalisée), ou null. */
        internal fun modeEnergieDans(n: String): String? = when {
            Regex("\\b(eco|economie|economique|economiseur|basse consommation)\\b").containsMatchIn(n) -> "economie"
            Regex("\\b(haute\\s+)?performances?\\b|\\bturbo\\b").containsMatchIn(n) -> "performance"
            Regex("\\b(equilibre|normal|standard|balanced)\\b").containsMatchIn(n) -> "equilibre"
            else -> null
        }

        /** Parties d'une phrase à plusieurs actions (« … et … », « … puis … », « …, … »). */
        internal fun decouperActions(texte: String): List<String> =
            texte.split(Regex("\\s*(?:[,;]|\\bet (?:aussi |puis |ensuite )?|\\bpuis\\b|\\bensuite\\b|\\bet\\b)\\s*", RegexOption.IGNORE_CASE))
                .map { it.trim().trimEnd('.', '!', '?') }.filter { it.isNotBlank() }

        /** Commande immédiate reconnue sans modèle : (outil, action, valeur), ou null. */
        internal fun actionImmediate(texte: String): Triple<String, String, String>? {
            val n = fr.dd.jarvis.societe.core.normaliser(texte)
            if (n.isBlank() || n.split(' ').size > 12 || Regex("\\b(et|puis|ensuite|si|quand|tous les|chaque)\\b").containsMatchIn(n)) return null
            // Le son, la lecture ou la lumière d'un AUTRE appareil (« baisse le son de la télé ») : jamais le téléphone.
            if (Regex("\\b(tele|tv|television|televiseur|enceintes?|sonos|chaine|ampli|barre de son|home ?assistant|chromecast|player|ordinateur|pc|autoradio|salon|chambre|cuisine|bureau|garage)\\b").containsMatchIn(n)) return null
            val allume = Regex("\\b(allume[rsz]?|active[rsz]?|mets?|ouvre|demarre|lance)\\b")
            val eteins = Regex("\\b(eteins|eteint|eteindre|coupe[rsz]?|desactive[rsz]?|ferme[rsz]?|arrete[rsz]?|stoppe[rsz]?)\\b")
            val nombre = Regex("\\b(\\d{1,3}) ?(%|pour ?cent|pourcent)?").find(n)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 100)
            fun phone(action: String, valeur: String = "") = Triple("phone_action", action, valeur)
            fun media(action: String) = Triple("controle_media", action, "")
            val torche = Regex("\\b(torche|lampe de poche|lampe du telephone|flash)\\b").containsMatchIn(n)
            val wifi = Regex("\\bwi ?fi\\b").containsMatchIn(n) && !Regex("freebox|box|reseau|mot de passe|connecte").containsMatchIn(n)
            val bt = Regex("\\bbluetooth\\b").containsMatchIn(n) && !Regex("apparei|connecte|associe").containsMatchIn(n)
            return when {
                Regex("^(jarvis )?lumos( maxima)?$").matches(n) -> phone("torch_on")
                Regex("^(jarvis )?nox$").matches(n) -> phone("torch_off")
                torche && eteins.containsMatchIn(n) -> phone("torch_off")
                torche && allume.containsMatchIn(n) -> phone("torch_on")
                Regex("\\b(volume|son)\\b").containsMatchIn(n) && nombre != null && !Regex("\\b(alarme|reveil|sonnerie)\\b").containsMatchIn(n) -> phone("volume", nombre.toString())
                Regex("\\bcoupe (le son|le volume)\\b|\\bmode muet\\b").containsMatchIn(n) -> phone("volume", "0")
                Regex("\\bluminosite\\b").containsMatchIn(n) && nombre != null -> phone("brightness", nombre.toString())
                wifi && eteins.containsMatchIn(n) -> phone("wifi_off")
                wifi && allume.containsMatchIn(n) -> phone("wifi_on")
                bt && eteins.containsMatchIn(n) -> phone("bluetooth_off")
                bt && allume.containsMatchIn(n) -> phone("bluetooth_on")
                Regex("^(mets? (la musique |la lecture )?en pause|pause( la musique| la lecture)?|stop(pe)? la musique|arrete la musique|coupe la musique)$").containsMatchIn(n) -> media("pause")
                Regex("^(reprends|relance|remets) (la musique|la lecture|le son)$|^(lecture|play)$").containsMatchIn(n) -> media("play")
                Regex("^((chanson|morceau|titre|piste) suivante?|suivant|passe (a la suivante|au suivant|la chanson))$").containsMatchIn(n) -> media("next")
                Regex("^((chanson|morceau|titre|piste) precedente?|precedent|reviens (a la precedente|au precedent))$").containsMatchIn(n) -> media("previous")
                Regex("^verrouille (le telephone|l ecran|mon telephone)$").containsMatchIn(n) -> phone("lock")
                Regex("^(fais|prends) une capture d ecran$").containsMatchIn(n) -> phone("screenshot")
                else -> null
            }
        }

        /** Client dont on attend l'installation concernée par « ma position » (id, horodatage). */
        @Volatile private var attentePosition: Pair<String, Long>? = null
    }
}
