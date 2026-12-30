package app.swarm.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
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
import java.util.concurrent.TimeUnit

class SwarmControllerTest {
    @get:Rule val folder = TemporaryFolder()
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val secrets = object : SecretStore {
        @Volatile var text: String? = null
        override fun read() = text
        override fun write(text: String) { this.text = text }
    }
    private lateinit var swarm: SwarmController
    private lateinit var provider: Provider

    private fun create() = SwarmController(ChatStore(folder.root), secrets, scope)
    private fun sse(text: String) = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"content\":\"$text\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
    private suspend fun SwarmController.until(test: (SwarmState) -> Boolean) = withTimeout(10_000) { state.first(test) }
    private suspend fun SwarmController.settled() = until { it.open != null && !it.replying }

    @Before fun start() = runBlocking {
        server.start()
        provider = Provider(name = "Home", baseUrl = server.url("/v1").toString())
        swarm = create()
        swarm.until { it.loaded }
        server.enqueue(MockResponse(body = """{"data":[{"id":"m1"}]}"""))
        swarm.saveProvider(provider, "secret")
        server.takeRequest()
        Unit
    }

    @After fun stop() {
        scope.cancel()
        server.close()
    }

    @Test fun `chats, edits, retries and survives a restart`() = runBlocking {
        server.enqueue(sse("one")); server.enqueue(sse("two")); server.enqueue(sse("three"))
        assertTrue(swarm.send("Hello"))
        val first = swarm.settled().open!!
        assertEquals(listOf("Hello", "one"), first.path().map { it.text })

        assertTrue(swarm.retry(first.path().last()))
        val second = swarm.settled().open!!
        assertEquals(listOf("Hello", "two"), second.path().map { it.text })
        assertEquals(2, second.versions(second.path().last()).size)

        assertTrue(swarm.edit(second.path().first(), "Bye"))
        val third = swarm.settled().open!!
        assertEquals(listOf("Bye", "three"), third.path().map { it.text })
        val saved = File(folder.root, "chats/${third.id}.json")
        withTimeout(5_000) { while ("three" !in saved.readText()) kotlinx.coroutines.delay(20) }

        val again = create()
        val state = again.until { it.loaded }
        assertEquals(5, state.chats.getValue(third.id).messages.size)
        assertEquals(setOf(provider.id), state.withKey)
        assertFalse(File(folder.root, "settings.json").readText().contains("secret"))
    }

    @Test fun `stops a slow reply and keeps what arrived`() = runBlocking {
        val body = "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n" + ": wait\n\n".repeat(500)
        server.enqueue(MockResponse.Builder().body(body).throttleBody(64, 300, TimeUnit.MILLISECONDS).build())
        swarm.send("Hi")
        swarm.until { it.open?.path()?.last()?.text == "partial" }
        assertFalse("one reply at a time", swarm.send("Again"))
        swarm.stop()
        val last = swarm.settled().open!!.path().last()
        assertEquals("partial", last.text)
        assertEquals(MessageState.STOPPED, last.state)
    }

    @Test fun `shows why a reply failed`() = runBlocking {
        server.enqueue(MockResponse(code = 500, body = "{\"error\":\"model crashed\"}"))
        swarm.send("Hi")
        val last = swarm.settled().open!!.path().last()
        assertEquals(MessageState.FAILED, last.state)
        assertTrue(last.notice!!.contains("model crashed"))
    }

    @Test fun `sends files with the message`() = runBlocking {
        val text = swarm.attach("notes.md", null, "remember milk".encodeToByteArray())
        val png = swarm.attach("x.bin", null, byteArrayOf(0x89.toByte()) + "PNG\r\n\u001a\n".encodeToByteArray())
        assertEquals("image/png", png.mime)
        assertTrue(runCatching { swarm.attach("a.pdf", null, byteArrayOf(1, 0, 2)) }.exceptionOrNull() is ChatException)
        server.enqueue(sse("ok"))
        swarm.send("What's this?", listOf(text, png))
        swarm.settled()
        val sent = server.takeRequest().body!!.utf8()
        assertTrue(sent.contains("remember milk") && sent.contains("data:image/png;base64,"))
    }

    @Test fun `never sends a saved key to a new address`() = runBlocking {
        val other = MockWebServer().apply { start(); enqueue(MockResponse(body = """{"data":[]}""")) }
        swarm.saveProvider(provider.copy(baseUrl = other.url("/v1").toString()), null)
        assertNull(other.takeRequest().headers["Authorization"])
        assertTrue(swarm.state.value.withKey.isEmpty())
        other.close()
    }

    @Test fun `joins an unanswered question to the next one`() = runBlocking {
        server.enqueue(MockResponse(code = 500)); server.enqueue(sse("ok"))
        swarm.send("First"); swarm.settled()
        swarm.send("Second"); swarm.settled()
        server.takeRequest()
        val sent = server.takeRequest().body!!.utf8()
        assertTrue(sent, sent.contains("First\\n\\nSecond"))
    }

    @Test fun `saves a provider without a model list only when told to`() = runBlocking {
        val bare = Provider(name = "Bare", baseUrl = server.url("/bare").toString())
        server.enqueue(MockResponse(code = 404)); server.enqueue(MockResponse(code = 404))
        assertTrue(runCatching { swarm.saveProvider(bare, null) }.exceptionOrNull() is NoModelListException)
        assertEquals(1, swarm.state.value.settings.providers.size)
        assertTrue(swarm.saveProvider(bare, null, unlisted = true).isEmpty())
        assertEquals(2, swarm.state.value.settings.providers.size)
    }

    @Test fun `saves a reply cut short by closing`() = runBlocking {
        val body = "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n" + ": wait\n\n".repeat(500)
        server.enqueue(MockResponse.Builder().body(body).throttleBody(64, 300, TimeUnit.MILLISECONDS).build())
        swarm.send("Hi")
        swarm.until { it.open?.path()?.last()?.text == "partial" }
        swarm.close()
        val last = ChatStore(folder.root).loadChats().single().path().last()
        assertEquals("partial" to MessageState.STOPPED, last.text to last.state)
    }

    @Test fun `keeps keys it couldn't read`() {
        val file = File(folder.root, "keys")
        class Fake(var broken: Boolean) : EncryptedFile(file) {
            override fun encrypt(plain: ByteArray) = plain
            override fun decrypt(sealed: ByteArray) = if (broken) error("locked") else sealed
        }
        Fake(false).write("old")
        val store = Fake(true)
        assertTrue(runCatching { store.read() }.isFailure)
        store.write("new")
        assertEquals("old", File(folder.root, "keys.unreadable").readText())
        assertEquals("new", Fake(false).read())
    }

    @Test fun `sets damaged files aside`() {
        File(folder.root, "chats/bad.json").writeText("{oops")
        assertTrue(ChatStore(folder.root).loadChats().isEmpty())
        assertTrue(File(folder.root, "chats/bad.json.unreadable").exists())
    }
}
