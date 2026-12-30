package app.swarm.desktop

import androidx.compose.runtime.remember
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import app.swarm.core.ChatStore
import app.swarm.core.SwarmController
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

private val dataDir: File = (System.getenv("APPDATA")?.let(::File) ?: File(System.getProperty("user.home"), ".local/share")).resolve("Swarm")

fun main() {
    dataDir.mkdirs()
    // Two copies saving the same chats would undo each other's work.
    val lock = RandomAccessFile(File(dataDir, "lock"), "rw").channel.tryLock()
    if (lock == null) {
        JOptionPane.showMessageDialog(null, "Swarm is already open.", "Swarm", JOptionPane.INFORMATION_MESSAGE)
        exitProcess(0)
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val swarm = SwarmController(ChatStore(dataDir), secretStore(File(dataDir, "keys.bin")), scope, computer = ::computerTools, usualName = System.getenv("COMPUTERNAME") ?: "My PC")
    application(exitProcessOnExit = false) {
        val platform = remember { DesktopPlatform() }
        Window(
            onCloseRequest = ::exitApplication,
            title = "Swarm",
            icon = painterResource("swarm.png"),
            state = rememberWindowState(size = DpSize(1180.dp, 800.dp)),
        ) {
            window.minimumSize = Dimension(420, 480)
            SwarmTheme(swarm) { SwarmApp(swarm, platform) }
        }
    }
    // The window is gone by now; give a last reply or rename time to be saved.
    runBlocking { withTimeoutOrNull(5_000) { swarm.close() } }
    lock.release()
    exitProcess(0)
}
