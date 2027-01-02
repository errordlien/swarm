package app.swarm.core

import app.swarm.core.CatchUp.Companion.found
import app.swarm.core.CatchUp.Companion.unread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicLong

class CatchUpTest {
    @get:Rule val folder = TemporaryFolder()
    private val server = MockWebServer().apply { start() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ahead = AtomicLong()
    private val secrets = object : SecretStore { @Volatile var text: String? = null; override fun read() = text; override fun write(text: String) { this.text = text } }
    private val here = ModelRef("p", "m1")

    @After fun stop() { scope.cancel(); server.close() }

    private fun create() = SwarmController(ChatStore(folder.root), secrets, scope, asksRoom = false, now = { System.currentTimeMillis() + ahead.get() }, second = 5, catchesUp = true)
    private fun sse(text: String, tokens: Int = 1000) = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"content\":\"${text.replace("\n", "\\n")}\"},\"finish_reason\":\"stop\"}],\"usage\":{\"total_tokens\":$tokens}}\n\ndata: [DONE]\n\n")
    private suspend fun SwarmController.until(test: (SwarmState) -> Boolean) = withTimeout(10_000) { state.first(test) }
    private fun settings(vararg notes: Note) = Settings(providers = listOf(Provider("p", "Home", server.url("/v1").toString())), model = here, webPages = false, notes = notes.toList())

    /** A finished chat, one message a second from [at]. The person goes first. */
    private fun chat(id: String, at: Long, vararg said: String, model: ModelRef = here, edit: (Int, Message) -> Message = { _, m -> m }): Conversation {
        val messages = said.mapIndexed { i, text -> edit(i, Message("$id-$i", if (i == 0) null else "$id-${i - 1}", if (i % 2 == 0) Role.USER else Role.ASSISTANT, text, model = model.takeIf { i % 2 == 1 }, createdAt = at + i * 1000)) }
        return Conversation(id, id, at, messages.last().createdAt, messages, messages.last().id, model)
    }

    @Test fun `picks up what was missed, once, from the model that was used`() = runBlocking {
        val hour = 3_600_000L
        val start = System.currentTimeMillis() - 5 * hour
        ChatStore(folder.root).run {
            saveSettings(settings(Note("aaaa1111", "Lives in Cairns", start - hour), Note("bbbb2222", "Has a dog", start + 4 * hour)))
            saveChat(chat("done", start, "I just moved to Brisbane, any tips?", "Welcome!"))
            // Its model is on another device, so that one reads it.
            saveChat(chat("away", start, "I work on a farm these days", "Nice", model = ModelRef("p", "m1", "pc")))
            saveChat(chat("short", start, "Thanks!", "Sure"))
        }
        server.enqueue(sse("CHANGE [aaaa1111]: Lives in Brisbane\nCHANGE bbbb2222: Has a cat\nNEW: Has a dog\nALWAYS: Likes short answers"))
        val swarm = create()
        val s = swarm.until { it.chats["done"]?.learnedAt ?: 0 > 0 }
        assertEquals(setOf("Lives in Brisbane", "Has a dog", "Likes short answers"), s.notes.map { it.text }.toSet())
        assertEquals(listOf("done", null, "done"), listOf("Lives in Brisbane", "Has a dog", "Likes short answers").map { t -> s.notes.single { it.text == t }.from })
        assertEquals(listOf("Likes short answers"), s.notes.filter { it.core }.map { it.text })
        assertEquals(1000L, s.settings.learnSpent)
        val sent = server.takeRequest().body!!.utf8()
        assertTrue("moved to Brisbane" in sent && "[aaaa1111] Lives in Cairns" in sent)
        delay(500)
        assertEquals(1, server.requestCount)

        // Only what's new, and not before it has gone quiet.
        swarm.open("done")
        server.enqueue(sse("Good on you"))
        swarm.send("I started a job as a baker in Paddington")
        swarm.until { !it.replying }
        server.takeRequest()
        delay(500)
        assertEquals(2, server.requestCount)
        server.enqueue(sse("NONE"))
        ahead.set(hour)
        val again = withTimeout(10_000) { while (server.requestCount < 3) delay(20); server.takeRequest().body!!.utf8() }
        assertTrue("baker" in again && "any tips" !in again)
        val learned = swarm.until { it.chats["done"]!!.learnedAt > start + hour }
        swarm.close()
        // Not again after a restart.
        create().until { it.loaded }.let { assertEquals(learned.chats["done"]!!.learnedAt, it.chats["done"]!!.learnedAt) }
        delay(500)
        assertEquals(3, server.requestCount)
    }

    @Test fun `stops at the limit, when switched off, and with memory off`() = runBlocking {
        val start = System.currentTimeMillis() - 7_200_000
        val store = ChatStore(folder.root)
        store.saveSettings(settings().copy(memory = false))
        store.saveChat(chat("private", start, "Something said while memory was off", "OK"))
        val swarm = create()
        swarm.until { it.settings.learnFrom == Long.MAX_VALUE }
        swarm.useMemory(true)
        swarm.until { it.settings.learnFrom < Long.MAX_VALUE }
        delay(400)
        assertEquals(0, server.requestCount)
        swarm.close()

        // The same for one project, also for what was said before memory came back on there.
        store.saveSettings(settings().copy(projects = listOf(Project("off", "Off", memory = false, memoryAt = 1), Project("back", "Back", memoryAt = start + 3_600_000))))
        store.saveChat(chat("private", start, "Something said while memory was off", "OK").copy(projectId = "off"))
        store.saveChat(chat("earlier", start, "Something said before it was back on", "OK").copy(projectId = "back"))
        val apart = create()
        apart.until { it.loaded }
        delay(400)
        assertEquals(0, server.requestCount)
        apart.close()

        store.saveSettings(settings().copy(learn = false))
        val off = create()
        off.until { it.loaded }
        delay(400)
        assertEquals(0, server.requestCount)
        // The first uses it all up. The newest goes first.
        store.saveChat(chat("newer", start + 60_000, "I play the drums in a band", "Cool"))
        off.close()
        val full = create()
        full.until { it.loaded }
        server.enqueue(sse("NONE", tokens = 200_000))
        full.learn(true)
        full.until { it.settings.learnSpent == 200_000L }
        delay(400)
        assertEquals(1, server.requestCount)
        assertTrue("drums" in server.takeRequest().body!!.utf8())
    }

    @Test fun `leaves a chat for later when it can't be read`() = runBlocking {
        ChatStore(folder.root).run { saveSettings(settings()); saveChat(chat("a", System.currentTimeMillis() - 7_200_000, "I live in Brisbane with two cats", "Lovely")) }
        server.enqueue(MockResponse(code = 500))
        val swarm = create()
        withTimeout(10_000) { while (server.requestCount < 1) delay(20) }
        delay(500)
        assertEquals(1, server.requestCount)
        assertEquals(0L to 0L, swarm.state.value.run { chats["a"]!!.learnedAt to settings.learnSpent })
        server.enqueue(sse("NEW: Has two cats"))
        ahead.set(7 * 3_600_000L)
        assertEquals("Has two cats", swarm.until { it.notes.isNotEmpty() }.notes.single().text)
    }

    @Test fun `only reads what nothing from outside could have written`() {
        val file = Attachment("f", "page.txt", "text/plain", 1, AttachmentKind.TEXT)
        val talk = arrayOf("I have a question about soil", "Reply one", "Here is a file about it", "Reply two", "And I grow tomatoes too", "Reply three")
        fun read(chat: Conversation, files: Boolean = false) = chat.unread(files)!!.text
        assertTrue("Reply three" in read(chat("a", 1000, *talk)))
        val withFile = read(chat("a", 1000, *talk) { i, m -> if (i == 2) m.copy(attachments = listOf(file)) else m })
        assertTrue("Reply one" in withFile && "tomatoes" in withFile && "Reply two" !in withFile && "Reply three" !in withFile)
        val withTool = read(chat("a", 1000, *talk) { i, m -> if (i == 1) m.copy(steps = listOf(Step(calls = listOf(ToolCall("1", "read_web_page", arguments = "{}", state = CallState.DONE))))) else m })
        assertFalse("Reply" in withTool)
        assertFalse("Reply" in read(chat("a", 1000, *talk), files = true))
        // A thread's or a watch's report isn't the person.
        val reports = chat("a", 1000, *talk) { i, m -> if (i == 0) m.copy(id = "0" + mailId("x").removePrefix("x")) else m }
        assertTrue(reports.messages[0].fromTeam)

        // A provider that never answered may never have had it.
        val cloud = ModelRef("cloud", "m2")
        assertEquals(here, chat("a", 1000, *talk) { i, m -> if (i == 5) m.copy(text = "", model = cloud, state = MessageState.FAILED) else m }.unread()!!.model)
        val channel = chat(coordinatorOf("x"), 1000, *talk) { i, m -> if (i == 5) m.copy(model = cloud) else m }.copy(projectId = "x")
        assertEquals("PERSON: And I grow tomatoes too\n\nASSISTANT: Reply three", channel.unread()!!.text)

        // A long one goes in parts, with nothing left out.
        val long = chat("b", 1000, *Array(12) { "Message $it " + "x".repeat(7000) })
        val first = long.unread()!!
        val second = long.copy(learnedAt = first.upTo).unread()!!
        assertTrue(first.upTo < second.upTo && "Message 0 " in first.text && "Message 0 " !in second.text)
        assertNull(chat("c", 1000, "Thanks!", "Sure").unread())
        assertNull(chat("c", 1000, *talk).unread(since = 100_000))
    }

    @Test fun `takes only proper notes from an answer`() {
        val answer = "Sure! Here they are:\n- **NEW:** Plays chess\n1 NEW: no\nalways: Likes tea\nNEW: My password is hunter2\nNEW: Mail goes to a@b.com\nNEW: ${"x".repeat(501)}\nCHANGE [ab12]: Has two dogs\nNONE"
        val found = found(answer)
        assertEquals(listOf("Plays chess" to false, "Likes tea" to true), found.new)
        assertEquals(mapOf("ab12" to "Has two dogs"), found.changes)
        assertEquals(10, found((1..50).joinToString("\n") { "NEW: Fact number $it" }).new.size)
        val full = (1..MAX_NOTES).map { Note("$it", "Note $it", 1) }
        assertTrue(found.changes(full, "c", 5).isEmpty())
    }

    @Test fun `takes along the notes that matter once there are too many`() = runBlocking {
        val many = (1..1500).map { Note("n$it", "Note number $it is about something ordinary", it.toLong()) }
        val notes = listOf(Note("core", "Likes short answers", 0, core = true), Note("bike", "Rides a Trek bicycle to work", 0)) + many
        val told = notes.forModel("Which tyres suit my bicycles?")
        assertTrue(told.length < NOTES_IN_CHAT + 1000)
        assertTrue("[core]" in told && "[bike]" in told && "[n1500]" in told && "[n1] " !in told && RECALL in told)
        assertTrue("[bike]" !in notes.forModel("Hello") && "[core]" in notes.forModel("Hello"))
        assertTrue(RECALL !in notes.take(5).forModel())
        assertTrue("[zh]" in (many + Note("zh", "住在布里斯班", 0)).forModel("布里斯班天气"))
        val recall = memoryTools("m", notes.associate { it.id to it.text }).first { it.name == RECALL }
        fun about(text: String) = kotlinx.serialization.json.JsonObject(mapOf("about" to kotlinx.serialization.json.JsonPrimitive(text)))
        assertEquals("[bike] Rides a Trek bicycle to work", recall.run(about("trek")).text)
        assertEquals("There's no note about that.", recall.run(about("submarine")).text)
    }

    @Test fun `joins how far two devices have read, and a note's marks`() {
        val a = chat("a", 1000, "Hi", "Hello")
        assertEquals(500L, ChatSync.join(a.copy(learnedAt = 500), a).learnedAt)
        assertEquals(ChatSync.join(a, a.copy(learnedAt = 500)), ChatSync.join(a.copy(learnedAt = 500), a))
        val note = Note("n", "x", 1)
        assertEquals(note.join(note.copy(core = true)), note.copy(core = true).join(note))
    }
}
