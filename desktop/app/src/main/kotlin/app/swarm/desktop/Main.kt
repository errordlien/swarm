package app.swarm.desktop

import androidx.compose.runtime.remember
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import app.swarm.core.ChatStore
import app.swarm.core.FolderPlaces
import app.swarm.core.LocalCode
import app.swarm.core.LocalFiles
import app.swarm.core.PdfBox
import app.swarm.core.SwarmController
import app.swarm.core.computerBrowser
import app.swarm.core.computerTools
import app.swarm.ui.SwarmApp
import app.swarm.ui.SwarmTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.awt.Dimension
import java.io.File
import java.io.RandomAccessFile
import javax.swing.JOptionPane
import kotlin.system.exitProcess

/**
 * Where chats and keys are kept. It used to be in Windows' roaming folder [old],
 * which work and school networks copy to a server, so it's moved from there.
 * If it can't be, it stays where it is.
 */
internal fun dataFolder(old: File?, new: File): File = if (old == null || new.exists() || !old.exists() || old.renameTo(new)) new else old

private val dataDir: File = run {
    // Not "Swarm", which is where the installer puts the app itself.
    val local = System.getenv("LOCALAPPDATA") ?: return@run File(System.getProperty("user.home"), ".local/share/Swarm")
    dataFolder(System.getenv("APPDATA")?.let { File(it, "Swarm") }, File(local, "SwarmData"))
}

fun main() {
    dataDir.mkdirs()
    // Two copies saving the same chats would undo each other's work.
    val lock = RandomAccessFile(File(dataDir, "lock"), "rw").channel.tryLock()
    if (lock == null) {
        JOptionPane.showMessageDialog(null, "Swarm is already open.", "Swarm", JOptionPane.INFORMATION_MESSAGE)
        exitProcess(0)
    }
    clearPages()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val swarm = SwarmController(ChatStore(dataDir, chatKeys(dataDir)), secretStore(File(dataDir, "keys.bin")), scope, computer = { computerTools(it, PdfBox) }, usualName = System.getenv("COMPUTERNAME") ?: "My PC", places = FolderPlaces({ LocalFiles(File(it)) }, paths = true, network = true), pdf = PdfBox, localCode = computerBrowser(File(dataDir, "running"))?.let { LocalCode(File(dataDir, "python"), it) })
    application(exitProcessOnExit = false) {
        val platform = remember { DesktopPlatform() }
        Window(
            onCloseRequest = ::exitApplication,
            title = "Swarm",
            icon = painterResource("swarm.png"),
            state = rememberWindowState(size = DpSize(1180.dp, 800.dp)),
        ) {
            window.minimumSize = Dimension(420, 480)
            SwarmTheme(swarm, desktopFonts) { SwarmApp(swarm, platform) }
        }
    }
    // The window is gone by now; give a last reply or rename time to be saved.
    runBlocking { withTimeoutOrNull(5_000) { swarm.close() } }
    lock.release()
    exitProcess(0)
}
