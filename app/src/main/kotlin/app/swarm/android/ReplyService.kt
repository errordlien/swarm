package app.swarm.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.swarm.R

/** Runs only while a reply is arriving or the person is signing in to something in their browser, or an update is downloading, so Android doesn't freeze Swarm when the person switches apps. */
class ReplyService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always first: Android closes an app that starts this and doesn't show it.
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        runCatching { ServiceCompat.startForeground(this, 1, notification(), type) }.onFailure { Log.w("Swarm", "No background time", it) }
        if (!wanted) stopSelf()
        return START_NOT_STICKY
    }

    /** Android 15 gives this kind of work six hours a day. */
    override fun onTimeout(startId: Int, fgsType: Int) = stopSelf()

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Replies in progress", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Swarm is working")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "replies"

        @Volatile private var wanted = false

        fun set(context: Context, replying: Boolean) {
            val was = wanted
            wanted = replying
            val intent = Intent(context, ReplyService::class.java)
            // Refused if Swarm is already in the background; the reply then carries on for as long as Android allows.
            if (replying) runCatching { ContextCompat.startForegroundService(context, intent) }.onFailure { Log.w("Swarm", "No background time", it) }
            else if (was) stop(context, intent)
        }

        private fun stop(context: Context, intent: Intent) {
            // Stopping a service that hasn't shown its notification yet crashes
            // the app, so let onStartCommand do that part and stop itself.
            runCatching { context.startService(intent) }.onFailure { context.stopService(intent) }
        }
    }
}
