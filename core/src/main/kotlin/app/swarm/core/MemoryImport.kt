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
    "List everything you've remembered about me: saved memories, how I like you to answer, and lasting facts from our past chats, such as my work, projects, interests, tools and preferences. Don't sum them up or leave any out. " +
    "Write one fact on each line, starting with \"- \", in one short sentence of its own, in my words where you can. " +
    "Put all of it in a single code block, with no headings or dates. Leave out passwords, keys and anything that only mattered in one chat. " +
    "If there's more than fits, stop at the end of a line and I'll ask you to go on."

/** As many as anyone would go through, and as long as such a file gets. */
const val MAX_FOUND = 1000
private const val MAX_MEMORIES = 4 * 1024 * 1024

/** More than an export with years of chats unpacks to. */
private const val MAX_EXPORT = 1024L * 1024 * 1024

/** The separate facts in an assistant's own export, or in a text file someone saved the answer in. */
fun memoriesInFile(name: String, bytes: ByteArray): List<String> {
    val isZip = bytes.size > 3 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()
    val (file, text) = if (isZip) fromZip(bytes) else name to plain(bytes)
    if (text == null) throw ChatException("\"$name\" isn't a file Swarm can find memories in. Choose Claude's export, or a text file.")
    if (!file.endsWith(".json", ignoreCase = true)) return memoriesIn(text)
    if (isChats(file)) throw ChatException(ONLY_CHATS)
    val json = parse(text) ?: throw ChatException("\"$name\" is damaged, so Swarm couldn't read it.")
    val found = buildList { gather(json, this) }.flatMap { facts(it.lineSequence()) }
    return found.ifEmpty { throw ChatException("There are no memories in \"$name\".") }
}

private const val ONLY_CHATS = "Those are past chats, not memories. ChatGPT leaves memories out of its export, so copy the question and ask it instead."

private fun isChats(file: String) = file.substringAfterLast('/').startsWith("conversations", ignoreCase = true)

private fun fromZip(bytes: ByteArray): Pair<String, String?> {
    var chats = false
    var left = MAX_EXPORT
    try {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val entry = zip.nextEntry ?: break
                if (isChats(entry.name)) chats = true
                val out = if (entry.name.substringAfterLast('/').lowercase() == "memories.json") ByteArrayOutputStream() else null
                while (true) {
                    val n = zip.read(buffer)
                    if (n < 0) break
                    left -= n
                    out?.write(buffer, 0, n)
                    if (left < 0 || (out?.size() ?: 0) > MAX_MEMORIES) throw ChatException("That file unpacks to far more than Swarm can read.")
                }
                if (out != null) return "memories.json" to plain(out.toByteArray())
            }
        }
    } catch (e: ChatException) {
        throw e
    } catch (_: IOException) {
        throw ChatException("That zip file is damaged, so Swarm couldn't read it.")
    } catch (_: IllegalArgumentException) {
        throw ChatException("That zip file is damaged, so Swarm couldn't read it.")
    }
    throw ChatException(if (chats) ONLY_CHATS else "There's no memories.json in that zip file.")
}

/** Where the words are, in Claude's file and in the shapes other tools save memories in. */
private val WORDS = setOf("content", "memory", "text", "conversations_memory", "project_memories", "memories", "value", "fact")

/** Collects the strings kept under one of [WORDS], or in a plain list. [wanted]: this is under one. */
private fun gather(at: JsonElement, into: MutableList<String>, wanted: Boolean = true, depth: Int = 0) {
    if (depth > 8 || into.size > MAX_FOUND) return
    when (at) {
        is JsonPrimitive -> if (wanted && at.isString) into += at.content
        is JsonArray -> at.forEach { gather(it, into, wanted, depth + 1) }
        is JsonObject -> {
            if ("chat_messages" in at || "mapping" in at) throw ChatException(ONLY_CHATS)
            // Claude keeps these by the project's id.
            at.forEach { (name, value) -> if (name == "project_memories" && value is JsonObject) value.values.forEach { gather(it, into, true, depth + 1) } else gather(value, into, name in WORDS, depth + 1) }
        }
    }
}

private val BULLET = Regex("^(?:[-*•–—]|\\d{1,3}[.)])\\s+")
private val DATE = Regex("^\\[(?:\\d{4}[-/\\d ]*|unknown|no date|date unknown)]\\s*(?:[-–—:]\\s*)?", RegexOption.IGNORE_CASE)
private val HEADING = Regex("^(?:#{1,6}\\s.*|\\*\\*[^*]+\\*\\*)$")
private val SPACE = Regex("\\s+")
private val SENTENCE = Regex("(?<=[.!?。！？])\\s+")

/** The separate facts in what another assistant wrote. The question may have been copied along with it. */
fun memoriesIn(answer: String): List<String> {
    val lines = answer.take(MAX_MEMORIES).replace(MEMORY_PROMPT, "").lines()
    var inside = false
    // Outside a code block, only a list is facts. The rest is the assistant talking.
    val inBlock = lines.map { line -> if (line.trimStart().startsWith("```")) { inside = !inside; false } else inside }
    val blocks = lines.indices.any { inBlock[it] && lines[it].isNotBlank() }
    return facts(lines.indices.asSequence().filter { !blocks || inBlock[it] || BULLET.containsMatchIn(lines[it].trim()) }.map { lines[it] })
}

private fun facts(lines: Sequence<String>): List<String> = lines.mapNotNull { raw ->
    val line = raw.trim()
    if (HEADING.matches(line) || line.startsWith("```")) return@mapNotNull null
    val clean = visible(line.replace(BULLET, "").replace(DATE, "").replace("**", "").replace(SPACE, " ").trim())
    clean.takeIf { it.any(Char::isLetter) && !it.endsWith(":") }
}.flatMap(::fit).take(MAX_FOUND).toList()

private val ADDRESS = Regex("://|www\\.|\\S@\\S+\\.\\S", RegexOption.IGNORE_CASE)
private val SECRET = Regex("pass(?:word|code|phrase)|\\bpin\\b|\\bpwd\\b|(?:api|access|private|secret)[ _-]?key|\\btokens?\\b|\\bsecret", RegexOption.IGNORE_CASE)
private val KEY = Regex("[A-Za-z0-9_-]{20,}")

/** Whether to look twice before every model sees this: it has an address, or may have a password or key. A hint, not protection. */
fun lookTwice(memory: String): Boolean = ADDRESS.containsMatchIn(memory) || SECRET.containsMatchIn(memory) ||
    KEY.findAll(memory).any { key -> key.value.any(Char::isDigit) && key.value.any(Char::isLetter) }

/** What isn't in [notes] already, once each. */
fun List<String>.newTo(notes: List<Note>): List<String> {
    val known = notes.mapTo(hashSetOf()) { same(it.text) }
    return filter { known.add(same(it)) }.take(MAX_FOUND)
}

private fun same(text: String) = text.lowercase().replace(SPACE, " ").trim(' ', '.', '。', '!')

/** Long passages in notes' length, broken between sentences where that works. */
private fun fit(text: String): List<String> {
    if (text.length <= MAX_NOTE) return listOf(text)
    val parts = mutableListOf<String>()
    text.split(SENTENCE).flatMap { it.chunked(MAX_NOTE) }.forEach { sentence ->
        if (parts.isNotEmpty() && parts.last().length + sentence.length < MAX_NOTE) parts[parts.lastIndex] = "${parts.last()} $sentence" else parts += sentence
    }
    return parts
}
