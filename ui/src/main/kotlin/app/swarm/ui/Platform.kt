package app.swarm.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import app.swarm.core.Updater
import kotlinx.coroutines.flow.StateFlow

/** A folder to link to a project. [address] is for opening it on this device, [where] for the person to read. */
class PickedFolder(val address: String, val name: String, val where: String)

class PickedFile(val name: String, val mime: String?, val bytes: ByteArray)

/** How a phone hears of news while Swarm is closed. */
interface Waking {
    /** How that stands, for the person to read. */
    val status: StateFlow<String>
    /** Whether Google can do it here. */
    val canGoogle: Boolean
    fun useGoogle()
    /** Lets the person pick an app like ntfy for it instead. */
    fun pickOther()
    /** Has the server wake this phone now. Returns what's wrong, or null. */
    suspend fun attempt(): String?
}

/** The few things Android and Windows do differently. */
interface Platform {
    val version: String

    /** Null if this copy doesn't update itself: one that was built by hand, or for a test. */
    val updates: Updater? get() = null

    /** Null on a computer, which stays awake by itself. */
    val waking: Waking? get() = null

    /** A keyboard and mouse: Enter sends, Shift+Enter starts a new line. */
    val isDesktop: Boolean

    /** Hands over each picked file in turn, so only one is in memory. Throws a ChatException if one can't be used. */
    suspend fun pickFiles(each: suspend (PickedFile) -> Unit)

    /** Lets the person pick a folder for the AI to work in. Null if they change their mind. Only asked for on a computer. */
    suspend fun pickFolder(): String?

    /** Lets the person pick a folder to link to a project, and keeps access to it. Null if they change their mind. */
    suspend fun pickProjectFolder(): PickedFolder?

    /** False if there's nothing to open it with. */
    fun openUrl(url: String): Boolean

    /** Asks where to keep a file, and writes it there, even if whoever asked has gone by then. Throws a ChatException if that fails while they're still waiting. */
    suspend fun saveFile(name: String, bytes: ByteArray)

    /** Opens a file a tool made in whatever app shows that kind. Throws a ChatException if nothing does. */
    suspend fun openFile(name: String, mime: String, bytes: ByteArray)

    /** Whether [Page] works. If not, [openPage] does. */
    val showsPages: Boolean

    /** Shows and runs a page from `boxedPage`. */
    @Composable
    fun Page(html: String, modifier: Modifier)

    /** Opens a page from `boxedPage` in the person's browser. */
    suspend fun openPage(html: String)

    /**
     * Shows a page that can ask for things, where [showsPages] is true. [html] gets the address to ask at,
     * which nothing else knows, and [answer] gets each question and gives what to send back.
     */
    @Composable
    fun LivePage(html: (String) -> String, answer: suspend (String) -> String, modifier: Modifier)

    /** The same in the browser, for where [showsPages] is false. */
    suspend fun openLivePage(html: (String) -> String, answer: suspend (String) -> String)

    /** False if the device wouldn't take it, so what was copied before is still there. */
    fun copy(text: String): Boolean

    /** Null when the picture is damaged. It may be made smaller, but its short side stays at least [side] pixels, if it was. */
    fun decodeImage(bytes: ByteArray, side: Int = 400): ImageBitmap?

    /** Android's back gesture. Does nothing on Windows. */
    @Composable
    fun OnBack(enabled: Boolean, action: () -> Unit)
}
