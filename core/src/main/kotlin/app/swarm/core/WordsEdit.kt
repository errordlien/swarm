package app.swarm.core

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One change a model asked for, and what goes wrong with it in words it can act on. */
internal class Edit(val number: Int, val json: JsonObject) {
    val what = text("do")?.trim()?.lowercase()?.replace(' ', '_').orEmpty()
    fun text(name: String): String? = json.text(name)?.replace("\r\n", "\n")
    fun need(name: String): String = text(name) ?: wrong("\"$name\" is missing")
    fun number(name: String): Int? = text(name)?.trim()?.let { it.toDoubleOrNull()?.takeIf { n -> n % 1.0 == 0.0 && n in -1e9..1e9 }?.toInt() ?: wrong("\"$name\" should be a whole number") }
    fun yes(name: String): Boolean? = text(name)?.lowercase()?.let { when (it) { "true" -> true; "false" -> false; else -> null } }
    fun wrong(why: String): Nothing = throw ChatException("Edit $number ($what) didn't work: $why. Nothing was changed.")
}

/** How words should look, from an edit. */
internal class Looks(edit: Edit) {
    val bold = edit.yes("bold")
    val italic = edit.yes("italic")
    val underline = edit.yes("underline")
    val strike = edit.yes("strike")
    val colour = edit.text("color")?.let { colour(it) ?: edit.wrong("\"color\" should be six hex digits, like 1F3A5F") }
    val fill = edit.text("fill")?.let { colour(it) ?: edit.wrong("\"fill\" should be six hex digits, like FFFF00") }
    val size = edit.text("size")?.let { it.trim().removeSuffix("pt").trim().toDoubleOrNull()?.takeIf { n -> n in 1.0..400.0 } ?: edit.wrong("\"size\" should be a number of points") }
    val font = edit.text("font")?.trim()?.ifEmpty { null }
    val align = edit.text("align")?.lowercase()?.also { if (it !in setOf("left", "center", "right", "justify")) edit.wrong("\"align\" should be left, center, right or justify") }
    val letters get() = listOf(bold, italic, underline, strike, colour, fill, size, font).any { it != null }

    private companion object {
        val NAMED = mapOf("black" to "000000", "white" to "FFFFFF", "red" to "FF0000", "green" to "00B050", "blue" to "0070C0", "yellow" to "FFFF00", "orange" to "FFC000", "purple" to "7030A0", "grey" to "808080", "gray" to "808080")
        fun colour(text: String) = text.trim().removePrefix("#").let { NAMED[it.lowercase()] ?: it.uppercase().takeIf { c -> c.length == 6 && c.all { d -> d in "0123456789ABCDEF" } } }
    }
}

/** Changes the words of a Word or PowerPoint file, paragraph by paragraph. */
internal abstract class WordsEdit(protected val file: OfficePackage, protected val flavour: Flavour, private val find: (String) -> ByteArray?) {
    protected val pictures by lazy { PictureEdit(file, places.map { it.part }.plus(pictured()).distinct().map { it to whose(it) }, find) }
    /** Parts that can have pictures, even without any words. */
    protected abstract fun pictured(): List<String>
    /** What the model knows a part as. */
    protected abstract fun whose(part: String): String

    private fun showPictures(): String = pictures.show { pic -> generateSequence(pic.parent) { it.parent }.firstNotNullOfOrNull { e -> places.indexOfFirst { it.element === e }.takeIf { it >= 0 } }?.plus(1) }
    fun looks(numbers: List<Int>) = pictures.looks(numbers)

    /** [where] says what it's part of, for the model. */
    class Place(val part: String, val element: Element, val where: String, var gone: Boolean = false)

    /** Numbered from 1 for the model, in the order people read them. */
    protected val places = ArrayList<Place>()
    private var numbered = 0
    protected val said = mutableListOf<String>()

    protected fun line(place: Place) = Line(place.element, flavour)

    /** Everything that can be changed, with the numbers to say which. Goes on from paragraph [from]. */
    fun show(from: Int): String {
        // Once is enough, and both have to fit.
        val pictures = if (from <= 1) showPictures() else ""
        return words(from, MAX_SHOWN - pictures.length) + if (pictures.isEmpty()) "" else "\n\n$pictures"
    }

    private fun words(from: Int, room: Int): String {
        val out = StringBuilder()
        var part = ""
        for (i in maxOf(0, from - 1) until places.size) {
            val place = places[i]
            val title = heading(place)
            val text = line(place).text
            val pictures = place.element.all("pic", "imagedata").size.let { if (it == 0) "" else " [picture]" }
            val entry = (if (title != part) "\n$title\n" else "") + "[${i + 1}]${place.where.ifEmpty { null }?.let { " ($it)" }.orEmpty()} ${text.replace("\n", "\\n")}$pictures\n"
            if (out.length + entry.length > room && out.isNotEmpty()) return out.append("[There's more. Open it again with from set to ${i + 1}.]").toString().trim()
            part = title
            out.append(entry.take(room))
        }
        return out.toString().trim().ifEmpty { "It has no paragraphs from number $from on." }
    }

    protected abstract fun heading(place: Place): String
    protected abstract fun like(edit: Edit, anchor: Place, model: Place?): (String) -> Element
    protected open fun other(edit: Edit): String = edit.wrong("there's no such thing to do")

    protected fun spot(edit: Edit, name: String): Place? {
        val n = edit.number(name) ?: return null
        if (numbered == 0 || n !in 1..numbered) edit.wrong("there's no paragraph $n. They go from 1 to $numbered")
        return places[n - 1].also { if (it.gone) edit.wrong("an earlier edit took paragraph $n out") }
    }
    protected fun needSpot(edit: Edit, name: String): Place = spot(edit, name) ?: edit.wrong("\"$name\" is missing. It's the number of a paragraph, from open_document")

    protected open fun touch(place: Place) {
        file.change(place.part)
        // A copy of a text box for old versions of Word, which would go on saying the old thing.
        generateSequence(place.element.up("Choice")) { it.up("Choice") }.toList().forEach { choice -> choice.parent?.child("Fallback")?.remove() }
    }

    /** Makes every one of [edits], or throws and the file is not to be used. Returns what each did. */
    fun make(edits: List<Edit>): List<String> {
        numbered = places.size
        pictures
        edits.forEach { edit ->
            said += "${edit.number}. " + when (edit.what) {
                "replace" -> replace(edit)
                "rewrite" -> needSpot(edit, "at").let { place ->
                    val line = line(place)
                    val new = edit.need("text")
                    line.say(new)
                    touch(place)
                    "Paragraph ${edit.number("at")} now says: ${short(new)}"
                }
                "insert" -> insert(edit)
                "delete" -> delete(edit)
                "insert_row" -> insertRow(edit)
                "delete_row" -> deleteRow(edit)
                "format" -> format(edit)
                else -> pictures.make(edit) ?: other(edit)
            }
        }
        return said
    }

    /** Where [find] is: which paragraphs, and at which letters. */
    private fun search(edit: Edit, find: String): List<Pair<Place, List<Int>>> {
        if (find.isBlank()) edit.wrong("\"find\" is empty")
        if ('\n' in find) edit.wrong("\"find\" has to be within one paragraph. Use rewrite for more")
        val only = spot(edit, "at")
        val found = places.filter { !it.gone && (only == null || it === only) }.mapNotNull { place -> Line.places(line(place).text, find).ifEmpty { null }?.let { place to it } }
        val count = found.sumOf { it.second.size }
        if (count == 0) edit.wrong("\"${short(find)}\" isn't in ${if (only == null) "any one paragraph" else "that paragraph"}. Copy it exactly, or open the document to see its paragraphs")
        if (count > 1 && edit.yes("all") != true) edit.wrong("\"${short(find)}\" is there $count times. Set all to true to change every one, give the paragraph's number in at, or include more of what's around it")
        return found
    }

    private fun replace(edit: Edit): String {
        val find = edit.need("find")
        val new = edit.need("with")
        val found = search(edit, find)
        found.forEach { (place, at) ->
            val line = line(place)
            line.change(at.flatMap { start -> Line.differences(find, new, exact = true).map { Swap(it.from + start, it.to + start, it.new) } })
            touch(place)
        }
        val count = found.sumOf { it.second.size }
        return if (count == 1) "Now says: ${short(line(found.single().first).text)}" else "Replaced $count times."
    }

    private val added = HashMap<Element, HashSet<Element>>()

    /** [anchor], or the last of what earlier edits put right after it, so things come in the order they were asked for. */
    private fun behind(anchor: Element): Element {
        val mine = added[anchor] ?: return anchor
        var at = anchor
        while (true) at = at.parent!!.let { all -> all.children.subList(all.indexOf(at) + 1, all.children.size).firstOrNull { it is Element } }?.takeIf { it in mine } as Element? ?: return at
    }

    private fun insert(edit: Edit): String {
        val after = spot(edit, "after")
        val anchor = after ?: spot(edit, "before") ?: edit.wrong("say where, with the number of a paragraph in after or before")
        val make = like(edit, anchor, spot(edit, "like"))
        val new = edit.need("text").trimEnd('\n').split('\n').map(make)
        place(anchor, new, after != null)
        return "Added ${if (new.size == 1) "a paragraph" else "${new.size} paragraphs"}."
    }

    protected fun place(anchor: Place, new: List<Element>, after: Boolean) {
        var last: Element = behind(anchor.element)
        if (after) added.getOrPut(anchor.element) { HashSet() } += new
        new.forEach { p -> if (after) last = last.addAfter(p) else anchor.element.addBefore(p) }
        // At the end, so numbers the model has stay right.
        new.forEach { places += Place(anchor.part, it, anchor.where) }
        touch(anchor)
    }

    private fun delete(edit: Edit): String {
        val from = needSpot(edit, "at")
        val first = edit.number("at")!!
        val last = edit.number("to") ?: first
        if (last < first || last > numbered) edit.wrong("\"to\" should be the number of a paragraph after $first")
        if (from.part != places[last - 1].part) edit.wrong("paragraphs $first and $last are in different parts of it")
        val all = (first..last).map { places[it - 1] }.filter { !it.gone }
        check(edit, all)
        val linked = file.links(from.part).associateBy { it.id }
        val used = HashSet<String>()
        fun note(e: Element) { e.attributeNames().forEach { name -> e[name]?.takeIf { it in linked }?.let(used::add) }; e.elements.forEach(::note) }

        // A table goes with the last of its words, and not only what's in it.
        fun tables(place: Place) = generateSequence(place.element.up("tbl")) { it.up("tbl") }
        val going = all.toHashSet()
        val staying = places.filter { !it.gone && it.part == from.part && it !in going }.flatMapTo(HashSet()) { tables(it) }
        val tables = all.mapNotNull { place -> tables(place).lastOrNull { it !in staying }?.let { it to place } }.distinctBy { it.first }
        for ((table, place) in tables) {
            touch(place)
            val whole = table.up("graphicFrame") ?: table
            note(whole)
            loosen(whole)
            whole.remove()
        }
        val out = tables.mapTo(HashSet()) { it.first }
        all.forEach { place -> if (tables(place).any { it in out }) place.gone = true }
        val rest = all.filter { !it.gone }
        rest.forEach { note(it.element) }
        drop(edit, rest)

        // Pictures and such that only this had, so they aren't still in the file for anyone who looks.
        if (used.isNotEmpty()) {
            fun keep(e: Element) { e.attributeNames().forEach { name -> e[name]?.let(used::remove) }; e.elements.forEach(::keep) }
            keep(file.tree(from.part))
            val lost = used.mapNotNull(linked::get)
            if (lost.isNotEmpty()) { lost.forEach { it.element.remove() }; file.change(file.linksOf(from.part)); file.removeUnused(lost) }
        }
        return "Took out ${if (all.size == 1) "paragraph $first" else "${all.size} paragraphs"}${if (tables.isEmpty()) "" else if (tables.size == 1) ", and the table they were in" else ", and the tables they were in"}."
    }

    /** Throws if [all] can't be taken out together. */
    protected open fun check(edit: Edit, all: List<Place>) = Unit
    /** Leaves behind what [element] has that others need too, as it's about to go. */
    protected open fun loosen(element: Element) = Unit

    protected open fun drop(edit: Edit, all: List<Place>) = all.forEach { place ->
        touch(place)
        val inside = place.element.parent!!
        val blocks = inside.elements.filter { it.name in setOf("p", "tbl", "sdt") }
        // A cell or box needs one paragraph, and one after any table in it.
        val needed = inside.name != "body" && (blocks.count { it.name == "p" } == 1 || (blocks.last() === place.element && blocks[blocks.size - 2].name == "tbl"))
        if (needed) line(place).say("") else { place.element.remove(); place.gone = true }
    }

    // Tables

    private fun row(place: Place, edit: Edit) = place.element.up("tr") ?: edit.wrong("that paragraph isn't in a table")
    private fun Element.cells() = all("tc").filter { it.up("tr") === this }
    protected fun Element.rows() = all("tr").filter { it.up("tbl") === this }

    private fun insertRow(edit: Edit): String {
        val after = spot(edit, "after")
        val anchor = after ?: spot(edit, "before") ?: edit.wrong("say where, with the number of any paragraph in a row in after or before")
        val row = row(anchor, edit)
        val model = spot(edit, "like")?.let { row(it, edit) } ?: row
        if (model.up("tbl") !== row.up("tbl")) edit.wrong("\"like\" has to be in the same table")
        val said = (edit.json.list("cells")).map { if (it is JsonNull) "" else (it as? JsonPrimitive)?.content ?: it.toString() }
        val cells = model.cells()
        if (said.size > cells.size) edit.wrong("that row has ${cells.size} cells, and there were ${said.size} for it")
        val table = row.up("tbl")!!
        val rows = table.rows()
        val last = behind(row)
        val below = if (after != null) rows.getOrNull(rows.indexOfFirst { it === last } + 1) else row
        val new = model.copy()
        new.drop("paraId", "textId")
        new.child("trPr")?.elements?.filter { it.name in setOf("tblHeader", "ins", "del", "trPrChange") }?.forEach { it.remove() }
        new.child("extLst")?.remove()
        new.cells().forEachIndexed { i, cell ->
            val holder = cell.child("txBody") ?: cell
            val old = Line(cells[i].let { (it.child("txBody") ?: it).all("p") }.firstOrNull() ?: edit.wrong("that row is damaged"), flavour)
            holder.elements.filter { it.name !in setOf("tcPr", "bodyPr", "lstStyle") }.forEach { it.remove() }
            said.getOrElse(i) { "" }.split('\n').forEach { text -> val p = old.like(text); val at = holder.child("extLst"); if (at == null) holder.add(p) else at.addBefore(p); places += Place(anchor.part, p, anchor.where) }
        }
        // A cell that runs over several rows goes on through the new one, if there's more of it below.
        val under = below?.cells().orEmpty()
        val goesOn = new.cells().map { cell -> under.firstOrNull { place(it) == place(cell) }?.let { it["vMerge"] == "1" || it.child("tcPr")?.child("vMerge")?.let { m -> m["val"] != "restart" } == true } == true }
        new.cells().forEachIndexed { i, cell ->
            cell.child("tcPr")?.child("vMerge")?.let { if (goesOn[i]) it.drop("val") else it.remove() }
            if (flavour == Flavour.SLIDE) { cell["rowSpan"] = null; cell["vMerge"] = if (goesOn[i]) "1" else null }
        }
        if (flavour == Flavour.SLIDE) grown(table, rows, row, below, new["h"]?.toLongOrNull() ?: 0)
        if (after != null) { last.addAfter(new); added.getOrPut(row) { HashSet() } += new } else row.addBefore(new)
        touch(anchor)
        return "Added a row: ${short(said.joinToString(" | "))}"
    }

    /** Which column a cell starts in, as some take up several. */
    private fun place(cell: Element): Int {
        val row = cell.up("tr")!!.cells()
        return row.take(row.indexOfFirst { it === cell }).sumOf { it.child("tcPr")?.child("gridSpan")?.get("val")?.toIntOrNull() ?: 1 }
    }

    /** A slide's table says how tall it is, and how many rows each cell takes up. */
    private fun grown(table: Element, rows: List<Element>, row: Element, below: Element?, by: Long) {
        table.up("graphicFrame")?.child("xfrm")?.child("ext")?.let { ext -> ext["cy"]?.toLongOrNull()?.let { ext["cy"] = "${it + by}" } }
        below?.cells()?.forEachIndexed { i, cell ->
            if (cell["vMerge"] != "1") return@forEachIndexed
            val top = rows.take(rows.indexOfFirst { it === below }).lastOrNull { it.cells().getOrNull(i)?.get("vMerge") != "1" }?.cells()?.getOrNull(i)
            top?.get("rowSpan")?.toIntOrNull()?.let { top["rowSpan"] = "${it + 1}" }
        }
    }

    private fun deleteRow(edit: Edit): String {
        val place = needSpot(edit, "at")
        val row = row(place, edit)
        val table = row.up("tbl")!!
        val rows = table.rows()
        if (rows.size == 1) edit.wrong("it's the table's only row")
        val at = rows.indexOfFirst { it === row }
        val cells = row.cells()
        val below = rows.getOrNull(at + 1)?.cells().orEmpty()
        if (flavour == Flavour.SLIDE) {
            cells.forEachIndexed { i, cell ->
                val span = cell["rowSpan"]?.toIntOrNull() ?: 1
                if (span > 1) below.getOrNull(i)?.let { it["vMerge"] = null; it["rowSpan"] = if (span > 2) "${span - 1}" else null }
                if (cell["vMerge"] == "1") rows.take(at).lastOrNull { it.cells().getOrNull(i)?.get("vMerge") != "1" }?.cells()?.getOrNull(i)?.let { top -> top["rowSpan"]?.toIntOrNull()?.let { top["rowSpan"] = if (it > 2) "${it - 1}" else null } }
            }
            table.up("graphicFrame")?.child("xfrm")?.child("ext")?.let { ext -> ext["cy"]?.toLongOrNull()?.let { ext["cy"] = "${maxOf(0, it - (row["h"]?.toLongOrNull() ?: 0))}" } }
        } else cells.forEach { cell ->
            if (cell.child("tcPr")?.child("vMerge")?.get("val") == "restart") below.firstOrNull { place(it) == place(cell) }?.child("tcPr")?.child("vMerge")?.let { m -> m["${m.prefix}val"] = "restart" }
        }
        touch(place)
        val inside = row.all("p").flatMap { listOf(it) + it.all("p") }.toSet()
        row.remove()
        places.forEach { if (it.element in inside) it.gone = true }
        return "Took out the row."
    }

    // Looks

    private fun format(edit: Edit): String {
        val looks = Looks(edit)
        val style = edit.text("style")
        if (!looks.letters && looks.align == null && style == null) edit.wrong("say how it should look")
        val find = edit.text("find")
        val spots = if (find != null) search(edit, find).map { (place, at) -> place to at.map { it to it + find.length } }
            else listOf(needSpot(edit, "at").let { it to listOf(0 to line(it).text.length) })
        spots.forEach { (place, ranges) ->
            if (looks.letters) {
                // From the back, as cutting pieces up doesn't move letters but finding them again takes time.
                val line = line(place)
                ranges.forEach { (from, to) -> line.runs(from, to).forEach { letters(it, looks) } }
            }
            whole(edit, place.element, looks, style)
            touch(place)
        }
        return "Changed how ${if (find != null) "\"${short(find)}\"" else "paragraph ${edit.number("at")}"} looks."
    }

    protected abstract fun letters(run: Element, looks: Looks)
    protected abstract fun whole(edit: Edit, p: Element, looks: Looks, style: String?)

    /** [element]'s child of this name, made in its right place if it isn't there. */
    protected fun Element.under(name: String, order: List<String>): Element = child(name) ?: addInOrder(Element("$prefix$name"), order)

    companion object {
        const val MAX_SHOWN = 26_000
        fun short(text: String) = text.replace("\n", " / ").let { if (it.length > 300) it.take(300) + "…" else it }
    }
}

internal class WordEdit(file: OfficePackage, find: (String) -> ByteArray? = { null }) : WordsEdit(file, Flavour.WORD, find) {
    override fun pictured() = listOf(MAIN) + file.links(MAIN).filter { !it.outside && it.kind in setOf("header", "footer") && it.target in file }.map { it.target }
    override fun whose(part: String) = part.substringAfterLast('/').substringBefore('.').trimEnd { it.isDigit() }

    override fun other(edit: Edit): String {
        if (edit.what != "add_picture") return super.other(edit)
        val after = spot(edit, "after")
        val anchor = after ?: spot(edit, "before") ?: edit.wrong("say where, with the number of a paragraph in after or before")
        return pictures.add(edit, anchor.part, roomAt(anchor.element), 20 * PictureEdit.CM) { new, id, width, height ->
            val w = anchor.element.prefix
            val number = 1 + (file.tree(anchor.part).let { root -> val ids = mutableListOf(0L); root.walk { e -> if (e.name == "docPr" || e.name == "cNvPr") e["id"]?.toLongOrNull()?.takeIf { it < Int.MAX_VALUE - 1L }?.let(ids::add); true }; ids }.max())
            val size = "cx=\"$width\" cy=\"$height\""
            val p = Element.of(
                "<${w}p><${w}r><${w}drawing><wp:inline xmlns:wp=\"$DRAWING/wordprocessingDrawing\" distT=\"0\" distB=\"0\" distL=\"0\" distR=\"0\"><wp:extent $size/><wp:docPr id=\"$number\" name=\"Picture $number\" descr=\"${xml(new.about)}\"/>" +
                    "<a:graphic xmlns:a=\"$DRAWING/main\"><a:graphicData uri=\"$DRAWING/picture\"><pic:pic xmlns:pic=\"$DRAWING/picture\"><pic:nvPicPr><pic:cNvPr id=\"$number\" name=\"${xml(new.name)}\" descr=\"${xml(new.about)}\"/><pic:cNvPicPr/></pic:nvPicPr>" +
                    "<pic:blipFill><a:blip xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\" r:embed=\"$id\"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill>" +
                    "<pic:spPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext $size/></a:xfrm><a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></pic:spPr></pic:pic></a:graphicData></a:graphic></wp:inline></${w}drawing></${w}r></${w}p>",
            )
            place(anchor, listOf(p), after != null)
        }
    }

    /** How wide things can be where [p] is. */
    private fun roomAt(p: Element): Long {
        val twips = 635L
        p.up("tc")?.child("tcPr")?.child("tcW")?.takeIf { it["type"] == "dxa" }?.get("w")?.toLongOrNull()?.takeIf { it > 400 }?.let { return (it - 220) * twips }
        // A section says how it is where it ends. Headers and notes aren't in any.
        var past = false
        val sections = mutableListOf<Pair<Element, Boolean>>()
        file.tree(MAIN).walk { e -> if (e === p) past = true; if (e.name == "sectPr") sections += e to past; true }
        val page = (sections.firstOrNull { it.second } ?: sections.lastOrNull())?.first
        fun of(name: String, attribute: String) = page?.child(name)?.get(attribute)?.toLongOrNull()
        val width = (of("pgSz", "w") ?: 11906) - (of("pgMar", "left") ?: 1440) - (of("pgMar", "right") ?: 1440)
        val columns = page?.child("cols")?.get("num")?.toLongOrNull()?.coerceIn(1, 10) ?: 1
        return maxOf(567, width / columns - if (columns > 1) 360 else 0) * twips / if (p.up("tc") != null) 3 else 1
    }

    /** The names people see, by the ids files use. */
    private val styles = LinkedHashMap<String, String>()
    private val tracked = MAIN.replace("document", "settings").let { it in file && file.tree(it).child("trackRevisions").let { t -> t != null && t["val"] !in setOf("0", "false", "off") } }

    init {
        if (STYLES in file) file.tree(STYLES).elements.filter { it.name == "style" && it["type"] == "paragraph" }.forEach { styles[it["styleId"].orEmpty()] = it.child("name")?.get("val").orEmpty() }
        collect(MAIN)
        file.links(MAIN).filter { !it.outside && it.kind in setOf("header", "footer", "footnotes", "endnotes") }.sortedBy { listOf("header", "footer", "footnotes", "endnotes").indexOf(it.kind) }.map { it.target }.distinct().filter { it in file }.forEach(::collect)
    }

    private fun collect(part: String) {
        var tables = 0
        fun go(e: Element, where: String) {
            when (e.name) {
                "Fallback", "del", "moveFrom" -> return
                "footnote", "endnote" -> if (e["type"].let { it != null && it != "normal" }) return
                "tbl" -> {
                    val table = ++tables
                    var row = 0
                    e.walk { r ->
                        if (r.name != "tr") return@walk r.name != "tbl"
                        row++
                        var column = 0
                        r.walk { c -> if (c.name == "tc") { column++; c.elements.forEach { go(it, "table $table, row $row, column $column") } }; c.name != "tc" && c.name != "tbl" }
                        false
                    }
                    return
                }
                "p" -> {
                    val id = e.child("pPr")?.child("pStyle")?.get("val")
                    val style = id?.let { styles[it] ?: it }.orEmpty().takeIf { !it.equals("Normal", ignoreCase = true) }.orEmpty()
                    val list = e.child("pPr")?.child("numPr") != null
                    places += Place(part, e, listOf(where, style, if (list && !style.contains("list", true)) "in a list" else "").filter { it.isNotEmpty() }.joinToString(", "))
                }
                "txbxContent" -> { e.elements.forEach { go(it, "text box") }; return }
            }
            e.elements.forEach { go(it, where) }
        }
        go(file.tree(part), "")
    }

    /** Some boxes, as on Word's cover pages, take their words from elsewhere in the file, and would go back to those when it's opened. */
    override fun touch(place: Place) {
        super.touch(place)
        (generateSequence(place.element.up("sdt")) { it.up("sdt") } + place.element.all("sdt")).forEach { box -> box.child("sdtPr")?.elements?.filter { it.name in setOf("dataBinding", "showingPlcHdr") }?.forEach { it.remove() } }
    }

    override fun heading(place: Place) = when (place.part.substringAfterLast('/').trimEnd { it.isDigit() || it == '.' || it == 'x' || it == 'm' || it == 'l' }.lowercase()) {
        "header" -> "[Header, ${place.part.substringAfterLast('/')}]"
        "footer" -> "[Footer, ${place.part.substringAfterLast('/')}]"
        "footnotes" -> "[Footnotes]"
        "endnotes" -> "[Endnotes]"
        else -> "[Document${if (tracked) ". It has Track Changes on, but these edits won't be tracked" else ""}]"
    }

    private fun isHeading(p: Element) = p.child("pPr")?.child("pStyle")?.get("val")?.let { styles[it] ?: it }?.let { name -> HEADING.any { name.startsWith(it, ignoreCase = true) } } == true

    private fun style(edit: Edit, wanted: String): String = styles.entries.firstOrNull { it.value.equals(wanted.trim(), ignoreCase = true) }?.key ?: styles.keys.firstOrNull { it.equals(wanted.trim(), ignoreCase = true) }
        ?: edit.wrong("it has no style called \"${short(wanted)}\". It has: ${styles.values.filter { it.isNotEmpty() }.take(60).joinToString()}")

    override fun like(edit: Edit, anchor: Place, model: Place?): (String) -> Element {
        val p = anchor.element.prefix
        edit.text("style")?.let { style(edit, it) }?.let { id -> return { text -> Line(Element.of("<${p}p><${p}pPr><${p}pStyle ${p}val=\"${xml(id)}\"/></${p}pPr></${p}p>"), flavour).like(text, null) } }
        if (model != null) return line(model)::like
        if (!isHeading(anchor.element)) return line(anchor)::like
        // What follows a heading is hardly ever another one, so make it like the plain text around, going by what there's most of.
        val beside = anchor.element.parent!!.elements.filter { it.name == "p" && !isHeading(it) && !isList(it) && Line(it, flavour).text.isNotBlank() }
        val plain = beside.groupBy { it.child("pPr")?.child("pStyle")?.get("val") }.maxByOrNull { it.value.size }?.value?.last()
        return if (plain != null) Line(plain, flavour)::like else { text -> Line(Element("${p}p"), flavour).like(text, null) }
    }

    private fun isList(p: Element) = p.child("pPr")?.let { props -> props.child("numPr") != null || props.child("pStyle")?.get("val")?.let { styles[it] ?: it }?.contains("list", ignoreCase = true) == true } == true

    override fun check(edit: Edit, all: List<Place>) {
        // Contents lists and such start in one paragraph and end in another. Half of one is damage.
        val fields = all.flatMap { it.element.all("fldChar") }.map { it["fldCharType"] }
        if (fields.count { it == "begin" } != fields.count { it == "end" }) edit.wrong("part of a field, like a table of contents, starts there and ends elsewhere. Take out all of its paragraphs together, or leave it to Word")
    }

    override fun loosen(element: Element) {
        // Marks for a stretch that goes on beyond it stay behind.
        val marks = element.all(*MARKS.keys.toTypedArray(), *MARKS.values.toTypedArray())
        marks.groupBy { (MARKS[it.name] ?: it.name) to it["id"] }.values.filter { it.size == 1 }.flatten().forEach { it.remove(); element.addBefore(it) }
        // Notes and comments are kept apart from what they're about, and would still say it.
        for ((mark, kind) in listOf("footnoteReference" to "footnotes", "endnoteReference" to "endnotes", "commentReference" to "comments")) {
            val ids = element.all(mark).mapNotNullTo(HashSet()) { it["id"] }
            if (ids.isEmpty()) continue
            val part = file.links(MAIN).firstOrNull { it.kind == kind && it.target in file }?.target ?: continue
            file.change(part).elements.filter { it["id"] in ids }.forEach { note ->
                val words = note.all("p")
                words.forEach { Line(it, flavour).say("") }
                places.forEach { if (it.part == part && it.element in words) it.gone = true }
            }
        }
    }

    override fun drop(edit: Edit, all: List<Place>) {
        val inside = all.map { it.element }.toHashSet()
        all.forEach { place ->
            val p = place.element
            // One in a text box that has already gone with its paragraph.
            if (generateSequence(p.parent) { it.parent }.any { it in inside }) { place.gone = true; return@forEach }
            loosen(p)
            if (p.child("pPr")?.child("sectPr") != null) { touch(place); line(place).say(""); return@forEach }
            super.drop(edit, listOf(place))
        }
    }

    override fun letters(run: Element, looks: Looks) {
        val p = run.prefix
        val look = run.child("rPr") ?: run.add(Element("${p}rPr"), 0)
        fun set(name: String, vararg values: Pair<String, String>) = look.under(name, LETTERS).let { e -> values.forEach { (k, v) -> e["$p$k"] = v } }
        looks.bold?.let { on -> listOf("b", "bCs").forEach { set(it, "val" to if (on) "1" else "0") } }
        looks.italic?.let { on -> listOf("i", "iCs").forEach { set(it, "val" to if (on) "1" else "0") } }
        looks.strike?.let { set("strike", "val" to if (it) "1" else "0") }
        looks.underline?.let { set("u", "val" to if (it) "single" else "none") }
        looks.colour?.let { look.child("color")?.remove(); set("color", "val" to it) }
        looks.fill?.let { look.child("highlight")?.remove(); look.child("shd")?.remove(); set("shd", "val" to "clear", "color" to "auto", "fill" to it) }
        looks.size?.let { size -> listOf("sz", "szCs").forEach { set(it, "val" to "${Math.round(size * 2)}") } }
        looks.font?.let { font -> look.child("rFonts")?.remove(); set("rFonts", "ascii" to font, "hAnsi" to font, "cs" to font) }
    }

    override fun whole(edit: Edit, p: Element, looks: Looks, style: String?) {
        if (looks.align == null && style == null) return
        val x = p.prefix
        val props = p.child("pPr") ?: p.add(Element("${x}pPr"), 0)
        style?.let { props.under("pStyle", WHOLE)["${x}val"] = style(edit, it) }
        looks.align?.let { props.under("jc", WHOLE)["${x}val"] = if (it == "justify") "both" else it }
    }

    private companion object {
        const val MAIN = "word/document.xml"
        const val STYLES = "word/styles.xml"
        const val DRAWING = "http://schemas.openxmlformats.org/drawingml/2006"
        val HEADING = listOf("heading", "title", "subtitle", "toc heading")
        val MARKS = mapOf("bookmarkStart" to "bookmarkEnd", "commentRangeStart" to "commentRangeEnd", "permStart" to "permEnd", "moveToRangeStart" to "moveToRangeEnd", "moveFromRangeStart" to "moveFromRangeEnd")
        val LETTERS = "rStyle rFonts b bCs i iCs caps smallCaps strike dstrike outline shadow emboss imprint noProof snapToGrid vanish webHidden color spacing w kern position sz szCs highlight u effect bdr shd fitText vertAlign rtl cs em lang eastAsianLayout specVanish oMath rPrChange".split(' ')
        val WHOLE = "pStyle keepNext keepLines pageBreakBefore framePr widowControl numPr suppressLineNumbers pBdr shd tabs suppressAutoHyphens kinsoku wordWrap overflowPunct topLinePunct autoSpaceDE autoSpaceDN bidi adjustRightInd snapToGrid spacing ind contextualSpacing mirrorIndents suppressOverlap jc textDirection textAlignment textboxTightWrap outlineLvl divId cnfStyle rPr sectPr pPrChange".split(' ')
    }
}
