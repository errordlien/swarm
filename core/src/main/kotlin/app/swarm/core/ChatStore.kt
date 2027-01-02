package app.swarm.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** Keeps API keys. */
interface SecretStore {
    /** Null when nothing is saved. Throws when something is, but can't be read. */
    fun read(): String?
    fun write(text: String)
}

/** Keeps API keys in [file], encrypted by the device: Android Keystore, or Windows' own DPAPI. */
abstract class EncryptedFile(private val file: File) : SecretStore {
    private var unreadable = false

    protected abstract fun encrypt(plain: ByteArray): ByteArray
    protected abstract fun decrypt(sealed: ByteArray): ByteArray

    override fun read(): String? {
        if (!file.isFile) return null
        unreadable = true
        return decrypt(file.readBytes()).decodeToString().also { unreadable = false }
    }

    override fun write(text: String) {
        val sealed = encrypt(text.encodeToByteArray())
        // It may only have been locked for a moment, so don't throw the old keys away.
        if (unreadable && file.isFile) replace(file, File(file.path + ".unreadable"))
        unreadable = false
        replaceContents(file, sealed)
    }
}

/** Windows won't swap a file that something else has open, like a virus scanner. That's soon over, so try for a second. */
private fun replace(from: File, to: File) {
    repeat(20) {
        try {
            return move(from, to)
        } catch (e: FileSystemException) {
            Thread.sleep(50)
        }
    }
    move(from, to)
}

private fun move(from: File, to: File) {
    Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
}

/** Writes beside the file and swaps it in, so a crash can't leave half of it. */
private fun replaceContents(file: File, bytes: ByteArray) {
    val temp = File(file.path + ".tmp")
    temp.outputStream().use { it.write(bytes); it.fd.sync() }
    replace(temp, file)
}

/**
 * Chats, settings and attached files, each a file in one folder. They're
 * encrypted if there's somewhere to keep the key, see [DiskLock]. Files from
 * before that are still read, and [lockOld] encrypts them.
 * With [hidesNames] the names of attached files don't say which files they are
 * either, for a disk that others can get at.
 */
class ChatStore(private val dir: File, keys: ((String) -> SecretStore)? = null, private val hidesNames: Boolean = false) {
    private val chats = File(dir, "chats").apply { mkdirs() }
    private val files = File(dir, "files").apply { mkdirs() }
    /** Texts of projects' documents, in `<project>/docs/<SHA-256>.md`. What they're called is in the settings, as a name here would be there for anyone to read. */
    private val projects = File(dir, "projects")
    /** Which project's document the file with this id is, if it is one. */
    @Volatile internal var docOf: (String) -> String? = { null }
    /** What chats have of the repositories in their projects. See [Checkouts]. */
    private val repos = File(dir, "repos")
    /** For what the Matrix library keeps. */
    internal val matrix = File(dir, "matrix")
    private val settingsFile = File(dir, "settings.json")
    private val vaultFile = File(dir, "server.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    // Not until it's needed: getting to the key takes a moment.
    private val lock: DiskLock? by lazy { keys?.let(::DiskLock) }

    /** How many files couldn't be read since this opened. */
    var unreadable = 0
        private set

    /** This device should encrypt what's kept here, but can't. */
    val exposed: Boolean get() = lock?.works == false

    fun loadSettings(): Settings {
        comeBack(settingsFile, Settings.serializer())
        return read(settingsFile, Settings.serializer()) ?: Settings()
    }

    fun saveSettings(settings: Settings) = save(settingsFile, json.encodeToString(settings).encodeToByteArray())

    fun loadChats(): List<Conversation> {
        chats.listFiles { f -> f.name.endsWith(".json$ASIDE") }.orEmpty().forEach { comeBack(File(it.path.removeSuffix(ASIDE)), Conversation.serializer()) }
        return chats.listFiles { f -> f.name.endsWith(".json") }.orEmpty()
            .mapNotNull { read(it, Conversation.serializer()) }
            .map { chat ->
                chat.copy(messages = chat.messages.map {
                    // A linked device carries on without us, so there may be more to collect.
                    if (it.state == MessageState.STREAMING && it.model?.device == null) it.stopped(CLOSED) else it
                })
            }
    }

    fun saveChat(chat: Conversation) = save(File(chats, "${chat.id}.json"), json.encodeToString(chat).encodeToByteArray())

    @Synchronized
    fun deleteChat(id: String) {
        Files.deleteIfExists(File(chats, "$id.json").toPath())
    }

    @Synchronized
    fun addFile(name: String, mime: String, bytes: ByteArray, kind: AttachmentKind): Attachment {
        val id = hash(bytes)
        if (!hasFile(id)) save(placeFor(id), bytes)
        return Attachment(id, name, mime, bytes.size.toLong(), kind)
    }

    /** Keeps a file that came from elsewhere. False if it isn't the one [id] stands for. */
    @Synchronized
    fun putFile(id: String, bytes: ByteArray): Boolean {
        if (hash(bytes) != id) return false
        if (!hasFile(id)) save(placeFor(id), bytes)
        return true
    }

    /** Keeps the text of a document, and returns its id. */
    @Synchronized
    internal fun addDoc(projectId: String, bytes: ByteArray): String {
        val id = hash(bytes)
        if (!hasFile(id)) save(docFile(projectId, id), bytes)
        return id
    }

    /** Every name the file with [id] can have, the one for a new file first. */
    private fun names(id: String): List<String> = (if (hidesNames) lock?.names(id).orEmpty().asReversed() else emptyList()) + id
    private fun docFile(projectId: String, id: String) = File(projects, "${plainId(projectId)}/docs/${names(id).first()}$DOC")
    private fun placeFor(id: String) = docOf(id)?.let { docFile(it, id) } ?: File(files, names(id).first())
    private fun docFolders(): List<File> = projects.listFiles().orEmpty().map { File(it, "docs") }
    private fun docFiles(): List<File> = docFolders().flatMap { it.listFiles().orEmpty().toList() }
    private fun fileFor(id: String): File? = if (!HASH.matches(id)) null else {
        val names = names(id)
        names.map { File(files, it) }.firstOrNull { it.isFile } ?: docFolders().flatMap { folder -> names.map { File(folder, it + DOC) } }.firstOrNull { it.isFile }
    }
    private fun inFiles(file: File) = file.parentFile == files || file.parentFile.name == "docs"

    @Synchronized
    internal fun loadVault(): VaultMemory = runCatching { json.decodeFromString(VaultMemory.serializer(), bytes(vaultFile)!!.decodeToString()) }.getOrElse { VaultMemory() }

    internal fun saveVault(memory: VaultMemory) = save(vaultFile, json.encodeToString(VaultMemory.serializer(), memory).encodeToByteArray())

    fun hasFile(id: String): Boolean = fileFor(id)?.let { !isShut(it) } ?: false

    /** Null when the file is gone, or its key is. */
    // Windows can't swap a file that's being read, so this waits for [lockOld].
    @Synchronized
    fun readFile(id: String): ByteArray? = fileFor(id)?.let(::bytes)

    /** Deletes attached files that no chat uses any more, unless a chat that's been set aside might. */
    @Synchronized
    fun pruneFiles(chosen: Set<String>) {
        if (unreadable > 0 || (dir.listFiles().orEmpty().toList() + chats.listFiles().orEmpty()).any { ASIDE in it.name && it.name != "keys.bin$ASIDE" }) return
        val used = if (hidesNames) chosen.flatMapTo(HashSet(), ::names) else chosen
        files.listFiles().orEmpty().filter { it.name !in used }.forEach { it.delete() }
        docFiles().filter { it.name.removeSuffix(DOC) !in used }.forEach { it.delete() }
        // Only goes if it's empty.
        docFolders().forEach { if (it.delete()) it.parentFile.delete() }
    }

    /** Where something about a repository goes. Its name says neither which one nor whose chat. */
    private fun repoFile(chatId: String, name: String) = File(repos, "${part("chat $chatId")}-${part("repository $name")}")
    private fun part(of: String) = (if (hidesNames) lock?.names(digest(of))?.lastOrNull() else null) ?: digest(of).take(40)

    /** Keeps a chat's copy of a repository, or with no chat, a download that any of them can use. */
    internal fun saveRepo(chatId: String, name: String, bytes: ByteArray) = save(repoFile(chatId, name), bytes)

    @Synchronized
    internal fun loadRepo(chatId: String, name: String): ByteArray? = repoFile(chatId, name).takeIf { it.isFile }?.let { it.setLastModified(System.currentTimeMillis()); bytes(it) }

    @Synchronized
    internal fun dropRepo(chatId: String, name: String) { repoFile(chatId, name).delete() }

    @Synchronized
    internal fun dropRepos(chatId: String) { val start = part("chat $chatId") + "-"; repos.listFiles().orEmpty().filter { it.name.startsWith(start) }.forEach { it.delete() } }

    /** Deletes copies for chats that aren't in [chats] and weren't used since [copies], and downloads not used since [downloads]. */
    @Synchronized
    internal fun pruneRepos(chats: Set<String>, copies: Long, downloads: Long) {
        val all = repos.listFiles().orEmpty().ifEmpty { return }
        val known = chats.mapTo(HashSet()) { part("chat $it") }
        val shared = part("chat ")
        all.forEach { file -> file.name.substringBefore('-').let { if (it !in known && file.lastModified() < (if (it == shared) downloads else copies)) file.delete() } }
    }

    /** Encrypts what was saved before Swarm did that. Can be cut short at any point, and carries on the next time. */
    fun lockOld() {
        val lock = lock?.takeIf { it.works } ?: return
        // The folder can hold things that aren't this class's, like the keys.
        val here = dir.listFiles().orEmpty().filter { it.name.startsWith(settingsFile.name) || it.name.startsWith(vaultFile.name) }
        for (file in here + chats.listFiles().orEmpty() + files.listFiles().orEmpty() + docFiles()) synchronized(this) {
            runCatching {
                // Left by a crash halfway through saving. The file it was for is still there.
                if (file.name.endsWith(".tmp")) { file.delete(); return@runCatching }
                if (!file.isFile) return@runCatching
                if (hidesNames && inFiles(file) && HASH.matches(file.name.removeSuffix(DOC))) return@runCatching hideName(file, lock)
                if (DiskLock.isClosed(DiskLock.head(file))) return@runCatching
                val plain = file.readBytes()
                val closed = lock.close(label(file), plain)
                if (lock.open(label(file), closed).contentEquals(plain)) replaceContents(file, closed)
            }
        }
    }

    private fun hideName(file: File, lock: DiskLock) {
        val plain = bytes(file) ?: return
        val there = hidden(file, file, plain)
        val closed = lock.close(label(there), plain)
        if (!lock.open(label(there), closed).contentEquals(plain)) return
        replaceContents(there, closed)
        file.delete()
    }

    /** Where [file] of some store goes in this one, as [target] or beside it under a name that tells nothing. */
    private fun hidden(file: File, target: File, plain: ByteArray?): File =
        if (!hidesNames || plain == null || !inFiles(target)) target
        else File(target.parentFile, names(hash(plain)).first() + if (file.name.endsWith(DOC)) DOC else "")

    /** What a file is called when it's encrypted. The same after it's been set aside. */
    private fun label(file: File) = file.parentFile.relativeTo(dir).invariantSeparatorsPath.let { if (it.isEmpty()) "" else "$it/" } + file.name.substringBefore(ASIDE)

    private fun isShut(file: File): Boolean = runCatching { DiskLock.head(file) }.getOrNull()?.let { lock?.isShut(it) ?: DiskLock.isClosed(it) } ?: false

    /** Null if it can't be decrypted. */
    private fun bytes(file: File): ByteArray? = file.readBytes().let { if (DiskLock.isClosed(it)) lock?.open(label(file), it) else it }

    @Synchronized
    private fun save(file: File, plain: ByteArray) {
        // It may open again one day. An attached file is the same thing either way.
        if (!inFiles(file) && file.isFile && isShut(file)) setAside(file)
        file.parentFile.mkdirs()
        replaceContents(file, lock?.close(label(file), plain) ?: plain)
    }

    private fun setAside(file: File) {
        val free = generateSequence(1) { it + 1 }.map { File(file.path + ASIDE + if (it == 1) "" else "-$it") }.first { !it.exists() }
        replace(file, free)
    }

    /** Puts [file] back if it was set aside, by an older Swarm or for want of its key, and can be read now. */
    @Synchronized
    private fun comeBack(file: File, serializer: KSerializer<*>) {
        val aside = File(file.path + ASIDE)
        // What's really damaged stays where it is, or the person would hear about it at every start.
        if (!file.exists() && aside.isFile) runCatching {
            json.decodeFromString(serializer, bytes(aside)!!.decodeToString())
            replace(aside, file)
        }
    }

    @Synchronized
    private fun <T> read(file: File, serializer: KSerializer<T>): T? {
        if (!file.isFile) return null
        if (isShut(file)) {
            // Left where it is, in case the key comes back.
            unreadable++
            return null
        }
        return runCatching { json.decodeFromString(serializer, bytes(file)!!.decodeToString()) }.getOrElse {
            unreadable++
            // Never overwrite something we couldn't read: put it aside. If even that
            // fails, another program is holding it, and it'll be there next time.
            runCatching { setAside(file) }
            null
        }
    }

    companion object {
        private const val ASIDE = ".unreadable"
        private const val DOC = ".md"
        private val HASH = Regex("[0-9a-f]{64}")

        /** Copies everything a store keeps in [from] to [to], where it's encrypted with new keys that [new] keeps. */
        fun copy(from: File, to: File, old: (String) -> SecretStore, new: (String) -> SecretStore, hidesNames: Boolean = false) {
            val here = ChatStore(from, old)
            val there = ChatStore(to, new, hidesNames)
            check(there.lock?.works == true) { "There's nowhere to keep the new keys." }
            val top = from.listFiles().orEmpty().filter { it.name.startsWith(here.settingsFile.name) || it.name.startsWith(here.vaultFile.name) }
            for (file in top + here.chats.listFiles().orEmpty() + here.files.listFiles().orEmpty() + here.docFiles()) {
                if (!file.isFile || file.name.endsWith(".tmp")) continue
                // What can't be opened any more stays as it is.
                val plain = here.bytes(file)
                val target = there.hidden(file, File(to, file.relativeTo(from).path), plain)
                target.parentFile.mkdirs()
                replaceContents(target, if (plain == null) file.readBytes() else there.lock!!.close(there.label(target), plain))
            }
        }

        private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
