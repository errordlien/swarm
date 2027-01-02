package app.swarm.core

import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.EmptyCoroutineContext

/** A tool as its server describes it. */
@Serializable
data class ServerTool(val name: String, val title: String? = null, val description: String = "", val schema: JsonObject = JsonObject(emptyMap()),
    /** The server says it only looks and changes nothing. That's its word: nothing checks it. */
    val reads: Boolean = false,
    /** Where the server has its own screen for what this comes back with, for a [Screen]. */
    val screen: String? = null,
    /** Only for that screen to use, and not for models. Or the other way round. */
    val onlyScreens: Boolean = false, val onlyModels: Boolean = false,
)

/** What a tool may do. */
@Serializable
enum class Permission {
    /** Run whenever a model wants to. */
    ALLOW,
    /** Go ahead with what's routine and ask about the rest. Only where Swarm knows the tools: see [ToolServer.known]. */
    AUTO,
    /** Ask the person each time. */
    ASK,
    /** Models don't get to see it. */
    OFF,
}

/** Which of a server's tools may do what. */
@Serializable
data class ToolRules(
    /** For every tool that isn't in [each], and so for those the server adds later. */
    val all: Permission,
    /** By the server's own name for the tool. */
    val each: Map<String, Permission> = emptyMap(),
) {
    fun of(tool: String) = each[tool] ?: all

    /** With [permission] for [tools], or for all of them, whatever was said before. */
    fun with(permission: Permission, tools: Collection<String>?) =
        if (tools == null) ToolRules(permission) else copy(each = (each + tools.associateWith { permission }).filterValues { it != all })

    /** For another address, which may be someone else's: nothing is allowed there yet. */
    fun elsewhere(): ToolRules {
        fun less(may: Permission) = if (may == Permission.ALLOW || may == Permission.AUTO) Permission.ASK else may
        return ToolRules(less(all), each.mapValues { less(it.value) }.filterValues { it != less(all) })
    }
}

/** A Model Context Protocol server: a set of tools at a web address. */
@Serializable
data class ToolServer(
    val id: String = newId(),
    val name: String,
    val url: String,
    val on: Boolean = true,
    /** Ask before each use of its tools. With [rules] it's true if any of them isn't allowed: a Swarm from before those only knows this. */
    val asks: Boolean = true,
    /** What it offered last time. */
    val tools: List<ServerTool> = emptyList(),
    /** Which of [serverPresets] it came from, if any. */
    val preset: String? = null,
    /** For services that only let in apps they know. */
    val client: OwnClient? = null,
    /** Only for Microsoft 365: shared mailboxes the person named, as [mailboxes] tidies them. No others can be read. */
    val mailboxes: List<String> = emptyList(),
    /** Only for Microsoft 365: what it may do there besides reading, as names of [MicrosoftPart]s. */
    val parts: Set<String> = emptySet(),
    /** What each tool may do, once the person has said. It never goes back to null, so other devices can tell that from an older Swarm leaving it out. */
    val rules: ToolRules? = null,
    /** It's this program, on this computer, and [url] only stands in for it. Never synced: see [Program]. */
    val program: Program? = null,
) {
    /** It means something else on any other device, or nothing. */
    internal val onlyHere: Boolean get() = program != null || isThisDevice(url)

    /** Whether it's one whose tools Swarm knows, at its own address: GitHub's, and those that only look up public documentation. */
    val known: Boolean get() = (preset == GITHUB || preset in DOCS) && serverPresets.any { it.id == preset && it.url == url }

    fun permission(tool: String): Permission = (rules?.of(tool) ?: if (!asks) Permission.ALLOW else if (known) Permission.AUTO else Permission.ASK)
        .let { if (it == Permission.AUTO && !known) Permission.ASK else it }

    /** It's the same one from anywhere, rather than something on this device or its home network. */
    val public: Boolean get() = url.toHttpUrlOrNull()?.let { !isLocalHost(it.host) } == true

    /** The tools models get to see. */
    val offered: List<ServerTool> get() = tools.filter { !it.onlyScreens && permission(it.name) != Permission.OFF }

    fun ruled(rules: ToolRules) = copy(rules = rules, asks = rules.all != Permission.ALLOW || rules.each.values.any { it != Permission.ALLOW })

    fun permit(permission: Permission, tools: Collection<String>?) = ruled((rules ?: ToolRules(permission(""))).with(permission, tools))
}

/** How to talk to one server, once that's been worked out. */
internal class McpSession(val version: String, val sessionId: String?, val tools: List<ServerTool>) {
    val modern get() = version >= MODERN
}

private const val MODERN = "2026-07-28"
/** Asked of servers that still want a handshake. They answer with the version they'd rather use. */
private const val HANDSHAKE = "2025-11-25"

/**
 * Speaks MCP over HTTP, and with [programs] also to ones that run on this
 * computer: both the 2026 version and the ones before it that start with a
 * handshake.
 */
internal class McpClient(http: OkHttpClient, private val programs: Programs? = null) {
    private val http = http.newBuilder().stayPut().build()
    private val ids = AtomicLong()

    private class Answer(val status: Int, val message: JsonObject?, val sessionId: String?) {
        val result get() = message?.get("result") as? JsonObject
        val error get() = message?.get("error") as? JsonObject
    }

    fun forget(serverId: String) { programs?.stop(serverId) }

    private suspend fun openProgram(server: ToolServer, key: String?): McpSession {
        val running = (programs ?: throw ChatException("${server.name} is a program on another device.")).start(server, key)
        // Two at once would both shake hands.
        val version = running.turn.withLock {
            running.version ?: run {
                // One that only speaks the 2026 version says no to this. The other way round, some would just stop.
                val hello = post(server, key, McpSession(HANDSHAKE, running.id, emptyList()), "initialize", HELLO)
                (hello.result?.text("protocolVersion") ?: MODERN).also {
                    if (it < MODERN) post(server, key, McpSession(it, running.id, emptyList()), "notifications/initialized", emptyMap(), notify = true)
                    running.version = it
                }
            }
        }
        val session = McpSession(version, running.id, emptyList())
        return McpSession(version, running.id, listTools(server, key, session, post(server, key, session, "tools/list", emptyMap())))
    }

    /** Works out which version the server speaks, and what tools it has. */
    suspend fun open(server: ToolServer, key: String?): McpSession {
        if (server.program != null) return openProgram(server, key)
        val modern = McpSession(MODERN, null, emptyList())
        val first = post(server, key, modern, "tools/list", emptyMap())
        if (first.result != null) return McpSession(MODERN, null, listTools(server, key, modern, first))
        val hello = post(
            server, key, McpSession(HANDSHAKE, null, emptyList()), "initialize", HELLO)
        val version = hello.result?.text("protocolVersion") ?: throw problem(hello.takeIf { it.error != null } ?: first)
        val session = McpSession(version, hello.sessionId, emptyList())
        post(server, key, session, "notifications/initialized", emptyMap(), notify = true)
        return McpSession(version, hello.sessionId, listTools(server, key, session, post(server, key, session, "tools/list", emptyMap())))
    }

    private suspend fun listTools(server: ToolServer, key: String?, session: McpSession, first: Answer): List<ServerTool> {
        val tools = mutableListOf<ServerTool>()
        var page = first
        repeat(MAX_PAGES) {
            val result = page.result ?: throw problem(page)
            (result["tools"] as? JsonArray).orEmpty().forEach { item ->
                val tool = item as? JsonObject ?: return@forEach
                val name = tool.text("name") ?: return@forEach
                val schema = tool["inputSchema"] as? JsonObject ?: JsonObject(mapOf("type" to JsonPrimitive("object")))
                // The spec says to leave out tools whose header rules don't make sense.
                if (session.modern && headerPaths(schema) == null) return@forEach
                val hints = tool["annotations"] as? JsonObject
                val meta = tool.obj("_meta")
                val ui = meta?.obj("ui")
                val seen = (ui?.get("visibility") as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }
                tools += ServerTool(name, tool.text("title") ?: hints?.text("title"), tool.text("description").orEmpty(), schema, reads = (hints?.get("readOnlyHint") as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull == true,
                    screen = (ui?.text("resourceUri") ?: meta?.text("ui/resourceUri"))?.takeIf { it.startsWith("ui://") }, onlyScreens = seen != null && "model" !in seen, onlyModels = seen != null && "app" !in seen)
            }
            val next = result.text("nextCursor") ?: return tools
            page = post(server, key, session, "tools/list", mapOf("cursor" to JsonPrimitive(next)))
        }
        return tools
    }

    /** Null means the server seems to have forgotten this session, so [open] a new one. Never null when it's [fresh]. */
    suspend fun call(server: ToolServer, key: String?, session: McpSession, tool: ServerTool, arguments: JsonObject, fresh: Boolean): ToolResult? {
        val told = mapOf("name" to JsonPrimitive(tool.name), "arguments" to arguments)
        val answer = attempt(server, key, session, "tools/call", told, tool, fresh) ?: return null
        val result = answer.result ?: return ToolResult(problem(answer).message!!, failed = true)
        val got = McpContent.read(server, result, links(server, key, session, result))
        // Without its screen, what it said is still worth having.
        val screen = tool.screen?.takeIf { !got.failed }?.let { uri ->
            try { ask(server, key, session, "resources/read", mapOf("uri" to JsonPrimitive(uri))).result?.let { Screen.made(server, tool, arguments, result, it) } } catch (_: ChatException) { null }
        }
        return if (screen == null) got else got.copy(files = got.files + screen)
    }

    /** What's behind the links in [result] that only this server can follow. */
    private suspend fun links(server: ToolServer, key: String?, session: McpSession, result: JsonObject): Map<String, JsonObject> =
        result.all("content").filter { it.text("type") == "resource_link" }.mapNotNull { it.text("uri") }.filter { uri -> listOf("https:", "http:", "ui:").none { uri.startsWith(it, ignoreCase = true) } }.distinct().take(MOST_LINKS).mapNotNull { uri ->
            try { ask(server, key, session, "resources/read", mapOf("uri" to JsonPrimitive(uri))).result?.let { uri to it } } catch (_: ChatException) { null }
        }.toMap()

    /** Anything else a server can be asked. Null is the same as for [call]. */
    suspend fun request(server: ToolServer, key: String?, session: McpSession, method: String, params: JsonObject, tool: ServerTool?, fresh: Boolean): JsonObject? {
        val answer = attempt(server, key, session, method, params, tool, fresh) ?: return null
        // Not everyone has lists of these.
        if (answer.result == null && method.endsWith("/list") && (answer.error?.get("code") as? JsonPrimitive)?.intOrNull in setOf(-32601, -32602)) return JsonObject(emptyMap())
        return answer.result ?: throw problem(answer)
    }

    private suspend fun attempt(server: ToolServer, key: String?, session: McpSession, method: String, told: Map<String, JsonElement>, tool: ServerTool?, fresh: Boolean): Answer? {
        val answer = if (server.program != null && programs?.current(server, key)?.id != session.sessionId) null else try { ask(server, key, session, method, told, tool) } catch (e: Gone) { if (fresh) throw e else null }
        // It should be 404, but some say 400.
        if (answer == null || (!fresh && session.sessionId != null && server.program == null && answer.result == null && answer.error?.get("code") != JsonPrimitive(-32601) && answer.status in setOf(400, 404))) return if (fresh) throw ChatException("${server.name} stopped running.") else null
        return answer
    }

    /** Asks for something that the server may want to know more for first. The person is asked, and then the server again. */
    private suspend fun ask(server: ToolServer, key: String?, session: McpSession, method: String, params: Map<String, JsonElement>, tool: ServerTool? = null): Answer {
        var all = params
        repeat(MAX_ASKS) {
            val answer = post(server, key, session, method, all, tool)
            val result = answer.result
            if (result?.text("resultType") == "input_required") {
                val answers = result.obj("inputRequests").orEmpty().mapValues { (_, value) ->
                    val one = value as? JsonObject
                    if (one?.text("method") != "elicitation/create") throw ChatException("This tool wants something from Swarm that it can't give: ${visible(one?.text("method").orEmpty()).take(60)}.")
                    elicit(server, one.obj("params") ?: JsonObject(emptyMap()))
                }
                all = params + ("inputResponses" to JsonObject(answers)) + listOfNotNull(result["requestState"]?.let { "requestState" to it })
                return@repeat
            }
            // How servers from before ask for a page to be opened first.
            val pages = answer.error?.takeIf { (it["code"] as? JsonPrimitive)?.intOrNull == PAGE_FIRST }?.obj("data")?.all("elicitations").orEmpty()
            if (pages.isEmpty() || pages.take(5).any { elicit(server, it).text("action") != "accept" }) return answer
        }
        throw ChatException("${server.name} kept asking for more, so Swarm stopped.")
    }

    private suspend fun post(
        server: ToolServer, key: String?, session: McpSession, method: String, params: Map<String, JsonElement>,
        tool: ServerTool? = null, notify: Boolean = false,
    ): Answer {
        val id = ids.incrementAndGet()
        val all = if (!session.modern) params else params + ("_meta" to buildJsonObject {
            put("$META/protocolVersion", session.version)
            put("$META/clientInfo", CLIENT)
            put("$META/clientCapabilities", ABILITIES)
        })
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            if (!notify) put("id", id)
            put("method", method)
            if (all.isNotEmpty()) put("params", JsonObject(all))
        }
        val waiting = wayBack()
        if (server.program != null) {
            val running = programs?.current(server, key)?.takeIf { it.id == session.sessionId } ?: throw Gone(server.name)
            // Starting one can mean downloading it first.
            val seconds = if (method == "initialize") 180L else if (tool != null) 3_600L else 60L
            val message = running.ask(body, if (notify) null else id, seconds, if (tool == null) null else { it -> withContext(waiting) { reply(server, it) } })
            return Answer(200, message, session.sessionId)
        }
        val request = request(server.url, key)
            .header("Accept", "application/json, text/event-stream")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
        if (method != "initialize") request.header("MCP-Protocol-Version", session.version)
        session.sessionId?.let { request.header("Mcp-Session-Id", it) }
        if (session.modern) {
            request.header("Mcp-Method", method)
            if (tool == null) (if (method == "resources/read") params["uri"] else if (method == "prompts/get") params["name"] else null)?.let { request.header("Mcp-Name", headerValue((it as JsonPrimitive).content)) }
            if (tool != null) {
                request.header("Mcp-Name", headerValue(tool.name))
                headerPaths(tool.schema).orEmpty().forEach { (name, path) ->
                    var at: JsonElement? = params["arguments"]
                    path.forEach { at = (at as? JsonObject)?.get(it) }
                    (at as? JsonPrimitive)?.takeIf { it !is JsonNull }?.let { request.header("Mcp-Param-$name", headerValue(it.content)) }
                }
            }
        }
        if (tool == null) return send(request.build(), if (notify) null else id)
        return coroutineScope {
            send(request.build(), id) { asked ->
                launch {
                    val result = reply(server, asked)
                    val back = buildJsonObject {
                        put("jsonrpc", "2.0"); put("id", asked.getValue("id"))
                        if (result != null) put("result", result) else put("error", buildJsonObject { put("code", -32601); put("message", "Swarm doesn't do that.") })
                    }
                    val told = request(server.url, key).header("Accept", "application/json, text/event-stream").header("MCP-Protocol-Version", session.version).post(back.toString().toRequestBody("application/json".toMediaType()))
                    session.sessionId?.let { told.header("Mcp-Session-Id", it) }
                    // If it doesn't get through, the call itself says so.
                    try { send(told.build(), null) } catch (_: ChatException) { }
                }
            }.also { coroutineContext.cancelChildren() }
        }
    }

    /** The way back to the person, from wherever a server's own question turns up. */
    private suspend fun wayBack() = currentCoroutineContext()[Asking] ?: EmptyCoroutineContext

    /** What a server from before the 2026 version asks in the middle of a call. Null if it's nothing Swarm does. */
    private suspend fun reply(server: ToolServer, asked: JsonObject): JsonObject? = when (asked.text("method")) {
        "ping" -> JsonObject(emptyMap())
        "elicitation/create" -> elicit(server, asked.obj("params") ?: JsonObject(emptyMap()))
        else -> null
    }

    private class Gone(name: String) : ChatException("$name stopped running.")

    private suspend fun send(request: Request, id: Long?, onAsked: ((JsonObject) -> Unit)? = null): Answer = http.fetch(request, "The tool server") { response ->
        if (response.code == 401) throw SignInNeeded(response.headers("WWW-Authenticate").firstOrNull { it.startsWith("Bearer", ignoreCase = true) })
        if (response.code == 403) throw ChatException("The tool server refused access. Your key or account may not be allowed to do this.")
        val message = when {
            id == null -> null
            response.body.contentType()?.subtype == "event-stream" -> readStream(response, id, onAsked)
            else -> parse(response.source(MAX_ANSWER).readUtf8()) as? JsonObject
        }
        Answer(response.code, message, response.header("Mcp-Session-Id"))
    }

    /** Skips progress notes until the answer to [id] comes. What the server asks meanwhile goes to [onAsked]. */
    private fun readStream(response: Response, id: Long, onAsked: ((JsonObject) -> Unit)?): JsonObject? {
        val source = response.source(MAX_ANSWER)
        val data = StringBuilder()
        while (true) {
            val line = source.readUtf8Line()
            if (line != null && line.startsWith("data:")) data.append(line.removePrefix("data:").removePrefix(" ")).append('\n')
            if (line.isNullOrEmpty() && data.isNotEmpty()) {
                val message = parse(data.toString()) as? JsonObject
                data.clear()
                if (message != null && message.text("id") == id.toString() && "method" !in message) return message
                if (message != null && "method" in message && message["id"] is JsonPrimitive) onAsked?.invoke(message)
            }
            if (line == null) return null
        }
    }

    private fun problem(answer: Answer): ChatException {
        val said = answer.error?.text("message")?.take(500)
        return ChatException(
            when {
                said != null -> "The tool server said: $said"
                answer.status in 200..299 -> "Something answered, but not like an MCP server."
                else -> "The tool server refused the request (error ${answer.status}). Check the address: it often ends in /mcp."
            },
        )
    }

    internal companion object {
        private const val META = "io.modelcontextprotocol"
        private const val MAX_PAGES = 20
        private const val MAX_ANSWER = 32L * 1024 * 1024
        private const val MAX_ASKS = 10
        private const val MOST_LINKS = 5
        private const val PAGE_FIRST = -32042
        private val ABILITIES = buildJsonObject { put("elicitation", buildJsonObject { put("form", JsonObject(emptyMap())); put("url", JsonObject(emptyMap())) }); put("extensions", buildJsonObject { put("io.modelcontextprotocol/ui", buildJsonObject { put("mimeTypes", JsonArray(listOf(JsonPrimitive(Screen.PAGE_TYPE)))) }) }) }
        private val CLIENT = buildJsonObject { put("name", "Swarm"); put("version", "0.1") }
        private val HELLO = mapOf("protocolVersion" to JsonPrimitive(HANDSHAKE), "capabilities" to ABILITIES, "clientInfo" to CLIENT)
        private val TOKEN = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
        private val HEADER_TYPES = setOf("string", "integer", "boolean")

        /**
         * Arguments the server wants repeated in headers: header name to where the
         * argument is. Null when the schema marks them in a way the spec forbids.
         */
        fun headerPaths(schema: JsonObject): Map<String, List<String>>? {
            val found = LinkedHashMap<String, List<String>>()
            fun walk(at: JsonObject, path: List<String>): Boolean {
                (at["properties"] as? JsonObject).orEmpty().forEach { (name, value) ->
                    val field = value as? JsonObject ?: return@forEach
                    field["x-mcp-header"]?.let { mark ->
                        val header = (mark as? JsonPrimitive)?.content.orEmpty()
                        if (!TOKEN.matches(header) || field.text("type") !in HEADER_TYPES || found.keys.any { it.equals(header, ignoreCase = true) }) return false
                        found[header] = path + name
                    }
                    if (!walk(field, path + name)) return false
                }
                return true
            }
            if (!walk(schema, emptyList())) return null
            // Marks anywhere else, like inside a list, aren't allowed.
            return found.takeIf { countMarks(schema) == it.size }
        }

        private fun countMarks(at: JsonElement, isNames: Boolean = false): Int = when (at) {
            is JsonObject -> at.entries.sumOf { (name, value) -> (if (name == "x-mcp-header" && !isNames) 1 else 0) + countMarks(value, name == "properties" && !isNames) }
            is JsonArray -> at.sumOf { countMarks(it) }
            else -> 0
        }

        fun headerValue(text: String): String {
            val plain = text.all { it.code in 0x20..0x7e || it == '\t' } && text == text.trim() && !(text.startsWith("=?base64?") && text.endsWith("?="))
            return if (plain) text else "=?base64?${Base64.getEncoder().encodeToString(text.encodeToByteArray())}?="
        }
    }
}
