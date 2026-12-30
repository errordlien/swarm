package app.swarm.core

import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.zip.ZipInputStream

/** More than this is a file made to fill up memory, or too much to use anyway. */
private const val MAX_UNPACKED = 64L * 1024 * 1024
private const val MAX_TEXT = 2_000_000

/** The words in a text, Word, Excel or PowerPoint file, or null if it's something else. */
internal fun documentText(name: String, bytes: ByteArray): String? = when (name.substringAfterLast('.', "").lowercase()) {
    "docx", "docm", "dotx" -> office(bytes) { it == "word/document.xml" }?.values?.joinToString("\n", transform = ::paragraphs)
    "pptx", "pptm", "ppsx" -> office(bytes) { SLIDE.matches(it) }?.let { slides ->
        slides.keys.sortedBy(::number).joinToString("\n\n") { "Slide ${number(it)}\n${paragraphs(slides.getValue(it))}" }
    }
    "xlsx", "xlsm" -> office(bytes) { it == SHARED || SHEET.matches(it) }?.let { parts ->
        val words = parts[SHARED]?.let(::sharedWords).orEmpty()
        parts.keys.filter { it != SHARED }.sortedBy(::number).joinToString("\n\n") { "Sheet ${number(it)}\n${rows(parts.getValue(it), words)}" }
    }
    "html", "htm" -> plain(bytes)?.let(::htmlToText)
    else -> plain(bytes)
}

private const val SHARED = "xl/sharedStrings.xml"
private val SLIDE = Regex("ppt/slides/slide\\d{1,6}\\.xml")
private val SHEET = Regex("xl/worksheets/sheet\\d{1,6}\\.xml")
private fun number(part: String) = part.filter { it.isDigit() }.toInt()

/** Text only if all of it is, so a picture or program doesn't come out as nonsense. */
private fun plain(bytes: ByteArray): String? {
    val wide = when {
        bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() -> Charsets.UTF_16LE
        bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() -> Charsets.UTF_16BE
        else -> null
    }
    return try {
        (wide ?: Charsets.UTF_8).newDecoder().decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF").takeIf { '\u0000' !in it }
    } catch (_: CharacterCodingException) {
        null
    }
}

/** The parts of an Office file that [wanted] picks, or null if it isn't one. */
private fun office(bytes: ByteArray, wanted: (String) -> Boolean): Map<String, String>? {
    val parts = LinkedHashMap<String, String>()
    var left = MAX_UNPACKED
    try {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val entry = zip.nextEntry ?: break
                val out = if (wanted(entry.name)) java.io.ByteArrayOutputStream() else null
                while (true) {
                    val n = zip.read(buffer)
                    if (n < 0) break
                    left -= n
                    if (left < 0) throw ChatException("That file unpacks to far more than Swarm can read.")
                    out?.write(buffer, 0, n)
                }
                if (out != null) parts[entry.name] = out.toByteArray().decodeToString()
            }
        }
    } catch (e: ChatException) {
        throw e
    } catch (_: IOException) {
        return null
    } catch (_: IllegalArgumentException) {
        return null
    }
    return parts.ifEmpty { null }
}

/** Goes through XML once, front to back: each tag with its name, without any prefix, and the text before it. */
private inline fun tags(xml: String, each: (name: String, tag: String, before: String) -> Unit) {
    var at = 0
    while (true) {
        val open = xml.indexOf('<', at)
        if (open < 0) return
        val close = xml.indexOf('>', open)
        if (close < 0) return
        val tag = xml.substring(open + 1, close)
        val full = tag.trimStart('/').takeWhile { !it.isWhitespace() && it != '/' }
        each((if (tag.startsWith("/")) "/" else "") + full.substringAfter(':'), tag, xml.substring(at, open))
        at = close + 1
    }
}

private val ENTITY = Regex("&(#x[0-9a-fA-F]{1,6}|#[0-9]{1,7}|amp|lt|gt|quot|apos);")
private fun plainText(xml: String): String = if ('&' !in xml) xml else xml.replace(ENTITY) { m ->
    when (val it = m.groupValues[1]) {
        "amp" -> "&"; "lt" -> "<"; "gt" -> ">"; "quot" -> "\""; "apos" -> "'"
        else -> (if (it[1] == 'x') it.drop(2).toInt(16) else it.drop(1).toInt()).let { code -> if (Character.isValidCodePoint(code)) String(Character.toChars(code)) else m.value }
    }
}

/** Word and PowerPoint both keep words in `t`, inside paragraphs called `p`. */
private fun paragraphs(xml: String): String {
    val out = StringBuilder()
    tags(xml) { name, _, before ->
        when (name) {
            "/t" -> out.append(plainText(before))
            "tab" -> out.append('\t')
            "br", "cr", "/p" -> out.append('\n')
        }
        if (out.length > MAX_TEXT) return out.toString()
    }
    return out.toString().replace(Regex("\n{3,}"), "\n\n").trim()
}

private fun sharedWords(xml: String): List<String> {
    val all = mutableListOf<String>()
    val word = StringBuilder()
    var sound = false
    tags(xml) { name, _, before ->
        when (name) {
            "si" -> word.clear()
            // How to say the word, in Japanese files. Not part of it.
            "rPh" -> sound = true
            "/rPh" -> sound = false
            "/t" -> if (!sound) word.append(plainText(before))
            "/si" -> all += word.toString()
        }
    }
    return all
}

private val CELL = Regex("\\br=\"([A-Z]{1,3})\\d+\"")
private val TYPE = Regex("\\bt=\"(\\w+)\"")

private fun rows(xml: String, words: List<String>): String {
    val out = StringBuilder()
    var column = 0
    var at = 0
    var type = ""
    var value = ""
    tags(xml) { name, tag, before ->
        when (name) {
            "row" -> column = 0
            "c" -> {
                // Empty cells are left out, so go by the cell's own letters.
                at = CELL.find(tag)?.groupValues?.get(1)?.fold(0) { sum, c -> sum * 26 + (c - 'A' + 1) }?.minus(1) ?: column
                type = TYPE.find(tag)?.groupValues?.get(1).orEmpty()
                value = ""
            }
            "/v" -> value = plainText(before).let { if (type == "s") it.trim().toIntOrNull()?.let(words::getOrNull).orEmpty() else it }
            "/t" -> value += plainText(before)
            "/c" -> if (value.isNotEmpty()) {
                if (at > column) out.append("\t".repeat((at - column).coerceAtMost(100)))
                column = maxOf(at, column)
                out.append(value.replace('\n', ' '))
            }
            "/row" -> if (out.isNotEmpty() && out.last() != '\n') out.append('\n')
        }
        if (out.length > MAX_TEXT) return out.toString()
    }
    return out.toString().trim('\n')
}
