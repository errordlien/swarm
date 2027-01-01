package app.swarm.core

import computer.iroh.EndpointBuilder
import computer.iroh.KeyExchange
import computer.iroh.Preset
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/** Two devices with real encrypted connections, on this machine only. */
class LinkTest {
    @get:Rule val folder = TemporaryFolder()
    private val model = MockWebServer().apply { start() }
    private val made = mutableListOf<Node>()

    private inner class Node(val name: String, val dir: File = folder.newFolder(name), val secrets: SecretStore = Secrets()) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val swarm = SwarmController(ChatStore(dir), secrets, scope, asksRoom = false, computer = { computerTools(it) }, usualName = name, network = Network(::presetMinimal, relayed = false), places = FolderPlaces({ LocalFiles(File(it)) }, paths = true))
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

    @After fun stop() = runBlocking {
        made.forEach { it.quit() }
        model.close()
    }

    private suspend fun code(node: Node): String { node.swarm.invite(); return node.until { it.code != null }.code!! }

    /** A phone linked to a PC that has the only model. */
    private suspend fun pair(): Pair<Node, Node> {
        val pc = Node("pc")
        val phone = Node("phone")
        model.enqueue(MockResponse(body = """{"data":[{"id":"m1"}]}"""))
        pc.swarm.saveProvider(Provider(id = "p", name = "Ollama", baseUrl = model.url("/v1").toString()), "pc-key")
        model.takeRequest()
        assertTrue(phone.swarm.offered(code(pc)))
        phone.swarm.acceptInvitation()
        val device = phone.until { it.settings.devices.isNotEmpty() }.settings.devices.single()
        assertEquals("pc" to listOf(Offer("p", "Ollama", listOf("m1"), home = true, own = true)), device.name to device.offers)
        pc.until { it.settings.devices.singleOrNull()?.name == "phone" }
        phone.swarm.pickModel(ModelRef("p", "m1", device.id))
        assertEquals(device.id, phone.swarm.state.value.device?.id)
        return phone to pc
    }

    private fun sse(text: String) = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"content\":\"$text\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
    // The pace holds for what it's sent as well, so it can't be too slow.
    private fun slow(text: String, lines: Int = 320) = MockResponse.Builder().body("data: {\"choices\":[{\"delta\":{\"content\":\"$text\"}}]}\n\n" + ": wait\n\n".repeat(lines) + "data: {\"choices\":[{\"delta\":{\"content\":\" end\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n").throttleBody(512, 500, TimeUnit.MILLISECONDS).build()

    /** A device that hangs up on anything but post-quantum key exchange. Neither end of Swarm's link may need less. */
    private object Strict : Preset {
        override fun apply(builder: EndpointBuilder) {
            builder.applyMinimal()
            builder.keyExchange(KeyExchange.REQUIRE_POST_QUANTUM)
        }
    }

    @Test fun `links with post-quantum key exchange, whoever calls`() = runBlocking {
        val swarm = Link(Link.newSecret(), Network(::presetMinimal, relayed = false)) { _, wire -> wire.send(Told.Ok) }
        val strict = Link(Link.newSecret(), Network({ Strict }, relayed = false)) { _, wire -> wire.send(Told.Ok) }
        try {
            assertEquals(Told.Ok, swarm.call(strict.id, strict.ticket()) { it.send(Ask.Stop("x")); it.told() })
            assertEquals(Told.Ok, strict.call(swarm.id, swarm.ticket()) { it.send(Ask.Stop("x")); it.told() })
        } finally {
            swarm.stop()
            strict.stop()
        }
    }

    @Test fun `hands over the whole job, and asks where the person is`() = runBlocking {
        val (phone, pc) = pair()
        val work = folder.newFolder("work")
        pc.swarm.shareFolder(work.path, true)
        phone.swarm.refreshDevices()
        phone.until { work.path in it.settings.devices.single().folders }
        phone.swarm.workIn(work.path)
        // Taken away again, before the phone hears of it.
        pc.swarm.shareFolder(work.path, false)
        assertTrue(phone.swarm.send("Try"))
        assertTrue(phone.settled().notice!!.contains("aren't allowed to work in"))
        pc.swarm.shareFolder(work.path, true)
        val note = phone.swarm.attach("notes.md", null, "remember milk".encodeToByteArray())
        val args = kotlinx.serialization.json.JsonPrimitive("{\"path\":\"out.txt\",\"content\":\"ham\"}")
        model.enqueue(MockResponse(body = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c\",\"function\":{\"name\":\"write_file\",\"arguments\":$args}}]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n"))
        model.enqueue(sse("done"))
        phone.swarm.send("Write it", listOf(note))
        val asked = phone.until { it.open!!.path().last().steps.firstOrNull()?.calls?.first()?.asking == true }.open!!.path().last()
        assertEquals(1, pc.swarm.state.value.hosting)
        assertFalse(File(work, "out.txt").exists())
        phone.swarm.answer(asked, 0, 0, Answer.ONCE)
        val done = phone.settled()
        assertEquals("done" to MessageState.DONE, done.text to done.state)
        assertEquals(CallState.DONE, done.steps.single().calls.single().state)
        assertEquals("ham", File(work, "out.txt").readText())
        val sent = model.takeRequest()
        assertEquals("Bearer pc-key", sent.headers["Authorization"])
        assertTrue("remember milk" in sent.body!!.utf8())
        // It may still be saving, and then a temporary file goes while this looks.
        assertFalse(phone.dir.walk().filter { it.isFile }.any { file ->
            val text = generateSequence { try { file.readText() } catch (e: java.io.IOException) { Thread.sleep(50); if (file.exists()) null else "" } }
            "pc-key" in (text.firstOrNull() ?: file.takeIf { it.exists() }?.readText().orEmpty())
        })
        pc.until { it.hosting == 0 }
        Unit
    }

    @Test fun `brings back files made on the other device`() = runBlocking {
        val (phone, pc) = pair()
        // So the only way for it to come is with the reply.
        pc.swarm.syncChats(pc.swarm.state.value.settings.devices.single().id, false)
        val args = kotlinx.serialization.json.JsonPrimitive("{\"file_name\":\"note.docx\",\"markdown\":\"# Milk\"}")
        model.enqueue(MockResponse(body = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c\",\"function\":{\"name\":\"make_document\",\"arguments\":$args}}]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n"))
        model.enqueue(sse("done"))
        phone.swarm.send("Make it")
        val file = phone.settled().files.single()
        assertEquals("note.docx" to AttachmentKind.FILE, file.name to file.kind)
        phone.until { it.arrived > 0 }
        assertEquals("# Milk", documentText(file.name, phone.swarm.file(file.id)!!, null))
        // The next question about it sends the file along, or finds it's there.
        model.takeRequest(); model.takeRequest()
        model.enqueue(sse("ok"))
        phone.swarm.send("Thanks")
        assertEquals("ok", phone.settled().text)
    }

    @Test fun `carries on when the line drops or the phone closes`() = runBlocking {
        val (phone, pc) = pair()
        // Closing can take over two seconds, and it has to outlast that.
        model.enqueue(slow("start", lines = 1_600))
        phone.swarm.send("Hi")
        phone.until { it.open?.path()?.last()?.text == "start" }
        val chat = phone.swarm.state.value.openId!!
        phone.quit()
        assertEquals(1, pc.swarm.state.value.hosting)

        val again = Node("phone2", phone.dir, phone.secrets)
        val back = again.until { it.chats.getValue(chat).path().last().state != MessageState.STREAMING }.chats.getValue(chat).path().last()
        assertEquals("start end" to MessageState.DONE, back.text to back.state)
        assertNull(back.notice)
    }

    @Test fun `stops the other device too`() = runBlocking {
        val (phone, pc) = pair()
        model.enqueue(slow("start"))
        phone.swarm.send("Hi")
        phone.until { it.open?.path()?.last()?.text == "start" }
        phone.swarm.stop()
        assertEquals(MessageState.STOPPED, phone.settled().state)
        withTimeout(3_000) { pc.until { it.hosting == 0 } }
        Unit
    }

    @Test fun `a correction ends the reply on the other device first`() = runBlocking {
        val (phone, pc) = pair()
        model.enqueue(slow("start"))
        model.enqueue(sse("better"))
        phone.swarm.send("Hi")
        phone.until { it.open?.path()?.last()?.text == "start" }
        assertTrue(phone.swarm.send("Shorter"))
        assertEquals("better", phone.settled().text)
        val path = phone.swarm.state.value.open!!.path()
        assertEquals(listOf("Hi", "start", "Shorter", "better"), path.map { it.text })
        assertTrue(path[2].refines && phone.swarm.state.value.settings.unsentStops.isEmpty())
        withTimeout(3_000) { pc.until { it.hosting == 0 } }
        Unit
    }

    @Test fun `stops work when a folder is taken away or the PC closes`() = runBlocking {
        val (phone, pc) = pair()
        val work = folder.newFolder("work")
        pc.swarm.shareFolder(work.path, true)
        phone.swarm.refreshDevices()
        phone.until { work.path in it.settings.devices.single().folders }
        phone.swarm.workIn(work.path)
        model.enqueue(slow("start"))
        phone.swarm.send("Hi")
        phone.until { it.open?.path()?.last()?.text == "start" }
        pc.swarm.shareFolder(work.path, false)
        assertEquals(MessageState.STOPPED, phone.settled().state)

        phone.swarm.open(null)
        model.enqueue(slow("again"))
        phone.swarm.send("Hi")
        phone.until { it.open?.path()?.last()?.text == "again" }
        // What arrived is on the phone's disk before the end.
        withTimeout(10_000) { while (phone.dir.resolve("chats").walk().none { it.isFile && runCatching { "again" in it.readText() }.getOrDefault(false) }) delay(50) }
        val busy = pc.scope
        pc.swarm.close()
        assertEquals(0, pc.swarm.state.value.hosting)
        busy.cancel()
    }

    @Test fun `tells a device to stop once it can be reached again`() = runBlocking {
        val (phone, pc) = pair()
        model.enqueue(MockResponse.Builder().body("data: {\"choices\":[{\"delta\":{\"content\":\"start\"}}]}\n\n" + ": wait\n\n".repeat(32000)).throttleBody(512, 500, TimeUnit.MILLISECONDS).build())
        phone.swarm.send("Hi")
        phone.until { it.open?.path()?.last()?.text == "start" }
        phone.swarm.stop()
        // Closed straight away, so it may not have got through.
        phone.quit()
        val again = Node("phone2", phone.dir, phone.secrets)
        again.swarm.refreshDevices()
        pc.until { it.hosting == 0 }
        again.until { it.settings.unsentStops.isEmpty() }
        Unit
    }

    @Test fun `leaves saved keys alone when they can't be read`() = runBlocking {
        val (phone, _) = pair()
        phone.quit()
        val locked = object : SecretStore {
            var wrote = false
            override fun read(): String = error("locked")
            override fun write(text: String) { wrote = true }
        }
        val again = Node("phone2", phone.dir, locked)
        again.swarm.refreshDevices()
        delay(500)
        assertFalse(locked.wrote)
    }

    @Test fun `only lets in devices with a fresh code`() = runBlocking {
        val (_, pc) = pair()
        val used = code(pc)
        val first = Node("tablet")
        first.swarm.offered(used); first.swarm.acceptInvitation()
        first.until { it.settings.devices.isNotEmpty() }

        val stranger = Node("stranger")
        stranger.swarm.offered(used); stranger.swarm.acceptInvitation()
        assertTrue(stranger.until { it.alert != null }.alert!!.contains("expired"))
        assertEquals(2, pc.swarm.state.value.settings.devices.size)
        assertFalse(stranger.swarm.offered("swarm://link?t=nope"))

        // Unlinked, it's a stranger again.
        val tablet = pc.swarm.state.value.settings.devices.first { it.name == "tablet" }
        pc.swarm.unlink(tablet.id)
        delay(200)
        first.swarm.pickModel(ModelRef("p", "m1", first.swarm.state.value.settings.devices.single().id))
        first.swarm.send("Hi ".repeat(3_000_000))
        assertTrue(first.settled().notice!!, first.settled().notice!!.contains("Link them again"))
        assertEquals(1, model.requestCount)
        assertNotNull(qrCode(used))
    }

    /** Both have the same chats, once each is told which device "here" means. */
    private suspend fun same(a: Node, b: Node, test: (Map<String, Conversation>) -> Boolean = { true }) = withTimeout(20_000) {
        val (one, two) = listOf(a to b, b to a).map { (here, there) -> there.until { it.settings.devices.isNotEmpty() }.settings.devices.single { it.name == here.name }.id }
        while (true) {
            val x = a.swarm.state.value.chats.mapValues { ChatSync.run { it.value.shared(one) } }
            val y = b.swarm.state.value.chats.mapValues { ChatSync.run { it.value.shared(two) } }
            if (x == y && test(x)) break
            delay(50)
        }
    }

    @Test fun `keeps chats the same on both`() = runBlocking {
        val (phone, pc) = pair()
        val picture = byteArrayOf(0x89.toByte()) + "PNG\r\n\u001a\n".encodeToByteArray()
        model.enqueue(sse("hello"))
        phone.swarm.send("Hi", listOf(phone.swarm.attach("x.png", null, picture)))
        phone.settled()
        same(phone, pc) { it.size == 1 }
        val id = phone.swarm.state.value.openId!!
        val there = pc.swarm.state.value.chats.getValue(id)
        assertEquals("hello", there.path().last().text)
        // The PC's own model, seen from the PC.
        assertNull(there.path().last().model!!.device)
        assertTrue(picture.contentEquals(pc.swarm.file(there.path().first().attachments.single().id)))

        // Carried on from the PC, and renamed on the phone.
        pc.swarm.open(id)
        model.enqueue(sse("again"))
        assertTrue(pc.swarm.send("More"))
        pc.settled()
        same(phone, pc) { it.getValue(id).messages.size == 4 }
        assertEquals("again", phone.settled().text)
        phone.swarm.rename(id, "Renamed")
        same(phone, pc) { it.getValue(id).title == "Renamed" }

        pc.swarm.delete(id)
        same(phone, pc) { it.isEmpty() }
        assertNull(phone.swarm.state.value.openId)
        withTimeout(5_000) { while (phone.dir.resolve("chats").list()!!.isNotEmpty()) delay(50) }
    }

    @Test fun `stays on one device only while it's told to`() = runBlocking {
        val (phone, pc) = pair()
        val there = phone.swarm.state.value.settings.devices.single().id
        // The same service on both, each with a key of its own to tell them apart.
        for (node in listOf(phone, pc)) {
            model.enqueue(MockResponse(body = """{"data":[{"id":"m1"}]}"""))
            node.swarm.saveProvider(Provider(id = "p", name = "Ollama", baseUrl = model.url("/v1").toString()), "${node.name}-key")
            model.takeRequest()
        }
        pc.swarm.refreshDevices()
        pc.until { it.settings.devices.single().offers.isNotEmpty() }
        phone.swarm.pickModel(ModelRef("p", "m1", there))
        phone.swarm.runOn(there)
        suspend fun asked(node: Node, text: String): String { model.enqueue(sse("ok")); assertTrue(node.swarm.send(text)); assertEquals("ok", node.settled().text); return model.takeRequest().headers["Authorization"]!! }
        assertEquals("Bearer pc-key", asked(phone, "One"))
        val id = phone.swarm.state.value.openId!!
        same(phone, pc) { it[id]?.runsOn == there }
        pc.swarm.open(id)
        assertEquals(HERE, pc.swarm.state.value.tied)
        assertEquals("Bearer pc-key", asked(pc, "Two"))
        // The other way round, chosen on the PC.
        pc.swarm.runOn(pc.swarm.state.value.settings.devices.single().id)
        assertEquals("Bearer phone-key", asked(pc, "Three"))
        same(phone, pc) { it.getValue(id).messages.size == 6 }
        assertEquals(HERE, phone.swarm.state.value.tied)
        phone.swarm.runOn(null)
        same(phone, pc) { it.getValue(id).runsOn == null }
        assertNull(phone.swarm.state.value.tied)
        // Tied to one that goes away, it says so rather than running here.
        phone.swarm.runOn(there)
        phone.swarm.unlink(there)
        assertFalse(phone.swarm.send("Four"))
        assertTrue(phone.swarm.state.value.alert!!, "isn't linked" in phone.swarm.state.value.alert!!)
    }

    @Test fun `joins what changed while apart`() = runBlocking {
        val (phone, pc) = pair()
        model.enqueue(sse("one")); model.enqueue(sse("two"))
        phone.swarm.send("Keep"); phone.settled()
        val keep = phone.swarm.state.value.openId!!
        phone.swarm.open(null); phone.swarm.pickModel(phone.swarm.state.value.settings.model!!)
        phone.swarm.send("Lose"); phone.settled()
        val lose = phone.swarm.state.value.openId!!
        same(phone, pc) { it.size == 2 }
        phone.quit()

        pc.swarm.delete(lose)
        pc.swarm.open(keep)
        model.enqueue(sse("three"))
        pc.swarm.send("From the PC"); pc.settled()
        val away = Node("phone", phone.dir, phone.secrets)
        same(away, pc) { it.keys == setOf(keep) && it.getValue(keep).messages.size == 4 }

        // Added to on one while it's deleted on the other: it stays.
        pc.quit()
        model.enqueue(sse("mine"))
        away.swarm.delete(keep)
        val back = Node("pc", pc.dir, pc.secrets)
        back.swarm.syncChats(back.swarm.state.value.settings.devices.single().id, false)
        back.swarm.open(keep)
        back.swarm.send("Not yet"); back.settled()
        back.swarm.syncChats(back.swarm.state.value.settings.devices.single().id, true)
        same(away, back) { it.getValue(keep).messages.size == 6 }
    }

    @Test fun `keeps chats to itself when told to`() = runBlocking {
        val (phone, pc) = pair()
        pc.swarm.syncChats(pc.swarm.state.value.settings.devices.single().id, false)
        model.enqueue(sse("one"))
        phone.swarm.send("Hi"); phone.settled()
        delay(2_000)
        assertTrue(pc.swarm.state.value.chats.isEmpty())
        pc.swarm.syncChats(pc.swarm.state.value.settings.devices.single().id, true)
        same(phone, pc) { it.size == 1 }
    }

    @Test fun `works only in folders picked or shared here`() = runBlocking {
        val (phone, pc) = pair()
        model.enqueue(sse("one"))
        phone.swarm.send("Hi"); phone.settled()
        val id = phone.swarm.state.value.openId!!
        phone.swarm.workIn("/somewhere/private")
        same(phone, pc) { it[id]?.folder == "/somewhere/private" }
        pc.swarm.open(id)
        assertNull(pc.swarm.state.value.folder)
        pc.swarm.workIn("/picked")
        assertEquals("/picked", pc.swarm.state.value.folder)
        same(phone, pc) { it.getValue(id).folder == "/picked" }
        // Never shared with the phone, so it can't be used from there.
        assertNull(phone.swarm.state.value.folder)
    }

    @Test fun `shares projects, with their instructions and files`() = runBlocking {
        val (phone, pc) = pair()
        pc.swarm.setInstructions("Be brief.")
        val empty = Project(name = "Garden", instructions = "Plants only.")
        val project = empty.copy(files = listOf(pc.swarm.attachTo(empty, "beds.md", null, "Bed one: tomatoes".encodeToByteArray())))
        assertTrue(runCatching { pc.swarm.attachTo(project, "x.png", null, byteArrayOf(0x89.toByte()) + "PNG\r\n\u001a\n".encodeToByteArray()) }.isFailure)
        pc.swarm.saveProject(project)
        phone.until { it.projects.singleOrNull()?.name == "Garden" }

        // The phone's chat, worked on by the PC, with the project's file.
        phone.swarm.openProject(project.id)
        model.enqueue(sse("one"))
        phone.swarm.send("What's in bed one?")
        assertEquals("one", phone.settled().text)
        val sent = model.takeRequest().body!!.utf8()
        assertTrue(sent, "Plants only." in sent && "Bed one: tomatoes" in sent)
        // The general instructions are each device's own.
        assertFalse("Be brief." in sent)
        same(phone, pc) { it.size == 1 }
        pc.swarm.openProject(project.id)
        assertEquals(1, pc.swarm.state.value.list.size)

        phone.swarm.deleteProject(project.id)
        pc.until { it.projects.isEmpty() }
        assertNull(pc.swarm.state.value.project)
        assertEquals(1, pc.swarm.state.value.list.size)
    }

    @Test fun `shares a project's documents, also when the other device writes the reply`() = runBlocking {
        val (phone, pc) = pair()
        val project = Project(name = "Garden")
        phone.swarm.saveProject(project)
        phone.swarm.saveDoc(project.id, "beds.md", "Bed one: tomatoes\n", new = true)
        phone.until { s -> s.settings.devices.single().docs }
        fun uses(name: String, args: String) = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c\",\"function\":{\"name\":\"$name\",\"arguments\":${kotlinx.serialization.json.JsonPrimitive(args)}}}]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n")
        phone.swarm.openProject(project.id)
        model.enqueue(uses("update_project_doc", """{"name":"beds.md","old_text":"tomatoes","new_text":"beans"}"""))
        model.enqueue(uses("read_project_doc", """{"name":"beds.md"}"""))
        model.enqueue(uses("create_project_doc", """{"name":"soil.md","content":"Acidic"}"""))
        model.enqueue(sse("done"))
        phone.swarm.send("Beans it is")
        val reply = phone.settled()
        assertEquals("done", reply.text)
        // It reads what it just changed, though the PC isn't the one that keeps it.
        assertEquals(listOf("Updated beds.md.", "Bed one: beans\n", "Created soil.md."), reply.steps.flatMap { it.calls }.map { it.result })
        // The PC's last two updates can arrive as one. Then the reply is done a moment before the document is kept.
        val docs = phone.until { s -> s.project(project.id)!!.documents.size == 2 }.project(project.id)!!.documents
        assertEquals(listOf("beds.md", "soil.md"), docs.map { it.name })
        assertEquals(1, docs.first().past.size)
        pc.until { s -> s.project(project.id)?.documents == docs }
        withTimeout(15_000) { for (doc in docs) while (pc.swarm.file(doc.file) == null) delay(50) }
        assertEquals("Bed one: beans\n", pc.swarm.file(docs.first().file)!!.decodeToString())
    }

    @Test fun `coordinates from the phone, with all the work on the PC`() = runBlocking {
        val (phone, pc) = pair()
        val project = Project(name = "Garden")
        phone.swarm.saveProject(project)
        pc.until { it.projects.size == 1 }
        val asked = java.util.concurrent.atomic.AtomicInteger()
        val task = kotlinx.serialization.json.JsonPrimitive("{\"title\":\"Soil\",\"task\":\"Test the soil\"}")
        model.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse {
                asked.incrementAndGet()
                val last = ((parse(request.body!!.utf8()) as kotlinx.serialization.json.JsonObject)["messages"] as kotlinx.serialization.json.JsonArray).last().toString()
                return when {
                    "Begin" in last -> MockResponse(body = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c\",\"function\":{\"name\":\"start_thread\",\"arguments\":$task}}]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n")
                    "finished" in last -> sse("It is acidic")
                    "Started as" in last -> sse("Started")
                    else -> sse("Acidic")
                }
            }
        }
        phone.swarm.openCoordinator(project.id)
        assertTrue(phone.swarm.send("Begin"))
        phone.until { s -> s.coordinator(project.id)?.path()?.lastOrNull()?.text == "It is acidic" && !s.working }
        val thread = phone.swarm.state.value.threads(project.id).single()
        assertEquals("Soil" to phone.swarm.state.value.settings.devices.single().id, thread.title to thread.model?.device)
        // Both end up with both chats, and the PC doesn't start on any of it by itself.
        same(phone, pc) { it.size == 2 }
        assertEquals(ThreadState.DONE, pc.swarm.state.value.run { threadState(threads(project.id).single()) })
        assertEquals(4, asked.get())
        assertTrue(pc.swarm.state.value.settings.run { mail.isEmpty() && awaited.isEmpty() })
    }

    @Test fun `shares memory, kept by the device with the chat`() = runBlocking {
        val (phone, pc) = pair()
        phone.swarm.saveNote("Prefers metric")
        pc.until { it.notes.singleOrNull()?.text == "Prefers metric" }
        phone.swarm.syncChats(phone.swarm.state.value.settings.devices.single().id, false)
        val args = kotlinx.serialization.json.JsonPrimitive("{\"text\":\"Has a dog\"}")
        model.enqueue(MockResponse(body = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c\",\"function\":{\"name\":\"remember\",\"arguments\":$args}}]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n"))
        model.enqueue(sse("ok"))
        phone.swarm.send("I got a dog")
        assertEquals("ok", phone.settled().text)
        assertTrue("Prefers metric" in model.takeRequest().body!!.utf8())
        assertEquals(listOf("Prefers metric", "Has a dog"), phone.swarm.state.value.notes.map { it.text })
        // The PC wrote the reply, but wasn't told to share.
        assertEquals(1, pc.swarm.state.value.notes.size)
        phone.swarm.syncChats(phone.swarm.state.value.settings.devices.single().id, true)
        pc.until { it.notes.size == 2 }
        pc.swarm.deleteNotes(pc.swarm.state.value.notes.map { it.id })
        phone.until { it.notes.isEmpty() }
        Unit
    }

    private fun calls(vararg tools: Pair<String, String>) = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[" + tools.withIndex().joinToString(",") { (i, tool) ->
        "{\"index\":$i,\"id\":\"c$i\",\"function\":{\"name\":\"${tool.first}\",\"arguments\":${kotlinx.serialization.json.JsonPrimitive(tool.second)}}}"
    } + "]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n")

    private suspend fun Node.link(name: String, dir: File, readOnly: Boolean = false) = swarm.holdFolder(name, HeldFolder(FolderKind.DEVICE, dir.path, readOnly), dir.path)

    @Test fun `a project's folders are used wherever they are`() = runBlocking {
        val (phone, pc) = pair()
        // Linked to the phone only, so the PC has to go through that.
        val laptop = Node("laptop")
        assertTrue(phone.swarm.offered(code(laptop)))
        phone.swarm.acceptInvitation()
        laptop.until { it.settings.devices.singleOrNull()?.name == "phone" }
        phone.until { it.settings.devices.size == 2 }

        val work = folder.newFolder("work").also { File(it, "plan.md").writeText("dig on Monday") }
        val photos = folder.newFolder("photos").also { File(it, "list.txt").writeText("dig photo") }
        val taxes = folder.newFolder("taxes").also { File(it, "2026.txt").writeText("dig receipts") }
        val project = Project(name = "Garden").linking(phone.link("Photos", photos))
        phone.swarm.saveProject(project)
        listOf(pc to (work to "Work"), laptop to (taxes to "Taxes")).forEach { (node, which) ->
            val before = node.until { s -> s.projects.isNotEmpty() }.projects.single()
            node.swarm.saveProject(before.linking(node.link(which.second, which.first, readOnly = node == laptop)), before)
        }
        val links = phone.until { it.projects.single().links.size == 3 }.projects.single().links.associateBy { it.name }
        assertEquals(listOf("pc"), links["Work"]!!.on.values.toList())
        assertFalse("A path to a folder isn't enough to open it elsewhere", links["Work"]!!.id in phone.swarm.state.value.settings.held)

        phone.swarm.openProject(project.id)
        model.enqueue(calls("search_files" to """{"text":"dig"}""", "write_file" to """{"path":"Photos/new/a.txt","content":"hi"}""", "write_file" to """{"path":"Taxes/a.txt","content":"hi"}"""))
        model.enqueue(sse("done"))
        assertTrue(phone.swarm.send("Look"))
        for (at in 1..2) {
            val asked = phone.until { it.open!!.path().last().steps.firstOrNull()?.calls?.get(at)?.asking == true }.open!!.path().last()
            assertFalse(File(photos, "new/a.txt").exists() && at == 1)
            assertTrue("on ${if (at == 1) "phone" else "laptop"}" in asked.steps[0].calls[at].about!!)
            phone.swarm.answer(asked, 0, at, Answer.ALWAYS)
        }
        val done = phone.settled()
        assertEquals(done.notice, MessageState.DONE, done.state)
        val results = done.steps.single().calls.map { it.result!! }
        assertEquals(setOf("Photos/list.txt:1: dig photo", "Taxes/2026.txt:1: dig receipts", "Work/plan.md:1: dig on Monday"), results[0].lines().toSet())
        assertEquals("Created Photos/new/a.txt.", results[1])
        assertEquals("hi", File(photos, "new/a.txt").readText())
        assertTrue(results[2], "reading only" in results[2])
        assertFalse(File(taxes, "a.txt").exists())
        assertTrue("Taxes/: ${taxes.path.replace("\\", "\\\\")} on laptop (read only)" in model.takeRequest().body!!.utf8())
        model.takeRequest()

        // Not without the PC's say, neither its own folder nor another device's through it.
        val me = pc.swarm.state.value.settings.devices.single().id
        pc.swarm.allowFolders(me, false)
        assertTrue(phone.swarm.send("Once more"))
        assertTrue(phone.settled().notice!!.contains("doesn't let this one use its folders"))
        // Nor by having the PC look for itself. It can be resumed there.
        val now = phone.swarm.state.value.projects.single()
        val on = pc.swarm.state.value.settings.held.keys.let { held -> now.links.first { it.id in held }.on.keys.single() }
        phone.swarm.saveWatch(now.id, Watch(title = "Look", task = "Read it", plan = Plan("2030-01-01T08:00", Repeat.DAILY), zone = "Australia/Brisbane", on = on))
        pc.until { s -> s.projects.single().watching.singleOrNull()?.paused == true }
        phone.until { s -> s.projects.single().watching.singleOrNull()?.paused == true }
        // A new code doesn't undo what was chosen.
        assertTrue(phone.swarm.offered(code(pc)))
        phone.swarm.acceptInvitation()
        pc.until { it.code == null }
        assertFalse(pc.swarm.state.value.settings.devices.single().folderAccess)
        pc.swarm.allowFolders(me, true)

        // One that's away is said to be, and doesn't hide the others.
        laptop.quit()
        model.enqueue(calls("search_files" to """{"text":"dig"}"""))
        model.enqueue(sse("done"))
        assertTrue(phone.swarm.send("Again"))
        val again = phone.settled().steps.single().calls.single().result!!
        assertTrue(again, "Work/plan.md" in again && "Taxes couldn't be searched" in again && "isn't answering" in again)

        // Taken out of the project, it can't be reached, though the PC still knows the way.
        val before = phone.swarm.state.value.projects.single()
        phone.swarm.saveProject(before.unlinking(links["Work"]!!.id), before)
        pc.until { it.projects.single().links.size == 2 }
        assertTrue(links["Work"]!!.id in pc.swarm.state.value.settings.held)
        model.enqueue(calls("read_file" to """{"path":"Work/plan.md"}"""))
        model.enqueue(sse("done"))
        assertTrue(phone.swarm.send("Read it"))
        assertTrue("doesn't start with a linked folder" in phone.settled().steps.single().calls.single().result!!)
        pc.swarm.dropLooseFolders()
        assertTrue(pc.swarm.state.value.settings.held.isEmpty())
    }
}
