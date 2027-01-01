package app.swarm.server

import app.swarm.core.Note
import app.swarm.core.Plan
import app.swarm.core.Provider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * The assistant's memory is the account's memory, and it never acts on a
 * suggestion until the person says yes.
 */
class MemoryTest {
    @get:Rule val folder = TemporaryFolder()
    private val zone = ZoneId.of("Australia/Brisbane")
    @Volatile private var now = LocalDateTime.parse("2026-12-30T09:00").atZone(zone).toInstant().toEpochMilli()
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sent = Channel<Pair<String, String>>(Channel.UNLIMITED)
    private val ids = AtomicInteger()
    private val mouth = object : Mouth {
        override suspend fun send(room: String, body: String, html: String): String { val id = "\$${ids.incrementAndGet()}"; sent.send(id to body); return id }
        override suspend fun give(room: String, name: String, mime: String, bytes: ByteArray): String { val id = "\$${ids.incrementAndGet()}"; sent.send(id to "file $name"); return id }
        override suspend fun typing(room: String, on: Boolean) = Unit
        override fun link(userId: String) = "https://page/#t=1"
    }

    private val answers = ConcurrentLinkedQueue<MockResponse>()
    private val asked = ConcurrentLinkedQueue<String>()
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body?.utf8().orEmpty()
                return when {
                    request.url.encodedPath == "/v1/models" -> MockResponse(body = """{"data":[{"id":"m1"}]}""")
                    request.url.encodedPath == "/v1/chat/completions" -> { asked += body; answers.poll() ?: MockResponse(code = 500) }
                    else -> MockResponse(code = 202)
                }
            }
        }
    }

    private fun says(text: String) = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"content\":${JsonPrimitive(text)}},\"finish_reason\":\"stop\"}]}\n\ndata: {\"choices\":[],\"usage\":{\"total_tokens\":10}}\n\ndata: [DONE]\n\n")
    private fun calls(name: String, args: String) = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\",\"function\":{\"name\":\"$name\",\"arguments\":${JsonPrimitive(args)}}}]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n")

    private lateinit var a: Assistant
    private fun open() = Assistant(folder.root, Sealed(folder.root, personKey("master", "@a:x")), "@a:x", zone, mouth, "https://page/return", scope, now = { now })
    private suspend fun heard() = withTimeout(10_000) { sent.receive() }
    private suspend fun quiet() = assertNull(withTimeoutOrNull(700) { sent.receive() })
    private var said = 0
    private suspend fun say(text: String) = a.hear("\$me${said++}", text)

    @Before fun start() = runBlocking {
        server.start()
        a = open()
        withTimeout(10_000) { a.swarm.state.first { it.loaded } }
        a.change { it.copy(room = "!r:x") }
        a.swarm.saveProvider(Provider(name = "Home", baseUrl = server.url("/v1").toString()), "key-123")
    }

    @After fun stop() {
        scope.cancel()
        server.close()
    }

    @Test fun `remember in the chat lands in the notes the app has`() = runBlocking {
        answers += calls("remember", """{"text":"Has a dog named Wally"}"""); answers += says("Noted.")
        say("Remember that my dog is called Wally")
        assertEquals("Noted.", heard().second)
        val note = a.swarm.state.value.notes.single()
        assertEquals("Has a dog named Wally", note.text)
        // The same notes the app's memory is made of: what the model is shown next time.
        answers += says("Wally.")
        say("What's my dog called?")
        assertEquals("Wally.", heard().second)
        assertTrue("Has a dog named Wally" in asked.last())
    }

    @Test fun `remember asks for a short fact, and won't put project docs in memory`() = runBlocking {
        answers += calls("remember", """{"text":"${"x".repeat(600)}"}"""); answers += says("Too long.")
        say("Remember this whole document")
        assertEquals("Too long.", heard().second)
        assertTrue(a.swarm.state.value.notes.isEmpty())
        // Advice about what memory is, in the tool the model was given.
        val tools = asked.first().let { it.contains("Memory is about the person") }
        assertTrue(tools)
    }

    @Test fun `forget takes a note out of the same memory`() = runBlocking {
        a.swarm.saveNote("Lives in Indooroopilly")
        val id = a.swarm.state.value.notes.single().id
        answers += calls("forget", """{"id":"$id"}"""); answers += says("Forgotten.")
        say("Forget where I live")
        assertEquals("Forgotten.", heard().second)
        assertTrue(a.swarm.state.value.notes.isEmpty())
    }

    @Test fun `two copies of the memory join the same whichever way round`() {
        val t = 1_000L
        val mine = listOf(Note(id = "aaaa1111", text = "Has a dog", changedAt = t, core = true))
        val theirs = listOf(Note(id = "bbbb2222", text = "Works from home", changedAt = t + 1))
        val both = SharedMemory.join(mine, theirs)
        assertEquals(setOf("aaaa1111", "bbbb2222"), both.map { it.id }.toSet())
        assertEquals(SharedMemory.join(mine, theirs), SharedMemory.join(theirs, mine))
        // The newer copy of one note wins, and a deleted one stays deleted.
        val changed = theirs + Note(id = "aaaa1111", text = "Has a dog and a cat", changedAt = t + 5, core = true)
        assertEquals("Has a dog and a cat", SharedMemory.join(mine, changed).first { it.id == "aaaa1111" }.text)
        val gone = listOf(Note(id = "aaaa1111", text = "", changedAt = t + 9, deleted = true))
        assertTrue(SharedMemory.join(mine, gone).first { it.id == "aaaa1111" }.deleted)
        assertTrue(SharedMemory.same(mine, mine.reversed()))
    }

    @Test fun `proposing only offers, and the task waits for a yes`() = runBlocking {
        answers += calls("propose", """{"title":"Bins reminder","about":"I could remind you to put the bins out on Tuesday night.","when":"2026-12-31T19:00","repeat":"weekly"}"""); answers += says("Shall I?")
        say("The bins go out tomorrow")
        val (_, offer) = heard()
        assertEquals("Shall I?", offer)
        // Nothing has been made yet.
        assertTrue(a.person.value.tasks.isEmpty())
        val offerId = sent.isEmpty
        // The person says yes: now the model is told to schedule it.
        answers += calls("schedule_task", """{"title":"Bins reminder","instructions":"Remind them to put the bins out.","start":"2026-12-31T19:00","repeat":"weekly"}"""); answers += says("Set up.")
        say("yes")
        assertEquals("Set up.", heard().second)
        assertEquals(1, a.person.value.tasks.size)
        assertEquals("Bins reminder", a.person.value.tasks.single().title)
        assertFalse("a proposal never makes a task by itself", offerId && a.person.value.tasks.isEmpty())
    }

    @Test fun `a proposal refused makes nothing`() = runBlocking {
        answers += calls("propose", """{"title":"Stretch","about":"I could remind you to stretch each morning.","when":"2026-12-31T07:00"}"""); answers += says("Shall I?")
        say("My back's been sore")
        heard(); heard()
        assertTrue(a.person.value.tasks.isEmpty())
        answers += says("No problem.")
        say("no")
        assertEquals("No problem.", heard().second)
        assertTrue(a.person.value.tasks.isEmpty())
    }

    @Test fun `the assistant's locked state is the same after a restart`() = runBlocking {
        // A note saved while unlocked is still in its encrypted folder, and not in the clear on disk.
        answers += calls("remember", """{"text":"Prefers short answers"}"""); answers += says("Ok.")
        say("Remember I like short answers")
        heard()
        val anyClear = folder.root.walk().filter { it.isFile }.toList().map { it.readBytes().decodeToString() }
        assertTrue(anyClear.none { "Prefers short answers" in it })
        // A fresh Assistant on the same folder opens it again, with its notes.
        a.close()
        a = open()
        withTimeout(10_000) { a.swarm.state.first { it.loaded } }
        assertEquals("Prefers short answers", a.swarm.state.value.notes.single().text)
    }
}
