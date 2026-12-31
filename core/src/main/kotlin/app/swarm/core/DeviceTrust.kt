package app.swarm.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.matrix.rustcomponents.sdk.crypto.CrossSigningKeyExport
import org.matrix.rustcomponents.sdk.crypto.DeviceLists
import org.matrix.rustcomponents.sdk.crypto.OlmMachine
import org.matrix.rustcomponents.sdk.crypto.OutgoingVerificationRequest
import org.matrix.rustcomponents.sdk.crypto.Request
import org.matrix.rustcomponents.sdk.crypto.RequestType
import org.matrix.rustcomponents.sdk.crypto.Sas
import org.matrix.rustcomponents.sdk.crypto.SasState
import org.matrix.rustcomponents.sdk.crypto.VerificationRequest
import uniffi.matrix_sdk_crypto.DecryptionSettings
import uniffi.matrix_sdk_crypto.TrustRequirement
import java.io.File

/** One of the pictures two devices compare. */
data class CheckEmoji(val picture: String, val name: String)

/** Comparing emoji with another device of the person's. */
data class DeviceCheck(
    /** Tells one check from another. */
    val id: String,
    val step: Step,
    /** The other device's name, once it's known. */
    val device: String? = null,
    val emoji: List<CheckEmoji> = emptyList(),
    val problem: String? = null,
    /** While waiting: Nectar on the person's phone was woken to show it. */
    val phoneNotified: Boolean = false,
) {
    enum class Step {
        /** For someone to accept on the other device. */
        WAITING,
        /** The other device asks to be checked with this one. */
        ASKED,
        CONNECTING,
        COMPARE,
        /** They match here, and the other device hasn't said yet. */
        CONFIRMING,
        DONE,
        FAILED,
    }

    val over: Boolean get() = step == Step.DONE || step == Step.FAILED
}

data class DeviceTrustStatus(
    /** False where the encryption library is missing. */
    val available: Boolean = false,
    /** Whether the account vouches for this device. */
    val verified: Boolean = false,
    val check: DeviceCheck? = null,
    /** Something didn't get through. It's tried again by itself. */
    val problem: String? = null,
)

/**
 * Makes this device one that the person's other Matrix devices can verify, by
 * comparing emoji or with the recovery key, and lets it verify others. Once
 * it's verified the others share the account's signing key with it, which
 * opens the settings key.
 *
 * All the cryptography is in the Matrix project's own library, which Nectar and
 * Element X use too. This carries its messages and shows where it's up to.
 *
 * It isn't set up until the person verifies. A device with encryption keys that
 * nobody vouches for makes other people's apps warn about them.
 */
internal class DeviceTrust(
    private val mutable: MutableStateFlow<SwarmState>,
    private val secrets: MutableMap<String, String>,
    private val matrix: Matrix,
    private val folder: File,
    private val save: suspend () -> Unit,
    private val second: Long,
) {
    private class Open(val account: MatrixAccount, val device: String, val machine: OlmMachine)

    private val turn = Mutex()
    @Volatile private var open: Open? = null
    private var request: VerificationRequest? = null
    private var weAsked = false
    /** What's been answered in this check, so it's only answered once. */
    private var began = false
    private var accepted = false
    /** How many one-time keys the server has left. The library takes none for zero, and would send too many. */
    private var counts = emptyMap<String, Int>()
    /** Requests that were turned down or are over, so they don't come up again. */
    private val past = HashSet<String>()
    /** What the library said once and won't say again, so it's kept until the server has it. */
    private val pending = ArrayDeque<suspend () -> Unit>()

    private val available: Boolean by lazy {
        try {
            org.matrix.rustcomponents.sdk.crypto.version()
            true
        } catch (_: LinkageError) {
            false
        } catch (_: RuntimeException) {
            // The library is there, but not the version these bindings are for.
            false
        }
    }

    private fun tell(change: (DeviceTrustStatus) -> DeviceTrustStatus) = mutable.update { it.copy(trust = change(it.trust)) }
    private fun check(change: (DeviceCheck) -> DeviceCheck) = tell { it.copy(check = it.check?.let(change)) }

    /** Runs [work] on the library, off the main thread, one thing at a time. */
    private suspend fun <T> alone(work: suspend () -> T): T = turn.withLock {
        withContext(Dispatchers.IO) {
            try {
                work()
            } catch (e: ChatException) {
                throw e
            } catch (e: Exception) {
                if (stopped(e)) throw e
                throw ChatException("Checking devices went wrong: ${e.message}", e)
            }
        }
    }

    /** Whether the account's own check has been set up for this device. */
    val started: Boolean get() = secrets[STORE_KEY] != null

    /** Carries on where it was, if it was ever set up. */
    suspend fun resume(account: MatrixAccount) {
        tell { it.copy(available = available) }
        if (available && started) alone { machine(account); learn() }
    }

    private suspend fun machine(account: MatrixAccount): Open {
        // Signed out meanwhile. Its keys are gone, and shouldn't come back.
        if (secrets[SettingsSync.ACCOUNT] == null) throw ChatException("Sign in with Matrix first.")
        open?.let { if (it.account.token == account.token) return it else shut() }
        if (!available) throw ChatException("This build of Swarm can't check devices.")
        val device = account.deviceId ?: matrix.device(account)
        val place = File(folder, SettingsKey.name(account.userId, device))
        val key = secrets[STORE_KEY] ?: text64(randomBytes(32)).also {
            place.deleteRecursively()
            secrets[STORE_KEY] = it
            // Before there's anything to lock with it.
            save()
        }
        place.mkdirs()
        val machine = OlmMachine(account.userId, device, place.path, key)
        machine.updateTrackedUsers(listOf(account.userId))
        return Open(account, device, machine).also { open = it }
    }

    private fun shut() {
        request?.destroy()
        request = null
        pending.clear()
        open?.machine?.destroy()
        open = null
        counts = emptyMap()
    }

    /** This device is signed out, and its keys go with it. */
    suspend fun forget() = turn.withLock {
        withContext(Dispatchers.IO) {
            shut()
            past.clear()
            secrets.remove(STORE_KEY)
            folder.deleteRecursively()
            tell { it.copy(verified = false, check = null, problem = null) }
        }
    }

    /** What came with a sync. Has to be taken in before the next one, because the server then forgets it. */
    suspend fun receive(account: MatrixAccount, news: Matrix.News) {
        if (!available || !started) return
        alone {
            val open = machine(account)
            fun strings(of: String) = ((news.devices?.get(of)) as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
            // The first time the server doesn't say who changed, so look again at the only one that matters.
            val changed = if (news.first) listOf(account.userId) else strings("changed").filter { it == account.userId }
            news.keyCounts?.let { all -> counts = all.mapNotNull { (kind, count) -> (count as? JsonPrimitive)?.intOrNull?.let { kind to it } }.toMap() }
            var failed: ChatException? = null
            // The server forgets these after this, so nothing that goes wrong may keep the library from getting them.
            suspend fun trying(work: suspend () -> Unit) {
                try { work() } catch (e: SignedOutException) { throw e } catch (e: ChatException) { if (failed == null) failed = e }
            }
            // It ignores requests from devices it hasn't heard of, and a new one asks straight after it signs in.
            if (changed.isNotEmpty() && news.toDevice.any { (it as? JsonObject)?.text("type") == "m.key.verification.request" }) {
                trying { send(open, Request.KeysQuery("before-asking", listOf(account.userId))) }
            }
            open.machine.receiveSyncChanges(
                buildJsonObject { put("events", JsonArray(news.toDevice)) }.toString(), DeviceLists(changed, emptyList()),
                counts,
                (news.fallbackKeys as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }, news.next, DECRYPTION,
            )
            trying { flush(open) }
            learn()
            trying { step(open) }
            trying { deliver(open) }
            tell { it.copy(problem = failed?.message) }
        }
    }

    // Requests the library wants made

    private suspend fun flush(open: Open) {
        var failed: ChatException? = null
        repeat(8) {
            // One that the server refuses stays in the library's queue, and shouldn't hold up the others.
            val all = open.machine.outgoingRequests()
            if (all.isEmpty() || failed != null) return@repeat
            all.forEach { try { send(open, it) } catch (e: SignedOutException) { throw e } catch (e: ChatException) { if (failed == null) failed = e } }
        }
        failed?.let { throw it }
    }

    private fun later(open: Open, request: OutgoingVerificationRequest?) {
        if (request is OutgoingVerificationRequest.ToDevice) pending += { matrix.toDevice(open.account, request.eventType, request.requestId, request.body) }
    }

    /** Sends what's waiting, in order. Sending one twice does nothing, because it has the same id. */
    private suspend fun deliver(open: Open) {
        while (pending.isNotEmpty()) {
            pending.first()()
            pending.removeFirst()
        }
    }

    /** The same after the person did something. If it doesn't get through, it goes with the next sync. */
    private suspend fun deliverSoon(open: Open) {
        repeat(3) { round ->
            try {
                deliver(open)
                return tell { it.copy(problem = null) }
            } catch (e: SignedOutException) {
                throw e
            } catch (e: ChatException) {
                tell { it.copy(problem = e.message) }
                if (round < 2) delay(second)
            }
        }
    }

    private suspend fun send(open: Open, request: Request) {
        fun done(id: String, type: RequestType, answer: String) = open.machine.markRequestAsSent(id, type, answer)
        val account = open.account
        when (request) {
            is Request.KeysUpload -> done(request.requestId, RequestType.KEYS_UPLOAD, matrix.post(account, request.body, "keys", "upload"))
            is Request.KeysQuery -> {
                val body = buildJsonObject { putJsonObject("device_keys") { request.users.forEach { put(it, JsonArray(emptyList())) } } }
                done(request.requestId, RequestType.KEYS_QUERY, matrix.post(account, body.toString(), "keys", "query"))
            }
            is Request.KeysClaim -> {
                val body = buildJsonObject { putJsonObject("one_time_keys") { request.oneTimeKeys.forEach { (user, devices) -> putJsonObject(user) { devices.forEach { (device, kind) -> put(device, kind) } } } } }
                done(request.requestId, RequestType.KEYS_CLAIM, matrix.post(account, body.toString(), "keys", "claim"))
            }
            is Request.ToDevice -> done(request.requestId, RequestType.TO_DEVICE, matrix.toDevice(account, request.eventType, request.requestId, request.body))
            is Request.SignatureUpload -> done(request.requestId, RequestType.SIGNATURE_UPLOAD, sign(account, request.body))
            // Swarm has no rooms.
            is Request.RoomMessage, is Request.KeysBackup -> Unit
        }
    }

    private suspend fun sign(account: MatrixAccount, body: String): String {
        val answer = matrix.post(account, body, "keys", "signatures", "upload")
        // It answers 200 even when it turned some down.
        if (((parse(answer) as? JsonObject)?.get("failures") as? JsonObject).orEmpty().isNotEmpty()) throw ChatException("Your homeserver didn't accept that this device is yours. Try again.")
        return answer
    }

    // Checking

    /** Asks the person's other devices to compare emoji. */
    suspend fun ask(account: MatrixAccount) = alone {
        val open = machine(account)
        // This device's keys first, and time for the others to see them. They ignore a device they don't know.
        val new = open.machine.outgoingRequests().any { it is Request.KeysUpload }
        flush(open)
        if (new) delay(3 * second)
        val me = account.userId
        if (open.machine.getIdentity(me, 0u) == null) throw ChatException("Nothing vouches for the devices on your account yet. Set up recovery in Nectar or Element first.")
        if (open.machine.getUserDevices(me, 0u).none { it.deviceId != open.device && it.crossSigningTrusted || it.deviceId != open.device && !open.machine.crossSigningStatus().hasSelfSigning }) {
            throw ChatException("You have no other device to compare with. Use your recovery key instead.")
        }
        drop(open)
        val asked = open.machine.requestSelfVerification(METHODS) ?: throw ChatException("Your account isn't set up to verify devices. Set up recovery in Nectar or Element first.")
        request = asked.verification
        weAsked = true
        tell { it.copy(check = DeviceCheck(asked.verification.flowId(), DeviceCheck.Step.WAITING)) }
        later(open, asked.request)
        deliverSoon(open)
    }

    /** Whether [id] is still waiting for an answer. */
    private fun waiting(id: String) = mutable.value.trust.check?.let { it.id == id && it.step == DeviceCheck.Step.WAITING } == true

    fun phoneNotified(id: String) = check { if (it.id == id) it.copy(phoneNotified = true) else it }

    /**
     * Waits for someone to answer [id]. A phone that was asleep hears of this device and
     * its request at once, and ignores the request. True if it's time to ask again.
     */
    suspend fun unanswered(id: String): Boolean {
        delay(PHONE_WAKES * second)
        return waiting(id)
    }

    /** The person wants to do the check another device asked for. */
    suspend fun accept() = alone {
        val open = open ?: return@alone
        val request = request ?: return@alone
        check { it.copy(step = DeviceCheck.Step.CONNECTING) }
        later(open, request.accept(METHODS))
        step(open)
        deliverSoon(open)
    }

    /** The emoji are the same on both. */
    suspend fun confirm() = alone {
        val open = open ?: return@alone
        val sas = sas(open) ?: return@alone
        check { it.copy(step = DeviceCheck.Step.CONFIRMING) }
        val said = sas.confirm() ?: return@alone
        said.signatureRequest?.let { pending += { sign(open.account, it.body) } }
        said.requests.forEach { later(open, it) }
        step(open)
        deliverSoon(open)
    }

    /** They aren't, or the person doesn't want this one. Also puts away one that's over. */
    suspend fun leave(different: Boolean) = alone {
        val open = open
        if (open != null) {
            drop(open, different)
        }
        tell { it.copy(check = if (different) it.check?.copy(step = DeviceCheck.Step.FAILED, problem = "The emoji didn't match, so nothing was shared. If you were looking at the right devices, someone may be interfering with the connection.") else null) }
    }

    private suspend fun drop(open: Open, different: Boolean = false) {
        val old = request ?: return
        val no = if (different) sas(open)?.cancel(MISMATCH) else null
        request = null
        pending.clear()
        past += old.flowId()
        began = false
        accepted = false
        weAsked = false
        try {
            if (no != null) later(open, no) else if (!old.isDone() && !old.isCancelled()) later(open, old.cancel())
            deliver(open)
        } catch (_: ChatException) {
            // It goes with the next sync, or the other device gives up by itself after a while.
        }
        old.destroy()
    }

    private fun sas(open: Open): Sas? = request?.let { open.machine.getVerification(it.otherUserId(), it.flowId())?.asSas() }

    /** Moves the check on as far as it can go by itself. */
    private suspend fun step(open: Open) {
        val me = open.account.userId
        // Every device was asked. The one that answered first does it.
        if (request == null && mutable.value.trust.check == null) {
            request = open.machine.getVerificationRequests(me).firstOrNull { it.flowId() !in past && !it.isDone() && !it.isCancelled() && !it.isPassive() && !it.isReady() && !it.weStarted() } ?: return
            weAsked = false
            tell { it.copy(check = DeviceCheck(request!!.flowId(), DeviceCheck.Step.ASKED, name(open))) }
        }
        val request = request ?: return
        val sas = sas(open)
        val state = sas?.state()
        when {
            state is SasState.Done || request.isDone() -> {
                past += request.flowId()
                this.request = null
                began = false
                accepted = false
                // Some apps also ask devices that nobody vouches for.
                val vouched = open.machine.isIdentityVerified(me)
                check {
                    if (vouched) it.copy(step = DeviceCheck.Step.DONE)
                    else it.copy(step = DeviceCheck.Step.FAILED, problem = "They match, but the other device isn't verified itself, so it can't vouch for this one. Compare with a device that is, or use your recovery key.")
                }
                open.machine.queryMissingSecretsFromOtherSessions()
                flush(open)
                learn()
            }
            state is SasState.Cancelled || request.isCancelled() || request.isPassive() -> {
                val why = request.cancelInfo()
                past += request.flowId()
                this.request = null
                began = false
                accepted = false
                // Done on another device, or turned down before the person looked. Nothing to say then.
                if (mutable.value.trust.check?.step == DeviceCheck.Step.ASKED) return tell { it.copy(check = null) }
                check {
                    it.copy(
                        step = DeviceCheck.Step.FAILED,
                        problem = when {
                            why?.cancelCode == "m.timeout" -> "That took too long. Try again."
                            why?.cancelCode == MISMATCH -> "The emoji didn't match, so nothing was shared."
                            else -> "It was cancelled on the other device."
                        },
                    )
                }
            }
            state is SasState.KeysExchanged -> {
                val emoji = state.emojis?.mapNotNull(EMOJI::getOrNull)?.takeIf { it.size == 7 }
                check {
                    if (it.step == DeviceCheck.Step.CONFIRMING) it
                    else if (emoji == null) it.copy(step = DeviceCheck.Step.FAILED, problem = "The other app can't compare emoji.")
                    else it.copy(step = DeviceCheck.Step.COMPARE, device = name(open) ?: it.device, emoji = emoji)
                }
            }
            sas != null && !sas.weStarted() && !accepted -> {
                accepted = true
                check { it.copy(step = DeviceCheck.Step.CONNECTING, device = name(open) ?: it.device) }
                later(open, sas.accept())
                deliver(open)
            }
            sas == null && request.isReady() -> {
                check { it.copy(step = DeviceCheck.Step.CONNECTING, device = name(open) ?: it.device) }
                // Whoever asked starts, as in the other apps.
                if (weAsked && !began) {
                    began = true
                    later(open, request.startSasVerification()?.request)
                    deliver(open)
                }
            }
        }
    }

    private fun name(open: Open): String? = request?.otherDeviceId()?.let { id -> open.machine.getDevice(open.account.userId, id, 0u)?.displayName?.let(::visible)?.takeIf { it.isNotBlank() }?.take(80) ?: id }

    private fun learn() {
        val open = open ?: return
        val verified = open.machine.getDevice(open.account.userId, open.device, 0u)?.crossSigningTrusted == true
        tell { it.copy(available = true, verified = verified) }
    }

    // The account's signing key

    /** The key that vouches for the person's devices, if this one is verified and has been given it. */
    suspend fun signingKey(): ByteArray? {
        if (!available || !started) return null
        return alone { if (open?.machine?.getDevice(open!!.account.userId, open!!.device, 0u)?.crossSigningTrusted != true) null else open?.machine?.exportCrossSigningKeys()?.selfSigningKey?.let(::bytes64) }
    }

    /** Verifies this device with the account's signing keys, which the recovery key opened. */
    suspend fun vouch(account: MatrixAccount, master: String?, selfSigning: String, userSigning: String?) {
        if (!available) return
        alone {
            val open = machine(account)
            flush(open)
            // It checks that these are the ones the account shows everyone.
            open.machine.importCrossSigningKeys(CrossSigningKeyExport(master, selfSigning, userSigning))
            if (open.machine.getDevice(account.userId, open.device, 0u)?.crossSigningTrusted != true) {
                sign(account, open.machine.verifyDevice(account.userId, open.device).body)
                // What the account shows now, with that signature.
                send(open, Request.KeysQuery("after-signing", listOf(account.userId)))
            }
            learn()
        }
    }

    companion object {
        /** Where the key to the library's own storage is kept, among the API keys. */
        const val STORE_KEY = "#matrix-device"
        /** Seconds for a push, a cold start and a first sync. */
        private const val PHONE_WAKES = 12
        private const val MISMATCH = "m.mismatched_sas"
        private val METHODS = listOf("m.sas.v1")
        private val DECRYPTION = DecryptionSettings(TrustRequirement.CROSS_SIGNED_OR_LEGACY)

        /** From the Matrix standard, in its order, so every app shows the same. */
        internal val EMOJI = "🐶 Dog|🐱 Cat|🦁 Lion|🐎 Horse|🦄 Unicorn|🐷 Pig|🐘 Elephant|🐰 Rabbit|🐼 Panda|🐓 Rooster|🐧 Penguin|🐢 Turtle|🐟 Fish|🐙 Octopus|🦋 Butterfly|🌷 Flower|🌳 Tree|🌵 Cactus|🍄 Mushroom|🌏 Globe|🌙 Moon|☁️ Cloud|🔥 Fire|🍌 Banana|🍎 Apple|🍓 Strawberry|🌽 Corn|🍕 Pizza|🎂 Cake|❤️ Heart|😀 Smiley|🤖 Robot|🎩 Hat|👓 Glasses|🔧 Spanner|🎅 Santa|👍 Thumbs Up|☂️ Umbrella|⌛ Hourglass|⏰ Clock|🎁 Gift|💡 Light Bulb|📕 Book|✏️ Pencil|📎 Paperclip|✂️ Scissors|🔒 Lock|🔑 Key|🔨 Hammer|☎️ Telephone|🏁 Flag|🚂 Train|🚲 Bicycle|✈️ Aeroplane|🚀 Rocket|🏆 Trophy|⚽ Ball|🎸 Guitar|🎺 Trumpet|🔔 Bell|⚓ Anchor|🎧 Headphones|📁 Folder|📌 Pin"
            .split('|').map { CheckEmoji(it.substringBefore(' '), it.substringAfter(' ')) }
    }
}
