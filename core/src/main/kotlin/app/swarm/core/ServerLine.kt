package app.swarm.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * A line to the browser on the person's Honeycomb: an answer that doesn't end,
 * for what the browser says, and a request for each few things it's told. More
 * proxies let those through than a WebSocket.
 */
internal class ServerLine(http: OkHttpClient, private val helper: Helper, private val path: String = "browser") : BrowserLine {
    // It may first have to start one, and after that it says something every ten seconds.
    private val http = http.newBuilder().readTimeout(45, TimeUnit.SECONDS).build()
    private val out = Channel<String>(Channel.UNLIMITED)

    override suspend fun listen(each: (String) -> Unit) = coroutineScope {
        val name = CompletableDeferred<String>()
        val sending = launch {
            val address = "${helper.address}/browser/${name.await()}"
            for (first in out) {
                // One request at a time, so everything arrives in order, and whatever came up meanwhile goes together.
                val body = StringBuilder(first).append('\n')
                while (body.length < MOST_AT_ONCE) body.append(out.tryReceive().getOrNull() ?: break).append('\n')
                val request = Request.Builder().url(address).post(body.toString().toRequestBody(LINES))
                helper.sign(request)
                this@ServerLine.http.fetch(request.build(), WHO) { if (!it.isSuccessful) throw BrowserGoneException("The browser on your Honeycomb closed. Try again.") }
            }
        }
        val request = Request.Builder().url("${helper.address}/$path").post(ByteArray(0).toRequestBody())
        helper.sign(request)
        try {
            http.newBuilder().readTimeout(150, TimeUnit.SECONDS).build().fetch(request.build(), WHO) { response ->
                val source = response.source(Long.MAX_VALUE)
                if (!response.isSuccessful) {
                    val said = (parse(response.source(10_000).readUtf8()) as? JsonObject)?.text("error")
                    throw BrowserGoneException(if (said != null) "Your Honeycomb said: ${visible(said).take(300)}" else "Your Honeycomb couldn't start the browser (error ${response.code}).")
                }
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    if (line.isEmpty()) continue
                    if (name.isCompleted) each(line) else name.complete((parse(line) as? JsonObject)?.text("line")?.takeIf { it.matches(Regex("\\w{10,100}")) } ?: throw BrowserGoneException("Your Honeycomb gave an odd answer."))
                }
            }
        } finally {
            sending.cancel()
        }
    }

    override suspend fun send(message: String) { if (!out.trySend(message).isSuccess) throw BrowserGoneException() }
    override fun close() { out.close() }

    private companion object {
        const val WHO = "Your Honeycomb"
        const val MOST_AT_ONCE = 1_000_000
        val LINES = "application/x-ndjson".toMediaType()
    }
}
