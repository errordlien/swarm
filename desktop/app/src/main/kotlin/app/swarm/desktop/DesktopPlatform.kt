package app.swarm.desktop

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import app.swarm.core.ChatException
import app.swarm.core.SwarmController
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
import javax.swing.JFileChooser
import javax.swing.UIManager

class DesktopPlatform : Platform {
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
            try { file.writeBytes(bytes) } catch (e: java.io.IOException) { throw ChatException("Couldn't save \"${file.name}\" there.", e) }
        }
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

    override fun copy(text: String) {
        // Windows refuses while another app is holding the clipboard.
        runCatching { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null) }
    }

    override fun decodeImage(bytes: ByteArray): ImageBitmap? = runCatching { Image.makeFromEncoded(bytes).toComposeImageBitmap() }.getOrNull()

    @Composable
    override fun OnBack(enabled: Boolean, action: () -> Unit) = Unit
}

private const val PAGE = "swarm-page-"

/** Pages opened in the browser, left behind when Swarm didn't close properly. */
internal fun clearPages() {
    File(System.getProperty("java.io.tmpdir")).listFiles { f -> f.name.startsWith(PAGE) && f.name.endsWith(".html") }?.forEach { it.delete() }
}
