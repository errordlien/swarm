package app.swarm.desktop

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import app.swarm.core.ChatException
import app.swarm.core.SwarmController
import app.swarm.ui.PickedFile
import app.swarm.ui.Platform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Image
import java.awt.Desktop
import java.awt.FileDialog
import java.awt.Frame
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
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

    override fun openUrl(url: String) {
        runCatching { Desktop.getDesktop().browse(URI(url)) }
    }

    override fun copy(text: String) {
        // Windows refuses while another app is holding the clipboard.
        runCatching { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null) }
    }

    override fun decodeImage(bytes: ByteArray): ImageBitmap? = runCatching { Image.makeFromEncoded(bytes).toComposeImageBitmap() }.getOrNull()

    @Composable
    override fun OnBack(enabled: Boolean, action: () -> Unit) = Unit
}
