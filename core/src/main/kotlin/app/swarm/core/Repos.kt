package app.swarm.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.lang.ref.SoftReference
import java.security.MessageDigest
import java.util.Base64
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.Inflater
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/*
 * The repositories linked to a project. Every chat gets a copy of its own of
 * each, kept by the device that does the work: the files as GitHub packs them,
 * and what the chat changed since. It looks like any other linked folder to
 * the model. Nothing reaches GitHub until it's pushed, always to a branch and
 * never the main one.
 *
 * There's no Git here. Files come and go over GitHub's own API, so this works
 * on a phone too, and the token stays out of the sandbox where code runs.
 */

/** A repository the person can pick. */
@Serializable
data class GitHubRepository(val name: String, val about: String = "", /** Only for those who were let in. */ val closed: Boolean = false)

private const val LINK = "120000"
private const val PLAIN = "100644"
private const val PROGRAM = "100755"

private fun badZip(): Nothing = throw ChatException("GitHub's copy of the repository came out damaged. Try again.")

/** The files in a repository as GitHub packs them. Read where they are, as nothing may be unpacked onto the disk. */
internal class RepoZip(val bytes: ByteArray) {
    class Entry(val mode: String, val size: Int, private val packed: Int, private val stored: Boolean, private val at: Int) {
        fun read(from: ByteArray): ByteArray {
            // The name there can be followed by other things than it is in the list.
            val start = at + 30 + from.short(at + 26) + from.short(at + 28)
            if (start + packed > from.size) badZip()
            if (stored) return from.copyOfRange(start, start + packed)
            val out = ByteArray(size)
            val inflater = Inflater(true)
            try {
                inflater.setInput(from, start, packed)
                var done = 0
                while (done < size) { val more = inflater.inflate(out, done, size - done); if (more == 0) badZip(); done += more }
            } catch (_: java.util.zip.DataFormatException) { badZip() } finally { inflater.end() }
            return out
        }
    }

    val files: Map<String, Entry> = try { index() } catch (_: IndexOutOfBoundsException) { badZip() }

    fun read(path: String): ByteArray? = files[path]?.read(bytes)

    private fun index(): Map<String, Entry> {
        var end = bytes.size - 22
        while (end >= 0 && bytes.int(end) != 0x06054b50L) end--
        if (end < 0) badZip()
        val count = bytes.short(end + 10)
        if (count == 0xffff) throw ChatException("This repository has too many files for Swarm to work in.")
        var at = bytes.int(end + 16).toInt()
        val found = TreeMap<String, Entry>()
        repeat(count) {
            if (bytes.int(at) != 0x02014b50L) badZip()
            val name = bytes.copyOfRange(at + 46, at + 46 + bytes.short(at + 28)).decodeToString()
            val mode = (bytes.int(at + 38) ushr 16).toInt()
            val method = bytes.short(at + 10)
            val size = bytes.int(at + 24)
            val packed = bytes.int(at + 20)
            // Everything is in one folder, named after the commit.
            val path = name.substringAfter('/', "")
            if (path.isNotEmpty() && !path.endsWith("/")) {
                if ((method != 0 && method != 8) || size > Int.MAX_VALUE || packed > bytes.size) badZip()
                found[path] = Entry(if (mode and 0xf000 == 0xa000) LINK else if (mode and 0x49 != 0) PROGRAM else PLAIN, size.toInt(), packed.toInt(), method == 0, bytes.int(at + 42).toInt())
            }
            at += 46 + bytes.short(at + 28) + bytes.short(at + 30) + bytes.short(at + 32)
        }
        return found
    }
}

private fun ByteArray.short(at: Int) = (this[at].toInt() and 0xff) or ((this[at + 1].toInt() and 0xff) shl 8)
private fun ByteArray.int(at: Int) = short(at).toLong() or (short(at + 2).toLong() shl 16)

/** What Git calls a file with this in it. */
internal fun blobId(bytes: ByteArray) = MessageDigest.getInstance("SHA-1").run { update("blob ${bytes.size}\u0000".encodeToByteArray()); digest(bytes) }.joinToString("") { "%02x".format(it) }

private fun ByteArray.withoutReturns() = ByteArrayOutputStream(size).also { out -> forEachIndexed { i, b -> if (b != '\r'.code.toByte() || getOrNull(i + 1) != '\n'.code.toByte()) out.write(b.toInt()) } }.toByteArray()

/** A file that isn't as it was downloaded. */
@Serializable
internal data class RepoChange(
    /** As base64, or null if it was deleted. */
    val content: String?,
    val mode: String = PLAIN,
    /** Still to be pushed. */
    val waits: Boolean = true,
    /** An earlier change to it was pushed. */
    val pushed: Boolean = false,
    /** GitHub packs it with Windows' line endings, but keeps it without. */
    val lf: Boolean = false,
) {
    val bytes: ByteArray? get() = content?.let { Base64.getDecoder().decode(it) }
}

@Serializable
internal data class RepoCopy(
    /** The commit it was downloaded at. */
    val base: String,
    /** The last commit it has everything of: [base], or what was pushed from here since. */
    val head: String = base,
    /** The branch it's pushed to, or nothing before the first time. */
    val branch: String = "",
    val changes: Map<String, RepoChange> = emptyMap(),
    /** The commit of another branch that comes in with the next push. [base] is that one too. */
    val brings: String? = null,
) {
    val waiting: Map<String, RepoChange> get() = changes.filterValues { it.waits }
}

/** All the copies on this device. */
internal class Checkouts(private val store: ChatStore, private val gitHub: GitHub, private val now: () -> Long = System::currentTimeMillis) {
    inner class Held(chatId: String) { val turn = Mutex(); @Volatile var copy: RepoCopy? = null; val onChange = { onChange(chatId) } }
    /** Told that a file in a chat's copy changed. */
    var onChange: (chatId: String) -> Unit = {}

    private val held = ConcurrentHashMap<Pair<String, String>, Held>()
    private val zips = ConcurrentHashMap<String, SoftReference<RepoZip>>()
    private val json = Json { ignoreUnknownKeys = true }

    /** The copy that [chatId] has of [repository], for one reply. */
    fun open(chatId: String, repository: String, token: String?, recorder: Recorder? = null): Checkout {
        val id = repository.lowercase()
        return Checkout(repository, chatId, token, gitHub, held.getOrPut(chatId to id) { Held(chatId) }, {
            store.loadRepo(chatId, id)?.let { bytes -> runCatching { json.decodeFromString<RepoCopy>(bytes.decodeToString()) }.getOrNull() }
        }, { store.saveRepo(chatId, id, json.encodeToString(it).encodeToByteArray()) }, recorder) { commit -> zip(id, commit, token) }
    }

    private suspend fun zip(repository: String, commit: String, token: String?): RepoZip {
        val name = "$repository@$commit"
        zips[name]?.get()?.let { return it }
        val kept = withContext(Dispatchers.IO) { store.loadRepo("", name) }
        val zip = withContext(Dispatchers.Default) { kept?.let { runCatching { RepoZip(it) }.getOrNull() } } ?: run {
            val bytes = gitHub.download(repository, commit, token, MAX_ZIP)
            withContext(Dispatchers.Default) { RepoZip(bytes) }.also { withContext(Dispatchers.IO) { store.saveRepo("", name, bytes) } }
        }
        zips.values.removeAll { it.get() == null }
        zips[name] = SoftReference(zip)
        return zip
    }

    /** With a chat go its copies. */
    fun forget(chatId: String) { held.keys.removeAll { it.first == chatId }; store.dropRepos(chatId) }

    /** Drops what hasn't been used for long. Downloads can be had again. */
    fun tidy(chats: Set<String>) = store.pruneRepos(chats, now() - KEEP_COPY_MS, now() - KEEP_ZIP_MS)

    private companion object {
        /** Packed. All of it is in memory while it's in use. */
        const val MAX_ZIP = 60L * 1024 * 1024
        const val KEEP_COPY_MS = 60 * 24 * 3_600_000L
        const val KEEP_ZIP_MS = 7 * 24 * 3_600_000L
    }
}

/** Tells a repository's copy from other folders. */
private fun key(repository: String) = "repository ${repository.lowercase()}"

/** One chat's copy of one repository. */
internal class Checkout(
    val repository: String,
    private val chatId: String,
    private val token: String?,
    private val gitHub: GitHub,
    private val held: Checkouts.Held,
    private val load: () -> RepoCopy?,
    private val save: (RepoCopy) -> Unit,
    private val recorder: Recorder? = null,
    private val zip: suspend (String) -> RepoZip,
) : FolderFiles {
    private var looked = false
    val short = repository.substringAfter('/')
    val key = key(repository)

    /** What this device knows without asking GitHub. */
    suspend fun known(): RepoCopy? = held.turn.withLock { here() }

    /** The same for where nothing can wait. */
    val last: RepoCopy? get() = held.copy

    private suspend fun here(): RepoCopy? = held.copy ?: withContext(Dispatchers.IO) { load() }?.also { held.copy = it }

    private suspend fun keep(copy: RepoCopy): RepoCopy {
        val was = held.copy
        withContext(Dispatchers.IO) { save(copy) }
        held.copy = copy
        if (was != null && was.changes != copy.changes) held.onChange()
        // Another commit to start from is another copy.
        if (recorder != null && was?.base == copy.base && was.changes != copy.changes) note(was, copy, zip(copy.base), recorder)
        return copy
    }

    private suspend fun note(was: RepoCopy, now: RepoCopy, zip: RepoZip, recorder: Recorder) = withContext(Dispatchers.IO) {
        val edits = (was.changes.keys + now.changes.keys).sorted().filter { was.changes[it]?.run { content to mode } != now.changes[it]?.run { content to mode } || it !in was.changes || it !in now.changes }.mapNotNull { path ->
            val old = bytes(was, zip, path)
            val new = bytes(now, zip, path)
            val mode = mode(was, zip, path)
            if (old.contentEquals(new) && mode == mode(now, zip, path)) null else FileChange(path, old, old?.let(::blobId), new?.let(::blobId), mode)
        }
        try { recorder.note(key(repository), short, chatId, edits) } catch (_: IOException) { recorder.note(key(repository), short, chatId, edits, "The version before couldn't be saved.") }
    }

    /** Undoes a change to one file: [old] is how it was, with its mode, or null if there was none. */
    suspend fun putBack(path: String, old: Pair<ByteArray, String?>?, over: String?): String? = with { copy, zip ->
        if (bytes(copy, zip, path)?.let(::blobId) != over) throw ChangedException(path)
        keep(copy.with(zip, mapOf(path to old?.let { it.first to (it.second ?: PLAIN) })))
        old?.first?.let(::blobId)
    }

    /** The copy, made if there's none yet, and brought up to date if nothing was done in it. */
    private suspend fun ready(): RepoCopy {
        val now = here()
        if (now != null && (looked || now.branch.isNotEmpty() || now.changes.isNotEmpty())) return now
        val fresh = try { gitHub.tip(repository, gitHub.main(repository, token), token) ?: throw ChatException("There's nothing in $repository yet. Ask the person to add a first file on GitHub.") } catch (e: ChatException) { now?.let { return it }; throw e }
        looked = true
        return if (now?.base == fresh) now else { zip(fresh); keep(RepoCopy(fresh)) }
    }

    private suspend fun <T> with(work: suspend (RepoCopy, RepoZip) -> T): T = held.turn.withLock { ready().let { work(it, zip(it.base)) } }

    private fun paths(copy: RepoCopy, zip: RepoZip): Set<String> = if (copy.changes.isEmpty()) zip.files.keys else (zip.files.keys - copy.changes.keys + copy.changes.filterValues { it.content != null }.keys)
    private fun bytes(copy: RepoCopy, zip: RepoZip, path: String): ByteArray? = copy.changes[path].let { if (it == null) zip.read(path) else it.bytes }
    private fun mode(copy: RepoCopy, zip: RepoZip, path: String): String? = copy.changes[path].let { if (it == null) zip.files[path]?.mode else it.mode.takeIf { _ -> it.content != null } }
    private fun size(copy: RepoCopy, zip: RepoZip, path: String): Long = copy.changes[path]?.let { (it.content?.length ?: 0) / 4 * 3L } ?: zip.files[path]?.size?.toLong() ?: 0

    private fun clean(typed: String) = pathParts(typed).joinToString("/")
    private fun Set<String>.hasFolder(path: String) = path.isEmpty() || any { it.startsWith("$path/") }

    override suspend fun list(path: String): List<FolderEntry> = with { copy, zip ->
        val at = clean(path)
        val all = paths(copy, zip)
        if (at in all || !all.hasFolder(at)) throw missingFolder(path)
        val start = if (at.isEmpty()) "" else "$at/"
        all.filter { it.startsWith(start) }.map { it.substring(start.length) }.map { FolderEntry(it.substringBefore('/'), '/' in it) }.distinct()
    }

    override suspend fun read(path: String, limit: Long): FileContent = with { copy, zip ->
        val at = clean(path)
        val mode = mode(copy, zip, at) ?: throw missingFile(path)
        if (size(copy, zip, at) > limit) throw tooBig(path, limit)
        val bytes = withContext(Dispatchers.Default) { bytes(copy, zip, at)!! }
        if (mode == LINK) throw ChatException("\"$path\" is a link to \"${visible(bytes.decodeToString().take(300))}\", seen from its own folder.")
        FileContent(bytes, blobId(bytes))
    }

    override suspend fun version(path: String): String? = with { copy, zip ->
        val at = clean(path)
        if (paths(copy, zip).let { at !in it && it.hasFolder(at) }) throw ChatException("\"$path\" is a folder.")
        withContext(Dispatchers.Default) { bytes(copy, zip, at)?.let(::blobId) }
    }

    override suspend fun write(path: String, bytes: ByteArray, over: String?): String = with { copy, zip ->
        val at = allowed(path)
        if ((bytes(copy, zip, at)?.let(::blobId)) != over) throw ChangedException(path)
        val mode = mode(copy, zip, at)
        if (mode == LINK) throw ChatException("\"$path\" is a link to another file. Change that one.")
        keep(copy.with(zip, mapOf(at to (bytes to (mode ?: PLAIN)))))
        blobId(bytes)
    }

    /** Deletes a file, or a folder with everything in it. Returns how many files that was. */
    suspend fun remove(path: String): Int = with { copy, zip ->
        val at = allowed(path)
        val gone = paths(copy, zip).filter { it == at || it.startsWith("$at/") }
        if (gone.isEmpty()) throw missingFile(path)
        keep(copy.with(zip, gone.associateWith { null }))
        gone.size
    }

    override suspend fun search(path: String, text: String): Hits = with { copy, zip ->
        val at = clean(path)
        val all = paths(copy, zip)
        if (at !in all && !all.hasFolder(at)) throw missingFolder(path)
        runInterruptible(Dispatchers.Default) {
            val hits = all.asSequence().filter { it == at || at.isEmpty() || it.startsWith("$at/") }
                .filter { one -> one.removePrefix(at).split('/').dropLast(1).none { it in SKIPPED } && mode(copy, zip, one) != LINK && size(copy, zip, one) < MAX_SEARCHED }
                .flatMap { one -> if (Thread.interrupted()) throw InterruptedException(); hitsIn(one, bytes(copy, zip, one)!!, text) }.take(MAX_HITS).toList()
            Hits(hits, hits.size == MAX_HITS)
        }
    }

    internal fun allowed(path: String): String = clean(path).also { at ->
        if (at.isEmpty()) throw ChatException("\"$path\" isn't a file.")
        if (at.split('/').any { it.equals(".git", ignoreCase = true) }) throw ChatException("There's no .git folder here. Use push_changes to put changes on GitHub.")
    }

    /** This copy with other files, each with its mode, or null for one that's deleted. */
    private fun RepoCopy.with(zip: RepoZip, files: Map<String, Pair<ByteArray, String>?>): RepoCopy {
        val next = TreeMap(changes)
        for ((path, file) in files) {
            val before = changes[path]
            val was = zip.files[path]
            val same = if (file == null) was == null else was != null && was.mode == file.second && was.size == file.first.size && zip.read(path).contentEquals(file.first)
            // Back to how it was. If something else was pushed meanwhile, that still has to be undone.
            if (same && before?.pushed != true) next.remove(path)
            else next[path] = RepoChange(file?.let { Base64.getEncoder().encodeToString(it.first) }, file?.second ?: PLAIN, pushed = before?.pushed == true, lf = before?.lf == true)
        }
        val all = copy(changes = next)
        val there = paths(all, zip)
        val folders = HashSet<String>()
        there.forEach { path -> var at = path.lastIndexOf('/'); while (at > 0 && folders.add(path.substring(0, at))) at = path.lastIndexOf('/', at - 1) }
        files.keys.firstOrNull { path -> files[path] != null && (path in folders || path.indices.any { path[it] == '/' && path.substring(0, it) in there }) }?.let { throw ChatException("\"$it\" can't be both a file and a folder.") }
        if (next.values.sumOf { it.content?.length ?: 0 } > MAX_CHANGED) throw ChatException("The changes in this copy are over ${MAX_CHANGED / 4 * 3 / 1024 / 1024} MB together, which is more than it can keep.")
        return all
    }

    /** What this chat changed since its copy was made, pushed or not. */
    suspend fun changed(most: Int): List<ChangedFile> {
        if (known()?.changes.isNullOrEmpty()) return emptyList()
        return with { copy, zip ->
            withContext(Dispatchers.Default) {
                copy.changes.entries.take(most).map { (path, change) ->
                    val was = zip.files[path]
                    val kind = if (change.content == null) EditKind.DELETED else if (was == null) EditKind.MADE else EditKind.CHANGED
                    val before = if (was != null && was.size < MAX_COUNTED) zip.read(path)?.let(::plain) else null
                    val after = change.bytes?.takeIf { it.size < MAX_COUNTED }?.let(::plain)
                    val rows = if ((was != null && before == null) || (change.content != null && after == null)) null else compare(before.orEmpty(), after.orEmpty())
                    ChangedFile("", path, kind, rows?.count { !it.same && it.new != null }, rows?.count { !it.same && it.old != null }, change.waits)
                }
            }
        }
    }

    /** A file as it was when the copy was made, and as it is now. */
    suspend fun versions(path: String): Pair<ByteArray?, ByteArray?> = with { copy, zip -> withContext(Dispatchers.Default) { clean(path).let { zip.read(it) to bytes(copy, zip, it) } } }

    /** What's different from GitHub, as the model and the person can read it. */
    suspend fun changes(): String = with { copy, zip ->
        val waiting = copy.waiting
        if (waiting.isEmpty()) return@with "Nothing has changed since ${if (copy.branch.isEmpty()) "the main branch was copied" else "the last push to ${copy.branch}"}."
        withContext(Dispatchers.Default) {
            val out = StringBuilder(waiting.entries.joinToString("\n") { (path, change) -> "${if (change.content == null) "deleted" else if (path in zip.files || change.pushed) "changed" else "new"}  $path" })
            out.append("\n")
            for ((path, change) in waiting) {
                if (out.length > MAX_DIFF) { out.append("\n[The rest is left out. Read those files instead.]"); break }
                val before = zip.read(path)?.let(::plain)
                val after = change.bytes?.let(::plain)
                out.append("\n=== $path\n")
                if (change.pushed) out.append("[Compared with before this chat's first push.]\n")
                if ((before == null && path in zip.files) || (after == null && change.content != null)) { out.append("[Not text.]\n"); continue }
                compare(before.orEmpty(), after.orEmpty()).forEach { row ->
                    if (row.skipped > 0) out.append("...\n") else if (row.same) out.append("  ${row.new}\n") else { row.old?.let { out.append("- $it\n") }; row.new?.let { out.append("+ $it\n") } }
                }
            }
            out.toString().let { if (it.length > MAX_DIFF * 2) it.take(MAX_DIFF * 2) + "\n[Cut short.]" else it }
        }
    }

    /** Which of these files someone else changed on the way from [was] to [now]. */
    private fun clash(files: Map<String, RepoChange>, was: Map<String, GitHub.Blob>, now: Map<String, GitHub.Blob>) =
        files.filter { (path, change) -> was[path]?.id != now[path]?.id && now[path]?.id != change.bytes?.let(::blobId) }.keys

    /** Commits what's changed to this copy's branch on GitHub, and says what it did. */
    suspend fun push(message: String, typed: String?): String = with { copy, zip ->
        val waiting = copy.waiting
        copy.brings?.let { return@with pushMerge(copy, zip, message, it) }
        if (waiting.isEmpty()) return@with "There's nothing to push: no files changed since ${if (copy.branch.isEmpty()) "the copy was made" else "the last push to ${copy.branch}"}."
        val branch = branch(copy, typed)
        if (isMainBranch(branch, gitHub.main(repository, token))) throw ChatException("\"$branch\" is a main branch. Put the changes on a branch of their own, for a pull request.")
        val tip = gitHub.tip(repository, branch, token)
        if (copy.branch.isEmpty() && tip != null) throw ChatException("There's already a branch \"$branch\" on GitHub. Use another name. Or, to carry on with that one, use start_over with that branch and your changes kept.")
        if (copy.branch.isNotEmpty() && tip == null) throw ChatException("The branch \"$branch\" isn't on GitHub any more, so its pull request was probably merged or closed. Use start_over with your changes kept, then push them to a new branch.")
        val parent = tip ?: copy.head
        val was = gitHub.tree(repository, copy.head, token)
        val now = if (parent == copy.head) was else gitHub.tree(repository, parent, token)
        if (parent != copy.head) clash(waiting, was, now).ifEmpty { null }?.let { throw ChatException("Someone else changed these on the branch \"$branch\" too: ${it.joinToString()}. Nothing was pushed. Look at them there with read_github_file, then use start_over with the branch \"$branch\" and do your changes again.") }
        val files = withContext(Dispatchers.Default) { waiting.mapValues { (path, change) -> asStored(path, change, zip, was) } }
        val commit = gitHub.commit(repository, parent, message, files.filter { (path, file) -> file.content != null || path in now }.mapValues { (_, file) -> file.bytes?.let { (if (file.lf) it.withoutReturns() else it) to file.mode } }, token)
        gitHub.move(repository, branch, commit, new = tip == null, token)
        if (parent == copy.head) keep(copy.copy(head = commit, branch = branch, changes = copy.changes + files.mapValues { (_, c) -> c.copy(waits = false, pushed = true) }))
        else keep(RepoCopy(commit, branch = branch)).also { zip(commit) }
        "Pushed ${files.size} ${if (files.size == 1) "file" else "files"} to the branch $branch${if (tip == null) ", which is new" else ""}: https://github.com/$repository/commit/$commit"
    }

    /** The branch a push would go to. */
    fun branch(copy: RepoCopy?, typed: String?): String {
        val wanted = typed?.trim()?.ifEmpty { null }?.let(::branchNamed)
        if (!copy?.branch.isNullOrEmpty()) {
            if (wanted != null && wanted != copy!!.branch) throw ChatException("This copy belongs to the branch \"${copy.branch}\". To put something on another one, push this first and then use start_over.")
            return copy!!.branch
        }
        return wanted ?: "swarm/${digest(chatId).take(8)}"
    }

    /**
     * What goes to GitHub for a file that says [bytes] here. It can pack files
     * with other line endings than they're kept with, and even other words.
     */
    private fun asStored(path: String, change: RepoChange, zip: RepoZip, was: Map<String, GitHub.Blob>): RepoChange {
        val bytes = change.bytes
        if (bytes == null || change.lf || change.pushed) return change
        val there = was[path]?.id ?: return change
        val packed = zip.read(path) ?: throw ChatException("There's already a \"$path\" on GitHub, which it leaves out of copies. Use read_github_file and edit_github_file for that one, and take yours out of the copy.")
        return when (there) {
            blobId(packed) -> change
            blobId(packed.withoutReturns()) -> change.copy(lf = true)
            else -> throw ChatException("GitHub changes \"$path\" when it packs a copy, so pushing it from here could damage it. Use edit_github_file for that one, and put it back as it was here.")
        }
    }

    /** Commits what the two branches come to together, as what follows both. */
    private suspend fun pushMerge(copy: RepoCopy, zip: RepoZip, message: String, other: String): String {
        val waiting = copy.waiting
        waiting.filter { (_, change) -> change.bytes?.decodeToString()?.lines()?.let { lines -> lines.any { it.startsWith(OURS) } && lines.any { it.startsWith(THEIRS) } } == true }.keys.ifEmpty { null }
            ?.let { throw ChatException("These still have both versions of some lines in them, marked $OURS and $THEIRS: ${it.joinToString()}. Settle those first.") }
        if (gitHub.tip(repository, copy.branch, token) != copy.head) throw ChatException("Someone else pushed to ${copy.branch} meanwhile. Nothing was pushed. Use $START_OVER with that branch, then $UPDATE_BRANCH again.")
        val theirs = gitHub.tree(repository, other, token)
        val files = withContext(Dispatchers.Default) { waiting.mapValues { (path, change) -> asStored(path, change, zip, theirs) } }
        val commit = gitHub.commit(repository, copy.head, message, files.filter { (path, file) -> file.content != null || path in theirs }.mapValues { (_, file) -> file.bytes?.let { (if (file.lf) it.withoutReturns() else it) to file.mode } }, token, other)
        gitHub.move(repository, copy.branch, commit, new = false, token)
        keep(copy.copy(head = commit, brings = null, changes = copy.changes + files.mapValues { (_, c) -> c.copy(waits = false, pushed = true) }))
        return "Pushed to ${copy.branch}, with what was new on the other branch: https://github.com/$repository/commit/$commit"
    }

    /** Brings what's new on [typed], or else the main branch, into this copy's branch. What both changed is put together line by line. */
    suspend fun bringIn(typed: String?): String = with { copy, zip ->
        if (copy.branch.isEmpty()) throw ChatException("This copy isn't on a branch of its own yet. Use $START_OVER to have it follow the main branch, or to get the pull request's branch.")
        if (copy.brings != null) throw ChatException("That's under way already. Settle what clashes, then push.")
        if (copy.waiting.isNotEmpty()) throw ChatException("These aren't pushed yet: ${copy.waiting.keys.take(20).joinToString()}. Push them first.")
        val from = typed?.trim()?.ifEmpty { null }?.let(::branchNamed) ?: gitHub.main(repository, token)
        val other = gitHub.tip(repository, from, token) ?: throw ChatException("There's no branch \"$from\" in $repository.")
        if (gitHub.tip(repository, copy.branch, token) != copy.head) throw ChatException("Someone else pushed to ${copy.branch}. Use $START_OVER with that branch first.")
        val parted = gitHub.parted(repository, other, copy.head, token)
        if (parted == other) return@with "${copy.branch} already has everything that's on $from."
        val was = gitHub.tree(repository, parted, token)
        val ours = gitHub.tree(repository, copy.head, token)
        val theirs = gitHub.tree(repository, other, token)
        val old = zip(parted)
        val new = zip(other)
        val clashes = mutableListOf<String>()
        val files = HashMap<String, Pair<ByteArray, String>?>()
        withContext(Dispatchers.Default) {
            for (path in (was.keys + ours.keys).filter { was[it]?.run { id to mode } != ours[it]?.run { id to mode } }) {
                val mine = bytes(copy, zip, path)
                if (mine == null && path in ours) throw ChatException("GitHub leaves \"$path\" out of copies, so this can't be done from here.")
                val mode = mode(copy, zip, path) ?: PLAIN
                val there = theirs[path]
                if (there?.id == was[path]?.id || there?.id == ours[path]?.id) { files[path] = mine?.let { it to mode }; continue }
                val after = new.read(path)
                val text = if (mine == null || after == null || mode == LINK || 0.toByte() in mine || 0.toByte() in after) null
                else merged(old.read(path)?.decodeToString().orEmpty(), mine.decodeToString(), after.decodeToString(), copy.branch, from)
                when {
                    text == null && mine == null -> clashes += "$path: you deleted it, and it changed on $from. It's here as it is there"
                    text == null -> { files[path] = mine!! to mode; clashes += "$path: " + (if (after == null) "it was deleted on $from, and you changed it" else "both changed it, and it isn't text") + ". Yours is here" }
                    else -> { files[path] = text.first.encodeToByteArray() to mode; if (text.second > 0) clashes += "$path: ${text.second} ${if (text.second == 1) "place" else "places"} marked $OURS and $THEIRS" }
                }
            }
        }
        keep(RepoCopy(other, copy.head, copy.branch).with(new, files).copy(brings = other))
        "Your copy has what's new on $from now, not pushed yet. " + if (clashes.isEmpty()) "Nothing clashed. Test it, then push."
        else "These need you, as both branches changed them:\n${clashes.joinToString("\n") { "- $it" }}\nRead each, put in what both wanted, take the marks out, test it, then push."
    }

    /** Opens a pull request for what was pushed. */
    suspend fun openPull(title: String, body: String, draft: Boolean): String = with { copy, _ ->
        if (copy.waiting.isNotEmpty()) throw ChatException("These aren't pushed yet: ${copy.waiting.keys.take(20).joinToString()}. Use push_changes first.")
        if (copy.branch.isEmpty()) throw ChatException("Nothing was pushed yet, so there's nothing to open a pull request for.")
        gitHub.openPull(repository, copy.branch, gitHub.main(repository, token), title, body, draft, token)
    }

    /** A new copy, from [typed] or else the main branch as it is now. */
    suspend fun startOver(typed: String?, keeping: Boolean?): String = held.turn.withLock {
        val now = here()
        val waiting = now?.waiting.orEmpty()
        if (waiting.isNotEmpty() && keeping == null) throw ChatException("These changes aren't pushed yet: ${waiting.keys.take(20).joinToString()}. Say with \"changes\" whether to keep or discard them.")
        val main = gitHub.main(repository, token)
        val branch = typed?.trim()?.ifEmpty { null }?.let(::branchNamed) ?: main
        val tip = gitHub.tip(repository, branch, token) ?: throw ChatException("There's no branch \"$branch\" in $repository.")
        val kept = if (keeping == true) waiting else emptyMap()
        if (kept.isNotEmpty()) clash(kept, gitHub.tree(repository, now!!.head, token), gitHub.tree(repository, tip, token)).ifEmpty { null }?.let {
            throw ChatException("These were also changed on \"$branch\" since: ${it.joinToString()}. Nothing was done. Note down your changes to them, start over with the changes discarded, and make them again.")
        }
        val zip = zip(tip)
        keep(RepoCopy(tip, branch = if (isMainBranch(branch, main)) "" else branch).let { new -> if (kept.isEmpty()) new else new.with(zip, kept.mapValues { (_, c) -> c.bytes?.let { it to c.mode } }) })
        looked = true
        "This is a new copy of \"$branch\" as it is now." + if (kept.isNotEmpty()) " Your changes to ${kept.keys.take(20).joinToString()} are in it, not pushed yet." else ""
    }

    /** What's different from when it was as [was], for a folder somewhere else that had that. */
    class News(val copy: RepoCopy, /** All of it as it was downloaded, if that has to be there first. */ val whole: ByteArray?, /** With null for what's gone. */ val files: Map<String, Pair<ByteArray, String>?>) {
        val nothing get() = whole == null && files.isEmpty()
    }

    suspend fun since(was: RepoCopy?): News = with { copy, zip ->
        withContext(Dispatchers.Default) {
            val afresh = was?.base != copy.base
            val paths = if (afresh) copy.changes.keys else (was!!.changes.keys + copy.changes.keys).filter { path -> was.changes[path].let { it?.content to it?.mode } != copy.changes[path].let { it?.content to it?.mode } || (path in was.changes) != (path in copy.changes) }
            News(copy, zip.bytes.takeIf { afresh }, paths.associateWith { path -> bytes(copy, zip, path)?.let { it to (mode(copy, zip, path) ?: PLAIN) } })
        }
    }

    /** Takes in what was [made] in a folder that had it as [was]. What changed here meanwhile stays. Returns how that folder is then, and the paths that came. */
    suspend fun take(was: RepoCopy, made: Map<String, Pair<ByteArray, String>?>): Pair<RepoCopy, List<String>> = with { copy, zip ->
        if (copy.base != was.base) throw ChatException("The copy was started afresh meanwhile.")
        val fine = made.filterKeys { was.changes[it] == copy.changes[it] }
        keep(copy.with(zip, fine))
        was.with(zip, made) to fine.keys.toList()
    }

    /** Runs [command] on it in the sandbox, and keeps what that changed. */
    suspend fun run(command: String, sites: List<String>, seconds: Int, box: suspend (CodeJob) -> Ran): ToolResult = with { copy, zip ->
        val files = withContext(Dispatchers.Default) { mapOf("base.zip" to zip.bytes, "changes.zip" to packed(copy), "command.sh" to command.encodeToByteArray(), "before.py" to BEFORE.encodeToByteArray(), "after.py" to AFTER.encodeToByteArray()) }
        if (files.values.sumOf { it.size.toLong() } > MAX_SENT) throw ChatException("$repository is over ${MAX_SENT / 1024 / 1024} MB packed, which is more than the sandbox takes. You can still read and change its files. The checks on a pull request can test it.")
        val whole = (seconds + SPARE).coerceAtMost(if (sites.isEmpty()) 300 else 900)
        val ran = box(CodeJob("bash", "FOLDER='${short.replace(Regex("[^\\w.-]"), "_")}'\nSECONDS_LEFT=${whole - SPARE}\n$AROUND", whole, files, sites = sites))
        val (made, problem) = withContext(Dispatchers.Default) { ran.files.firstOrNull { it.first == CHANGED }?.second?.let { unpackedChanges(it, ::allowed) } } ?: (emptyMap<String, Pair<ByteArray, String>?>() to if (ran.exit == UNREADY) null else "What it changed was lost, as it didn't end by itself.")
        var lost = problem
        if (made.isNotEmpty()) try { keep(copy.with(zip, made)) } catch (e: ChatException) { lost = "What it changed wasn't kept. ${e.message}" }
        ToolResult(
            listOfNotNull(
                ran.output.trimEnd().ifEmpty { "[It printed nothing.]" },
                if (ran.late || ran.exit == 124) "[Stopped: it was still running after ${whole - SPARE} seconds.]" else if (ran.exit != 0) "[It ended with error code ${ran.exit}.]" else null,
                ran.refused.takeIf { it.isNotEmpty() }?.joinToString(prefix = "[It tried to reach sites it wasn't allowed: ", postfix = ". If it needs them, run it again with them in sites too.]") { visible(it).take(260) },
                made.takeIf { it.isNotEmpty() && lost == null }?.entries?.let { all -> "[It changed: " + all.take(40).joinToString { visible(it.key) + if (it.value == null) " (deleted)" else "" } + (if (all.size > 40) " and ${all.size - 40} more" else "") + ". Put back what shouldn't be pushed.]" },
                lost?.let { "[$it]" },
            ).joinToString("\n\n"),
            failed = ran.exit != 0 || ran.late,
        )
    }

    private fun packed(copy: RepoCopy): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip ->
            fun put(name: String, bytes: ByteArray) { zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry() }
            put("list.json", JsonObject(copy.changes.mapValues { (_, c) -> JsonPrimitive(c.mode.takeIf { c.content != null }.orEmpty()) }).toString().encodeToByteArray())
            copy.changes.forEach { (path, c) -> c.bytes?.let { put("files/$path", it) } }
        }
    }.toByteArray()

    private companion object {
        const val MAX_SEARCHED = 1024L * 1024
        /** As base64. */
        const val MAX_CHANGED = 32 * 1024 * 1024
        const val MAX_DIFF = 24_000
        /** Seconds for unpacking and packing. */
        const val SPARE = 30
        const val CHANGED = "swarm-changes.zip"
        const val UNREADY = 98

        /** Git is only there to tell what changed. The command can use it too, but there's no history and nowhere to push. */
        const val BEFORE = """import json, os, subprocess, sys, zipfile
folder = sys.argv[1]
if subprocess.run(["unzip", "-q", "base.zip", "-d", ".unpacked"], stdout=subprocess.DEVNULL).returncode > 1:
    sys.exit("The repository couldn't be unpacked.")
top, = os.listdir(".unpacked")
os.rename(".unpacked/" + top, folder)
with zipfile.ZipFile("changes.zip") as changes:
    for path, mode in json.loads(changes.read("list.json")).items():
        at = os.path.join(folder, path)
        if os.path.lexists(at) and (os.path.islink(at) or not os.path.isdir(at)):
            os.unlink(at)
            try:
                if not mode:
                    os.removedirs(os.path.dirname(at))
            except OSError:
                pass
        if not mode:
            continue
        os.makedirs(os.path.dirname(at) or ".", exist_ok=True)
        data = changes.read("files/" + path)
        if mode == "120000":
            os.symlink(data, at.encode())
            continue
        with open(at, "wb") as f:
            f.write(data)
        os.chmod(at, 0o755 if mode == "100755" else 0o644)
def git(*args):
    return subprocess.run(["git", "-C", folder, *args], check=True, stdout=subprocess.PIPE).stdout
git("init", "-q", "-b", "main")
for name, value in {"user.name": "Swarm", "user.email": "swarm@localhost", "core.autocrlf": "false", "core.safecrlf": "false", "gc.auto": "0", "advice.addEmbeddedRepo": "false"}.items():
    git("config", name, value)
git("add", "-A", "-f")
git("commit", "-q", "--allow-empty", "--no-verify", "-m", "Before")
with open(".before", "wb") as f:
    f.write(git("rev-parse", "HEAD").strip())
"""
        const val AFTER = """import json, os, subprocess, sys, zipfile
folder = sys.argv[1]
def tell(files, problem=None):
    with zipfile.ZipFile("swarm-changes.zip", "w", zipfile.ZIP_DEFLATED) as out:
        for path, mode in files.items():
            if mode:
                at = os.path.join(folder, path)
                data = os.readlink(at).encode() if mode == "120000" else open(at, "rb").read()
                out.writestr("files/" + path, data)
        out.writestr("list.json", json.dumps({"problem": problem} if problem else {"files": files}))
try:
    try:
        os.unlink(folder + "/.git/index.lock")
    except OSError:
        pass
    def git(*args):
        return subprocess.run(["git", "-C", folder, "-c", "core.hooksPath=/dev/null", "-c", "core.fsmonitor=false", *args], check=True, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL).stdout
    git("add", "-A")
    with open(".before") as f:
        parts = git("diff", "--cached", "--raw", "-z", "--no-renames", "--no-ext-diff", f.read()).decode("utf-8", "surrogateescape").split("\0")
    files, size = {}, 0
    for about, path in zip(parts[::2], parts[1::2]):
        mode = about.split(" ")[1]
        if mode == "160000" or not path.isprintable():
            continue
        files[path] = "" if mode == "000000" else mode
        if files[path]:
            size += os.lstat(os.path.join(folder, path)).st_size
    if len(files) > 3000 or size > 18 * 1024 * 1024:
        tell({}, "that was %d files, %d MB in all. Add what it builds to .gitignore, or build outside the folder." % (len(files), size >> 20))
    else:
        tell(files)
except Exception as e:
    tell({}, "%s: %s" % (type(e).__name__, e))
"""
        const val MAX_COUNTED = 300_000
        /** What isn't wanted back goes where the sandbox doesn't look for files that were made. */
        const val AROUND = """cd /work && python3 -I before.py "${'$'}FOLDER" || exit 98
(cd "${'$'}FOLDER" && timeout -k 5 "${'$'}SECONDS_LEFT" bash ../command.sh)
CODE=${'$'}?
python3 -I after.py "${'$'}FOLDER"
mv "${'$'}FOLDER" .done
exit ${'$'}CODE"""
    }
}

internal const val RUN_IN_REPOSITORY = "run_in_repository"
internal const val PUSH_CHANGES = "push_changes"
internal const val OPEN_PULL_REQUEST = "open_pull_request"
internal const val UPDATE_BRANCH = "bring_in_branch"
internal const val START_OVER = "start_over"

/** What a reply can do with the repositories of its project, beside what it can do with any folder. */
internal class RepoTools(private val gitHub: GitHub, private val token: String?, /** By the name each goes by. */ val copies: Map<String, Checkout>) {
    val mounts: List<Mount> = copies.map { (name, copy) -> Mount(name, "github.com/${copy.repository}", key(copy.repository), readOnly = false, copy) }

    /** What the model is told about them. */
    suspend fun about(runs: Boolean): String = "You have a copy of your own of this project's repositories. Work in them with your file tools, as in any folder:\n" +
        copies.entries.map { (name, copy) ->
            val now = copy.known()
            "- $name/: github.com/${copy.repository}" + when {
                now == null || (now.branch.isEmpty() && now.changes.isEmpty()) -> ", the main branch"
                else -> (if (now.branch.isEmpty()) ", from the main branch" else ", on your branch ${now.branch}") + if (now.waiting.isEmpty()) "" else ", ${now.waiting.size} changed and not pushed"
            }
        }.joinToString("\n") +
        "\nNobody else sees the copies. " + (if (runs) "Test with run_in_repository. " else "Nothing can run in them here, so the checks on the pull request are your only test. ") +
        (if (token == null) "GitHub isn't connected with a token, so you can only read what's public and can't push. If that's needed, the person adds GitHub in Settings, under Tools."
        else "When the work is done, use $PUSH_CHANGES, which puts it on a branch, and then $OPEN_PULL_REQUEST, unless the person wants something else. Once a pull request is merged or closed, use $START_OVER before new work.")

    private fun of(args: JsonObject): Checkout = args.text("repository").orEmpty().trim().trim('/').let { typed ->
        copies.entries.firstOrNull { (name, copy) -> name.equals(typed, ignoreCase = true) || copy.repository.equals(repositoryIn(typed), ignoreCase = true) }?.value
            ?: copies.values.singleOrNull()?.takeIf { typed.isEmpty() } ?: throw ChatException("Say which repository. They are: ${copies.keys.joinToString()}.")
    }
    private fun orNull(args: JsonObject) = try { of(args) } catch (_: ChatException) { null }

    /** [box] runs code, if anything does, and may reach sites if [online]. */
    fun tools(box: (suspend (CodeJob) -> Ran)?, online: Boolean, /** Stays between commands, so it's used instead of [box]. */ space: RepoSpace? = null): List<Tool> {
        val where = Triple(if (copies.size == 1) "repository?" else "repository", "string", "Which one: ${copies.keys.joinToString()}")
        val spots = Spots(mounts, true)
        fun tool(name: String, title: String, about: String, schema: JsonObject, asks: Boolean = false, doubt: (suspend (JsonObject, Boolean) -> Doubt?)? = null, known: (JsonObject) -> Boolean = { false }, covers: (JsonObject) -> String = { "" }, shown: (JsonObject) -> String? = { null }, publishes: suspend (JsonObject) -> String? = { null }, run: suspend (JsonObject) -> ToolResult) =
            Tool(name, title, about, schema, asks, extra = true, known = known, doubt = doubt, covers = covers, about = shown, publishes = publishes) { args -> try { run(args) } catch (e: ChatException) { ToolResult(e.message!!, failed = true) } }

        val remove = tool("remove_repository_file", "Delete a file in a repository", "Deletes a file or folder from your copy of a repository.", schema(Triple("path", "string", "Its path, starting with the repository's name"))) { args ->
            val spot = spots.of(args.text("path").orEmpty())
            val gone = (spot.mount.files as Checkout).remove(spot.path)
            ToolResult(if (gone == 1) "Deleted ${spot.shown}." else "Deleted ${spot.shown}, with $gone files.")
        }
        val changes = tool("repository_changes", "See what changed in a repository", "Shows what you changed in your copy of a repository and haven't pushed. Read it through before you push.", schema(where)) { args -> ToolResult(of(args).changes()) }
        /** What a command would reach besides what the project's workspaces may anyway. */
        fun more(args: JsonObject) = Sites.of(args).orEmpty() - space?.kit?.sites.orEmpty().toSet()
        fun sites(args: JsonObject): List<String> {
            val sites = Sites.of(args) ?: throw ChatException("\"sites\" has to be exact names, like registry.npmjs.org, or one of powershell, terraform, python, npm and github.")
            if (sites.isNotEmpty() && !online) throw ChatException("Code can't use the internet here. If it runs on the person's Honeycomb, its admin can turn that on there, under AI tools.")
            return sites
        }
        fun runs(name: String, title: String, about: String, schema: String, run: suspend (JsonObject) -> ToolResult) = tool(
            name, title, about, parse(schema) as JsonObject,
            // Names that don't make sense are turned down below, without bothering anyone.
            asks = online, known = { more(it).isEmpty() },
            doubt = { args, _ -> more(args).let { sites -> if (Sites.onlyPackages(sites, args.text("command").orEmpty())) null else Doubt(covers = sites, always = "Allow these sites in this chat") } },
            covers = { more(it).joinToString(" ") },
            shown = { args -> more(args).takeIf { it.isNotEmpty() }?.let { "This can reach ${it.joinToString()}. It can also send them what's in the copy of ${orNull(args)?.repository ?: "the repository"}${if (space?.kit?.secrets.isNullOrEmpty()) "" else ", and this project's secrets"}." } },
            run = run,
        )
        val whichOne = """"repository":{"type":"string","description":${JsonPrimitive(where.third)}},"""
        val needed = if (copies.size == 1) "" else "\"repository\","
        val inSpace = space?.let { it ->
            val names = it.kit.secrets.keys
            fun nameOf(copy: Checkout) = copies.entries.first { (_, one) -> one === copy }.key
            listOf(
                runs(
                    RUN_IN_REPOSITORY, "Run a command in a repository",
                    "Runs a bash command in the top folder of your copy of a repository, in this chat's own workspace on the server, and keeps the files it changes, except ignored ones. For building, tests and formatting. The workspace stays: what you installed or built is still there for the next command. There's Python, Node, PowerShell, Terraform, git and the usual Linux tools" +
                        it.kit.setup.chains.joinToString("") { chain -> ", ${chain.title}" } + ". You aren't root. The person sees what you run in the terminal beside the chat. For something that goes on running, use $START_APP. " +
                        (if (names.isEmpty()) "" else "These secrets are in its environment: ${names.joinToString()}. You aren't shown what they are. ") +
                        (if (!online) "There's no internet." else if (it.kit.sites.isEmpty()) "Without sites there's no internet." else "It can always reach ${it.kit.sites.joinToString()}. Name others in sites."),
                    """{"type":"object","properties":{${if (online) Sites.SCHEMA else ""}$whichOne
"command":{"type":"string","description":"One or more lines of bash, like npm ci && npm test"},
"seconds":{"type":"integer","description":"How long it may take, up to 1800. 600 unless you say."}},"required":[$needed"command"]}""",
                ) { args ->
                    val command = args.text("command")?.takeIf { it.isNotBlank() } ?: throw ChatException("There was no command to run.")
                    it.run(nameOf(of(args)), command, sites(args), args.text("seconds")?.toDoubleOrNull()?.toInt()?.coerceIn(1, 1800) ?: 600)
                },
                runs(
                    START_APP, "Start the app",
                    "Starts something that goes on running in the workspace, like a development server, and waits until it answers. Changes you make to files reach it at once." + (if (it.previews) " Then look at it with $OPEN at http://localhost:PORT, click through it as a person would, and fix what's wrong before you say it works. The person can watch, and open it themselves." else "") + " One that's on the same port is stopped first.",
                    """{"type":"object","properties":{${if (online) Sites.SCHEMA else ""}$whichOne
"command":{"type":"string","description":"Like npm run dev -- --port 5173"},
"port":{"type":"integer","description":"The port it listens on, from 1024"}},"required":[$needed"command","port"]}""",
                ) { args ->
                    val command = args.text("command")?.takeIf { it.isNotBlank() } ?: throw ChatException("There was no command to run.")
                    it.startApp(nameOf(of(args)), command, args.text("port")?.toDoubleOrNull()?.toInt() ?: throw ChatException("Say in \"port\" where it listens."), sites(args))
                },
                tool(CHECK_APP, "Check on the app", "Shows what an app you started has printed and whether it still runs, or stops it.", schema(Triple("port?", "integer", "Which one, if there are several"), Triple("stop?", "boolean", "true to stop it"))) { args ->
                    it.checkApp(args.text("port")?.toDoubleOrNull()?.toInt(), args.text("stop") == "true")
                },
            )
        }
        val run = box?.takeIf { space == null }?.let {
            tool(
                RUN_IN_REPOSITORY, "Run a command in a repository",
                "Runs a bash command in the top folder of your copy of a repository, in a sandbox, and keeps the files it changes, except ignored ones. For building, tests and formatting. There's Python, Node, PowerShell, Terraform, git and the usual Linux tools. Each run starts afresh, so install dependencies in the same command. " +
                    if (online) "Without sites there's no internet, and programs inside the folder only start through their interpreter, like \"bash build.sh\"." else "There's no internet, and programs inside the folder only start through their interpreter, like \"bash build.sh\".",
                parse("""{"type":"object","properties":{${if (online) Sites.SCHEMA else ""}
"repository":{"type":"string","description":${JsonPrimitive(where.third)}},
"command":{"type":"string","description":"One or more lines of bash, like npm ci && npm test"},
"seconds":{"type":"integer","description":"How long it may take, up to ${if (online) "270, or 870 with sites. 240 unless you say, or 600 with sites" else "270. 240 unless you say"}."}},"required":[${if (copies.size == 1) "" else "\"repository\","}"command"]}""") as JsonObject,
                // Names that don't make sense are turned down below, without bothering anyone.
                asks = online, known = { Sites.of(it).isNullOrEmpty() },
                doubt = { args, _ -> Sites.of(args).orEmpty().let { sites -> if (Sites.onlyPackages(sites, args.text("command").orEmpty())) null else Doubt(covers = sites, always = "Allow these sites in this chat") } },
                covers = { Sites.of(it).orEmpty().joinToString(" ") },
                shown = { args -> Sites.of(args)?.takeIf { it.isNotEmpty() }?.let { "This can reach ${it.joinToString()}. It can also send them what's in the copy of ${orNull(args)?.repository ?: "the repository"}." } },
            ) { args ->
                val command = args.text("command")?.takeIf { it.isNotBlank() } ?: throw ChatException("There was no command to run.")
                val sites = Sites.of(args) ?: throw ChatException("\"sites\" has to be exact names, like registry.npmjs.org, or one of powershell, terraform, python, npm and github.")
                if (sites.isNotEmpty() && !online) throw ChatException("Code can't use the internet here. If it runs on the person's Honeycomb, its admin can turn that on there, under AI tools.")
                of(args).run(command, sites, args.text("seconds")?.toDoubleOrNull()?.toInt()?.coerceIn(1, if (sites.isEmpty()) 270 else 870) ?: if (sites.isEmpty()) 240 else 600, it)
            }
        }
        val again = tool(
            START_OVER, "Start a repository afresh", "Replaces your copy of a repository with a new one of the main branch as it is now, or of another branch to carry on with that one.",
            schema(where, Triple("branch?", "string", "An existing branch to carry on with. The main one unless set"), Triple("changes?", "string", "keep or discard: what to do with changes you haven't pushed")),
        ) { args -> ToolResult(of(args).startOver(args.text("branch"), when (args.text("changes")?.trim()?.lowercase()) { "keep" -> true; "discard" -> false; else -> null })) }
        val some = listOfNotNull(remove, changes, run, again) + inSpace.orEmpty()
        if (token == null) return some
        return some + tool(
            UPDATE_BRANCH, "Bring in the main branch", "Merges what's new on the main branch, or another one, into your pushed branch, in your copy. Use it when a pull request has conflicts. Push afterwards.",
            schema(where, Triple("from?", "string", "Another branch than the main one")),
        ) { args -> ToolResult(of(args).bringIn(args.text("from"))) } + tool(
            PUSH_CHANGES, "Push to GitHub", "Commits everything you changed in your copy of a repository and pushes it to its own branch on GitHub, never the main one.",
            schema(where, Triple("message", "string", "The commit message: what this changes, and why if that isn't plain"), Triple("branch?", "string", "For the first push: a name for the new branch, like fix-login")),
            publishes = { args -> orNull(args)?.let { copy -> GitHubCare.open(copy.repository) { gitHub.look(it, token) } } },
            asks = true, covers = { args -> orNull(args)?.let { copy -> "${copy.repository.lowercase()} ${try { copy.branch(copy.last, args.text("branch")) } catch (_: ChatException) { "" }}" }.orEmpty() },
            shown = { args -> orNull(args)?.let { copy -> "${copy.repository}: ${copy.last?.waiting?.keys.orEmpty().let { all -> all.take(12).joinToString { visible(it) } + if (all.size > 12) " and ${all.size - 12} more" else "" }}" } },
            doubt = { args, _ ->
                val copy = orNull(args)
                val now = copy?.known()
                val branch = try { copy?.branch(now, args.text("branch")) } catch (_: ChatException) { null }
                // What makes no sense is turned down without bothering anyone.
                if (copy == null || branch == null || now == null || now.waiting.isEmpty()) null else GitHubCare.write(copy.repository, branch, now.waiting.keys.toList()) { gitHub.look(it, token) }
            },
        ) { args -> ToolResult(of(args).push(args.text("message")?.trim()?.ifEmpty { null } ?: throw ChatException("Say in \"message\" what this changes."), args.text("branch"))) } + tool(
            OPEN_PULL_REQUEST, "Open a pull request", "Opens a pull request on GitHub for the branch you pushed, into the main one. Later pushes to the branch show up in it by themselves.",
            schema(where, Triple("title", "string", "What it changes, in one line"), Triple("body", "string", "What changes, why, and how it was tested, in Markdown"), Triple("draft?", "boolean", "true if it isn't finished or tested")),
            publishes = { args -> orNull(args)?.let { copy -> GitHubCare.open(copy.repository) { gitHub.look(it, token) } } },
            asks = true, covers = { orNull(it)?.repository?.lowercase().orEmpty() },
            doubt = { args, _ -> orNull(args)?.let { if (gitHub.look(it.repository, token)?.pushes == true) null else Doubt("Swarm couldn't see that ${it.repository} is a repository you can push to.") } },
        ) { args -> ToolResult(of(args).openPull(args.text("title")?.trim()?.ifEmpty { null } ?: throw ChatException("Give it a title."), args.text("body").orEmpty(), args.text("draft") == "true")) }
    }
}

private const val MAX_BACK = 24 * 1024 * 1024
private const val TOO_MUCH = "It changed more than 24 MB of files, so none of that was kept. Add what it builds to .gitignore, or build outside the folder."

/** What came back from the sandbox, where the code could have written anything. */
internal fun unpackedChanges(bytes: ByteArray, allowed: (String) -> String): Pair<Map<String, Pair<ByteArray, String>?>, String?> {
    var list: JsonObject? = null
    val contents = HashMap<String, ByteArray>()
    var room = MAX_BACK
    try {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val out = ByteArrayOutputStream()
                val part = ByteArray(65_536)
                while (true) { val n = zip.read(part); if (n < 0) break; room -= n; if (room < 0) return emptyMap<String, Pair<ByteArray, String>?>() to TOO_MUCH; out.write(part, 0, n) }
                if (entry.name == "list.json") list = parse(out.toByteArray().decodeToString()) as? JsonObject else contents[entry.name.removePrefix("files/")] = out.toByteArray()
            }
        }
    } catch (_: ZipException) { }
    val said = list ?: return emptyMap<String, Pair<ByteArray, String>?>() to "What it changed couldn't be read, so it wasn't kept."
    said.text("problem")?.let { return emptyMap<String, Pair<ByteArray, String>?>() to "What it changed wasn't kept: ${visible(it).take(300)}" }
    return (said["files"] as? JsonObject).orEmpty().mapNotNull { (path, mode) ->
        val at = try { allowed(path) } catch (_: ChatException) { return@mapNotNull null }
        val kind = (mode as? JsonPrimitive)?.content.orEmpty()
        if (kind.isEmpty()) at to null else contents[path]?.let { at to (it to if (kind == LINK || kind == PROGRAM) kind else PLAIN) }
    }.toMap() to null
}
