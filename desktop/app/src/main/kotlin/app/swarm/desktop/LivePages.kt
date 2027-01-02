package app.swarm.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.Base64

/**
 * Pages for the person's own browser that can ask Swarm for things. Only this
 * computer can reach them, and each is at an address that can't be guessed, as
 * any website can send requests to this computer. What comes with a question is
 * in its address, so there's nothing but the first line of a request to read.
 */
internal class LivePages {
    private class Page(val html: String, val answer: suspend (String) -> String)
    private val pages = object : LinkedHashMap<String, Page>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, Page>) = size > MOST
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val host = "127.0.0.1:${socket.localPort}"

    init {
        scope.launch { while (true) { val one = socket.accept(); scope.launch { one.use { runCatching { serve(it) } } } } }
    }

    /** Returns its address. */
    fun add(html: String, answer: suspend (String) -> String): String {
        val name = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(24).also(SecureRandom()::nextBytes))
        synchronized(pages) { pages[name] = Page(html, answer) }
        return "http://$host/$name"
    }

    private suspend fun serve(socket: Socket) {
        socket.soTimeout = 10_000
        val from = socket.getInputStream().buffered()
        fun line(): String {
            val line = StringBuilder()
            while (true) {
                val c = from.read()
                if (c < 0 || c == '\n'.code) return line.toString().trimEnd('\r')
                if (line.length > MAX_LINE) throw IllegalArgumentException()
                line.append(c.toChar())
            }
        }
        val (method, address) = line().split(' ')
        val headers = generateSequence { line().ifEmpty { null } }.take(100).toList()
        val page = synchronized(pages) { pages[address.drop(1).substringBefore('?')] }
        fun send(code: String, type: String, text: String) {
            val body = text.encodeToByteArray()
            socket.getOutputStream().run {
                write("HTTP/1.1 $code\r\nContent-Type: $type; charset=utf-8\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\nX-Frame-Options: DENY\r\nCross-Origin-Resource-Policy: same-origin\r\nConnection: close\r\n\r\n".encodeToByteArray())
                write(body)
                flush()
            }
        }
        if (method != "GET" || page == null || headers.none { it.equals("Host: $host", ignoreCase = true) }) return send("404 Not Found", "text/plain", "This page is gone. Open it again from Swarm.")
        val question = address.substringAfter("?q=", "").ifEmpty { return send("200 OK", "text/html", page.html) }
        send("200 OK", "application/json", page.answer(URLDecoder.decode(question, "UTF-8")))
    }

    private companion object {
        /** Older ones have to be opened again. */
        const val MOST = 20
        const val MAX_LINE = 4 * 1024 * 1024
    }
}
