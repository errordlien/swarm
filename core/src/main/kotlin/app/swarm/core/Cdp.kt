package app.swarm.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Carries messages to a browser and back, in the protocol Chrome's own developer tools use. */
internal interface BrowserLine {
    /** Brings everything the browser says to [each], in order, until the line ends. Called once. */
    suspend fun listen(each: (String) -> Unit)
    /** Messages arrive in the order they're sent. */
    suspend fun send(message: String)
    fun close()
}

/** The browser went away, or the way to it did. */
internal class BrowserGoneException(message: String = "The browser closed.", cause: Throwable? = null) : ChatException(message, cause)

/** The browser understood, but won't or can't. Its words are for programmers, so they stay out of what people see. */
internal class CdpException(val said: String) : ChatException("The browser couldn't do that.")

/** Talks to one browser over a [line]. Tabs each have a session, and share it. */
internal class Cdp(scope: CoroutineScope, private val line: BrowserLine) {
    class Event(val session: String?, val method: String, val params: JsonObject)

    private val ids = AtomicInteger()
    private val waiting = ConcurrentHashMap<Int, CompletableDeferred<JsonObject>>()
    private val listeners = CopyOnWriteArrayList<(Event) -> Unit>()
    @Volatile private var problem: BrowserGoneException? = null
    val open: Boolean get() = problem == null

    val job: Job = scope.launch {
        var why: Throwable? = null
        try {
            line.listen(::hear)
        } catch (e: Exception) {
            if (e !is CancellationException) why = e
        } finally {
            val gone = why as? BrowserGoneException ?: BrowserGoneException((why as? ChatException)?.message ?: "The browser closed.", why)
            problem = gone
            line.close()
            waiting.values.forEach { it.completeExceptionally(gone) }
            waiting.clear()
        }
    }

    private fun hear(text: String) {
        val said = parse(text) as? JsonObject ?: return
        val id = said.text("id")?.toIntOrNull()
        if (id == null) {
            val event = Event(said.text("sessionId"), said.text("method") ?: return, said["params"] as? JsonObject ?: JsonObject(emptyMap()))
            listeners.forEach { it(event) }
            return
        }
        val answer = waiting.remove(id) ?: return
        val error = said["error"] as? JsonObject
        if (error != null) answer.completeExceptionally(CdpException(error.text("message").orEmpty().take(300))) else answer.complete(said["result"] as? JsonObject ?: JsonObject(emptyMap()))
    }

    /** Hears what the browser says by itself. It mustn't wait for anything. Returns how to stop. */
    fun onEvent(listener: (Event) -> Unit): () -> Unit {
        listeners += listener
        return { listeners -= listener }
    }

    suspend fun call(method: String, vararg params: Pair<String, Any?>, session: String? = null, ms: Long = 30_000): JsonObject {
        problem?.let { throw it }
        val id = ids.incrementAndGet()
        val answer = CompletableDeferred<JsonObject>().also { waiting[id] = it }
        // It may have ended in between, and then nobody would answer.
        problem?.let { waiting.remove(id); throw it }
        try {
            line.send(JsonObject(listOfNotNull("id" to JsonPrimitive(id), "method" to JsonPrimitive(method), "params" to json(params.toMap()), session?.let { "sessionId" to JsonPrimitive(it) }).toMap()).toString())
            return withTimeout(ms) { answer.await() }
        } catch (e: TimeoutCancellationException) {
            throw ChatException("The browser didn't answer in time.", e)
        } finally {
            waiting.remove(id)
        }
    }

    fun close() { job.cancel(); line.close() }

    companion object {
        fun json(value: Any?): JsonElement = when (value) {
            null -> JsonNull
            is JsonElement -> value
            is String -> JsonPrimitive(value)
            is Number -> JsonPrimitive(value)
            is Boolean -> JsonPrimitive(value)
            is Map<*, *> -> JsonObject(value.entries.filter { it.value != null }.associate { it.key.toString() to json(it.value) })
            is Iterable<*> -> JsonArray(value.map(::json))
            else -> throw IllegalArgumentException("$value")
        }
    }
}

/** An object inside, or an empty one. */
internal fun JsonObject.inner(name: String): JsonObject = this[name] as? JsonObject ?: JsonObject(emptyMap())
