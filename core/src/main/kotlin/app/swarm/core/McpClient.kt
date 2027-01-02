package app.swarm.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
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

/** A tool as its server describes it. */
@Serializable
data class ServerTool(val name: String, val title: String? = null, val description: String = "", val schema: JsonObject = JsonObject(emptyMap()),
    /** The server says it only looks and changes nothing. That's its word: nothing checks it. */
    val reads: Boolean = false,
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
) {
    /** Whether it's one whose tools Swarm knows, at its own address: GitHub's, and those that only look up public documentation. */
    val known: Boolean get() = (preset == GITHUB || preset in DOCS) && serverPresets.any { it.id == preset && it.url == url }

    fun permission(tool: String): Permission = (rules?.of(tool) ?: if (!asks) Permission.ALLOW else if (known) Permission.AUTO else Permission.ASK)
        .let { if (it == Permission.AUTO && !known) Permission.ASK else it }

    /** It's the same one from anywhere, rather than something on this device or its home network. */
    val public: Boolean get() = url.toHttpUrlOrNull()?.let { !isLocalHost(it.host) } == true

    /** The tools models get to see. */
    val offered: List<ServerTool> get() = tools.filter { permission(it.name) != Permission.OFF }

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

/** Speaks MCP over HTTP, both the 2026 version and the ones before it that start with a handshake. */
internal class McpClient(http: OkHttpClient) {
    private val http = http.newBuilder().stayPut().build()
    private val ids = AtomicLong()

    private class Answer(val status: Int, val message: JsonObject?, val sessionId: String?) {
        val result get() = message?.get("result") as? JsonObject
        val error get() = message?.get("error") as? JsonObject
    }

    /** Works out which version the server speaks, and what tools it has. */
    suspend fun open(server: ToolServer, key: String?): McpSession {
        val modern = McpSession(MODERN, null, emptyList())
        val first = post(server, key, modern, "tools/list", emptyMap())
        if (first.result != null) return McpSession(MODERN, null, listTools(server, key, modern, first))
        val hello = post(
            server, key, McpSession(HANDSHAKE, null, emptyList()), "initialize",
            mapOf("protocolVersion" to JsonPrimitive(HANDSHAKE), "capabilities" to JsonObject(emptyMap()), "clientInfo" to CLIENT),
        )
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
                tools += ServerTool(name, tool.text("title") ?: hints?.text("title"), tool.text("description").orEmpty(), schema, reads = (hints?.get("readOnlyHint") as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull == true)
            }
            val next = result.text("nextCursor") ?: return tools
            page = post(server, key, session, "tools/list", mapOf("cursor" to JsonPrimitive(next)))
        }
        return tools
    }

    /** Null means the server seems to have forgotten this session, so [open] a new one. Never null when it's [fresh]. */
    suspend fun call(server: ToolServer, key: String?, session: McpSession, tool: ServerTool, arguments: JsonObject, fresh: Boolean): ToolResult? {
        val answer = post(server, key, session, "tools/call", mapOf("name" to JsonPrimitive(tool.name), "arguments" to arguments), tool)
        // It should be 404, but some say 400.
        if (!fresh && session.sessionId != null && answer.result == null && answer.status in setOf(400, 404)) return null
        val result = answer.result ?: return ToolResult(problem(answer).message!!, failed = true)
        if (result.text("resultType") == "input_required") return ToolResult("This tool wants to ask the person something directly, which Swarm can't do yet.", failed = true)
        val parts = (result["content"] as? JsonArray).orEmpty().mapNotNull { part ->
            val item = part as? JsonObject ?: return@mapNotNull null
            when (val type = item.text("type")) {
                "text" -> item.text("text")
                "resource" -> (item["resource"] as? JsonObject)?.let { it.text("text") ?: "[file: ${it.text("uri")}]" }
                "resource_link" -> "[link: ${item.text("uri")}]"
                else -> "[$type, which Swarm can't show yet]"
            }
        }
        val text = parts.joinToString("\n").ifBlank { result["structuredContent"]?.toString() ?: "Done." }
        return ToolResult(text, failed = result.text("isError") == "true")
    }

    private suspend fun post(
        server: ToolServer, key: String?, session: McpSession, method: String, params: Map<String, JsonElement>,
        tool: ServerTool? = null, notify: Boolean = false,
    ): Answer {
        val id = ids.incrementAndGet()
        val all = if (!session.modern) params else params + ("_meta" to buildJsonObject {
            put("$META/protocolVersion", session.version)
            put("$META/clientInfo", CLIENT)
            put("$META/clientCapabilities", JsonObject(emptyMap()))
        })
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            if (!notify) put("id", id)
            put("method", method)
            if (all.isNotEmpty()) put("params", JsonObject(all))
        }
        val request = request(server.url, key)
            .header("Accept", "application/json, text/event-stream")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
        if (method != "initialize") request.header("MCP-Protocol-Version", session.version)
        session.sessionId?.let { request.header("Mcp-Session-Id", it) }
        if (session.modern) {
            request.header("Mcp-Method", method)
            if (tool != null) {
                request.header("Mcp-Name", headerValue(tool.name))
                headerPaths(tool.schema).orEmpty().forEach { (name, path) ->
                    var at: JsonElement? = params["arguments"]
                    path.forEach { at = (at as? JsonObject)?.get(it) }
                    (at as? JsonPrimitive)?.takeIf { it !is JsonNull }?.let { request.header("Mcp-Param-$name", headerValue(it.content)) }
                }
            }
        }
        return send(request.build(), if (notify) null else id)
    }

    private suspend fun send(request: Request, id: Long?): Answer = http.fetch(request, "The tool server") { response ->
        if (response.code == 401) throw SignInNeeded(response.headers("WWW-Authenticate").firstOrNull { it.startsWith("Bearer", ignoreCase = true) })
        if (response.code == 403) throw ChatException("The tool server refused access. Your key or account may not be allowed to do this.")
        val message = when {
            id == null -> null
            response.body.contentType()?.subtype == "event-stream" -> readStream(response, id)
            else -> parse(response.source(MAX_ANSWER).readUtf8()) as? JsonObject
        }
        Answer(response.code, message, response.header("Mcp-Session-Id"))
    }

    /** Skips progress notes until the answer to [id] comes. */
    private fun readStream(response: Response, id: Long): JsonObject? {
        val source = response.source(MAX_ANSWER)
        val data = StringBuilder()
        while (true) {
            val line = source.readUtf8Line()
            if (line != null && line.startsWith("data:")) data.append(line.removePrefix("data:").removePrefix(" ")).append('\n')
            if (line.isNullOrEmpty() && data.isNotEmpty()) {
                val message = parse(data.toString()) as? JsonObject
                data.clear()
                if (message != null && message.text("id") == id.toString() && "method" !in message) return message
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
        private val CLIENT = buildJsonObject { put("name", "Swarm"); put("version", "0.1") }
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
