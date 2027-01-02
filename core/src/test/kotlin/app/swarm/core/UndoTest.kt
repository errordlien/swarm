package app.swarm.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue

class UndoTest {
    @get:Rule val folder = TemporaryFolder()
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val secrets = object : SecretStore { @Volatile var text: String? = null; override fun read() = text; override fun write(text: String) { this.text = text } }
    private val answers = ConcurrentLinkedQueue<MockResponse>()
    private val asked = ConcurrentLinkedQueue<JsonObject>()

    @After fun end() { scope.cancel(); server.close() }

    private fun says(text: String) = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"content\":${JsonPrimitive(text)}},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
    private fun uses(name: String, args: String) = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c0\",\"function\":{\"name\":\"$name\",\"arguments\":${JsonPrimitive(args)}}}]}}]}\n\ndata: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n")

    private suspend fun open(): SwarmController {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "GET") return if (request.url.encodedPath == "/api/ps") MockResponse(body = """{"models":[{"model":"m1:latest","context_length":32000}]}""") else MockResponse(code = 404)
                asked += parse(request.body!!.utf8()) as JsonObject
                return answers.poll() ?: says("ok")
            }
        }
        server.start()
        ChatStore(folder.root).saveSettings(Settings(providers = listOf(Provider("p", "Home", server.url("/v1").toString())), model = ModelRef("p", "m1"), webPages = false, memory = true, learn = false, localCode = false, noImages = true))
        return SwarmController(ChatStore(folder.root), secrets, scope, computer = ::computerTools).also { s -> withTimeout(15_000) { s.state.first { it.loaded } } }
    }
    private fun system(request: JsonObject) = ((request["messages"] as JsonArray).first() as JsonObject).text("content").orEmpty()
    private suspend fun SwarmController.rests() = withTimeout(15_000) { state.first { it.open?.busy == false } }.open!!

    private val edits = { m: Message -> m.edits.map { Triple(it.path, it.kind, it.state) } }
    private fun write(path: String, text: String) = uses("write_file", """{"path":"$path","content":"$text"}""")
    /** Git keeps an eye on it, so changes there don't ask. */
    private fun work() = folder.newFolder("work").also { File(it, ".git").mkdir(); File(it, "old.txt").writeText("first") }
    private suspend fun SwarmController.undone(messageId: String): Conversation {
        undo(state.value.openId!!, messageId)
        return withTimeout(15_000) { state.first { s -> s.open!!.undoable(messageId).all { it.why != null } } }.open!!
    }

    @Test fun `puts files back to before any reply`() = runBlocking {
        val swarm = open(); val work = work(); val old = File(work, "old.txt"); val new = File(work, "sub/new.txt")
        swarm.workIn(work.path)
        answers += listOf(write("old.txt", "second"), write("old.txt", "third"), write("sub/new.txt", "a"), says("Done."))
        swarm.send("Go")
        val first = swarm.rests().path().last()
        assertEquals(listOf(Triple("old.txt", EditKind.CHANGED, EditState.DONE), Triple("sub/new.txt", EditKind.MADE, EditState.DONE)), edits(first))
        answers += listOf(write("old.txt", "fourth"), says("More."))
        swarm.send("More")
        val second = swarm.rests().path().last()

        // Just the last reply.
        assertEquals(1, swarm.state.value.open!!.undoable(second.id).size)
        swarm.undone(second.id)
        assertEquals("third", old.readText())
        assertEquals("a", new.readText())
        // The model hears of it, and it's not told of files that were changed again since.
        answers += listOf(write("old.txt", "fifth"), says("Right."))
        // The last of undoing may still be on its way.
        withTimeout(15_000) { while (!swarm.send("Hm")) delay(20) }
        swarm.rests()
        assertTrue(asked.any { "are as they were before: old.txt." in system(it) })
        val all = swarm.undone(first.id)
        assertEquals("first", old.readText())
        assertFalse(new.exists())
        assertTrue(all.messages.flatMap { it.edits }.all { it.state == EditState.UNDONE })
        assertEquals(emptyList<KeptEdit>(), UndoLog(ChatStore(folder.root)).kept(all.id))
    }

    @Test fun `leaves alone what someone else changed since`() = runBlocking {
        val swarm = open(); val work = work(); val old = File(work, "old.txt")
        swarm.workIn(work.path)
        answers += listOf(write("old.txt", "second"), write("new.txt", "a"), says("Done."))
        swarm.send("Go")
        val reply = swarm.rests().path().last()
        old.writeText("mine, and longer")
        val after = swarm.undone(reply.id).path().last().edits
        assertEquals("mine, and longer", old.readText())
        assertFalse(File(work, "new.txt").exists())
        assertEquals(listOf(EditState.DONE, EditState.UNDONE), after.map { it.state })
        assertTrue(after[0].why!!.contains("changed since"))
        assertNull(after[1].why)
        assertEquals(1, swarm.state.value.open!!.undoable(reply.id).size)
    }

    @Test fun `keeps only so much, and drops the oldest first`() {
        val log = UndoLog(ChatStore(folder.root), most = 10)
        fun change(path: String, from: Int) = FileChange(path, ByteArray(6), "$from", "${from + 1}")
        log.add("c", "m1", "k", "f", null, listOf(change("a", 1)))
        log.add("c", "m1", "k", "f", null, listOf(change("a", 2)))
        assertEquals("1" to "3", log.kept("c").single().run { before to after })
        log.add("c", "m2", "k", "f", null, listOf(change("b", 1)))
        assertEquals(listOf("b"), log.kept("c").map { it.path })
        assertEquals(6, log.content("c", log.kept("c").single())!!.size)
        // A file that came and went is nothing to undo.
        log.add("c", "m3", "k", "f", null, listOf(FileChange("x", null, null, "1")))
        log.add("c", "m3", "k", "f", null, listOf(FileChange("x", ByteArray(1), "1", null)))
        assertEquals(1, log.kept("c").size)
    }

    @Test fun `shows the person all a chat changed in a folder`() = runBlocking {
        val swarm = open(); val work = work()
        swarm.workIn(work.path)
        answers += listOf(write("old.txt", "second"), write("new.txt", "a"), says("Done."), write("old.txt", "third"), says("Done."))
        swarm.send("Go"); val id = swarm.rests().id
        swarm.send("More"); swarm.rests()
        val changes = swarm.panel(id, PanelAsk.Changes) as PanelAnswer.Changes
        val place = changes.places.single()
        assertEquals("work", place.name)
        assertEquals(listOf("new.txt" to EditKind.MADE, "old.txt" to EditKind.CHANGED), changes.files.map { it.path to it.kind })
        // From before the first change to how it is now.
        assertEquals(PanelAnswer.Change("first", "third"), swarm.panel(id, PanelAsk.Change(place.key, "old.txt")))
        assertEquals(PanelAnswer.Change(null, "a"), swarm.panel(id, PanelAsk.Change(place.key, "new.txt")))
    }

    @Test fun `puts comments on lines into one message`() {
        val notes = listOf(LineNote("k", "r/src/a.kt", 12, false, "    val a = 1", "Why one?"), LineNote("k", "r/b.kt", null, false, "", "Not needed."))
        assertEquals("2 comments on your changes:\n\nr/src/a.kt, line 12\n> val a = 1\nWhy one?\n\nr/b.kt\nNot needed.", notes.written())
        assertEquals("A comment on your changes:\n\nr/src/a.kt, old line 3\n> x\nNo", listOf(LineNote("k", "r/src/a.kt", 3, true, "x", " No ")).written())
    }
}
