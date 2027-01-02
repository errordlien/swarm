package app.swarm.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import app.swarm.BuildConfig
import app.swarm.core.Push
import app.swarm.ui.Waking
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage
import org.unifiedpush.android.connector.data.ResolvedDistributor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * How the server that does the work wakes this phone: through Google, or an app
 * like ntfy that the person picks (UnifiedPush). Either is only told that there's
 * something. What it is, [NewsJob] then asks the server itself.
 *
 * Google is asked with the Firebase project Nectar has, as Honeycomb's push
 * gateway already has the key for that one.
 */
class Pushes(private val app: SwarmApplication, private val scope: CoroutineScope) {
    private val words = MutableStateFlow("")

    /** Sees to it for as long as there's a server that can wake this phone. */
    fun start() {
        scope.launch {
            app.swarm.state.map { s -> if (s.loaded && s.settings.notify && s.home?.tells == true) s.settings.unifiedPush else null }.distinctUntilChanged().collectLatest { other ->
                if (other != null) connect(other) else words.value = "Only while Swarm is open or looking around. Once your server does the work, it can wake this phone."
            }
        }
    }

    private suspend fun connect(other: Boolean) {
        if (!other && google()) {
            runCatching { if (UnifiedPush.getAckDistributor(app) != null) UnifiedPush.unregister(app) }
            return try {
                FirebaseMessaging.getInstance().isAutoInitEnabled = true
                known(token())
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                words.value = "Google didn't answer, so it can't wake this phone yet. Swarm tries again when it's opened."
            }
        }
        if (google()) FirebaseMessaging.getInstance().isAutoInitEnabled = false
        val saved = UnifiedPush.getAckDistributor(app) ?: when (val found = UnifiedPush.resolveDefaultDistributor(app)) {
            is ResolvedDistributor.Found -> found.packageName.also { UnifiedPush.saveDistributor(app, it) }
            ResolvedDistributor.ToSelect -> null.also { words.value = "Several apps on this phone can do it. Pick one." }
            ResolvedDistributor.NoneAvailable -> null.also { words.value = if (other) "There's no app on this phone for it. Install one like ntfy, then pick it here." else "This phone doesn't have Google's services. Install an app like ntfy, then pick it here." }
        }
        if (saved != null) register()
    }

    private fun register() {
        words.value = "Waiting for ${name()}."
        UnifiedPush.register(app, messageForDistributor = "Swarm")
    }

    private fun name() = (UnifiedPush.getAckDistributor(app) ?: UnifiedPush.getSavedDistributor(app))?.let { id -> runCatching { app.packageManager.run { getApplicationLabel(getApplicationInfo(id, 0)).toString() } }.getOrDefault(id) } ?: "the push app"

    /** Google's name for this phone, now or after it changed. */
    fun known(token: String) {
        if (app.swarm.state.value.settings.unifiedPush) return
        app.swarm.setPush(Push(token, google = true))
        words.value = "Your server wakes this phone through Google, which only learns that there's something."
    }

    fun at(address: String) {
        app.swarm.setPush(Push(address, google = false))
        words.value = "Your server wakes this phone through ${name()}, which only learns that there's something."
    }

    fun failed(why: FailedReason) {
        words.value = when (why) {
            FailedReason.NETWORK -> "${name()} couldn't reach its server. Swarm tries again when it's opened."
            FailedReason.ACTION_REQUIRED -> "Open ${name()} and finish setting it up, then pick it again."
            else -> "${name()} said no. Pick another one."
        }
    }

    fun gone() {
        val push = app.swarm.state.value.settings.push ?: return
        if (push.google) return
        app.swarm.setPush(null)
        words.value = "${name()} stopped waking this phone. Pick it again, or another one."
    }

    /** Whether Google can wake this phone. Without its services it can't. */
    private fun google(): Boolean = ready && hasServices(app)

    /** What the screens show, and can change with [activity] in front. */
    fun on(activity: Activity): Waking = object : Waking {
        override val status: StateFlow<String> = words
        override val canGoogle get() = google()
        override fun useGoogle() = app.swarm.setUnifiedPush(false)
        override fun pickOther() {
            UnifiedPush.tryPickDistributor(activity) { picked ->
                if (!picked) { if (!app.swarm.state.value.settings.unifiedPush) return@tryPickDistributor; words.value = "No app was picked."; return@tryPickDistributor }
                app.swarm.setUnifiedPush(true)
                register()
            }
        }
        override suspend fun attempt(): String? {
            if (!NotificationManagerCompat.from(app).areNotificationsEnabled()) {
                activity.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName))
                return "Android doesn't let Swarm notify you. Turn that on first."
            }
            return app.swarm.tryPush()
        }
    }

    private suspend fun token(): String = suspendCancellableCoroutine { waiting ->
        FirebaseMessaging.getInstance().token.addOnCompleteListener { done ->
            val token = if (done.isSuccessful) done.result else null
            if (token != null) waiting.resume(token) else waiting.resumeWithException(done.exception ?: IllegalStateException("Google gave no token"))
        }
    }

    companion object {
        @Volatile private var ready = false

        /** Has to come before any of Firebase's own services start. */
        fun init(context: Context) {
            ready = runCatching {
                if (FirebaseApp.getApps(context).isEmpty()) FirebaseApp.initializeApp(
                    context,
                    FirebaseOptions.Builder().setApplicationId(BuildConfig.FCM_APP_ID).setApiKey(BuildConfig.FCM_API_KEY).setProjectId(BuildConfig.FCM_PROJECT_ID).setGcmSenderId(BuildConfig.FCM_SENDER_ID).build(),
                )
            }.isSuccess
        }

        private fun hasServices(context: Context) = try { context.packageManager.getApplicationInfo("com.google.android.gms", 0).enabled } catch (_: PackageManager.NameNotFoundException) { false }
    }
}

/** What Google passes on. */
class GooglePushes : FirebaseMessagingService() {
    private val app get() = application as SwarmApplication

    override fun onNewToken(token: String) = app.pushes.known(token)

    /** On a thread of its own, and Android keeps Swarm awake for some twenty seconds, which is mostly enough. */
    override fun onMessageReceived(message: RemoteMessage) {
        if ("swarm_wake" !in message.data) return
        if (runBlocking { withTimeoutOrNull(15_000) { NewsJob.fetch(app, tries = 2) } } != true) NewsJob.fetch(applicationContext)
    }
}

/** What the person's UnifiedPush app passes on. */
class OtherPushes : PushService() {
    private val pushes get() = (application as SwarmApplication).pushes

    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) = pushes.at(endpoint.url)
    override fun onMessage(message: PushMessage, instance: String) = NewsJob.fetch(applicationContext)
    override fun onRegistrationFailed(reason: FailedReason, instance: String) = pushes.failed(reason)
    override fun onUnregistered(instance: String) = pushes.gone()
}
