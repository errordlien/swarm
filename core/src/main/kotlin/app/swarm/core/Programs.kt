package app.swarm.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okio.buffer
import okio.source
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * A tool server that's a program on this computer rather than an address. It
 * never comes from the person's account or another device: what runs here is
 * only what was typed in here.
 */
@Serializable
data class Program(val command: String, val arguments: List<String> = emptyList()) {
    /** Stands in for an address. Another command is another server, so nothing allowed for this one counts there. */
    val url: String get() = "program:" + MessageDigest.getInstance("SHA-256").digest((listOf(command) + arguments).joinToString("\u0000").encodeToByteArray()).take(12).joinToString("") { "%02x".format(it) }

    override fun toString() = (listOf(command) + arguments).joinToString(" ") { if (it.isEmpty() || it.any { c -> c.isWhitespace() || c == '"' }) "\"$it\"" else it }

    /** What someone typed or pasted: [variables] are lines like NAME=value. */
    class Typed(val program: Program, val variables: String, val name: String?)

    companion object {
        /** Reads a command as it's typed, or the JSON that servers' instructions have for other apps. */
        fun read(typed: String): Typed {
            val text = typed.trim()
            if (text.startsWith("{") || PART.containsMatchIn(text)) return json(text)
            val words = words(text)
            val before = words.takeWhile { VARIABLE.matches(it) }
            val rest = words.drop(before.size)
            return Typed(Program(rest.firstOrNull() ?: throw ChatException("Type the command that starts the server."), rest.drop(1)), before.joinToString("\n"), null)
        }

        private fun json(text: String): Typed {
            // Instructions often show only the part that goes inside.
            val all = parse(text) as? JsonObject ?: parse("{$text}") as? JsonObject ?: throw ChatException("That isn't complete JSON. Copy all of it, from the first { to the last }.")
            val inside = all.obj("mcpServers") ?: all.obj("servers") ?: all
            val (name, one) = if ("command" in inside) null to inside else inside.entries.filter { (it.value as? JsonObject)?.containsKey("command") == true }.let {
                if (it.size > 1) throw ChatException("There's more than one server in that. Add them one at a time.")
                it.firstOrNull()?.let { (n, v) -> n to v as JsonObject } ?: throw ChatException("There's no \"command\" in that. If it has an address instead, add it as a server with a web address.")
            }
            val variables = one.obj("env").orEmpty().map { (key, value) -> "$key=${(value as? JsonPrimitive)?.content.orEmpty()}" }
            return Typed(Program(one.need("command"), one.list("args").mapNotNull { (it as? JsonPrimitive)?.content }), variables.joinToString("\n"), name)
        }

        /** Quotes keep words together. A backslash is only that, as Windows has them in every path. */
        private fun words(text: String): List<String> {
            val words = mutableListOf<String>()
            val word = StringBuilder()
            var quote: Char? = null
            var some = false
            for (c in text) when {
                quote != null -> if (c == quote) quote = null else word.append(c)
                c == '"' || c == '\'' -> { quote = c; some = true }
                c.isWhitespace() -> { if (some || word.isNotEmpty()) words += word.toString(); word.clear(); some = false }
                else -> word.append(c)
            }
            if (quote != null) throw ChatException("There's a $quote missing in that.")
            if (some || word.isNotEmpty()) words += word.toString()
            return words
        }

        private val PART = Regex("^\"[^\"]*\"\\s*:")
        private val VARIABLE = Regex("[A-Za-z_][A-Za-z0-9_]*=.*")

        /** [text] as names and values, or what's wrong with it. */
        fun variables(text: String?): Map<String, String> = text.orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }.associate { line ->
            if (!VARIABLE.matches(line)) throw ChatException("Each line has to be like NAME=value.")
            line.substringBefore('=') to line.substringAfter('=').trim()
        }
    }
}

/** Runs [Program]s, and keeps each going while it's used. Only on a computer. */
internal class Programs(private val idleMs: Long = 30 * 60_000L) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = ConcurrentHashMap<String, Running>()
    private val turns = ConcurrentHashMap<String, Mutex>()
    private val hook = Thread { running.values.forEach { it.stop() } }
    private var hooked = false

    /** The one that's running for [server], if it's still as the person set it up. */
    fun current(server: ToolServer, variables: String?): Running? = running[server.id]?.takeIf { it.alive && it.url == server.url && it.variables == variables.orEmpty() }

    suspend fun start(server: ToolServer, variables: String?): Running = turns.getOrPut(server.id) { Mutex() }.withLock {
        current(server, variables)?.let { return it }
        val program = server.program ?: throw ChatException("${server.name} has no command to run.")
        withContext(Dispatchers.IO) {
            running.remove(server.id)?.stop()
            val named = Program.variables(variables)
            val process = try {
                ProcessBuilder(listOf(find(program.command)) + program.arguments).directory(File(System.getProperty("user.home"))).apply { environment().putAll(named) }.start()
            } catch (e: IOException) {
                throw ChatException("Couldn't start ${server.name}: ${e.message}", e)
            }
            synchronized(hook) { if (!hooked) { hooked = true; runCatching { Runtime.getRuntime().addShutdownHook(hook) } } }
            Running(process, server.url, variables.orEmpty(), server.name).also { running[server.id] = it; tire(server.id, it) }
        }
    }

    fun stop(serverId: String) { running.remove(serverId)?.let { gone -> scope.launch { gone.stop() } } }

    fun close() { scope.cancel(); running.values.forEach { it.stop() }; running.clear() }

    private fun tire(id: String, one: Running) = scope.launch {
        while (one.alive) {
            delay(idleMs.coerceAtMost(60_000))
            if (one.idle >= idleMs) { running.remove(id, one); one.stop() }
        }
        running.remove(id, one)
    }

    inner class Running(private val process: Process, val url: String, val variables: String, private val name: String) {
        val id = newId()
        /** What was agreed when it started, or null before that. */
        @Volatile var version: String? = null
        val turn = Mutex()
        private val waiting = ConcurrentHashMap<Long, CompletableDeferred<JsonObject>>()
        private val writing = Mutex()
        private val said = StringBuilder()
        @Volatile private var used = System.nanoTime()
        /** Answers what the program asks while a call is on. It doesn't say which call that's about, so it's the newest. */
        @Volatile private var answers: (suspend (JsonObject) -> JsonObject?)? = null
        val alive get() = process.isAlive
        val idle get() = if (waiting.isNotEmpty()) 0 else TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - used)

        init {
            val says = thread(isDaemon = true, name = "$name says") { runCatching { process.errorStream.reader().use { from -> val some = CharArray(4096); while (true) { val n = from.read(some); if (n < 0) break; synchronized(said) { said.append(some, 0, n); if (said.length > 8_000) said.delete(0, said.length - 4_000) } } } } }
            thread(isDaemon = true, name = "$name answers") {
                try {
                    process.inputStream.source().buffer().use { from ->
                        while (true) {
                            val line = try { from.readUtf8LineStrict(MAX_LINE) } catch (e: EOFException) { if (from.exhausted()) break else throw e }
                            hear(line)
                        }
                    }
                } catch (_: IOException) { } finally { stop(); says.join(1_000); over() }
            }
        }

        private fun hear(line: String) {
            // Some print other things there, though they shouldn't.
            val message = parse(line) as? JsonObject ?: return
            val id = message["id"] as? JsonPrimitive
            if ("method" !in message) { id?.longOrNull?.let { waiting.remove(it)?.complete(message) }; return }
            if (id == null) return
            scope.launch {
                val answer = if (message.text("method") == "ping") JsonObject(emptyMap()) else answers?.invoke(message)
                runCatching { write(buildJsonObject {
                    put("jsonrpc", "2.0"); put("id", id)
                    if (answer != null) put("result", answer) else put("error", buildJsonObject { put("code", -32601); put("message", "Swarm doesn't do that.") })
                }) }
            }
        }

        private fun over() {
            val why = synchronized(said) { said.toString() }.trim().lines().takeLast(6).joinToString("\n").takeLast(600)
            val gone = ChatException("$name stopped running." + if (why.isEmpty()) "" else " The last it said was: ${visible(why)}")
            waiting.keys.toList().forEach { waiting.remove(it)?.completeExceptionally(gone) }
        }

        suspend fun write(message: JsonObject) = withContext(Dispatchers.IO) {
            writing.withLock {
                try { process.outputStream.apply { write((message.toString() + "\n").encodeToByteArray()); flush() } } catch (e: IOException) { throw ChatException("$name isn't running any more.", e) }
            }
        }

        /** Sends [message], and with an [id], waits for its answer. */
        suspend fun ask(message: JsonObject, id: Long?, seconds: Long, answering: (suspend (JsonObject) -> JsonObject?)? = null): JsonObject? {
            used = System.nanoTime()
            if (id == null) { write(message); return null }
            val answer = CompletableDeferred<JsonObject>().also { waiting[id] = it }
            if (answering != null) answers = answering
            try {
                if (alive) write(message) else { delay(200); over() }
                return withTimeout(TimeUnit.SECONDS.toMillis(seconds)) { answer.await() }
            } catch (e: Exception) {
                if (waiting.remove(id) != null && alive) withContext(NonCancellable) { runCatching { write(buildJsonObject { put("jsonrpc", "2.0"); put("method", "notifications/cancelled"); put("params", buildJsonObject { put("requestId", id) }) }) } }
                if (e is TimeoutCancellationException) throw ChatException("$name took too long to answer.", e)
                throw e
            } finally {
                if (answering != null && answers === answering) answers = null
                used = System.nanoTime()
            }
        }

        fun stop() {
            val below = runCatching { process.descendants().toList() }.getOrDefault(emptyList())
            // Closing this is how a server is told to finish by itself.
            runCatching { process.outputStream.close() }
            if (!runCatching { process.waitFor(300, TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
                process.destroyForcibly()
            }
            below.filter { it.isAlive }.forEach { it.destroyForcibly() }
        }
    }

    internal companion object {
        private const val MAX_LINE = 48L * 1024 * 1024

        /** Where [command] is. Windows only finds .exe files by itself, and npx isn't one. */
        fun find(command: String, path: String = System.getenv("PATH").orEmpty(), windows: Boolean = isWindows): String {
            val endings = if (windows) listOf("", ".exe", ".cmd", ".bat", ".com") else listOf("")
            fun there(at: File) = endings.map { File(at.path + it) }.firstOrNull { it.isFile && (!windows || it.extension.lowercase() in setOf("exe", "cmd", "bat", "com")) }
            if ('/' in command || '\\' in command) return (there(File(command)) ?: throw ChatException("There's no program at $command.")).path
            path.split(File.pathSeparatorChar).filter { it.isNotBlank() }.forEach { dir -> there(File(dir.trim('"'), command))?.let { return it.path } }
            val get = when (command.lowercase().substringBefore('.')) {
                "npx", "npm", "node" -> " It comes with Node.js, from nodejs.org."
                "uvx", "uv" -> " It comes with uv, from docs.astral.sh/uv."
                "python", "python3", "py", "pip" -> " It comes with Python, from python.org."
                "docker" -> " It comes with Docker Desktop, from docker.com."
                else -> ""
            }
            throw ChatException("There's no program called $command on this computer.$get If you just installed it, restart Swarm.")
        }
    }
}
