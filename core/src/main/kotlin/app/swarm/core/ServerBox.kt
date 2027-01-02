package app.swarm.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.util.concurrent.TimeUnit

/** A chat's workspace on the person's Honeycomb, which goes by [session] there. */
internal class ServerBox(http: OkHttpClient, private val helper: suspend () -> Helper?, private val session: String) : WorkBox {
    /** While something runs it says so every ten seconds. */
    private val http = http.newBuilder().readTimeout(90, TimeUnit.SECONDS).writeTimeout(90, TimeUnit.SECONDS).build()

    private suspend fun <T> ask(path: String, change: HttpUrl.Builder.() -> Unit = {}, how: Request.Builder.() -> Unit, read: (Response) -> T): T {
        val helper = helper() ?: throw ChatException("Sign in with Matrix in Settings first, so Swarm can reach your Honeycomb.")
        val request = Request.Builder().url("${helper.address}/workspace/$session$path".toHttpUrl().newBuilder().apply(change).build()).apply(how)
        helper.sign(request)
        return http.fetch(request.build(), WHO) { response ->
            if (!response.isSuccessful) throw problem(parse(response.source(10_000).readUtf8()) as? JsonObject, response.code)
            read(response)
        }
    }

    private fun problem(said: JsonObject?, code: Int? = null): ChatException = when {
        said?.text("errcode") == "M_NOT_FOUND" -> WorkspaceGoneException()
        said?.text("error") != null -> ChatException("Your Honeycomb said: ${visible(said.text("error")!!).take(300)}")
        else -> ChatException("Your Honeycomb didn't manage that" + if (code == null) "." else " (error $code).")
    }

    override suspend fun open(): Boolean = ask("", how = { post(ByteArray(0).toRequestBody()) }) { (parse(it.source(10_000).readUtf8()) as? JsonObject)?.text("fresh") == "true" }

    override suspend fun put(path: String, bytes: ByteArray) = ask("/file", { addQueryParameter("path", path) }, { put(bytes.toRequestBody("application/octet-stream".toMediaType())) }) { }

    override suspend fun get(path: String): ByteArray = ask("/file", { addQueryParameter("path", path) }, { get() }) { it.source(MAX_GET).readByteArray() }

    override suspend fun run(command: String, at: String, env: Map<String, String>, seconds: Int?, sites: List<String>, said: (String) -> Unit): WorkEnded {
        val body = JsonObject(mapOf(
            "command" to JsonPrimitive(command), "folder" to JsonPrimitive(at), "env" to JsonObject(env.mapValues { JsonPrimitive(it.value) }),
            "seconds" to JsonPrimitive(seconds ?: 0), "sites" to JsonArray(sites.map(::JsonPrimitive)),
        )).toString()
        return ask("/run", how = { post(body.toRequestBody("application/json".toMediaType())) }) { response ->
            val lines = response.source(Long.MAX_VALUE)
            while (true) {
                val line = lines.readUtf8Line() ?: throw WorkspaceGoneException()
                if (line.isEmpty()) continue
                val news = parse(line) as? JsonObject ?: throw ChatException("Your Honeycomb gave an odd answer.")
                if (news.text("errcode") != null) throw problem(news)
                news.text("text")?.let(said)
                news.text("exit")?.toIntOrNull()?.let { exit -> return@ask WorkEnded(exit, news.text("late") == "true", news.text("folder").orEmpty(), news.list("refused").mapNotNull { (it as? JsonPrimitive)?.content }) }
            }
            @Suppress("UNREACHABLE_CODE") throw WorkspaceGoneException()
        }
    }

    override suspend fun stop() = ask("", how = { delete() }) { }

    private companion object {
        const val WHO = "Your Honeycomb"
        const val MAX_GET = 40L * 1024 * 1024
    }
}
