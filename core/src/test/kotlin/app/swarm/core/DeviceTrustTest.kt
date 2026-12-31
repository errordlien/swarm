package app.swarm.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.matrix.rustcomponents.sdk.crypto.DeviceLists
import org.matrix.rustcomponents.sdk.crypto.OlmMachine
import org.matrix.rustcomponents.sdk.crypto.OutgoingVerificationRequest
import org.matrix.rustcomponents.sdk.crypto.RequestType
import org.matrix.rustcomponents.sdk.crypto.SasState
import uniffi.matrix_sdk_crypto.DecryptionSettings
import uniffi.matrix_sdk_crypto.TrustRequirement
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import org.matrix.rustcomponents.sdk.crypto.Request as Wanted

/**
 * Real devices on a real homeserver. Needs the library from build-crypto.sh in
 * SWARM_CRYPTO_DIR, and a Synapse anyone can register on in SWARM_TEST_HOMESERVER.
 */
class DeviceTrustTest {
    @get:Rule val folder = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server: String? = System.getenv("SWARM_TEST_HOMESERVER")
    private val user = "u" + Random.nextInt(1_000_000_000)
    private val matrix = Matrix(OkHttpClient())
    private val storage = (Json.parseToJsonElement(javaClass.getResource("/settings-sync-vectors.json")!!.readText()) as JsonObject)["secretStorage"] as JsonObject
    private val recovery = storage.text("recoveryKey")!!

    @After fun end() = scope.cancel()

    private fun register() {
        val body = """{"username":"$user","password":"right","inhibit_login":true,"auth":{"type":"m.login.dummy"}}"""
        OkHttpClient().newCall(Request.Builder().url("$server/_matrix/client/v3/register").post(body.toRequestBody("application/json".toMediaType())).build()).execute().use { assertEquals(200, it.code) }
    }

    private suspend fun signIn(name: String) = matrix.signIn(matrix.find(server!!), user, "right", name)

    private class Secrets : SecretStore {
        @Volatile var text: String? = null
        override fun read() = text
        override fun write(text: String) { this.text = text }
    }

    private inner class Swarm(private val name: String, private val at: String = server!!) {
        val secrets = Secrets()
        private val store = ChatStore(folder.newFolder(name))
        private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var app = SwarmController(store, secrets, scope, usualName = name, second = 50)
        val state get() = app.state.value
        suspend fun signIn() {
            app.state.first { it.loaded }
            // That has a test of its own.
            app.linkByItself(false)
            assertNull(app.signInTo(app.findHomeserver(at), user, "right") { false }.result())
        }
        suspend fun until(what: String, test: (SwarmState) -> Boolean) = assertNotNull("$name $what: ${state.trust} ${state.sync} ${state.alert}", withTimeoutOrNull(20_000) { app.state.first(test) })
        suspend fun untilStep(step: DeviceCheck.Step) = until("$step") { it.trust.check?.step == step }
        suspend fun restart() {
            scope.cancel()
            delay(300)
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            app = SwarmController(store, secrets, scope, usualName = name, second = 50)
        }
        fun stop() = scope.cancel()
    }

    /** Nectar or Element, as far as this goes: the same library, and the account's keys. */
    private inner class Other(val account: MatrixAccount) {
        val machine = OlmMachine(account.userId, account.deviceId!!, folder.newFolder().path, null)
        private var since: String? = null

        private suspend fun send(request: Wanted) {
            fun done(id: String, type: RequestType, answer: String) = machine.markRequestAsSent(id, type, answer)
            when (request) {
                is Wanted.KeysUpload -> done(request.requestId, RequestType.KEYS_UPLOAD, matrix.post(account, request.body, "keys", "upload"))
                is Wanted.KeysQuery -> done(request.requestId, RequestType.KEYS_QUERY, matrix.post(account, """{"device_keys":{"${account.userId}":[]}}""", "keys", "query"))
                is Wanted.KeysClaim -> done(request.requestId, RequestType.KEYS_CLAIM, matrix.post(account, """{"one_time_keys":${Json.encodeToString(request.oneTimeKeys)}}""", "keys", "claim"))
                is Wanted.ToDevice -> done(request.requestId, RequestType.TO_DEVICE, matrix.toDevice(account, request.eventType, request.requestId, request.body))
                is Wanted.SignatureUpload -> done(request.requestId, RequestType.SIGNATURE_UPLOAD, matrix.post(account, request.body, "keys", "signatures", "upload"))
                else -> Unit
            }
        }

        suspend fun send(request: OutgoingVerificationRequest?) { (request as? OutgoingVerificationRequest.ToDevice)?.let { matrix.toDevice(account, it.eventType, it.requestId, it.body) } }

        suspend fun sync() {
            val news = matrix.changes(account, listOf("none"), since, 200)
            since = news.next
            machine.receiveSyncChanges("{\"events\":${JsonArray(news.toDevice)}}", DeviceLists(listOf(account.userId), emptyList()), news.keyCounts!!.mapValues { (it.value as JsonPrimitive).content.toInt() }, null, news.next, DecryptionSettings(TrustRequirement.UNTRUSTED))
            repeat(4) { machine.outgoingRequests().forEach { send(it) } }
        }

        /** What a first device does: makes the account's keys, and keeps them behind the recovery key. */
        suspend fun setUp(store: Boolean = true) {
            machine.updateTrackedUsers(listOf(account.userId))
            sync()
            val made = machine.bootstrapCrossSigning()
            made.uploadKeysRequest?.let { send(it) }
            val keys = made.uploadSigningKeysRequest
            matrix.post(account, """{"master_key":${keys.masterKey},"self_signing_key":${keys.selfSigningKey},"user_signing_key":${keys.userSigningKey}}""", "keys", "device_signing", "upload")
            matrix.post(account, made.uploadSignatureRequest.body, "keys", "signatures", "upload")
            sync()
            if (!store) return
            val id = storage.text("keyId")!!
            matrix.put(account, "m.secret_storage.key.$id", storage["keyDescription"] as JsonObject)
            val key = RecoveryKey.read(recovery)!!
            val all = machine.exportCrossSigningKeys()!!
            for ((name, secret) in mapOf("master" to all.masterKey, "self_signing" to all.selfSigningKey, "user_signing" to all.userSigningKey)) {
                matrix.put(account, "m.cross_signing.$name", JsonObject(mapOf("encrypted" to JsonObject(mapOf(id to key.encrypt("m.cross_signing.$name", secret!!))))))
            }
            matrix.put(account, "m.secret_storage.default_key", JsonObject(mapOf("key" to JsonPrimitive(id))))
        }

        /** Accepts the first request that comes, and compares with [shown]. */
        suspend fun answer(shown: suspend () -> List<CheckEmoji>, same: Boolean = true) {
            val request = generateSequence { runBlocking { sync(); machine.getVerificationRequests(account.userId).firstOrNull { !it.weStarted() && !it.isCancelled() } } ?: Unit }.take(80).firstNotNullOf { it as? org.matrix.rustcomponents.sdk.crypto.VerificationRequest }
            send(request.accept(listOf("m.sas.v1")))
            var accepted = false
            var confirmed = false
            repeat(100) {
                sync()
                val sas = machine.getVerification(account.userId, request.flowId())?.asSas() ?: return@repeat
                if (!accepted) { accepted = true; send(sas.accept()) }
                val state = sas.state()
                if (state is SasState.KeysExchanged && !confirmed) {
                    confirmed = true
                    assertEquals(state.emojis!!.map { DeviceTrust.EMOJI[it] }, shown())
                    if (!same) return send(sas.cancel("m.mismatched_sas"))
                    val said = sas.confirm()!!
                    said.signatureRequest?.let { matrix.post(account, it.body, "keys", "signatures", "upload") }
                    said.requests.forEach { send(it) }
                }
                if (state is SasState.Done) return
            }
            throw AssertionError("Didn't finish.")
        }
    }

    private suspend fun Swarm.emoji(): List<CheckEmoji> { untilStep(DeviceCheck.Step.COMPARE); return state.trust.check!!.emoji }

    /** Keeps the other app answering, as it would in the background. */
    private suspend fun Other.syncUntil(what: String, test: () -> Boolean) {
        withTimeoutOrNull(20_000) { while (!test()) sync() } ?: throw AssertionError(what)
    }

    private fun ready() {
        assumeTrue(System.getProperty("jna.library.path") != null)
        assumeTrue(server != null)
        register()
    }

    @Test fun `the library loads and has every emoji`() {
        assumeTrue(System.getProperty("jna.library.path") != null)
        assertTrue(org.matrix.rustcomponents.sdk.crypto.version().isNotBlank())
        val machine = OlmMachine("@a:b.c", "D", folder.newFolder().path, "x")
        assertTrue(machine.outgoingRequests().isNotEmpty())
        machine.destroy()
        assertEquals(64, DeviceTrust.EMOJI.size)
        assertEquals(CheckEmoji("🐶", "Dog"), DeviceTrust.EMOJI[0])
        assertEquals(CheckEmoji("📌", "Pin"), DeviceTrust.EMOJI[63])
    }

    @Test fun `shared settings key`() {
        val key = SettingsKey(randomBytes(32))
        val signing = randomBytes(32)
        val closed = SharedKey.close(key, signing, "@a:b")
        assertEquals(key.id, SharedKey.open(closed, signing, "@a:b")!!.id)
        assertNull(SharedKey.open(closed, signing, "@b:b"))
        assertNull(SharedKey.open(closed, randomBytes(32), "@a:b"))
    }

    @Test fun `verified by another app, a new Swarm needs no recovery key`() = runBlocking {
        ready()
        val nectar = Other(signIn("Nectar"))
        nectar.setUp()
        val pc = Swarm("pc")
        pc.signIn()
        pc.until("locked") { it.sync.lock == SettingsLock.LOCKED && it.trust.available }
        pc.app.setInstructions("Be brief.")
        // Nothing that would make other people's apps complain, until the person wants it.
        nectar.sync()
        assertEquals(1, nectar.machine.getUserDevices(nectar.account.userId, 0u).size)

        // Nectar is open meanwhile.
        val answering = scope.async { nectar.answer({ pc.emoji().also { assertEquals("Nectar", pc.state.trust.check!!.device); pc.app.confirmCheck() } }) }
        pc.app.checkDevice()
        pc.until("asked") { it.trust.check != null }
        answering.await()
        nectar.syncUntil("pc is done") { pc.state.trust.check?.step == DeviceCheck.Step.DONE }
        nectar.syncUntil("pc is open") { pc.state.trust.verified && pc.state.sync.lock == SettingsLock.OPEN }
        pc.app.leaveCheck()
        assertNull(pc.state.trust.check)

        // It lasts, and nothing of it is readable in the account.
        pc.restart()
        pc.until("still verified") { it.trust.verified && it.sync.lock == SettingsLock.OPEN }

        // One Swarm vouches for the next.
        val phone = Swarm("phone")
        phone.signIn()
        phone.until("locked") { it.sync.lock == SettingsLock.LOCKED }
        phone.app.checkDevice()
        pc.untilStep(DeviceCheck.Step.ASKED)
        assertEquals("Swarm on phone", pc.state.trust.check!!.device)
        pc.app.acceptCheck()
        assertEquals(pc.emoji(), phone.emoji())
        phone.app.confirmCheck(); pc.app.confirmCheck()
        phone.untilStep(DeviceCheck.Step.DONE); pc.untilStep(DeviceCheck.Step.DONE)
        phone.until("settings came") { it.trust.verified && it.settings.instructions == "Be brief." }

        // Signing out takes the keys along.
        phone.app.signOutOfMatrix()
        phone.until("out") { it.settings.hive == null && !it.trust.verified }
        delay(300)
        assertFalse(DeviceTrust.STORE_KEY in phone.secrets.text!!)
        phone.stop(); pc.stop()
    }

    @Test fun `a recovery key verifies too, and emoji that differ share nothing`() = runBlocking {
        ready()
        val nectar = Other(signIn("Nectar"))
        nectar.setUp()
        val pc = Swarm("pc")
        pc.signIn()
        pc.until("locked") { it.sync.lock == SettingsLock.LOCKED }
        pc.app.unlockSettings(recovery)
        pc.until("verified") { it.trust.verified && it.sync.lock == SettingsLock.OPEN }
        nectar.sync()
        assertTrue(nectar.machine.getUserDevices(nectar.account.userId, 0u).all { it.crossSigningTrusted })

        val phone = Swarm("phone")
        phone.signIn()
        phone.until("locked") { it.sync.lock == SettingsLock.LOCKED }
        phone.app.checkDevice()
        pc.untilStep(DeviceCheck.Step.ASKED)
        pc.app.acceptCheck()
        phone.emoji(); pc.emoji()
        pc.app.leaveCheck(different = true)
        phone.untilStep(DeviceCheck.Step.FAILED); pc.untilStep(DeviceCheck.Step.FAILED)
        delay(500)
        assertFalse(phone.state.trust.verified)
        assertEquals(SettingsLock.LOCKED, phone.state.sync.lock)

        // Turned down, then done after all.
        phone.app.leaveCheck(); pc.app.leaveCheck()
        phone.app.checkDevice()
        pc.untilStep(DeviceCheck.Step.ASKED)
        pc.app.leaveCheck()
        phone.untilStep(DeviceCheck.Step.FAILED)
        phone.app.checkDevice()
        pc.untilStep(DeviceCheck.Step.ASKED)
        pc.app.acceptCheck()
        phone.emoji(); pc.emoji()
        pc.app.confirmCheck(); phone.app.confirmCheck()
        phone.until("open") { it.trust.verified && it.sync.lock == SettingsLock.OPEN }
        phone.stop(); pc.stop()
    }

    @Test fun `a sleeping phone is woken, and asked again once it knows this device`() = runBlocking {
        ready()
        val nectar = Other(signIn("Nectar"))
        nectar.setUp()
        nectar.sync()
        val pushes = AtomicInteger()
        val gateway = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/_matrix/push/v1/notify") { call ->
                if ("\"nectar_wake\":\"verify\"" in call.requestBody.readBytes().decodeToString()) pushes.incrementAndGet()
                val answer = "{\"rejected\":[]}".toByteArray()
                call.sendResponseHeaders(200, answer.size.toLong())
                call.responseBody.use { it.write(answer) }
            }
            start()
        }
        val pusher = """{"kind":"http","app_id":"app.nectar.android.fcm","pushkey":"phone","app_display_name":"Nectar","device_display_name":"Phone","lang":"en","data":{"url":"http://127.0.0.1:${gateway.address.port}/_matrix/push/v1/notify","default_payload":{"nectar_account":"main"}}}"""
        matrix.post(nectar.account, pusher, "pushers", "set")
        val pc = Swarm("pc")
        pc.signIn()
        pc.until("locked") { it.sync.lock == SettingsLock.LOCKED && it.trust.available }
        pc.app.checkDevice()
        pc.until("notified") { it.trust.check?.phoneNotified == true }
        val first = pc.state.trust.check!!.id
        // Hears of the PC and what it asked all at once.
        nectar.sync()
        pc.until("asked again") { it.trust.check?.let { c -> c.id != first && c.step == DeviceCheck.Step.WAITING } == true }
        val answering = scope.async { nectar.answer({ pc.emoji().also { pc.app.confirmCheck() } }) }
        answering.await()
        nectar.syncUntil("pc is verified") { pc.state.trust.verified }
        assertEquals(2, pushes.get())
        pc.stop()
        gateway.stop(0)
    }

    @Test fun `without a recovery key, emoji are enough`() = runBlocking {
        ready()
        val nectar = Other(signIn("Nectar"))
        nectar.setUp(store = false)
        val pc = Swarm("pc")
        pc.signIn()
        pc.until("no recovery") { it.sync.lock == SettingsLock.NO_RECOVERY && it.trust.available }
        val answering = scope.async { nectar.answer({ pc.emoji().also { pc.app.confirmCheck() } }) }
        pc.app.checkDevice()
        answering.await()
        nectar.syncUntil("pc is open") { pc.state.trust.verified && pc.state.sync.lock == SettingsLock.OPEN }
        pc.stop()
    }

    @Test fun `a device nobody vouches for isn't asked`() = runBlocking {
        ready()
        Other(signIn("Nectar")).setUp()
        val pc = Swarm("pc")
        val phone = Swarm("phone")
        pc.signIn(); phone.signIn()
        pc.app.checkDevice()
        pc.app.leaveCheck()
        phone.app.checkDevice()
        delay(3_000)
        assertNull(pc.state.trust.check)
        assertEquals(DeviceCheck.Step.WAITING, phone.state.trust.check?.step)
        phone.stop(); pc.stop()
    }

    @Test fun `messages that don't get through are sent again, and settings still sync`() = runBlocking {
        ready()
        Other(signIn("Nectar")).setUp()
        val pc = Swarm("pc")
        pc.signIn()
        pc.until("locked") { it.sync.lock == SettingsLock.LOCKED }
        pc.app.unlockSettings(recovery)
        pc.until("verified") { it.trust.verified }
        val left = AtomicInteger(0)
        val flaky = flaky { "sendToDevice" in it && left.getAndDecrement() > 0 }
        val phone = Swarm("phone", "http://127.0.0.1:${flaky.address.port}")
        phone.signIn()
        phone.until("locked") { it.sync.lock == SettingsLock.LOCKED }
        phone.app.checkDevice()
        pc.untilStep(DeviceCheck.Step.ASKED)
        pc.app.acceptCheck()
        phone.emoji(); pc.emoji()
        // More than it tries by itself after the tap.
        left.set(5)
        phone.app.confirmCheck()
        pc.app.setInstructions("Be brief.")
        pc.app.confirmCheck()
        phone.until("open") { it.trust.verified && it.settings.instructions == "Be brief." }
        phone.untilStep(DeviceCheck.Step.DONE); pc.untilStep(DeviceCheck.Step.DONE)
        assertTrue(left.get() <= 0)
        phone.stop(); pc.stop()
        flaky.stop(0)
    }

    /** The homeserver, over a line that drops the requests [drop] picks by their path. */
    private fun flaky(drop: (String) -> Boolean): HttpServer {
        val client = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
        return HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newCachedThreadPool()
            createContext("/") { call ->
                val body = call.requestBody.readBytes()
                if (drop(call.requestURI.path)) return@createContext call.close()
                val request = Request.Builder().url(server + call.requestURI).method(call.requestMethod, if (call.requestMethod == "GET") null else body.toRequestBody("application/json".toMediaType()))
                call.requestHeaders.getFirst("Authorization")?.let { request.header("Authorization", it) }
                client.newCall(request.build()).execute().use {
                    val answer = it.body.bytes()
                    // Synapse names itself, which would go around this.
                    val text = answer.decodeToString().replace(server!!, "http://127.0.0.1:${address.port}").encodeToByteArray()
                    call.responseHeaders.add("Content-Type", "application/json")
                    call.sendResponseHeaders(it.code, if (text.isEmpty()) -1 else text.size.toLong())
                    call.responseBody.use { out -> out.write(text) }
                }
            }
            start()
        }
    }
}
