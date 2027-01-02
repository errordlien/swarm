package app.swarm.core

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * How many tokens a model can take at once, its answer included. Servers at
 * home are asked, as what they give a model depends on how it was loaded, and
 * many cut a chat that's too long without a word, or fall over. Providers in
 * the cloud say so clearly, and what they said is remembered.
 */
internal class Rooms(
    http: OkHttpClient = baseHttp.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        // Loading a big model takes minutes.
        .readTimeout(10, TimeUnit.MINUTES)
        .build(),
    /** Whether to ask servers at home. Without that it goes by [HOME]. */
    private val asks: Boolean = true,
) {
    private val http = http.newBuilder().stayPut().build()
    /** What turned out to be too much, and what the server had said then. Forgotten when Swarm closes. */
    private val learned = ConcurrentHashMap<Pair<String, String>, Learned>()
    private class Learned(val said: Int?, val limit: Int)
    private val said = ConcurrentHashMap<Pair<String, String>, Int>()

    /** Null when nobody has said, and it may be plenty. */
    suspend fun of(provider: Provider, key: String?, model: String, far: FarModel? = null): Int? {
        val place = provider.baseUrl to model
        val now = if (far != null) far.room() else if (provider.home && asks) ask(provider, key, model) else null
        if (now == null) said -= place else said[place] = now
        // The person may have given it more room since.
        val limit = learned[place]?.takeIf { it.said == now }?.limit
        return listOfNotNull(now ?: HOME.takeIf { provider.home }, limit).minOrNull()
    }

    fun learn(provider: Provider, model: String, limit: Int) {
        val place = provider.baseUrl to model
        learned[place] = Learned(said[place], limit)
    }

    private suspend fun ask(provider: Provider, key: String?, model: String): Int? {
        repeat(2) { go ->
            var asleep = false
            for (way in WAYS) {
                val url = way.url(provider.baseUrl, model) ?: continue
                when (val answer = look(url, key)?.let { way.read(it, model) }) {
                    null -> Unit
                    ASLEEP -> asleep = true
                    else -> return answer
                }
            }
            if (!asleep || go > 0) return null
            wake(provider, key, model)
        }
        return null
    }

    private suspend fun look(url: String, key: String?): JsonObject? = quietly {
        withTimeoutOrNull(4_000) {
            http.fetch(request(url, key).get().build(), "It") { if (it.isSuccessful) parse(it.source(MAX_LIST).readUtf8()) as? JsonObject else null }
        }
    }

    /** Has the server load the model the way a chat would, which settles its room. */
    private suspend fun wake(provider: Provider, key: String?, model: String) {
        val body = buildJsonObject {
            put("model", model)
            put("messages", JsonArray(listOf(buildJsonObject { put("role", "user"); put("content", "Hi") })))
            put("max_tokens", 1)
        }.toString().toRequestBody("application/json".toMediaType())
        quietly { http.fetch(request("${provider.baseUrl}/chat/completions", key).post(body).build(), "It") { it.source(MAX_LIST).readUtf8() } }
    }

    private suspend fun <T> quietly(what: suspend () -> T): T? = try {
        what()
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }

    /** One kind of server's way of saying it: [read] gives the room, [ASLEEP] if the model isn't loaded, or null if that isn't in the answer. */
    private class Way(val url: (String, String) -> String?, val read: (JsonObject, String) -> Int?)

    internal companion object {
        /** For a server at home that doesn't say. */
        const val HOME = 32_000
        private const val ASLEEP = -1
        private const val MAX_LIST = 16L * 1024 * 1024

        private fun JsonElement?.room(): Int? = (this as? JsonPrimitive)?.content?.toDoubleOrNull()?.toInt()?.takeIf { it > 0 }
        private fun JsonElement?.list(): List<JsonObject>? = (this as? JsonArray)?.filterIsInstance<JsonObject>()
        private fun JsonObject.inside(name: String) = get(name) as? JsonObject
        private fun beside(path: String) = { base: String, _: String -> if (base.endsWith("/v1")) base.removeSuffix("/v1") + path else null }

        private val WAYS = listOf(
            // Ollama. What runs in its cloud has all the room there is, and isn't listed here.
            Way(beside("/api/ps")) { it, model ->
                fun whole(name: String?) = name?.let { n -> if (':' in n.substringAfterLast('/')) n else "$n:latest" }
                it["models"].list()?.let { all ->
                    if (model.endsWith("cloud")) Int.MAX_VALUE
                    else all.firstOrNull { m -> whole(m.text("model") ?: m.text("name")) == whole(model) }.let { m -> if (m == null) ASLEEP else m["context_length"].room() }
                }
            },
            // LM Studio, now and before.
            Way(beside("/api/v1/models")) { it, model ->
                it["models"].list()?.firstNotNullOfOrNull { m ->
                    val loaded = m["loaded_instances"].list() ?: return@firstNotNullOfOrNull null
                    val mine = loaded.firstOrNull { l -> l.text("id") == model } ?: loaded.firstOrNull().takeIf { m.text("key") == model }
                    mine?.inside("config")?.get("context_length").room() ?: ASLEEP.takeIf { m.text("key") == model && loaded.isEmpty() }
                }
            },
            Way(beside("/api/v0/models")) { it, model ->
                it["data"].list()?.firstOrNull { m -> m.text("id") == model }?.let { m -> m["loaded_context_length"].room() ?: ASLEEP.takeIf { m.text("state") == "not-loaded" } }
            },
            // llama.cpp, where the model only matters to one that serves several.
            Way({ base, model -> beside("/props")(base, model)?.toHttpUrlOrNull()?.newBuilder()?.addQueryParameter("model", model)?.build()?.toString() }) { it, _ ->
                it.inside("default_generation_settings")?.get("n_ctx").room()
            },
            // vLLM and others.
            Way({ base, _ -> "$base/models" }) { it, model ->
                it["data"].list()?.firstOrNull { m -> m.text("id") == model }?.let { m -> m["max_model_len"].room() ?: m.inside("meta")?.get("n_ctx").room() ?: m["context_length"].room() }
            },
        )
    }
}

/** Roughly how many tokens a text takes. Rather too many than too few: code and figures take more than prose, and other scripts more again. */
internal fun tokensIn(text: String): Int {
    val plain = text.count { it.code < 128 }
    return plain / 3 + (text.length - plain)
}

private const val PICTURE_TOKENS = 1_500

internal fun tokensIn(messages: List<JsonObject>): Int = messages.sumOf { message ->
    val content = message["content"]
    4 + if (content is JsonArray) content.sumOf { part -> (part as? JsonObject)?.text("text")?.let(::tokensIn) ?: PICTURE_TOKENS } else tokensIn(message.toString())
}

/** [text] with its middle left out, if it takes more than [most] tokens. */
internal fun fitting(text: String, most: Int): String {
    var some = text
    var length = text.length
    while (tokensIn(some) > most && length > 60) {
        length = (length.toLong() * most / tokensIn(some) * 9 / 10).toInt()
        some = shorten(text, maxOf(length, 20))
    }
    return some
}
