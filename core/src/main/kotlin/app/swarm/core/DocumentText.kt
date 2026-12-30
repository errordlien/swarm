package app.swarm.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.LocalDateTime
import java.util.zip.ZipInputStream

/** Works with PDFs, which each device does with its own library. */
interface PdfTools {
    /** The text of each page, up to [pages] of them. Throws when it's damaged or needs a password. */
    fun text(bytes: ByteArray, pages: Int): List<String>
    /** The first [pages] pages as JPEG pictures. */
    fun pictures(bytes: ByteArray, pages: Int): List<ByteArray>
    /** Somewhere to draw a new PDF. */
    fun canvas(): PdfCanvas
}

/** The kinds of document Swarm can read the words of. */
enum class DocumentKind(val label: String, val mime: String) {
    PDF("PDF", "application/pdf"),
    WORD("Word document", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
    SHEET("Spreadsheet", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
    SLIDES("Presentation", "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
}

/** Going by the bytes, not the name. Null for anything else, the old .doc, .xls and .ppt included. */
fun documentKind(bytes: ByteArray): DocumentKind? {
    if (bytes.decodeStart(1024).contains("%PDF-")) return DocumentKind.PDF
    if (!bytes.decodeStart(2).startsWith("PK")) return null
    return try {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            generateSequence { zip.nextEntry }.take(MAX_PARTS).firstNotNullOfOrNull {
                when (it.name) {
                    "word/document.xml" -> DocumentKind.WORD
                    "xl/workbook.xml" -> DocumentKind.SHEET
                    "ppt/presentation.xml" -> DocumentKind.SLIDES
                    else -> null
                }
            }
        }
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        // A name in it isn't text.
        null
    }
}

private fun ByteArray.decodeStart(count: Int) = String(this, 0, minOf(size, count), Charsets.ISO_8859_1)

/**
 * The words in a document, laid out so a model can follow them, or null if it
 * isn't one. Throws a [ChatException] that says what's wrong when it can't be read.
 */
fun documentText(name: String, bytes: ByteArray, pdf: PdfTools?, limit: Int = MAX_DOCUMENT_TEXT): String? {
    val kind = documentKind(bytes) ?: return null
    val text = try {
        when (kind) {
            DocumentKind.PDF -> pdfText(pdf ?: throw ChatException("This device can't read PDFs."), bytes)
            DocumentKind.WORD -> Parts(bytes).word()
            DocumentKind.SHEET -> Parts(bytes).sheets(limit)
            DocumentKind.SLIDES -> Parts(bytes).slides()
        }
    } catch (e: ChatException) {
        throw ChatException("Couldn't read \"$name\". ${e.message}", e)
    } catch (e: Exception) {
        throw ChatException("Couldn't read \"$name\". It may be damaged, or need a password.", e)
    } catch (e: StackOverflowError) {
        throw ChatException("Couldn't read \"$name\". It may be damaged.", e)
    }
    return if (text.length <= limit) text else text.take(limit) + "\n\n[Cut short here. The whole document has ${text.length} characters or more.]"
}

internal const val MAX_DOCUMENT_TEXT = 400_000
private const val MAX_PAGES = 1000
private const val MAX_PARTS = 5000

private fun pdfText(pdf: PdfTools, bytes: ByteArray): String {
    val pages = pdf.text(bytes, MAX_PAGES)
    if (pages.all { it.isBlank() }) return ""
    return pages.mapIndexed { i, page -> "[Page ${i + 1}]\n${page.trim()}" }.joinToString("\n\n")
}

/** The files inside a Word, Excel or PowerPoint file, which is a zip. */
private class Parts(bytes: ByteArray) {
    private val parts = HashMap<String, ByteArray>()

    init {
        var room = MAX_UNPACKED
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            generateSequence { zip.nextEntry }.take(MAX_PARTS).filter { it.name.endsWith(".xml") || it.name.endsWith(".rels") }.forEach { entry ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val count = zip.read(buffer)
                    if (count < 0) break
                    room -= count
                    // A small file can unpack to an enormous one.
                    if (room < 0) throw ChatException("It's too big once unpacked.")
                    out.write(buffer, 0, count)
                }
                parts[entry.name] = out.toByteArray()
            }
        }
    }

    private fun read(name: String, each: (Xml) -> Unit): Boolean {
        val bytes = parts[name] ?: return false
        val text = when {
            bytes.size > 1 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() -> String(bytes, Charsets.UTF_16LE)
            bytes.size > 1 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() -> String(bytes, Charsets.UTF_16BE)
            else -> bytes.decodeToString()
        }
        readXml(text, each)
        return true
    }

    /** What a part refers to, by the ids it uses for them. */
    private fun links(of: String): Map<String, String> = buildMap {
        val folder = of.substringBeforeLast('/')
        read("$folder/_rels/${of.substringAfterLast('/')}.rels") {
            if (it is Xml.Open && it.name == "Relationship" && it.attributes["TargetMode"] != "External") {
                val target = it.attributes["Target"].orEmpty()
                put(it.attributes["Id"].orEmpty(), if (target.startsWith("/")) target.drop(1) else tidy("$folder/$target"))
            }
        }
    }

    private fun tidy(path: String): String {
        val out = ArrayDeque<String>()
        path.split('/').forEach { if (it == "..") out.removeLastOrNull() else if (it != ".") out.addLast(it) }
        return out.joinToString("/")
    }

    // Word

    fun word(): String {
        val styles = HashMap<String, Int>()
        var style = ""
        read("word/styles.xml") {
            if (it is Xml.Open) when (it.name) {
                "style" -> style = it.attributes["styleId"].orEmpty()
                "outlineLvl" -> it.attributes["val"]?.toIntOrNull()?.takeIf { level -> level in 0..5 }?.let { level -> styles[style] = level + 1 }
            }
        }
        val out = StringBuilder(body("word/document.xml", styles))
        listOf("word/footnotes.xml" to "Footnotes", "word/endnotes.xml" to "Endnotes", "word/comments.xml" to "Comments").forEach { (part, title) ->
            body(part, emptyMap()).trim().ifEmpty { null }?.let { out.append("\n\n[$title]\n").append(it) }
        }
        return out.toString().trim()
    }

    private fun body(part: String, headings: Map<String, Int>): String {
        val out = StringBuilder()
        val line = StringBuilder()
        // For each table being read, one in another included.
        val rows = ArrayDeque<MutableList<String>>()
        val cells = ArrayDeque<StringBuilder>()
        var level = 0
        var bullet: Int? = null
        var inText = false
        read(part) {
            when (it) {
                is Xml.Open -> when (it.name) {
                    "p" -> { level = 0; bullet = null; line.clear() }
                    "pStyle" -> level = headings[it.attributes["val"]] ?: 0
                    "outlineLvl" -> it.attributes["val"]?.toIntOrNull()?.let { n -> if (n in 0..5) level = n + 1 }
                    "ilvl" -> bullet = it.attributes["val"]?.toIntOrNull()?.coerceIn(0, 8)
                    // The text of a deletion that's being tracked is in "delText", so it's left out.
                    "t" -> inText = true
                    "tab" -> if (line.isNotEmpty()) line.append('\t')
                    "br", "cr" -> line.append('\n')
                    "tr" -> rows.addLast(mutableListOf())
                    "tc" -> cells.addLast(StringBuilder())
                }
                is Xml.Close -> when (it.name) {
                    "t" -> inText = false
                    "p" -> {
                        val text = line.toString().trim()
                        line.clear()
                        if (text.isNotEmpty()) {
                            val whole = (if (level > 0) "#".repeat(level) + " " else bullet?.let { n -> "  ".repeat(n) + "- " }.orEmpty()) + text
                            val cell = cells.lastOrNull()
                            if (cell != null) { if (cell.isNotEmpty()) cell.append(' '); cell.append(text.replace('\n', ' ')) } else out.append(whole).append(if (bullet != null) "\n" else "\n\n")
                        }
                    }
                    "tc" -> cells.removeLastOrNull()?.let { cell -> rows.lastOrNull()?.add(cell.toString()) }
                    "tr" -> rows.removeLastOrNull()?.let { row ->
                        val text = "| " + row.joinToString(" | ") + " |"
                        cells.lastOrNull()?.append(' ')?.append(text) ?: out.append(text).append('\n')
                    }
                    "tbl" -> if (cells.isEmpty()) out.append('\n')
                }
                is Xml.Text -> if (inText) line.append(it.text)
            }
        }
        return out.toString()
    }

    // Excel

    fun sheets(limit: Int): String {
        val strings = ArrayList<String>()
        val now = StringBuilder()
        var inText = false
        var spoken = false
        read("xl/sharedStrings.xml") {
            when (it) {
                is Xml.Open -> when (it.name) { "si" -> now.clear(); "t" -> inText = !spoken; "rPh" -> spoken = true }
                is Xml.Close -> when (it.name) { "si" -> strings += now.toString(); "t" -> inText = false; "rPh" -> spoken = false }
                is Xml.Text -> if (inText) now.append(it.text)
            }
        }
        val dates = dateStyles()
        val links = links("xl/workbook.xml")
        val sheets = mutableListOf<Triple<String, String, Boolean>>()
        var from1904 = false
        read("xl/workbook.xml") {
            if (it is Xml.Open) when (it.name) {
                "sheet" -> links[it.attributes["id"]]?.let { part -> sheets += Triple(it.attributes["name"].orEmpty(), part, it.attributes["state"].orEmpty().contains("idden")) }
                "workbookPr" -> from1904 = it.attributes["date1904"] in setOf("1", "true")
            }
        }
        val out = StringBuilder()
        for ((name, part, hidden) in sheets) {
            if (out.length > limit) break
            out.append("[Sheet: $name${if (hidden) ", hidden" else ""}]\n")
            sheet(part, strings, dates, from1904, out, limit)
            out.append('\n')
        }
        return out.toString().trim()
    }

    private fun sheet(part: String, strings: List<String>, dates: Map<Int, Boolean>, from1904: Boolean, out: StringBuilder, limit: Int) {
        val value = StringBuilder()
        val formula = StringBuilder()
        var type = ""
        var style = 0
        var at = ""
        var into: StringBuilder? = null
        val cells = mutableListOf<String>()
        read(part) {
            when (it) {
                is Xml.Open -> when (it.name) {
                    "row" -> cells.clear()
                    "c" -> { value.clear(); formula.clear(); type = it.attributes["t"].orEmpty(); style = it.attributes["s"]?.toIntOrNull() ?: 0; at = it.attributes["r"].orEmpty() }
                    "v", "t" -> into = value
                    "f" -> into = formula
                }
                is Xml.Close -> when (it.name) {
                    "v", "t", "f" -> into = null
                    "c" -> {
                        val raw = value.toString()
                        val shown = when {
                            type == "s" -> raw.trim().toIntOrNull()?.let(strings::getOrNull) ?: raw
                            type == "b" -> if (raw == "1") "TRUE" else "FALSE"
                            type.isEmpty() || type == "n" -> dates[style]?.let { time -> date(raw, time, from1904) } ?: raw
                            else -> raw
                        }.replace(Regex("\\s+"), " ")
                        // Each with its place, so the model can say which cell it means.
                        if (shown.isNotEmpty() || formula.isNotEmpty()) cells += "$at: $shown" + if (formula.isEmpty()) "" else " (=${formula.toString().trim()})"
                    }
                    "row" -> if (cells.isNotEmpty() && out.length <= limit) out.append(cells.joinToString(" | ")).append('\n')
                }
                is Xml.Text -> into?.append(it.text)
            }
        }
    }

    /** Which cell styles show a number as a date, and whether with the time. */
    private fun dateStyles(): Map<Int, Boolean> {
        val formats = HashMap<Int, String>()
        val found = HashMap<Int, Boolean>()
        var inCells = false
        var count = 0
        read("xl/styles.xml") {
            when (it) {
                is Xml.Open -> when (it.name) {
                    "numFmt" -> it.attributes["numFmtId"]?.toIntOrNull()?.let { id -> formats[id] = it.attributes["formatCode"].orEmpty() }
                    "cellXfs" -> inCells = true
                    "xf" -> if (inCells) {
                        val id = it.attributes["numFmtId"]?.toIntOrNull() ?: 0
                        val code = formats[id]?.replace(Regex("\"[^\"]*\"|\\[[^\\]]*]|\\\\."), "")?.lowercase()
                        if (id in 14..17 || (code != null && code.any { c -> c in "yd" })) found[count] = code?.contains('h') == true
                        if (id == 22) found[count] = true
                        count++
                    }
                }
                is Xml.Close -> if (it.name == "cellXfs") inCells = false
                is Xml.Text -> Unit
            }
        }
        return found
    }

    private fun date(raw: String, time: Boolean, from1904: Boolean): String? {
        val days = raw.toDoubleOrNull()?.takeIf { it > 0 && it < 2_958_466 } ?: return null
        // Excel believes 1900 was a leap year.
        val start = if (from1904) LocalDateTime.of(1904, 1, 1, 0, 0) else LocalDateTime.of(1899, 12, if (days < 60) 31 else 30, 0, 0)
        val at = start.plusSeconds(Math.round(days * 86_400))
        return if (time) at.toString().replace('T', ' ') else at.toLocalDate().toString()
    }

    // PowerPoint

    fun slides(): String {
        val links = links("ppt/presentation.xml")
        val order = mutableListOf<String>()
        read("ppt/presentation.xml") { if (it is Xml.Open && it.name == "sldId") it.attributes.entries.firstOrNull { a -> a.key.endsWith(":id") }?.let { a -> links[a.value] }?.let(order::add) }
        return order.mapIndexed { i, slide ->
            val notes = links(slide).values.firstOrNull { "/notesSlides/" in "/$it" }?.let { words(it, notes = true) }.orEmpty()
            "[Slide ${i + 1}]\n${words(slide)}" + if (notes.isEmpty()) "" else "\n[Notes]\n$notes"
        }.joinToString("\n\n")
    }

    private fun words(part: String, notes: Boolean = false): String {
        val out = StringBuilder()
        val line = StringBuilder()
        var inText = false
        var kind = ""
        read(part) {
            when (it) {
                is Xml.Open -> when (it.name) {
                    "sp" -> kind = ""
                    "ph" -> kind = it.attributes["type"].orEmpty()
                    "p" -> line.clear()
                    "t" -> inText = true
                    "br" -> line.append(' ')
                }
                is Xml.Close -> when (it.name) {
                    "t" -> inText = false
                    // Slide numbers and dates on the notes page say nothing.
                    "p" -> if (line.isNotBlank() && kind !in setOf("sldNum", "dt", "ftr") && (!notes || kind == "body")) out.append(line.toString().trim()).append('\n')
                }
                is Xml.Text -> if (inText) line.append(it.text)
            }
        }
        return out.toString().trim()
    }

    private companion object { const val MAX_UNPACKED = 80L * 1024 * 1024 }
}

/** What a model gets of a document: its words, or for a scan, pictures of its first pages. */
internal class ReadDocument(val text: String, val pages: List<ByteArray>) {
    val size: Long get() = text.length + pages.sumOf { it.size.toLong() }
}

/** Reads the documents in chats. Keeps the last few, because every turn of a chat needs them again. */
internal class Documents(private val store: ChatStore, private val pdf: PdfTools?) {
    private val known = object : LinkedHashMap<String, ReadDocument>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, ReadDocument>) = size > 4
    }

    @Synchronized
    fun read(file: Attachment): ReadDocument = known.getOrPut(file.id) {
        val bytes = store.readFile(file.id) ?: throw ChatException("\"${file.name}\" is no longer on this device.")
        val text = documentText(file.name, bytes, pdf).orEmpty()
        val scanned = text.isEmpty() && pdf != null && documentKind(bytes) == DocumentKind.PDF
        val pages = if (scanned) runCatching { pdf!!.pictures(bytes, MAX_SCANNED) }.getOrDefault(emptyList()) else emptyList()
        ReadDocument(if (pages.isEmpty()) text else "[A scan, with no text in it. ${if (pages.size == MAX_SCANNED) "Its first $MAX_SCANNED pages are" else "It's"} attached as pictures.]", pages)
    }

    private companion object { const val MAX_SCANNED = 10 }
}
