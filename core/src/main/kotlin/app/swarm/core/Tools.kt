package app.swarm.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap

/** What these tools return is only Swarm's own words, so a chat that used them has nothing from outside in it. */
internal val OWN_TOOLS = WATCH_TOOLS + MEMORY_TOOLS + USE_SKILL + SUGGEST_CHANNEL + CREATE_CHANNEL + DOC_TOOLS - READ_DOC + DESK_OWN + CHECKLIST + PROPOSE_PLAN

/** What a tool sends back to the model. */
data class ToolResult(val text: String, val failed: Boolean = false, val files: List<MadeFile> = emptyList(), val kept: List<Attachment> = emptyList(), val looks: List<Look> = emptyList())

/** A picture only the model is shown, like a page as it came out. */
class Look(val name: String, val mime: String, val bytes: ByteArray)

/** Something a tool made for the person to keep. */
class MadeFile(val name: String, val mime: String, val bytes: ByteArray)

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
    /** Comes with Swarm, so nobody needs telling when a model can't use it. */
    val extra: Boolean = false,
    /** Ask once the chat has something in it the person may not have written, which could be what's behind it. */
    val wary: Boolean = false,
    /** Whether this call is one that needn't be asked about after all. */
    val known: (JsonObject) -> Boolean = { false },
    /**
     * Looks at a call before it's asked about: null if it's routine and can go ahead. The flag says whether
     * there's something in the chat the person may not have written. For a tool that doesn't ask, only a
     * [Doubt.once] counts. Left out, every call is asked about.
     */
    val doubt: (suspend (JsonObject, Boolean) -> Doubt?)? = null,
    /** Only looks at what's public, so routine calls are fine with nobody watching too. */
    val looks: Boolean = false,
    /** What "always in this chat" covers. Calls with the same answer here are allowed together. */
    val covers: (JsonObject) -> String = { "" },
    /** Tools with the same word here share what "always" was said to. */
    val shares: String? = null,
    /** Which [BrowserPlace] it uses, for the person to look in on. */
    val browser: () -> String? = { null },
    /** What the person should see besides the arguments. */
    val about: (JsonObject) -> String? = { null },
    /** What a file it writes holds now, to show what will change. */
    val before: suspend (JsonObject) -> String? = { null },
    /** For a tool on another device: this one as it is for one call, once that device has looked at it. The flag is the same as for [doubt]. */
    val ready: (suspend (JsonObject, Boolean, /** Whether there's something from the web in the chat. */ Boolean) -> Tool)? = null,
    /** Does more than look. Once there's something from the web in the chat, that's asked about even if the person lets it run by itself. */
    val changes: Boolean = false,
    /** Where others can read what this call sends, if that's so. Asked about once, when there's something from the web in the chat. */
    val publishes: suspend (JsonObject) -> String? = { null },
    /** For a connected service's tool: the service's id and the tool's own name, with a / between them. What the person allows in advance goes by this. */
    val key: String? = null,
    /** From a tool server that says it only looks. See [worksWhilePlanning]. */
    val reads: Boolean = false,
    val run: suspend (JsonObject) -> ToolResult,
) {
    internal fun named(name: String) = if (name == this.name) this else Tool(name, title, description, schema, asks, extra, wary, known, doubt, looks, covers, shares, browser, about, before, ready, changes, publishes, key, reads, run)

    /** With another [schema], and another way to [run] it. What it looks at before it's asked about stays the same. */
    internal fun changed(schema: JsonObject, run: suspend (JsonObject) -> ToolResult): Tool = Tool(name, title, description, schema, asks, extra, wary, known, doubt, looks, covers, shares, browser, about, before, ready?.let { old -> { args, outside, web -> old(args, outside, web).let { it.changed(schema, run) } } }, changes, publishes, key, reads, run)

    fun forModel(): JsonObject = buildJsonObject {
        put("type", "function")
        put("function", buildJsonObject { put("name", name); put("description", description); put("parameters", schema) })
    }
}

/** A schema for flat arguments: name, type and description. Names ending in `?` are optional. */
fun schema(vararg fields: Triple<String, String, String>): JsonObject = buildJsonObject {
    put("type", "object")
    put("properties", JsonObject(fields.associate { (name, type, about) ->
        name.removeSuffix("?") to buildJsonObject { put("type", type); put("description", about) }
    }))
    put("required", JsonArray(fields.map { it.first }.filter { !it.endsWith("?") }.map(::JsonPrimitive)))
}

/** A call's arguments for the person to read: names and plain values, or the raw text if it isn't JSON. */
fun toolArguments(json: String): List<Pair<String, String>> {
    val all = parse(json) as? JsonObject ?: return listOf("Arguments" to visible(json))
    return all.map { (name, value) -> visible(name).replace('_', ' ').replaceFirstChar { it.uppercase() } to visible((value as? JsonPrimitive)?.content ?: steps(value) ?: value.toString()) }
}

/** A list of things to do, one to a line. Text stays in quotes, so what's in one can't pass for another. */
private fun steps(value: JsonElement): String? = (value as? JsonArray)?.takeIf { it.isNotEmpty() && it.all { step -> step is JsonObject } }
    ?.mapIndexed { i, step -> "${i + 1}. " + (step as JsonObject).entries.joinToString(", ") { (name, said) -> "${JsonPrimitive(name).toString().removeSurrounding("\"")}: $said" } }?.joinToString("\n")

/** Look like nothing, though Unicode doesn't call them invisible. */
private val BLANKS = setOf(0x115F, 0x1160, 0x2800, 0x3164, 0xFFA0)

/**
 * Whether [c] picks how the character [before] it looks, as in emoji and some
 * Chinese characters. False if it's one that can't, so it only hides something.
 * Null if it isn't that kind of character.
 */
private fun varies(c: Int, before: Int): Boolean? = when (c) {
    in 0xFE00..0xFE0F -> (before > 0x7F && varies(before, 0) == null) || before in KEYCAPS
    in 0xE0100..0xE01EF -> Character.isIdeographic(before)
    in 0x180B..0x180D, 0x180F -> before in 0x1800..0x18AF && varies(before, 0) == null
    else -> null
}

private val KEYCAPS = "0123456789#*".map { it.code }.toSet()

/** Shows characters that hide, or that change the order others appear in, so what the person reads is what will be used. */
fun visible(text: String): String = buildString {
    var before = 0
    text.replace("\r\n", "\n").codePoints().forEach { c ->
        // Joins emoji, and letters in some languages.
        val joins = (c == 0x200C || c == 0x200D) && before > 0x7F
        val hides = c in BLANKS || varies(c, before) == false || when (Character.getType(c).toByte()) {
            Character.CONTROL -> c != '\n'.code && c != '\t'.code
            Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> !joins
            else -> false
        }
        if (hides) append("⟨U+%04X⟩".format(c)) else appendCodePoint(c)
        before = c
    }
}

/** Too much output would crowd out the chat, so keep both ends. */
internal fun shorten(text: String, limit: Int = 30_000): String {
    if (text.length <= limit) return text
    val half = limit / 2
    return "${text.take(half)}\n\n[${text.length - 2 * half} characters left out]\n\n${text.takeLast(half)}"
}

private val CUT = Regex("\\n\\n(\\[\\d+ characters left out])\\n\\n")
/** What a call looks for, which may well be such a mark: that's how one gets cleaned up. */
private val LOOKED_FOR = Regex("^(old|search|query|find|pattern)", RegexOption.IGNORE_CASE)

/** The mark that [shorten] leaves, if a model is about to write it somewhere as though it were the whole text. */
internal fun cutIn(arguments: JsonElement): String? = when (arguments) {
    is JsonObject -> arguments.entries.firstNotNullOfOrNull { (name, value) -> if (LOOKED_FOR.containsMatchIn(name)) null else cutIn(value) }
    is JsonArray -> arguments.firstNotNullOfOrNull(::cutIn)
    is JsonPrimitive -> if (arguments.isString) CUT.find(arguments.content)?.groupValues?.get(1) else null
}

/** Reads one page on the network at home, each time the person says yes. Public ones are for the reader: see [READER]. */
internal fun homePageTool(http: OkHttpClient): Tool = webPageTool(http).let { page ->
    Tool(
        page.name, page.title, "Fetches one page from the person's own network, like a router's or a server's at home, and returns its text. For anything on the internet, use $ASK_WEB.", page.schema, extra = true,
        doubt = { args, outside ->
            val url = args.text("url")?.toHttpUrlOrNull()
            if (url != null && Pages.atHome(url)) page.doubt!!(args, outside) ?: Doubt() else Doubt(once = true, instead = "This only reads pages on the person's own network. Use $ASK_WEB for the internet.")
        },
        covers = page.covers, run = page.run,
    )
}

/** Reads one web page. It asks when the address could carry something out, or isn't on the public internet: see [Pages]. With [publicOnly], a yes to such an address counts for nothing. */
internal fun webPageTool(http: OkHttpClient, found: FoundPages = FoundPages(), publicOnly: Boolean = false): Tool {
    val direct = http.newBuilder().followRedirects(false).followSslRedirects(false).build()
    val public = direct.newBuilder().dns(PublicOnly).build()
    /** What the person was asked about. Anything else only gets the public internet. */
    val asked = ConcurrentHashMap.newKeySet<HttpUrl>()
    return Tool(
        name = "read_web_page",
        title = "Read a web page",
        description = "Fetches one web page and returns its text. Needs a full address. It can't search or sign in.",
        schema = schema(Triple("url", "string", "Full address, starting with https://")),
        extra = true,
        // Turned down below, without bothering anyone.
        known = { args -> args.text("url")?.toHttpUrlOrNull().let { it == null || it in found } },
        doubt = { args, outside -> args.text("url")?.toHttpUrlOrNull()?.let { url -> Pages.doubt(url, found, outside).also { if (it != null) asked += url } } },
        looks = true,
        covers = { args -> args.text("url")?.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}:${it.port}" }.orEmpty() },
    ) { args ->
        val url = args.text("url")?.toHttpUrlOrNull() ?: return@Tool ToolResult("That isn't a full web address.", failed = true)
        val listed = publicOnly || url !in asked
        (if (listed) public else direct).fetch(Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (compatible; Swarm)").build(), "The site") { response ->
            val moved = response.header("Location")?.let(url::resolve)
            val type = response.body.contentType()
            when {
                response.code in 300..399 && moved != null -> {
                    // The site chose where to go on to, not the model.
                    if (listed) found.add(moved)
                    ToolResult("This page has moved to $moved. Read that address instead.")
                }
                !response.isSuccessful -> ToolResult("The site answered with error ${response.code}.", failed = true)
                type != null && type.type != "text" && type.subtype.none(listOf("json", "xml", "javascript")) -> ToolResult("That's a $type file, not a page of text.", failed = true)
                else -> {
                    val text = response.peekBody(MAX_PAGE).string()
                    // Following a link tells a site only that someone followed it.
                    ToolResult(shorten(if (type?.subtype?.contains("html") == true) htmlToText(text) { link -> url.resolve(link)?.let(found::add) } else text))
                }
            }
        }
    }
}

private const val MAX_PAGE = 3L * 1024 * 1024

private fun String.none(parts: List<String>) = parts.none { it in this }

private val HIDDEN = setOf("script", "style", "noscript", "svg", "template")
private val BLOCKS = setOf("p", "div", "br", "li", "ul", "ol", "tr", "table", "h1", "h2", "h3", "h4", "h5", "h6", "section", "article", "header", "footer", "nav", "pre", "blockquote", "title")
private val LINK = Regex("\\bhref\\s*=\\s*(?:\"([^\"]{1,2000})\"|'([^']{1,2000})')", RegexOption.IGNORE_CASE)
private val HREF = Regex("\\bhref\\s*=\\s*[\"'](https?://[^\"']+)", RegexOption.IGNORE_CASE)
private val ENTITY = Regex("&(#x?[0-9a-fA-F]+|[a-zA-Z]+);")
private val NAMED = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ", "ndash" to "–", "mdash" to "—", "hellip" to "…", "rsquo" to "’", "lsquo" to "‘", "rdquo" to "”", "ldquo" to "“", "copy" to "©")

/** Goes through the page once, front to back, so a page built to be slow can't be. */
internal fun htmlToText(html: String, onLink: (String) -> Unit = {}): String {
    val out = StringBuilder()
    var link: String? = null
    var at = 0
    while (at < html.length) {
        val open = html.indexOf('<', at).let { if (it < 0) html.length else it }
        out.append(html, at, open)
        if (open == html.length) break
        if (html.startsWith("<!--", open)) {
            at = html.indexOf("-->", open + 4).let { if (it < 0) html.length else it + 3 }
            continue
        }
        val close = html.indexOf('>', open)
        if (close < 0) break
        val tag = html.substring(open + 1, minOf(close, open + 4000))
        val name = tag.trimStart('/').takeWhile { it.isLetterOrDigit() }.lowercase()
        at = close + 1
        when {
            name in HIDDEN && !tag.startsWith("/") && !tag.endsWith("/") -> {
                out.append(' ')
                at = html.indexOf("</$name", at, ignoreCase = true).let { if (it < 0) html.length else it }
            }
            tag.startsWith("/a") && name == "a" -> { link?.let { out.append(" ($it)") }; link = null }
            name == "a" -> {
                link = HREF.find(tag)?.groupValues?.get(1)
                LINK.find(tag)?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }?.let { onLink(it.replace("&amp;", "&")) }
            }
            name in BLOCKS -> out.append(BREAK)
        }
    }
    val text = out.replace(Regex("\\s+"), " ").replace(ENTITY) { match ->
        val name = match.groupValues[1]
        if (name[0] != '#') return@replace NAMED[name] ?: match.value
        val code = if (name[1] in "xX") name.drop(2).toIntOrNull(16) else name.drop(1).toIntOrNull()
        if (code != null && Character.isValidCodePoint(code)) String(Character.toChars(code)) else match.value
    }
    return text.split(BREAK).map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
}

/** Stands in for a line break while other white space is squeezed. */
private const val BREAK = '\u0000'
