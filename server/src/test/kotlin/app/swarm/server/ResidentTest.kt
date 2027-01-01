package app.swarm.server

import app.swarm.core.Repeat
import app.swarm.core.Plan
import app.swarm.core.ChatException
import app.swarm.core.Provider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.ZoneId

/** Someone whose key is on the server or only with them. */
class ResidentTest {
    @get:Rule val root = TemporaryFolder()
    private val user = "@a:x"
    private val secret = "browser-secret-that-is-long-enough"
    private val code = "RECOVERYCODETHATISLONGENOUGH1234"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dir get() = File(root.root, "abc")
    private val mouth = object : Mouth {
        override suspend fun send(room: String, body: String, html: String) = null
        override suspend fun give(room: String, name: String, mime: String, bytes: ByteArray) = null
        override suspend fun typing(room: String, on: Boolean) = Unit
        override fun link(userId: String) = ""
    }
    private val config by lazy { Config(root.root, 0, "x", "https://x/".toHttpUrl(), "http://s/".toHttpUrl(), null, null, "as", "hs", "admin", "master", "swarm", false, ZoneId.of("Australia/Brisbane")) }
    private fun open() = Resident(user, dir, config) { place, sealed, moved -> Assistant(place, sealed, user, config.zone, mouth, "https://x/return", scope, moved, asksRoom = false) }
    private suspend fun Resident.awake() = open.value!!.also { a -> withTimeout(10_000) { a.swarm.state.first { it.loaded } } }
    private lateinit var file: String
    private val server = MockWebServer().apply { enqueue(MockResponse(body = """{"data":[{"id":"m1"}]}""")) }

    @Before fun fill() = runBlocking {
        server.start()
        dir.mkdirs()
        val r = open()
        File(dir, "who").writeText(user)
        val a = r.awake()
        r.room = "!r:x"
        a.save(Task(title = "Brief", instructions = "Say", plan = Plan("2030-01-01T07:00", Repeat.DAILY)))
        a.swarm.saveProvider(Provider(name = "Home", baseUrl = server.url("/v1").toString()), "key-123")
        val sent = a.swarm.attach("a.txt", "text/plain", "in a file".encodeToByteArray())
        file = sent.id
        server.enqueue(MockResponse(body = "data: {\"choices\":[{\"delta\":{\"content\":\"Read it.\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"))
        a.hear("\$1", "Read this", listOf(sent))
        withTimeout(10_000) { a.swarm.state.first { s -> s.chats.values.any { c -> c.messages.lastOrNull()?.text == "Read it." && !c.busy } } }
        a.close()
    }

    @After fun stop() {
        scope.cancel()
        server.close()
    }

    private suspend fun Resident.isAllThere() {
        val a = awake()
        assertEquals("!r:x", room)
        assertEquals(listOf("Brief"), a.person.value.tasks.map { it.title })
        assertEquals(listOf("Home"), a.swarm.state.value.settings.providers.map { it.name })
        assertEquals(listOf("Read it."), a.swarm.state.value.chats.values.map { it.messages.last().text })
        assertEquals("in a file", a.swarm.file(file)!!.decodeToString())
    }

    /** Whether anything in the folder opens with what's on the server. */
    private fun opensWithServer(): Boolean {
        val sealed = Sealed(dir, personKey("master", user))
        return listOf("person", "keys", "chats.key").any { name -> File(dir, name).isFile && runCatching { sealed.file(name).read() }.isSuccess }
    }

    @Test fun `starts by itself until told otherwise`() = runBlocking {
        val r = open()
        assertFalse(r.chosen)
        assertTrue(r.keptHere && opensWithServer())
        r.isAllThere()
        r.keepHere()
        r.open.value!!.close()
        open().let { assertTrue(it.chosen && it.keptHere); it.isAllThere() }
    }

    @Test fun `with the key on their devices only they can open it`() = runBlocking {
        val r = open().apply { awake() }
        val id = r.keepWithThem("Phone", secret, code)
        r.isAllThere()
        assertFalse(r.keptHere || opensWithServer())
        assertEquals(listOf("abc"), root.root.list()!!.filter { it.startsWith("abc") })
        assertEquals(user, File(dir, "who").readText())
        assertThrows(ChatException::class.java) { runBlocking { r.keepWithThem("Again", secret, code) } }
        val pc = r.add("PC", secret + "2")
        r.open.value!!.close()

        val locked = open()
        assertNull(locked.open.value)
        assertEquals("!r:x", locked.room)
        assertFalse(locked.unlock(id, secret + "2") || locked.unlock("other", secret) || locked.unlock(Resident.RECOVERY, secret))
        assertThrows(LockedException::class.java) { locked.add("Me", secret) }
        assertThrows(LockedException::class.java) { locked.keepHere() }
        assertThrows(LockedException::class.java) { locked.recovery(code) }
        assertThrows(LockedException::class.java) { locked.remove(id) }
        assertTrue(locked.unlock(id, secret))
        locked.isAllThere()
        locked.remove(id)
        locked.remove(Resident.RECOVERY)
        locked.recovery(code + "NEW")
        locked.open.value!!.close()

        val again = open()
        assertFalse(again.unlock(id, secret) || again.unlock(Resident.RECOVERY, code))
        assertTrue(again.unlock(pc, secret + "2"))
        again.open.value!!.close()
        open().let { assertTrue(it.unlock(Resident.RECOVERY, code + "NEW")); it.isAllThere(); it.keepHere(); it.open.value!!.close() }
        open().let { it.isAllThere(); assertTrue(it.keptHere && it.openers.isEmpty()) }
    }

    @Test fun `a chat left or started while locked counts`() = runBlocking {
        val r = open().apply { awake() }
        val id = r.keepWithThem("Phone", secret, code)
        r.open.value!!.close()
        val locked = open()
        locked.settle("!new:x", "Hi")
        locked.unlock(id, secret)
        assertEquals("!new:x", locked.awake().person.value.room)
        locked.room = null
        assertNull(locked.open.value!!.person.value.room)
        locked.open.value!!.close()
        assertNull(open().room)
    }

    @Test fun `nothing is saved by one that's closed`() = runBlocking {
        val r = open()
        val old = r.awake()
        r.keepWithThem("Phone", secret, code)
        assertThrows(LockedException::class.java) { old.change { it.copy(room = "!x:x") } }
        r.isAllThere()
    }

    @Test fun `being cut short while the key changes loses nothing`() = runBlocking {
        val fresh = File(dir.path + ".new")
        val old = File(dir.path + ".old")
        // While it was being written.
        fresh.mkdirs(); File(fresh, "person").writeText("half")
        Resident.tidy(dir)
        assertFalse(fresh.exists())
        open().let { it.isAllThere(); it.open.value!!.close() }
        // Between the two moves.
        val before = File(root.root, "before").also { dir.copyRecursively(it) }
        val r = open().apply { awake() }
        val id = r.keepWithThem("Phone", secret, code)
        r.open.value!!.close()
        assertTrue(dir.renameTo(fresh) && before.renameTo(old))
        Resident.tidy(dir)
        assertFalse(fresh.exists() || old.exists())
        open().let { assertTrue(it.unlock(id, secret)); it.isAllThere() }
    }

    @Test fun `another server key doesn't pass for a locked one`() {
        runBlocking { open().let { it.awake(); it.keepWithThem("Phone", secret, code); it.keepHere(); it.open.value!!.close() } }
        val other = Config(root.root, 0, "x", "https://x/".toHttpUrl(), "http://s/".toHttpUrl(), null, null, "as", "hs", "admin", "other", "swarm", false, config.zone)
        assertThrows(IllegalStateException::class.java) { Resident(user, dir, other) { _, _, _ -> error("opened") } }
    }

    @Test fun `what can't be opened any more is kept as it is`() = runBlocking {
        val lost = File(dir, "chats/lost.json.unreadable").apply { writeBytes(byteArrayOf(0x8F.toByte()) + "SWARM1".encodeToByteArray() + ByteArray(60)) }
        val bytes = lost.readBytes()
        val r = open().apply { awake() }
        r.keepWithThem("Phone", secret, code)
        assertTrue(File(dir, "chats/lost.json.unreadable").readBytes().contentEquals(bytes))
    }
}
