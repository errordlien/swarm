package app.swarm.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** What the person, or a [Screen], asks of a tool server themselves, rather than a model in a reply. */
@Serializable
data class ServiceAsk(
    /** The id of the [ToolServer]. */
    val server: String,
    /** One of [METHODS]. */
    val method: String,
    val params: JsonObject = JsonObject(emptyMap()),
    /** The person has said yes to this. */
    val agreed: Boolean = false,
) {
    internal companion object {
        const val CALL = "tools/call"
        const val READ = "resources/read"
        const val FILES = "resources/list"
        const val PROMPT = "prompts/get"
        const val PROMPTS = "prompts/list"
        val METHODS = setOf(CALL, READ, FILES, PROMPT, PROMPTS)
    }
}

/** What came of a [ServiceAsk]: its [result], or the name of a tool that the person has to [agree] to first. */
@Serializable
data class ServiceSaid(val result: JsonObject? = null, val agree: String? = null)

/** Something a service has ready for the person to put in their message. */
@Serializable
data class ServiceOffer(
    val server: String, val from: String, val kind: Kind,
    /** What the server knows it by: a name, or an address of its own. */
    val name: String,
    val title: String, val about: String,
    /** What has to be filled in first. */
    val fields: List<FormField> = emptyList(),
) {
    enum class Kind { PROMPT, FILE }

    internal companion object {
        private const val MOST = 500

        fun prompts(server: ToolServer, listed: JsonObject): List<ServiceOffer> = listed.all("prompts").mapNotNull { p ->
            val name = p.text("name") ?: return@mapNotNull null
            val fields = p.all("arguments").mapNotNull { a ->
                FormField(a.text("name") ?: return@mapNotNull null, visible(a.text("title") ?: a.text("name")!!).take(100), visible(a.text("description").orEmpty()).take(500), FieldKind.TEXT, needed = a.text("required") == "true")
            }
            ServiceOffer(server.id, server.name, Kind.PROMPT, name, visible(p.text("title") ?: name).take(100), visible(p.text("description").orEmpty()).take(300), fields.take(40))
        }.take(MOST)

        fun files(server: ToolServer, listed: JsonObject): List<ServiceOffer> = listed.all("resources").mapNotNull { r ->
            val uri = r.text("uri") ?: return@mapNotNull null
            // Those are for showing what a tool did.
            if (uri.startsWith("ui://")) return@mapNotNull null
            ServiceOffer(server.id, server.name, Kind.FILE, uri, visible(r.text("title") ?: r.text("name") ?: uri).take(100), visible(r.text("description") ?: uri).take(300))
        }.take(MOST)

        /** The words of a prompt, as the person could have typed them. */
        fun words(got: JsonObject): String = got.all("messages").mapNotNull { m ->
            val content = m.obj("content") ?: return@mapNotNull null
            val text = content.text("text") ?: content.obj("resource")?.text("text") ?: return@mapNotNull null
            if (m.text("role") == "assistant") "You said: $text" else text
        }.joinToString("\n\n").trim().take(200_000)

        fun asked(offer: ServiceOffer, filled: Map<String, List<String>>): ServiceAsk = when (offer.kind) {
            Kind.FILE -> ServiceAsk(offer.server, ServiceAsk.READ, buildJsonObject { put("uri", offer.name) })
            Kind.PROMPT -> ServiceAsk(offer.server, ServiceAsk.PROMPT, buildJsonObject {
                put("name", offer.name)
                put("arguments", JsonObject(Form(offer.from, "", offer.fields).content(filled).mapValues { JsonPrimitive((it.value as JsonPrimitive).content) }))
            })
        }
    }
}
