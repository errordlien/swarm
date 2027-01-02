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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** Chats that are more than a model at home can take. */
class RoomTest {
    @get:Rule val folder = TemporaryFolder()
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val secrets = object : SecretStore { @Volatile var text: String? = null; override fun read() = text; override fun write(text: String) { this.text = text } }
    /** What the server says at each address. */
    private val pages = ConcurrentHashMap<String, String>()
    private val asked = CopyOnWriteArrayList<JsonObject>()
    private var answer: (JsonObject) -> MockResponse = { says("ok") }

    private fun says(text: String) = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"content\":${JsonPrimitive(text)}},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
    private fun words(request: JsonObject) = request["messages"].toString()
    private fun sumsUp(request: JsonObject) = "Write the summary now." in words(request)
    private fun tokens(request: JsonObject) = tokensIn((request["messages"] as JsonArray).map { it as JsonObject })

    private fun provider(): Provider {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "GET") return pages[request.url.encodedPath]?.let { MockResponse(body = it) } ?: MockResponse(code = 404)
                val body = parse(request.body!!.utf8()) as JsonObject
                if (body["max_tokens"] != null) { pages["/api/ps"] = ps(4096); return MockResponse(body = "{}") }
                asked += body
                return answer(body)
            }
        }
        server.start()
        return Provider("p", "Home", server.url("/v1").toString())
    }
    private fun ps(room: Int) = """{"models":[{"name":"m1:latest","model":"m1:latest","context_length":$room}]}"""

    @After fun end() { scope.cancel(); server.close() }

    private suspend fun SwarmController.until(test: (SwarmState) -> Boolean) = withTimeout(15_000) { state.first(test) }

    /** Swarm with a chat of [turns] questions and answers of about [size] letters each. */
    private suspend fun open(turns: Int, size: Int, settings: Settings.() -> Settings = { this }, edit: (Int, Message) -> Message = { _, m -> m }): SwarmController {
        val p = provider()
        val ref = ModelRef("p", "m1")
        val messages = (0 until turns * 2).map { i ->
            edit(i, Message("x$i", if (i == 0) null else "x${i - 1}", if (i % 2 == 0) Role.USER else Role.ASSISTANT, "Part $i. " + "word ".repeat(size / 5), model = ref.takeIf { i % 2 == 1 }, createdAt = 1000L + i))
        }
        ChatStore(folder.root).run {
            saveSettings(Settings(providers = listOf(p), model = ref, webPages = false, memory = false, localCode = false, noImages = true).settings())
            if (turns > 0) saveChat(Conversation("c", "c", 1, messages.last().createdAt, messages, messages.last().id, ref))
        }
        val swarm = SwarmController(ChatStore(folder.root), secrets, scope)
        swarm.until { it.loaded }
        if (turns > 0) swarm.open("c")
        return swarm
    }
    private suspend fun SwarmController.ask(text: String): Message {
        assertTrue(send(text))
        return until { s -> s.open?.busy == false && s.open!!.path().any { it.text == text } }.open!!.path().last()
    }

    @Test fun `asks each kind of server how much room there is`() = runBlocking {
        val p = provider()
        suspend fun room(model: String = "m1") = Rooms().of(p, null, model)
        assertEquals(Rooms.HOME, room())
        pages["/v1/models"] = """{"data":[{"id":"m1","max_model_len":9000}]}"""
        assertEquals(9000, room())
        pages["/props"] = """{"default_generation_settings":{"n_ctx":8192}}"""
        assertEquals(8192, room())
        pages["/api/v0/models"] = """{"data":[{"id":"m1","state":"loaded","max_context_length":99999,"loaded_context_length":7000}]}"""
        assertEquals(7000, room())
        pages["/api/v1/models"] = """{"models":[{"key":"m1","max_context_length":99999,"loaded_instances":[{"id":"m1","config":{"context_length":6000}}]}]}"""
        assertEquals(6000, room())
        // Loaded first, as until then it isn't settled.
        pages["/api/ps"] = """{"models":[]}"""
        assertEquals(6000, room())
        pages.keys.removeAll { it != "/api/ps" }
        pages["/api/ps"] = """{"models":[]}"""
        assertEquals(4096, room())
        assertEquals(Int.MAX_VALUE, room("big:120b-cloud"))

        val rooms = Rooms()
        rooms.of(p, null, "m1")
        rooms.learn(p, "m1", 2000)
        assertEquals(2000, rooms.of(p, null, "m1"))
        // The person gave it more.
        pages["/api/ps"] = ps(16_000)
        assertEquals(16_000, rooms.of(p, null, "m1"))
        assertNull(Rooms().of(Provider("c", "Cloud", "https://example.com/v1"), null, "m"))
    }

    @Test fun `sums up the start of a long chat, once, and keeps the chat itself`() = runBlocking {
        pages["/api/ps"] = ps(4096)
        answer = { if (sumsUp(it)) says("They want a shed by the fence.") else says("Sure.") }
        val swarm = open(turns = 12, size = 1500)
        val reply = swarm.ask("What now?")
        assertEquals("Sure.", reply.text)
        assertEquals("They want a shed by the fence.", reply.recap!!.text)
        assertTrue("summed up" in reply.notice!!)
        asked.forEach { assertTrue("${tokens(it)}", tokens(it) <= 3072) }
        val sums = asked.count(::sumsUp)
        assertTrue("$sums", sums in 1..6)
        val last = words(asked.last())
        assertTrue("shed by the fence" in last && "What now?" in last && "Part 0." !in last)
        assertEquals(26, swarm.state.value.open!!.messages.size)

        // The next one goes on from there.
        val next = swarm.ask("And then?")
        assertNull(next.recap)
        assertNull(next.notice)
        assertEquals(sums, asked.count(::sumsUp))
        assertTrue("shed by the fence" in words(asked.last()) && "Sure." in words(asked.last()))

        // With more room, it gets everything again.
        pages["/api/ps"] = ps(64_000)
        swarm.ask("Really?")
        assertTrue("Part 0." in words(asked.last()) && "shed by the fence" !in words(asked.last()))
        // And it's still there after a restart.
        assertEquals("They want a shed by the fence.", ChatStore(folder.root).loadChats().first().messages.firstNotNullOf { it.recap }.text)
    }

    @Test fun `leaves short chats and the cloud's alone`() = runBlocking {
        val swarm = open(turns = 2, size = 500, settings = { copy(guides = builtInGuides.map { Guide(it.id, it.name, on = false) }) })
        assertNull(swarm.ask("Hi").notice)
        assertEquals(1, server.requestCount)
    }

    @Test fun `shortens what tools said before it sums anything up`() = runBlocking {
        pages["/api/ps"] = ps(8192)
        val swarm = open(turns = 3, size = 300) { i, m -> if (i == 1) m.copy(steps = listOf(Step(calls = listOf(ToolCall("c", "read", arguments = """{"path":"${"a".repeat(20_000)}"}""", state = CallState.DONE, result = "b".repeat(30_000)))))) else m }
        val reply = swarm.ask("Go on")
        assertNull(reply.recap)
        assertNull(reply.notice)
        assertEquals(1, asked.size)
        assertTrue(tokens(asked.single()) <= 6144)
    }

    @Test fun `tries again with less when the server says it's too long`() = runBlocking {
        answer = { r ->
            if (sumsUp(r)) says("Short.")
            else if (tokens(r) > 3000) MockResponse(code = 400, body = """{"error":{"code":400,"message":"request (9000 tokens) exceeds the available context size (4096 tokens), try increasing it","type":"exceed_context_size_error","n_prompt_tokens":9000,"n_ctx":4096}}""")
            else says("Fits.")
        }
        val reply = open(turns = 10, size = 1500).ask("What now?")
        assertEquals("Fits.", reply.text)
        assertEquals("Short.", reply.recap!!.text)
        assertEquals(1, asked.count { tokens(it) > 3072 })
    }

    @Test fun `tries once more with less when the model crashes`() = runBlocking {
        answer = { r -> if (sumsUp(r)) says("Short.") else if (tokens(r) > 5000) MockResponse(body = "data: {\"error\":{\"message\":\"The model has crashed without additional information. (Exit code: 18446744072635812000)\"}}\n\n") else says("Fits.") }
        val reply = open(turns = 10, size = 1500).ask("What now?")
        assertEquals("Fits.", reply.text)
        assertTrue("stopped working" in reply.notice!!)
    }

    @Test fun `says so when the model keeps crashing`() = runBlocking {
        answer = { MockResponse(code = 500, body = """{"error":{"message":"llama runner process has terminated: exit status 2"}}""") }
        val reply = open(turns = 10, size = 1500).ask("What now?")
        assertEquals(MessageState.FAILED, reply.state)
        assertTrue("stopped working" in reply.notice!!)
        assertEquals(2, asked.size)
    }

    @Test fun `carries on when the summary fails`() = runBlocking {
        pages["/api/ps"] = ps(4096)
        answer = { if (sumsUp(it)) MockResponse(code = 500) else says("Sure.") }
        val reply = open(turns = 12, size = 1500).ask("What now?")
        assertEquals("Sure.", reply.text)
        assertNull(reply.recap)
        assertTrue("couldn't be summed up" in words(asked.last()) && "What now?" in words(asked.last()))
    }

    @Test fun `says so when what was just sent is too much`() = runBlocking {
        pages["/api/ps"] = ps(4096)
        val reply = open(turns = 0, size = 0).ask("Read this: " + "word ".repeat(10_000) + "the end")
        assertEquals("ok", reply.text)
        assertTrue("Only part" in reply.notice!!)
        assertTrue(tokens(asked.single()) <= 3072)
        assertTrue("the end" in words(asked.single()))
    }

    @Test fun `answers without tools when there's no room for them, and says what to do`() = runBlocking {
        pages["/api/ps"] = ps(4096)
        val many = (1..30).map { ServerTool("tool$it", description = "Does a thing. ".repeat(40), schema = buildJsonObject { put("type", "object") }) }
        val swarm = open(turns = 0, size = 0, settings = { copy(servers = listOf(ToolServer(name = "Big", url = "https://example.com/mcp", tools = many))) })
        val reply = swarm.ask("Hi")
        assertEquals("ok", reply.text)
        assertNull(asked.single()["tools"])
        assertTrue("4k tokens" in reply.notice!! && "Ollama" in reply.notice!!)
    }

    @Test fun `says which services have no tools here, and asks those that can answer again`() = runBlocking {
        pages["/api/ps"] = ps(32768)
        val home = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val id = (parse(request.body!!.utf8()) as JsonObject).text("id")
                    return MockResponse.Builder().setHeader("Content-Type", "application/json").body("""{"jsonrpc":"2.0","id":$id,"result":{"tools":[{"name":"lamp"}]}}""").build()
                }
            }
            start()
        }
        // As they are once settings came from another device.
        val swarm = open(turns = 0, size = 0, settings = { copy(deviceName = "GAME", servers = listOf(
            ToolServer(name = "Microsoft 365", url = Microsoft365.URL, preset = "microsoft-graph"),
            ToolServer(name = "Home", url = home.url("/mcp").toString()),
            ToolServer(name = "Old", url = "https://example.com/mcp", on = false),
        )) })
        assertEquals("ok", swarm.ask("Any mail?").text)
        val said = words(asked.last())
        assertTrue(said, "GAME" in said && "Microsoft 365 (not signed in on this device), Old (turned off by the person)." in said)
        assertTrue("GitHub" in said.substringAfter("Not set up: ") && "Microsoft 365 (Outlook" !in said)
        assertTrue("Home_lamp" in asked.last()["tools"].toString())
        assertEquals(listOf("lamp"), swarm.state.value.settings.servers[1].tools.map { it.name })
        home.close()
    }

    @Test fun `keeps going through a long job`() = runBlocking {
        pages["/api/ps"] = ps(8192)
        var rounds = 0
        answer = {
            if (++rounds > 30) says("Done.") else MockResponse(body = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c$rounds\",\"function\":{\"name\":\"list_project_docs\",\"arguments\":\"{}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n")
        }
        val swarm = open(turns = 0, size = 0)
        val project = Project("g", "Garden")
        swarm.saveProject(project)
        repeat(60) { swarm.saveDoc("g", "a-document-with-quite-a-long-name-$it.md", "x", new = true) }
        swarm.openProject("g")
        val reply = swarm.ask("Look at it all")
        assertEquals(reply.notice, "Done.", reply.text)
        assertEquals(30, reply.steps.size)
        // The chat keeps every word, though the model got less.
        assertTrue(reply.steps.all { "a-document-with-quite-a-long-name-59" in it.calls.single().result!! })
        asked.forEach { assertTrue("${tokens(it)}", tokens(it) + tokensIn((it["tools"] as JsonArray).map { t -> t as JsonObject }) <= 6144) }
        assertTrue("rounds of tools" in words(asked.last()))
    }

    @Test fun `counts and shortens`() {
        assertEquals(100, tokensIn("a".repeat(300)))
        assertEquals(300, tokensIn("字".repeat(300)))
        listOf("a".repeat(50_000), "字".repeat(50_000)).forEach { assertTrue(tokensIn(fitting(it, 500)) <= 500) }
        assertEquals("short", fitting("short", 500))
        val args = parse("""{"files":[{"path":"p","content":"${"x".repeat(5000)}"}],"n":5}""") as JsonObject
        assertTrue(shortenIn(args, 200).toString().length < 400)
        assertFalse("characters" in shortenIn(args, 5000).toString())
    }
}
