package app.swarm.core

import computer.iroh.presetMinimal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** With real Docker, and the image SWARM_SANDBOX names. */
class DockerCodeTest {
    @get:Rule val folder = TemporaryFolder()
    private val image = System.getenv("SWARM_SANDBOX").orEmpty()

    @Before fun needsDocker() = assumeTrue("SWARM_SANDBOX isn't set", image.isNotEmpty())

    private fun docker(vararg what: String) = ProcessBuilder(listOf("docker") + what).start().inputStream.reader().readText().trim()
    private fun left() = docker("ps", "-aq", "--filter", "label=app.swarm.sandbox") + docker("network", "ls", "-q", "--filter", "label=app.swarm.sandbox")

    @Test fun `runs code closed off, and keeps a folder`() = runBlocking {
        val dir = folder.newFolder("a b")
        val box = DockerCode(dir, image)
        box.prepare(null) {}
        assertTrue(box.ready())
        assertFalse(DockerCode(dir, "nothing.example/x:sandbox-1").ready())
        val session = "0123456789abcdef"
        val first = box.run(CodeJob("bash", "cat a.txt; echo kept > note; echo x > outputs/x.txt; exit 3", 30, mapOf("a.txt" to "hello\n".encodeToByteArray())), session)
        val ran = ranFrom(first)
        assertEquals(listOf("hello\n", 3, true, true), listOf(ran.output, ran.exit, ran.fresh, ran.kept))
        assertEquals("outputs/x.txt" to "x\n", ran.files.single().let { it.first to it.second.decodeToString() })
        assertFalse("folder" in first)
        assertEquals("kept\n", ranFrom(box.run(CodeJob("bash", "cat note", 30, emptyMap()), session)).output)
        val shell = ranFrom(box.run(CodeJob("powershell", "[bool](Get-Command Get-MadeUp -ErrorAction SilentlyContinue)", 60, emptyMap()), null))
        assertEquals("False\n", shell.output)
        assertThrows(ChatException::class.java) { runBlocking { box.run(CodeJob("bash", "ls", 30, mapOf("A.txt" to ByteArray(1), "a.txt" to ByteArray(1))), null) } }
        // Terraform's providers are programs that it downloads.
        assertEquals("ran\n", ranFrom(box.run(CodeJob("bash", "cp /bin/true x; ./x && echo ran; rm x", 30, emptyMap(), sites = listOf("pypi.org")), null)).output)
        assertEquals("", left())
        assertEquals(listOf("kept"), dir.list()!!.toList())
        assertEquals(1, File(dir, "kept").list()!!.size)
        box.forget(all = true)
        assertEquals(0, File(dir, "kept").list()!!.size)

        // Stopped half way, nothing stays behind.
        val job = launch(Dispatchers.Default) { box.run(CodeJob("bash", "sleep 60", 100, emptyMap(), sites = listOf("pypi.org")), null) }
        withTimeout(20_000) { while (left().lines().size < 2) delay(100) }
        job.cancel(); job.join()
        assertEquals("", left())
    }

    @Test fun `a phone uses the sandbox of its computer`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        class Quiet : SecretStore { @Volatile var text: String? = null; override fun read() = text; override fun write(text: String) { this.text = text } }
        fun node(name: String, docker: DockerCode?) = SwarmController(ChatStore(folder.newFolder(name)), Quiet(), scope, usualName = name, network = Network(::presetMinimal, relayed = false), docker = docker)
        suspend fun SwarmController.until(test: (SwarmState) -> Boolean) = withTimeout(60_000) { state.first(test) }
        val asks = CopyOnWriteArrayList<String>()
        val model = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.url.encodedPath == "/v1/models") return MockResponse(body = """{"data":[{"id":"m"}]}""")
                    asks += request.body!!.utf8()
                    val delta = if (asks.size == 3) """{"tool_calls":[{"index":0,"id":"c","function":{"name":"run_code","arguments":"{\"language\":\"bash\",\"code\":\"sleep 90\",\"seconds\":100}"}}]},"finish_reason":"tool_calls"""" else if (asks.size > 1) """{"content":"done"},"finish_reason":"stop"""" else
                        """{"tool_calls":[{"index":0,"id":"c","function":{"name":"run_code","arguments":"{\"language\":\"python\",\"code\":\"import urllib.request as u\\nprint(u.urlopen('https://pypi.org/simple/pip/').status)\\nu.urlopen('https://example.com')\",\"sites\":[\"pypi.org\"]}"}}]},"finish_reason":"tool_calls""""
                    return MockResponse(body = "data: {\"choices\":[{\"delta\":$delta}]}\n\ndata: [DONE]\n\n")
                }
            }
            start()
        }
        val pc = node("pc", DockerCode(folder.newFolder("box"), image))
        val phone = node("phone", null)
        try {
            pc.until { it.loaded }; phone.until { it.loaded }
            pc.useDocker(true)
            pc.until { !it.dockerBusy }.let { assertEquals(null, it.dockerNote); assertTrue(it.settings.dockerCode) }
            pc.invite()
            assertTrue(phone.offered(pc.until { it.code != null }.code!!))
            phone.acceptInvitation()
            assertTrue(phone.until { it.settings.devices.isNotEmpty() }.settings.devices.single().sandbox)
            phone.saveProvider(Provider(name = "Home", baseUrl = model.url("/v1").toString()), null)
            assertTrue(phone.send("Check it"))
            val asking = phone.until { s -> s.open?.path()?.lastOrNull()?.steps?.any { step -> step.calls.any { it.asking } } == true }
            val message = asking.open!!.path().last()
            val call = message.steps.single().calls.single()
            assertTrue(call.about, call.about!!.startsWith("This code can reach pypi.org. "))
            phone.answer(message, 0, 0, Answer.ONCE)
            val result = phone.until { !it.replying && it.open != null }.open!!.path().last().steps.single().calls.single()
            assertTrue(result.result, "200" in result.result!! && "wasn't allowed: example.com" in result.result!!)
            assertEquals("", left())

            // Stopped here, it stops there.
            assertTrue(phone.send("And something slow"))
            withTimeout(30_000) { while (left().isEmpty()) delay(100) }
            phone.stop()
            withTimeout(30_000) { while (left().isNotEmpty()) delay(200) }

            // Off there means off here.
            pc.useDocker(false)
            phone.until { !it.settings.devices.single().sandbox }
            Unit
        } finally {
            phone.close(); pc.close(); scope.cancel(); model.close()
        }
    }
}
