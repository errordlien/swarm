package app.swarm.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.File
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * Edge or Chrome on this computer, in a window of its own that the person can
 * see and use too. It keeps its own sign-ins in [profile], apart from the
 * browser they normally use, which it never touches.
 */
class PcBrowser(private val profile: File, private val program: File, private val extra: List<String> = emptyList()) {
    private val turn = Mutex()
    private val portFile = File(profile, "DevToolsActivePort")

    /** What the person knows it as. */
    val name: String get() = when {
        "edge" in program.name -> "Microsoft Edge"
        "chrome" in program.name -> "Google Chrome"
        else -> "Chromium"
    }

    /** Starts it if it isn't running. */
    internal suspend fun connect(): BrowserLine = turn.withLock { join() ?: withContext(Dispatchers.IO) {
        try {
            profile.mkdirs()
            portFile.delete()
            ProcessBuilder(
                listOf(
                    program.path, "--user-data-dir=${profile.path}", "--remote-debugging-port=0", "--no-first-run", "--no-default-browser-check", "--disable-sync", "--hide-crash-restore-bubble", "--disable-background-mode",
                    // Or Edge can hand over to another copy of itself without these.
                    "--edge-skip-compat-layer-relaunch",
                    // Pages carry on behind other windows.
                    "--disable-features=CalculateNativeWinOcclusion", "--disable-backgrounding-occluded-windows", "--disable-renderer-backgrounding",
                ) + extra + "about:blank",
            ).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        } catch (e: IOException) {
            throw ChatException("Couldn't start $name.", e)
        }
        withTimeoutOrNull(START_MS) {
            var line = join()
            while (line == null) { delay(150); line = join() }
            line
        } ?: throw ChatException("$name didn't start, or wouldn't let Swarm use it. If a window of it that Swarm opened is still there, close it and try again.")
    } }

    /** A line to the one that's running, or null if none is. */
    private suspend fun join(): BrowserLine? {
        val (port, path) = withContext(Dispatchers.IO) { runCatching { portFile.readLines() }.getOrNull() }?.takeIf { it.size >= 2 } ?: return null
        // Left behind by one that was cut off, this could be anyone's port by now. Only the browser that wrote it knows the path.
        if (port.toIntOrNull() == null || !path.startsWith("/devtools/browser/")) return null
        val line = SocketLine("ws://127.0.0.1:$port$path")
        return line.takeIf { it.opened() }
    }

    /** Closes the window the way the person would, so that sign-ins are kept. */
    internal suspend fun close() = turn.withLock {
        val line = join() ?: return@withLock
        withTimeoutOrNull(5_000) {
            line.send("""{"id":1,"method":"Browser.close"}""")
            try { line.listen { } } catch (_: ChatException) { }
        }
        line.close()
    }

    /** Forgets every sign-in and all else it kept. */
    internal suspend fun forget() {
        close()
        withContext(Dispatchers.IO) {
            // Windows can hold on to files for a moment longer.
            for (i in 0 until 50) { if (profile.deleteRecursively()) return@withContext; delay(100) }
            throw ChatException("Some of what $name kept couldn't be deleted. Close its window and try again.")
        }
    }

    companion object {
        private const val START_MS = 30_000L
        /** With the browser that's on this computer, or null if there's none. Windows always comes with Edge. */
        fun find(profile: File, places: List<File> = usualBrowsers(), extra: List<String> = emptyList()): PcBrowser? = places.firstOrNull { it.isFile }?.let { PcBrowser(profile, it, extra) }
    }
}

/** A line to a browser on this same computer. */
private class SocketLine(address: String) : BrowserLine {
    private val messages = Channel<String>(Channel.UNLIMITED)
    private val open = CompletableDeferred<Boolean>()
    // It never leaves this computer, so no proxy gets it, and there's nothing to encrypt.
    private val socket: WebSocket = http.newWebSocket(Request.Builder().url(address).build(), object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) { open.complete(true) }
        override fun onMessage(webSocket: WebSocket, text: String) { messages.trySend(text) }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null); messages.close() }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { messages.close() }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { open.complete(false); messages.close() }
    })

    suspend fun opened(): Boolean = try { withTimeoutOrNull(3_000) { open.await() } == true } catch (e: CancellationException) { close(); throw e }.also { if (!it) close() }

    override suspend fun listen(each: (String) -> Unit) { for (message in messages) each(message) }
    override suspend fun send(message: String) { if (!socket.send(message)) throw BrowserGoneException() }
    override fun close() { socket.cancel(); messages.close() }

    private companion object {
        val http: OkHttpClient by lazy { OkHttpClient.Builder().proxy(Proxy.NO_PROXY).connectTimeout(2, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS).build() }
    }
}
