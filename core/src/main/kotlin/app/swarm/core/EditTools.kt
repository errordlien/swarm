package app.swarm.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Changes documents people already have, and keeps how they look. They're in
 * the chat, or in linked folders, where changing one asks first. Only there
 * when there's something for them to change, as they take a lot of explaining.
 * [keep] stores a file for the chat.
 */
internal fun editTools(pdf: PdfTools?, files: ChatFiles, keep: (MadeFile) -> Attachment, folders: Spots?): List<Tool> {
    fun chat(vararg endings: String) = files.list().any { it.name.substringAfterLast('.', "").lowercase() in endings }
    val words = folders != null || chat("docx", "docm", "dotx", "pptx", "pptm")
    val sheets = folders != null || chat("xlsx", "xlsm")
    val pdfs = pdf != null && (folders != null || chat("pdf"))
    if (!words && !sheets && !pdfs) return emptyList()

    // What each file was when the model last saw it: paragraph numbers are only good for that one.
    val seen = ConcurrentHashMap<String, String>()
    val kept = ConcurrentHashMap.newKeySet<String>()

    class Doc(val name: String, val key: String, val bytes: ByteArray, val spot: Spot? = null, val version: String? = null) {
        val mark = markOf(bytes)
        val ending = name.substringAfterLast('.', "").lowercase()
    }

    /** Whether the file itself would change, and not a copy in the chat. With another name it's a copy that was asked for. */
    fun inPlace(spot: Spot?, args: JsonObject) = spot != null && !spot.mount.readOnly && args.text("save_as").isNullOrBlank()

    suspend fun find(args: JsonObject): Doc {
        val path = args.text("path")?.takeIf { it.isNotBlank() && folders != null }
        if (path != null) {
            val spot = folders!!.of(path)
            val content = spot.mount.files.read(spot.path, MAX_DOCUMENT)
            return Doc(spot.path.substringAfterLast('/').substringAfterLast('\\'), spot.id, content.bytes, spot, content.version)
        }
        val typed = args.text("file_name") ?: throw ChatException("\"file_name\" is missing.")
        val file = files.find(typed) ?: throw ChatException("There's no file called \"$typed\" in this chat. It has: ${files.list().joinToString { it.name }.ifEmpty { "none" }}.")
        return Doc(file.name, "\n${file.name.lowercase()}", files.bytes(file.name) ?: throw ChatException("\"$typed\" isn't on this device."))
    }

    fun kind(doc: Doc): DocumentKind = documentKind(doc.bytes) ?: throw ChatException(
        if (doc.bytes.size > 8 && doc.bytes[0] == 0xD0.toByte() && doc.bytes[1] == 0xCF.toByte()) "\"${doc.name}\" is from before 2007 or needs a password to open. Ask the person to open it in Office and save it as .docx, .xlsx or .pptx without one."
        else "\"${doc.name}\" isn't a Word, Excel, PowerPoint or PDF file.",
    )

    suspend fun <T> work(doc: Doc, work: () -> T): T = runInterruptible(Dispatchers.Default) {
        fun cant(why: String, e: Throwable): Nothing = throw ChatException("Couldn't do that with \"${doc.name}\". $why", e)
        try { work() } catch (e: ChatException) { throw e }
        catch (e: OutOfMemoryError) { cant("It's too big for this device.", e) }
        catch (e: StackOverflowError) { cant("It may be damaged.", e) }
        catch (e: InterruptedException) { throw e }
        catch (e: Exception) { cant("It may be damaged, or need a password.", e) }
    }

    /** Puts the changed file where it belongs, and says what was done. */
    suspend fun done(doc: Doc, args: JsonObject, bytes: ByteArray, said: String): ToolResult {
        val mime = MACROS[doc.ending] ?: documentKind(bytes)!!.mime
        if (inPlace(doc.spot, args)) {
            val spot = doc.spot!!
            // Nobody can undo this in Word, so they get what it was, and before it's gone.
            val first = doc.key !in kept
            val old = if (first) try {
                withContext(Dispatchers.IO) { keep(MadeFile(doc.name.substringBeforeLast('.') + " (before)." + doc.ending, mime, doc.bytes)) }
            } catch (e: IOException) {
                throw ChatException("Nothing was changed, as the file as it is now couldn't be kept in the chat first: ${e.message ?: e::class.simpleName}", e)
            } else null
            spot.mount.files.write(spot.path, bytes, doc.version)
            seen[doc.key] = markOf(bytes)
            kept += doc.key
            return ToolResult("Changed ${spot.shown}.${if (first) " The person can get the file as it was before from the chat." else ""}\n$said", kept = listOfNotNull(old))
        }
        val name = args.text("save_as")?.takeIf { it.isNotBlank() }?.let { madeName(it, doc.ending) } ?: doc.name
        seen["\n${name.lowercase()}"] = markOf(bytes)
        return ToolResult("Made the changed \"$name\". The person can open and save it from the chat. The one they had is as it was.\n$said", files = listOf(MadeFile(name, mime, bytes)))
    }

    fun edits(args: JsonObject): List<Edit> {
        val all = args.list("edits").filterIsInstance<JsonObject>().ifEmpty { listOfNotNull(args["edits"] as? JsonObject) }
        if (all.isEmpty()) throw ChatException("There were no edits.")
        if (all.size > MAX_EDITS) throw ChatException("That's too many edits at once. Make $MAX_EDITS at a time.")
        return all.mapIndexed { i, it -> Edit(i + 1, it) }
    }

    val target = buildList {
        add("file_name" to "Name of a file in this chat")
        if (folders != null) add("path" to if (folders.named) "Instead of file_name, for a file in a linked folder: its path, starting with the folder's name" else "Instead of file_name, for a file in the working folder: its path")
    }
    val saveAs = "save_as" to "Another name for the changed file. Optional. A file in a folder then stays as it was, and the changed copy goes in the chat."
    fun strings(vararg fields: Pair<String, String>) = fields.joinToString(",\n") { (name, about) -> "${JsonPrimitive(name)}:{\"type\":\"string\",\"description\":${JsonPrimitive(about)}}" }
    fun tool(name: String, title: String, about: String, more: String, changes: Boolean, run: suspend (JsonObject) -> ToolResult): Tool {
        fun spot(args: JsonObject) = if (args.text("path").isNullOrBlank()) null else folders?.orNull(args.text("path"))
        val fields = strings(*(if (changes) target + saveAs else target).toTypedArray())
        return Tool(
            name, title, about, parse("{\"type\":\"object\",\"properties\":{$fields${if (more.isEmpty()) "" else ",\n$more"}},\"required\":[${if (folders == null) "\"file_name\"" else ""}]}") as JsonObject,
            asks = changes && folders != null, extra = true,
            // A copy in the chat changes nothing of theirs.
            known = { args -> folders == null || args.text("path").isNullOrBlank() || spot(args).let { it != null && !inPlace(it, args) } },
            covers = { args -> spot(args)?.mount?.key.orEmpty() }, about = { args -> if (changes && folders?.named == true) spot(args)?.mount?.where else null },
        ) { args ->
            try { run(args) } catch (e: ChatException) { ToolResult(e.message!!, failed = true) } catch (e: IOException) { ToolResult("That didn't work: ${e.message ?: e::class.simpleName}", failed = true) }
        }
    }

    suspend fun office(args: JsonObject, wanted: Set<DocumentKind>, instead: String): ToolResult {
        val doc = find(args)
        val kind = kind(doc)
        if (kind !in wanted) throw ChatException("\"${doc.name}\" is a ${kind.label}. Use $instead.")
        val edits = edits(args)
        val known = seen[doc.key]
        val numbers = kind != DocumentKind.SHEET && edits.any { e -> !e.what.endsWith("_slide") && listOf("at", "to", "after", "before", "like").any { e.text(it) != null } } || edits.any { it.text("picture") != null }
        if (known != null && known != doc.mark) throw ChatException("\"${doc.name}\" has changed since you opened it. Open it again with open_document, then redo your edits.")
        if (numbers && known == null) throw ChatException("Open \"${doc.name}\" with open_document first. It gives the paragraphs and pictures the numbers to use here.")
        val (bytes, said) = work(doc) {
            val file = OfficePackage(doc.bytes)
            val said = when (kind) {
                DocumentKind.WORD -> WordEdit(file, files::bytes).make(edits)
                DocumentKind.SLIDES -> SlidesEdit(file, files::bytes).make(edits)
                else -> SheetsEdit(file, files::bytes).make(edits) + "Excel works out the formulas when the file is opened, so there are no new results to read here yet."
            }
            file.finish() to said + listOfNotNull(if (file.signed) "It was signed, and the signature no longer counts. Tell the person." else null)
        }
        return done(doc, args, bytes, said.joinToString("\n")).also { if (kind != DocumentKind.SHEET || edits.any { e -> e.text("picture") != null }) seen.remove(if (inPlace(doc.spot, args)) doc.key else "\n${it.files.first().name.lowercase()}") }
    }

    return listOfNotNull(
        tool(
            "open_document", "Look inside a document",
            "Shows what's in a Word, PowerPoint, Excel or PDF file and how it's put together: numbered paragraphs with their styles, headers, notes and tables; sheets, tables and merged cells; pictures, with numbers and what they're of; or a PDF's form fields. Use it before editing a file.",
            "\"from\":{\"type\":\"integer\",\"description\":\"Where to go on from in a long one. Optional.\"}", false,
        ) { args ->
            val doc = find(args)
            val kind = kind(doc)
            val from = maxOf(1, args.text("from")?.toDoubleOrNull()?.toInt() ?: 1)
            val shown = work(doc) {
                when (kind) {
                    DocumentKind.WORD -> WordEdit(OfficePackage(doc.bytes)).run { listOf(show(from), showPictures()).filter { it.isNotEmpty() }.joinToString("\n\n") }
                    DocumentKind.SLIDES -> SlidesEdit(OfficePackage(doc.bytes)).run { listOf(show(from), showPictures()).filter { it.isNotEmpty() }.joinToString("\n\n") }
                    DocumentKind.SHEET -> lines(SheetsEdit(OfficePackage(doc.bytes)).run { about() + showPictures().let { if (it.isEmpty()) "" else "\n$it" } } + "\n\n" + documentText(doc.name, doc.bytes, pdf)!!, from)
                    DocumentKind.PDF -> {
                        val fields = (pdf ?: throw ChatException("This device can't read PDFs.")).fields(doc.bytes)
                        val form = if (fields.isEmpty()) "It has no form to fill in.\n\n" else fields.joinToString("\n", "Form fields:\n", (if (fields.size >= MAX_FIELDS) "\n[Only the first $MAX_FIELDS are shown. Tell the person.]" else "") + "\n\n") { f ->
                            "- ${f.name}${if (f.about.isEmpty() || f.about == f.name) "" else " (${f.about.take(200)})"}: ${f.value.ifEmpty { "[empty]" }.take(300)}${if (f.options.isEmpty()) "" else ". One of: ${f.options.take(50).joinToString()}"}${if (f.locked) ". Can't be changed" else ""}"
                        }
                        lines("${pdf.count(doc.bytes)} pages. $form" + documentText(doc.name, doc.bytes, pdf)!!, from)
                    }
                }
            }
            seen[doc.key] = doc.mark
            ToolResult(shown)
        },
        tool(
            "look_at_pictures", "Look at a document's pictures",
            "Shows you the pictures in a Word, PowerPoint or Excel file, or the pages of a PDF, if you can see pictures. Use it before you say what one shows, and before swapping one. The words around pictures come from open_document.",
            "\"pictures\":{\"type\":\"array\",\"items\":{\"type\":\"integer\"},\"description\":\"Their numbers from open_document, or a PDF's pages. Leave out for the first ones.\"}", false,
        ) { args ->
            val doc = find(args)
            val kind = kind(doc)
            val numbers = args.list("pictures").mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()?.toInt() }.distinct()
            val (looks, not) = work(doc) {
                when (kind) {
                    DocumentKind.WORD -> WordEdit(OfficePackage(doc.bytes)).looks(numbers)
                    DocumentKind.SLIDES -> SlidesEdit(OfficePackage(doc.bytes)).looks(numbers)
                    DocumentKind.SHEET -> SheetsEdit(OfficePackage(doc.bytes)).looks(numbers)
                    DocumentKind.PDF -> {
                        val reader = pdf ?: throw ChatException("This device can't read PDFs.")
                        val count = reader.count(doc.bytes)
                        val wanted = numbers.ifEmpty { (1..count).toList() }
                        val here = wanted.filter { it in 1..count }.take(MAX_PAGES)
                        val some = if (here.isEmpty()) emptyList() else reader.pictures(reader.arrange(listOf(doc.bytes), here.map { PdfPick(0, it - 1) }), here.size)
                        some.mapIndexed { i, page -> Look("page ${here[i]}", "image/jpeg", page) } to wanted - here.take(some.size).toSet()
                    }
                }
            }
            if (looks.isEmpty()) return@tool ToolResult("There's nothing there that can be shown.", failed = true)
            ToolResult("To look at: ${looks.joinToString { it.name }}." + if (not.isEmpty()) "" else " Not shown, as there are too many, or they aren't there or aren't ordinary pictures: ${not.take(50).joinToString()}${if (not.size > 50) " and more" else ""}.", looks = looks)
        },
        if (words) tool(
            "edit_document", "Change a document",
            "Changes a Word or PowerPoint file and keeps its formatting. Prefer it to making the file again. Edits happen in order, and if one fails none are made. What each can do:\n" +
                "replace: swap the words in find for those in with. Set all for every place, or at for one paragraph.\n" +
                "rewrite: make paragraph at say text.\n" +
                "insert: add text after or before a paragraph, one paragraph for each line. It looks like its neighbour, or like paragraph like, or has a Word style.\n" +
                "delete: take out paragraph at, or at up to to.\n" +
                "insert_row: add a row to a table, after or before the row paragraph after or before is in, with cells. delete_row: take out the row that at is in.\n" +
                "format: change the look of paragraph at, or of the words in find.\n" +
                "add_slide: copy slide like to after slide after, and put texts in its boxes, title first. Pick one whose layout suits. delete_slide and move_slide: slide, and after (0 for the front).\n" +
                PICTURES +
                "add_picture: put image in, on its own line after or before a paragraph, width cm wide. On a slide say slide, left, top and width instead.\n" +
                "Paragraph and picture numbers come from open_document and stay as they were throughout one call. Text is plain, not Markdown. It can't change charts or SmartArt.",
            EDITS.replace("FIELDS", WORDS), true,
        ) { args -> office(args, setOf(DocumentKind.WORD, DocumentKind.SLIDES), "edit_spreadsheet or edit_pdf") } else null,
        if (sheets) tool(
            "edit_spreadsheet", "Change a spreadsheet",
            "Changes an Excel file and keeps its formatting, formulas, charts and everything else. Prefer it to making the file again. Edits happen in order, so each finds the cells where the ones before left them, and if one fails none are made. What each can do:\n" +
                "set: put value in cell, or rows of values with cell as the top left. A cell keeps its look. null leaves one alone and \"\" empties it. Dates are like 2026-12-30, formulas like =SUM(B2:B9).\n" +
                "replace: swap the words in find for those in with, in text cells. Set all for every cell.\n" +
                "insert_rows: add rows after row after (0 for the top), starting in column. Everything below moves down, and formulas, charts and tables that ended there take them in. They look like row after, or like row like. Leave a cell null to get the formula from that row. To add to a list, use this and not set.\n" +
                "insert_columns: add count columns after column after. Fill them in with set. delete_rows and delete_columns: at, or at up to to.\n" +
                "format: change the look of cells.\n" +
                "add_sheet: a new sheet with rows.\n" +
                PICTURES +
                "It can't make charts or pivot tables, or add pictures.",
            EDITS.replace("FIELDS", CELLS), true,
        ) { args -> office(args, setOf(DocumentKind.SHEET), "edit_document or edit_pdf") } else null,
        if (pdfs) tool(
            "edit_pdf", "Change a PDF",
            "Fills in a PDF's form, or picks, reorders, turns and joins pages. The words already on a page can't be changed: a PDF has no paragraphs, only letters at fixed places. For that, ask for the file it was made from, or offer to make a new document from its text, which won't look the same.",
            PAGES, true,
        ) { args ->
            val doc = find(args)
            if (kind(doc) != DocumentKind.PDF) throw ChatException("\"${doc.name}\" isn't a PDF.")
            val fields = (args["fields"] as? JsonObject ?: args.text("fields")?.let(::parse) as? JsonObject)?.mapValues { (_, value) -> (value as? JsonPrimitive)?.contentOrNull.orEmpty() }.orEmpty()
            val picks = args.list("pages").filterIsInstance<JsonObject>()
            if (fields.isEmpty() && picks.isEmpty()) throw ChatException("There was nothing to change. Give fields or pages.")
            // Two files can have one name, in the chat and in a folder.
            val others = LinkedHashMap<String, ByteArray>()
            val at = HashMap<String, Int>()
            picks.mapNotNull { it.text("file") }.filter { it.isNotBlank() }.distinct().forEach { name ->
                val inChat = files.find(name) != null && (folders == null || name.none { it == '/' || it == '\\' })
                if (!inChat && name.equals(doc.name, ignoreCase = true)) return@forEach
                val other = find(JsonObject(mapOf((if (folders != null && !inChat) "path" else "file_name") to JsonPrimitive(name))))
                if (other.key == doc.key) return@forEach
                if (kind(other) != DocumentKind.PDF) throw ChatException("\"$name\" isn't a PDF.")
                others[other.key] = other.bytes
                at[name] = others.keys.indexOf(other.key) + 1
            }
            if (doc.bytes.size + others.values.sumOf { it.size.toLong() } > 2 * MAX_DOCUMENT) throw ChatException("Those files are too big to join on this device.")
            val said = mutableListOf<String>()
            val bytes = work(doc) {
                var now = doc.bytes
                if (fields.isNotEmpty()) { now = pdf!!.fill(now, fields); said += "Filled in ${fields.size} ${if (fields.size == 1) "field" else "fields"}." }
                if (picks.isNotEmpty()) {
                    val all = listOf(now) + others.values
                    val counts = all.map(pdf!!::count)
                    val pages = picks.flatMap { pick ->
                        val file = pick.text("file")?.let(at::get) ?: 0
                        val turn = pick.text("turn")?.toDoubleOrNull()?.toInt() ?: 0
                        if (turn % 90 != 0) throw ChatException("\"turn\" should be 90, 180 or 270.")
                        pageNumbers(pick.text("pages").orEmpty(), counts[file]).map { PdfPick(file, it - 1, turn) }
                    }
                    if (pages.size > 2_000) throw ChatException("That's too many pages.")
                    now = pdf.arrange(all, pages)
                    said += "It now has ${pages.size} ${if (pages.size == 1) "page" else "pages"}."
                    if (others.isNotEmpty() || pages.distinctBy { it.page }.size < pages.size) said += "Forms and bookmarks don't come along when pages are joined or repeated."
                    else if (pages.size < counts[0]) said += "The pages left out are gone from it for good, with their form fields and bookmarks."
                }
                now
            }
            done(doc, args, bytes, said.joinToString("\n"))
        } else null,
    )
}

/** As much as fits of [text] from line [from]. */
private fun lines(text: String, from: Int): String {
    val all = text.lines()
    val out = StringBuilder()
    var at = from - 1
    while (at < all.size && (out.length + all[at].length < WordsEdit.MAX_SHOWN || at == from - 1)) out.append(all[at++].take(WordsEdit.MAX_SHOWN)).append('\n')
    if (at < all.size) out.append("[There's more. Open it again with from set to ${at + 1}.]")
    return out.toString().trim()
}

/** The pages meant by "1-3, 7, 9-", or all of them. */
internal fun pageNumbers(text: String, count: Int): List<Int> {
    if (text.isBlank() || text.trim().equals("all", ignoreCase = true)) return (1..count).toList()
    return text.split(',').filter { it.isNotBlank() }.flatMap { part ->
        val ends = part.trim().split('-', '–').map { it.trim() }
        fun wrong(): Nothing = throw ChatException("\"$part\" isn't pages of a file with $count. Write them like 1-3, 7.")
        val from = ends[0].toIntOrNull() ?: wrong()
        val to = if (ends.size == 1) from else if (ends[1].isEmpty()) count else ends[1].toIntOrNull() ?: wrong()
        if (ends.size > 2 || from !in 1..count || to !in 1..count) wrong()
        if (from <= to) (from..to).toList() else (from downTo to).toList()
    }
}

private fun markOf(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

private const val MAX_EDITS = 200
private const val MAX_PAGES = 10
private const val PICTURES = "swap_picture: put image, a PNG or JPEG in this chat by its name (also one you just made), in place of picture. It keeps the place and size. Set all if it's used in several places. about says what it shows. delete_picture: take out picture.\n"
private val MACROS = mapOf(
    "docm" to "application/vnd.ms-word.document.macroEnabled.12", "xlsm" to "application/vnd.ms-excel.sheet.macroEnabled.12", "pptm" to "application/vnd.ms-powerpoint.presentation.macroEnabled.12",
    "dotx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.template",
)

private const val EDITS = """"edits":{"type":"array","items":{"type":"object","properties":{FIELDS,
"bold":{"type":"boolean"},"italic":{"type":"boolean"},"underline":{"type":"boolean"},"strike":{"type":"boolean"},
"color":{"type":"string","description":"Of the letters, like 1F3A5F"},"fill":{"type":"string","description":"Behind them, like FFFF00"},
"size":{"type":"number","description":"In points"},"font":{"type":"string"},"align":{"type":"string","enum":["left","center","right","justify"]}},"required":["do"]}}"""
private const val WORDS = """"do":{"type":"string","enum":["replace","rewrite","insert","delete","insert_row","delete_row","format","add_slide","delete_slide","move_slide","add_picture","swap_picture","delete_picture"]},
"at":{"type":"integer"},"to":{"type":"integer"},"after":{"type":"integer"},"before":{"type":"integer"},"like":{"type":"integer"},"slide":{"type":"integer"},
"find":{"type":"string","description":"Exact words, within one paragraph"},"with":{"type":"string"},"all":{"type":"boolean"},"text":{"type":"string"},
"cells":{"type":"array","items":{"type":"string"}},"texts":{"type":"array","items":{"type":["string","null"]},"description":"One for each box, a line for each bullet. null keeps what it says."},
"style":{"type":"string","description":"A Word style, like Heading 2"},"picture":{"type":"integer"},"image":{"type":"string"},"about":{"type":"string"},
"left":{"type":"number"},"top":{"type":"number"},"width":{"type":"number","description":"In cm, as are left and top"}"""
private const val CELLS = """"do":{"type":"string","enum":["set","replace","insert_rows","delete_rows","insert_columns","delete_columns","format","add_sheet","swap_picture","delete_picture"]},
"sheet":{"type":"string","description":"Its name. Can be left out if there's only one."},"cell":{"type":"string","description":"Like B4"},"value":{"type":["string","number","boolean","null"]},
"rows":{"type":"array","items":{"type":"array","items":{"type":["string","number","boolean","null"]}}},"cells":{"type":"string","description":"Like B2:D9, B:B or 3:3"},
"after":{"type":["integer","string"],"description":"A row's number or a column's letter"},"at":{"type":["integer","string"]},"to":{"type":["integer","string"]},"like":{"type":["integer","string"]},
"column":{"type":"string","description":"Letter of the column new rows start in. A unless you say."},"count":{"type":"integer"},
"find":{"type":"string"},"with":{"type":"string"},"all":{"type":"boolean"},"picture":{"type":"integer"},"image":{"type":"string"},"about":{"type":"string"},
"number":{"type":"string","description":"How to show numbers: date, time, currency, percent, number, whole, text, or a code of Excel's like 0.000"}"""
private const val PAGES = """"fields":{"type":"object","description":"Answers by field name, from open_document, one of its choices where it has some. For a box to tick, yes or no.","additionalProperties":{"type":"string"}},
"pages":{"type":"array","description":"Which pages the result has, in order. Leave out to keep them all.","items":{"type":"object","properties":{
"file":{"type":"string","description":"Another PDF to take them from. Optional."},"pages":{"type":"string","description":"Like 1-3, 7 or all"},"turn":{"type":"integer","description":"90, 180 or 270 degrees clockwise. Optional."}}}}"""
