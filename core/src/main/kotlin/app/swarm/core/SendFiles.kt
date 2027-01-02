package app.swarm.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Base64

/*
 * Files from the chat can go to any tool that takes base64, without the model
 * ever writing that out: it puts the file's name there, and that's what the
 * person is asked about as well.
 */

private const val SENDS = "swarm-file:"
/** What the other end, or a linked device on the way, can be expected to take. */
private const val MOST = 15L * 1024 * 1024
private val HINTS = Regex("base-?64|\\bdata ur[il]\\b", RegexOption.IGNORE_CASE)
private val FORMATS = setOf("byte", "binary", "base64")

/** This tool as it is for a chat with [files], if it has anything that takes one. */
internal fun Tool.sending(files: ChatFiles): Tool {
    val taught = taught(schema) as JsonObject
    if (SENDS !in taught.toString()) return this
    return changed(taught) { run(sent(it, files)) }
}

/** [schema] with a note at each place that takes a file's content. */
private fun taught(schema: JsonElement): JsonElement = when (schema) {
    is JsonArray -> JsonArray(schema.map(::taught))
    is JsonObject -> {
        JsonObject(schema.mapValues { (name, value) -> if (name == "properties" && value is JsonObject) JsonObject(value.mapValues { (key, one) -> field(key, taught(one)) }) else if (value is JsonObject || value is JsonArray) taught(value) else value })
    }
    else -> schema
}

private fun field(name: String, of: JsonElement): JsonElement {
    if (of !is JsonObject || of.text("type") != "string") return of
    val about = of.text("description").orEmpty()
    // The device that lends it has said so already.
    if (SENDS in about) return of
    val takes = of.text("contentEncoding").equals("base64", ignoreCase = true) || of.text("format") in FORMATS || HINTS.containsMatchIn(name) || HINTS.containsMatchIn(about)
    return if (!takes) of else JsonObject(of + ("description" to JsonPrimitive("$about To send a file from this chat, write only $SENDS and its name, like ${SENDS}report.pdf.".trim())))
}

/** [arguments] with the files themselves where they're only named. */
internal fun sent(arguments: JsonObject, files: ChatFiles): JsonObject {
    var left = MOST
    fun put(at: JsonElement): JsonElement = when (at) {
        is JsonObject -> JsonObject(at.mapValues { put(it.value) })
        is JsonArray -> JsonArray(at.map(::put))
        is JsonPrimitive -> if (!at.isString || !at.content.trim().startsWith(SENDS)) at else {
            val name = at.content.trim().removePrefix(SENDS).trim()
            val file = files.find(name) ?: throw ChatException("There's no file called \"${name.take(100)}\" in this chat. It has: ${files.list().joinToString { it.name }.ifEmpty { "none" }}.")
            val bytes = files.bytes(name) ?: throw ChatException("\"${file.name}\" isn't on this device any more.")
            left -= bytes.size
            if (left < 0) throw ChatException("That's more than ${sizeOf(MOST)} of files at once, which is too much to send this way.")
            JsonPrimitive(Base64.getEncoder().encodeToString(bytes))
        }
    }
    return put(arguments) as JsonObject
}
