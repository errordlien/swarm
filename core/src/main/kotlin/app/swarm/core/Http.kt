package app.swarm.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Something went wrong, with a message written for the person. */
open class ChatException(message: String, cause: Throwable? = null) : IOException(message, cause)

private val lenient = Json { ignoreUnknownKeys = true }

internal fun parse(text: String): JsonElement? = runCatching { lenient.parseToJsonElement(text) }.getOrNull()

/** The value of [name] if it's a string, number or boolean. */
internal fun JsonObject.text(name: String): String? = (get(name) as? JsonPrimitive)?.contentOrNull

internal fun request(url: String, key: String?): Request.Builder {
    val builder = try {
        Request.Builder().url(url)
    } catch (e: IllegalArgumentException) {
        throw ChatException("That address isn't valid.", e)
    }
    if (!key.isNullOrBlank()) {
        // A pasted key can hide characters a header can't carry.
        if (key.any { it.code !in 0x21..0x7e }) throw ChatException("The key has characters that don't belong in a key. Paste it again.")
        builder.header("Authorization", "Bearer $key")
    }
    return builder
}

/** Puts a network problem in words. [who] starts a sentence, like "The provider". */
internal fun explain(e: Exception, who: String): Exception = when (e) {
    is ChatException -> e
    is UnknownHostException -> ChatException("Couldn't find that address. Check it, and your connection.", e)
    is ConnectException -> ChatException("Nothing answered at that address. Is the server running?", e)
    is SocketTimeoutException -> ChatException("$who took too long to answer.", e)
    is SSLException -> ChatException("Couldn't make a secure connection. $who may not have a valid certificate.", e)
    is IOException -> ChatException("The connection dropped.", e)
    else -> e
}

/**
 * Whether [e] only means the person stopped this. Stopping cuts the connection, and that failure can arrive first.
 */
internal suspend fun stopped(e: Exception): Boolean = e is CancellationException || !currentCoroutineContext().isActive

/** One request, read off the main thread. Cancelling drops the connection straight away. */
internal suspend fun <T> OkHttpClient.fetch(request: Request, who: String, read: (Response) -> T): T = suspendCancellableCoroutine { waiting ->
    val call = newCall(request)
    waiting.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = waiting.resumeWithException(explain(e, who))
        override fun onResponse(call: Call, response: Response) {
            val result = try {
                response.use(read)
            } catch (e: Exception) {
                return waiting.resumeWithException(explain(e, who))
            }
            waiting.resume(result)
        }
    })
}
