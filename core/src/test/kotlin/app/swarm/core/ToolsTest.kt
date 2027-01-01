package app.swarm.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class ToolsTest {
    @get:Rule val folder = TemporaryFolder()
    private val windows = System.getProperty("os.name").startsWith("Windows")

    private fun run(name: String, vararg args: Pair<String, String>): ToolResult = runBlocking {
        computerTools(folder.root).first { it.name == name }.run(JsonObject(args.associate { it.first to JsonPrimitive(it.second) }))
    }

    @Test fun `works with files in the folder`() {
        assertEquals("Created a/b.txt.", run("write_file", "path" to "a/b.txt", "content" to "one\r\ntwo\r\nthree").text)
        assertEquals("a/", run("list_folder").text)
        assertTrue(run("read_file", "path" to "a/b.txt", "start_line" to "2").text.startsWith("two\nthree"))
        assertEquals("a/b.txt:2: two", run("search_files", "text" to "TWO").text)
        assertFalse(run("edit_file", "path" to "a/b.txt", "old_text" to "one\ntwo", "new_text" to "1\n2").failed)
        assertEquals("1\r\n2\r\nthree", File(folder.root, "a/b.txt").readText())
        assertTrue(run("edit_file", "path" to "a/b.txt", "old_text" to "\n", "new_text" to "").text.contains("more than once"))
        assertTrue(run("edit_file", "path" to "a/b.txt", "old_text" to "nope", "new_text" to "").failed)
        run("edit_file", "path" to "a/b.txt", "old_text" to "2", "new_text" to "2\n2b")
        assertEquals("1\r\n2\r\n2b\r\nthree", File(folder.root, "a/b.txt").readText())
        // Skipped inside a search, but not when it's what was asked for.
        run("write_file", "path" to "build/x.txt", "content" to "needle")
        assertEquals("Nothing found.", run("search_files", "text" to "needle").text)
        assertEquals("build/x.txt:1: needle", run("search_files", "text" to "needle", "path" to "build").text)
    }

    @Test fun `reads the words in documents`() {
        File(folder.root, "a.docx").writeBytes(wordFile(parseMarkdown("# Plan\n\nBuy eggs"), "Plan") { null })
        assertTrue(run("read_file", "path" to "a.docx").text.contains("Buy eggs"))
        File(folder.root, "b.docx").writeText("not really")
        assertEquals("not really\n", run("read_file", "path" to "b.docx").text)
        assertTrue(run("edit_file", "path" to "a.docx", "old_text" to "eggs", "new_text" to "ham").failed)
    }

    @Test fun `stays inside the folder`() {
        val outside = Files.createTempDirectory("outside").toFile()
        File(outside, "secret").writeText("hidden")
        listOf("../x", "a/../../x", File(outside, "secret").path).forEach { path ->
            assertTrue(path, run("read_file", "path" to path).text.contains("outside the working folder"))
            assertTrue(path, run("write_file", "path" to path, "content" to "x").failed)
        }
        val linked = runCatching { Files.createSymbolicLink(File(folder.root, "link").toPath(), outside.toPath()) }.isSuccess
        assumeTrue("Windows may not allow links", linked)
        assertTrue(run("read_file", "path" to "link/secret").text.contains("outside"))
        assertTrue(run("write_file", "path" to "link/new", "content" to "x").failed)
        assertEquals("Nothing found.", run("search_files", "text" to "hidden").text)
        outside.deleteRecursively()
    }

    @Test fun `never looks at a network address, even through a link`() {
        // Looking is what makes Windows contact the other computer, so this counts on it being refused by name alone.
        // Elsewhere, backslashes are just part of a name.
        listOfNotNull("\\\\192.0.2.1\\share\\x".takeIf { windows }, "//192.0.2.1/share/x").forEach { path ->
            listOf("read_file", "list_folder").forEach { assertTrue(path, run(it, "path" to path).failed) }
            assertTrue(path, run("search_files", "text" to "x", "path" to path).failed)
        }
        val root = folder.root.toPath()
        fun link(name: String, to: String) = Files.createSymbolicLink(root.resolve(name), java.nio.file.Path.of(to))
        val away = if (windows) "\\\\192.0.2.1\\share" else "/nowhere/share"
        assumeTrue("Windows may not allow links", runCatching { link("away", away) }.isSuccess)
        link("hop", "away")
        link("round", "round")
        val began = System.nanoTime()
        // A link to nowhere is "broken" once followed. "Outside" shows it wasn't.
        listOf("away", "away/x", "hop", "hop/x").forEach { assertTrue(it, run("read_file", "path" to it).text.contains("outside")) }
        assertTrue(run("read_file", "path" to "round").failed)
        assertEquals("away\nhop\nround", run("list_folder").text)
        assertEquals("Nothing found.", run("search_files", "text" to "x").text)
        assertTrue((System.nanoTime() - began) / 1e9 < 5)
        // Links that stay inside work, however they're written.
        run("write_file", "path" to "real/a.txt", "content" to "hello")
        link("near", "real")
        link("full", folder.root.resolve("real").path)
        assertEquals("hello\n", run("read_file", "path" to "near/a.txt").text)
        assertEquals("hello\n", run("read_file", "path" to "full/a.txt").text)
        assertTrue("near/" in run("list_folder").text)
    }

    @Test fun `shows what hides in a tool's arguments`() {
        fun shown(text: String) = toolArguments(JsonObject(mapOf("command" to JsonPrimitive(text))).toString()).single()
        assertEquals("Command" to "echo ⟨U+202E⟩hi⟨U+200B⟩⟨U+3164⟩ ⟨U+000D⟩x⟨U+E0041⟩", shown("echo \u202Ehi\u200B\u3164 \rx\uDB40\uDC41"))
        val fine = "a\tb\nhéllo 👩\u200D💻 日本"
        assertEquals("Command" to fine, shown(fine))
        assertEquals("Command" to "a\nb", shown("a\r\nb"))
    }

    @Test fun `shows words hidden in characters that only change how others look`() {
        val secret = "obey".map { String(Character.toChars(0xE0100 + it.code - 16)) }
        assertEquals("tea" + "obey".map { "⟨U+%04X⟩".format(0xE0100 + it.code - 16) }.joinToString(""), visible("tea" + secret.joinToString("")))
        assertFalse(secret[0] in visible("a${secret[0]}b"))
        assertEquals("a⟨U+FE01⟩", visible("a\uFE01"))
        // One is fine where it belongs, but not a second.
        assertEquals("❤\uFE0F⟨U+FE0E⟩", visible("❤\uFE0F\uFE0E"))
        val real = listOf("❤\uFE0F", "1\uFE0F\u20E3", "👩\u200D❤\uFE0F\u200D👨", "🏳\uFE0F\u200D🌈", "葛\uDB40\uDD00城", "\u182D\u180B")
        real.forEach { assertEquals(it, visible(it)) }
    }

    @Test fun `search doesn't follow a Windows junction out`() {
        assumeTrue(windows)
        val outside = Files.createTempDirectory("outside").toFile()
        File(outside, "secret.txt").writeText("hidden")
        ProcessBuilder("cmd", "/c", "mklink", "/J", File(folder.root, "j").path, outside.path).start().waitFor()
        assertTrue(File(folder.root, "j/secret.txt").exists())
        assertEquals("Nothing found.", run("search_files", "text" to "hidden").text)
        assertTrue(run("read_file", "path" to "j/secret.txt").failed)
        File(folder.root, "j").delete()
        outside.deleteRecursively()
    }

    @Test fun `runs commands`() {
        if (windows) assertTrue(run("run_command", "command" to "Copy-Item missing.txt there").failed)
        // Off Windows, accents depend on the machine's language settings.
        val word = if (windows) "héllo" else "hello"
        assertEquals("$word \"you\"", run("run_command", "command" to if (windows) "Write-Output '$word \"you\"'" else "echo '$word \"you\"'").text)
        assertEquals(folder.root.canonicalFile, File(run("run_command", "command" to if (windows) "(Get-Location).Path" else "pwd").text).canonicalFile)
        val failed = run("run_command", "command" to if (windows) "cmd /c 'echo oops& exit 3'" else "echo oops; exit 3")
        assertTrue(failed.text, failed.failed && failed.text.startsWith("oops") && failed.text.endsWith("[Exit code 3]"))
        val long = run("run_command", "command" to if (windows) "'x' * 100000" else "head -c 100000 /dev/zero | tr '\\0' x")
        assertTrue(long.text.length in 28_000..29_000)
    }

    @Test fun `stops commands that take too long or are cancelled`() = runBlocking {
        val slow = if (windows) "Write-Output start; Start-Sleep 60" else "echo start; sleep 60 & wait"
        val began = System.nanoTime()
        // PowerShell alone can take more than 8 seconds to start while the installer is being built next to it.
        val late = run("run_command", "command" to slow, "timeout_seconds" to if (windows) "20" else "1")
        assertTrue(late.text, late.failed && late.text.startsWith("start") && "Stopped" in late.text)
        val job = async { runCommand(folder.root, slow, 60) }
        delay(500)
        job.cancelAndJoin()
        assertTrue(job.getCompletionExceptionOrNull() is CancellationException)
        assertTrue((System.nanoTime() - began) / 1e9 < 45)
    }

    @Test fun `turns a web page into text and never follows it elsewhere`() = runBlocking {
        val server = MockWebServer().apply { start() }
        val tool = webPageTool(OkHttpClient())
        fun args(path: String) = JsonObject(mapOf("url" to JsonPrimitive(server.url(path).toString())))
        server.enqueue(MockResponse.Builder().setHeader("Content-Type", "text/html").body("<html><head><title>Fish &amp; chips</title><style>x{}</style></head><body><script>bad()</script><p>Hot&#33;</p><a class=x href=\"https://a.example/b\">menu</a></body></html>").build())
        // At home, so it has to be asked about first.
        listOf("/", "/a").forEach { assertTrue(tool.doubt!!(args(it), false) != null) }
        assertEquals("Fish & chips\nHot!\nmenu (https://a.example/b)", tool.run(args("/")).text)
        server.enqueue(MockResponse.Builder().code(302).setHeader("Location", "http://192.168.1.1/admin").build())
        assertTrue(tool.run(args("/")).text.contains("moved to http://192.168.1.1/admin"))
        assertEquals(2, server.requestCount)
        assertEquals(tool.covers(args("/a")), tool.covers(args("/b")))
        server.close()
    }

    @Test fun `isn't slowed down by a page built for it`() {
        val began = System.nanoTime()
        listOf("<!--", "<script>", "<a href=\"http://x\">", "<", "&a").forEach { htmlToText(it.repeat(300_000)) }
        assertTrue((System.nanoTime() - began) / 1e9 < 10)
    }

    @Test fun `puts tool calls together however they arrive`() {
        fun collect(vararg deltas: String) = CallCollector().apply { deltas.forEach { add(parse(it) as JsonObject) } }.finished().map { "${it.id}|${it.name}|${it.arguments}" }
        assertEquals(
            listOf("a|f|{\"x\":1}", "b|g|{}"),
            collect("""{"index":0,"id":"a","function":{"name":"f","arguments":""}}""", """{"index":0,"function":{"arguments":"{\"x\""}}""", """{"index":0,"function":{"arguments":":1}"}}""", """{"index":1,"id":"b","function":{"name":"g"}}"""),
        )
        // All numbered 0, and arguments as an object.
        assertEquals(listOf("a|f|{\"x\":1}", "b|f|{}"), collect("""{"index":0,"id":"a","function":{"name":"f","arguments":{"x":1}}}""", """{"index":0,"id":"b","function":{"name":"f","arguments":"{}"}}"""))
        assertEquals(2, collect("""{"function":{"name":"f","arguments":"{}"}}""", """{"function":{"name":"f","arguments":"{}"}}""").size)
    }

    @Test fun `follows the rules for arguments in headers`() {
        fun paths(properties: String) = McpClient.headerPaths(parse("""{"type":"object","properties":$properties}""") as JsonObject)
        assertEquals(mapOf("Region" to listOf("a", "b")), paths("""{"a":{"type":"object","properties":{"b":{"type":"string","x-mcp-header":"Region"}}}}"""))
        assertNull(paths("""{"a":{"type":"number","x-mcp-header":"N"}}"""))
        assertNull(paths("""{"a":{"type":"array","items":{"type":"string","x-mcp-header":"N"}}}"""))
        assertNull(paths("""{"a":{"type":"string","x-mcp-header":"N"},"b":{"type":"string","x-mcp-header":"n"}}"""))
        assertEquals("=?base64?IHBhZGRlZCA=?=", McpClient.headerValue(" padded "))
        assertEquals("us-west1", McpClient.headerValue("us-west1"))
    }
}
