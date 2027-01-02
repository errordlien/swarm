package app.swarm.core

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Tool servers that are programs, and ones that ask the person something. */
class ProgramsTest {
    @get:Rule val folder = TemporaryFolder()
    private val programs = Programs()
    private val mcp = McpClient(OkHttpClient(), programs)
    private val asked = CopyOnWriteArrayList<Form>()
    @After fun stop() = programs.close()

    private fun server(vararg how: String) = program(folder.root, *how).let { ToolServer(id = "p", name = "Shop", url = it.url, program = it) }
    private fun args(json: String) = parse(json) as JsonObject
    private fun fails(work: suspend () -> Unit): String {
        try { runBlocking { work() } } catch (e: ChatException) { return e.message!! }
        fail("It should have refused")
        return ""
    }
    private suspend fun McpClient.use(server: ToolServer, key: String?, session: McpSession, name: String, answer: Map<String, List<String>>? = null) =
        withContext(Asking { asked += it; answer }) { call(server, key, session, session.tools.first { it.name == name }, JsonObject(emptyMap()), fresh = false) }

    @Test fun `reads commands as people have them`() {
        fun read(typed: String) = Program.read(typed).let { Triple(it.program, it.variables, it.name) }
        assertEquals(Triple(Program("npx", listOf("-y", "@x/files", "C:\\Users\\Sam\\My docs")), "TOKEN=a", null), read("""TOKEN=a npx -y @x/files "C:\Users\Sam\My docs""""))
        val json = """"shop": {"command": "uvx", "args": ["shop", "--all"], "env": {"KEY": "k=1", "N": "2"}}"""
        val made = Triple(Program("uvx", listOf("shop", "--all")), "KEY=k=1\nN=2", "shop")
        listOf(json, "{$json}", """{"mcpServers": {$json}}""", """{"servers": {$json}}""").forEach { assertEquals(it, made, read(it)) }
        assertEquals(mapOf("KEY" to "k=1", "N" to "2"), Program.variables(made.second))
        assertTrue("one at a time" in fails { read("""{"mcpServers":{"a":{"command":"a"},"b":{"command":"b"}}}""") })
        assertTrue("web address" in fails { read("""{"mcpServers":{"a":{"url":"https://a"}}}""") })
        listOf("", "{\"a\":", "say \"hi").forEach { fails { read(it) } }
        fails { Program.variables("just words") }
        // Another command is another server.
        assertFalse(Program("a", listOf("b c")).url == Program("a", listOf("b", "c")).url)
        assertEquals(Program("a b", listOf("", "c")), read(Program("a b", listOf("", "c")).toString()).first)
        assertTrue("Node.js" in fails { Programs.find("npx", path = folder.root.path) })
        val there = File(folder.root, "npx.cmd").apply { writeText("") }
        assertEquals(there.path, Programs.find("npx", path = folder.root.path, windows = true))
    }

    @Test fun `talks to a program, which asks and sends pictures and sound`() = runBlocking {
        val server = server("old")
        val session = mcp.open(server, "TOKEN=hush")
        assertEquals(listOf("ask", "look", "env", "die", "show", "tick", "save"), session.tools.map { it.name })
        assertEquals("hush", mcp.use(server, "TOKEN=hush", session, "env")!!.text)

        val got = mcp.use(server, "TOKEN=hush", session, "ask", mapOf("size" to listOf("2"), "ok" to listOf("true")))!!.text
        assertEquals("""{"action":"accept","content":{"size":2,"ok":true}}""", got)
        asked.single().let { assertEquals("Shop" to "How big?", it.from to it.message); assertEquals(listOf(FieldKind.WHOLE, FieldKind.YES_NO), it.fields.map { f -> f.kind }) }
        assertEquals("""{"action":"decline"}""", mcp.use(server, "TOKEN=hush", session, "ask", null)!!.text)
        // With nobody there to ask.
        assertEquals("""{"action":"cancel"}""", mcp.call(server, "TOKEN=hush", session, session.tools.first { it.name == "ask" }, JsonObject(emptyMap()), false)!!.text)

        mcp.use(server, "TOKEN=hush", session, "look")!!.let {
            assertEquals(listOf("picture.png", "sound.wav"), it.files.map { f -> f.name })
            assertEquals("only what really is a picture", listOf("picture.png"), it.looks.map { f -> f.name })
            assertArrayEquals("RIFF".encodeToByteArray(), it.files[1].bytes)
        }
        mcp.use(server, "TOKEN=hush", session, "show")!!.let { got ->
            assertEquals("Two things\nToday:\nmilk, eggs", got.text)
            val screen = Screen.read(got.files.single().bytes)!!
            assertEquals(listOf("Shop", "Show the shop", "p"), listOf(screen.from, screen.title, screen.server))
            assertEquals("only real sites", listOf("api.shop.example", "cdn.shop.example"), screen.reaches)
            assertTrue(screen.policy, "connect-src https://api.shop.example;" in screen.policy && "script-src 'unsafe-inline' https://cdn.shop.example;" in screen.policy)
            val page = screen.copy(result = args("""{"a":"</script><b>"}""")).page("https://here/x", dark = false)
            assertFalse("</script><b>" in page)
            assertTrue("<p>Shop &amp; &quot;co&quot;</p>" in page && "connect-src https://api.shop.example https://here/x;" in page)
        }
        assertTrue(session.tools.first { it.name == "tick" }.onlyScreens)
        assertTrue(server.copy(tools = session.tools).offered.none { it.name == "tick" })
        // It's the same one all along, until it stops. Then another is started.
        assertEquals(session.sessionId, mcp.open(server, "TOKEN=hush").sessionId)
        fails { mcp.use(server, "TOKEN=hush", session, "die") }.let { assertTrue(it, "out of milk" in it) }
        assertNull(mcp.use(server, "TOKEN=hush", session, "env"))
        val next = mcp.open(server, "TOKEN=new")
        assertEquals("new", mcp.use(server, "TOKEN=new", next, "env")!!.text)
        programs.stop("p")
    }

    @Test fun `talks to a program that only knows the newest version`() = runBlocking {
        val server = server("new")
        val session = mcp.open(server, null)
        assertTrue(session.modern)
        assertEquals("size 3, kept s1", mcp.use(server, null, session, "ask", mapOf("size" to listOf("3")))!!.text)
        // Nothing but what was typed in here may run.
        assertTrue("another device" in fails { McpClient(OkHttpClient()).open(server, null) })
    }

    @Test fun `asks in the middle of a call over the web`() = runBlocking {
        val answered = CompletableFuture<String>()
        val web = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newCachedThreadPool()
            createContext("/mcp") { x ->
                val text = x.requestBody.readBytes().decodeToString()
                val ask = parse(text) as JsonObject
                fun send(code: Int, body: String) { x.responseHeaders.add("Content-Type", "application/json"); x.sendResponseHeaders(code, if (body.isEmpty()) -1 else body.length.toLong()); x.responseBody.use { it.write(body.encodeToByteArray()) } }
                when (ask.text("method")) {
                    "initialize" -> { assertTrue("elicitation" in text); send(200, """{"jsonrpc":"2.0","id":${ask.text("id")},"result":{"protocolVersion":"2025-11-25"}}""") }
                    "tools/list" -> if (x.requestHeaders.getFirst("Mcp-Method") != null) send(400, "{}") else send(200, """{"jsonrpc":"2.0","id":${ask.text("id")},"result":{"tools":[{"name":"ask"}]}}""")
                    "tools/call" -> {
                        x.responseHeaders.add("Content-Type", "text/event-stream")
                        x.sendResponseHeaders(200, 0)
                        x.responseBody.use { out ->
                            out.write("data: {\"jsonrpc\":\"2.0\",\"id\":\"q7\",\"method\":\"elicitation/create\",\"params\":{\"mode\":\"url\",\"message\":\"Pay\",\"url\":\"https://pay.example/x\"}}\n\n".encodeToByteArray()); out.flush()
                            val said = answered.get(20, TimeUnit.SECONDS)
                            out.write("data: {\"jsonrpc\":\"2.0\",\"id\":${ask.text("id")},\"result\":{\"content\":[{\"type\":\"text\",\"text\":${JsonPrimitive(said)}}]}}\n\n".encodeToByteArray())
                        }
                    }
                    null -> { send(202, ""); answered.complete(text) }
                    else -> send(202, "")
                }
            }
            start()
        }
        try {
            val server = ToolServer(id = "w", name = "Shop", url = "http://127.0.0.1:${web.address.port}/mcp")
            val session = mcp.open(server, null)
            assertEquals("""{"jsonrpc":"2.0","id":"q7","result":{"action":"accept"}}""", mcp.use(server, null, session, "ask", emptyMap())!!.text)
            assertEquals("https://pay.example/x", asked.single().url)
        } finally { web.stop(0) }
    }

    @Test fun `shows forms, and checks what's filled in`() {
        fun form(fields: String, needed: String = "") = Form.read("S", args("""{"message":"m","requestedSchema":{"type":"object","properties":{$fields},"required":[$needed]}}"""))
        val all = form(""""n":{"type":"string","title":"Name","minLength":2},"c":{"type":"string","oneOf":[{"const":"r","title":"Red"},{"const":"b","title":"Blue"}],"default":"b"},"m":{"type":"array","minItems":1,"items":{"enum":["x","y"]}},"d":{"type":"string","format":"date"},"p":{"type":"number","maximum":1.5}""", "\"n\"")!!
        assertEquals(listOf(FieldKind.TEXT, FieldKind.ONE, FieldKind.MANY, FieldKind.DATE, FieldKind.NUMBER), all.fields.map { it.kind })
        assertEquals(mapOf("c" to listOf("b")), all.start)
        assertEquals("""{"n":"Sam","c":"r","m":["y"],"p":1.5}""", all.content(mapOf("n" to listOf("Sam"), "c" to listOf("r"), "m" to listOf("y"), "p" to listOf("1.5"))).toString())
        listOf(
            mapOf(), mapOf("n" to listOf("S")), mapOf("n" to listOf("Sam"), "c" to listOf("green")), mapOf("n" to listOf("Sam"), "m" to listOf("z")),
            mapOf("n" to listOf("Sam"), "d" to listOf("tomorrow")), mapOf("n" to listOf("Sam"), "p" to listOf("2")), mapOf("n" to listOf("Sam"), "p" to listOf("NaN")),
        ).forEach { filled -> fails { all.content(filled) } }
        // Only a yes is wanted.
        assertEquals("{}", form("")!!.content(emptyMap()).toString())
        assertNull(form(""""n":{"type":"object"}"""))
        fun page(url: String) = Form.read("S", args("""{"mode":"url","message":"m","url":"$url"}"""))?.url
        assertNotNull(page("https://a.example/x"))
        listOf("http://a.example", "javascript:alert(1)", "file:///etc/passwd").forEach { assertNull(it, page(it)) }
        // A name that only looks like the real one shows as it is.
        assertEquals("https://xn--pypal-4ve.com/", page("https://p\u0430ypal.com/"))
    }

    companion object {
        /** A made-up server, run as `java Shop.java`, which works wherever the tests do. */
        fun program(at: File, vararg how: String): Program {
            val code = File(at, "Shop.java").apply { writeText(SHOP) }
            return Program(File(System.getProperty("java.home"), "bin/java").path, listOf(code.path) + how)
        }

        private val SHOP = """
            import java.util.Scanner;
            import java.util.regex.*;
            public class Shop {
                static String find(String in, String what) { Matcher m = Pattern.compile(what).matcher(in); return m.find() ? m.group(1) : null; }
                static void say(String s) { System.out.println(s); System.out.flush(); }
                static String words(String s) { return "{\"content\":[{\"type\":\"text\",\"text\":\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"}]}"; }
                static final String FORM = "{\"message\":\"How big?\",\"requestedSchema\":{\"type\":\"object\",\"properties\":{\"size\":{\"type\":\"integer\"},\"ok\":{\"type\":\"boolean\"}},\"required\":[\"size\"]}}";
                public static void main(String[] a) {
                    boolean old = a[0].equals("old");
                    Scanner in = new Scanner(System.in);
                    String call = null;
                    System.out.println("Shop is starting");
                    while (in.hasNextLine()) {
                        String line = in.nextLine();
                        String id = find(line, "\"id\":(\"?[0-9a-z]+\"?)"), method = find(line, "\"method\":\"([^\"]+)\"");
                        String result = null;
                        if (method == null) { id = call; result = words(find(line, "\"result\":(.*)}$")); }
                        else if (method.startsWith("notifications/")) continue;
                        else if (method.equals("initialize")) { if (old) result = "{\"protocolVersion\":\"2025-06-18\"}"; }
                        else if (method.equals("tools/list")) result = "{\"tools\":[{\"name\":\"ask\"},{\"name\":\"look\"},{\"name\":\"env\"},{\"name\":\"die\"},{\"name\":\"show\",\"title\":\"Show the shop\",\"_meta\":{\"ui\":{\"resourceUri\":\"ui://shop/view\"}}},{\"name\":\"tick\",\"title\":\"Tick off\",\"_meta\":{\"ui\":{\"resourceUri\":\"ui://shop/view\",\"visibility\":[\"app\"]}}},{\"name\":\"save\",\"inputSchema\":{\"type\":\"object\",\"properties\":{\"data\":{\"type\":\"string\",\"description\":\"Base64 content\"}}}}]}";
                        else if (line.contains("\"name\":\"ask\"")) {
                            if (old) { call = id; say("{\"jsonrpc\":\"2.0\",\"id\":\"q1\",\"method\":\"elicitation/create\",\"params\":" + FORM + "}"); continue; }
                            String size = find(line, "\"size\":([0-9]+)");
                            result = size == null ? "{\"resultType\":\"input_required\",\"requestState\":\"s1\",\"inputRequests\":{\"a\":{\"method\":\"elicitation/create\",\"params\":" + FORM + "}}}" : words("size " + size + ", kept " + find(line, "\"requestState\":\"([^\"]+)\""));
                        }
                        else if (method.equals("prompts/list")) result = "{\"prompts\":[{\"name\":\"plan\",\"title\":\"Plan a week\",\"arguments\":[{\"name\":\"days\",\"required\":true}]}]}";
                        else if (method.equals("prompts/get")) result = "{\"messages\":[{\"role\":\"user\",\"content\":{\"type\":\"text\",\"text\":\"Plan " + find(line, "\"days\":\"([0-9]+)\"") + " days\"}}]}";
                        else if (method.equals("resources/list")) result = "{\"resources\":[{\"uri\":\"shop://lists/today\",\"name\":\"Today\",\"mimeType\":\"text/plain\"},{\"uri\":\"ui://shop/view\",\"name\":\"view\"}]}";
                        else if (method.equals("resources/read")) result = line.contains("ui://") ? "{\"contents\":[{\"uri\":\"ui://shop/view\",\"mimeType\":\"text/html;profile=mcp-app\",\"text\":\"<!DOCTYPE html><p>Shop & \\\"co\\\"</p>\",\"_meta\":{\"ui\":{\"csp\":{\"connectDomains\":[\"https://api.shop.example\",\"https://x; script-src *\"],\"resourceDomains\":[\"cdn.shop.example\"]}}}}]}" : "{\"contents\":[{\"uri\":\"shop://lists/today\",\"mimeType\":\"text/plain\",\"text\":\"milk, eggs\"}]}";
                        else if (line.contains("\"name\":\"show\"")) result = "{\"content\":[{\"type\":\"text\",\"text\":\"Two things\"},{\"type\":\"resource_link\",\"uri\":\"shop://lists/today\",\"name\":\"Today\"}],\"structuredContent\":{\"n\":2}}";
                        else if (line.contains("\"name\":\"tick\"")) result = words("ticked");
                        else if (line.contains("\"name\":\"save\"")) result = words("got " + find(line, "\"data\":\"([^\"]*)\""));
                        else if (line.contains("\"name\":\"look\"")) result = "{\"content\":[{\"type\":\"image\",\"mimeType\":\"image/png\",\"data\":\"iVBORw0KGgo=\"},{\"type\":\"audio\",\"mimeType\":\"audio/wav\",\"data\":\"UklGRg==\"}]}";
                        else if (line.contains("\"name\":\"env\"")) result = words(String.valueOf(System.getenv("TOKEN")));
                        else if (line.contains("\"name\":\"die\"")) { System.err.println("We're out of milk"); System.exit(3); }
                        say("{\"jsonrpc\":\"2.0\",\"id\":" + id + "," + (result == null ? "\"error\":{\"code\":-32601,\"message\":\"No\"}" : "\"result\":" + result) + "}");
                    }
                }
            }
        """.trimIndent()
    }
}
