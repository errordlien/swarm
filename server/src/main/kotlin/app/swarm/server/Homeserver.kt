package app.swarm.server

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Synapse turned something down. */
class RefusedException(val code: String?, message: String) : IOException(message)

/** The assistant's own account on the homeserver, as an application service. */
class Homeserver(private val config: Config) {
    // Synapse is a neighbour on a private network, so this doesn't need what other connections do.
    private val http = OkHttpClient.Builder().followRedirects(false).readTimeout(60, TimeUnit.SECONDS).build()

    private fun at(vararg path: String): HttpUrl.Builder = config.synapse.newBuilder().encodedPath("/_matrix/client/v3").apply { path.forEach(::addPathSegment) }

    private suspend fun ask(method: String, url: HttpUrl, body: RequestBody? = null): JsonObject = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).header("Authorization", "Bearer ${config.asToken}").method(method, body).build()
        http.newCall(request).execute().use { response ->
            val answer = parseObject(response.peekBody(4L * 1024 * 1024).string())
            if (!response.isSuccessful) throw RefusedException(answer?.text("errcode"), "Synapse answered ${response.code} to $method ${url.encodedPath}: ${answer?.text("error").orEmpty().take(300)}")
            answer ?: JsonObject(emptyMap())
        }
    }

    private suspend fun ask(method: String, url: HttpUrl, body: JsonObject) = ask(method, url, body.toString().toRequestBody(JSON))

    /** Makes the account if it isn't there, and gives it a name and picture. */
    suspend fun register(name: String, picture: ByteArray) {
        try {
            ask("POST", at("register").build(), buildJsonObject { put("type", "m.login.application_service"); put("username", config.bot); put("inhibit_login", true) })
        } catch (e: RefusedException) {
            if (e.code != "M_USER_IN_USE") throw e
        }
        val profile = try { ask("GET", at("profile", config.botId).build()) } catch (e: RefusedException) { JsonObject(emptyMap()) }
        // Only where there's none, so a server's owner can change them.
        if (profile.text("displayname").let { it == null || it == config.bot }) ask("PUT", at("profile", config.botId, "displayname").build(), buildJsonObject { put("displayname", name) })
        if (profile.text("avatar_url").isNullOrEmpty()) {
            val media = upload("swarm.png", "image/png", picture)
            ask("PUT", at("profile", config.botId, "avatar_url").build(), buildJsonObject { put("avatar_url", media) })
        }
    }

    private suspend fun upload(name: String, mime: String, bytes: ByteArray): String =
        ask("POST", config.synapse.newBuilder().encodedPath("/_matrix/media/v3/upload").addQueryParameter("filename", name).build(), bytes.toRequestBody(mime.toMediaType())).text("content_uri")
            ?: throw IOException("Synapse didn't say where it put the file.")

    /** Starts a private chat with [user], that can't leave this server. */
    suspend fun createRoom(user: String): String = ask("POST", at("createRoom").build(), buildJsonObject {
        put("preset", "private_chat")
        put("is_direct", true)
        putJsonArray("invite") { add(JsonPrimitive(user)) }
        putJsonObject("creation_content") { put("m.federate", false) }
    }).text("room_id") ?: throw IOException("Synapse didn't say which room it made.")

    suspend fun join(room: String) { ask("POST", at("rooms", room, "join").build(), JsonObject(emptyMap())) }

    suspend fun leave(room: String) { ask("POST", at("rooms", room, "leave").build(), JsonObject(emptyMap())) }

    /** Everyone in [room] or invited to it. */
    suspend fun members(room: String): Set<String> = ask("GET", at("rooms", room, "members").build())["chunk"].let { it as? JsonArray }.orEmpty()
        .mapNotNull { it as? JsonObject }.filter { it.child("content")?.text("membership") in setOf("join", "invite") }.mapNotNull { it.text("state_key") }.toSet()

    suspend fun isEncrypted(room: String): Boolean = try {
        ask("GET", at("rooms", room, "state", "m.room.encryption", "").build())
        true
    } catch (e: RefusedException) {
        if (e.code != "M_NOT_FOUND") throw e
        false
    }

    /** Sends a message and returns its id. Tries for ten minutes if Synapse is away. */
    suspend fun send(room: String, body: String, html: String): String =
        send(room, buildJsonObject { put("msgtype", "m.text"); put("body", body); put("format", "org.matrix.custom.html"); put("formatted_body", html) })

    /** Sends a file the same way. */
    suspend fun give(room: String, name: String, mime: String, bytes: ByteArray): String {
        val url = upload(name, mime, bytes)
        return send(room, buildJsonObject {
            put("msgtype", if (mime.startsWith("image/")) "m.image" else "m.file"); put("body", name); put("filename", name); put("url", url)
            putJsonObject("info") { put("mimetype", mime); put("size", bytes.size) }
        })
    }

    private suspend fun send(room: String, content: JsonObject): String {
        val url = at("rooms", room, "send", "m.room.message", "swarm-${randomText()}").build()
        val until = System.nanoTime() + TimeUnit.MINUTES.toNanos(10)
        var wait = 1_000L
        while (true) {
            try {
                return ask("PUT", url, content).text("event_id") ?: throw IOException("Synapse didn't say what it called the message.")
            } catch (e: IOException) {
                if (System.nanoTime() > until || (e as? RefusedException)?.code in setOf("M_FORBIDDEN", "M_NOT_FOUND", "M_TOO_LARGE", "M_BAD_JSON", "M_UNKNOWN_TOKEN")) throw e
            }
            delay(wait)
            wait = minOf(wait * 2, 60_000)
        }
    }

    suspend fun typing(room: String, on: Boolean) {
        ask("PUT", at("rooms", room, "typing", config.botId).build(), buildJsonObject { put("typing", on); if (on) put("timeout", 30_000) })
    }

    suspend fun read(room: String, event: String) { ask("POST", at("rooms", room, "receipt", "m.read", event).build(), JsonObject(emptyMap())) }

    /** Null if it's bigger than [limit]. */
    suspend fun download(mxc: String, limit: Long): ByteArray? = withContext(Dispatchers.IO) {
        val (server, id) = Regex("mxc://([^/?#]+)/([A-Za-z0-9_-]+)").matchEntire(mxc)?.destructured ?: throw IOException("That isn't a file on the homeserver.")
        val url = config.synapse.newBuilder().encodedPath("/_matrix/client/v1/media/download").addPathSegment(server).addPathSegment(id).build()
        http.newCall(Request.Builder().url(url).header("Authorization", "Bearer ${config.asToken}").build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Synapse answered ${response.code} for a file.")
            response.peekBody(limit + 1).bytes().takeIf { it.size <= limit }
        }
    }

    private companion object {
        val JSON = "application/json".toMediaType()
    }
}
