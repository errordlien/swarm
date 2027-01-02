package app.swarm.core

import computer.iroh.presetMinimal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/** What a server that does the work reaches through an app: the network there. scripts/test-folder-servers.sh stands in for a router. */
class ReachTest {
    @get:Rule val folder = TemporaryFolder()
    private val model = MockWebServer().apply { start() }
    private val made = mutableListOf<Node>()
    private val dir = System.getenv("SWARM_TEST_FOLDERS")?.let(::File)

    private class Manager : PasswordManager {
        override val name = "Proton Pass"
        override val scheme = "pass://"
        val item = VaultItem(shortId("router"), "Router", "Home", true, "swarmtest", emptyList())
        override suspend fun check(token: String, say: (String) -> Unit) = if (token == TOKEN) 1 else throw ChatException("No.")
        override suspend fun items(token: String, fresh: Boolean) = listOf(item)
        override suspend fun login(token: String, item: VaultItem, why: String) = OpenLogin(item.title, item.user, "folder-pass", emptyList(), false)
        override suspend fun code(token: String, item: VaultItem, why: String): String? = null
        override suspend fun field(token: String, item: VaultItem, field: String, why: String) = "s3cret-value"
        override suspend fun read(token: String, address: String, why: String) = "s3cret-value"
        override suspend fun close() = Unit
    }
    private class Secrets : SecretStore {
        @Volatile var text: String? = null
        override fun read() = text
        override fun write(text: String) { this.text = text }
    }
    private inner class Node(val name: String, leads: Boolean = false, passwords: PasswordManager? = null) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val secrets = Secrets()
        val swarm = SwarmController(ChatStore(folder.newFolder(name)), secrets, scope, asksRoom = false, computer = if (leads) null else ({ computerTools(it) }), usualName = name, network = Network(::presetMinimal, relayed = false), places = FolderPlaces({ LocalFiles(File(it)) }, paths = true).takeIf { !leads }, leads = leads, passwords = passwords)
        init { made += this; runBlocking { until("loading") { it.loaded } } }
        val now get() = swarm.state.value
        suspend fun until(what: String, test: (SwarmState) -> Boolean): SwarmState = try { withTimeout(30_000) { swarm.state.first(test) } } catch (e: kotlinx.coroutines.TimeoutCancellationException) { throw AssertionError("$name: $what. Alert: ${now.alert}. Vault: ${now.vault}. Chats: ${now.chats.values}") }
        suspend fun quit() { swarm.close(); scope.cancel() }
    }

    @After fun stop() = runBlocking { made.toList().forEach { it.quit() }; model.close() }

    private suspend fun link(server: Node, app: Node) {
        model.enqueue(MockResponse(body = """{"data":[{"id":"m1"}]}"""))
        server.swarm.saveProvider(Provider(id = "p", name = "Cloud", baseUrl = model.url("/v1").toString()), "key")
        model.takeRequest()
        server.swarm.invite()
        assertTrue(app.swarm.offered(server.until("code") { it.code != null }.code!!))
        app.swarm.acceptInvitation()
        app.swarm.useHome(app.until("link") { it.settings.devices.any { d -> d.home } }.settings.devices.first { it.home }.id, true)
        app.until("moving in") { it.home != null && it.settings.movedTo != null }
        server.until("lending") { s -> s.settings.devices.any { it.name == app.name && it.lends } }
        val home = app.until("models") { it.settings.devices.single().offers.isNotEmpty() }.settings.devices.single()
        app.swarm.pickModel(ModelRef("p", "m1", home.id))
    }

    private fun sse(text: String) = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"content\":\"$text\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
    private fun call(name: String, arguments: String) = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c\",\"function\":{\"name\":\"$name\",\"arguments\":${JsonPrimitive(arguments)}}}]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n")

    /** Says something in the app and answers yes to what's asked, giving the questions. */
    private suspend fun Node.ask(steps: Int, other: Node): Pair<List<String>, Message> {
        assertTrue("$now", swarm.send("Go"))
        val asked = (0 until steps).map { step ->
            val m = until("question $step") { s -> s.open?.path()?.lastOrNull()?.steps?.getOrNull(step)?.calls?.single()?.let { it.asking || it.state == CallState.FAILED } == true }.open!!.path().last()
            val call = m.steps[step].calls.single()
            assertTrue("$call", call.asking)
            swarm.answer(m, step, 0, Answer.ONCE)
            listOfNotNull(call.about, call.why).joinToString(" ")
        }
        val done = until("end") { it.open != null && !it.replying && it.open!!.path().last().text == "done" }.open!!.path().last()
        assertTrue(other.now.chats.isNotEmpty())
        return asked to done
    }

    @Test fun `signs in to a router through an app, with a login only the server opens`() = runBlocking {
        assumeTrue(dir != null)
        val manager = Manager()
        val server = Node("server", leads = true, passwords = manager)
        // It was connected on the PC before.
        val pc = Node("GAME", passwords = manager)
        pc.swarm.connectVault(TOKEN)
        pc.until("connected") { it.settings.vault == 1 }
        link(server, pc)
        server.until("the vault has moved") { it.settings.vault == 1 }
        pc.until("forgotten here") { it.settings.vault == null && it.vault?.count == 1 }
        withTimeout(10_000) { while (TOKEN in pc.secrets.text.orEmpty() || TOKEN !in server.secrets.text.orEmpty()) kotlinx.coroutines.delay(20) }

        val login = manager.item.id
        model.enqueue(call(USE_SSH, """{"host":"10.77.0.1","port":2220,"login":"$login","command":"id -un; echo folder-pass; exit 3"}"""))
        // An old one, which only takes what's typed.
        model.enqueue(call(USE_SSH, """{"host":"10.77.0.1","port":2221,"login":"$login","command":"echo a${'$'}((40+2))b\necho c","screen":true}"""))
        model.enqueue(call(USE_SSH, """{"host":"10.77.0.1","port":2220,"login":"$login","command":"echo again"}"""))
        model.enqueue(call(FIND_ON_NETWORK, """{"where":"10.77.0.1","ports":"2220, 2221, 9"}"""))
        model.enqueue(sse("done"))
        val (asked, done) = pc.ask(4, server)
        assertTrue(asked[0], "\"Router\"" in asked[0] && "GAME" in asked[0] && "first time" in asked[0] && "SHA256:" in asked[0])
        assertFalse(asked[2], "first time" in asked[2])
        val said = done.steps.map { it.calls.single() }
        assertEquals(CallState.FAILED, said[0].state)
        assertTrue(said[0].result!!, "error 3" in said[0].result!! && "swarmtest" in said[0].result!!)
        assertFalse("folder-pass" in said[0].result!!)
        assertTrue(said[1].result!!, "a42b" in said[1].result!!)
        assertEquals("again", said[2].result)
        assertEquals("10.77.0.1: 2220, 2221", said[3].result)
        assertEquals(setOf("10.77.0.1:2220", "10.77.0.1:2221"), server.now.settings.sshKeys.keys)
        assertTrue(pc.now.settings.sshKeys.isEmpty())

        // Not once the person says no.
        pc.swarm.allowFolders(pc.now.home!!.id, false)
        model.enqueue(call(USE_SSH, """{"host":"10.77.0.1","port":2220,"login":"$login","command":"echo no"}"""))
        model.enqueue(sse("well"))
        pc.swarm.send("Again")
        val no = pc.until("refusal") { it.open!!.path().last().text == "well" }.open!!.path().last()
        assertEquals(CallState.FAILED, no.steps.single().calls.single().state)
    }

    @Test fun `a command on the PC gets a secret from the server`() = runBlocking {
        val manager = Manager()
        val server = Node("server", leads = true, passwords = manager)
        val pc = Node("GAME")
        link(server, pc)
        pc.swarm.connectVault("nothing")
        pc.until("a word on that") { it.vault?.note?.contains("pst_") == true }
        pc.swarm.connectVault(TOKEN)
        pc.until("connected on the server") { it.vault?.count == 1 }
        assertNull(pc.now.settings.vault)
        val work = folder.newFolder("work")
        pc.swarm.shareFolder(work.path, true)
        pc.swarm.workIn(work.path, null)
        val show = if (isWindows) "\$env:KEY.Length; \$env:KEY" else "printf %s \\\"\$KEY\\\" | wc -c; echo \$KEY"
        model.enqueue(call("run_command", """{"folder":"work","command":"$show","secrets":"KEY=${manager.item.id}/password"}"""))
        model.enqueue(sse("done"))
        val (asked, done) = pc.ask(1, server)
        assertTrue(asked[0], "password of \"Router\" (as KEY)" in asked[0])
        val said = done.steps.single().calls.single()
        assertEquals(said.result, CallState.DONE, said.state)
        assertTrue(said.result!!, "12" in said.result!! && Veil.MARK in said.result!!)
        pc.swarm.disconnectVault()
        server.until("disconnected") { it.settings.vault == null }
        Unit
    }

    @Test fun `a page with a certificate nobody vouches for`() = runBlocking {
        val here = runCatching { MockWebServer().apply { useHttps(ssl()); start(InetAddress.getByName("10.77.0.1"), 0) } }.getOrNull()
        assumeTrue("Needs the address that the script adds", here != null)
        here!!.use {
            val server = Node("server", leads = true)
            val phone = Node("phone")
            link(server, phone)
            here.enqueue(MockResponse(body = "up"))
            model.enqueue(call(OPEN_LOCAL, """{"url":"${here.url("/status")}"}"""))
            val print = Regex("certificate set to (\\S+)")
            model.dispatcher = object : mockwebserver3.Dispatcher() {
                var at = 0
                override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse = when (at++) {
                    0 -> call(OPEN_LOCAL, """{"url":"${here.url("/status")}"}""")
                    1 -> call(OPEN_LOCAL, """{"url":"${here.url("/status")}","certificate":"${print.find(request.body!!.utf8())!!.groupValues[1].substringBefore('"')}"}""")
                    2 -> call(OPEN_LOCAL, """{"url":"${here.url("/status")}","certificate":"wrong"}""")
                    else -> sse("done")
                }
            }
            val (asked, done) = phone.ask(3, server)
            assertTrue(asked[0], "phone" in asked[0])
            assertTrue(asked[1], "vouches" in asked[1])
            val said = done.steps.map { it.calls.single() }
            assertEquals("$said", listOf(CallState.FAILED, CallState.DONE, CallState.FAILED), said.map { it.state })
            assertTrue(said[1].result!!, said[1].result!!.startsWith("HTTP 200") && said[1].result!!.endsWith("up"))
            assertEquals(1, here.requestCount)
        }
    }

    private fun ssl(): javax.net.ssl.SSLSocketFactory {
        val file = File(folder.newFolder(), "k.p12")
        val tool = File(System.getProperty("java.home"), "bin/keytool").path
        assertEquals(0, ProcessBuilder(tool, "-genkeypair", "-alias", "a", "-keyalg", "EC", "-dname", "CN=router", "-validity", "30", "-storetype", "PKCS12", "-keystore", file.path, "-storepass", "secret").redirectErrorStream(true).start().also { it.inputStream.readBytes(); it.waitFor(60, TimeUnit.SECONDS) }.exitValue())
        val store = KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, "secret".toCharArray()) } }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, "secret".toCharArray()) }
        return SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }.socketFactory
    }

    @Test fun `which addresses a device lets others to`() {
        fun lets(ip: String) = Networks.lets(InetAddress.getByName(ip))
        listOf("192.168.1.1", "10.0.0.1", "172.16.4.4", "100.100.1.1", "fd00::1").forEach { assertTrue(it, lets(it)) }
        listOf("127.0.0.1", "0.0.0.0", "169.254.169.254", "8.8.8.8", "::1", "fe80::1", "224.0.0.1", "::ffff:127.0.0.1", "172.32.0.1").forEach { assertFalse(it, lets(it)) }
        assertEquals("192.168.1.0/24", Networks.net(Networks.ip("192.168.1.77")!!, 24))
        assertEquals(24, Networks.fits("192.168.1.0/24", Networks.ip("192.168.1.1")!!))
        assertNull(Networks.fits("192.168.1.0/24", Networks.ip("192.168.2.1")!!))
        assertEquals(0, Networks.fits("0.0.0.0/0", Networks.ip("200.168.2.1")!!))
        assertEquals(listOf("10.0.0.1", "10.0.0.2"), Networks.all("10.0.0.2/30"))
        assertNull(Networks.all("10.0.0.0/16"))
    }

    private companion object { const val TOKEN = "pst_abcdefgh12345::KEYkey12345=" }
}
