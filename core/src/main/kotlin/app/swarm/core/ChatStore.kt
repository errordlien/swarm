package app.swarm.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** Keeps API keys, encrypted by the device: Android Keystore, or Windows' own DPAPI. */
interface SecretStore {
    fun read(): String?
    fun write(text: String)
}

/** Chats, settings and attached files, as plain files in one folder. */
class ChatStore(private val dir: File) {
    private val chats = File(dir, "chats").apply { mkdirs() }
    private val files = File(dir, "files").apply { mkdirs() }
    private val settingsFile = File(dir, "settings.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    fun loadSettings(): Settings = read(settingsFile, Settings.serializer()) ?: Settings()

    fun saveSettings(settings: Settings) = write(settingsFile, json.encodeToString(settings).encodeToByteArray())

    fun loadChats(): List<Conversation> = chats.listFiles { f -> f.name.endsWith(".json") }.orEmpty()
        .mapNotNull { read(it, Conversation.serializer()) }
        .map { chat ->
            chat.copy(messages = chat.messages.map {
                if (it.state == MessageState.STREAMING) it.copy(state = MessageState.STOPPED, notice = "Swarm closed before this finished.") else it
            })
        }

    fun saveChat(chat: Conversation) = write(File(chats, "${chat.id}.json"), json.encodeToString(chat).encodeToByteArray())

    fun deleteChat(id: String) {
        File(chats, "$id.json").delete()
    }

    fun addFile(name: String, mime: String, bytes: ByteArray, kind: AttachmentKind): Attachment {
        val id = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val file = File(files, id)
        if (!file.exists()) write(file, bytes)
        return Attachment(id, name, mime, bytes.size.toLong(), kind)
    }

    /** Null when the file is gone. */
    fun readFile(id: String): ByteArray? = File(files, id).takeIf { HASH.matches(id) && it.isFile }?.readBytes()

    /** Deletes attached files that no chat uses any more. */
    fun pruneFiles(used: Set<String>) {
        files.listFiles().orEmpty().filter { it.name !in used }.forEach { it.delete() }
    }

    private fun <T> read(file: File, serializer: KSerializer<T>): T? {
        if (!file.isFile) return null
        return runCatching { json.decodeFromString(serializer, file.readText()) }.getOrElse {
            // Never overwrite something we couldn't read: put it aside instead.
            Files.move(file.toPath(), File(file.path + ".unreadable").toPath(), StandardCopyOption.REPLACE_EXISTING)
            null
        }
    }

    /** Writes beside the file and swaps it in, so a crash can't leave half a chat. */
    private fun write(file: File, bytes: ByteArray) {
        val temp = File(file.path + ".tmp")
        temp.outputStream().use { it.write(bytes); it.fd.sync() }
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private companion object {
        val HASH = Regex("[0-9a-f]{64}")
    }
}
