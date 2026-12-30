package app.swarm.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** The server wants the person to sign in. [challenge] is its header saying how. */
class SignInNeeded(internal val challenge: String?) : ChatException("The tool server needs you to sign in, or a key. Open it in Settings.")

/** The service only lets in apps it already knows, so the person has to register one there. */
class NeedsClientException(message: String) : ChatException(message)

/** An app the person registered with the service themselves. */
@Serializable
data class OwnClient(val id: String, /** Only for Microsoft: which organisation. */ val tenant: String? = null)

/** What signing in gave us. Kept encrypted with the API keys. */
@Serializable
internal data class Tokens(
    /** Never sent anywhere else. */
    val serverUrl: String,
    val issuer: String,
    val tokenUrl: String,
    val revokeUrl: String? = null,
    val clientId: String,
    val clientSecret: String? = null,
    val basic: Boolean = false,
    val access: String,
    val refresh: String? = null,
    val expiresAt: Long? = null,
    val scope: String? = null,
    val resource: String? = null,
)

/**
 * Signs in to tool servers in the person's own browser, the way MCP's
 * authorization spec says: OAuth with PKCE, coming back to a port on this
 * device that's only open while they sign in.
 */
internal class SignIn(
    http: OkHttpClient,
    private val load: (String) -> Tokens?,
    private val save: suspend (String, Tokens?) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    // A code or token must only ever go to the address we chose.
    private val http = http.newBuilder().followRedirects(false).followSslRedirects(false).build()
    private val turns = ConcurrentHashMap<String, Mutex>()

    /** A token for [server] that should still work, or null if the person hasn't signed in. */
    suspend fun access(server: ToolServer): String? {
        val tokens = load(server.id)?.takeIf { it.serverUrl == server.url } ?: return null
        if (tokens.expiresAt == null || tokens.expiresAt > now() + EARLY_MS) return tokens.access
        return renew(server, tokens.access)
    }

    /** A new token in place of [old], or null when they have to sign in again. */
    suspend fun renew(server: ToolServer, old: String?): String? = turn(server.id).withLock {
        val tokens = load(server.id)?.takeIf { it.serverUrl == server.url } ?: return null
        // Another reply got there first. Using an old refresh token twice can end the whole sign-in.
        if (tokens.access != old) return tokens.access
        val refresh = tokens.refresh ?: return null
        // Finished even if the reply is stopped: the service may have thrown the old one away by then.
        withContext(NonCancellable) {
            val answer = tokenRequest(tokens, mapOf("grant_type" to "refresh_token", "refresh_token" to refresh))
            val fresh = answer.body?.let { tokens.with(it) }
            // Anything else, like a firewall's own page, may be different next time.
            if (fresh == null && answer.error !in OVER) throw ChatException("${server.name}'s sign-in service had a problem (error ${answer.status}). Try again soon, or sign in again in Settings.")
            save(server.id, fresh)
            fresh?.access
        }
    }

    private fun turn(serverId: String) = turns.getOrPut(serverId) { Mutex() }

    /** Keeps [tokens] for this server, or with null, none. Returns the ones before, for [revoke]. */
    suspend fun replace(serverId: String, tokens: Tokens?): Tokens? = turn(serverId).withLock { load(serverId).also { if (it != tokens) save(serverId, tokens) } }

    /** Tells the service a sign-in is over, if it wants to know. */
    suspend fun revoke(tokens: Tokens) {
        val url = tokens.revokeUrl ?: return
        try { tokenRequest(tokens, mapOf("token" to (tokens.refresh ?: tokens.access)), url) } catch (_: ChatException) { /* It'll run out by itself. */ }
    }

    /** Takes the person through signing in, with [open] showing a page in their browser, or saying it can't. */
    suspend fun start(server: ToolServer, needed: SignInNeeded, open: (String) -> Boolean): Tokens {
        val home = server.url.toHttpUrlOrNull() ?: throw ChatException("That address isn't valid.")
        val near = isLocalHost(home.host)
        fun safe(url: String?, what: String): HttpUrl {
            val parsed = url?.toHttpUrlOrNull() ?: throw ChatException("${server.name} didn't say where its $what is.")
            // Something at home may only have http. Anything else has no excuse, and mustn't point at the home network.
            if (!parsed.isHttps && !(near && isLocalHost(parsed.host))) throw ChatException("${server.name}'s $what isn't secure, so Swarm didn't use it.")
            if (!near && isLocalHost(parsed.host)) throw ChatException("${server.name}'s $what points into your own network, so Swarm didn't use it.")
            return parsed
        }
        val said = needed.challenge.orEmpty()
        val about = (listOfNotNull(parameter(said, "resource_metadata")) + wellKnown(home, "oauth-protected-resource"))
            .firstNotNullOfOrNull { url ->
                // A server behind a proxy can get its own address wrong. The usual places may still work.
                try { fetch(safe(url, "sign-in information")) } catch (_: ChatException) { null }
            }
        val resource = about?.text("resource")
        if (resource != null && !covers(resource, home)) throw ChatException("${server.name}'s sign-in is for a different address ($resource), so Swarm stopped.")

        val named = ((about?.get("authorization_servers") as? JsonArray)?.firstOrNull() as? JsonPrimitive)?.content ?: home.newBuilder().encodedPath("/").query(null).build().toString().trimEnd('/')
        val microsoft = named.toHttpUrlOrNull()?.host == MICROSOFT
        val issuer = if (microsoft && server.client?.tenant != null) "https://$MICROSOFT/${server.client.tenant}/v2.0" else named
        val at = safe(issuer, "sign-in service")
        val meta = (wellKnown(at, "oauth-authorization-server") + wellKnown(at, "openid-configuration") + "${issuer.trimEnd('/')}/.well-known/openid-configuration").distinct()
            .firstNotNullOfOrNull { url -> fetch(safe(url, "sign-in service"))?.takeIf { it.text("authorization_endpoint") != null } }
            ?: throw ChatException("${server.name} refused access, and doesn't offer a way to sign in. It may need a key.")
        val issued = meta.text("issuer")
        if (issued?.trimEnd('/') != issuer.trimEnd('/')) throw ChatException("${server.name}'s sign-in service didn't match its own address, so Swarm stopped." + if (microsoft) " Check the tenant ID." else "")
        val methods = meta.list("code_challenge_methods_supported")
        // Microsoft supports it but doesn't say so.
        if ("S256" !in methods.orEmpty() && !(microsoft && methods == null)) throw ChatException("${server.name}'s sign-in service is too old to use safely.")
        val authorize = safe(meta.text("authorization_endpoint"), "sign-in page")
        val token = safe(meta.text("token_endpoint"), "sign-in service")

        val scopes = LinkedHashSet((parameter(said, "scope") ?: about?.list("scopes_supported")?.joinToString(" ")).orEmpty().split(' ').filter { it.isNotEmpty() })
        if (microsoft || "offline_access" in meta.list("scopes_supported").orEmpty()) scopes += "offline_access"
        val scope = scopes.joinToString(" ").ifEmpty { null }

        return withContext(Dispatchers.IO) { try { ServerSocket(0, 20, InetAddress.getByName("127.0.0.1")) } catch (e: IOException) { throw deaf(e) } }.use { door ->
            // Microsoft only takes "localhost" from an app the person registered, and then any port.
            val back = if (server.client != null) "http://localhost:${door.localPort}" else "http://127.0.0.1:${door.localPort}/callback"
            val client = server.client?.let { buildJsonObject { put("client_id", it.id) } }
                ?: register(server, safe(meta.text("registration_endpoint") ?: throw NeedsClientException("${server.name} only lets in apps it knows, so it needs a key, or a client ID from an app you register there."), "sign-in service"), back, scope)
            val verifier = random()
            val state = random()
            // Microsoft goes by the scopes, and refuses if this is there too.
            val target = if (microsoft) null else resource ?: server.url
            val blank = Tokens(
                server.url, issued!!, token.toString(), meta.text("revocation_endpoint")?.let { runCatching { safe(it, "sign-in service").toString() }.getOrNull() },
                client.text("client_id")!!, client.text("client_secret"), client.text("token_endpoint_auth_method") == "client_secret_basic", access = "", scope = scope, resource = target,
            )
            val page = authorize.newBuilder().apply {
                mapOf(
                    "response_type" to "code", "client_id" to blank.clientId, "redirect_uri" to back, "state" to state, "scope" to scope, "resource" to target,
                    "code_challenge" to encode(MessageDigest.getInstance("SHA-256").digest(verifier.encodeToByteArray())), "code_challenge_method" to "S256",
                ).forEach { (name, value) -> if (value != null) setQueryParameter(name, value) }
            }.build()
            if (!open(page.toString())) throw ChatException("Couldn't open your browser to sign in.")
            val answer = withTimeoutOrNull(PATIENCE_MS) { wait(door, state) } ?: throw ChatException("Signing in to ${server.name} took too long. Try again.")
            val from = answer.queryParameter("iss")
            // Otherwise another service could pass its own code off as this one's.
            if (if (from == null) meta.text("authorization_response_iss_parameter_supported") == "true" else from != issued) throw ChatException("The sign-in answer didn't come from ${server.name}, so Swarm stopped.")
            answer.queryParameter("error")?.let { error ->
                throw ChatException(if (error == "access_denied") "You didn't give Swarm access to ${server.name}." else "${server.name} didn't sign you in. It said: ${(answer.queryParameter("error_description") ?: error).take(300)}")
            }
            val code = answer.queryParameter("code") ?: throw ChatException("${server.name} didn't finish signing you in. Try again.")
            val reply = tokenRequest(blank, mapOf("grant_type" to "authorization_code", "code" to code, "redirect_uri" to back, "code_verifier" to verifier))
            reply.body?.let { blank.with(it) } ?: throw ChatException("${server.name} didn't finish signing you in (error ${reply.status})." + reply.problem?.let { " It said: $it" }.orEmpty())
        }
    }

    private suspend fun register(server: ToolServer, url: HttpUrl, back: String, scope: String?): JsonObject {
        val body = buildJsonObject {
            put("client_name", "Swarm")
            put("client_uri", "https://github.com/errordlien/swarm")
            put("redirect_uris", JsonArray(listOf(JsonPrimitive(back))))
            put("grant_types", JsonArray(listOf("authorization_code", "refresh_token").map(::JsonPrimitive)))
            put("response_types", JsonArray(listOf(JsonPrimitive("code"))))
            put("token_endpoint_auth_method", "none")
            put("application_type", "native")
            if (scope != null) put("scope", scope)
        }
        val answer = send(Request.Builder().url(url).header("Accept", "application/json").post(body.toString().toRequestBody("application/json".toMediaType())).build())
        return answer.body?.takeIf { it.text("client_id") != null }
            ?: throw NeedsClientException("${server.name} didn't let Swarm in as a new app (error ${answer.status})." + answer.problem?.let { " It said: $it" }.orEmpty())
    }

    private class Answer(val status: Int, all: JsonObject?) {
        val body = all?.takeIf { status in 200..299 }
        val error = all?.text("error")?.takeIf { status in 400..499 }
        val problem = all?.takeIf { status !in 200..299 }?.let { it.text("error_description") ?: it.text("error") }?.take(300)
    }

    private suspend fun send(request: Request): Answer = http.fetch(request, "The sign-in service") { Answer(it.code, parse(it.peekBody(MAX_ANSWER).string()) as? JsonObject) }

    private suspend fun fetch(url: HttpUrl): JsonObject? = send(Request.Builder().url(url).header("Accept", "application/json").build()).body

    private suspend fun tokenRequest(tokens: Tokens, fields: Map<String, String>, url: String = tokens.tokenUrl): Answer {
        val form = FormBody.Builder()
        fields.forEach { (name, value) -> form.add(name, value) }
        tokens.resource?.let { form.add("resource", it) }
        val request = Request.Builder().url(url).header("Accept", "application/json")
        if (tokens.basic && tokens.clientSecret != null) {
            fun part(text: String) = URLEncoder.encode(text, "UTF-8")
            request.header("Authorization", "Basic " + Base64.getEncoder().encodeToString("${part(tokens.clientId)}:${part(tokens.clientSecret)}".encodeToByteArray()))
        } else {
            form.add("client_id", tokens.clientId)
            tokens.clientSecret?.let { form.add("client_secret", it) }
        }
        return send(request.post(form.build()).build())
    }

    private fun Tokens.with(answer: JsonObject): Tokens? {
        val access = answer.text("access_token") ?: return null
        return copy(access = access, refresh = answer.text("refresh_token") ?: refresh, expiresAt = answer.text("expires_in")?.toLongOrNull()?.let { now() + it * 1000 }, scope = answer.text("scope") ?: scope)
    }

    /** Waits for the browser to come back with [state]. Browsers also open spare connections and ask for icons. */
    private suspend fun wait(door: ServerSocket, state: String): HttpUrl = coroutineScope {
        val found = CompletableDeferred<HttpUrl>()
        val visitors = ConcurrentHashMap.newKeySet<Socket>()
        val listening = launch(Dispatchers.IO) {
            door.soTimeout = 300
            while (currentCoroutineContext().isActive) {
                val visitor = try { door.accept() } catch (_: SocketTimeoutException) { continue } catch (e: IOException) { found.completeExceptionally(deaf(e)); break }
                visitors += visitor
                launch(Dispatchers.IO) { runCatching { visitor.use { answer(it, state)?.let(found::complete) } }; visitors -= visitor }
            }
        }
        try {
            found.await()
        } finally {
            listening.cancel()
            visitors.forEach { runCatching { it.close() } }
            coroutineContext.cancelChildren()
        }
    }

    private fun answer(visitor: Socket, state: String): HttpUrl? {
        visitor.soTimeout = 10_000
        val line = StringBuilder()
        val into = visitor.getInputStream().buffered()
        while (line.length < 16_000) {
            val c = into.read()
            if (c < 0 || c == '\n'.code) break
            line.append(c.toChar())
        }
        val url = line.toString().trim().split(' ').takeIf { it.size == 3 && it[0] == "GET" && it[1].startsWith("/") }?.let { "http://127.0.0.1${it[1]}".toHttpUrlOrNull() }
        val ours = url?.takeIf { it.queryParameter("state") == state }
        // Read to the end, or closing can cut the answer off.
        var phone = false
        while (true) {
            val header = StringBuilder()
            while (header.length < 16_000) { val c = into.read(); if (c < 0 || c == '\n'.code) break; header.append(c.toChar()) }
            if (header.isBlank()) break
            if (header.startsWith("user-agent:", ignoreCase = true) && "Android" in header) phone = true
        }
        val body = if (ours == null) "Nothing here." else """<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width"><title>Swarm</title>
<body style="font:18px system-ui;max-width:26em;margin:20vh auto;padding:0 1em"><p>Swarm has what it needs. ${if (phone) "<p><a href=\"swarm://signed-in\">Go back to Swarm</a>" else "You can close this page."}"""
        val bytes = body.encodeToByteArray()
        visitor.getOutputStream().apply {
            write("HTTP/1.1 ${if (ours == null) "404 Not Found" else "200 OK"}\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nReferrer-Policy: no-referrer\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".encodeToByteArray())
            write(bytes)
            flush()
        }
        return ours
    }

    internal companion object {
        private const val MICROSOFT = "login.microsoftonline.com"
        /** Answers that mean a sign-in is finished for good. */
        private val OVER = setOf("invalid_grant", "invalid_client", "unauthorized_client")
        private const val EARLY_MS = 60_000L
        private const val PATIENCE_MS = 10 * 60_000L
        private const val MAX_ANSWER = 256L * 1024

        private fun deaf(e: IOException) = ChatException("Swarm couldn't listen for your browser to come back. Something on this device may be blocking it.", e)
        private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        private fun random() = encode(ByteArray(32).also(SecureRandom()::nextBytes))

        private fun JsonObject.list(name: String): List<String>? = (get(name) as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }

        /** A value from a `WWW-Authenticate` header. */
        fun parameter(header: String, name: String): String? =
            Regex("(?:^|[\\s,])${Regex.escape(name)}\\s*=\\s*(?:\"([^\"]*)\"|([^\\s,]+))", RegexOption.IGNORE_CASE).find(header)?.let { m -> m.groupValues[1].ifEmpty { m.groupValues[2] } }?.ifEmpty { null }

        /** Where [kind] of information about [url] may be, most specific first. */
        fun wellKnown(url: HttpUrl, kind: String): List<String> {
            val root = url.newBuilder().encodedPath("/.well-known/$kind").query(null).fragment(null).build().toString()
            val path = url.encodedPath.trimEnd('/')
            return if (path.isEmpty()) listOf(root) else listOf(root + path, root)
        }

        /** Whether a token for [resource] is meant for [server]: the same place, or a folder it's in. */
        fun covers(resource: String, server: HttpUrl): Boolean {
            val it = resource.toHttpUrlOrNull() ?: return false
            val folder = it.encodedPath.trimEnd('/')
            return it.scheme == server.scheme && it.host == server.host && it.port == server.port && (server.encodedPath.trimEnd('/') + "/").startsWith("$folder/")
        }
    }
}
