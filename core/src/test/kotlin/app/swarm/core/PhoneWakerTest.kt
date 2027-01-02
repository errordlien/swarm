package app.swarm.core

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress

class PhoneWakerTest {
    /** A homeserver and a push gateway in one. */
    private fun server(answer: String, got: MutableList<Pair<String?, String>>): HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        fun reply(path: String, text: () -> String, seen: (String?, String) -> Unit = { _, _ -> }) = createContext(path) { call ->
            seen(call.requestHeaders.getFirst("Authorization"), call.requestBody.readBytes().decodeToString())
            val bytes = text().toByteArray()
            call.sendResponseHeaders(200, bytes.size.toLong())
            call.responseBody.use { it.write(bytes) }
        }
        val here = "http://127.0.0.1:${address.port}/_matrix/push/v1/notify"
        reply("/_matrix/client/v3/pushers", {
            """{"pushers":[
              {"app_id":"app.nectar.android.fcm","pushkey":"phone","data":{"url":"$here","default_payload":{"nectar_account":"main"}}},
              {"app_id":"io.element.android","pushkey":"element","data":{"url":"$here"}},
              {"app_id":"app.nectar.android","pushkey":"open","data":{"url":"http://push.example.org/_matrix/push/v1/notify"}},
              {"app_id":"m.email","pushkey":"a@example.org","data":{}}]}"""
        })
        reply("/_matrix/push/v1/notify", { answer }) { token, body -> got += token to body }
        start()
    }

    private fun wake(answer: String, got: MutableList<Pair<String?, String>>): Boolean {
        val server = server(answer, got)
        try {
            return runBlocking { Matrix(OkHttpClient()).wakePhones(MatrixAccount("http://127.0.0.1:${server.address.port}", "@me:here", "secret", "PC")) }
        } finally {
            server.stop(0)
        }
    }

    @Test fun `only Nectar's phones get it, with what Nectar needs and not the sign-in`() {
        val got = mutableListOf<Pair<String?, String>>()
        assertTrue(wake("""{"rejected":[]}""", got))
        val (token, body) = got.single()
        assertNull(token)
        val expected = """{"notification":{"prio":"high","devices":[{"app_id":"app.nectar.android.fcm","pushkey":"phone","data":{"format":"event_id_only","default_payload":{"nectar_account":"main","nectar_wake":"verify","room_id":"!verify"}}}]}}"""
        assertEquals(Json.parseToJsonElement(expected) as JsonObject, Json.parseToJsonElement(body))
    }

    @Test fun `a phone the gateway doesn't know wasn't reached`() = assertFalse(wake("""{"rejected":["phone"]}""", mutableListOf()))
}
