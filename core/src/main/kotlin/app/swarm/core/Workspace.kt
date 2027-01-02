package app.swarm.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/*
 * Running things in the code a chat works on. Folders on a PC run commands
 * there. Copies of repositories run them in a workspace on the person's
 * Honeycomb: a sandbox that stays for the chat, so what was installed is still
 * there for the next command and an app can keep running. What runs is kept in
 * one list for each chat, whoever started it, and the terminal beside the chat
 * shows that.
 */

/** What a project's workspaces start with. */
@Serializable
data class BuildSetup(
    /** Runs once in each new workspace, in the folder of the first repository. */
    val script: String = "",
    /** By [Toolchain.id]. */
    val tools: List<String> = emptyList(),
    /** What anything that runs there may reach on the internet without asking. */
    val sites: List<String> = emptyList(),
    /** How its app was last started. */
    val app: AppCommand? = null,
) {
    val chains: List<Toolchain> get() = Toolchain.entries.filter { it.id in tools }
    val allSites: List<String> get() = (sites + chains.flatMap { it.sites }).distinct().sorted()

    /** Tidied up, or a [ChatException] that says what's wrong with it. */
    fun checked(): BuildSetup {
        if (script.length > MAX_SCRIPT) throw ChatException("That script is too long. Put it in the repository and run it from here.")
        val names = Sites.of(JsonObject(mapOf("sites" to JsonPrimitive(sites.joinToString(" "))))) ?: throw ChatException("Sites have to be names like registry.npmjs.org, without https:// or a path, 40 at most.")
        return copy(script = script.replace("\r\n", "\n").trim(), tools = Toolchain.entries.map { it.id }.filter { it in tools }, sites = names)
    }

    companion object {
        const val MAX_SCRIPT = 16_000
        const val MOST_SECRETS = 50
        const val MAX_SECRET = 8_000
        private val SECRET_NAME = Regex("[A-Za-z_][A-Za-z0-9_]{0,99}")
        fun isSecretName(name: String) = SECRET_NAME.matches(name) && name.uppercase() !in setOf("PATH", "HOME", "TMPDIR", "BASH_ENV", "ENV", "LD_PRELOAD", "TOOLS", "SWARM_ENV")
    }
}

@Serializable
data class AppCommand(val command: String, val port: Int, /** Which repository it's in, by its name in chats. */ val repository: String = "")

/** What the sandbox doesn't have by itself, and can be given. Honeycomb's image has how to install each. */
enum class Toolchain(val id: String, val title: String, internal val sites: List<String>) {
    JAVA("java", "Java", listOf("api.adoptium.net", "github.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com", "repo.maven.apache.org", "repo1.maven.org", "services.gradle.org", "downloads.gradle.org", "plugins.gradle.org", "plugins-artifacts.gradle.org")),
    GO("go", "Go", listOf("go.dev", "dl.google.com", "proxy.golang.org", "sum.golang.org", "storage.googleapis.com")),
    DOTNET("dotnet", ".NET", listOf("builds.dotnet.microsoft.com", "ci.dot.net", "api.nuget.org")),
}

/** Who had something run. */
enum class RunBy { PERSON, AI, SETUP, APP }

/** Something that runs or ran in a chat's terminal. */
@Serializable
data class TermRun(
    val id: String,
    /** See [WorkPlace.key]. */
    val key: String,
    val command: String,
    val by: RunBy,
    /** Where it started, and once it's done, where it ended. It means something only to the place it's in. */
    val at: String = "",
    val running: Boolean = true,
    val exit: Int? = null,
    /** What went wrong, or is good to know, in words. */
    val note: String? = null,
    /** For an app: where it answers. */
    val port: Int? = null,
)

/** One of them at work, with what it said. */
internal class Running(val id: String, val key: String, val command: String, val by: RunBy, at: String, val port: Int?, private val veil: Veil?) {
    private val said = StringBuilder()
    /** How much of the beginning was let go. */
    private var dropped = 0L
    private var half = ""
    @Volatile var now = TermRun(id, key, command, by, at, port = port)
        private set
    val done = CompletableDeferred<Unit>()
    /** Paths that came back from it. */
    @Volatile var changed: List<String> = emptyList()
    @Volatile var refused: List<String> = emptyList()
    lateinit var job: Job

    @Synchronized
    fun say(part: String) {
        var text = half + part
        half = ""
        // Colours and the like, of which the end may still be on its way.
        val open = text.lastIndexOf('\u001B')
        if (open >= 0 && text.length - open < 40 && !CODES.matchesAt(text, open)) { half = text.substring(open); text = text.substring(0, open) }
        if (text.endsWith('\r')) { text = text.dropLast(1); half = "\r$half" }
        val clean = CODES.replace(text, "").replace("\r\n", "\n").replace('\r', '\n').filter { it == '\n' || it == '\t' || it >= ' ' }
        // A secret can come in two parts.
        val from = (said.length - (veil?.longest ?: 0)).coerceAtLeast(0)
        said.append(clean)
        if (veil != null && veil.longest > 0) { val tail = said.substring(from); val hidden = veil.hide(tail); if (hidden != tail) said.replace(from, said.length, hidden) }
        if (said.length > MOST + MOST / 4) { val over = said.length - MOST; said.delete(0, over); dropped += over }
    }

    /** What was said since [from], and up to where that goes. */
    @Synchronized
    fun output(from: Long): Pair<String, Long> {
        val end = dropped + said.length
        val start = (from.coerceIn(0, end) - dropped).coerceAtLeast(0).toInt()
        return said.substring(start) to end
    }

    /** All of it, with the middle left out if there's a lot. */
    @Synchronized
    fun whole(most: Int): String = said.toString().let { if (it.length <= most && dropped == 0L) it else "${it.take(most / 3)}\n\n[${dropped + (it.length - most).coerceAtLeast(0)} characters left out]\n\n${it.takeLast(most * 2 / 3)}" }

    @Synchronized
    fun end(exit: Int?, at: String = now.at, note: String? = null) {
        if (done.isCompleted) return
        now = now.copy(running = false, exit = exit, at = at, note = note)
        done.complete(Unit)
    }

    private companion object {
        const val MOST = 400_000
        val CODES = Regex("\u001B(\\[[0-9;?]{0,30}[ -/]?[@-~]|\\][^\u0007\u001B]{0,200}(\u0007|\u001B\\\\)|[()][A-Z0-9]|[=>78M])")
    }
}

/** How a command in a [WorkBox] went. */
internal class WorkEnded(val exit: Int, val late: Boolean, val at: String, val refused: List<String> = emptyList()) {
    val note: String? get() = listOfNotNull("It was stopped, as it took too long.".takeIf { late }, refused.takeIf { it.isNotEmpty() }?.joinToString(prefix = "It tried to reach sites it isn't allowed: ", postfix = ".") { visible(it).take(260) }).joinToString(" ").ifEmpty { null }
}

/** One chat's workspace, wherever that is. Paths are below its top folder. */
internal interface WorkBox {
    /** Starts it if it isn't there, and says whether it did. */
    suspend fun open(): Boolean
    suspend fun put(path: String, bytes: ByteArray)
    suspend fun get(path: String): ByteArray
    /** Without [seconds] it goes on until this is cancelled. */
    suspend fun run(command: String, at: String, env: Map<String, String>, seconds: Int?, sites: List<String>, said: (String) -> Unit): WorkEnded
    suspend fun stop()
}

/** The workspace isn't there any more. */
internal class WorkspaceGoneException : ChatException("The workspace stopped while this ran. It may have used more memory than there is.")

/** What a chat brings to its workspace: its project's setup, the secrets' values, and its copies by name. */
internal class WorkKit(val setup: BuildSetup, val secrets: Map<String, String>, val copies: Map<String, Checkout>, /** Whether anything there may use the internet. */ val online: Boolean) {
    val veil = Veil().also { secrets.values.forEach(it::add) }
    val sites: List<String> get() = if (online) setup.allSites else emptyList()
}

internal class Workspaces(private val scope: CoroutineScope, private val box: (chatId: String) -> WorkBox) {
    private val lists = ConcurrentHashMap<String, MutableList<Running>>()
    private val spaces = ConcurrentHashMap<String, Space>()
    /** Told how an app was started that then answered. */
    var onApp: (chatId: String, AppCommand) -> Unit = { _, _ -> }

    /** Somebody looks at what runs here, or uses it. */
    fun used(chatId: String) { spaces[chatId]?.used = System.nanoTime() }

    fun runs(chatId: String): List<Running> = lists[chatId]?.let { synchronized(it) { it.toList() } }.orEmpty()
    fun find(chatId: String, id: String): Running = runs(chatId).firstOrNull { it.id == id } ?: throw ChatException("That isn't in the terminal any more.")

    /** The apps that run in a chat's workspace now. */
    fun apps(chatId: String): List<Running> = runs(chatId).filter { it.by == RunBy.APP && it.now.running }

    /** Has [work] run as something in the chat's list. It says how it ended with [Running.end]. */
    fun start(chatId: String, key: String, command: String, by: RunBy, at: String, port: Int? = null, veil: Veil? = null, work: suspend (Running) -> Unit): Running {
        val run = Running(newId(), key, command, by, at, port, veil)
        val list = lists.getOrPut(chatId) { mutableListOf() }
        synchronized(list) {
            if (by != RunBy.SETUP && list.count { it.now.running } >= MOST_AT_ONCE) throw ChatException("$MOST_AT_ONCE things are running in this chat already. Stop one first.")
            list += run
            while (list.size > MOST_KEPT) list.remove(list.firstOrNull { !it.now.running } ?: break)
        }
        run.job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                work(run)
                run.end(null)
            } catch (e: ChatException) {
                run.end(null, note = e.message)
            }
        }
        run.job.invokeOnCompletion { run.end(null, note = if (it == null) null else "Stopped.") }
        run.job.start()
        return run
    }

    suspend fun stop(chatId: String, id: String) { find(chatId, id).job.cancelAndJoin() }

    /** Ends everything a chat has, as it was deleted. */
    fun forget(chatId: String) {
        runs(chatId).forEach { it.job.cancel() }
        lists.remove(chatId)
        spaces.remove(chatId)?.let { space -> scope.launch { runCatching { space.box.stop() } } }
    }

    /** What the workspace and a copy each had last, so that only what's new goes across. */
    private class Synced(val copy: RepoCopy) { @Volatile var accepted = true }

    private inner class Space(val chatId: String, val box: WorkBox) {
        val turn = Mutex()
        var up = false
        var ready: String? = null
        /** How setting up went wrong. */
        var trouble: String? = null
        val synced = ConcurrentHashMap<String, Synced>()
        @Volatile var kit: WorkKit? = null
        @Volatile var touched: Job? = null
        @Volatile var used = System.nanoTime()

        /** Brings it up, with the project's tools and setup in it. [turn] is held. */
        suspend fun begin(kit: WorkKit, run: Running) {
            this.kit = kit
            var fresh = box.open()
            // One from before Swarm restarted: nobody knows what's in it.
            if (!fresh && !up) { box.stop(); fresh = box.open() }
            if (fresh) { synced.clear(); ready = null }
            up = true
            val wanted = kit.setup.run { "$tools\n$script" }
            if (ready == wanted) return
            trouble = null
            val first = kit.copies.keys.firstOrNull()
            suspend fun step(command: String, at: String) {
                run.say("[Setting up this project's workspace first.]\n")
                val step = start(chatId, run.key, command, RunBy.SETUP, at, veil = kit.veil) { box.run(command, at, kit.secrets, SETUP_SECONDS, kit.sites, it::say).run { it.end(exit, this.at, note) } }
                try { step.done.await() } finally { if (!step.done.isCompleted) step.job.cancel() }
                if (step.now.exit != 0) trouble = "The project's setup didn't work: ${step.now.note ?: "error code ${step.now.exit}"}\n${step.whole(2_000).trim()}"
            }
            if (kit.setup.chains.isNotEmpty()) {
                if (!kit.online) trouble = "${kit.setup.chains.joinToString { it.title }} can't be installed, as the admin of the person's Honeycomb doesn't let code use the internet."
                else step("bash /opt/tools.sh ${kit.setup.chains.joinToString(" ") { it.id }}", "")
            }
            if (kit.setup.script.isNotBlank() && first != null && trouble == null) {
                for (name in kit.copies.keys) exchange(name, kit)
                step(kit.setup.script, first)
            }
            ready = wanted
        }

        /**
         * Brings a copy and its folder in the workspace level: what commands changed
         * there comes out, and what was changed here goes in. Where both changed a
         * file, the one here counts. Returns what came out. [turn] is held.
         */
        suspend fun exchange(name: String, kit: WorkKit): List<String> {
            val copy = kit.copies[name] ?: return emptyList()
            val before = synced[name]
            val news = copy.since(before?.copy)
            if (news.whole != null) box.put("$HIDDEN/$name.zip", news.whole)
            box.put("$HIDDEN/$name.in.zip", packed(news.files))
            box.put("$HIDDEN/sync.py", SYNC.encodeToByteArray())
            val said = StringBuilder()
            val went = box.run("python3 -I $HIDDEN/sync.py '$name' ${if (news.whole != null) 1 else 0} ${if (before?.accepted == true) 1 else 0}", "", emptyMap(), 300, emptyList()) { said.append(it) }
            if (went.exit != 0) { synced.remove(name); throw ChatException("The workspace couldn't be brought up to date: ${said.toString().trim().takeLast(300)}") }
            val (made, problem) = withContext(Dispatchers.Default) { unpackedChanges(box.get("$HIDDEN/$name.out.zip"), copy::allowed) }
            val now = Synced(news.copy)
            synced[name] = now
            if (problem != null) { now.accepted = false; throw LostException("$problem") }
            if (made.isEmpty()) return emptyList()
            try {
                val (kept, paths) = copy.take(news.copy, made)
                synced[name] = Synced(kept)
                return paths
            } catch (e: ChatException) {
                now.accepted = false
                throw LostException(e.message!!)
            }
        }
    }

    /** What a command changed couldn't be kept. The command itself was fine. */
    private class LostException(message: String) : ChatException(message)

    /** Runs a command in the chat's workspace, in its copy called [name]. */
    fun inCopy(chatId: String, name: String, command: String, at: String?, sites: List<String>, seconds: Int?, by: RunBy, kit: WorkKit, port: Int? = null): Running {
        val copy = kit.copies[name] ?: throw ChatException("This chat has no copy of that repository.")
        val space = spaces.getOrPut(chatId) { Space(chatId, box(chatId)) }
        space.used = System.nanoTime()
        return start(chatId, copy.key, command, by, at ?: name, port, kit.veil) { run -> coroutineScope {
            // One that nobody looks at any more would keep the workspace for good.
            val watching = if (by == RunBy.APP) launch { while (System.nanoTime() - space.used < IDLE_NANOS) delay(60_000); throw ChatException("Stopped, as nobody used it for an hour.") } else null
            try {
                space.turn.withLock {
                    space.begin(kit, run)
                    for (one in space.synced.keys + name) try { space.exchange(one, kit) } catch (e: LostException) { run.say("[${e.message}]\n") }
                }
                val ended = space.box.run(command, at ?: name, kit.secrets, seconds, (sites + kit.sites).distinct().takeIf { kit.online }.orEmpty(), run::say)
                watching?.cancel()
                val notes = mutableListOf<String>()
                space.turn.withLock { for (one in space.synced.keys) try { run.changed += space.exchange(one, kit).map { "$one/$it" } } catch (e: LostException) { notes += "What it changed wasn't kept. ${e.message}" } }
                run.refused = ended.refused
                space.used = System.nanoTime()
                run.end(ended.exit, ended.at, (listOfNotNull(ended.note) + notes).joinToString(" ").ifEmpty { null })
            } catch (e: WorkspaceGoneException) {
                space.up = false
                space.synced.clear()
                throw e
            }
        } }
    }

    /** The project's setup went wrong in this chat's workspace. */
    fun trouble(chatId: String): String? = spaces[chatId]?.trouble

    /** A file of a copy changed here. While something runs in the workspace, it sees that too. */
    fun changed(chatId: String) {
        val space = spaces[chatId] ?: return
        if (apps(chatId).isEmpty()) return
        space.touched?.cancel()
        space.touched = scope.launch {
            delay(SETTLE_MS)
            withContext(NonCancellable) {
                val kit = space.kit ?: return@withContext
                // Not while something else is at it: that brings it along.
                space.turn.withLock { if (space.up) for (name in space.synced.keys) try { if (kit.copies[name]?.since(space.synced[name]?.copy)?.nothing == false) space.exchange(name, kit) } catch (_: ChatException) { } }
            }
        }
    }

    /** Waits until something answers on [port], or the app ended. */
    suspend fun answers(chatId: String, run: Running, seconds: Int): Boolean {
        val port = run.port ?: return false
        val box = spaces[chatId]?.box
        return withTimeoutOrNull(seconds * 1000L) {
            while (!run.done.isCompleted) {
                // Until the workspace is up there's nowhere to look.
                val there = try { (box ?: spaces[chatId]?.box)?.run("for a in 127.0.0.1 ::1; do (exec 3<>\"/dev/tcp/\$a/$port\") 2>/dev/null && exit 0; done; exit 1", "", emptyMap(), 10, emptyList()) { }?.exit == 0 } catch (_: ChatException) { false }
                if (there) return@withTimeoutOrNull true
                delay(700)
            }
            false
        } == true
    }

    private companion object {
        const val MOST_AT_ONCE = 6
        const val MOST_KEPT = 40
        const val SETUP_SECONDS = 1800
        const val SETTLE_MS = 400L
        const val IDLE_NANOS = 3_600_000_000_000L
        const val HIDDEN = ".swarm"

        fun packed(files: Map<String, Pair<ByteArray, String>?>): ByteArray = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip ->
                fun put(name: String, bytes: ByteArray) { zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry() }
                put("list.json", JsonObject(files.mapValues { (_, file) -> JsonPrimitive(file?.second.orEmpty()) }).toString().encodeToByteArray())
                files.forEach { (path, file) -> file?.let { put("files/$path", it.first) } }
            }
        }.toByteArray()

        /**
         * Git only tells what changed, by comparing with a tree of what the copy has. It
         * has an index of its own, so the one that commands use is left alone.
         */
        const val SYNC = """import json, os, shutil, subprocess, sys, zipfile
name, whole, accepted = sys.argv[1], sys.argv[2] == "1", sys.argv[3] == "1"
top = os.path.realpath(".swarm")
folder = os.path.realpath(".") + "/" + name
mark, new = f"{top}/{name}.tree", f"{top}/{name}.next"
env = {**os.environ, "GIT_INDEX_FILE": f"{top}/{name}.index", "GIT_LITERAL_PATHSPECS": "1", "GIT_CONFIG_NOSYSTEM": "1"}
def git(*args, given=None, env=env):
    return subprocess.run(["git", "-C", folder, "-c", "core.hooksPath=/dev/null", "-c", "core.fsmonitor=false", "-c", "core.autocrlf=false", "-c", "core.safecrlf=false", "-c", "advice.addEmbeddedRepo=false", *args], check=True, input=given, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, env=env).stdout
def tell(files, problem=None):
    with zipfile.ZipFile(f"{top}/{name}.out.zip", "w", zipfile.ZIP_DEFLATED) as out:
        for path, mode in files.items():
            if mode:
                at = os.path.join(folder, path)
                out.writestr("files/" + path, os.readlink(at).encode() if mode == "120000" else open(at, "rb").read())
        out.writestr("list.json", json.dumps({"problem": problem} if problem else {"files": files}))
def clear(at):
    if os.path.lexists(at):
        shutil.rmtree(at) if os.path.isdir(at) and not os.path.islink(at) else os.unlink(at)
if accepted and os.path.exists(new):
    os.replace(new, mark)
begun = os.path.exists(f"{folder}/.git") and os.path.exists(mark)
files, problem, known = {}, None, []
with zipfile.ZipFile(f"{top}/{name}.in.zip") as coming:
    wanted = json.loads(coming.read("list.json"))
    if begun and not whole:
        git("add", "-A")
        parts = git("diff", "--cached", "--raw", "-z", "--no-renames", "--no-ext-diff", open(mark).read()).decode("utf-8", "surrogateescape").split("\0")
        size = 0
        for about, path in zip(parts[::2], parts[1::2]):
            mode = about.split(" ")[1]
            if mode == "160000" or not path.isprintable() or path in wanted:
                continue
            files[path] = "" if mode == "000000" else mode
            if files[path]:
                size += os.lstat(os.path.join(folder, path)).st_size
        if len(files) > 3000 or size > 18 * 1024 * 1024:
            files, problem = {}, "That was %d files, %d MB in all. Add what it builds to .gitignore, or build outside the folder." % (len(files), size >> 20)
    if whole:
        if begun:
            for path in git("ls-files", "-z").decode("utf-8", "surrogateescape").split("\0"):
                if path:
                    clear(os.path.join(folder, path))
        os.makedirs(folder, exist_ok=True)
        shutil.rmtree(f"{top}/new", ignore_errors=True)
        if subprocess.run(["unzip", "-q", f"{top}/{name}.zip", "-d", f"{top}/new"], stdout=subprocess.DEVNULL).returncode > 1:
            sys.exit("The repository couldn't be unpacked.")
        os.unlink(f"{top}/{name}.zip")
        inner = f"{top}/new/" + os.listdir(f"{top}/new")[0]
        for at, folders, names in os.walk(inner):
            there = os.path.join(folder, os.path.relpath(at, inner))
            os.makedirs(there, exist_ok=True)
            for one in names + [d for d in folders if os.path.islink(os.path.join(at, d))]:
                clear(os.path.join(there, one))
                os.rename(os.path.join(at, one), os.path.join(there, one))
                known.append(os.path.relpath(os.path.join(there, one), folder))
        shutil.rmtree(f"{top}/new", ignore_errors=True)
    for path, mode in wanted.items():
        at = os.path.join(folder, path)
        clear(at)
        if not mode:
            try:
                os.removedirs(os.path.dirname(at))
            except OSError:
                pass
            continue
        os.makedirs(os.path.dirname(at) or ".", exist_ok=True)
        data = coming.read("files/" + path)
        if mode == "120000":
            os.symlink(data, at.encode())
        else:
            with open(at, "wb") as f:
                f.write(data)
            os.chmod(at, 0o755 if mode == "100755" else 0o644)
        known.append(path)
os.makedirs(folder, exist_ok=True)
tell(files, problem)
def add():
    git("add", "-A")
    if known:
        here = [p for p in known if os.path.lexists(os.path.join(folder, p))]
        git("add", "-f", "--pathspec-from-file=-", "--pathspec-file-nul", given="\0".join(here).encode("utf-8", "surrogateescape"))
if not os.path.exists(f"{folder}/.git"):
    plain = {k: v for k, v in env.items() if k != "GIT_INDEX_FILE"}
    git("init", "-q", "-b", "main", env=plain)
    for key, value in {"user.name": "Swarm", "user.email": "swarm@localhost", "gc.auto": "0"}.items():
        git("config", key, value, env=plain)
    add()
    tree = git("write-tree").decode().strip()
    commit = git("commit-tree", tree, "-m", "The repository as it is on GitHub, with this chat's changes", env=plain).decode().strip()
    git("update-ref", "refs/heads/main", commit, env=plain)
    git("read-tree", tree, env=plain)
else:
    add()
    tree = git("write-tree").decode().strip()
if os.path.exists(new):
    os.unlink(new)
with open(new if files or problem else mark, "w") as f:
    f.write(tree)
"""
    }
}

internal const val START_APP = "start_app"
internal const val CHECK_APP = "check_app"

/** Where a chat's preview is shown. Its browser has no sign-ins, and only gets to what runs in the workspace. */
internal const val PREVIEW = "preview:"

/** Whether [place], where a browser is, shows a chat's own app. */
fun isPreview(place: String?) = place?.startsWith(PREVIEW) == true

/** A chat's workspace, for its tools. */
internal class RepoSpace(val chatId: String, val spaces: Workspaces, val kit: WorkKit, /** Whether the model can look at an app there. */ val previews: Boolean) {
    private fun result(run: Running, seconds: Int? = null): ToolResult {
        val now = run.now
        return ToolResult(listOfNotNull(
            run.whole(MOST_SAID).trim().ifEmpty { "[It printed nothing.]" },
            if (now.exit != null && now.exit != 0) "[It ended with error code ${now.exit}.]" else null,
            now.note?.let { "[$it${if (run.refused.isEmpty()) "" else " If it needs them, run it again with them in sites too."}]" },
            run.changed.takeIf { it.isNotEmpty() }?.let { all -> "[Changed: ${all.take(40).joinToString { visible(it) }}${if (all.size > 40) " and ${all.size - 40} more" else ""}]" },
            spaces.trouble(chatId)?.let { "[$it]" },
        ).joinToString("\n\n"), failed = seconds != null && (now.exit ?: 1) != 0)
    }

    suspend fun run(name: String, command: String, sites: List<String>, seconds: Int): ToolResult {
        val run = spaces.inCopy(chatId, name, command, null, sites, seconds, RunBy.AI, kit)
        try { run.done.await() } finally { if (!run.done.isCompleted) run.job.cancel() }
        return result(run, seconds)
    }

    /** Starts an app in place of the one on the same port, and waits until it answers. */
    suspend fun startApp(name: String, command: String, port: Int, sites: List<String>): ToolResult {
        val run = spaces.startApp(chatId, name, command, port, sites, kit)
        val up = spaces.answers(chatId, run, 90)
        val said = result(run)
        return when {
            up -> { spaces.onApp(chatId, AppCommand(command, port, name)); ToolResult("It runs and answers on port $port. ${if (previews) "Look at it with $OPEN at http://localhost:$port. " else ""}It goes on running, and sees your changes to files.\n\n${said.text}") }
            run.now.running -> ToolResult("It's running, but nothing answers on port $port yet. Look again with $CHECK_APP, or see whether it uses another port.\n\n${said.text}", failed = true)
            else -> ToolResult("It ended by itself.\n\n${said.text}", failed = true)
        }
    }

    suspend fun checkApp(port: Int?, stop: Boolean): ToolResult {
        val apps = spaces.runs(chatId).filter { it.by == RunBy.APP && (port == null || it.port == port) }
        val run = apps.lastOrNull { it.now.running } ?: apps.lastOrNull() ?: return ToolResult("No app was started${if (port == null) "" else " on port $port"}. Use $START_APP.", failed = true)
        if (stop && run.now.running) { spaces.stop(chatId, run.id); run.done.await(); return ToolResult("Stopped the app on port ${run.port}.") }
        return ToolResult((if (run.now.running) "Running on port ${run.port}." else "It isn't running any more.") + "\n\n" + result(run).text)
    }

    private companion object { const val MOST_SAID = 28_000 }
}

internal suspend fun Workspaces.startApp(chatId: String, name: String, command: String, port: Int, sites: List<String>, kit: WorkKit): Running {
    if (port !in 1024..65_535) throw ChatException("Use a port from 1024 to 65535.")
    apps(chatId).filter { it.port == port }.forEach { stop(chatId, it.id) }
    return inCopy(chatId, name, command, null, sites, null, RunBy.APP, kit, port)
}
