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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A coordinator and its threads, with a made-up model that answers by what it was just told. */
class TeamTest {
    @get:Rule val folder = TemporaryFolder()
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val secrets = object : SecretStore {
        @Volatile var text: String? = null
        override fun read() = text
        override fun write(text: String) { this.text = text }
    }
    private lateinit var swarm: SwarmController
    private val provider = lazy { Provider(name = "Home", baseUrl = server.url("/v1").toString()) }
    private val project = Project(name = "Garden", instructions = "Plants only.")

    /** The first of these that's in the last thing said decides the answer. */
    private val script = ConcurrentHashMap<String, () -> MockResponse>()
    private val asked = ConcurrentLinkedQueue<String>()
    private val now = AtomicInteger()
    private val most = AtomicInteger()

    private fun create() = SwarmController(ChatStore(folder.root), secrets, scope, asksRoom = false, computer = ::computerTools)
    private fun says(text: String) = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"content\":${JsonPrimitive(text)}},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
    private fun uses(vararg calls: Pair<String, String>) = MockResponse(
        body = calls.mapIndexed { i, (name, args) -> "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":$i,\"id\":\"c$i\",\"function\":{\"name\":\"$name\",\"arguments\":${JsonPrimitive(args)}}}]}}]}\n\n" }.joinToString("") +
            "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}],\"usage\":{\"total_tokens\":100}}\n\ndata: [DONE]\n\n",
    )
    private fun start(title: String, task: String, effort: String? = null) = "start_thread" to "{\"title\":\"$title\",\"task\":\"$task\"${effort?.let { ",\"effort\":\"$it\"" }.orEmpty()}}"
    private suspend fun until(test: (SwarmState) -> Boolean) = withTimeout(15_000) { swarm.state.first(test) }
    private fun lead() = swarm.state.value.coordinator(project.id)!!
    private fun threads() = swarm.state.value.threads(project.id)
    /** Everything done and reported. */
    private suspend fun quiet() = until { s -> s.coordinator(project.id) != null && !s.working && s.settings.awaited.isEmpty() }

    @Before fun begin() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.url.encodedPath.endsWith("/models")) return MockResponse(body = """{"data":[{"id":"m1"},{"id":"m2"}]}""")
                val body = request.body!!.utf8()
                asked += body
                most.accumulateAndGet(now.incrementAndGet(), ::maxOf)
                try {
                    val last = ((parse(body) as JsonObject)["messages"] as JsonArray).last() as JsonObject
                    val said = last.text("content").orEmpty()
                    // The longest, so a report about a task isn't taken for the task.
                    return script.entries.filter { it.key in said }.maxByOrNull { it.key.length }?.value?.invoke() ?: says("ok")
                } finally {
                    now.decrementAndGet()
                }
            }
        }
        server.start()
        swarm = create()
        until { it.loaded }
        swarm.saveProvider(provider.value, "secret")
        swarm.pickModel(ModelRef(provider.value.id, "m1"))
        swarm.saveProject(project)
        swarm.openCoordinator(project.id)
    }

    @After fun end() {
        scope.cancel()
        server.close()
    }

    @Test fun `starts threads, hears back and tells the person`() = runBlocking {
        script["Plan it"] = { uses(start("Beds", "Measure the beds"), start("Soil", "Test the soil")) }
        script["Started as"] = { says("Two threads are on it.") }
        script["Measure the beds"] = { says("Three metres each.") }
        script["Test the soil"] = { says("Acidic.") }
        script["finished"] = { says("Noted.") }
        assertTrue(swarm.send("Plan it"))
        quiet()
        assertEquals(setOf("Beds", "Soil"), threads().map { it.title }.toSet())
        assertTrue(threads().all { it.isThread && swarm.state.value.threadState(it) == ThreadState.DONE })
        val path = lead().path()
        assertEquals("Plan it" to "Two threads are on it.", path[0].text to path[1].text)
        assertFalse(path[0].fromTeam)
        // Both reports arrived, together or one by one, as messages that aren't the person's.
        val reports = path.drop(2).filter { it.role == Role.USER }
        assertTrue(reports.all { it.fromTeam })
        assertEquals(1, reports.count { "Three metres each." in it.text && "\"Beds\"" in it.text })
        assertEquals(1, reports.count { "Acidic." in it.text })
        assertEquals("Noted.", path.last().text)
        assertTrue(path[1].tokens >= 100)
        // It stayed on the coordinator all along.
        assertEquals(lead().id, swarm.state.value.openId)

        val bodies = asked.toList()
        assertTrue("You coordinate this project" in bodies.first() && "Plants only." in bodies.first())
        val thread = bodies.first { "Measure the beds" in it && "This chat is a thread" in it }
        // A thread can't start more of them, and knows who's talking.
        assertFalse("start_thread" in thread)
        assertTrue(NOT_THE_PERSON in thread && "Plants only." in thread)
        // The link from the call to its thread.
        assertEquals(threads().map { it.id }.toSet(), path[1].steps[0].calls.map { it.thread() }.toSet())
    }

    @Test fun `whatever is said first goes to a coordinator`() = runBlocking {
        // From the start screen, that's Main.
        swarm.openProject(null)
        assertEquals(MAIN_CHANNEL.id, swarm.state.value.host?.id)
        assertTrue(swarm.begin("Hello"))
        until { it.open != null && !it.replying }
        assertEquals(MAIN_CHANNEL.coordinatorId, swarm.state.value.openId)
        assertEquals("Main", swarm.state.value.open!!.title)
        assertTrue("You coordinate this project" in asked.last())
        // In a project, its own, and always the same one.
        repeat(2) {
            swarm.openProject(project.id)
            swarm.begin("Dig")
            until { it.open != null && !it.replying }
        }
        assertEquals(lead().id, swarm.state.value.openId)
        assertEquals(listOf("Dig", "ok", "Dig", "ok"), lead().path().map { it.text })
        // The model shown on the start screen is the one that will answer.
        swarm.pickModel(ModelRef(provider.value.id, "m2"))
        swarm.openProject(null)
        assertEquals("m1", swarm.state.value.model!!.model)
        swarm.openProject(project.id)
        assertEquals("m2", swarm.state.value.model!!.model)
        // A separate chat is still there for who wants one, for that one chat.
        swarm.goSolo(true)
        swarm.begin("Just a chat")
        until { it.open != null && !it.replying }
        val chat = swarm.state.value.open!!
        assertTrue(!chat.isCoordinator && !chat.isThread && chat.projectId == project.id && !swarm.state.value.solo)
        assertFalse("You coordinate this project" in asked.last())
    }

    @Test fun `a coordinator still hears from a thread the person corrected`() = runBlocking {
        val held = CountDownLatch(1)
        script["Plan it"] = { uses(start("Beds", "Measure the beds")) }
        script["Started as"] = { says("On it.") }
        script["Measure the beds"] = { held.await(10, TimeUnit.SECONDS); says("Three metres.") }
        script["Say that in feet, please"] = { says("Ten feet.") }
        script["finished"] = { says("Noted.") }
        swarm.send("Plan it")
        until { s -> s.threads(project.id).singleOrNull()?.busy == true && !s.coordinator(project.id)!!.busy }
        swarm.open(threads().single().id)
        assertTrue(swarm.send("Say that in feet, please"))
        quiet()
        held.countDown()
        assertEquals("Ten feet.", threads().single().path().last().text)
        val reports = lead().path().filter { it.fromTeam }
        assertEquals(1, reports.size)
        assertTrue("Ten feet." in reports.single().text && lead().path().last().text == "Noted.")
    }

    @Test fun `threads are active, idle or archived, and never gone`() = runBlocking {
        fun stage(at: Long = System.currentTimeMillis()) = swarm.state.value.stage(threads().single(), at)
        script["Plan it"] = { uses(start("Beds", "Measure the beds")) }
        script["Started as"] = { says("On it.") }
        val held = CountDownLatch(1)
        script["Measure the beds"] = { held.await(10, TimeUnit.SECONDS); says("Three metres.") }
        swarm.send("Plan it")
        until { s -> s.threads(project.id).singleOrNull()?.busy == true }
        assertEquals(Stage.ACTIVE, stage())
        val id = threads().single().id
        script["File it"] = { uses("archive_thread" to "{\"thread\":\"$id\"}", start("Soil", "Test the soil")) }
        held.countDown()
        quiet()
        assertEquals(Stage.IDLE, stage())
        // Left alone long enough, it files itself.
        assertEquals(Stage.ARCHIVE, stage(System.currentTimeMillis() + QUIET_MS + 60_000))
        script["Archived"] = { says("Filed.") }
        script["Test the soil"] = { says("Acidic.") }
        swarm.openCoordinator(project.id)
        swarm.send("File it")
        quiet()
        val beds = { swarm.state.value.let { s -> s.chats.getValue(id).let { it to s.stage(it) } } }
        assertEquals(Stage.ARCHIVE, beds().second)
        // The thread started in the same reply still has its card.
        val calls = lead().path().flatMap { it.steps }.flatMap { it.calls }
        assertEquals(threads().map { it.id }.toSet(), calls.filter { it.name == "start_thread" }.map { it.thread() }.toSet())
        swarm.archive(id, false)
        assertEquals(Stage.IDLE, beds().second)
        swarm.archive(id, true)
        val joined = ChatSync.join(beds().first, beds().first.copy(archived = false, archivedAt = 0))
        assertTrue(joined.archived)
        // Saying something in it brings it back.
        swarm.open(id)
        swarm.send("And the depth?")
        quiet()
        assertEquals(Stage.IDLE, beds().second)
    }

    @Test fun `a project has a model for its coordinator and one for its threads`() = runBlocking {
        fun ref(model: String, effort: String = "") = ModelRef(provider.value.id, model, effort = effort)
        fun used(said: String) = asked.map { parse(it) as JsonObject }.last { body -> said in (body["messages"] as JsonArray).last().toString() }
        script["Go"] = { uses(start("One", "Work 1"), start("Two", "Work 2", effort = "low")) }
        script["Work"] = { says("done") }
        swarm.setCoordinatorModel(project.id, ref("big", "high"))
        swarm.setThreadDefault(project.id, ref("small"))
        until { it.project(project.id)!!.picks.size == 2 }
        swarm.send("Go")
        until { it.threads(project.id).size == 2 }
        quiet()
        assertEquals("big" to "high", used("Go").run { text("model") to text("reasoning_effort") })
        assertEquals("small" to null, used("Work 1").run { text("model") to text("reasoning_effort") })
        assertEquals("small" to "low", used("Work 2").run { text("model") to text("reasoning_effort") })
        val (one, two) = threads().sortedBy { it.title }
        assertEquals(true to false, one.follows to two.follows)

        // One that follows goes along with a change, and one with its own doesn't.
        swarm.setThreadDefault(project.id, null)
        assertEquals("big", swarm.state.value.modelOf(one)?.model)
        assertEquals("small", swarm.state.value.modelOf(two)?.model)
        swarm.setThreadModel(two.id, null)
        assertEquals("big", swarm.state.value.run { modelOf(chats.getValue(two.id)) }?.model)
        // Picking in a thread gives it its own. In the coordinator's chat it changes the project's.
        swarm.open(one.id)
        swarm.pickModel(ref("mine"))
        assertEquals("mine", swarm.state.value.model?.model)
        swarm.open(lead().id)
        swarm.pickModel(ref("other"))
        assertEquals("other", swarm.state.value.run { coordinatorModel(project(this@TeamTest.project.id)!!) }?.model)
        assertEquals("mine" to "other", swarm.state.value.run { modelOf(chats.getValue(one.id))?.model to modelOf(chats.getValue(two.id))?.model })
        // Another to pick from isn't the usual one.
        swarm.setThreadModels(project.id, listOf(ref("quick")))
        assertEquals("other", swarm.state.value.run { threadPick(project(this@TeamTest.project.id)!!) ?: coordinatorModel(project(this@TeamTest.project.id)!!) }?.model)
        // An older Swarm leaves both out, which isn't a choice.
        val now = swarm.state.value.chats.getValue(two.id)
        assertTrue(ChatSync.join(now, now.copy(follows = false, followsAt = 0, changedAt = now.changed + 1)).follows)
    }

    @Test fun `chats are told the goal and repositories, and memory can be off in one project`() = runBlocking {
        swarm.saveNote("Lives in Cairns")
        val before = swarm.state.value.project(project.id)!!
        swarm.saveProject(before.copy(goal = "Food all year", repos = "me/beds\n\n me/pump "), before)
        swarm.send("Hello")
        quiet()
        val first = asked.last { "Hello" in it }
        assertTrue(listOf("Food all year", "- me/beds\\n- me/pump", "Lives in Cairns", "remember").all { it in first })
        val now = swarm.state.value.project(project.id)!!
        swarm.saveProject(now.copy(memory = false), now)
        swarm.send("And now")
        quiet()
        val second = asked.last { "And now" in it }
        assertTrue("Cairns" !in second && "\"remember\"" !in second && "Food all year" in second)
        // Changes on two devices both stay, and an older Swarm that knows nothing of these undoes none.
        val here = swarm.state.value.project(project.id)!!
        val older = here.copy(name = "Yard", namedAt = here.namedAt + 1, goal = "", goalAt = 0, repos = "", reposAt = 0, memory = true, memoryAt = 0)
        assertEquals(here.join(older), older.join(here))
        assertEquals(listOf("Yard", "Food all year", here.repos, false), here.join(older).run { listOf(name, goal, repos, memory) })
    }

    @Test fun `adding a model to pick from leaves the usual one for threads alone`() {
        fun usual() = swarm.state.value.run { threadDefault(project(this@TeamTest.project.id)!!) }?.model
        swarm.setThreadModels(project.id, listOf(ModelRef(provider.value.id, "quick")))
        assertEquals("m1", usual())
    }

    @Test fun `runs only so many at once`() = runBlocking {
        swarm.setThreadDefault(project.id, ModelRef(provider.value.id, "m2"))
        until { it.project(project.id)!!.picks.isNotEmpty() }
        swarm.limitThreads(auto = false, most = 2)
        script["Go"] = { uses(*(1..5).map { start("T$it", "Work $it") }.toTypedArray()) }
        val running = AtomicInteger()
        val peak = AtomicInteger()
        // The first waits for a second, however slow the computer is. Then there's time for a third that shouldn't come.
        val two = CountDownLatch(2)
        (1..5).forEach { n -> script["Work $n"] = { peak.accumulateAndGet(running.incrementAndGet(), ::maxOf); two.countDown(); two.await(10, TimeUnit.SECONDS); Thread.sleep(150); running.decrementAndGet(); says("done $n") } }
        swarm.send("Go")
        until { s -> s.threads(project.id).any { s.threadState(it) == ThreadState.QUEUED } }
        quiet()
        assertEquals(5, threads().size)
        assertTrue(threads().all { it.path().last().state == MessageState.DONE && it.model?.model == "m2" })
        assertEquals(2, peak.get())
        assertEquals("m1", lead().model?.model)
    }

    @Test fun `takes turns on a server at home by itself`() = runBlocking {
        assertTrue(swarm.state.value.settings.threadsAuto)
        script["Go"] = { uses(*(1..3).map { start("T$it", "Work $it") }.toTypedArray()) }
        val running = AtomicInteger()
        val peak = AtomicInteger()
        (1..3).forEach { n -> script["Work $n"] = { peak.accumulateAndGet(running.incrementAndGet(), ::maxOf); Thread.sleep(100); running.decrementAndGet(); says("done $n") } }
        swarm.send("Go")
        until { s -> s.threads(project.id).size == 3 }
        quiet()
        assertTrue(threads().all { it.path().last().state == MessageState.DONE })
        assertEquals(1, peak.get())
    }

    @Test fun `finds room for a thread`() {
        val home = Provider("home", "Home PC", "http://192.168.1.20:11434/v1")
        val cloud = Provider("cloud", "Cloud", "https://api.example.com/v1")
        val pc = Device("d", "PC", "", listOf(Offer("a", "Ollama", listOf("m"), home = true), Offer("b", "Cloud", listOf("m"), home = false), Offer("c", "Old", listOf("m"))))
        fun thread(n: Int, model: ModelRef, busy: Boolean) = Conversation("thread-$n", "T", 1, 1, if (busy) listOf(Message("m$n", null, Role.ASSISTANT, "", createdAt = 1, state = MessageState.STREAMING)) else emptyList(), "m$n", model, projectId = "p")
        fun room(model: ModelRef, vararg busy: ModelRef, auto: Boolean = true, most: Int = 4) = thread(0, model, false).let { new ->
            SwarmState(chats = busy.mapIndexed { i, it -> thread(i + 1, it, true) }.associateBy { it.id }, settings = Settings(listOf(home, cloud), devices = listOf(pc), threadsAuto = auto, threadsAtOnce = most)).hasRoom(new)
        }
        val (atHome, inCloud) = ModelRef("home", "m") to ModelRef("cloud", "m")
        assertTrue(room(atHome))
        assertFalse(room(atHome, atHome))
        // Two different places don't wait for each other.
        assertTrue(room(inCloud, atHome) && room(atHome, inCloud) && room(ModelRef("a", "m", "d"), atHome))
        assertTrue(room(inCloud, inCloud, inCloud, inCloud))
        assertFalse(room(inCloud, inCloud, inCloud, inCloud, inCloud))
        assertFalse(room(ModelRef("a", "m", "d"), ModelRef("a", "m", "d")) || room(ModelRef("c", "m", "d"), ModelRef("c", "m", "d")))
        assertTrue(room(ModelRef("b", "m", "d"), ModelRef("b", "m", "d")))
        // Told to, it uses all there is.
        assertTrue(room(atHome, atHome, auto = false))
        assertFalse(room(atHome, atHome, auto = false, most = 1))
    }

    @Test fun `has the person approve what a thread does`() = runBlocking {
        val work = folder.newFolder("work")
        swarm.workIn(work.path)
        script["Write it"] = { uses(start("Writer", "Make the file")) }
        script["Make the file"] = { uses("write_file" to "{\"path\":\"a.txt\",\"content\":\"hi\"}") }
        swarm.send("Write it")
        val s = until { s -> s.threads(project.id).any { s.threadState(it) == ThreadState.NEEDS_YOU } }
        assertFalse(work.resolve("a.txt").exists())
        val asking = s.threads(project.id).single().path().last()
        swarm.answer(asking, 0, 0, Answer.ONCE)
        quiet()
        assertEquals("hi", work.resolve("a.txt").readText())
    }

    @Test fun `talks to a thread again, and stops one`() = runBlocking {
        script["Begin"] = { uses(start("Soil", "Test the soil")) }
        script["Test the soil"] = { says("Acidic.") }
        swarm.send("Begin")
        quiet()
        val id = threads().single().id
        script["Add lime"] = { uses("message_thread" to "{\"thread\":\"$id\",\"message\":\"Say how much lime\"}", "message_thread" to "{\"thread\":\"thread-000000000000\",\"message\":\"x\"}") }
        script["Say how much lime"] = { says("Two kilos.") }
        swarm.send("Add lime")
        quiet()
        assertEquals(listOf("Test the soil", "Acidic.", "Say how much lime", "Two kilos."), threads().single().path().map { it.text })
        assertTrue(lead().path().any { it.fromTeam && "Two kilos." in it.text })
        val calls = lead().path().flatMap { it.steps }.flatMap { it.calls }.filter { it.name == MESSAGE_THREAD }
        assertEquals(listOf(CallState.DONE, CallState.FAILED), calls.map { it.state })

        val hold = CountDownLatch(1)
        script["Dig"] = { uses(start("Digger", "Dig for hours")) }
        script["Dig for hours"] = { hold.await(10, TimeUnit.SECONDS); says("dug") }
        swarm.send("Dig")
        until { s -> s.threads(project.id).any { it.title == "Digger" && it.busy } && s.coordinator(project.id)?.busy == false }
        val digger = threads().first { it.title == "Digger" }.id
        script["finished"] = { says("Good.") }
        script["Enough"] = { uses("stop_thread" to "{\"thread\":\"$digger\"}") }
        swarm.send("Enough")
        quiet()
        hold.countDown()
        assertEquals(ThreadState.STOPPED, swarm.state.value.run { threadState(chats.getValue(digger)) })
        // Once it's tried again by hand, that's news.
        swarm.open(digger)
        assertTrue(swarm.retry(swarm.state.value.open!!.path().last()))
        quiet()
        assertEquals(1, lead().path().count { it.fromTeam && "Digger" in it.text })
        lead().path().last { it.fromTeam }.let { assertTrue("dug" in it.text) }
    }

    @Test fun `waits for the person after being stopped, and when it goes on for too long`() = runBlocking {
        val hold = CountDownLatch(1)
        script["Begin"] = { uses(start("Soil", "Test the soil")) }
        script["Test the soil"] = { hold.await(10, TimeUnit.SECONDS); says("Acidic.") }
        script["Started as"] = { Thread.sleep(300); says("Never mind") }
        swarm.send("Begin")
        until { s -> s.threads(project.id).any { it.busy } }
        swarm.stop()
        until { it.coordinator(project.id)?.busy == false }
        hold.countDown()
        until { s -> s.mailFor(lead().id).isNotEmpty() }
        delay(100)
        assertTrue(swarm.state.value.waitsForPerson(lead()))
        assertFalse(lead().busy)
        // What waited goes along with what the person says next.
        script["What now"] = { says("Lime.") }
        swarm.send("What now")
        quiet()
        assertEquals(listOf(true, false), lead().path().filter { it.role == Role.USER }.drop(1).map { it.fromTeam })

        // One that starts another thread for every report is cut off, by starts here.
        script.clear()
        script["Loop"] = { uses(start("Again", "Turn")) }
        script["finished"] = { uses(start("Again", "Turn")) }
        script["Started as"] = { says("on") }
        val before = threads().size
        swarm.send("Loop")
        quiet()
        assertEquals(MAX_STARTS, threads().size - before)
    }

    @Test fun `picks up after closing, and forgets a project that's deleted`() = runBlocking {
        val hold = CountDownLatch(1)
        script["Begin"] = { uses(start("Soil", "Test the soil")) }
        script["Test the soil"] = { hold.await(10, TimeUnit.SECONDS); says("Acidic.") }
        swarm.send("Begin")
        until { s -> s.threads(project.id).any { it.busy } && s.coordinator(project.id)?.busy == false }
        swarm.close()
        hold.countDown()
        script["cut off"] = { says("I'll pick it up.") }
        swarm = create()
        until { it.loaded }
        quiet()
        assertEquals("I'll pick it up.", lead().path().last().text)

        swarm.deleteProject(project.id)
        val s = swarm.state.value
        assertTrue(s.settings.mail.isEmpty() && s.chats.values.none { s.onTeam(it) })
    }

    @Test fun `stops everything, and keeps what was still to be done`() = runBlocking {
        swarm.limitThreads(auto = false, most = 1)
        val hold = CountDownLatch(1)
        script["Begin"] = { uses(start("One", "First job"), start("Two", "Second job")) }
        script["First job"] = { hold.await(10, TimeUnit.SECONDS); says("done") }
        swarm.send("Begin")
        until { s -> s.threads(project.id).let { all -> all.size == 2 && all.any { it.busy } } && s.coordinator(project.id)?.busy == false }
        swarm.stopTeam(project.id)
        quiet()
        hold.countDown()
        assertEquals(listOf(ThreadState.STOPPED, ThreadState.STOPPED), threads().map(swarm.state.value::threadState))
        assertEquals(listOf("Second job"), threads().first { it.title == "Two" }.path().map { it.text })
    }

    @Test fun `adds to a coordinator's chat that came from another device meanwhile`() = runBlocking {
        assertTrue(swarm.state.value.meeting)
        swarm.send("Hello")
        quiet()
        val there = lead()
        swarm.openProject(project.id)
        swarm.delete(there.id)
        swarm.openCoordinator(project.id)
        assertTrue(swarm.state.value.meeting)
        // What syncing does: it's there all of a sudden.
        @Suppress("UNCHECKED_CAST")
        val state = SwarmController::class.java.getDeclaredField("mutable").apply { isAccessible = true }.get(swarm) as kotlinx.coroutines.flow.MutableStateFlow<SwarmState>
        state.value = state.value.copy(chats = state.value.chats + (there.id to there))
        swarm.send("Again")
        quiet()
        assertEquals(listOf("Hello", "ok", "Again", "ok"), lead().path().map { it.text })
    }

    @Test fun `stays the same whoever makes the ids`() {
        assertEquals("coordinator-${project.id}", project.coordinatorId)
        assertTrue(Regex("coordinator-[0-9a-f]{32}").matches(Project("../../x", "").coordinatorId))
    }
}
