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

    @Test fun `only pages a search found are read without asking`() = runBlocking {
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
        listOf("https://example.org/a?x=2", "https://example.org/", "http://192.168.1.1/reboot", "http://localhost/x", "x").forEach { assertFalse(it, read.known(args("url" to it))) }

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
            assertTrue(sent, listOf("\"web_search\"", "\"run_code\"", "asked for research", "Today is 20").all { it in sent })

            swarm.useServerTools(false)
            assertFalse(swarm.state.value.searches)
            assertTrue(swarm.send("And now?"))
            until { it.open!!.path().size == 4 && !it.replying }
            val plain = last().body!!.utf8()
            assertFalse(plain, listOf("\"web_search\"", "\"run_code\"", "asked for research").any { it in plain })
        } finally {
            scope.cancel()
        }
    }
}
