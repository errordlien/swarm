package app.swarm.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Headers.Companion.headersOf
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The cloud drives, against small imitations made from what their documentation says. The real ones need an account. */
class CloudFoldersTest {
    private val server = MockWebServer().apply { start() }
    private val seen = mutableListOf<RecordedRequest>()
    private val renewed = mutableListOf<String?>()
    private val token: suspend (String?) -> String = { renewed += it; if (it == null) "old" else "new" }

    @After fun stop() = server.close()

    private fun answers(with: (method: String, path: String, request: RecordedRequest, body: String) -> MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                synchronized(seen) { seen += request }
                return with(request.method, request.url.encodedPath, request, request.body?.utf8().orEmpty())
            }
        }
    }
    private fun json(text: String, code: Int = 200) = MockResponse(code, headersOf("Content-Type", "application/json"), text)
    private fun base() = server.url("/").toString().trimEnd('/')
    private fun problem(work: suspend () -> Unit): String = runBlocking { try { work(); "" } catch (e: ChatException) { "${e::class.simpleName}: ${e.message}" } }

    @Test fun `reads and changes files in OneDrive`() = runBlocking {
        var tag = "c1"
        val plan = { """{"id":"P!1","name":"plan.md","size":5,"file":{},"eTag":"e-$tag","cTag":"$tag"}""" }
        answers { method, path, request, body ->
            if (request.headers["Authorization"] == "Bearer old") return@answers json("{}", 401)
            when ("$method $path") {
                "GET /me/drive/root:/Work/A%20b:" -> json("""{"id":"F1","name":"A b","folder":{}}""")
                "GET /me/drive/root:/Work/A%20b:/children" -> json("""{"value":[{"name":"plan.md"}],"@odata.nextLink":"${base()}/more"}""")
                "GET /more" -> json("""{"value":[{"name":"Sub","folder":{}}]}""")
                "GET /me/drive/root:/Work/A%20b/plan.md:" -> json(plan())
                "GET /me/drive/items/P!1/content" -> MockResponse(302, headersOf("Location", "${base()}/download"))
                "GET /download" -> MockResponse(200, body = "hello")
                "PUT /me/drive/items/P!1/content" -> if (request.headers["If-Match"] != "e-c1") json("{}", 412) else { assertEquals("bye", body); tag = "c2"; json(plan()) }
                "DELETE /me/drive/items/P!1" -> { assertEquals("e-c2", request.headers["If-Match"]); MockResponse(204) }
                "POST /me/drive/root:/Work/A%20b:/children" -> json("""{"id":"N"}""", 201)
                "PUT /me/drive/root:/Work/A%20b/New/x.md:/content" -> json("""{"id":"X","cTag":"x1"}""", 201)
                else -> json("""{"error":{"message":"nothing"}}""", 404)
            }
        }
        val files = OneDriveFiles(baseHttp, "Work/A b", token, base())
        assertEquals(listOf("plan.md" to false, "Sub" to true), files.list("").map { it.name to it.folder })
        assertTrue("old" in renewed)
        val read = files.read("plan.md", 100)
        assertEquals("hello", read.bytes.decodeToString())
        // The address it hands over gets no sign-in.
        assertNull(seen.single { it.url.encodedPath == "/download" }.headers["Authorization"])
        assertEquals("c2", files.write("plan.md", "bye".encodeToByteArray(), read.version))
        assertTrue(problem { files.write("plan.md", ByteArray(1), read.version) }.startsWith("ChangedException"))
        assertTrue(problem { files.write("plan.md", ByteArray(1), null) }.startsWith("ChangedException"))
        assertTrue(problem { files.delete("plan.md", read.version) }.startsWith("ChangedException"))
        files.delete("plan.md", "c2")
        assertEquals("x1", files.write("New/x.md", ByteArray(1), null))
        assertTrue(problem { files.read("gone.md", 100) }.contains("no file"))
        assertTrue(problem { files.read("plan.md", 3) }.contains("over"))
        // Neither can get out of the linked folder.
        assertTrue(problem { files.read("../x", 100) }.contains("outside"))
        assertTrue(problem { files.read("x:/children", 100) }.contains("can't be a name"))
    }

    @Test fun `reads and changes files in Google Drive`() = runBlocking {
        val folder = "application/vnd.google-apps.folder"
        class Item(val id: String, val name: String, val parent: String, val type: String = "text/plain", var text: String = "")
        val drive = mutableListOf(
            Item("w", "Bob's work", "root", folder), Item("p", "plan.md", "w", text = "hello"), Item("d", "Doc", "w", "application/vnd.google-apps.document"),
            Item("1", "twice", "w"), Item("2", "twice", "w"), Item("c", "PLAN.md", "w"), Item("s", "secret", "root"),
        )
        fun Item.shown() = """{"id":"$id","name":${JsonPrimitive(name)},"mimeType":"$type","modifiedTime":"t","size":"${text.length}"${if ("google" in type) "" else ""","md5Checksum":"${sha256(text.encodeToByteArray()).take(4)}""""}}"""
        answers { method, path, request, body ->
            val q = request.url.queryParameter("q")
            when {
                q != null -> {
                    val parts = Regex("'((?:[^'\\\\]|\\\\.)*)' in parents(?: and name = '((?:[^'\\\\]|\\\\.)*)')? and trashed = false").matchEntire(q)!!.groupValues.map { it.replace(Regex("\\\\(.)"), "$1") }
                    json("""{"files":[${drive.filter { it.parent == parts[1] && (parts[2].isEmpty() || it.name.equals(parts[2], ignoreCase = true)) }.joinToString { it.shown() }}]}""")
                }
                method == "GET" && path.endsWith("/export") -> MockResponse(200, body = "# Doc as ${request.url.queryParameter("mimeType")}")
                method == "GET" -> MockResponse(200, body = drive.first { it.id == path.substringAfterLast('/') }.text)
                method == "PATCH" -> drive.first { it.id == path.substringAfterLast('/') }.let { if (path.startsWith("/upload")) it.text = body else { assertEquals("""{"trashed":true}""", body); drive -= it }; json(it.shown()) }
                else -> {
                    val about = Json.parseToJsonElement(if (path.startsWith("/upload")) body.lines().first { it.startsWith("{") } else body) as JsonObject
                    val new = Item("n${drive.size}", about.text("name")!!, ((about["parents"] as JsonArray).first() as JsonPrimitive).content, about.text("mimeType") ?: "text/plain")
                    drive += new
                    json(new.shown())
                }
            }
        }
        assertTrue(problem { GoogleDriveFiles(baseHttp, "Bob's", token, base()).list("") }.contains("no folder"))
        val here = GoogleDriveFiles(baseHttp, "Bob's work", token, base())
        assertEquals(5, here.list("").size)
        val read = here.read("plan.md", 100)
        assertEquals("hello", read.bytes.decodeToString())
        val next = here.write("plan.md", "bye".encodeToByteArray(), read.version)
        assertEquals("bye", drive.first { it.id == "p" }.text)
        assertTrue(problem { here.write("plan.md", ByteArray(1), read.version) }.startsWith("ChangedException"))
        assertEquals(next, here.version("plan.md"))
        here.delete("plan.md", next)
        assertNull(here.version("plan.md"))
        val doc = here.read("Doc", 100)
        assertEquals("# Doc as text/markdown", doc.bytes.decodeToString())
        assertTrue(problem { here.write("Doc", ByteArray(1), doc.version) }.contains("not change"))
        assertTrue(problem { here.read("twice", 100) }.contains("2 things"))
        here.write("New/Deep/x.md", ByteArray(1), null)
        assertEquals(listOf("x.md"), here.list("New/Deep").map { it.name })
        assertTrue(problem { here.read("secret", 100) }.contains("no file"))
    }

    @Test fun `reads and changes files in Dropbox`() = runBlocking {
        var rev = "r1"
        val plan = { """{".tag":"file","name":"Plän.md","path_display":"/Work/Plän.md","rev":"$rev","size":5}""" }
        answers { _, path, request, body ->
            val args = Json.parseToJsonElement(request.headers["Dropbox-API-Arg"] ?: body) as? JsonObject
            when (path) {
                "/2/files/list_folder" -> if (args!!.text("path") == "/Work") json("""{"entries":[{".tag":"file","name":"Plän.md"}],"cursor":"c","has_more":true}""") else json("""{"error_summary":"path/not_found/."}""", 409)
                "/2/files/list_folder/continue" -> json("""{"entries":[{".tag":"folder","name":"Sub"}],"cursor":"c","has_more":false}""")
                "/2/files/get_metadata" -> if (args!!.text("path").equals("/Work/plän.md", ignoreCase = true)) json(plan()) else json("""{"error_summary":"path/not_found/.."}""", 409)
                "/2/files/download" -> { assertEquals("rev:r1", args!!.text("path")); MockResponse(200, body = "hello") }
                "/2/files/upload" -> {
                    val update = args!!.obj("mode")?.text("update")
                    if (update != null && update != rev) json("""{"error_summary":"path/conflict/file/."}""", 409)
                    else if (update != null) { assertEquals("/Work/Plän.md", args.text("path")); rev = "r2"; json(plan()) } else json("""{"rev":"n1"}""")
                }
                "/2/files/delete_v2" -> { assertEquals("r2" to "/Work/Plän.md", args!!.text("parent_rev") to args.text("path")); json("{}") }
                else -> json("{}", 404)
            }
        }
        val files = DropboxFiles(baseHttp, "Work", token, base(), base())
        assertEquals(listOf("Plän.md" to false, "Sub" to true), files.list("").map { it.name to it.folder })
        val read = files.read("plän.md", 100)
        assertEquals("hello", read.bytes.decodeToString())
        assertEquals("r2", files.write("plän.md", ByteArray(1), read.version))
        assertTrue(problem { files.write("plän.md", ByteArray(1), read.version) }.startsWith("ChangedException"))
        assertEquals("n1", files.write("New/x.md", ByteArray(1), null))
        files.delete("plän.md", "r2")
        assertTrue(problem { files.list("gone") }.contains("no folder"))
    }

    @Test fun `signs in to a cloud drive, and says so when it runs out`() = runBlocking {
        val asked = mutableListOf<Pair<String, String>>()
        var dead = false
        // Stands in for the sign-in services, whose addresses are fixed.
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val form = okio.Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
            asked += chain.request().url.toString() to form
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("").code(if (dead) 400 else 200)
                .body((if (dead) """{"error":"invalid_grant"}""" else """{"access_token":"a${asked.size}","refresh_token":"r","expires_in":3600}""").toResponseBody("application/json".toMediaType())).build()
        }.build()
        val kept = mutableMapOf<String, Tokens?>()
        val signIn = SignIn(http, kept::get, { id, tokens -> kept[id] = tokens })
        for (service in CloudService.entries) {
            val tokens = signIn.cloud(service, "my-app", "shh".takeIf { service.secret }, write = false) { page ->
                val url = page.toHttpUrl()
                assertEquals("S256", url.queryParameter("code_challenge_method"))
                assertFalse("asks only to read", url.queryParameter("scope")!!.let { "ReadWrite" in it || ".write" in it || it.endsWith("auth/drive") })
                val back = url.queryParameter("redirect_uri")!!.toHttpUrl()
                Thread { OkHttpClient().newCall(Request.Builder().url(back.newBuilder().addQueryParameter("state", url.queryParameter("state")).addQueryParameter("code", "c0de").build()).build()).execute().close() }.start()
                true
            }
            val (to, form) = asked.last()
            assertEquals(service.token, to)
            assertTrue("code=c0de" in form && "code_verifier=" in form && ("client_secret=shh" in form) == service.secret)
            kept["x"] = tokens
            val asServer = ToolServer("x", service.title, service.api)
            assertEquals(tokens.access, signIn.access(asServer))
            assertEquals("a${asked.size + 1}", signIn.renew(asServer, tokens.access))
        }
        dead = true
        assertNull(signIn.renew(ToolServer("x", "Dropbox", CloudService.DROPBOX.api), kept["x"]!!.access))
        assertNull(kept["x"])
    }
}
