package app.swarm.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okio.HashingSink
import okio.buffer
import okio.sink
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Opens a page nobody sees. Closing it stops whatever runs in it, at once. It calls `gone` if the page dies by itself. */
fun interface HiddenBrowser {
    suspend fun open(address: String, gone: () -> Unit): Closeable
}

/** What came of running some code. */
internal class Ran(val output: String, val exit: Int, val late: Boolean, val files: List<Pair<String, ByteArray>>, val left: List<String>, val looks: List<Pair<String, ByteArray>> = emptyList(), val unseen: List<String> = emptyList(), val fresh: Boolean = false, val kept: Boolean = true, val already: List<String> = emptyList(), /** Sites it tried that it wasn't allowed. */ val refused: List<String> = emptyList())

/** Some code to run, and what goes with it. */
internal class CodeJob(val language: String, val code: String, val seconds: Int, val files: Map<String, ByteArray>, val look: List<String> = emptyList(), val sites: List<String> = emptyList(), /** "windows" or "windows-domain" instead of Linux. */ val windows: String? = null)

/**
 * Runs Python and JavaScript on this device, inside a browser's own sandbox.
 * Python is Pyodide, which is CPython built for browsers. It's downloaded the
 * first time, and so are the packages the code imports.
 *
 * The page is served by the app to itself, because that lets the app say, with
 * a content security policy, that nothing in it can reach anything else. Not
 * even code that gets out of Python: that's still only a web page.
 */
class LocalCode(private val folder: File, private val browser: HiddenBrowser) {
    private val http = baseHttp.newBuilder().callTimeout(5, TimeUnit.MINUTES).build()
    /** One at a time, as each takes a few hundred megabytes of memory. */
    private val turn = Mutex()
    private val home = File(folder, VERSION)

    internal suspend fun run(language: String, code: String, seconds: Int, files: Map<String, ByteArray>): Ran = turn.withLock {
        if (language != "python" && language != "javascript") throw ChatException("Only Python and JavaScript can run on this device.")
        if (language == "python") withContext(Dispatchers.IO) {
            folder.listFiles()?.filter { it.name != VERSION }?.forEach { it.deleteRecursively() }
            CORE.keys.forEach { file(it) }
        }
        val names = files.keys.toList()
        val job = buildJsonObject {
            put("language", language); put("code", code)
            putJsonArray("files") { names.forEach { add(it) } }
            putJsonArray("packages") { HIDDEN.filterKeys { it.containsMatchIn(code) }.values.flatten().distinct().forEach { add(it) } }
        }.toString()
        val run = Run(job, names.map(files::getValue))
        withContext(Dispatchers.IO) {
            Hatch(run::answer).use { door ->
                val serving = launch { door.serve() }
                try {
                    // Stopping halfway would leave a browser behind that nobody closes.
                    val page = withContext(NonCancellable) { browser.open(door.address + "page.html") { run.fail("The code stopped the page it ran in. It may have needed more memory than there is.") } }
                    try {
                        withTimeoutOrNull(START) { run.started.await() } ?: throw ChatException("Python didn't start on this device. Try again, with fewer packages if it used many.")
                        val done = withTimeoutOrNull(seconds * 1000L) { run.done.await() }
                        run.result(done)
                    } finally {
                        withContext(NonCancellable) { page.close() }
                    }
                } finally {
                    door.close()
                    serving.cancel()
                }
            }
        }
    }

    internal fun tool(files: ChatFiles): Tool = codeTool(
        files, "Python has its standard library, pandas, numpy, scipy, matplotlib, scikit-learn, statsmodels, sympy, networkx, Pillow, lxml and other packages that Pyodide comes with, but not openpyxl, python-docx or seaborn: use the tools for making documents for Office files. " +
            "JavaScript only has the language itself and console.log, no files. There's no internet, and nothing can be installed.",
        listOf("python", "javascript"),
    ) { run(it.language, it.code, it.seconds, it.files) }

    /** A part of Python, or a package, checked against the hash it's known by. */
    private fun file(name: String): File {
        val kept = File(home, name)
        if (kept.isFile) return kept
        val hash = CORE[name] ?: packages[name] ?: throw IOException("No such file.")
        home.mkdirs()
        val part = File.createTempFile("part", null, home)
        try {
            val from = (if (name in CORE) "$PLACE/npm/pyodide@$VERSION/$name" else "$PLACE/pyodide/v$VERSION/full/$name").toHttpUrl()
            val found = HashingSink.sha256(part.sink())
            try {
                http.newCall(Request.Builder().url(from).build()).execute().use { answer ->
                    if (!answer.isSuccessful) throw ChatException("Couldn't download Python for this device (error ${answer.code}).")
                    found.buffer().use { it.writeAll(answer.source(MAX_PART)) }
                }
            } catch (e: IOException) {
                throw if (e is ChatException) e else ChatException("Couldn't download Python for this device. It's needed the first time code runs, and for each new package.", e)
            }
            if (found.hash.hex() != hash) throw ChatException("What was downloaded for Python isn't what it should be, so it wasn't used.")
            if (!part.renameTo(kept) && !kept.isFile) throw IOException("Couldn't keep $name.")
            return kept
        } finally {
            part.delete()
        }
    }

    /** What's in Pyodide's own list, whose hash is known. */
    private val packages: Map<String, String> by lazy {
        val list = (parse(file("pyodide-lock.json").readText()) as? JsonObject)?.get("packages") as? JsonObject
        list.orEmpty().values.filterIsInstance<JsonObject>().mapNotNull { one ->
            val name = one.text("file_name")?.takeIf { SAFE.matches(it) } ?: return@mapNotNull null
            one.text("sha256")?.let { name to it }
        }.toMap()
    }

    private inner class Run(private val job: String, private val given: List<ByteArray>) {
        val started = CompletableDeferred<Unit>()
        val done = CompletableDeferred<JsonObject>()
        private val printed = ByteArrayOutputStream()
        private var tooMuch = false
        private val made = ConcurrentHashMap<Int, ByteArray>()

        fun fail(why: String) { val e = ChatException(why); started.completeExceptionally(e); done.completeExceptionally(e) }

        /** Nothing here can be trusted to be true, only to be about this one run. */
        fun answer(method: String, path: String, query: String, body: ByteArray): Any? {
            if (method == "GET") return when (path) {
                "job" -> job.encodeToByteArray()
                "file" -> query.toIntOrNull()?.let(given::getOrNull)
                in OWN -> LocalCode::class.java.getResourceAsStream("run/$path")!!.use(InputStream::readBytes)
                in CORE -> file(path)
                else -> if (SAFE.matches(path)) try { file(path) } catch (e: ChatException) { fail(e.message!!); null } catch (_: IOException) { null } else null
            }
            when (path) {
                "started" -> started.complete(Unit)
                "printed" -> synchronized(printed) {
                    val room = MAX_PRINTED - printed.size()
                    if (body.size > room) tooMuch = true
                    printed.write(body, 0, minOf(room, body.size))
                }
                "made" -> query.toIntOrNull()?.takeIf { it in 0 until MAX_MADE }?.let { made[it] = body }
                "done" -> (parse(body.decodeToString()) as? JsonObject)?.let(done::complete)
                "failed" -> fail("The code couldn't be run on this device: ${visible(body.decodeToString()).take(500)}")
                else -> return null
            }
            return ByteArray(0)
        }

        fun result(said: JsonObject?): Ran {
            fun names(key: String) = said?.list(key).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content?.take(300) }.take(MAX_MADE)
            val text = synchronized(printed) { printed.toString("UTF-8") } + if (tooMuch) "\n[It printed more than this, which was left out.]" else ""
            return Ran(text, said?.text("exit")?.toIntOrNull() ?: 1, said == null, names("files").mapIndexedNotNull { i, name -> made[i]?.let { name to it } }, names("left"))
        }
    }

    companion object {
        /** From the npm package, whose files these hashes are of. The list in it has the packages' own. */
        internal const val VERSION = "314.0.8"
        private val CORE = mapOf(
            "pyodide.mjs" to "1bb8cc14f9405aaa7cd4e00c12edd0a8539de9cc026618d6ee5a9663f367dc70",
            "pyodide.asm.mjs" to "22514b8be6980e28a02c8b1d6387ce8dfe666fc4edf8d547cff5dce29ff4d972",
            "pyodide.asm.wasm" to "e14d49ceca9b4a0e274ea918f3a898de2d3880b6e5573a6cfe1a2267ecc70329",
            "python_stdlib.zip" to "2bd3394a145bfbbe5bbc9d9d6ab9136abbb986c6fef6c142b3a2962227aa5c28",
            "pyodide-lock.json" to "5dc2fc119108bc148c7457dc86e7675b5c87e1cafd420b9c34c1eaef7b36c010",
        )
        private const val PLACE = "https://cdn.jsdelivr.net"
        private val OWN = setOf("page.html", "page.js", "worker.js", "run.py")
        private val SAFE = Regex("[A-Za-z0-9][A-Za-z0-9._+-]{0,150}\\.(whl|zip|tar\\.gz)")
        /** Packages that others use without the code importing them. */
        private val HIDDEN = mapOf(Regex("\\.plot\\b|\\.style\\b") to listOf("matplotlib"), Regex("read_excel") to listOf("python-calamine", "xlrd"), Regex("read_html") to listOf("lxml"))
        private const val MAX_PART = 80L * 1024 * 1024
        /** The worker sends one more than this at most. */
        private const val MAX_PRINTED = 100_000
        private const val MAX_MADE = 20
        /** Starting Python can include downloading large packages. */
        private const val START = 240_000L
    }
}

/** Answers this device only, at an address nobody else knows, until it's closed. */
private class Hatch(private val answer: (method: String, path: String, query: String, body: ByteArray) -> Any?) : Closeable {
    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val secret = ByteArray(24).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
    private val visitors = ConcurrentHashMap.newKeySet<Socket>()
    val address = "http://127.0.0.1:${socket.localPort}/$secret/"

    override fun close() {
        socket.close()
        visitors.forEach { runCatching { it.close() } }
    }

    suspend fun serve() = coroutineScope {
        while (true) {
            currentCoroutineContext().ensureActive()
            val visitor = try { socket.accept() } catch (_: IOException) { break }
            visitors += visitor
            launch(Dispatchers.IO) {
                try { visitor.use(::meet) } catch (_: IOException) {} finally { visitors -= visitor }
            }
        }
    }

    private fun meet(visitor: Socket) {
        visitor.soTimeout = 30_000
        val into = visitor.getInputStream().buffered()
        fun line(): String = StringBuilder().also { while (it.length < 8_000) { val c = into.read(); if (c < 0 || c == '\n'.code) break; it.append(c.toChar()) } }.toString().trim()
        val first = line().split(' ')
        var length = 0
        var host = ""
        for (i in 0 until 100) {
            val header = line().ifEmpty { break }
            val value = header.substringAfter(':').trim()
            when (header.substringBefore(':').lowercase()) { "content-length" -> length = value.toIntOrNull() ?: -1; "host" -> host = value }
        }
        val path = first.getOrNull(1).orEmpty()
        val ours = first.size == 3 && host == "127.0.0.1:${socket.localPort}" && MessageDigest.isEqual(path.take(secret.length + 2).encodeToByteArray(), "/$secret/".encodeToByteArray())
        val found = if (!ours || length !in 0..MAX_BODY) null else {
            val body = ByteArray(length)
            var at = 0
            while (at < length) { val n = into.read(body, at, length - at); if (n < 0) return; at += n }
            val name = path.drop(secret.length + 2)
            answer(first[0], name.substringBefore('?'), name.substringAfter('?', ""), body)
        }
        val size = when (found) { is File -> found.length(); is ByteArray -> found.size.toLong(); else -> 0 }
        val type = when (path.substringBefore('?').substringAfterLast('.')) { "html" -> "text/html; charset=utf-8"; "js", "mjs" -> "text/javascript"; "wasm" -> "application/wasm"; "json" -> "application/json"; else -> "application/octet-stream" }
        visitor.getOutputStream().buffered().apply {
            write("HTTP/1.1 ${if (found == null) "404 Not Found" else "200 OK"}\r\nContent-Type: $type\r\nContent-Length: $size\r\nContent-Security-Policy: $POLICY\r\nX-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".encodeToByteArray())
            when (found) { is File -> found.inputStream().use { it.copyTo(this) }; is ByteArray -> write(found) }
            flush()
        }
    }

    private companion object {
        const val MAX_BODY = 21 * 1024 * 1024
        /** 'self' is this address and port, so nothing else on the device or the network can be reached. */
        const val POLICY = "default-src 'none'; script-src 'self' 'unsafe-eval' 'wasm-unsafe-eval'; connect-src 'self'; worker-src 'self'; form-action 'none'; frame-ancestors 'none'; base-uri 'none'"
    }
}

/**
 * Edge or Chrome on a computer, without a window, starting empty each time.
 * Null if neither is there. Windows always comes with Edge.
 */
fun computerBrowser(scratch: File, places: List<File> = usualBrowsers(), extra: List<String> = emptyList()): HiddenBrowser? {
    val program = places.firstOrNull { it.isFile } ?: return null
    return HiddenBrowser { address, gone ->
        runInterruptible(Dispatchers.IO) {
            // Only one runs at a time, so anything here is from a time Swarm didn't close properly.
            scratch.deleteRecursively()
            scratch.mkdirs()
            val profile = File.createTempFile("run", "", scratch).also { it.delete(); it.mkdirs() }
            val process = try {
                ProcessBuilder(
                    listOf(
                        program.path, "--headless=new", "--user-data-dir=${profile.path}", "--no-first-run", "--no-default-browser-check", "--disable-extensions", "--disable-sync",
                        "--disable-background-networking", "--disable-component-update", "--disable-gpu", "--mute-audio", "--no-proxy-server",
                        // On top of the page's own policy: no name leads anywhere.
                        "--host-resolver-rules=MAP * ~NOTFOUND , EXCLUDE 127.0.0.1",
                    ) + extra + address,
                ).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            } catch (e: IOException) {
                profile.deleteRecursively()
                throw ChatException("Couldn't start ${program.name} to run the code in.", e)
            }
            process.onExit().thenRun(gone)
            Closeable {
                val all = process.descendants().toList() + process.toHandle()
                all.forEach { it.destroyForcibly() }
                all.forEach { runCatching { it.onExit().get(5, TimeUnit.SECONDS) } }
                // Windows can hold on to files for a moment longer.
                for (i in 0 until 20) { if (profile.deleteRecursively()) break; Thread.sleep(100) }
            }
        }
    }
}

internal fun usualBrowsers() = listOf("ProgramFiles(x86)", "ProgramFiles", "LocalAppData").mapNotNull(System::getenv)
    .let { roots -> listOf("Microsoft/Edge/Application/msedge.exe", "Google/Chrome/Application/chrome.exe").flatMap { path -> roots.map { File(it, path) } } }
