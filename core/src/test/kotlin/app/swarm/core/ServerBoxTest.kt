package app.swarm.core

import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerBoxTest {
    private val server = MockWebServer().apply { start() }
    private val box = ServerBox(OkHttpClient(), { Helper(server.url("/h").toString()) { it.header("Authorization", "Bearer t") } }, "0123456789abcdef")
    @After fun end() = server.close()

    private suspend fun fails(work: suspend () -> Unit) = try { work(); throw AssertionError("It should have failed.") } catch (e: ChatException) { e }

    @Test fun `talks to a workspace the way Honeycomb does`() = runBlocking {
        server.enqueue(MockResponse(body = """{"fresh":true}"""))
        assertTrue(box.open())
        server.takeRequest().run { assertEquals("POST /h/workspace/0123456789abcdef Bearer t", "$method ${url.encodedPath} ${headers["Authorization"]}") }
        server.enqueue(MockResponse(body = "{}"))
        box.put("a b/ü.zip", byteArrayOf(1, 2))
        server.takeRequest().run { assertEquals("PUT" to "a b/ü.zip", method to url.queryParameter("path")); assertEquals(2, body!!.size) }
        server.enqueue(MockResponse.Builder().body(Buffer().write(byteArrayOf(3, 0))).build())
        assertArrayEquals(byteArrayOf(3, 0), box.get("x")); server.takeRequest()

        server.enqueue(MockResponse(body = "\n{\"text\":\"one\\n\"}\n\n{\"text\":\"two\"}\n{\"exit\":2,\"late\":true,\"folder\":\"r/src\",\"refused\":[\"evil.example\"]}\n"))
        val said = StringBuilder()
        val ended = box.run("npm test", "r", mapOf("A" to "b"), null, listOf("x.example")) { said.append(it) }
        assertEquals("one\ntwo", said.toString())
        assertEquals(listOf(2, true, "r/src", listOf("evil.example")), ended.run { listOf(exit, late, at, refused) })
        assertEquals("""{"command":"npm test","folder":"r","env":{"A":"b"},"seconds":0,"sites":["x.example"]}""", server.takeRequest().body!!.utf8())
    }

    @Test fun `tells when a workspace is gone from other trouble`() = runBlocking {
        suspend fun run() = fails { box.run("x", "", emptyMap(), 1, emptyList()) { } }
        server.enqueue(MockResponse(code = 404, body = """{"errcode":"M_NOT_FOUND","error":"gone"}"""))
        assertTrue(run() is WorkspaceGoneException)
        // Cut off in the middle, or said at the end.
        server.enqueue(MockResponse(body = "{\"text\":\"a\"}\n"))
        assertTrue(run() is WorkspaceGoneException)
        server.enqueue(MockResponse(body = "{\"errcode\":\"M_NOT_FOUND\",\"error\":\"gone\"}\n"))
        assertTrue(run() is WorkspaceGoneException)
        server.enqueue(MockResponse(code = 429, body = """{"errcode":"M_LIMIT_EXCEEDED","error":"All workspaces are in use"}"""))
        assertTrue("All workspaces" in fails { box.open() }.message!!)
    }
}
