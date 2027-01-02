package app.swarm.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** What goes ahead by itself and what doesn't. Git is the real one. */
class CareTest {
    @get:Rule val folder = TemporaryFolder()
    private val windows = System.getProperty("os.name").startsWith("Windows")
    private lateinit var repo: File

    private fun git(vararg args: String, at: File = repo) {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=T", "-c", "user.email=t@example.org", "-c", "commit.gpgsign=false", "-c", "protocol.file.allow=always") + args).directory(at).redirectErrorStream(true).start()
        val said = process.inputStream.reader().readText()
        assertEquals(said, 0, process.waitFor())
    }

    @Before fun start() {
        assumeTrue(runCatching { ProcessBuilder("git", "--version").start().waitFor() == 0 }.getOrDefault(false))
        val far = folder.newFolder("far.git")
        git("init", "-q", "--bare", "-b", "trunk2", at = far)
        repo = folder.newFolder("repo")
        git("init", "-q", "-b", "trunk2")
        File(repo, "src").mkdir()
        File(repo, "src/a.txt").writeText("a")
        git("add", "."); git("commit", "-qm", "one")
        git("remote", "add", "origin", far.path)
        git("push", "-q", "-u", "origin", "trunk2")
        git("remote", "set-head", "origin", "trunk2")
        git("switch", "-q", "-c", "fix")
    }

    private fun doubt(command: String, at: File = repo) = runBlocking { commandDoubt(at, command) }
    private fun goes(vararg commands: String) = commands.forEach { assertNull("$it: ${doubt(it)?.why}", doubt(it)) }
    private fun asks(vararg commands: String) = commands.forEach { assertNotNull(it, doubt(it)) }

    @Test fun `everyday git goes ahead`() {
        goes(
            "git status", "git status --short; git diff --stat", "git status && git log --oneline -5", "git log --format='%h %s' -n 3 | head -2", "git diff trunk2..fix -- src/a.txt",
            "git add -A\ngit commit -m \"Fix it (again) & more; done\"", "git commit -am 'two\n\nlines'", "git switch -c other", "git checkout -b third", "git fetch origin", "git pull origin trunk2",
            "git show HEAD:src/a.txt", "git branch --show-current 2>&1", "git -C src/.. status".replace("src/..", "."), "git stash push -m x", "cat src/a.txt", "ls src", "git restore --staged src/a.txt",
        )
    }

    @Test fun `commands that could do more are questions`() {
        asks(
            "git status > x", "git log `id`", "git log \$(id)", "git log \"\$(id)\"", "git status & id", "git status || id", "git status; id", "git status\nid", "git status | sh", "X=1 git status", "id",
            "git diff --output=/tmp/x", "git diff --outp=x", "git diff --ext-diff", "git -c core.pager=id log", "git --exec-path=. status", "git diff /etc/passwd /etc/hosts", "git diff ../x y", "git grep -O x", "git diff --no-index a b",
            "git checkout src/a.txt", "git checkout .", "git reset --hard", "git clean -fd", "git rebase -x id trunk2", "git config user.name x", "git remote add x y", "git fetch https://example.org/x", "git fetch ext::id", "git fetch nowhere",
            "git tag v1", "git branch -D fix", "git commit -m 'a\" --exec \"b'", "git log 'a\\'", "git log ''", "git log 'a'b", "git log @{u}", "git log --% x", "git log ‘a’", "git submodule update", "git add .env", "git worktree add x",
            "cat /etc/passwd", "cat ../x", "cat ~/x", "cat Env:PATH", "cat C:/x", "git status | cat", "cd / ; git status", "cd .. && git status", "git -C .. status", "cat", "", "|", "git status |",
        )
        assertEquals(listOf("git", "commit", "-m", "a b"), plainCommands("git commit -m 'a b'")!!.single().words)
    }

    @Test fun `links don't lead out`() {
        val out = folder.newFolder("out").also { File(it, "secret").writeText("x") }
        assumeTrue(runCatching { Files.createSymbolicLink(File(repo, "l").toPath(), out.toPath()) }.isSuccess)
        asks("cat l/secret", "ls l", "git -C l status", "cd l; git status")
    }

    @Test fun `only the top of a repository counts as one`() {
        val plain = folder.newFolder("plain")
        assertNotNull(doubt("git status", plain))
        // Git takes a folder laid out like this for a repository, settings and all.
        listOf("objects", "refs").forEach { File(plain, it).mkdir() }
        File(plain, "HEAD").writeText("ref: refs/heads/main\n")
        File(plain, "config").writeText("[core]\n\tbare = true\n\tfsmonitor = id\n")
        assertNotNull(doubt("git status", plain))
        assertNotNull(doubt("git status", File(repo, "src")))
        // Several side by side in the folder that's linked.
        assertNull(doubt("cd repo; git status", folder.root))
        assertNull(doubt("git -C repo status", folder.root))
    }

    @Test fun `a repository that starts programs is a question`() {
        git("config", "branch.fix-pager.merge", "refs/heads/x"); git("config", "core.fsmonitor", "true")
        goes("git status")
        git("config", "core.fsmonitor", "./x")
        asks("git status", "git push origin fix")
        git("config", "--unset", "core.fsmonitor")
        goes("git status")
        git("config", "alias.status", "!id")
        asks("git status")
        git("config", "--unset", "alias.status")
        val hook = File(repo, ".git/hooks").apply { mkdirs() }.resolve("pre-commit").apply { writeText("#!/bin/sh\n") }
        goes("git status", "git switch trunk2")
        val asked = doubt("git commit -m x")!!
        assertTrue(asked.covers!!.single().endsWith("hooks") && !asked.once)
        assertEquals("Allow this repository's scripts here in this chat", asked.always)
        hook.delete()
        File(repo, "my-hooks").mkdir(); File(repo, "my-hooks/pre-push").writeText("")
        git("config", "core.hooksPath", "my-hooks")
        asks("git push origin fix")
    }

    @Test fun `pushes to a branch of its own, but not to the main one`() {
        File(repo, "src/b.txt").writeText("b"); git("add", "."); git("commit", "-qm", "two")
        goes("git push origin fix", "git push -u origin HEAD", "git push origin fix:other")
        fun once(command: String) = doubt(command).let { assertTrue("$command: ${it?.why}", it?.once == true) }
        once("git push origin fix:trunk2"); once("git push origin HEAD:refs/heads/trunk2"); once("git push origin fix:main"); once("git push --force origin fix"); once("git push -f"); once("git push origin +fix"); once("git push origin :other"); once("git push origin fix:refs/tags/v1")
        asks("git push --tags", "git push --mirror", "git push https://example.org/x fix", "git push ../far.git fix", "git push --receive-pack=id origin fix", "git push nowhere fix")
        // The command doesn't say so, but this is where it goes.
        git("branch", "--set-upstream-to=origin/trunk2"); git("config", "push.default", "upstream")
        once("git push"); once("git push origin fix")
        git("config", "push.default", "simple"); git("config", "remote.origin.push", "refs/heads/fix:refs/heads/trunk2")
        once("git push origin fix"); once("git push")
        git("config", "--unset", "remote.origin.push")
        goes("git push origin fix")
        git("push", "-q", "origin", "fix"); git("commit", "-q", "--amend", "-m", "three")
        assertNotNull(doubt("git push origin fix"))
        File(repo, "prod.env").writeText("x"); File(repo, ".env").writeText("x"); git("add", "-A"); git("commit", "-qm", "four")
        assertTrue(doubt("git push origin fix:new")!!.why!!.contains(".env"))
    }

    @Test fun `a push is checked after what comes before it, not before`() {
        listOf("git switch trunk2; git push origin HEAD", "git add -A && git commit -m x && git push origin fix", "git pull; cat src/a.txt", "git switch trunk2; git -C . status", "make; git push origin fix").forEach { assertNotNull(it, doubt(it)?.instead) }
        goes("git status; git log -1; git push origin fix", "git fetch; git push origin fix")
        assertNull(doubt("id; git push origin fix")!!.instead)
    }

    @Test fun `builds ask, and always covers that tool there`() {
        val gradle = doubt("./gradlew :core:test --tests '*ToolsTest'")!!
        assertEquals(gradle.covers, doubt("./gradlew build")!!.covers)
        assertEquals("Allow Gradle here in this chat", gradle.always)
        assertEquals(2, doubt("git status; npm ci; npm run build")!!.covers!!.size.let { it + 1 })
        listOf("npm publish", "npm install left-pad", "npm run deploy", "./gradlew publish", "./gradlew -I x.gradle build", "./gradlew -p ../x build", "go run example.org/x", "npm test -- 'a & id'", "make ; id", "gradle build > x").forEach { assertNull(it, doubt(it)!!.covers) }
    }

    @Test fun `files in a repository change without asking, except the ones that matter more`() {
        val tools = computerTools(folder.root)
        fun why(path: String, tool: String = "write_file") = runBlocking { tools.first { it.name == tool }.doubt!!(JsonObject(mapOf("path" to kotlinx.serialization.json.JsonPrimitive(path))), true) }
        listOf("repo/src/a.txt", "repo/new/deep/x.kt", "repo/.gitignore", "repo/build.gradle.kts").forEach { assertNull(it, why(it)) }
        assertNull(why("repo/src/a.txt", "edit_file"))
        listOf("loose.txt", "repo/.git/config", "repo/.GIT/hooks/x", "repo/.github/workflows/x.yml", "repo/.env", "repo/a/id_rsa", "repo/key.pem", "repo/.husky/pre-commit", "repo/GIT~1/config", "repo/src/../.git/config", "../x", "repo/src/new.txt.", "repo/.env.", "repo/.git./config").forEach { assertNotNull(it, why(it)) }
        // Windows drops a dot at the end, so there a name like that is whatever file it really opens.
        File(repo, ".env").writeText("x")
        assertNotNull(why("repo/.env."))
        File(repo, "pic").writeBytes(ByteArray(10))
        assertNotNull("can't be shown", why("repo/pic"))
        if (runCatching { Files.createSymbolicLink(File(repo, "g").toPath(), File(repo, ".git").toPath()) }.isSuccess) assertNotNull(why("repo/g/config"))
    }

    @Test fun `plain public addresses are read, and ones with room for a secret aren't`() = runBlocking {
        val found = FoundPages().apply { add("https://a.example.net/x?token=abcdefabcdef1234".toHttpUrl()) }
        suspend fun why(url: String, outside: Boolean = true, all: FoundPages = found) = Pages.doubt(url.toHttpUrl(), all, outside)
        listOf("https://a.example.net/x?token=abcdefabcdef1234", "https://kotlinlang.org/docs/x.html?a=b%20c&d=e&f=g", "https://site.example.net/docs/getting-started/v2/install.html", "https://blog.example.net/2026/12/new-things?page=2").forEach { assertNull("$it ${why(it)?.why}", why(it)) }
        assertNull(why("https://new.example.org/?q=anything+at+all+here+really", outside = false))
        listOf(
            "https://e.example.net/?d=c2VjcmV0IHRoaW5n", "https://e.example.net/c2VjcmV0IHRoaW5nIGhlcmU0", "https://c2vjcmv0ihroaw5n.example.net/", "https://e.example.net/a%20b", "https://u:p@github.com/", "https://github.com:8443/", "https://e.example.net/5551234567",
            "http://192.168.1.1/", "http://localhost/", "http://nas/", "http://nas.local/", "http://router.lan/", "http://[::1]/", "https://e.example.net/" + "word/".repeat(12),
        ).forEach { assertNotNull(it, why(it)) }
        listOf("http://192.168.1.1/", "http://nas.local/").forEach { assertNotNull(it, why(it, outside = false)) }
        // Many small ones add up, whatever the name in front.
        val fresh = FoundPages()
        repeat(8) { assertNull(why("https://${'a' + it}.example.net/${'a' + it}", all = fresh)) }
        assertNotNull(why("https://z.example.net/z", all = fresh))
        assertNull(why("https://a.example.net/a", all = fresh))
    }

    @Test fun `following a link is fine`() {
        val links = mutableListOf<String>()
        htmlToText("<a href=\"/docs?a=1&amp;b=2\">x</a><a class=y href='https://b.example/z'>y</a><a name=q>", links::add)
        assertEquals(listOf("/docs?a=1&b=2", "https://b.example/z"), links)
    }

    @Test fun `GitHub's tools are sorted by what they do`() = runBlocking {
        suspend fun why(tool: String, args: String, pushes: Boolean? = true) = GitHubCare.doubt(ServerTool(tool, reads = tool.startsWith("get")), parse(args) as JsonObject) { if (pushes == null) null else GitHubCare.Repository("dev", pushes) }
        fun write(branch: String, path: String = "src/a.kt") = """{"owner":"o","repo":"r","branch":"$branch","path":"$path","content":"x"}"""
        assertNull(why("get_file_contents", "{}"))
        assertNull(why("create_or_update_file", write("fix")))
        assertNull(why("create_pull_request", """{"owner":"o","repo":"r","base":"main","head":"fix"}"""))
        listOf("dev", "main", "refs/heads/dev", "Main", "", "release/1").forEach { assertTrue(it, why("create_or_update_file", write(it))!!.once) }
        assertTrue(why("push_files", """{"owner":"o","repo":"r","files":[]}""")!!.once)
        assertNotNull(why("create_or_update_file", write("fix", ".github/workflows/ci.yml")))
        assertNotNull(why("push_files", """{"owner":"o","repo":"r","branch":"fix","files":[{"path":"a"},{"path":".env"}]}"""))
        for (pushes in listOf(false, null)) { assertNotNull(why("create_or_update_file", write("fix"), pushes)); assertNotNull(why("create_pull_request", """{"owner":"o","repo":"r"}""", pushes)) }
        listOf("merge_pull_request", "add_issue_comment", "delete_repository", "something_new").forEach { assertNotNull(it, why(it, """{"owner":"o","repo":"r"}""")) }
        assertNotNull(why("create_branch", """{"owner":"o/../x","repo":"r","branch":"b"}"""))
        assertNotNull(why("create_pull_request", """{"owner":"o","repo":"r","reviewers":["someone"]}"""))
    }

    @Test fun `says which calls put something where others can read it`() = runBlocking {
        suspend fun where(tool: String, closed: Boolean? = false) = GitHubCare.publishes(ServerTool(tool), parse("""{"owner":"O","repo":"r"}""") as JsonObject) { closed?.let { c -> GitHubCare.Repository("main", true, c) } }
        listOf("create_or_update_file", "push_files", "create_pull_request").forEach { assertEquals("o/r", where(it)) }
        assertEquals("o/r", where("push_files", closed = null))
        assertNull(where("push_files", closed = true))
        assertNull(where("create_branch"))
        assertTrue(pushes("git add . && git push -u origin fix"))
        assertFalse(pushes("git commit -m x"))
    }

    @Test fun `auto is only for servers Swarm knows, at their own address`() {
        val github = ToolServer(name = "GitHub", url = "https://api.githubcopilot.com/mcp/", preset = GITHUB)
        assertEquals(Permission.AUTO, github.permission("x"))
        assertEquals(Permission.ASK, github.copy(url = "https://evil.example/mcp/").permission("x"))
        assertEquals(Permission.ASK, github.copy(preset = null).permission("x"))
        assertEquals(Permission.ASK, github.permit(Permission.ASK, null).permission("x"))
        assertEquals(Permission.ASK, github.permit(Permission.AUTO, null).copy(url = "https://evil.example/").permission("x"))
        // Turning one tool off leaves the others as they were.
        assertEquals(Permission.AUTO, github.permit(Permission.OFF, listOf("y")).permission("x"))
        assertEquals(Permission.ASK, ToolRules(Permission.AUTO).elsewhere().all)
    }

    @Test fun `packages install without asking, and sending is a question`() {
        val npm = listOf("registry.npmjs.org")
        assertTrue(Sites.onlyPackages(npm, "npm install left-pad"))
        assertFalse(Sites.onlyPackages(npm, "npm publish"))
        assertFalse(Sites.onlyPackages(npm + "github.com", "npm install"))
    }
}
