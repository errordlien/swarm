package app.swarm.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.serialization.json.intOrNull
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/*
 * How Hive apps keep a person's settings in their Matrix account. The rules are in
 * docs/SETTINGS-SYNC.md in the Honeycomb repository, which every Hive app follows.
 */

private const val MAX_AT = (1L shl 53) - 1
private val BY = Regex("[a-z0-9]{8,32}")

internal fun bytes64(text: String): ByteArray? = runCatching { Base64.getDecoder().decode(text.trimEnd('=')) }.getOrNull()
internal fun text64(bytes: ByteArray): String = Base64.getEncoder().withoutPadding().encodeToString(bytes)
internal fun randomBytes(size: Int) = ByteArray(size).also(SecureRandom()::nextBytes)
internal fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
internal fun hmac(key: ByteArray, data: ByteArray) = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }

/** The same text for the same JSON, whatever order it came in. */
private fun canonical(json: JsonElement): String = when (json) {
    is JsonObject -> json.entries.sortedBy { it.key }.joinToString(",", "{", "}") { (name, value) -> "${JsonPrimitive(name)}:${canonical(value)}" }
    is JsonArray -> json.joinToString(",", "[", "]", transform = ::canonical)
    is JsonPrimitive -> json.toString()
}

internal fun fingerprint(json: JsonElement): String = text64(sha256(canonical(json).encodeToByteArray()))

/** One stored section, like `net.hive.settings.swarm`. Joining keeps everything this version doesn't know. */
internal object HiveSection {
    val EMPTY = JsonObject(emptyMap())

    /** Written by a newer format, so it must be left alone. */
    fun isNewer(section: JsonObject): Boolean = section["version"].let { it != null && it.toString() != "1" }

    fun entries(section: JsonObject): Map<String, JsonObject> = (section["entries"] as? JsonObject).orEmpty().mapNotNull { (name, entry) ->
        (entry as? JsonObject)?.takeIf { at(it) != null && by(it) != null }?.let { name to it }
    }.toMap()

    fun at(entry: JsonObject): Long? = (entry["at"] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toLongOrNull()?.takeIf { it in 0..MAX_AT }

    fun by(entry: JsonObject): String? = (entry["by"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(BY::matches)

    fun join(a: JsonObject, b: JsonObject): JsonObject {
        val joined = LinkedHashMap(entries(a))
        entries(b).forEach { (name, theirs) ->
            val ours = joined[name]
            if (ours == null || compareValuesBy(theirs, ours, { at(it)!! }, { by(it)!! }) > 0) joined[name] = theirs
        }
        return JsonObject(a + b + mapOf("version" to JsonPrimitive(1), "entries" to JsonObject(joined)))
    }

    /** [section] with one setting changed. [content] makes the rest of the entry from its time and name, or is null for the default. */
    fun with(section: JsonObject, name: String, now: Long, content: ((at: Long, by: String) -> JsonObject)?): JsonObject {
        val at = maxOf(now, (entries(section)[name]?.let(::at) ?: -1) + 1).coerceAtMost(MAX_AT)
        val by = randomBytes(16).joinToString("") { "abcdefghijklmnopqrstuvwxyz012345"[it.toInt() and 31].toString() }
        val entry = JsonObject(content?.invoke(at, by).orEmpty() + mapOf("at" to JsonPrimitive(at), "by" to JsonPrimitive(by)))
        return JsonObject(section + mapOf("version" to JsonPrimitive(1), "entries" to JsonObject(entries(section) + (name to entry))))
    }
}

/** What seals the settings the server mustn't read or change. */
internal class SettingsKey(val bytes: ByteArray) {
    init { require(bytes.size == 32) }

    val id: String = sha256(bytes).take(4).joinToString("") { "%02x".format(it) }

    private fun cipher(mode: Int, nonce: ByteArray, user: String, type: String, name: String, at: Long, by: String) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(bytes, "AES"), GCMParameterSpec(128, nonce))
        updateAAD(listOf("net.hive.settings", user, type, name, at.toString(), by).joinToString("\n").encodeToByteArray())
    }

    fun seal(value: JsonElement, user: String, type: String, name: String, at: Long, by: String): JsonObject {
        val nonce = randomBytes(12)
        val sealed = cipher(Cipher.ENCRYPT_MODE, nonce, user, type, name, at, by).doFinal(value.toString().encodeToByteArray())
        return buildJsonObject { put("sealed", text64(nonce + sealed)); put("keyId", id) }
    }

    /** Null if it was sealed with another key, or for another place, or has been changed. */
    fun open(entry: JsonObject, user: String, type: String, name: String): JsonElement? {
        if (entry.text("keyId") != id) return null
        val sealed = entry.text("sealed")?.let(::bytes64)?.takeIf { it.size > 28 } ?: return null
        return try {
            val plain = cipher(Cipher.DECRYPT_MODE, sealed.copyOf(12), user, type, name, HiveSection.at(entry) ?: return null, HiveSection.by(entry) ?: return null).doFinal(sealed, 12, sealed.size - 12)
            Json.parseToJsonElement(plain.decodeToString(throwOnInvalidSequence = true))
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: CharacterCodingException) {
            null
        }
    }

    companion object {
        /** A name for a folder, the same each time for the same [parts]. */
        fun name(vararg parts: String): String = sha256(parts.joinToString("\n").encodeToByteArray()).take(16).joinToString("") { "%02x".format(it) }
    }
}

/**
 * The settings key, closed with the key that vouches for the account's devices.
 * Matrix apps share that one with each device once it's verified, and the
 * recovery key opens it as well, so either way in gives the settings key.
 */
internal object SharedKey {
    private fun cipher(mode: Int, signing: ByteArray, nonce: ByteArray, user: String) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        // HKDF, with no salt. Its own name, because the key is also used to sign.
        val key = hmac(hmac(ByteArray(32), signing), "net.hive.settings.key".encodeToByteArray() + 1)
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        updateAAD("net.hive.settings.key\n$user".encodeToByteArray())
    }

    fun close(key: SettingsKey, signing: ByteArray, user: String): JsonObject {
        val nonce = randomBytes(12)
        return buildJsonObject { put("version", 1); put("keyId", key.id); put("sealed", text64(nonce + cipher(Cipher.ENCRYPT_MODE, signing, nonce, user).doFinal(key.bytes))) }
    }

    /** Null if another signing key closed it, or it's been changed. */
    fun open(stored: JsonObject, signing: ByteArray, user: String): SettingsKey? {
        val sealed = stored.text("sealed")?.let(::bytes64)?.takeIf { it.size == 60 } ?: return null
        return try {
            SettingsKey(cipher(Cipher.DECRYPT_MODE, signing, sealed.copyOf(12), user).doFinal(sealed, 12, 48))
        } catch (_: GeneralSecurityException) {
            null
        }
    }
}

/** The key behind a Matrix account's recovery key. It opens the account's secret storage. */
internal class RecoveryKey private constructor(private val bytes: ByteArray) {
    /** Whether it's the one [description] is about. */
    fun opens(description: JsonObject): Boolean {
        val iv = description.text("iv")?.let(::bytes64)?.takeIf { it.size == 16 } ?: return false
        val mac = description.text("mac")?.let(::bytes64) ?: return false
        return description.text("algorithm") == ALGORITHM && MessageDigest.isEqual(mac, run("", iv, ByteArray(32)).second)
    }

    fun encrypt(name: String, secret: String): JsonObject {
        // Some systems can't count past this bit, so the standard keeps it clear.
        val iv = randomBytes(16).also { it[8] = (it[8].toInt() and 0x7f).toByte() }
        val (encrypted, mac) = run(name, iv, secret.encodeToByteArray())
        return buildJsonObject { put("iv", text64(iv)); put("ciphertext", text64(encrypted)); put("mac", text64(mac)) }
    }

    fun decrypt(name: String, stored: JsonObject): String? {
        val iv = stored.text("iv")?.let(::bytes64)?.takeIf { it.size == 16 } ?: return null
        val encrypted = stored.text("ciphertext")?.let(::bytes64) ?: return null
        val mac = stored.text("mac")?.let(::bytes64) ?: return null
        val (aes, check) = keys(name)
        if (!MessageDigest.isEqual(mac, hmac(check, encrypted))) return null
        return crypt(aes, iv, encrypted).decodeToString()
    }

    private fun run(name: String, iv: ByteArray, plain: ByteArray): Pair<ByteArray, ByteArray> {
        val (aes, check) = keys(name)
        val encrypted = crypt(aes, iv, plain)
        return encrypted to hmac(check, encrypted)
    }

    /** Encrypting and decrypting are the same in this mode. */
    private fun crypt(key: ByteArray, iv: ByteArray, data: ByteArray) = Cipher.getInstance("AES/CTR/NoPadding").run { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv)); doFinal(data) }

    /** HKDF, with no salt. */
    private fun keys(name: String): Pair<ByteArray, ByteArray> {
        val base = hmac(ByteArray(32), bytes)
        val first = hmac(base, name.encodeToByteArray() + 1)
        return first to hmac(base, first + name.encodeToByteArray() + 2)
    }

    companion object {
        const val ALGORITHM = "m.secret_storage.v1.aes-hmac-sha2"
        private const val DIGITS = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"

        /** Whether the key [description] is about can also be made from a phrase the person chose, as Element offers. */
        fun hasPhrase(description: JsonObject) = (description["passphrase"] as? JsonObject)?.text("algorithm") == "m.pbkdf2"

        /** The key that [phrase] makes, or null if it isn't the right one. Slow on purpose, so that guessing is too. */
        fun fromPhrase(phrase: String, description: JsonObject): RecoveryKey? {
            if (!hasPhrase(description) || phrase.isEmpty()) return null
            val how = description["passphrase"] as JsonObject
            val salt = how.text("salt")?.encodeToByteArray()?.takeIf { it.isNotEmpty() } ?: return null
            // The server says how many. More than this would only keep the phone busy.
            val rounds = (how["iterations"] as? JsonPrimitive)?.intOrNull?.takeIf { it in 1..5_000_000 } ?: return null
            if (((how["bits"] as? JsonPrimitive)?.intOrNull ?: 256) != 256) return null
            val made = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512").generateSecret(PBEKeySpec(phrase.toCharArray(), salt, rounds, 256)).encoded
            return RecoveryKey(made).takeIf { it.opens(description) }
        }

        /** Null if [typed] isn't a recovery key, or has a mistake in it. */
        fun read(typed: String): RecoveryKey? {
            val text = typed.filterNot { it.isWhitespace() }
            if (text.length !in 40..60) return null
            var number = java.math.BigInteger.ZERO
            for (c in text) {
                val digit = DIGITS.indexOf(c).takeIf { it >= 0 } ?: return null
                number = number * 58.toBigInteger() + digit.toBigInteger()
            }
            // The first byte is 0x8B, so a number that big has a zero sign byte ahead of it.
            val all = number.toByteArray().let { if (it.size == 36 && it[0] == 0.toByte()) it.copyOfRange(1, 36) else it }
            if (all.size != 35 || all[0] != 0x8B.toByte() || all[1] != 0x01.toByte() || all.fold(0) { x, b -> x xor b.toInt() } != 0) return null
            return RecoveryKey(all.copyOfRange(2, 34))
        }
    }
}
