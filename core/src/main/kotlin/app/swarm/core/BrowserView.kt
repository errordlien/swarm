package app.swarm.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Base64

/** One tab of a browser that's being watched. */
data class WatchedTab(val id: String, val title: String, val url: String)

/** A picture of the page, and how big the page is that it shows, which taps go by. */
class BrowserFrame(val picture: ByteArray, val width: Double, val height: Double)

data class BrowserViewState(
    val tabs: List<WatchedTab> = emptyList(),
    val tab: String? = null,
    val frame: BrowserFrame? = null,
    /** A question the page put in front of everything: what it says, and whether it wants words back. */
    val asks: Pair<String, Boolean>? = null,
    val problem: String? = null,
)

/**
 * Shows a browser to the person as it happens, and passes on what they do. What
 * they type goes straight to the browser, and no model sees it.
 */
class BrowserView internal constructor(scope: CoroutineScope, private val browsing: Browsing, private val place: String, first: String?) {
    private val mutable = MutableStateFlow(BrowserViewState(tab = first))
    val state: StateFlow<BrowserViewState> = mutable.asStateFlow()
    private val doing = Channel<suspend (Cdp, String) -> Unit>(Channel.UNLIMITED)
    private val moves = Channel<Triple<String, Double, Double>>(Channel.CONFLATED)
    @Volatile private var session: String? = null

    private val job: Job = scope.launch {
        var tries = 0
        while (true) {
            try {
                browsing.using(place) { cdp -> tries = 0; mutable.update { it.copy(problem = null) }; watch(cdp, this) }
            } catch (e: Exception) {
                if (stopped(e)) throw e
                session = null
                mutable.update { it.copy(problem = (e as? ChatException)?.message ?: "The browser can't be shown.", frame = null) }
                if (++tries > 20) return@launch
                delay(2_000L * tries.coerceAtMost(5))
            }
        }
    }

    private suspend fun watch(cdp: Cdp, scope: CoroutineScope) {
        val mine = mutableListOf<Job>()
        val changed = Channel<Unit>(Channel.CONFLATED)
        val stop = cdp.onEvent { event ->
            when {
                event.session == null && event.method.startsWith("Target.target") -> changed.trySend(Unit)
                event.session == null || event.session != session -> Unit
                event.method == "Page.screencastFrame" -> {
                    val seen = event.params.inner("metadata")
                    val picture = try { Base64.getDecoder().decode(event.params.text("data").orEmpty()) } catch (_: IllegalArgumentException) { ByteArray(0) }
                    val width = seen.text("deviceWidth")?.toDoubleOrNull() ?: 0.0
                    val height = seen.text("deviceHeight")?.toDoubleOrNull() ?: 0.0
                    if (picture.isNotEmpty() && width > 0 && height > 0) mutable.update { it.copy(frame = BrowserFrame(picture, width, height)) }
                    // The next one comes once this one is known to have arrived, so a slow line gets fewer.
                    val on = event.session
                    scope.launch { runCatching { cdp.call("Page.screencastFrameAck", "sessionId" to event.params.text("sessionId")?.toIntOrNull(), session = on) } }
                }
                event.method == "Page.javascriptDialogOpening" -> mutable.update { it.copy(asks = visible(event.params.text("message").orEmpty()).take(1_000) to (event.params.text("type") == "prompt")) }
                event.method == "Page.javascriptDialogClosed" -> mutable.update { it.copy(asks = null) }
            }
        }
        try {
            changed.trySend(Unit)
            mine += scope.launch {
                for (one in doing) { val on = session ?: continue; try { one(cdp, on) } catch (e: ChatException) { if (e is BrowserGoneException) return@launch } }
            }
            mine += scope.launch {
                for ((type, x, y) in moves) { val on = session ?: continue; runCatching { cdp.call("Input.dispatchMouseEvent", "type" to type, "x" to x, "y" to y, "buttons" to if (pressed) 1 else 0, "button" to if (pressed) "left" else "none", session = on, ms = 5_000) } }
            }
            mine += scope.launch {
                for ((yes, text) in answering) { val on = session ?: continue; runCatching { cdp.call("Page.handleJavaScriptDialog", "accept" to yes, "promptText" to text, session = on) } }
            }
            var on: String? = null
            while (cdp.open) {
                val tabs = cdp.call("Target.getTargets").list("targetInfos").filterIsInstance<JsonObject>().filter { it.text("type") == "page" && it.text("url").orEmpty().let { url -> url == "about:blank" || url.toHttpUrlOrNull() != null } }
                    .map { WatchedTab(it.text("targetId").orEmpty(), visible(it.text("title").orEmpty()).take(200), BrowserTab.spoken(it.text("url").orEmpty())) }
                if (tabs.isEmpty()) { cdp.call("Target.createTarget", "url" to "about:blank"); delay(200); continue }
                val wanted = mutable.value.tab
                val tab = tabs.firstOrNull { it.id == wanted } ?: tabs.firstOrNull { it.url != "about:blank" } ?: tabs.firstOrNull()
                mutable.update { it.copy(tabs = tabs, tab = tab?.id, frame = if (tab?.id == on) it.frame else null, asks = if (tab?.id == on) it.asks else null) }
                if (tab?.id != on) {
                    session?.let { old -> session = null; runCatching { cdp.call("Target.detachFromTarget", "sessionId" to old) } }
                    on = tab?.id
                    if (on != null) try {
                        show(cdp, on)
                        val now = on
                        // In a window, only the tab in front is drawn.
                        mine += scope.launch { delay(1_500); if (mutable.value.let { it.frame == null && it.tab == now }) runCatching { cdp.call("Target.activateTarget", "targetId" to now) } }
                    } catch (_: CdpException) { on = null; changed.trySend(Unit); delay(300) }
                }
                // Some changes of a title aren't announced.
                withTimeoutOrNull(5_000) { changed.receive() }
            }
            throw BrowserGoneException()
        } finally {
            stop()
            mine.forEach { it.cancel() }
            session?.let { old -> session = null; scope.launch { runCatching { cdp.call("Target.detachFromTarget", "sessionId" to old) } } }
        }
    }

    private suspend fun show(cdp: Cdp, tab: String) {
        val on = cdp.call("Target.attachToTarget", "targetId" to tab, "flatten" to true).text("sessionId") ?: throw BrowserGoneException()
        session = on
        cdp.call("Page.enable", session = on)
        // A tab behind another one isn't drawn.
        runCatching { cdp.call("Emulation.setFocusEmulationEnabled", "enabled" to true, session = on) }
        cdp.call("Page.startScreencast", "format" to "jpeg", "quality" to 60, "maxWidth" to 1400, "maxHeight" to 1400, "everyNthFrame" to 1, session = on)
    }

    @Volatile private var pressed = false

    fun pick(tab: String) { mutable.update { it.copy(tab = tab, frame = null) } }

    /** A tap or click at a place on the page. */
    fun tap(x: Double, y: Double) = press(x, y, true).also { press(x, y, false) }

    fun press(x: Double, y: Double, down: Boolean) {
        act { cdp, on ->
            if (down) cdp.call("Input.dispatchMouseEvent", "type" to "mouseMoved", "x" to x, "y" to y, session = on)
            cdp.call("Input.dispatchMouseEvent", "type" to if (down) "mousePressed" else "mouseReleased", "x" to x, "y" to y, "button" to "left", "buttons" to if (down) 1 else 0, "clickCount" to 1, session = on, ms = 3_000)
        }
        pressed = down
    }

    /** Only the newest matters, if there are more than get through. */
    fun move(x: Double, y: Double) { moves.trySend(Triple("mouseMoved", x, y)) }

    fun scroll(x: Double, y: Double, right: Double, down: Double) = act { cdp, on -> cdp.call("Input.dispatchMouseEvent", "type" to "mouseWheel", "x" to x, "y" to y, "deltaX" to right, "deltaY" to down, session = on, ms = 3_000) }

    fun write(text: String) = act { cdp, on -> cdp.call("Input.insertText", "text" to text, session = on) }

    /** A key that isn't a letter, like "Enter". */
    fun key(name: String, shift: Boolean = false) {
        val code = KEYS[name] ?: return
        act { cdp, on ->
            val held = if (shift) 8 else 0
            val text = if (name == "Enter") "\r" else null
            cdp.call("Input.dispatchKeyEvent", "type" to if (text == null) "rawKeyDown" else "keyDown", "key" to name, "code" to name, "windowsVirtualKeyCode" to code, "text" to text, "modifiers" to held, session = on)
            cdp.call("Input.dispatchKeyEvent", "type" to "keyUp", "key" to name, "code" to name, "windowsVirtualKeyCode" to code, "modifiers" to held, session = on)
        }
    }

    fun back() = act { cdp, on ->
        val history = cdp.call("Page.getNavigationHistory", session = on)
        val at = history.text("currentIndex")?.toIntOrNull() ?: 0
        (history.list("entries").getOrNull(at - 1) as? JsonObject)?.text("id")?.toIntOrNull()?.let { cdp.call("Page.navigateToHistoryEntry", "entryId" to it, session = on) }
    }

    fun reload() = act { cdp, on -> cdp.call("Page.reload", session = on) }

    fun go(address: String) {
        val url = address.trim().let { if ("://" in it) it else "https://$it" }.toHttpUrlOrNull() ?: return
        act { cdp, on -> cdp.call("Page.navigate", "url" to url.toString(), session = on, ms = 60_000) }
    }

    fun closeTab(tab: String) = act { cdp, _ -> cdp.call("Target.closeTarget", "targetId" to tab) }

    /** Answers what the page [BrowserViewState.asks]. */
    fun reply(yes: Boolean, text: String? = null) {
        mutable.update { it.copy(asks = null) }
        // Not in turn, as what opened the question may be what's keeping the others waiting.
        answering.trySend(yes to text)
    }
    private val answering = Channel<Pair<Boolean, String?>>(Channel.CONFLATED)

    private fun act(what: suspend (Cdp, String) -> Any?) { doing.trySend { cdp, on -> what(cdp, on) } }

    fun close() { job.cancel() }

    private companion object {
        val KEYS = mapOf("Enter" to 13, "Backspace" to 8, "Tab" to 9, "Escape" to 27, "Delete" to 46, "ArrowLeft" to 37, "ArrowUp" to 38, "ArrowRight" to 39, "ArrowDown" to 40, "Home" to 36, "End" to 35, "PageUp" to 33, "PageDown" to 34)
    }
}
