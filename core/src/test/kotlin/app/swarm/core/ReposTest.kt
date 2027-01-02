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
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue

/** With a real Git repository behind an imitation of GitHub's API. */
class ReposTest {
    @get:Rule val temp = TemporaryFolder()

    private val windows = System.getProperty("os.name").startsWith("Windows")
    private val origin by lazy { temp.newFolder("origin") }
    private val asked = LinkedBlockingQueue<RecordedRequest>()
    private val pulls = mutableListOf<JsonObject>()
    private var downloads = 0

    private fun sh(vararg command: String, input: ByteArray = ByteArray(0), index: File? = null): ByteArray {
        val process = ProcessBuilder(*command).directory(origin).redirectError(ProcessBuilder.Redirect.DISCARD).apply {
            environment() += mapOf("GIT_AUTHOR_NAME" to "a", "GIT_AUTHOR_EMAIL" to "a@b", "GIT_COMMITTER_NAME" to "a", "GIT_COMMITTER_EMAIL" to "a@b")
            index?.let { environment()["GIT_INDEX_FILE"] = it.path }
        }.start()
        process.outputStream.use { it.write(input) }
        val out = process.inputStream.readBytes()
        check(process.waitFor() == 0) { "${command.toList()} failed" }
        return out
    }
    private fun git(vararg args: String, input: ByteArray = ByteArray(0), index: File? = null) = sh("git", *args, input = input, index = index).decodeToString().trim()
    private fun onGitHub(branch: String, path: String) = sh("git", "show", "$branch:$path").decodeToString()

    /** Commits these files to [branch] as somebody else would. */
    private fun others(branch: String, vararg files: Pair<String, String?>) {
        git("checkout", "-q", branch)
        files.forEach { (path, text) -> File(origin, path).run { if (text == null) delete() else { parentFile.mkdirs(); writeText(text) } } }
        git("add", "-A"); git("commit", "-q", "-m", "theirs")
        git("checkout", "-q", "--detach")
    }

    private fun answer(request: RecordedRequest): MockResponse {
        val path = request.url.encodedPath.removePrefix("/")
        val body = request.body?.utf8()?.let(::parse) as? JsonObject
        fun json(text: String) = MockResponse(body = text)
        val none = MockResponse(code = 404, body = """{"message":"Not Found"}""")
        if (path == "user/repos") return json("""[{"full_name":"o/r","description":"A thing","private":true},{"full_name":"o/old","archived":true}]""")
        if (path.startsWith("zip/")) { downloads++; assertNull(request.headers["Authorization"]); return MockResponse.Builder().body(Buffer().write(sh("git", "archive", "--format=zip", "--prefix=o-r-abc/", path.removePrefix("zip/")))).build() }
        if (path == "repos/o/r") return json("""{"default_branch":"main","permissions":{"push":true}}""")
        val rest = path.removePrefix("repos/o/r/")
        return when {
            rest.startsWith("zipball/") -> MockResponse.Builder().code(302).setHeader("Location", "/zip/${rest.removePrefix("zipball/")}").build()
            rest.startsWith("git/ref/heads/") -> try { json("""{"object":{"sha":"${git("rev-parse", "--verify", "refs/heads/" + rest.removePrefix("git/ref/heads/"))}"}}""") } catch (_: IllegalStateException) { none }
            rest.startsWith("git/trees/") -> json("""{"truncated":false,"tree":[${git("ls-tree", "-r", rest.removePrefix("git/trees/")).lines().joinToString(",") { line -> line.substringBefore('\t').split(' ').let { (mode, type, sha) -> """{"path":"${line.substringAfter('\t')}","mode":"$mode","type":"$type","sha":"$sha"}""" } }}]}""")
            rest == "git/blobs" -> json("""{"sha":"${git("hash-object", "-w", "--stdin", input = Base64.getDecoder().decode(body!!.text("content")))}"}""")
            rest == "git/trees" -> {
                val index = File(temp.root, "index").apply { delete() }
                git("read-tree", body!!.text("base_tree")!!, index = index)
                body.list("tree").filterIsInstance<JsonObject>().forEach { one ->
                    val at = one.text("path")!!
                    val sha = one.text("content")?.let { git("hash-object", "-w", "--stdin", input = it.encodeToByteArray()) } ?: one.text("sha")
                    if (sha == null) git("rm", "-q", "--cached", at, index = index) else git("update-index", "--add", "--cacheinfo", "${one.text("mode")},$sha,$at", index = index)
                }
                json("""{"sha":"${git("write-tree", index = index)}"}""")
            }
            rest.startsWith("git/commits/") -> json("""{"tree":{"sha":"${git("rev-parse", rest.removePrefix("git/commits/") + "^{tree}")}"}}""")
            rest.startsWith("compare/") -> json("""{"merge_base_commit":{"sha":"${rest.removePrefix("compare/").split("...").let { (a, b) -> git("merge-base", a, b) }}"}}""")
            rest == "git/commits" -> json("""{"sha":"${git("commit-tree", body!!.text("tree")!!, *body.list("parents").flatMap { listOf("-p", (it as JsonPrimitive).content) }.toTypedArray(), "-m", body.text("message")!!)}"}""")
            rest == "git/refs" -> { git("update-ref", body!!.text("ref")!!, body.text("sha")!!); json("{}") }
            rest.startsWith("git/refs/heads/") -> { assertEquals("false", body!!.text("force")); git("update-ref", "refs/heads/" + rest.removePrefix("git/refs/heads/"), body.text("sha")!!); json("{}") }
            rest == "pulls" && body != null -> { pulls += body; json("""{"number":7,"html_url":"https://github.com/o/r/pull/7"}""") }
            rest == "pulls" -> json(if (pulls.isEmpty()) "[]" else """[{"html_url":"https://github.com/o/r/pull/7"}]""")
            else -> none
        }
    }

    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest): MockResponse { asked += request; return try { answer(request) } catch (e: Throwable) { MockResponse(code = 500, body = """{"message":"$e"}""") } } }
        start()
    }
    @After fun stop() = server.close()

    private val gitHub = GitHub(OkHttpClient(), server.url("/"))
    private val dir by lazy { temp.newFolder("store") }
    private fun checkouts() = Checkouts(ChatStore(dir), gitHub)

    private fun start() {
        assumeTrue(!windows)
        git("init", "-q", "-b", "main")
        File(origin, "src").mkdirs()
        File(origin, "src/a.txt").writeText("one\ntwo\nthree\n")
        File(origin, "src/gone.txt").writeText("bye\n")
        File(origin, "run.sh").apply { writeText("#!/bin/sh\necho hi\n"); setExecutable(true) }
        File(origin, "pic.bin").writeBytes(byteArrayOf(0, 1, 2, -1))
        File(origin, "win.bat").writeText("first\nsecond\n")
        File(origin, ".gitattributes").writeText("*.bat text eol=crlf\nhidden.txt export-ignore\n")
        File(origin, "hidden.txt").writeText("hidden\n")
        File(origin, ".gitignore").writeText("out/\n")
        java.nio.file.Files.createSymbolicLink(File(origin, "link").toPath(), File("src/a.txt").toPath())
        git("add", "-A"); git("commit", "-q", "-m", "first"); git("checkout", "-q", "--detach")
    }

    /** What the sandbox does, here. */
    private fun box(seen: MutableList<CodeJob> = mutableListOf()): suspend (CodeJob) -> Ran = { job ->
        seen += job
        val work = temp.newFolder()
        job.files.forEach { (name, bytes) -> File(work, name).writeBytes(bytes) }
        val process = ProcessBuilder("bash", "-c", job.code.replace("cd /work ", "cd '$work' ")).directory(work).redirectErrorStream(true).start()
        val out = process.inputStream.readBytes().decodeToString()
        val exit = process.waitFor()
        Ran(out, exit, false, listOf("swarm-changes.zip").map { File(work, it) }.filter { it.isFile }.map { it.name to it.readBytes() }, emptyList())
    }

    private fun args(vararg of: Pair<String, String>) = JsonObject(of.associate { it.first to JsonPrimitive(it.second) })
    private class Kit(val tools: List<Tool>) { suspend fun use(name: String, args: JsonObject) = tools.first { it.name == name }.run(args) }
    private fun kit(chat: String = "c1", box: (suspend (CodeJob) -> Ran)? = null, token: String? = "t", all: Checkouts = checkouts()): Kit {
        val repos = RepoTools(gitHub, token, mapOf("r" to all.open(chat, "o/r", token)))
        return Kit(fileTools(repos.mounts) + repos.tools(box, online = true))
    }

    @Test fun `brings in the main branch, and has clashes settled`() = runBlocking {
        start()
        val kit = kit()
        kit.use("edit_file", args("path" to "r/src/a.txt", "old_text" to "two", "new_text" to "2"))
        kit.use("edit_file", args("path" to "r/win.bat", "old_text" to "second", "new_text" to "2nd"))
        kit.use("remove_repository_file", args("path" to "r/src/gone.txt"))
        assertTrue(kit.use(UPDATE_BRANCH, args()).failed)
        assertFalse(kit.use("push_changes", args("message" to "ours", "branch" to "b")).failed)
        others("main", "src/a.txt" to "one\nTWO\nthree\n", "win.bat" to "zero\nfirst\nsecond\n", "src/theirs.txt" to "t\n", "pic.bin" to null)
        val said = kit.use(UPDATE_BRANCH, args())
        assertTrue(said.text, "src/a.txt: 1 place" in said.text && "win.bat" !in said.text)
        assertTrue("<<<<<<< b\n2\n=======\nTWO\n>>>>>>> main" in kit.use("read_file", args("path" to "r/src/a.txt")).text)
        assertTrue("Settle those first" in kit.use("push_changes", args("message" to "merge")).text)
        kit.use("write_file", args("path" to "r/src/a.txt", "content" to "one\n2 TWO\nthree\n"))
        val pushed = kit.use("push_changes", args("message" to "merge"))
        assertFalse(pushed.text, pushed.failed)
        // It follows both, so there's nothing left to clash.
        assertEquals(git("rev-parse", "main"), git("merge-base", "main", "b"))
        assertEquals(listOf("src/a.txt", "src/gone.txt", "win.bat"), git("diff", "--name-only", "main", "b").lines())
        assertEquals("one\n2 TWO\nthree\n", onGitHub("b", "src/a.txt"))
        assertEquals("zero\nfirst\n2nd\n", onGitHub("b", "win.bat"))
        assertTrue("already has everything" in kit.use(UPDATE_BRANCH, args()).text)
        kit.use("write_file", args("path" to "r/more.txt", "content" to "x\n"))
        assertFalse(kit.use("push_changes", args("message" to "more")).failed)
        assertEquals("x\n", onGitHub("b", "more.txt"))
    }

    @Test fun `undoes changes to a copy, pushed or not`() = runBlocking {
        start()
        val store = ChatStore(temp.newFolder())
        val log = UndoLog(store); val all = checkouts()
        fun kit(message: String) = Recorder(log, "c1", message).let { it to Kit(RepoTools(gitHub, "t", mapOf("r" to all.open("c1", "o/r", "t", it))).run { fileTools(mounts) + tools(box(), online = true) }) }
        val (one, first) = kit("m1")
        assertFalse(first.use("edit_file", args("path" to "r/src/a.txt", "old_text" to "two", "new_text" to "2")).failed)
        assertFalse(first.use("remove_repository_file", args("path" to "r/run.sh")).failed)
        assertFalse(first.use("run_in_repository", args("command" to "echo 3 >> src/a.txt; echo new > made.txt; rm src/gone.txt")).failed)
        assertEquals(setOf("src/a.txt" to EditKind.CHANGED, "run.sh" to EditKind.DELETED, "made.txt" to EditKind.MADE, "src/gone.txt" to EditKind.DELETED), one.edits.map { it.path to it.kind }.toSet())
        assertFalse(first.use("push_changes", args("message" to "x", "branch" to "b")).failed)
        val (two, second) = kit("m2")
        assertFalse(second.use("write_file", args("path" to "r/src/a.txt", "content" to "all new")).failed)
        assertEquals(1, two.edits.size)

        val heard = mutableListOf<FileEdit>()
        log.undo("c1", setOf("m1", "m2"), { all.open("c1", "o/r", "t") }) { kept, how -> heard += FileEdit(kept.folder, kept.path, EditKind.CHANGED).how() }
        assertEquals(heard.toString(), 5, heard.count { it.state == EditState.UNDONE })
        // What was pushed has to be pushed again, as it was.
        val (_, third) = kit("m3")
        assertFalse(third.use("push_changes", args("message" to "back")).failed)
        assertEquals("", git("diff", "--name-only", "main", "b"))
    }

    @Test fun `works in a copy and pushes it`() = runBlocking {
        start()
        val kit = kit()
        assertEquals(listOf(".gitattributes", ".gitignore", "link", "pic.bin", "run.sh", "src/", "win.bat"), kit.use("list_folder", args("path" to "r")).text.lines())
        assertEquals("one\ntwo\nthree\n\n", kit.use("read_file", args("path" to "r/src/a.txt")).text)
        assertEquals("r/src/a.txt:2: two", kit.use("search_files", args("text" to "TWO")).text)
        assertTrue(kit.use("read_file", args("path" to "r/link")).text.contains("link to \"src/a.txt\""))
        assertFalse(kit.use("edit_file", args("path" to "r/src/a.txt", "old_text" to "two", "new_text" to "2")).failed)
        assertFalse(kit.use("edit_file", args("path" to "r/win.bat", "old_text" to "second", "new_text" to "2nd")).failed)
        assertFalse(kit.use("write_file", args("path" to "r/new/b.txt", "content" to "b\n")).failed)
        assertFalse(kit.use("write_file", args("path" to "r/run.sh", "content" to "#!/bin/sh\necho ho\n")).failed)
        assertEquals("Deleted r/src/gone.txt.", kit.use("remove_repository_file", args("path" to "r/src/gone.txt")).text)
        assertTrue(kit.use("write_file", args("path" to "r/.git/config", "content" to "x")).failed)
        assertTrue(kit.use("write_file", args("path" to "r/src/a.txt/b", "content" to "x")).failed)
        assertTrue(kit.use("write_file", args("path" to "r/src", "content" to "x")).failed)
        assertTrue(kit.use("open_pull_request", args("title" to "x", "body" to "")).failed)
        val diff = kit.use("repository_changes", args()).text
        assertTrue(diff, listOf("changed  src/a.txt", "new  new/b.txt", "deleted  src/gone.txt", "- two\n+ 2\n").all { it in diff })
        // Nothing of that is anywhere but here.
        assertTrue(asked.all { it.method == "GET" })

        val pushed = kit.use("push_changes", args("message" to "Change things", "branch" to "fix-it"))
        assertFalse(pushed.text, pushed.failed)
        assertEquals("one\n2\nthree\n", onGitHub("fix-it", "src/a.txt"))
        assertEquals("b\n", onGitHub("fix-it", "new/b.txt"))
        // Packed with other line endings than Git has.
        assertEquals("first\n2nd\n", onGitHub("fix-it", "win.bat"))
        assertEquals("100755", git("ls-tree", "fix-it", "run.sh").substringBefore(' '))
        assertEquals(setOf("new/b.txt", "run.sh", "src/a.txt", "src/gone.txt", "win.bat"), git("diff", "--name-only", "main", "fix-it").lines().toSet())
        assertEquals("one\ntwo\nthree\n", onGitHub("main", "src/a.txt"))

        // Carries on after a restart, without getting it all again.
        val later = kit()
        assertTrue(later.use("push_changes", args("message" to "x")).text.startsWith("There's nothing to push"))
        assertFalse(later.use("edit_file", args("path" to "r/win.bat", "old_text" to "2nd", "new_text" to "zwei")).failed)
        assertFalse(later.use("edit_file", args("path" to "r/src/a.txt", "old_text" to "2", "new_text" to "two")).failed)
        later.use("push_changes", args("message" to "More")).let { assertFalse(it.text, it.failed) }
        assertEquals("first\nzwei\n", onGitHub("fix-it", "win.bat"))
        assertEquals("one\ntwo\nthree\n", onGitHub("fix-it", "src/a.txt"))
        assertEquals(1, downloads)
        assertTrue(later.use("open_pull_request", args("title" to "Fix", "body" to "b", "draft" to "true")).text.contains("/pull/7"))
        assertEquals(listOf("fix-it", "main", "true"), pulls.single().run { listOf(text("head"), text("base"), text("draft")) })
        assertTrue(later.use("open_pull_request", args("title" to "Fix", "body" to "b")).text.startsWith("There's already"))
    }

    @Test fun `each chat has its own copy, and keeps up`() = runBlocking {
        start()
        val all = checkouts()
        kit("c1", all = all).use("write_file", args("path" to "r/mine.txt", "content" to "x"))
        assertTrue(kit("c2", all = all).use("read_file", args("path" to "r/mine.txt")).failed)
        others("main", "src/a.txt" to "newer\n")
        assertEquals("newer\n\n", kit("c2", all = all).use("read_file", args("path" to "r/src/a.txt")).text)
        assertEquals("one\ntwo\nthree\n\n", kit("c1", all = all).use("read_file", args("path" to "r/src/a.txt")).text)
        all.forget("c1")
        assertTrue(kit("c1", all = all).use("read_file", args("path" to "r/mine.txt")).failed)
        val kept = File(dir, "repos").list()!!.size
        all.tidy(setOf("c2"))
        assertEquals(kept, File(dir, "repos").list()!!.size)
        File(dir, "repos").listFiles()!!.forEach { it.setLastModified(1) }
        all.tidy(setOf("c2"))
        assertEquals(1, File(dir, "repos").list()!!.size)
    }

    @Test fun `never loses what others did`() = runBlocking {
        start()
        val kit = kit()
        kit.use("edit_file", args("path" to "r/src/a.txt", "old_text" to "two", "new_text" to "2"))
        listOf("main", "release/2", "../x").forEach { assertTrue(it, kit.use("push_changes", args("message" to "m", "branch" to it)).failed) }
        git("branch", "taken", "main")
        assertTrue(kit.use("push_changes", args("message" to "m", "branch" to "taken")).text.contains("already a branch"))
        kit.use("push_changes", args("message" to "m", "branch" to "work")).let { assertFalse(it.text, it.failed) }
        assertTrue(kit.use("push_changes", args("message" to "m", "branch" to "other")).text.startsWith("There's nothing"))

        // Elsewhere on the same branch: fine.
        others("work", "theirs.txt" to "t\n")
        kit.use("edit_file", args("path" to "r/src/a.txt", "old_text" to "three", "new_text" to "3"))
        kit.use("push_changes", args("message" to "m")).let { assertFalse(it.text, it.failed) }
        assertEquals("t\n" to "one\n2\n3\n", onGitHub("work", "theirs.txt") to onGitHub("work", "src/a.txt"))
        assertEquals("t\n\n", kit.use("read_file", args("path" to "r/theirs.txt")).text)
        // The same file: not.
        others("work", "src/a.txt" to "all theirs\n")
        kit.use("edit_file", args("path" to "r/src/a.txt", "old_text" to "one", "new_text" to "1"))
        assertTrue(kit.use("push_changes", args("message" to "m")).text.contains("Someone else changed"))
        assertEquals("all theirs\n", onGitHub("work", "src/a.txt"))
        assertTrue(kit.use("start_over", args("branch" to "work")).text.contains("keep or discard"))
        assertTrue(kit.use("start_over", args("branch" to "work", "changes" to "keep")).text.contains("also changed"))
        assertFalse(kit.use("start_over", args("branch" to "work", "changes" to "discard")).failed)
        assertEquals("all theirs\n\n", kit.use("read_file", args("path" to "r/src/a.txt")).text)

        // Merged, and the branch is gone.
        git("update-ref", "refs/heads/main", "work"); git("branch", "-D", "work")
        kit.use("write_file", args("path" to "r/next.txt", "content" to "n\n"))
        assertTrue(kit.use("push_changes", args("message" to "m")).text.contains("isn't on GitHub any more"))
        assertTrue(kit.use("start_over", args("changes" to "keep")).text.contains("next.txt"))
        kit.use("push_changes", args("message" to "m")).let { assertTrue(it.text, !it.failed && "swarm/" in it.text) }
        // One that GitHub leaves out of what it packs.
        kit.use("write_file", args("path" to "r/hidden.txt", "content" to "mine\n"))
        assertTrue(kit.use("push_changes", args("message" to "m")).text.contains("leaves out"))
    }

    @Test fun `runs commands on it and keeps what they change`() = runBlocking {
        start()
        val jobs = mutableListOf<CodeJob>()
        val kit = kit(box = box(jobs))
        kit.use("edit_file", args("path" to "r/src/a.txt", "old_text" to "two", "new_text" to "2"))
        kit.use("remove_repository_file", args("path" to "r/pic.bin"))
        kit.use("write_file", args("path" to "r/src/new.txt", "content" to "new\n"))
        val ran = kit.use("run_in_repository", args("command" to "cat src/a.txt src/new.txt; ls pic.bin 2>/dev/null; ./run.sh; readlink link; git status --short\nmkdir out; echo x > out/x; echo more >> src/new.txt; rm src/gone.txt; printf '\\0\\1' > raw; chmod +x raw; exit 3"))
        assertTrue(ran.text, ran.failed && "error code 3" in ran.text)
        assertTrue(ran.text, ran.text.startsWith("one\n2\nthree\nnew\nhi\nsrc/a.txt\n\n"))
        assertEquals("[It changed: raw, src/gone.txt (deleted), src/new.txt. Put back what shouldn't be pushed.]", ran.text.lines().last())
        assertFalse(jobs.single().files.values.any { "Bearer" in it.decodeToString() })
        assertEquals("new\nmore\n\n", kit.use("read_file", args("path" to "r/src/new.txt")).text)
        kit.use("push_changes", args("message" to "m", "branch" to "w")).let { assertFalse(it.text, it.failed) }
        assertArrayEquals(byteArrayOf(0, 1), sh("git", "show", "w:raw"))
        assertEquals("100755", git("ls-tree", "w", "raw").substringBefore(' '))
        assertEquals(setOf("pic.bin", "raw", "src/a.txt", "src/gone.txt", "src/new.txt"), git("diff", "--name-only", "main", "w").lines().toSet())
        // Undone again: nothing left to tell.
        kit.use("run_in_repository", args("command" to "true")).let { assertEquals("[It printed nothing.]", it.text) }
        // Nothing the code does gets a file where none belongs.
        kit.use("run_in_repository", args("command" to "rm -rf .git")).let { assertTrue(it.text, "wasn't kept" in it.text) }
        assertEquals("new\nmore\n\n", kit.use("read_file", args("path" to "r/src/new.txt")).text)
    }

    @Test fun `asks about what leaves, and not about the copy`() = runBlocking {
        start()
        val kit = kit(box = box())
        suspend fun doubt(name: String, args: JsonObject) = kit.tools.first { it.name == name }.let { if (it.known(args)) null else if (!it.asks) null else it.doubt!!(args, true) }
        assertNull(doubt("write_file", args("path" to "r/.github/workflows/x.yml", "content" to "x")))
        assertNull(doubt("run_in_repository", args("command" to "ls")))
        assertNull(doubt("run_in_repository", args("command" to "npm ci", "sites" to "npm")))
        assertEquals(listOf("evil.example"), doubt("run_in_repository", args("command" to "ls", "sites" to "evil.example"))!!.covers)
        kit.use("write_file", args("path" to "r/src/b.txt", "content" to "x"))
        assertNull(doubt("push_changes", args("message" to "m", "branch" to "w")))
        assertTrue(doubt("push_changes", args("message" to "m", "branch" to "main"))!!.once)
        assertNull(doubt("open_pull_request", args("title" to "m")))
        // Once there is something from the web in the chat, that is asked about, as anyone may be able to read it.
        listOf("push_changes", "open_pull_request").forEach { name -> assertEquals("o/r", kit.tools.first { it.name == name }.publishes(args())) }
        assertNull(kit.tools.first { it.name == "write_file" }.publishes(args("path" to "r/a")))
        kit.use("write_file", args("path" to "r/.github/workflows/x.yml", "content" to "x"))
        assertNotNull(doubt("push_changes", args("message" to "m", "branch" to "w")))
        // Without a token there's nothing to push with.
        assertTrue(kit(token = null).tools.none { it.name == "push_changes" || it.name == "open_pull_request" })
        assertEquals(listOf(GitHubRepository("o/r", "A thing", closed = true)), gitHub.repositories("t"))
    }

    @Test fun `takes repositories as people write them`() {
        val project = Project(name = "p", repos = "o/r\nhttps://github.com/O/R.git\n github.com/a/b/ \nhttps://gitlab.com/x/y\nwords")
        assertEquals(listOf("o/r", "a/b"), project.onGitHub)
        assertEquals(listOf("o/r" to true, "a/b" to true, "https://gitlab.com/x/y" to false, "words" to false), project.linkedRepos.map { it.name to it.copied })
        assertEquals("a/b", project.unlinkingRepo("O/r").unlinkingRepo("words").unlinkingRepo("https://gitlab.com/x/y").onGitHub.single())
        assertEquals(project, project.linkingRepo("github.com/A/B"))
        assertEquals(listOf("o/r", "a/b", "c/d"), project.linkingRepo("https://github.com/c/d.git").onGitHub)
        try { project.linkingRepo("words"); error("taken") } catch (_: ChatException) { }
        try { RepoZip(ByteArray(100)); error("taken") } catch (_: ChatException) { }
        try { RepoZip(byteArrayOf(0x50, 0x4b, 5, 6) + ByteArray(6) + byteArrayOf(9, 0) + ByteArray(10)); error("taken") } catch (_: ChatException) { }
    }

    @Test fun `shows the person what changed in a copy, and saves what they type`() = runBlocking<Unit> {
        start()
        val copies = checkouts()
        val copy = copies.open("c", "o/r", null)
        val desk = Workbench("c", listOf(Mount("r", "github.com/o/r", "k", readOnly = false, copy), Mount("locked", "x", "l", readOnly = true, LocalFiles(temp.newFolder("locked")))), UndoLog(ChatStore(dir)))
        // Looking doesn't make a copy.
        assertEquals(listOf("r" to true, "locked" to false), desk.changes().places.map { it.name to it.repository })
        assertEquals(0, downloads)
        copy.write("src/a.txt", "one\nTWO\nthree\nfour\n".encodeToByteArray(), copy.version("src/a.txt"))
        copy.write("b.bin", byteArrayOf(0, 1), null)
        copy.remove("src/gone.txt")
        assertEquals(
            listOf(ChangedFile("k", "b.bin", EditKind.MADE, waits = true), ChangedFile("k", "src/a.txt", EditKind.CHANGED, 2, 1, true), ChangedFile("k", "src/gone.txt", EditKind.DELETED, 0, 1, true)),
            desk.changes().files,
        )
        assertEquals(PanelAnswer.Change("one\ntwo\nthree\n", "one\nTWO\nthree\nfour\n"), desk.change("k", "src/a.txt"))
        assertEquals("It isn't a text file.", desk.change("k", "b.bin").problem)
        assertEquals(listOf("src" to true, ".gitattributes" to false), desk.folder("k", "").entries.take(2).map { it.name to it.folder })
        val file = desk.file("k", "src/a.txt")
        val saved = desk.answer(PanelAsk.Save("k", "src/a.txt", "one\n", file.version)) as PanelAnswer.Saved
        assertEquals("one\n" to saved.version, desk.file("k", "src/a.txt").run { text to version })
        suspend fun no(ask: PanelAsk) = try { desk.answer(ask); "" } catch (e: ChatException) { e.message!! }
        assertTrue("changed since you opened it" in no(PanelAsk.Save("k", "src/a.txt", "mine", file.version)))
        assertTrue("already a file" in no(PanelAsk.Save("k", "run.sh", "mine", null)))
        assertTrue("reading only" in no(PanelAsk.Save("l", "new.txt", "mine", null)))
        assertTrue("outside" in no(PanelAsk.File("k", "../x")))
        assertTrue("text file" in no(PanelAsk.File("k", "b.bin")))
        assertTrue("doesn't work in that folder" in no(PanelAsk.File("other", "a")))
    }

    /** What a workspace on the server does, in a folder here. */
    private inner class FolderBox(val top: File = temp.newFolder()) : WorkBox {
        var up = false
        var opened = 0
        override suspend fun open(): Boolean { opened++; return !up.also { up = true } }
        override suspend fun put(path: String, bytes: ByteArray) { File(top, path).run { parentFile.mkdirs(); writeBytes(bytes) } }
        override suspend fun get(path: String) = File(top, path).readBytes()
        override suspend fun run(command: String, at: String, env: Map<String, String>, seconds: Int?, sites: List<String>, said: (String) -> Unit): WorkEnded = kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) {
            val process = ProcessBuilder("bash", "-c", command).directory(File(top, at)).redirectErrorStream(true).apply { environment() += env }.start()
            try {
                val reader = process.inputStream.reader()
                while (process.isAlive || reader.ready()) if (reader.ready()) { val part = CharArray(1000); said(String(part, 0, reader.read(part))) } else Thread.sleep(5)
            } finally { process.descendants().forEach { it.destroyForcibly() }; process.destroyForcibly() }
            WorkEnded(process.waitFor(), false, at)
        }
        override suspend fun stop() { up = false; top.listFiles()!!.forEach { it.deleteRecursively() } }
    }

    private fun spaced(all: Checkouts, spaces: Workspaces, setup: BuildSetup = BuildSetup(), secrets: Map<String, String> = emptyMap(), chat: String = "c1"): Kit {
        all.onChange = spaces::changed
        val copies = mapOf("r" to all.open(chat, "o/r", "t"))
        val repos = RepoTools(gitHub, "t", copies)
        return Kit(fileTools(repos.mounts) + repos.tools(null, online = true, RepoSpace(chat, spaces, WorkKit(setup, secrets, copies, true), previews = true)))
    }

    @Test fun `keeps a copy and its workspace alike, both ways`() = runBlocking<Unit> {
        start()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        val box = FolderBox()
        val spaces = Workspaces(scope) { box }
        val all = checkouts()
        val kit = spaced(all, spaces, BuildSetup("echo ready > ../.ready; echo setup-says"), mapOf("TOKEN" to "s3cret-value"))
        suspend fun run(command: String) = kit.use("run_in_repository", args("command" to command))
        suspend fun read(path: String) = kit.use("read_file", args("path" to "r/$path")).text
        kit.use("edit_file", args("path" to "r/src/a.txt", "old_text" to "two", "new_text" to "2"))

        val first = run("cat src/a.txt ../.ready; readlink link; ./run.sh; git status --short; mkdir out; echo x > out/x; echo made > made.txt; rm src/gone.txt; echo \$TOKEN; echo later > .hid")
        assertTrue(first.text, listOf("2", "ready", "src/a.txt", "hi").all { it in first.text.lines() } && "s3cret" !in first.text && "M " !in first.text)
        assertTrue(first.text, "r/made.txt" in first.text && "r/src/gone.txt" in first.text && "out/x" !in first.text)
        assertTrue("made" in read("made.txt"))
        assertTrue(kit.use("read_file", args("path" to "r/src/gone.txt")).failed)

        // What's ignored stays there, and only what's new goes across.
        kit.use("remove_repository_file", args("path" to "r/made.txt"))
        kit.use("edit_file", args("path" to "r/src/a.txt", "old_text" to "three", "new_text" to "3"))
        val second = run("cat out/x src/a.txt; ls made.txt; chmod +x pic.bin; git commit -qam mine; echo more >> src/a.txt; exit 3")
        assertTrue(second.failed && "error code 3" in second.text && "cannot access" in second.text && "\n3" in second.text)
        assertTrue("more" in read("src/a.txt"))
        assertEquals("100755", all.open("c1", "o/r", null).known()!!.changes.getValue("pic.bin").mode)
        assertEquals(1, spaces.runs("c1").count { it.by == RunBy.SETUP })

        // Too much at once isn't kept, and says so.
        assertTrue("wasn't kept" in run("head -c 20000000 /dev/urandom > big").text)
        assertTrue(kit.use("read_file", args("path" to "r/big")).failed)
        run("rm big")

        // Gone, as after a restart of the server: the next one starts from what the chat has.
        box.stop()
        assertTrue(run("cat src/a.txt; ls out").text.let { "more" in it && "cannot access" in it })
        assertEquals(2, spaces.runs("c1").count { it.by == RunBy.SETUP })

        // Starting afresh from another commit brings that over as a whole.
        others("main", "src/theirs.txt" to "t\n", "pic.bin" to null)
        assertFalse(kit.use(START_OVER, args("changes" to "discard")).failed)
        assertTrue(run("cat src/a.txt src/theirs.txt; ls pic.bin").text.let { "two" in it && "\nt" in it && "cannot access" in it })
        assertTrue(all.open("c1", "o/r", null).known()!!.changes.isEmpty())
    }

    @Test fun `an app goes on running and sees changes at once`() = runBlocking<Unit> {
        start()
        val spaces = Workspaces(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)) { FolderBox() }
        val kit = spaced(checkouts(), spaces)
        val port = java.net.ServerSocket(0).use { it.localPort }
        val started = kit.use(START_APP, args("command" to "echo up; exec python3 -u -m http.server $port --bind 127.0.0.1", "port" to "$port"))
        assertTrue(started.text, !started.failed && "http://localhost:$port" in started.text)
        fun page() = java.net.URI("http://127.0.0.1:$port/src/a.txt").toURL().readText()
        assertEquals("one\ntwo\nthree\n", page())
        kit.use("edit_file", args("path" to "r/src/a.txt", "old_text" to "two", "new_text" to "2"))
        kotlinx.coroutines.withTimeout(20_000) { while (page() != "one\n2\nthree\n") kotlinx.coroutines.delay(100) }
        assertTrue("GET /src/a.txt" in kit.use(CHECK_APP, args()).text)
        assertTrue("Stopped" in kit.use(CHECK_APP, args("stop" to "true")).text)
        assertTrue("isn't running" in kit.use(CHECK_APP, args()).text)
        assertTrue(kit.use(START_APP, args("command" to "echo oops; exit 2", "port" to "$port")).let { it.failed && "ended by itself" in it.text && "oops" in it.text })
    }
}
