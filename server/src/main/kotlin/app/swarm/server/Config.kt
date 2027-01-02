package app.swarm.server

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.time.ZoneId

/** Where things are and who may ask, all from the environment. Honeycomb fills it in. */
class Config(
    val data: File,
    val port: Int,
    /** The part of a Matrix ID after the colon. */
    val serverName: String,
    /** Where browsers and apps reach the homeserver, and this server's page beneath it. */
    val publicUrl: HttpUrl,
    val synapse: HttpUrl,
    /** Matrix Authentication Service, if people sign in there. */
    val mas: HttpUrl?,
    val honeycomb: HttpUrl?,
    /** What this server shows Synapse, and Synapse shows it. */
    val asToken: String,
    val hsToken: String,
    /** What Honeycomb shows this server. */
    val adminToken: String,
    /** Everything saved is encrypted with keys made from this. */
    val key: String,
    /** The assistant's name in Matrix, before the colon. */
    val bot: String,
    /** Whether assistants may reach other machines on the home network. */
    val homeNetwork: Boolean,
    val zone: ZoneId,
    /** What passes pushes on to Google, straight there rather than by the public address. */
    val push: HttpUrl? = null,
) {
    /** Where Honeycomb holds on to what opens people's assistants. Its reverse proxy doesn't let anyone else get there. */
    val keeper: HttpUrl? get() = honeycomb?.newBuilder()?.encodedPath("/api/swarm/keys")?.build()
    /** Where pushes for phones go. Nectar's go the same way. */
    val gateway: String get() = publicUrl.newBuilder().encodedPath(PUSH_PATH).build().toString()
    val botId get() = "@$bot:$serverName"
    /** The page's address, ending in a slash. */
    val page: String get() = publicUrl.newBuilder().encodedPath("$PATH/").build().toString()

    companion object {
        const val PATH = "/_honeycomb/swarm"
        const val PUSH_PATH = "/_matrix/push/v1/notify"

        fun read(env: Map<String, String>): Config {
            fun need(name: String) = env[name]?.trim()?.ifEmpty { null } ?: error("$name isn't set.")
            fun secret(name: String) = need(name).also { check(it.length >= 32) { "$name is too short. Use at least 32 random characters." } }
            fun url(name: String, text: String) = text.toHttpUrlOrNull() ?: error("$name isn't a web address.")
            val zone = env["TZ"]?.trim()?.ifEmpty { null }
            return Config(
                data = File(env["SWARM_DATA"] ?: "/data"),
                port = env["SWARM_PORT"]?.toIntOrNull() ?: 8095,
                serverName = need("SWARM_SERVER_NAME"),
                publicUrl = url("SWARM_PUBLIC_URL", need("SWARM_PUBLIC_URL")),
                synapse = url("SWARM_SYNAPSE_URL", need("SWARM_SYNAPSE_URL")),
                mas = env["SWARM_MAS_URL"]?.ifBlank { null }?.let { url("SWARM_MAS_URL", it) },
                honeycomb = env["SWARM_HONEYCOMB_URL"]?.ifBlank { null }?.let { url("SWARM_HONEYCOMB_URL", it) },
                asToken = secret("SWARM_AS_TOKEN"),
                hsToken = secret("SWARM_HS_TOKEN"),
                adminToken = secret("SWARM_ADMIN_TOKEN"),
                key = secret("SWARM_KEY"),
                bot = (env["SWARM_BOT"] ?: "swarm").also { check(Regex("[a-z0-9._=/-]{1,100}").matches(it)) { "SWARM_BOT can only have small letters, digits and . _ = - /" } },
                homeNetwork = env["SWARM_HOME_NETWORK"] == "1",
                zone = zone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneId.of("UTC"),
                push = env["SWARM_PUSH_URL"]?.ifBlank { null }?.let { url("SWARM_PUSH_URL", it) },
            )
        }
    }
}
