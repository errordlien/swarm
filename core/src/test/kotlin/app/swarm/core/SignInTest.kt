package app.swarm.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Against a made-up service that checks what a strict one would. */
class SignInTest {
    @get:Rule val folder = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val secrets = object : SecretStore {
        @Volatile var text: String? = null
        override fun read() = text
        override fun write(text: String) { this.text = text }
    }
    private val turn = AtomicInteger()
    private var good = ""
    private var challenge = ""
    private var redirect = ""
    private var registers = true
    private var blocked = false
    private var open = false
    private var issuer: String? = null
    private val forms = mutableListOf<HttpUrl>()
    private val service = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body?.utf8().orEmpty()
                val root = url("/").toString().trimEnd('/')
                return when (request.url.encodedPath) {
                    "/mcp" -> {
                        val ask = parse(body) as JsonObject
                        if ((request.headers["Authorization"] != "Bearer $good" || good.isEmpty()) && !(open && ask.text("method") == "tools/list")) MockResponse.Builder().code(401).setHeader("WWW-Authenticate", "Bearer resource_metadata=\"$root/.well-known/oauth-protected-resource/mcp\", scope=\"read write\"").build()
                        else if (ask.text("method") == "tools/list") MockResponse(body = "{\"jsonrpc\":\"2.0\",\"id\":${ask.text("id")},\"result\":{\"tools\":[{\"name\":\"look\"}]}}")
                        else MockResponse(body = "{\"jsonrpc\":\"2.0\",\"id\":${ask.text("id")},\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"seen with $good\"}]}}")
                    }
                    "/.well-known/oauth-protected-resource/mcp" -> MockResponse(body = "{\"resource\":\"$root/mcp\",\"authorization_servers\":[\"$root/auth\"]}")
                    "/.well-known/oauth-authorization-server/auth" -> MockResponse(body = "{\"issuer\":\"${issuer ?: "$root/auth"}\",\"authorization_endpoint\":\"$root/authorize?kept=1\",\"token_endpoint\":\"$root/token\",\"revocation_endpoint\":\"$root/revoke\"," + (if (registers) "\"registration_endpoint\":\"$root/register\"," else "") + "\"code_challenge_methods_supported\":[\"S256\"],\"authorization_response_iss_parameter_supported\":true}")
                    "/register" -> {
                        redirect = Regex("\"redirect_uris\":\\[\"([^\"]+)\"").find(body)!!.groupValues[1]
                        MockResponse(code = 201, body = "{\"client_id\":\"c1\"}")
                    }
                    "/token", "/revoke" -> {
                        val form = "http://x/?$body".toHttpUrl().also { forms += it }
                        fun field(name: String) = form.queryParameter(name)
                        val ok = field("client_id") == "c1" && field("resource") == "$root/mcp" && when (field("grant_type")) {
                            "authorization_code" -> field("code") == "code" && field("redirect_uri") == redirect && Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(field("code_verifier")!!.encodeToByteArray())) == challenge
                            "refresh_token" -> field("refresh_token") == "r${turn.get()}"
                            else -> true
                        }
                        if (field("grant_type") == "refresh_token" && blocked) MockResponse(code = 403, body = "<html>Blocked")
                        else if (!ok) MockResponse(code = 400, body = "{\"error\":\"invalid_grant\"}")
                        else { val n = turn.incrementAndGet(); good = "t$n"; MockResponse(body = "{\"access_token\":\"t$n\",\"refresh_token\":\"r$n\",\"expires_in\":3600}") }
                    }
                    else -> MockResponse(code = 404)
                }
            }
        }
        start()
    }
    private val model = MockWebServer().apply { start() }
    private val swarm by lazy { SwarmController(ChatStore(folder.root), secrets, scope, asksRoom = false) }
    private val server get() = ToolServer(id = "s", name = "Shop", url = service.url("/mcp").toString(), asks = false)
    private val browser = OkHttpClient()
    private fun visit(url: HttpUrl) = browser.newCall(Request.Builder().url(url).build()).execute().use { it.code to it.body.string() }

    /** The person, saying yes in their browser. */
    private fun agree(page: String, change: HttpUrl.Builder.() -> Unit = {}): Boolean {
        val asked = page.toHttpUrl()
        assertEquals(listOf("1", "code", "S256", "read write", service.url("/mcp").toString()), listOf("kept", "response_type", "code_challenge_method", "scope", "resource").map(asked::queryParameter))
        challenge = asked.queryParameter("code_challenge")!!
        val back = asked.queryParameter("redirect_uri")!!.toHttpUrl()
        thread {
            // Neither of these is the answer.
            assertEquals(404, visit(back.resolve("/favicon.ico")!!).first)
            assertEquals(404, visit(back.newBuilder().addQueryParameter("code", "bad").addQueryParameter("state", "guess").build()).first)
            val (status, text) = visit(back.newBuilder().addQueryParameter("code", "code").addQueryParameter("state", asked.queryParameter("state")).addQueryParameter("iss", service.url("/auth").toString()).apply(change).build())
            assertEquals(200, status)
            assertTrue("Swarm" in text)
        }
        return true
    }

    @After fun stop() { scope.cancel(); service.close(); model.close() }

    private suspend fun look(): String {
        swarm.state.first { it.loaded }
        if (swarm.state.value.settings.providers.isEmpty()) {
            model.enqueue(MockResponse(body = """{"data":[{"id":"m1"}]}"""))
            swarm.saveProvider(Provider(name = "Home", baseUrl = model.url("/v1").toString()), null)
        }
        model.enqueue(MockResponse(body = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c\",\"function\":{\"name\":\"Shop_look\",\"arguments\":\"{}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n"))
        model.enqueue(MockResponse(body = "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"))
        swarm.send("Look")
        return swarm.state.first { it.open != null && !it.replying }.open!!.path().last().steps.single().calls.single().result!!
    }

    @Test fun `signs in, keeps going, and signs out`() = runBlocking {
        swarm.state.first { it.loaded }
        swarm.saveServer(server, null) { agree(it) }
        assertEquals(listOf("look"), swarm.state.value.settings.servers.single().tools.map { it.name })
        assertEquals(0, swarm.state.value.signingIn)
        assertEquals("seen with t1", look())
        // It stops taking the first token early, so a new one is fetched by itself.
        good = "gone"
        assertEquals("seen with t2", look())
        assertTrue("t2" in secrets.text!! && "t1" !in secrets.text!!)
        assertFalse(folder.root.walk().filter { it.isFile }.any { it.name == "settings.json" && "r2" in it.readText() })

        // Something in between refused. The sign-in is still good, and works again later.
        good = "gone"
        blocked = true
        assertTrue("had a problem" in look())
        blocked = false
        assertEquals("seen with t3", look())

        // Refused for good: it says so, and forgets the sign-in.
        good = "gone"
        turn.set(9)
        assertTrue("sign in again" in look())
        assertNull(swarm.state.value.withKey.firstOrNull { it.startsWith("s") })
        // Opening it in Settings signs in again.
        swarm.saveServer(server, null) { agree(it) }
        swarm.removeServer("s")
        kotlinx.coroutines.withTimeout(5_000) { while (forms.last().queryParameter("token") == null) kotlinx.coroutines.delay(20) }
        assertEquals("r10", forms.last().queryParameter("token"))
    }

    private suspend fun fails(server: ToolServer = this.server, open: (String) -> Boolean): String {
        swarm.state.first { it.loaded }
        val problem = runCatching { swarm.saveServer(server, null, open = open) }.exceptionOrNull()
        assertTrue("$problem", problem is ChatException)
        assertTrue(swarm.state.value.settings.servers.isEmpty())
        assertEquals(0, swarm.state.value.signingIn)
        return problem!!.message!!
    }

    @Test fun `stops when something isn't right`() = runBlocking {
        assertTrue("didn't come from" in fails { page -> agree(page) { setQueryParameter("iss", "https://evil.example") } })
        assertTrue("didn't come from" in fails { page -> agree(page) { removeAllQueryParameters("iss") } })
        assertEquals("You didn't give Swarm access to Shop.", fails { page -> agree(page) { setQueryParameter("error", "access_denied") } })
        assertEquals("nothing was swapped for a token", 0, forms.size)
        issuer = "https://evil.example"
        assertTrue("didn't match" in fails { error("no page") })
        issuer = null
        registers = false
        assertTrue("client ID" in fails { error("no page") })
    }

    @Test fun `keeps the secret of someone's own app`() = runBlocking {
        registers = false
        swarm.state.first { it.loaded }
        fun yes(page: String): Boolean { redirect = page.toHttpUrl().queryParameter("redirect_uri")!!; return agree(page.toHttpUrl().newBuilder().setQueryParameter("scope", "read write").build().toString()) }
        val own = server.copy(client = OwnClient("c1"))
        swarm.saveServer(own, null, secret = " hush ", open = ::yes)
        assertEquals("hush", forms.last().queryParameter("client_secret"))
        assertTrue(swarm.hasAppSecret(own) && "hush" in secrets.text!!)
        assertFalse(folder.root.walk().filter { it.isFile }.any { "hush" in it.readText() })
        good = "gone"
        assertEquals("seen with t2", look())
        assertEquals("refreshing needs it too", "hush", forms.last().queryParameter("client_secret"))
        swarm.saveServer(own, null, again = true, open = ::yes)
        assertEquals("authorization_code" to "hush", forms.last().run { queryParameter("grant_type") to queryParameter("client_secret") })
        // It's not for another app, or a service somewhere else with the same one.
        assertFalse(swarm.hasAppSecret(own.copy(client = OwnClient("c2"))) || swarm.hasAppSecret(own.copy(id = "other")))
        swarm.removeServer("s")
        kotlinx.coroutines.withTimeout(5_000) { while ("hush" in secrets.text!!) kotlinx.coroutines.delay(20) }
    }

    @Test fun `only trusts addresses that fit`() {
        val at = "https://a.com/x/mcp".toHttpUrl()
        for (fits in listOf("https://a.com", "https://a.com/", "https://a.com/x", "https://a.com/x/mcp/")) assertTrue(fits, SignIn.covers(fits, at))
        for (not in listOf("http://a.com", "https://b.com", "https://a.com/x/m", "https://a.com:444", "a.com")) assertFalse(not, SignIn.covers(not, at))
        assertEquals(listOf("https://a.com/.well-known/k/x/mcp", "https://a.com/.well-known/k"), SignIn.wellKnown(at, "k"))
        assertEquals("a b", SignIn.parameter("Bearer error=\"x\", scope=\"a b\"", "scope"))
        assertEquals("u", SignIn.parameter("Bearer resource_metadata=u", "resource_metadata"))
        assertNull(SignIn.parameter("Bearer x_scope=\"a\"", "scope"))
    }

    @Test fun `lists servers that can be added`() {
        assertEquals(serverPresets.size, serverPresets.map { it.id }.toSet().size)
        serverPresets.forEach { preset ->
            preset.url?.let { assertTrue(it, it.startsWith("https://") && normaliseServerUrl(it) == it) }
            assertEquals(preset.name, preset.url == null, preset.example.isNotEmpty())
            assertEquals(preset.name, preset.access in setOf(ServerAccess.KEY, ServerAccess.OWN_APP), preset.setup.isNotEmpty() && preset.help != null)
        }
    }

    @Test fun `signs in where only using a tool needs it`() = runBlocking {
        open = true
        swarm.state.first { it.loaded }
        swarm.saveServer(server, null)
        assertTrue("sign in" in look())
        // This one answers without its extra scopes, as there was no refusal to read them from.
        swarm.saveServer(server, null, again = true) { page -> agree(page.toHttpUrl().newBuilder().setQueryParameter("scope", "read write").build().toString()) }
        assertEquals("seen with t1", look())
    }

    @Test fun `gives up cleanly`() = runBlocking {
        assertTrue("open your browser" in fails { false })
        // Removed while it was signing in again: it stays removed.
        swarm.saveServer(server, null, open = ::agree)
        good = "gone"; turn.set(9)
        val again = swarm.connect(server, null) { page -> swarm.removeServer("s"); agree(page) }
        assertNull(again.result())
        assertTrue(swarm.state.value.settings.servers.isEmpty())
        assertTrue(swarm.state.value.withKey.isEmpty())
        // Cancelled in the middle.
        val waiting = kotlinx.coroutines.CompletableDeferred<Unit>()
        val left = swarm.connect(server.copy(id = "n"), null) { waiting.complete(Unit) }
        waiting.await()
        left.cancel()
        swarm.state.first { it.signingIn == 0 }
        assertTrue(swarm.state.value.settings.servers.isEmpty())
    }
}
