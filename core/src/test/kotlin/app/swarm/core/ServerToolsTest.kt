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
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetAddress
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

class ServerToolsTest {
    @get:Rule val folder = TemporaryFolder()
    private val answers = ConcurrentHashMap<String, MockResponse>()
    private val asked = java.util.concurrent.LinkedBlockingQueue<RecordedRequest>()
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                asked += request
                return answers[request.url.encodedPath] ?: MockResponse(code = 404)
            }
        }
        start()
    }
    private var clock = 0L
    private val helper = Helper(server.url("/api").toString()) { it.header("Authorization", "Bearer mine") }
    private val tools = ServerTools(OkHttpClient(), { helper }, { clock })

    @After fun stop() = server.close()

    private fun info(sandbox: Int, search: Int) = MockResponse(body = """{"name":"honeycomb","sandbox":$sandbox,"search":$search}""")
    private fun args(vararg all: Pair<String, Any>) = JsonObject(all.associate { (k, v) -> k to if (v is List<*>) JsonArray(v.map { JsonPrimitive("$it") }) else JsonPrimitive("$v") })
    private fun last() = generateSequence { asked.poll() }.last()

    @Test fun `knows what the server offers, and looks again later`() = runBlocking {
        answers["/api/info"] = info(1, 0)
        assertEquals(Offers(code = true), tools.offers())
        answers["/api/info"] = info(1, 1)
        assertEquals(Offers(code = true), tools.offers())
        clock = 600_001
        assertEquals(Offers(true, true), tools.offers())
        answers["/api/info"] = MockResponse(body = "<html>")
        assertEquals(Offers(), tools.offers(fresh = true))
        assertEquals(null, asked.first().headers["Authorization"])
    }

    @Test fun `runs code on the chat's files`() = runBlocking {
        val data = ByteArray(100_000) { it.toByte() }
        val files = ChatFiles(listOf(Attachment("1", "a \"b\".csv", "text/csv", 1, AttachmentKind.TEXT))) { data }
        val tool = tools.codeTool(files)
        val out = Base64.getEncoder().encodeToString(byteArrayOf(1, 2))
        answers["/api/sandbox/run"] = MockResponse(body = """   {"exitCode":0,"timedOut":false,"output":"7\n","files":[{"name":"../x/chart-1.png","data":"$out"},{"name":"Makefile","data":"$out"},{"name":"bad","data":"%%"}],"leftOut":["huge.bin"]}""")
        val result = tool.run(args("code" to "1\n", "language" to "py", "files" to listOf("a \"b\".csv"), "seconds" to 900))
        assertFalse(result.failed)
        assertEquals(listOf("chart-1.png", "Makefile"), result.files.map { it.name })
        assertTrue(result.text, "7" in result.text && "huge.bin" in result.text)
        val sent = last()
        assertEquals("Bearer mine", sent.headers["Authorization"])
        val job = parse(sent.body!!.utf8()) as JsonObject
        assertEquals("python" to "300", job.text("language") to job.text("seconds"))
        val file = job.list("files").single() as JsonObject
        assertEquals("a \"b\".csv", file.text("name"))
        assertArrayEquals(data, Base64.getDecoder().decode(file.text("data")))

        assertTrue(tool.run(args("code" to "1", "files" to listOf("nope.csv"))).text.contains("a \"b\".csv"))
        answers["/api/sandbox/run"] = MockResponse(body = """ {"errcode":"M_UNKNOWN","error":"it broke"}""")
        assertTrue(runCatching { tool.run(args("code" to "1")) }.exceptionOrNull()!!.message!!.contains("it broke"))
        answers["/api/sandbox/run"] = MockResponse(body = """{"exitCode":1,"timedOut":true,"output":"","files":null}""")
        assertTrue(tool.run(args("code" to "1")).let { it.failed && "60 seconds" in it.text })
    }

    @Test fun `pages a search found are read without asking, and never ones at home`() = runBlocking {
        val found = FoundPages()
        answers["/api/search"] = MockResponse(body = """{"results":[
            {"title":"A","url":"https://example.org/a?x=1#top","text":"about a","date":"2026-12-01"},
            {"title":"B","url":"http://192.168.1.1/reboot","text":""},{"title":"C","url":"http://localhost/x"},{"title":"D","url":"nonsense"}],"answers":["42"],"silent":[]}""")
        val result = tools.searchTool(found).run(args("query" to "a & b", "since" to "week", "news" to true))
        assertTrue(result.text, result.text.startsWith("Answer from a search engine: 42\n\n1. A\nhttps://example.org/a?x=1#top\n2026-12-01\nabout a"))
        val sent = last().url
        assertEquals("a & b", sent.queryParameter("q"))
        assertEquals(null to "true", sent.queryParameter("since") to sent.queryParameter("news"))

        val read = webPageTool(OkHttpClient(), found)
        assertTrue(read.known(args("url" to "https://example.org/a?x=1")))
        listOf("http://192.168.1.1/reboot", "http://localhost/x").forEach { assertFalse(it, read.known(args("url" to it))); assertNotNull(it, read.doubt!!(args("url" to it), false)) }
        assertFalse(read.known(args("url" to "https://example.org/a?x=2")))

        answers["/api/search"] = MockResponse(body = """{"results":[],"silent":["brave: too many requests"]}""")
        assertTrue(tools.searchTool(found).run(args("query" to "x")).let { it.failed && "brave" in it.text })
    }

    @Test fun `tells home addresses from public ones`() {
        fun home(address: String) = PublicOnly.isHome(InetAddress.getByName(address))
        listOf("127.0.0.1", "10.0.0.1", "192.168.1.1", "172.16.0.1", "169.254.169.254", "100.64.0.1", "0.0.0.0", "::1", "fd00::1", "fe80::1", "::ffff:192.168.1.1").forEach { assertTrue(it, home(it)) }
        listOf("1.1.1.1", "100.128.0.1", "2606:4700::1111").forEach { assertFalse(it, home(it)) }
        assertTrue(runCatching { PublicOnly.lookup("localhost") }.exceptionOrNull() is ChatException)
        assertFalse("http://1.1.1.1/".toHttpUrl().let { FoundPages().apply { add(it) }.contains(it) })
    }

    @Test fun `offers them to models, and research says how`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val secrets = object : SecretStore { override fun read(): String? = null; override fun write(text: String) = Unit }
        answers["/api/info"] = info(1, 1)
        answers["/v1/models"] = MockResponse(body = """{"data":[{"id":"m"}]}""")
        answers["/v1/chat/completions"] = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
        val swarm = SwarmController(ChatStore(folder.root), secrets, scope, helper = { helper })
        suspend fun until(test: (SwarmState) -> Boolean) = withTimeout(10_000) { swarm.state.first(test) }
        try {
            until { it.loaded && it.offers.search }
            swarm.saveProvider(Provider(name = "Home", baseUrl = server.url("/v1").toString()), null)
            assertTrue(swarm.state.value.searches)
            assertTrue(swarm.send("What's new?", research = true))
            until { it.open != null && !it.replying }
            val sent = last().body!!.utf8()
            assertTrue(sent, listOf("\"ask_web\"", "\"run_code\"", "asked for research", "Today is 20").all { it in sent })

            swarm.useServerTools(false)
            assertFalse(swarm.state.value.searches)
            assertTrue(swarm.send("And now?"))
            until { it.open!!.path().size == 4 && !it.replying }
            val plain = last().body!!.utf8()
            assertFalse(plain, listOf("Search the web", "has a separate reader search", "\"run_code\"", "asked for research").any { it in plain })
        } finally {
            scope.cancel()
        }
    }

    @Test fun `code reaches only the sites the person agreed to`() = runBlocking {
        val files = ChatFiles(emptyList()) { null }
        val closed = tools.codeTool(files)
        assertFalse(closed.asks || "sites" in closed.schema.toString() || "powershell" in closed.schema.toString())
        assertTrue(closed.run(args("code" to "x", "language" to "bash", "sites" to listOf("terraform"))).failed)
        answers["/api/info"] = MockResponse(body = """{"name":"honeycomb","sandbox":1,"office":1,"powershell":1,"internet":1}""")
        val offers = tools.offers(fresh = true)
        val tool = tools.codeTool(files, null, offers)
        assertTrue(tool.asks && "powershell" in tool.schema.toString() && "300 with sites" in tool.schema.toString())
        val plain = args("code" to "x", "language" to "pwsh")
        assertTrue(tool.known(plain) && tool.about(plain) == null)
        // Lists written as text, as some models do.
        for (typed in listOf("[\"terraform\"]", "terraform", "registry.terraform.io, releases.hashicorp.com")) assertEquals(listOf("registry.terraform.io", "releases.hashicorp.com"), Sites.of(args("sites" to typed)))
        val online = args("code" to "x", "language" to "pwsh", "sites" to listOf("terraform", "https://Management.Azure.com/", "registry.terraform.io"))
        assertFalse(tool.known(online))
        assertEquals("management.azure.com registry.terraform.io releases.hashicorp.com", tool.covers(online))
        assertTrue(tool.about(online)!!, "management.azure.com, registry.terraform.io, releases.hashicorp.com." in tool.about(online)!!)
        answers["/api/sandbox/run"] = MockResponse(body = """{"exitCode":0,"output":"ok","files":[],"refused":["evil.example\u202e"]}""")
        val result = tool.run(online)
        assertTrue(result.text, "wasn't allowed: evil.example⟨U+202E⟩" in result.text)
        val job = parse(last().body!!.utf8()) as JsonObject
        assertEquals(listOf("powershell", "300"), listOf(job.text("language"), job.text("seconds")))
        assertEquals("[\"management.azure.com\",\"registry.terraform.io\",\"releases.hashicorp.com\"]", job["sites"].toString())
        // Nobody is asked about something that can't be.
        for (bad in listOf("*", "*.example.com", "192.168.1.1", "nas", "https://a.example/x", "a.example:22", "a.example b.example")) {
            val odd = args("code" to "x", "language" to "bash", "sites" to listOf(bad))
            assertTrue(bad, tool.known(odd) && tool.about(odd) == null && tool.run(odd).failed)
        }
        assertTrue(asked.none { it.url.encodedPath.endsWith("/run") })
    }

    @Test fun `code runs on Windows only when asked to and where there is one`() = runBlocking {
        val files = ChatFiles(emptyList()) { null }
        val job = args("code" to "Get-ADUser", "language" to "powershell", "system" to "windows", "seconds" to "800")
        answers["/api/info"] = MockResponse(body = """{"name":"honeycomb","sandbox":1,"office":1,"powershell":1,"internet":1}""")
        val linux = tools.codeTool(files, null, tools.offers(fresh = true))
        assertTrue("\"system\"" !in linux.schema.toString() && "can't be tried here" in linux.description && linux.run(job).failed)
        answers["/api/info"] = MockResponse(body = """{"name":"honeycomb","sandbox":1,"office":1,"powershell":1,"windows":1}""")
        val both = tools.codeTool(files, null, tools.offers(fresh = true))
        assertTrue("\"system\"" in both.schema.toString() && "ActiveDirectory" in both.description && "can't be tried here" !in both.description)
        assertTrue(both.run(args("code" to "1", "language" to "python", "system" to "windows")).failed)
        assertTrue(both.run(args("code" to "1", "language" to "powershell", "system" to "Windows Server")).failed)
        answers["/api/sandbox/run"] = MockResponse(body = """{"exitCode":0,"output":"ok","files":[]}""")
        assertFalse(both.run(job).failed)
        val sent = parse(last().body!!.utf8()) as JsonObject
        assertEquals(listOf("windows", "800"), listOf(sent.text("system"), sent.text("seconds")))
        assertFalse(both.run(args("code" to "1", "language" to "powershell")).failed)
        assertFalse("system" in parse(last().body!!.utf8()) as JsonObject)
        // With a test domain too, or not.
        val onDomain = args("code" to "Get-ADUser noah.taylor", "language" to "powershell", "system" to "windows-domain")
        assertTrue("windows-domain" !in both.schema.toString() && "no domain" in both.description && both.run(onDomain).failed)
        answers["/api/info"] = MockResponse(body = """{"name":"honeycomb","sandbox":1,"office":1,"powershell":1,"windows":1,"windowsDomain":1}""")
        val domain = tools.codeTool(files, null, tools.offers(fresh = true))
        assertTrue("windows-domain" in domain.schema.toString() && "hive.test" in domain.description)
        assertFalse(domain.run(onDomain).failed)
        assertEquals("windows-domain", (parse(last().body!!.utf8()) as JsonObject).text("system"))
        // Files and pictures by the paths they have there.
        val named = ChatFiles(listOf(Attachment("1", "input.csv", "text/csv", 1, AttachmentKind.TEXT))) { byteArrayOf(1) }
        val shared = tools.codeTool(named, Workshop("0123456789abcdef", null, HashMap()), tools.offers())
        assertFalse(shared.run(parse("""{"code":"1","language":"powershell","system":"windows","files":["C:\\work\\input.csv"],"look":["c:/work/outputs\\a.png"]}""") as JsonObject).failed)
        last().body!!.utf8().let { assertTrue("\"input.csv\"" in it && "\"outputs/a.png\"" in it) }
    }

    private val png = byteArrayOf(-119) + "PNG\r\n more".encodeToByteArray()
    private val picture = Base64.getEncoder().encodeToString(png)

    @Test fun `documents are worked on in a folder that lasts`() = runBlocking {
        val home = folder.newFolder("Work")
        java.io.File(home, "plan.docx").writeText("old")
        val stored = HashMap<String, ByteArray>()
        fun keep(file: MadeFile) = Attachment(file.name, file.name, file.mime, file.bytes.size.toLong(), AttachmentKind.FILE).also { stored[file.name] = file.bytes }
        val files = ChatFiles(listOf(keep(MadeFile("roof.png", "image/png", png))), stored::get)
        val shop = Workshop("0123456789abcdef", Spots(listOf(Mount("Work", "here", "k", false, LocalFiles(home), home)), true), HashMap())
        val tool = tools.codeTool(files, shop)
        assertTrue("/skills/docx/SKILL.md" in tool.description && "look" in tool.schema.toString())
        assertFalse("look\"" in tools.codeTool(files).schema.toString())
        answers["/api/sandbox/run"] = MockResponse(body = """{"exitCode":0,"output":"ok","files":[{"name":"outputs/plan.docx","data":"bmV3"}],"looks":[{"name":"page-1.png","data":"$picture"},{"name":"a.txt","data":"bmV3"}],"notShown":["page-2.png"],"fresh":true,"kept":true,"already":["roof.png"]}""")
        val result = tool.run(args("code" to "x", "language" to "bash", "files" to listOf("Work/plan.docx", "/work/roof.png"), "look" to listOf("page-*.png")))
        val job = parse(last().body!!.utf8()) as JsonObject
        assertEquals("0123456789abcdef", job.text("session"))
        assertEquals("[\"page-*.png\"]", job["look"].toString())
        assertEquals(listOf("plan.docx", "roof.png"), job.list("files").map { (it as JsonObject).text("name") })
        assertEquals(listOf("plan.docx"), result.files.map { it.name })
        assertEquals(listOf("page-1.png" to "image/png"), result.looks.map { it.name to it.mime })
        assertTrue(result.text, listOf("folder was empty", "To look at: page-1.png]", "page-2.png, a.txt", "left as it is: roof.png").all { it in result.text })

        // Back where it was, with the old one kept.
        val save = saveTool(files, shop.folders!!, shop.seen, ::keep)
        result.files.forEach { files.add(keep(it)) }
        assertTrue(save.asks)
        val saved = save.run(args("file_name" to "plan.docx", "path" to "Work/plan.docx"))
        assertFalse(saved.text, saved.failed)
        assertEquals("new", java.io.File(home, "plan.docx").readText())
        assertEquals("old", stored.getValue("plan (before).docx").decodeToString())
        java.io.File(home, "plan.docx").writeText("someone else's, and longer")
        // However often it tries.
        repeat(2) { assertTrue(save.run(args("file_name" to "plan.docx", "path" to "Work/plan.docx")).let { it.failed && "changed" in it.text }) }
        java.io.File(home, "other.docx").writeText("never read")
        assertTrue(save.run(args("file_name" to "plan.docx", "path" to "Work/other.docx")).let { it.failed && "haven't seen" in it.text })
        assertTrue(tool.run(args("code" to "x", "files" to listOf("Work/plan.docx", "plan.docx"))).let { it.failed && "Two of those" in it.text })
        assertFalse(save.run(args("file_name" to "plan.docx", "path" to "Work/new/copy.docx")).failed)
        assertEquals("new", java.io.File(home, "new/copy.docx").readText())
        assertTrue(save.run(args("file_name" to "plan.docx", "path" to "Work")).failed)
    }

    @Test fun `models see the pages, are told if they can't, and get the device's own tools when the server is gone`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val secrets = object : SecretStore { override fun read(): String? = null; override fun write(text: String) = Unit }
        val asks = java.util.concurrent.CopyOnWriteArrayList<String>()
        fun stream(delta: String, reason: String) = MockResponse(body = "data: {\"choices\":[{\"delta\":$delta,\"finish_reason\":\"$reason\"}]}\n\ndata: [DONE]\n\n")
        fun call(n: Int) = stream("""{"tool_calls":[{"index":0,"id":"c$n","function":{"name":"run_code","arguments":"{\"code\":\"x\",\"language\":\"bash\",\"look\":[\"p.png\"]}"}}]}""", "tool_calls")
        var blind = false
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/api/info" -> if (asks.size > 5) MockResponse(code = 502, body = "<html>") else MockResponse(body = """{"name":"honeycomb","sandbox":1,"office":1}""")
                "/v1/models" -> MockResponse(body = """{"data":[{"id":"m"}]}""")
                "/api/sandbox/run" -> if (asks.size > 5) MockResponse(code = 502, body = "<html>")
                    else MockResponse(body = """{"exitCode":0,"output":"ok","files":[],"looks":[{"name":"p.png","data":"$picture"}],"kept":true}""")
                "/v1/chat/completions" -> {
                    val body = request.body!!.utf8()
                    asks += body
                    if (blind && "image_url" in body) MockResponse(code = 404, body = """{"error":{"message":"No endpoints found that support image input"}}""")
                    else if ((parse(body) as JsonObject).list("messages").last().let { (it as JsonObject).text("role") == "user" && "[From Swarm" !in "$it" }) call(asks.size)
                    else stream("{\"content\":\"done\"}", "stop")
                }
                else -> MockResponse(code = 404)
            }
        }
        val swarm = SwarmController(ChatStore(folder.newFolder()), secrets, scope, helper = { helper })
        suspend fun until(test: (SwarmState) -> Boolean) = withTimeout(20_000) { swarm.state.first(test) }
        try {
            until { it.loaded && it.offers.office }
            swarm.saveProvider(Provider(name = "Home", baseUrl = server.url("/v1").toString()), null)
            assertTrue(swarm.send("Fix my report"))
            until { it.open != null && !it.replying }
            assertEquals(2, asks.size)
            assertFalse("make_document" in asks[0])
            val shown = (parse(asks[1]) as JsonObject).list("messages").takeLast(3).map { it as JsonObject }
            assertEquals(listOf("tool", "assistant", "user"), shown.map { it.text("role") })
            assertTrue("data:image/png;base64,$picture" in shown.last().toString())

            // A model that can't look isn't asked again.
            blind = true
            assertTrue(swarm.send("Again"))
            until { it.open!!.path().size == 4 && !it.replying }
            assertEquals(5, asks.size)
            assertTrue(asks[4], "you haven't seen p.png" in asks[4] && "image_url" !in asks[4])
            assertEquals("done", swarm.state.value.open!!.path().last().text)

            // The server stops answering half way.
            assertTrue(swarm.send("And again"))
            until { it.open!!.path().size == 6 && !it.replying }
            assertTrue(asks.last(), "make_document" in asks.last() && "\"run_code\",\"description" !in asks.last())
        } finally {
            scope.cancel()
        }
    }
}
