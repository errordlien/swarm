package app.swarm.server

import app.swarm.core.BrowserFrame
import app.swarm.core.BrowserView
import app.swarm.core.BrowserViewState
import app.swarm.core.ChatException
import app.swarm.core.Message
import app.swarm.core.MessageState
import app.swarm.core.SwarmController
import app.swarm.core.newId
import app.swarm.core.visible
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.Base64

/**
 * The AI's browser as one tab of the page sees it. The page asks for what's new
 * time after time, so it gets as many pictures as its connection can take. What
 * the person types passes through here and is kept nowhere.
 */
class Watching(private val swarm: SwarmController, place: String, private val chatId: String?) {
    val id = newId()
    private val view: BrowserView = swarm.watchBrowser(place, chatId)
    @Volatile private var heardAt = System.nanoTime()
    @Volatile private var closed = false
    val open get() = !closed
    private var held: Message? = null
    private var seen: BrowserViewState? = null
    private var times = 0L
    private var frame: BrowserFrame? = null
    /** At which of its [times] the picture last changed. */
    private var drawnAt = 0L

    init {
        // A tab that's closed or loses its connection doesn't say so, and the AI would wait for it.
        Thread.startVirtualThread {
            while (!closed) { Thread.sleep(1_000); if (System.nanoTime() - heardAt > SILENT_NS) close() }
        }
    }

    @Synchronized
    private fun look(has: Long): JsonObject? {
        val now = view.state.value
        if (now !== seen) {
            seen = now
            times++
            if (now.frame !== frame) { frame = now.frame; drawnAt = times }
        }
        if (has == times) return null
        return buildJsonObject {
            put("n", times)
            putAll("tabs", now.tabs.map { buildJsonObject { put("id", it.id); put("title", it.title); put("url", visible(it.url)) } })
            put("tab", now.tab)
            put("problem", now.problem)
            put("held", held != null)
            now.asks?.let { (text, words) -> putJsonObject("asks") { put("text", text); put("words", words) } }
            put("showing", frame != null)
            frame?.takeIf { has < drawnAt }?.let { f -> putJsonObject("frame") { put("width", f.width); put("height", f.height); put("picture", Base64.getEncoder().encodeToString(f.picture)) } }
        }
    }

    /** What's different since [has], or null if that's nothing for a while. */
    fun next(has: Long): JsonObject? {
        val until = System.nanoTime() + WAIT_NS
        // From before this one, or a number that was never given out.
        val from = if (has > synchronized(this) { times }) 0 else has
        while (!closed) {
            heardAt = System.nanoTime()
            look(from)?.let { return it }
            if (heardAt > until) return null
            Thread.sleep(25)
        }
        return null
    }

    /** The AI waits while the person uses the browser, or gets it back. */
    @Synchronized
    fun hold(on: Boolean) {
        val chat = chatId ?: return
        if (closed && on) return
        val reply = if (on) swarm.state.value.chats[chat]?.path()?.lastOrNull()?.takeIf { it.state == MessageState.STREAMING } ?: throw ChatException("The AI has finished.") else held
        reply?.let { swarm.holdBrowser(it, chat, on) }
        held = reply.takeIf { on }
        // So that it's told.
        seen = null
    }

    /** What the person did, in the order they did it. */
    fun does(all: List<JsonObject>) = all.take(MOST).forEach { d ->
        fun at(name: String) = d[name]?.toString()?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
        fun text() = d.text("text").orEmpty().take(10_000)
        when (d.text("do")) {
            "press" -> view.press(at("x"), at("y"), d.flag("down") == true)
            "tap" -> view.tap(at("x"), at("y"))
            "move" -> view.move(at("x"), at("y"))
            "scroll" -> view.scroll(at("x"), at("y"), at("right"), at("down"))
            "write" -> view.write(text())
            "key" -> view.key(text(), d.flag("shift") == true)
            "go" -> view.go(text())
            "back" -> view.back()
            "reload" -> view.reload()
            "tab" -> view.pick(text())
            "close" -> view.closeTab(text())
            "reply" -> view.reply(d.flag("yes") == true, d.text("text")?.take(10_000))
        }
    }

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        view.close()
        hold(false)
    }

    private companion object {
        const val SILENT_NS = 15_000_000_000L
        const val WAIT_NS = 10_000_000_000L
        const val MOST = 200
    }
}
