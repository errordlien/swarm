package app.swarm.core

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.time.LocalDate
import java.time.OffsetDateTime
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Something a tool server wants from the person while one of its tools runs: answers, or a visit to a page. */
@Serializable
data class Form(
    /** Which server asks, as the person named it. */
    val from: String,
    val message: String,
    val fields: List<FormField> = emptyList(),
    /** A page to go to instead. What's done there stays between the person and that page. */
    val url: String? = null,
) {
    /** What's filled in to begin with. */
    val start: Map<String, List<String>> get() = fields.filter { it.start.isNotEmpty() }.associate { it.name to it.start }

    /** Throws a [ChatException] that says what's wrong, if something is. For the screens, which don't know JSON. */
    fun check(filled: Map<String, List<String>>) { content(filled) }

    /** [filled] as the server wants it, or a [ChatException] saying what's wrong with it. */
    fun content(filled: Map<String, List<String>>): JsonObject = JsonObject(buildMap {
        fields.forEach { field -> field.read(filled[field.name].orEmpty())?.let { put(field.name, it) } }
    })

    companion object {
        private const val MOST_FIELDS = 40
        private const val MOST_OPTIONS = 300

        /** What [params] of an elicitation ask for, or null if it's something Swarm can't show. */
        internal fun read(from: String, params: JsonObject): Form? {
            val message = visible(params.text("message").orEmpty()).take(4_000)
            val name = visible(from).take(100)
            if (params.text("mode") == "url") {
                val url = params.text("url")?.toHttpUrlOrNull()?.takeIf { it.isHttps || isThisDevice(it.toString()) } ?: return null
                // The address as it's really opened, so one that only looks right shows.
                return Form(name, message, url = url.toString().takeIf { it.length <= 4_000 } ?: return null)
            }
            val schema = params.obj("requestedSchema") ?: return null
            val needed = schema.list("required").mapNotNull { (it as? JsonPrimitive)?.content }.toSet()
            val fields = schema.obj("properties").orEmpty().map { (key, value) -> field(key, value as? JsonObject ?: return null, key in needed) ?: return null }
            return Form(name, message, fields).takeIf { fields.size <= MOST_FIELDS }
        }

        private fun field(name: String, of: JsonObject, needed: Boolean): FormField? {
            val many = of.text("type") == "array"
            val from = if (many) of.obj("items") ?: return null else of
            val options = when {
                "enum" in from -> from.list("enum").zip(from.list("enumNames").ifEmpty { from.list("enum") }) { value, title -> option((value as? JsonPrimitive)?.content, (title as? JsonPrimitive)?.content) }
                "oneOf" in from || "anyOf" in from -> from.all(if ("oneOf" in from) "oneOf" else "anyOf").map { option(it.text("const"), it.text("title")) }
                else -> emptyList()
            }
            val kind = when {
                many -> FieldKind.MANY.takeIf { options.isNotEmpty() }
                options.isNotEmpty() -> FieldKind.ONE
                else -> when (of.text("type")) {
                    "string" -> when (of.text("format")) { "email" -> FieldKind.EMAIL; "uri" -> FieldKind.LINK; "date" -> FieldKind.DATE; "date-time" -> FieldKind.TIME; else -> FieldKind.TEXT }
                    "number" -> FieldKind.NUMBER
                    "integer" -> FieldKind.WHOLE
                    "boolean" -> FieldKind.YES_NO
                    else -> null
                }
            } ?: return null
            if (options.size > MOST_OPTIONS) return null
            val start = when (val default = of["default"]) { is JsonArray -> default.mapNotNull { (it as? JsonPrimitive)?.content }; is JsonPrimitive -> listOf(default.content); else -> emptyList() }
            return FormField(
                name, visible(of.text("title") ?: name).take(200), visible(of.text("description").orEmpty()).take(1_000), kind, options, needed, start.filter { s -> options.isEmpty() || options.any { it.value == s } },
                (of.text("minimum") ?: of.text("minLength") ?: of.text("minItems"))?.toDoubleOrNull(), (of.text("maximum") ?: of.text("maxLength") ?: of.text("maxItems"))?.toDoubleOrNull(),
            )
        }

        private fun option(value: String?, title: String?) = FormOption(value.orEmpty(), visible(title ?: value.orEmpty()).take(200))
    }
}

@Serializable
enum class FieldKind { TEXT, EMAIL, LINK, DATE, TIME, NUMBER, WHOLE, YES_NO, ONE, MANY }

@Serializable
data class FormOption(val value: String, val title: String)

@Serializable
data class FormField(
    val name: String, val title: String, val about: String, val kind: FieldKind, val options: List<FormOption> = emptyList(), val needed: Boolean = false,
    val start: List<String> = emptyList(),
    /** The smallest and biggest number, or the fewest and most letters or choices. */
    val least: Double? = null, val most: Double? = null,
) {
    /** Null if it's left empty, which has to be allowed. */
    internal fun read(typed: List<String>): JsonElement? {
        fun wrong(why: String): Nothing = throw ChatException("$title: $why")
        fun within(size: Double, what: String) {
            fun shown(n: Double) = if (n % 1 == 0.0) n.toLong().toString() else n.toString()
            if (least != null && size < least) wrong("it needs at least ${shown(least)}$what.")
            if (most != null && size > most) wrong("it can be at most ${shown(most)}$what.")
        }
        if (kind == FieldKind.MANY) {
            if (typed.any { t -> options.none { it.value == t } }) wrong("pick from the list.")
            if (typed.isEmpty() && !needed) return null
            within(typed.size.toDouble(), " choices")
            return JsonArray(typed.distinct().map(::JsonPrimitive))
        }
        val text = typed.firstOrNull()?.let { if (kind == FieldKind.TEXT) it else it.trim() }.orEmpty()
        if (kind == FieldKind.YES_NO) return if (text.isEmpty() && !needed) null else JsonPrimitive(text == "true")
        if (text.isBlank()) return if (needed) wrong("this has to be filled in.") else null
        return when (kind) {
            FieldKind.ONE -> if (options.none { it.value == text }) wrong("pick one from the list.") else JsonPrimitive(text)
            FieldKind.WHOLE -> text.toLongOrNull()?.also { within(it.toDouble(), "") }?.let(::JsonPrimitive) ?: wrong("it has to be a whole number.")
            FieldKind.NUMBER -> text.toDoubleOrNull()?.takeIf { it.isFinite() }?.also { within(it, "") }?.let(::JsonPrimitive) ?: wrong("it has to be a number.")
            else -> {
                when (kind) {
                    FieldKind.EMAIL -> if (!text.matches(Regex("[^\\s@]+@[^\\s@]+"))) wrong("it has to be an email address.")
                    FieldKind.LINK -> if (runCatching { java.net.URI(text).scheme }.getOrNull() == null) wrong("it has to be a link, like https://example.com.")
                    FieldKind.DATE -> if (runCatching { LocalDate.parse(text) }.isFailure) wrong("it has to be a date like 2026-12-31.")
                    FieldKind.TIME -> if (runCatching { OffsetDateTime.parse(text) }.isFailure) wrong("it has to be a time like 2026-12-31T09:00:00+10:00.")
                    else -> Unit
                }
                within(text.length.toDouble(), " letters")
                JsonPrimitive(text)
            }
        }
    }
}

/** Lets what a tool does ask the person something, wherever the person is. Null back means they said no. */
internal class Asking(val ask: suspend (Form) -> Map<String, List<String>>?) : AbstractCoroutineContextElement(Asking) {
    companion object Key : CoroutineContext.Key<Asking>
}

/** What to tell [server] came of its asking for [params]. */
internal suspend fun elicit(server: ToolServer, params: JsonObject): JsonObject {
    fun said(action: String, content: JsonObject? = null) = buildJsonObject { put("action", action); if (content != null) put("content", content) }
    // With nobody to ask, or nothing Swarm could show them.
    val asking = currentCoroutineContext()[Asking] ?: return said("cancel")
    val form = Form.read(server.name, params) ?: return said("cancel")
    val filled = asking.ask(form) ?: return said("decline")
    return said("accept", if (form.url != null) null else try { form.content(filled) } catch (_: ChatException) { return said("cancel") })
}
