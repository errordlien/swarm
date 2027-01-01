package app.swarm.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.ConcurrentHashMap

/** What Swarm on a server needs from the core: chats without a screen, and work that nobody watches. */
class ServerUseTest {
    @get:Rule val folder = TemporaryFolder()
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val allowed: MutableSet<List<String>> = ConcurrentHashMap.newKeySet()
    private val secrets = object : SecretStore {
        @Volatile var text: String? = null
        override fun read() = text
        override fun write(text: String) { this.text = text }
    }
    private val used = mutableListOf<String>()
    private val bell = { id: String -> listOf(Tool("ring", "Ring", "", schema(), asks = false, wary = true) { used += id; ToolResult("Rang.") }) }
    private lateinit var swarm: SwarmController

    @Before fun start() = runBlocking {
        server.start()
        swarm = SwarmController(ChatStore(folder.root), secrets, scope, asksRoom = false, tools = bell, allowed = allowed)
        withTimeout(10_000) { swarm.state.first { it.loaded } }
        server.enqueue(MockResponse(body = """{"data":[{"id":"m1"}]}"""))
        swarm.saveProvider(Provider(name = "Home", baseUrl = server.url("/v1").toString()), "secret")
        server.takeRequest()
        Unit
    }

    @After fun stop() {
        Outbound.refuse = null
        Outbound.shortcut = null
        scope.cancel()
        server.close()
    }

    private fun says(text: String, tokens: Int = 10) = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"content\":\"$text\"},\"finish_reason\":\"stop\"}]}\n\ndata: {\"choices\":[],\"usage\":{\"total_tokens\":$tokens}}\n\ndata: [DONE]\n\n")
    private fun rings() = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\",\"function\":{\"name\":\"ring\",\"arguments\":\"{}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n")
    private suspend fun reply(id: String) = withTimeout(10_000) { swarm.state.first { s -> s.chats["c"]!!.messages.any { it.id == id && it.state != MessageState.STREAMING } } }.chats["c"]!!.messages.first { it.id == id }

    @Test fun `answers in a chat that isn't on screen`() = runBlocking {
        server.enqueue(says("Hi")); server.enqueue(says("Again"))
        assertEquals("Hi", reply(swarm.say(SwarmController.Turn("c", "Chat", "Hello", aside = "It's Friday."))).text)
        assertNull(swarm.state.value.openId)
        val asked = server.takeRequest().body!!.utf8()
        assertTrue("It's Friday." in asked)

        swarm.record("c", "Chat", "A task ran", "It rained")
        reply(swarm.say(SwarmController.Turn("c", "Chat", "And?")))
        assertTrue("It rained" in server.takeRequest().body!!.utf8())
        assertFalse(swarm.state.value.chats["c"]!!.path().any { "Friday" in it.text })
    }

    @Test fun `own tools only ask once something from outside is there`() = runBlocking {
        server.enqueue(rings()); server.enqueue(says("Done"))
        assertEquals("Done", reply(swarm.say(SwarmController.Turn("c", "Chat", "Ring"))).text)
        assertEquals(listOf("c"), used.toList())

        server.enqueue(rings()); server.enqueue(says("Done"))
        val id = swarm.say(SwarmController.Turn("c", "Chat", "Ring", grants = "main", outside = true))
        val asking = withTimeout(10_000) { swarm.state.first { s -> s.chats["c"]!!.messages.any { m -> m.id == id && m.steps.any { it.calls.any(ToolCall::asking) } } } }.chats["c"]!!.messages.first { it.id == id }
        swarm.answer(asking, 0, 0, Answer.ALWAYS)
        reply(id)
        assertEquals("main", allowed.single().first())
    }

    @Test fun `work alone stops at its limit`() = runBlocking {
        server.enqueue(rings()); server.enqueue(says("never"))
        var spent = 0L
        val before = server.requestCount
        val done = swarm.work("Ring", "", "task:1", Alone({ if (spent > 0) "Enough." else null }, { spent += it })) {}
        assertEquals(MessageState.STOPPED to "Enough.", done.state to done.notice)
        assertEquals(1, server.requestCount - before)
        assertTrue(swarm.state.value.chats.isEmpty())
    }

    @Test fun `counts what the provider says it used`() = runBlocking {
        server.enqueue(says("Fine", 1234))
        val spent = CompletableDeferred<Long>()
        assertEquals("Fine", swarm.work("Check", "", "task:1", Alone({ null }, spent::complete)) {}.text)
        assertEquals(1234L, spent.await())
    }

    @Test fun `keeps away from places the server rules out, whatever they're called`() = runBlocking {
        Outbound.refuse = { if (it.isLoopbackAddress) "Not there." else null }
        val before = server.requestCount
        assertEquals("Not there.", assertThrows(ChatException::class.java) { runBlocking { swarm.saveProvider(Provider(name = "x", baseUrl = "http://localhost:${server.port}/v1"), null) } }.message)
        assertEquals(before, server.requestCount)

        // The server's own places have another way in.
        Outbound.shortcut = { url -> if (url.host == "hive.example") "http://127.0.0.1:${server.port}${url.encodedPath}".toHttpUrl() else null }
        server.enqueue(MockResponse(body = """{"data":[{"id":"m2"}]}"""))
        assertEquals(listOf("m2"), swarm.saveProvider(Provider(name = "x", baseUrl = "http://hive.example/v1"), null))
    }
}
