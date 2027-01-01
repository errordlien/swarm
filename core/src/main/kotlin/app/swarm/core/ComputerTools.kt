package app.swarm.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Tools for working in one folder of this computer. Reading inside the folder
 * is what picking it allows. Changing files and running commands ask first,
 * except for what's routine: see [changeDoubt] and [commandDoubt].
 * The file tools can't leave the folder; a command can, which is why "always"
 * covers only that exact command.
 */
fun computerTools(folder: File, pdf: PdfTools? = null): List<Tool> {
    val place = Mount("", "", "", readOnly = false, LocalFiles(folder), folder)
    return fileTools(listOf(place), named = false, pdf) + commandTool(listOf(place), named = false)
}

/** Runs commands in one of [mounts], which all have to be folders of this computer. With a [vault], a command can be handed secrets that the model never sees. */
internal fun commandTool(mounts: List<Mount>, named: Boolean = true, vault: Vault? = null): Tool {
    val which = Triple("folder", "string", "Which linked folder to start in: ${mounts.joinToString { "\"${it.name}\"" }}")
    fun find(args: JsonObject) = if (!named) mounts.single() else mounts.firstOrNull { it.name.equals(args.text("folder")?.trim('/', '\\'), ignoreCase = true) }
    return Tool(
        "run_command", "Run a command",
        "Runs a command in ${if (isWindows) "Windows PowerShell" else "sh"}, starting in ${if (named) "a linked folder on this computer" else "the working folder"}, and returns what it prints. It can't answer questions, so use options that avoid prompts. Everyday Git commands, looking at files, and pushing to a branch of its own run straight away when they're written plainly, without variables, redirects or scripts. Push in a command of its own. The person is asked about anything else, and about pushing to the main branch, so work on another branch and use the file tools to change files.",
        schema(*listOfNotNull(which.takeIf { named }, Triple("command", "string", "The command"), Triple("timeout_seconds?", "integer", "Give up after this long. 120 unless set, 1800 at most."),
            vault?.let { Triple("secrets?", "string", "Secrets from ${it.name} that the command needs, as environment variables. One to a line, each a name of your choice, the id from ${Vault.FIND} and a field: GITHUB_TOKEN=3f2a91c0de/password. Use them by that name in the command. You won't see them, and the person is always asked.") }).toTypedArray()),
        doubt = { args, _ ->
            val folder = find(args)?.folder
            val secrets = args.text("secrets").orEmpty()
            if (vault != null && secrets.isNotBlank()) return@Tool Doubt("This command is handed ${wanted(secrets)?.map { it.words(vault) }?.joinToString() ?: "secrets"} from ${vault.name}. A command can send what it's given anywhere, so only allow one you understand.", always = "Always allow this exact command with these secrets in this chat")
            // Nothing is routine about a command that's handed something besides its own words.
            if (folder == null || args.keys.any { it !in setOf("folder", "command", "timeout_seconds") }) Doubt() else commandDoubt(folder, args.text("command").orEmpty())
        },
        covers = { listOf(find(it)?.key.orEmpty(), it.text("command").orEmpty(), it.text("secrets").orEmpty()).joinToString("\n") },
        about = { args -> if (named) find(args)?.where else null },
    ) { args ->
        val command = args.text("command")
        val folder = find(args)?.folder
        when {
            folder == null -> ToolResult("There's no folder \"${args.text("folder")}\" to run commands in. These work: ${mounts.joinToString { it.name }}.", failed = true)
            command.isNullOrBlank() -> ToolResult("There was no command.", failed = true)
            else -> {
                val asked = args.text("secrets")?.takeIf { it.isNotBlank() }
                val secrets = if (asked == null) emptyMap() else {
                    val all = vault?.let { wanted(asked) } ?: return@Tool ToolResult("The secrets have to be lines like GITHUB_TOKEN=3f2a91c0de/password, with an id from ${Vault.FIND}.", failed = true)
                    all.associate { it.name to vault.field(vault.item(it.item), it.field, "give a command ${it.name}") }
                }
                runCommand(folder, command, (args.text("timeout_seconds")?.toDoubleOrNull()?.toLong() ?: 120).coerceIn(1, 1800), secrets, vault?.veil)
            }
        }
    }
}

internal val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows")

internal suspend fun runCommand(folder: File, command: String, seconds: Long, secrets: Map<String, String> = emptyMap(), veil: Veil? = null): ToolResult = withContext(Dispatchers.IO) {
    val line = if (isWindows) {
        // Encoded, because Windows has no safe way to quote a command inside another.
        val script = "try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch {}\n\$ProgressPreference = 'SilentlyContinue'\n$command\n\$swarmOk = \$?\nif (\$LASTEXITCODE) { exit \$LASTEXITCODE }\nif (-not \$swarmOk) { exit 1 }"
        listOf("powershell.exe", "-NoLogo", "-NoProfile", "-NonInteractive", "-OutputFormat", "Text", "-EncodedCommand", Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE)))
    } else {
        listOf("sh", "-c", command)
    }
    val process = try {
        ProcessBuilder(line).directory(folder).redirectErrorStream(true).apply { environment().putAll(secrets) }.start()
    } catch (e: IOException) {
        return@withContext ToolResult("Couldn't start the command: ${e.message}", failed = true)
    }
    process.outputStream.close()
    val output = Output(veil)
    val reader = thread(isDaemon = true) { runCatching { process.inputStream.reader().use { output.drain(it) } } }
    try {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (process.isAlive && System.nanoTime() < end) delay(50)
        val late = process.isAlive
        if (late) stop(process)
        // Something left running in the background can hold the output open for good.
        reader.join(2_000)
        val said = output.toString().trim()
        when {
            late -> ToolResult("$said\n[Stopped: it was still running after $seconds seconds.]".trim(), failed = true)
            process.exitValue() != 0 -> ToolResult("$said\n[Exit code ${process.exitValue()}]".trim(), failed = true)
            else -> ToolResult(said.ifEmpty { "Done. It printed nothing." })
        }
    } finally {
        if (process.isAlive) stop(process)
    }
}

private fun stop(process: Process) {
    process.descendants().forEach { it.destroyForcibly() }
    process.destroyForcibly()
    process.waitFor(5, TimeUnit.SECONDS)
}

/** Keeps the start and the end of what a command prints, however much that is. */
private class Output(private val veil: Veil?) {
    private val start = StringBuilder()
    private val end = StringBuilder()
    private var dropped = 0L

    fun drain(from: java.io.Reader) {
        val buffer = CharArray(8192)
        while (true) {
            val count = from.read(buffer)
            if (count < 0) return
            synchronized(this) {
                val room = (KEEP - start.length).coerceIn(0, count)
                start.append(buffer, 0, room)
                end.append(buffer, room, count - room)
                if (end.length > 2 * KEEP) {
                    dropped += end.length - KEEP
                    end.delete(0, end.length - KEEP)
                }
            }
        }
    }

    override fun toString(): String = synchronized(this) {
        val extra = (end.length - KEEP).coerceAtLeast(0)
        if (dropped + extra == 0L) return "$start$end"
        // Half a secret at the cut wouldn't be recognised any more.
        val edge = (veil?.longest ?: 0).coerceAtMost(KEEP / 2)
        "${veil?.hide("$start")?.dropLast(edge) ?: start}\n\n[${dropped + extra + 2 * edge} characters left out]\n\n${end.substring(extra).let { veil?.hide(it)?.drop(edge) ?: it }}"
    }

    private companion object { const val KEEP = 14_000 }
}
