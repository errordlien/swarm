package app.swarm.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/** Something went wrong, with a message written for the person. */
open class ChatException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** The address may be fine for chatting, but it doesn't list its models. */
class NoModelListException : ChatException("Something answered, but it didn't list any models. If the address is right, save it anyway and type a model's name when you pick one.")

sealed interface ChatEvent {
    data class Text(val text: String) : ChatEvent
    data class Reasoning(val text: String) : ChatEvent
    /** The reply is complete. [reason] is the server's, like `stop` or `length`. */
    data class Finished(val reason: String?) : ChatEvent
}

/** Speaks the OpenAI-compatible API: `GET /models` and streamed `POST /chat/completions`. */
class ChatClient(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        // A home PC can take minutes to load a big model before its first word.
        .readTimeout(10, TimeUnit.MINUTES)
        .build(),
) {
    suspend fun models(provider: Provider, key: String?): List<String> {
        val claude = provider.baseUrl.startsWith("https://api.anthropic.com/")
        val request = request("${provider.baseUrl}/models" + if (claude) "?limit=1000" else "", key).get().apply {
            // Anthropic's OpenAI-compatible side covers chat only. Its list of models is its own API's.
            if (claude) {
                header("anthropic-version", "2023-06-01")
                if (!key.isNullOrBlank()) header("x-api-key", key).removeHeader("Authorization")
            }
        }.build()
        val events = exchange(request, missing = ::NoModelListException) { response, emit ->
            val root = parse(response.body.string())
            val data = (root as? JsonObject)?.get("data") as? JsonArray ?: root as? JsonArray ?: throw NoModelListException()
            data.forEach { item -> (item as? JsonObject)?.string("id")?.let(emit) }
        }.toList()
        return events.distinct().sortedBy { it.lowercase() }
    }

    fun chat(provider: Provider, key: String?, model: String, messages: List<JsonObject>): Flow<ChatEvent> {
        val body = buildJsonObject {
            put("model", model)
            put("stream", true)
            put("messages", JsonArray(messages))
        }.toString().toRequestBody("application/json".toMediaType())
        val request = request("${provider.baseUrl}/chat/completions", key)
            .header("Accept", "text/event-stream")
            .post(body).build()
        return exchange(request, read = ::readReply)
    }

    private fun readReply(response: Response, emit: (ChatEvent) -> Unit) {
        val think = ThinkSplitter(emit)
        val source = response.body.source()
        var finish: String? = null
        var done = false
        val plain = StringBuilder()
        while (!done) {
            val line = source.readUtf8Line() ?: break
            if (!line.startsWith("data:")) {
                // Some servers ignore "stream" and send one ordinary JSON answer.
                if (line.isNotEmpty() && !line.startsWith(":") && !SSE_FIELD.containsMatchIn(line)) plain.append(line).append('\n')
                continue
            }
            val data = line.removePrefix("data:").trim()
            if (data == "[DONE]") {
                done = true
            } else {
                finish = readChunk(parse(data) ?: continue, think, emit) ?: finish
            }
        }
        if (!done && finish == null && plain.isNotBlank()) {
            val root = parse(plain.toString()) ?: throw ChatException("That address answered, but not like an AI server.")
            finish = readChunk(root, think, emit) ?: "stop"
        }
        think.end()
        if (!done && finish == null) throw ChatException("The connection dropped before the reply finished.")
        emit(ChatEvent.Finished(finish))
    }

    /** Handles one chunk and returns its finish reason, if it has one. */
    private fun readChunk(root: JsonElement, think: ThinkSplitter, emit: (ChatEvent) -> Unit): String? {
        val chunk = root as? JsonObject ?: return null
        errorMessage(chunk)?.let { throw ChatException(it) }
        val choice = (chunk["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return null
        val delta = choice["delta"] as? JsonObject ?: choice["message"] as? JsonObject
        if (delta != null) {
            // Not in OpenAI's own API; servers settled on one of these two names.
            (delta.string("reasoning_content") ?: delta.string("reasoning"))
                ?.takeIf { it.isNotEmpty() }?.let { emit(ChatEvent.Reasoning(it)) }
            delta.string("content")?.takeIf { it.isNotEmpty() }?.let(think::add)
        }
        return choice.string("finish_reason")
    }

    private fun request(url: String, key: String?): Request.Builder {
        val builder = try {
            Request.Builder().url(url)
        } catch (e: IllegalArgumentException) {
            throw ChatException("The provider's address isn't valid.", e)
        }
        if (!key.isNullOrBlank()) {
            // A pasted key can hide characters a header can't carry.
            if (key.any { it.code !in 0x21..0x7e }) throw ChatException("The API key has characters that don't belong in a key. Paste it again.")
            builder.header("Authorization", "Bearer $key")
        }
        return builder
    }

    /** Runs a call off the main thread. Stopping the collector drops the connection straight away. */
    private fun <T : Any> exchange(request: Request, missing: (() -> ChatException)? = null, read: (Response, (T) -> Unit) -> Unit): Flow<T> = callbackFlow {
        val call = http.newCall(request)
        launch(Dispatchers.IO) {
            try {
                call.execute().use { response ->
                    if (missing != null && response.code in setOf(404, 405, 501)) throw missing()
                    if (!response.isSuccessful) throw failure(response)
                    read(response) { trySendBlocking(it) }
                }
                close()
            } catch (e: Exception) {
                close(explain(e))
            }
        }
        awaitClose { call.cancel() }
    }

    private fun failure(response: Response): ChatException {
        val detail = runCatching { parse(response.peekBody(MAX_ERROR_BYTES).string()) as? JsonObject }.getOrNull()?.let(::errorMessage)
        val summary = when (response.code) {
            401, 403 -> "The provider refused the API key."
            404 -> "The provider doesn't know that address or model."
            413 -> "The message or its files are too big for this provider."
            429 -> "The provider says you've hit a limit or run out of credit."
            in 500..599 -> "The provider had a problem (error ${response.code})."
            else -> "The provider refused the request (error ${response.code})."
        }
        return ChatException(if (detail.isNullOrBlank()) summary else "$summary It said: ${detail.take(500)}")
    }

    private fun explain(e: Exception): Exception = when (e) {
        is ChatException -> e
        is UnknownHostException -> ChatException("Couldn't find that address. Check it, and your connection.", e)
        is ConnectException -> ChatException("Nothing answered at that address. Is the server running?", e)
        is SocketTimeoutException -> ChatException("The provider took too long to answer.", e)
        is SSLException -> ChatException("Couldn't make a secure connection to the provider.", e)
        is IOException -> ChatException("The connection dropped.", e)
        else -> e
    }

    private companion object {
        const val MAX_ERROR_BYTES = 64L * 1024
        val SSE_FIELD = Regex("^(event|id|retry):")
    }
}

private val lenient = Json { ignoreUnknownKeys = true }

private fun parse(text: String): JsonElement? = runCatching { lenient.parseToJsonElement(text) }.getOrNull()

private fun JsonObject.string(name: String): String? = (get(name) as? JsonPrimitive)?.contentOrNull

private fun errorMessage(root: JsonObject): String? = when (val error = root["error"]) {
    is JsonObject -> error.string("message") ?: error.toString()
    is JsonPrimitive -> error.contentOrNull
    else -> null
}

/**
 * Many local models put their thinking in the reply, between `<think>` and
 * `</think>`. This moves it out, but only at the very start, so a reply that
 * merely mentions the tag is left alone.
 */
internal class ThinkSplitter(private val emit: (ChatEvent) -> Unit) {
    private enum class Stage { START, THINKING, AFTER, REPLY }
    private var stage = Stage.START
    private val held = StringBuilder()

    fun add(text: String) {
        if (stage == Stage.REPLY) return emit(ChatEvent.Text(text))
        held.append(text)
        if (stage == Stage.START) {
            val start = held.trimStart()
            when {
                start.startsWith(OPEN) -> {
                    val rest = start.substring(OPEN.length)
                    held.setLength(0)
                    held.append(rest)
                    stage = Stage.THINKING
                }
                OPEN.startsWith(start) -> return
                else -> return reply()
            }
        }
        if (stage == Stage.THINKING) {
            val at = held.indexOf(CLOSE)
            if (at < 0) {
                // Keep back what could be the start of the closing tag.
                val keep = (CLOSE.length - 1 downTo 1).firstOrNull { held.endsWith(CLOSE.take(it)) } ?: 0
                think(held.length - keep)
                return
            }
            think(at)
            held.delete(0, CLOSE.length)
            stage = Stage.AFTER
        }
        if (stage == Stage.AFTER && held.isNotBlank()) {
            val rest = held.trimStart().toString()
            held.setLength(0)
            held.append(rest)
            reply()
        }
    }

    fun end() {
        if (stage == Stage.THINKING) think(held.length) else if (held.isNotBlank()) reply()
    }

    private fun think(length: Int) {
        if (length > 0) emit(ChatEvent.Reasoning(held.substring(0, length)))
        held.delete(0, length)
    }

    private fun reply() {
        stage = Stage.REPLY
        emit(ChatEvent.Text(held.toString()))
        held.setLength(0)
    }

    private companion object {
        const val OPEN = "<think>"
        const val CLOSE = "</think>"
    }
}
