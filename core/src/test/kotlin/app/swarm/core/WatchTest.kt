package app.swarm.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/** Channels, and what runs in them by itself. The model is made up, and so is the clock. */
class WatchTest {
    @get:Rule val folder = TemporaryFolder()
    private val server = MockWebServer()
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val secrets = object : SecretStore {
        @Volatile var text: String? = null
        override fun read() = text
        override fun write(text: String) { this.text = text }
    }
    private val zone = ZoneId.systemDefault()
    private fun at(time: String) = LocalDateTime.parse(time).atZone(zone).toInstant().toEpochMilli()
    /** Goes on by itself, so things still have an order. */
    @Volatile private var clock = at("2026-12-31T10:00")
    private val began = System.currentTimeMillis()
    private fun now() = clock + System.currentTimeMillis() - began
    private lateinit var swarm: SwarmController
    private val provider = lazy { Provider(name = "Home", baseUrl = server.url("/v1").toString()) }
    private val news = ConcurrentLinkedQueue<News>()

    /** The first of these that's in the last thing said decides the answer. */
    private val script = ConcurrentHashMap<String, () -> MockResponse>()
    private val asked = ConcurrentLinkedQueue<String>()

    private fun says(text: String) = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"content\":${JsonPrimitive(text)}},\"finish_reason\":\"stop\"}],\"usage\":{\"total_tokens\":100}}\n\ndata: [DONE]\n\n")
    private fun uses(name: String, args: String) = MockResponse(
        body = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c0\",\"function\":{\"name\":\"$name\",\"arguments\":${JsonPrimitive(args)}}}]}}]}\n\n" +
            "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}],\"usage\":{\"total_tokens\":100}}\n\ndata: [DONE]\n\n",
    )
    private suspend fun until(test: (SwarmState) -> Boolean) = withTimeout(15_000) { swarm.state.first(test) }
    private fun main() = swarm.state.value.channels.first()
    private fun chat() = swarm.state.value.coordinator(MAIN_CHANNEL.id)!!
    private fun watch(id: String = "w1") = swarm.state.value.settings.projects.flatMap { it.watches }.first { it.id == id }
    private fun reports() = swarm.state.value.coordinator(MAIN_CHANNEL.id)?.messages.orEmpty().filter { it.fromWatch }
    private suspend fun ran(times: Int = 1) = until { s -> asked.size >= times && s.all.flatMap { it.watching }.none { it.running } }
    private fun every(minutes: Int = 60, task: String = "Check the price", on: String = "") = Watch("w1", "Price", task, Plan("2026-12-31T09:00", Repeat.MINUTES, minutes), zone.id, on)

    private suspend fun create() {
        swarm = SwarmController(ChatStore(folder.root), secrets, scope, asksRoom = false, now = ::now, computer = ::computerTools, runsWatches = true, usualName = "PC", tools = { listOf(Tool("pay", "Pay", "Pays.", schema()) { ToolResult("Paid") }) })
        scope.launch(start = CoroutineStart.UNDISPATCHED) { swarm.news.collect { news += it } }
        until { it.loaded }
    }

    @Before fun begin() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.url.encodedPath.endsWith("/models")) return MockResponse(body = """{"data":[{"id":"m1"}]}""")
                val body = request.body!!.utf8()
                asked += body
                val last = ((parse(body) as JsonObject)["messages"] as JsonArray).last() as JsonObject
                return script.entries.filter { it.key in last.text("content").orEmpty() }.maxByOrNull { it.key.length }?.value?.invoke() ?: says("ok")
            }
        }
        server.start()
        create()
        swarm.saveProvider(provider.value, "secret")
        swarm.pickModel(ModelRef(provider.value.id, "m1"))
    }

    @After fun end() {
        scope.cancel()
        server.close()
    }

    @Test fun `a thread comes back when the person asked to be reminded`() = runBlocking {
        val project = Project(name = "Garden")
        swarm.saveProject(project)
        swarm.openCoordinator(project.id)
        script["Go"] = { uses("start_thread", "{\"title\":\"Beds\",\"task\":\"Measure\"}") }
        swarm.send("Go")
        until { s -> s.threads(project.id).size == 1 && !s.working && s.settings.awaited.isEmpty() }
        val id = swarm.state.value.threads(project.id).single().id
        fun thread() = swarm.state.value.chats.getValue(id)
        fun stage() = swarm.state.value.stage(thread(), now())
        // What the coordinator answers is news too, and can come any time.
        fun told() = news.count { it.title == "Beds" && it.kind == News.Kind.REPORT }
        swarm.archive(id, true)
        val day = 24 * 3_600_000L
        swarm.remind(id, now() + 10 * day)
        assertEquals(Stage.ARCHIVE, stage())
        assertEquals(thread().remindAt, swarm.nextWatch.first())
        // An older Swarm leaves it out, which changes nothing.
        assertEquals(thread().remindAt, ChatSync.join(thread(), thread().copy(remindAt = 0, remindSetAt = 0, changedAt = thread().changed + 1)).remindAt)
        clock += 9 * day
        swarm.runDue()
        assertEquals(0, told())
        clock += day + 60_000
        swarm.runDue()
        withTimeout(5_000) { while (told() == 0) delay(20) }
        assertEquals(Stage.IDLE, stage())
        assertEquals(1, news.count { it.kind == News.Kind.THREAD })
        // Only once.
        swarm.runDue()
        delay(100)
        assertEquals(1, told())
        // Saying something in it is coming back to it.
        swarm.open(id)
        swarm.send("Carry on")
        until { !it.working }
        assertTrue(!thread().reminds(now()))
    }

    @Test fun `there's a main channel, and it isn't a project`() = runBlocking {
        assertEquals("Main", main().name)
        swarm.openChannel(main().id)
        assertEquals(chat().id, swarm.state.value.openId)
        assertTrue(swarm.state.value.projects.isEmpty() && swarm.state.value.groups.isEmpty())
        assertTrue(swarm.send("Hello"))
        until { !it.replying && it.open!!.messages.size == 2 }
        assertTrue("channel" in asked.last() && "add_watch" in asked.last())
        swarm.deleteChannel(main().id)
        assertEquals(1, swarm.state.value.settings.projects.count { !it.deleted })
    }

    @Test fun `a watch reports in its channel, and only when there's something to say`() = runBlocking {
        script["Check the price"] = { says("Down to \$300.") }
        swarm.saveWatch(MAIN_CHANNEL.id, every(), runNow = true)
        ran()
        until { reports().size == 1 }
        assertEquals("Price\n\nDown to \$300.", reports().single().text)
        assertEquals(WatchRun.Outcome.DONE, watch().last!!.outcome)
        assertEquals(1, swarm.state.value.unread(main()))
        withTimeout(5_000) { while (news.isEmpty()) delay(20) }
        assertEquals(News.Kind.REPORT to "Down to \$300.", news.single().run { kind to text })

        // Not due yet.
        swarm.runDue()
        assertEquals(1, asked.size)
        // The next one compares with the last, and doesn't get anything else from it.
        script["Check the price"] = { says("[nothing]\nStill \$300.") }
        clock += 61 * 60_000
        swarm.runDue()
        ran(2)
        assertTrue("Down to \$300." in asked.last())
        assertEquals(2, ((parse(asked.last()) as JsonObject)["messages"] as JsonArray).size)
        assertEquals(WatchRun.Outcome.NOTHING, watch().last!!.outcome)
        assertEquals(1, reports().size)
        assertEquals(200L, swarm.state.value.settings.watchSpent)

        // Looking at the channel is seeing it.
        swarm.looking(true)
        swarm.openChannel(MAIN_CHANNEL.id)
        assertEquals(0, swarm.state.value.unread(main()))
    }

    @Test fun `the AI sets one up, and what it wrote isn't the person's`() = runBlocking {
        script["Keep an eye"] = { uses("add_watch", """{"title":"Price","task":"Check the price","start":"2026-12-31T10:00","repeat":"minutes","every":30}""") }
        script["Set up as"] = { says("I will.") }
        script["Check the price"] = { says("It's \$5.") }
        swarm.openChannel(MAIN_CHANNEL.id)
        swarm.send("Keep an eye on the price")
        until { reports().size == 1 && !it.replying }
        val made = main().watching.single()
        assertEquals("Every 30 minutes", made.plan.words())
        assertTrue(made.on.isNotEmpty())
        swarm.send("Thanks")
        until { s -> !s.replying && s.open!!.path().last().text == "ok" }
        assertTrue(NOT_THE_PERSON_EITHER in asked.last())
        assertEquals(ThreadState.DONE, swarm.state.value.threadState(chat()))
    }

    @Test fun `a report doesn't start a reply, or get in the way of one`() = runBlocking {
        script["Slow"] = { says("Done.").newBuilder().headersDelay(1_500, java.util.concurrent.TimeUnit.MILLISECONDS).build() }
        script["Check the price"] = { says("\$1") }
        swarm.openChannel(MAIN_CHANNEL.id)
        swarm.send("Slow")
        swarm.saveWatch(MAIN_CHANNEL.id, every(), runNow = true)
        until { reports().size == 1 }
        until { !it.replying }
        assertEquals(listOf("Slow", "Done.", "Price\n\n\$1"), chat().path().map { it.text })
        assertEquals(2, asked.size)
    }

    @Test fun `a tool that asks waits for the person, and always outlasts a restart`() = runBlocking {
        script["Check the price"] = { uses("pay", "{}") }
        script["Paid"] = { says("Bought it.") }
        swarm.saveWatch(MAIN_CHANNEL.id, every(), runNow = true)
        fun asking() = swarm.state.value.chats["watch-w1"]?.messages.orEmpty().firstOrNull { it.asking().isNotEmpty() }
        until { asking() != null }
        withTimeout(5_000) { while (news.isEmpty()) delay(20) }
        assertEquals("Price" to "Needs your OK: Pay", news.single().run { title to text })
        // Woken for it, a phone doesn't stay awake until the person is.
        withTimeout(5_000) { swarm.runDue() }
        swarm.answer(asking()!!, 0, 0, Answer.ALWAYS)
        until { reports().size == 1 }
        swarm.close()
        scope.cancel(); scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        create()
        clock += 61 * 60_000
        swarm.runDue()
        until { reports().size == 2 }
        // Another task is another question.
        swarm.saveWatch(MAIN_CHANNEL.id, watch().copy(task = "Something else"))
        assertTrue(swarm.state.value.settings.watchGrants.isEmpty())
    }

    @Test fun `it stops at the day's limit`() = runBlocking {
        swarm.setWatchLimit(10_000)
        script["Check the price"] = { MockResponse(body = "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"},\"finish_reason\":\"stop\"}],\"usage\":{\"total_tokens\":20000}}\n\ndata: [DONE]\n\n") }
        swarm.saveWatch(MAIN_CHANNEL.id, every(), runNow = true)
        ran()
        clock += 61 * 60_000
        swarm.runDue()
        assertEquals(1, asked.size)
        withTimeout(5_000) { while (news.none { it.kind == News.Kind.PROBLEM }) delay(20) }
        clock += 24 * 3_600_000L
        swarm.runDue()
        ran(2)
        assertEquals(2, asked.size)
    }

    @Test fun `with background work paused, nothing starts, and what's going waits`() = runBlocking {
        swarm.setResting(true)
        swarm.saveWatch(MAIN_CHANNEL.id, every(), runNow = true)
        kotlinx.coroutines.delay(1_000)
        assertTrue(asked.isEmpty())
        assertNull(swarm.nextWatch.first())
        // What the person asks for themselves still goes ahead.
        assertTrue(swarm.send("Hello"))
        until { it.open?.path()?.lastOrNull()?.text == "ok" }
        assertEquals(1, asked.size)
        // Paused in the middle, it waits before the model's next turn.
        script["Check the price"] = { uses("pay", "{}") }
        swarm.setResting(false)
        val asks = until { s -> s.chats[WATCH + "w1"]?.messages?.lastOrNull()?.asking()?.size == 1 }.chats.getValue(WATCH + "w1").messages.last()
        swarm.setResting(true)
        swarm.answer(asks, 0, 0, Answer.ONCE)
        val waiting = until { s -> s.chats[WATCH + "w1"]?.messages?.lastOrNull()?.notice == RESTING }.chats.getValue(WATCH + "w1").messages.last()
        assertEquals(MessageState.STREAMING, waiting.state)
        val before = asked.size
        kotlinx.coroutines.delay(500)
        assertEquals(before, asked.size)
        swarm.setResting(false)
        until { s -> s.all.flatMap { it.watching }.single().last?.outcome == WatchRun.Outcome.DONE }
        Unit
    }

    @Test fun `three failures in a row pause it`() = runBlocking {
        script["Check the price"] = { MockResponse(code = 400, body = """{"error":{"message":"Broken"}}""") }
        swarm.saveWatch(MAIN_CHANNEL.id, every(), runNow = true)
        repeat(3) { n ->
            until { s -> s.all.flatMap { it.watching }.any { it.last?.failures == n + 1 && !it.running } }
            clock += 61 * 60_000
            swarm.runDue()
        }
        assertTrue(watch().paused)
        assertTrue(reports().isEmpty())
        withTimeout(5_000) { while (news.size < 2) delay(20) }
        assertEquals(2, news.size)
        swarm.pauseWatch("w1", false)
        assertFalse(watch().paused)
        assertEquals(0, watch().last!!.failures)
    }

    @Test fun `deleting takes its chat along, and nothing runs for another device`() = runBlocking {
        swarm.saveWatch(MAIN_CHANNEL.id, every(), runNow = true)
        ran()
        assertTrue(swarm.state.value.chats.keys.any(::isWatchChat))
        assertTrue(swarm.state.value.list.none { it.isWatch })
        swarm.deleteWatch("w1")
        until { s -> s.chats.keys.none(::isWatchChat) }
        assertTrue(watch().gone && main().watching.isEmpty())
        swarm.saveWatch(MAIN_CHANNEL.id, every(on = "elsewhere").copy(id = "w2"), runNow = true)
        swarm.runDue()
        assertEquals(1, asked.size)
        assertNull(watch("w2").last)
    }

    @Test fun `one that was cut off starts again, unless it had done something`() = runBlocking {
        swarm.saveWatch(MAIN_CHANNEL.id, every(), runNow = true)
        ran()
        val me = watch().on
        suspend fun cut(vararg calls: ToolCall) {
            swarm.close()
            // All of it, or something it was still saving could land on top of what's written here.
            scope.coroutineContext[Job]!!.cancelAndJoin()
            val store = ChatStore(folder.root)
            val at = now()
            store.saveSettings(store.loadSettings().let { s -> s.copy(projects = s.projects.map { p -> p.watch("w1") { it.copy(last = WatchRun(at)) } }) })
            store.saveChat(Conversation("watch-w1", "Price", at, at, listOf(Message("a", null, Role.USER, "Check the price", createdAt = at), Message("b", "a", Role.ASSISTANT, "", steps = calls.map { Step(calls = listOf(it)) }, createdAt = at + 1, state = MessageState.STREAMING)), "b", projectId = MAIN_CHANNEL.id))
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            asked.clear()
            create()
        }
        cut()
        until { watch().last!!.endedAt > 0 }
        swarm.runDue()
        ran()
        assertEquals(me, watch().on)
        assertEquals(WatchRun.Outcome.DONE, watch().last!!.outcome)
        cut(ToolCall("1", "mail_send", arguments = "{}", state = CallState.DONE))
        until { watch().last!!.endedAt > 0 }
        swarm.runDue()
        assertTrue(asked.isEmpty())
        assertEquals(WatchRun.Outcome.FAILED, watch().last!!.outcome)
    }

    @Test fun `when it's due`() {
        val morning = Watch("a", "Brief", "x", Plan("2026-12-01T07:00", Repeat.DAILY), zone.id, "me", at = at("2026-12-01T00:00"))
        // Four hours late is still worth it, and half a day isn't.
        assertEquals(at("2026-12-31T07:00"), morning.next(at("2026-12-31T11:00"), null))
        assertEquals(at("2027-01-01T07:00"), morning.next(at("2026-12-31T20:00"), null))
        assertEquals(at("2027-01-01T07:00"), morning.copy(last = WatchRun(at("2026-12-31T07:00"))).next(at("2026-12-31T11:00"), null))
        assertNull(morning.copy(paused = true).next(at("2026-12-31T11:00"), null))
        // Once is done however late, and only once.
        val once = morning.copy(plan = Plan("2026-12-02T07:00"))
        assertEquals(at("2026-12-02T07:00"), once.next(at("2026-12-31T11:00"), null))
        assertNull(once.copy(last = WatchRun(at("2026-12-31T11:00"))).next(at("2026-12-31T12:00"), null))
        // What repeats through the day waits for the morning. A set time doesn't.
        val often = morning.copy(plan = Plan("2026-12-01T00:00", Repeat.MINUTES, 60), last = WatchRun(at("2026-12-31T21:30")))
        val quiet = QuietHours(22, 7)
        assertEquals(at("2027-01-01T07:00"), often.next(at("2026-12-31T21:45"), quiet))
        assertEquals(at("2027-01-01T07:00"), often.next(at("2027-01-01T02:00"), quiet))
        assertTrue(often.next(at("2027-01-01T07:05"), quiet)!! <= at("2027-01-01T07:05"))
        assertEquals(at("2026-12-31T22:00"), often.next(at("2026-12-31T21:45"), null))
        assertTrue(QuietHours(1, 5).covers(at("2026-12-31T03:00"), zone))
        assertFalse(QuietHours(1, 5).covers(at("2026-12-31T05:00"), zone))
    }

    private fun usedModel() = (parse(asked.last()) as JsonObject).text("model")

    @Test fun `it runs on its own model, or its channel's for watches, or the chat's`() = runBlocking {
        val of = provider.value.id
        swarm.saveWatch(MAIN_CHANNEL.id, every(), runNow = true)
        ran()
        assertEquals("m1", usedModel())
        swarm.setWatchDefault(MAIN_CHANNEL.id, ModelRef(of, "m2"))
        until { it.channels.first().picks[Project.WATCHES]?.model != null }
        // Another device has to be able to tell where it is, and this one sees it as its own.
        assertEquals(swarm.state.value.settings.me, main().picks.getValue(Project.WATCHES).model!!.device)
        assertEquals(ModelRef(of, "m2"), swarm.state.value.watchDefault(main()))
        swarm.runWatch("w1"); ran(2)
        assertEquals("m2", usedModel())
        swarm.saveWatch(MAIN_CHANNEL.id, watch(), model = ModelRef(of, "m3"))
        swarm.runWatch("w1"); ran(3)
        assertEquals("m3", usedModel())
        // Changing something else leaves it, and so does an older Swarm, which doesn't send it along.
        swarm.saveWatch(MAIN_CHANNEL.id, watch().copy(title = "Cost"))
        assertEquals(ModelRef(of, "m3"), swarm.state.value.watchModel(main(), watch()))
        assertEquals("m3", watch().join(watch().copy(pick = ModelPick(), at = watch().at + 1)).pick.model?.model)
        assertEquals("m2", main().join(main().copy(picks = emptyMap())).picks.getValue(Project.WATCHES).model?.model)
        swarm.setWatchModel("w1", null)
        until { it.channels.first().watching.single().pick.model == null }
        swarm.runWatch("w1"); ran(4)
        assertEquals("m2", usedModel())
        // One that's gone isn't swapped for another.
        swarm.setWatchModel("w1", ModelRef("gone", "m4"))
        until { it.channels.first().watching.single().pick.model != null }
        swarm.runWatch("w1")
        until { it.channels.first().watching.single().last?.outcome == WatchRun.Outcome.FAILED }
        assertTrue("m4" in watch().last!!.text)
        assertEquals(4, asked.size)
    }

    @Test fun `two devices' copies join the same either way`() {
        val a = every(on = "pc").copy(at = 5, last = WatchRun(10, WatchRun.Outcome.DONE, "x"))
        val b = a.copy(title = "New name", at = 6, last = WatchRun(3))
        assertEquals(a.join(b), b.join(a))
        assertEquals("New name" to 10L, a.join(b).run { title to last!!.at })
        val here = Project("channel-1", "One", watches = listOf(a))
        val there = Project("channel-1", "One", watches = listOf(b.copy(gone = true), a.copy(id = "w2")))
        assertEquals(here.join(there), there.join(here))
        assertEquals(listOf("w2"), here.join(there).watching.map { it.id })
        // An older Swarm doesn't know about them, which isn't the same as deleting them.
        assertEquals(listOf("w1"), here.join(Project("channel-1", "One")).watching.map { it.id })
    }

    @Test fun `it says why one can't be set up`() = runBlocking {
        suspend fun no(watch: Watch) = try { swarm.saveWatch(MAIN_CHANNEL.id, watch); fail("It was saved") } catch (e: ChatException) { assertNotNull(e.message) }
        no(every(5))
        no(every(task = " "))
        no(every().copy(plan = Plan("2026-12-30T09:00")))
        assertTrue(swarm.state.value.settings.projects.isEmpty())
    }
}
