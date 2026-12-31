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

/** The key to one person's files that can be made again from the server's own secret, which Honeycomb keeps somewhere else. */
fun personKey(master: String, person: String): ByteArray = derive(master, "swarm person\n$person")

/** What a secret in someone's browser, or their recovery code, locks with. They're long and random, so once is enough. */
fun secretKey(secret: String, person: String): ByteArray = derive(secret, "swarm opener\n$person")

private fun gcm(mode: Int, key: ByteArray, nonce: ByteArray, about: String) = Cipher.getInstance("AES/GCM/NoPadding").apply {
    init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
    updateAAD(about.encodeToByteArray())
}

fun seal(key: ByteArray, plain: ByteArray, about: String): ByteArray = randomBytes(12).let { it + gcm(Cipher.ENCRYPT_MODE, key, it, about).doFinal(plain) }
fun unseal(key: ByteArray, sealed: ByteArray, about: String): ByteArray = gcm(Cipher.DECRYPT_MODE, key, sealed.copyOf(12), about).doFinal(sealed, 12, sealed.size - 12)

/** One person's encrypted files. Their key opens nothing of anyone else's. */
class Sealed(private val folder: File, private val key: ByteArray) {
    fun file(name: String): SecretStore = object : EncryptedFile(File(folder, name)) {
        override fun encrypt(plain: ByteArray): ByteArray = seal(key, plain, name)
        override fun decrypt(sealed: ByteArray): ByteArray = unseal(key, sealed, name)
    }
}
