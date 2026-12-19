package app.omaccess

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * a save keeps going if you leave the app: Android freezes apps in the background within seconds, so while files are
 * saving the app holds a foreground service (the "saving photos" notification). it does no work itself; the camera
 * thread does. it stops the moment the save ends.
 */
class KeepAlive : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        runCatching { startForeground(ID, note(this, "saving photos", -1f), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) }
        return START_NOT_STICKY
    }

    companion object {
        private const val ID = 1
        private const val CHANNEL = "save"
        private var lastNote = 0L

        fun start(ctx: Context) {
            runCatching { ctx.startForegroundService(Intent(ctx, KeepAlive::class.java)) }
        }

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, KeepAlive::class.java)) }
        }

        /** the notification's line, at most once a second */
        fun update(ctx: Context, text: String, progress: Float) {
            val now = System.currentTimeMillis()
            if (now - lastNote < 1000) return
            lastNote = now
            if (!allowed(ctx)) return
            runCatching { ctx.getSystemService(NotificationManager::class.java).notify(ID, note(ctx, text, progress)) }
        }

        /** Android 13+ shows the app's notifications only once the user has said yes */
        fun allowed(ctx: Context) = Build.VERSION.SDK_INT < 33 ||
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

        private fun note(ctx: Context, text: String, progress: Float): Notification {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "saving photos", NotificationManager.IMPORTANCE_LOW))
            }
            val open = PendingIntent.getActivity(
                ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE,
            )
            return Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_note)
                .setContentTitle("OM - ACCESS")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .apply { if (progress >= 0) setProgress(1000, (progress * 1000).toInt(), false) }
                .build()
        }
    }
}
