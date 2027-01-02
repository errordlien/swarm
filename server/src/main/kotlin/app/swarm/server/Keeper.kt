package app.swarm.server

import app.swarm.core.ChatException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Keeps updates and restarts from locking anyone out. Honeycomb holds on to
 * what opens each person's assistant: in memory, which is enough while the
 * machine stays on, and on its disk behind the machine's own TPM, which is for
 * when it was off. What it holds opens nothing without the files here, and isn't
 * any use on another machine.
 */
class Keeper(private val config: Config, private val people: () -> Collection<Resident>, private val release: (Resident) -> Unit) {
    private val http = OkHttpClient.Builder().followRedirects(false).callTimeout(60, TimeUnit.SECONDS).build()
    private val turn = Mutex()
    /** Which run of Honeycomb was last told everything. */
    private var told: String? = null
    /** Whether Honeycomb's machine has a TPM that works. Null until it has said. */
    @Volatile var tpm: Boolean? = null
        private set

    private suspend fun ask(body: JsonObject? = null): JsonObject? = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(config.keeper ?: return@withContext null).header("Authorization", "Bearer ${config.adminToken}")
        if (body != null) request.put(body.toString().toRequestBody("application/json".toMediaType()))
        http.newCall(request.build()).execute().use { response ->
            // One from before it could do this.
            if (response.code == 404) return@withContext null
            if (!response.isSuccessful) throw IOException("Honeycomb answered ${response.code}.")
            parseObject(response.peekBody(4L * 1024 * 1024).string())
        }
    }

    /** Opens whoever it can, and has Honeycomb hold what it should. */
    suspend fun look() = turn.withLock {
        if (config.keeper == null) return@withLock
        val has = ask() ?: return@withLock
        // It may still be waiting for the TPM.
        if (has.flag("ready") != true) return@withLock
        tpm = has.flag("tpm")
        val keys = has.child("keys").orEmpty().mapValues { (it.value as? JsonPrimitive)?.contentOrNull.orEmpty() }
        val wanted = HashMap<String, String>()
        people().forEach { one ->
            val name = sha256(one.userId)
            val key = keys[name]
            if (one.open.value == null && !one.changing && key != null && one.unlock(Resident.KEEPER, key)) {
                log("${one.userId}'s assistant opened by itself.")
                release(one)
            }
            // While it's locked, what's there may still be right: the files could be back tomorrow.
            val now = if (one.open.value == null) key else try { one.hold() } catch (e: ChatException) { key }
            if (now != null) wanted[name] = now
        }
        val run = has.text("run")
        if (wanted != keys || run != told) ask(buildJsonObject { put("keys", JsonObject(wanted.mapValues { JsonPrimitive(it.value) })) })
        told = run
    }

    suspend fun run() {
        var failed = false
        while (true) {
            try { look(); failed = false } catch (e: IOException) { if (!failed) log("Honeycomb can't be asked about keys now: ${e.message}"); failed = true }
            delay(if (people().any { it.open.value == null }) 3_000 else 10_000)
        }
    }
}
