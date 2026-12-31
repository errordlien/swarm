package app.swarm.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient

/**
 * A service with no MCP server Swarm can use, so Swarm brings the tools itself.
 * It's kept, switched off and asked about like any other [ToolServer], and
 * known by its exact address.
 */
internal interface BuiltIn {
    /** Checks it answers, and returns its tools. */
    suspend fun open(access: String?): List<ServerTool>

    /** [tools] from [open], as models should see them now that the person has named [mailboxes]. */
    fun offer(tools: List<ServerTool>, mailboxes: List<String>): List<ServerTool> = tools

    /** Checks each of [mailboxes] can be read, or says which can't. */
    suspend fun check(access: String?, mailboxes: List<String>) {}

    suspend fun call(access: String?, tool: String, args: JsonObject, mailboxes: List<String> = emptyList()): ToolResult
}

internal fun builtIns(http: OkHttpClient, pdf: PdfTools?): Map<String, BuiltIn> = mapOf(Microsoft365.URL to Microsoft365(http, pdf = pdf), TerraformRegistry.URL to TerraformRegistry(http))

/** Long text a piece at a time, from the `start` the model asks for, so no part of it is out of reach. */
internal fun piece(text: String, args: JsonObject): ToolResult {
    val from = (args.optional("start")?.toDoubleOrNull()?.toInt() ?: 0).coerceAtLeast(0)
    if (from > 0 && from >= text.length) return ToolResult("It ends before that. It's ${text.length} characters long.", failed = true)
    if (from == 0 && text.length <= PIECE) return ToolResult(text)
    val to = minOf(from + PIECE, text.length)
    return ToolResult(text.substring(from, to) + "\n\n[Characters $from to $to of ${text.length}.${if (to < text.length) " Use start = $to for the next part." else ""}]")
}

/** Under what [shorten] allows, with room for the note. */
private const val PIECE = 29_000
internal val START = Triple("start?", "integer", "For something long: which character to start from")

/** An argument the tool can't do without. */
internal fun JsonObject.need(name: String): String = text(name)?.trim()?.ifEmpty { null } ?: throw ChatException("It needs \"$name\".")
internal fun JsonObject.optional(name: String): String? = text(name)?.trim()?.ifEmpty { null }
internal fun JsonObject.obj(name: String): JsonObject? = get(name) as? JsonObject
internal fun JsonObject.all(name: String): List<JsonObject> = (get(name) as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
