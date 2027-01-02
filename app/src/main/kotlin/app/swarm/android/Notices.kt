package app.swarm.android

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.core.app.NotificationCompat
import app.swarm.R
import app.swarm.core.News

/**
 * Tells the person what there is to tell. Every notification is its own, and
 * stays until it's swiped away, its chat is opened, or its question is settled.
 */
object Notices {
    /** The chat to open, in the intent of a notification. */
    const val CHAT = "chat"
    private const val QUESTION = "question"
    private const val ID = 2

    private enum class Kind(val id: String, val title: String, val loud: Boolean, val hidden: String) {
        ANSWERS("answers", "Answers", false, "There's an answer for you"),
        THREADS("threads", "Finished threads", false, "A thread has finished"),
        REPORTS("reports", "Reports from watches and tasks", false, "There's a report for you"),
        QUESTIONS("questions", "Needs your OK", true, "Something needs your OK"),
        PROBLEMS("problems", "Problems", false, "Something didn't work"),
    }

    private val News.Kind.channel get() = when (this) {
        News.Kind.REPLY -> Kind.ANSWERS
        News.Kind.THREAD -> Kind.THREADS
        News.Kind.REPORT -> Kind.REPORTS
        News.Kind.QUESTION -> Kind.QUESTIONS
        News.Kind.PROBLEM -> Kind.PROBLEMS
    }

    private fun manager(context: Context) = context.getSystemService(NotificationManager::class.java).also { m ->
        m.createNotificationChannels(Kind.entries.map { NotificationChannel(it.id, it.title, if (it.loud) NotificationManager.IMPORTANCE_HIGH else NotificationManager.IMPORTANCE_DEFAULT) })
    }

    // Without permission Android drops it, which is what the person chose.
    @SuppressLint("MissingPermission", "NotificationPermission")
    fun show(context: Context, news: News) {
        val kind = news.kind.channel
        val question = news.question
        val text = question?.about?.ifEmpty { null }?.joinToString("\n") ?: news.text
        val open = Intent(context, MainActivity::class.java).setAction("news").setData(address(news.id))
        if (news.chatId.isNotEmpty()) open.putExtra(CHAT, news.chatId)
        fun builder() = NotificationCompat.Builder(context, kind.id)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setAutoCancel(true)
            .setSilent(news.silent)
        val notice = builder()
            .setContentTitle(news.title)
            .setContentText(news.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .addExtras(Bundle().apply { putString(CHAT, news.chatId); if (question != null) putLong(QUESTION, news.id) })
            // Where the person hides what's private on a locked screen, this is there instead.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(builder().setContentTitle("Swarm").setContentText(kind.hidden).build())
        // Only for what it shows in full.
        if (question != null && question.about.isNotEmpty()) {
            notice.addAction(NotificationCompat.Action.Builder(null, "Allow", answer(context, news.id, true)).setAuthenticationRequired(true).build())
            notice.addAction(NotificationCompat.Action.Builder(null, "Don't allow", answer(context, news.id, false)).build())
        }
        manager(context).notify(news.id.toString(), ID, notice.build())
    }

    /** Something about notifications themselves, like an answer that didn't get through. */
    fun say(context: Context, title: String, text: String) = show(context, News(News.Kind.PROBLEM, "", title, text, silent = false, id = System.currentTimeMillis()))

    private fun address(news: Long) = Uri.fromParts("swarm-news", news.toString(), null)

    private fun answer(context: Context, news: Long, yes: Boolean) = PendingIntent.getBroadcast(
        context, 0, Intent(context, NewsAnswer::class.java).setAction(if (yes) NewsAnswer.YES else NewsAnswer.NO).setData(address(news)),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun cancel(context: Context, which: (Notification) -> Boolean) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.activeNotifications.filter { it.id == ID && which(it.notification) }.forEach { manager.cancel(it.tag, it.id) }
    }

    /** What's about a chat that's on screen now. */
    fun clear(context: Context, chatId: String) = cancel(context) { it.extras.getString(CHAT) == chatId }

    /** Questions that aren't [open] any more: they were answered elsewhere, or are over. */
    fun settle(context: Context, open: Set<Long>) = cancel(context) { it.extras.containsKey(QUESTION) && it.extras.getLong(QUESTION) !in open }

    fun settled(context: Context, news: Long) = cancel(context) { it.extras.getLong(QUESTION) == news }
}

/** A button on a question was pressed. */
class NewsAnswer : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val news = intent.data?.schemeSpecificPart?.toLongOrNull() ?: return
        val yes = when (intent.action) { YES -> true; NO -> false; else -> return }
        // Android 12 and newer see to this themselves.
        if (yes && context.getSystemService(KeyguardManager::class.java).isDeviceLocked) {
            Toast.makeText(context, "Unlock your phone first, then press Allow.", Toast.LENGTH_LONG).show()
            return
        }
        Notices.settled(context, news)
        NewsJob.answer(context, news, yes)
    }

    companion object {
        const val YES = "yes"
        const val NO = "no"
    }
}
