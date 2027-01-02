package app.swarm.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/*
 * Waking phones. An app that's closed hears nothing from the server, so when
 * there's news the server has Google, or the person's own UnifiedPush server,
 * wake it. What goes that way says only that there is something: the phone then
 * asks the server itself, over the encrypted line between the two. So whoever
 * passes it on learns when there's news, and nothing of what it is.
 */

/** Where a phone can be woken. */
@Serializable
data class Push(
    /** Google's name for the app on that phone, or the address a UnifiedPush server gave it. */
    val key: String,
    /** Through Google, rather than UnifiedPush. */
    val google: Boolean,
)

/** Wakes the phones of the person whose server this is. */
internal class Phones(
    private val scope: CoroutineScope,
    /** Passes on to Google what Nectar's pushes are passed on by. Null where there's none. */
    private val gateway: String?,
    /** The phones there are now, by device. */
    private val phones: () -> Map<String, Push>,
    /** This one isn't there any more. */
    private val forget: (String, Push) -> Unit,
    /** Shorter in tests. */
    private val second: Long = 1_000,
) {
    private val http by lazy { baseHttp.newBuilder().callTimeout(30, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build() }
    /** Up to when each phone has heard the news, by itself or over its open line. */
    private val heard = ConcurrentHashMap<String, Long>()
    private val wanted = HashMap<String, Long>()
    private val waking = HashSet<String>()

    /** Whether someone who counts on a phone for news is likely to get it there. */
    @Volatile var reached = false
        private set

    fun heard(device: String, upTo: Long) { heard.merge(device, upTo, ::maxOf); if (device in phones()) reached = true }

    /** Makes sure every phone this is for hears of it. One whose app is open says so by itself. */
    fun wake(news: News) = phones().keys.filter { news.by == null || news.by == it }.forEach { device ->
        synchronized(waking) {
            wanted[device] = news.id
            if (waking.add(device)) scope.launch { run(device) }
        }
    }

    private suspend fun run(device: String) {
        var tries = 0
        try {
            while (true) {
                // Time for an open app to say that it knows, and for more news to come, which then goes along.
                delay(HEARS * second)
                val want = synchronized(waking) { wanted[device] } ?: return
                val push = phones()[device]
                val done = push == null || (heard[device] ?: 0) >= want || when (send(push)) {
                    null -> { reached = true; true }
                    GONE -> { forget(device, push); reached = phones().isNotEmpty() && reached; true }
                    else -> { reached = false; ++tries > PAUSES.size }
                }
                if (done) tries = 0 else delay(PAUSES[tries - 1] * second)
                synchronized(waking) { if (done && wanted[device] == want) { waking -= device; return } }
            }
        } finally {
            synchronized(waking) { waking -= device }
        }
    }

    /** Wakes one phone now, and says what went wrong, or null. */
    suspend fun send(push: Push): String? {
        val to = if (push.google) gateway ?: return "This server can't wake phones through Google." else push.key
        // The address came from a phone, so it can only be one on the internet.
        if (to.toHttpUrlOrNull() == null || (!push.google && !to.startsWith("https://"))) return "That phone's push address isn't valid."
        val body = (if (push.google) notice(push.key) else WAKE).toString().toRequestBody(JSON)
        val request = try {
            request(to, null).post(body).apply { if (!push.google) { header("TTL", "86400"); header("Urgency", "high") } }.build()
        } catch (e: ChatException) { return e.message }
        return try {
            http.fetch(request, "The push service") { answer ->
                val text = answer.source(MAX_ANSWER).readUtf8()
                when {
                    !push.google && answer.code in setOf(404, 410) -> GONE
                    answer.code == 404 -> "Notifications through Google aren't turned on in Honeycomb. Whoever runs the server can do that on its Push page."
                    !answer.isSuccessful -> "The push service said no (${answer.code}). ${((parse(text) as? JsonObject)?.text("error") ?: "").take(200)}".trim()
                    push.google && ((parse(text) as? JsonObject)?.get("rejected") as? JsonArray).orEmpty().any { (it as? JsonPrimitive)?.content == push.key } -> GONE
                    else -> null
                }
            }
        } catch (e: ChatException) { e.message ?: "The push service didn't answer." }
    }

    companion object {
        /** Nectar's, as that's the one Honeycomb's gateway knows Google's key for. */
        private const val APP = "app.nectar.android.fcm"
        const val GONE = "Google or the push service doesn't know this phone any more. Open Swarm on it again."
        private const val MAX_ANSWER = 64 * 1024L
        private const val HEARS = 3L
        private val PAUSES = listOf(5L, 30L, 120L, 600L)
        private val JSON = "application/json".toMediaType()
        /** The gateway throws away what seems to be about nothing, so there's a room, which isn't one. */
        private val WAKE = buildJsonObject { put("swarm_wake", "1"); put("room_id", "!swarm") }

        fun notice(key: String): JsonObject = buildJsonObject {
            putJsonObject("notification") {
                put("prio", "high")
                putJsonArray("devices") {
                    addJsonObject {
                        put("app_id", APP)
                        put("pushkey", key)
                        putJsonObject("data") { put("format", "event_id_only"); put("default_payload", WAKE) }
                    }
                }
            }
        }
    }
}
