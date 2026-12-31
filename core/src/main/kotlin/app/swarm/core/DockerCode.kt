package app.swarm.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Runs code in Docker on this computer, in the same image and closed off the
 * same way as Honeycomb does it (its internal/sandbox): a container for each
 * run, with no network, no rights and only the files of that run in it. One
 * that may reach some sites gets a network of its own, on which there's only a
 * gate that lets it through to those.
 */
class DockerCode(private val folder: File, private val image: String = IMAGE, private val program: String? = null) {
    private val turn = Mutex()
    private val getting = Mutex()
    private val kept = File(folder, "kept")
    private var cleared = false
    private var tidied = false

    /** Which image this is about, to notice when a new Swarm brings another. */
    internal val version: String get() = image

    /** Downloads the image, and tries whether code in it really is closed off. Throws a ChatException with what's wrong. The one that was [tried] before goes. */
    internal suspend fun prepare(tried: String?, say: (String) -> Unit) = getting.withLock {
        val engine = try { docker(20, "version", "--format", "{{.Server.Os}}") } catch (e: IOException) {
            throw ChatException("Docker isn't on this PC. Install Docker Desktop and start it.", e)
        }
        if (engine.exit != 0) throw ChatException("Docker isn't running. Start Docker Desktop.")
        if (engine.text.trim() != "linux") throw ChatException("Docker is set to Windows containers. Switch it to Linux containers from its icon in the taskbar.")
        if (docker(20, "image", "inspect", "--format", "ok", image).exit != 0) {
            say("Downloading the sandbox. It's about 1 GB, so this can take a while.")
            val pulled = docker(3 * 60 * 60, "pull", "--quiet", image)
            if (pulled.exit != 0) throw ChatException("Docker couldn't download the sandbox: ${visible(pulled.problem()).take(300)}")
        }
        say("Trying it out.")
        val check = ranFrom(run(CodeJob("python", CHECK, 120, emptyMap(), sites = listOf("pypi.org")), null))
        if (check.output.trim() != "reached []" || check.refused != listOf("example.com")) {
            throw UnsafeException("The sandbox runs, but something isn't the way it should be, so it stays off: ${visible(check.output).trim().take(300)}")
        }
        // Docker keeps it if something else still uses it.
        if (tried != null && tried != image) docker(60, "image", "rm", tried)
    }

    /** Code in it could get at something it shouldn't. */
    internal class UnsafeException(message: String) : ChatException(message)

    /** Removes what a Swarm that wasn't closed properly left behind. */
    internal suspend fun start() { if (folder.exists()) turn.withLock { try { tidy() } catch (_: IOException) { } } }

    /** Deletes the folders kept for more runs, or only those that nobody used for a while. */
    internal fun forget(all: Boolean) = kept.listFiles().orEmpty().filter { all || System.currentTimeMillis() - it.lastModified() > KEEP_MS }.forEach { it.delete() }

    /** Whether it can run something now. */
    internal suspend fun ready(): Boolean = try { docker(10, "image", "inspect", "--format", "ok", image).exit == 0 } catch (_: IOException) { false }

    /** Runs one job, and gives what the image answers with. With a [session], the folder from last time is there again. */
    internal suspend fun run(job: CodeJob, session: String?): JsonObject = turn.withLock {
        tidy()
        val name = ByteArray(8).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        val box = "swarm-run-$name"
        val gate = "swarm-gate-$name"
        val given = File(folder, name)
        val online = job.sites.isNotEmpty()
        val allowed = File(folder, "$name.env")
        val old = session?.let { File(kept, "${it.filter(Char::isLetterOrDigit)}.tgz") }
        try {
            withContext(Dispatchers.IO) {
                write(given, job, session != null, old)
                // In a file, as Java can't pass on quotes to a program on Windows.
                if (online) allowed.writeText("SITES=${JsonArray(job.sites.map(::JsonPrimitive))}\n")
            }
            val net = if (!online) listOf("--network", "none") else listOf("--network", box, "--add-host", "internet:${open(gate, box, allowed)}")
            val room = if (online) 4 else 2
            val ran = docker(
                job.seconds + 60L, "run", "--name", box, *net.toTypedArray(), *CLOSED, "--log-driver", "none",
                "--tmpfs", "/work:rw,nosuid,nodev,${if (online) "exec,size=3072" else "noexec,size=512"}m,mode=1777", "--memory", "${room}g", "--memory-swap", "${room}g", "--pids-limit", "128",
                "--cpu-period", "100000", "--cpu-quota", "200000", "--volume", "${given.absolutePath}:/in:ro", image,
            )
            val answer = parse(ran.text) as? JsonObject ?: throw ChatException(
                if (ran.exit == 137) "The code used more than the $room GB of memory there is, which its files count towards."
                else "The sandbox on this computer didn't work: ${visible(ran.problem()).take(300).ifEmpty { "it stopped without an answer" }}",
            )
            if (old != null) withContext(Dispatchers.IO) { keep(old, answer.text("folder")) }
            val refused = if (online) docker(20, "logs", gate).text.lines().mapNotNull { parse(it) as? JsonPrimitive } else emptyList()
            // Only the gate knows what was refused.
            JsonObject(answer - "folder" + ("refused" to JsonArray(refused)))
        } catch (e: IOException) {
            throw e as? ChatException ?: ChatException("Docker couldn't be started on this computer.", e)
        } finally {
            withContext(NonCancellable) {
                runCatching { docker(60, "rm", "--force", "--volumes", box, gate) }
                if (online) runCatching { docker(60, "network", "rm", box) }
                withContext(Dispatchers.IO) { given.deleteRecursively(); allowed.delete() }
            }
        }
    }

    /** Starts the only way out of a run, and gives its address on the run's network. */
    private suspend fun open(gate: String, network: String, allowed: File): String {
        suspend fun must(vararg what: String) = docker(60, *what).also { if (it.exit != 0) throw ChatException("The sandbox couldn't get to the internet: ${visible(it.problem()).take(300)}") }.text.trim()
        // Internal alone would leave this computer's own ports open to the code. Without an address on the network there's nothing to reach.
        must("network", "create", "--label", LABEL, "--internal", "--opt", "com.docker.network.bridge.inhibit_ipv4=true", network)
        must(
            "create", "--name", gate, "--network", network, *CLOSED, "--log-opt", "max-size=1m", "--memory", "256m", "--pids-limit", "64",
            "--env-file", allowed.path, "--entrypoint", "python", image, "-I", "/opt/internet.py",
        )
        must("network", "connect", "bridge", gate)
        must("start", gate)
        val networks = parse(must("inspect", "--format", "{{json .NetworkSettings.Networks}}", gate)) as? JsonObject
        return (networks?.get(network) as? JsonObject)?.text("IPAddress")?.takeIf(ADDRESS::matches) ?: throw ChatException("The sandbox couldn't get to the internet.")
    }

    private fun write(dir: File, job: CodeJob, keep: Boolean, old: File?) {
        val files = File(dir, "files")
        if (!files.mkdirs()) throw IOException("Couldn't make $files.")
        File(dir, "job.json").writeText(buildJsonObject {
            put("language", job.language); put("seconds", job.seconds); put("keep", keep); put("online", job.sites.isNotEmpty())
            put("look", JsonArray(job.look.map(::JsonPrimitive)))
        }.toString())
        File(dir, "code").writeText(job.code)
        // Windows would take them for the same file.
        if (job.files.keys.distinctBy { it.lowercase() }.size < job.files.size) throw ChatException("Two of those files have the same name apart from capitals. Use them in separate runs, and rename one in between.")
        job.files.forEach { (name, bytes) ->
            if (!NAME.matches(name) || name.startsWith(".")) throw ChatException("\"$name\" can't be a file's name in the sandbox. Rename it first.")
            File(files, name).writeBytes(bytes)
        }
        if (old != null && old.isFile && System.currentTimeMillis() - old.lastModified() < KEEP_MS) old.copyTo(File(dir, "folder.tgz"))
        // The code runs as another user. On Windows, Docker sees to that itself.
        if (!System.getProperty("os.name").orEmpty().startsWith("Windows")) dir.walk().forEach { it.setReadable(true, false); if (it.isDirectory) it.setExecutable(true, false) }
    }

    /** Never unpacked here: whoever wrote the code decides what's in it. */
    private fun keep(old: File, packed: String?) {
        if (packed == null) { old.delete(); return }
        kept.mkdirs()
        val next = File(kept, old.name + ".next")
        next.writeBytes(try { Base64.getDecoder().decode(packed) } catch (e: IllegalArgumentException) { throw ChatException("The sandbox gave an odd answer.", e) })
        Files.move(next.toPath(), old.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    /** Removes what's left from a time Swarm didn't close properly. */
    private suspend fun tidy() {
        if (!cleared) withContext(Dispatchers.IO) { folder.deleteRecursively(); folder.mkdirs() }
        cleared = true
        if (tidied) return
        val boxes = docker(20, "ps", "--all", "--quiet", "--filter", "label=$LABEL").words()
        if (boxes.isNotEmpty()) docker(60, "rm", "--force", *boxes.toTypedArray())
        val networks = docker(20, "network", "ls", "--quiet", "--filter", "label=$LABEL").words()
        if (networks.isNotEmpty()) docker(60, "network", "rm", *networks.toTypedArray())
        // With Docker itself not running, there's another try later.
        tidied = docker(20, "version", "--format", "{{.Server.Os}}").exit == 0
    }

    private class Said(val exit: Int, val text: String, val errors: String) {
        fun words() = if (exit == 0) text.split(Regex("\\s+")).filter { it.isNotEmpty() } else emptyList()
        fun problem() = errors.trim().ifEmpty { text.trim() }
    }

    private suspend fun docker(seconds: Long, vararg arguments: String): Said {
        val process = withContext(Dispatchers.IO) { ProcessBuilder(listOf(program ?: usualDocker()) + arguments).start() }
        try {
            process.outputStream.close()
            val out = ByteArrayOutputStream()
            val errors = ByteArrayOutputStream()
            fun drain(from: java.io.InputStream, into: ByteArrayOutputStream, most: Int) = thread(isDaemon = true) {
                val part = ByteArray(65536)
                runCatching { while (true) { val n = from.read(part); if (n < 0) break; into.write(part, 0, n.coerceAtMost(most - into.size())) } }
            }
            val readers = listOf(drain(process.inputStream, out, MOST), drain(process.errorStream, errors, 20_000))
            val done = withTimeoutOrNull(seconds * 1000) { runInterruptible(Dispatchers.IO) { process.waitFor(); readers.forEach { it.join(5_000) } }; true }
            if (done == null) throw ChatException("Docker took too long.")
            return Said(process.exitValue(), out.toString("UTF-8"), errors.toString("UTF-8"))
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
        }
    }

    companion object {
        /** The one Honeycomb's CI made from its internal/sandbox/image, named after what's in that folder. See docs/UPDATES.md. */
        const val IMAGE = "ghcr.io/errordlien/honeycomb:sandbox-45c4407efe2b"
        private const val LABEL = "app.swarm.sandbox"
        private const val KEEP_MS = 2 * 60 * 60 * 1000L
        /** A folder, files and pictures, all as base64. */
        private const val MOST = 100 * 1024 * 1024
        private val CLOSED = arrayOf("--label", LABEL, "--pull", "never", "--read-only", "--cap-drop", "ALL", "--security-opt", "no-new-privileges")
        private val NAME = Regex("[^/\\\\:*?\"<>|\\p{Cntrl}]{1,150}")
        private val ADDRESS = Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}")

        /** What it should and shouldn't be able to reach. */
        private const val CHECK = """import ipaddress, os, socket, urllib.request
out = []
try:
    urllib.request.urlopen("https://pypi.org/simple/pip/", timeout=30).read(100)
except Exception as e:
    out.append(f"not pypi.org ({e})")
try:
    urllib.request.urlopen("https://example.com/", timeout=10)
    out.append("a site that wasn't allowed")
except OSError:
    pass
try:
    socket.gethostbyname("example.com")
    out.append("names of other sites")
except OSError:
    pass
own = ipaddress.ip_interface(socket.gethostbyname("internet") + "/16").network
for host in ("1.1.1.1", str(own[1]), "172.17.0.1", "192.168.65.254"):
    for port in (22, 80, 135, 443, 445, 3389):
        try:
            socket.create_connection((host, port), 0.5).close()
            out.append(f"{host}:{port}")
        except OSError:
            pass
try:
    open("/opt/x", "w")
    out.append("the image")
except OSError:
    pass
if os.getuid() == 0:
    out.append("root")
print("reached", out)"""

        private fun usualDocker(): String = System.getenv("ProgramFiles")?.let { File(it, "Docker/Docker/resources/bin/docker.exe") }?.takeIf { it.isFile }?.path ?: "docker"
    }
}
