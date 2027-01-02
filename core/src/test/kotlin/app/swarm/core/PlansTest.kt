package app.swarm.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import java.util.concurrent.ConcurrentLinkedQueue

class PlansTest {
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
        return SwarmController(ChatStore(folder.root), secrets, scope).also { s -> withTimeout(15_000) { s.state.first { it.loaded } } }
    }
    private fun system(request: JsonObject) = ((request["messages"] as JsonArray).first() as JsonObject).text("content").orEmpty()
    private fun tools(request: JsonObject) = (request["tools"] as? JsonArray).orEmpty().mapNotNull { ((it as JsonObject)["function"] as JsonObject).text("name") }
    private suspend fun SwarmController.rests() = withTimeout(15_000) { state.first { it.open?.busy == false } }.open!!
    private suspend fun SwarmController.asks() = withTimeout(15_000) { state.first { s -> s.open?.path()?.last()?.steps?.lastOrNull()?.calls?.any { it.asking } == true } }.open!!.path().last()

    private val remember = uses("remember", """{"text":"They like tea."}""")
    private val plan = uses(PROPOSE_PLAN, """{"plan":"1. Remember the tea"}""")

    @Test fun `changes nothing until the plan is approved`() = runBlocking {
        val swarm = open()
        answers += listOf(remember, plan)
        assertTrue(swarm.send("Note what I drink", plan = true))
        val first = swarm.asks()
        assertEquals(CallState.FAILED, first.steps[0].calls.single().state)
        assertEquals(NOT_PLANNED_YET, first.steps[0].calls.single().result)
        assertEquals("1. Remember the tea", first.steps[1].calls.single().plan())
        assertTrue(PLANNING in system(asked.first()) && tools(asked.first()).containsAll(listOf(PROPOSE_PLAN, CHECKLIST)))
        assertEquals(emptyList<Note>(), swarm.state.value.notes)

        // Not yet: it stays a plan, whatever they say next.
        swarm.answer(first, 1, 0, Answer.NO)
        assertTrue(swarm.rests().planning)
        assertTrue(asked.last().toString().contains("still change nothing"))

        answers += listOf(plan, remember, says("Noted."))
        swarm.send("And sugar", plan = swarm.state.value.open!!.planning)
        swarm.answer(swarm.asks(), 0, 0, Answer.ONCE)
        val done = swarm.rests()
        assertEquals(listOf(CallState.DONE, CallState.DONE), done.path().last().steps.map { it.calls.single().state })
        assertFalse(done.planning)
        assertEquals("They like tea.", swarm.state.value.notes.single().text)

        // From here on it's an ordinary chat.
        swarm.send("Thanks")
        swarm.rests()
        assertTrue(PROPOSE_PLAN !in tools(asked.last()) && PLANNING !in system(asked.last()))
    }

    @Test fun `an empty plan asks nobody and counts for nothing`() = runBlocking {
        val swarm = open()
        answers += listOf(uses(PROPOSE_PLAN, "{}"), remember, says("Hm."))
        swarm.send("Note what I drink", plan = true)
        assertEquals(listOf(CallState.FAILED, CallState.FAILED), swarm.rests().path().last().steps.map { it.calls.single().state })
        assertTrue(swarm.state.value.notes.isEmpty() && swarm.state.value.open!!.planning)
    }

    @Test fun `news from a thread doesn't end the planning`() {
        val asks = Message("a", null, Role.USER, "Do it", plan = true, createdAt = 1)
        val news = Message(mailId("x"), "a", Role.USER, "A thread finished", createdAt = 2)
        assertTrue(news.fromTeam && listOf(asks, news).planning())
        assertFalse(listOf(asks, Message("b", "a", Role.USER, "Just do it", createdAt = 3)).planning())
    }

    @Test fun `only what looks works while planning`() {
        fun tool(name: String, reads: Boolean = false) = Tool(name, name, "", schema(), reads = reads) { ToolResult("") }
        listOf("write_file", "edit_file", "run_command", "push_changes", "run_in_repository", "start_thread", "browser_act", "GitHub_merge").forEach { assertFalse(it, tool(it).worksWhilePlanning()) }
        listOf("read_file", "list_folder", "search_files", CHECKLIST, PROPOSE_PLAN).forEach { assertTrue(it, tool(it).worksWhilePlanning()) }
        assertTrue(tool("GitHub_get_issue", reads = true).worksWhilePlanning())
    }

    @Test fun `a checklist ticks off and goes away`() {
        fun call(items: String, state: CallState = CallState.DONE) = ToolCall("c", CHECKLIST, arguments = """{"items":$items}""", state = state)
        fun chat(vararg replies: Message) = Conversation("c", "t", 0, 0, replies.toList(), replies.last().id)
        fun reply(id: String, parent: String?, vararg calls: ToolCall, state: MessageState = MessageState.DONE) = Message(id, parent, Role.ASSISTANT, "", steps = calls.map { Step("", "", listOf(it)) }, createdAt = 0, state = state)
        val half = call("""[{"text":"Read\n it","state":"done"},{"text":"Write it","state":"doing"},"Test it",{"state":"done"}]""")
        val all = call("""[{"text":"Read it","state":"done"}]""")
        assertEquals(listOf(CheckItem("Read it", CheckState.DONE), CheckItem("Write it", CheckState.DOING), CheckItem("Test it", CheckState.TODO)), chat(reply("1", null, all, half)).checklist())
        // What didn't work doesn't count.
        assertEquals(3, chat(reply("1", null, half, call("[]", CallState.FAILED))).checklist()?.size)
        assertNull(chat(reply("1", null, half, all)).checklist())
        assertEquals(1, chat(reply("1", null, half, all, state = MessageState.STREAMING)).checklist()?.size)
        assertEquals(3, chat(reply("1", null, half), reply("2", "1")).checklist()?.size)
        assertNull(chat(reply("1", null, half), reply("2", "1"), reply("3", "2")).checklist())
    }
}
