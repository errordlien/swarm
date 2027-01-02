package app.swarm.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.addJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Where Nectar on one of the person's phones gets its pushes.
 *
 * Homeservers push for messages in chats, and never for requests to be
 * verified. A phone where Nectar is closed wouldn't hear of one until it's
 * opened. So whoever asks also pushes there, as the homeserver would for a
 * message. It only says to look for a request: Nectar shows what it then finds.
 *
 * Nectar does the same, and reads it: see its PhoneWaker and PushPayload.
 */
internal class NectarPhone(val gateway: String, private val app: String, private val key: String, private val extra: JsonObject) {
    val push: JsonObject get() = buildJsonObject {
        putJsonObject("notification") {
            put("prio", "high")
            putJsonArray("devices") {
                addJsonObject {
                    put("app_id", app)
                    put("pushkey", key)
                    putJsonObject("data") {
                        put("format", "event_id_only")
                        put("default_payload", JsonObject(extra + mapOf(WAKE to JsonPrimitive("verify"), "room_id" to JsonPrimitive(NO_ROOM))))
                    }
                }
            }
        }
    }

    /** A gateway answers with the keys it doesn't know any more. */
    fun reached(answer: JsonObject?): Boolean = (answer?.get("rejected") as? JsonArray).orEmpty().none { (it as? JsonPrimitive)?.content == key }

    companion object {
        private val APPS = setOf("app.nectar.android", "app.nectar.android.fcm")
        private const val WAKE = "nectar_wake"
        /** The gateway to Google, Sygnal, throws away what has no room, event or count. Nectar looks at [WAKE] first. */
        private const val NO_ROOM = "!verify"

        /** The phones in a homeserver's list of who gets pushes. */
        fun among(pushers: JsonObject?): List<NectarPhone> = (pushers?.get("pushers") as? JsonArray).orEmpty().mapNotNull { one ->
            val pusher = one as? JsonObject ?: return@mapNotNull null
            val data = pusher["data"] as? JsonObject
            NectarPhone(
                data?.text("url")?.takeIf { it.toHttpUrlOrNull() != null && !isExposed(it) } ?: return@mapNotNull null,
                pusher.text("app_id")?.takeIf { it in APPS } ?: return@mapNotNull null,
                pusher.text("pushkey") ?: return@mapNotNull null,
                data?.get("default_payload") as? JsonObject ?: JsonObject(emptyMap()),
            )
        }
    }
}
