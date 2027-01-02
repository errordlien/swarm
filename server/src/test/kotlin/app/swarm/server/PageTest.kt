package app.swarm.server

import app.swarm.core.Outbound
import com.sun.net.httpserver.HttpServer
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
import java.net.InetSocketAddress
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

    /** What a tab is told next, as if nothing stayed open in between. */
    private fun told(live: String, n: Int): JsonObject = http.newCall(Request.Builder().url("http://127.0.0.1:${server.port}${Config.PATH}/api/live?once=1&id=$live&n=$n").header("Cookie", cookie).build()).execute().use { assertEquals(200, it.code); parseObject(it.body.string())!! }
    private fun place(live: String) = (told(live, 0)["is"] as JsonObject).let { (it["v"] as JsonObject)["place"] as JsonObject }
    private fun get(path: String) = http.newCall(Request.Builder().url("http://127.0.0.1:${server.port}${Config.PATH}/$path").header("Cookie", cookie).build()).execute().use { Triple(it.code, it.headers, it.body.string()) }

    @Test fun `each tab has its own place, and hears only what's new`() {
        val (one, two) = listOf("1", "2").map { it.repeat(32) }
        val first = told(one, 0); told(two, 0)
        assertEquals(true, first.flag("first"))
        done("open/solo", """{"live":"$one","on":true}""")
        assertEquals(true, place(one).flag("solo"))
        assertFalse(place(two).flag("solo") == true)
        // It went on from the last one, so it only gets what's different.
        val n = told(two, 0)["n"].toString().toInt()
        done("memory", """{"text":"Likes tea"}""")
        val next = told(two, n)
        assertFalse(next.flag("first") == true)
        assertTrue(next.toString().length < 500)
        // One that isn't known, or is someone else's, can't do anything.
        assertEquals(409, page("open/solo", """{"live":"${"3".repeat(32)}","on":true}""").first)
        assertEquals(400, page("open/lead", """{"live":"$one"}""").first)
    }

    @Test fun `files go in and out without the browser running any of them`() {
        val page = "<script>alert(1)</script>"
        val (code, file) = page("attach?name=a.html", page, "application/octet-stream")
        assertEquals(200, code)
        val id = file.text("id")!!
        val (found, headers, text) = get("api/file?id=$id&name=a.html")
        assertEquals(200, found); assertEquals(page, text)
        assertTrue(headers["Content-Disposition"].orEmpty().startsWith("attachment"))
        assertEquals("nosniff", headers["X-Content-Type-Options"])
        assertEquals("application/octet-stream", headers["Content-Type"])
        // Only pictures are shown.
        assertEquals(404, get("api/file?id=$id&show=1").first)
        assertEquals(404, get("api/file?id=${"0".repeat(64)}&name=a").first)
        assertFalse(get("api/file?id=../settings.json&name=a").first == 200)
        cookie = ""
        assertEquals(401, get("api/file?id=$id&name=a.html").first)
        assertEquals(401, get("api/live?once=1&id=${"1".repeat(32)}&n=0").first)
    }

    private fun put(what: String, name: String, id: String, bytes: String, more: String = "") = page("project-file?as=$what&id=$id&name=$name$more", bytes, "application/octet-stream")
    private fun state() = told("1".repeat(32), 0)["is"].let { ((it as JsonObject)["v"] as JsonObject) }

    @Test fun `a project is made and changed a piece at a time`() {
        val id = done("project/save", """{"name":" Shed ","goal":"Dry by\nwinter","group":"Home","instructions":"Keep it cheap"}""").text("id")!!
        fun row() = (state()["projects"] as JsonObject)[id] as JsonObject
        fun now() = done("project", """{"id":"$id"}""")
        assertEquals(listOf("Shed", "Dry by winter", "Home"), listOf("name", "goal", "group").map { row().text(it) })
        val before = row()["rev"]
        done("project/save", """{"id":"$id","memory":false}""")
        assertFalse(row()["rev"] == before)
        // What wasn't said stays as it was.
        assertEquals("Keep it cheap", now().text("instructions"))
        fun repos() = (now()["repos"] as kotlinx.serialization.json.JsonArray).map { (it as JsonObject).text("name") }
        listOf("me/shed", "https://github.com/Me/Shed", "me/roof").forEach { done("project/repo", """{"id":"$id","name":"$it","on":true}""") }
        assertEquals(listOf("me/shed", "me/roof"), repos())
        done("project/repo", """{"id":"$id","name":"ME/shed"}""")
        assertEquals(listOf("me/roof"), repos())
        assertEquals(400, page("project/repo", """{"id":"$id","name":"a shed","on":true}""").first)
        // GitHub isn't added, so there are none to pick from.
        page("project/repos", "{}").let { (code, text) -> assertEquals(400, code); assertTrue("$text", "GitHub" in "$text") }
        assertEquals(false, now().flag("memory"))
        assertEquals(400, page("project/save", """{"name":" "}""").first)
        assertEquals(400, page("project/save", """{"id":"nope","name":"x"}""").first)

        assertEquals(200, put("file", "a.txt", id, "hi").first)
        val file = now().list("files")!!.single() as JsonObject
        assertEquals("a.txt", file.text("name"))
        done("project/file/remove", """{"id":"$id","file":"${file.text("id")}"}""")
        assertEquals(0, now().list("files")!!.size)

        done("project/delete", """{"id":"$id"}""")
        assertEquals(400, page("project", """{"id":"$id"}""").first)
        assertEquals(400, put("file", "a.txt", id, "hi").first)
    }

    @Test fun `a project's documents keep their earlier versions`() {
        val id = done("project/save", """{"name":"Shed"}""").text("id")!!
        fun doc() = done("project", """{"id":"$id"}""").list("docs")!!.single() as JsonObject
        done("doc/save", """{"id":"$id","name":"plan.md","text":"# One <script>","new":true}""")
        val first = doc().text("file")
        assertFalse(done("doc", """{"id":"$id","name":"plan.md"}""")["blocks"].toString().contains("<script>"))
        assertEquals("UPDATED", put("doc", "plan.md", id, "# Two").second.text("how"))
        assertEquals("# One <script>", done("doc", """{"id":"$id","name":"plan.md","file":"$first"}""").text("text"))
        // Only this document's own versions, not any file there is.
        assertEquals(400, page("doc", """{"id":"$id","name":"plan.md","file":"${"0".repeat(64)}"}""").first)
        done("doc/restore", """{"id":"$id","name":"plan.md","file":"$first"}""")
        assertEquals("# One <script>", done("doc", """{"id":"$id","name":"plan.md"}""").text("text"))
        assertEquals(400, put("doc", "x.exe", id, "hi").first)
        done("doc/delete", """{"id":"$id","name":"plan.md"}""")
        assertEquals(400, page("doc", """{"id":"$id","name":"plan.md"}""").first)
    }

    @Test fun `a project can have its own version of an instruction file`() {
        val id = done("project/save", """{"name":"Shed"}""").text("id")!!
        fun guides(of: String? = null) = done("guides", of?.let { """{"id":"$it"}""" } ?: "{}").list("guides")!!.map { it as JsonObject }
        val care = guides().first { it.text("name") == "Care" }
        done("guide/save", """{"id":"$id","guide":"${care.text("id")}","name":"Care","text":"Be quick"}""")
        assertEquals("Be quick", guides(id).first { it.text("name") == "Care" }.text("text"))
        assertEquals(care.text("text"), guides().first { it.text("name") == "Care" }.text("text"))
        done("guide/drop", """{"id":"$id","guide":"${care.text("id")}"}""")
        assertEquals(care.text("text"), guides(id).first { it.text("name") == "Care" }.text("text"))
        done("guide/switch", """{"guide":"${care.text("id")}","on":false}""")
        assertEquals(false, guides().first { it.text("name") == "Care" }.flag("on"))
    }

    @Test fun `channels and watches can be set up, paused and deleted`() {
        val id = done("project/save", """{"name":"Health","channel":true}""").text("id")!!
        val watch = """"id":"$id","task":"Look at the news","start":"2030-01-01T07:00","repeat":"WEEKLY","days":["MON","FRI"]"""
        done("watch/save", "{$watch}")
        fun watches() = state().list("watching")!!.map { it as JsonObject }
        val made = watches().single()
        assertEquals(listOf("Look at the news", "WEEKLY", id), listOf("title", "repeat", "project").map { made.text(it) })
        done("watch/save", """{$watch,"watch":"${made.text("id")}","title":"News"}""")
        assertEquals(listOf("News"), watches().map { it.text("title") })
        assertEquals(400, page("watch/save", """{$watch,"on":"elsewhere"}""").first)
        assertEquals(400, page("watch/save", """{$watch,"watch":"gone"}""").first)
        done("quiet", """{"on":true,"from":21,"to":6}""")
        assertEquals("21", (state()["quietHours"] as JsonObject)["from"].toString())
        done("resting", """{"on":true}""")
        assertEquals(true, state().flag("resting"))
        done("resting", """{"on":false}""")
        done("watch/delete", """{"id":"${made.text("id")}"}""")
        assertEquals(0, watches().size)
        assertEquals(400, page("channel/make", """{"idea":{"id":"shed","name":"Shed"}}""").first)
        done("project/delete", """{"id":"$id"}""")
        assertFalse((state()["projects"] as JsonObject).containsKey(id))
    }

    @Test fun `settings are the same ones as in the apps`() {
        done("skill/save", """{"name":"Change requests","about":"For changes","text":"Ask first"}""")
        fun skills() = state().list("skills")!!.map { it as JsonObject }
        val id = skills().first { it.text("name") == "Change requests" }.text("id")
        assertEquals("Ask first", done("skill", """{"id":"$id"}""").text("text"))
        done("skill/save", """{"id":"$id","name":"Change requests","about":"For changes","text":"Ask twice"}""")
        assertEquals("Ask twice", done("skill", """{"id":"$id"}""").text("text"))
        done("skill/switch", """{"id":"$id","on":false}""")
        assertEquals(false, skills().first { it.text("id") == id }.flag("on"))
        done("skill/delete", """{"id":"$id"}""")
        assertEquals(400, page("skill", """{"id":"$id"}""").first)
        assertEquals("A skill", put("skill", "SKILL.md", "", "---\nname: A skill\ndescription: x\n---\nDo it").second.text("name"))

        done("look", """{"theme":"dark"}""")
        assertEquals("dark", state().text("theme"))
        assertEquals(400, page("look", """{"theme":"x\" onload"}""").first)
        done("look")
        assertEquals(null, state().text("theme"))
        done("device/name", """{"name":"Hive box"}""")
        assertEquals("Hive box", state().text("deviceName"))
        assertEquals(400, page("link/join", """{"code":"nope"}""").first)
        assertEquals(400, page("browser/pick", """{"place":"elsewhere"}""").first)
        assertEquals(400, page("picture", """{"provider":"gone","model":"x"}""").first)
    }

    @Test fun `a browser is only shown to the tab that opened it`() {
        val (one, two) = listOf("1", "2").map { it.repeat(32) }
        told(one, 0); told(two, 0)
        val id = done("browser/open", """{"live":"$one","place":"honeycomb"}""").text("id")
        fun look(live: String) = get("api/browser?live=$live&id=$id&n=0").first
        assertEquals(200, look(one))
        assertEquals(409, look(two))
        assertEquals(409, page("browser/do", """{"live":"$two","id":"$id","all":[]}""").first)
        done("browser/do", """{"live":"$one","id":"$id","all":[{"do":"write","text":"a"},{"do":"nonsense"},{"do":"tap","x":"1"}]}""")
        done("browser/close", """{"live":"$one","id":"$id"}""")
        assertEquals(409, look(one))
        val cookies = cookie
        cookie = ""
        assertEquals(401, look(one))
        cookie = cookies
    }

    @Test fun `starting over opens the new chat, and a chat's model isn't the assistant's`() {
        val tab = "1".repeat(32)
        told(tab, 0)
        val models = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { x -> val all = """{"data":[{"id":"big"},{"id":"small"}]}""".encodeToByteArray(); x.sendResponseHeaders(200, all.size.toLong()); x.responseBody.use { it.write(all) } }
            start()
        }
        Outbound.refuse = null
        try { done("provider", """{"name":"Mine","url":"http://127.0.0.1:${models.address.port}/v1"}""") } finally { models.stop(0) }
        val provider = state().list("providers")!!.map { it as JsonObject }.single().text("id")
        fun pick(model: String) = done("pick", """{"live":"$tab","provider":"$provider","model":"$model"}""")
        pick("big")
        assertEquals("big", (state()["model"] as JsonObject).text("model"))
        pick("small")
        assertEquals("big", (state()["model"] as JsonObject).text("model"))
        // In its own chat it's the same thing.
        done("fresh", """{"live":"$tab"}""")
        val main = state().text("main")
        assertEquals(main, place(tab).text("open"))
        pick("small")
        assertEquals("small", (state()["model"] as JsonObject).text("model"))
        // One with nothing in it is as new as it gets.
        done("fresh", """{"live":"$tab"}""")
        assertEquals(main, state().text("main"))
    }

    @Test fun `who signed out hears nothing more`() {
        val first = cookie
        val answer = http.newCall(Request.Builder().url("http://127.0.0.1:${server.port}${Config.PATH}/api/live?id=${"1".repeat(32)}&n=0").header("Cookie", first).build()).execute()
        answer.use {
            val from = it.body.source()
            while (!from.readUtf8Line()!!.startsWith("data: ")) { }
            val link = call("/internal/ticket", """{"user":"@a:x"}""".encodeToByteArray(), headers = arrayOf("Authorization" to "Bearer admin")).second.text("url")!!
            cookie = ""
            assertEquals(200, page("enter", """{"ticket":"${link.substringAfter("#t=")}"}""").first)
            val second = cookie
            cookie = first
            done("leave")
            cookie = second
            done("memory", """{"text":"Likes tea"}""")
            assertFalse(from.readUtf8().contains("Likes tea"))
        }
    }

    @Test fun `long documents fit, and endless ones don't`() {
        val id = done("project/save", """{"name":"Shed"}""").text("id")!!
        // Two bytes each, and with the rest of it more than anything else may be.
        done("doc/save", """{"id":"$id","name":"a.md","new":true,"text":"${"é".repeat(99_990)}"}""")
        assertEquals(413, page("memory", """{"text":"${"a".repeat(300_000)}"}""").first)
    }

    @Test fun `a patch says only what's different`() {
        fun o(text: String) = parseObject(text)!!
        assertEquals(null, patch(o("""{"a":[1,2]}"""), o("""{"a":[1,2]}""")))
        assertEquals(o("""{"o":{"t":{"s":"lo"},"b":{"v":1}},"x":["c"]}"""), patch(o("""{"t":"hel","c":1}"""), o("""{"t":"hello","b":1}""")))
        assertEquals(o("""{"o":{"a":{"a":{"1":{"v":3}},"n":2}}}"""), patch(o("""{"a":[1,2,4]}"""), o("""{"a":[1,3]}""")))
        assertEquals(o("""{"o":{"a":{"v":null}}}"""), patch(o("""{"a":"x"}"""), o("""{"a":null}""")))
    }

    private fun hook(key: String, body: String = "hello") = call("${Config.PATH}/hook/$key", body.encodeToByteArray(), "text/plain").first

    @Test fun `a watch can be started from the web, but only by its address, and not without end`() {
        val id = done("project/save", """{"name":"Builds","channel":true}""").text("id")!!
        // Nothing is started while it's paused, so no model is needed here. What was sent waits.
        done("resting", """{"on":true}""")
        val made = done("watch/address", "{}")
        val key = made.text("key")!!
        assertTrue(made.text("address")!!.endsWith("${Config.PATH}/hook/$key"))
        // Until it's saved it leads nowhere.
        assertEquals(404, hook(key))
        val watch = """"id":"$id","task":"See what came in","event":"WEB","key":"$key""""
        done("watch/save", "{$watch}")
        assertEquals(400, page("watch/save", """{$watch,"sites":"not a site"}""").first)
        val signedIn = cookie
        cookie = ""
        assertEquals(405, http.newCall(Request.Builder().url("http://127.0.0.1:${server.port}${Config.PATH}/hook/$key").build()).execute().use { it.code })
        assertEquals(404, hook("0".repeat(48)))
        assertEquals(404, hook("nothing"))
        assertEquals(413, hook(key, "a".repeat(64 * 1024 + 1)))
        repeat(12) { assertEquals(202, hook(key)) }
        assertEquals(429, hook(key))
        cookie = signedIn
        val one = state().list("watching")!!.map { it as JsonObject }.single()
        done("watch/delete", """{"id":"${one.text("id")}"}""")
        cookie = ""
        assertEquals(404, hook(key))
    }

    @Test fun `to-dos and standing rules are kept from the page, and rules there let nothing go ahead`() {
        val id = done("project/save", """{"name":"Move house"}""").text("id")!!
        fun todos() = state().list("todos")!!.map { it as JsonObject }
        done("todo/save", """{"id":"$id","text":"Call the movers","due":"2027-02-01"}""")
        val todo = todos().single().text("id")!!
        assertEquals(400, page("todo/save", """{"id":"$id","text":"Pack","due":"soon"}""").first)
        assertEquals(400, page("todo/save", """{"id":"$id","text":"Pack","todo":"gone"}""").first)
        done("todo/state", """{"id":"$id","todo":"$todo","state":"DONE"}""")
        assertEquals(listOf("DONE", "2027-02-01", id), listOf("state", "due", "project").map { todos().single().text(it) })
        done("todo/remove", """{"id":"$id","todo":"$todo"}""")
        assertEquals(0, todos().size)

        fun rules() = (state()["rules"] as JsonObject).values.map { it as JsonObject }.filter { it.flag("gone") != true }
        // What a rule lets a tool do can't be sent along.
        done("rule/save", """{"id":"$id","text":"Archive newsletters","tools":["mail/archive"],"allow":true}""")
        assertEquals(listOf("Archive newsletters"), rules().map { it.text("text") })
        assertTrue("archive" !in rules().single().text("limits").orEmpty().lowercase())
        assertEquals(400, page("rule/accept", """{"chat":"gone","rule":"made-up"}""").first)
        assertEquals(400, page("draft/send", """{"id":"$id","draft":"made-up"}""").first)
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
