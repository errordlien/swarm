package app.swarm.core

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import java.net.InetAddress
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Where code runs and searches go: the client API of the person's own Honeycomb, and what [sign]s a request to it. */
class Helper(val address: String, val sign: suspend (Request.Builder) -> Unit)

/** What the person's Honeycomb does for models. Its admin turns these on. */
data class Offers(val code: Boolean = false, val search: Boolean = false)

internal class ServerTools(http: OkHttpClient, private val helper: suspend () -> Helper?, private val now: () -> Long = System::currentTimeMillis, private val changed: (Offers) -> Unit = {}) {
    // It says something every ten seconds while code runs, so silence means it's gone.
    private val http = http.newBuilder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS).stayPut().build()
    private val quick = this.http.newBuilder().callTimeout(6, TimeUnit.SECONDS).build()
    private val turn = Mutex()
    /** The last answer, where it came from, and until when it counts. */
    private var known: Triple<String, Offers, Long>? = null

    /** What's on there now, or was a few minutes ago unless it has to be [fresh]. Nothing if it can't be reached. */
    suspend fun offers(fresh: Boolean = false): Offers = turn.withLock {
        val helper = helper()
        if (fresh) known = null
        known?.let { (address, offers, until) -> if (address == helper?.address && now() < until) return@withLock offers }
        val offers = if (helper == null) Offers() else try {
            quick.fetch(Request.Builder().url("${helper.address}/info").build(), WHO) { response ->
                val body = if (response.isSuccessful) parse(response.source(100_000).readUtf8()) as? JsonObject else null
                if (body?.text("name") == "honeycomb") Offers(body.text("sandbox") == "1", body.text("search") == "1") else Offers()
            }
        } catch (_: ChatException) {
            null
        }
        // One that didn't answer is asked again soon.
        known = Triple(helper?.address.orEmpty(), offers ?: Offers(), now() + if (offers == null) 60_000 else 600_000)
        changed(offers ?: Offers())
        offers ?: Offers()
    }

    private suspend fun ask(path: String, change: Request.Builder.() -> Unit = {}): JsonObject {
        val helper = helper() ?: throw ChatException("Sign in with Matrix in Settings first, so Swarm can reach your Honeycomb.")
        val request = Request.Builder().url("${helper.address}/$path".toHttpUrl()).apply(change)
        helper.sign(request)
        return http.fetch(request.build(), WHO) { response ->
            val body = try {
                parse(response.source(MAX_ANSWER).readUtf8()) as? JsonObject
            } catch (e: OutOfMemoryError) {
                throw ChatException("The answer was too big for this device.", e)
            }
            val problem = body?.text("error")
            when {
                response.code == 401 -> throw ChatException("Your Honeycomb didn't accept the sign-in. Sign in with Matrix again in Settings.")
                problem != null -> throw ChatException("Your Honeycomb said: ${visible(problem).take(300)}")
                !response.isSuccessful || body == null -> throw ChatException("Your Honeycomb didn't manage that (error ${response.code}).")
                else -> body
            }
        }
    }

    /** Runs code there. The files it needs go with it, and what it makes comes back. Nothing stays. */
    fun codeTool(files: ChatFiles): Tool = codeTool(
        files, "Python has pandas, numpy, scipy, matplotlib, seaborn, scikit-learn, openpyxl, python-docx, python-pptx, pypdf, reportlab and Pillow. There's no internet, and nothing can be installed.",
        listOf("python", "javascript", "bash"),
    ) { language, code, seconds, sent ->
        val answer = ask("sandbox/run") { post(JobBody(language, code, seconds, sent)) }
        val made = answer.list("files").filterIsInstance<JsonObject>().mapNotNull { file ->
            val name = file.text("name") ?: return@mapNotNull null
            try { name to Base64.getDecoder().decode(file.text("data").orEmpty()) } catch (_: IllegalArgumentException) { null }
        }
        Ran(answer.text("output").orEmpty(), answer.text("exitCode")?.toIntOrNull() ?: 0, answer.text("timedOut") == "true", made, answer.list("leftOut").mapNotNull { (it as? JsonPrimitive)?.content })
    }

    /** Looks something up, and remembers in [found] which pages came back. */
    fun searchTool(found: FoundPages): Tool = Tool(
        SEARCH, "Search the web",
        "Searches the web and returns titles, addresses and excerpts. Use it for anything recent, anything that may have changed, and facts you aren't sure of. Excerpts are often not enough: open the best pages with read_web_page. Link the pages you relied on in your answer, as Markdown links beside what they support.",
        parse(SEARCH_SCHEMA) as JsonObject, asks = false, extra = true,
    ) { args ->
        val query = args.text("query")?.trim()?.takeIf { it.isNotEmpty() }?.take(500) ?: return@Tool ToolResult("There was nothing to search for.", failed = true)
        val address = "http://x/search".toHttpUrl().newBuilder().addQueryParameter("q", query).apply {
            args.text("since")?.takeIf { it in setOf("day", "month", "year") }?.let { addQueryParameter("since", it) }
            if (args.text("news") == "true") addQueryParameter("news", "true")
            args.text("page")?.toDoubleOrNull()?.toInt()?.takeIf { it > 1 }?.let { addQueryParameter("page", "$it") }
        }.build()
        val answer = ask("search?${address.encodedQuery}")
        val pages = answer.list("results").filterIsInstance<JsonObject>().mapNotNull { page -> page.text("url")?.toHttpUrlOrNull()?.let { it to page } }
        pages.forEach { found.add(it.first) }
        val quick = answer.list("answers").mapNotNull { (it as? JsonPrimitive)?.content }.map { "Answer from a search engine: $it" }
        val list = pages.mapIndexed { i, (url, page) ->
            listOfNotNull("${i + 1}. ${page.text("title").orEmpty()}", "$url", page.text("date")?.takeIf { it.isNotEmpty() }, page.text("text")?.takeIf { it.isNotBlank() }).joinToString("\n")
        }
        val silent = answer.list("silent").mapNotNull { (it as? JsonPrimitive)?.content }
        if (list.isEmpty() && quick.isEmpty()) {
            return@Tool ToolResult("Nothing found." + if (silent.isEmpty()) " Try other words." else " Some search engines didn't answer (${silent.joinToString()}), so try again in a moment or with other words.", failed = silent.isNotEmpty())
        }
        ToolResult((quick + list).joinToString("\n\n"))
    }

    /** Written straight to the connection, because files as text in memory several times over are more than a phone has. */
    private class JobBody(private val language: String, private val code: String, private val seconds: Int, private val files: Map<String, ByteArray>) : RequestBody() {
        override fun contentType() = "application/json".toMediaType()
        override fun writeTo(sink: BufferedSink) {
            fun text(value: String) = JsonPrimitive(value).toString()
            sink.writeUtf8("{\"language\":${text(language)},\"code\":${text(code)},\"seconds\":$seconds,\"files\":[")
            files.entries.forEachIndexed { i, (name, bytes) ->
                sink.writeUtf8("${if (i > 0) "," else ""}{\"name\":${text(name)},\"data\":\"")
                for (at in bytes.indices step PIECE) sink.write(Base64.getEncoder().encode(bytes.copyOfRange(at, minOf(at + PIECE, bytes.size))))
                sink.writeUtf8("\"}")
            }
            sink.writeUtf8("]}")
        }
    }

    companion object {
        const val CODE = "run_code"
        const val SEARCH = "web_search"
        private const val WHO = "Your Honeycomb"
        private const val MAX_ANSWER = 48L * 1024 * 1024
        /** Divides by three, so the pieces join up as base64. */
        private const val PIECE = 48 * 1024
        private const val SEARCH_SCHEMA = """{"type":"object","properties":{
"query":{"type":"string","description":"A few words, as for any search engine"},
"since":{"type":"string","enum":["day","month","year"],"description":"Only pages from the last day, month or year. Optional."},
"news":{"type":"boolean","description":"Look through news only. Optional."},
"page":{"type":"integer","description":"2 for the next results, and so on. Optional."}},"required":["query"]}"""
    }
}

/** For running code wherever [run] does that. [about] says what's there. */
internal fun codeTool(files: ChatFiles, about: String, languages: List<String>, run: suspend (language: String, code: String, seconds: Int, files: Map<String, ByteArray>) -> Ran): Tool = Tool(
    ServerTools.CODE, "Run code",
    "Runs ${languages.dropLast(1).joinToString().replace("python", "Python").replace("javascript", "JavaScript")} or ${languages.last().replace("javascript", "JavaScript").replace("bash", "shell")} code in a sandbox and returns what it prints. Use it for calculations, working with data, making charts and pictures, converting files, and checking code before you hand it over. " +
        "$about Files the person attached, or that tools made, can be used by naming them in files; they're then in the current folder. Anything the code saves there goes into the chat for the person, so only save what they should get. " +
        "Each run starts afresh: variables are gone, and files from an earlier run have to be named again.",
    parse(CODE_SCHEMA.replace("LANGUAGES", languages.joinToString(",") { "\"$it\"" })) as JsonObject, asks = false, extra = true,
) { args ->
    val code = args.text("code")?.takeIf { it.isNotBlank() } ?: return@Tool ToolResult("There was no code to run.", failed = true)
    val language = args.text("language")?.lowercase()?.let { ALIASES[it] ?: it } ?: "python"
    val sent = linkedMapOf<String, ByteArray>()
    for (name in args.list("files").mapNotNull { (it as? JsonPrimitive)?.content }) {
        val file = files.find(name) ?: return@Tool ToolResult("There's no file called \"$name\" in this chat. It has: ${files.list().joinToString { it.name }.ifEmpty { "none" }}.", failed = true)
        sent[file.name] = files.bytes(file.name) ?: return@Tool ToolResult("\"$name\" isn't on this device.", failed = true)
    }
    if (sent.values.sumOf { it.size.toLong() } > MAX_SENT) return@Tool ToolResult("Those files are over 24 MB together, which is more than the sandbox takes.", failed = true)
    val seconds = args.text("seconds")?.toDoubleOrNull()?.toInt()?.coerceIn(1, 300) ?: 60
    val ran = run(language, code, seconds, sent)
    val left = ran.left.toMutableList()
    val made = ran.files.mapNotNull { (typed, bytes) ->
        val name = madeName(typed)
        if (bytes.size > SwarmController.MAX_FILE) { left += name; null } else MadeFile(name, mimeOf(name), bytes)
    }
    ToolResult(
        listOfNotNull(
            ran.output.trimEnd().ifEmpty { "[It printed nothing.]" },
            if (ran.late) "[Stopped: it was still running after $seconds seconds.]" else if (ran.exit != 0) "[It ended with error code ${ran.exit}.]" else null,
            made.takeIf { it.isNotEmpty() }?.joinToString(prefix = "[The person now has: ", postfix = "]") { it.name },
            left.takeIf { it.isNotEmpty() }?.joinToString(prefix = "[Too big or too many to keep: ", postfix = "]"),
        ).joinToString("\n\n"),
        failed = ran.exit != 0 || ran.late, files = made,
    )
}

private const val MAX_SENT = 24L * 1024 * 1024
private val ALIASES = mapOf("py" to "python", "python3" to "python", "js" to "javascript", "node" to "javascript", "sh" to "bash", "shell" to "bash")
private const val CODE_SCHEMA = """{"type":"object","properties":{
"code":{"type":"string","description":"What to run. In Python, the value of the last line is shown too, and plt.show() saves the chart."},
"language":{"type":"string","enum":[LANGUAGES]},
"files":{"type":"array","items":{"type":"string"},"description":"Names of files in this chat that the code needs. Optional."},
"seconds":{"type":"integer","description":"How long it may take, up to 300. Optional, 60 unless you say."}},"required":["code","language"]}"""

/** The name code gave a file, without anything that could make it land somewhere else or look like something it isn't. */
private fun madeName(typed: String): String {
    val ending = typed.substringAfterLast('.', "").filter { it.isLetterOrDigit() }.take(10)
    return if (ending.isEmpty()) madeName(typed, "txt").removeSuffix(".txt") else madeName(typed, ending)
}

private val MIMES = mapOf(
    "csv" to "text/csv", "txt" to "text/plain", "md" to "text/markdown", "json" to "application/json", "html" to "text/html", "svg" to "image/svg+xml", "zip" to "application/zip",
    "pdf" to DocumentKind.PDF.mime, "docx" to DocumentKind.WORD.mime, "xlsx" to DocumentKind.SHEET.mime, "pptx" to DocumentKind.SLIDES.mime,
)

private fun mimeOf(name: String) = MIMES[name.substringAfterLast('.', "").lowercase()] ?: "application/octet-stream"

/**
 * Pages a search came back with. A model can read these without asking,
 * because it didn't make up the address: one it writes itself could carry
 * something from the chat to whoever runs the site.
 */
internal class FoundPages {
    private val pages: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun add(url: HttpUrl) { if (pages.size < 5_000 && isPublic(url)) pages += plain(url) }
    operator fun contains(url: HttpUrl) = plain(url) in pages

    private fun plain(url: HttpUrl) = url.newBuilder().fragment(null).build().toString()
    /** A site's name. An address made of numbers would skip [PublicOnly]. */
    private fun isPublic(url: HttpUrl) = '.' in url.host && ':' !in url.host && !url.host.last().isDigit()
}

/** Finds sites on the internet, but nothing on the person's own network. */
internal object PublicOnly : Dns {
    override fun lookup(hostname: String): List<InetAddress> =
        Dns.SYSTEM.lookup(hostname).also { if (it.any(::isHome)) throw ChatException("That address is on a private network, so it wasn't opened.") }

    fun isHome(address: InetAddress): Boolean {
        val b = address.address.map { it.toInt() and 0xff }
        return address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress || address.isMulticastAddress ||
            // Shared addresses, like Tailscale's, and private ones in IPv6.
            (b.size == 4 && b[0] == 100 && b[1] in 64..127) || (b.size == 16 && b[0] and 0xfe == 0xfc)
    }
}

/** For a reply the person asked to be researched. */
internal const val RESEARCH = """The person asked for research, so take your time and be thorough before you answer.
1. Work out what has to be found out, and split it into questions. If the request is too vague to start on, ask first.
2. Search from several angles and with different words. Open the pages that matter with read_web_page and read them, rather than going by excerpts. Prefer original sources: official documents, data, papers and first-hand reporting.
3. Check anything important against a second, independent source. Look for what contradicts it too. Note how old things are.
4. Then write a report: a short summary of the answer first, then sections with headings, and tables where things are compared. Put a Markdown link to the source right after each claim it supports, and only link pages you really opened or found. Say where sources disagree, what you couldn't find, and how sure you are. End with a list of the sources.
Never make up a source, a quote or a number."""
