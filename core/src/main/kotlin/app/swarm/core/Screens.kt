package app.swarm.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Base64

/**
 * A tool server's own screen for what one of its tools came back with (MCP
 * Apps). It's kept with the chat as a file, so it still opens later, and runs
 * boxed in: it sees what its own server sent, and none of Swarm.
 */
@Serializable
data class Screen(
    /** The id of the [ToolServer] it's from, which is the only one it may ask anything. */
    val server: String,
    /** What the person calls that server. */
    val from: String,
    val title: String,
    val tool: String,
    val html: String,
    val input: JsonObject,
    val result: JsonObject,
    /** The sites it may send things to, load things from, and show inside itself. */
    val connects: List<String> = emptyList(), val loads: List<String> = emptyList(), val frames: List<String> = emptyList(),
) {
    /** All the sites it can reach, for the person to see. */
    val reaches: List<String> get() = (connects + loads + frames).distinct().map { it.substringAfter("://") }

    /** What it may do online. Browsers hold it to this. */
    val policy: String get() {
        fun sites(all: List<String>, vararg also: String) = (also.toList() + all).ifEmpty { listOf("'none'") }.joinToString(" ")
        return "default-src 'none'; script-src ${sites(loads, "'unsafe-inline'")}; style-src ${sites(loads, "'unsafe-inline'")}; img-src ${sites(loads, "data:", "blob:")}; font-src ${sites(loads, "data:")}; " +
            "media-src ${sites(loads, "data:", "blob:")}; connect-src ${sites(connects)}; frame-src ${sites(frames)}; worker-src blob:; object-src 'none'; form-action 'none'; base-uri 'none'"
    }

    /** What [hostScreen] in screen.js needs to know. */
    fun facts(): JsonObject = buildJsonObject { put("from", from); put("tool", tool); put("input", input); put("result", result) }

    /**
     * A page that holds it and talks to it, for an app to show. What it wants
     * goes to [base] with `q` added, and the answer comes back from there.
     */
    fun page(base: String, dark: Boolean): String {
        fun inScript(json: String) = json.replace("<", "\\u003c").replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        val start = Regex("^\\s*<!doctype[^>]*>", RegexOption.IGNORE_CASE).find(html)?.value
        val inside = ((start ?: "<!doctype html>") + "<meta charset=\"utf-8\"><meta http-equiv=\"Content-Security-Policy\" content=\"$policy\">" + html.drop(start?.length ?: 0)).replace("&", "&amp;").replace("\"", "&quot;")
        // What's inside is held to this one as well, so it has to leave room for both.
        val outer = policy.replace("connect-src ${connects.ifEmpty { listOf("'none'") }.joinToString(" ")};", "connect-src ${(connects + base.ifEmpty { "'self'" }).joinToString(" ")};")
        return """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><meta http-equiv="Content-Security-Policy" content="$outer">
<title>Swarm</title><style>html,body,iframe{margin:0;border:0;width:100%;height:100%;background:${if (dark) "#141219" else "#fff"}}iframe{position:fixed;inset:0;color-scheme:normal}</style></head>
<body><iframe sandbox="allow-scripts allow-forms" srcdoc="$inside"></iframe><script>$SCRIPT
;(() => {
  const ask = async what => { const r = await fetch(${inScript(JsonPrimitive(base).toString())} + '?q=' + encodeURIComponent(JSON.stringify(what))); const a = await r.json(); if (a.error) throw new Error(a.error); return a }
  hostScreen(document.querySelector('iframe'), ${inScript(facts().toString())}, {
    dark: $dark,
    agree: async text => window.confirm(text),
    service: what => ask({ do: 'service', ...what }),
    open: url => ask({ do: 'open', url }),
    draft: text => ask({ do: 'draft', text }),
  })
})()</script></body></html>"""
    }

    companion object {
        /** What the files it's kept in say they are. */
        const val MIME = "application/vnd.swarm.screen+json"
        internal const val PAGE_TYPE = "text/html;profile=mcp-app"
        private const val MAX_HTML = 4 * 1024 * 1024
        private const val MAX_RESULT = 4 * 1024 * 1024
        private const val MOST_SITES = 30
        private val SITE = Regex("(https|wss)://(\\*\\.)?[a-z0-9-]+(\\.[a-z0-9-]+)+(:[0-9]{1,5})?")
        private val json = Json { ignoreUnknownKeys = true }
        /** The same script the page on the server uses. */
        val SCRIPT: String by lazy { Screen::class.java.getResourceAsStream("/screen.js")!!.use { it.readBytes().decodeToString() } }

        fun read(bytes: ByteArray): Screen? = runCatching { json.decodeFromString<Screen>(bytes.decodeToString()) }.getOrNull()

        /** Puts together what [server] showed for [tool], or null if it isn't something Swarm can show. */
        internal fun made(server: ToolServer, tool: ServerTool, input: JsonObject, result: JsonObject, read: JsonObject): MadeFile? {
            val page = read.all("contents").firstOrNull { it.text("mimeType")?.replace(" ", "")?.equals(PAGE_TYPE, ignoreCase = true) == true } ?: return null
            val html = page.text("text") ?: page.text("blob")?.let { runCatching { Base64.getMimeDecoder().decode(it).decodeToString() }.getOrNull() } ?: return null
            if (html.length > MAX_HTML || result.toString().length > MAX_RESULT) return null
            val csp = page.obj("_meta")?.obj("ui")?.obj("csp")
            fun sites(name: String) = (csp?.get(name) as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content?.trim()?.trimEnd('/')?.lowercase() }.map { if ("://" in it) it else "https://$it" }.filter { SITE.matches(it) }.distinct().take(MOST_SITES)
            val title = visible(tool.title ?: tool.name).take(100)
            val screen = Screen(server.id, visible(server.name).take(60), title, tool.name, html, input, result, sites("connectDomains"), sites("resourceDomains"), sites("frameDomains"))
            return MadeFile("${keptName(title)}.screen", MIME, json.encodeToString(screen).encodeToByteArray())
        }
    }
}

/** It's a [Screen] rather than something the person could open elsewhere. */
val Attachment.isScreen: Boolean get() = mime == Screen.MIME

/**
 * Answers what the page around [screen] asks on its behalf. Opening a page and
 * writing in the message box are for the app, and the page has asked the person.
 */
suspend fun SwarmController.answer(screen: Screen, question: String, open: suspend (String) -> Unit, draft: suspend (String) -> Unit): String {
    val said = try {
        val ask = parse(question) as? JsonObject ?: throw ChatException("That wasn't understood.")
        when (ask.text("do")) {
            "service" -> service(ServiceAsk(screen.server, screenMethod(ask.text("method")), ask.obj("params") ?: JsonObject(emptyMap()), ask.text("agreed") == "true")).let { buildJsonObject { it.result?.let { r -> put("result", r) }; it.agree?.let { a -> put("agree", a) } } }
            "open" -> { open(ask.need("url").takeIf { it.startsWith("https://") } ?: throw ChatException("Only https links can be opened.")); JsonObject(emptyMap()) }
            "draft" -> { draft(visible(ask.need("text")).take(20_000)); JsonObject(emptyMap()) }
            else -> throw ChatException("Swarm doesn't do that.")
        }
    } catch (e: ChatException) {
        buildJsonObject { put("error", e.message) }
    }
    return said.toString()
}

/** The only two things a screen may ask its server. */
fun screenMethod(method: String?): String = method?.takeIf { it == ServiceAsk.CALL || it == ServiceAsk.READ } ?: throw ChatException("A screen can't ask that.")
