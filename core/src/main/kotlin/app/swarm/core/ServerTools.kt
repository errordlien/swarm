package app.swarm.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
import java.io.IOException
import java.net.InetAddress
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Where code runs and searches go: the client API of the person's own Honeycomb, and what [sign]s a request to it. */
class Helper(val address: String, val sign: suspend (Request.Builder) -> Unit)

/** What the person's Honeycomb does for models. Its admin turns these on. */
data class Offers(
    val code: Boolean = false, val search: Boolean = false,
    /** Whether code there has what's needed to work on documents, and folders that last from one run to the next. */
    val office: Boolean = false,
    /** Whether it has PowerShell and Terraform. */
    val powershell: Boolean = false,
    /** Whether code there can be allowed to reach some sites. */
    val internet: Boolean = false,
    /** Whether PowerShell can run on Windows there too. */
    val windows: Boolean = false,
    /** Whether there's one with a test domain as well. */
    val domain: Boolean = false,
    /** Whether each person can have a browser of their own there. */
    val browser: Boolean = false,
    /** Whether looking something up gets an empty one, which is thrown away afterwards. */
    val searchBrowser: Boolean = false,
    /** Whether a chat can have a sandbox that stays while it works on code. */
    val workspace: Boolean = false,
    /** Whether an app that runs in one can be looked at in a browser there. */
    val preview: Boolean = false,
)

/**
 * For working on documents the way Claude does, a step at a time in one folder
 * on the server, which goes by [session]. Files can also come from [folders],
 * and [seen] is told which version of one that was.
 */
internal class Workshop(val session: String, val folders: Spots?, val seen: MutableMap<String, String>)

internal class ServerTools(http: OkHttpClient, private val helper: suspend () -> Helper?, private val now: () -> Long = System::currentTimeMillis, private val onChange: (Offers) -> Unit = {}) {
    // It says something every ten seconds while code runs, so silence means it's gone.
    // Honeycomb may take a minute to say that the sandbox is busy.
    private val http = http.newBuilder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(90, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS).stayPut().build()
    private val quick = this.http.newBuilder().callTimeout(6, TimeUnit.SECONDS).build()
    private val turn = Mutex()
    /** The last answer, where it came from, and until when it counts. */
    private var known: Triple<String, Offers, Long>? = null

    /** Something went wrong there since this was last asked, so what it offers may be different now. */
    @Volatile private var doubted = false
    fun wentWrong(): Boolean = doubted.also { doubted = false }

    /** What's on there now, or was a few minutes ago unless it has to be [fresh]. Nothing if it can't be reached. */
    suspend fun offers(fresh: Boolean = false): Offers = turn.withLock {
        val helper = helper()
        if (fresh) known = null
        known?.let { (address, offers, until) -> if (address == helper?.address && now() < until) return@withLock offers }
        val offers = if (helper == null) Offers() else try {
            quick.fetch(Request.Builder().url("${helper.address}/info").build(), WHO) { response ->
                val body = if (response.isSuccessful) parse(response.source(100_000).readUtf8()) as? JsonObject else null
                if (body?.text("name") == "honeycomb") Offers(body.text("sandbox") == "1", body.text("search") == "1", body.text("office") == "1", body.text("powershell") == "1", body.text("internet") == "1", body.text("windows") == "1", body.text("windowsDomain") == "1", body.text("browser") == "1", body.text("searchBrowser") == "1", body.text("workspace") == "1", body.text("preview") == "1") else Offers()
            }
        } catch (_: ChatException) {
            null
        }
        // One that didn't answer is asked again soon.
        known = Triple(helper?.address.orEmpty(), offers ?: Offers(), now() + if (offers == null) 60_000 else 600_000)
        onChange(offers ?: Offers())
        offers ?: Offers()
    }

    /** Asks again next time, and until then takes it that nothing's there if it didn't even answer. */
    private suspend fun doubt(helper: Helper, answered: Boolean) = turn.withLock {
        doubted = true
        known = if (answered) null else Triple(helper.address, Offers(), now() + 60_000)
        if (!answered) onChange(Offers())
    }

    private suspend fun ask(path: String, change: Request.Builder.() -> Unit = {}): JsonObject {
        val helper = helper() ?: throw ChatException("Sign in with Matrix in Settings first, so Swarm can reach your Honeycomb.")
        val request = Request.Builder().url("${helper.address}/$path".toHttpUrl()).apply(change)
        helper.sign(request)
        var answered = false
        return try { http.fetch(request.build(), WHO) { response ->
            answered = true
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
        } } catch (e: ChatException) {
            doubt(helper, answered)
            throw e
        }
    }

    /** Runs code there. The files it needs go with it, and what it makes comes back. Nothing stays, except in a [workshop]. */
    fun codeTool(files: ChatFiles, workshop: Workshop? = null, offers: Offers = Offers()): Tool =
        boxTool(files, workshop, offers) { job -> ranFrom(ask("sandbox/run") { post(JobBody(job, workshop?.session)) }) }

    /** Runs something there that leaves nothing behind. */
    suspend fun runCode(job: CodeJob): Ran = ranFrom(ask("sandbox/run") { post(JobBody(job, null)) })

    /** Looks something up, and remembers in [found] which pages came back. */
    fun searchTool(found: FoundPages): Tool = Tool(
        SEARCH, "Search the web",
        "Searches the web and returns titles, addresses and excerpts. Use it for anything recent, anything that may have changed, and facts you aren't sure of. Excerpts are often not enough: open the best pages.",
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
    private class JobBody(private val job: CodeJob, private val session: String?) : RequestBody() {
        override fun contentType() = "application/json".toMediaType()
        override fun writeTo(sink: BufferedSink) {
            fun text(value: String) = JsonPrimitive(value).toString()
            sink.writeUtf8("{\"language\":${text(job.language)},\"code\":${text(job.code)},\"seconds\":${job.seconds},")
            if (job.windows != null) sink.writeUtf8("\"system\":${text(job.windows)},")
            if (job.sites.isNotEmpty()) sink.writeUtf8("\"sites\":${JsonArray(job.sites.map(::JsonPrimitive))},")
            if (session != null) sink.writeUtf8("\"session\":${text(session)},\"look\":${JsonArray(job.look.map(::JsonPrimitive))},")
            sink.writeUtf8("\"files\":[")
            job.files.entries.forEachIndexed { i, (name, bytes) ->
                sink.writeUtf8("${if (i > 0) "," else ""}{\"name\":${text(name)},\"data\":\"")
                for (at in bytes.indices step PIECE) sink.write(Base64.getEncoder().encode(bytes.copyOfRange(at, minOf(at + PIECE, bytes.size))))
                sink.writeUtf8("\"}")
            }
            sink.writeUtf8("]}")
        }
    }

    /** A line to the person's own browser there. It starts when it's first needed, and keeps their sign-ins. */
    suspend fun browserLine(): BrowserLine {
        val helper = helper() ?: throw ChatException("Sign in with Matrix in Settings first, so Swarm can reach your Honeycomb.")
        return ServerLine(http, helper)
    }

    /** A line to a new, empty browser there, which is gone once the line ends. */
    suspend fun emptyBrowserLine(): BrowserLine {
        val helper = helper() ?: throw ChatException("Sign in with Matrix in Settings first, so Swarm can reach your Honeycomb.")
        return ServerLine(http, helper, "search/browser")
    }

    /** A line to a browser that shows what runs in a chat's workspace. Everyone who opens one sees the same. */
    suspend fun previewLine(chatId: String): BrowserLine {
        val helper = helper() ?: throw ChatException("Sign in with Matrix in Settings first, so Swarm can reach your Honeycomb.")
        return ServerLine(http, helper, "workspace/${spaceOf(chatId)}/browser")
    }

    /** The workspace of a chat there. */
    fun workBox(chatId: String): WorkBox = ServerBox(http, helper, spaceOf(chatId))

    private fun spaceOf(chatId: String) = MessageDigest.getInstance("SHA-256").digest("workspace for $chatId".encodeToByteArray()).joinToString("") { "%02x".format(it) }.take(40)

    /** Ends the browser there and deletes everything it kept. */
    suspend fun forgetBrowser() { ask("browser") { delete() } }

    companion object {
        const val CODE = "run_code"
        const val SEARCH = "web_search"
        private const val WHO = "Your Honeycomb"
        private const val MAX_ANSWER = 64L * 1024 * 1024
        /** Divides by three, so the pieces join up as base64. */
        private const val PIECE = 48 * 1024
        private const val SEARCH_SCHEMA = """{"type":"object","properties":{
"query":{"type":"string","description":"A few words, as for any search engine"},
"since":{"type":"string","enum":["day","month","year"],"description":"Only pages from the last day, month or year. Optional."},
"news":{"type":"boolean","description":"Look through news only. Optional."},
"page":{"type":"integer","description":"2 for the next results, and so on. Optional."}},"required":["query"]}"""
    }
}

/** Somewhere near that runs code in the same sandbox as the server's: this computer, or one that's linked. */
internal class NearBox(val offers: Offers, val run: suspend (CodeJob, session: String?) -> JsonObject)

/** For running code in the sandbox that Honeycomb and [DockerCode] have, wherever that is. */
internal fun boxTool(files: ChatFiles, workshop: Workshop?, offers: Offers, run: suspend (CodeJob) -> Ran): Tool = codeTool(
    files, "Python has pandas, numpy, scipy, matplotlib, seaborn, scikit-learn, openpyxl, python-docx, python-pptx, pypdf, reportlab and Pillow. " +
        (if (offers.powershell) "$POWERSHELL ${if (!offers.windows) NO_WINDOWS else if (offers.domain) "$WINDOWS $DOMAIN" else "$WINDOWS $NO_DOMAIN"} " else "") + if (offers.internet) Sites.ABOUT else "There's no internet, and nothing can be installed.",
    listOfNotNull("python", "javascript", "bash", "powershell".takeIf { offers.powershell }), workshop, offers.internet, listOfNotNull("windows".takeIf { offers.windows }, "windows-domain".takeIf { offers.windows && offers.domain }), run,
)

/** What the sandbox answers with. */
internal fun ranFrom(answer: JsonObject): Ran = try {
    fun files(name: String) = answer.list(name).filterIsInstance<JsonObject>().mapNotNull { file ->
        val typed = file.text("name") ?: return@mapNotNull null
        try { typed to Base64.getDecoder().decode(file.text("data").orEmpty()) } catch (_: IllegalArgumentException) { null }
    }
    fun names(name: String) = answer.list(name).mapNotNull { (it as? JsonPrimitive)?.content }
    Ran(
        answer.text("output").orEmpty(), answer.text("exitCode")?.toIntOrNull() ?: 0, answer.text("timedOut") == "true", files("files"), names("leftOut"),
        files("looks"), names("notShown"), answer.text("fresh") == "true", answer.text("kept") == "true", names("already"), names("refused"),
    )
} catch (e: OutOfMemoryError) {
    throw ChatException("What the code made is too big for this device.", e)
}

/** For running code wherever [run] does that. [about] says what's there. */
internal fun codeTool(files: ChatFiles, about: String, languages: List<String>, workshop: Workshop? = null, internet: Boolean = false, windows: List<String> = emptyList(), run: suspend (CodeJob) -> Ran): Tool = Tool(
    ServerTools.CODE, "Run code",
    "Runs ${languages.dropLast(1).joinToString { spoken(it) }} or ${spoken(languages.last())} code in a sandbox and returns what it prints. Use it for calculations, working with data, making charts and pictures, converting files, and checking code before you hand it over. " +
        if (workshop != null) "$about\n$OFFICE" + (if (workshop.folders != null) FROM_FOLDERS else "") else "$about Files the person attached, or that tools made, can be used by naming them in files; they're then in the current folder. Anything the code saves there goes into the chat for the person, so only save what they should get. " +
        "Each run starts afresh: variables are gone, and files from an earlier run have to be named again.",
    parse(CODE_SCHEMA.replace("LANGUAGES", languages.joinToString(",") { "\"$it\"" }).replace("LOOK", if (workshop != null) LOOK_SCHEMA else "").replace("SITES", if (internet) Sites.SCHEMA else "").replace("SYSTEM", if (windows.isEmpty()) "" else SYSTEM_SCHEMA.replace("WINDOWS", windows.joinToString(",") { "\"$it\"" })).replace("up to 300", if (internet) "up to 300, or 900 with sites" else "up to 300").replace("60 unless you say", if (internet) "60 unless you say, or 300 with sites" else "60 unless you say")) as JsonObject,
    asks = internet, extra = true,
    // Names that don't make sense are turned down below, without bothering anyone.
    known = { Sites.of(it).isNullOrEmpty() },
    doubt = { args, _ -> Sites.of(args).orEmpty().let { sites -> if (Sites.onlyPackages(sites, args.text("code").orEmpty())) null else Doubt(covers = sites, always = "Allow these sites in this chat") } },
    covers = { Sites.of(it).orEmpty().joinToString(" ") },
    about = { args -> Sites.of(args)?.takeIf { internet && it.isNotEmpty() }?.let(Sites::question) },
) { args ->
    val code = args.text("code")?.takeIf { it.isNotBlank() } ?: return@Tool ToolResult("There was no code to run.", failed = true)
    val language = args.text("language")?.lowercase()?.let { ALIASES[it] ?: it } ?: "python"
    val system = args.text("system")?.trim()?.lowercase()
    if (system !in setOf(null, "", "linux", "windows", "windows-domain")) return@Tool ToolResult("\"system\" is linux, windows or windows-domain.", failed = true)
    val onWindows = system == "windows" || system == "windows-domain"
    if (system == "windows-domain" && windows == listOf("windows")) return@Tool ToolResult("The Windows on the person's Honeycomb has no test domain. Its admin can install it again there, under AI tools, to get one.", failed = true)
    if (onWindows && system !in windows) return@Tool ToolResult("There's no Windows to run code on here. If the person has a Honeycomb, its admin can add a Windows sandbox there, under AI tools.", failed = true)
    if (onWindows && language != "powershell") return@Tool ToolResult("On Windows only powershell runs. Use Linux for $language.", failed = true)
    val sites = Sites.of(args) ?: return@Tool ToolResult("\"sites\" has to be exact names, like registry.terraform.io, or one of powershell, terraform, python, npm and github. No addresses with a path or a number, and no *.", failed = true)
    if (sites.isNotEmpty() && !internet) return@Tool ToolResult("Code can't use the internet here. If it runs on the person's Honeycomb, its admin can turn that on there, under AI tools.", failed = true)
    /** A path the way the code sees it, within its folder. */
    fun inside(path: String) = WINDOWS_WORK.find(path)?.let { path.substring(it.value.length).replace('\\', '/') } ?: path.removePrefix("/work/")
    val sent = linkedMapOf<String, ByteArray>()
    val taken = HashSet<String>()
    for (typed in args.list("files").mapNotNull { (it as? JsonPrimitive)?.content }) {
        // Where it is there, as some models write it.
        val name = if (workshop != null) inside(typed) else typed
        val spot = workshop?.folders?.takeIf { files.find(name) == null || '/' in name || '\\' in name }?.orNull(name)
        if (spot != null) {
            val content = spot.mount.files.read(spot.path, MAX_SENT)
            val short = spot.path.substringAfterLast('/').substringAfterLast('\\')
            if (short in sent) return@Tool ToolResult("Two of those files are called \"$short\". Use them in separate runs, and rename one in between.", failed = true)
            workshop.seen[spot.id] = content.version
            sent[short] = content.bytes
            continue
        }
        val file = files.find(name) ?: return@Tool ToolResult("There's no file called \"$name\" in this chat. It has: ${files.list().joinToString { it.name }.ifEmpty { "none" }}.", failed = true)
        if (file.name in sent && file.id !in taken) return@Tool ToolResult("Two of those files are called \"${file.name}\". Use them in separate runs, and rename one in between.", failed = true)
        taken += file.id
        sent[file.name] = files.bytes(file.name) ?: return@Tool ToolResult("\"$name\" isn't on this device.", failed = true)
    }
    if (sent.values.sumOf { it.size.toLong() } > MAX_SENT) return@Tool ToolResult("Those files are over 24 MB together, which is more than the sandbox takes.", failed = true)
    val seconds = args.text("seconds")?.toDoubleOrNull()?.toInt()?.coerceIn(1, if (sites.isEmpty() && !onWindows) 300 else 900) ?: if (sites.isEmpty()) 60 else 300
    val look = args.list("look").mapNotNull { (it as? JsonPrimitive)?.content }.filter { it.isNotBlank() }.map(::inside).take(MAX_LOOKS).takeIf { workshop != null }.orEmpty()
    val ran = try { run(CodeJob(language, code, seconds, sent, look, sites, system.takeIf { onWindows })) } catch (e: ChatException) {
        if (workshop == null) throw e
        throw ChatException("${e.message} If you now have tools called open_document and edit_document, use those for documents. They work without the sandbox, and don't know what was in its folder.", e)
    }
    val left = ran.left.toMutableList()
    val made = ran.files.mapNotNull { (typed, bytes) ->
        val name = madeName(typed)
        if (bytes.size > SwarmController.MAX_FILE) { left += name; null } else MadeFile(name, mimeOf(name), bytes)
    }
    val looks = ran.looks.mapNotNull { (name, bytes) -> SwarmController.imageType(bytes)?.let { Look(visible(name), it, bytes) } }
    val unseen = ran.unseen + ran.looks.map { it.first }.filter { name -> looks.none { it.name == visible(name) } }
    ToolResult(
        listOfNotNull(
            "[The folder was empty when this began, apart from files named in this call.]".takeIf { workshop != null && ran.fresh },
            ran.already.takeIf { it.isNotEmpty() }?.joinToString(prefix = "[Already in the folder and changed there since, so left as it is: ", postfix = ". To have it as it was, or another file of that name, move or delete it there first and name it again in the next run.]") { visible(it) },
            ran.output.trimEnd().ifEmpty { "[It printed nothing.]" },
            if (ran.late) "[Stopped: it was still running after $seconds seconds.]" else if (ran.exit != 0) "[It ended with error code ${ran.exit}.]" else null,
            ran.refused.takeIf { it.isNotEmpty() }?.joinToString(prefix = "[It tried to reach sites it wasn't allowed: ", postfix = ". If the code needs them, run it again with them in sites too.]") { visible(it).take(260) },
            made.takeIf { it.isNotEmpty() }?.joinToString(prefix = "[The person now has: ", postfix = "]") { it.name },
            left.takeIf { it.isNotEmpty() }?.joinToString(prefix = "[Too big or too many to keep: ", postfix = "]"),
            looks.takeIf { it.isNotEmpty() }?.joinToString(prefix = "[To look at: ", postfix = "]") { it.name },
            unseen.takeIf { it.isNotEmpty() }?.joinToString(prefix = "[Not there, not a picture, or too much to show: ", postfix = "]") { visible(it) },
            "[The folder has got too big to keep (24 MB packed), so the next run starts with an empty one.]".takeIf { workshop != null && !ran.kept },
        ).joinToString("\n\n"),
        failed = ran.exit != 0 || ran.late, files = made, looks = looks,
    )
}

/** How Claude goes about it. The instructions themselves are on the server, as Anthropic publishes them. */
private const val OFFICE = """Also use it for everything to do with Word, Excel, PowerPoint and PDF files: reading them closely, changing them and making them.
The current folder, /work, is kept from one run to the next in this chat, until two hours after the last. Variables and /tmp are not. Files the person attached, or that tools made (pictures from make_image too), are put there when you name them in files. Once is enough. The person gets what you save in /work/outputs, and nothing else, so put finished files there.
Before you work on such a file, read the instructions for its kind, one at a time and with nothing else in the run, and then follow them: cat /skills/docx/SKILL.md for Word, /skills/pptx/SKILL.md for PowerPoint, /skills/xlsx/SKILL.md for Excel, /skills/pdf/SKILL.md for PDF. Script paths in them start from that folder. What they need is installed. Where they say to view or read images, name the pictures in look: you're shown them after the run. Look at the finished pages this way before you say something is done, and fix what's wrong.
To change a file the person has, change that file and leave the rest of it as it was. Don't make it again. To put another picture in, swap the picture inside the file, and mind its proportions."""
private const val FROM_FOLDERS = "\nFiles in linked folders can be named in files too, by their path. To put a finished file in a folder, or back where it was, use save_to_folder afterwards."
private const val LOOK_SCHEMA = """
"look":{"type":"array","items":{"type":"string"},"description":"Pictures in the folder to show you once the code has run, like page-*.jpg. PNG or JPEG, at most 20. Optional."},"""
private const val MAX_LOOKS = 20
/** Puts a file from the chat into a linked folder, or over the one there. The chat keeps what was there, stored by [keep]. */
internal fun saveTool(files: ChatFiles, folders: Spots, seen: MutableMap<String, String>, keep: (MadeFile) -> Attachment): Tool = Tool(
    "save_to_folder", "Save a file in a folder",
    "Puts a file from this chat into a linked folder, or replaces the one that's there. The chat keeps the one it replaces. Use it when the person wanted a file in a folder changed, or something new put in one.",
    schema(Triple("file_name", "string", "Name of the file in this chat"), Triple("path", "string", if (folders.named) "Where it goes, starting with the folder's name and ending in the file's" else "Where it goes in the working folder, ending in the file's name")),
    extra = true, known = { folders.orNull(it.text("path"))?.mount?.files is Checkout }, doubt = { args, _ -> changeDoubt(folders.orNull(args.text("path"))) }, covers = { folders.orNull(it.text("path"))?.mount?.key.orEmpty() }, about = { if (folders.named) folders.orNull(it.text("path"))?.mount?.where else null },
) { args ->
    try {
        val typed = args.text("file_name") ?: throw ChatException("\"file_name\" is missing.")
        val bytes = files.bytes(typed) ?: throw ChatException("There's no file called \"$typed\" in this chat. It has: ${files.list().joinToString { it.name }.ifEmpty { "none" }}.")
        val spot = folders.of(args.text("path")?.takeIf { it.isNotBlank() } ?: throw ChatException("\"path\" is missing."))
        if (spot.mount.readOnly) throw ChatException("\"${spot.mount.name}\" is linked for reading only, so nothing in it can be changed. The person can save the file from the chat.")
        val short = spot.path.substringAfterLast('/').substringAfterLast('\\')
        if (short.isEmpty()) throw ChatException("\"${spot.shown}\" is a folder. End the path with a name for the file.")
        val now = spot.mount.files.version(spot.path)
        // Not forgotten until it's read again, so trying the same once more doesn't get past this.
        if (now != null && seen[spot.id] != now) throw ChatException(
            if (spot.id in seen) "\"${spot.shown}\" has changed since you got it. Use run_code to get it again, with its path in files, and redo your change."
            else "There's already a \"${spot.shown}\", and you haven't seen what's in it. If it's to be replaced, get it first with run_code, with its path in files. Otherwise use another name.",
        )
        val old = if (now == null) null else {
            val there = spot.mount.files.read(spot.path, SwarmController.MAX_FILE.toLong())
            if (there.version != now) throw ChangedException(spot.shown)
            val ending = short.substringAfterLast('.', "")
            val name = (if (ending.isEmpty()) short else short.dropLast(ending.length + 1)) + " (before)" + if (ending.isEmpty()) "" else ".$ending"
            // Before it's gone.
            withContext(Dispatchers.IO) { keep(MadeFile(name, mimeOf(short), there.bytes)) }
        }
        seen[spot.id] = spot.write(bytes, now)
        ToolResult(if (old == null) "Saved as ${spot.shown}." else "Replaced ${spot.shown}. The person can get the one before from the chat.", kept = listOfNotNull(old))
    } catch (e: ChatException) {
        ToolResult(e.message!!, failed = true)
    } catch (e: IOException) {
        ToolResult("That didn't work: ${e.message ?: e::class.simpleName}", failed = true)
    }
}

internal const val MAX_SENT = 24L * 1024 * 1024
private val ALIASES = mapOf("py" to "python", "python3" to "python", "js" to "javascript", "node" to "javascript", "sh" to "bash", "shell" to "bash", "pwsh" to "powershell", "ps1" to "powershell")
private fun spoken(language: String) = when (language) { "python" -> "Python"; "javascript" -> "JavaScript"; "bash" -> "shell"; "powershell" -> "PowerShell"; else -> language }

internal const val POWERSHELL = "PowerShell 7 has PSScriptAnalyzer and Pester, and the shell has Terraform. Check scripts and configurations here before you hand them over: Invoke-ScriptAnalyzer for style and mistakes, Get-Command and Get-Help for whether a command and its parameters exist once its module is installed, terraform fmt and validate. Don't sign in to anyone's systems from here."
private const val NO_WINDOWS = "It's Linux, so modules that only work on Windows, like ActiveDirectory, can't be tried here; say so when that matters."
private const val WINDOWS = "It's Linux, which is quickest. For what only works on Windows, set system to windows: PowerShell 7 on a fresh Windows Server 2025, as an administrator, with the ActiveDirectory, GroupPolicy, DnsServer, DhcpServer, Hyper-V and other admin modules, and Windows PowerShell 5.1 as powershell.exe. It can take a minute to start. The current folder there is C:\\work, with the same files."
private const val NO_DOMAIN = "There's no domain or other server behind it, so check commands and parameters there, and say what couldn't be run."
private const val DOMAIN = "That one is in no domain. To try something against Active Directory, set system to windows-domain, which is slower still: the domain controller of a throwaway domain, hive.test, as a domain administrator, with made-up people in OU=Staff, groups, computers and a policy. Look at what's there before you use names from it. Every run starts with the same domain again, and it isn't the person's own, so never present what's in it as theirs. There are no other servers."
private val WINDOWS_WORK = Regex("""^c:[\\/]work[\\/]""", RegexOption.IGNORE_CASE)
private const val SYSTEM_SCHEMA = """
"system":{"type":"string","enum":["linux",WINDOWS],"description":"Where to run it. Windows only takes powershell, and is only for what needs Windows. Optional, linux unless you say."},"""
private const val CODE_SCHEMA = """{"type":"object","properties":{LOOKSITESSYSTEM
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

internal fun mimeOf(name: String) = MIMES[name.substringAfterLast('.', "").lowercase()] ?: "application/octet-stream"

/**
 * Pages a search came back with. A model can read these without asking,
 * because it didn't make up the address: one it writes itself could carry
 * something from the chat to whoever runs the site.
 */
internal class FoundPages {
    private val pages: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val guesses = ConcurrentHashMap<String, MutableSet<String>>()

    /** Counts an address the model made up. False once there are more than [most] on that site. */
    fun madeUp(url: HttpUrl, most: Int): Boolean {
        val site = guesses.getOrPut(url.host.split('.').takeLast(if (url.host.substringAfterLast('.').length == 2) 3 else 2).joinToString(".")) { ConcurrentHashMap.newKeySet() }
        return plain(url) in site || (site.size < most && site.add(plain(url)))
    }

    fun add(url: HttpUrl) { if (pages.size < 5_000 && isPublic(url)) pages += plain(url) }
    operator fun contains(url: HttpUrl) = plain(url) in pages

    private fun plain(url: HttpUrl) = url.newBuilder().fragment(null).build().toString()
    companion object {
        /** A site's name. An address made of numbers would skip [PublicOnly]. */
        fun isPublic(url: HttpUrl) = '.' in url.host && ':' !in url.host && !url.host.last().isDigit()
    }
}

/** Finds sites on the internet, but nothing on the person's own network. */
internal object PublicOnly : Dns {
    override fun lookup(hostname: String): List<InetAddress> =
        Dns.SYSTEM.lookup(hostname).also { if (it.any(::isHome)) throw ChatException("That address is on a private network, so it wasn't opened.") }

    /** Whether [host] leads to the network at home, from here. A name that leads nowhere doesn't. */
    suspend fun hides(host: String): Boolean = withContext(Dispatchers.IO) { try { Dns.SYSTEM.lookup(host).any(::isHome) } catch (_: IOException) { false } }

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
2. Look each of them up, from several angles and with different words, with a question of its own for each. Prefer original sources: official documents, data, papers and first-hand reporting.
3. Check anything important against a second, independent source. Look for what contradicts it too. Note how old things are.
4. Then write a report: a short summary of the answer first, then sections with headings, and tables where things are compared. Put a Markdown link to the source right after each claim it supports, and only link pages that were really opened or found. Say where sources disagree, what you couldn't find, and how sure you are. End with a list of the sources.
Never make up a source, a quote or a number."""
