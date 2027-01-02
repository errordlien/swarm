package app.swarm.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.doubleOrNull

/** The files in a chat, which tools know by name. Of two with the same name, the newest counts. */
internal class ChatFiles(files: List<Attachment>, private val read: (String) -> ByteArray?) {
    private val all = files.filterTo(mutableListOf()) { !it.isScreen }

    fun add(file: Attachment) { if (!file.isScreen) synchronized(all) { all += file } }

    fun find(name: String): Attachment? = synchronized(all) {
        val wanted = name.trim().substringAfterLast('/')
        all.lastOrNull { it.name == wanted } ?: all.lastOrNull { it.name.equals(wanted, ignoreCase = true) }
    }

    fun bytes(name: String): ByteArray? = find(name)?.let { read(it.id) }

    fun list(): List<Attachment> = synchronized(all) { all.reversed().distinctBy { it.name.lowercase() }.reversed() }
}

/** A safe name with this [ending], from one a model made up. */
internal fun madeName(typed: String, ending: String): String {
    val base = typed.substringAfterLast('/').substringAfterLast('\\').replace(Regex("[^\\p{L}\\p{M}\\p{N} ._()+,&'-]"), "").trim().trimStart('.').take(100)
    val clean = if (base.endsWith(".$ending", ignoreCase = true)) base.dropLast(ending.length + 1) else base
    return clean.trimEnd('.', ' ').ifEmpty { "Document" } + ".$ending"
}

internal fun JsonObject.list(name: String): List<JsonElement> = when (val value = get(name)) {
    is JsonArray -> value
    // Some models write lists as text.
    is JsonPrimitive -> parse(value.content) as? JsonArray ?: emptyList()
    else -> emptyList()
}

private const val MAX_SLIDES = 200

/** Makes documents people can open in Word, Excel and PowerPoint, on this device and without anything else. */
internal fun makeTools(pdf: PdfTools?, files: ChatFiles): List<Tool> {
    val name = Triple("file_name", "string", "What to call the file")
    val pictures = "Pictures already in this chat can go in with ![what it shows](file name), on a line of their own."
    suspend fun make(work: () -> ToolResult) = runInterruptible(Dispatchers.Default) { work() }
    fun made(name: String, kind: DocumentKind, bytes: ByteArray, note: String = "") =
        ToolResult("Made \"$name\". The person can open and save it from the chat.$note", files = listOf(MadeFile(name, kind.mime, bytes)))
    return listOf(
        Tool(
            "make_document", if (pdf != null) "Make a Word document or PDF" else "Make a Word document",
            "Makes a ${if (pdf != null) "Word (.docx) or PDF" else "Word (.docx)"} file from Markdown, with headings, lists, tables, links and code. Use it when the person wants a file to send, print or keep. To change one, use edit_document if you have it, which keeps how it looks. Otherwise make it again in full under the same name. $pictures",
            schema(name.copy(third = "What to call it, ending in .docx" + if (pdf != null) " or .pdf" else ""), Triple("markdown", "string", "Everything in the document, starting with its title as a # heading")),
            asks = false, extra = true,
        ) { args ->
            val typed = args.text("file_name").orEmpty()
            val text = args.text("markdown")?.takeIf { it.isNotBlank() } ?: return@Tool ToolResult("There was nothing to put in it.", failed = true)
            make {
                val blocks = parseMarkdown(text)
                val title = blocks.firstNotNullOfOrNull { (it as? Block.Heading)?.text } ?: typed.substringBeforeLast('.')
                if (typed.endsWith(".pdf", ignoreCase = true)) {
                    val canvas = (pdf ?: throw ChatException("This device can't make PDFs. Make a .docx instead.")).canvas()
                    canvas.use {
                        val pages = PdfPages(it, files::bytes)
                        val bytes = pages.write(blocks, title)
                        made(madeName(typed, "pdf"), DocumentKind.PDF, bytes, if (pages.missing.isEmpty()) "" else " It shows ? for ${pages.missing.joinToString(" ")}, which its fonts don't have. A Word document can show them.")
                    }
                } else {
                    made(madeName(typed, "docx"), DocumentKind.WORD, wordFile(blocks, title, files::bytes))
                }
            }
        },
        Tool(
            "make_spreadsheet", "Make a spreadsheet",
            "Makes an Excel (.xlsx) file. Cells can hold text, numbers, dates like 2026-12-30, and formulas like =SUM(B2:B9). Use formulas for anything worked out from other cells, so it stays right when they change.",
            parse(SHEETS) as JsonObject, asks = false, extra = true,
        ) { args ->
            val sheets = args.list("sheets").filterIsInstance<JsonObject>().map { sheet ->
                Sheet(
                    sheet.text("name").orEmpty(),
                    sheet.list("rows").map { row -> (row as? JsonArray)?.map(::cell) ?: listOf(cell(row)) },
                    sheet.list("formats").map { (it as? JsonPrimitive)?.content.orEmpty() },
                    sheet.text("header") != "false",
                )
            }
            if (sheets.all { it.rows.isEmpty() }) return@Tool ToolResult("There were no rows to put in it.", failed = true)
            make {
                val called = madeName(args.text("file_name").orEmpty(), "xlsx")
                made(called, DocumentKind.SHEET, sheetFile(sheets, called.substringBeforeLast('.')))
            }
        },
        Tool(
            "make_slides", "Make a presentation",
            "Makes a widescreen PowerPoint (.pptx) file. The first slide is the title slide: give it a short line instead of bullets. After that keep each slide to one idea and a few short bullets, with the detail in its notes. A slide can have a Markdown table. $pictures A picture goes beside the text.",
            parse(SLIDES) as JsonObject, asks = false, extra = true,
        ) { args ->
            val slides = args.list("slides").filterIsInstance<JsonObject>().map { Slide(it.text("title").orEmpty(), it.text("body").orEmpty(), it.text("notes").orEmpty()) }
            if (slides.isEmpty()) return@Tool ToolResult("There were no slides to put in it.", failed = true)
            if (slides.size > MAX_SLIDES) return@Tool ToolResult("That's too many slides. Keep it under $MAX_SLIDES.", failed = true)
            make {
                val called = madeName(args.text("file_name").orEmpty(), "pptx")
                val accent = args.text("colour")?.trim()?.removePrefix("#")?.uppercase()?.takeIf { Regex("[0-9A-F]{6}").matches(it) } ?: "E0A526"
                made(called, DocumentKind.SLIDES, slidesFile(slides, slides.first().title.ifEmpty { called }, accent, files::bytes))
            }
        },
    )
}

private fun cell(value: JsonElement): Any? = when (value) {
    is JsonNull -> null
    is JsonPrimitive -> if (value.isString) value.content else value.booleanOrNull ?: value.longOrNull ?: value.doubleOrNull ?: value.content
    else -> value.toString()
}

private const val SHEETS = """{"type":"object","properties":{
"file_name":{"type":"string","description":"What to call it, ending in .xlsx"},
"sheets":{"type":"array","description":"One or more sheets","items":{"type":"object","properties":{
"name":{"type":"string","description":"The sheet's name"},
"rows":{"type":"array","description":"Rows from the top, each a list of cells from the left. The first row is the headings.","items":{"type":"array","items":{"type":["string","number","boolean","null"]}}},
"formats":{"type":"array","description":"How to show each column, from the left: date, currency, percent, number, whole or text. Leave blank for ordinary.","items":{"type":"string"}},
"header":{"type":"boolean","description":"False if the first row isn't headings"}},"required":["name","rows"]}}},"required":["file_name","sheets"]}"""

private const val SLIDES = """{"type":"object","properties":{
"file_name":{"type":"string","description":"What to call it, ending in .pptx"},
"colour":{"type":"string","description":"Accent colour, like #2E86AB. Optional."},
"slides":{"type":"array","items":{"type":"object","properties":{
"title":{"type":"string"},
"body":{"type":"string","description":"Markdown"},
"notes":{"type":"string","description":"What to say, for the presenter. Optional."}},"required":["title","body"]}}},"required":["file_name","slides"]}"""
