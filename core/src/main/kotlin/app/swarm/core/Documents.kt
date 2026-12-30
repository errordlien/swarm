package app.swarm.core

import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.time.LocalDate
import java.util.zip.ZipInputStream

/** More than this is a file made to fill up memory, or too much to use anyway. */
private const val MAX_UNPACKED = 24L * 1024 * 1024
/** For the whole file, however many sheets or slides it has. */
private const val MAX_TEXT = 2_000_000
/** As much as Excel allows in a cell, and in one format. */
private const val MAX_CELL = 32_767
private const val MAX_FORMAT = 255
/** Nothing Swarm looks for is further into a tag than this. */
private const val MAX_TAG = 4096

/** The words in a text, Word, Excel or PowerPoint file, or null if it's something else. */
internal fun documentText(name: String, bytes: ByteArray): String? = when (name.substringAfterLast('.', "").lowercase()) {
    "docx", "docm", "dotx" -> office(bytes) { it == "word/document.xml" }?.let { parts -> together(parts.keys.toList()) { key, room -> paragraphs(parts.getValue(key), room) } }
    "pptx", "pptm", "ppsx" -> office(bytes) { SLIDE.matches(it) }?.let { slides ->
        together(slides.keys.sortedBy(::number)) { key, room -> "Slide ${number(key)}\n${paragraphs(slides.getValue(key), room)}" }
    }
    "xlsx", "xlsm" -> office(bytes) { it in BOOK || SHEET.matches(it) }?.let { parts ->
        val words = parts[SHARED]?.let(::sharedWords).orEmpty()
        val dates = dates(parts[STYLES], parts[WORKBOOK])
        together(parts.keys.filter { it !in BOOK }.sortedBy(::number)) { key, room -> "Sheet ${number(key)}\n${rows(parts.getValue(key), words, dates, room)}" }
    }
    "html", "htm" -> plain(bytes)?.let(::htmlToText)
    else -> plain(bytes)
}

/** Joins the parts of a file until there's [MAX_TEXT] of it. */
private fun together(parts: List<String>, text: (part: String, room: Int) -> String): String {
    val out = StringBuilder()
    for (part in parts) {
        if (out.length >= MAX_TEXT) break
        if (out.isNotEmpty()) out.append("\n\n")
        out.append(text(part, MAX_TEXT - out.length))
    }
    return out.toString()
}

/** Adds as much of [text] as fits in a cell. */
private fun StringBuilder.addToCell(text: String) = apply { append(text, 0, text.length.coerceAtMost((MAX_CELL - length).coerceAtLeast(0))) }

private const val SHARED = "xl/sharedStrings.xml"
private const val STYLES = "xl/styles.xml"
private const val WORKBOOK = "xl/workbook.xml"
private val BOOK = setOf(SHARED, STYLES, WORKBOOK)
private val SLIDE = Regex("ppt/slides/slide\\d{1,6}\\.xml")
private val SHEET = Regex("xl/worksheets/sheet\\d{1,6}\\.xml")
private fun number(part: String) = part.filter { it.isDigit() }.toInt()

/** Text only if all of it is, so a picture or program doesn't come out as nonsense. */
internal fun plain(bytes: ByteArray): String? {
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
        val tag = xml.substring(open + 1, close.coerceAtMost(open + 1 + MAX_TAG))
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
private fun paragraphs(xml: String, room: Int): String {
    val out = StringBuilder()
    tags(xml) { name, _, before ->
        when (name) {
            "/t" -> out.append(plainText(before))
            "tab" -> out.append('\t')
            "br", "cr", "/p" -> out.append('\n')
        }
        if (out.length > room) return out.substring(0, room)
    }
    return out.toString().replace(Regex("\n{3,}"), "\n\n").trim()
}

private fun sharedWords(xml: String): List<String> {
    val all = mutableListOf<String>()
    val word = StringBuilder()
    var sound = false
    tags(xml) { name, tag, before ->
        when (name) {
            "si" -> if (tag.endsWith("/")) all += "" else word.clear()
            // How to say the word, in Japanese files. Not part of it.
            "rPh" -> sound = true
            "/rPh" -> sound = false
            "/t" -> if (!sound) word.addToCell(plainText(before))
            "/si" -> all += word.toString()
        }
    }
    return all
}

private val CELL = Regex("\\br=\"([A-Z]{1,3})\\d+\"")
private val TYPE = Regex("\\bt=\"(\\w+)\"")
private val STYLE = Regex("\\bs=\"(\\d{1,6})\"")
private val FORMAT = Regex("\\bnumFmtId=\"(\\d{1,9})\"")
private val CODE = Regex("\\bformatCode=\"([^\"]*)\"")

/** The numbers Excel shows as dates: which styles do that, and which day it counts from. */
private class Dates(private val styles: Set<Int>, from1904: Boolean) {
    private val first = if (from1904) LocalDate.of(1904, 1, 1) else LocalDate.of(1899, 12, 30)

    fun show(value: String, style: Int?): String? {
        val days = value.toDoubleOrNull()?.takeIf { style in styles && it >= 0 && it < 3_000_000 } ?: return null
        val seconds = Math.round((days - days.toLong()) * 86_400)
        val at = first.plusDays(days.toLong()).atStartOfDay().plusSeconds(seconds)
        val time = at.toLocalTime().toString()
        return if (days < 1) time else if (seconds == 0L) at.toLocalDate().toString() else "${at.toLocalDate()} $time"
    }
}

private fun dates(styles: String?, book: String?): Dates {
    val shown = hashSetOf<Int>()
    val own = hashSetOf<Int>()
    var inside = false
    var count = 0
    tags(styles.orEmpty()) { name, tag, _ ->
        when (name) {
            "numFmt" -> {
                // What's in quotes or brackets is shown as it is, or is a colour.
                val code = CODE.find(tag)?.groupValues?.get(1).orEmpty().take(MAX_FORMAT).let(::plainText).replace(Regex("\"[^\"]*\"|\\[[^\\[\\]]*]|\\\\."), "").lowercase()
                if (code.any { it in "ymdhs" } && "general" !in code) FORMAT.find(tag)?.let { own += it.groupValues[1].toInt() }
            }
            "cellXfs" -> inside = true
            "/cellXfs" -> inside = false
            "xf" -> if (inside) {
                val format = FORMAT.find(tag)?.groupValues?.get(1)?.toInt()
                if (format != null && (format in 14..22 || format in 27..36 || format in 45..47 || format in 50..58 || format in own)) shown += count
                count++
            }
        }
    }
    return Dates(shown, Regex("\\bdate1904=\"(1|true)\"").containsMatchIn(book.orEmpty()))
}

private fun rows(xml: String, words: List<String>, dates: Dates, room: Int): String {
    val out = StringBuilder()
    // Where the text has got to, and where the next cell goes if it doesn't say.
    var column = 0
    var next = 0
    var at = 0
    var type = ""
    var style: Int? = null
    val value = StringBuilder()
    tags(xml) { name, tag, before ->
        when (name) {
            "row" -> { column = 0; next = 0 }
            "c" -> {
                // Empty cells are left out, so go by the cell's own letters.
                at = CELL.find(tag)?.groupValues?.get(1)?.fold(0) { sum, c -> sum * 26 + (c - 'A' + 1) }?.minus(1) ?: next
                next = at + 1
                type = TYPE.find(tag)?.groupValues?.get(1).orEmpty()
                style = STYLE.find(tag)?.groupValues?.get(1)?.toInt()
                value.clear()
            }
            "/v" -> value.clear().addToCell(plainText(before).let { if (type == "s") it.trim().toIntOrNull()?.let(words::getOrNull).orEmpty() else if (type.isEmpty() || type == "n") dates.show(it, style) ?: it else it })
            "/t" -> value.addToCell(plainText(before))
            "/c" -> if (value.isNotEmpty()) {
                if (at > column) out.append("\t".repeat((at - column).coerceAtMost(100)))
                column = maxOf(at, column)
                out.append(value.toString().replace('\n', ' '))
            }
            "/row" -> if (out.isNotEmpty() && out.last() != '\n') out.append('\n')
        }
        if (out.length > room) return out.substring(0, room)
    }
    return out.toString().trim('\n')
}
