package app.swarm.core

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import java.io.Closeable
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Which folders this device can hold for projects. It can use the ones its linked devices hold either way. */
class FolderPlaces(
    /** Opens a folder on this device, by the address its picker gave. */
    val local: ((String) -> FolderFiles)?,
    /** Whether [local]'s addresses are paths that commands can run in. */
    val paths: Boolean = false,
    /** Whether it may hold folders on other computers, which it connects to itself. */
    val network: Boolean = false,
)

/**
 * Folders linked to projects. Each is held by the devices that know how to
 * reach it. Any other device asks one of those, which does the work there and
 * sends back only the result, so paths and passwords stay where they are.
 */
internal class LinkedFolders(
    private val places: FolderPlaces?,
    private val state: () -> SwarmState,
    private val scope: CoroutineScope,
    /** A folder's password or private key, by [ProjectFolder.id] and [PASSWORD] or [PRIVATE_KEY]. */
    private val secret: (String) -> String?,
    /** Opens a folder in a cloud drive, with the saved sign-in. */
    private val cloud: (HeldFolder) -> FolderFiles,
    /** Threads' own working trees of the folders here. */
    val trees: WorkTrees = WorkTrees(),
    /** Asks a linked device, sending and getting back a file's content where there is one. */
    private val ask: suspend (device: String, ask: Ask.Folder, content: ByteArray?) -> Pair<Told.Folder, ByteArray?>,
) {
    /** A link that's still in a project. What's left on this device of one that was taken out can't be used. */
    private fun live(id: String): ProjectFolder? = splitTree(id).first.let { base -> state().projects.firstNotNullOfOrNull { p -> p.links.firstOrNull { it.id == base } }?.copy(id = id) }

    private fun held(id: String): HeldFolder? {
        val (base, tree) = splitTree(id)
        val held = state().settings.held[base]?.takeIf { live(id) != null } ?: return null
        return if (tree == null || held.kind != FolderKind.DEVICE || places?.paths != true) held else held.copy(address = trees.of(File(held.address), tree).path)
    }

    /** Whether a thread can have a working tree of this folder, as far as is known here. */
    private fun treed(folder: ProjectFolder) = folder.forTrees && !folder.shared && (if (folder.id in state().settings.held) places?.paths == true else state().settings.devices.filter { it.id in folder.on }.let { all -> all.isNotEmpty() && all.all { it.coding >= TERMINAL } })

    private class Open(val held: HeldFolder, val password: String?, val key: String?, val files: FolderFiles)
    /** Kept, so a connection serves more than one question. */
    private val ready = ConcurrentHashMap<String, Open>()

    private fun open(id: String, held: HeldFolder): FolderFiles {
        val password = secret(id + PASSWORD)
        val key = secret(id + PRIVATE_KEY)
        return ready.compute(id) { _, old ->
            if (old != null && old.held == held && old.password == password && old.key == key) old
            else { close(old); Open(held, password, key, connect(held, password, key)) }
        }!!.files
    }

    private fun close(old: Open?) { (old?.files as? Closeable)?.let { scope.launch(Dispatchers.IO) { it.close() } } }

    /** Closes connections to folders that were taken away. */
    fun tidy() = ready.keys.filter { live(it) == null || splitTree(it).first !in state().settings.held }.forEach { close(ready.remove(it)) }

    /** Reaches a folder, without anything having to be saved first. */
    fun connect(held: HeldFolder, password: String?, key: String?): FolderFiles {
        if (held.kind == FolderKind.DEVICE) return places?.local?.invoke(held.address) ?: throw ChatException("This device can't open folders like that.")
        if (places?.network != true) throw ChatException("This device can't connect to network folders.")
        return when (held.kind) {
            FolderKind.SMB -> DriveFiles(scope) { SmbDrive(place(held.address), held.user, password) }
            FolderKind.SFTP -> DriveFiles(scope) { SftpDrive(place(held.address), held.user, password, key, held.hostKey) }
            FolderKind.WEBDAV -> WebDavFiles(held.address, held.user, password, baseHttp)
            else -> cloud(held)
        }
    }

    /** The folders a reply can use here. [asker] is the linked device it's for, which may reach ones this device can't. */
    fun mounts(folders: List<ProjectFolder>, asker: String? = null, /** For a thread: see [treeOf]. */ tree: String? = null): List<Mount> {
        val names = HashSet<String>()
        return folders.sortedWith(compareBy({ it.name.lowercase() }, { it.id })).map { one ->
            val folder = if (tree != null && treed(one)) one.copy(id = one.id + TREE + tree) else one
            val base = visible(folder.name).replace(Regex("[/\\\\\\p{Cntrl}]+"), " ").trim().trim('.').ifEmpty { "Folder" }.take(60)
            val name = generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base $it" }.first { names.add(it.lowercase()) }
            // What's wrong is told once something in it is used.
            val held = try { held(folder.id) } catch (_: ChatException) { null }
            Mount(
                name, visible(folder.whereabouts()).take(300), folder.id, folder.readOnly || held?.readOnly == true, Routed(folder, asker),
                held?.takeIf { it.kind == FolderKind.DEVICE && places?.paths == true && !it.readOnly && !folder.readOnly }?.let { File(it.address) },
            )
        }
    }

    /** A folder the person picked on [device], for a chat. It's used from here, and can only be reached there. */
    fun picked(device: String, path: String, beside: List<Mount>): Mount {
        val last = path.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')
        val base = visible(last).replace(Regex("[/\\\\:\\p{Cntrl}]+"), " ").trim().trim('.').ifEmpty { "Working folder" }.take(60)
        val name = generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base $it" }.first { n -> beside.none { it.name.equals(n, ignoreCase = true) } }
        val folder = ProjectFolder(id = PICKED + path, name = name, kind = FolderKind.DEVICE, where = path, on = mapOf(device to state().nameOf(device)))
        return Mount(name, visible(folder.whereabouts()).take(300), folder.id, readOnly = false, Routed(folder, null, passOn = false))
    }

    /** A folder on this device that the person lets AI work in, by what other devices call it. */
    private fun own(id: String): File? = id.removePrefix(PICKED).takeIf { id.startsWith(PICKED) && places?.paths == true }?.takeIf { it in state().settings.run { sharedFolders + pickedFolders.orEmpty() } }?.let(::File)

    /** The folder that [id] stands for here, if commands can run in it. */
    fun forCommands(id: String): Mount? {
        own(id)?.let { return Mount(it.name, it.path, id, readOnly = false, LocalFiles(it), it) }
        return live(id)?.let { mounts(listOf(it)).single() }?.takeIf { it.folder != null }
    }

    /** Does what a linked device asked. */
    suspend fun serve(ask: Ask.Folder, wire: Wire) {
        val own = own(ask.id)
        val folder = if (own != null) ProjectFolder(id = ask.id, name = own.name, kind = FolderKind.DEVICE, where = own.path, on = emptyMap()) else live(ask.id)
        val content = ask.size?.let { wire.read(MAX_CONTENT) }
        val held = withContext(Dispatchers.IO) { held(ask.id) }
        val files = when {
            folder == null -> throw ChatException(if (ask.id.startsWith(PICKED)) "Swarm isn't allowed to work in that folder on that device. Pick it there again." else "That folder isn't linked to a project any more.")
            own != null -> LocalFiles(own)
            held != null -> open(ask.id, held)
            // The device that asked may only be linked to this one. Once is enough, or two devices could ask each other forever.
            ask.passOn -> Routed(folder, null, passOn = false)
            else -> throw ChatException("\"${folder.name}\" isn't set up on that device any more.")
        }
        val (told, back) = try {
            withTimeout(HERE_MS) {
                when (ask.what) {
                    FolderAsk.LIST -> Told.Folder(entries = files.list(ask.path)) to null
                    FolderAsk.READ -> files.read(ask.path, ask.limit.coerceIn(0, MAX_CONTENT.toLong())).let { Told.Folder(version = it.version, size = it.bytes.size) to it.bytes }
                    FolderAsk.VERSION -> Told.Folder(version = files.version(ask.path)) to null
                    FolderAsk.WRITE -> {
                        if (folder.readOnly || held?.readOnly == true) throw ChatException("\"${folder.name}\" is linked for reading only.")
                        Told.Folder(version = files.write(ask.path, content ?: throw ChatException("There was nothing to write."), ask.version)) to null
                    }
                    FolderAsk.DELETE -> {
                        if (folder.readOnly || held?.readOnly == true) throw ChatException("\"${folder.name}\" is linked for reading only.")
                        files.delete(ask.path, ask.version ?: throw ChatException("There was no version to delete."))
                        Told.Folder() to null
                    }
                    FolderAsk.SEARCH -> files.search(ask.path, ask.text).let { Told.Folder(hits = it.lines, more = it.more) to null }
                }
            }
        } catch (e: TimeoutCancellationException) {
            throw ChatException("\"${folder.name}\" took too long to answer.", e)
        }
        wire.send(told)
        if (back != null) wire.send(back)
    }

    /** Goes to the folder straight from here if this device holds it, or else through one that does. */
    private inner class Routed(private val folder: ProjectFolder, private val asker: String?, private val passOn: Boolean = true) : FolderFiles {
        private suspend fun <T> go(here: suspend (FolderFiles) -> T, there: Ask.Folder, content: ByteArray? = null, read: (Told.Folder, ByteArray?) -> T): T {
            withContext(Dispatchers.IO) { held(folder.id) }?.let { return here(open(folder.id, it)) }
            val s = state()
            val linked = s.settings.devices.map { it.id }
            val holders = folder.on.keys.filter { it in linked }.sortedByDescending { s.reached[it] }
            // Straight to one that holds it first. The device that asked is the way to those only it is linked to.
            val routes = holders.map { it to false } + listOfNotNull(asker?.takeIf { it in linked && it !in holders && passOn }?.let { it to true })
            if (routes.isEmpty()) throw ChatException("\"${folder.name}\" is reached through ${folder.holders()}, which isn't linked to the device doing this work.")
            for ((device, pass) in routes) {
                val (told, back) = try {
                    withTimeout(THERE_MS) { ask(device, there.copy(passOn = pass), content) }
                } catch (e: UnreachableException) {
                    continue
                } catch (e: TimeoutCancellationException) {
                    throw ChatException("\"${folder.name}\" took too long to answer.", e)
                }
                return read(told, back)
            }
            throw UnreachableFolderException(folder)
        }

        override suspend fun list(path: String) = go({ it.list(path) }, Ask.Folder(folder.id, FolderAsk.LIST, path)) { told, _ -> told.entries }

        override suspend fun read(path: String, limit: Long): FileContent = go({ it.read(path, limit) }, Ask.Folder(folder.id, FolderAsk.READ, path, limit = limit)) { told, content ->
            FileContent(content ?: throw odd(), told.version ?: throw odd())
        }

        override suspend fun version(path: String): String? = go({ it.version(path) }, Ask.Folder(folder.id, FolderAsk.VERSION, path)) { told, _ -> told.version }

        override suspend fun write(path: String, bytes: ByteArray, over: String?): String =
            go({ it.write(path, bytes, over) }, Ask.Folder(folder.id, FolderAsk.WRITE, path, version = over, size = bytes.size), bytes) { told, _ -> told.version ?: throw odd() }

        override suspend fun delete(path: String, over: String) {
            val s = state()
            // An older one wouldn't understand, and that looks like it isn't answering.
            if (held(folder.id) == null) s.settings.devices.filter { it.id in folder.on && s.reached[it.id] != false }.let { near -> near.firstOrNull()?.takeIf { near.all { one -> one.coding < UNDOES } } }?.let { throw ChatException("${it.name} needs the newest Swarm to undo new files.") }
            go({ it.delete(path, over) }, Ask.Folder(folder.id, FolderAsk.DELETE, path, version = over)) { _, _ -> }
        }

        override suspend fun search(path: String, text: String): Hits =
            go({ it.search(path, text) }, Ask.Folder(folder.id, FolderAsk.SEARCH, path, text = text)) { told, _ -> Hits(told.hits, told.more) }

        private fun odd() = ChatException("That device gave an odd answer.")
    }

    companion object {
        /** After a folder's id: what goes with it among the API keys. */
        const val PASSWORD = "#folder"
        const val PRIVATE_KEY = "#folder-key"
        /** Bigger than any file the tools read or write. */
        const val MAX_CONTENT = 24 * 1024 * 1024
        private const val HERE_MS = 120_000L
        /** Longer than it gets there, passed on and back, so the reason arrives. */
        private const val THERE_MS = 150_000L
    }
}

internal class UnreachableFolderException(folder: ProjectFolder) :
    ChatException("\"${folder.name}\" is reached through ${folder.holders()}, which isn't answering. Swarm has to be open there. Tell the person; don't guess what's in it.")

/** Why [folder] can't be used just now, as far as this device knows, or null. */
fun SwarmState.away(folder: ProjectFolder): String? {
    if (folder.id in settings.held || model?.device?.let { it in folder.on } == true) return null
    val holders = settings.devices.filter { it.id in folder.on }
    return when {
        // With the work done elsewhere, that device may well know the way.
        holders.isEmpty() -> if (model?.device != null) null else "${folder.holders()} isn't linked to this device"
        holders.all { reached[it.id] == false } -> "${folder.holders()} isn't answering"
        else -> null
    }
}

/** Where it is and which devices know the way, like "D:\\Plans on My PC". */
fun ProjectFolder.whereabouts(holders: String = holders()): String = if (kind == FolderKind.DEVICE) "$where on $holders" else "$where, through $holders"

/** The devices that hold it, like "My PC or Laptop". */
fun ProjectFolder.holders(): String = on.values.map { visible(it) }.sorted().joinToString(" or ").ifEmpty { "another device" }
