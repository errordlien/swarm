package app.swarm.core

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class ChatClientTest {
    private val server = MockWebServer()
    private val client = ChatClient()
    private lateinit var provider: Provider

    @Before fun start() {
        server.start()
        provider = Provider(name = "Test", baseUrl = server.url("/v1").toString())
    }

    @After fun stop() = server.close()

    private fun reply(body: String, code: Int = 200) = server.enqueue(MockResponse(code = code, body = body))
    private fun chat() = runBlocking { client.chat(provider, "sk-1", "m", emptyList()).toList() }
    private fun error(): String = try { chat(); fail("expected an error"); "" } catch (e: ChatException) { e.message!! }

    @Test fun `streams words and thinking`() {
        reply(
            """
            : keep-alive

            data: {"choices":[{"delta":{"role":"assistant","content":""}}]}

            data: {"choices":[{"delta":{"reasoning_content":"Hmm"}}]}

            data: {"choices":[{"delta":{"content":"G'day"}}]}

            data: {"choices":[{"delta":{"content":" mate"},"finish_reason":"stop"}]}

            data: {"choices":[],"usage":{"total_tokens":3}}

            data: [DONE]

            """.trimIndent(),
        )
        assertEquals(
            listOf(ChatEvent.Reasoning("Hmm", "reasoning_content"), ChatEvent.Text("G'day"), ChatEvent.Text(" mate"), ChatEvent.Used(3), ChatEvent.Finished("stop")),
            chat(),
        )
        val sent = server.takeRequest()
        assertEquals("Bearer sk-1", sent.headers["Authorization"])
        assertEquals("/v1/chat/completions", sent.url.encodedPath)
    }

    @Test fun `waits when the provider says how long`() {
        fun slower(after: String?) = server.enqueue(MockResponse.Builder().code(429).apply { after?.let { setHeader("Retry-After", it) } }.body("{\"error\":{\"message\":\"Slow down\"}}").build())
        slower("0")
        slower("0")
        reply("data: {\"choices\":[{\"delta\":{\"content\":\"Hi\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
        assertEquals(ChatEvent.Text("Hi"), chat().first())
        assertEquals(3, server.requestCount)
        // Out of credit, or a wait nobody would sit through.
        slower(null)
        assertTrue("Slow down" in error())
        slower("3600")
        assertTrue("Slow down" in error())
        assertEquals(5, server.requestCount)
        // It doesn't go on for ever.
        repeat(5) { slower("0") }
        assertTrue("Slow down" in error())
        assertEquals(10, server.requestCount)
    }

    @Test fun `says how hard to think, and does without where that isn't known`() {
        val client = ChatClient()
        val provider = Provider(name = "x", baseUrl = server.url("/v1").toString())
        fun ask(effort: String) = runBlocking { client.chat(provider, null, "m", emptyList(), effort = effort).toList() }
        fun no() = server.enqueue(MockResponse(code = 400, body = "{\"error\":{\"message\":\"Unrecognized request argument supplied: reasoning_effort\"}}"))
        fun yes() = reply("data: {\"choices\":[{\"delta\":{\"content\":\"Hi\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
        fun sent() = Regex("\"reasoning_effort\":\"(\\w+)\"").find(server.takeRequest().body!!.utf8())?.groupValues?.get(1)
        no(); no(); yes()
        assertEquals(ChatEvent.Text("Hi"), ask("xhigh").first())
        assertEquals(listOf("xhigh", "high", null), List(3) { sent() })
        // It remembers.
        yes()
        ask("xhigh")
        assertEquals(null, sent())
        yes()
        ask("low")
        assertEquals("low", sent())
    }

    @Test fun `follows a move on the same server, but takes nothing elsewhere`() {
        fun moved(code: Int, to: String) = server.enqueue(MockResponse.Builder().code(code).setHeader("Location", to).build())
        moved(307, "/v2/chat/completions?a=b")
        reply("data: {\"choices\":[{\"delta\":{\"content\":\"Hi\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
        assertEquals(ChatEvent.Text("Hi"), chat().first())
        server.takeRequest()
        val again = server.takeRequest()
        assertEquals("POST", again.method)
        assertEquals("Bearer sk-1", again.headers["Authorization"])
        MockWebServer().use { other ->
            other.start()
            moved(308, other.url("/take?key=1").toString())
            assertTrue(error().contains("has moved to ${other.url("/take")}."))
            assertEquals(0, other.requestCount)
        }
        repeat(6) { moved(307, "/v1/chat/completions") }
        assertTrue(error().contains("has moved"))
    }

    @Test fun `stops reading an answer that never ends`() {
        val call = okhttp3.OkHttpClient().newCall(okhttp3.Request.Builder().url(server.url("/")).build())
        reply("x".repeat(100_000))
        call.execute().use { response ->
            try { response.source(50_000).readUtf8(); fail("expected an error") } catch (e: ChatException) { assertTrue(e.message!!.contains("too long")) }
        }
    }

    @Test fun `accepts a server that doesn't stream`() {
        reply("{\n \"choices\":[{\"message\":{\"content\":\"Hi\"},\"finish_reason\":\"stop\"}]\n}")
        assertEquals(listOf(ChatEvent.Text("Hi"), ChatEvent.Finished("stop")), chat())
    }

    @Test fun `says when a reply was cut off`() {
        reply("data: {\"choices\":[{\"delta\":{\"content\":\"Hal\"}}]}\n\n")
        assertTrue(error().contains("dropped"))
    }

    @Test fun `passes on the provider's own error`() {
        reply("""{"error":{"message":"Incorrect API key"}}""", 401)
        assertEquals("The provider refused the API key. It said: Incorrect API key", error())
        reply("data: {\"error\":{\"message\":\"Out of memory\"}}\n\n")
        assertEquals("Out of memory", error())
        reply("<html>Not here</html>", 404)
        assertEquals("The provider doesn't know that address or model.", error())
        reply("<html>A router page</html>")
        assertTrue(error().contains("not like an AI server"))
    }

    @Test fun `lists models`() = runBlocking {
        reply("""{"data":[{"id":"qwen3"},{"id":"Gemma"},{"id":"qwen3"}]}""")
        assertEquals(listOf("Gemma", "qwen3"), client.models(provider, null))
        assertNull(server.takeRequest().headers["Authorization"])
    }

    private fun split(vararg parts: String): Pair<String, String> {
        val out = mutableListOf<ChatEvent>()
        ThinkSplitter(out::add).apply { parts.forEach(::add); end() }
        return out.filterIsInstance<ChatEvent.Reasoning>().joinToString("") { it.text } to
            out.filterIsInstance<ChatEvent.Text>().joinToString("") { it.text }
    }

    @Test fun `moves thinking out of the reply, however it's cut up`() {
        val whole = "<think>\nA < B</think>\n\nYes"
        for (size in 1..whole.length) assertEquals("\nA < B" to "Yes", split(*whole.chunked(size).toTypedArray()))
        assertEquals("" to "Use <think> here", split("Use <thi", "nk> here"))
        assertEquals("" to "<thin", split("<thin"))
        assertEquals("on and on" to "", split("<think>on and on"))
    }
}
