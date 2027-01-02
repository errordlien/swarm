package app.swarm.server

import app.swarm.core.Outbound
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.ZoneId

/** What the page asks the server, as a browser would. The homeserver never answers. */
class PageTest {
    @get:Rule val root = TemporaryFolder()
    private val http = OkHttpClient()
    private lateinit var server: Server
    private var cookie = ""
    // A server's rules about addresses are for everything in the process, other tests too.
    private val refuse = Outbound.refuse
    private val shortcut = Outbound.shortcut

    private fun call(path: String, body: ByteArray, type: String = "application/json", vararg headers: Pair<String, String>): Pair<Int, JsonObject> {
        val ask = Request.Builder().url("http://127.0.0.1:${server.port}$path").header("Cookie", cookie).post(body.toRequestBody(type.toMediaType()))
        headers.forEach { (name, value) -> ask.header(name, value) }
        return http.newCall(ask.build()).execute().use { answer ->
            answer.header("Set-Cookie")?.let { cookie = it.substringBefore(';') }
            answer.code to (parseObject(answer.body.string()) ?: JsonObject(emptyMap()))
        }
    }

    private fun page(what: String, body: String = "{}", type: String = "application/json", vararg headers: Pair<String, String>) = call("${Config.PATH}/api/$what", body.encodeToByteArray(), type, *headers)
    private fun done(what: String, body: String = "{}") = page(what, body).let { (code, answer) -> assertEquals("$what: $answer", 200, code); answer }
    private fun memories() = done("memories").list("all").orEmpty().map { it as JsonObject }

    @Before fun start() {
        server = Server(Config(root.root, 0, "x", "http://localhost/".toHttpUrl(), "http://127.0.0.1:9/".toHttpUrl(), null, null, "as", "hs", "admin", "master", "swarm", false, ZoneId.of("Australia/Brisbane")))
        val link = call("/internal/ticket", """{"user":"@a:x"}""".encodeToByteArray(), headers = arrayOf("Authorization" to "Bearer admin")).second.text("url")!!
        assertEquals(200, page("enter", """{"ticket":"${link.substringAfter("#t=")}"}""").first)
    }

    @After fun stop() {
        server.stop()
        Outbound.refuse = refuse
        Outbound.shortcut = shortcut
    }

    @Test fun `memories can be added, changed, searched for in an answer and deleted`() {
        done("memory", """{"text":"Lives in Brisbane","core":true}""")
        done("memories/add", """{"texts":["Likes tea","Has a dog"]}""")
        val all = memories()
        assertEquals(setOf("Lives in Brisbane", "Likes tea", "Has a dog"), all.map { it.text("text") }.toSet())
        assertEquals(listOf("Lives in Brisbane"), all.filter { it.flag("core") == true }.map { it.text("text") })
        val (tea, dog) = listOf("Likes tea", "Has a dog").map { t -> all.first { it.text("text") == t }.text("id") }

        done("memory", """{"id":"$tea","text":"Likes coffee"}""")
        done("memories/always", """{"ids":["$tea","$dog"],"on":true}""")
        assertTrue(memories().all { it.flag("core") == true })
        done("memories/remove", """{"ids":["$dog"]}""")
        assertEquals(setOf("Lives in Brisbane", "Likes coffee"), memories().map { it.text("text") }.toSet())
        assertEquals(400, page("memory", """{"text":"${"a".repeat(501)}"}""").first)

        // Said again, it's the same one, and may be for every chat now.
        done("memory", """{"text":"Lives in Brisbane","core":false}""")
        assertEquals(listOf(false), memories().filter { it.text("text") == "Lives in Brisbane" }.map { it.flag("core") })

        // Only what's new, with what may be secret first.
        val found = page("memories/find", "- Likes coffee\n- Has a boat\n- My password is x", "application/octet-stream").second.list("found")!!.map { it as JsonObject }
        assertEquals(listOf("My password is x" to true, "Has a boat" to false), found.map { it.text("text") to it.flag("twice") })
        assertEquals(400, page("memories/find?name=conversations.json", "[]", "application/octet-stream").first)
    }

    @Test fun `nothing is taken from another site, or from who isn't signed in`() {
        assertEquals(403, page("memories/find", "- a", "application/octet-stream", "Origin" to "https://evil.example").first)
        assertEquals(403, page("memories", headers = arrayOf("Sec-Fetch-Site" to "cross-site")).first)
        assertEquals(415, page("memories/find", "- a", "text/plain").first)
        cookie = ""
        listOf("memories" to "application/json", "memories/find" to "application/octet-stream").forEach { (what, type) -> assertEquals(what, 401, page(what, type = type).first) }
        assertFalse(call("/internal/ticket", "{}".encodeToByteArray()).first == 200)
    }
}
