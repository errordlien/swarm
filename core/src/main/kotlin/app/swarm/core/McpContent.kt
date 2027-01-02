package app.swarm.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.util.Base64

/** What MCP servers send back: words for the model, and pictures, sound and files for the person too. */
internal object McpContent {
    private const val MOST_FILES = 20
    private val TYPE = Regex("[a-z]+/[a-z0-9.+-]{1,80}")
    private val ENDINGS = mapOf(
        "image/png" to "png", "image/jpeg" to "jpg", "image/gif" to "gif", "image/webp" to "webp", "image/svg+xml" to "svg",
        "audio/wav" to "wav", "audio/x-wav" to "wav", "audio/wave" to "wav", "audio/mpeg" to "mp3", "audio/mp3" to "mp3", "audio/ogg" to "ogg", "audio/mp4" to "m4a", "audio/aac" to "aac", "audio/flac" to "flac", "audio/webm" to "webm",
        "application/pdf" to "pdf", "application/json" to "json", "text/plain" to "txt", "text/markdown" to "md", "text/csv" to "csv", "text/html" to "html", "application/zip" to "zip",
    )

    /** What a tool's [result] comes to. [links] has what was behind its links, by address. */
    fun read(server: ToolServer, result: JsonObject, links: Map<String, JsonObject> = emptyMap()): ToolResult {
        val got = Got(server.name, links)
        val parts = (result["content"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { got.part(it) }
        val text = parts.joinToString("\n").ifBlank { result["structuredContent"]?.toString() ?: "Done." }
        return ToolResult(text, failed = result.text("isError") == "true", files = got.files, looks = got.looks)
    }

    /** What reading [offer] gave, each part as a file. */
    fun files(offer: ServiceOffer, got: JsonObject): List<MadeFile> = Got(offer.from).run {
        got.all("contents").forEach { part ->
            val name = keptName((part.text("uri") ?: offer.name).substringBefore('?').trimEnd('/').substringAfterLast('/').ifBlank { offer.title })
            val text = part.text("text")
            if (text == null) resource(part) else {
                val type = part.text("mimeType")?.substringBefore(';')?.trim()?.lowercase() ?: "text/plain"
                files += MadeFile(if ('.' in name) name else "$name.${ENDINGS[type] ?: "txt"}", type, text.encodeToByteArray())
            }
        }
        files.take(MOST_FILES)
    }

    /** Collects the files in what comes back. */
    class Got(private val from: String, private val links: Map<String, JsonObject> = emptyMap()) {
        val files = mutableListOf<MadeFile>()
        val looks = mutableListOf<Look>()

        fun part(item: JsonObject): String? = when (val type = item.text("type")) {
            "text" -> item.text("text")
            "image", "audio" -> file(item.text("data"), item.text("mimeType"), if (type == "image") "picture" else "sound") ?: "[$type that couldn't be read]"
            "resource" -> item.obj("resource")?.let { resource(it) }
            "resource_link" -> links[item.text("uri")]?.all("contents")?.mapNotNull { resource(it) }?.ifEmpty { null }?.joinToString("\n", "${item.text("title") ?: item.text("name") ?: item.text("uri")}:\n") ?: "[file: ${item.text("title") ?: item.text("name") ?: ""} ${item.text("uri")}]"
            else -> "[$type, which Swarm can't show yet]"
        }

        /** What's in a resource: its words, or what to call the file it became. */
        fun resource(of: JsonObject): String? = of.text("text") ?: file(of.text("blob"), of.text("mimeType"), of.text("uri")?.substringBefore('?')?.trimEnd('/')?.substringAfterLast('/')?.ifBlank { null } ?: "file") ?: "[file: ${of.text("uri")}]"

        private fun file(data: String?, type: String?, name: String): String? {
            val bytes = data?.let { runCatching { Base64.getMimeDecoder().decode(it) }.getOrNull() }?.takeIf { it.isNotEmpty() } ?: return null
            if (files.size >= MOST_FILES || bytes.size > SwarmController.MAX_FILE) return "[A file that's too big or one too many to keep]"
            // What it really is counts, and not what the server calls it.
            val image = SwarmController.imageType(bytes)
            val mime = image ?: type?.substringBefore(';')?.trim()?.lowercase()?.takeIf { TYPE.matches(it) && !it.startsWith("image/") } ?: mimeOf(name)
            val ending = ENDINGS[mime]
            val clean = keptName(name)
            val base = if ('.' in clean || ending == null) clean else "$clean.$ending"
            val full = generateSequence(1) { it + 1 }.map { n -> if (n == 1) base else if ('.' in base) "${base.substringBeforeLast('.')} $n.${base.substringAfterLast('.')}" else "$base $n" }.first { n -> files.none { it.name.equals(n, ignoreCase = true) } }
            files += MadeFile(full, mime, bytes)
            if (image != null) looks += Look(full, image, bytes)
            return "[The person now has: $full, from ${visible(from).take(60)}]"
        }
    }
}
