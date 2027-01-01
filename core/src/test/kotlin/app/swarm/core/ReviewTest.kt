package app.swarm.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue

class ReviewTest {
    /** Rows as short text: "=a" the same, "-a+b" changed, "..3" left out. */
    private fun List<DiffRow>.brief() = map { if (it.skipped > 0) "..${it.skipped}" else if (it.same) "=${it.new}" else it.old?.let { o -> "-$o" }.orEmpty() + it.new?.let { n -> "+$n" }.orEmpty() }

    @Test fun `compares line by line`() {
        assertEquals(listOf("=a", "-b+B", "=c", "+d"), compare("a\nb\nc", "a\nB\nc\nd\n").brief())
        assertEquals(listOf("+a", "+b"), compare("", "a\nb").brief())
        assertEquals(listOf("..100"), compare("x\n".repeat(100), "x\n".repeat(100)).brief())
        val long = (1..50).joinToString("\n")
        val rows = compare(long, long.replace("\n25\n", "\n"))
        assertEquals(listOf("..21", "=22", "=23", "=24", "-25", "=26", "=27", "=28", "..22"), rows.brief())
        assertEquals(26 to 25, rows[5].left to rows[5].right)
        assertEquals("-a⟨U+202E⟩b+ab", compare("a\u202Eb", "ab").brief().single())
        // Nothing in common, and far too many lines to compare each with each.
        val began = System.nanoTime()
        assertEquals(30_000, compare((1..30_000).joinToString("\n"), (1..30_000).joinToString("\n") { "x$it" }).size)
        assertTrue(System.nanoTime() - began < 5_000_000_000)
    }

    @Test fun `reads patches`() {
        val patch = "diff --git a/x.kt b/y.kt\nindex 1..2\n--- a/x.kt\n+++ b/y.kt\n@@ -10,3 +10,4 @@ fun a\n one\n-two\n-three\n+TWO\n+3\n+four\n end\n@@ -30 +31 @@\n---x\n+y\ndiff --git a/z b/z\n--- a/z\n+++ /dev/null\n@@ -1 +0,0 @@\n-gone\n\\ No newline at end of file"
        val files = parsePatch(patch)
        assertEquals(listOf("y.kt", "z"), files.map { it.name })
        assertEquals(listOf("..9", "=one", "-two+TWO", "-three+3", "+four", "=end", "..16", "---x+y"), files[0].rows.brief())
        assertEquals(12 to 12, files[0].rows[3].left to files[0].rows[3].right)
        // Models leave out most of that.
        assertEquals(listOf("-a+b", "=c"), parsePatch("-a\n+b\n c").single().rows.brief())
        assertTrue(parsePatch("just words\nand more").isEmpty())
        assertEquals("...\n10  one\n- two\n- three\n11 +TWO\n12 +3\n", GitHub.numbered("@@ -10,3 +10,3 @@\n one\n-two\n-three\n+TWO\n+3"))
    }

    @Test fun `shows what a call changes`() {
        fun call(name: String, args: String, before: String? = null) = fileChange(ToolCall("1", name, arguments = args, before = before))?.brief()
        assertEquals(listOf("-a+b"), call("edit_file", """{"path":"x","old_text":"a","new_text":"b"}"""))
        assertEquals(listOf("=a", "+b"), call("write_file", """{"path":"x","content":"a\nb"}""", "a"))
        // With nothing to compare, or no difference, the person sees the arguments as they are.
        assertNull(call("write_file", """{"path":"x","content":"a"}"""))
        assertNull(call("write_file", """{"path":"x","content":"a"}""", "a"))
        assertNull(call("run_command", """{"command":"x"}"""))
    }

    @Test fun `knows a pull request's address`() {
        val pull = PullRequest("o", "r.x", 12)
        listOf("https://github.com/o/r.x/pull/12", "github.com/o/r.x/pull/12/files#diff", " o/r.x#12 ").forEach { assertEquals(it, pull, PullRequest.of(it)) }
        listOf("https://github.com.evil.example/o/r/pull/1", "https://github.com/o/../pull/1", "https://github.com/o/r/issues/1", "o/r", "https://example.org/https://github.com/o/r/pull/1").forEach { assertNull(it, PullRequest.of(it)) }
    }

    private val answers = ConcurrentHashMap<String, String>()
    private val asked = LinkedBlockingQueue<RecordedRequest>()
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                asked += request
                return answers[request.url.encodedPath]?.let { MockResponse(body = it) } ?: MockResponse(code = 404, body = """{"message":"Not Found"}""")
            }
        }
        start()
    }
    @After fun stop() = server.close()
    private val gitHub = GitHub(OkHttpClient(), server.url("/"))
    private fun args(vararg all: Pair<String, String>) = JsonObject(all.associate { (k, v) -> k to JsonPrimitive(v) })
    private val link = "pull_request" to "https://github.com/o/r/pull/3"

    @Test fun `reads a pull request, in parts`() = runBlocking {
        answers["/repos/o/r/pulls/3"] = """{"title":"Fix it","state":"open","body":null,"changed_files":3,"user":{"login":"ann"},"head":{"label":"o:fix","sha":"abc"},"base":{"label":"o:main"}}"""
        val big = "@@ -1 +1,1200 @@\\n" + "+long line of code here\\n".repeat(1200)
        answers["/repos/o/r/pulls/3/files"] = """[{"filename":"a.kt","status":"modified","additions":1,"deletions":1,"patch":"@@ -5 +5 @@\n-x\n+y"},{"filename":"b.kt","status":"added","additions":900,"deletions":0,"patch":"$big"},{"filename":"c.png","status":"added","additions":0,"deletions":0}]"""
        answers["/repos/o/r/pulls/3/comments"] = """[{"user":{"login":"bob"},"path":"a.kt","line":5,"body":"why?"}]"""
        answers["/repos/o/r/contents/src/a%20b.kt"] = "one\ntwo"
        val read = gitHub.tools(null) { it == "o/r/pull/3" }.single()
        assertTrue(read.known(args(link)))
        assertFalse(read.known(args("pull_request" to "o/other#3")))
        val first = read.run(args(link)).text
        assertTrue(first, listOf("Fix it", "bob on a.kt:5: why?", "- x\n5 +y", "[Part 1 of 3").all { it in first })
        assertTrue(read.run(args(link, "part" to "3")).text.contains("c.png"))
        // The third part came from the same look.
        assertEquals(3, asked.size)
        assertEquals("1  one\n2  two\n", read.run(args(link, "file" to "src/a b.kt")).text)
        assertEquals("abc", asked.last().url.queryParameter("ref"))
        assertTrue(read.run(args(link, "file" to "../../x")).failed)
        assertTrue(runCatching { read.run(args("pull_request" to "o/private#1")) }.exceptionOrNull()!!.message!!.contains("private"))
    }

    private fun file(text: String, sha: String = "f1") = """{"type":"file","encoding":"base64","sha":"$sha","content":"${java.util.Base64.getMimeEncoder().encodeToString(text.encodeToByteArray()).replace("\r\n", "\\n")}"}"""
    private fun tool(name: String) = gitHub.tools("token") { it == "o/r" }.first { it.name == name }
    private fun saved() = parse(asked.last().body!!.utf8()) as JsonObject
    private fun savedText() = String(java.util.Base64.getDecoder().decode(saved().text("content")))

    @Test fun `reads files and folders on GitHub`() = runBlocking {
        val read = tool("read_github_file")
        assertTrue(read.known(args("repository" to "https://github.com/o/r.git")) && !read.known(args("repository" to "o/other")))
        answers["/repos/o/r/contents/"] = """[{"name":"src","type":"dir"},{"name":"a.kt","type":"file"}]"""
        assertEquals("src/\na.kt", read.run(args("repository" to "o/r", "path" to "")).text)
        val long = (1..3000).joinToString("\n") { "line number $it" }
        answers["/repos/o/r/contents/a.kt"] = file(long)
        val first = read.run(args("repository" to "o/r", "path" to "/a.kt", "branch" to "fix/x")).text
        assertEquals("fix/x", asked.last().url.queryParameter("ref"))
        val next = Regex("Read on from line (\\d+)").find(first)!!.groupValues[1]
        val second = read.run(args("repository" to "o/r", "path" to "a.kt", "start_line" to next)).text
        // What a way out of the allowed repository would reach.
        answers["/repos/x/secret/contents/a"] = file("secret")
        // Together they're the whole file, and nothing is left out of either.
        assertEquals(long, (first.substringBeforeLast("[3000 lines") + second).trimEnd())
        listOf(args("repository" to "o/r/../x", "path" to "a"), args("repository" to "o/r", "path" to "../../../user"), args("repository" to "o/r", "path" to "a", "branch" to "../x"), args("repository" to "o/r", "path" to "a\\..\\..\\..\\..\\x\\secret\\contents\\a")).forEach { assertTrue(runCatching { read.run(it) }.exceptionOrNull() is ChatException) }
    }

    @Test fun `changes a piece of a file on GitHub, on a branch`() = runBlocking {
        val edit = tool("edit_github_file")
        assertTrue(edit.asks && !edit.known(args("repository" to "o/r")))
        assertEquals(edit.covers(args("repository" to "o/r", "branch" to "fix", "path" to "a")), edit.covers(args("repository" to "O/R", "branch" to "fix", "path" to "b")))
        answers["/repos/o/r"] = """{"default_branch":"trunk"}"""
        answers["/repos/o/r/git/ref/heads/trunk"] = """{"object":{"sha":"t1"}}"""
        answers["/repos/o/r/git/refs"] = "{}"
        answers["/repos/o/r/contents/a.kt"] = file("one\r\ntwo\r\nthree\r\n")
        suspend fun refused(vararg all: Pair<String, String>): String { val before = asked.size; return runCatching { edit.run(args("repository" to "o/r", *all)) }.exceptionOrNull()!!.message!!.also { assertTrue(it, asked.drop(before).all { r -> r.method == "GET" }) } }
        suspend fun change(vararg all: Pair<String, String>) = edit.run(args("repository" to "o/r", "message" to "Why", *all)).text

        // Starts the branch, once there's something to put on it.
        assertTrue("which is new" in change("branch" to "fix", "path" to "a.kt", "old_text" to "one\ntwo", "new_text" to "1\n2"))
        assertEquals("1\r\n2\r\nthree\r\n", savedText())
        assertEquals(listOf("PUT", "fix", "f1", "Why"), listOf(asked.last().method, saved().text("branch"), saved().text("sha"), saved().text("message")))
        val started = parse(asked.first { it.method == "POST" }.body!!.utf8()) as JsonObject
        assertEquals("refs/heads/fix" to "t1", started.text("ref") to started.text("sha"))

        answers["/repos/o/r/git/ref/heads/fix"] = """{"object":{"sha":"b1"}}"""
        asked.clear()
        change("branch" to "fix", "path" to "a.kt", "old_text" to "three", "new_text" to "")
        assertEquals("one\r\ntwo\r\n\r\n", savedText())
        assertEquals("fix", asked.first { it.url.encodedPath.endsWith("a.kt") }.url.queryParameter("ref"))
        assertTrue(asked.none { it.method == "POST" })

        assertTrue("main branch" in refused("branch" to "Trunk", "path" to "a.kt", "old_text" to "one", "new_text" to "1"))
        assertTrue("already a file" in refused("branch" to "fix", "path" to "a.kt", "content" to "all of it"))
        assertTrue("isn't in the file" in refused("branch" to "fix", "path" to "a.kt", "old_text" to "four", "new_text" to "4"))
        assertTrue("no file" in refused("branch" to "fix", "path" to "b.kt", "old_text" to "a", "new_text" to "b"))
        assertTrue("not both" in refused("branch" to "fix", "path" to "a.kt", "old_text" to "one", "new_text" to "1", "content" to "x"))
        assertTrue("branch's name" in refused("branch" to "fix?x=1", "path" to "a.kt", "old_text" to "one", "new_text" to "1"))
        // A new one goes in whole.
        answers["/repos/o/r/contents/b.kt"]?.let { error("$it") }
        runCatching { change("branch" to "fix", "path" to "b.kt", "content" to "new") }
        assertEquals("new", savedText())
        assertNull(saved().text("sha"))
        assertEquals(1, GitHub(OkHttpClient()).tools(null) { true }.size)
    }

    @Test fun `posts a review`() = runBlocking {
        answers["/repos/o/r/pulls/3"] = """{"head":{"sha":"abc"}}"""
        answers["/repos/o/r/pulls/3/reviews"] = """{"html_url":"https://github.com/o/r/pull/3#r1"}"""
        val post = gitHub.tools("token") { false }.first { it.name == "review_pull_request" }
        assertTrue(post.asks && !post.known(args(link)))
        val comments = JsonArray(listOf(JsonObject(mapOf("path" to JsonPrimitive("a.kt"), "line" to JsonPrimitive(5), "text" to JsonPrimitive("why?")))))
        assertTrue(post.run(JsonObject(args(link, "verdict" to "comment", "summary" to "Fine") + ("comments" to comments))).text.contains("#r1"))
        val sent = asked.last()
        assertEquals("Bearer token", sent.headers["Authorization"])
        val body = parse(sent.body!!.utf8()) as JsonObject
        assertEquals("COMMENT" to "abc", body.text("event") to body.text("commit_id"))
        assertEquals("RIGHT", (body.list("comments").single() as JsonObject).text("side"))
        assertTrue(post.run(args(link, "verdict" to "comment")).failed)
    }
}
