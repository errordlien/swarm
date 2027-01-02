package app.swarm.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/*
 * What's beside a chat that works on code. The screens ask whatever does the
 * work here, one question at a time, and it has everything they show.
 */

enum class PullAct { LOOK, FIX, MERGE, FORGET, FIXES, NO_FIXES, MERGES, NO_MERGES }

/** A question from the panel, or something pressed in it. Folders go by their [WorkPlace.key]. */
@Serializable
sealed interface PanelAsk {
    @Serializable data class Pull(val act: PullAct, val repository: String, val number: Int) : PanelAsk
    /** Where the chat works, and what it changed there. */
    @Serializable data object Changes : PanelAsk
    /** One file as it was before the chat, and as it is now. */
    @Serializable data class Change(val key: String, val path: String) : PanelAsk
    @Serializable data class Folder(val key: String, val path: String) : PanelAsk
    @Serializable data class File(val key: String, val path: String) : PanelAsk
    /** Saves what the person typed, if the file is still at version [over]. Null makes a new one. */
    @Serializable data class Save(val key: String, val path: String, val text: String, val over: String?) : PanelAsk
    /** What runs or ran in the chat's terminal, and where something can. */
    @Serializable data object Runs : PanelAsk
    /** Runs a command, starting where another one there ended, or else in the top folder. */
    @Serializable data class Run(val key: String, val command: String, val at: String? = null) : PanelAsk
    /** Starts an app that goes on running and answers on [port]. */
    @Serializable data class Start(val key: String, val command: String, val port: Int) : PanelAsk
    /** What one of them said since [from]. */
    @Serializable data class Output(val id: String, val from: Long) : PanelAsk
    @Serializable data class Stop(val id: String) : PanelAsk
    /** Opens an app in the chat's preview, to be watched at [PanelAnswer.Shown.place]. */
    @Serializable data class Show(val id: String) : PanelAsk
    /** Keeps a secret for a project's commands, or with null forgets it. Here the chat's id is the project's. */
    @Serializable data class Secret(val name: String, val value: String?) : PanelAsk
}

@Serializable
sealed interface PanelAnswer {
    @Serializable data object Done : PanelAnswer
    @Serializable data class Changes(val places: List<WorkPlace>, val files: List<ChangedFile>, /** How many more there are. */ val more: Int = 0) : PanelAnswer
    /** Null is no file. [problem]: why it can't be shown line by line. */
    @Serializable data class Change(val before: String?, val after: String?, val problem: String? = null) : PanelAnswer
    @Serializable data class Folder(val entries: List<FolderEntry>, val more: Int = 0) : PanelAnswer
    @Serializable data class File(val text: String, val version: String) : PanelAnswer
    @Serializable data class Saved(val version: String) : PanelAnswer
    @Serializable data class Runs(
        val places: List<WorkPlace>, val runs: List<TermRun>,
        /** Why commands can't run in the chat's repositories, if it has any. */
        val without: String? = null,
        /** How the project's setup went wrong. */
        val trouble: String? = null,
        /** How its app was last started. */
        val app: AppCommand? = null,
        /** Whether an app can be shown. */
        val shows: Boolean = false,
    ) : PanelAnswer
    @Serializable data class Started(val run: TermRun) : PanelAnswer
    /** [upTo] is where to go on from. If it's less than was asked from, what's shown starts over. */
    @Serializable data class Output(val text: String, val upTo: Long, val run: TermRun) : PanelAnswer
    @Serializable data class Shown(val place: String) : PanelAnswer
}

/** A folder that a chat works in, or its copy of a repository. */
@Serializable
data class WorkPlace(val key: String, val name: String, val where: String, val readOnly: Boolean = false, val repository: Boolean = false)

/** Something the chat changed since it began. */
@Serializable
data class ChangedFile(val key: String, val path: String, val kind: EditKind, /** Lines, or null where nobody counted. */ val added: Int? = null, val removed: Int? = null, /** In a repository, not pushed yet. */ val waits: Boolean = false)

/** What the person said about a line of a change. */
data class LineNote(val key: String, /** The file with its folder, as the model knows it. */ val file: String, val line: Int?, /** It's about the line as it was. */ val old: Boolean, val code: String, val text: String)

/** All of them as one message from the person. */
fun List<LineNote>.written(): String = (if (size == 1) "A comment on your changes:" else "$size comments on your changes:") + joinToString("") { note ->
    "\n\n${note.file}" + (note.line?.let { ", ${if (note.old) "old " else ""}line $it" } ?: "") + note.code.trim().take(300).let { if (it.isEmpty()) "" else "\n> $it" } + "\n${note.text.trim()}"
}

/** The files of one chat, for the person to look through and change. */
internal class Workbench(private val chatId: String, private val mounts: List<Mount>, private val undo: UndoLog) {
    private fun of(key: String) = mounts.firstOrNull { it.key == key } ?: throw ChatException("This chat doesn't work in that folder any more.")
    private fun name(mount: Mount) = mount.name.ifEmpty { mount.where.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\') }

    /** What was there before the chat, by folder and file. Repositories know that themselves. */
    private fun kept(): Map<Pair<String, String>, List<KeptEdit>> = undo.kept(chatId).filter { it.copies == null }.groupBy { it.key to it.path }

    suspend fun changes(): PanelAnswer.Changes {
        val repositories = mounts.flatMap { mount -> (mount.files as? Checkout)?.changed(MOST).orEmpty().map { it.copy(key = mount.key) } }
        val rest = withContext(Dispatchers.IO) { kept() }.filterKeys { (key, _) -> mounts.any { it.key == key } }.mapNotNull { (at, edits) ->
            val before = edits.first().before
            val after = edits.last().after
            if (before == after) null else ChangedFile(at.first, at.second, if (before == null) EditKind.MADE else if (after == null) EditKind.DELETED else EditKind.CHANGED)
        }
        val all = repositories + rest.sortedBy { it.path }
        return PanelAnswer.Changes(mounts.map { WorkPlace(it.key, name(it), it.where, it.readOnly, it.files is Checkout) }, all.take(MOST), (all.size - MOST).coerceAtLeast(0))
    }

    suspend fun change(key: String, path: String): PanelAnswer.Change {
        val mount = of(key)
        val files = mount.files
        val (before, after) = if (files is Checkout) files.versions(path) else {
            val first = withContext(Dispatchers.IO) { kept()[key to path]?.first()?.let { it to undo.content(chatId, it) } } ?: throw ChatException("The version before isn't kept any more.")
            first.second to if (files.version(path) == null) null else files.read(path, MAX_SHOWN).bytes
        }
        if ((before?.size ?: 0) > MAX_SHOWN || (after?.size ?: 0) > MAX_SHOWN) return PanelAnswer.Change(null, null, "It's too big to show here.")
        val was = before?.let(::plain)
        val now = after?.let(::plain)
        if ((before != null && was == null) || (after != null && now == null)) return PanelAnswer.Change(null, null, "It isn't a text file.")
        return PanelAnswer.Change(was, now)
    }

    suspend fun folder(key: String, path: String): PanelAnswer.Folder {
        val all = of(key).files.list(path).sortedWith(compareBy({ !it.folder }, { it.name.lowercase() }))
        return PanelAnswer.Folder(all.take(MAX_LISTED), (all.size - MAX_LISTED).coerceAtLeast(0))
    }

    suspend fun file(key: String, path: String): PanelAnswer.File {
        val content = of(key).files.read(path, MAX_SHOWN)
        // Anything else would be saved back damaged.
        val text = content.bytes.decodeToString().takeIf { '\u0000' !in it && it.encodeToByteArray().contentEquals(content.bytes) } ?: throw ChatException("It isn't a text file, so it can't be opened here.")
        return PanelAnswer.File(text, content.version)
    }

    suspend fun save(key: String, path: String, text: String, over: String?): PanelAnswer.Saved {
        val mount = of(key)
        if (mount.readOnly) throw ChatException("\"${name(mount)}\" is linked for reading only.")
        if (text.length > MAX_SHOWN) throw ChatException("That's too long to save from here.")
        val clean = pathParts(path).joinToString("/").ifEmpty { throw ChatException("The file needs a name.") }
        try {
            if (over == null && mount.files.version(clean) != null) throw ChatException("There's already a file with that name.")
            return PanelAnswer.Saved(mount.files.write(clean, text.encodeToByteArray(), over))
        } catch (_: ChangedException) {
            throw ChatException("The file has changed since you opened it. Copy what you typed, open it again and put it back in.")
        }
    }

    suspend fun answer(ask: PanelAsk): PanelAnswer = try {
        when (ask) {
            PanelAsk.Changes -> changes()
            is PanelAsk.Change -> change(ask.key, ask.path)
            is PanelAsk.Folder -> folder(ask.key, ask.path)
            is PanelAsk.File -> file(ask.key, ask.path)
            is PanelAsk.Save -> save(ask.key, ask.path, ask.text, ask.over)
            else -> PanelAnswer.Done
        }
    } catch (e: CancellationException) { throw e } catch (e: ChatException) { throw e } catch (e: java.io.IOException) { throw ChatException("That didn't work: ${e.message ?: "the folder didn't answer"}") }

    companion object {
        const val MOST = 300
        const val MAX_LISTED = 1000
        const val MAX_SHOWN = 1024L * 1024
    }
}
