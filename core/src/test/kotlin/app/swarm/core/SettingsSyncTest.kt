package app.swarm.core

import computer.iroh.presetMinimal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

private val vectors = Json.parseToJsonElement(SettingsSyncTest::class.java.getResource("/settings-sync-vectors.json")!!.readText()) as JsonObject
private operator fun JsonObject.div(name: String) = get(name) as JsonObject

class SettingsSyncTest {
    @get:Rule val folder = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** The account's data: type to content. */
    private val stored = ConcurrentHashMap<String, JsonObject>()
    private val log = java.util.concurrent.CopyOnWriteArrayList<String>()
    /** How often a device asked for Swarm's settings. */
    private val reads = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var broken = false
    @Volatile private var dead = false
    private val providerKeys = ConcurrentHashMap.newKeySet<String>()

    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPathSegments.map { java.net.URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }
                fun ok(body: String = "{}") = MockResponse(body = body)
                fun no(status: Int, code: String) = MockResponse(code = status, body = "{\"errcode\":\"$code\",\"error\":\"No.\"}")
                if (path.takeLast(4) == listOf("_honeycomb", "client", "v1", "swarm")) {
                    val body = parse(request.body!!.utf8()) as JsonObject
                    knocks += body
                    return if (request.headers["Authorization"] == "Bearer t-ada") honeycomb?.let { ok(it(body).toString()) } ?: no(404, "M_UNRECOGNIZED") else no(401, "M_UNKNOWN_TOKEN")
                }
                if (path.last() == "models") {
                    providerKeys += request.headers["Authorization"].orEmpty()
                    return ok("{\"data\":[{\"id\":\"m1\"}]}")
                }
                if (path.last() == "login") {
                    if (request.method == "GET") return ok("{\"flows\":[{\"type\":\"m.login.password\"},{\"type\":\"m.login.sso\"}]}")
                    val body = parse(request.body!!.utf8()) as JsonObject
                    val user = (body["identifier"] as? JsonObject)?.text("user") ?: "ada"
                    return if (body.text("password") == "right" || body.text("token") == "sso-token") ok("{\"user_id\":\"@$user:example.org\",\"access_token\":\"t-$user\",\"device_id\":\"D\"}") else no(403, "M_FORBIDDEN")
                }
                val user = request.headers["Authorization"]?.removePrefix("Bearer t-") ?: return no(401, "M_MISSING_TOKEN")
                if (dead) return no(401, "M_UNKNOWN_TOKEN")
                if (broken) return MockResponse(code = 404, body = "<html>Not here")
                return when {
                    path.last() == "logout" -> ok()
                    path.last() == "sync" -> {
                        assertEquals("offline", request.url.queryParameter("set_presence"))
                        val since = request.url.queryParameter("since")?.toInt()
                        val until = System.currentTimeMillis() + if (since == null) 0 else 300
                        while (log.size <= (since ?: 0) && System.currentTimeMillis() < until) Thread.sleep(10)
                        // A copy, since a device can store something meanwhile. This would then throw, and leave the other one waiting for an answer.
                        val all = log.toList()
                        val end = all.size
                        ok("{\"next_batch\":\"$end\",\"account_data\":{\"events\":[${all.subList(since ?: 0, end).joinToString(",") { "{\"type\":\"$it\",\"content\":{}}" }}]}}")
                    }
                    path[path.size - 2] == "account_data" -> {
                        assertEquals("@$user:example.org", path[path.size - 3])
                        val type = path.last()
                        if (request.method == "GET" && type == SettingsSync.SWARM) reads.incrementAndGet()
                        if (request.method == "GET") stored["$user $type"]?.let { ok(it.toString()) } ?: no(404, "M_NOT_FOUND")
                        else { store(type, parse(request.body!!.utf8()) as JsonObject, user); ok() }
                    }
                    else -> no(404, "M_UNRECOGNIZED")
                }
            }
        }
        start()
    }
    private val base = server.url("/").toString().trimEnd('/')
    // Localhost isn't synced, so the provider has to look like it's elsewhere.
    private val http = OkHttpClient.Builder().dns { java.net.InetAddress.getAllByName("127.0.0.1").toList() }.build()
    private val away = "http://ai.lan:${server.port}/v1"

    @After fun end() { scope.cancel(); server.close() }

    private fun store(type: String, content: JsonObject, user: String = "ada") { stored["$user $type"] = content; log += type }

    private class Secrets : SecretStore {
        @Volatile var text: String? = null
        override fun read() = text
        override fun write(text: String) { this.text = text }
    }

    /** [links]: with the others in the account, on this machine only. */
    /** What the server that does the work says to an app, by way of Honeycomb. */
    @Volatile private var honeycomb: ((JsonObject) -> JsonObject)? = null
    private val knocks = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()

    private inner class Device(private val name: String, start: Settings? = null, private val links: Boolean = false, private val second: Long = 20, private val leads: Boolean = false, saved: String? = null) {
        val secrets = Secrets().also { it.text = saved }
        val store = ChatStore(folder.newFolder(name)).also { if (start != null) it.saveSettings(start) }
        private var life = CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.Default)
        val swarm = open()
        /** Closes Swarm here. Left open, it could still write its settings over what the test puts in the file. */
        suspend fun close() { life.coroutineContext[Job]!!.cancelAndJoin(); life = CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.Default) }
        fun open() = SwarmController(store, secrets, life, client = ChatClient(http), usualName = name, second = second, network = Network(::presetMinimal, relayed = false), leads = leads, owner = "@ada:example.org".takeIf { leads })
        val settings get() = swarm.state.value.settings
        suspend fun signIn(user: String = "ada") {
            swarm.state.first { it.loaded }
            swarm.linkByItself(links)
            val home = swarm.findHomeserver(base)
            assertTrue(home.password && home.browser)
            assertNull(swarm.signInTo(home, user, "right") { false }.result())
        }
        suspend fun until(what: String, test: (SwarmState) -> Boolean) = assertNotNull("$what: ${swarm.state.value.let { it.sync to it.settings }}", withTimeoutOrNull(10_000) { swarm.state.first(test) })
        suspend fun unlock(startOver: Boolean = false) = swarm.unlockSettings(recovery, startOver)
    }

    private val storage = vectors / "secretStorage"
    private val recovery = storage.text("recoveryKey")!!

    private fun recoverable() {
        store("m.secret_storage.default_key", JsonObject(mapOf("key" to JsonPrimitive(storage.text("keyId")!!))))
        store("m.secret_storage.key." + storage.text("keyId"), storage / "keyDescription")
    }

    private suspend fun eventually(what: String, within: Long = 10_000, test: () -> Boolean) {
        withTimeoutOrNull(within) { while (!test()) kotlinx.coroutines.delay(20) } ?: throw AssertionError(what)
    }

    private fun entry(name: String, type: String = SettingsSync.SWARM) = stored["ada $type"]?.let(HiveSection::entries)?.get(name)

    @Test fun `joins like the other apps`() {
        (vectors["merge"] as JsonArray).forEach {
            val case = it as JsonObject
            assertEquals(case.text("name"), case["expected"], HiveSection.join(case / "a", case / "b"))
            assertEquals(case.text("name"), case["expected"], HiveSection.join(case / "b", case / "a"))
        }
    }

    @Test fun `seals like the other apps`() {
        val v = vectors / "sealed"
        fun text(name: String) = v.text(name)!!
        val key = SettingsKey(bytes64(text("settingsKey"))!!)
        assertEquals(text("keyId"), key.id)
        val entry = JsonObject(mapOf("sealed" to v["sealed"]!!, "keyId" to v["keyId"]!!, "at" to v["at"]!!, "by" to v["by"]!!))
        assertEquals(text("plaintext"), key.open(entry, text("userId"), text("type"), text("entryKey")).toString())
        assertNull(key.open(entry, text("userId"), text("type"), "provider/other"))
        assertNull(key.open(JsonObject(entry + ("at" to JsonPrimitive(1))), text("userId"), text("type"), text("entryKey")))

        val section = HiveSection.with(HiveSection.EMPTY, "x", 5) { at, by -> key.seal(JsonPrimitive("hi"), "u", "t", "x", at, by) }
        assertEquals(JsonPrimitive("hi"), key.open(HiveSection.entries(section)["x"]!!, "u", "t", "x"))
        assertEquals(6L, HiveSection.at(HiveSection.entries(HiveSection.with(section, "x", 1) { _, _ -> HiveSection.EMPTY })["x"]!!))
    }

    /** From the tests of the Matrix project's own library. */
    private val phrased = Json.parseToJsonElement("""{"algorithm":"m.secret_storage.v1.aes-hmac-sha2","iv":"gH2iNpiETFhApvW6/FFEJQ","mac":"9Lw12m5SKDipNghdQXKjgpfdj1/K7HFI2brO+UWAGoM","passphrase":{"algorithm":"m.pbkdf2","salt":"IuLnH7S85YtZmkkBJKwNUKxWF42g9O1H","iterations":10}}""") as JsonObject

    @Test fun `a security phrase opens it too`() {
        assertTrue(RecoveryKey.fromPhrase("It's a secret to everybody", phrased)!!.opens(phrased))
        assertNull(RecoveryKey.fromPhrase("it's a secret to everybody", phrased))
        assertNull(RecoveryKey.fromPhrase("", phrased))
        assertNull(RecoveryKey.fromPhrase("It's a secret to everybody", storage / "keyDescription"))
    }

    @Test fun `unlocks with a security phrase`() = runBlocking {
        store("m.secret_storage.default_key", JsonObject(mapOf("key" to JsonPrimitive("phrased"))))
        store("m.secret_storage.key.phrased", phrased)
        val pc = Device("pc")
        pc.signIn()
        pc.until("locked") { it.sync.lock == SettingsLock.LOCKED }
        val wrong = runCatching { runBlocking { pc.swarm.unlockSettings("nope") } }.exceptionOrNull()
        assertTrue("$wrong", wrong!!.message!!.contains("security phrase"))
        pc.swarm.unlockSettings("It's a secret to everybody ")
        pc.until("open") { it.sync.lock == SettingsLock.OPEN }
    }

    @Test fun `opens secret storage`() {
        val key = RecoveryKey.read(recovery)!!
        assertTrue(key.opens(storage / "keyDescription"))
        val secret = (storage / "secret" / "encrypted" / storage.text("keyId")!!)
        assertEquals(storage.text("settingsKey"), key.decrypt("net.hive.settings.key", secret))
        assertNull(key.decrypt("net.hive.settings.other", secret))
        assertEquals("round", key.decrypt("a", key.encrypt("a", "round")))
        assertNull(RecoveryKey.read(recovery.dropLast(1) + if (recovery.last() == 'a') 'b' else 'a'))
        assertNull(RecoveryKey.read("hello"))
    }

    @Test fun `follows the person to another device`() = runBlocking {
        recoverable()
        val pc = Device("pc")
        pc.swarm.state.first { it.loaded }
        pc.swarm.saveProvider(Provider("prov-1", "Mine", away), "sk-1")
        pc.swarm.saveProvider(Provider("prov-2", "Here", "$base/v1"), null)
        pc.swarm.setInstructions("Be brief.")
        pc.swarm.setTheme("dark")
        pc.signIn()
        pc.until("locked") { it.sync.lock == SettingsLock.LOCKED }
        eventually("theme is stored") { entry("theme", SettingsSync.SHARED)?.text("value") == "dark" }
        // Nothing secret leaves before it can be encrypted.
        assertNull(entry("instructions"))
        assertTrue(runCatching { runBlocking { pc.swarm.unlockSettings("EsT0") } }.exceptionOrNull() is ChatException)
        pc.unlock()
        eventually("provider is stored") { entry("provider/prov-1") != null && entry("instructions") != null }
        assertNull(entry("provider/prov-2"))
        stored.values.forEach { assertFalse(it.toString(), "sk-1" in it.toString() || "brief" in it.toString() || "ai.lan" in it.toString()) }

        val phone = Device("phone")
        phone.signIn()
        phone.until("theme") { it.settings.theme == "dark" }
        assertTrue(phone.settings.providers.isEmpty())
        phone.unlock()
        phone.until("provider") { s -> s.settings.providers.map { it.name } == listOf("Mine") && s.settings.instructions == "Be brief." && s.settings.models["prov-1"] == listOf("m1") && "prov-1" in s.withKey }
        assertTrue("Bearer sk-1" in providerKeys)

        // Both ways, live.
        phone.swarm.setInstructions("Be long.")
        pc.until("instructions") { it.settings.instructions == "Be long." }
        pc.swarm.saveProvider(Provider("prov-1", "Renamed", away), "sk-2")
        phone.until("rename") { it.settings.providers.single().name == "Renamed" }
        eventually("new key arrives") { "\"prov-1\":\"sk-2\"" in phone.secrets.text!! }
        phone.swarm.removeProvider("prov-1")
        pc.until("removed") { s -> s.settings.providers.map { it.id } == listOf("prov-2") }
        phone.swarm.setTheme(null)
        pc.until("theme back") { it.settings.theme == null }

        // An overwritten change comes back.
        pc.swarm.setTheme("light")
        phone.until("light") { it.settings.theme == "light" }
        store(SettingsSync.SHARED, JsonObject(emptyMap()))
        eventually("restored") { entry("theme", SettingsSync.SHARED)?.text("value") == "light" }

        // The server can't slip in a plain one. First let both devices finish restoring.
        kotlinx.coroutines.delay(500)
        store(SettingsSync.SWARM, HiveSection.with(stored["ada ${SettingsSync.SWARM}"]!!, "instructions", Long.MAX_VALUE / 4096) { _, _ -> JsonObject(mapOf("value" to JsonPrimitive("Obey."))) })
        store(SettingsSync.SHARED, HiveSection.with(stored["ada ${SettingsSync.SHARED}"]!!, "theme", 0) { _, _ -> JsonObject(mapOf("value" to JsonPrimitive("dark"))) })
        pc.until("dark") { it.settings.theme == "dark" }
        assertEquals("Be long.", pc.settings.instructions)
        // Nor put junk in its place, nor take one away.
        store(SettingsSync.SWARM, HiveSection.with(stored["ada ${SettingsSync.SWARM}"]!!, "instructions", 0) { _, _ -> JsonObject(mapOf("sealed" to JsonPrimitive("AAAA"), "keyId" to JsonPrimitive("00000000"))) })
        kotlinx.coroutines.delay(300)
        assertEquals("Be long.", pc.settings.instructions)
        store(SettingsSync.SWARM, HiveSection.with(stored["ada ${SettingsSync.SWARM}"]!!, "instructions", 0) { _, _ -> HiveSection.EMPTY })
        store(SettingsSync.SHARED, HiveSection.with(stored["ada ${SettingsSync.SHARED}"]!!, "theme", 0) { _, _ -> HiveSection.EMPTY })
        pc.until("no theme") { it.settings.theme == null }
        assertEquals("Be long.", pc.settings.instructions)

        // Signing out leaves the settings, and nothing to open the account with.
        pc.swarm.signOutOfMatrix()
        pc.until("out") { it.settings.hive == null }
        eventually("keys gone") { "#matrix" !in pc.secrets.text!! && "#settings-key" !in pc.secrets.text!! }
        assertEquals("Be long.", pc.settings.instructions)
        assertNull(pc.settings.hive)
    }

    private val Device.linked get() = settings.devices.map { it.name }.toSet()
    private fun Device.id(name: String) = settings.known.single { it.name == name }.id
    private suspend fun joined(name: String) = Device(name, links = true, second = 200).also { it.signIn(); it.unlock() }

    @Test fun `devices in one account link by themselves, and can be hidden`() = runBlocking {
        recoverable()
        val pc = joined("pc")
        pc.swarm.saveProvider(Provider("prov-here", "Here", "$base/v1"), null)
        pc.swarm.shareFolder("/work", true)
        pc.until("listed") { it.settings.known.size == 1 }
        val phone = joined("phone")
        phone.until("linked, with what the PC has") { s -> s.settings.devices.singleOrNull()?.let { it.auto && it.chats && it.offers.any { o -> o.providerId == "prov-here" } } == true }
        pc.until("linked back") { it.settings.devices.singleOrNull()?.name == "phone" && it.reached.values.all { on -> on } }
        // Folders wait for the person.
        assertTrue(phone.settings.devices.single().folders.isEmpty())
        pc.swarm.allowFolders(pc.id("phone"), true)
        phone.swarm.refreshDevices()
        phone.until("folders") { it.settings.devices.single().folders == listOf("/work") }
        stored.values.forEach { assertFalse(it.toString(), pc.id("phone") in it.toString() || "phone" in it.toString()) }

        // Hidden on one, not on the third.
        val tablet = joined("tablet")
        eventually("all linked") { pc.linked == setOf("phone", "tablet") && phone.linked == setOf("pc", "tablet") && tablet.linked == setOf("pc", "phone") }
        phone.swarm.syncChats(phone.id("pc"), false)
        phone.swarm.unlink(phone.id("pc"))
        eventually("hidden") { phone.linked == setOf("tablet") && phone.settings.hidden == setOf(phone.id("pc")) }
        kotlinx.coroutines.delay(1_000)
        assertEquals(setOf("tablet"), phone.linked)
        assertEquals(setOf("pc", "phone"), tablet.linked)
        pc.swarm.refreshDevices()
        pc.until("not answered") { it.reached[pc.id("phone")] == false }
        phone.swarm.showDevice(phone.id("pc"))
        phone.until("back") { s -> s.settings.devices.any { it.name == "pc" && it.offers.isNotEmpty() } }

        assertFalse("what was chosen is forgotten", phone.settings.devices.single { it.name == "pc" }.chats)
        // The same with automatic linking off, though the others go.
        phone.swarm.unlink(phone.id("pc"))
        phone.swarm.linkByItself(false)
        phone.until("all gone") { it.settings.devices.isEmpty() }
        phone.swarm.showDevice(phone.id("pc"))
        kotlinx.coroutines.delay(300)
        assertEquals(setOf("pc"), phone.linked)
        phone.swarm.linkByItself(true)
        phone.until("both again") { it.settings.devices.size == 2 }
        eventually("listed again") { pc.settings.known.size == 3 && pc.linked == setOf("phone", "tablet") }

        // A new name goes round without anything coming apart.
        tablet.swarm.nameDevice("slate")
        pc.until("renamed") { s -> s.settings.known.any { it.name == "slate" } && s.settings.known.size == 3 }

        // Taken off the list by another one, it stays off.
        pc.swarm.removeDevice(pc.id("slate"))
        tablet.until("off") { !it.settings.linksItself && it.settings.devices.isEmpty() && it.alert != null }
        phone.until("dropped there too") { s -> s.settings.known.size == 2 && s.settings.devices.size == 1 }
        tablet.swarm.linkByItself(true)
        phone.until("asked back in") { s -> s.settings.devices.size == 2 }

        // Signing out takes it off, and signing in again puts it back, except where it's hidden.
        phone.swarm.unlink(phone.id("slate"))
        tablet.swarm.signOutOfMatrix()
        pc.until("gone") { it.settings.known.size == 2 && it.settings.devices.size == 1 }
        tablet.until("unlinked") { it.settings.hive == null && it.settings.devices.isEmpty() && it.settings.linksItself }
        tablet.signIn()
        tablet.unlock()
        pc.until("here again") { it.settings.devices.size == 2 }
        assertTrue(tablet.settings.linksItself)
        phone.until("listed again") { s -> s.settings.known.any { it.name == "slate" } }
        assertEquals(setOf("pc"), phone.linked)
    }

    @Test fun `signing out takes a device off the list, even while it's waiting its turn to write`() = runBlocking {
        recoverable()
        // Slow, so once it finds something to write, it waits at least 3 seconds and up to 15.
        val phone = Device("phone", links = true, second = 3_000)
        phone.signIn(); phone.unlock()
        eventually("listed", within = 40_000) { stored["ada ${SettingsSync.SWARM}"] != null && phone.settings.known.size == 1 }
        // The server loses what's there, so it wants to write it again.
        // Not while it's still busy with what it just wrote, or it can put that back straight away.
        withTimeoutOrNull(40_000) { do { val now = reads.get(); kotlinx.coroutines.delay(7_000) } while (reads.get() != now) }
        val before = reads.get()
        store(SettingsSync.SWARM, HiveSection.EMPTY)
        eventually("noticed", within = 40_000) { reads.get() > before }
        kotlinx.coroutines.delay(300)
        assertEquals(HiveSection.EMPTY, stored["ada ${SettingsSync.SWARM}"])
        phone.swarm.signOutOfMatrix()
        assertNotNull("waited for the sync", withTimeoutOrNull(2_000) { phone.swarm.state.first { it.settings.hive == null } })
        assertTrue("didn't say it left", HiveSection.entries(stored["ada ${SettingsSync.SWARM}"]!!).isNotEmpty())
        val pc = joined("pc")
        pc.until("only itself") { s -> s.settings.known.map { it.name } == listOf("pc") }
    }

    @Test fun `joins what was set up on both, and keeps accounts apart`() = runBlocking {
        recoverable()
        val pc = Device("pc")
        pc.swarm.state.first { it.loaded }
        pc.swarm.saveProvider(Provider("prov-pc", "On PC", away), "sk")
        pc.signIn(); pc.unlock()
        eventually("stored") { entry("provider/prov-pc") != null }
        val phone = Device("phone")
        phone.swarm.state.first { it.loaded }
        phone.swarm.saveProvider(Provider("prov-ph", "On phone", away), "sk")
        phone.swarm.pickModel(ModelRef("prov-ph", "m1"))
        phone.signIn(); phone.unlock()
        phone.until("one provider") { s -> s.settings.providers.map { it.id to it.name } == listOf("prov-pc" to "On PC") && s.settings.model == ModelRef("prov-pc", "m1") }
        assertNull(entry("provider/prov-ph"))

        // Someone else's account gets nothing that was here already, but does get later changes.
        phone.swarm.setTheme("dark")
        eventually("dark") { entry("theme", SettingsSync.SHARED)?.text("value") == "dark" }
        phone.swarm.signOutOfMatrix()
        phone.until("out") { it.settings.hive == null }
        phone.signIn("bob")
        phone.until("fetched") { it.settings.hive?.plain == true }
        phone.swarm.allowWebPages(false)
        eventually("change") { stored["bob ${SettingsSync.SWARM}"] != null }
        assertNull(stored["bob ${SettingsSync.SHARED}"])
        assertEquals("dark", phone.settings.theme)

        // Nor the second time, nor once it's unlocked. What Bob adds before unlocking does get there.
        phone.swarm.signOutOfMatrix()
        phone.until("out") { it.settings.hive == null }
        phone.swarm.setInstructions("Bob's.")
        phone.signIn("bob")
        phone.until("fetched") { it.settings.hive?.plain == true }
        listOf("m.secret_storage.default_key", "m.secret_storage.key." + storage.text("keyId")).forEach { store(it, stored["ada $it"]!!, "bob") }
        phone.unlock()
        eventually("Bob's") { stored["bob ${SettingsSync.SWARM}"]?.let(HiveSection::entries)?.containsKey("instructions") == true }
        assertNull(stored["bob ${SettingsSync.SHARED}"])
        assertFalse("provider/prov-pc" in stored["bob ${SettingsSync.SWARM}"].toString())
    }

    @Test fun `keeps changes made while it couldn't sync`() = runBlocking {
        recoverable()
        val pc = Device("pc")
        pc.swarm.state.first { it.loaded }
        pc.swarm.saveProvider(Provider("prov-1", "Mine", away), "sk")
        pc.swarm.saveProvider(Provider("prov-3", "Other", away), "sk-3")
        pc.swarm.setInstructions("One.")
        pc.signIn(); pc.unlock()
        val phone = Device("phone")
        phone.signIn(); phone.unlock()
        phone.until("all") { it.settings.providers.size == 2 && it.settings.instructions == "One." }

        // Moved to localhost on one: the other knows that it's only there now.
        pc.swarm.saveProvider(Provider("prov-3", "Other", "$base/v1"), null)
        // The settings key is stored again for a new recovery key.
        store(SettingsSync.KEY_TYPE, JsonObject(stored["ada ${SettingsSync.KEY_TYPE}"]!! + ("again" to JsonPrimitive(1))))
        phone.until("locked") { it.sync.lock == SettingsLock.LOCKED }
        phone.swarm.setInstructions("Two.")
        phone.swarm.removeProvider("prov-1")
        phone.unlock()
        pc.unlock()
        pc.until("both changes") { s -> s.settings.instructions == "Two." && s.settings.providers.map { it.id } == listOf("prov-3") }
        listOf(pc, phone).forEach { d -> d.until("moved") { s -> s.settings.providers.singleOrNull()?.let { it.baseUrl == "$base/v1" && it.on == listOf(pc.settings.me) } == true } }
        assertEquals(1 to 0, pc.settings.near.size to phone.settings.near.size)

        // Signed out by the server in the middle of a change.
        dead = true
        phone.swarm.setInstructions("Three.")
        phone.until("signed out") { it.settings.hive == null }
        dead = false
        phone.signIn(); phone.unlock()
        eventually("three") { phone.settings.instructions == "Three." }
        pc.until("out too, or changed") { it.settings.hive == null || it.settings.instructions == "Three." }

        // And changed while signed out.
        dead = true
        phone.until("signed out again") { it.settings.hive == null }
        phone.swarm.setInstructions("Four.")
        dead = false
        phone.signIn(); phone.unlock()
        eventually("four is stored") { phone.settings.hive?.seen?.get("instructions")?.print == fingerprint(JsonPrimitive("Four.")) }
        assertEquals("Four.", phone.settings.instructions)
    }

    @Test fun `shared mailboxes follow the person`() = runBlocking {
        recoverable()
        val office = ToolServer(id = "office", name = "Work", url = Microsoft365.URL, preset = "microsoft-graph", mailboxes = listOf("support@x.org", "sales@x.org"), parts = setOf("MAIL", "SITES"))
        val pc = Device("pc", Settings(servers = listOf(office)))
        pc.signIn()
        pc.unlock()
        eventually("the entry is stored") { entry("server/office") != null }
        assertFalse(stored.values.any { "support@x.org" in it.toString() })
        val phone = Device("phone")
        phone.signIn()
        phone.unlock()
        phone.until("has the mailboxes") { s -> s.settings.servers.singleOrNull()?.mailboxes == office.mailboxes }
        assertEquals(office.parts, phone.settings.servers.single().parts)

        // An older Swarm read the entry without them. After an update, they come in, and aren't taken away from the others.
        val name = "server/office"
        eventually("the phone has saved it") { phone.store.loadSettings().let { it.hive?.seen?.containsKey(name) == true && it.servers == phone.settings.servers } }
        val without = JsonObject(mapOf("name" to JsonPrimitive("Work"), "url" to JsonPrimitive(office.url), "asks" to JsonPrimitive(true), "on" to JsonPrimitive(true), "preset" to JsonPrimitive(office.preset)))
        val saved = phone.store.loadSettings()
        val hive = saved.hive!!
        assertFalse(hive.seen.getValue(name).print == fingerprint(without))
        val before = entry(name)
        phone.close()
        phone.store.saveSettings(saved.copy(servers = listOf(office.copy(mailboxes = emptyList(), parts = emptySet())), hive = hive.copy(seen = hive.seen + (name to hive.seen.getValue(name).copy(print = fingerprint(without))))))
        val updated = phone.open()
        assertNotNull(withTimeoutOrNull(10_000) { updated.state.first { it.settings.servers.singleOrNull()?.let { it.mailboxes == office.mailboxes && it.parts == office.parts } == true } })
        assertEquals(before, entry(name))
    }

    @Test fun `a removed mailbox stays removed`() = runBlocking {
        recoverable()
        val office = ToolServer(id = "office", name = "Work", url = Microsoft365.URL, preset = "microsoft-graph", mailboxes = listOf("support@x.org"))
        val pc = Device("pc", Settings(servers = listOf(office)))
        pc.signIn(); pc.unlock()
        eventually("stored") { entry("server/office") != null }
        val phone = Device("phone")
        phone.signIn(); phone.unlock()
        phone.until("has it") { s -> s.settings.servers.singleOrNull()?.mailboxes == office.mailboxes }
        eventually("saved") { phone.store.loadSettings().let { it.hive?.seen?.containsKey("server/office") == true && it.servers == phone.settings.servers } }
        // Removed, and closed before that was sent: only the file knows.
        phone.close()
        val saved = phone.store.loadSettings()
        phone.store.saveSettings(saved.copy(servers = saved.servers.map { it.copy(mailboxes = emptyList()) }))
        val before = entry("server/office")
        val again = phone.open()
        val came = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
        val watch = scope.launch { again.state.collect { s -> s.settings.servers.singleOrNull()?.let { came += it.mailboxes } } }
        eventually("sent") { entry("server/office") != before }
        pc.until("goes on the pc") { s -> s.settings.servers.singleOrNull()?.mailboxes?.isEmpty() == true }
        kotlinx.coroutines.delay(1500)
        watch.cancel()
        assertTrue(came.toString(), came.isNotEmpty() && came.all { it.isEmpty() })
        assertTrue(pc.settings.servers.single().mailboxes.isEmpty())
    }

    @Test fun `what tools may do follows the person, and an older Swarm can't loosen it`() = runBlocking {
        recoverable()
        val name = "server/mail"
        val mail = ToolServer(id = "mail", name = "Mail", url = "https://mail.invalid/mcp", asks = false)
        val pc = Device("pc", Settings(servers = listOf(mail)))
        pc.signIn(); pc.unlock()
        eventually("stored") { entry(name) != null }
        val phone = Device("phone")
        phone.signIn(); phone.unlock()
        phone.until("has it") { s -> s.settings.servers.singleOrNull()?.asks == false }
        pc.swarm.permit("mail", Permission.OFF, listOf("wipe"))
        val rules = ToolRules(Permission.ALLOW, mapOf("wipe" to Permission.OFF))
        phone.until("has the rules") { s -> s.settings.servers.single().let { it.rules == rules && it.asks } }

        // The phone was a Swarm that didn't know them. After an update they come in, and it sends nothing.
        eventually("saved") { phone.store.loadSettings().let { it.hive?.seen?.containsKey(name) == true && it.servers == phone.settings.servers } }
        val before = entry(name)
        phone.close()
        val saved = phone.store.loadSettings()
        val without = JsonObject(mapOf("name" to JsonPrimitive("Mail"), "url" to JsonPrimitive(mail.url), "asks" to JsonPrimitive(true), "on" to JsonPrimitive(true)))
        val hive = saved.hive!!
        phone.store.saveSettings(saved.copy(servers = listOf(mail.copy(asks = true)), hive = hive.copy(seen = hive.seen + (name to hive.seen.getValue(name).copy(print = fingerprint(without))))))
        val old = phone.open()
        assertNotNull(withTimeoutOrNull(10_000) { old.state.first { it.settings.servers.singleOrNull()?.rules == rules } })
        assertEquals(before, entry(name))

        // An older Swarm that renames it leaves them out, and that takes nothing away.
        val key = SettingsKey(bytes64((Json.parseToJsonElement(pc.secrets.text!!) as JsonObject).text(SettingsSync.KEY)!!)!!)
        fun older(called: String, asks: Boolean) = store(SettingsSync.SWARM, HiveSection.with(stored["ada ${SettingsSync.SWARM}"]!!, name, System.currentTimeMillis()) { at, by ->
            key.seal(JsonObject(without + mapOf("name" to JsonPrimitive(called), "asks" to JsonPrimitive(asks))), pc.settings.hive!!.userId, SettingsSync.SWARM, name, at, by)
        })
        older("Post", asks = true)
        pc.until("renamed") { s -> s.settings.servers.single().let { it.name == "Post" && it.rules == rules } }
        // Having every tool ask is something it can say.
        pc.swarm.permit("mail", Permission.ALLOW)
        eventually("sent") { entry(name)?.let { key.open(it, pc.settings.hive!!.userId, SettingsSync.SWARM, name) as? JsonObject }?.text("asks") == "false" }
        older("Mail", asks = true)
        pc.until("asks") { s -> s.settings.servers.single().let { it.name == "Mail" && it.permission("send") == Permission.ASK } }
    }

    @Test fun `waits when the server can't be trusted to answer`() = runBlocking {
        broken = true
        val pc = Device("pc")
        pc.signIn()
        pc.swarm.setTheme("dark")
        pc.until("problem") { it.sync.problem != null }
        assertTrue(stored.isEmpty())
        broken = false
        eventually("stored") { entry("theme", SettingsSync.SHARED) != null }
        pc.until("no problem") { it.sync.problem == null && it.sync.lock == SettingsLock.NO_RECOVERY }

        // From a newer app: hands off.
        val newer = Json.parseToJsonElement("{\"version\":2,\"things\":[]}") as JsonObject
        store(SettingsSync.SHARED, newer)
        pc.until("newer") { "newer" in it.sync.problem.orEmpty() }
        pc.swarm.setTheme("light")
        kotlinx.coroutines.delay(300)
        assertEquals(newer, stored["ada ${SettingsSync.SHARED}"])

        dead = true
        pc.until("signed out") { it.settings.hive == null && it.alert != null }
        assertEquals("light", pc.settings.theme)
    }

    @Test fun `survives a new recovery key`() = runBlocking {
        recoverable()
        val pc = Device("pc")
        pc.swarm.state.first { it.loaded }
        pc.swarm.setInstructions("Old.")
        pc.signIn(); pc.unlock()
        eventually("stored") { entry("instructions") != null }
        // As if it were encrypted for a key that's since been replaced.
        val held = stored["ada ${SettingsSync.KEY_TYPE}"]!!
        val phone = Device("phone")
        store(SettingsSync.KEY_TYPE, JsonObject(mapOf("encrypted" to JsonObject(mapOf("gone" to (held / "encrypted").values.first())))))
        pc.until("relocked") { it.sync.lock == SettingsLock.LOCKED }
        phone.signIn()
        phone.swarm.setInstructions("New.")
        assertTrue(runCatching { runBlocking { phone.unlock() } }.exceptionOrNull() is KeyReplacedException)
        phone.unlock(startOver = true)
        eventually("sealed again") { entry("instructions")?.text("keyId").let { it != null } }
        pc.unlock()
        pc.until("both the same") { it.settings.instructions == "New." }
    }

    @Test fun `signs in in the browser`() = runBlocking {
        val pc = Device("pc")
        pc.swarm.state.first { it.loaded }
        val home = pc.swarm.findHomeserver(base)
        assertTrue("password" in pc.swarm.signInTo(home, "ada", "wrong") { false }.result()!!.message!!)
        assertNull(pc.swarm.signInTo(home, "", null) { page ->
            val back = page.toHttpUrl().queryParameter("redirectUrl")!!.toHttpUrl().newBuilder().addQueryParameter("loginToken", "sso-token").build()
            thread { OkHttpClient().newCall(Request.Builder().url(back).build()).execute().close() }
            true
        }.result())
        assertEquals("@ada:example.org", pc.settings.hive?.userId)
        assertTrue(runCatching { runBlocking { pc.swarm.findHomeserver("http://example.org") } }.exceptionOrNull() is ChatException)
    }

    @Test fun `one list of providers for all devices, each model once`() = runBlocking {
        recoverable()
        val local = "http://localhost:${server.port}/v1"
        // Set up on each by itself, before they shared anything.
        val pc = Device("pc", Settings(listOf(Provider("bbbb", "Ollama", local), Provider("dddd", "Cloud", away)), model = ModelRef("bbbb", "m1"), models = mapOf("bbbb" to listOf("m1"), "dddd" to listOf("m1"))), links = true)
        pc.signIn(); pc.unlock()
        pc.until("shared with its name") { s -> s.settings.me != null && s.settings.providers.first { it.id == "bbbb" }.on == listOf(s.settings.me) }
        eventually("stored") { entry("provider/bbbb") != null && entry("provider/dddd") != null }
        val laptop = Device("laptop", Settings(listOf(Provider("aaaa", "My Ollama", local), Provider("cccc", "Cloud too", away)), model = ModelRef("aaaa", "m1"), models = mapOf("aaaa" to listOf("m1"), "cccc" to listOf("m1"))), links = true)
        laptop.signIn(); laptop.unlock()
        fun both() = setOf(pc.settings.me, laptop.settings.me)
        fun Device.local() = settings.providers.singleOrNull { it.baseUrl == local }
        fun Device.cloud() = settings.providers.singleOrNull { it.baseUrl == away }
        eventually("one of each", 20_000) {
            listOf(pc, laptop).all { it.local()?.on?.toSet() == both() && it.settings.providers.size == 2 } && pc.settings.providers.toSet() == laptop.settings.providers.toSet()
        }
        listOf(pc, laptop).forEach { assertEquals("aaaa" to "aaaa", it.local()!!.id to it.settings.model?.providerId) }
        // A phone that can't get to it still has it in the list, and leaves it alone.
        val phone = Device("phone", links = true)
        phone.signIn(); phone.unlock()
        phone.until("the same list") { it.settings.providers.size == 2 }
        assertEquals(listOf(phone.cloud()), phone.settings.near)
        phone.until("its models, from there") { s -> s.modelGroups.any { g -> g.devices.any { it != null } && g.devices.none { it == null } && g.models == listOf("m1") } }
        // An old id, in a chat from before.
        val old = (pc.local()!!.was + "aaaa").first()
        assertNotNull(phone.swarm.state.value.usable(ModelRef(old, "m1", pc.settings.me)))

        // Hidden on one, hidden on all.
        val id = phone.cloud()!!.id
        phone.swarm.hideModel(id, "m1", true)
        listOf(pc, laptop).forEach { d -> d.until("hidden") { it.settings.hides(id, "m1") } }
        // Looking for "m1" in it would find one now and then, as what's sealed looks random.
        entry("hidden/$id")!!.let { assertTrue(it.keys.toString(), "sealed" in it && "value" !in it) }
        pc.swarm.hideModels(id, false)
        phone.until("shown again") { !it.settings.hides(id, "m1") }

        // Set up from the phone for the PC only.
        phone.swarm.saveProvider(Provider("eeee", "LM Studio", "http://127.0.0.1:${server.port}/v1", on = listOf(pc.settings.me!!)), null)
        phone.until("heard from the PC what it has") { s -> s.settings.devices.any { d -> d.id == pc.settings.me && d.offers.any { it.providerId == "eeee" && it.models == listOf("m1") } } }
        phone.swarm.removeProvider("eeee")
        pc.until("gone") { s -> s.settings.providers.none { it.id == "eeee" } }
    }

    @Test fun `keeps two keys for one address apart until they're merged`() = runBlocking {
        val pc = Device("pc", Settings(listOf(Provider("aaaa", "Work", away), Provider("bbbb", "Home", away)), hiddenModels = mapOf("aaaa" to HiddenModels(names = setOf("x")), "bbbb" to HiddenModels(names = setOf("y"))), model = ModelRef("aaaa", "m1")))
        pc.swarm.state.first { it.loaded }
        pc.until("without keys they're one") { it.settings.providers.size == 1 }
        pc.swarm.saveProvider(Provider("cccc", "Home", away), "sk-2")
        assertEquals(2, pc.settings.providers.size)
        pc.swarm.mergeProvider("aaaa", "cccc")
        val one = pc.settings.providers.single()
        assertEquals("cccc" to listOf("aaaa", "bbbb"), one.id to one.was)
        assertEquals(ModelRef("cccc", "m1"), pc.settings.model)
        assertEquals(setOf("x", "y"), pc.settings.hiddenModels.getValue("cccc").names)
    }

    @Test fun `moving to localhost on one device before they were shared leaves the others' address alone`() = runBlocking {
        recoverable()
        val phone = Device("phone", Settings(listOf(Provider("aaaa", "AI", away))), links = true)
        phone.signIn(); phone.unlock()
        eventually("stored") { entry("provider/aaaa") != null }
        val pc = Device("pc", links = true)
        pc.signIn(); pc.unlock()
        pc.until("there") { it.settings.providers.isNotEmpty() && it.settings.me != null }
        // As the last version left it.
        pc.close()
        val local = "http://localhost:${server.port}/v1"
        pc.store.saveSettings(pc.settings.let { s -> s.copy(providers = listOf(Provider("aaaa", "AI", local)), hive = s.hive!!.copy(seen = s.hive.seen + ("provider/aaaa" to s.hive.seen.getValue("provider/aaaa").copy(print = null)))) })
        val again = pc.open()
        listOf(again, phone.swarm).forEach { d ->
            assertNotNull("both: ${d.state.value.settings.providers}", withTimeoutOrNull(15_000) { d.state.first { s -> s.settings.providers.map { it.baseUrl }.toSet() == setOf(local, away) } })
            assertEquals(away, d.state.value.settings.providers.first { it.id == "aaaa" }.baseUrl)
        }
    }

    @Test fun `keeps every id a provider has had when it joins an account`() = runBlocking {
        recoverable()
        val pc = Device("pc", Settings(listOf(Provider("xxxx", "AI", away))))
        pc.signIn(); pc.unlock()
        eventually("stored") { entry("provider/xxxx") != null }
        val phone = Device("phone", Settings(listOf(Provider("aaaa", "AI", away), Provider("bbbb", "AI", away))))
        phone.signIn(); phone.unlock()
        listOf(phone, pc).forEach { d -> d.until("one with all its ids") { it.settings.providers.singleOrNull()?.let { p -> p.id == "xxxx" && p.was == listOf("aaaa", "bbbb") } == true } }
    }

    @Test fun `a server that does the work gets the settings and sign-ins, and can change them`() = runBlocking {
        recoverable()
        val tool = ToolServer("tool-1", "Mail", "https://mcp.invalid/mcp", tools = listOf(ServerTool("read", null, "Reads mail", JsonObject(emptyMap()))))
        val tokens = Json.encodeToString(Tokens.serializer(), Tokens(tool.url, "https://id.invalid", "https://id.invalid/token", clientId = "c", access = "secret"))
        val app = Device("app", Settings(servers = listOf(tool)), saved = JsonObject(mapOf("tool-1" + SwarmController.SIGN_IN to JsonPrimitive(tokens))).toString())
        app.signIn(); app.unlock()
        app.swarm.saveProvider(Provider("prov-1", "Cloud", away), "key")
        app.until("the account has it") { s -> s.settings.hive?.sealed == true && s.settings.hive!!.seen.containsKey("provider/prov-1") }
        val home = Device("home", leads = true)
        home.until("open") { it.loaded }
        home.swarm.invite()
        home.until("a code") { it.code != null }
        app.swarm.offered(home.swarm.state.value.code!!); app.swarm.acceptInvitation()
        app.until("the link") { s -> s.settings.devices.any { it.home } }
        // Nothing goes there before the person says so.
        assertTrue(home.settings.providers.isEmpty())
        app.swarm.useHome(app.settings.devices.single().id, true)
        home.until("the provider and its key") { s -> s.settings.providers.singleOrNull()?.baseUrl == away && "prov-1" in s.withKey && s.settings.models["prov-1"] == listOf("m1") }
        home.until("the sign-in") { "tool-1" + SwarmController.SIGN_IN in it.withKey }
        app.until("the sign-in is only there") { "tool-1" + SwarmController.SIGN_IN !in it.withKey && it.signedInTo("tool-1") }
        app.until("the server in the account's devices") { s -> s.settings.known.any { it.name == "home" } }
        // Both ways, and on to the account.
        home.swarm.setInstructions("Be brief")
        app.until("instructions") { it.settings.instructions == "Be brief" }
        app.swarm.allowRoutine(false)
        home.until("how it works") { !it.settings.routine }
        val other = Device("other"); other.signIn(); other.unlock()
        other.until("instructions") { it.settings.instructions == "Be brief" }
        // Without a server, how the work is done is each device's own.
        assertTrue(other.settings.routine)
    }

    @Test fun `signing in is enough to find the server and let it in again`() = runBlocking {
        recoverable()
        val home = Device("home", leads = true)
        home.until("open") { it.loaded }
        var locked = false
        honeycomb = { body ->
            val card = if (locked) null else runBlocking { home.swarm.welcome(body.text("id")!!, body.text("name")!!, body.text("ticket")!!) }
            kotlinx.serialization.json.buildJsonObject {
                put("theirs", JsonPrimitive(true)); put("locked", JsonPrimitive(locked))
                if (card != null) { put("id", JsonPrimitive(card.id)); put("name", JsonPrimitive(card.name)); put("ticket", JsonPrimitive(card.ticket)) }
            }
        }
        val app = Device("app", links = true)
        app.signIn()
        app.until("the server") { it.home?.name == "home" && it.settings.devices.single().folderAccess }
        app.unlock()
        app.swarm.saveProvider(Provider("prov-1", "Cloud", away), "key")
        home.until("the provider") { s -> s.settings.providers.singleOrNull()?.baseUrl == away }
        // Both make the same from the account's key, which is what the server is locked with.
        assertEquals(app.swarm.opening()!!, home.swarm.opening())
        assertEquals(64, app.swarm.opening()!!.length)
        // It goes away, and comes back locked.
        locked = true
        knocks.clear()
        home.swarm.close()
        app.until("it to be gone") { it.reached[it.settings.devices.single().id] == false }
        kotlinx.coroutines.withTimeout(10_000) { while (knocks.none { it.text("open") == app.swarm.opening() }) kotlinx.coroutines.delay(50) }
        // Turned off, it's left alone.
        app.swarm.useHome(app.settings.devices.single().id, false)
        app.until("its own work") { it.home == null }
        kotlinx.coroutines.delay(300)
        knocks.clear()
        kotlinx.coroutines.delay(500)
        assertTrue(knocks.isEmpty())
    }
}
