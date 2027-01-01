package app.swarm.core

import computer.iroh.presetMinimal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class ServerChatsTest {
    @get:Rule val folder = TemporaryFolder()
    private val scopes = ArrayList<CoroutineScope>()
    private val vectors = Json.parseToJsonElement(javaClass.getResource("/settings-sync-vectors.json")!!.readText()) as JsonObject
    private val storage = vectors["secretStorage"] as JsonObject
    private val recovery = storage.text("recoveryKey")!!

    private val account = ConcurrentHashMap<String, JsonObject>()
    private val accountChanges = AtomicInteger()
    /** "user name" to what's stored and its tag. */
    private val items = ConcurrentHashMap<String, Pair<String, ByteArray>>()
    private val at = AtomicInteger()
    private val conflicts = AtomicInteger()
    @Volatile private var honeycomb = true
    @Volatile private var down = false
    @Volatile private var biggest = Int.MAX_VALUE
    @Volatile private var room = Int.MAX_VALUE
    private val refused = AtomicInteger()

    /** Models finish their replies once a test says so. */
    private val finish = CountDownLatch(1)
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPathSegments.map { java.net.URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }
                fun ok(body: String = "{}") = MockResponse(body = body)
                fun no(status: Int, code: String) = MockResponse(code = status, body = "{\"errcode\":\"$code\",\"error\":\"No.\"}")
                fun wait(count: AtomicInteger, since: Int?) { val until = System.currentTimeMillis() + 300; while (since != null && count.get() <= since && System.currentTimeMillis() < until) Thread.sleep(5) }
                if (path.last() == "models") return ok("{\"data\":[{\"id\":\"m1\"}]}")
                if (path.last() == "completions") {
                    finish.await(20, TimeUnit.SECONDS)
                    return MockResponse.Builder().setHeader("Content-Type", "text/event-stream").body("data: {\"choices\":[{\"delta\":{\"content\":\"Slow answer\"}}]}\n\ndata: [DONE]\n\n").build()
                }
                if (path.last() == "login") {
                    if (request.method == "GET") return ok("{\"flows\":[{\"type\":\"m.login.password\"}]}")
                    val user = ((parse(request.body!!.utf8()) as JsonObject)["identifier"] as JsonObject).text("user")
                    return ok("{\"user_id\":\"@$user:example.org\",\"access_token\":\"t-$user\",\"device_id\":\"D\"}")
                }
                if (path[0] == "_honeycomb") {
                    if (!honeycomb) return MockResponse(code = 404, body = "<html>")
                    if (down) return no(502, "M_UNKNOWN")
                    if (path.last() == "info") return ok("{\"name\":\"honeycomb\",\"version\":\"1\",\"store\":1}")
                }
                val user = request.headers["Authorization"]?.removePrefix("Bearer t-") ?: return no(401, "M_MISSING_TOKEN")
                if (path[0] == "_honeycomb") {
                    assertEquals(listOf("client", "v1", "store", "swarm"), path.subList(1, 5))
                    if (path.size == 5) {
                        wait(at, request.url.queryParameter("after")?.toInt())
                        val now = at.get()
                        val mine = items.filterKeys { it.startsWith("$user ") }
                        return ok("{\"at\":\"$now\",\"used\":${mine.values.sumOf { it.second.size }},\"limit\":2000000000,\"items\":{${mine.entries.joinToString(",") { (k, v) -> "\"${k.substringAfter(' ')}\":{\"tag\":\"${v.first}\",\"size\":${v.second.size}}" }}}}")
                    }
                    assertTrue(path[5], Regex("[a-z0-9][a-z0-9_-]{0,99}").matches(path[5]))
                    val name = "$user ${path[5]}"
                    synchronized(items) {
                        val old = items[name]
                        if (request.method == "GET") return if (old == null) no(404, "M_NOT_FOUND") else MockResponse.Builder().setHeader("ETag", "\"${old.first}\"").body(Buffer().write(old.second)).build()
                        val match = request.headers["If-Match"]
                        if (if (match != null) match != "\"${old?.first}\"" else old != null || request.headers["If-None-Match"] != "*") { conflicts.incrementAndGet(); return no(412, "NET_HIVE_CHANGED") }
                        if (request.method == "DELETE") { items.remove(name); at.incrementAndGet(); return ok() }
                        val body = request.body!!.toByteArray()
                        if (body.size > biggest) { refused.incrementAndGet(); return no(413, "M_TOO_LARGE") }
                        if (items.filterKeys { it != name }.values.sumOf { it.second.size } + body.size > room) return no(507, "NET_HIVE_FULL")
                        val tag = "v${at.get() + 1}"
                        items[name] = tag to body
                        at.incrementAndGet()
                        return ok("{\"tag\":\"$tag\"}")
                    }
                }
                return when {
                    path.last() == "logout" -> ok()
                    path.last() == "sync" -> {
                        wait(accountChanges, request.url.queryParameter("since")?.toInt())
                        ok("{\"next_batch\":\"${accountChanges.get()}\",\"account_data\":{\"events\":[${account.keys.filter { it.startsWith("$user ") }.joinToString(",") { "{\"type\":\"${it.substringAfter(' ')}\",\"content\":{}}" }}]}}")
                    }
                    path[path.size - 2] == "account_data" ->
                        if (request.method == "GET") account["$user ${path.last()}"]?.let { ok(it.toString()) } ?: no(404, "M_NOT_FOUND")
                        else { account["$user ${path.last()}"] = parse(request.body!!.utf8()) as JsonObject; accountChanges.incrementAndGet(); ok() }
                    else -> no(404, "M_UNRECOGNIZED")
                }
            }
        }
        start()
    }

    init {
        for (user in listOf("ada", "bob")) {
            account["$user m.secret_storage.default_key"] = JsonObject(mapOf("key" to JsonPrimitive(storage.text("keyId")!!)))
            account["$user m.secret_storage.key." + storage.text("keyId")] = storage["keyDescription"] as JsonObject
        }
    }

    @After fun end() { scopes.forEach { it.cancel() }; server.close() }

    private class Secrets : SecretStore {
        @Volatile var text: String? = null
        override fun read() = text
        override fun write(text: String) { this.text = text }
    }

    private inner class Device(name: String, val clock: AtomicLong = AtomicLong(1_000_000), private val second: Long = 20) {
        val secrets = Secrets()
        val store = ChatStore(folder.newFolder(name))
        private var scope = scope()
        // Opened when first used, so chats can be put there before.
        private var opened: SwarmController? = null
        val swarm get() = opened ?: open().also { opened = it }
        private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes += it }
        private fun open() = SwarmController(store, secrets, scope, now = clock::incrementAndGet, second = second, network = Network(::presetMinimal, relayed = false))
        val state get() = swarm.state.value

        fun stop() = scope.cancel()
        suspend fun restart() { stop(); delay(100); scope = scope(); opened = null; swarm.state.first { it.loaded } }
        suspend fun signIn(user: String = "ada", unlock: Boolean = true) {
            swarm.state.first { it.loaded }
            // That has a test of its own.
            swarm.linkByItself(false)
            swarm.signInTo(swarm.findHomeserver(server.url("/").toString()), user, "right") { false }.result()
            if (unlock) swarm.unlockSettings(recovery, false)
        }
        suspend fun until(what: String, test: (SwarmState) -> Boolean) =
            assertNotNull("$what: ${state.serverChats} ${state.sync} ${state.chats} ${state.settings}", withTimeoutOrNull(10_000) { swarm.state.first(test) })
        suspend fun on() { until("can be on") { it.serverChats.state == ServerChatsState.OFF }; swarm.keepChatsOnServer(true); synced() }
        suspend fun synced() = until("is on") { it.serverChats.state == ServerChatsState.ON && it.serverChats.limit > 0 && it.serverChats.problem == null }
    }

    private fun chat(id: String, vararg texts: String, at: Long = 10, files: List<Attachment> = emptyList(), model: ModelRef? = null): Conversation {
        fun messageId(i: Int) = java.util.UUID.nameUUIDFromBytes("$id-$i-${texts[i]}".encodeToByteArray()).toString()
        val messages = texts.mapIndexed { i, text -> Message(messageId(i), if (i == 0) null else messageId(i - 1), Role.USER, text, attachments = if (i == 0) files else emptyList(), model = model, createdAt = at + i) }
        return Conversation(id, texts[0], at, at, messages, model = model)
    }

    private suspend fun eventually(what: String, test: () -> Boolean) {
        withTimeoutOrNull(10_000) { while (!test()) delay(20) } ?: throw AssertionError(what)
    }

    private fun texts(state: SwarmState, id: String) = state.chats[id]?.messages?.map { it.text }?.toSet()

    @Test fun `seals under its own name`() {
        val key = SettingsKey(ByteArray(32) { 1 })
        val vault = ChatVault(key, "@ada:example.org")
        val name = vault.name('c', "chat")
        for (squeeze in listOf(true, false)) {
            val sealed = vault.close(name, "hello hello".encodeToByteArray(), squeeze)
            assertEquals("hello hello", vault.open(name, sealed)!!.decodeToString())
            assertNull(vault.open(vault.name('c', "other"), sealed))
            assertNull(ChatVault(key, "@bob:example.org").open(name, sealed))
            assertNull(ChatVault(SettingsKey(ByteArray(32)), "@ada:example.org").open(name, sealed))
            assertNull(vault.open(name, sealed.also { it[20] = (it[20] + 1).toByte() }))
            assertTrue(runCatching { vault.open(name, sealed.also { it[0] = 2 }) }.exceptionOrNull() is ChatVault.NewerException)
        }
        assertNull(vault.open(name, ByteArray(0)))
    }

    @Test fun `a project's documents go along, encrypted`() = runBlocking {
        val old = Device("old")
        old.store.saveSettings(Settings(projects = listOf(Project("garden", "Garden"))))
        old.signIn()
        old.on()
        old.swarm.saveDoc("garden", "beds.md", "Bed one: tomatoes", new = true)
        eventually("stored") { items.keys.count { it.startsWith("ada f-") } == 1 }
        items.forEach { (_, item) -> assertFalse("tomatoes" in item.second.decodeToString()) }
        val new = Device("new")
        new.signIn()
        new.until("list is there") { it.project("garden")?.documents?.singleOrNull()?.name == "beds.md" }
        val id = new.state.project("garden")!!.documents.single().file
        eventually("text is there") { new.store.hasFile(id) }
        assertEquals("Bed one: tomatoes", new.store.readFile(id)!!.decodeToString())
    }

    @Test fun `everything comes back after a reinstall`() = runBlocking {
        val old = Device("old")
        val picture = ByteArray(5000) { (it * 7).toByte() }
        val file = old.store.addFile("notes.txt", "text/plain", picture, AttachmentKind.TEXT)
        val here = ModelRef("prov-1", "m1")
        old.store.saveChat(chat("one", "secret plans", files = listOf(file), model = here))
        old.store.saveSettings(Settings(providers = listOf(Provider("prov-1", "Mine", server.url("/v1").toString())), notes = listOf(Note("n1", "likes tea", 5))))
        old.signIn()
        old.on()
        eventually("stored") { items.size == 3 }
        items.forEach { (name, item) ->
            assertFalse(name, "one" in name)
            assertFalse("secret plans" in item.second.decodeToString())
        }
        old.stop()

        // Same person, nothing on the device.
        val new = Device("new")
        new.signIn()
        new.until("chat is back") { texts(it, "one") == setOf("secret plans") && it.settings.notes.map { n -> n.id } == listOf("n1") }
        eventually("file is back") { new.store.hasFile(file.id) }
        assertArrayEquals(picture, new.store.readFile(file.id))
        assertEquals(true, new.state.settings.hive?.chats)
        // The device it names is gone, but the same provider here does.
        new.swarm.open("one")
        new.until("opened") { it.open != null }
        assertNull(new.state.model)
        new.swarm.saveProvider(Provider("prov-1", "Mine", server.url("/v1").toString()), null)
        new.until("model") { it.model == here }
        // And it's really on disk.
        new.restart()
        assertEquals(setOf("secret plans"), texts(new.state, "one"))
        // Coming back changes nothing on the server.
        new.synced()
        delay(400)
        val still = at.get()
        delay(400)
        assertEquals(still, at.get())
    }

    @Test fun `linked devices know when the server already keeps their chats the same`() = runBlocking {
        val pc = Device("pc"); val phone = Device("phone")
        pc.signIn(); phone.signIn()
        pc.on()
        for (device in listOf(pc, phone)) device.swarm.linkByItself(true)
        fun SwarmState.same() = settings.devices.singleOrNull()?.let(::sharesThroughServer)
        pc.until("linked") { it.reached.containsValue(true) && it.same() == false }
        // Only the PC keeps them there, so the phone still depends on the two swapping them.
        phone.until("linked") { it.settings.devices.singleOrNull()?.chatsInAccount == true && it.same() == false }
        phone.on()
        phone.until("no difference") { it.same() == true }
        pc.swarm.refreshDevices()
        pc.until("no difference") { it.same() == true }
        pc.swarm.keepChatsOnServer(false)
        pc.until("a difference again") { it.same() == false }
        phone.swarm.refreshDevices()
        phone.until("a difference again") { it.same() == false }
    }

    @Test fun `two devices join what both wrote, and deletions follow`() = runBlocking {
        val pc = Device("pc"); val phone = Device("phone")
        pc.store.saveChat(chat("both", "hi", "from pc")); pc.store.saveChat(chat("pc", "only pc"))
        phone.store.saveChat(chat("both", "hi", "from phone", at = 10)); phone.store.saveChat(chat("phone", "only phone"))
        pc.signIn(); phone.signIn()
        // Someone else's chats may be on it, so it asks.
        phone.until("off") { it.serverChats.state == ServerChatsState.OFF }
        pc.on()
        delay(200)
        assertEquals(setOf("both", "phone"), phone.state.chats.keys)
        phone.on()
        for (device in listOf(pc, phone)) device.until("joined") { it.chats.keys == setOf("both", "pc", "phone") && texts(it, "both") == setOf("hi", "from pc", "from phone") }

        // Live, and both at once.
        pc.swarm.rename("pc", "Renamed"); phone.swarm.rename("phone", "Also")
        for (device in listOf(pc, phone)) device.until("renamed") { it.chats["pc"]?.title == "Renamed" && it.chats["phone"]?.title == "Also" }
        phone.swarm.delete("pc")
        pc.until("deleted") { "pc" !in it.chats }
        eventually("gone from the server") { items.keys.count { " c-" in it } == 2 }
        pc.restart(); pc.synced(); delay(300)
        assertEquals(setOf("both", "phone"), pc.state.chats.keys)
        assertEquals(2, items.keys.count { " c-" in it })
    }

    @Test fun `rides out an outage, a full proxy and lost files`() = runBlocking {
        val pc = Device("pc")
        pc.store.saveChat(chat("a", "first"))
        pc.signIn(); pc.on()
        eventually("stored") { items.keys.count { " c-" in it } == 1 }
        down = true
        pc.swarm.rename("a", "While down")
        pc.until("problem") { it.serverChats.problem != null }
        assertNotNull(pc.state.settings.hive)
        down = false
        pc.swarm.showing(true)
        pc.synced()
        val phone = Device("phone")
        phone.signIn()
        phone.until("renamed") { it.chats["a"]?.title == "While down" }

        // One that's too big doesn't hold up the others.
        biggest = 2000
        pc.stop(); delay(100)
        // Files nothing uses are cleared out when it opens.
        val noise = (1..3000).map { ('a'..'z').random() }.joinToString("")
        val big = pc.store.addFile("big", "", noise.encodeToByteArray(), AttachmentKind.TEXT)
        pc.store.saveChat(chat("b", "has a big one", files = listOf(big)))
        pc.restart()
        phone.until("came anyway") { "b" in it.chats }
        pc.until("told") { it.serverChats.problem?.contains("too big") == true }
        // Nor is it sent again each time.
        val tries = refused.get()
        pc.swarm.rename("b", "Again")
        phone.until("again") { it.chats["b"]?.title == "Again" }
        assertEquals(tries, refused.get())
        biggest = Int.MAX_VALUE
        pc.clock.addAndGet(2 * 3600 * 1000L)
        pc.swarm.rename("b", "Later")
        eventually("file") { phone.store.hasFile(big.id) }

        // A chat that's gone missing here without being deleted is fetched, not forgotten.
        pc.stop(); delay(100)
        pc.store.deleteChat("b")
        pc.restart()
        pc.until("back") { "b" in it.chats }
    }

    @Test fun `keeps people apart, and tidies after a week`() = runBlocking {
        account["ada ${SettingsSync.KEY_TYPE}"] = storage["secret"] as JsonObject
        val pc = Device("pc")
        val file = pc.store.addFile("f", "", "text".encodeToByteArray(), AttachmentKind.TEXT)
        pc.store.saveChat(chat("a", "ada's", files = listOf(file)))
        pc.signIn(); pc.on()
        eventually("stored") { items.keys.count { " f-" in it } == 1 }
        pc.swarm.delete("a")
        eventually("chat gone") { items.keys.none { " c-" in it } }
        assertEquals(1, items.keys.count { " f-" in it })
        delay(300)
        pc.clock.addAndGet(8 * 24 * 3600 * 1000L)
        // Any change starts a round.
        val junk = "ada " + vault("ada").name('c', "junk")
        items[junk] = "j1" to ByteArray(50) { 1 }; at.incrementAndGet()
        eventually("file gone") { items.keys.none { " f-" in it } }
        delay(300)
        // What another key saved isn't this device's to judge.
        val other = "ada " + ChatVault(SettingsKey(ByteArray(32)), "@ada:example.org").name('f', "x")
        items[other] = "o1" to ByteArray(50) { 1 }; at.incrementAndGet()
        delay(300)
        pc.clock.addAndGet(8 * 24 * 3600 * 1000L); at.incrementAndGet()
        eventually("junk gone") { junk !in items.keys }
        delay(300)
        assertTrue(other in items.keys)

        val shared = Device("shared")
        shared.store.saveChat(chat("mine", "not bob's"))
        shared.signIn("bob")
        shared.until("off") { it.serverChats.state == ServerChatsState.OFF }
        delay(200)
        assertTrue(items.keys.none { it.startsWith("bob ") })
        honeycomb = false
        shared.swarm.keepChatsOnServer(true)
        shared.until("no answer") { it.serverChats.state == ServerChatsState.ON && it.serverChats.problem != null }
        honeycomb = true
        shared.swarm.showing(true)
        shared.synced()
        eventually("bob's") { items.keys.any { it.startsWith("bob c-") } }
    }

    private fun vault(user: String) = ChatVault(SettingsKey(bytes64(storage.text("settingsKey")!!)!!), "@$user:example.org")

    @Test fun `leaves alone what a newer Swarm wrote`() = runBlocking {
        account["ada ${SettingsSync.KEY_TYPE}"] = storage["secret"] as JsonObject
        val vault = vault("ada")
        val pc = Device("pc")
        pc.store.saveChat(chat("a", "mine")); pc.store.saveChat(chat("b", "other"))
        val newer = vault.name('c', "a")
        val sealed = vault.close(newer, "{\"id\":\"a\",\"title\":\"t\",\"createdAt\":1,\"updatedAt\":1,\"messages\":[{\"role\":\"ORACLE\"}]}".encodeToByteArray(), true)
        items["ada $newer"] = "n1" to sealed; at.incrementAndGet()
        pc.signIn()
        pc.until("off") { it.serverChats.state == ServerChatsState.OFF }
        pc.swarm.keepChatsOnServer(true)
        pc.until("told") { it.serverChats.problem?.contains("newer") == true }
        eventually("the other one goes") { "ada " + vault.name('c', "b") in items.keys }
        delay(300)
        pc.clock.addAndGet(8 * 24 * 3600 * 1000L); at.incrementAndGet()
        pc.swarm.rename("a", "Changed")
        delay(500)
        assertArrayEquals(sealed, items.getValue("ada $newer").second)
    }

    @Test fun `makes room by deleting, and repairs a damaged file`() = runBlocking {
        val pc = Device("pc"); val phone = Device("phone")
        val file = pc.store.addFile("f", "", ByteArray(3000) { it.toByte() }, AttachmentKind.TEXT)
        pc.store.saveChat(chat("a", "with file", files = listOf(file))); pc.store.saveChat(chat("b", "x"))
        pc.signIn(); pc.on()
        eventually("stored") { items.size == 3 }
        val name = items.keys.single { " f-" in it }
        items[name] = "bad" to ByteArray(60) { 1 }
        phone.signIn()
        eventually("repaired") { phone.store.hasFile(file.id) }

        room = items.values.sumOf { it.second.size }
        pc.swarm.setInstructions("x")
        pc.swarm.delete("b")
        phone.until("deleted on both") { "b" !in it.chats }
        eventually("deletion is stored") { items.keys.count { " m-" in it } == 1 && items.keys.count { " c-" in it } == 1 }
    }

    @Test fun `an old copy on disk never replaces a newer one`() = runBlocking {
        account["ada ${SettingsSync.KEY_TYPE}"] = storage["secret"] as JsonObject
        val vault = vault("ada"); val name = vault.name('c', "a")
        val pc = Device("pc")
        pc.store.saveChat(chat("a", "hi"))
        pc.signIn(); pc.on()
        eventually("stored") { "ada $name" in items.keys }
        delay(300)
        // Its disk goes back to an older copy than it remembers.
        val phone = Device("phone")
        phone.signIn(); phone.until("there") { "a" in it.chats }
        phone.swarm.rename("a", "From phone")
        pc.until("renamed") { it.chats["a"]?.title == "From phone" }
        delay(300)
        pc.stop(); delay(100)
        pc.store.saveChat(chat("a", "hi", "older"))
        pc.restart()
        pc.until("joined") { it.chats["a"]?.title == "From phone" && texts(it, "a") == setOf("hi", "older") }
        phone.until("joined") { it.chats["a"]?.title == "From phone" && texts(it, "a") == setOf("hi", "older") }
    }

    @Test fun `joins what came while a reply was being written`() = runBlocking {
        val pc = Device("pc"); val phone = Device("phone")
        pc.store.saveChat(chat("a", "hi"))
        pc.store.saveSettings(Settings(providers = listOf(Provider("p", "Mine", server.url("/v1").toString())), model = ModelRef("p", "m1")))
        pc.signIn(); pc.on()
        eventually("stored") { items.keys.any { " c-" in it } }
        phone.signIn(); phone.until("there") { "a" in it.chats }
        pc.swarm.open("a")
        assertTrue(pc.swarm.send("question"))
        pc.until("busy") { it.chats["a"]?.busy == true }
        // Before it's renamed, as that may be stored at once.
        val before = at.get()
        phone.swarm.rename("a", "From phone")
        eventually("phone's is stored") { at.get() > before }
        delay(300)
        assertTrue(pc.state.chats.getValue("a").busy)
        finish.countDown()
        for (device in listOf(pc, phone)) device.until("joined") { it.chats["a"]?.title == "From phone" && texts(it, "a") == setOf("hi", "question", "Slow answer") }
    }

    @Test fun `says the last word before closing, and clears out after starting over`() = runBlocking {
        // Closing waits three of these at most, which has to be enough on a busy machine.
        val pc = Device("pc", second = 300)
        pc.store.saveChat(chat("a", "x"))
        val old = "ada " + ChatVault(SettingsKey(ByteArray(32)), "@ada:example.org").name('c', "x")
        items[old] = "o" to ByteArray(50) { 1 }
        // Closed for a recovery key that's gone.
        account["ada ${SettingsSync.KEY_TYPE}"] = Json.parseToJsonElement("""{"encrypted":{"gone":{"iv":"AA","ciphertext":"AA","mac":"AA"}}}""") as JsonObject
        pc.signIn(unlock = false)
        assertTrue(runCatching { pc.swarm.unlockSettings(recovery, false) }.exceptionOrNull() is KeyReplacedException)
        pc.swarm.unlockSettings(recovery, true)
        pc.on()
        eventually("old ones are gone") { old !in items.keys && items.keys.any { " c-" in it } }
        delay(1_500)
        val name = items.keys.single { " c-" in it }
        val tag = items.getValue(name).first
        pc.swarm.rename("a", "Last thing")
        pc.swarm.close()
        assertFalse(tag == items.getValue(name).first)
        val phone = Device("phone")
        phone.signIn()
        phone.until("last thing") { it.chats["a"]?.title == "Last thing" }
    }
}
