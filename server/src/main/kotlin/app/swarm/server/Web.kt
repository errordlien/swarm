package app.swarm.server

import app.swarm.core.WatchEvent
import app.swarm.core.WatchExtra
import app.swarm.core.Answer
import app.swarm.core.Artifact
import app.swarm.core.Attachment
import app.swarm.core.ChatException
import app.swarm.core.Conversation
import app.swarm.core.MAX_NOTE
import app.swarm.core.MAX_NOTES
import app.swarm.core.MEMORY_PROMPT
import app.swarm.core.Message
import app.swarm.core.EFFORTS
import app.swarm.core.ModelRef
import app.swarm.core.NoModelListException
import app.swarm.core.LineNote
import app.swarm.core.PanelAsk
import app.swarm.core.written
import app.swarm.core.Permission
import app.swarm.core.Plan
import app.swarm.core.Project
import app.swarm.core.Provider
import app.swarm.core.PullAct
import app.swarm.core.Repeat
import app.swarm.core.Seat
import app.swarm.core.Form
import app.swarm.core.ServiceAsk
import app.swarm.core.ServiceOffer
import app.swarm.core.screenMethod
import app.swarm.core.SwarmController
import app.swarm.core.ToolServer
import app.swarm.core.artifacts
import app.swarm.core.boxedPage
import app.swarm.core.isExposed
import app.swarm.core.isThread
import app.swarm.core.isWatch
import app.swarm.core.memoriesIn
import app.swarm.core.memoriesInFile
import app.swarm.core.newId
import app.swarm.core.normaliseBaseUrl
import app.swarm.core.normaliseServerUrl
import app.swarm.core.searchChats
import app.swarm.core.threadDefault
import app.swarm.core.visible
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.concurrent.withLock

/** One-time ways in to the page: from the chat, or from Honeycomb. */
class Tickets(private val now: () -> Long = System::currentTimeMillis) {
    private val open = ConcurrentHashMap<String, Pair<String, Long>>()

    fun make(userId: String): String {
        open.values.removeIf { it.second < now() }
        return randomText().also { open[sha256(it)] = userId to now() + 10 * 60_000 }
    }

    fun endAll(userId: String) { open.values.removeIf { it.first == userId } }

    fun use(ticket: String): String? = open.remove(sha256(ticket))?.takeIf { it.second >= now() }?.first
}

@Serializable
private data class Session(val userId: String, val until: Long)

/** Who's signed in to the page. The file only has fingerprints, which let nobody in. */
class Sessions(private val file: File, private val now: () -> Long = System::currentTimeMillis) {
    private val shape = MapSerializer(String.serializer(), Session.serializer())
    private var all: Map<String, Session> = runCatching { json.decodeFromString(shape, file.readText()) }.getOrElse { emptyMap() }

    @Synchronized fun start(userId: String): String = randomText().also { token -> save(all.filterValues { it.until > now() } + (sha256(token) to Session(userId, now() + DAYS * 86_400_000L))) }
    @Synchronized fun who(token: String): String? = all[sha256(token)]?.takeIf { it.until > now() }?.userId
    @Synchronized fun end(token: String) = save(all - sha256(token))
    @Synchronized fun endAll(userId: String) = save(all.filterValues { it.userId != userId })

    private fun save(new: Map<String, Session>) {
        if (new == all) return
        all = new
        val temp = File(file.path + ".tmp").apply { writeText(json.encodeToString(shape, new)) }
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    companion object { const val DAYS = 30 }
}

/** The page, and what Synapse and Honeycomb ask. */
class Web(private val config: Config, private val bot: Bot, private val tickets: Tickets) {
    private val sessions = Sessions(File(config.data, "sessions.json"))
    private val lives = Lives()
    private val connecting = ConcurrentHashMap<String, SwarmController.Connecting>()
    private val threads = Executors.newVirtualThreadPerTaskExecutor()
    private val server = HttpServer.create(InetSocketAddress(config.port), 0).apply {
        executor = threads
        createContext("/") { exchange -> exchange.use { handle(it) } }
    }
    val port: Int get() = server.address.port

    init { bot.ended = sessions::endAll }

    fun start() = server.start()

    fun stop() {
        server.stop(0)
        threads.shutdownNow()
    }

    private class Stop(val status: Int, val problem: String) : Exception(problem)

    private fun handle(x: HttpExchange) {
        val path = x.requestURI.path
        try {
            when {
                path == "/health" -> x.answer(200, "ok", "text/plain")
                path.startsWith("/_matrix/app/") -> x.synapse(path)
                path.startsWith("/internal/") -> x.honeycomb(path)
                path == Config.PATH -> x.move("${Config.PATH}/")
                path.startsWith("${Config.PATH}/") -> x.page(path.removePrefix("${Config.PATH}/"))
                else -> throw Stop(404, "There's nothing here.")
            }
        } catch (e: Stop) {
            x.answer(e.status, buildJsonObject { put("problem", e.problem) })
        } catch (e: LockedException) {
            x.answer(423, buildJsonObject { put("problem", "Your assistant is locked. Unlock it first.") })
        } catch (e: ChatException) {
            x.answer(400, buildJsonObject { put("problem", e.message); if (e is NoModelListException) put("unlisted", true) })
        } catch (e: java.io.IOException) {
            // They went away, or Synapse did.
            runCatching { x.answer(502, buildJsonObject { put("problem", "The homeserver didn't answer. Try again soon.") }) }
        } catch (e: Exception) {
            log("${x.requestMethod} $path went wrong: $e")
            runCatching { x.answer(500, buildJsonObject { put("problem", "Something went wrong on the server. Its log says more.") }) }
        }
    }

    // Answers

    private fun HttpExchange.answer(status: Int, bytes: ByteArray, type: String, policy: String = POLICY) {
        start(type, policy)
        sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) responseBody.write(bytes)
    }

    private fun HttpExchange.start(type: String, policy: String) {
        responseHeaders.apply {
            set("Content-Type", type)
            set("Cache-Control", "no-store")
            set("X-Content-Type-Options", "nosniff")
            set("Referrer-Policy", "no-referrer")
            set("Cross-Origin-Opener-Policy", "same-origin")
            set("Cross-Origin-Resource-Policy", "same-origin")
            set("Content-Security-Policy", policy)
        }
    }

    private fun HttpExchange.answer(status: Int, text: String, type: String) = answer(status, text.encodeToByteArray(), "$type; charset=utf-8")
    private fun HttpExchange.answer(status: Int, body: JsonObject) = answer(status, body.toString(), "application/json")

    private fun HttpExchange.move(to: String) {
        responseHeaders.set("Location", to)
        answer(303, ByteArray(0), "text/plain")
    }

    private fun HttpExchange.body(limit: Int): JsonObject {
        val bytes = requestBody.readNBytes(limit + 1)
        if (bytes.size > limit) {
            // Without hearing them out, the connection ends before they get the answer.
            val rest = ByteArray(65_536)
            var left = 20_000_000
            while (left > 0) { val n = requestBody.read(rest); if (n < 0) break; left -= n }
            throw Stop(413, "That's too long.")
        }
        return parseObject(bytes.decodeToString()) ?: throw Stop(400, "That wasn't JSON.")
    }

    private fun HttpExchange.mustHave(token: String) {
        val shown = requestHeaders.getFirst("Authorization")?.removePrefix("Bearer ").orEmpty()
        if (!sameText(shown, token)) throw Stop(403, "Wrong token.")
    }

    // Synapse

    private fun HttpExchange.synapse(path: String) {
        mustHave(config.hsToken)
        when {
            path.startsWith("/_matrix/app/v1/transactions/") && requestMethod == "PUT" -> {
                bot.take(body(64 * 1024 * 1024).list("events").orEmpty().mapNotNull { it as? JsonObject })
                answer(200, JsonObject(emptyMap()))
            }
            path == "/_matrix/app/v1/ping" -> answer(200, JsonObject(emptyMap()))
            // It only has the one account, which is there already.
            else -> answer(404, buildJsonObject { put("errcode", "M_NOT_FOUND"); put("error", "Not here.") })
        }
    }

    // Honeycomb

    private fun HttpExchange.honeycomb(path: String) {
        mustHave(config.adminToken)
        if (requestMethod != "POST") throw Stop(405, "Use POST.")
        val body = body(10_000)
        val user = body.text("user")?.takeIf(bot::belongs) ?: throw Stop(400, "\"user\" has to be someone on this server.")
        when (path) {
            "/internal/ticket" -> answer(200, buildJsonObject { put("url", bot.link(user)) })
            "/internal/link" -> answer(200, runBlocking { link(bot.get(user), body) })
            // They signed out everywhere, or got a new password. Their tasks carry on.
            "/internal/signout" -> {
                sessions.endAll(user)
                tickets.endAll(user)
                answer(200, JsonObject(emptyMap()))
            }
            "/internal/end" -> {
                tickets.endAll(user)
                sessions.endAll(user)
                bot.find(user)?.let { it.room = null; it.open.value?.stop() }
                answer(200, JsonObject(emptyMap()))
            }
            else -> throw Stop(404, "There's nothing here.")
        }
    }

    /**
     * An app of [resident]'s, which Honeycomb saw is signed in to their account, wants the work done here.
     * It may bring what opens this, made from their settings key. The sign-in alone is enough
     * the first time, but never again once that key has been here.
     */
    private suspend fun link(resident: Resident, b: JsonObject): JsonObject {
        val secret = b.text("open")?.takeIf { Regex("[0-9a-f]{64}").matches(it) }
        if (resident.open.value == null && secret != null) bot.unlock(resident, Resident.ACCOUNT, secret)
        val theirs = if (secret == null) resident.openers.none { it.id == Resident.ACCOUNT } else resident.isTheirs(secret) ?: true
        val assistant = resident.open.value
        val id = b.text("id")
        val ticket = b.text("ticket")
        val card = if (theirs && assistant != null && id != null && ticket != null) {
            withTimeoutOrNull(20_000) { assistant.swarm.state.first { it.loaded } }
            assistant.swarm.welcome(id, b.text("name")?.trim()?.ifEmpty { null } ?: "A device", ticket)
        } else null
        return buildJsonObject {
            put("locked", assistant == null)
            put("changing", resident.changing)
            put("theirs", theirs)
            if (card != null) { put("id", card.id); put("name", card.name); put("ticket", card.ticket) }
        }
    }

    // The page

    /** Signs someone in to the page who has just shown who they are. */
    private fun HttpExchange.letIn(user: String) {
        val resident = bot.get(user)
        cookie?.let(sessions::end)
        setCookie(sessions.start(user), Sessions.DAYS)
        // Without a chat there's nowhere to send what tasks find.
        try { runBlocking { bot.ensureRoom(resident) } } catch (e: java.io.IOException) { log("Couldn't start a chat with $user: ${e.message}") }
    }

    private fun who(login: JsonObject): String = try { runBlocking { bot.homeserver.who(login) } } catch (e: RefusedException) { throw Stop(403, if (e.code == "M_FORBIDDEN") "That isn't right. Check your name and password." else e.message!!) }
        .takeIf(bot::belongs) ?: throw Stop(403, "That account isn't from this server.")

    private val HttpExchange.cookie: String? get() = requestHeaders["Cookie"].orEmpty().flatMap { it.split(';') }.map { it.trim() }.firstOrNull { it.startsWith("$COOKIE=") }?.substringAfter('=')

    private fun HttpExchange.setCookie(value: String, days: Int) = responseHeaders.add(
        "Set-Cookie", "$COOKIE=$value; Path=${Config.PATH}/; Max-Age=${days * 86_400}; HttpOnly; SameSite=Lax" + if (config.publicUrl.isHttps) "; Secure" else "",
    )

    private fun HttpExchange.resident(): Resident = cookie?.let(sessions::who)?.let(bot::get) ?: throw Stop(401, "You're not signed in.")
    private fun HttpExchange.assistant(): Assistant = (resident().open.value ?: throw Stop(423, "Your assistant is locked. Unlock it first.")).also {
        // What's changed before it has read what's saved would be lost again.
        if (!it.swarm.state.value.loaded) runBlocking { withTimeoutOrNull(LOADING_MS) { it.swarm.state.first { s -> s.loaded } } } ?: throw Stop(503, "Your assistant is still starting. Try again in a moment.")
    }

    /** Only from this page itself: a form or script on another site can't send this. */
    private fun HttpExchange.mustBeOurs(type: String = "application/json") {
        if (requestMethod != "POST") throw Stop(405, "Use POST.")
        // Neither type is one that a form can send.
        if (requestHeaders.getFirst("Content-Type")?.substringBefore(';')?.trim() != type) throw Stop(415, "Send $type.")
        val origin = requestHeaders.getFirst("Origin")
        val ours = config.publicUrl.newBuilder().encodedPath("/").build().toString().trimEnd('/')
        if (origin != null && origin != ours) throw Stop(403, "This page has to be opened at $ours.")
        if (requestHeaders.getFirst("Sec-Fetch-Site").let { it != null && it != "same-origin" }) throw Stop(403, "Not from another site.")
    }

    private fun HttpExchange.page(name: String) {
        when {
            name in FILES -> {
                if (requestMethod != "GET") throw Stop(405, "Use GET.")
                answer(200, read(name), FILES.getValue(name))
            }
            name.startsWith("hook/") -> called(name.removePrefix("hook/"))
            name == "api/enter" -> {
                mustBeOurs()
                val user = tickets.use(body(1_000).text("ticket").orEmpty()) ?: throw Stop(403, "That link has been used or is too old. Get a new one.")
                letIn(user)
                answer(200, JsonObject(emptyMap()))
            }
            name == "api/ways" -> {
                mustBeOurs()
                val ways = runBlocking { bot.homeserver.ways() }
                val back = randomText()
                answer(200, buildJsonObject {
                    put("server", config.serverName)
                    put("password", "m.login.password" in ways)
                    if ("m.login.sso" in ways) {
                        // It comes back to this browser only, so nobody can be signed in as somebody else with a link.
                        setCookie("$TRYING$back", 1)
                        put("sso", config.publicUrl.newBuilder().encodedPath("/_matrix/client/v3/login/sso/redirect").addQueryParameter("redirectUrl", "${config.page}entered?try=$back").build().toString())
                    }
                })
            }
            name == "api/signin" -> {
                mustBeOurs()
                val b = body(2_000)
                val user = b.text("user")?.trim()?.ifEmpty { null } ?: throw Stop(400, "Type your Matrix name.")
                letIn(who(buildJsonObject { put("type", "m.login.password"); putJsonObject("identifier") { put("type", "m.id.user"); put("user", user) }; put("password", b.text("password").orEmpty()) }))
                answer(200, JsonObject(emptyMap()))
            }
            name == "entered" -> {
                val asked = config.publicUrl.newBuilder().encodedPath("/").encodedQuery(requestURI.rawQuery).build()
                val back = asked.queryParameter("try").orEmpty()
                if (back.isEmpty() || !sameText(cookie.orEmpty(), "$TRYING$back")) throw Stop(403, "That sign-in was started somewhere else, or is too old. Go back to Swarm's page and try again.")
                letIn(who(buildJsonObject { put("type", "m.login.token"); put("token", asked.queryParameter("loginToken").orEmpty()) }))
                move("${Config.PATH}/")
            }
            name == "api/leave" -> {
                mustBeOurs()
                cookie?.let(sessions::end)
                setCookie("", 0)
                answer(200, JsonObject(emptyMap()))
            }
            name == "api/state" -> state(resident())
            name.startsWith("api/lock/") -> {
                mustBeOurs()
                answer(200, runBlocking { lock(resident(), name.removePrefix("api/lock/"), body(2_000)) } ?: JsonObject(emptyMap()))
            }
            name == "api/live" -> live(resident())
            name == "api/file" -> {
                if (requestMethod != "GET") throw Stop(405, "Use GET.")
                val assistant = assistant()
                val id = asked("id")?.takeIf(FILE_ID::matches) ?: throw Stop(404, "That file is gone.")
                val bytes = runBlocking { assistant.swarm.file(id) } ?: throw Stop(404, "This file isn't here yet. Open Swarm on the device it was made on.")
                // Only what really is a picture or sound is ever shown or played. Anything else is saved, never part of this page.
                val picture = if (asked("show") != null) SwarmController.imageType(bytes) ?: SwarmController.soundType(bytes) ?: throw Stop(404, "That isn't a picture or sound.") else null
                if (picture == null) responseHeaders.set("Content-Disposition", "attachment; filename*=UTF-8''" + java.net.URLEncoder.encode(visible(asked("name") ?: "file").take(200), "UTF-8").replace("+", "%20").replace("*", "%2A"))
                answer(200, bytes, picture ?: "application/octet-stream")
            }
            name == "api/preview" -> {
                if (requestMethod != "GET") throw Stop(405, "Use GET.")
                val made = made(assistant().swarm.state.value.chats[asked("chat")], asked("spot").orEmpty()) ?: throw Stop(404, "That's gone.")
                // A place of its own, which can't reach this page or its cookie, even when it's opened by itself.
                answer(200, boxedPage(made.first.versions[made.second].code).encodeToByteArray(), "text/html; charset=utf-8", "sandbox allow-scripts allow-forms allow-modals; frame-ancestors 'self'")
            }
            name == "api/screen" -> {
                if (requestMethod != "GET") throw Stop(405, "Use GET.")
                val screen = runBlocking { screen(assistant(), asked("id")) }
                // Like a preview: a place of its own, held to what its service said it needs.
                answer(200, screen.html.encodeToByteArray(), "text/html; charset=utf-8", "${screen.policy}; sandbox allow-scripts allow-forms; frame-ancestors 'self'")
            }
            name == "api/browser" -> {
                if (requestMethod != "GET") throw Stop(405, "Use GET.")
                val watching = lives.find(assistant().person.value.userId, asked("live").orEmpty())?.watching?.takeIf { it.open && it.id == asked("id") } ?: throw Stop(409, "The browser was closed here.")
                watching.next(asked("n")?.toLongOrNull() ?: 0)?.let { answer(200, it) } ?: answer(204, ByteArray(0), "application/json")
            }
            name == "api/project-file" -> {
                mustBeOurs("application/octet-stream")
                val assistant = assistant()
                val bytes = requestBody.readNBytes(MAX_UPLOAD + 1)
                if (bytes.size > MAX_UPLOAD) throw Stop(413, "That's over 20 MB.")
                // Each is sent by itself, so the page says what the others became.
                val taken = asked("taken")?.split('/')?.filter { it.isNotEmpty() }?.toSet().orEmpty()
                answer(200, if (asked("as") == "skill") skillFile(visible(asked("name") ?: "file").take(200), bytes) else runBlocking { projectFile(assistant, asked("as").orEmpty(), asked("id").orEmpty(), visible(asked("name") ?: "file").take(200), asked("type")?.take(200)?.ifEmpty { null }, bytes, taken) })
            }
            name == "api/attach" -> {
                mustBeOurs("application/octet-stream")
                val assistant = assistant()
                val bytes = requestBody.readNBytes(MAX_UPLOAD + 1)
                if (bytes.size > MAX_UPLOAD) throw Stop(413, "That's over 20 MB.")
                answer(200, fileView(runBlocking { assistant.swarm.attach(visible(asked("name") ?: "file").take(200), asked("type")?.take(200)?.ifEmpty { null }, bytes) }))
            }
            name == "return" -> {
                // The cookie says whose sign-in this is, so nobody can finish theirs in someone else's assistant.
                val assistant = assistant()
                val url = config.publicUrl.newBuilder().encodedPath("${Config.PATH}/return").encodedQuery(requestURI.rawQuery).build()
                if (!assistant.doors.back(url)) assistant.problems.value = "That sign-in took too long, or was finished already. Try it again."
                move("${Config.PATH}/#connections")
            }
            name == "api/memories/find" -> {
                mustBeOurs("application/octet-stream")
                val assistant = assistant()
                val bytes = requestBody.readNBytes(MAX_UPLOAD + 1)
                if (bytes.size > MAX_UPLOAD) throw Stop(413, "That's over 20 MB. If it's a zip file, unzip it and choose memories.json.")
                // Without a name it's what they pasted.
                val from = asked("name")
                val raw = if (from == null) memoriesIn(bytes.decodeToString()) else memoriesInFile(visible(from).take(200), bytes)
                if (from == null && bytes.decodeToString().trim() == MEMORY_PROMPT) throw ChatException("That's the prompt. Send it to your other AI, then paste its answer here.")
                answer(200, foundView(raw, assistant.swarm.state.value.notes))
            }
            name.startsWith("api/") -> {
                mustBeOurs()
                val assistant = assistant()
                val what = name.removePrefix("api/")
                answer(200, runBlocking { act(resident(), assistant, what, body(if (what in LONG) 4_000_000 else 200_000)) } ?: JsonObject(emptyMap()))
            }
            else -> throw Stop(404, "There's nothing here.")
        }
    }

    /**
     * Something out on the web starts a watch. Whoever knows the address may, which is all it can do: what
     * they send is only ever shown to the AI as something from outside.
     */
    private fun HttpExchange.called(key: String) {
        if (requestMethod != "POST") throw Stop(405, "Use POST.")
        if (!Regex("[0-9a-f]{48}").matches(key)) throw Stop(404, "There's nothing here.")
        val bytes = requestBody.readNBytes(WatchEvent.MAX_TEXT + 1)
        if (bytes.size > WatchEvent.MAX_TEXT) throw Stop(413, "That's too long. Send at most ${WatchEvent.MAX_TEXT / 1024} KB.")
        val text = visible(bytes.decodeToString())
        val went = bot.all.filter { it.swarm.state.value.loaded }.firstNotNullOfOrNull { it.swarm.called(key, text) }
        when (went) {
            true -> answer(202, JsonObject(emptyMap()))
            false -> { responseHeaders.set("Retry-After", "3600"); throw Stop(429, "That's too often. Try again in an hour.") }
            // It may be someone's who hasn't unlocked theirs yet. Who can't be said.
            null -> { if (bot.someLocked) { responseHeaders.set("Retry-After", "300"); throw Stop(503, "Not now. Try again later.") }; throw Stop(404, "There's nothing here.") }
        }
    }

    /** Something in the address, after the question mark. */
    private fun HttpExchange.asked(name: String): String? = config.publicUrl.newBuilder().encodedQuery(requestURI.rawQuery).build().queryParameter(name)

    /** What was written at [spot] in a chat, and which version that is. */
    private fun made(chat: Conversation?, spot: String): Pair<Artifact, Int>? = artifacts(chat?.path().orEmpty()).firstNotNullOfOrNull { made -> made.versions.indexOfFirst { it.spot == spot }.takeIf { it >= 0 }?.let { made to it } }

    /**
     * Everything one tab shows, and then what's different, for as long as it
     * listens. `n` counts what it was sent: if it missed something, it gets it
     * all again. With `once` it's over after the first news, for networks that
     * hold an answer back until it's complete.
     */
    private fun HttpExchange.live(resident: Resident) {
        if (requestMethod != "GET") throw Stop(405, "Use GET.")
        val id = asked("id")?.takeIf { Regex("[0-9A-Za-z_-]{16,64}").matches(it) } ?: throw Stop(400, "Something's missing: id.")
        val live = lives.find(resident.userId, id) ?: lives.open(resident.userId, id, Seat(asked("chat"), asked("project")))
        val me = Any()
        live.listener = me
        live.wake()
        val once = asked("once") != null
        val start = System.nanoTime()
        if (!once) {
            responseHeaders.set("X-Accel-Buffering", "no")
            start("text/event-stream; charset=utf-8", POLICY)
            sendResponseHeaders(200, 0)
        }
        try {
            // So that the page knows at once whether anything on the way holds this back.
            if (!once) say(":\n\n")
            // Only one connection at a time changes what the tab is known to have.
            live.sending.withLock {
                if (asked("n")?.toLongOrNull() != live.times || live.times == 0L) { live.sent = null; live.times = 0 }
                var said = System.nanoTime()
                var seen: List<Any?>? = null
                while (live.listener === me) {
                    val assistant = resident.open.value
                    val at = System.nanoTime()
                    if (assistant != null && !assistant.swarm.state.value.loaded && at - start < LOADING_MS * 1_000_000) { Thread.sleep(20); continue }
                    val now = if (assistant == null) listOf(null, resident.changing, resident.openers) else listOf(resident.openers, resident.keptHere, resident.alone, bot.keeper.tpm, assistant.swarm.state.value, assistant.person.value, assistant.questions.value, assistant.problems.value, live.seat)
                    if (seen == null || now.size != seen!!.size || now.indices.any { now[it] !== seen!![it] }) {
                        seen = now
                        // They may have signed out somewhere else meanwhile.
                        if (cookie?.let(sessions::who) != resident.userId) return
                        val view = if (assistant == null) lockedView(resident, config) else view(resident, assistant, config, bot.keeper.tpm, live, System.currentTimeMillis())
                        val first = live.sent == null
                        val change = patch(live.sent, view)
                        if (change != null) {
                            live.sent = view
                            live.times++
                            val news = buildJsonObject { put("n", live.times); if (first) put("first", true); put("build", BUILD); put("is", change) }
                            if (once) return answer(200, news)
                            say("data: $news\n\n")
                            said = at
                        }
                    }
                    if (at - said > (if (once) 25 else 10) * 1_000_000_000L) {
                        if (once) return answer(204, ByteArray(0), "application/json")
                        if (cookie?.let(sessions::who) != resident.userId) return
                        say(":\n\n")
                        said = at
                    }
                    live.heardAt = at
                    live.rest(200)
                }
                if (once) answer(204, ByteArray(0), "application/json")
            }
        } catch (e: java.io.IOException) {
            // They went away. What was sent last may not have got there, which they'll say when they're back.
        } finally {
            if (live.listener === me) live.listener = null
        }
    }

    private fun HttpExchange.say(text: String) {
        responseBody.write(text.encodeToByteArray())
        responseBody.flush()
    }

    /** Answers once there's something the page doesn't have, or after a while anyway. */
    private fun HttpExchange.state(resident: Resident) {
        val has = requestURI.query?.substringAfter("since=", "")
        val start = System.nanoTime()
        val until = start + 25_000_000_000
        var seen: List<Any?>? = null
        while (true) {
            // Another one, or none, once it's locked or gets a new key.
            val assistant = resident.open.value
            // It would look as if nothing was set up. If it can't be read at all, the page says why.
            if (assistant != null && !assistant.swarm.state.value.loaded && System.nanoTime() - start < LOADING_MS * 1_000_000) { Thread.sleep(20); continue }
            val now = if (assistant == null) listOf(null, resident.changing, resident.openers) else listOf(resident.openers, resident.keptHere, bot.keeper.tpm, assistant.swarm.state.value, assistant.person.value, assistant.questions.value, assistant.problems.value)
            if (seen == null || now.size != seen!!.size || now.indices.any { now[it] !== seen!![it] }) {
                seen = now
                val state = if (assistant == null) lockedView(resident, config) else view(resident, assistant, config, bot.keeper.tpm)
                val version = sha256(state.toString()).take(16)
                if (version != has) return answer(200, JsonObject(state + ("version" to JsonPrimitive(version))))
            }
            if (System.nanoTime() > until) return answer(204, ByteArray(0), "application/json")
            Thread.sleep(200)
        }
    }

    /** Who may open someone's assistant. */
    private suspend fun lock(r: Resident, what: String, b: JsonObject): JsonObject? {
        fun need(name: String) = b.text(name)?.ifEmpty { null } ?: throw Stop(400, "Something's missing: $name.")
        fun known(id: String) = buildJsonObject { put("id", id) }
        when (what) {
            "open" -> if (!bot.unlock(r, need("id"), need("secret"))) throw Stop(403, if (b.text("id") == Resident.RECOVERY) "That isn't your recovery code." else "This browser can't open it any more. Use another one, or your recovery code.")
            "mine" -> return known(bot.keepWithThem(r, need("name"), need("secret"), need("code")))
            "add" -> return known(r.add(need("name"), need("secret")))
            "alone" -> { val on = b.flag("on") == true; r.alone(on); try { bot.keeper.look() } catch (_: java.io.IOException) { /* It tries again by itself. */ } }
            "remove" -> r.remove(need("id"))
            "code" -> r.recovery(need("code"))
            else -> throw Stop(404, "There's nothing here.")
        }
        return null
    }

    private suspend fun act(resident: Resident, a: Assistant, what: String, b: JsonObject): JsonObject? {
        val swarm = a.swarm
        /** For a path, which may have spaces at its ends. */
        fun raw(name: String) = b.text(name)?.ifEmpty { null } ?: throw ChatException("Something's missing: $name.")
        fun need(name: String) = b.text(name)?.trim()?.ifEmpty { null } ?: throw ChatException("Something's missing: $name.")
        fun on() = b.flag("on") == true
        fun texts(name: String) = b.list(name).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        /** From the tab that asks, with what it has open. */
        fun <T> here(work: SwarmController.() -> T): T = (lives.find(a.person.value.userId, b.text("live").orEmpty()) ?: throw Stop(409, "The server just restarted. Try again in a moment.")).act(swarm, work)
        fun chat(id: String = need("id")) = swarm.state.value.chats[id] ?: throw ChatException("That chat is gone.")
        fun message(chat: Conversation = chat(need("chat"))) = chat.messages.firstOrNull { it.id == b.text("message") } ?: throw ChatException("That message is gone.")
        fun call(): Triple<Message, Int, Int> = message().let { m -> Triple(m, b.number("step")?.toInt() ?: -1, b.number("call")?.toInt() ?: -1) }.also { (m, step, call) -> if (m.steps.getOrNull(step)?.calls?.getOrNull(call) == null) throw ChatException("That's gone.") }
        /** The chat that's also in Matrix has its own way of answering. */
        fun SwarmController.ours() = if (state.value.openId == a.person.value.chatId) a.again() else null
        fun model() = ModelRef(need("provider"), need("model").take(200), b.text("device"), effort = b.text("effort").orEmpty().takeIf { it in EFFORTS }.orEmpty())
        fun safely(url: String) { if (isExposed(url)) throw ChatException("That address isn't encrypted, so your key and chats could be read on the way. Use https.") }
        when (what) {
            "chat" -> a.type(need("text").take(50_000))
            "stop" -> a.stop()
            "fresh" -> { a.fresh(); here { open(a.person.value.chatId) } }
            "answer" -> {
                val q = a.questions.value.firstOrNull { it.key == b.text("key") } ?: throw ChatException("That's already been settled.")
                a.answer(q, when (b.text("answer")) { "yes" -> Answer.ONCE; "always" -> Answer.ALWAYS; else -> Answer.NO }, filledIn(q.what, b))
            }

            // What a tab looks at
            "open" -> here { open(b.text("id"), b.text("message")) }
            "open/project" -> here { openProject(b.text("id")) }
            "open/lead" -> here { openCoordinator(need("id")) }
            "open/channel" -> here { openChannel(need("id")) }
            "open/solo" -> here { goSolo(on()) }
            // For the chat that's open, or in place of what's sent along.
            "models" -> return here {
                val s = state.value
                if (b.flag("other") == true) return@here modelsView(s, if (b.text("model") == null) null else model())
                val thread = s.open?.takeIf { it.isThread && s.onTeam(it) }
                modelsView(s, if (thread?.follows == true) null else s.model ?: s.picked, thread?.let { s.project(it.projectId) }?.let { "project" to s.threadDefault(it) })
            }
            // What the assistant and its tasks use is only changed in its own chat, and in Settings.
            // Without a model, a thread goes back to what its project has for them.
            "pick" -> here { if (b.text("model") == null) state.value.open?.let { setThreadModel(it.id, null) } else pickModel(model(), usual = state.value.openId == a.person.value.chatId) }
            "folder" -> here {
                val on = b.text("on")
                val folder = b.text("folder")
                if (folder != null && state.value.settings.devices.none { it.id == on && folder in it.folders }) throw ChatException("That folder isn't shared any more.")
                workIn(folder, on)
            }

            // Saying something
            "say" -> {
                val files = b.list("files").orEmpty().map { json.decodeFromJsonElement(Attachment.serializer(), it) }
                if (files.any { !FILE_ID.matches(it.id) }) throw Stop(400, "That isn't a file.")
                val text = b.text("text").orEmpty().take(200_000)
                val plain = b.flag("research") != true && b.flag("review") != true && b.flag("plan") != true && b.text("skill") == null
                here {
                    // The chat that's also in Matrix has its own way of answering, with tasks and what was said there.
                    if (state.value.openId == a.person.value.chatId && plain && state.value.model != null) { if (text.isNotBlank() || files.isNotEmpty()) a.type(text, files) }
                    else if (!begin(text, files, b.flag("research") == true, b.flag("review") == true, b.text("skill"), b.flag("plan") == true) && state.value.alert == null) throw ChatException("That couldn't be sent. Try again.")
                }
            }
            "edit" -> here { if (!edit(message(state.value.open ?: throw ChatException("That chat is gone.")), need("text"), ours()) && state.value.alert == null) throw ChatException("That couldn't be sent. Wait for the reply to end.") }
            "retry" -> here { if (!retry(message(state.value.open ?: throw ChatException("That chat is gone.")), ours()) && state.value.alert == null) throw ChatException("That couldn't be sent. Wait for the reply to end.") }
            "undo" -> here { undo(need("chat"), need("message")) }
            "pull" -> {
                val what = PullAct.entries.firstOrNull { it.name == b.text("act") } ?: throw Stop(400, "That can't be done.")
                swarm.panel(chat().id, PanelAsk.Pull(what, need("repository"), b.number("number")?.toInt() ?: throw Stop(400, "Something's missing: number.")))
            }
            "bench/changes" -> return benchView(swarm.panel(chat().id, PanelAsk.Changes), "")
            "bench/change" -> return benchView(swarm.panel(chat().id, PanelAsk.Change(raw("key"), raw("path"))), raw("path"))
            "bench/folder" -> return benchView(swarm.panel(chat().id, PanelAsk.Folder(raw("key"), b.text("path").orEmpty())), "")
            "bench/file" -> return benchView(swarm.panel(chat().id, PanelAsk.File(raw("key"), raw("path"))), raw("path"))
            "bench/save" -> return benchView(swarm.panel(chat().id, PanelAsk.Save(raw("key"), raw("path"), b.text("text").orEmpty(), b.text("over"))), "")
            "bench/runs" -> return benchView(swarm.panel(chat().id, PanelAsk.Runs), "")
            "bench/run" -> return benchView(swarm.panel(chat().id, PanelAsk.Run(raw("key"), raw("command"), b.text("at"))), "")
            "bench/start" -> return benchView(swarm.panel(chat().id, PanelAsk.Start(raw("key"), raw("command"), (b.number("port") ?: 0).coerceIn(0, 99_999).toInt())), "")
            "bench/output" -> return benchView(swarm.panel(chat().id, PanelAsk.Output(raw("run"), b.number("from") ?: 0)), "")
            "bench/stop" -> return benchView(swarm.panel(chat().id, PanelAsk.Stop(raw("run"))), "")
            "bench/show" -> return benchView(swarm.panel(chat().id, PanelAsk.Show(raw("run"))), "")
            "bench/inks" -> return buildJsonObject { put("inks", codeView(b.text("text").orEmpty().take(MOST_COLOURED), raw("path").substringAfterLast('.', ""))) }
            "bench/send" -> here {
                if (state.value.openId != chat().id) throw ChatException("That chat isn't open any more.")
                val notes = b.list("notes").orEmpty().take(200).mapNotNull { n ->
                    (n as? JsonObject)?.let { one -> one.text("text")?.takeIf { it.isNotBlank() }?.let { LineNote("", one.text("file").orEmpty().take(1000), one.number("line")?.toInt(), one.flag("old") == true, one.text("code").orEmpty().take(1000), it.take(4000)) } }
                }
                if (notes.isEmpty()) throw ChatException("There were no comments.")
                if (!send(notes.written()) && state.value.alert == null) throw ChatException("That couldn't be sent. Try again.")
            }
            "version" -> here { showVersion(need("message")) }
            "halt" -> here { stop() }
            "carry" -> here { carryOn(need("id")) }
            "team/stop" -> swarm.stopTeam(need("id"))
            "thread/stop" -> swarm.stopThread(need("id"))
            "call" -> { val (m, step, call) = call(); return callDetails(m.steps[step].calls[call]) }
            "call/answer" -> {
                val (m, step, call) = call()
                if (!m.steps[step].calls[call].asking) throw ChatException("That's already been settled.")
                swarm.answer(m, step, call, when (b.text("answer")) { "yes" -> Answer.ONCE; "always" -> Answer.ALWAYS; else -> Answer.NO }, filledIn(m.steps[step].calls[call], b))
            }
            "made" -> {
                val (made, at) = made(chat(need("chat")), need("spot")) ?: throw ChatException("That's gone.")
                return madeView(made, if (b.flag("newest") == true) made.versions.lastIndex else at)
            }

            // Chats
            "search" -> return buildJsonObject {
                putAll("found", searchChats(swarm.state.value.chats.values.filter { !it.isWatch }, need("text").take(200)).take(100).map { hit -> buildJsonObject { put("id", hit.chat.id); put("message", hit.messageId); put("snippet", hit.snippet?.let(::visible)) } })
            }
            "chat/rename" -> swarm.rename(need("id"), need("title").take(200))
            "chat/move" -> swarm.moveChat(chat().id, b.text("project")?.also { if (swarm.state.value.project(it) == null) throw ChatException("That project is gone.") })
            "chat/remind" -> swarm.remind(need("id"), b.number("at")?.takeIf { it > System.currentTimeMillis() })
            "chat/archive" -> swarm.archive(need("id"), on())
            "chat/delete" -> swarm.delete(need("id"))
            "read" -> swarm.read(need("id"))
            "fold" -> swarm.foldGroup((b.text("name") ?: throw Stop(400, "Something's missing: name.")).take(200), on())
            "group/rename" -> swarm.renameGroup(need("name"), b.text("to").orEmpty().take(Project.MAX_GROUP))

            "task" -> {
                val plan = Plan(need("start").take(16), Repeat.entries.firstOrNull { it.name == b.text("repeat") } ?: Repeat.ONCE, b.number("every")?.toInt() ?: 1, b.list("days").orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.let(Plan::day) }.toSet())
                val task = Task(title = need("title"), instructions = need("instructions"), plan = plan, sites = WatchExtra.sitesIn(b.text("sites").orEmpty().take(5_000)) ?: throw ChatException("Write websites like example.com, one to a line.")).let { t -> b.text("id")?.let { t.copy(id = it) } ?: t }
                a.save(task)?.let { throw ChatException(it) }
            }
            "task/pause" -> a.pause(need("id"), on())
            "task/run" -> a.runNow(need("id"))?.let { throw ChatException(it) }
            "task/delete" -> a.delete(need("id"))

            "provider" -> {
                val url = normaliseBaseUrl(need("url")) ?: throw ChatException("That address isn't valid. It should look like https://api.openai.com/v1.")
                safely(url)
                val before = swarm.state.value.settings.providers.firstOrNull { it.id == b.text("id") }
                swarm.saveProvider((before ?: Provider(newId(), "", "")).copy(name = need("name").take(60), baseUrl = url, on = before?.takeIf { it.baseUrl == url }?.on), b.text("key"), b.flag("unlisted") == true)
            }
            "provider/refresh" -> swarm.state.value.settings.near.firstOrNull { it.id == b.text("id") }?.let { swarm.refreshModels(it) }
            "provider/hide" -> b.text("model").let { model -> if (model == null) swarm.hideModels(need("id"), on()) else swarm.hideModel(need("id"), model.take(200), on()) }
            "provider/remove" -> swarm.removeProvider(need("id"))
            "model" -> swarm.pickModel(model())

            "server" -> {
                val url = normaliseServerUrl(need("url")) ?: throw ChatException("That address isn't valid.")
                safely(url)
                val before = swarm.state.value.settings.servers.firstOrNull { it.id == b.text("id") }
                val server = (before ?: ToolServer(name = "", url = url)).copy(name = need("name").take(60), url = url, preset = before?.preset ?: b.text("preset"))
                return connect(a) { open -> swarm.connect(server, b.text("key"), b.flag("again") == true, open = open) }
            }
            "server/permit" -> {
                val may = Permission.entries.firstOrNull { it.name == b.text("may") } ?: throw Stop(400, "Something's missing: may.")
                swarm.permit(need("id"), may, b.list("tools")?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull })
            }
            "server/tools" -> {
                fun now() = swarm.state.value.settings.servers.firstOrNull { it.id == b.text("id") } ?: throw ChatException("That one isn't connected any more.")
                // It may have more than when it was connected. If it can't be asked now, there's what it had.
                val problem = try { now().takeIf { it.on }?.let { swarm.refreshTools(it) }; null } catch (e: ChatException) { e.message }
                return buildJsonObject { putAll("tools", toolsView(now())); put("problem", problem) }
            }
            "screen/open" -> { val s = screen(a, b.text("id")); return JsonObject(s.facts() + ("title" to JsonPrimitive(s.title)) + ("reaches" to texts(s.reaches))) }
            "screen/ask" -> {
                val s = screen(a, b.text("id"))
                val said = swarm.service(ServiceAsk(s.server, screenMethod(b.text("method")), b["params"] as? JsonObject ?: JsonObject(emptyMap()), b.flag("agreed") == true))
                return buildJsonObject { said.result?.let { put("result", it) }; said.agree?.let { put("agree", it) } }
            }
            "offers" -> return buildJsonObject { putAll("offers", swarm.offers().map { o ->
                buildJsonObject { put("server", o.server); put("from", visible(o.from)); put("kind", o.kind.name); put("name", o.name); put("title", o.title); put("about", o.about); put("form", formView(Form(visible(o.from), listOf(o.title, o.about).filter { it.isNotBlank() }.joinToString("\n"), o.fields))) }
            }) }
            "offers/take" -> {
                val kind = ServiceOffer.Kind.entries.firstOrNull { it.name == b.text("kind") } ?: throw Stop(400, "Something's missing: kind.")
                val offer = swarm.offers().firstOrNull { it.server == need("server") && it.kind == kind && it.name == need("name") } ?: throw ChatException("That isn't there any more.")
                val (text, files) = swarm.take(offer, filled(b["filled"] as? JsonObject))
                return buildJsonObject { put("text", text); putAll("files", files.map(::fileView)) }
            }
            "server/switch" -> swarm.switchServer(need("id"), on())
            "server/remove" -> swarm.removeServer(need("id"))
            "vault" -> swarm.connectVault(need("token").take(50_000))
            "vault/remove" -> swarm.disconnectVault()
            "connect/cancel" -> connecting.remove(a.person.value.userId)?.cancel()

            "settings" -> {
                b.text("instructions")?.let { swarm.setInstructions(it.take(20_000)) }
                b.flag("memory")?.let(swarm::useMemory)
                b.flag("learn")?.let(swarm::learn)
                b.number("learnLimit")?.let(swarm::setLearnLimit)
                b.flag("routine")?.let(swarm::allowRoutine)
                b.flag("webPages")?.let(swarm::allowWebPages)
                b.number("limit")?.let { limit -> a.change { it.copy(limit = limit.coerceIn(0, 1_000_000_000)) } }
                b.text("zone")?.let { zone ->
                    val to = runCatching { ZoneId.of(zone) }.getOrNull() ?: throw ChatException("That isn't a time zone.")
                    // The browser says where they are the first time. After that it's theirs to choose.
                    if (b.flag("guess") != true || a.person.value.zone == null) a.moveTo(to)
                }
            }
            "watch/pause" -> swarm.pauseWatch(need("id"), on())
            // Without a model, it goes back to what it follows.
            "watch/model" -> swarm.setWatchModel(need("id"), if (b.text("model") == null) null else model())
            "watch/default" -> swarm.setWatchDefault(need("id"), if (b.text("model") == null) null else model())
            "watch/run" -> swarm.runWatch(need("id"))
            "memories" -> return memoriesView(swarm.state.value)
            "memory" -> {
                val text = need("text")
                if (text.length > MAX_NOTE) throw ChatException("That's too long. Keep it under $MAX_NOTE characters.")
                val now = swarm.state.value.notes
                if (now.size >= MAX_NOTES && now.none { it.id == b.text("id") || it.text == text }) throw ChatException("Memory is full. Delete something first.")
                // Saying one again can still be to have it used in every chat.
                swarm.saveNote(text, b.text("id") ?: now.firstOrNull { it.text == text }?.id, b.flag("core"))
            }
            "memories/add" -> {
                val all = texts("texts")
                val room = (MAX_NOTES - swarm.state.value.notes.size).coerceAtLeast(0)
                if (all.size > room) throw ChatException("There's only room for $room more.")
                swarm.addNotes(all)
            }
            "memories/always" -> swarm.useNotesAlways(texts("ids").toSet(), on())
            "memories/remove" -> swarm.deleteNotes(texts("ids"))
            "grant/remove" -> b.list("grant")?.map { (it as? JsonPrimitive)?.contentOrNull.orEmpty() }?.let { grant -> a.change { it.copy(allowed = it.allowed - setOf(grant)) }; swarm.revoke(grant) }

            "matrix" -> {
                val home = swarm.findHomeserver(config.publicUrl.toString())
                if (!home.browser) throw ChatException("This homeserver only lets apps sign in with a password, and yours shouldn't be typed here. Set this up from the Swarm app instead.")
                return connect(a) { open -> swarm.signInTo(home, a.person.value.userId, null, open) }
            }
            "matrix/leave" -> swarm.signOutOfMatrix()
            "check" -> swarm.askAgain()
            "check/accept" -> swarm.acceptCheck()
            "check/confirm" -> swarm.confirmCheck()
            "check/leave" -> swarm.leaveCheck(b.flag("different") == true)

            "link" -> swarm.invite()
            "link/end" -> swarm.endInvite()
            "device/remove" -> swarm.unlink(need("id"))
            "device/show" -> swarm.showDevice(need("id"))
            "device/auto" -> swarm.linkByItself(on())
            "device/chats" -> swarm.syncChats(need("id"), on())

            "browser/open" -> {
                val live = lives.find(a.person.value.userId, b.text("live").orEmpty()) ?: throw Stop(409, "The server just restarted. Try again in a moment.")
                val now = Watching(swarm, need("place").take(200), b.text("chat")?.let { chat(it).id })
                live.watching.also { live.watching = now }?.close()
                return buildJsonObject { put("id", now.id) }
            }
            "browser/do", "browser/hold", "browser/close" -> {
                val watching = lives.find(a.person.value.userId, b.text("live").orEmpty())?.watching?.takeIf { it.open && it.id == b.text("id") } ?: if (what == "browser/close") return null else throw Stop(409, "The browser was closed here.")
                when (what) { "browser/do" -> watching.does(b.list("all").orEmpty().mapNotNull { it as? JsonObject }); "browser/hold" -> watching.hold(on()); else -> watching.close() }
            }
            "room" -> bot.ensureRoom(resident)
            "dismiss" -> { swarm.dismissAlert(); a.problems.value = null }
            else -> return projectAction(a, what, b, config.page, ::model) ?: settingsAction(a, what, b) ?: throw Stop(404, "There's nothing here.")
        }
        return null
    }

    /** Starts something that may need the person to sign in elsewhere, and gives the page to send them to if it does. */
    private suspend fun connect(a: Assistant, begin: ((String) -> Boolean) -> SwarmController.Connecting): JsonObject? {
        val page = CompletableDeferred<String>()
        val user = a.person.value.userId
        connecting.remove(user)?.cancel()
        // The address comes from the other service, so it could be anything.
        val now = begin { url -> (url.startsWith("https://") || url.startsWith("http://")).also { if (it) page.complete(url) } }
        connecting[user] = now
        return coroutineScope {
            val result = async { now.result() }
            try {
                withTimeoutOrNull(100_000) {
                    select {
                        page.onAwait { url -> now.watched = false; buildJsonObject { put("open", url) } }
                        result.onAwait { problem -> connecting.remove(user, now); if (problem != null) throw problem else JsonObject(emptyMap()) }
                    }
                } ?: run { now.cancel(); throw ChatException("That took too long. Try again.") }
            } finally {
                result.cancel()
            }
        }
    }

    private companion object {
        const val POLICY = "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' blob:; media-src 'self'; font-src 'self'; connect-src 'self'; frame-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"
        /** How files are known: by their SHA-256. */
        val FILE_ID = Regex("[0-9a-f]{64}")
        /** What may hold whole documents. */
        val LONG = setOf("memories/add", "doc/save", "say", "edit", "guide/save", "skill/save", "draft/send", "screen/ask", "bench/save", "bench/inks", "bench/send")
        const val COOKIE = "swarm"
        /** How long reading what's saved may take before the page is told. */
        const val LOADING_MS = 15_000L
        /** As much as a picked file may be, the same as in the apps. */
        const val MAX_UPLOAD = 20 * 1024 * 1024
        /** In front of the cookie of someone who has gone to the homeserver to sign in. */
        const val TRYING = "try_"
        val FILES = mapOf("" to "text/html; charset=utf-8", "swarm.png" to "image/png", "app.css" to "text/css; charset=utf-8") +
            listOf("app.js", "icons.js", "parts.js", "screen.js", "chat.js", "code.js", "terminal.js", "projects.js", "desk.js", "settings.js", "browser.js", "memories.js").associateWith { "text/javascript; charset=utf-8" } +
            listOf("regular", "medium", "semibold", "italic", "mono_regular").associate { "font/geist_$it.ttf" to "font/ttf" }
        private fun read(name: String) = Web::class.java.getResourceAsStream(if (name == "swarm.png") "/swarm.png" else if (name == "screen.js") "/screen.js" else "/web/${name.ifEmpty { "index.html" }}")!!.use { it.readBytes() }
        /** Changes with the page, so that one left open knows it's an old one. */
        val BUILD = sha256(FILES.keys.filter { !it.startsWith("font/") }.joinToString("") { sha256(java.util.Base64.getEncoder().encodeToString(read(it))) }).take(12)
    }
}
