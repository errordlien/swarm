package app.swarm.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** Against a stand-in for GitHub, with notes signed by the script the release uses. */
class UpdatesTest {
    @get:Rule val temp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val release = ConcurrentHashMap<String, ByteArray>()
    private val github = MockWebServer()
    private val installed = mutableListOf<String>()
    private val folder get() = File(temp.root, "updates")

    @Before fun start() {
        github.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                val name = path.substringAfterLast('/')
                val bytes = release[name] ?: return MockResponse(code = 404)
                // GitHub sends downloads on to its storage.
                if (path.startsWith("/nightly/")) return MockResponse.Builder().code(302).addHeader("Location", "/storage/$name").build()
                return MockResponse.Builder().body(Buffer().write(bytes)).build()
            }
        }
        github.start()
    }

    @After fun stop() { scope.cancel(); github.close() }

    @Test fun `finds, downloads and installs a newer build`() = runBlocking {
        publish(10)
        val updater = updater(9, eager = false)
        updater.look()
        assertEquals("0.0.1-nightly.10", (updater.state.value as UpdateState.Available).update.version)
        assertTrue("nothing is downloaded before the person says so", folder.listFiles().isNullOrEmpty())
        updater.download()
        updater.settled<UpdateState.Ready>()
        updater.install()
        updater.settled<UpdateState.Installing>()
        assertEquals(listOf(TEXT), installed)
    }

    @Test fun `a PC downloads by itself, and only once`() = runBlocking {
        publish(10)
        updater(9).look()
        val asked = github.requestCount
        val again = updater(9, eager = false)
        again.look()
        assertTrue("${again.state.value}", again.state.value is UpdateState.Ready)
        assertEquals("only the note", asked + 2, github.requestCount)
        // Once it's installed, the download can go.
        val updated = updater(10)
        updated.look()
        assertEquals(UpdateState.UpToDate, updated.state.value)
        assertEquals(0, folder.listFiles()!!.size)
    }

    @Test fun `older, missing and unfinished releases are no news`() = runBlocking {
        val updater = updater(9)
        updater.look()
        assertEquals(UpdateState.UpToDate, updater.state.value)
        for (build in listOf(8, 9)) { publish(build); updater.look(); assertEquals(UpdateState.UpToDate, updater.state.value) }
    }

    @Test fun `refuses what was tampered with`() = runBlocking {
        publish(10)
        val note = release.getValue("$FILE.update")
        release[FILE] = TEXT.replace('i', 'o').toByteArray()
        refused(updater(9))
        release[FILE] = (TEXT + "more").toByteArray()
        refused(updater(9))
        release[FILE] = "short".toByteArray()
        refused(updater(9))
        release[FILE] = TEXT.toByteArray()

        // Signed properly, by someone else.
        refused(updater(9, by = "00".repeat(32)))
        // The words changed, but not the signature.
        val outer = note.decodeToString()
        val signed = Regex("\"signed\": \"([^\"]+)\"").find(outer)!!.groupValues[1]
        val changed = Base64.getEncoder().encodeToString(Base64.getDecoder().decode(signed).decodeToString().replace("nightly.10", "nightly.99").toByteArray())
        release["$FILE.update"] = outer.replace(signed, changed).toByteArray()
        refused(updater(9))
        for (junk in listOf("", "[]", "{}", "{\"certificate\": \"?\"}")) { release["$FILE.update"] = junk.toByteArray(); refused(updater(9)) }
        // A note about another installer.
        publish(10, "other.apk")
        release["$FILE.update"] = release.getValue("other.apk.update")
        refused(updater(9))
        assertTrue(folder.listFiles().isNullOrEmpty())
    }

    @Test fun `doesn't install a download that changed on disk`() = runBlocking {
        publish(10)
        val updater = updater(9)
        updater.look()
        folder.listFiles()!!.single().writeText(TEXT.reversed())
        updater.install()
        updater.settled<UpdateState.Failed>()
        assertTrue(installed.isEmpty())
        updater.look()
        assertTrue(updater.state.value is UpdateState.Ready)
    }

    @Test fun `keeps what it has when a later check fails, and moves on to a newer one`() = runBlocking {
        publish(10)
        val updater = updater(9)
        updater.look()
        val good = release.toMap()
        for (bad in listOf<() -> Unit>({ release.clear() }, { release["$FILE.update"] = "{}".toByteArray() })) {
            bad()
            updater.look()
            assertEquals(10, (updater.state.value as UpdateState.Ready).update.build)
            release.putAll(good)
        }
        publish(11)
        updater.look()
        assertEquals(11, (updater.state.value as UpdateState.Ready).update.build)
        assertEquals(1, folder.listFiles()!!.size)
    }

    @Test fun `says why the installer didn't start`() = runBlocking {
        publish(10)
        val updater = updater(9) { _, _ -> throw ChatException("No installer here.") }
        updater.look()
        updater.install()
        assertEquals("No installer here.", updater.settled<UpdateState.Failed>().message)
    }

    private suspend fun refused(updater: Updater) {
        updater.look()
        assertTrue("${updater.state.value}", updater.state.value is UpdateState.Failed)
    }

    private suspend inline fun <reified T : UpdateState> Updater.settled(): T = withTimeout(10_000) { state.first { it is T } as T }

    private fun updater(build: Int, eager: Boolean = true, by: String = signer, installer: (File, Update) -> Boolean = { file, _ -> installed += file.readText(); true }) =
        Updater("0.0.1-nightly.$build", build, FILE, folder, scope, eager, from = github.url("/nightly").toString(), signer = by, installer = installer)

    private fun publish(build: Int, name: String = FILE) {
        val file = File(temp.newFolder(), name).apply { writeText(TEXT) }
        run(java("java"), System.getProperty("swarm.test.signer"), file.path, "0.0.1-nightly.$build", "$build") { it["SWARM_SIGNING_KEY"] = key }
        for (one in listOf(name, "$name.update")) release[one] = File(file.parentFile, one).readBytes()
    }

    companion object {
        private const val FILE = "swarm-windows.msi"
        private const val TEXT = "pretend this is an installer"

        @get:ClassRule @JvmStatic val keys = TemporaryFolder()
        private lateinit var key: String
        private lateinit var signer: String

        private fun java(name: String) = File(System.getProperty("java.home"), "bin/$name").path

        private fun run(vararg command: String, env: (MutableMap<String, String>) -> Unit = {}) {
            val process = ProcessBuilder(*command).redirectErrorStream(true).apply { env(environment()) }.start()
            val said = process.inputStream.readBytes().decodeToString()
            assertEquals(said, 0, process.waitFor())
        }

        @BeforeClass @JvmStatic fun makeKey() {
            val file = File(keys.root, "swarm.p12")
            run(java("keytool"), "-genkeypair", "-keystore", file.path, "-storetype", "PKCS12", "-storepass", "swarm-release", "-alias", "swarm", "-keyalg", "RSA", "-dname", "CN=Test")
            key = Base64.getEncoder().encodeToString(file.readBytes())
            val certificate = KeyStore.getInstance(file, "swarm-release".toCharArray()).getCertificate("swarm")
            signer = MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString("") { "%02x".format(it) }
        }
    }
}
