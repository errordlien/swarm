package app.swarm.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Socket
import java.net.URI
import java.net.URLEncoder

class LivePagesTest {
    private val pages = LivePages()

    /** What comes back, from the first line on. [host] is what a browser would say it asked for. */
    private fun ask(address: URI, path: String = address.rawPath, method: String = "GET", host: String = address.authority) = Socket(address.host, address.port).use {
        it.getOutputStream().run { write("$method $path HTTP/1.1\r\nHost: $host\r\n\r\n".encodeToByteArray()); flush() }
        it.getInputStream().readBytes().decodeToString()
    }

    @Test fun `a page can be opened, and gets answers`() {
        val at = URI(pages.add("<p>Jobs</p>") { "was asked $it" })
        assertTrue(ask(at).endsWith("<p>Jobs</p>"))
        assertTrue(ask(at, at.rawPath + "?q=" + URLEncoder.encode("""{"a":"ü & b"}""", "UTF-8")).endsWith("""was asked {"a":"ü & b"}"""))
    }

    @Test fun `others get nothing`() {
        var asked = 0
        val at = URI(pages.add("<p>Jobs</p>") { asked++; "" })
        // Another website whose name was made to lead here, a guess, and a form on another page.
        for (said in listOf(ask(at, at.rawPath + "?q=x", host = "evil.test:${at.port}"), ask(at, "/guess?q=x"), ask(at, at.rawPath + "?q=x", method = "POST"))) assertTrue(said, said.startsWith("HTTP/1.1 404"))
        assertEquals(0, asked)
    }
}
