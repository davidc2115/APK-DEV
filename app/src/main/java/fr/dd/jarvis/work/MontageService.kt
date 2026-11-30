package fr.dd.jarvis.work

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Service au premier plan pendant un montage vidéo : le téléphone (HyperOS, économie de batterie) ne peut plus geler ni
 * tuer JARVIS au milieu d'un montage de 10 à 30 min, et la notification de progression reste affichée jusqu'à la fin
 * (étape, barre, temps écoulé). Démarré au lancement du montage, arrêté quand la file est vide.
 */
class MontageService : Service() {
    companion object {
        const val NOTIF = 7310
        @Volatile var titre = "🎬 Montage vidéo en cours"
        @Volatile var texte = "✍️ Préparation…"
        @Volatile var debut = 0L
        @Volatile var actif = false
            private set

        /** Démarre le service ; false si Android le refuse (JARVIS en arrière-plan) : simple notification alors. */
        fun demarrer(ctx: Context): Boolean {
            // Déjà au premier plan : rien à relancer (un second démarrage depuis l'arrière-plan pourrait être refusé).
            if (actif) return true
            return runCatching {
                ContextCompat.startForegroundService(ctx, Intent(ctx, MontageService::class.java))
                true
            }.getOrDefault(false)
        }

        fun arreter(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, MontageService::class.java)) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = SuiviTaches.notificationEnCours(this, NOTIF, titre, texte, debut = debut)
        val ok = runCatching {
            ServiceCompat.startForeground(this, NOTIF, n, if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
        }.isSuccess
        actif = ok
        if (!ok) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        actif = false
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }
}
