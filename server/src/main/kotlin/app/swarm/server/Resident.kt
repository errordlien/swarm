package app.swarm.server

import app.swarm.core.ChatException
import app.swarm.core.ChatStore
import app.swarm.core.newId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.Serializable
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import javax.crypto.AEADBadTagException

/** Something that opens the person's assistant: their Matrix account, a browser of theirs, their recovery code, or what Honeycomb holds on to. */
@Serializable
data class Opener(val id: String, val name: String, val added: Long, /** The folder's key, locked with a secret that's only there. */ val key: String)

/** What can be known about someone while their assistant is locked. Nothing in it opens anything. */
@Serializable
data class Door(
    /** Whether the key is one of its own, not made from the server's. It opens this. */
    val check: String? = null,
    /** The folder's key, locked with the server's own. Nobody gets that any more, but some had it. */
    val server: String? = null,
    val openers: List<Opener> = emptyList(),
    /** Whether Honeycomb may hold on to what opens it, so a restart goes by without them. */
    val alone: Boolean = true,
    /** Their chat, to tell them there that they're needed. Synapse knows it too. */
    val room: String? = null,
)

/** Their assistant waits for them to unlock it. */
class LockedException : IllegalStateException("The assistant is locked.")

/**
 * One person on this server, whose assistant may be locked.
 *
 * Everything saved for them is encrypted with one key. At first that's made from
 * the server's own. Once one of their apps has shown up with their Matrix
 * account, or they ask for it on the page, it's a new one that's only in memory
 * here. After a start something has to bring what opens it: Honeycomb, which has
 * that in memory or behind the server's TPM, or an app or browser of theirs.
 */
class Resident(val userId: String, private val dir: File, private val config: Config, private val make: (File, Sealed, (String?) -> Unit) -> Assistant) {
    private val own = personKey(config.key, userId)
    @Volatile private var door: Door
    @Volatile private var key: ByteArray? = null

    /** Null while it's locked. */
    val open = MutableStateFlow<Assistant?>(null)
    /** It's only closed for a moment, to get a new key. */
    @Volatile var changing = false
        private set
    /** Whether someone with the server's files and settings could open it. */
    val keptHere: Boolean get() = door.check == null || door.server != null
    val openers: List<Opener> get() = door.openers
    val alone: Boolean get() = door.alone
    /** What Honeycomb has for it, if that's known to open it. */
    @Volatile private var held: String? = null
    /** What the person's account was last seen to open it with. */
    @Volatile private var account: String? = null

    init {
        val saved = File(dir, DOOR).takeIf { it.isFile }?.readText()?.let { json.decodeFromString(Door.serializer(), it) }
        door = saved ?: Door()
        val here = when { door.check == null -> own; else -> door.server?.let { unlockKey(own, it, SERVER) ?: error("Its key doesn't open.") } }
        if (here != null) start(here, saved == null)
    }

    private fun save(new: Door) {
        if (new == door) return
        write(dir, new)
        door = new
    }

    private fun write(to: File, what: Door) {
        val temp = File(to, "$DOOR.tmp")
        temp.outputStream().use { it.write(json.encodeToString(Door.serializer(), what).encodeToByteArray()); it.fd.sync() }
        Files.move(temp.toPath(), File(to, DOOR).toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun start(with: ByteArray, old: Boolean = false): Assistant {
        val assistant = make(dir, Sealed(dir, with)) { room -> synchronized(this) { save(door.copy(room = room)) } }
        // They may have left the chat while it was locked, or started another.
        if (old) save(door.copy(room = assistant.person.value.room)) else if (assistant.person.value.room != door.room) assistant.change { it.copy(room = door.room, greeting = null) }
        key = with
        open.value = assistant
        return assistant
    }

    /** The chat they have with it. */
    var room: String?
        get() = open.value.let { if (it != null) it.person.value.room else door.room }
        set(value) = settle(value)

    /** [greeting] is said once they're there. */
    fun settle(room: String?, greeting: String? = null) {
        val assistant = synchronized(this) { open.value.also { if (it == null) save(door.copy(room = room)) } }
        // Not while holding on to this, because it gets back to [save] by itself.
        assistant?.change { it.copy(room = room, greeting = greeting) }
    }

    /** Opens it with what one of their openers has. False if that doesn't fit. */
    @Synchronized
    fun unlock(id: String, secret: String): Boolean {
        if (open.value != null) return true
        val opener = door.openers.firstOrNull { it.id == id } ?: return false
        val found = unlockKey(secretKey(secret, userId), opener.key, opener.id) ?: return false
        if (unlockKey(found, door.check!!, CHECK) == null) return false
        if (id == KEEPER) held = secret
        if (id == ACCOUNT) account = secret
        start(found)
        return true
    }

    /** Whether [secret] is what the person's account opens it with. Null if it isn't opened that way yet. */
    fun isTheirs(secret: String): Boolean? {
        val opener = door.openers.firstOrNull { it.id == ACCOUNT } ?: return null
        return secret == account || unlockKey(secretKey(secret, userId), opener.key, opener.id) != null
    }

    /** Lets the person's Matrix account open it, with what their apps make from its settings key. */
    suspend fun secure(secret: String) {
        if (secret == account) return
        if (keptHere) rekey { new -> listOf(opener(ACCOUNT, "Your Matrix account", secret, new)) }
        else if (isTheirs(secret) != true) synchronized(this) {
            val key = key ?: throw LockedException()
            save(door.copy(openers = door.openers.filter { it.id != ACCOUNT } + opener(ACCOUNT, "Your Matrix account", secret, key)))
        }
        account = secret
    }

    /** What Honeycomb is to hold on to, or null if it's nothing. */
    @Synchronized
    fun hold(): String? {
        val key = key ?: return null
        if (keptHere || !door.alone) return null
        return held ?: randomText().also { new ->
            save(door.copy(openers = door.openers.filter { it.id != KEEPER } + opener(KEEPER, "This server", new, key)))
            held = new
        }
    }

    /** Whether it may open by itself after a restart. */
    @Synchronized
    fun alone(on: Boolean) {
        if (key == null) throw LockedException()
        held = null
        save(door.copy(alone = on, openers = door.openers.filter { it.id != KEEPER }))
    }

    private fun opener(id: String, name: String, secret: String, key: ByteArray): Opener {
        if (secret.length < 24) throw ChatException("That secret is too short.")
        return Opener(id, name.take(80).ifBlank { "A browser" }, System.currentTimeMillis(), lockKey(secretKey(secret, userId), key, id))
    }

    /** Lets another browser open it from now on, and gives what it's called here. */
    @Synchronized
    fun add(name: String, secret: String): String {
        val key = key ?: throw LockedException()
        if (keptHere) throw ChatException("It isn't locked to your devices yet.")
        if (door.openers.size >= MAX_OPENERS) throw ChatException("That's a lot of devices. Remove one first.")
        val new = opener(newId(), name, secret, key)
        save(door.copy(openers = door.openers + new))
        return new.id
    }

    @Synchronized
    fun remove(id: String) {
        if (key == null) throw LockedException()
        if (id !in setOf(RECOVERY, ACCOUNT, KEEPER)) save(door.copy(openers = door.openers.filter { it.id != id }))
    }

    /** Replaces the recovery code. */
    @Synchronized
    fun recovery(code: String) {
        val key = key ?: throw LockedException()
        if (keptHere) throw ChatException("It isn't locked to your devices yet.")
        save(door.copy(openers = door.openers.filter { it.id != RECOVERY } + opener(RECOVERY, "Recovery code", code, key)))
    }

    /** Keeps the key only with them, for someone without an app. Gives the browser's id. */
    suspend fun keepWithThem(name: String, secret: String, code: String): String {
        val id = newId()
        rekey { new -> listOf(opener(id, name, secret, new), opener(RECOVERY, "Recovery code", code, new)) }
        return id
    }

    /** The old key could be made from what's on the server, so everything gets a new one. */
    private suspend fun rekey(openers: (ByteArray) -> List<Opener>) {
        val before = open.value ?: throw LockedException()
        if (before.busy) throw ChatException("I'm in the middle of something. Try again when I'm done.")
        // Both are checked before anything stops.
        val new = randomBytes(32)
        val theirs = openers(new)
        val old: ByteArray
        synchronized(this) {
            if (!keptHere) throw ChatException("Its key is only on your devices already.")
            old = key ?: throw LockedException()
            changing = true
            open.value = null
            key = null
        }
        try { before.close() } catch (e: Exception) { log("Closing $userId's assistant had a problem: $e") }
        synchronized(this) {
            val fresh = File(dir.path + NEW)
            val next = door.copy(check = lockKey(new, ByteArray(32), CHECK), server = null, openers = theirs)
            try {
                copy(Sealed(dir, old), Sealed(fresh, new), fresh)
                write(fresh, next)
                // From here on the new one counts, wherever it's cut short. See [tidy].
                Files.move(dir.toPath(), File(dir.path + OLD).toPath(), StandardCopyOption.ATOMIC_MOVE)
                Files.move(fresh.toPath(), dir.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (e: Exception) {
                log("Moving $userId's key to their devices failed: $e")
                if (!dir.exists()) Files.move(File(dir.path + OLD).toPath(), dir.toPath(), StandardCopyOption.ATOMIC_MOVE)
                fresh.deleteRecursively()
                start(old)
                changing = false
                throw ChatException("That didn't work, and nothing has changed. The server's log says more.")
            }
            File(dir.path + OLD).deleteRecursively()
            door = next
            start(new)
            changing = false
        }
    }

    private fun copy(from: Sealed, to: Sealed, fresh: File) {
        fresh.deleteRecursively()
        check(fresh.mkdirs()) { "Couldn't make ${fresh.path}." }
        ChatStore.copy(dir, fresh, from::file, to::file, hidesNames = true)
        dir.listFiles().orEmpty().filter { it.name != DOOR && !it.name.endsWith(".tmp") }.forEach { file ->
            val there = File(fresh, file.name)
            // The chats are there already, and have new keys.
            if (there.exists() || CHAT_KEY.matches(file.name)) return@forEach
            if (file.isDirectory) return@forEach check(file.copyRecursively(there)) { "Couldn't copy ${file.name}." }
            val text = try { from.file(file.name).read() } catch (_: java.security.GeneralSecurityException) { null } catch (_: IllegalArgumentException) { null }
            if (text != null) to.file(file.name).write(text) else file.copyTo(there)
        }
    }

    companion object {
        const val RECOVERY = "recovery"
        const val ACCOUNT = "account"
        const val KEEPER = "keeper"
        private const val DOOR = "door.json"
        private const val CHECK = "check"
        private const val SERVER = "server"
        private const val NEW = ".new"
        private const val OLD = ".old"
        private const val MAX_OPENERS = 20
        private val CHAT_KEY = Regex("chats(-\\d+)?\\.key")

        /** Whether [name] is someone's folder, and not one that was being made or thrown away. */
        fun isFolder(name: String) = !name.endsWith(NEW) && !name.endsWith(OLD)

        /** Finishes or undoes a change of keys that was cut short. */
        fun tidy(dir: File) {
            val fresh = File(dir.path + NEW)
            val old = File(dir.path + OLD)
            // The old one is only moved away once the new one is complete.
            if (!dir.exists() && old.exists()) Files.move((if (File(fresh, DOOR).isFile) fresh else old).toPath(), dir.toPath(), StandardCopyOption.ATOMIC_MOVE)
            if (dir.exists()) { fresh.deleteRecursively(); old.deleteRecursively() }
        }

        private fun lockKey(with: ByteArray, key: ByteArray, about: String): String = Base64.getEncoder().encodeToString(seal(with, key, "swarm key\n$about"))
        private fun unlockKey(with: ByteArray, locked: String, about: String): ByteArray? = try { unseal(with, Base64.getDecoder().decode(locked), "swarm key\n$about") } catch (_: AEADBadTagException) { null }
    }
}
