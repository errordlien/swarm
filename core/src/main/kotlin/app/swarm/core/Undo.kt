package app.swarm.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/*
 * Undoing what the AI did to files. Before a reply changes a file in a folder,
 * or in its copy of a repository, the file as it was is put aside with the
 * chat. Undoing takes the newest change first, and only touches a file that's
 * still exactly as the AI left it, so nothing anyone else did is ever lost.
 * What a command did in a folder on a computer can't be seen from here, so
 * that can't be undone.
 */

enum class EditKind { MADE, CHANGED, DELETED }

enum class EditState { DONE, UNDONE, /** The version before isn't kept. */ FINAL }

/** A file that a reply changed. */
@Serializable
data class FileEdit(
    /** The folder's name, or nothing if the chat has just one. */
    val folder: String,
    val path: String,
    val kind: EditKind,
    val state: EditState = EditState.DONE,
    /** Why it couldn't be undone, in words for the person. */
    val why: String? = null,
) {
    val shown: String get() = if (folder.isEmpty()) path else "$folder/$path"
}

/** What undoing from [messageId] on would take back: that reply's changes and all the chat made since, newest last. */
fun Conversation.undoable(messageId: String): List<FileEdit> = since(messageId).flatMap { m -> m.edits.filter { it.state == EditState.DONE } }

/** What to ask the person before undoing. */
class UndoOffer(val files: List<String>, later: Boolean, commands: Boolean) {
    val title = "Undo changes to ${if (files.size == 1) files[0].substringAfterLast('/') else "${files.size} files"}?"
    val words = listOfNotNull(
        "${if (files.size == 1) "It goes" else "They go"} back to how ${if (files.size == 1) "it was" else "they were"} before this reply" + (if (later) ", which also undoes what later replies changed." else "."),
        "A file that someone else changed since is left alone.",
        // Nobody knows what those changed.
        "What commands changed on a computer can't be undone here.".takeIf { commands },
    ).joinToString(" ")
}

/** Null if there's nothing to undo. */
fun Conversation.undoOffer(messageId: String): UndoOffer? {
    val since = since(messageId)
    val files = undoable(messageId).map { visible(it.shown) }.distinct().ifEmpty { return null }
    return UndoOffer(files, since.drop(1).any { m -> m.edits.any { it.state == EditState.DONE } }, since.any { m -> m.steps.any { step -> step.calls.any { it.name.startsWith("run_command") && it.state == CallState.DONE } } })
}

/** What a reply changed, in a few words. */
fun Message.editsTitle(): String {
    val all = edits.size + moreEdits
    val what = if (all == 1) edits.first().path.substringAfterLast('/').let(::visible) else "$all files"
    return if (edits.all { it.state == EditState.UNDONE } && moreEdits == 0) "Undid the changes to $what" else when {
        edits.all { it.kind == EditKind.MADE } && moreEdits == 0 -> "Made $what"
        edits.all { it.kind == EditKind.DELETED } && moreEdits == 0 -> "Deleted $what"
        else -> "Changed $what"
    }
}

/** What happened to one of them, next to its name. */
fun FileEdit.says(): String = when {
    state == EditState.UNDONE -> "Undone"
    why != null -> why
    else -> when (kind) { EditKind.MADE -> "New"; EditKind.CHANGED -> "Changed"; EditKind.DELETED -> "Deleted" }
}

internal fun Conversation.since(messageId: String): List<Message> {
    val from = messages.firstOrNull { it.id == messageId } ?: return emptyList()
    return messages.filter { it.role == Role.ASSISTANT && it.createdAt >= from.createdAt }.sortedBy { it.createdAt }
}

/** For the model: files that aren't any more as it left them. Null if there are none. */
internal fun List<Message>.undone(): String? {
    // Only the last thing done to a file counts.
    val last = LinkedHashMap<String, FileEdit>()
    forEach { m -> m.edits.forEach { last.remove(it.shown); last[it.shown] = it } }
    val gone = last.values.filter { it.state == EditState.UNDONE }.ifEmpty { return null }
    return "The person undid changes you made to files, so these are as they were before: ${gone.takeLast(MOST_TOLD).joinToString { visible(it.shown) }}${if (gone.size > MOST_TOLD) " and ${gone.size - MOST_TOLD} more" else ""}. " +
        "Don't make the same changes again unless they ask for it."
}

private const val MOST_TOLD = 40

/** One change to one file, and what it takes to undo it. */
@Serializable
internal data class KeptEdit(
    val message: String,
    /** The [Mount.key] of the folder. */
    val key: String,
    val folder: String,
    val path: String,
    /** The marks of the file before and after, or null where there was none. */
    val before: String?,
    val after: String?,
    /** Where the file as it was is kept, or null if there was none. */
    val blob: String? = null,
    val size: Long = 0,
    /** For a repository, the kind of file it was. */
    val mode: String? = null,
    /** For a repository, whose copy it is. */
    val copies: String? = null,
)

/** A change as it's made. [old] is the file as it was. */
internal class FileChange(val path: String, val old: ByteArray?, val before: String?, val after: String?, val mode: String? = null)

/** The versions put aside, by chat. */
internal class UndoLog(private val store: ChatStore, private val most: Long = MOST) {
    private val json = Json { ignoreUnknownKeys = true }

    fun kept(chatId: String): List<KeptEdit> = synchronized(this) {
        store.loadRepo(chatId, LIST)?.let { runCatching { json.decodeFromString<List<KeptEdit>>(it.decodeToString()) }.getOrNull() }.orEmpty()
    }

    private fun save(chatId: String, was: List<KeptEdit>, all: List<KeptEdit>) {
        store.saveRepo(chatId, LIST, json.encodeToString(all).encodeToByteArray())
        val used = all.mapNotNullTo(HashSet()) { it.blob }
        was.forEach { one -> one.blob?.takeIf { it !in used }?.let { store.dropRepo(chatId, BLOB + it) } }
    }

    /** Puts aside what [edits] replaced. */
    fun add(chatId: String, message: String, key: String, folder: String, copies: String?, edits: List<FileChange>): Unit = synchronized(this) {
        val was = kept(chatId)
        val all = was.toMutableList()
        for (edit in edits) {
            val at = all.indexOfLast { it.key == key && it.path == edit.path }
            // One more change by the same reply, with nobody else's in between.
            if (at >= 0 && all[at].message == message && all[at].after == edit.before) {
                // Made and deleted again is nothing at all.
                if (all[at].before == null && edit.after == null) all.removeAt(at) else all[at] = all[at].copy(after = edit.after)
                continue
            }
            val blob = edit.old?.let { newId() }
            if (blob != null) store.saveRepo(chatId, BLOB + blob, edit.old)
            all += KeptEdit(message, key, folder, edit.path, edit.before, edit.after, blob, edit.old?.size?.toLong() ?: 0, edit.mode, copies)
        }
        var size = all.sumOf { it.size }
        while (size > most) size -= all.removeAt(0).size
        save(chatId, was + all, all)
    }

    fun content(chatId: String, edit: KeptEdit): ByteArray? = edit.blob?.let { store.loadRepo(chatId, BLOB + it) }

    /** [edit] is undone, which left the file at [now]. An earlier change to it can then be undone as well. */
    fun undone(chatId: String, edit: KeptEdit, now: String?): Unit = synchronized(this) {
        val was = kept(chatId)
        save(chatId, was, was.filter { it != edit }.map { if (it.key == edit.key && it.path == edit.path && it.after == edit.before) it.copy(after = now) else it })
    }

    private companion object {
        const val LIST = "undo"
        const val BLOB = "undo "
        const val MOST = 150L * 1024 * 1024
    }
}

/** Notes what one reply does to files. */
internal class Recorder(private val log: UndoLog, private val chatId: String, private val message: String) {
    private val noted = LinkedHashMap<String, FileEdit>()
    private var rest = 0

    val edits: List<FileEdit> get() = synchronized(noted) { noted.values.toList() }
    /** How many more there were than can be listed. They can't be undone. */
    val more: Int get() = synchronized(noted) { rest }

    /** [lost] are those whose version before couldn't be kept, and why. */
    fun note(key: String, folder: String, copies: String?, edits: List<FileChange>, lost: String? = null): Unit = synchronized(noted) {
        val fresh = edits.filter { edit ->
            val id = "$folder\n${edit.path}"
            val old = noted[id]
            if (old == null && noted.size >= MOST_FILES) { rest++; return@filter false }
            val kind = when {
                edit.after == null -> EditKind.DELETED
                edit.before == null -> EditKind.MADE
                else -> EditKind.CHANGED
            }
            noted[id] = when {
                lost != null -> FileEdit(folder, edit.path, kind, EditState.FINAL, lost)
                old == null -> FileEdit(folder, edit.path, kind)
                old.state == EditState.FINAL -> old
                // All that matters is how it was before the reply, and how it is now.
                old.kind == EditKind.MADE && kind == EditKind.CHANGED -> old
                old.kind == EditKind.DELETED && kind == EditKind.MADE -> old.copy(kind = EditKind.CHANGED)
                old.kind == EditKind.MADE && kind == EditKind.DELETED -> { noted.remove(id); return@filter true }
                else -> old.copy(kind = kind)
            }
            lost == null
        }
        if (fresh.isNotEmpty()) log.add(chatId, message, key, folder, copies, fresh)
    }

    companion object {
        const val MOST_FILES = 200
        const val MAX_KEPT = 24L * 1024 * 1024
    }
}

/** Writes the file, with the version before put aside. */
internal suspend fun Spot.write(bytes: ByteArray, over: String?): String {
    val files = mount.files
    // A copy of a repository sees to that itself.
    val recorder = mount.recorder?.takeIf { files !is Checkout } ?: return files.write(path, bytes, over)
    val old = over?.let { try { files.read(path, Recorder.MAX_KEPT).takeIf { it.version == over }?.bytes } catch (_: ChatException) { null } }
    val after = files.write(path, bytes, over)
    // The file is changed by now, whatever goes wrong with keeping the old one.
    val plain = pathParts(path).joinToString("/")
    val lost = "It was too big to keep the version before.".takeIf { over != null && old == null }
    try {
        recorder.note(mount.key, mount.name, null, listOf(FileChange(plain, old, over, after)), lost)
    } catch (_: java.io.IOException) {
        recorder.note(mount.key, mount.name, null, listOf(FileChange(plain, null, over, after)), "The version before couldn't be saved.")
    }
    return after
}

/** Undoes what [messages] did, newest first. [place] finds the folder a change was in, and [told] hears how each file went. */
internal suspend fun UndoLog.undo(chatId: String, messages: Set<String>, place: (KeptEdit) -> FolderFiles, told: (KeptEdit, FileEdit.() -> FileEdit) -> Unit) {
    val stuck = HashMap<Pair<String, String>, String>()
    for (edit in kept(chatId).filter { it.message in messages }.asReversed()) {
        // Undoing one may have changed what's known of the others.
        val now = kept(chatId).lastOrNull { it.message == edit.message && it.key == edit.key && it.path == edit.path && it.blob == edit.blob && it.before == edit.before } ?: continue
        val spot = edit.key to edit.path
        val why = stuck[spot] ?: try {
            val old = if (now.blob == null) null else content(chatId, now) ?: throw ChatException("The version before isn't kept any more.")
            val files = place(now)
            val version = when {
                files is Checkout -> files.putBack(now.path, old?.let { it to now.mode }, now.after)
                old == null -> { files.delete(now.path, now.after ?: throw ChatException("There's nothing to undo.")); null }
                else -> files.write(now.path, old, now.after)
            }
            undone(chatId, now, version)
            null
        } catch (_: ChangedException) {
            "It has changed since, so it was left alone."
        } catch (e: ChatException) {
            e.message!!
        }
        if (why != null) stuck[spot] = why
        told(now) { if (why == null) copy(state = EditState.UNDONE, why = null) else copy(state = EditState.DONE, why = why) }
    }
}
