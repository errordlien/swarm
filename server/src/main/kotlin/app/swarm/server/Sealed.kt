package app.swarm.server

import app.swarm.core.EncryptedFile
import app.swarm.core.SecretStore
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private val random = SecureRandom()

fun randomBytes(size: Int): ByteArray = ByteArray(size).also(random::nextBytes)
fun randomText(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(32))
fun sha256(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()).joinToString("") { "%02x".format(it) }
fun sameText(a: String, b: String): Boolean = MessageDigest.isEqual(a.encodeToByteArray(), b.encodeToByteArray())

private fun derive(master: String, what: String) = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(master.encodeToByteArray(), algorithm)); doFinal(what.encodeToByteArray()) }

/** What the encryption library locks its own files with. */
fun cryptPassphrase(master: String): String = Base64.getEncoder().encodeToString(derive(master, "swarm matrix device"))

/**
 * One person's encrypted files. The key comes from the server's own secret,
 * which Honeycomb keeps somewhere else, so a copy of this folder alone, or one
 * person's key, opens nothing of anyone else's.
 */
class Sealed(private val folder: File, master: String, person: String) {
    private val key = SecretKeySpec(derive(master, "swarm person\n$person"), "AES")

    fun file(name: String): SecretStore = object : EncryptedFile(File(folder, name)) {
        private fun cipher(mode: Int, nonce: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(128, nonce))
            updateAAD(name.encodeToByteArray())
        }

        override fun encrypt(plain: ByteArray): ByteArray = randomBytes(12).let { it + cipher(Cipher.ENCRYPT_MODE, it).doFinal(plain) }
        override fun decrypt(sealed: ByteArray): ByteArray = cipher(Cipher.DECRYPT_MODE, sealed.copyOf(12)).doFinal(sealed, 12, sealed.size - 12)
    }
}
