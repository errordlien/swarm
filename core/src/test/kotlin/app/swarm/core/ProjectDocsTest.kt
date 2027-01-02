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
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue

class ProjectDocsTest {
    @get:Rule val folder = TemporaryFolder()
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private class Memory : SecretStore { @Volatile var text: String? = null; override fun read() = text; override fun write(text: String) { this.text = text } }
    private val secrets = Memory()
    private lateinit var swarm: SwarmController
    private val project = Project(name = "Garden")
    /** What the model says next, one for each time it's asked. */
    private val answers = ConcurrentLinkedQueue<MockResponse>()
    private val asked = ConcurrentLinkedQueue<JsonObject>()

    private fun says(text: String) = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"content\":${JsonPrimitive(text)}},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
    private fun uses(vararg calls: Pair<String, JsonObject>) = MockResponse(
        body = calls.mapIndexed { i, (name, args) -> "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":$i,\"id\":\"c$i\",\"function\":{\"name\":\"$name\",\"arguments\":${JsonPrimitive(args.toString())}}}]}}]}\n\n" }.joinToString("") +
            "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n",
    )
    private fun args(vararg all: Pair<String, String>) = buildJsonObject { all.forEach { (name, value) -> put(name, value) } }
    private suspend fun until(test: (SwarmState) -> Boolean) = withTimeout(15_000) { swarm.state.first(test) }
    private fun now() = swarm.state.value.project(project.id)!!
    private suspend fun textOf(name: String) = now().document(name)?.let { swarm.file(it.file)!!.decodeToString() }
    private suspend fun ask(text: String, vararg with: MockResponse): Message {
        answers += with
        assertTrue(swarm.send(text))
        return until { s -> s.open?.busy == false }.open!!.path().last()
    }
    private fun Message.calls() = steps.flatMap { it.calls }
    private fun system() = ((asked.last()["messages"] as JsonArray).first() as JsonObject).text("content").orEmpty()
    private fun tools() = (asked.last()["tools"] as? JsonArray).orEmpty().mapNotNull { ((it as JsonObject)["function"] as JsonObject).text("name") }.toSet()

    @Before fun begin() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.url.encodedPath.endsWith("/models")) return MockResponse(body = """{"data":[{"id":"m1"}]}""")
                asked += parse(request.body!!.utf8()) as JsonObject
                return answers.poll() ?: says("ok")
            }
        }
        server.start()
        swarm = SwarmController(ChatStore(folder.root), secrets, scope)
        until { it.loaded }
        swarm.saveProvider(Provider(id = "p", name = "Home", baseUrl = server.url("/v1").toString()), "secret")
        swarm.pickModel(ModelRef("p", "m1"))
        swarm.saveProject(project)
        swarm.openProject(project.id)
    }

    @After fun end() { scope.cancel(); server.close() }

    @Test fun `keeps documents while it chats`() = runBlocking {
        val first = ask(
            "We went with clay pots",
            uses("create_project_doc" to args("name" to "Decisions", "content" to "# Decisions\n\n- Clay pots\n"), "update_project_doc" to args("name" to "decisions.md", "old_text" to "- Clay pots", "new_text" to "- Clay pots, as they breathe")),
            says("Noted in Decisions.md."),
        )
        assertEquals(listOf(CallState.DONE, CallState.DONE), first.calls().map { it.state })
        assertEquals("# Decisions\n\n- Clay pots, as they breathe\n", textOf("decisions.md"))
        // One reply is one change, however many goes it took.
        assertEquals(emptyList<DocVersion>(), now().documents.single().past)
        assertEquals("Decisions.md", now().documents.single().name)
        assertTrue("Keep them up to date without being asked" in system())
        assertTrue(DOC_TOOLS.all { it in tools() })

        val second = ask(
            "Make that plastic",
            uses("update_project_doc" to args("name" to "Decisions.md", "content" to "# Decisions\n\n- Plastic\n")),
            uses("read_project_doc" to args("name" to "decisions")),
            uses("update_project_doc" to args("name" to "Decisions.md", "content" to "# Decisions\n\n- Plastic\n")),
            uses("create_project_doc" to args("name" to "DECISIONS.md", "content" to "x"), "update_project_doc" to args("name" to "other.md", "content" to "x"), "create_project_doc" to args("name" to "../../etc/passwd", "content" to "x"), "update_project_doc" to args("name" to "decisions.md", "old_text" to "nowhere", "new_text" to "x")),
            says("Done."),
        )
        // It has to read all of it before it replaces it.
        assertEquals(listOf(CallState.FAILED, CallState.DONE, CallState.DONE) + List(4) { CallState.FAILED }, second.calls().map { it.state })
        assertEquals("# Decisions\n\n- Plastic\n", textOf("decisions.md"))
        assertTrue("Decisions.md (1 KB" in system())
        val doc = now().documents.single()
        assertEquals(1, doc.past.size)
        swarm.restoreDoc(project.id, doc.name, doc.past.single())
        assertTrue("breathe" in textOf("decisions.md")!!)
        assertEquals(listOf(doc.file), now().documents.single().past.map { it.file })
    }

    @Test fun `a model without tools gets the documents themselves`() = runBlocking {
        swarm.saveDoc(project.id, "pots.md", "We went with clay pots. " + "More on pots. ".repeat(200), new = true)
        swarm.saveDoc(project.id, "fence.md", "The fence is 1.8 m of ironbark. " + "And so on. ".repeat(8_000), new = true)
        swarm.saveDoc(project.id, "shed.md", "Zinc roof. " + "Shed talk. ".repeat(8_000), new = true)
        val no = MockResponse(code = 400, body = """{"error":{"message":"registry.ollama.ai/library/m1 does not support tools"}}""")
        assertEquals("Clay.", ask("Which pots did we pick, and what about the fence?", no, says("Clay.")).text)
        val told = system()
        assertNull(asked.last()["tools"])
        assertTrue("went with clay pots" in told && "1.8 m of ironbark" in told && "characters left out" in told)
        // No room for that one, but it's named.
        assertTrue("Zinc" !in told && "shed.md" in told)
        // A server that doesn't say counts as 32k, and a quarter of that is for these.
        assertTrue("${tokensIn(told)}", tokensIn(told) in 6_000..9_000)
        assertFalse("update_project_doc" in told)
        // It's known now, and what the person changes still gets there.
        swarm.saveDoc(project.id, "pots.md", "Plastic after all.")
        ask("And now, which pots?")
        assertTrue("Plastic after all" in system())
    }

    @Test fun `doesn't save a text that Swarm shortened as though it were whole`() = runBlocking {
        val cut = shorten("line\n".repeat(10_000))
        val reply = ask(
            "Tidy that file up",
            uses("create_project_doc" to args("name" to "a.md", "content" to cut)),
            uses("create_project_doc" to args("name" to "b.md", "content" to "One\n\nIt said [3462 characters left out] there.")),
            uses("update_project_doc" to args("name" to "b.md", "old_text" to "One\n\n[12 characters left out]\n\n", "new_text" to "Two")),
            says("Done."),
        )
        assertEquals(listOf(CallState.FAILED, CallState.DONE, CallState.FAILED), reply.calls().map { it.state })
        assertTrue("would be lost" in reply.calls()[0].result!!)
        // Looking for the mark is fine, and this one just wasn't there.
        assertFalse("would be lost" in reply.calls()[2].result!!)
        assertEquals(listOf("b.md"), now().documents.map { it.name })
        // Lists inside, as for several files at once.
        assertEquals("[9 characters left out]", cutIn(buildJsonObject { put("files", JsonArray(listOf(args("path" to "x", "content" to "a\n\n[9 characters left out]\n\nb")))) }))
    }

    @Test fun `files are Markdown in the project's folder, and last`() = runBlocking {
        assertEquals("plan.md", swarm.saveDoc(project.id, "plan", "One", new = true))
        assertTrue(runCatching { swarm.saveDoc(project.id, "Plan.md", "Two", new = true) }.isFailure)
        swarm.saveDoc(project.id, "plan.md", "Two")
        val files = File(folder.root, "projects/${project.id}/docs").listFiles()!!.associate { it.name to it.readText() }
        assertEquals(mapOf("${digest("One")}.md" to "One", "${digest("Two")}.md" to "Two"), files)
        swarm.close()
        val again = SwarmController(ChatStore(folder.root), secrets, scope)
        swarm = again
        until { it.loaded }
        assertEquals("Two", textOf("plan.md"))
        swarm.deleteDoc(project.id, "plan.md")
        assertEquals(emptyList<ProjectDoc>(), now().documents)
    }

    @Test fun `takes files from the person's device`() = runBlocking {
        suspend fun up(name: String, text: String, taken: Set<String> = emptySet()) = swarm.uploadDoc(project.id, name, text.encodeToByteArray(), taken)
        suspend fun no(name: String, bytes: ByteArray, taken: Set<String> = emptySet()) = runCatching { swarm.uploadDoc(project.id, name, bytes, taken) }.exceptionOrNull() as ChatException
        assertEquals("Plan scope.md" to DocUpload.ADDED, up("Plan & scope.MD", "One\r\nTwo"))
        assertEquals("One\nTwo", textOf("plan scope.md"))
        // Uploading it again changes nothing, and a newer one keeps the old one behind it.
        assertEquals("Plan scope.md" to DocUpload.SAME, up("plan & scope.md", "One\nTwo"))
        assertEquals("Plan scope.md" to DocUpload.UPDATED, up("plan scope.md", "Three"))
        assertEquals(listOf(digest("One\nTwo")), now().document("plan scope.md")!!.past.map { it.file })
        assertEquals("notes.md" to DocUpload.ADDED, up("notes.txt", "Hi"))
        // Notepad's other ways of saving text.
        swarm.uploadDoc(project.id, "wide.txt", byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "Café".toByteArray(Charsets.UTF_16LE))
        assertEquals("Café", textOf("wide.md"))
        swarm.uploadDoc(project.id, "marked.md", "\uFEFF# Hi".encodeToByteArray())
        assertEquals("# Hi", textOf("marked.md"))
        // Two picked together can't both be it.
        assertTrue("same name" in no("Notes.md", "Other".encodeToByteArray(), setOf("notes.md")).message!!)
        assertEquals("Hi", textOf("notes.md"))
        for ((name, bytes) in listOf("a.pdf" to "x".encodeToByteArray(), "b.md" to byteArrayOf(1, 0, -1), "c.md" to "  ".encodeToByteArray(), "d.md" to ByteArray(200_001) { 'a'.code.toByte() }, "&.md" to "x".encodeToByteArray())) no(name, bytes)
        assertEquals(4, now().documents.size)
        assertEquals("x".repeat(80) + ".md", up("_" + "x".repeat(90) + ".md", "Long").first)
    }

    @Test fun `outside a project there are none`() = runBlocking {
        swarm.openProject(null)
        ask("Hello", says("Hi"))
        assertFalse(READ_DOC in tools())
        assertFalse("documentation" in system())
    }

    @Test fun `reads long ones in parts`() = runBlocking {
        val long = (1..6_000).joinToString("\n") { "Line $it" }
        swarm.saveDoc(project.id, "long.md", long, new = true)
        val reply = ask("Read it", uses("read_project_doc" to args("name" to "long.md")), uses("read_project_doc" to args("name" to "long.md", "from" to "24000")), uses("read_project_doc" to args("name" to "long.md", "from" to "48000")), says("Done"))
        val parts = reply.calls().map { it.result!!.substringBefore("\n\n[There's more.") }
        assertEquals(long, parts.joinToString(""))
    }

    private fun doc(text: String, at: Long, by: String = "", past: List<DocVersion> = emptyList()) = ProjectDoc("a.md", digest(text), 1, at, by, past)

    @Test fun `joins copies the same whichever way round, and loses nothing`() {
        val start = doc("start", 1)
        val a = doc("a", 5, past = listOf(start.version))
        val b = doc("b", 7, past = listOf(start.version))
        assertEquals(a.join(b), b.join(a))
        assertEquals(digest("b"), a.join(b).file)
        assertEquals(listOf(digest("a"), digest("start")), a.join(b).past.map { it.file })
        val p = Project("p", "P", docs = listOf(b))
        // A device that's yet to be updated leaves them out of its copy.
        assertEquals(listOf(b), p.join(Project("p", "P", namedAt = 9)).docs)
        // Deleted, it stays so, also for a device that was away. One made since has none of the old versions.
        val gone = Project("p", "P", docs = listOf(a)).withoutDoc("A.md", 8)
        assertEquals(emptyList<ProjectDoc>(), gone.join(p).documents)
        val again = gone.writing("a.md", digest("new"), 1, "", 9)
        assertEquals(emptyList<DocVersion>(), again.join(p).documents.single().past)
        assertEquals(again.join(p), p.join(again))
    }

    @Test fun `keeps ten earlier versions`() {
        val project = (1..20L).fold(Project("p", "P")) { p, i -> p.writing("a.md", digest("$i"), 1, "r$i", i) }
        assertEquals((19L downTo 10L).toList(), project.documents.single().past.map { it.at })
    }

    @Test fun `names can't lead elsewhere or say anything odd`() {
        assertEquals("architecture.md", ProjectDoc.nameFor(" docs/architecture.md "))
        assertEquals("How it works.md", ProjectDoc.nameFor("How  it works"))
        listOf("", "../x", "a/b", ".hidden", "a\nb", "x".repeat(90), "a\u202Eb").forEach { assertNull(it, ProjectDoc.nameFor(it)) }
    }

    @Test fun `encrypts, prunes and moves to new keys`() {
        fun keys() = HashMap<String, Memory>().let { all -> { name: String -> all.getOrPut(name) { Memory() } } }
        val old = keys()
        val dir = folder.newFolder()
        val store = ChatStore(dir, old)
        val id = store.addDoc("p", "The secret plan".encodeToByteArray())
        val spare = store.addDoc("p", "Older".encodeToByteArray())
        val file = File(dir, "projects/p/docs/$id.md")
        assertTrue(file.isFile)
        assertFalse("secret" in file.readText(Charsets.ISO_8859_1))
        assertEquals("The secret plan", ChatStore(dir, old).readFile(id)!!.decodeToString())
        store.pruneFiles(setOf(id))
        assertFalse(store.hasFile(spare))
        val new = keys()
        val to = folder.newFolder()
        ChatStore.copy(dir, to, old, new)
        assertEquals("The secret plan", ChatStore(to, new).readFile(id)!!.decodeToString())
        assertTrue(File(to, "projects/p/docs/$id.md").isFile)

        // Where others can get at the disk, the names don't say which files they are.
        val picture = store.addFile("a.png", "image/png", "A picture".encodeToByteArray(), AttachmentKind.IMAGE).id
        fun names(top: File) = top.walk().filter { it.isFile && (it.parentFile.name == "files" || it.parentFile.name == "docs") }.map { it.name }.toList()
        ChatStore(dir, old, hidesNames = true).run {
            assertEquals("The secret plan", readFile(id)!!.decodeToString())
            lockOld()
            assertEquals(2, names(dir).size)
            assertTrue(names(dir).none { id in it || picture in it })
            assertEquals("The secret plan", readFile(id)!!.decodeToString())
            assertTrue(putFile(picture, "A picture".encodeToByteArray()))
            addDoc("p", "The secret plan".encodeToByteArray())
            assertEquals(2, names(dir).size)
            pruneFiles(setOf(id, picture))
            assertEquals("A picture", readFile(picture)!!.decodeToString())
        }
        val newer = keys()
        val last = folder.newFolder()
        ChatStore.copy(dir, last, old, newer, hidesNames = true)
        assertTrue(names(last).size == 2 && names(last).none { it in names(dir) || id in it || picture in it })
        ChatStore(last, newer, hidesNames = true).run {
            assertEquals("The secret plan", readFile(id)!!.decodeToString())
            pruneFiles(setOf(picture))
            assertEquals(1, names(last).size)
            assertEquals("A picture", readFile(picture)!!.decodeToString())
        }
        store.pruneFiles(emptySet())
        ChatStore(dir, old, hidesNames = true).pruneFiles(emptySet())
        assertFalse(File(dir, "projects/p").exists())
    }
}
