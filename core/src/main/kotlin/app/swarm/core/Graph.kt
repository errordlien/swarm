package app.swarm.core

import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** Talks to Microsoft Graph with one person's sign-in. */
internal class Graph(http: OkHttpClient, val base: HttpUrl) {
    private val http = http.newBuilder().stayPut().build()
    // Graph hands files over from another address, which must be looked at before going there.
    private val still = http.newBuilder().followRedirects(false).followSslRedirects(false).build()

    fun url(vararg path: String, more: HttpUrl.Builder.() -> Unit = {}): HttpUrl = base.newBuilder().apply { path.forEach(::addPathSegment) }.apply(more).build()

    /** Ids go in the address, so they mustn't be able to change where it points. */
    fun id(text: String): String = text.takeIf { ID.matches(it) || (NAMED.matches(it) && ".." !in it && it != ".") } ?: throw ChatException("That isn't an id from one of these tools.")

    suspend fun get(access: String?, url: HttpUrl, prefer: String? = null): JsonObject = ask(access, url, "GET", null, prefer = prefer) ?: throw odd()

    /** What came back, or null if that was nothing. Never tried twice, as it may have been done the first time. */
    suspend fun send(access: String?, url: HttpUrl, body: JsonObject? = null, method: String = "POST", match: String? = null): JsonObject? =
        ask(access, url, method, if (method == "DELETE") null else (body ?: JsonObject(emptyMap())).toString().toRequestBody(JSON), match)

    suspend fun put(access: String?, url: HttpUrl, bytes: ByteArray, mime: String, match: String? = null): JsonObject =
        ask(access, url, "PUT", bytes.toRequestBody(runCatching { mime.toMediaType() }.getOrDefault(BYTES)), match) ?: throw odd()

    private suspend fun ask(access: String?, url: HttpUrl, method: String, body: RequestBody?, match: String? = null, prefer: String? = null): JsonObject? {
        if (access.isNullOrBlank()) throw SignInNeeded(null)
        val ask = request(url.toString(), access).header("Accept", "application/json").method(method, body)
        if (prefer != null) ask.header("Prefer", prefer)
        if (match != null) ask.header("If-Match", match)
        return http.fetch(ask.build(), WHO) {
            if (!it.isSuccessful) throw refused(it)
            val text = it.source(MAX_ANSWER).readUtf8()
            if (text.isBlank()) null else parse(text) as? JsonObject ?: throw odd()
        }
    }

    /** A file, wherever Graph sends us for it. */
    suspend fun file(access: String?, from: HttpUrl): ByteArray {
        if (access.isNullOrBlank()) throw SignInNeeded(null)
        // The other address needs no sign-in, and mustn't be given it.
        fun take(it: Response): Any = it.header("Location")?.takeIf { _ -> it.code in 300..399 }?.let { to -> it.request.url.resolve(to) } ?: run {
            if (!it.isSuccessful) throw refused(it)
            it.source(MAX_FILE).readByteArray()
        }
        val first = still.fetch(request(from.toString(), access).build(), WHO, ::take)
        val bytes = if (first !is HttpUrl) first else still.fetch(Request.Builder().url(safe(first)).build(), WHO, ::take)
        return bytes as? ByteArray ?: throw ChatException("Microsoft kept passing the file on, so Swarm stopped.")
    }

    /** Hands a big file over a piece at a time, at the address Graph gave for it. */
    suspend fun upload(to: String?, bytes: ByteArray) {
        // It has its own pass in it, so it isn't given the sign-in either.
        val url = safe(to?.toHttpUrlOrNull() ?: throw odd())
        for (from in bytes.indices step PIECE) {
            val end = minOf(from + PIECE, bytes.size)
            val ask = Request.Builder().url(url).header("Content-Range", "bytes $from-${end - 1}/${bytes.size}").put(bytes.copyOfRange(from, end).toRequestBody(BYTES))
            still.fetch(ask.build(), WHO) { if (!it.isSuccessful) throw refused(it) }
        }
    }

    private fun safe(url: HttpUrl) = url.also {
        if ((!it.isHttps && !isLocalHost(base.host)) || (isLocalHost(it.host) && !isLocalHost(base.host))) throw ChatException("Microsoft wanted the file sent over an address that isn't safe, so Swarm stopped.")
    }

    private fun odd() = ChatException("Microsoft's answer didn't make sense.")

    class Refused(val code: Int, message: String) : ChatException(message)

    private fun refused(response: Response): ChatException {
        if (response.code == 401) return SignInNeeded(null)
        val error = (parse(response.source(MAX_ANSWER).readUtf8()) as? JsonObject)?.obj("error")
        val said = error?.text("message")?.take(300)?.let { " It said: ${visible(it)}" }.orEmpty()
        return Refused(response.code, when (response.code) {
            403 -> "Microsoft refused access. The account may not have this service, or a workplace admin may need to allow it.$said"
            404 -> "Microsoft couldn't find that.$said"
            409 -> "There's already something there with that name.$said"
            412 -> "It has changed since it was looked at, so nothing was done. Look at it again first."
            429, 503 -> "Microsoft is asking Swarm to slow down. Try again in ${response.header("Retry-After")?.toIntOrNull()?.let { "$it seconds" } ?: "a minute"}."
            507 -> "There's no room left in that OneDrive."
            else -> "Microsoft answered with error ${response.code}.$said"
        })
    }

    companion object {
        const val WHO = "Microsoft"
        const val MAX_FILE = 20L * 1024 * 1024
        private const val MAX_ANSWER = 16L * 1024 * 1024
        /** What both Outlook and OneDrive take at once: under 4 MB, and a multiple of 320 KB. */
        private const val PIECE = 10 * 320 * 1024
        private val JSON = "application/json".toMediaType()
        private val BYTES = "application/octet-stream".toMediaType()
        /** Also those of chats, like 19:abc@thread.v2, and of sites, like x.sharepoint.com,1-2,3-4. */
        private val NAMED = Regex("[A-Za-z0-9:_@.,=-]{1,1024}")
        private val ID = Regex("[A-Za-z0-9!_=+/-]{1,1024}")
    }
}

internal fun sizeOf(bytes: Long): String = if (bytes < 1024) "$bytes bytes" else if (bytes < 1024 * 1024) "${bytes / 1024} KB" else "${bytes / 1024 / 1024} MB"
