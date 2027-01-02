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

    /** The service itself is another account, because Synapse doesn't give that one encryption keys. */
    private fun HttpUrl.Builder.asBot() = addQueryParameter("user_id", config.botId)
    private fun at(vararg path: String): HttpUrl.Builder = config.synapse.newBuilder().encodedPath("/_matrix/client/v3").apply { path.forEach(::addPathSegment) }.asBot()
    private fun HttpUrl.Builder.on(device: String) = addQueryParameter("device_id", device).build()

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

    suspend fun upload(name: String?, mime: String, bytes: ByteArray): String =
        ask("POST", config.synapse.newBuilder().encodedPath("/_matrix/media/v3/upload").apply { if (name != null) addQueryParameter("filename", name) }.asBot().build(), bytes.toRequestBody(mime.toMediaType())).text("content_uri")
            ?: throw IOException("Synapse didn't say where it put the file.")

    /** Starts a private, encrypted chat with [user], that can't leave this server. */
    suspend fun createRoom(user: String): String = ask("POST", at("createRoom").build(), buildJsonObject {
        put("preset", "private_chat")
        put("is_direct", true)
        putJsonArray("invite") { add(JsonPrimitive(user)) }
        putJsonObject("creation_content") { put("m.federate", false) }
        putJsonArray("initial_state") {
            add(buildJsonObject { put("type", "m.room.encryption"); put("state_key", ""); put("content", ENCRYPTION) })
        }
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

    /** Turns encryption on in [room]. That can't be undone. False if this account isn't allowed to. */
    suspend fun encrypt(room: String): Boolean = try {
        ask("PUT", at("rooms", room, "state", "m.room.encryption", "").build(), ENCRYPTION)
        true
    } catch (e: RefusedException) {
        if (e.code != "M_FORBIDDEN") throw e
        false
    }

    /** Sends what [make] gives and returns its id. Tries for ten minutes if Synapse is away. */
    suspend fun send(room: String, type: String, make: suspend () -> JsonObject): String {
        val url = at("rooms", room, "send", type, "swarm-${randomText()}").build()
        var made: JsonObject? = null
        val until = System.nanoTime() + TimeUnit.MINUTES.toNanos(10)
        var wait = 1_000L
        while (true) {
            try {
                return ask("PUT", url, made ?: make().also { made = it }).text("event_id") ?: throw IOException("Synapse didn't say what it called the message.")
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
        val url = config.synapse.newBuilder().encodedPath("/_matrix/client/v1/media/download").addPathSegment(server).addPathSegment(id).asBot().build()
        http.newCall(Request.Builder().url(url).header("Authorization", "Bearer ${config.asToken}").build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Synapse answered ${response.code} for a file.")
            response.peekBody(limit + 1).bytes().takeIf { it.size <= limit }
        }
    }

    // Encryption keys

    suspend fun makeDevice(id: String) { ask("PUT", at("devices", id).build(), buildJsonObject { put("display_name", "Swarm") }) }
    suspend fun deleteDevice(id: String) { ask("DELETE", at("devices", id).build(), JsonObject(emptyMap())) }
    suspend fun devices(): List<String> = ask("GET", at("devices").build()).list("devices").orEmpty().mapNotNull { (it as? JsonObject)?.text("device_id") }

    /** What's come for [device] since then, without any chats. Waits up to half a minute for something. */
    suspend fun sync(device: String, since: String?): JsonObject = ask("GET", at("sync").apply {
        addQueryParameter("filter", NO_CHATS)
        addQueryParameter("set_presence", "offline")
        addQueryParameter("timeout", "30000")
        if (since != null) addQueryParameter("since", since)
    }.on(device))

    suspend fun keys(device: String, what: String, body: JsonObject): JsonObject = ask("POST", at("keys", what).on(device), body)
    suspend fun showIdentity(device: String, keys: JsonObject) { ask("POST", at("keys", "device_signing", "upload").on(device), keys) }

    suspend fun sign(device: String, body: String): JsonObject {
        val answer = ask("POST", at("keys", "signatures", "upload").on(device), body.toRequestBody(JSON))
        // It answers 200 even when it turned some down.
        if (answer.child("failures").orEmpty().isNotEmpty()) throw RefusedException(null, "Synapse didn't accept a signature.")
        return answer
    }

    suspend fun toDevice(device: String, type: String, id: String, messages: JsonObject): JsonObject =
        ask("PUT", at("sendToDevice", type, id).on(device), buildJsonObject { put("messages", messages) })

    // People signing in to the page

    private val entrance get() = (config.mas ?: config.synapse).newBuilder().encodedPath("/_matrix/client/v3")

    private suspend fun enter(url: HttpUrl, body: JsonObject?, token: String? = null): JsonObject = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).apply { if (body != null) post(body.toString().toRequestBody(JSON)); if (token != null) header("Authorization", "Bearer $token") }.build()
        http.newCall(request).execute().use { response ->
            val answer = parseObject(response.peekBody(64 * 1024).string())
            if (!response.isSuccessful) throw RefusedException(answer?.text("errcode"), answer?.text("error")?.take(200) ?: "The homeserver answered ${response.code}.")
            answer ?: JsonObject(emptyMap())
        }
    }

    /** How people can sign in here: "m.login.password", "m.login.sso" and so on. */
    suspend fun ways(): Set<String> = enter(entrance.addPathSegment("login").build(), null).list("flows").orEmpty().mapNotNullTo(HashSet()) { (it as? JsonObject)?.text("type") }

    /** Who [login] is, which is all it's used for: the sign-in it gives is ended again right away. */
    suspend fun who(login: JsonObject): String {
        val answer = enter(entrance.addPathSegment("login").build(), JsonObject(login + ("initial_device_display_name" to JsonPrimitive("Swarm's page"))))
        val token = answer.text("access_token")
        if (token != null) try { enter(entrance.addPathSegment("logout").build(), JsonObject(emptyMap()), token) } catch (e: IOException) { log("Couldn't end a sign-in again: ${e.message}") }
        return answer.text("user_id") ?: throw IOException("The homeserver didn't say who that is.")
    }

    private companion object {
        val ENCRYPTION = buildJsonObject { put("algorithm", "m.megolm.v1.aes-sha2") }
        const val NO_CHATS = """{"room":{"rooms":[]},"presence":{"not_types":["*"]},"account_data":{"not_types":["*"]}}"""
        val JSON = "application/json".toMediaType()
    }
}
