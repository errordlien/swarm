package app.swarm.server

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.Json
import app.swarm.core.ChatException
import app.swarm.core.Answer
import app.swarm.core.MAIN_CHANNEL
import app.swarm.core.Repeat
import app.swarm.core.Watch
import app.swarm.core.Plan
import app.swarm.core.Provider
import app.swarm.core.ToolServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/** One assistant with a pretend chat, model and tool server. */
class AssistantTest {
    @get:Rule val folder = TemporaryFolder()
    private val zone = ZoneId.of("Australia/Brisbane")
    @Volatile private var now = LocalDateTime.parse("2026-12-30T09:00").atZone(zone).toInstant().toEpochMilli()
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sent = Channel<Pair<String, String>>(Channel.UNLIMITED)
    private val ids = AtomicInteger()
    /** How long Synapse takes to say what a message is called, after the person has it. */
    @Volatile private var slow = 0L
    private val mouth = object : Mouth {
        override suspend fun send(room: String, body: String, html: String, quiet: Boolean): String { val id = "\$${ids.incrementAndGet()}"; sent.send(id to body); delay(slow); return id }
        override suspend fun give(room: String, name: String, mime: String, bytes: ByteArray): String { val id = "\$${ids.incrementAndGet()}"; sent.send(id to "$mime $name ${bytes.size > 100}"); return id }
        override suspend fun typing(room: String, on: Boolean) = Unit
        override fun link(userId: String) = "https://page/#t=1"
    }

    /** What the model says next, and what it was asked. */
    private val answers = ConcurrentLinkedQueue<MockResponse>()
    private val asked = ConcurrentLinkedQueue<String>()
    private val used = ConcurrentLinkedQueue<String>()
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body?.utf8().orEmpty()
                return when {
                    request.url.encodedPath == "/v1/models" -> MockResponse(body = """{"data":[{"id":"m1"}]}""")
                    request.url.encodedPath == "/v1/chat/completions" -> { asked += body; answers.poll() ?: MockResponse(code = 500) }
                    "tools/call" in body && "Ask first" in body && "inputResponses" !in body -> reply(body, """{"resultType":"input_required","requestState":"s1","inputRequests":{"q":{"method":"elicitation/create","params":{"message":"Which folder?","requestedSchema":{"type":"object","properties":{"folder":{"type":"string","title":"Folder"},"copies":{"type":"integer"}},"required":["folder"]}}}}}""")
                    "tools/call" in body -> { used += body; reply(body, """{"content":[{"type":"text","text":"Sent."}]}""") }
                    "tools/list" in body -> reply(body, """{"tools":[{"name":"send_mail","title":"Send mail","inputSchema":{"type":"object","properties":{"to":{"type":"string"}}}}]}""")
                    "\"initialize\"" in body -> reply(body, """{"protocolVersion":"2025-06-18","capabilities":{"tools":{}},"serverInfo":{"name":"x","version":"1"}}""")
                    else -> MockResponse(code = 202)
                }
            }
        }
    }

    private fun reply(body: String, result: String) = MockResponse.Builder().addHeader("Content-Type", "application/json").body("""{"jsonrpc":"2.0","id":${Regex("\"id\":(\"[^\"]*\"|\\d+)").find(body)!!.groupValues[1]},"result":$result}""").build()
    private fun says(text: String, tokens: Int = 10) = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"content\":${JsonPrimitive(text)}},\"finish_reason\":\"stop\"}]}\n\ndata: {\"choices\":[],\"usage\":{\"total_tokens\":$tokens}}\n\ndata: [DONE]\n\n")
    private fun calls(name: String, args: String) = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\",\"function\":{\"name\":\"$name\",\"arguments\":${JsonPrimitive(args)}}}]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n")

    private lateinit var a: Assistant
    private fun open() = Assistant(folder.root, Sealed(folder.root, personKey("master", "@a:x")), "@a:x", zone, mouth, "https://page/return", scope, now = { now })
    private suspend fun heard() = withTimeout(10_000) { sent.receive() }
    private suspend fun quiet() = assertNull(withTimeoutOrNull(700) { sent.receive() })
    /** Ticks once nothing is running any more. */
    private suspend fun tick() { withTimeout(10_000) { a.person.first { p -> p.tasks.none { it.running } } }; a.tick() }
    private var said = 0
    private suspend fun say(text: String, replyTo: String? = null) = a.hear("\$me${said++}", text, replyTo = replyTo)

    @Before fun start() = runBlocking {
        server.start()
        a = open()
        withTimeout(10_000) { a.swarm.state.first { it.loaded } }
        a.change { it.copy(room = "!r:x") }
        a.swarm.saveProvider(Provider(name = "Home", baseUrl = server.url("/v1").toString()), "key-123")
        a.swarm.saveServer(ToolServer(name = "Mail", url = server.url("/mcp").toString()), "")
    }

    @After fun stop() {
        scope.cancel()
        server.close()
    }

    @Test fun `answers in the chat and keeps going from there`() = runBlocking {
        answers += says("Hi **there**"); answers += says("Still here")
        say("Hello")
        assertEquals("Hi **there**", heard().second)
        assertTrue("Wednesday 30 December 2026, 9:00 am" in asked.poll())
        say("And now?")
        assertEquals("Still here", heard().second)
        assertTrue("Hi **there**" in asked.poll())
        // Carried on in the app, it still runs here, where its tasks are.
        assertEquals(app.swarm.core.HERE, a.swarm.state.value.chats.values.single().runsOn)
        say("Settings")
        assertTrue("https://page/#t=1" in heard().second)
        assertTrue(asked.isEmpty())
        // Nothing readable is left on the disk.
        // One that's being saved right then is moved into place, so look again until a whole round found every file.
        withTimeout(10_000) {
            while (true) {
                val texts = try { folder.root.walk().filter { it.isFile }.toList().map { it.name to it.readBytes().decodeToString() } } catch (_: java.io.FileNotFoundException) { delay(50); continue }
                assertTrue(texts.isNotEmpty())
                texts.forEach { (name, text) -> assertFalse(name, "there" in text || "key-123" in text || "!r:x" in text) }
                break
            }
        }
    }

    @Test fun `keeps the documents of every project, encrypted`() = runBlocking {
        a.swarm.saveProject(app.swarm.core.Project(id = "garden", name = "Garden"))
        a.swarm.saveProject(app.swarm.core.Project(id = "shed", name = "Shed"))
        answers += calls("create_project_doc", """{"project":"garden","name":"beds.md","content":"Bed one: tomatoes"}""")
        answers += calls("create_project_doc", """{"name":"beds.md","content":"Bed one: tomatoes"}""")
        answers += calls("list_project_docs", "{}"); answers += says("Done")
        say("Write down the beds")
        assertEquals("Done", heard().second)
        assertTrue("projects keep their own documentation" in asked.first())
        assertTrue("They are: Garden, Shed" in asked.last())
        assertTrue("beds.md (1 KB" in asked.last())
        val docs = File(folder.root, "projects/garden/docs").listFiles()!!
        assertTrue(docs.single().name.endsWith(".md"))
        assertFalse("tomatoes" in docs.single().readBytes().decodeToString())
        assertFalse(File(folder.root, "projects/shed").exists())
        // One that's for a task can look, but nobody's there to see what it writes.
        asked.clear()
        answers += calls("schedule_task", """{"title":"Beds","instructions":"Read the beds","start":"2026-12-30T09:30","repeat":"once"}"""); answers += says("Ok")
        say("Later"); heard()
        now += 3_600_000
        asked.clear()
        answers += calls("read_project_doc", """{"project":"Garden","name":"beds.md"}"""); answers += says("Tomatoes")
        tick()
        assertTrue("Tomatoes" in heard().second)
        assertFalse("update_project_doc" in asked.first())
        assertTrue("Bed one: tomatoes" in asked.last())
    }

    @Test fun `sends the files it makes`() = runBlocking {
        answers += calls("make_document", """{"file_name":"Plan.pdf","markdown":"# Old"}""")
        answers += calls("make_document", """{"file_name":"Plan.pdf","markdown":"# Plan\n\nGo."}"""); answers += says("Done")
        say("Write it down")
        assertEquals("Done", heard().second)
        assertEquals("application/pdf Plan.pdf true", heard().second)
        quiet()
    }

    @Test fun `asks before using a tool, and takes yes only for that`() = runBlocking {
        answers += calls("Mail_send_mail", """{"to":"bob"}"""); answers += says("Done")
        say("Mail Bob")
        val (id, text) = heard()
        assertTrue(text, "Mail: Send mail" in text && "To: bob" in text)
        assertTrue(used.isEmpty())
        say("yes")
        assertEquals("Done", heard().second)
        assertEquals(1, used.size)
        // It's over, so another yes is just something they said.
        a.react(id, "👍")
        assertEquals("That's already been settled.", heard().second)

        answers += calls("Mail_send_mail", """{"to":"eve"}"""); answers += says("Left it"); answers += says("Sunny")
        say("Mail Eve")
        heard()
        say("Actually, how's the weather?")
        assertEquals(setOf("Left it", "Sunny"), setOf(heard().second, heard().second))
        assertEquals(1, used.size)
    }

    @Test fun `a yes after something else was said has to point at the question`() = runBlocking {
        answers += calls("Mail_send_mail", """{"to":"bob"}"""); answers += says("Done")
        say("Mail Bob")
        val question = heard().first
        a.say("By the way, a task finished.")
        heard()
        say("yes")
        assertTrue("Reply to the question" in heard().second)
        assertTrue(used.isEmpty())
        say("always", replyTo = question)
        assertEquals("Done", heard().second)
        // For good, even after a restart.
        answers += calls("Mail_send_mail", """{"to":"eve"}"""); answers += says("Done too")
        say("Mail Eve")
        assertEquals("Done too", heard().second)
        assertEquals(1, a.person.value.allowed.size)
    }

    @Test fun `takes an answer that comes back very fast`() = runBlocking {
        slow = 300
        answers += calls("Mail_send_mail", """{"to":"bob"}"""); answers += says("Done")
        say("Mail Bob")
        heard()
        say("yes")
        assertEquals("Done", heard().second)
        assertEquals(1, used.size)
    }

    @Test fun `what's too long to read in a chat can't be agreed to there`() = runBlocking {
        answers += calls("Mail_send_mail", """{"to":"${"x".repeat(2_000)}"}"""); answers += says("Fine")
        say("Mail them")
        assertTrue("too long to show" in heard().second)
        say("yes")
        assertTrue("Read that one on your page" in heard().second)
        assertTrue(used.isEmpty())
        say("no")
    }

    @Test fun `schedules a task when asked, does it on time and says so`() = runBlocking {
        answers += calls("schedule_task", """{"title":"Brief","instructions":"Say what's on","start":"2026-12-31T07:00","repeat":"daily"}"""); answers += says("I'll do that")
        say("Every morning at 7, tell me what's on")
        assertEquals("I'll do that", heard().second)
        val task = a.person.value.tasks.single()
        assertEquals("Every day at 7:00 am", task.plan.words())
        a.tick(); quiet()

        now = task.nextAt!! + 1_000
        answers += says("Two meetings", 100)
        asked.clear()
        a.tick()
        assertEquals("**Brief**\n\nTwo meetings", heard().second)
        assertTrue("Say what's on" in asked.peek())
        assertEquals(100L, a.spentToday())
        assertEquals("2027-01-01", today(a.person.value.tasks.single().nextAt!!, zone).toString())
        // It's part of the chat, so they can ask about it.
        answers += says("At ten")
        say("When's the first?")
        assertEquals("At ten", heard().second)
        assertTrue("Two meetings" in asked.last())

        now += 24 * Assistant.HOUR
        answers += says("[nothing]")
        tick()
        withTimeout(5_000) { a.person.first { it.tasks.single().runs.firstOrNull()?.outcome == Run.Outcome.NOTHING } }
        quiet()
    }

    @Test fun `a form from a tool server is filled in on the page, not with a yes in Matrix`() = runBlocking {
        answers += calls("Mail_send_mail", """{"to":"Ask first"}"""); answers += says("Done")
        say("Send it")
        heard()
        say("yes")
        val asks = heard()
        assertTrue(asks.second, "Which folder?" in asks.second && "fill it in on your page" in asks.second)
        say("yes", replyTo = asks.first)
        assertTrue("questions to fill in" in heard().second)
        assertTrue(used.isEmpty())
        val q = a.questions.value.single()
        fun sent(text: String) = filledIn(q.what, Json.parseToJsonElement(text) as JsonObject)
        listOf("""{"answer":"yes"}""", """{"answer":"yes","filled":{"copies":["2"]}}""", """{"answer":"yes","filled":{"folder":["In"],"copies":["two"]}}""").forEach { assertTrue(it, runCatching { sent(it) }.exceptionOrNull() is ChatException) }
        assertNull(sent("""{"answer":"no"}"""))
        a.answer(q, Answer.ONCE, sent("""{"answer":"yes","filled":{"folder":["Inbox"],"copies":["2"]}}"""))
        assertEquals("Done", heard().second)
        assertTrue(used.single(), """"content":{"folder":"Inbox","copies":2}""" in used.single())
    }

    @Test fun `a form isn't answered with a yes in a notification`() = runBlocking<Unit> {
        assertNull(a.save(Task(id = "t1", title = "Report", instructions = "Mail Bob", plan = Plan("2026-12-30T10:00", Repeat.DAILY))))
        answers += calls("Mail_send_mail", """{"to":"Ask first"}"""); answers += says("Mailed")
        suspend fun asks(form: Boolean) = withTimeout(5_000) { a.swarm.state.first { s -> s.news.any { it.question?.form == form } } }.news.single { it.question != null }
        assertNull(a.runNow("t1"))
        assertNull(a.swarm.settle(asks(form = false).id, yes = true))
        val news = asks(form = true)
        assertTrue(news.text, news.question!!.about.isEmpty() && "fill in" in news.text)
        assertNotNull(a.swarm.settle(news.id, yes = true))
        assertTrue(used.isEmpty())
        assertNull(a.swarm.settle(news.id, yes = false))
        withTimeout(5_000) { a.swarm.state.first { s -> s.news.none { it.question != null } } }
    }

    @Test fun `what tasks say and ask is news for the apps too, and a pause holds them`() = runBlocking {
        fun news() = a.swarm.state.value.news
        // What's answered in the chat is there already.
        answers += says("Hi"); say("Hello"); assertEquals("Hi", heard().second)
        assertNull(a.save(Task(id = "t1", title = "Report", instructions = "Mail Bob", plan = Plan("2026-12-30T10:00", Repeat.DAILY))))
        now += Assistant.HOUR + 1
        a.swarm.setResting(true)
        a.tick()
        assertFalse(a.person.value.tasks.single().running)
        assertNotNull(a.runNow("t1"))
        a.swarm.setResting(false)
        answers += calls("Mail_send_mail", "{\"to\":\"bob\"}"); answers += says("Mailed")
        a.tick()
        heard()
        val asks = withTimeout(5_000) { a.swarm.state.first { it.news.isNotEmpty() } }.news.single()
        assertEquals("Report", asks.title)
        assertTrue(asks.question!!.about.any { "bob" in it })
        assertNull(a.swarm.settle(asks.id, yes = true))
        assertEquals("**Report**\n\nMailed", heard().second)
        withTimeout(5_000) { a.swarm.state.first { s -> s.news.none { it.question != null } } }
        assertEquals(listOf("Report" to "Mailed"), news().map { it.title to it.text })
        assertEquals(1, used.size)
    }

    @Test fun `a task asks even for what it may do in the chat, and gives up waiting`() = runBlocking {
        a.swarm.saveServer(a.swarm.state.value.settings.servers.single().copy(asks = false), null)
        assertNull(a.save(Task(id = "t1", title = "Report", instructions = "Mail Bob", plan = Plan("2026-12-30T10:00", Repeat.DAILY))))
        now += Assistant.HOUR + 1
        answers += calls("Mail_send_mail", """{"to":"bob"}"""); answers += says("Couldn't, you didn't say yes")
        a.tick()
        assertTrue("For your task \"Report\"" in heard().second)
        // Chatting goes on meanwhile, and doesn't count as an answer.
        val held = answers.poll()
        answers += says("Hello"); say("Hi"); assertEquals("Hello", heard().second)
        answers += held
        assertEquals(1, a.questions.value.size)
        now += 13 * Assistant.HOUR
        a.tick()
        assertTrue("you didn't say yes" in heard().second)
        assertTrue(used.isEmpty())

        now += 12 * Assistant.HOUR
        answers += calls("Mail_send_mail", """{"to":"bob"}"""); answers += says("Mailed")
        tick()
        val question = heard().first
        say("always", replyTo = question)
        assertTrue("Mailed" in heard().second)
        assertEquals("task:t1", a.person.value.allowed.single().first())
        a.delete("t1")
        assertTrue(a.person.value.allowed.isEmpty())
    }

    @Test fun `stops at the day's limit, and pauses what keeps failing`() = runBlocking {
        a.change { it.copy(limit = 50) }
        a.save(Task(id = "t1", title = "One", instructions = "x", plan = Plan("2026-12-30T10:00", Repeat.MINUTES, 60)))
        now += Assistant.HOUR + 1
        answers += says("ok", 60)
        a.tick()
        assertTrue("ok" in heard().second)
        now += Assistant.HOUR
        tick(); a.tick()
        assertTrue("today's limit" in heard().second)
        quiet()
        a.change { it.copy(limit = 1_000) }
        repeat(3) {
            now += Assistant.HOUR
            val before = a.person.value.tasks.single().runs.size
            tick()
            withTimeout(20_000) { a.person.first { p -> p.tasks.single().let { it.runs.size > before && !it.running } } }
        }
        assertTrue("didn't finish" in heard().second)
        assertTrue("failed 3 times in a row" in heard().second)
        assertTrue(a.person.value.tasks.single().paused)
    }

    @Test fun `owns up to what a restart cut off, and doesn't do it twice`() = runBlocking {
        a.save(Task(id = "t1", title = "One", instructions = "x", plan = Plan("2026-12-30T10:00")))
        now += Assistant.HOUR + 1
        answers += calls("Mail_send_mail", """{"to":"bob"}""")
        a.tick()
        heard()
        scope.cancel()
        kotlinx.coroutines.delay(500)
        // As if the power went: nothing was tidied up.
        val saved = Sealed(folder.root, personKey("master", "@a:x")).file("person")
        val was = json.decodeFromString(Person.serializer(), saved.read()!!)
        saved.write(json.encodeToString(Person.serializer(), was.copy(waiting = true, tasks = was.tasks.map { it.copy(running = true, nextAt = null) })))
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        a = open()
        assertTrue("ask me again" in heard().second)
        assertTrue("in the middle of **One**" in heard().second)
        a.tick()
        quiet()
        assertTrue(a.person.value.tasks.single().over)
        assertTrue(File(folder.root, "person").isFile)
    }

    private suspend fun watch(plan: Plan) = Watch(title = "Bins", task = "Say which bin.", plan = plan, zone = zone.id, on = "").also { a.swarm.openChannel(MAIN_CHANNEL.id); a.swarm.saveWatch(MAIN_CHANNEL.id, it) }
    private fun kept(id: String) = a.swarm.state.value.project(MAIN_CHANNEL.id)!!.watching.first { it.id == id }
    private suspend fun ended(id: String) = withTimeout(10_000) { a.swarm.state.first { kept(id).run { last != null && !running } } }

    @Test fun `runs a watch from a channel, asks and reports in the chat, and counts it with the tasks`() = runBlocking {
        answers += calls("Mail_send_mail", """{"to":"bob"}"""); answers += says("Yellow bin **tonight**", 300)
        val w = watch(Plan("2026-12-30T10:00", Repeat.DAILY))
        quiet()
        now += 3_600_000
        launch { a.swarm.runDue() }
        val (id, text) = heard()
        assertTrue(text, "For your task \"Bins\"" in text && "To: bob" in text)
        assertTrue(a.busy)
        // Talking about something else doesn't answer it.
        answers.clear(); answers += says("Hi")
        say("Hello")
        assertEquals("Hi", heard().second)
        answers += says("Yellow bin **tonight**", 300)
        say("yes", replyTo = id)
        assertEquals("**Bins**, in Main\n\nYellow bin **tonight**", heard().second)
        ended(w.id)
        assertEquals(1, used.size)
        assertTrue(a.spentToday() >= 300)
        assertEquals("Bins\n\nYellow bin **tonight**", a.swarm.state.value.coordinator(MAIN_CHANNEL.id)!!.path().last().text)
        quiet()
        a.change { it.copy(limit = 100) }
        now += 24 * 3_600_000L
        a.change { it.copy(spent = 200, spentOn = today(now, zone).toString()) }
        launch { a.swarm.runDue() }
        assertTrue("used up" in heard().second)
        quiet()
    }

    @Test fun `a watch that came due while locked runs once after unlocking`() = runBlocking {
        val w = watch(Plan("2026-12-30T10:00", Repeat.DAILY))
        a.close()
        now += 3 * 24 * 3_600_000L + 3 * 3_600_000L
        answers += says("Red bin"); answers += says("Again")
        a = open()
        assertEquals("**Bins**, in Main\n\nRed bin", heard().second)
        ended(w.id)
        quiet()
        assertEquals(1, answers.size)
    }

    @Test fun `with no model it says how to add one, and without a chat tasks wait`() = runBlocking {
        a.swarm.removeProvider(a.swarm.state.value.settings.providers.single().id)
        say("Hello")
        assertTrue("I need a model" in heard().second)
        a.change { it.copy(room = null) }
        a.save(Task(id = "t1", title = "One", instructions = "x", plan = Plan("2026-12-30T10:00")))
        now += Assistant.HOUR + 1
        a.tick()
        assertFalse(a.person.value.tasks.single().running)
    }
}
