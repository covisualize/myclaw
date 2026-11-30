package ai.myclaw.android.auth

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import ai.myclaw.android.MainActivity

/**
 * Short-lived foreground service (`shortService` on Android 14+) that prevents Android's
 * Cached App Freezer from freezing `LoopbackOAuthServer` while the user signs in inside the
 * browser or switches to an authenticator/email app for a 2FA code.
 */
class OAuthKeepAliveService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }
        val providerLabel = intent?.getStringExtra(EXTRA_PROVIDER).orEmpty().ifBlank { "account" }
        ensureChannel()
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val pending = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle("MyClaw Sign-In Active")
            .setContentText("Waiting for $providerLabel browser sign-in callback…")
            .setContentIntent(pending)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE)
            } else {
                startForeground(NOTIF_ID, notification)
            }
        }.onFailure {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) {
        stopForegroundCompat()
        stopSelf()
    }

    private fun stopForegroundCompat() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    private fun ensureChannel() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "MyClaw Sign-In",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps local OAuth callback active while completing sign-in in your browser."
                setShowBadge(false)
            }
            mgr.createNotificationChannel(ch)
        }
    }

    companion object {
        private const val CHANNEL_ID = "myclaw_oauth_signin"
        private const val NOTIF_ID = 4401
        private const val ACTION_STOP = "ai.myclaw.android.action.STOP_OAUTH_KEEPALIVE"
        private const val EXTRA_PROVIDER = "provider"

        fun start(context: Context, providerLabel: String) {
            runCatching {
                val app = context.applicationContext
                val intent = Intent(app, OAuthKeepAliveService::class.java)
                    .putExtra(EXTRA_PROVIDER, providerLabel)
                ContextCompatHelper.start(app, intent)
            }
        }

        fun stop(context: Context) {
            runCatching {
                val app = context.applicationContext
                app.stopService(Intent(app, OAuthKeepAliveService::class.java))
            }
        }

        private object ContextCompatHelper {
            fun start(app: Context, intent: Intent) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    app.startForegroundService(intent)
                } else {
                    app.startService(intent)
                }
            }
        }
    }
}
