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
