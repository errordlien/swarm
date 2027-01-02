package app.swarm.core

import computer.iroh.presetMinimal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/** Apps linked to a server that does the work: what's said in one is answered there, and seen in all. */
class HomeTest {
    @get:Rule val folder = TemporaryFolder()
    private val model = MockWebServer().apply { start() }
    /** What passes pushes on to Google. */
    private val google = MockWebServer().apply { start() }
    private val made = mutableListOf<Node>()

    private inner class Node(val name: String, val leads: Boolean = false, val dir: File = folder.newFolder(name), val secrets: Secrets = Secrets()) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val swarm = SwarmController(ChatStore(dir), secrets, scope, asksRoom = false, computer = if (name != "pc") null else ({ computerTools(it) }), usualName = name, network = Network(::presetMinimal, relayed = false), places = FolderPlaces({ LocalFiles(File(it)) }, paths = true).takeIf { name == "pc" }, runsWatches = true, leads = leads, gateway = google.url("/_matrix/push/v1/notify").toString())
        val told = java.util.concurrent.ConcurrentLinkedQueue<News>()
        init { scope.launch(start = CoroutineStart.UNDISPATCHED) { swarm.news.collect { told += it } } }
        init { made += this; runBlocking { until("loading") { it.loaded } } }
        val now get() = swarm.state.value
        suspend fun until(what: String = "", test: (SwarmState) -> Boolean): SwarmState = try { withTimeout(30_000) { swarm.state.first(test) } } catch (e: kotlinx.coroutines.TimeoutCancellationException) { throw AssertionError("$name: $what. Alert: ${now.alert}. Chats: ${now.chats.values}") }
        suspend fun ended(id: String, text: String) = until("waiting for $text") { s -> s.chats[id]?.let { !it.busy && it.path().lastOrNull()?.text == text } == true }.chats.getValue(id)
        suspend fun quit() { swarm.close(); scope.cancel(); made -= this }
    }
    private class Secrets : SecretStore {
        @Volatile var text: String? = null
        override fun read() = text
        override fun write(text: String) { this.text = text }
    }

    @After fun stop() = runBlocking { made.toList().forEach { it.quit() }; model.close(); google.close() }

    private suspend fun link(server: Node, app: Node) {
        server.swarm.invite()
        assertTrue(app.swarm.offered(server.until { it.code != null }.code!!))
        app.swarm.acceptInvitation()
        app.swarm.useHome(app.until { it.settings.devices.any { d -> d.home } }.settings.devices.first { it.home }.id, true)
        app.until("moving in") { it.home != null && it.settings.movedTo != null }
        server.until { s -> s.settings.devices.any { it.name == app.name && it.lends } }
    }

    private suspend fun server(): Node = Node("server", leads = true).also {
        model.enqueue(MockResponse(body = """{"data":[{"id":"m1"}]}"""))
        it.swarm.saveProvider(Provider(id = "p", name = "Cloud", baseUrl = model.url("/v1").toString()), "key")
        model.takeRequest()
    }

    private var heard = 0
    private suspend fun writing() { withTimeout(20_000) { while (model.requestCount <= heard) kotlinx.coroutines.delay(20) }; heard = model.requestCount }

    private fun sse(text: String) = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"content\":\"$text\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
    private fun slow(text: String) = MockResponse.Builder().body(sse(text).body!!.let { b -> okio.Buffer().also { b.writeTo(it) }.readUtf8() }).headersDelay(20, TimeUnit.SECONDS).build()
    private fun call(name: String, arguments: String) = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c\",\"function\":{\"name\":\"$name\",\"arguments\":${kotlinx.serialization.json.JsonPrimitive(arguments)}}}]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n")

    @Test fun `what's said in one app is answered on the server and seen in the other`() = runBlocking {
        val server = server()
        val phone = Node("phone"); val pc = Node("pc")
        link(server, phone); link(server, pc)
        phone.swarm.goSolo(true)
        phone.until { it.model != null || it.settings.devices.any { d -> d.offers.isNotEmpty() } }
        phone.swarm.pickModel(phone.now.modelGroups.single().on(phone.now.home!!.id, "m1")!!)
        model.enqueue(sse("Hi"))
        assertTrue(phone.swarm.send("Hello", listOf(phone.swarm.attach("a.txt", "text/plain", "milk".toByteArray()))))
        val id = phone.now.openId!!
        phone.ended(id, "Hi"); server.ended(id, "Hi")
        val seen = pc.ended(id, "Hi")
        assertEquals(listOf("Hello", "Hi"), seen.path().map { it.text })
        assertTrue("milk" in model.takeRequest().body!!.utf8())
        // The next goes at the end, from wherever it's said.
        pc.swarm.open(id)
        model.enqueue(sse("Again"))
        assertTrue(pc.swarm.send("More"))
        assertEquals(4, phone.ended(id, "Again").path().size)
        // Another version of a reply.
        phone.swarm.open(id)
        model.enqueue(sse("Otherwise"))
        phone.swarm.retry(phone.now.open!!.path().last())
        assertEquals(5, pc.ended(id, "Otherwise").messages.size)
        assertEquals(4, pc.now.chats.getValue(id).path().size)
    }

    @Test fun `corrections, stopping and a closed app`() = runBlocking {
        val server = server()
        val dir = folder.newFolder("phone-files"); val secrets = Secrets()
        var phone = Node("phone", dir = dir, secrets = secrets)
        link(server, phone)
        phone.swarm.goSolo(true)
        phone.swarm.pickModel(phone.until { it.modelGroups.isNotEmpty() }.modelGroups.single().on(phone.now.home!!.id, "m1")!!)
        heard = model.requestCount
        model.enqueue(slow("never"))
        phone.swarm.send("Go")
        val id = phone.now.openId!!
        writing()
        model.enqueue(sse("Right"))
        phone.swarm.send("No, this")
        val path = phone.ended(id, "Right").path()
        assertEquals(listOf("Go", "", "No, this", "Right"), path.map { it.text })
        assertEquals(STOPPED, path[1].notice)
        heard = model.requestCount
        model.enqueue(slow("never"))
        phone.swarm.send("Wait")
        writing()
        phone.swarm.stop()
        phone.until("stopped") { it.chats[id]?.busy == false }
        assertEquals(MessageState.STOPPED, server.until { it.chats[id]?.busy == false }.chats.getValue(id).path().last().state)
        // The app closes while it's written, and sees it when it's back.
        model.enqueue(MockResponse.Builder().body("data: {\"choices\":[{\"delta\":{\"content\":\"Later\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n").headersDelay(3, TimeUnit.SECONDS).build())
        phone.swarm.send("Once more")
        writing()
        phone.quit()
        server.ended(id, "Later")
        phone = Node("phone", dir = dir, secrets = secrets)
        assertEquals(8, phone.ended(id, "Later").path().size)
    }

    @Test fun `files on a PC, asked about on the phone`() = runBlocking {
        val server = server()
        val phone = Node("phone"); val pc = Node("pc")
        link(server, phone); link(server, pc)
        val work = folder.newFolder("work")
        pc.swarm.goSolo(true)
        pc.swarm.pickModel(pc.until { it.modelGroups.isNotEmpty() }.modelGroups.first().on(pc.now.home!!.id, "m1")!!)
        pc.swarm.workIn(work.path, HERE)
        assertEquals(work.path, pc.now.folder)
        model.enqueue(call("run_command", "{\"folder\":\"work\",\"command\":\"echo ham > out.txt\"}"))
        model.enqueue(sse("done"))
        pc.swarm.send("Go")
        val id = pc.now.openId!!
        val asked = phone.until("asking") { s -> s.chats[id]?.path()?.lastOrNull()?.steps?.firstOrNull()?.calls?.firstOrNull()?.asking == true }.chats.getValue(id).path().last()
        phone.swarm.answer(asked, 0, 0, Answer.ONCE)
        pc.ended(id, "done")
        // PowerShell writes it in UTF-16.
        assertEquals("ham", File(work, "out.txt").readText().filter(Char::isLetter))
        assertEquals(work.path, pc.now.run { swarmFolder(id) })
        // A new file there, undone from the phone.
        model.enqueue(call("write_file", "{\"path\":\"work/new.txt\",\"content\":\"egg\"}"))
        model.enqueue(sse("made"))
        pc.swarm.send("Make one")
        val again = phone.until("asking again") { s -> s.chats[id]?.path()?.lastOrNull()?.steps?.firstOrNull()?.calls?.firstOrNull()?.run { asking && name == "write_file" } == true }.chats.getValue(id).path().last()
        phone.swarm.answer(again, 0, 0, Answer.ONCE)
        val made = phone.ended(id, "made").path().last()
        assertEquals("egg", File(work, "new.txt").readText())
        assertEquals(listOf("work/new.txt"), made.edits.map { it.shown })
        phone.swarm.undo(id, made.id)
        pc.until("undone") { s -> s.chats.getValue(id).path().last().edits.singleOrNull()?.let { it.state == EditState.UNDONE || it.why != null } == true }.let { assertNull(it.chats.getValue(id).path().last().edits.single().why) }
        assertFalse(File(work, "new.txt").exists())
    }

    @Test fun `a terminal on the PC, used from the phone`() = runBlocking {
        val server = server()
        val phone = Node("phone"); val pc = Node("pc")
        link(server, phone); link(server, pc)
        val work = folder.newFolder("work").also { File(it, "sub").mkdir() }
        pc.swarm.goSolo(true)
        pc.swarm.pickModel(pc.until { it.modelGroups.isNotEmpty() }.modelGroups.first().on(pc.now.home!!.id, "m1")!!)
        pc.swarm.workIn(work.path, HERE)
        model.enqueue(sse("Hi"))
        pc.swarm.send("Go")
        val id = pc.now.openId!!
        phone.ended(id, "Hi")
        suspend fun runs() = phone.swarm.panel(id, PanelAsk.Runs) as PanelAnswer.Runs
        val place = withTimeout(20_000) { var at = runs().places; while (at.isEmpty()) { delay(100); at = runs().places }; at.single() }
        suspend fun run(command: String, at: String? = null) = (phone.swarm.panel(id, PanelAsk.Run(place.key, command, at)) as PanelAnswer.Started).run.id
        suspend fun output(run: String) = phone.swarm.panel(id, PanelAsk.Output(run, 0)) as PanelAnswer.Output
        suspend fun ended(run: String) = withTimeout(30_000) { var out = output(run); while (out.run.running) { delay(50); out = output(run) }; out }
        val first = ended(run("echo ham > out.txt\necho fine\ncd sub"))
        assertEquals("fine" to 0, first.text.trim() to first.run.exit)
        assertEquals("ham", File(work, "out.txt").readText().filter(Char::isLetter))
        // The next one goes on from there.
        assertEquals(File(work, "sub").canonicalPath, File(first.run.at).canonicalPath)
        ended(run("echo egg > here.txt", first.run.at)); assertTrue(File(work, "sub/here.txt").exists())
        assertEquals(3, ended(run("exit 3")).run.exit)
        // What goes on for long is seen as it goes, and can be stopped.
        val long = run("echo began; sleep 60; echo over > late.txt")
        withTimeout(20_000) { while ("began" !in output(long).text) delay(50) }
        phone.swarm.panel(id, PanelAsk.Stop(long))
        assertEquals("Stopped.", ended(long).run.note)
        assertEquals(4, runs().runs.size)
        assertTrue(runCatching { phone.swarm.panel(id, PanelAsk.Run("picked:/etc", "ls")) }.exceptionOrNull() is ChatException)
    }

    @Test fun `a project's secrets stay on the server`() = runBlocking {
        val keep = Secrets()
        val server = Node("server", leads = true, secrets = keep); val phone = Node("phone")
        link(server, phone)
        phone.swarm.saveProject(Project(name = "Shop"))
        val project = phone.now.projects.single()
        server.until("the project") { it.projects.isNotEmpty() }
        phone.swarm.panel(project.id, PanelAsk.Secret("API_KEY", "s3cret-value"))
        assertEquals(listOf("API_KEY"), phone.until("its name") { it.project(project.id)?.secrets?.isNotEmpty() == true }.project(project.id)!!.secrets)
        assertTrue("s3cret-value" in keep.text!!)
        assertFalse(phone.dir.walk().filter { it.isFile }.any { "s3cret-value" in it.readText() } || "s3cret-value" in phone.secrets.text.orEmpty())
        assertTrue(runCatching { phone.swarm.panel(project.id, PanelAsk.Secret("PATH", "x")) }.exceptionOrNull() is ChatException)
        // What else it builds with is the phone's to change, and doesn't touch those.
        phone.swarm.saveProject(project.copy(build = BuildSetup("npm ci", listOf("java"), listOf("npm"))), project)
        val build = server.until("the setup") { it.project(project.id)?.build?.script == "npm ci" }.project(project.id)!!
        assertEquals(listOf("registry.npmjs.org") to listOf("API_KEY"), build.build.sites to build.secrets)
        phone.swarm.deleteProject(project.id)
        withTimeout(20_000) { while ("s3cret-value" in keep.text!!) delay(50) }
    }

    @Test fun `a closed phone is woken without saying what for, and can answer`() = runBlocking {
        val server = server()
        val dir = folder.newFolder("phone-files"); val secrets = Secrets()
        var phone = Node("phone", dir = dir, secrets = secrets); val pc = Node("pc")
        link(server, phone); link(server, pc)
        phone.swarm.setPush(Push("token-1", google = true))
        server.until("the phone's address") { it.settings.phones.size == 1 }
        // Trying it out comes back right away.
        google.enqueue(MockResponse(body = "{\"rejected\":[]}"))
        assertNull(phone.swarm.tryPush())
        withTimeout(10_000) { while (phone.told.none { it.title == "Notifications work" }) delay(20) }
        assertTrue(pc.told.isEmpty())
        google.takeRequest()
        // While the app is open, it hears of things over its own line, so nothing goes through Google.
        val work = folder.newFolder("work")
        pc.swarm.goSolo(true)
        pc.swarm.pickModel(pc.until { it.modelGroups.isNotEmpty() }.modelGroups.first().on(pc.now.home!!.id, "m1")!!)
        pc.swarm.workIn(work.path, HERE)
        val command = call("run_command", "{\"folder\":\"work\",\"command\":\"echo ham > out.txt\"}")
        model.enqueue(command); model.enqueue(sse("Nope"))
        pc.swarm.send("Secret plan")
        val id = pc.now.openId!!
        val first = withTimeout(20_000) { var n: News?; do { delay(20); n = phone.told.firstOrNull { it.question != null } } while (n == null); n }
        assertTrue(first.question!!.about.any { "echo ham" in it })
        phone.until("still open") { it.asking == setOf(first.id) }
        assertNull(phone.swarm.settle(first.id, yes = false))
        phone.until("settled") { it.asking == emptySet<Long>() }
        pc.ended(id, "Nope")
        assertEquals("That was settled already.", phone.swarm.settle(first.id, yes = true))
        delay(4_000)
        assertEquals(1, google.requestCount)
        // The answer came at once, so only who asked is told.
        assertTrue(phone.told.none { it.kind == News.Kind.REPLY })
        phone.quit()
        google.enqueue(MockResponse(body = "{\"rejected\":[]}"))
        model.enqueue(command); model.enqueue(sse("done"))
        pc.swarm.send("Go")
        val push = withContext(Dispatchers.IO) { google.takeRequest(20, TimeUnit.SECONDS) }!!.body!!.utf8()
        assertEquals(Phones.notice("token-1").toString(), push)
        phone = Node("phone", dir = dir, secrets = secrets)
        assertTrue(phone.swarm.fetchNews())
        withTimeout(10_000) { while (phone.told.none { it.question != null }) delay(20) }
        val asked = phone.told.single { it.question != null }
        assertNull(phone.swarm.settle(asked.id, yes = true))
        pc.ended(id, "done")
        assertEquals("ham", File(work, "out.txt").readText().filter(Char::isLetter))
        // Google says that phone is gone.
        phone.quit()
        google.enqueue(MockResponse(body = "{\"rejected\":[\"token-1\"]}"))
        server.swarm.tell(News.Kind.REPORT, id, "News", "Something")
        server.until("forgotten") { it.settings.phones.isEmpty() }
        Unit
    }

    private fun SwarmState.swarmFolder(id: String) = copy(openId = id).folder

    @Test fun `a server that can't be reached is said so, and watches move to it`() = runBlocking {
        val server = server()
        val phone = Node("phone")
        phone.swarm.saveWatch(MAIN_CHANNEL.id, Watch(newId(), "Look", "Look at it", Plan("2099-01-01T09:00"), "UTC", ""))
        link(server, phone)
        val me = phone.now.home!!.id
        server.until("the watch") { s -> s.channels.first().watching.singleOrNull()?.on == me }
        phone.swarm.goSolo(true)
        phone.swarm.pickModel(phone.now.modelGroups.single().on(me, "m1")!!)
        server.quit()
        assertTrue(phone.swarm.send("Go"))
        val last = phone.until("failing") { it.open?.busy == false }.open!!.path().last()
        assertEquals(MessageState.FAILED, last.state)
        assertTrue(last.notice!!, "Can't reach server" in last.notice!!)
        assertNotNull(phone.now.obstacle)
        // Without it, the phone is on its own again.
        phone.swarm.unlink(me)
        phone.until { it.homeId == null }
        assertNull(phone.now.home)
    }
}
