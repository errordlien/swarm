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

/** Chats, settings and attached files, as plain files in one folder. */
class ChatStore(private val dir: File) {
    private val chats = File(dir, "chats").apply { mkdirs() }
    private val files = File(dir, "files").apply { mkdirs() }
    /** For what the Matrix library keeps. */
    internal val matrix = File(dir, "matrix")
    private val settingsFile = File(dir, "settings.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    /** How many files couldn't be read since this opened. */
    var unreadable = 0
        private set

    fun loadSettings(): Settings = read(settingsFile, Settings.serializer()) ?: Settings()

    fun saveSettings(settings: Settings) = replaceContents(settingsFile, json.encodeToString(settings).encodeToByteArray())

    fun loadChats(): List<Conversation> = chats.listFiles { f -> f.name.endsWith(".json") }.orEmpty()
        .mapNotNull { read(it, Conversation.serializer()) }
        .map { chat ->
            chat.copy(messages = chat.messages.map {
                // A linked device carries on without us, so there may be more to collect.
                if (it.state == MessageState.STREAMING && it.model?.device == null) it.stopped("Swarm closed before this finished.") else it
            })
        }

    fun saveChat(chat: Conversation) = replaceContents(File(chats, "${chat.id}.json"), json.encodeToString(chat).encodeToByteArray())

    fun deleteChat(id: String) {
        Files.deleteIfExists(File(chats, "$id.json").toPath())
    }

    @Synchronized
    fun addFile(name: String, mime: String, bytes: ByteArray, kind: AttachmentKind): Attachment {
        val id = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val file = File(files, id)
        if (!file.exists()) replaceContents(file, bytes)
        return Attachment(id, name, mime, bytes.size.toLong(), kind)
    }

    /** Keeps a file that came from elsewhere. False if it isn't the one [id] stands for. */
    @Synchronized
    fun putFile(id: String, bytes: ByteArray): Boolean {
        if (MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) } != id) return false
        if (!hasFile(id)) replaceContents(File(files, id), bytes)
        return true
    }

    internal fun loadVault(): VaultMemory = runCatching { json.decodeFromString(VaultMemory.serializer(), File(dir, "server.json").readText()) }.getOrElse { VaultMemory() }

    internal fun saveVault(memory: VaultMemory) = replaceContents(File(dir, "server.json"), json.encodeToString(VaultMemory.serializer(), memory).encodeToByteArray())

    fun hasFile(id: String): Boolean = HASH.matches(id) && File(files, id).isFile

    /** Null when the file is gone. */
    fun readFile(id: String): ByteArray? = File(files, id).takeIf { HASH.matches(id) && it.isFile }?.readBytes()

    /** Deletes attached files that no chat uses any more, unless a chat that's been set aside might. */
    fun pruneFiles(used: Set<String>) {
        if (unreadable > 0 || File(settingsFile.path + ".unreadable").exists() || chats.listFiles().orEmpty().any { it.name.endsWith(".unreadable") }) return
        files.listFiles().orEmpty().filter { it.name !in used }.forEach { it.delete() }
    }

    private fun <T> read(file: File, serializer: KSerializer<T>): T? {
        if (!file.isFile) return null
        return runCatching { json.decodeFromString(serializer, file.readText()) }.getOrElse {
            unreadable++
            // Never overwrite something we couldn't read: put it aside. If even that
            // fails, another program is holding it, and it'll be there next time.
            runCatching { replace(file, File(file.path + ".unreadable")) }
            null
        }
    }

    private companion object {
        val HASH = Regex("[0-9a-f]{64}")
    }
}
