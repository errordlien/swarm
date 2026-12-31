package app.swarm.android

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import app.swarm.R
import app.swarm.core.News

/** Tells the person what a watch, a thread or a coordinator has to say. They stay until they're swiped away or the chat is opened. */
object Notices {
    /** The chat to open, in the intent of a notification. */
    const val CHAT = "chat"
    private const val ID = 2
    private const val REPORTS = "reports"
    private const val QUESTIONS = "questions"

    // Without permission Android drops it, which is what the person chose.
    @SuppressLint("MissingPermission", "NotificationPermission")
    fun show(context: Context, news: News) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(REPORTS, "Reports and answers", NotificationManager.IMPORTANCE_DEFAULT))
        manager.createNotificationChannel(NotificationChannel(QUESTIONS, "Needs your OK", NotificationManager.IMPORTANCE_HIGH))
        // The address only keeps one chat's intent apart from another's.
        val open = Intent(context, MainActivity::class.java).setAction("news").setData(Uri.fromParts("swarm-chat", news.chatId, null)).putExtra(CHAT, news.chatId)
        val notice = NotificationCompat.Builder(context, if (news.kind == News.Kind.QUESTION) QUESTIONS else REPORTS)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(news.title)
            .setContentText(news.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(news.text))
            .setContentIntent(PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setAutoCancel(true)
            .setSilent(news.silent)
            .build()
        manager.notify(news.chatId, ID, notice)
    }

    fun clear(context: Context, chatId: String) = context.getSystemService(NotificationManager::class.java).cancel(chatId, ID)
}
