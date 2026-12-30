package app.swarm.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Tools for working in one folder of this computer. Reading inside the folder
 * is what picking it allows. Changing files and running commands ask first.
 * The file tools can't leave the folder; a command can, which is why "always"
 * covers only that exact command.
 */
fun computerTools(folder: File): List<Tool> {
    val place = Place(folder.toPath())
    val path = Triple("path", "string", "Path inside the working folder, like src/main.py")
    fun tool(name: String, title: String, about: String, schema: kotlinx.serialization.json.JsonObject, asks: Boolean, run: (Args) -> ToolResult) =
        Tool(name, title, about, schema, asks) { args ->
            runInterruptible(Dispatchers.IO) {
                try {
                    run(Args(args))
                } catch (e: ChatException) {
                    ToolResult(e.message!!, failed = true)
                } catch (e: IOException) {
                    ToolResult("That didn't work: ${e.message ?: e::class.simpleName}", failed = true)
                }
            }
        }
    return listOf(
        tool("list_folder", "List a folder", "Lists the files and folders in a folder.", schema(path.copy(first = "path?", third = "Folder inside the working folder. Leave out for the working folder itself.")), false) { place.list(it) },
        tool("read_file", "Read a file", "Reads a text file, up to 2000 lines at a time.", schema(path, Triple("start_line?", "integer", "First line to read, from 1")), false) { place.read(it) },
        tool("search_files", "Search files", "Finds lines containing some text, in every text file under a folder. Not case sensitive.", schema(Triple("text", "string", "Text to look for"), path.copy(first = "path?", third = "Folder to search. Leave out for everything.")), false) { place.search(it) },
        tool("write_file", "Write a file", "Creates a text file, or replaces everything in it.", schema(path, Triple("content", "string", "The whole new content")), true) { place.write(it) },
        tool("edit_file", "Change a file", "Replaces one piece of a text file. The old text must match exactly and appear only once.", schema(path, Triple("old_text", "string", "Text to replace"), Triple("new_text", "string", "Text to put there")), true) { place.edit(it) },
        Tool(
            "run_command", "Run a command",
            "Runs a command in ${if (isWindows) "Windows PowerShell" else "sh"}, starting in the working folder, and returns what it prints. It can't answer questions, so use options that avoid prompts.",
            schema(Triple("command", "string", "The command"), Triple("timeout_seconds?", "integer", "Give up after this long. 120 unless set, 1800 at most.")),
            covers = { it.text("command").orEmpty() },
        ) { args ->
            val command = args.text("command")
            if (command.isNullOrBlank()) ToolResult("There was no command.", failed = true)
            else runCommand(folder, command, (args.text("timeout_seconds")?.toDoubleOrNull()?.toLong() ?: 120).coerceIn(1, 1800))
        },
    )
}

private val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows")

private class Args(private val json: kotlinx.serialization.json.JsonObject) {
    fun optional(name: String) = json.text(name)
    operator fun get(name: String) = json.text(name) ?: throw ChatException("\"$name\" is missing.")
}

private class Place(private val folder: Path) {
    /** Follows links, so one inside the folder can't lead out of it. */
    private fun resolve(typed: String): Path {
        val root = try { folder.toRealPath() } catch (e: IOException) { throw ChatException("The working folder isn't there any more.", e) }
        val path = try { root.resolve(typed).normalize() } catch (e: InvalidPathException) { throw ChatException("\"$typed\" isn't a valid path.", e) }
        // Before anything looks at the disk.
        if (leaves(path, root)) throw ChatException("\"$typed\" is outside the working folder.")
        var known = path
        while (!Files.exists(known) && !Files.isSymbolicLink(known)) known = known.parent ?: break
        val real = try { known.toRealPath() } catch (e: IOException) { throw ChatException("\"$typed\" is a broken link.", e) }
        if (!real.startsWith(root)) throw ChatException("\"$typed\" is outside the working folder.")
        return path
    }

    /**
     * Whether [path], or a link on the way to it, points out of [root], going
     * only by what it says. Just looking at a network address makes Windows
     * contact that computer, so following it to find out would be too late.
     */
    private fun leaves(path: Path, root: Path, links: Int = 0): Boolean {
        if (!path.startsWith(root) || links > MAX_LINKS) return true
        var at = root
        for (part in root.relativize(path)) {
            at = at.resolve(part)
            if (!Files.isSymbolicLink(at)) continue
            val typed = folder.toAbsolutePath().normalize()
            val to = at.parent.resolve(Files.readSymbolicLink(at)).normalize().let { if (it.startsWith(typed)) root.resolve(typed.relativize(it)).normalize() else it }
            if (leaves(to, root, links + 1)) return true
            at = to
        }
        return false
    }

    private fun name(path: Path) = folder.toRealPath().relativize(path).toString().replace('\\', '/')

    private fun text(path: Path, typed: String): String {
        if (!Files.isRegularFile(path)) throw ChatException("There's no file \"$typed\".")
        if (Files.size(path) > MAX_READ) throw ChatException("\"$typed\" is over 5 MB.")
        val bytes = Files.readAllBytes(path)
        if (0.toByte() in bytes) throw ChatException("\"$typed\" isn't a text file.")
        return bytes.decodeToString()
    }

    fun list(args: Args): ToolResult {
        val typed = args.optional("path") ?: "."
        val dir = resolve(typed)
        if (!Files.isDirectory(dir)) throw ChatException("There's no folder \"$typed\".")
        val root = folder.toRealPath()
        val real = dir.toRealPath()
        val names = Files.newDirectoryStream(real).use { all -> all.map { it.fileName.toString() + if (!leaves(it, root) && Files.isDirectory(it)) "/" else "" } }.sorted()
        if (names.isEmpty()) return ToolResult("The folder is empty.")
        return ToolResult(names.take(MAX_LIST).joinToString("\n") + if (names.size > MAX_LIST) "\n[${names.size - MAX_LIST} more]" else "")
    }

    fun read(args: Args): ToolResult {
        val lines = text(resolve(args["path"]), args["path"]).lines()
        val from = (args.optional("start_line")?.toDoubleOrNull()?.toInt() ?: 1).coerceIn(1, lines.size)
        val shown = StringBuilder()
        var at = from - 1
        while (at < lines.size && at < from - 1 + MAX_LINES && shown.length + lines[at].length < MAX_TEXT) shown.append(lines[at++]).append('\n')
        // One enormous line, as in minified code.
        if (at == from - 1) shown.append(lines[at++].take(MAX_TEXT)).append(" [line cut short]\n")
        if (at < lines.size) shown.append("[${lines.size} lines in all. Read on from line ${at + 1}.]")
        return ToolResult(shown.toString())
    }

    fun search(args: Args): ToolResult {
        val wanted = args["text"].ifEmpty { throw ChatException("There was nothing to look for.") }
        val hits = mutableListOf<String>()
        val root = folder.toRealPath()
        val seen = HashSet<Path>()
        fun look(at: Path) {
            if (hits.size >= MAX_HITS || Thread.currentThread().isInterrupted) return
            // Links and Windows junctions can lead out of the folder, or round in circles.
            if (Files.isSymbolicLink(at) && leaves(at, root)) return
            val real = runCatching { at.toRealPath() }.getOrNull() ?: return
            if (!real.startsWith(root) || !seen.add(real)) return
            if (Files.isDirectory(real)) {
                val inside = runCatching { Files.newDirectoryStream(real).use { it.sorted() } }.getOrDefault(emptyList())
                inside.filter { it.fileName.toString() !in SKIPPED }.forEach(::look)
            } else if (Files.isRegularFile(real) && Files.size(real) < MAX_SEARCH) {
                val bytes = runCatching { Files.readAllBytes(real) }.getOrNull() ?: return
                if (0.toByte() in bytes) return
                bytes.decodeToString().lineSequence().forEachIndexed { i, line ->
                    if (hits.size < MAX_HITS && line.contains(wanted, ignoreCase = true)) hits += "${name(real)}:${i + 1}: ${line.trim().take(300)}"
                }
            }
        }
        look(resolve(args.optional("path") ?: "."))
        if (hits.isEmpty()) return ToolResult("Nothing found.")
        return ToolResult(hits.joinToString("\n") + if (hits.size == MAX_HITS) "\n[Stopped at $MAX_HITS. Look for something more specific.]" else "")
    }

    fun write(args: Args): ToolResult {
        val path = resolve(args["path"])
        if (Files.isDirectory(path)) throw ChatException("\"${args["path"]}\" is a folder.")
        val isNew = !Files.exists(path)
        path.parent?.let(Files::createDirectories)
        save(path, args["content"].encodeToByteArray())
        return ToolResult(if (isNew) "Created ${name(path)}." else "Replaced ${name(path)}.")
    }

    fun edit(args: Args): ToolResult {
        val path = resolve(args["path"])
        val before = text(path, args["path"])
        if (!before.encodeToByteArray().contentEquals(Files.readAllBytes(path))) throw ChatException("\"${args["path"]}\" isn't UTF-8 text, so changing it could damage it.")
        var old = args["old_text"].ifEmpty { throw ChatException("The old text was empty.") }
        var new = args["new_text"]
        // Models write \n, whatever the file uses.
        if ("\r\n" in before) {
            if (old !in before) old = old.replace("\r\n", "\n").replace("\n", "\r\n")
            new = new.replace("\r\n", "\n").replace("\n", "\r\n")
        }
        val at = before.indexOf(old)
        if (at < 0) throw ChatException("The old text isn't in the file. Read it again and copy the text exactly.")
        if (before.indexOf(old, at + 1) >= 0) throw ChatException("The old text appears more than once. Include more of what's around it.")
        save(path, before.replaceRange(at, at + old.length, new).encodeToByteArray())
        return ToolResult("Changed ${name(path)}.")
    }

    /**
     * Writes over the file rather than swapping in a new one, which would lose
     * its permissions. The old content waits in a temporary file until it's done.
     */
    private fun save(path: Path, bytes: ByteArray) {
        val file = path.toFile()
        if (!file.exists()) return file.writeBytes(bytes)
        val spare = File.createTempFile("swarm", ".bak")
        file.copyTo(spare, overwrite = true)
        try {
            file.writeBytes(bytes)
        } catch (e: IOException) {
            if (runCatching { spare.copyTo(file, overwrite = true) }.isFailure) throw ChatException("Writing failed: ${e.message}. The old version is at $spare.", e)
            spare.delete()
            throw e
        }
        spare.delete()
    }

    private companion object {
        const val MAX_READ = 5L * 1024 * 1024
        const val MAX_SEARCH = 1024L * 1024
        const val MAX_LIST = 500
        const val MAX_LINES = 2000
        const val MAX_TEXT = 28_000
        const val MAX_HITS = 100
        const val MAX_LINKS = 20
        val SKIPPED = setOf(".git", "node_modules", ".gradle", "build", "target", "__pycache__", ".venv")
    }
}

internal suspend fun runCommand(folder: File, command: String, seconds: Long): ToolResult = withContext(Dispatchers.IO) {
    val line = if (isWindows) {
        // Encoded, because Windows has no safe way to quote a command inside another.
        val script = "try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch {}\n\$ProgressPreference = 'SilentlyContinue'\n$command\n\$swarmOk = \$?\nif (\$LASTEXITCODE) { exit \$LASTEXITCODE }\nif (-not \$swarmOk) { exit 1 }"
        listOf("powershell.exe", "-NoLogo", "-NoProfile", "-NonInteractive", "-OutputFormat", "Text", "-EncodedCommand", Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE)))
    } else {
        listOf("sh", "-c", command)
    }
    val process = try {
        ProcessBuilder(line).directory(folder).redirectErrorStream(true).start()
    } catch (e: IOException) {
        return@withContext ToolResult("Couldn't start the command: ${e.message}", failed = true)
    }
    process.outputStream.close()
    val output = Output()
    val reader = thread(isDaemon = true) { runCatching { process.inputStream.reader().use { output.drain(it) } } }
    try {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (process.isAlive && System.nanoTime() < end) delay(50)
        val late = process.isAlive
        if (late) stop(process)
        // Something left running in the background can hold the output open for good.
        reader.join(2_000)
        val said = output.toString().trim()
        when {
            late -> ToolResult("$said\n[Stopped: it was still running after $seconds seconds.]".trim(), failed = true)
            process.exitValue() != 0 -> ToolResult("$said\n[Exit code ${process.exitValue()}]".trim(), failed = true)
            else -> ToolResult(said.ifEmpty { "Done. It printed nothing." })
        }
    } finally {
        if (process.isAlive) stop(process)
    }
}

private fun stop(process: Process) {
    process.descendants().forEach { it.destroyForcibly() }
    process.destroyForcibly()
    process.waitFor(5, TimeUnit.SECONDS)
}

/** Keeps the start and the end of what a command prints, however much that is. */
private class Output {
    private val start = StringBuilder()
    private val end = StringBuilder()
    private var dropped = 0L

    fun drain(from: java.io.Reader) {
        val buffer = CharArray(8192)
        while (true) {
            val count = from.read(buffer)
            if (count < 0) return
            synchronized(this) {
                val room = (KEEP - start.length).coerceIn(0, count)
                start.append(buffer, 0, room)
                end.append(buffer, room, count - room)
                if (end.length > 2 * KEEP) {
                    dropped += end.length - KEEP
                    end.delete(0, end.length - KEEP)
                }
            }
        }
    }

    override fun toString(): String = synchronized(this) {
        val extra = (end.length - KEEP).coerceAtLeast(0)
        if (dropped + extra == 0L) "$start$end" else "$start\n\n[${dropped + extra} characters left out]\n\n${end.substring(extra)}"
    }

    private companion object { const val KEEP = 14_000 }
}
