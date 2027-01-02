package app.swarm.desktop

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Notification
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.isTraySupported
import androidx.compose.ui.window.rememberTrayState
import androidx.compose.ui.window.rememberWindowState
import app.swarm.core.ChatStore
import app.swarm.core.FolderPlaces
import app.swarm.core.DockerCode
import app.swarm.core.ProtonPass
import app.swarm.core.LocalCode
import app.swarm.core.LocalFiles
import app.swarm.core.News
import app.swarm.core.PcBrowser
import app.swarm.core.PdfBox
import app.swarm.core.SwarmController
import app.swarm.core.UpdateState
import app.swarm.core.computerBrowser
import app.swarm.core.computerTools
import app.swarm.core.isWatch
import app.swarm.ui.SwarmApp
import app.swarm.ui.SwarmTheme
import java.awt.Dimension
import java.io.File
import java.io.RandomAccessFile
import javax.swing.JOptionPane
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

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

/** Made by a second copy that was started, to bring the first one's window forward. */
private val show = File(dataDir, "show")

fun main() {
    dataDir.mkdirs()
    // Two copies saving the same chats would undo each other's work.
    val lock = RandomAccessFile(File(dataDir, "lock"), "rw").channel.tryLock()
    if (lock == null) {
        // It may be beside the clock with its window closed, so ask it to come forward.
        val seen = runCatching { show.writeText(""); (1..30).any { Thread.sleep(100); !show.exists() } }.getOrDefault(false)
        if (!seen) JOptionPane.showMessageDialog(null, "Swarm is already open.", "Swarm", JOptionPane.INFORMATION_MESSAGE)
        exitProcess(0)
    }
    show.delete()
    clearPages()
    ProtonPass.clearOld()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val swarm = SwarmController(ChatStore(dataDir, chatKeys(dataDir)), secretStore(File(dataDir, "keys.bin")), scope, computer = { computerTools(it, PdfBox) }, usualName = System.getenv("COMPUTERNAME") ?: "My PC", places = FolderPlaces({ LocalFiles(File(it)) }, paths = true, network = true), pdf = PdfBox, localCode = computerBrowser(File(dataDir, "running"))?.let { LocalCode(File(dataDir, "python"), it) }, docker = DockerCode(File(dataDir, "docker")), pcBrowser = PcBrowser.find(File(dataDir, "browser")), browses = true, passwords = ProtonPass(File(dataDir, "proton-pass")), runsWatches = true, catchesUp = true)
    val updates = desktopUpdates(File(dataDir, "updates"), scope)
    application(exitProcessOnExit = false) {
        val platform = remember { DesktopPlatform(updates) }
        val frame = rememberWindowState(size = DpSize(1180.dp, 800.dp))
        var shown by remember { mutableStateOf(true) }
        // Counts the times the window was asked for.
        var called by remember { mutableIntStateOf(0) }
        val tray = rememberTrayState()
        val hides = remember { isTraySupported }
        val next by swarm.nextWatch.collectAsState(null)
        val state by swarm.state.collectAsState()
        var explained by remember { mutableStateOf(false) }
        // The last thing a balloon was about, which is what pressing it should open.
        var latest by remember { mutableStateOf<News?>(null) }
        fun open() { shown = true; frame.isMinimized = false; called++; latest?.let { swarm.openNews(it.chatId) }; latest = null }
        LaunchedEffect(Unit) {
            while (true) {
                if (withContext(Dispatchers.IO) { show.exists() && show.delete() }) open()
                delay(500)
            }
        }
        LaunchedEffect(Unit) {
            // Windows gives a balloon a sound, so in the quiet hours the channel's count has to do.
            swarm.news.collect { if (hides && !it.silent) { latest = it; tray.sendNotification(Notification(it.title, it.text)) } }
        }
        LaunchedEffect(Unit) {
            var told: String? = null
            updates?.state?.collect {
                // The installer is waiting for Swarm to close, and opens it again.
                if (it is UpdateState.Installing) exitApplication()
                // On screen there's a banner.
                if (it is UpdateState.Ready && it.update.version != told) {
                    told = it.update.version
                    if (hides && !shown) { latest = null; tray.sendNotification(Notification("Swarm ${it.update.version} is ready", "Open Swarm to update.")) }
                }
            }
        }
        if (hides) Tray(painterResource("swarm.png"), tray, "Swarm", onAction = ::open) {
            Item("Open Swarm", onClick = ::open)
            Item("Quit", onClick = ::exitApplication)
        }
        Window(
            onCloseRequest = {
                // Something is to run here, or is running, or the server may have something to tell.
                if (hides && (next != null || (state.settings.notify && state.home?.tells == true) || state.chats.values.any { it.isWatch && it.busy })) {
                    shown = false
                    if (!explained) { explained = true; tray.sendNotification(Notification("Swarm is still running", "It stays beside the clock to tell you things and for what it has to do by itself. Right-click it to quit.")) }
                } else exitApplication()
            },
            visible = shown,
            title = "Swarm",
            icon = painterResource("swarm.png"),
            state = frame,
        ) {
            window.minimumSize = Dimension(420, 480)
            LaunchedEffect(called) { if (called > 0) { window.toFront(); window.requestFocus() } }
            val focused = LocalWindowInfo.current.isWindowFocused && shown
            LaunchedEffect(focused) { swarm.looking(focused); if (focused) latest = null }
            SwarmTheme(swarm, desktopFonts) { SwarmApp(swarm, platform) }
        }
    }
    // The window is gone by now; give a last reply or rename time to be saved.
    runBlocking { withTimeoutOrNull(5_000) { swarm.close() } }
    lock.release()
    exitProcess(0)
}
