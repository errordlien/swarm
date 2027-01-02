package app.swarm.server

import app.swarm.core.Answer
import app.swarm.core.ChatException
import app.swarm.core.MAX_NOTE
import app.swarm.core.MAX_NOTES
import app.swarm.core.MEMORY_PROMPT
import app.swarm.core.EFFORTS
import app.swarm.core.ModelRef
import app.swarm.core.NoModelListException
import app.swarm.core.Permission
import app.swarm.core.Plan
import app.swarm.core.Provider
import app.swarm.core.Repeat
import app.swarm.core.SwarmController
import app.swarm.core.ToolServer
import app.swarm.core.isExposed
import app.swarm.core.memoriesIn
import app.swarm.core.memoriesInFile
import app.swarm.core.newId
import app.swarm.core.normaliseBaseUrl
import app.swarm.core.normaliseServerUrl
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

    private fun HttpExchange.answer(status: Int, bytes: ByteArray, type: String) {
        responseHeaders.apply {
            set("Content-Type", type)
            set("Cache-Control", "no-store")
            set("X-Content-Type-Options", "nosniff")
            set("Referrer-Policy", "no-referrer")
            set("Cross-Origin-Opener-Policy", "same-origin")
            set("Cross-Origin-Resource-Policy", "same-origin")
            set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'")
        }
        sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) responseBody.write(bytes)
    }

    private fun HttpExchange.answer(status: Int, text: String, type: String) = answer(status, text.encodeToByteArray(), "$type; charset=utf-8")
    private fun HttpExchange.answer(status: Int, body: JsonObject) = answer(status, body.toString(), "application/json")

    private fun HttpExchange.move(to: String) {
        responseHeaders.set("Location", to)
        answer(303, ByteArray(0), "text/plain")
    }

    private fun HttpExchange.body(limit: Int): JsonObject {
        val bytes = requestBody.readNBytes(limit + 1)
        if (bytes.size > limit) throw Stop(413, "That's too long.")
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
                val file = name.ifEmpty { "index.html" }
                answer(200, Web::class.java.getResourceAsStream(if (file == "swarm.png") "/swarm.png" else "/web/$file")!!.readBytes(), FILES.getValue(name))
            }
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
            name == "api/file" -> {
                if (requestMethod != "GET") throw Stop(405, "Use GET.")
                val assistant = assistant()
                val id = requestURI.query?.substringAfter("id=", "").orEmpty()
                // Only what's in the chat on this page.
                val file = assistant.swarm.state.value.chats[assistant.person.value.chatId]?.messages.orEmpty().flatMap(Assistant::made).firstOrNull { it.id == id }
                val bytes = file?.let { runBlocking { assistant.swarm.file(it.id) } } ?: throw Stop(404, "That file is gone.")
                // Always saved, never shown as part of this page.
                responseHeaders.set("Content-Disposition", "attachment; filename*=UTF-8''" + java.net.URLEncoder.encode(file.name, "UTF-8").replace("+", "%20").replace("*", "%2A"))
                answer(200, bytes, "application/octet-stream")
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
                val from = config.publicUrl.newBuilder().encodedQuery(requestURI.rawQuery).build().queryParameter("name")
                val raw = if (from == null) memoriesIn(bytes.decodeToString()) else memoriesInFile(visible(from).take(200), bytes)
                if (from == null && bytes.decodeToString().trim() == MEMORY_PROMPT) throw ChatException("That's the prompt. Send it to your other AI, then paste its answer here.")
                answer(200, foundView(raw, assistant.swarm.state.value.notes))
            }
            name.startsWith("api/") -> {
                mustBeOurs()
                val assistant = assistant()
                val what = name.removePrefix("api/")
                answer(200, runBlocking { act(resident(), assistant, what, body(if (what == "memories/add") 4_000_000 else 200_000)) } ?: JsonObject(emptyMap()))
            }
            else -> throw Stop(404, "There's nothing here.")
        }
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
        fun need(name: String) = b.text(name)?.trim()?.ifEmpty { null } ?: throw ChatException("Something's missing: $name.")
        fun on() = b.flag("on") == true
        fun texts(name: String) = b.list(name).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        fun model() = ModelRef(need("provider"), need("model").take(200), b.text("device"))
        fun model() = ModelRef(need("provider"), need("model").take(200), b.text("device"), effort = b.text("effort").orEmpty().takeIf { it in EFFORTS }.orEmpty())
        fun safely(url: String) { if (isExposed(url)) throw ChatException("That address isn't encrypted, so your key and chats could be read on the way. Use https.") }
        when (what) {
            "chat" -> a.type(need("text").take(50_000))
            "stop" -> a.stop()
            "fresh" -> a.fresh()
            "answer" -> {
                val q = a.questions.value.firstOrNull { it.key == b.text("key") } ?: throw ChatException("That's already been settled.")
                a.answer(q, when (b.text("answer")) { "yes" -> Answer.ONCE; "always" -> Answer.ALWAYS; else -> Answer.NO })
            }

            "task" -> {
                val plan = Plan(need("start").take(16), Repeat.entries.firstOrNull { it.name == b.text("repeat") } ?: Repeat.ONCE, b.number("every")?.toInt() ?: 1, b.list("days").orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.let(Plan::day) }.toSet())
                val task = Task(title = need("title"), instructions = need("instructions"), plan = plan).let { t -> b.text("id")?.let { t.copy(id = it) } ?: t }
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
                return connect(a) { open -> swarm.connect(server, b.text("key"), b.flag("again") == true, open) }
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

            "room" -> bot.ensureRoom(resident)
            "dismiss" -> { swarm.dismissAlert(); a.problems.value = null }
            else -> throw Stop(404, "There's nothing here.")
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
        const val COOKIE = "swarm"
        /** How long reading what's saved may take before the page is told. */
        const val LOADING_MS = 15_000L
        /** As much as a picked file may be, the same as in the apps. */
        const val MAX_UPLOAD = 20 * 1024 * 1024
        /** In front of the cookie of someone who has gone to the homeserver to sign in. */
        const val TRYING = "try_"
        val FILES = mapOf(
            "" to "text/html; charset=utf-8", "app.js" to "text/javascript; charset=utf-8", "memories.js" to "text/javascript; charset=utf-8", "app.css" to "text/css; charset=utf-8", "swarm.png" to "image/png",
        )
    }
}
