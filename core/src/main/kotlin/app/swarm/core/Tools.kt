package app.swarm.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/** What a tool sends back to the model. */
data class ToolResult(val text: String, val failed: Boolean = false)

/** Something a model can do besides talk. */
class Tool(
    /** What the model calls it: letters, digits, `_` and `-`, at most 64. */
    val name: String,
    /** What the person sees, like "Run a command". */
    val title: String,
    val description: String,
    /** JSON Schema for the arguments. */
    val schema: JsonObject,
    /** Ask the person before each use. */
    val asks: Boolean = true,
    /** What "always in this chat" covers. Calls with the same answer here are allowed together. */
    val covers: (JsonObject) -> String = { "" },
    val run: suspend (JsonObject) -> ToolResult,
) {
    fun forModel(): JsonObject = buildJsonObject {
        put("type", "function")
        put("function", buildJsonObject { put("name", name); put("description", description); put("parameters", schema) })
    }
}

/** A schema for flat arguments: name, type and description. Names ending in `?` are optional. */
internal fun schema(vararg fields: Triple<String, String, String>): JsonObject = buildJsonObject {
    put("type", "object")
    put("properties", JsonObject(fields.associate { (name, type, about) ->
        name.removeSuffix("?") to buildJsonObject { put("type", type); put("description", about) }
    }))
    put("required", JsonArray(fields.map { it.first }.filter { !it.endsWith("?") }.map(::JsonPrimitive)))
}

/** A call's arguments for the person to read: names and plain values, or the raw text if it isn't JSON. */
fun toolArguments(json: String): List<Pair<String, String>> {
    val all = parse(json) as? JsonObject ?: return listOf("Arguments" to json)
    return all.map { (name, value) -> name.replace('_', ' ').replaceFirstChar { it.uppercase() } to ((value as? JsonPrimitive)?.content ?: value.toString()) }
}

/** Too much output would crowd out the chat, so keep both ends. */
internal fun shorten(text: String, limit: Int = 30_000): String {
    if (text.length <= limit) return text
    val half = limit / 2
    return "${text.take(half)}\n\n[${text.length - 2 * half} characters left out]\n\n${text.takeLast(half)}"
}

/** Reads one web page. Asks once per site, so a page can't talk the model into visiting others. */
internal fun webPageTool(http: OkHttpClient): Tool {
    val direct = http.newBuilder().followRedirects(false).followSslRedirects(false).build()
    return Tool(
        name = "read_web_page",
        title = "Read a web page",
        description = "Fetches one web page and returns its text. Needs a full address. It can't search the web or sign in.",
        schema = schema(Triple("url", "string", "Full address, starting with https://")),
        covers = { args -> args.text("url")?.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}:${it.port}" }.orEmpty() },
    ) { args ->
        val url = args.text("url")?.toHttpUrlOrNull() ?: return@Tool ToolResult("That isn't a full web address.", failed = true)
        direct.fetch(Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (compatible; Swarm)").build(), "The site") { response ->
            val moved = response.header("Location")?.let(url::resolve)
            val type = response.body.contentType()
            when {
                response.code in 300..399 && moved != null -> ToolResult("This page has moved to $moved. Read that address instead.")
                !response.isSuccessful -> ToolResult("The site answered with error ${response.code}.", failed = true)
                type != null && type.type != "text" && type.subtype.none(listOf("json", "xml", "javascript")) -> ToolResult("That's a $type file, not a page of text.", failed = true)
                else -> {
                    val text = response.peekBody(MAX_PAGE).string()
                    ToolResult(shorten(if (type?.subtype?.contains("html") == true) htmlToText(text) else text))
                }
            }
        }
    }
}

private const val MAX_PAGE = 3L * 1024 * 1024

private fun String.none(parts: List<String>) = parts.none { it in this }

private val HIDDEN = Regex("<(script|style|noscript|svg|head|template)\\b.*?</\\1\\s*>|<!--.*?-->", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
private val LINK = Regex("<a\\b[^>]*?\\bhref\\s*=\\s*[\"'](https?://[^\"']+)[\"'][^>]*>(.*?)</a\\s*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
private val BLOCK = Regex("</?(p|div|br|li|ul|ol|tr|table|h[1-6]|section|article|header|footer|nav|pre|blockquote)\\b[^>]*>", RegexOption.IGNORE_CASE)
private val TAG = Regex("<[^>]+>")
private val ENTITY = Regex("&(#x?[0-9a-fA-F]+|[a-zA-Z]+);")
private val NAMED = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ", "ndash" to "–", "mdash" to "—", "hellip" to "…", "rsquo" to "’", "lsquo" to "‘", "rdquo" to "”", "ldquo" to "“", "copy" to "©")

internal fun htmlToText(html: String): String {
    val title = Regex("<title[^>]*>(.*?)</title", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(html)?.groupValues?.get(1).orEmpty()
    val body = html.replace(HIDDEN, " ").replace(Regex("\\s+"), " ")
        .replace(LINK) { "${it.groupValues[2]} (${it.groupValues[1]})" }
        .replace(BLOCK, "\n").replace(TAG, "")
    val text = "$title\n$body".replace(ENTITY) { match ->
        val name = match.groupValues[1]
        if (name[0] != '#') return@replace NAMED[name] ?: match.value
        val code = if (name[1] in "xX") name.drop(2).toIntOrNull(16) else name.drop(1).toIntOrNull()
        if (code != null && Character.isValidCodePoint(code)) String(Character.toChars(code)) else match.value
    }
    return text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
}
