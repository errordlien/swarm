package app.swarm.desktop

import app.swarm.core.UpdateState
import app.swarm.core.Updater
import java.io.File
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Null unless this is an installed release. The swarm.update.* properties are
 * for desktop/scripts/test-update.ps1, which sets them in the installed Swarm.cfg.
 */
internal fun desktopUpdates(folder: File, scope: CoroutineScope): Updater? {
    if (System.getProperty("swarm.updates") != "true") return null
    val app = System.getProperty("jpackage.app-path")?.let(::File)?.takeIf { it.isFile } ?: return null
    val build = System.getProperty("swarm.build")?.toIntOrNull() ?: return null
    val version = System.getProperty("swarm.version") ?: return null
    val log = File(folder, "update.log")
    fun note(line: String) {
        runCatching {
            folder.mkdirs()
            if (log.length() > 256 * 1024) log.delete()
            log.appendText("${LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS)} $line\n")
        }
    }
    val last = lastInstall(folder)
    note("Swarm $version started" + if (last == null) "" else ", after installing ${last.version} ended with ${last.code}")
    val failure = last?.takeIf { !it.worked }?.let { "Swarm ${it.version} couldn't be installed (Windows Installer error ${it.code}), so this is still $version." }
    val change = { file: File, version: String -> installOver(app, file, version, folder); true }
    val from = System.getProperty("swarm.update.from")
    val signer = System.getProperty("swarm.update.signer")
    val updates =
        if (from != null && signer != null) Updater(version, build, FILE, folder, scope, eager = true, failure, from, signer) { file, update -> change(file, update.version) }
        else Updater(version, build, FILE, folder, scope, eager = true, failure) { file, update -> change(file, update.version) }
    scope.launch { updates.run() }
    scope.launch {
        updates.state.collect {
            if (it !is UpdateState.Downloading) note("$it")
            if (it is UpdateState.Ready && System.getProperty("swarm.update.auto") == "true") updates.install()
        }
    }
    return updates
}

private const val FILE = "swarm-windows.msi"

internal class LastInstall(val version: String, val code: Int) {
    /** 3010 and 1641 mean it's installed, and Windows wants a restart. */
    val worked get() = code in setOf(0, 3010, 1641)
}

/** How the install went that Swarm closed for, told once. */
internal fun lastInstall(folder: File): LastInstall? {
    val file = File(folder, "result.txt")
    val words = runCatching { file.readText() }.getOrNull()?.trim()?.split(' ') ?: return null
    file.delete()
    return if (words.size == 2) LastInstall(words[0], words[1].toIntOrNull() ?: return null) else null
}

/**
 * Windows can't replace a program that's running, so a small script outlives
 * Swarm: it waits until Swarm has closed, installs, and opens it again. Swarm is
 * installed for one person, so there's no administrator prompt.
 */
private fun installOver(app: File, msi: File, version: String, folder: File) {
    val script = File(folder, "install-update.ps1")
    script.writeBytes(checkNotNull(Updater::class.java.getResourceAsStream("/install-update.ps1")).use { it.readBytes() })
    val result = File(folder, "result.txt").apply { delete() }
    ProcessBuilder(
        File(System.getenv("SystemRoot") ?: "C:\\Windows", "System32\\WindowsPowerShell\\v1.0\\powershell.exe").path,
        "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-WindowStyle", "Hidden", "-File", script.path,
        "-Msi", msi.path, "-App", app.path, "-Version", version, "-Result", result.path, "-Log", File(folder, "install.log").path,
    ).apply {
        // Not where Swarm is installed, which would keep that folder in use.
        directory(folder)
        // Swarm's launcher sets this for its own child. The new one has to start clean.
        environment().remove("_JPACKAGE_LAUNCHER")
        redirectErrorStream(true)
        redirectOutput(File(folder, "install-script.log"))
    }.start()
}
