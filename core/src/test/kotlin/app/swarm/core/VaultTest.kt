package app.swarm.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

class VaultTest {
    @get:Rule val folder = TemporaryFolder()
    private val token = "pst_abcdefgh12345::KEYkey12345="
    private val secret = "s3cret/\"pass word\"+1"

    private fun args(vararg all: Pair<String, String>) = JsonObject(all.associate { it.first to JsonPrimitive(it.second) })

    /** Stands in for Proton's tool. It writes down what it was asked, and what it could see. */
    private fun tool(list: String = LIST): File {
        assumeFalse("A shell script", System.getProperty("os.name").startsWith("Windows"))
        val dir = folder.newFolder()
        File(dir, "secret").writeText(secret)
        File(dir, "view").writeText("""{"item":{"id":"-i1","share_id":"s1","content":{"title":"GitHub","note":"","content":{"Login":{"email":"me@x.org","username":"","password":${JsonPrimitive(secret)},"urls":["https://github.com/login"],"totp_uri":"otpauth://x"}}}}}""")
        File(dir, "list").writeText(list)
        return File(dir, "pass-cli").apply {
            writeText("""#!/bin/sh
d="$dir"
echo "${'$'}* | ${'$'}PROTON_PASS_AGENT_REASON" >> "${'$'}d/log"
env > "${'$'}d/env"
case "${'$'}*" in
  login) [ "${'$'}PROTON_PASS_PERSONAL_ACCESS_TOKEN" = "$token" ] || { echo "Error: invalid token ${'$'}PROTON_PASS_PERSONAL_ACCESS_TOKEN" >&2; exit 1; }; touch "${'$'}PROTON_PASS_SESSION_DIR/in"; exit;;
esac
[ -f "${'$'}PROTON_PASS_SESSION_DIR/in" ] || { echo "Error: not logged in" >&2; exit 1; }
[ -f "${'$'}d/ended" ] && { rm "${'$'}d/ended"; echo "Error: session expired" >&2; exit 1; }
case "${'$'}*" in
  "vault list"*) echo '{"vaults":[{"name":"For Swarm","vault_id":"v1","share_id":"s1"}]}';;
  "item list --share-id"*) cat "${'$'}d/list";;
  "item list"*) cat "${'$'}d/all" 2>/dev/null || { echo "Error: no default vault" >&2; exit 1; };;
  "item totp"*) echo '{"totp":"123 456"}';;
  *--field=password) cat "${'$'}d/secret"; echo;;
  *--field=*) echo "Error: field does not exist" >&2; exit 1;;
  "item view"*) cat "${'$'}d/view";;
esac
""")
            setExecutable(true)
        }
    }

    private fun File.log() = File(parentFile, "log").readLines()

    @Test fun `signs in, lists without secrets, and opens one login`() = runBlocking {
        val tool = tool()
        val pass = ProtonPass(folder.newFolder(), program = tool)
        assertEquals(2, pass.check(token) {})
        val (hub, note) = pass.items(token)
        assertEquals(listOf("GitHub", "For Swarm", "me@x.org", listOf("https://github.com/login")), listOf(hub.title, hub.vault, hub.user, hub.sites))
        assertFalse(note.login)
        val login = pass.login(token, hub, "Swarm: sign in")
        assertEquals(listOf("me@x.org", secret, true), listOf(login.user, login.password, login.hasCode))
        assertFalse(secret in "$login")
        assertEquals("123456", pass.code(token, hub, "x"))
        assertEquals(secret, pass.field(token, hub, "password", "x"))
        assertEquals(secret, pass.read(token, "pass://For Swarm/GitHub/password", "x"))
        assertEquals(secret, pass.read(token, "pass://for swarm/github/password", "x"))
        for (wrong in listOf("pass://GitHub", "pass://For Swarm/GitLab/password", "pass://Mine/GitHub/password")) assertThrows(wrong, ChatException::class.java) { runBlocking { pass.read(token, wrong, "x") } }
        // Ids can start with a dash, and the token is never where other programs can see it.
        assertTrue("item view --share-id=s1 --item-id=-i1 --output json | Swarm: sign in" in tool.log())
        assertTrue(tool.log().none { "pst_" in it })
        val env = File(tool.parentFile, "env").readText()
        assertFalse("pst_" in env)
        assertFalse("JAVA" in env)
        val dir = File(env.lines().first { it.startsWith("PROTON_PASS_SESSION_DIR=") }.substringAfter('='))
        assertTrue(dir.isDirectory)
        // Signs in again when Proton ended it.
        File(tool.parentFile, "ended").createNewFile()
        assertEquals(secret, pass.field(token, hub, "password", "x"))
        assertEquals(2, tool.log().count { it.startsWith("login") })
        pass.close()
        assertEquals(emptyList<File>(), listOf(dir).filter { it.exists() && it.list()!!.isNotEmpty() })
    }

    @Test fun `says what's wrong without giving the token away`() = runBlocking {
        val bad = "pst_wrongwrong::wrongwrong"
        val pass = ProtonPass(folder.newFolder(), program = tool())
        val e = assertThrows(ChatException::class.java) { runBlocking { pass.check(bad) {} } }
        assertTrue(e.message!!, "didn't accept" in e.message!! && bad !in e.message!!)
    }

    @Test fun `finds entries that were shared one by one`() = runBlocking {
        val tool = tool()
        // The first is in the vault too, and the other only here.
        File(tool.parentFile, "all").writeText("""{"items":[{"id":"-i1","share_id":"s1","content":{"title":"GitHub"}},{"id":"i9","share_id":"s9","content":{"title":"Mail"}}]}""")
        val pass = ProtonPass(folder.newFolder(), program = tool)
        assertEquals(listOf("GitHub" to "For Swarm", "A note" to "For Swarm", "Mail" to "Shared"), pass.items(token).map { it.title to it.vault })
        assertEquals(secret, pass.read(token, "pass://Shared/Mail/password", "x"))
        assertTrue(tool.log().any { it.startsWith("item view --share-id=s9 --item-id=i9 --field=password") })
    }

    @Test fun `finds the token in Proton's note for agents`() {
        assertEquals(token, ProtonPass.tokenIn("Run `PROTON_PASS_PERSONAL_ACCESS_TOKEN=\"$token\" pass-cli login`.\nAgain: $token"))
        assertNull(ProtonPass.tokenIn("hunter2"))
        assertNull(ProtonPass.tokenIn("$token pst_another123::another123"))
    }

    @Test fun `downloads the tool and checks it`() = runBlocking {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"))
        val script = tool().readBytes()
        var hash = MessageDigest.getInstance("SHA-256").digest(script).joinToString("") { "%02x".format(it) }
        MockWebServer().use { server ->
            server.start()
            val at = server.url("/pass-cli").toString()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = if (request.url.encodedPath.endsWith(".json")) {
                    val one = """{"url":"$at/1/pass-cli","hash":"$hash"}"""
                    MockResponse.Builder().body("""{"passCliVersions":{"urls":{"linux":{"x86_64":$one,"aarch64":$one},"macos":{"aarch64":$one,"x86_64":$one}}}}""").build()
                } else MockResponse.Builder().body(okio.Buffer().write(script)).build()
            }
            val dir = folder.newFolder()
            val right = hash
            hash = "0".repeat(64)
            val e = assertThrows(ChatException::class.java) { runBlocking { ProtonPass(dir, OkHttpClient(), versions = "$at/versions.json").check(token) {} } }
            assertTrue(e.message!!, "damaged" in e.message!!)
            assertEquals(emptyList<String>(), dir.list()!!.toList())
            hash = right
            val pass = ProtonPass(dir, OkHttpClient(), versions = "$at/versions.json")
            assertEquals(2, pass.check(token) {})
            val asked = server.requestCount
            pass.items(token, fresh = true)
            assertEquals(asked, server.requestCount)
            pass.close()
        }
    }

    @Test fun `hides secrets however they're written`() {
        var now = 0L
        val veil = Veil { now }
        veil.add(secret)
        veil.add("-----BEGIN KEY-----\nAAAABBBBCCCCDDDD\nEEEEFFFFGGGG\n-----END KEY-----")
        veil.add("123456", forMs = 1_000)
        veil.add("abc")
        val said = listOf(secret, JsonPrimitive(secret).toString(), java.net.URLEncoder.encode(secret, "UTF-8"), java.util.Base64.getEncoder().encodeToString(secret.encodeToByteArray()), "x AAAABBBBCCCCDDDD y", "code 123456")
        said.forEach { assertTrue(it, Veil.MARK in veil.hide(it)) }
        assertEquals("abc -----BEGIN KEY-----", veil.hide("abc -----BEGIN KEY-----"))
        assertFalse(secret in veil.hide(buildJsonObject { put("content", "it's $secret") }).text("content")!!)
        now = 2_000
        assertEquals("code 123456", veil.hide("code 123456"))
    }

    @Test fun `only fits the site a login is for`() {
        fun fits(saved: String, page: String) = fits(listOf(saved), page.toHttpUrl())
        assertTrue(fits("https://github.com/login", "https://github.com/session"))
        assertTrue(fits("github.com", "https://www.github.com/"))
        assertTrue(fits("https://example.com.au", "https://accounts.example.com.au/"))
        assertTrue(fits("http://192.168.1.5:8080", "http://192.168.1.5:8080/login"))
        assertFalse(fits("https://github.com", "https://github.com.evil.example/"))
        assertFalse(fits("https://github.com", "http://github.com/"))
        assertFalse(fits("http://github.com", "http://github.com/"))
        assertFalse(fits("https://one.com.au", "https://two.com.au/"))
        assertFalse(fits("https://me.github.io", "https://you.github.io/"))
        assertFalse(fits("https://192.168.1.5", "https://192.168.1.6/"))
        assertFalse(fits("https://192.168.1.5", "https://192.168.1.5:8443/"))
        assertFalse(fits("https://github.com", "https://github.com:8443/"))
        assertFalse(fits("", "https://github.com/"))
    }

    private class Page(var at: String) : SecretFields {
        val filled = mutableListOf<String>()
        override suspend fun originOf(spot: String) = at
        override suspend fun fillSecret(spot: String, value: String, origin: String) { if (origin != at) throw ChatException("It moved."); filled += "$spot=$value" }
        override val onServer = false
    }

    @Test fun `fills in a login where it belongs, and says nothing secret`() = runBlocking {
        val vault = Vault(ProtonPass(folder.newFolder(), program = tool()), { token })
        val id = vault.findTool().run(args("search" to "github.com")).text.let { assertFalse(it, secret in it); Regex("id (\\w+)").find(it)!!.groupValues[1] }
        val page = Page("https://github.com")
        val tool = fillLoginTool(vault, page)
        val call = args("login" to id, "username" to "e1", "password" to "e2", "code" to "e3")
        val doubt = tool.doubt!!(call, false)!!
        assertEquals(listOf("$id https://github.com"), doubt.covers)
        assertTrue(doubt.why!!, "https://github.com" in doubt.why!!)
        val done = tool.run(call)
        assertFalse(done.text, done.failed || secret in done.text)
        assertEquals(listOf("e1=me@x.org", "e2=$secret", "e3=123456"), page.filled)
        page.filled.clear()
        // It moved on while the person was deciding.
        tool.doubt!!(call, false)
        page.at = "https://gist.github.com"
        assertTrue(tool.run(call).failed)
        page.at = "https://github.example"
        tool.doubt!!(call, false)
        assertTrue(tool.run(call).let { it.failed && "is saved for" in it.text })
        assertEquals(emptyList<String>(), page.filled)
    }

    @Test fun `hands a command its secrets and hides them in what it prints`() = runBlocking {
        val vault = Vault(ProtonPass(folder.newFolder(), program = tool()), { token })
        val id = vault.items().first().id
        val dir = folder.newFolder()
        val tool = commandTool(listOf(Mount("", "", "", readOnly = false, LocalFiles(dir), dir)), named = false, vault)
        val call = args("command" to "echo \"got \$KEY\"; printf %s \"\$KEY\" > kept", "secrets" to "KEY=$id/password")
        val doubt = tool.doubt!!(call, false)!!
        assertTrue(doubt.why!!, "password of \"GitHub\" (as KEY)" in doubt.why!!)
        assertFalse(tool.covers(call) == tool.covers(args("command" to call.text("command")!!)))
        val said = vault.veil.hide(tool.run(call).text)
        assertEquals("got ${Veil.MARK}", said)
        assertEquals(secret, File(dir, "kept").readText())
        // Cut in the middle, so only half of it could be recognised.
        val long = tool.run(args("command" to "head -c 13990 /dev/zero | tr '\\0' x; echo \"\$KEY\"; head -c 20000 /dev/zero | tr '\\0' y", "secrets" to "KEY=$id/password")).text
        assertFalse(secret.take(6) in long)
        assertTrue(tool.run(args("command" to "true", "secrets" to "KEY=password")).failed)
        assertThrows(ChatException::class.java) { runBlocking { tool.run(args("command" to "true", "secrets" to "KEY=$id/nothing")) } }
        Unit
    }

    @Test fun `a whole chat never has the secret in it`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val secrets = object : SecretStore { @Volatile var text: String? = null; override fun read() = text; override fun write(text: String) { this.text = text } }
        val root = folder.newFolder()
        val script = tool()
        val swarm = SwarmController(ChatStore(root), secrets, scope, asksRoom = false, computer = { computerTools(it) }, passwords = ProtonPass(folder.newFolder(), program = script))
        suspend fun until(test: (SwarmState) -> Boolean) = withTimeout(10_000) { swarm.state.first(test) }
        fun calls(name: String, args: JsonObject) = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c0\",\"function\":{\"name\":\"$name\",\"arguments\":${JsonPrimitive(args.toString())}}}]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n")
        suspend fun asking(step: Int) = until { s -> s.open?.path()?.last()?.steps?.getOrNull(step)?.calls?.first()?.asking == true }.open!!.path().last()
        MockWebServer().use { server ->
            server.start()
            until { it.loaded }
            server.enqueue(MockResponse(body = """{"data":[{"id":"m1"}]}"""))
            swarm.saveProvider(Provider(name = "Home", baseUrl = server.url("/v1").toString()), "k")
            swarm.connectVault("hunter2")
            assertTrue("access token" in swarm.state.value.vaultNote!!)
            swarm.connectVault("Use $token please")
            assertEquals(2, until { it.settings.vault != null }.settings.vault)
            val work = folder.newFolder("work")
            swarm.workIn(work.path)
            val id = shortId("s1/-i1")
            server.enqueue(calls("find_login", args("search" to "github")))
            server.enqueue(calls("run_command", args("command" to "echo \"\$KEY\" | tee .env", "secrets" to "KEY=$id/password")))
            server.enqueue(calls("read_file", args("path" to ".env")))
            server.enqueue(calls("write_file", args("path" to ".env", "content" to "A=1\n${Veil.MARK}")))
            server.enqueue(MockResponse(body = "data: {\"choices\":[{\"delta\":{\"content\":\"done\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"))
            swarm.send("Go")
            val asked = asking(1)
            assertTrue(asked.steps[1].calls[0].why!!, "\"GitHub\"" in asked.steps[1].calls[0].why!!)
            swarm.answer(asked, 1, 0, Answer.ONCE)
            val done = until { it.open != null && !it.replying }.open!!
            val results = done.path().last().steps.map { it.calls.single().result!! }
            assertTrue(results[0], id in results[0])
            assertEquals(Veil.MARK, results[1].trim())
            assertTrue(results[2], Veil.MARK in results[2])
            assertTrue(results[3], "Nothing was done" in results[3])
            assertEquals(secret, File(work, ".env").readText().trim())
            val sent = List(server.requestCount) { server.takeRequest().body?.utf8().orEmpty() }
            val escaped = JsonPrimitive(secret).toString().removeSurrounding("\"")
            assertTrue(sent.none { secret in it || escaped in it || token in it })
            swarm.close()
            assertTrue(root.walk().filter { it.isFile }.none { f -> f.readText().let { secret in it || escaped in it || token in it } })
            assertTrue(token in secrets.text!!)
            swarm.disconnectVault()
            withTimeout(5_000) { while (token in secrets.text!!) delay(20) }
        }
        scope.cancel()
    }

    private companion object {
        const val LIST = """{"items":[{"id":"-i1","share_id":"s1","content":{"title":"GitHub","content":{"Login":{"email":"me@x.org","username":"","urls":["https://github.com/login"]}}}},{"id":"i2","share_id":"s1","content":{"title":"A note","content":"Note"}}],"folders":[]}"""
    }
}
