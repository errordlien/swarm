package app.swarm.desktop

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import app.swarm.core.ChatException
import app.swarm.core.SwarmController
import app.swarm.core.Updater
import app.swarm.ui.PickedFile
import app.swarm.ui.PickedFolder
import app.swarm.ui.Platform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Image
import java.awt.Desktop
import java.awt.FileDialog
import java.awt.Frame
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File
import java.net.URI
import java.nio.file.Files
import javax.swing.JFileChooser
import javax.swing.UIManager

class DesktopPlatform(override val updates: Updater? = null) : Platform {
    override val version: String = System.getProperty("swarm.version", "dev")
    override val isDesktop = true

    override suspend fun pickFiles(each: suspend (PickedFile) -> Unit) {
        // Windows' own dialog. It pumps events, so the window stays alive behind it.
        val dialog = FileDialog(null as Frame?, "Attach files", FileDialog.LOAD).apply { isMultipleMode = true; isVisible = true }
        val files = dialog.files.toList()
        dialog.dispose()
        files.forEach { file ->
            val picked = withContext(Dispatchers.IO) {
                if (file.length() > SwarmController.MAX_FILE) throw ChatException("\"${file.name}\" is over 20 MB.")
                try {
                    PickedFile(file.name, null, file.readBytes())
                } catch (e: java.io.IOException) {
                    throw ChatException("Couldn't open \"${file.name}\".", e)
                }
            }
            each(picked)
        }
    }

    override suspend fun pickFolder(): String? {
        // Java can't open Windows' newer folder picker, but this one can look like the rest of Windows.
        runCatching { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()) }
        val chooser = JFileChooser().apply { fileSelectionMode = JFileChooser.DIRECTORIES_ONLY; dialogTitle = "Folder to work in" }
        return if (chooser.showDialog(null, "Work here") == JFileChooser.APPROVE_OPTION) chooser.selectedFile?.path else null
    }

    override suspend fun pickProjectFolder(): PickedFolder? = pickFolder()?.let { PickedFolder(it, File(it).name.ifEmpty { it }, it) }

    override fun openUrl(url: String): Boolean = runCatching { Desktop.getDesktop().browse(URI(url)) }.isSuccess

    override suspend fun saveFile(name: String, bytes: ByteArray) {
        val dialog = FileDialog(null as Frame?, "Save as", FileDialog.SAVE).apply { file = name; isVisible = true }
        val file = dialog.files.firstOrNull()
        dialog.dispose()
        if (file == null) return
        withContext(NonCancellable + Dispatchers.IO) {
            try { file.writeBytes(bytes); markAsDownloaded(file) } catch (e: java.io.IOException) { throw ChatException("Couldn't save \"${file.name}\" there.", e) }
        }
    }

    override suspend fun openFile(name: String, mime: String, bytes: ByteArray) = withContext(Dispatchers.IO) {
        try {
            val folder = Files.createTempDirectory(PAGE).toFile().apply { deleteOnExit() }
            val file = File(folder, name.replace(Regex("[\\\\/:*?\"<>|]"), "_")).apply { deleteOnExit(); writeBytes(bytes) }
            markAsDownloaded(file)
            Desktop.getDesktop().open(file)
        } catch (e: Exception) {
            throw ChatException("Couldn't open \"$name\". Save it and open it from there.", e)
        }
    }

    /**
     * What browsers do with downloads: Office then opens it without running
     * anything in it. A model made the file, perhaps from something a stranger wrote.
     */
    private fun markAsDownloaded(file: File) {
        if (System.getProperty("os.name").startsWith("Windows")) runCatching { File(file.path + ":Zone.Identifier").writeText("[ZoneTransfer]\r\nZoneId=3\r\n") }
    }

    /** Compose has no web view on Windows. */
    override val showsPages = false

    @Composable
    override fun Page(html: String, modifier: Modifier) = Unit

    override suspend fun openPage(html: String) = withContext(Dispatchers.IO) {
        try {
            val file = File.createTempFile(PAGE, ".html").apply { deleteOnExit(); writeText(html) }
            Desktop.getDesktop().browse(file.toURI())
        } catch (e: Exception) {
            throw ChatException("Couldn't open your browser.", e)
        }
    }

    @Composable
    override fun LivePage(html: (String) -> String, answer: suspend (String) -> String, modifier: Modifier) = Unit

    private val live by lazy { LivePages() }
    override suspend fun openLivePage(html: (String) -> String, answer: suspend (String) -> String) = withContext(Dispatchers.IO) {
        try {
            Desktop.getDesktop().browse(java.net.URI(live.add(html(""), answer)))
        } catch (e: Exception) {
            throw ChatException("Couldn't open your browser.", e)
        }
    }

    // Windows refuses while another app is holding the clipboard.
    override fun copy(text: String): Boolean = runCatching { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null) }.isSuccess

    override fun decodeImage(bytes: ByteArray, side: Int): ImageBitmap? = runCatching { Image.makeFromEncoded(bytes).toComposeImageBitmap() }.getOrNull()

    @Composable
    override fun OnBack(enabled: Boolean, action: () -> Unit) = Unit
}

private const val PAGE = "swarm-page-"

/** Pages and files opened in other programs, left behind when Swarm didn't close properly. */
internal fun clearPages() {
    File(System.getProperty("java.io.tmpdir")).listFiles { f -> f.name.startsWith(PAGE) }?.forEach { it.deleteRecursively() }
}
