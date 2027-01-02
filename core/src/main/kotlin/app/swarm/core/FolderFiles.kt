package app.swarm.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class FolderEntry(val name: String, val folder: Boolean)

/** A file, and a mark that's different once anyone changes it. */
class FileContent(val bytes: ByteArray, val version: String)

/** Lines with the text in them, and whether there may be others. */
class Hits(val lines: List<String>, val more: Boolean)

/**
 * The files in one folder, wherever it is. Paths go down from that folder with
 * "/" between names, and "" is the folder itself. Problems are
 * [ChatException]s, written so the model can act on them.
 */
interface FolderFiles {
    suspend fun list(path: String): List<FolderEntry>

    /** Fails if there's no such file, or it's over [limit] bytes. */
    suspend fun read(path: String, limit: Long): FileContent

    /** Null if there's no such file. */
    suspend fun version(path: String): String?

    /**
     * Makes the file, folders on the way included, or replaces it if it's still
     * at version [over]. Returns its new version.
     */
    suspend fun write(path: String, bytes: ByteArray, over: String?): String

    /** Deletes a file that's still at version [over]. */
    suspend fun delete(path: String, over: String): Unit = throw ChatException("Swarm can't delete files there.")

    /** Looks through the text files under [path] for lines with [text] in them, ignoring case. */
    suspend fun search(path: String, text: String): Hits = searchThrough(path, text)
}

/** Someone else changed a file since it was looked at. */
class ChangedException(path: String) : ChatException("\"$path\" has changed since you read it. Read it again, then redo your change.")

internal fun missingFile(path: String) = ChatException("There's no file \"$path\".")
internal fun missingFolder(path: String) = ChatException("There's no folder \"$path\".")
internal fun tooBig(path: String, limit: Long) = ChatException("\"$path\" is over ${limit / (1024 * 1024)} MB.")

/** The names in a path a model wrote. Nothing in it can lead up or elsewhere. */
internal fun pathParts(typed: String): List<String> {
    val parts = typed.split('/', '\\').filter { it.isNotEmpty() && it != "." }
    if (parts.any { it == ".." }) throw ChatException("\"$typed\" is outside the linked folders.")
    if (typed.any { it < ' ' }) throw ChatException("\"$typed\" isn't a valid path.")
    return parts
}

private const val MAX_READ = 5L * 1024 * 1024
internal const val MAX_DOCUMENT = 20L * 1024 * 1024
private val DOCUMENTS = setOf("pdf", "docx", "docm", "xlsx", "xlsm", "pptx", "pptm")
private const val MAX_SHOWN = 60_000L
private const val MAX_SEARCH = 1024L * 1024
private const val MAX_LIST = 500
private const val MAX_LINES = 2000
private const val MAX_TEXT = 28_000
internal const val MAX_HITS = 100
/** A search reads every file, which over a network can take forever. */
private const val SEARCH_MS = 60_000L
private const val SEARCH_FILES = 2_000
internal val SKIPPED = setOf(".git", "node_modules", ".gradle", "build", "target", "__pycache__", ".venv")

internal fun hitsIn(name: String, bytes: ByteArray, text: String): Sequence<String> =
    if (0.toByte() in bytes) emptySequence()
    else bytes.decodeToString().lineSequence().withIndex().filter { (_, line) -> line.contains(text, ignoreCase = true) }.map { (i, line) -> "$name:${i + 1}: ${line.trim().take(300)}" }

/** File by file, for places that can't search by themselves. */
internal suspend fun FolderFiles.searchThrough(path: String, text: String): Hits {
    val hits = mutableListOf<String>()
    var left = SEARCH_FILES
    val finished = withTimeoutOrNull(SEARCH_MS) {
        val waiting = ArrayDeque(listOf(path))
        while (waiting.isNotEmpty()) {
            val folder = waiting.removeFirst()
            val inside = try { list(folder) } catch (e: ChatException) {
                // Asked for a file, or one folder of many that can't be opened.
                if (folder != path) continue
                hits += hitsIn(path, read(path, MAX_SEARCH).bytes, text).take(MAX_HITS)
                return@withTimeoutOrNull hits.size < MAX_HITS
            }
            for (entry in inside.sortedBy { it.name }) {
                val at = if (folder.isEmpty()) entry.name else "$folder/${entry.name}"
                if (entry.folder) { if (entry.name !in SKIPPED) waiting += at; continue }
                if (left-- <= 0) return@withTimeoutOrNull false
                val bytes = try { read(at, MAX_SEARCH).bytes } catch (e: UnreachableException) { throw e } catch (_: ChatException) { continue }
                hits += hitsIn(at, bytes, text).take(MAX_HITS - hits.size)
                if (hits.size >= MAX_HITS) return@withTimeoutOrNull false
            }
        }
        true
    }
    return Hits(hits.toList(), finished != true)
}

/** A folder the model can use, under a name of its own. */
class Mount(
    val name: String,
    /** Where it really is, for the person to read. */
    val where: String,
    /** Tells it from every other folder. "Always" covers one folder. */
    val key: String,
    val readOnly: Boolean,
    val files: FolderFiles,
    /** Set if commands can run in it. */
    val folder: File? = null,
) {
    /** Set while a reply's changes are kept track of. */
    internal var recorder: Recorder? = null
        private set

    internal fun recorded(by: Recorder?) = Mount(name, where, key, readOnly, files, folder).also { it.recorder = by }
}

/** Somewhere in a linked folder. [shown] is how the model writes it. */
internal class Spot(val mount: Mount, val path: String, val shown: String) {
    /** Tells the file from every other. */
    val id get() = "${mount.key}\n$path"
}

/** Finds where a path is in [mounts]. When they're [named], it starts with the folder's name. */
internal class Spots(val mounts: List<Mount>, val named: Boolean) {
    fun of(typed: String): Spot {
        if (!named) return Spot(mounts.single(), typed, typed)
        val parts = pathParts(typed)
        val mount = mounts.firstOrNull { it.name.equals(parts.firstOrNull(), ignoreCase = true) }
            ?: throw ChatException("\"$typed\" doesn't start with a linked folder. They are: ${mounts.joinToString { it.name }}.")
        return Spot(mount, parts.drop(1).joinToString("/"), (listOf(mount.name) + parts.drop(1)).joinToString("/"))
    }
    fun orNull(typed: String?) = typed?.let { try { of(it) } catch (_: ChatException) { null } }
}

/** [before] with the one piece that says [was] saying [now] instead. Throws a [ChatException] if it isn't there exactly once. */
internal fun replaced(before: String, was: String, now: String): String {
    var old = was.ifEmpty { throw ChatException("The old text was empty.") }
    var new = now
    // Models write \n, whatever the file uses.
    if ("\r\n" in before) {
        if (old !in before) old = old.replace("\r\n", "\n").replace("\n", "\r\n")
        new = new.replace("\r\n", "\n").replace("\n", "\r\n")
    }
    val at = before.indexOf(old)
    if (at < 0) throw ChatException("The old text isn't in the file. Read it again and copy the text exactly.")
    if (before.indexOf(old, at + 1) >= 0) throw ChatException("The old text appears more than once. Include more of what's around it.")
    return before.replaceRange(at, at + old.length, new)
}

/**
 * Tools for the files in [mounts]. When they're [named], paths start with the
 * folder's name. Without, there's one, and paths are inside it.
 */
internal fun fileTools(mounts: List<Mount>, named: Boolean = true, pdf: PdfTools? = null): List<Tool> {
    val spots = Spots(mounts, named)
    fun spot(typed: String) = spots.of(typed)
    fun spotOrNull(args: JsonObject) = spots.orNull(args.text("path"))
    fun JsonObject.need(name: String) = text(name) ?: throw ChatException("\"$name\" is missing.")
    // What each file was when the model last saw it, so it can't undo someone else's work without knowing.
    val seen = ConcurrentHashMap<Pair<String, String>, String>()

    fun tool(name: String, title: String, about: String, schema: JsonObject, asks: Boolean, before: suspend (JsonObject) -> String? = { null }, doubt: (suspend (JsonObject) -> Doubt?)? = null, run: suspend (JsonObject) -> ToolResult) =
        Tool(name, title, about, schema, asks, known = { spotOrNull(it)?.mount?.files is Checkout }, doubt = doubt?.let { look -> { args, _ -> look(args) } }, covers = { spotOrNull(it)?.mount?.key.orEmpty() }, about = { args -> if (named && asks) spotOrNull(args)?.mount?.where else null }, before = before) { args ->
            try {
                run(args)
            } catch (e: ChatException) {
                ToolResult(e.message!!, failed = true)
            } catch (e: IOException) {
                ToolResult("That didn't work: ${e.message ?: e::class.simpleName}", failed = true)
            }
        }
    fun textOf(typed: String, content: FileContent): String {
        if (0.toByte() in content.bytes) throw ChatException("\"$typed\" isn't a text file.")
        return content.bytes.decodeToString()
    }
    fun changeable(spot: Spot) = spot.also {
        if (it.mount.readOnly) throw ChatException("\"${it.mount.name}\" is linked for reading only, so nothing in it can be changed.")
        if (named && it.path.isEmpty()) throw ChatException("\"${it.shown}\" is a folder.")
    }

    suspend fun list(args: JsonObject): ToolResult {
        val typed = args.text("path") ?: if (named) "" else "."
        if (named && pathParts(typed).isEmpty()) return ToolResult(mounts.joinToString("\n") { "${it.name}/ (${it.where}${if (it.readOnly) ", read only" else ""})" })
        val spot = spot(typed)
        val names = spot.mount.files.list(spot.path).map { it.name + if (it.folder) "/" else "" }.sorted()
        if (names.isEmpty()) return ToolResult("The folder is empty.")
        return ToolResult(names.take(MAX_LIST).joinToString("\n") + if (names.size > MAX_LIST) "\n[${names.size - MAX_LIST} more]" else "")
    }

    suspend fun read(args: JsonObject): ToolResult {
        val spot = spot(args.need("path"))
        val document = spot.path.substringAfterLast('.', "").lowercase() in DOCUMENTS
        val content = spot.mount.files.read(spot.path, if (document) MAX_DOCUMENT else MAX_READ)
        val words = if (document) runInterruptible(Dispatchers.Default) { documentText(spot.shown, content.bytes, pdf) } else null
        if (words?.isBlank() == true) return ToolResult("There are no words in \"${spot.shown}\" to read. If it's a scan, the person can attach it to the chat instead.", failed = true)
        val lines = (words ?: textOf(spot.shown, content)).lines()
        seen[spot.mount.key to spot.path] = content.version
        val from = (args.text("start_line")?.toDoubleOrNull()?.toInt() ?: 1).coerceIn(1, lines.size)
        val shown = StringBuilder()
        var at = from - 1
        while (at < lines.size && at < from - 1 + MAX_LINES && shown.length + lines[at].length < MAX_TEXT) shown.append(lines[at++]).append('\n')
        // One enormous line, as in minified code.
        if (at == from - 1) shown.append(lines[at++].take(MAX_TEXT)).append(" [line cut short]\n")
        if (at < lines.size) shown.append("[${lines.size} lines in all. Read on from line ${at + 1}.]")
        return ToolResult(shown.toString())
    }

    suspend fun search(args: JsonObject): ToolResult {
        val text = args.need("text").ifEmpty { throw ChatException("There was nothing to look for.") }
        val typed = args.text("path") ?: if (named) "" else "."
        val everywhere = named && pathParts(typed).isEmpty()
        val wanted = if (everywhere) mounts.map { Spot(it, "", it.name) } else listOf(spot(typed))
        val lines = mutableListOf<String>()
        val notes = mutableListOf<String>()
        for (spot in wanted) {
            val hits = try { spot.mount.files.search(spot.path, text) } catch (e: ChatException) {
                // One that's away doesn't hide what the others have, but it has to be said.
                if (!everywhere) throw e
                notes += "[${spot.mount.name} couldn't be searched. ${e.message}]"
                continue
            }
            lines += hits.lines.map { if (named) "${spot.mount.name}/$it" else it }
            if (hits.more) notes += if (hits.lines.size >= MAX_HITS) "[Stopped at $MAX_HITS${if (named) " in ${spot.mount.name}" else ""}. Look for something more specific.]"
                else "[${spot.mount.name.ifEmpty { "The folder" }} is too big to search all of it. Search a folder inside it for the rest.]"
        }
        if (lines.isEmpty()) lines += "Nothing found."
        return ToolResult((lines + notes).joinToString("\n"))
    }

    suspend fun write(args: JsonObject): ToolResult {
        val spot = changeable(spot(args.need("path")))
        val content = args.need("content")
        val place = spot.mount.key to spot.path
        val now = spot.mount.files.version(spot.path)
        seen[place]?.let { if (it != now) { seen.remove(place); throw ChangedException(spot.shown) } }
        seen[place] = spot.write(content.encodeToByteArray(), now)
        return ToolResult(if (now == null) "Created ${spot.shown}." else "Replaced ${spot.shown}.")
    }

    /** What's in a file that's about to be replaced, for the person to compare. */
    suspend fun now(args: JsonObject): String? = try {
        spotOrNull(args)?.let { it.mount.files.read(it.path, MAX_SHOWN) }?.bytes?.let(::plain)
    } catch (_: IOException) { null }

    suspend fun replaceDoubt(args: JsonObject): Doubt? {
        val spot = spotOrNull(args)
        changeDoubt(spot)?.let { return it }
        val there = try { spot!!.mount.files.version(spot.path) != null } catch (_: IOException) { return Doubt() }
        // The chat keeps what was there, unless it's too long for that.
        return if (there && now(args) == null) Doubt("This replaces a whole file that's too big, or not text, for the chat to keep the version before.") else null
    }

    suspend fun edit(args: JsonObject): ToolResult {
        val spot = changeable(spot(args.need("path")))
        val content = spot.mount.files.read(spot.path, MAX_READ)
        val before = textOf(spot.shown, content)
        if (!before.encodeToByteArray().contentEquals(content.bytes)) throw ChatException("\"${spot.shown}\" isn't UTF-8 text, so changing it could damage it.")
        val after = replaced(before, args.need("old_text"), args.need("new_text"))
        val written = spot.write(after.encodeToByteArray(), content.version)
        val place = spot.mount.key to spot.path
        // The old text matching doesn't mean the model knows of anything else that's new in there.
        if (seen[place] == content.version) seen[place] = written
        return ToolResult("Changed ${spot.shown}.")
    }

    val inside = if (named) "starting with a linked folder's name, like ${mounts.first().name}/notes.md" else "inside the working folder, like src/main.py"
    val path = Triple("path", "string", "Path $inside")
    val some = "path?"
    val listed = if (named) "Folder to list, $inside. Leave out to see which folders are linked." else "Folder inside the working folder. Leave out for the working folder itself."
    val all = listOf(
        tool("list_folder", "List a folder", "Lists the files and folders in a folder.", schema(Triple(some, "string", listed)), false, run = ::list),
        tool("read_file", "Read a file", "Reads a text file, up to 2000 lines at a time, or the words in a Word, Excel, PowerPoint or PDF file.", schema(path, Triple("start_line?", "integer", "First line to read, from 1")), false, run = ::read),
        tool("search_files", "Search files", "Finds lines containing some text, in every text file under a folder. Not case sensitive.", schema(Triple("text", "string", "Text to look for"), Triple(some, "string", "Folder to search. Leave out for everything.")), false, run = ::search),
        tool("write_file", "Write a file", "Creates a text file, or replaces everything in it. Not for Word, Excel, PowerPoint or PDF files.", schema(path, Triple("content", "string", "The whole new content")), true, ::now, ::replaceDoubt, ::write),
        tool("edit_file", "Change a file", "Replaces one piece of a text file. The old text must match exactly and appear only once.", schema(path, Triple("old_text", "string", "Text to replace"), Triple("new_text", "string", "Text to put there")), true, doubt = { changeDoubt(spotOrNull(it)) }, run = ::edit),
    )
    return if (mounts.all { it.readOnly }) all.filter { !it.asks } else all
}

/** A folder on this computer. */
class LocalFiles(folder: File) : FolderFiles {
    private val folder: Path = folder.toPath()

    private suspend fun <T> disk(work: () -> T): T = runInterruptible(Dispatchers.IO) {
        try {
            work()
        } catch (e: ChatException) {
            throw e
        } catch (e: IOException) {
            throw ChatException("That didn't work: ${e.message ?: e::class.simpleName}", e)
        }
    }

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

    /** Whether [path] is inside, whatever links are on the way. */
    suspend fun holds(path: String): Boolean = try { disk { resolve(path) }; true } catch (_: ChatException) { false }

    /** Where [path] really is within the Git repository it's in, if it's in one that's inside this folder. */
    suspend fun inRepository(path: String): String? = try {
        disk {
            val root = folder.toRealPath()
            var known = resolve(path)
            val missing = ArrayDeque<String>()
            while (!Files.exists(known)) { missing.addFirst(known.fileName.toString()); known = known.parent }
            val real = missing.fold(known.toRealPath()) { at, name -> at.resolve(name) }
            val top = generateSequence(real.parent) { it.parent }.takeWhile { it.startsWith(root) }.firstOrNull { Files.exists(it.resolve(".git")) }
            top?.relativize(real)?.toString()
        }
    } catch (_: ChatException) { null }

    private fun name(path: Path) = folder.toRealPath().relativize(path).toString().replace('\\', '/')

    private fun mark(path: Path): String = "${Files.getLastModifiedTime(path)}/${Files.size(path)}"

    override suspend fun list(path: String): List<FolderEntry> = disk {
        val dir = resolve(path)
        if (!Files.isDirectory(dir)) throw missingFolder(path)
        val root = folder.toRealPath()
        Files.newDirectoryStream(dir.toRealPath()).use { all -> all.map { FolderEntry(it.fileName.toString(), !leaves(it, root) && Files.isDirectory(it)) } }
    }

    override suspend fun read(path: String, limit: Long): FileContent = disk {
        val file = resolve(path)
        if (!Files.isRegularFile(file)) throw missingFile(path)
        if (Files.size(file) > limit) throw tooBig(path, limit)
        // Marked first: if it changes while being read, the mark is out of date rather than wrong.
        val mark = mark(file)
        FileContent(Files.readAllBytes(file), mark)
    }

    override suspend fun version(path: String): String? = disk {
        val file = resolve(path)
        if (Files.isDirectory(file)) throw ChatException("\"$path\" is a folder.")
        if (Files.exists(file)) mark(file) else null
    }

    override suspend fun write(path: String, bytes: ByteArray, over: String?): String = disk {
        val file = resolve(path)
        if (Files.isDirectory(file)) throw ChatException("\"$path\" is a folder.")
        if ((if (Files.exists(file)) mark(file) else null) != over) throw ChangedException(path)
        file.parent?.let(Files::createDirectories)
        save(file, bytes)
        mark(file)
    }

    override suspend fun delete(path: String, over: String): Unit = disk {
        val file = resolve(path)
        if (Files.isDirectory(file)) throw ChatException("\"$path\" is a folder.")
        if (!Files.exists(file) || mark(file) != over) throw ChangedException(path)
        Files.delete(file)
    }

    /** Quicker than file by file, and sees links for what they are. */
    override suspend fun search(path: String, text: String): Hits = disk {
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
                hits += hitsIn(name(real), bytes, text).take(MAX_HITS - hits.size)
            }
        }
        look(resolve(path))
        Hits(hits, hits.size == MAX_HITS)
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

    private companion object { const val MAX_LINKS = 20 }
}
