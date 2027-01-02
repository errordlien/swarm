package app.swarm.core

import java.io.File
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypts what Swarm keeps on this device. The key itself is kept by [keys],
 * which gives the place for a name: the Android Keystore or Windows' DPAPI
 * lock it to this device and account.
 *
 * A key that can't be read is never replaced or thrown away. New things get a
 * new key next to it, and if the old one comes back, so does what it locked.
 *
 * What it writes: [MAGIC], 4 bytes that tell the key, a 12-byte nonce, then
 * AES-GCM with the file's name, so one file can't be passed off as another.
 */
internal class DiskLock(private val keys: (String) -> SecretStore) {
    private class Key(val bytes: ByteArray) {
        val id = sha256("swarm disk key".encodeToByteArray() + bytes).copyOf(4)
        val spec = SecretKeySpec(bytes, "AES")
    }

    private val ring = ArrayList<Key>()

    /** Null if this device can't keep a key, in which case nothing gets locked. */
    private val current: Key?

    init {
        var place = 1
        while (place < MAX_KEYS) {
            val text = try { patiently { keys(name(place)).read() } ?: break } catch (_: Exception) { place++; continue }
            place++
            bytes64(text)?.takeIf { it.size == 32 }?.let { ring += Key(it) }
        }
        current = ring.lastOrNull() ?: runCatching {
            check(place < MAX_KEYS)
            val new = randomBytes(32)
            keys(name(place)).write(text64(new))
            // Nothing may depend on it before it's certain to be there next time.
            check(bytes64(keys(name(place)).read()!!).contentEquals(new))
            Key(new)
        }.getOrNull()?.also { ring += it }
    }

    val works: Boolean get() = current != null

    private fun name(place: Int) = if (place == 1) "chats.key" else "chats-$place.key"

    /** The Keystore sometimes fails for a moment, such as straight after the phone starts. */
    private fun <T> patiently(work: () -> T): T {
        repeat(3) { try { return work() } catch (_: Exception) { Thread.sleep(200) } }
        return work()
    }

    private fun cipher(mode: Int, key: Key, nonce: ByteArray, name: String) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, key.spec, GCMParameterSpec(128, nonce))
        updateAAD("swarm disk\n$name".encodeToByteArray())
    }

    /** [plain] as it is if this device can't keep a key. */
    fun close(name: String, plain: ByteArray): ByteArray {
        val key = current ?: return plain
        val nonce = randomBytes(12)
        return MAGIC + key.id + nonce + cipher(Cipher.ENCRYPT_MODE, key, nonce, name).doFinal(plain)
    }

    /** Whether [head], the start of a file, was locked with a key that isn't here now. */
    fun isShut(head: ByteArray): Boolean = isClosed(head) && keyOf(head) == null

    /** What to call the file with [id] on the disk, the one for new files last. [id] comes from what's in it, so as a name it would tell whether someone has a certain file. */
    fun names(id: String): List<String> = ring.map { key ->
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key.bytes, "HmacSHA256")) }.doFinal("swarm file name\n$id".encodeToByteArray()).copyOf(20).joinToString("") { "%02x".format(it) }
    }

    /** Null if its key isn't here, or it was changed. */
    fun open(name: String, closed: ByteArray): ByteArray? {
        val key = keyOf(closed) ?: return null
        if (closed.size < HEAD + 12 + 16) return null
        return try {
            cipher(Cipher.DECRYPT_MODE, key, closed.copyOfRange(HEAD, HEAD + 12), name).doFinal(closed, HEAD + 12, closed.size - HEAD - 12)
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    private fun keyOf(head: ByteArray): Key? = if (head.size < HEAD) null else head.copyOfRange(MAGIC.size, HEAD).let { id -> ring.firstOrNull { it.id.contentEquals(id) } }

    companion object {
        /** The first byte isn't valid at the start of any text, so no older file looks like this. */
        private val MAGIC = byteArrayOf(0x8F.toByte()) + "SWARM1".encodeToByteArray()
        const val HEAD = 11
        private const val MAX_KEYS = 50

        fun isClosed(head: ByteArray): Boolean = head.size >= MAGIC.size && MAGIC.indices.all { head[it] == MAGIC[it] }

        fun head(file: File): ByteArray = file.inputStream().use { from ->
            // readNBytes would do, but only since Android 13.
            val head = ByteArray(HEAD)
            var size = 0
            while (size < HEAD) { val more = from.read(head, size, HEAD - size); if (more < 0) break; size += more }
            head.copyOf(size)
        }
    }
}
