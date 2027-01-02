package app.swarm.core

import computer.iroh.presetMinimal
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** One that does the work, as on a server, and a PC that lends it its model, commands and files. */
class GatewayTest {
    @get:Rule val folder = TemporaryFolder()
    private val model = MockWebServer().apply { start() }
    private val made = mutableListOf<Node>()

    private inner class Node(val name: String, leads: Boolean) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val swarm = SwarmController(ChatStore(folder.newFolder(name)), Secrets(), scope, asksRoom = false, computer = if (leads) null else ({ computerTools(it) }), usualName = name, network = Network(::presetMinimal, relayed = false), places = FolderPlaces({ LocalFiles(File(it)) }, paths = true).takeIf { !leads }, leads = leads)
        init { made += this; runBlocking { until { it.loaded } } }
        suspend fun until(test: (SwarmState) -> Boolean): SwarmState = withTimeout(40_000) { swarm.state.first(test) }
        suspend fun settled() = until { it.open != null && !it.replying }.open!!.path().last()
        suspend fun quit() { swarm.close(); scope.cancel() }
    }
    private class Secrets : SecretStore {
        @Volatile var text: String? = null
        override fun read() = text
        override fun write(text: String) { this.text = text }
    }

    @After fun stop() = runBlocking { made.forEach { it.quit() }; model.close() }

    private suspend fun pair(): Triple<Node, Node, String> {
        val pc = Node("pc", leads = false)
        val server = Node("server", leads = true)
        model.enqueue(MockResponse(body = """{"data":[{"id":"m1"}]}"""))
        pc.swarm.saveProvider(Provider(id = "p", name = "Ollama", baseUrl = model.url("/v1").toString()), "pc-key")
        model.takeRequest()
        pc.swarm.invite()
        assertTrue(server.swarm.offered(pc.until { it.code != null }.code!!))
        server.swarm.acceptInvitation()
        val device = server.until { it.settings.devices.isNotEmpty() }.settings.devices.single()
        assertTrue(device.lends)
        pc.until { it.settings.devices.singleOrNull()?.name == "server" }
        // Once, and only the PC, so it's clear which of them has the chat.
        pc.swarm.syncChats(pc.swarm.state.value.settings.devices.single().id, false)
        server.swarm.pickModel(ModelRef("p", "m1", device.id))
        return Triple(server, pc, device.id)
    }

    private fun sse(text: String) = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"content\":\"$text\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
    private fun call(name: String, arguments: String) = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c\",\"function\":{\"name\":\"$name\",\"arguments\":${kotlinx.serialization.json.JsonPrimitive(arguments)}}}]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n")

    @Test fun `borrows a model, files and commands, and keeps the chat itself`() = runBlocking {
        val (server, pc, id) = pair()
        val work = folder.newFolder("work")
        File(work, "in.txt").writeText("milk")
        pc.swarm.shareFolder(work.path, true)
        server.swarm.refreshDevices()
        server.until { work.path in it.settings.devices.single().folders }
        server.swarm.workIn(work.path, id)
        model.enqueue(call("read_file", "{\"path\":\"work/in.txt\"}"))
        model.enqueue(call("run_command", "{\"folder\":\"work\",\"command\":\"echo ham > out.txt; echo fine\"}"))
        model.enqueue(sse("done"))
        assertTrue(server.swarm.send("Go"))
        val asked = server.until { it.open!!.path().last().steps.getOrNull(1)?.calls?.first()?.asking == true }.open!!.path().last()
        assertTrue("milk" in asked.steps[0].calls.single().result!!)
        assertTrue("pc" in asked.steps[1].calls.single().about!!)
        assertFalse(File(work, "out.txt").exists())
        server.swarm.answer(asked, 1, 0, Answer.ONCE)
        val done = server.settled()
        assertEquals("done" to MessageState.DONE, done.text to done.state)
        assertTrue("fine" in done.steps[1].calls.single().result!!)
        // PowerShell writes it in UTF-16.
        // PowerShell writes it in UTF-16.
        assertEquals("ham", File(work, "out.txt").readText().filter(Char::isLetter))
        val sent = model.takeRequest()
        // The key never left the PC.
        assertEquals("Bearer pc-key", sent.headers["Authorization"])
        assertTrue(pc.swarm.state.value.chats.isEmpty())
        Unit
    }

    @Test fun `borrows a program on the PC, and answers what it asks`() = runBlocking {
        val (server, pc, _) = pair()
        val made = ProgramsTest.program(folder.newFolder("shop"), "old")
        pc.swarm.saveServer(ToolServer(id = "s", name = "Shop", url = made.url, program = made, asks = false), "TOKEN=hush")
        pc.swarm.allowFolders(pc.swarm.state.value.settings.devices.single().id, true)
        assertTrue("it's only for the PC", server.swarm.state.value.settings.servers.isEmpty())
        model.enqueue(call("Shop_ask", "{}"))
        model.enqueue(sse("done"))
        assertTrue(server.swarm.send("Go"))
        fun Message.form() = steps.firstOrNull()?.calls?.single()?.form
        val asked = server.until { it.open!!.path().last().form() != null }.open!!.path().last()
        assertEquals("How big?", asked.form()!!.message)
        // Not good enough, so it's still there.
        server.swarm.answer(asked, 0, 0, Answer.ONCE, mapOf("size" to listOf("big")))
        kotlinx.coroutines.delay(300)
        server.until { it.open!!.path().last().form() != null }
        server.swarm.answer(asked, 0, 0, Answer.ONCE, mapOf("size" to listOf("4")))
        val done = server.settled()
        assertEquals("""{"action":"accept","content":{"size":4}}""", done.steps.single().calls.single().result)
        assertEquals(null, done.form())
        assertFalse(folder.root.walk().filter { it.isFile }.any { it.name != "Shop.java" && "hush" in it.readText() })
    }

    @Test fun `sends files to a program on the PC, and lets its screen use it`() = runBlocking {
        val (server, pc, _) = pair()
        val made = ProgramsTest.program(folder.newFolder("shop"), "old")
        pc.swarm.saveServer(ToolServer(id = "s", name = "Shop", url = made.url, program = made, asks = false), null)
        pc.swarm.allowFolders(pc.swarm.state.value.settings.devices.single().id, true)
        model.enqueue(call("Shop_save", "{\"data\":\"swarm-file:list.txt\"}"))
        model.enqueue(call("Shop_show", "{}"))
        model.enqueue(sse("done"))
        assertTrue(server.swarm.send("Go", listOf(server.swarm.attach("list.txt", null, "milk".encodeToByteArray()))))
        val done = server.settled().steps.map { it.calls.single() }
        assertEquals("got bWlsaw==", done[0].result)
        assertTrue("the person sees which file", "swarm-file:list.txt" in done[0].arguments)
        val file = done[1].files.single()
        assertTrue(file.isScreen)
        val screen = Screen.read(server.swarm.file(file.id)!!)!!
        fun ask(name: String, agreed: Boolean = false) = ServiceAsk(screen.server, "tools/call", kotlinx.serialization.json.JsonObject(mapOf("name" to kotlinx.serialization.json.JsonPrimitive(name))), agreed)
        assertTrue("ticked" in server.swarm.service(ask("tick")).result.toString())
        pc.swarm.permit("s", Permission.ASK)
        assertEquals(ServiceSaid(agree = "Tick off"), server.swarm.service(ask("tick")))
        assertTrue("ticked" in server.swarm.service(ask("tick", agreed = true)).result.toString())
        pc.swarm.permit("s", Permission.OFF, listOf("tick"))
        listOf(ask("tick", true), ask("tick", true).copy(server = "other"), ask("tick", true).copy(method = "initialize")).forEach { assertTrue(runCatching { server.swarm.service(it) }.exceptionOrNull() is ChatException) }

        val offers = pc.swarm.offers()
        assertEquals(listOf("Plan a week", "Today"), offers.map { it.title })
        assertEquals("Plan 3 days", pc.swarm.take(offers[0], mapOf("days" to listOf("3"))).first)
        assertTrue(runCatching { pc.swarm.take(offers[0]) }.exceptionOrNull() is ChatException)
        assertEquals("milk, eggs", pc.swarm.take(offers[1]).second.single().let { assertEquals("today.txt", it.name); pc.swarm.file(it.id)!!.decodeToString() })
    }

    @Test fun `a PC that doesn't allow it lends its model only`() = runBlocking {
        val (server, pc, id) = pair()
        val work = folder.newFolder("work")
        pc.swarm.shareFolder(work.path, true)
        server.swarm.refreshDevices()
        server.until { work.path in it.settings.devices.single().folders }
        server.swarm.workIn(work.path, id)
        pc.swarm.allowFolders(pc.swarm.state.value.settings.devices.single().id, false)
        model.enqueue(call("read_file", "{\"path\":\"work/in.txt\"}"))
        model.enqueue(call("run_command", "{\"folder\":\"work\",\"command\":\"echo ham\"}"))
        model.enqueue(sse("done"))
        server.swarm.send("Go")
        val done = server.settled()
        assertEquals("done", done.text)
        assertEquals(listOf(CallState.FAILED, CallState.FAILED), done.steps.map { it.calls.single().state })
    }

    @Test fun `stopping it here stops it there, and what went wrong there is said here`() = runBlocking {
        val (server, pc, id) = pair()
        val work = folder.newFolder("work")
        pc.swarm.shareFolder(work.path, true)
        server.swarm.refreshDevices()
        server.until { work.path in it.settings.devices.single().folders }
        model.enqueue(MockResponse(code = 401, body = """{"error":{"message":"No such key"}}"""))
        server.swarm.send("Go")
        assertEquals(MessageState.FAILED, server.settled().state)
        server.swarm.open(null)
        server.swarm.workIn(work.path, id)
        model.enqueue(call("run_command", "{\"folder\":\"work\",\"command\":\"touch on; sleep 20; touch late\"}"))
        server.swarm.send("Go")
        val asked = server.until { it.open!!.path().last().steps.firstOrNull()?.calls?.first()?.asking == true }.open!!.path().last()
        server.swarm.answer(asked, 0, 0, Answer.ONCE)
        withTimeout(10_000) { while (!File(work, "on").exists()) delay(50) }
        pc.until { it.hosting == 1 }
        server.swarm.stop()
        assertEquals(MessageState.STOPPED, server.settled().state)
        withTimeout(10_000) { pc.until { it.hosting == 0 } }
        assertFalse(File(work, "late").exists())
    }
}
