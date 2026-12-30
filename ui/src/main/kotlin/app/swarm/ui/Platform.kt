package app.swarm.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.ImageBitmap

class PickedFile(val name: String, val mime: String?, val bytes: ByteArray)

/** The few things Android and Windows do differently. */
interface Platform {
    val version: String

    /** A keyboard and mouse: Enter sends, Shift+Enter starts a new line. */
    val isDesktop: Boolean

    /** Hands over each picked file in turn, so only one is in memory. Throws a ChatException if one can't be used. */
    suspend fun pickFiles(each: suspend (PickedFile) -> Unit)

    /** Lets the person pick a folder for the AI to work in. Null if they change their mind. Only asked for on a computer. */
    suspend fun pickFolder(): String?

    fun openUrl(url: String)

    fun copy(text: String)

    /** Null when the picture is damaged. */
    fun decodeImage(bytes: ByteArray): ImageBitmap?

    /** Android's back gesture. Does nothing on Windows. */
    @Composable
    fun OnBack(enabled: Boolean, action: () -> Unit)
}
