package fr.dd.jarvis.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import fr.dd.jarvis.JarvisApp
import fr.dd.jarvis.ai.Brain
import fr.dd.jarvis.ai.ChatMsg
import fr.dd.jarvis.ai.ToolBox
import fr.dd.jarvis.voice.VoiceManager
import kotlinx.coroutines.*
import java.text.Normalizer

/**
 * Écoute en arrière-plan, comme « Ok Google » : dis « Jarvis » → petit bip → ta demande (ex. « lance un itinéraire vers
 * chez Dupont »). La réponse est dite à voix haute ; tu peux la couper en reprenant la parole. La conversation reste
 * ouverte tant que tu enchaînes, et se referme d'elle-même après quelques secondes de silence (réglage « silenceSec »).
 *
 * Arrière-plan : service au premier plan (type micro) + verrou de veille. Android interdit de rallumer le micro tout seul
 * au démarrage du téléphone ou après un arrêt forcé : une notification « Relancer l'écoute » le fait d'un geste.
 */
class JarvisService : Service() {

    companion object {
        @Volatile var running = false
        const val ACTION_STOP = "fr.dd.jarvis.WAKE_STOP"
        const val ACTION_RELANCER = "fr.dd.jarvis.WAKE_RELANCER"
        /** Android Auto (appli média) : « Parler à JARVIS » → écoute immédiate, comme si on avait dit « Jarvis ». */
        const val ACTION_ECOUTER = "fr.dd.jarvis.WAKE_ECOUTER"
        @Volatile private var actuel: JarvisService? = null

        /** « Jarvis, déverrouille » reçu ailleurs que par l'écoute (écran de présence, chat…) : vérification de la voix ici. */
        fun deverrouiller(): Boolean = actuel?.let { s -> android.os.Handler(android.os.Looper.getMainLooper()).post { s.deverrouillerALaVoix() }; true } ?: false
        private const val NOTIF = 4001
        private const val NOTIF_REPRISE = 4003

        fun start(ctx: Context) {
            val i = Intent(ctx, JarvisService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, JarvisService::class.java)) }

        /**
         * Ouvre le micro de JARVIS (bip puis écoute de la demande) depuis la voiture. Démarre l'écoute si elle était
         * coupée (elle s'arrête alors en quittant la voiture). Faux si Android refuse.
         */
        fun ecouterDepuisVoiture(ctx: Context): Boolean {
            val s = actuel
            if (running && s != null) {
                fr.dd.jarvis.voice.JournalVoix.noter("android-auto", "demande micro transmise au service vocal déjà actif")
                s.main.post { s.demandeExterne() }
                return true
            }
            if (!micAccorde(ctx)) {
                fr.dd.jarvis.voice.JournalVoix.noter("android-auto", "micro refusé : RECORD_AUDIO non accordé")
                return false
            }
            return try {
                val i = Intent(ctx, JarvisService::class.java).setAction(ACTION_ECOUTER)
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
                fr.dd.jarvis.voice.JournalVoix.noter("android-auto", "demande de démarrage du service vocal envoyée")
                true
            } catch (e: Throwable) {
                fr.dd.jarvis.voice.JournalVoix.noter("android-auto", "démarrage service vocal refusé : ${e.javaClass.simpleName}: ${e.message.orEmpty().take(180)}")
                false
            }
        }

        /**
         * L'appli JARVIS (micro du chat, conversation à l'écran) prend le micro : le service suspend l'écoute du mot
         * « Jarvis » et ignore tout réveil jusqu'à la fin — sinon les deux entendaient la même phrase (double détection,
         * bips en double, deux réponses).
         */
        @Volatile var suspenduParAppli = false
            private set
        /** Raisons de la suspension en cours : « appli » (conversation, enregistrement), « clavier » (clavier ouvert dans JARVIS). */
        private val raisons = java.util.Collections.synchronizedSet(mutableSetOf<String>())

        fun suspendrePourAppli(oui: Boolean) = suspendre("appli", oui)

        /**
         * Clavier ouvert dans JARVIS : le détecteur « Jarvis » rend le micro. Sinon Android le garde à JARVIS (l'appli à
         * l'écran) et le micro du clavier (dictée Google) ne reçoit rien : « Impossible de recevoir le son ».
         */
        fun suspendrePourClavier(oui: Boolean) = suspendre("clavier", oui)

        private fun suspendre(raison: String, oui: Boolean) {
            if (oui) raisons.add(raison) else raisons.remove(raison)
            val voulu = raisons.isNotEmpty()
            if (suspenduParAppli == voulu) return
            suspenduParAppli = voulu
            fr.dd.jarvis.voice.JournalVoix.noter("service", if (voulu) "détecteur « Jarvis » suspendu (${raisons.joinToString()})" else "détecteur « Jarvis » repris")
            val s = actuel ?: return
            s.main.removeCallbacks(s.finSuspension)
            if (voulu) s.main.postDelayed(s.finSuspension, 5 * 60_000L)   // filet : jamais sourd plus de 5 min
            s.main.post {
                if (oui) {
                    s.main.removeCallbacks(s.relance)
                    // La réponse que le service était en train de dire s'arrête (sa suite libère le service sans rouvrir
                    // le micro) : sinon sa « coupure de parole » entendait l'utilisateur parler à l'appli et reprenait le micro.
                    s.voice?.couperParole()
                    s.voice?.fermer()
                    if (s.awake && !s.busy) { s.awake = false; s.voice?.sessionFin() }
                    s.vosk?.stop()
                } else if (!s.awake && !s.busy) s.goIdle()
            }
        }

        private fun leverSuspensions() { raisons.clear(); suspendre("appli", false) }

        /** Bouton pause de la voiture : JARVIS se tait et la conversation se referme. */
        fun interrompreDepuisVoiture() {
            val s = actuel ?: return
            s.main.post { s.interrompre() }
        }

        private fun micAccorde(ctx: Context) = ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        /** Notification « Relancer l'écoute » : un toucher redonne à Android le droit d'utiliser le micro en arrière-plan. */
        fun notifierReprise(ctx: Context, texte: String) {
            val pi = PendingIntent.getForegroundService(ctx, 5, Intent(ctx, JarvisService::class.java).setAction(ACTION_RELANCER),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            // Canal discret (aucun son) et une seule alerte : plus de bips à répétition quand Android bloque le micro.
            val n = NotificationCompat.Builder(ctx, JarvisApp.CHANNEL_WAKE).setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Écoute « Jarvis » en pause").setContentText(texte)
                .setStyle(NotificationCompat.BigTextStyle().bigText(texte)).setOnlyAlertOnce(true).setSilent(true)
                .setContentIntent(pi).setAutoCancel(true)
                .addAction(android.R.drawable.ic_btn_speak_now, "Relancer l'écoute", pi).build()
            runCatching { ctx.getSystemService(NotificationManager::class.java).notify(NOTIF_REPRISE, n) }
        }

        /** Au démarrage du téléphone / après une mise à jour : relance l'écoute si elle était active. */
        fun restaurer(ctx: Context) {
            val app = ctx.applicationContext as? JarvisApp ?: return
            if (!app.store.wakeOn.value || running) return
            if (!micAccorde(ctx)) return
            try { start(ctx) } catch (_: Throwable) {
                notifierReprise(ctx, "Android ne laisse pas JARVIS rallumer le micro seul après un redémarrage. Touche ici pour relancer l'écoute « Jarvis ».")
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var voice: VoiceManager? = null
    private var wake: PowerManager.WakeLock? = null
    private var busy = false
    private var awake = false              // conversation en cours : plus besoin de dire « Jarvis »
    private var vosk: fr.dd.jarvis.voice.WakeDetector? = null
    private var confirm: CompletableDeferred<Boolean>? = null
    private var failures = 0
    private var incompris = 0              // phrases non comprises d'affilée pendant une conversation
    private var echangeReel = false        // vrai dès qu'une vraie demande a été traitée pendant cette conversation
    private lateinit var app: JarvisApp
    // Le catalogue d'outils et le cerveau ne sont nécessaires qu'après la première phrase comprise.
    // Les construire à l'ouverture du service retardait inutilement le micro Android Auto.
    private val tools by lazy(LazyThreadSafetyMode.NONE) {
        ToolBox(app) { q, force ->
            // Commande simple que tu viens de dicter (ouvrir une appli, appeler, couper le Wi-Fi, ouvrir les volets…) :
            // exécutée sans « oui ou non ». La question reste pour l'irréversible (suppression, facture, envoi de SMS /
            // mail, serveur, sécurité). Avant, TOUTE confirmation était posée à la voix, même désactivée dans les réglages.
            if (!fr.dd.jarvis.ai.ConfirmationVocale.necessaire(q, force)) {
                journal("confirmation passée (commande simple dictée) : " + q.replace('\n', ' ').take(120))
                return@ToolBox true
            }
            // Action sensible à la voix, téléphone verrouillé : seulement si c'est TA voix (empreinte vocale),
            // sinon il faut déverrouiller le téléphone (personne d'autre ne peut la déclencher).
            // Désactiver un système de sécurité téléphone verrouillé : empreinte vocale exigée même si l'option est coupée.
            if ((app.store.biometrie.value || q.startsWith(fr.dd.jarvis.securite.Systemes.QUESTION)) &&
                fr.dd.jarvis.device.Securite.sensible(q) && fr.dd.jarvis.device.Securite.verrouille(this)) {
                if (fr.dd.jarvis.voice.EmpreinteVocale.prete(app)) voiceConfirm(q) && verifierMaVoix()
                else {
                    withContext(Dispatchers.Main) { voice?.speak("C'est une action sensible : déverrouille d'abord le téléphone, puis redemande-la.") {} }
                    false
                }
            } else voiceConfirm(q)
        }
    }
    /** Réutilisé entre les tours : Brain ne contient pas d'état propre à une requête. */
    private val brain by lazy(LazyThreadSafetyMode.NONE) { Brain(app.llm, tools, app) { app.store.userName.value } }

    private fun norm(s: String) = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
    private val wakeRegex = Regex("\\b(jarvis|jarvice|jarviss|djarvis|jarvi|jarves|charvis)\\b[ ,.:!?-]*")

    override fun onBind(intent: Intent?): IBinder? = null

    private var texteEcoute = "Dis « Jarvis », attends le bip, puis ta demande"

    /** Met à jour le texte de la notification permanente (état du détecteur), sans son. */
    private fun majNotification(texte: String) {
        if (texte == texteEcoute) return
        texteEcoute = texte
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIF, notificationEcoute()) }
    }

    private fun notificationEcoute(): Notification {
        val pi = PendingIntent.getService(this, 1, Intent(this, JarvisService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 2, Intent(this, fr.dd.jarvis.MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, JarvisApp.CHANNEL_WAKE).setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("JARVIS à l'écoute").setContentText(texteEcoute).setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
            .setContentIntent(open).addAction(0, "Arrêter", pi).build()
    }

    /** Passe (ou repasse) au premier plan avec le micro ; faux si Android le refuse (lancement depuis l'arrière-plan). */
    private fun premierPlan(): Boolean = try {
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF, notificationEcoute(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        else startForeground(NOTIF, notificationEcoute())
        fr.dd.jarvis.voice.JournalVoix.noter("service", "service vocal passé au premier plan avec type microphone")
        true
    } catch (e: Throwable) {
        fr.dd.jarvis.voice.JournalVoix.noter("service", "échec premier plan microphone : ${e.javaClass.simpleName}: ${e.message.orEmpty().take(180)}")
        false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val demandeDepuisVoiture = intent?.action == ACTION_ECOUTER
        val debutDemandeVoiture = if (demandeDepuisVoiture) android.os.SystemClock.elapsedRealtime() else 0L
        app = application as JarvisApp
        if (intent?.action == ACTION_STOP) {
            app.store.wakeOn.set(false)
            stopSelf(); return START_NOT_STICKY
        }
        if (running) {
            if (intent?.action == ACTION_ECOUTER) {
                fr.dd.jarvis.voice.JournalVoix.noter("service", "ACTION_ECOUTER reçu alors que le service est déjà actif")
                main.post { demandeExterne() }
            }
            if (intent?.action == ACTION_RELANCER) {
                // Toucher la notification redonne le droit au micro : on repasse au premier plan et on réarme le détecteur.
                getSystemService(NotificationManager::class.java).cancel(NOTIF_REPRISE)
                premierPlan()
                if (!awake && !busy) { vosk?.stop(); goIdle() }
            }
            return START_STICKY
        }
        if (!premierPlan()) {
            // Lancement refusé (démarrage du téléphone, arrière-plan…) : on NE désactive PAS l'écoute, on propose de la relancer.
            if (intent?.action == ACTION_ECOUTER) fr.dd.jarvis.car.ActiviteVoiture.signaler(fr.dd.jarvis.car.ActiviteVoiture.Etape.ECHEC,
                texte = "Android bloque le micro en arrière-plan : active l'écoute « Jarvis » dans JARVIS avant de prendre la route.")
            notifierReprise(this, "Android a bloqué l'accès au micro en arrière-plan. Touche ici pour relancer l'écoute « Jarvis ».")
            stopSelf(); return START_NOT_STICKY
        }
        getSystemService(NotificationManager::class.java).cancel(NOTIF_REPRISE)
        running = true
        actuel = this
        main.removeCallbacks(surveillanceConversation); main.postDelayed(surveillanceConversation, 10_000)
        // Historique de la réception mobile et alerte de perte prolongée du réseau (écoute passive, sans mesure active).
        runCatching { fr.dd.jarvis.device.ReseauHistorique.demarrer(application as fr.dd.jarvis.JarvisApp) }
        // Verrou de veille seulement PENDANT une conversation (voir garderEveille) : en attente du mot « Jarvis », le
        // micro actif suffit à Android ; le verrou permanent empêchait le téléphone de dormir même micro coupé.
        wake = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:wake").apply { setReferenceCounted(false) }
        // Hermès installé : on s'assure que sa passerelle tourne dans Termux (après un redémarrage du téléphone par ex.).
        if (app.store.hermesMode.value != "off") scope.launch(Dispatchers.IO) {
            runCatching {
                fr.dd.jarvis.hermes.PontMcp.demarrer(app)
                val hook = fr.dd.jarvis.hermes.HermesTermux.VERSION_HOOK_MEMOIRE.toString()
                // Mémoire partagée : installée une fois (puis à chaque nouvelle version du hook), passerelle relancée.
                if (app.store.hermesInstalle.value && app.store.hookMemoireVersion.value != hook) {
                    if (fr.dd.jarvis.hermes.HermesTermux.installerMemoirePartagee(app) == null) app.store.hookMemoireVersion.set(hook)
                } else if (!fr.dd.jarvis.hermes.Hermes.enLigne(force = true)) fr.dd.jarvis.hermes.Hermes.relancerSiBesoin(app)
            }
        }
        voice = VoiceManager(this).also { v ->
            v.nom = "service"
            v.muteBeeps = app.store.muteBeeps.value
            v.bargeIn = app.store.coupeParole.value
            v.duplex = app.store.duplex.value
            // Pendant une conversation dans l'appli, le service n'ouvre plus le micro et ne coupe plus la parole.
            v.autorise = { !suspenduParAppli }
            v.coupureAutorisee = { !suspenduParAppli }
            v.onFinal = { t -> failures = 0; incompris = 0; handle(t) }
            v.onPartial = { t -> fr.dd.jarvis.car.ActiviteVoiture.signaler(fr.dd.jarvis.car.ActiviteVoiture.Etape.PARTIEL, texte = t) }
            v.onSilence = {
                val c = confirm
                when {
                    c != null -> c.complete(false)                 // pas de réponse à « oui ou non » : on n'exécute pas
                    busy -> {}
                    awake -> finConversation()
                    vosk == null -> main.postDelayed({ listen() }, 1200)
                }
            }
            v.onFail = { msg ->
                failures++
                when {
                    confirm != null -> main.postDelayed({ ecouter(8000, relance = false) }, 400)
                    busy -> {}
                    // Phrase entendue mais pas comprise (souvent un bruit ou l'écho de la réponse) : une seule réécoute,
                    // sinon on referme — plus de micro rouvert 3 fois de suite (avec un bip à chaque fois).
                    awake -> if (msg.isBlank() && ++incompris < 2) ecouter() else finConversation()
                    vosk == null -> main.postDelayed({ listen() }, if (failures > 4) 5000L else 1200L) // repli sans détecteur : écoute en boucle
                }
            }
        }
        // Le service est maintenant réellement prêt à écouter : ne pas ajouter 1,8 s fixe après son démarrage.
        // Le callback est posté après l'initialisation du moteur vocal ; la demande manuelle ne dépend pas du détecteur Vosk.
        if (demandeDepuisVoiture) main.post {
            fr.dd.jarvis.voice.JournalVoix.noter(
                "android-auto",
                "service vocal initialisé en ${android.os.SystemClock.elapsedRealtime() - debutDemandeVoiture} ms ; ouverture micro"
            )
            demandeExterne()
        }

        // Modèle français installé : l'ancien modèle anglais (≈ 70 Mo) est supprimé avant d'armer le détecteur.
        // La suppression éventuelle de l'ancien modèle anglais (≈ 70 Mo) ne doit pas bloquer
        // l'ouverture du micro Android Auto sur le thread principal.
        scope.launch(Dispatchers.IO) { fr.dd.jarvis.voice.VoskModel.nettoyer(this@JarvisService) }
        // Surveillance d'Hermès : s'il s'arrête (Android a tué Termux, passerelle plantée), il est relancé tout seul.
        scope.launch(Dispatchers.IO) {
            kotlinx.coroutines.delay(90_000)
            while (true) {
                runCatching { fr.dd.jarvis.hermes.Hermes.surveiller(app) }
                kotlinx.coroutines.delay(3 * 60_000L)
            }
        }
        vosk = when {
            app.store.picoKey.value.isNotBlank() -> fr.dd.jarvis.voice.PorcupineWake(this, app.store.picoKey.value) { main.post { onWakeWord() } }
            fr.dd.jarvis.voice.VoskModel.ready(this) -> fr.dd.jarvis.voice.VoskWake(this, app.store.ecouteEconome.value) { main.post { onWakeWord() } }
            else -> null
        }?.also { brancher(it) }
        main.postDelayed(surveillance, 30_000)
        passerAuFrancais()
        if (vosk == null) {
            // Ni clé Picovoice ni modèle Vosk : on télécharge le détecteur hors-ligne (≈ 40 Mo, une seule fois), toujours SANS écoute en boucle.
            val nm = getSystemService(NotificationManager::class.java)
            val open = PendingIntent.getActivity(this, 2, Intent(this, fr.dd.jarvis.MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            nm.notify(NOTIF + 1, NotificationCompat.Builder(this, JarvisApp.CHANNEL_WAKE).setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("JARVIS prépare l'écoute « Jarvis »").setContentText("Téléchargement du détecteur hors-ligne (≈ 40 Mo)…").setOngoing(true).build())
            scope.launch(Dispatchers.IO) {
                val msg = fr.dd.jarvis.voice.VoskModel.download(this@JarvisService) { }
                main.post {
                    if (running && fr.dd.jarvis.voice.VoskModel.ready(this@JarvisService)) {
                        nm.cancel(NOTIF + 1)
                        vosk = fr.dd.jarvis.voice.VoskWake(this@JarvisService, app.store.ecouteEconome.value) { main.post { onWakeWord() } }.also { brancher(it) }
                        goIdle()
                    } else if (running) {
                        app.store.wakeOn.set(false)
                        nm.notify(NOTIF + 1, NotificationCompat.Builder(this@JarvisService, JarvisApp.CHANNEL_WAKE).setSmallIcon(android.R.drawable.ic_btn_speak_now)
                            .setContentTitle("Écoute « Jarvis » non démarrée").setContentText(msg.take(120)).setAutoCancel(true).setContentIntent(open).build())
                        stopSelf()
                    }
                }
            }
            return START_STICKY
        }
        // Le canal de notification JARVIS n'est utile que pendant une projection Android Auto.
        if (app.enVoiture) runCatching { CarBridge.post(this, "Je suis prêt. Réponds pour me parler.") }
        // Une demande Android Auto vient déjà d'ouvrir une conversation : ne pas la refermer avec l'initialisation idle.
        if (!demandeDepuisVoiture) main.postDelayed({ goIdle() }, 1200)
        return START_STICKY
    }

    private fun listen() { if (running) voice?.startListening() }

    private fun silenceMs() = app.store.silenceSec.value.coerceIn(3, 30) * 1000L

    /** Écoute dans la conversation : se referme seule si personne ne parle dans le délai. */
    /** [relance] : réécoute automatique après une réponse (pas juste après « Jarvis » ni après une question posée). */
    private fun ecouter(delai: Long = silenceMs(), relance: Boolean = true) {
        if (!running || deverrouillage) return
        apresConfirmation?.let { c -> apresConfirmation = null; if (!busy) { process(c); return } }
        if (suspenduParAppli) { awake = false; voice?.sessionFin(); return }   // l'appli a le micro
        voice?.ecouterConversation(delai, relance)
        fr.dd.jarvis.car.ActiviteVoiture.signaler(fr.dd.jarvis.car.ActiviteVoiture.Etape.ECOUTE)
    }

    /**
     * Demande venue de la voiture (bouton micro de l'appli média) : écoute tout de suite. Si JARVIS parle, il se tait
     * d'abord ; s'il est encore en train de traiter une demande, on le signale au lieu d'attendre indéfiniment.
     */
    private fun demandeExterne(essai: Int = 0) {
        if (!running) return
        // La voiture envoie parfois deux fois le même appui (▶ puis « jouer depuis la recherche ») : un seul bip.
        if (essai == 0) {
            val t = System.currentTimeMillis()
            if (t - derniereDemandeExterne < 1500) {
                fr.dd.jarvis.voice.JournalVoix.noter("android-auto", "double appui micro ignoré (demande précédente déjà reçue)")
                return
            }
            derniereDemandeExterne = t
            fr.dd.jarvis.voice.JournalVoix.noter("android-auto", "service vocal traite la demande du bouton micro")
        }
        if (busy) {
            if (essai == 0) {
                fr.dd.jarvis.voice.JournalVoix.noter("android-auto", "micro différé : JARVIS termine une demande en cours")
                fr.dd.jarvis.car.ActiviteVoiture.signaler(fr.dd.jarvis.car.ActiviteVoiture.Etape.REFLEXION, texte = "JARVIS termine la demande en cours…")
            }
            // Attente bornée : ne pas annoncer un faux échec au bout de 3 s, mais ne jamais
            // programmer une boucle infinie si un traitement ou un callback reste réellement bloqué.
            if (essai < 8) {
                if (essai == 0) voice?.stopSpeaking()
                main.postDelayed({ demandeExterne(essai + 1) }, 500)
            } else {
                fr.dd.jarvis.voice.JournalVoix.noter("android-auto", "micro abandonné : service toujours occupé après 4 s")
                fr.dd.jarvis.car.ActiviteVoiture.signaler(
                    fr.dd.jarvis.car.ActiviteVoiture.Etape.ECHEC,
                    texte = "JARVIS termine encore une demande. Réessaie dans quelques secondes."
                )
            }
            return
        }
        if (awake) {
            voice?.stopSpeaking()
            voice?.carillon(montant = true) { if (awake && !busy) ecouter(maxOf(silenceMs(), 6000L), relance = false) }
            return
        }
        dernierReveil = 0L
        onWakeWord()
    }

    /** Pause demandée par la voiture : on coupe la voix et on referme la conversation (sans toucher à une demande en cours). */
    private fun interrompre() {
        voice?.stopSpeaking()
        if (awake && !busy) { voice?.fermer(); finConversation() }
    }

    /** Conversation en cours (écoute, réflexion, réponse) : le téléphone ne doit pas s'endormir au milieu (10 min au plus). */
    private fun garderEveille(oui: Boolean) {
        try {
            if (oui) wake?.acquire(10 * 60_000L)
            else if (wake?.isHeld == true) wake?.release()
        } catch (_: Throwable) {}
    }

    /**
     * Filet de sécurité : une conversation « ouverte » sans voix, sans écoute ni traitement pendant 40 s (fin de voix jamais
     * reçue, micro refermé par Android) rend l'écoute de « Jarvis » — avant, le mot d'éveil restait sourd jusqu'au
     * redémarrage de JARVIS.
     */
    private var inactifDepuis = 0L
    private val surveillanceConversation = object : Runnable {
        override fun run() {
            if (!running) return
            val bloquee = awake && !busy && !deverrouillage && confirm == null && voice?.occupee() == false
            val maintenant = System.currentTimeMillis()
            if (!bloquee) inactifDepuis = 0L
            else if (inactifDepuis == 0L) inactifDepuis = maintenant
            else if (maintenant - inactifDepuis > 40_000) {
                inactifDepuis = 0L
                journal("conversation restée ouverte sans voix ni écoute : retour à l'attente de « Jarvis »")
                goIdle()
            }
            main.postDelayed(this, 10_000)
        }
    }

    /** Retour à l'attente du mot « Jarvis » (détecteur hors-ligne s'il est installé, sinon écoute en boucle). */
    private fun goIdle() {
        if (deverrouillage) return
        apresConfirmation?.let { c -> apresConfirmation = null; if (!busy && running) { awake = true; process(c); return } }
        if (!busy) garderEveille(false)
        fr.dd.jarvis.car.ActiviteVoiture.signaler(fr.dd.jarvis.car.ActiviteVoiture.Etape.FIN)
        awake = false
        incompris = 0
        finLe = System.currentTimeMillis()
        voice?.sessionFin()
        // Fermeture définitive de l'écoute : aucune relance du reconnaisseur ne rouvrira le micro après le bip de fin.
        voice?.fermer()
        if (suspenduParAppli) return
        if (vosk != null) {
            // Laisse retomber l'écho de la voix de JARVIS (ou du bip) avant de réarmer l'écoute du mot « Jarvis »,
            // sinon le micro peut se réentendre lui-même et redéclencher aussitôt. Un seul réarmement en attente à la
            // fois (plusieurs fins de conversation rapprochées relançaient plusieurs détecteurs).
            main.removeCallbacks(relance)
            main.postDelayed(relance, 900)
        } else listen()
    }

    /** Fin de la dernière conversation : un « Jarvis » entendu juste après est l'écho de la voix ou du bip. */
    private var finLe = 0L
    private var derniereDemandeExterne = 0L

    /** Fin de conversation (silence) : petit carillon descendant s'il y a eu un vrai échange, puis attente de « Jarvis ». */
    private fun finConversation() {
        if (!awake) return
        awake = false
        if (!echangeReel && incompris == 0) noterFauxReveil() else vosk?.exigence = exigenceCourante()
        if (echangeReel) voice?.carillon(montant = false) { goIdle() } ?: goIdle() else goIdle()
    }

    /** Le détecteur prévient s'il s'arrête tout seul (micro perdu, erreur) : on le relance au lieu de rester sourd. */
    private fun brancher(v: fr.dd.jarvis.voice.WakeDetector) {
        v.onPanne = { main.post { if (running && !awake && !busy && vosk === v) { v.stop(); main.postDelayed({ rearmer(v) }, 1500) } } }
        v.exigence = exigenceCourante()
    }

    private var echecsReveil = 0

    /**
     * (Re)démarre l'écoute du mot « Jarvis ». Un échec (micro occupé par une autre appli, appel…) ne coupe plus le
     * service : on réessaie avec un délai croissant ; une clé Picovoice refusée bascule sur le détecteur hors-ligne.
     */
    private fun rearmer(v: fr.dd.jarvis.voice.WakeDetector) {
        main.removeCallbacks(relance)
        if (!running || awake || busy || vosk !== v || suspenduParAppli) return
        if (v.start()) {
            fr.dd.jarvis.voice.JournalVoix.noter("service", "détecteur « Jarvis » armé (${if (v is fr.dd.jarvis.voice.PorcupineWake) "Porcupine" else "Vosk"})")
            echecsReveil = 0
            majNotification("Dis « Jarvis », attends le bip, puis ta demande")
            return
        }
        echecsReveil++
        val err = (v as? fr.dd.jarvis.voice.PorcupineWake)?.error.orEmpty()
        if (v is fr.dd.jarvis.voice.PorcupineWake && echecsReveil >= 2 && fr.dd.jarvis.voice.VoskModel.ready(this)) {
            v.release()
            vosk = fr.dd.jarvis.voice.VoskWake(this, app.store.ecouteEconome.value) { main.post { onWakeWord() } }.also { brancher(it) }
            majNotification("Clé Picovoice refusée (${err.take(60)}) : détecteur hors-ligne utilisé")
            main.postDelayed({ vosk?.let { rearmer(it) } }, 500)
            return
        }
        val delai = when (echecsReveil) { 1 -> 1500L; 2 -> 4000L; 3 -> 10_000L; else -> 30_000L }
        majNotification("Micro occupé : nouvelle tentative dans ${delai / 1000} s" + (if (err.isNotBlank()) " (${err.take(60)})" else ""))
        main.postDelayed(relance, delai)
    }

    private val relance = Runnable { vosk?.let { rearmer(it) } }

    /**
     * Ancien détecteur anglais en place : le modèle français (« Jarvis » dit à la française bien mieux reconnu) est
     * téléchargé en arrière-plan, sans notification, puis remplace l'anglais dès que JARVIS est au repos.
     */
    private fun passerAuFrancais() {
        if (fr.dd.jarvis.voice.VoskModel.francais(this) || !fr.dd.jarvis.voice.VoskModel.ready(this)) return
        scope.launch(Dispatchers.IO) {
            val msg = fr.dd.jarvis.voice.VoskModel.download(this@JarvisService) { }
            fr.dd.jarvis.voice.JournalVoix.noter("service", "modèle « Jarvis » français : $msg")
            if (fr.dd.jarvis.voice.VoskModel.francais(this@JarvisService)) main.post { remplacerParFrancais() }
        }
    }

    private fun remplacerParFrancais() {
        val v = vosk
        if (!running || v !is fr.dd.jarvis.voice.VoskWake) return
        // Pas pendant une conversation : on réessaie quand JARVIS est revenu au repos.
        if (awake || busy || suspenduParAppli) { main.postDelayed({ remplacerParFrancais() }, 20_000); return }
        main.removeCallbacks(relance)
        v.release()
        vosk = fr.dd.jarvis.voice.VoskWake(this, app.store.ecouteEconome.value) { main.post { onWakeWord() } }.also { brancher(it) }
        fr.dd.jarvis.voice.VoskModel.nettoyer(this)
        fr.dd.jarvis.voice.JournalVoix.noter("service", "détecteur « Jarvis » passé au modèle français")
        main.postDelayed({ vosk?.let { rearmer(it) } }, 600)
    }
    private val finSuspension = Runnable { leverSuspensions() }

    // ---- faux réveils : si « Jarvis » se déclenche tout seul (télé, conversation), le détecteur devient plus strict.
    private val fauxReveils = ArrayDeque<Long>()

    private fun exigenceCourante(): Int {
        val maintenant = System.currentTimeMillis()
        while (fauxReveils.isNotEmpty() && maintenant - fauxReveils.first() > 15 * 60_000) fauxReveils.removeFirst()
        return when { fauxReveils.size >= 4 -> 3; fauxReveils.size >= 2 -> 2; else -> 1 }
    }

    private fun noterFauxReveil() {
        fauxReveils.addLast(System.currentTimeMillis())
        vosk?.exigence = exigenceCourante()
    }

    private var dernierReveil = 0L

    /** « Jarvis » entendu : bip montant puis écoute immédiate de la demande (plus de « Oui ? » parlé qui fait attendre). */
    private fun onWakeWord() {
        val maintenant = System.currentTimeMillis()
        val refus = when {
            !running -> "service arrêté"
            awake -> "conversation déjà en cours"
            busy -> "demande en cours de traitement"
            suspenduParAppli -> "l'appli a le micro"
            maintenant - dernierReveil < 2500 -> "2e détection en moins de 2,5 s (écho)"   // écho du bip / de la voix de JARVIS
            dernierReveil != 0L && maintenant - finLe < 1500 -> "juste après la fin d'une réponse (écho)"
            else -> null
        }
        fr.dd.jarvis.voice.JournalVoix.noter("service", if (refus == null) "réveil accepté" else "réveil ignoré : $refus")
        if (refus != null) return
        dernierReveil = maintenant
        garderEveille(true)
        // Connexion à l'IA préparée pendant que tu parles (évite la poignée de main TLS au moment de la demande).
        fr.dd.jarvis.ai.Http.prechauffer()
        vosk?.stop()
        // En voiture (JARVIS ouvert dans Android Auto) : micro de la VOITURE et haut-parleurs de la voiture, GPS toujours affiché.
        if (fr.dd.jarvis.car.ConversationAuto.possible(app)) {
            awake = true; busy = true; echangeReel = true
            voice?.stopSpeaking()
            voice?.carillon(montant = true) {
                fr.dd.jarvis.car.ConversationAuto.demarrer(app) { busy = false; awake = false; goIdle() }
            }
            return
        }
        awake = true; echangeReel = false; incompris = 0
        voice?.sessionDebut()
        voice?.stopSpeaking()
        // Google n'ouvre le micro qu'une fois celui du détecteur « Jarvis » vraiment rendu : sinon Android lui donne un
        // flux vide (« Impossible de recevoir le son. Réessayez plus tard. ») et l'écoute échoue juste après le bip.
        voice?.carillon(montant = true) { quandMicroLibre { if (awake && !busy) ecouter(maxOf(silenceMs(), 6000L), relance = false) } }
    }

    /** Attend (1,5 s au plus) que la boucle du détecteur « Jarvis » ait libéré le micro, puis lance [suite]. */
    private fun quandMicroLibre(essai: Int = 0, suite: () -> Unit) {
        val tenu = fr.dd.jarvis.voice.VoskWake.vivantes.get() > 0
        if (!tenu || essai >= 15) {
            if (tenu) journal("micro du détecteur encore tenu après 1,5 s : écoute lancée quand même")
            else if (essai > 0) journal("micro du détecteur rendu après ${essai * 100} ms")
            suite(); return
        }
        main.postDelayed({ quandMicroLibre(essai + 1, suite) }, 100)
    }

    private val stopRegex = Regex("^(merci|c'est tout|c est tout|stop|arrete|arrête|termine|terminé|fin|a plus tard|à plus tard|au revoir|laisse tomber|ca suffit|ça suffit)\\b.*")

    /** Nouvelle demande dite pendant une question oui / non : traitée dès que l'échange en cours est terminé. */
    private var apresConfirmation: String? = null
    /** Numéro de l'échange en cours : une réponse abandonnée (déverrouillage prioritaire) ne parle plus et ne rouvre rien. */
    @Volatile private var generation = 0
    /** Déverrouillage à la voix en cours : rien d'autre n'ouvre le micro pendant ce temps (vérification de la voix). */
    @Volatile private var deverrouillage = false

    private fun journal(t: String) = runCatching { fr.dd.jarvis.voice.JournalVoix.noter("service", t) }

    private fun handle(text: String) {
        // « Jarvis déverrouille » passe AVANT tout (question oui/non en attente, réponse en cours, autre demande) : avant, dit
        // pendant une question ou pendant que Jarvis répondait, il était pris pour un « non » ou ignoré.
        run {
            val tn = norm(text)
            val sansJ = wakeRegex.find(tn)?.takeIf { it.range.first <= 2 }?.let { tn.substring(it.range.last + 1).trim() } ?: tn
            if (fr.dd.jarvis.securite.TelephoneSecurise.estDemande(sansJ)) {
                if (deverrouillage) { journal("déverrouillage déjà en cours : demande ignorée"); return }
                journal("déverrouillage demandé" + (if (confirm != null) " — question en cours annulée" else "") + (if (busy) " — réponse en cours abandonnée" else ""))
                generation++
                confirm?.complete(false); confirm = null
                apresConfirmation = null
                voice?.stopSpeaking()
                awake = true
                deverrouillerALaVoix(); return
            }
        }
        confirm?.let { d ->
            val t = norm(text)
            // « Jarvis » seul pendant la question : on attend la vraie réponse (pas un « non »).
            if (Regex("^(jarvis|ok jarvis|dis jarvis)\\W*$").matches(t)) { voice?.ecouterConversation(8000); return }
            // Une NOUVELLE demande à la place de oui / non (« Jarvis déverrouille ») : la question est annulée et la demande
            // est faite juste après — avant, elle était prise pour un « non » et perdue.
            val reponse = Regex("\\b(oui|ouais|ok|okay|confirme|vas-y|d'accord|yes|allez|non|nan|annule|pas|jamais|toujours|stop)\\b").containsMatchIn(t)
            val sansJarvis = wakeRegex.find(t)?.takeIf { it.range.first <= 2 }?.let { t.substring(it.range.last + 1).trim() } ?: t
            if (!reponse && sansJarvis.split(' ').size >= 3) {
                journal("nouvelle demande pendant une question : « ${sansJarvis.take(60)} » (question annulée, demande faite juste après)")
                apresConfirmation = sansJarvis
                d.complete(false); return
            }
            journal("réponse à la question : « ${t.take(40)} »")
            // « Toujours », « toujours autoriser » : oui, et cette action ne sera plus demandée.
            // « Toujours pour cette commande », « toujours celle-ci » : cette commande précise ; « toujours » seul : le type
            // d'action s'il peut l'être, sinon la commande.
            if (Regex("\\btoujours\\b").containsMatchIn(t) && !Regex("\\b(non|jamais)\\b").containsMatchIn(t) && confirmQuestion.isNotBlank()) {
                val precise = Regex("commande|celle.?ci|celle.?la|cette fois|cette action|ceci").containsMatchIn(t)
                if (!precise && fr.dd.jarvis.device.Autorisations.toujours(app, confirmQuestion)) { d.complete(true); return }
                if (fr.dd.jarvis.device.Autorisations.toujoursCommande(app, confirmQuestion)) { d.complete(true); return }
            }
            d.complete(Regex("\\b(oui|ouais|ok|okay|confirme|vas-y|d'accord|yes|allez)\\b").containsMatchIn(t)); return
        }
        if (busy) { journal("demande ignorée (Jarvis est occupé) : « ${text.take(60)} »"); return }
        val t = norm(text)
        val m = wakeRegex.find(t)
        // Repli sans détecteur : on ignore tout ce qui ne commence pas par Jarvis. (Avec le détecteur, un résultat arrivé
        // après la fin de la conversation est ignoré, sans rouvrir le micro.)
        if (!awake && m == null) { if (vosk == null) listen(); return }
        val cmd = (if (m != null && m.range.first <= 2) t.substring(m.range.last + 1) else text).trim()
        awake = true
        voice?.sessionDebut()
        if (cmd.isBlank()) { voice?.carillon(montant = true) { ecouter(maxOf(silenceMs(), 6000L), relance = false) }; return }
        if (stopRegex.matches(norm(cmd))) { awake = false; voice?.speak("D'accord.") { goIdle() }; return }
        process(cmd)
    }

    private fun process(cmd: String) {
        if (fr.dd.jarvis.securite.TelephoneSecurise.estDemande(cmd)) { deverrouillerALaVoix(); return }
        fr.dd.jarvis.device.CommandeMedia.intention(cmd) { fr.dd.jarvis.device.CommandeMedia.musiqueOuverte(this) }?.let { musique(cmd, it); return }
        busy = true; echangeReel = true
        garderEveille(true)
        val gen = ++generation
        scope.launch {
            val app = application as JarvisApp
            app.chatCharger()
            val userMessage = ChatMsg(true, cmd)
            fr.dd.jarvis.car.ActiviteVoiture.signaler(fr.dd.jarvis.car.ActiviteVoiture.Etape.REFLEXION, cmd)
            withContext(Dispatchers.Main) {
                app.chatAjouter(userMessage)
                if (app.enVoiture) CarBridge.ajouter(userMessage)
            }
            // Les demandes vocales suivent la même règle que le chat : Jarvis d'abord (réflexes instantanés, commandes du
            // téléphone), et Hermès automatiquement quand il le faut (automatismes, serveur, échec de Jarvis…).
            // Voix progressive : Jarvis commence à parler dès la première phrase écrite par Hermès.
            var relancer = true
            // Réponse coupée par l'utilisateur (sa voix, ou « Jarvis » en voiture) : on l'écoute aussitôt.
            val flux = withContext(Dispatchers.Main) { voice?.parole(5000) { if (gen == generation) { busy = false; if (relancer || voice?.coupeRecente() == true) ecouter() else goIdle() } } }
            val reply = try {
                val debutCerveau = System.currentTimeMillis()
                brain.reply(app.chat.toList().takeLast(16), onTexte = { d -> if (gen == generation) flux?.ajouter(d) }, vocal = true) { etat -> android.os.Handler(android.os.Looper.getMainLooper()).post { majNotification(etat) } }
                    .also { fr.dd.jarvis.voice.JournalVoix.noter("service", "compréhension + action en ${System.currentTimeMillis() - debutCerveau} ms") }
            } catch (e: CancellationException) {
                // Une requête IA / un outil peut être annulé (timeout, arrêt de tâche). Sans ce nettoyage,
                // busy reste vrai indéfiniment et toutes les demandes suivantes sont refusées comme « déjà occupé ».
                flux?.arreter(sansSuite = true)
                main.post {
                    if (gen == generation && running) {
                        busy = false
                        if (awake) ecouter() else goIdle()
                    }
                }
                throw e
            } catch (e: Throwable) { "⚠️ ${e.message ?: e.javaClass.simpleName}" }
            val assistantMessage = ChatMsg(false, reply)
            fr.dd.jarvis.car.ActiviteVoiture.signaler(fr.dd.jarvis.car.ActiviteVoiture.Etape.REPONSE, cmd, reply)
            withContext(Dispatchers.Main) {
                app.chatAjouter(assistantMessage)
                if (app.enVoiture) {
                    CarBridge.ajouter(assistantMessage)
                    // Rend aussi la réponse disponible dans le canal de messagerie Android Auto — SANS alerte : JARVIS vient de
                    // la dire ; une alerte faisait annoncer / relire le message par Android Auto (double voix, musique coupée).
                    CarBridge.post(this@JarvisService, reply, silencieux = true)
                }
            }
            notifier(cmd, reply)
            withContext(Dispatchers.Main) {
                // Le traitement (cerveau + actions + enregistrement) est terminé ici. Ne garde pas busy à true
                // pendant la seule lecture TTS : une nouvelle demande Android Auto peut interrompre cette lecture.
                // Le callback TTS garde uniquement la responsabilité de rouvrir le micro après la réponse.
                // Musique tout juste lancée : pas de micro rouvert derrière (il la remettait en pause), sauf question.
                relancer = awake && (voice?.sortieExterne() != true || reply.trimEnd().endsWith("?")) &&
                    (!fr.dd.jarvis.device.LectureGarantie.recente(30_000) || reply.trimEnd().endsWith("?"))
                // Échange abandonné entre-temps (déverrouillage prioritaire) : ne pas libérer le busy du déverrouillage.
                if (gen != generation) {
                    flux?.arreter(sansSuite = true)
                } else {
                    busy = false
                    val f = flux
                    if (f == null || f.terminee) {
                        // Voix coupée pendant le traitement (pause de la voiture, autre son) : sa fin ne viendra jamais. Sans
                        // ça, la conversation restait « ouverte » et le détecteur « Jarvis » n'était plus jamais réarmé.
                        journal("réponse prête mais voix déjà coupée : retour à l'attente de « Jarvis »")
                        if (awake && relancer) ecouter() else goIdle()
                    } else f.finir(reply)
                }
            }
        }
    }

    /**
     * Commande de musique à la voix : exécutée tout de suite, sans IA, sans Hermès ni agent, et sans phrase parlée (un bip
     * suffit) — la musique ne se fait plus couper par la réponse de JARVIS. « Pause » : la musique mise en pause pour
     * l'écoute ne repart pas à la fin. Lecture / suivant / précédent : envoyés une fois le micro et la voix libérés.
     */
    private fun musique(cmd: String, a: fr.dd.jarvis.device.CommandeMedia.Action) {
        val app = application as JarvisApp
        val info = a == fr.dd.jarvis.device.CommandeMedia.Action.INFO
        fun noter(rep: String) {
            app.chatAjouter(ChatMsg(true, cmd)); app.chatAjouter(ChatMsg(false, rep))
            if (app.enVoiture) { CarBridge.ajouter(ChatMsg(true, cmd)); CarBridge.ajouter(ChatMsg(false, rep)) }
            fr.dd.jarvis.hermes.Routeur.derniere = fr.dd.jarvis.hermes.Routeur.Cible.JARVIS
        }
        when {
            info -> {
                busy = true
                val rep = fr.dd.jarvis.device.CommandeMedia.executer(this, a, app.enVoiture)
                noter(rep)
                voice?.speak(fr.dd.jarvis.voice.TexteParle.preparer(rep)) { busy = false; goIdle() } ?: run { busy = false; goIdle() }
            }
            a == fr.dd.jarvis.device.CommandeMedia.Action.PAUSE -> {
                JarvisNotificationListener.oublierPauseVoix()
                val rep = fr.dd.jarvis.device.CommandeMedia.executer(this, a, app.enVoiture)
                noter(rep); voice?.carillon(montant = false); goIdle()
            }
            else -> {
                voice?.carillon(montant = false); goIdle()
                // Après la fin de session (focus audio rendu, musique mise en pause pour l'écoute relancée) : la commande.
                main.postDelayed({ noter(fr.dd.jarvis.device.CommandeMedia.executer(this, a, app.enVoiture)) }, 850)
            }
        }
    }

    private fun notifier(cmd: String, reply: String) {
        val plain = reply.replace(Regex("[#*`]"), "").replace(Regex("\\[([^\\]]+)]\\([^)]*\\)"), "$1")
        val n = NotificationCompat.Builder(this, JarvisApp.CHANNEL_AGENTS).setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("« $cmd »").setContentText(plain.lineSequence().firstOrNull { it.isNotBlank() } ?: "")
            .setStyle(NotificationCompat.BigTextStyle().bigText(plain.take(3500))).setAutoCancel(true).build()
        runCatching { (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(4002, n) }
    }

    /** Déverrouillage à la voix : seulement si l'empreinte vocale reconnaît le propriétaire. */
    private fun deverrouillerALaVoix() {
        if (deverrouillage) return
        deverrouillage = true
        busy = true
        garderEveille(true)
        voice?.fermer()
        scope.launch {
            val app = application as JarvisApp
            val r = try {
                when {
                    !fr.dd.jarvis.securite.TelephoneSecurise.verrouille(app) -> {
                        fr.dd.jarvis.securite.Systemes.liste(app).filter { it.actif && it.modele == "telephone_securise" }
                            .forEach { fr.dd.jarvis.securite.Systemes.sauver(app, it.copy(actif = false)) }
                        "Le téléphone est déjà déverrouillé."
                    }
                    !fr.dd.jarvis.voice.EmpreinteVocale.prete(app) -> {
                        fr.dd.jarvis.securite.TelephoneSecurise.afficherDeverrouillage(app)
                        "Je n'ai pas encore ton empreinte vocale : j'affiche le déverrouillage. Enregistre ta voix dans Réglages, Sécurité, Empreinte vocale."
                    }
                    verifierMaVoix() -> fr.dd.jarvis.securite.TelephoneSecurise.deverrouiller(app).also {
                        if (!fr.dd.jarvis.securite.TelephoneSecurise.verrouille(app)) fr.dd.jarvis.securite.Systemes.liste(app)
                            .filter { it.actif && it.modele == "telephone_securise" }.forEach { fr.dd.jarvis.securite.Systemes.sauver(app, it.copy(actif = false)) }
                    }
                    else -> ""   // voix non reconnue : verifierMaVoix l'a déjà dit
                }
            } catch (e: Throwable) { "Déverrouillage impossible : ${e.message ?: e.javaClass.simpleName}" }
            if (r.isNotBlank()) dire(r)
            withContext(Dispatchers.Main) { deverrouillage = false; busy = false; garderEveille(false); goIdle() }
        }
    }

    /** Dit [texte] et attend la fin de la phrase. */
    private suspend fun dire(texte: String) {
        val fin = CompletableDeferred<Unit>()
        withContext(Dispatchers.Main) { voice?.speak(texte) { fin.complete(Unit) } ?: fin.complete(Unit) }
        withTimeoutOrNull(20_000) { fin.await() }
    }

    /** Empreinte vocale : fait dire une phrase et vérifie que c'est bien la voix du propriétaire. */
    private suspend fun verifierMaVoix(): Boolean {
        dire("Pour confirmer, dis : ${fr.dd.jarvis.voice.EmpreinteVocale.PHRASE_VERIF}.")
        var r = fr.dd.jarvis.voice.EmpreinteVocale.verifier(app)
        runCatching { fr.dd.jarvis.voice.JournalVoix.noter("déverrouillage", "empreinte vocale : ${r.message} (score ${"%.2f".format(r.score)}, seuil ${"%.2f".format(r.seuil)})") }
        // Juste sous le seuil (voix fatiguée, bruit, phrase coupée) : un 2e essai, une seule fois — pas plus, par sécurité.
        if (!r.ok && r.score > 0f && r.score >= r.seuil - 0.08f) {
            dire("Presque. Redis : ${fr.dd.jarvis.voice.EmpreinteVocale.PHRASE_VERIF}.")
            r = fr.dd.jarvis.voice.EmpreinteVocale.verifier(app)
            runCatching { fr.dd.jarvis.voice.JournalVoix.noter("déverrouillage", "empreinte vocale (2e essai) : ${r.message} (score ${"%.2f".format(r.score)}, seuil ${"%.2f".format(r.seuil)})") }
        }
        dire(if (r.ok) "Voix reconnue." else "Je ne reconnais pas ta voix (${r.message}) : action annulée. Déverrouille le téléphone pour la faire.")
        return r.ok
    }

    /** Question de la confirmation vocale en cours (pour « toujours »). */
    private var confirmQuestion = ""

    private suspend fun voiceConfirm(question: String): Boolean {
        // Journal : quelle action a demandé « oui ou non » (pour retrouver celles qui ne devraient pas le demander).
        val outil = kotlin.coroutines.coroutineContext[fr.dd.jarvis.device.Autorisations.OutilEnCours]?.nom
        journal("confirmation demandée" + (outil?.let { " par l'outil $it" } ?: "") + " : " + question.replace('\n', ' ').take(160))
        val d = CompletableDeferred<Boolean>()
        confirm = d
        confirmQuestion = question
        val toujours = fr.dd.jarvis.device.Autorisations.clePour(question) != null || fr.dd.jarvis.device.Autorisations.commandePossible(question)
        withContext(Dispatchers.Main) { voice?.speak(question.take(300) + (if (toujours) " Dis oui, non, ou toujours." else " Dis oui ou non.")) { ecouter(8000, relance = false) } }
        val r = withTimeoutOrNull(25_000) { d.await() } ?: false
        confirm = null
        confirmQuestion = ""
        return r
    }

    // ------------------------------------------------------------------ surveillance du micro

    private var micCoupe = 0

    /**
     * Android peut « faire taire » le micro d'une appli en arrière-plan (le service tourne mais n'entend plus rien).
     * Si cela dure, on prévient avec une notification qui relance l'écoute d'un toucher.
     */
    private val surveillance = object : Runnable {
        override fun run() {
            if (!running) return
            if (Build.VERSION.SDK_INT >= 29 && !awake && !busy && vosk != null) {
                val am = getSystemService(AUDIO_SERVICE) as AudioManager
                val silencieux = runCatching { am.activeRecordingConfigurations.any { it.isClientSilenced } }.getOrDefault(false)
                val appel = am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_IN_COMMUNICATION
                micCoupe = if (silencieux && !appel) micCoupe + 1 else 0
                if (micCoupe == 4) notifierReprise(this@JarvisService, "Android a coupé le micro de JARVIS en arrière-plan : le mot « Jarvis » n'est plus entendu. Touche ici pour relancer l'écoute.")
            }
            main.postDelayed(this, 30_000)
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(surveillanceConversation)
        running = false
        if (actuel === this) actuel = null
        runCatching { fr.dd.jarvis.device.ReseauHistorique.arreter(application as fr.dd.jarvis.JarvisApp) }
        main.removeCallbacks(surveillance)
        main.removeCallbacks(relance)
        scope.cancel()
        vosk?.release(); vosk = null
        voice?.release(); voice = null
        runCatching { wake?.release() }
        super.onDestroy()
    }
}
