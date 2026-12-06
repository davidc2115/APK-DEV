package fr.dd.jarvis.device

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import java.lang.ref.WeakReference

/**
 * Un rappel qui SONNE COMME UNE ALARME : son d'alarme en boucle (canal « alarme » d'Android : il sonne aussi en mode
 * vibreur ou silencieux, au volume des alarmes, comme le réveil), vibration, écran plein au-dessus du verrouillage, jusqu'à
 * « ✅ Fait », « ⏰ Dans 10 min » ou « 🔕 Arrêter » — 3 minutes au plus, puis le rappel reste en notification.
 * Service au premier plan : la sonnerie ne s'arrête pas si Android ferme JARVIS entre-temps.
 */
class SonnerieRappel : Service() {
    companion object {
        private const val CANAL = "rappels_alarme_v1"
        private const val NOTIF = 7790
        private const val ACT_DEMARRER = "fr.dd.jarvis.RAPPEL_ALARME"
        private const val ACT_ARRETER = "fr.dd.jarvis.RAPPEL_ALARME_STOP"
        /** Au-delà, la sonnerie s'arrête d'elle-même (comme un réveil) et le rappel reste en notification. */
        const val DUREE_MAX_MS = 3 * 60_000L

        @Volatile var rappelEnCours: Int? = null
            private set
        @Volatile var texteEnCours: String = ""
            private set

        fun demarrer(c: Context, id: Int, texte: String) {
            val i = Intent(c, SonnerieRappel::class.java).setAction(ACT_DEMARRER).putExtra("id", id).putExtra("texte", texte)
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i) else c.startService(i)
        }

        /** Arrête la sonnerie (du rappel [id] seulement s'il est donné). */
        fun arreter(c: Context, id: Int? = null) {
            if (id != null && rappelEnCours != null && rappelEnCours != id) return
            if (rappelEnCours == null) return
            runCatching { c.startService(Intent(c, SonnerieRappel::class.java).setAction(ACT_ARRETER)) }
        }

        internal fun canal(c: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            // Le son est joué par le service (canal alarme) : la notification elle-même reste muette.
            c.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CANAL, "Rappels — comme une alarme", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Rappel qui sonne en boucle comme le réveil, jusqu'à « Fait » ou « Dans 10 min »."
                    setSound(null, null); enableVibration(false)
                    lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                })
        }

        /** Android autorise-t-il l'écran plein au-dessus du verrouillage (Android 14 et plus le demande) ? */
        fun ecranPleinAutorise(c: Context): Boolean =
            Build.VERSION.SDK_INT < 34 || c.getSystemService(NotificationManager::class.java).canUseFullScreenIntent()
    }

    private var lecteur: MediaPlayer? = null
    private val main = Handler(Looper.getMainLooper())
    private val finAuto = Runnable { finir(sansReponse = true) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACT_DEMARRER -> {
                val id = intent.getIntExtra("id", 0)
                val texte = intent.getStringExtra("texte").orEmpty()
                arreterSon()
                rappelEnCours = id; texteEnCours = texte
                canal(this)
                val n = notification(id, texte)
                if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                else startForeground(NOTIF, n)
                sonner()
                main.removeCallbacks(finAuto)
                main.postDelayed(finAuto, DUREE_MAX_MS)
            }
            else -> finir(sansReponse = false)
        }
        return START_NOT_STICKY
    }

    private fun pi(action: String, id: Int, code: Int): PendingIntent = PendingIntent.getBroadcast(this, 881_000 + id * 3 + code,
        Intent(this, RappelReceiver::class.java).setAction(action).putExtra("id", id), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun notification(id: Int, texte: String): android.app.Notification {
        val plein = PendingIntent.getActivity(this, 882_000 + id, Intent(this, RappelAlarmeActivity::class.java)
            .putExtra("id", id).putExtra("texte", texte).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 883_000 + id, Intent(this, SonnerieRappel::class.java).setAction(ACT_ARRETER),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CANAL)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm).setContentTitle("⏰ Rappel").setContentText(texte)
            .setStyle(NotificationCompat.BigTextStyle().bigText(texte))
            .setPriority(NotificationCompat.PRIORITY_MAX).setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC).setOngoing(true).setAutoCancel(false)
            .setFullScreenIntent(plein, true).setContentIntent(plein)
            .addAction(0, "✅ Fait", pi(Rappels.ACT_FAIT, id, 1)).addAction(0, "⏰ Dans 10 min", pi(Rappels.ACT_PLUS_TARD, id, 2))
            .addAction(0, "🔕 Arrêter", stop)
            .build()
    }

    /** Son d'alarme en boucle (la sonnerie choisie pour les rappels, sinon celle du réveil) et vibration répétée. */
    private fun sonner() {
        val uri = Rappels.sonnerieChoisie(this) ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE) ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        lecteur = runCatching {
            MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                setDataSource(this@SonnerieRappel, uri)
                isLooping = true
                prepare(); start()
            }
        }.getOrNull()
        runCatching { vibreur()?.vibrate(android.os.VibrationEffect.createWaveform(longArrayOf(0, 700, 500), 0),
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()) }
    }

    private fun vibreur(): android.os.Vibrator? =
        if (Build.VERSION.SDK_INT >= 31) getSystemService(android.os.VibratorManager::class.java)?.defaultVibrator
        else @Suppress("DEPRECATION") getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator

    private fun arreterSon() {
        lecteur?.let { runCatching { it.stop() }; runCatching { it.release() } }
        lecteur = null
        runCatching { vibreur()?.cancel() }
    }

    private fun finir(sansReponse: Boolean) {
        main.removeCallbacks(finAuto)
        arreterSon()
        val id = rappelEnCours
        val texte = texteEnCours
        rappelEnCours = null; texteEnCours = ""
        RappelAlarmeActivity.fermer()
        runCatching { if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true) }
        // Personne n'a répondu : le rappel reste en notification (Fait / Dans 10 min), sans sonner.
        if (sansReponse && id != null) runCatching { Rappels.notifierSansSon(this, id, texte, "⏰ Rappel (sans réponse)") }
        stopSelf()
    }

    override fun onDestroy() {
        main.removeCallbacks(finAuto)
        arreterSon()
        super.onDestroy()
    }
}

/** Écran plein du rappel qui sonne, au-dessus du verrouillage : le texte et trois gros boutons. */
class RappelAlarmeActivity : ComponentActivity() {
    companion object {
        @Volatile private var courante: WeakReference<Activity>? = null
        fun fermer() { courante?.get()?.let { a -> a.runOnUiThread { a.finish() } } }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        courante = WeakReference(this)
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        else @Suppress("DEPRECATION") window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val id = intent.getIntExtra("id", SonnerieRappel.rappelEnCours ?: 0)
        val texte = intent.getStringExtra("texte").orEmpty().ifBlank { SonnerieRappel.texteEnCours }
        val heure = java.time.LocalTime.now().let { "%d:%02d".format(it.hour, it.minute) }
        setContent {
            Column(Modifier.fillMaxSize().background(Color(0xFF061526)).padding(28.dp),
                verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                Text("⏰", fontSize = 64.sp)
                Text(heure, color = Color(0xFF7FE7FF), fontSize = 44.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text("RAPPEL", color = Color(0xFF7FE7FF), fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(18.dp))
                Text(texte, color = Color.White, fontSize = 24.sp, textAlign = TextAlign.Center)
                Spacer(Modifier.height(40.dp))
                Button({ envoyer(Rappels.ACT_FAIT, id) }, Modifier.fillMaxWidth().height(64.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1F8F5A))) { Text("✅ Fait", fontSize = 20.sp) }
                Spacer(Modifier.height(14.dp))
                Button({ envoyer(Rappels.ACT_PLUS_TARD, id) }, Modifier.fillMaxWidth().height(64.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1C5F9E))) { Text("⏰ Dans 10 min", fontSize = 20.sp) }
                Spacer(Modifier.height(14.dp))
                Button({ SonnerieRappel.arreter(this@RappelAlarmeActivity); finish() }, Modifier.fillMaxWidth().height(56.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF3A3F4A))) { Text("🔕 Arrêter la sonnerie", fontSize = 17.sp) }
            }
        }
    }

    private fun envoyer(action: String, id: Int) {
        sendBroadcast(Intent(this, RappelReceiver::class.java).setAction(action).putExtra("id", id))
        finish()
    }

    override fun onDestroy() {
        if (courante?.get() === this) courante = null
        super.onDestroy()
    }
}
