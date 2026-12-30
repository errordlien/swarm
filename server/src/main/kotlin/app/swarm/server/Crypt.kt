package app.swarm.server

import app.swarm.core.SecretStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.matrix.rustcomponents.sdk.crypto.CrossSigningKeyExport
import org.matrix.rustcomponents.sdk.crypto.DecryptionException
import org.matrix.rustcomponents.sdk.crypto.DeviceLists
import org.matrix.rustcomponents.sdk.crypto.EncryptionSettings
import org.matrix.rustcomponents.sdk.crypto.EventEncryptionAlgorithm
import org.matrix.rustcomponents.sdk.crypto.HistoryVisibility
import org.matrix.rustcomponents.sdk.crypto.OlmMachine
import org.matrix.rustcomponents.sdk.crypto.Request
import org.matrix.rustcomponents.sdk.crypto.RequestType
import uniffi.matrix_sdk_common.ShieldStateCode
import uniffi.matrix_sdk_crypto.DecryptionSettings
import uniffi.matrix_sdk_crypto.TrustRequirement
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The assistant's encryption keys, as one Matrix device. The cryptography is
 * in the Matrix project's own library, which Nectar and Element X use too.
 *
 * [folder] isn't in Honeycomb's backups: old copies of these keys would be used
 * twice. Without it the assistant makes a new device, which [identity] vouches
 * for, so people's apps don't warn about it.
 */
class Crypt(private val config: Config, private val homeserver: Homeserver, private val folder: File, private val identity: SecretStore, private val passphrase: String) {
    private val turn = Mutex()
    private var machine: OlmMachine? = null
    private var device = ""
    private var counts = emptyMap<String, Int>()
    private val ready = CompletableDeferred<Unit>()
    /** Goes up when something came that may open a message. */
    private val news = MutableStateFlow(0L)
    /** Keys that never came, so not every message made with one is waited for. */
    private val missing = object : LinkedHashMap<String, Unit>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, Unit>) = size > 1_000
    }

    private suspend fun <T> alone(work: suspend () -> T): T = turn.withLock {
        withContext(Dispatchers.IO) {
            // The library's own exceptions aren't all of one kind. What calls this tries again after an IOException.
            try { work() } catch (e: IOException) { throw e } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { throw IOException("Encryption went wrong: ${e.message}", e) }
        }
    }

    /** Fetches keys for as long as the server runs. The account has to be there. */
    suspend fun run(): Nothing {
        var wait = 2_000L
        while (true) {
            try {
                if (!ready.isCompleted || machine == null) {
                    alone { open() }
                    if (ready.complete(Unit)) log("Ready for encrypted chats, as device $device.")
                }
                val since = File(folder, SINCE)
                val got = homeserver.sync(device, since.takeIf { it.isFile }?.readText())
                alone { take(got); got.text("next_batch")?.let { save(since, it) } }
                news.update { it + 1 }
                wait = 2_000
                continue
            } catch (e: IOException) {
                if ((e as? RefusedException)?.code == "M_UNKNOWN_DEVICE" || e is SpentException) {
                    log("The assistant's encryption device can't be used any more, so it's getting a new one.")
                    try { alone { forget() } } catch (e: IOException) { log("${e.message}") }
                } else log("Couldn't fetch encryption keys: ${e.message}")
            }
            delay(wait)
            wait = minOf(wait * 2, 60_000)
        }
    }

    suspend fun close() = turn.withLock { withContext(Dispatchers.IO) { machine?.destroy(); machine = null } }

    /** The server has different keys for this device than the library, as after an old copy of the folder was put back. */
    private class SpentException(message: String) : IOException(message)

    // The device

    private suspend fun open() {
        machine?.destroy()
        machine = null
        val name = File(folder, DEVICE)
        if (!name.isFile) {
            folder.deleteRecursively()
            check(folder.mkdirs()) { "Couldn't make ${folder.path}." }
            save(name, "SWARM" + randomBytes(5).joinToString("") { "%02X".format(it) })
        }
        device = name.readText()
        val machine = try {
            OlmMachine(config.botId, device, folder.path, passphrase)
        } catch (e: LinkageError) {
            throw IOException("The Matrix encryption library is missing: ${e.message}")
        } catch (e: Exception) {
            // Nothing in here is worth keeping that a new device doesn't do as well.
            throw SpentException("What's in ${folder.path} can't be opened: ${e.message}")
        }
        this.machine = machine
        homeserver.makeDevice(device)
        machine.updateTrackedUsers(listOf(config.botId))
        flush(machine)
        vouch(machine)
        homeserver.devices().filter { it != device }.forEach { homeserver.deleteDevice(it) }
    }

    private fun forget() {
        machine?.destroy()
        machine = null
        counts = emptyMap()
        folder.deleteRecursively()
    }

    private suspend fun look(machine: OlmMachine, user: String) = send(machine, Request.KeysQuery(randomText(), listOf(user)))
    private fun vouched(machine: OlmMachine) = machine.getDevice(config.botId, device, 0u)?.crossSigningTrusted == true

    /** Signs this device with the account's own keys. People's apps warn about devices without that. */
    private suspend fun vouch(machine: OlmMachine) {
        look(machine, config.botId)
        if (vouched(machine)) return
        val kept = try { identity.read()?.let(::parseObject) } catch (e: Exception) { log("The assistant's identity couldn't be opened, so it gets a new one: ${e.message}"); null }
        if (kept != null && machine.getIdentity(config.botId, 0u) != null) {
            try {
                // It checks that these are the ones the account shows everyone.
                machine.importCrossSigningKeys(CrossSigningKeyExport(kept.text("master"), kept.text("self"), kept.text("user")))
                homeserver.sign(device, machine.verifyDevice(config.botId, device).body)
                look(machine, config.botId)
                if (vouched(machine)) return
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException || e is IOException && e !is RefusedException) throw e
                log("The assistant's identity doesn't fit any more, so it gets a new one: ${e.message}")
            }
        }
        val new = machine.bootstrapCrossSigning()
        val keys = machine.exportCrossSigningKeys() ?: throw IOException("The assistant got no identity.")
        // Kept before anyone sees it. One that's shown and lost can't sign the next device.
        identity.write(buildJsonObject { put("master", keys.masterKey); put("self", keys.selfSigningKey); put("user", keys.userSigningKey) }.toString())
        new.uploadKeysRequest?.let { send(machine, it) }
        new.uploadSigningKeysRequest.let { homeserver.showIdentity(device, buildJsonObject { put("master_key", parse(it.masterKey)); put("self_signing_key", parse(it.selfSigningKey)); put("user_signing_key", parse(it.userSigningKey)) }) }
        homeserver.sign(device, new.uploadSignatureRequest.body)
        look(machine, config.botId)
        if (!vouched(machine)) throw IOException("The assistant's identity didn't take.")
    }

    private fun parse(text: String): JsonObject = parseObject(text) ?: throw IOException("The encryption library gave something odd.")

    // What the library wants sent

    private suspend fun take(got: JsonObject) {
        val machine = machine ?: return
        fun strings(name: String) = got.child("device_lists")?.list(name).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
        got.child("device_one_time_keys_count")?.let { all -> counts = all.mapNotNull { (kind, count) -> (count as? JsonPrimitive)?.intOrNull?.let { kind to it } }.toMap() }
        machine.receiveSyncChanges(
            buildJsonObject { put("events", got.child("to_device")?.list("events") ?: JsonArray(emptyList())) }.toString(),
            DeviceLists(strings("changed"), strings("left")), counts,
            got.list("device_unused_fallback_key_types")?.mapNotNull { (it as? JsonPrimitive)?.content }, got.text("next_batch") ?: throw IOException("Synapse didn't say where it's up to."), DECRYPTION,
        )
        try { flush(machine) } catch (e: SpentException) { throw e } catch (e: IOException) { log("Some encryption keys have to wait: ${e.message}") }
    }

    private suspend fun flush(machine: OlmMachine) {
        repeat(8) {
            val all = machine.outgoingRequests()
            if (all.isEmpty()) return
            var failed: IOException? = null
            // One that's refused stays in the queue, and shouldn't hold up the others.
            all.forEach { try { send(machine, it) } catch (e: SpentException) { throw e } catch (e: IOException) { failed = e } }
            failed?.let { throw it }
        }
    }

    private suspend fun send(machine: OlmMachine, request: Request) {
        fun done(id: String, type: RequestType, answer: JsonObject) = machine.markRequestAsSent(id, type, answer.toString())
        when (request) {
            is Request.KeysUpload -> done(request.requestId, RequestType.KEYS_UPLOAD, try {
                homeserver.keys(device, "upload", clean(parse(request.body)))
            } catch (e: RefusedException) {
                throw if ("already exists" in e.message.orEmpty()) SpentException(e.message!!) else e
            })
            is Request.KeysQuery -> done(request.requestId, RequestType.KEYS_QUERY, homeserver.keys(device, "query", buildJsonObject { putJsonObject("device_keys") { request.users.forEach { putJsonArray(it) {} } } }))
            is Request.KeysClaim -> done(request.requestId, RequestType.KEYS_CLAIM, homeserver.keys(device, "claim", buildJsonObject {
                putJsonObject("one_time_keys") { request.oneTimeKeys.forEach { (user, devices) -> putJsonObject(user) { devices.forEach { (device, kind) -> put(device, kind) } } } }
            }))
            is Request.ToDevice -> done(request.requestId, RequestType.TO_DEVICE, homeserver.toDevice(device, request.eventType, request.requestId, parse(request.body)))
            is Request.SignatureUpload -> done(request.requestId, RequestType.SIGNATURE_UPLOAD, homeserver.sign(device, request.body))
            // It answers no emoji checks in chats, and keeps no backup.
            is Request.RoomMessage, is Request.KeysBackup -> Unit
        }
    }

    /** Synapse refuses null for what isn't there. */
    private fun clean(o: JsonObject) = JsonObject(o.filterValues { it !is JsonNull })

    // Messages

    /** Locks a message for the devices [people] have now. */
    suspend fun lock(room: String, people: Collection<String>, content: JsonObject): JsonObject {
        withTimeoutOrNull(PATIENCE_MS) { ready.await() } ?: throw IOException("The encryption keys aren't ready yet.")
        return alone {
            val machine = machine ?: throw IOException("The encryption keys aren't ready yet.")
            val all = people.toList()
            machine.updateTrackedUsers(all)
            // Learns of new devices first, so they can read it too.
            flush(machine)
            machine.getMissingSessions(all)?.let { send(machine, it) }
            machine.shareRoomKey(room, all, SETTINGS).forEach { send(machine, it) }
            parse(machine.encrypt(room, "m.room.message", content.toString()))
        }
    }

    /** What's in an encrypted event, or null if it can't be opened. Its key may come a little after it. */
    suspend fun unlock(room: String, event: JsonObject): JsonObject? {
        ready.await()
        val session = "$room ${event.child("content")?.text("session_id")}"
        val known = synchronized(missing) { session in missing }
        val clear = withTimeoutOrNull(if (known) 1_000L else KEY_PATIENCE_MS) {
            var seen = -1L
            while (true) {
                news.first { it != seen }.also { seen = it }
                open(room, event)?.let { return@withTimeoutOrNull it }
            }
            @Suppress("UNREACHABLE_CODE") null
        }
        synchronized(missing) { if (clear == null) missing[session] = Unit else missing.remove(session) }
        return clear
    }

    private suspend fun open(room: String, event: JsonObject): JsonObject? = alone {
        val machine = machine ?: return@alone null
        val clear = try {
            machine.decryptRoomEvent(event.toString(), room, false, true, DECRYPTION)
        } catch (e: DecryptionException) {
            return@alone null
        }
        if (clear.shieldState.code == ShieldStateCode.MISMATCHED_SENDER) return@alone null
        parseObject(clear.clearEvent)
    }

    /** Looks up [user]'s devices again. Synapse only says what changes for those in a chat with it. */
    suspend fun meet(user: String) {
        ready.await()
        alone { machine?.let { it.updateTrackedUsers(listOf(user)); look(it, user) } }
    }

    private fun save(file: File, text: String) {
        val temp = File(file.path + ".tmp")
        temp.writeText(text)
        java.nio.file.Files.move(temp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }

    private companion object {
        const val DEVICE = "device"
        const val SINCE = "since"
        const val PATIENCE_MS = 10 * 60_000L
        const val KEY_PATIENCE_MS = 30_000L
        // People without recovery set up have devices nobody vouches for, and they get answers too.
        val DECRYPTION = DecryptionSettings(TrustRequirement.UNTRUSTED)
        // The numbers Matrix recommends: a new key each week or 100 messages.
        val SETTINGS = EncryptionSettings(EventEncryptionAlgorithm.MEGOLM_V1_AES_SHA2, 604_800u, 100u, HistoryVisibility.SHARED, onlyAllowTrustedDevices = false, errorOnVerifiedUserProblem = false)
    }
}

private val base64 = Base64.getEncoder().withoutPadding()
private val base64Url = Base64.getUrlEncoder().withoutPadding()

private fun fileCipher(mode: Int, key: ByteArray, iv: ByteArray) = Cipher.getInstance("AES/CTR/NoPadding").apply { init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(iv)) }

/** Locks a file the way Matrix does. Gives what to upload, and what to say about it in the message, which still needs its address. */
fun lockFile(bytes: ByteArray): Pair<ByteArray, JsonObject> {
    val key = randomBytes(32)
    // The second half counts, and starts at nothing.
    val iv = randomBytes(8) + ByteArray(8)
    val locked = fileCipher(Cipher.ENCRYPT_MODE, key, iv).doFinal(bytes)
    return locked to buildJsonObject {
        put("v", "v2")
        putJsonObject("key") { put("kty", "oct"); put("alg", "A256CTR"); put("ext", true); put("k", base64Url.encodeToString(key)); putJsonArray("key_ops") { add("encrypt"); add("decrypt") } }
        put("iv", base64.encodeToString(iv))
        putJsonObject("hashes") { put("sha256", base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(locked))) }
    }
}

/** Opens one. [about] is what the message said. */
fun unlockFile(locked: ByteArray, about: JsonObject): ByteArray = try {
    val key = Base64.getUrlDecoder().decode(about.child("key")!!.text("k")!!.trimEnd('='))
    val hash = Base64.getDecoder().decode(about.child("hashes")!!.text("sha256")!!.trimEnd('='))
    require(key.size == 32 && about.child("key")!!.text("alg") == "A256CTR" && about.text("v") == "v2")
    // Someone could change parts of it unseen otherwise.
    require(MessageDigest.isEqual(hash, MessageDigest.getInstance("SHA-256").digest(locked)))
    fileCipher(Cipher.DECRYPT_MODE, key, Base64.getDecoder().decode(about.text("iv")!!.trimEnd('='))).doFinal(locked)
} catch (e: RuntimeException) {
    throw IOException("That file isn't what was sent.")
} catch (e: java.security.GeneralSecurityException) {
    throw IOException("That file isn't what was sent.")
}
