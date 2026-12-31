package app.swarm.core

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/** A homeserver, and how it lets people sign in. */
data class Homeserver(
    val url: String,
    val name: String,
    /** With a username and password, here. */
    val password: Boolean,
    /** On its own page, or its sign-in provider's. */
    val browser: Boolean,
)

@Serializable
internal data class MatrixAccount(val url: String, val userId: String, val token: String, val deviceId: String? = null)

/** The homeserver doesn't know this sign-in any more. */
internal class SignedOutException(message: String) : ChatException(message)

/** The little of Matrix that settings need. No rooms, and nothing encrypted for other people. */
internal class Matrix(http: OkHttpClient, private val door: suspend () -> Door = { BrowserReturn.open() }) {
    private val http = http.newBuilder().readTimeout(75, TimeUnit.SECONDS).stayPut().build()
    /** For finding the server, which may be somewhere else, but never from an encrypted address to one that isn't. */
    private val quick = http.newBuilder().followSslRedirects(false).connectTimeout(8, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()

    private val push = http.newBuilder().stayPut().connectTimeout(8, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).build()

    private class Answer(val status: Int, val body: JsonObject?) {
        val code = body?.text("errcode")
        val problem: String get() = body?.text("error")?.take(300)?.let { "It said: $it" } ?: "(Error $status.)"
    }

    private suspend fun send(request: Request, client: OkHttpClient = http): Answer =
        client.fetch(request, "Your homeserver") { Answer(it.code, parse(it.peekBody(MAX_ANSWER).string()) as? JsonObject) }

    private fun at(base: String, vararg path: String): HttpUrl.Builder {
        val url = base.toHttpUrlOrNull()?.takeIf { !isExposed(base) } ?: throw ChatException("That homeserver's address isn't one Swarm can use safely. It has to be https.")
        return url.newBuilder().addPathSegments("_matrix/client/v3").apply { path.forEach(::addPathSegment) }
    }

    private fun body(json: JsonObject) = json.toString().toRequestBody("application/json".toMediaType())

    /** Finds the homeserver for a Matrix ID, a server name or an address. */
    suspend fun find(typed: String): Homeserver {
        val text = typed.trim().trimEnd('/')
        val name = if (text.startsWith("@")) text.substringAfter(':', "") else text
        val direct = withScheme(name)?.takeIf { it.toHttpUrlOrNull() != null } ?: throw ChatException("Type your Matrix ID, like @you:example.org, or your homeserver's address.")
        if (isExposed(direct)) throw ChatException("That address isn't encrypted, so signing in there isn't safe. Use https.")
        val places = if ("://" in name || isLocalHost(direct.toHttpUrlOrNull()!!.host)) listOf(direct) else {
            val told = try {
                send(Request.Builder().url("$direct/.well-known/matrix/client").build(), quick).takeIf { it.status == 200 }?.body
            } catch (e: ChatException) { null }
            listOfNotNull((told?.get("m.homeserver") as? JsonObject)?.text("base_url")?.trimEnd('/'), direct, "https://matrix.$name").distinct()
        }
        var problem: ChatException? = null
        for (place in places) {
            val flows = try {
                (send(Request.Builder().url(at(place, "login").build()).build(), quick).body?.get("flows") as? JsonArray)?.mapNotNull { (it as? JsonObject)?.text("type") } ?: continue
            } catch (e: ChatException) {
                if (problem == null) problem = e
                continue
            }
            val found = Homeserver(place, name.substringAfter("://"), "m.login.password" in flows, "m.login.sso" in flows)
            if (!found.password && !found.browser) throw ChatException("That homeserver only has ways to sign in that Swarm doesn't know.")
            return found
        }
        throw problem ?: ChatException("No Matrix homeserver answered there.")
    }

    suspend fun signIn(server: Homeserver, user: String, password: String, device: String): MatrixAccount = begin(server, device) {
        put("type", "m.login.password")
        putJsonObject("identifier") { put("type", "m.id.user"); put("user", user.trim()) }
        put("password", password)
    }

    /** Signs in on the homeserver's own page, which [open] shows. */
    suspend fun signIn(server: Homeserver, device: String, open: (String) -> Boolean): MatrixAccount = door().use { door ->
        val state = randomBytes(16).joinToString("") { "%02x".format(it) }
        val page = at(server.url, "login", "sso", "redirect").setQueryParameter("redirectUrl", "${door.address}?state=$state").build()
        if (!open(page.toString())) throw ChatException("Couldn't open your browser to sign in.")
        val answer = withTimeoutOrNull(PATIENCE_MS) { door.wait(state) } ?: throw ChatException("Signing in took too long. Try again.")
        val token = answer.queryParameter("loginToken") ?: throw ChatException("Your homeserver didn't finish signing you in. Try again.")
        begin(server, device) { put("type", "m.login.token"); put("token", token) }
    }

    private suspend fun begin(server: Homeserver, device: String, way: JsonObjectBuilder.() -> Unit): MatrixAccount {
        val answer = send(Request.Builder().url(at(server.url, "login").build()).post(body(buildJsonObject { way(); put("initial_device_display_name", device) })).build())
        val user = answer.body?.text("user_id")
        val token = answer.body?.text("access_token")
        if (answer.status != 200 || user == null || token == null) {
            throw ChatException(if (answer.code == "M_FORBIDDEN") "Your homeserver didn't accept that. Check your username and password." else "Your homeserver didn't sign you in. ${answer.problem}")
        }
        return MatrixAccount(server.url, user, token, answer.body.text("device_id"))
    }

    private suspend fun ask(account: MatrixAccount, url: HttpUrl, change: Request.Builder.() -> Unit = {}): Answer {
        val answer = send(Request.Builder().url(url).header("Authorization", "Bearer ${account.token}").apply(change).build())
        if (answer.status == 401 && answer.code == "M_UNKNOWN_TOKEN") throw SignedOutException("Your homeserver signed this device out.")
        return answer
    }

    suspend fun signOut(account: MatrixAccount) { ask(account, at(account.url, "logout").build()) { post(body(JsonObject(emptyMap()))) } }

    private fun dataUrl(account: MatrixAccount, type: String) = at(account.url, "user", account.userId, "account_data", type).build()

    /** What the account keeps under [type], or null if nothing. */
    suspend fun get(account: MatrixAccount, type: String): JsonObject? {
        val answer = ask(account, dataUrl(account, type))
        // Only the homeserver itself can say there's nothing. A proxy's 404 looks alike, and would get settings overwritten.
        if (answer.status == 404 && answer.code == "M_NOT_FOUND") return null
        return answer.body?.takeIf { answer.status == 200 } ?: throw ChatException("Your homeserver couldn't be asked for your settings. ${answer.problem}")
    }

    suspend fun put(account: MatrixAccount, type: String, content: JsonObject) {
        val answer = ask(account, dataUrl(account, type)) { put(body(content)) }
        if (answer.status != 200) throw ChatException("Your homeserver didn't keep your settings. ${answer.problem}")
    }

    /** What a sync brought. */
    class News(
        /** Where to carry on from. */
        val next: String,
        /** Which of the account's data changed. */
        val changed: Set<String>,
        /** There was nothing to carry on from. */
        val first: Boolean,
        val toDevice: List<JsonElement>,
        val devices: JsonObject?,
        val keyCounts: JsonObject?,
        val fallbackKeys: JsonElement?,
    )

    /** Waits up to [wait] for a message to this device, or for something under one of [types] to change. */
    suspend fun changes(account: MatrixAccount, types: Collection<String>, since: String?, wait: Long): News {
        val filter = """{"presence":{"types":[]},"account_data":{"types":[${types.joinToString(",") { "\"$it\"" }}]},"room":{"rooms":[]}}"""
        val url = at(account.url, "sync").setQueryParameter("filter", filter).setQueryParameter("timeout", wait.toString()).setQueryParameter("set_presence", "offline")
        if (since != null) url.setQueryParameter("since", since)
        val answer = ask(account, url.build())
        val next = answer.body?.text("next_batch")?.takeIf { answer.status == 200 } ?: throw ChatException("Your homeserver couldn't be asked for changes. ${answer.problem}")
        fun events(of: String) = ((answer.body[of] as? JsonObject)?.get("events") as? JsonArray).orEmpty()
        return News(
            next, events("account_data").mapNotNull { (it as? JsonObject)?.text("type") }.toSet(), since == null, events("to_device"),
            answer.body["device_lists"] as? JsonObject, answer.body["device_one_time_keys_count"] as? JsonObject, answer.body["device_unused_fallback_key_types"],
        )
    }

    /** What the homeserver calls this device. */
    suspend fun device(account: MatrixAccount): String {
        val answer = ask(account, at(account.url, "account", "whoami").build())
        return answer.body?.text("device_id")?.takeIf { answer.status == 200 } ?: throw ChatException("Your homeserver doesn't say which device this is. Sign out and in again.")
    }

    private suspend fun give(account: MatrixAccount, url: HttpUrl, body: String, method: String): String {
        val answer = ask(account, url) { method(method, body.toRequestBody("application/json".toMediaType())) }
        return answer.body?.takeIf { answer.status == 200 }?.toString() ?: throw ChatException("Your homeserver couldn't help check this device. ${answer.problem}")
    }

    suspend fun post(account: MatrixAccount, body: String, vararg path: String): String {
        // The library writes null for what it leaves out, which homeservers turn down.
        val said = (parse(body) as? JsonObject)?.filterValues { it != JsonNull }?.let(::JsonObject) ?: throw ChatException("There was nothing to send.")
        return give(account, at(account.url, *path).build(), said.toString(), "POST")
    }

    /** Sends each device its own message, straight to it. */
    suspend fun toDevice(account: MatrixAccount, type: String, id: String, messages: String): String =
        give(account, at(account.url, "sendToDevice", type, id).build(), "{\"messages\":$messages}", "PUT")

    /** Wakes Nectar on the person's phones, to look for a request to be verified. False if that reached none. */
    suspend fun wakePhones(account: MatrixAccount): Boolean {
        val phones = ask(account, at(account.url, "pushers").build()).takeIf { it.status == 200 }?.let { NectarPhone.among(it.body) }.orEmpty()
        return coroutineScope {
            phones.map { phone ->
                async {
                    try {
                        // It's a stranger to the account, so it doesn't get the token.
                        val answer = send(Request.Builder().url(phone.gateway).post(body(phone.push)).build(), push)
                        answer.status in 200..299 && phone.reached(answer.body)
                    } catch (e: ChatException) { false }
                }
            }.awaitAll()
        }.any { it }
    }

    private companion object {
        const val PATIENCE_MS = 10 * 60_000L
        const val MAX_ANSWER = 2L * 1024 * 1024
    }
}
