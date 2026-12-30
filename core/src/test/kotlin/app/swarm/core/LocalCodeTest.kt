package app.swarm.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/** In a real browser: SWARM_BROWSER, or Edge on Windows. SWARM_PYODIDE can hold Python's files, where they can't be downloaded. */
class LocalCodeTest {
    @get:Rule val folder = TemporaryFolder()

    private fun code(): LocalCode {
        val given = System.getenv("SWARM_BROWSER")
        val browser = if (given != null) computerBrowser(folder.newFolder(), listOf(File(given)), listOf("--no-sandbox")) else computerBrowser(folder.newFolder())
        assumeTrue("No browser here", browser != null && (given != null || System.getenv("CI") != null))
        val home = folder.newFolder()
        System.getenv("SWARM_PYODIDE")?.let { File(it).copyRecursively(File(home, LocalCode.VERSION)) }
        return LocalCode(home, browser!!)
    }

    @Test fun `runs Python and JavaScript`() = runBlocking {
        val code = code()
        val first = code.run("python", "import json, os\nprint(open('in.txt').read())\nos.makedirs('out')\nopen('out/é.txt','w').write('made')\nopen('in.txt','a').write('')\n6 * 7", 60, mapOf("in.txt" to "given".encodeToByteArray()))
        assertEquals("given\n42\n", first.output)
        assertEquals(0 to false, first.exit to first.late)
        assertEquals(listOf("out/é.txt" to "made"), first.files.map { it.first to it.second.decodeToString() })
        // Nothing stays, and mistakes are shown without what's around them.
        val wrong = code.run("python", "import os\nprint(os.listdir())\n1/0", 60, emptyMap())
        assertEquals("[]\nTraceback (most recent call last):\n  File \"code.py\", line 3, in <module>\n    1/0\n    ~^~\nZeroDivisionError: division by zero\n", wrong.output)
        assertEquals(1, wrong.exit)
        assertEquals("3 {\"a\":[1]}\n", code.run("javascript", "const x = await Promise.resolve(3); console.log(x, {a: [1]})", 20, emptyMap()).output)
        assertTrue(code.run("javascript", "null.x", 20, emptyMap()).let { it.exit == 1 && "TypeError" in it.output })
    }

    @Test fun `fetches packages, and draws charts`() = runBlocking {
        assumeTrue("Needs the internet", System.getenv("SWARM_PYODIDE") == null)
        val ran = code().run("python", "import pandas as pd\nt = pd.read_csv('a.csv')\nt.plot(x='x')\nt.y.sum()", 120, mapOf("a.csv" to "x,y\n1,2\n2,5".encodeToByteArray()))
        assertEquals("7\n", ran.output)
        assertEquals("chart-1.png" to "image/png", ran.files.single().let { it.first to SwarmController.imageType(it.second) })
    }

    @Test fun `stops what runs too long, and keeps what it said`() = runBlocking {
        val code = code()
        val began = System.nanoTime()
        val late = code.run("javascript", "console.log('begun'); while (true) {}", 2, emptyMap())
        assertTrue(late.late)
        assertEquals("begun\n", late.output)
        assertEquals("a\nb\n", code.run("python", "print('a')\nprint('b')\nwhile True: pass", 2, emptyMap()).output)
        assertTrue(System.nanoTime() - began < 40_000_000_000)
        val much = code.run("javascript", "for (let i = 0; i < 3000; i++) console.log('x'.repeat(100))", 20, emptyMap())
        assertTrue(much.output.length in 100_000..100_100 && much.output.endsWith("left out.]"))
    }

    @Test fun `code can't reach anything`() = runBlocking {
        val code = code()
        ServerSocket(0).use { other ->
            other.soTimeout = 1_000
            val tries = """
                const at = 'http://127.0.0.1:${other.localPort}/'
                const tried = async (name, f) => { try { await f(); console.log(name, 'got out') } catch (e) { console.log(name, 'stopped') } }
                await tried('fetch', () => fetch(at, { mode: 'no-cors' }))
                await tried('import', () => import(at + 'x.js'))
                await tried('xhr', () => { const r = new XMLHttpRequest(); r.open('GET', at, false); r.send() })
                await tried('socket', () => new Promise((yes, no) => { const s = new WebSocket(at.replace('http', 'ws')); s.onopen = yes; s.onerror = no }))
                await tried('events', () => new Promise((yes, no) => { const s = new EventSource(at); s.onopen = yes; s.onerror = no }))
                await tried('worker', () => new Promise((yes, no) => { const w = new Worker(URL.createObjectURL(new Blob([`fetch('${'$'}{at}',{mode:'no-cors'}).then(()=>postMessage(1))`]))); w.onmessage = yes; w.onerror = no; setTimeout(no, 1500) }))
                await tried('file', () => fetch('file:///etc/passwd'))
                console.log(typeof RTCPeerConnection)
            """.trimIndent()
            val said = code.run("javascript", tries, 30, emptyMap()).output
            assertFalse(said, "got out" in said)
            assertEquals(said, 7, Regex("stopped").findAll(said).count())
            assertTrue(said, said.trimEnd().endsWith("undefined"))
            assertTrue("Something came through", runCatching { other.accept().close() }.isFailure)
        }
    }

    @Test fun `only answers whoever knows the address, and stops afterwards`() = runBlocking {
        val seen = mutableListOf<String>()
        fun ask(port: Int, line: String, host: String = "127.0.0.1:$port") = Socket("127.0.0.1", port).use { it.getOutputStream().write("GET $line HTTP/1.1\r\nHost: $host\r\n\r\n".encodeToByteArray()); it.getInputStream().readBytes().decodeToString().lineSequence().first().trim() }
        var port = 0
        val failed = runCatching {
            LocalCode(folder.newFolder()) { address, gone ->
                port = address.substringAfter("127.0.0.1:").substringBefore('/').toInt()
                val path = "/" + address.substringAfter("$port/").removeSuffix("page.html")
                seen += listOf(ask(port, path + "job"), ask(port, "/job"), ask(port, "/${"0".repeat(48)}/job"), ask(port, path + "job", "evil.example:$port"), ask(port, "$path../../x.whl"), ask(port, path + "%2e%2e/x.whl"))
                gone()
                java.io.Closeable { seen += "closed" }
            }.run("javascript", "1", 5, emptyMap())
        }
        assertTrue(failed.exceptionOrNull() is ChatException)
        assertEquals(listOf("HTTP/1.1 200 OK") + List(5) { "HTTP/1.1 404 Not Found" } + "closed", seen)
        assertTrue(runCatching { Socket().connect(InetSocketAddress("127.0.0.1", port), 500) }.isFailure)
    }
}
