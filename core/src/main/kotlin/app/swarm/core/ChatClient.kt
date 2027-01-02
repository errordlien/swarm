package app.swarm.core

import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import java.util.concurrent.ConcurrentHashMap
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** The address may be fine for chatting, but it doesn't list its models. */
class NoModelListException : ChatException("Something answered, but it didn't list any models. If the address is right, save it anyway and type a model's name when you pick one.")

/** The provider turned the tools down. When [certain], the model has none at all. */
class NoToolsException(message: String, val certain: Boolean) : ChatException(message)

/** The model can't be shown pictures, or not these. When [certain], it never can. */
class NoPicturesException(message: String, val certain: Boolean) : ChatException(message)

/** The model takes nothing but questions and answers, so what it's told ahead has to go in the first question. */
class NoSystemException(message: String) : ChatException(message)

/** The model doesn't think that hard, or can't be told. */
private class NoEffortException(message: String) : ChatException(message)

/** The chat is more than the model can take. [limit] is how many tokens it can, if that was said. */
class TooLongException(message: String, val limit: Int? = null) : ChatException(message)

/** The model itself fell over, as far as the server says. */
class CrashedException(message: String) : ChatException(message)

sealed interface ChatEvent {
    data class Text(val text: String) : ChatEvent
    data class Reasoning(val text: String, val field: String? = null) : ChatEvent
    /** Tools the model wants used before it goes on. Comes once, just before [Finished]. */
    data class Calls(val calls: List<ToolCall>) : ChatEvent
    /** How much was used, if the provider says. */
    data class Used(val tokens: Long) : ChatEvent
    /** The reply is complete. [reason] is the server's, like `stop` or `length`. */
    data class Finished(val reason: String?) : ChatEvent
}

/** Speaks the OpenAI-compatible API: `GET /models` and streamed `POST /chat/completions`. */
class ChatClient(
    http: OkHttpClient = baseHttp.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        // A home PC can take minutes to load a big model before its first word.
        .readTimeout(10, TimeUnit.MINUTES)
        .build(),
) {
    private val http = http.newBuilder().stayPut().build()

    suspend fun models(provider: Provider, key: String?): List<String> = listed(provider, key).map { it.first }

    /** Whether anything answers at its address. The key stays out of it: away from home, that can be somebody else's machine. */
    suspend fun answers(provider: Provider): Boolean = try {
        withTimeoutOrNull(4_000) { http.fetch(request(provider.baseUrl, null).get().build(), "It") { true } } ?: false
    } catch (_: ChatException) {
        false
    }

    /** Each model, and whether it makes pictures: by what the list says of it, or else by its name. */
    private suspend fun listed(provider: Provider, key: String?): List<Pair<String, Boolean>> {
        val claude = provider.baseUrl.startsWith("https://api.anthropic.com/")
        val google = provider.baseUrl.startsWith("https://generativelanguage.googleapis.com/")
        val request = request("${provider.baseUrl}/models" + if (claude) "?limit=1000" else "", key).get().apply {
            // Anthropic's OpenAI-compatible side covers chat only. Its list of models is its own API's.
            if (claude) {
                header("anthropic-version", "2023-06-01")
                if (!key.isNullOrBlank()) header("x-api-key", key).removeHeader("Authorization")
            }
        }.build()
        val events = exchange<Pair<String, Boolean>>(request, missing = ::NoModelListException) { response, emit ->
            val root = parse(response.source(MAX_ANSWER).readUtf8())
            val data = (root as? JsonObject)?.get("data") as? JsonArray ?: root as? JsonArray ?: throw NoModelListException()
            data.forEach { item -> (item as? JsonObject)?.let { model -> // Google puts that in front in its list, and takes names without it.
                model.text("id")?.let { if (google) it.removePrefix("models/") else it }?.let { emit(it to makesPictures(it, model)) } } }
        }.toList()
        return events.distinctBy { it.first }.sortedBy { it.first.lowercase() }
    }

    /** [withLooks] says some of the pictures are from tools, which it can do without. */
    fun chat(provider: Provider, key: String?, model: String, messages: List<JsonObject>, tools: List<JsonObject> = emptyList(), withLooks: Boolean = false, effort: String = ""): Flow<ChatEvent> {
        if (effort !in EFFORTS || ignoresEffort(provider.baseUrl)) return once(provider, key, model, messages, tools, withLooks, "")
        val asked = listOf(provider.baseUrl, model, effort)
        return flow {
            while (true) {
                val now = efforts[asked] ?: effort
                try {
                    return@flow emitAll(once(provider, key, model, messages, tools, withLooks, now))
                } catch (_: NoEffortException) {
                    // It said no before anything was written. The hardest isn't known everywhere.
                    efforts[asked] = if (now == EFFORTS.last()) EFFORTS[EFFORTS.size - 2] else ""
                }
            }
        }
    }

    /** What a model takes instead of the effort it was asked for. */
    private val efforts = ConcurrentHashMap<List<String>, String>()

    private fun once(provider: Provider, key: String?, model: String, messages: List<JsonObject>, tools: List<JsonObject>, withLooks: Boolean, effort: String): Flow<ChatEvent> {
        val body = buildJsonObject {
            put("model", model)
            put("stream", true)
            put("messages", JsonArray(messages))
            if (tools.isNotEmpty()) put("tools", JsonArray(tools))
            if (effort.isNotEmpty()) if (isOpenRouter(provider)) putJsonObject("reasoning") { put("effort", effort) } else put("reasoning_effort", effort)
        }.toString().toRequestBody("application/json".toMediaType())
        val request = request("${provider.baseUrl}/chat/completions", key)
            .header("Accept", "text/event-stream")
            .post(body).build()
        return exchange(request, withTools = tools.isNotEmpty(), withLooks = withLooks, patient = true, failed = { if (effort.isNotEmpty() && it != null && EFFORT.containsMatchIn(it)) NoEffortException(it) else null }, read = ::readReply)
    }

    /** What a provider has to pick an image model from. Throws a ChatException if it doesn't say. */
    suspend fun pictureModels(provider: Provider, key: String?): PictureModels {
        if (isOpenRouter(provider)) {
            val own = try { openRouterPictures(provider, key) } catch (_: ChatException) { emptyList() }
            if (own.isNotEmpty()) return PictureModels(own)
        }
        val (known, others) = listed(provider, key).partition { it.second }
        return PictureModels(known.map { it.first }, others.map { it.first })
    }

    /** It keeps these in a list of their own. */
    private suspend fun openRouterPictures(provider: Provider, key: String?): List<String> {
        return exchange<String>(request("${provider.baseUrl}/images/models", key).get().build()) { response, emit ->
            ((parse(response.source(MAX_ANSWER).readUtf8()) as? JsonObject)?.get("data") as? JsonArray)?.forEach { item -> (item as? JsonObject)?.text("id")?.let(emit) }
        }.toList().distinct().sortedBy { it.lowercase() }
    }

    private fun isOpenRouter(provider: Provider) = provider.baseUrl.startsWith("https://openrouter.ai/")

    /** Makes a picture, or changes the ones in [from]. */
    suspend fun picture(provider: Provider, key: String?, model: String, prompt: String, shape: Shape?, from: List<Picture>): ByteArray = try {
        askPicture(provider, key, model, prompt, shape, from)
    } catch (e: ShapeException) {
        // Not every model has these sizes, and any shape beats none.
        askPicture(provider, key, model, prompt, null, from)
    }

    private class ShapeException(message: String) : ChatException(message)

    private suspend fun askPicture(provider: Provider, key: String?, model: String, prompt: String, shape: Shape?, from: List<Picture>): ByteArray {
        val json = "application/json".toMediaType()
        val request = when {
            // One address for both, with the pictures inside.
            isOpenRouter(provider) -> request("${provider.baseUrl}/images", key).post(buildJsonObject {
                put("model", model)
                put("prompt", prompt)
                shape?.let { put("aspect_ratio", it.ratio) }
                if (from.isNotEmpty()) put("input_references", JsonArray(from.map { picture ->
                    buildJsonObject { put("type", "image_url"); putJsonObject("image_url") { put("url", "data:${picture.mime};base64,${Base64.getEncoder().encodeToString(picture.bytes)}") } }
                }))
            }.toString().toRequestBody(json))
            from.isEmpty() -> request("${provider.baseUrl}/images/generations", key).post(buildJsonObject {
                put("model", model)
                put("prompt", prompt)
                shape?.let { put("size", it.size) }
            }.toString().toRequestBody(json))
            else -> request("${provider.baseUrl}/images/edits", key).post(MultipartBody.Builder().setType(MultipartBody.FORM).apply {
                addFormDataPart("model", model)
                addFormDataPart("prompt", prompt)
                shape?.let { addFormDataPart("size", it.size) }
                // Servers that take one picture know it as "image", and the rest as a list.
                from.forEach { addFormDataPart(if (from.size == 1) "image" else "image[]", it.name, it.bytes.toRequestBody(it.mime.toMediaTypeOrNull())) }
            }.build())
        }.build()
        val answer = exchange<JsonObject>(request, missing = { ChatException("This provider can't ${if (from.isEmpty()) "make" else "change"} pictures at that address, or doesn't know the model \"$model\".") }, failed = { detail ->
            if (shape != null && detail != null && SHAPE.containsMatchIn(detail)) ShapeException(detail) else null
        }) { response, emit ->
            val root = parse(response.source(MAX_ANSWER).readUtf8()) as? JsonObject ?: throw ChatException("That address answered, but not with a picture.")
            errorMessage(root)?.let { throw ChatException(it) }
            emit((root["data"] as? JsonArray)?.firstOrNull() as? JsonObject ?: throw ChatException("The provider answered without a picture."))
        }.toList().single()
        answer.text("b64_json")?.takeIf { it.isNotEmpty() }?.let { text ->
            return try { Base64.getDecoder().decode(text.substringAfter("base64,")) } catch (e: IllegalArgumentException) { throw ChatException("The picture was damaged on the way.", e) }
        }
        return download(provider, answer.text("url") ?: throw ChatException("The provider answered without a picture."))
    }

    /** Fetches a picture from where the provider put it. The key stays here, and it can't be somewhere on the home network, unless the provider is too. */
    private suspend fun download(provider: Provider, address: String): ByteArray {
        if (address.startsWith("data:")) return try { Base64.getDecoder().decode(address.substringAfter(',')) } catch (e: IllegalArgumentException) { throw ChatException("The picture was damaged on the way.", e) }
        val url = address.toHttpUrlOrNull() ?: throw ChatException("The provider gave an address for the picture that doesn't work.")
        val same = url.host == provider.baseUrl.toHttpUrlOrNull()?.host
        if (!same && (!url.isHttps || FoundPages().apply { add(url) }.contains(url).not())) throw ChatException("The provider put the picture somewhere Swarm won't fetch it from: ${url.host}.")
        val client = if (same) http else http.newBuilder().dns(PublicOnly).build()
        return client.fetch(Request.Builder().url(url).build(), "The provider") { response ->
            if (!response.isSuccessful) throw ChatException("The picture was made, but couldn't be fetched (error ${response.code}).")
            response.source(MAX_ANSWER).readByteArray()
        }
    }

    private fun readReply(response: Response, emit: (ChatEvent) -> Unit) {
        val think = ThinkSplitter(emit)
        val calls = CallCollector()
        val source = response.source(MAX_ANSWER)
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
                finish = readChunk(parse(data) ?: continue, think, calls, emit) ?: finish
            }
        }
        if (!done && finish == null && plain.isNotBlank()) {
            val root = parse(plain.toString()) ?: throw ChatException("That address answered, but not like an AI server.")
            finish = readChunk(root, think, calls, emit) ?: "stop"
        }
        think.end()
        if (!done && finish == null) throw ChatException("The connection dropped before the reply finished.")
        calls.finished().takeIf { it.isNotEmpty() }?.let { emit(ChatEvent.Calls(it)) }
        emit(ChatEvent.Finished(finish))
    }

    /** Handles one chunk and returns its finish reason, if it has one. */
    private fun readChunk(root: JsonElement, think: ThinkSplitter, calls: CallCollector, emit: (ChatEvent) -> Unit): String? {
        val chunk = root as? JsonObject ?: return null
        errorMessage(chunk)?.let { throw trouble(it, chunk) ?: ChatException(it) }
        // Often in a last chunk of its own.
        (chunk["usage"] as? JsonObject)?.text("total_tokens")?.toLongOrNull()?.let { emit(ChatEvent.Used(it)) }
        val choice = (chunk["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return null
        val delta = choice["delta"] as? JsonObject ?: choice["message"] as? JsonObject
        if (delta != null) {
            // Not in OpenAI's own API; servers settled on one of these two names.
            listOf("reasoning_content", "reasoning").firstOrNull { !delta.text(it).isNullOrEmpty() }
                ?.let { emit(ChatEvent.Reasoning(delta.text(it)!!, it)) }
            delta.text("content")?.takeIf { it.isNotEmpty() }?.let(think::add)
            (delta["tool_calls"] as? JsonArray)?.forEach { (it as? JsonObject)?.let(calls::add) }
        }
        return choice.text("finish_reason")
    }

    /** Runs a call off the main thread. Stopping the collector drops the connection straight away. */
    private fun <T : Any> exchange(request: Request, missing: (() -> ChatException)? = null, withTools: Boolean = false, withLooks: Boolean = false, patient: Boolean = false, failed: (String?) -> ChatException? = { null }, read: (Response, (T) -> Unit) -> Unit): Flow<T> = callbackFlow {
        val current = AtomicReference<Call>()
        launch(Dispatchers.IO) {
            try {
                var waits = 0
                while (true) {
                    val call = http.newCall(request).also(current::set)
                    // Stopped just before this one was there to cancel.
                    ensureActive()
                    val pause = call.execute().use { response ->
                        if (missing != null && response.code in setOf(404, 405, 501)) throw missing()
                        // Several threads at once can be too fast for a provider. It says how long to wait, unless it's out of credit.
                        val wait = if (patient && response.code == 429 && waits < MAX_WAITS) response.header("Retry-After")?.trim()?.toIntOrNull()?.takeIf { it in 0..MAX_WAIT_SECONDS } else null
                        if (wait == null) {
                            if (!response.isSuccessful) throw failure(response, withTools, withLooks, failed)
                            read(response) { trySendBlocking(it) }
                        }
                        wait
                    } ?: break
                    waits++
                    // Not all at the same moment again.
                    delay(pause * 1000L + Random.nextLong(500))
                }
                close()
            } catch (e: Exception) {
                close(explain(e, "The provider"))
            }
        }
        awaitClose { current.get()?.cancel() }
    }

    private fun failure(response: Response, withTools: Boolean, withLooks: Boolean, own: (String?) -> ChatException?): ChatException {
        val root = runCatching { parse(response.peekBody(MAX_ERROR_BYTES).string()) as? JsonObject }.getOrNull()
        val detail = root?.let(::errorMessage)
        if (response.code in setOf(400, 422)) own(detail)?.let { return it }
        if (response.code in setOf(400, 404, 422, 500, 501) && detail != null && NO_SYSTEM.containsMatchIn(detail)) throw NoSystemException(detail)
        if (withLooks && (response.code == 413 || (response.code in setOf(400, 404, 415, 422, 500, 501) && detail != null && PICTURES.containsMatchIn(detail)))) {
            throw NoPicturesException(detail.orEmpty(), certain = response.code != 413 && detail != null && NO_PICTURES.containsMatchIn(detail) && !THESE_PICTURES.containsMatchIn(detail))
        }
        if (response.code in setOf(400, 413, 422, 500, 502, 503)) detail?.let { trouble(it, root, "The model stopped working. The server said: ${it.take(500)}") }?.let { return it }
        // Ollama and others say no to the whole request when a model has no tools.
        if (withTools && response.code in setOf(400, 404, 422, 500, 501) && detail != null && TOOLS.containsMatchIn(detail)) {
            throw NoToolsException(detail, certain = NO_TOOLS.containsMatchIn(detail))
        }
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

    /** What a shorter chat may help with. */
    private fun trouble(detail: String, root: JsonObject, said: String = detail): ChatException? = when {
        TOO_LONG.containsMatchIn(detail) -> TooLongException(
            "The chat is too long for this model. It said: ${detail.take(500)}",
            (root["error"] as? JsonObject)?.text("n_ctx")?.toIntOrNull() ?: LIMITS.firstNotNullOfOrNull { it.find(detail) }?.groupValues?.get(1)?.replace(",", "")?.toIntOrNull(),
        )
        CRASHED.containsMatchIn(detail) -> CrashedException(said)
        else -> null
    }

    private companion object {
        // llama.cpp's, LM Studio's, vLLM's, OpenAI's and Anthropic's ways of saying it.
        val TOO_LONG = Regex("context[ _-]?(length|window|size|limit|overflow)|prompt is too long|too many (input |prompt )?tokens|(input|prompt) (is |was )?too long|tokens to keep from|maximum (number of )?(input |prompt )?tokens", RegexOption.IGNORE_CASE)
        val LIMITS = listOf(
            Regex("context (?:length|window|size|limit)[^0-9]{0,40}?([0-9][0-9,]{2,})", RegexOption.IGNORE_CASE),
            Regex("([0-9][0-9,]{2,}) (?:tokens? )?maximum", RegexOption.IGNORE_CASE),
        )
        // Ollama's runner and LM Studio's model go away by themselves, often for want of memory.
        val CRASHED = Regex("crashed|unexpectedly stopped|runner (process )?(has )?(terminated|stopped|exited)|out of memory|outofmemory|failed to allocate|unable to allocate|requires more system memory|compute error|\\bEOF\\b|forcibly closed", RegexOption.IGNORE_CASE)
        const val MAX_ERROR_BYTES = 64L * 1024
        /** How often, and how long, to wait for a provider that wants things slower. */
        const val MAX_WAITS = 4
        const val MAX_WAIT_SECONDS = 60
        const val MAX_ANSWER = 64L * 1024 * 1024
        val SHAPE = Regex("\\bsize\\b|aspect.?ratio|resolution|dimension", RegexOption.IGNORE_CASE)
        val EFFORT = Regex("reasoning|effort|think", RegexOption.IGNORE_CASE)
        val TOOLS = Regex("tool|function|--jinja", RegexOption.IGNORE_CASE)
        val NO_TOOLS = Regex("(not|n't) (currently )?(support|allow|have|enable)[a-z]* (for )?(the )?(use of )?(tool|function)|no endpoints found that support tool|tool[a-z_ ]* (is|are) not (supported|enabled)|enable-auto-tool-choice", RegexOption.IGNORE_CASE)
        val PICTURES = Regex("image|vision|multi-?modal|mmproj|picture|content.{0,40}(must be|expected|should be) a? ?(valid )?string", RegexOption.IGNORE_CASE)
        val NO_PICTURES = Regex(
            "(not|n't|no endpoints found that) (currently )?(support|allow|accept|have|enable)[a-z]* .{0,30}(image|vision|multi-?modal)|only (support|allow|accept)[a-z]* text" +
                "|(image|vision|multi-?modal)[a-z_` ]* (is |are )?(not (supported|enabled|allowed)|only supported by)|not a (vision|multi-?modal)|mmproj|unknown variant .?image_url|must be a? ?(valid )?string",
            RegexOption.IGNORE_CASE,
        )
        /** It's about these pictures, and others may do. */
        val THESE_PICTURES = Regex("too (many|large|big|much)|at most|exceed|maximum|limit|larger|bigger|up to|of type|media type|format", RegexOption.IGNORE_CASE)
        // Gemma's, OpenAI's early reasoning models' and Mistral's older templates' ways of saying it.
        val NO_SYSTEM = Regex("system (role|message|prompt|instruction)s? (is |are )?(not|n't) (currently )?(supported|allowed|enabled)|(not|n't) support[a-z]* .{0,40}['\"]?system['\"]?( role| message| prompt|['\"])|only user and assistant roles", RegexOption.IGNORE_CASE)
        val SSE_FIELD = Regex("^(event|id|retry):")
    }
}

private fun errorMessage(root: JsonObject): String? = when (val error = root["error"]) {
    is JsonObject -> error.text("message") ?: error.toString()
    is JsonPrimitive -> error.contentOrNull
    else -> null
}

/** Puts tool calls together from the pieces they arrive in. */
internal class CallCollector {
    private class Parts(var id: String?) {
        var name = ""
        val arguments = StringBuilder()
        var extra: JsonObject? = null
    }
    private val calls = mutableListOf<Pair<Int?, Parts>>()

    fun add(delta: JsonObject) {
        val index = delta.text("index")?.toIntOrNull()
        val id = delta.text("id")?.ifEmpty { null }
        // Some servers leave out the index, or number every call 0. A new id always means a new call.
        val name = (delta["function"] as? JsonObject)?.text("name")
        val known = if (index == null && id == null && !name.isNullOrEmpty()) null else calls.lastOrNull { (i, parts) -> if (index != null) i == index && (id == null || parts.id == null || id == parts.id) else id == null || id == parts.id }?.second
        val parts = known ?: Parts(id).also { calls += index to it }
        if (parts.id == null) parts.id = id
        (delta["extra_content"] as? JsonObject)?.let { parts.extra = it }
        val function = delta["function"] as? JsonObject ?: return
        if (parts.name.isEmpty()) parts.name = function.text("name").orEmpty()
        when (val arguments = function["arguments"]) {
            is JsonPrimitive -> parts.arguments.append(arguments.contentOrNull.orEmpty())
            is JsonObject -> parts.arguments.append(arguments.toString())
            else -> Unit
        }
    }

    fun finished(): List<ToolCall> = calls.map { it.second }.filter { it.name.isNotEmpty() }
        .map { ToolCall(it.id ?: newId().replace("-", "").take(9), it.name, arguments = it.arguments.toString().ifBlank { "{}" }, extra = it.extra) }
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
