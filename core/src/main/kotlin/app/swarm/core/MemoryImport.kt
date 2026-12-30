package app.swarm.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.ZipInputStream

/** Assistants that keep memories. None lets another app read them, but each will write them out when asked. */
val memorySources = listOf("ChatGPT" to "https://chatgpt.com/", "Claude" to "https://claude.ai/new", "Gemini" to "https://gemini.google.com/app", "Copilot" to "https://copilot.microsoft.com/")

/** What the person asks the other assistant. */
const val MEMORY_PROMPT = "I'm setting up another assistant and want to take what you know about me with me. " +
    "List everything you've remembered about me: saved memories, how I like you to answer, and lasting facts from our past chats, such as my work, projects, interests, tools and preferences. " +
    "Write one fact on each line, starting with \"- \", in one short sentence of its own, in my words where you can. " +
    "Put all of it in a single code block, with no headings or dates. Leave out passwords, keys and anything that only mattered in one chat. " +
    "If there's more than fits, stop at the end of a line and I'll ask you to go on."

/** Most of these go straight to a dialog, so a file made to be huge can't be. */
private const val MAX_FOUND = 1000
private const val MAX_MEMORIES = 4 * 1024 * 1024

/** The words in an assistant's own export, or a text file someone saved the answer in. */
fun memoryFileText(name: String, bytes: ByteArray): String {
    val isZip = bytes.size > 3 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()
    val (file, text) = if (isZip) fromZip(bytes) else name to plain(bytes)
    if (text == null) throw ChatException("\"$name\" isn't a file Swarm can find memories in. Choose Claude's export, or a text file.")
    if (!file.endsWith(".json", ignoreCase = true)) return text
    val json = parse(text) ?: throw ChatException("\"$name\" is damaged, so Swarm couldn't read it.")
    return buildList { gather(json, this) }.joinToString("\n").ifEmpty { throw ChatException("There are no memories in \"$name\".") }
}

private fun fromZip(bytes: ByteArray): Pair<String, String?> {
    var chats = false
    try {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var seen = 0
            while (true) {
                val entry = zip.nextEntry ?: break
                if (++seen > 10_000) break
                val name = entry.name.substringAfterLast('/').lowercase()
                if (name.startsWith("conversations")) chats = true
                if (name != "memories.json") continue
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val n = zip.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    if (out.size() > MAX_MEMORIES) throw ChatException("The memories in that file are far too long.")
                }
                return name to plain(out.toByteArray())
            }
        }
    } catch (e: ChatException) {
        throw e
    } catch (_: IOException) {
        throw ChatException("That zip file is damaged, so Swarm couldn't read it.")
    } catch (_: IllegalArgumentException) {
        throw ChatException("That zip file is damaged, so Swarm couldn't read it.")
    }
    throw ChatException(if (chats) "That export has your chats in it, but no memories. ChatGPT leaves them out. Copy the question and ask the assistant instead." else "There's no memories.json in that zip file.")
}

/** Where the words are, in Claude's file and in the shapes other tools save memories in. */
private val WORDS = setOf("content", "memory", "text", "conversations_memory", "value", "fact")

private fun gather(at: JsonElement, into: MutableList<String>, depth: Int = 0) {
    if (depth > 8 || into.size > MAX_FOUND) return
    when (at) {
        is JsonPrimitive -> if (at.isString) into += at.content
        is JsonArray -> at.forEach { gather(it, into, depth + 1) }
        is JsonObject -> at.forEach { (name, value) ->
            if (name == "project_memories" && value is JsonObject) value.values.forEach { gather(it, into, depth + 1) }
            else if (value !is JsonPrimitive || name in WORDS) gather(value, into, depth + 1)
        }
    }
}

private val FENCE = Regex("(?m)^[ \\t]*```[^\\n]*\\n(.*?)(?:^[ \\t]*```[ \\t]*$|\\z)", RegexOption.DOT_MATCHES_ALL)
private val BULLET = Regex("^(?:[-*•–—]|\\d{1,3}[.)])\\s+")
private val DATE = Regex("^\\[(?:\\d{4}[-/\\d ]*|unknown|no date|date unknown)]\\s*(?:[-–—:]\\s*)?", RegexOption.IGNORE_CASE)
private val SENTENCE = Regex("(?<=[.!?。！？])\\s+")

/**
 * The separate facts in what another assistant wrote, for the person to pick
 * from. Leaves out headings, repeats and what's in [notes] already.
 */
fun findMemories(text: String, notes: List<Note>): List<String> {
    val whole = text.take(MAX_MEMORIES).replace("\r\n", "\n")
    // Outside the block is the assistant talking.
    val blocks = FENCE.findAll(whole).map { it.groupValues[1] }.filter { it.isNotBlank() }.toList()
    val known = notes.mapTo(hashSetOf()) { same(it.text) }
    return (if (blocks.isEmpty()) whole else blocks.joinToString("\n")).lineSequence().mapNotNull { raw ->
        val line = raw.trim().trimStart('>', ' ')
        if (line.startsWith("#") || line.startsWith("```")) return@mapNotNull null
        val clean = visible(line.replace(BULLET, "").replace(DATE, "").replace("**", "").replace(Regex("\\s+"), " ").trim())
        // A heading, or a line under one.
        clean.takeIf { it.any(Char::isLetter) && it.length > 3 && !it.endsWith(":") && !(line.startsWith("**") && line.endsWith("**")) }
    }.flatMap(::fit).filter { known.add(same(it)) }.take(MAX_FOUND).toList()
}

private fun same(text: String) = text.lowercase().filter { it.isLetterOrDigit() }

/** Long passages in notes' length, broken between sentences where that works. */
private fun fit(text: String): List<String> {
    if (text.length <= MAX_NOTE) return listOf(text)
    val parts = mutableListOf<String>()
    text.split(SENTENCE).flatMap { it.chunked(MAX_NOTE) }.forEach { sentence ->
        if (parts.isNotEmpty() && parts.last().length + sentence.length < MAX_NOTE) parts[parts.lastIndex] = "${parts.last()} $sentence" else parts += sentence
    }
    return parts
}
