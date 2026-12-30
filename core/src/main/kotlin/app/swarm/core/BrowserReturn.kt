package app.swarm.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap

/** Where the browser comes back to after the person signs in somewhere. */
interface Door : Closeable {
    /** For services that let any new app in. */
    val address: String
    /** For an app the person registered with the service themselves. Null where that can't work. */
    val ownAddress: String?
    /** Waits for the browser to come back with [state], and gives the address it came to. */
    suspend fun wait(state: String): HttpUrl
}

/** An address on this device. */
internal class BrowserReturn private constructor(private val door: ServerSocket) : Door {
    override val address get() = "http://127.0.0.1:${door.localPort}/callback"
    // Microsoft only takes "localhost" from an app the person registered, and then any port.
    val port: Int get() = door.localPort
    override val ownAddress get() = "http://localhost:$port"

    override fun close() = door.close()

    /** Browsers also open spare connections and ask for icons. */
    override suspend fun wait(state: String): HttpUrl = coroutineScope {
        val found = CompletableDeferred<HttpUrl>()
        val visitors = ConcurrentHashMap.newKeySet<Socket>()
        val listening = launch(Dispatchers.IO) {
            door.soTimeout = 300
            while (currentCoroutineContext().isActive) {
                val visitor = try { door.accept() } catch (_: SocketTimeoutException) { continue } catch (e: IOException) { found.completeExceptionally(deaf(e)); break }
                visitors += visitor
                launch(Dispatchers.IO) { runCatching { visitor.use { answer(it, state)?.let(found::complete) } }; visitors -= visitor }
            }
        }
        try {
            found.await()
        } finally {
            listening.cancel()
            visitors.forEach { runCatching { it.close() } }
            coroutineContext.cancelChildren()
        }
    }

    private fun answer(visitor: Socket, state: String): HttpUrl? {
        visitor.soTimeout = 10_000
        val line = StringBuilder()
        val into = visitor.getInputStream().buffered()
        while (line.length < 16_000) {
            val c = into.read()
            if (c < 0 || c == '\n'.code) break
            line.append(c.toChar())
        }
        val url = line.toString().trim().split(' ').takeIf { it.size == 3 && it[0] == "GET" && it[1].startsWith("/") }?.let { "http://127.0.0.1${it[1]}".toHttpUrlOrNull() }
        val ours = url?.takeIf { it.queryParameter("state") == state }
        // Read to the end, or closing can cut the answer off.
        var phone = false
        while (true) {
            val header = StringBuilder()
            while (header.length < 16_000) { val c = into.read(); if (c < 0 || c == '\n'.code) break; header.append(c.toChar()) }
            if (header.isBlank()) break
            if (header.startsWith("user-agent:", ignoreCase = true) && "Android" in header) phone = true
        }
        val body = if (ours == null) "Nothing here." else """<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width"><title>Swarm</title>
<body style="font:18px system-ui;max-width:26em;margin:20vh auto;padding:0 1em"><p>Swarm has what it needs. ${if (phone) "<p><a href=\"swarm://signed-in\">Go back to Swarm</a>" else "You can close this page."}"""
        val bytes = body.encodeToByteArray()
        visitor.getOutputStream().apply {
            write("HTTP/1.1 ${if (ours == null) "404 Not Found" else "200 OK"}\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nReferrer-Policy: no-referrer\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".encodeToByteArray())
            write(bytes)
            flush()
        }
        return ours
    }

    companion object {
        /** On [port], for services that have to know it beforehand, or any that's free. */
        suspend fun open(port: Int = 0): BrowserReturn = withContext(Dispatchers.IO) {
            try { BrowserReturn(ServerSocket(port, 20, InetAddress.getByName("127.0.0.1"))) } catch (e: IOException) { throw deaf(e) }
        }

        private fun deaf(e: IOException) = ChatException("Swarm couldn't listen for your browser to come back. Something on this device may be blocking it.", e)
    }
}
