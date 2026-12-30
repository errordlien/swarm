package app.swarm.core

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsParameters
import com.sun.net.httpserver.HttpsServer
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.KeyStore
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import kotlin.concurrent.thread

/** What Swarm really offers when it connects, so an update that drops post-quantum key exchange is noticed. */
class PostQuantumTlsTest {
    private fun visit(url: String, http: OkHttpClient) = http.newCall(Request.Builder().url(url).build()).execute().use { it.code }

    @Test fun `offers post-quantum key exchange, and the usual one`() {
        val groups = groupsOf { visit(it, baseHttp) }
        assertTrue("offered $groups", X25519_MLKEM768 in groups)
        assertTrue("offered $groups", X25519 in groups)
    }

    /** The certificate is signed by an authority, like a real one: Java skips checks on one that's trusted by itself. */
    @Test fun `still checks certificates`() {
        val dir = Files.createTempDirectory("swarm-tls").toFile()
        val (keys, authority) = signedCertificate(dir, "san=ip:127.0.0.1")
        val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, PASSWORD) }
        val context = SSLContext.getInstance("TLS").apply { init(keyManagers.keyManagers, null, null) }
        // Windows tries localhost at ::1 first, where nothing listens.
        val trusting = OkHttpClient.Builder().postQuantum(authority).dns { listOf(InetAddress.getByName("127.0.0.1")) }.build()
        try {
            // They describe the certificate to the trust manager differently.
            for (version in listOf("TLSv1.3", "TLSv1.2")) {
                val server = HttpsServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
                server.httpsConfigurator = object : HttpsConfigurator(context) {
                    override fun configure(params: HttpsParameters) = params.setSSLParameters(context.defaultSSLParameters.apply { protocols = arrayOf(version) })
                }
                server.createContext("/") { it.sendResponseHeaders(204, -1); it.close() }
                server.start()
                try {
                    val port = server.address.port
                    assertEquals(version, 204, visit("https://127.0.0.1:$port/", trusting))
                    // Trusted certificate, wrong name.
                    assertThrows(version, SSLException::class.java) { visit("https://localhost:$port/", trusting) }
                    // Right name, but no authority we know signed it.
                    assertThrows(version, SSLException::class.java) { visit("https://127.0.0.1:$port/", baseHttp) }
                } finally {
                    server.stop(0)
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    /** A server's key and certificate, and a trust store with the authority that signed it. */
    private fun signedCertificate(dir: File, san: String): Pair<KeyStore, KeyStore> {
        val file = dir.resolve("keys.p12")
        fun generate(alias: String, vararg options: String) {
            val process = ProcessBuilder(
                File(System.getProperty("java.home"), "bin/keytool").path, "-genkeypair", "-alias", alias,
                "-keyalg", "EC", "-dname", "CN=$alias", "-storetype", "PKCS12",
                "-keystore", file.path, "-storepass", String(PASSWORD), *options,
            ).redirectErrorStream(true).start()
            val output = process.inputStream.readBytes().decodeToString()
            assertEquals(output, 0, process.waitFor())
        }
        generate("authority", "-ext", "bc:c")
        generate("server", "-ext", san, "-signer", "authority")
        val all = KeyStore.getInstance("PKCS12")
        file.inputStream().use { all.load(it, PASSWORD) }
        fun store() = KeyStore.getInstance("PKCS12").apply { load(null, null) }
        val keys = store().apply {
            setKeyEntry("server", all.getKey("server", PASSWORD), PASSWORD, all.getCertificateChain("server"))
        }
        val authority = store().apply { setCertificateEntry("authority", all.getCertificate("authority")) }
        return keys to authority
    }

    /** Runs [request] against a socket that reads one ClientHello and hangs up. */
    private fun groupsOf(request: (String) -> Unit): List<Int> {
        ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { server ->
            val hello = CompletableFuture.supplyAsync {
                server.accept().use { supportedGroups(DataInputStream(it.getInputStream())) }
            }
            // Fails, since nothing answers. Only what it sent matters.
            thread(isDaemon = true) { runCatching { request("https://127.0.0.1:${server.localPort}/") } }
            return hello.get(10, TimeUnit.SECONDS)
        }
    }

    /** The key exchanges a ClientHello offers (RFC 8446, 4.2.7). */
    private fun supportedGroups(input: DataInputStream): List<Int> {
        assertEquals("handshake record", 22, input.readUnsignedByte())
        input.readUnsignedShort()
        val hello = ByteBuffer.wrap(ByteArray(input.readUnsignedShort()).also(input::readFully))
        fun u16() = hello.getShort().toInt() and 0xffff
        fun skip(count: Int) { hello.position(hello.position() + count) }
        skip(4 + 2 + 32) // handshake header, version, random
        skip(hello.get().toInt() and 0xff) // session id
        skip(u16()) // cipher suites
        skip(hello.get().toInt() and 0xff) // compression methods
        val end = u16() + hello.position()
        while (hello.position() < end) {
            val type = u16()
            val length = u16()
            if (type != SUPPORTED_GROUPS) {
                skip(length)
                continue
            }
            val groupsEnd = u16() + hello.position()
            return buildList {
                while (hello.position() < groupsEnd) add(u16())
            }
        }
        return emptyList()
    }

    private companion object {
        const val SUPPORTED_GROUPS = 10
        const val X25519 = 0x001d
        const val X25519_MLKEM768 = 0x11ec
        val PASSWORD = "swarm-test".toCharArray()
    }
}
