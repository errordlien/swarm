package app.swarm.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.util.TreeMap

/**
 * Changes an Excel file. What a cell holds changes and its look stays. When rows
 * or columns go in or out, everything that names cells follows, as it does in
 * Excel: formulas on every sheet, tables, charts, names, rules and pictures.
 */
internal class SheetsEdit(private val file: OfficePackage, private val find: (String) -> ByteArray? = { null }) {
    private val pictures by lazy { PictureEdit(file, tabs.flatMap { tab -> file.links(tab.part).filter { it.kind == "drawing" && !it.outside && it.target in file }.map { it.target to "sheet ${tab.name}" } }.distinctBy { it.first }, find) }
    fun showPictures(): String = pictures.show()
    fun looks(numbers: List<Int>) = pictures.looks(numbers)

    private inner class Row(val element: Element) {
        val cells: TreeMap<Int, Element> by lazy {
            var last = 0
            element.elements.filter { it.name == "c" }.associateByTo(TreeMap()) { c ->
                val at = c["r"]?.let { (Corner.of(it) ?: throw ChatException(Element.DAMAGED)).column } ?: (last + 1)
                if (at <= last) throw ChatException(Element.DAMAGED)
                last = at
                at
            }
        }
    }

    private inner class Tab(val name: String, val part: String, val entry: Element) {
        val tree by lazy { file.tree(part) }
        val data by lazy { tree.child("sheetData") ?: throw ChatException("\"$name\" is a chart, not cells.") }
        val rows: TreeMap<Int, Row> by lazy { read() }
        var used = false

        fun read(): TreeMap<Int, Row> {
            var last = 0
            return data.elements.filter { it.name == "row" }.associateTo(TreeMap()) { r ->
                val at = r["r"]?.let { it.toIntOrNull() ?: throw ChatException(Element.DAMAGED) } ?: (last + 1)
                if (at <= last || at > LAST_ROW) throw ChatException(Element.DAMAGED)
                last = at
                at to Row(r)
            }
        }

        fun row(n: Int): Row = rows.getOrPut(n) {
            val new = Element("${data.prefix}row").also { it["r"] = "$n" }
            val next = rows.higherEntry(n)?.value?.element
            if (next == null) data.add(new) else next.addBefore(new)
            Row(new)
        }

        /** The cell, made if it isn't there, with the look its row or column gives it. */
        fun cell(column: Int, n: Int): Element {
            val row = row(n)
            return row.cells.getOrPut(column) {
                val new = Element("${data.prefix}c").also { it["r"] = "${column(column - 1)}$n" }
                look(row, column)?.let { new["s"] = "$it" }
                val next = row.cells.higherEntry(column)?.value
                if (next == null) row.element.add(new) else next.addBefore(new)
                row.element["spans"] = null
                new
            }
        }

        private fun look(row: Row, column: Int): Int? = (if (row.element["customFormat"] in TRUE) row.element["s"]?.toIntOrNull() else null)
            ?: tree.child("cols")?.elements?.firstOrNull { column in (it["min"]?.toIntOrNull() ?: 0)..(it["max"]?.toIntOrNull() ?: 0) }?.get("style")?.toIntOrNull()

        private val linked by lazy { file.links(part).filter { it.kind == "table" && it.target in file }.map { it.target } }
        /** Without those an edit took out. */
        val tables get() = linked.filter { it in file }
        /** Null when they have to be looked up again. */
        var known: List<Area>? = null
        val merged get() = known ?: tree.child("mergeCells")?.elements.orEmpty().mapNotNull { m -> m["ref"]?.let(Area::of) }.also { known = it }
    }

    private val book = file.tree(BOOK)
    private val links = file.links(BOOK)
    private val tabs = ArrayList<Tab>()
    private val styles by lazy { SheetStyles(file, links.firstOrNull { it.kind == "styles" && it.target in file }?.target ?: throw ChatException(Element.DAMAGED)) }
    private val stringsPart = links.firstOrNull { it.kind == "sharedStrings" && it.target in file }?.target
    private val strings by lazy { stringsPart?.let { part -> file.tree(part).elements.filterTo(ArrayList()) { it.name == "si" } } ?: ArrayList() }
    private val from1904 = book.child("workbookPr")?.get("date1904") in TRUE
    private var valuesChanged = false
    /** Texts, by number, that some cell no longer has. */
    private val dropped = HashSet<Int>()
    private var room = 20_000_000L

    init {
        val targets = links.associate { it.id to it.target }
        book.child("sheets")?.elements?.forEach { e ->
            val part = e.attributeNames().firstOrNull { it.endsWith(":id") }?.let { targets[e[it]] }
            if (part != null && part in file) tabs += Tab(e["name"].orEmpty(), part, e)
        }
        if (tabs.isEmpty()) throw ChatException(Element.DAMAGED)
    }

    /** The sheets, their tables and merged cells, for the model to see what's there. */
    fun about(): String = tabs.joinToString("\n") { tab ->
        if (tab.tree.child("sheetData") == null) return@joinToString "Sheet \"${tab.name}\": a chart"
        val rows = tab.rows
        val right = rows.values.maxOfOrNull { it.cells.lastEntry()?.key ?: 0 } ?: 0
        val merged = tab.merged
        listOfNotNull(
            "Sheet \"${tab.name}\"${if (tab.entry["state"].orEmpty().contains("idden")) " (hidden)" else ""}: " + if (right == 0) "empty" else "A1:${column(right - 1)}${rows.lastKey()}",
            tab.tables.map { file.tree(it) }.ifEmpty { null }?.joinToString("; ", "  Tables: ") { t -> "${t["displayName"] ?: t["name"]} ${t["ref"]}${if (totals(t)) ", with a totals row" else ""}" },
            merged.ifEmpty { null }?.let { "  Merged cells: ${it.take(30).joinToString()}${if (it.size > 30) " and ${it.size - 30} more" else ""}" },
        ).joinToString("\n")
    }

    private fun tab(edit: Edit): Tab {
        val wanted = edit.text("sheet")?.trim()
        val tab = if (wanted.isNullOrEmpty()) tabs.singleOrNull() ?: edit.wrong("say which sheet: ${tabs.joinToString { it.name }}")
            else tabs.firstOrNull { it.name.equals(wanted, ignoreCase = true) } ?: edit.wrong("there's no sheet \"$wanted\". They are: ${tabs.joinToString { it.name }}")
        tab.data
        return tab
    }

    private fun change(tab: Tab): Tab { file.change(tab.part); tab.tree.child("dimension")?.remove(); tab.used = true; return tab }

    fun make(edits: List<Edit>): List<String> {
        pictures
        val said = edits.map { edit ->
            "${edit.number}. " + when (edit.what) {
                "set" -> set(edit)
                "replace" -> replace(edit)
                "insert_rows" -> insertRows(edit)
                "delete_rows" -> shift(edit, Shift(true, rowNumber(edit, "at"), 0, false))
                "insert_columns" -> insertColumns(edit)
                "delete_columns" -> shift(edit, Shift(false, columnNumber(edit, "at"), 0, false))
                "format" -> format(edit)
                "add_sheet" -> addSheet(edit)
                "add_picture" -> edit.wrong("pictures can be swapped and taken out of a sheet here, but not added")
                else -> pictures.make(edit) ?: edit.wrong("there's no such thing to do")
            }
        }
        tabs.filter { it.used }.forEach(::nameColumns)
        if (valuesChanged) workOutAgain()
        forget()
        return said
    }

    // Cells

    private fun set(edit: Edit): String {
        val tab = change(tab(edit))
        val at = edit.need("cell").trim().let { Corner.of(it.replace("$", "")) }?.takeIf { it.column > 0 && it.row > 0 } ?: edit.wrong("\"cell\" should be one cell, like B4")
        val rows = edit.json.list("rows").map { (it as? JsonArray)?.toList() ?: listOf(it) }.ifEmpty { listOf(listOf(edit.json["value"] ?: edit.wrong("\"value\" or \"rows\" is missing"))) }
        var count = 0
        rows.forEachIndexed { r, row -> row.forEachIndexed { c, value ->
            if (value !is JsonNull) { put(edit, tab, at.column + c, at.row + r, value); count++ }
        } }
        if (count == 0) edit.wrong("null leaves a cell as it is. Use \"\" to empty it")
        return if (count == 1) "Set ${tab.name}!$at." else "Set $count cells of ${tab.name}, from $at on."
    }

    /** Puts [value] in a cell, whose look stays. */
    private fun put(edit: Edit, tab: Tab, column: Int, row: Int, value: JsonElement) {
        if (column !in 1..LAST_COLUMN || row !in 1..LAST_ROW) edit.wrong("that goes off the edge of the sheet")
        val name = "${column(column - 1)}$row"
        tab.merged.firstOrNull { it.has(column, row) && (it.left != column || it.top != row) }?.let { edit.wrong("$name is inside the merged cells $it. What they show is in ${column(it.left - 1)}${it.top}") }
        arrays(tab).firstOrNull { !it.single && it.has(column, row) }?.let { edit.wrong("$name is part of a formula that fills $it, which can only be changed as a whole in Excel") }
        val cell = tab.cell(column, row)
        if (cell.child("f")?.get("t") == "shared") spread(tab)
        val held = cell.child("v") != null && (cell["t"] ?: "n") == "n"
        leave(cell)
        cell.children.clear()
        cell.drop("t", "cm", "vm")
        valuesChanged = true
        val p = cell.prefix
        val look = cell["s"]?.toIntOrNull() ?: 0
        val text = (value as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content ?: if (value is JsonNull) "" else value.toString()
        fun number(n: String) { cell.add(Element("${p}v")).text = n }
        fun words() {
            cell["t"] = "inlineStr"
            cell.add(Element.of("<${p}is><${p}t xml:space=\"preserve\">${xml(text.take(32_767))}</${p}t></${p}is>"))
        }
        if (text.isEmpty()) return
        val plain = (value as? JsonPrimitive)?.takeIf { !it.isString }
        if (tab.tables.any { heading(file.tree(it))?.has(column, row) == true }) return words()
        if (plain != null) {
            plain.booleanOrNull?.let { cell["t"] = "b"; return number(if (it) "1" else "0") }
            text.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { return number(text) }
            return words()
        }
        if (styles.isText(look)) return words()
        if (text.startsWith("=") && text.length > 1) {
            if (REACHING.containsMatchIn(text)) edit.wrong("the formula for $name reaches outside the workbook, which Swarm doesn't put in files. Use the values themselves")
            if (text.length > 8_192) edit.wrong("the formula for $name is longer than Excel allows")
            val answers = answers(text.drop(1))
            if (answers == Answers.MANY) edit.wrong("the formula for $name works through a range and has an answer for each cell of it, so it would fill several. Write one formula for each cell, or put it in something like SUM")
            if (answers == Answers.FROM_MANY && tab.merged.any { it.has(column, row) }) edit.wrong("the formula for $name works through a range cell by cell, which Excel doesn't allow in merged cells. Use SUMPRODUCT or SUMIFS")
            val formula = cell.add(Element("${p}f"))
            if (answers == Answers.FROM_MANY) { formula["t"] = "array"; formula["ref"] = name }
            formula.text = storedFormula(text.drop(1)) ?: edit.wrong("the formula for $name uses a function whose answer can fill several cells, which Swarm can't write. Use an older function or the values")
            return
        }
        val day = if (text.length in 10..19) serial(text) else null
        if (day != null) {
            if (!styles.isDate(look)) cell["s"] = "${styles.withFormat(look, if (day % 1.0 == 0.0) "yyyy\\-mm\\-dd" else "yyyy\\-mm\\-dd hh:mm")}"
            return number(shown(if (from1904) day - 1462 else day))
        }
        // Where numbers go, "$1,200" is one. Elsewhere only "1200" is, and not "0412", which would lose its first digit.
        if (!styles.isDate(look)) NUMBER.matchEntire(text.trim())?.let { m ->
            val digits = m.groupValues[2]
            val plainly = digits.length <= 15 && ',' !in digits && m.groupValues[1].let { it.isEmpty() || it == "-" } && m.groupValues[3].isEmpty() && !(digits.length > 1 && digits[0] == '0' && digits[1] != '.')
            if (!held && !styles.isNumber(look) && !plainly) return@let
            val n = digits.replace(",", "").toDouble() * (if (m.groupValues[3] == "%") 0.01 else 1.0) * if ('-' in m.groupValues[1]) -1 else 1
            return number(shown(n))
        }
        words()
    }

    private fun shown(n: Double) = if (n % 1.0 == 0.0 && Math.abs(n) < 1e15) "${n.toLong()}" else "${n.toBigDecimal().round(java.math.MathContext(15)).stripTrailingZeros()}"

    private fun words(cell: Element): Element? = when (cell["t"]) {
        "s" -> cell.child("v")?.text?.trim()?.toIntOrNull()?.let(strings::getOrNull)
        "inlineStr" -> cell.child("is")
        else -> null
    }

    private fun replace(edit: Edit): String {
        val find = edit.need("find")
        val new = edit.need("with")
        if (find.isBlank()) edit.wrong("\"find\" is empty")
        val where = if (edit.text("sheet").isNullOrBlank()) tabs.filter { it.tree.child("sheetData") != null } else listOf(tab(edit))
        // Many cells can share one text, so each text is only looked through once.
        val known = java.util.IdentityHashMap<Element, List<Int>>()
        val found = mutableListOf<Triple<Tab, String, Element>>()
        for (tab in where) for ((n, row) in tab.rows) for ((c, cell) in row.cells) {
            val words = words(cell) ?: continue
            if (known.getOrPut(words) { Line.places(Line(words, Flavour.CELL).text, find) }.isNotEmpty()) found += Triple(tab, "${tab.name}!${column(c - 1)}$n", cell)
        }
        if (found.isEmpty()) edit.wrong("no cell has \"${WordsEdit.short(find)}\" as text. For numbers and formulas, use set")
        if (found.size > 1 && edit.yes("all") != true) edit.wrong("${found.size} cells have \"${WordsEdit.short(find)}\": ${found.take(10).joinToString { it.second }}${if (found.size > 10) " and more" else ""}. Set all to true to change every one, or use set for one of them")
        val made = HashMap<Element, Int>()
        for ((tab, _, cell) in found) {
            change(tab)
            val old = words(cell)!!
            leave(cell)
            fun swap(words: Element) = Line(words, Flavour.CELL).let { line ->
                val text = line.text
                line.change(known.getValue(old).flatMap { start -> Line.differences(find, new, exact = true).map { Swap(it.from + start, it.to + start, it.new) } })
            }
            if (cell["t"] != "s") { swap(old); continue }
            // A text of its own, as others may share the old one.
            val at = made.getOrPut(old) {
                val copy = old.copy().also(::swap)
                val all = file.change(stringsPart!!)
                all.elements.lastOrNull { it.name == "si" }!!.addAfter(copy)
                strings += copy
                all["uniqueCount"] = "${strings.size}"
                strings.size - 1
            }
            cell.child("v")!!.text = "$at"
        }
        valuesChanged = true
        return "Changed ${if (found.size == 1) found.single().second else "${found.size} cells"}."
    }

    private fun format(edit: Edit): String {
        val tab = change(tab(edit))
        val looks = Looks(edit)
        val number = edit.text("number")?.trim()
        if (!looks.letters && looks.align == null && number.isNullOrEmpty()) edit.wrong("say how it should look")
        val code = number?.ifEmpty { null }?.let { wanted -> NUMBER_LOOKS.firstOrNull { it.first == wanted.lowercase() }?.second ?: wanted.takeIf { it.length < 200 && isNumberFormat(it) } ?: edit.wrong("\"${WordsEdit.short(wanted)}\" isn't a way to show numbers. Use ${NUMBER_LOOKS.drop(1).joinToString { it.first }}, or a code of Excel's like 0.000") }
        val area = edit.need("cells").replace("$", "").trim().let(Area::of) ?: edit.wrong("\"cells\" should be cells like B2:D9, B:B or 3:3")
        val whole = area.from.row == 0 || area.from.column == 0
        if (!whole && (area.right - area.left + 1L) * (area.bottom - area.top + 1) > MAX_CELLS) edit.wrong("that's too many cells at once")
        val made = HashMap<Int, Int>()
        fun dress(cell: Element) {
            val old = cell["s"]?.toIntOrNull() ?: 0
            cell["s"] = "${made.getOrPut(old) { old.let { if (looks.letters || looks.align != null) styles.with(it, looks) else it }.let { if (code != null) styles.withFormat(it, code) else it } }}"
        }
        if (whole) tab.rows.subMap(area.top, true, area.bottom, true).values.forEach { row -> row.cells.subMap(area.left, true, area.right, true).values.forEach(::dress) }
        else for (r in area.top..area.bottom) for (c in area.left..area.right) dress(tab.cell(c, r))
        return "Changed how ${tab.name}!$area looks."
    }

    private fun addSheet(edit: Edit): String {
        val name = sheetName(edit.text("sheet").orEmpty(), "Sheet ${tabs.size + 1}", tabs.mapTo(HashSet()) { it.name.lowercase() })
        val like = tabs.first { it.tree.child("sheetData") != null }
        val link = links.first { it.target == like.part }
        val part = file.free("xl/worksheets/sheet1.xml")
        file.put(part, Element.of("<worksheet xmlns=\"${xml(like.tree.let { t -> t["xmlns" + if (t.prefix.isEmpty()) "" else ":" + t.prefix.dropLast(1)] } ?: MAIN)}\"><sheetData/></worksheet>"))
        file.typeOf(like.part)?.let { file.type(part, it) }
        val id = file.link(BOOK, link.element["Type"]!!, part)
        val entry = like.entry.copy()
        entry["name"] = name
        entry["sheetId"] = "${(tabs.maxOf { it.entry["sheetId"]?.toIntOrNull() ?: 0 }) + 1}"
        entry["state"] = null
        entry[entry.attributeNames().first { it.endsWith(":id") }] = id
        file.change(BOOK).child("sheets")!!.add(entry)
        val tab = Tab(name, part, entry)
        tabs += tab
        edit.json.list("rows").forEachIndexed { r, row -> ((row as? JsonArray)?.toList() ?: listOf(row)).forEachIndexed { c, value -> if (value !is JsonNull) put(edit, tab, c + 1, r + 1, value) } }
        return "Added the sheet \"$name\"."
    }

    // Rows and columns

    private fun rowNumber(edit: Edit, name: String, from: Int = 1) = (edit.number(name) ?: edit.wrong("\"$name\" is missing. It's the number of a row")).also { if (it !in from..LAST_ROW) edit.wrong("there's no row $it") }
    private fun columnNumber(edit: Edit, name: String) = Corner.of(edit.need(name).trim())?.takeIf { it.row == 0 }?.column ?: edit.wrong("\"$name\" should be a column's letter, like C")

    private fun insertRows(edit: Edit): String {
        val tab = tab(edit)
        val after = rowNumber(edit, "after", 0)
        val given = edit.json.list("rows").map { (it as? JsonArray)?.toList() ?: listOf(it) }
        val count = if (given.isEmpty()) edit.number("count") ?: 1 else given.size
        if (count !in 1..MAX_ADDED) edit.wrong("add between 1 and $MAX_ADDED rows at a time")
        val like = if (edit.text("like") != null) rowNumber(edit, "like") else maxOf(after, 1)
        val first = if (edit.text("column") != null) columnNumber(edit, "column") else 1
        val shift = Shift(true, after + 1, count, true)
        val said = shift(edit, shift)
        val model = tab.rows[shift.moved(like)!!]
        val copied = sortedSetOf<Int>()
        val new = (1..count).map { i ->
            val row = Element("${tab.data.prefix}row").also { it["r"] = "${after + i}" }
            model?.element?.let { m -> listOf("s", "customFormat", "ht", "customHeight", "outlineLevel").forEach { row[it] = m[it] } }
            model?.cells?.forEach { (c, old) ->
                val cell = row.add(Element("${old.prefix}c"))
                cell["r"] = "${column(c - 1)}${after + i}"
                old["s"]?.let { cell["s"] = it }
                // Left out, not left empty: what works itself out in the row above does so here too.
                val value = given.getOrNull(i - 1)?.getOrNull(c - first)
                val formula = old.child("f")
                if ((c < first || value == null || value is JsonNull) && formula != null && (formula["t"].let { it == null || it == "normal" } || formula["t"] == "array" && formula["ref"]?.let(Area::of)?.single == true) && formula.text.isNotEmpty()) {
                    val new = cell.add(Element("${old.prefix}f"))
                    if (formula["t"] == "array") { new["t"] = "array"; new["ref"] = cell["r"] }
                    new.text = spend(copyFormula(formula.text, 0, after + i - shift.moved(like)!!))
                    copied += c
                }
            }
            row
        }
        val next = tab.rows.higherEntry(after)?.value?.element
        var at = if (next == null) tab.data.children.size else tab.data.indexOf(next)
        new.forEachIndexed { i, row -> tab.data.add(row, at++); tab.rows[after + 1 + i] = Row(row) }
        given.forEachIndexed { r, row -> row.forEachIndexed { c, value -> if (value !is JsonNull) put(edit, tab, first + c, after + 1 + r, value) } }
        return said + if (copied.isEmpty()) "" else " Column${if (copied.size == 1) "" else "s"} ${copied.joinToString { column(it - 1) }} got the formula from row $like, for the new row${if (count == 1) "" else "s"}."
    }

    private fun insertColumns(edit: Edit): String {
        val tab = tab(edit)
        val after = if (edit.text("after") == "0") 0 else columnNumber(edit, "after")
        val count = edit.number("count") ?: 1
        if (count !in 1..100) edit.wrong("add between 1 and 100 columns at a time")
        val like = if (edit.text("like") != null) columnNumber(edit, "like") else maxOf(after, 1)
        val shift = Shift(false, after + 1, count, true)
        val said = shift(edit, shift)
        val model = shift.moved(like)!!
        tab.rows.forEach { (n, row) -> row.cells[model]?.get("s")?.let { look -> for (c in after + 1..after + count) tab.cell(c, n)["s"] = look } }
        // A table's columns all have a name, which is what its top row says.
        tab.tables.map { file.tree(it) }.forEach { table -> heading(table)?.let { top -> for (c in after + 1..after + count) if (top.has(c, top.top)) {
            val taken = names(table).mapTo(HashSet()) { it["name"]!!.lowercase() }
            val name = names(table).getOrNull(c - top.left)?.get("name") ?: generateSequence(1) { it + 1 }.map { "Column$it" }.first { it.lowercase() !in taken }
            put(edit, tab, c, top.top, JsonPrimitive(name))
        } } }
        return said
    }

    private fun totals(table: Element) = (table["totalsRowCount"]?.toIntOrNull() ?: 0) > 0
    private fun names(table: Element) = table.child("tableColumns")?.elements.orEmpty()
    /** The cells with a table's column names, or null if it doesn't show them. */
    private fun heading(table: Element): Area? = if (table["headerRowCount"] == "0") null else table["ref"]?.let(Area::of)?.let { Area(Corner(it.left, it.top), Corner(it.right, it.top), false) }

    private fun arrays(tab: Tab): List<Area> = known.getOrPut(tab) { tab.rows.values.flatMap { row -> row.cells.values.mapNotNull { c -> c.child("f")?.takeIf { it["t"] == "array" || it["t"] == "dataTable" }?.get("ref")?.let(Area::of) } } }
    private val known = HashMap<Tab, List<Area>>()

    private fun spend(text: String): String { room -= text.length; if (room < 0) throw ChatException("Its formulas are too big to change on this device."); return text }

    /** Excel can keep a column of formulas as one and what differs. Gives each cell its own. */
    private fun spread(tab: Tab) {
        val masters = HashMap<String, Triple<String, Int, Int>>()
        for ((r, row) in tab.rows) for ((c, cell) in row.cells) {
            val f = cell.child("f")?.takeIf { it["t"] == "shared" } ?: continue
            val id = f["si"].orEmpty()
            if (f.text.isNotEmpty()) masters[id] = Triple(f.text, c, r)
            else masters[id]?.let { (text, column, line) -> f.text = spend(copyFormula(text, c - column, r - line)) } ?: throw ChatException(Element.DAMAGED)
            f.drop("t", "si", "ref")
        }
        file.change(tab.part)
    }

    /** Moves everything for rows or columns going in or out. */
    private fun shift(edit: Edit, asked: Shift): String {
        val tab = change(tab(edit))
        val rows = asked.rows
        val shift = if (asked.adding) asked else (if (edit.text("to") == null) asked.at else if (rows) rowNumber(edit, "to") else columnNumber(edit, "to")).let { to ->
            if (to < asked.at) edit.wrong("\"to\" should come after \"at\"")
            Shift(rows, asked.at, to - asked.at + 1, false)
        }
        val end = shift.at + shift.count - 1
        fun low(a: Area) = if (rows) a.top else a.left
        fun high(a: Area) = if (rows) a.bottom else a.right
        /** Whether it would cut through [a], which can't be done. */
        fun cuts(a: Area) = if (shift.adding) shift.at in low(a) + 1..high(a) else low(a) <= end && high(a) >= shift.at
        fun name(from: Int, to: Int) = if (rows) (if (from == to) "row $from" else "rows $from to $to") else if (from == to) "column ${column(from - 1)}" else "columns ${column(from - 1)} to ${column(to - 1)}"

        arrays(tab).firstOrNull { !it.single && cuts(it) && !(!shift.adding && low(it) >= shift.at && high(it) <= end) }?.let { edit.wrong("a formula fills $it as a whole. Do that in Excel") }
        file.links(tab.part).filter { it.kind == "pivotTable" && it.target in file }.forEach { link ->
            val place = file.tree(link.target).child("location")
            val area = place?.get("ref")?.let(Area::of) ?: return@forEach
            if (cuts(area)) edit.wrong("there's a pivot table at $area, which only Excel can change")
            place["ref"] = "${shift.moved(area)}"
            file.change(link.target)
        }
        val widest = if (rows) tab.rows.lastEntry()?.key ?: 0 else tab.rows.values.maxOfOrNull { it.cells.lastEntry()?.key ?: 0 } ?: 0
        if (shift.adding && widest >= shift.at && widest + shift.count > if (rows) LAST_ROW else LAST_COLUMN) edit.wrong("the sheet is full")
        val lostNames = tab.tables.flatMap { moveTable(edit, tab, it, shift) }

        val grew = mutableListOf<String>()
        val missed = mutableListOf<String>()
        /** Whether [sheet], a stretch of them, has this one in it and [area] would be somewhere else on it. */
        fun splits(sheet: SheetName, area: Area): Boolean {
            val ends = sheet.name.split(':').map { name -> tabs.indexOfFirst { it.name.equals(name, ignoreCase = true) } }
            return (ends.size != 2 || ends.any { it < 0 } || tabs.indexOf(tab) in ends.min()..ends.max()) && shift.moved(area) != area
        }
        fun stretch(say: String?): Nothing = edit.wrong("the formula ${say?.let { "in $it " }.orEmpty()}adds up the same cells of several sheets, which would no longer line up. Do that in Excel")
        /** [text] is on sheet [home], in row or column [host] of it if it's in a cell. */
        fun follow(text: String, home: String?, host: Int?, say: String?): String {
            var grown = false
            var below = false
            val new = changeCells(text) { sheet, area ->
                if (sheet?.elsewhere == true) return@changeCells area
                if (sheet?.several == true) { if (splits(sheet, area)) stretch(say); return@changeCells area }
                if (!(sheet?.name ?: home).equals(tab.name, ignoreCase = true)) return@changeCells area
                // A running total ends at its own row on purpose.
                val inside = host != null && home == tab.name && host in low(area)..high(area)
                if (shift.adding && !inside && high(area) > low(area)) { if (high(area) == shift.at - 1) grown = true; if (low(area) == shift.at) below = true }
                shift.moved(area, grow = !inside)
            }
            if (new == text) return text
            if (say != null && grown) grew += "$say =${WordsEdit.short(new)}"
            if (say != null && below && !grown) missed += "$say =${WordsEdit.short(new)}"
            return spend(new)
        }

        /**
         * A rule for many cells is written for the first of them, and the others count from there. So what isn't fixed
         * with a $ keeps its distance to that cell, whichever that is now.
         */
        fun followRule(text: String, areas: List<Area>): String {
            val first = areas.minOf(::low)
            val stays = areas.mapNotNull { a -> (if (shift.adding || low(a) < shift.at) low(a) else maxOf(low(a), end + 1)).takeIf { it <= high(a) } }.minOrNull() ?: return text
            val now = shift.moved(stays) ?: return text
            fun Corner.on(n: Int?) = if (n == null || n !in 1..if (rows) LAST_ROW else LAST_COLUMN) null else if (rows) copy(row = n) else copy(column = n)
            return spend(changeCells(text) { sheet, area ->
                if (sheet?.elsewhere == true || (if (rows) area.from.row else area.from.column) == 0) return@changeCells area
                if (sheet?.several == true) { if (splits(sheet, area)) stretch(null); return@changeCells area }
                val here = sheet == null || sheet.name.equals(tab.name, ignoreCase = true)
                fun fixed(c: Corner) = if (rows) c.fixedRow else c.fixedColumn
                if (here && fixed(area.from) && fixed(area.to)) return@changeCells shift.moved(area, grow = true)
                fun at(c: Corner): Corner? { val n = if (rows) c.row else c.column; return c.on(if (!fixed(c)) n + (if (here) now else stays) - first else if (here) shift.moved(n) else n) }
                at(area.from)?.let { from -> at(area.to)?.let { Area(from, it, area.single) } }
            })
        }

        spread(tab)
        moveCells(tab, shift)
        for (other in tabs) {
            // Reading a big sheet takes a while, so only if it may name this one.
            if (other !== tab && !mentions(other.part, tab.name)) continue
            if (other.tree.child("sheetData") == null) { continue }
            if (other !== tab && other.rows.values.any { row -> row.cells.values.any { c -> c.child("f").let { it != null && it["t"] == "shared" } } }) spread(other)
            var touched = other === tab
            for ((r, row) in other.rows) for ((c, cell) in row.cells) {
                val f = cell.child("f") ?: continue
                val now = if (rows) r else c
                // Where it was before moving, as that's what its ranges are about.
                val host = if (other === tab) shift.from(now) else null
                val new = follow(f.text, other.name, host, "${other.name}!${column(c - 1)}$r")
                if (new != f.text) { f.text = new; touched = true }
                if (other === tab) listOf("ref", "r1", "r2").forEach { key -> f[key]?.let(Area::of)?.let { f[key] = shift.moved(it)?.toString() ?: edit.wrong("${other.name}!${column(c - 1)}$r works from cells that would go") } }
            }
            other.tree.elements.filter { it.name != "sheetData" }.forEach { part ->
                fun each(e: Element, over: List<Area>?) {
                    val areas = if (other === tab && e.name in setOf("conditionalFormatting", "dataValidation")) (e["sqref"] ?: e.child("sqref")?.text)?.trim()?.split(' ')?.mapNotNull(Area::of)?.ifEmpty { null } else over
                    if (e.name in RULES && e.elements.isEmpty()) { val new = if (areas != null) followRule(e.text, areas) else follow(e.text, other.name, null, null); if (new != e.text) { e.text = new; touched = true } }
                    e["val"]?.takeIf { e.name == "cfvo" && e["type"] == "formula" }?.let { val new = follow(it, other.name, null, null); if (new != it) { e["val"] = new; touched = true } }
                    e["location"]?.takeIf { e.name == "hyperlink" }?.let { val new = follow(it, null, null, null); if (new != it) { e["location"] = new; touched = true } }
                    e.elements.forEach { each(it, areas) }
                }
                each(part, null)
            }
            if (touched) file.change(other.part)
        }
        moveRules(tab, shift)
        tabs.flatMap { it.tables }.distinct().forEach { part ->
            formulasIn(part, tab, setOf("calculatedColumnFormula", "totalsRowFormula")) { follow(it, tabs.first { t -> part in t.tables }.name, null, null) }
            // What a new row would get. Better nothing than an error.
            file.tree(part).all("calculatedColumnFormula").filter { !shift.adding && "#REF!" in it.text }.forEach { it.remove(); file.change(part) }
        }
        moveLinks(tab) { text, home -> follow(text, home, null, null) }
        file.parts.filter { it.startsWith("xl/charts/") && it.endsWith(".xml") }.forEach { part -> formulasIn(part, tab, setOf("f")) { follow(it, null, null, null) } }
        book.child("definedNames")?.elements?.forEach { name ->
            val new = follow(name.text, null, null, name["name"]?.takeIf { !it.startsWith("_xlnm.") }?.let { "the name $it" })
            if (new != name.text) { name.text = new; file.change(BOOK) }
        }
        file.parts.filter { it.startsWith("xl/pivotCache/pivotCacheDefinition") && it.endsWith(".xml") }.forEach { part ->
            file.tree(part).all("worksheetSource").filter { it["sheet"].equals(tab.name, ignoreCase = true) }.forEach { source ->
                source["ref"]?.let(Area::of)?.let { source["ref"] = "${shift.moved(it, grow = true) ?: edit.wrong("a pivot table is made from those cells")}"; file.change(part) }
            }
        }
        moveDrawings(tab, shift)
        known.clear()
        tab.known = null
        valuesChanged = true
        lostNames.firstOrNull { (table, column) -> used(table, column) }?.let { (table, column) -> edit.wrong("formulas go by ${if (column == null) "the name of the table $table, which would go" else "the column \"$column\" of the table $table, which would go"}. Change or take out those formulas first") }
        val what = if (shift.adding) "Added ${shift.count} ${if (rows) "row" else "column"}${if (shift.count == 1) "" else "s"} to ${tab.name}, now ${name(shift.at, end)}." else "Took out ${name(shift.at, end)} of ${tab.name}."
        fun some(all: List<String>) = all.take(8).joinToString("; ") + if (all.size > 8) "; and ${all.size - 8} more" else ""
        return what + (if (grew.isEmpty()) "" else " These now take in what was added: ${some(grew)}.") + if (missed.isEmpty()) "" else " These start right after what was added and don't take it in: ${some(missed)}."
    }

    /** Where row or column [now] was before. */
    private fun Shift.from(now: Int) = if (now < at) now else if (adding) now - count else now + count

    private fun mentions(part: String, name: String): Boolean {
        if (file.isRead(part)) return true
        val text = file.text(part)
        return name.any { it in "&<>'\"" } || text.contains(name, ignoreCase = true) || STRETCH.containsMatchIn(text)
    }

    private fun formulasIn(part: String, tab: Tab, names: Set<String>, each: (String) -> String) {
        if (part !in tab.tables && !mentions(part, tab.name)) return
        file.tree(part).all(*names.toTypedArray()).forEach { f -> val new = each(f.text); if (new != f.text) { f.text = new; file.change(part) } }
    }

    private fun moveCells(tab: Tab, shift: Shift) {
        if (shift.rows) {
            val gone = tab.rows.filterKeys { shift.moved(it) == null }.values.onEach { it.cells.values.forEach(::leave) }.mapTo(HashSet()) { it.element }
            if (gone.isNotEmpty()) tab.data.children.removeAll { it in gone }
            val moved = TreeMap<Int, Row>()
            tab.rows.forEach { (n, row) ->
                val new = shift.moved(n) ?: return@forEach
                if (new != n || row.element["r"] == null) { row.element["r"] = "$new"; row.cells.forEach { (c, cell) -> cell["r"] = "${column(c - 1)}$new" } }
                moved[new] = row
            }
            tab.rows.clear()
            tab.rows.putAll(moved)
            return
        }
        tab.rows.forEach { (n, row) ->
            val moved = TreeMap<Int, Element>()
            row.cells.forEach { (c, cell) -> val new = shift.moved(c); if (new == null) { leave(cell); cell.remove() } else { cell["r"] = "${column(new - 1)}$n"; moved[new] = cell } }
            row.cells.clear()
            row.cells.putAll(moved)
            row.element["spans"] = null
        }
        val cols = tab.tree.child("cols") ?: return
        cols.elements.forEach { col ->
            val min = col["min"]?.toIntOrNull() ?: return@forEach
            val max = col["max"]?.toIntOrNull() ?: return@forEach
            // New ones are as wide as the one before them, so that one's always taken as a stretch.
            val new = if (shift.adding && max == shift.at - 1) Area(Corner(min, 1), Corner(max + shift.count, 1), false) else shift.moved(Area(Corner(min, 1), Corner(max, 1), false))
            if (new == null) col.remove() else { col["min"] = "${new.left}"; col["max"] = "${minOf(new.right, LAST_COLUMN)}" }
        }
        if (cols.elements.isEmpty()) cols.remove()
    }

    /** What a sheet says about its cells apart from what's in them: merged ones, rules, filters, links and page breaks. */
    private fun moveRules(tab: Tab, shift: Shift) {
        fun moved(text: String, grow: Boolean) = text.split(' ').filter { it.isNotEmpty() }.mapNotNull { Area.of(it)?.let { a -> shift.moved(a, grow) } }.joinToString(" ")
        val lost = mutableListOf<Element>()
        fun each(e: Element) {
            if (e.name in setOf("selection", "pane", "sheetView", "customSheetViews")) { if (e.name != "sheetView") return }
            val sticks = e.name == "mergeCell" || e.name == "hyperlink"
            if (e.name == "autoFilter" && !shift.rows) e["ref"]?.let(Area::of)?.let { old -> shift.moved(old, grow = true)?.let { moveFilters(e, shift, old, it) } }
            listOf("ref", "sqref").forEach { key -> e[key]?.let { old ->
                val new = moved(old, !sticks)
                if (new.isEmpty() || (e.name == "mergeCell" && Area.of(new).let { it == null || (it.left == it.right && it.top == it.bottom) })) lost += e else if (new != old) e[key] = new
            } }
            if (e.name == "sqref" && e.elements.isEmpty()) moved(e.text, true).let { if (it.isEmpty()) lost += e.parent!! else e.text = it }
            if (e.name == "brk" && e.parent?.name == if (shift.rows) "rowBreaks" else "colBreaks") e["id"]?.toIntOrNull()?.let { id -> shift.moved(id + 1)?.let { e["id"] = "${it - 1}" } ?: lost.add(e) }
            e.elements.forEach(::each)
        }
        tab.tree.elements.filter { it.name != "sheetData" }.forEach(::each)
        lost.filter { it.parent != null }.forEach { e ->
            val holder = e.parent!!
            e.remove()
            if (holder !== tab.tree && holder.elements.isEmpty()) (holder.up("ext") ?: holder).remove()
        }
        tab.tree.walk { e ->
            if (e["count"] != null && e.name in COUNTED) e["count"] = "${e.elements.size}"
            if (e["manualBreakCount"] != null) e["manualBreakCount"] = "${e.elements.count { it["man"] in TRUE }}"
            e.name != "sheetData"
        }
    }

    /** A filter's columns count from its left edge. */
    private fun moveFilters(filter: Element, shift: Shift, old: Area, new: Area) = filter.all("filterColumn").forEach { f ->
        val c = f["colId"]?.toIntOrNull() ?: return@forEach
        shift.moved(old.left + c)?.let { f["colId"] = "${it - new.left}" } ?: f.remove()
    }

    /** Returns the names that go with it, of the table itself or of columns in it. */
    private fun moveTable(edit: Edit, tab: Tab, part: String, shift: Shift): List<Pair<String, String?>> {
        val table = file.change(part)
        val name = table["displayName"] ?: table["name"].orEmpty()
        val old = table["ref"]?.let(Area::of) ?: throw ChatException(Element.DAMAGED)
        val end = shift.at + shift.count - 1
        if (shift.rows && !shift.adding && shift.moved(old) != null) {
            if (heading(table) != null && old.top in shift.at..end) edit.wrong("row ${old.top} has the headings of the table $name")
            val body = old.top + (if (heading(table) == null) 0 else 1)..old.bottom - if (totals(table)) 1 else 0
            if (body.first >= shift.at && body.last <= end) edit.wrong("the table $name needs at least one row. Clear its cells with set instead")
            if (totals(table) && old.bottom in shift.at..end) table["totalsRowCount"] = null
        }
        val new = shift.moved(old, grow = !(shift.rows && totals(table)))
        if (new == null) {
            // All of it went.
            tab.tree.child("tableParts")?.let { parts ->
                val id = file.links(tab.part).first { it.target == part }
                parts.elements.filter { e -> e["r:id"] == id.id }.forEach { it.remove() }
                parts["count"] = "${parts.elements.size}"
                if (parts.elements.isEmpty()) parts.remove()
                id.element.remove()
                file.change(file.linksOf(tab.part))
            }
            file.remove(part)
            return listOf(name to null)
        }
        table["ref"] = "$new"
        table.all("autoFilter", "sortState").flatMap { listOf(it) + it.all("sortState", "sortCondition") }.forEach { e ->
            e["ref"]?.let(Area::of)?.let { area -> shift.moved(area, grow = true).let { if (it == null) e.remove() else e["ref"] = "$it" } }
        }
        if (shift.rows || new.right - new.left == old.right - old.left) return emptyList()
        val columns = table.child("tableColumns") ?: throw ChatException(Element.DAMAGED)
        val at = maxOf(shift.at, old.left) - old.left
        val lost = mutableListOf<Pair<String, String?>>()
        if (shift.adding) {
            val taken = names(table).mapTo(HashSet()) { it["name"].orEmpty().lowercase() }
            var id = names(table).maxOf { it["id"]?.toIntOrNull() ?: 0 }
            repeat(shift.count) { i ->
                val called = generateSequence(1) { it + 1 }.map { "Column$it" }.first { taken.add(it.lowercase()) }
                val beside = names(table).getOrNull(at + i)
                val column = Element.of("<${columns.prefix}tableColumn id=\"${++id}\" name=\"$called\"/>")
                if (beside == null) columns.add(column) else beside.addBefore(column)
            }
        } else names(table).drop(at).take(minOf(end, old.right) - maxOf(shift.at, old.left) + 1).forEach { lost += name to it["name"].orEmpty(); it.remove() }
        columns["count"] = "${names(table).size}"
        table.all("autoFilter").forEach { moveFilters(it, shift, old, new) }
        return lost
    }

    /** Tick boxes, lists and other controls that go with a cell, and shapes that show what one says, on any sheet. */
    private fun moveLinks(tab: Tab, follow: (String, String) -> String) {
        for (other in tabs) file.links(other.part).filter { !it.outside && it.target in file && it.kind in setOf("ctrlProp", "drawing", "vmlDrawing") }.forEach { link ->
            if (other !== tab && !mentions(link.target, tab.name)) return@forEach
            if (link.kind == "vmlDrawing") {
                val text = file.text(link.target)
                val new = text.replace(IN_VML) { m -> m.groupValues[1] + xml(follow(Raw(m.groupValues[2]).text, other.name)) + m.groupValues[3] }
                if (new != text) file.put(link.target, new.encodeToByteArray())
                return@forEach
            }
            fun each(e: Element) {
                for (key in listOf("fmlaLink", "fmlaRange", "fmlaGroup", "fmlaTxbx", "textlink")) e[key]?.takeIf { it.isNotEmpty() }?.let { old -> val new = follow(old, other.name); if (new != old) { e[key] = new; file.change(link.target) } }
                e.elements.forEach(::each)
            }
            each(file.tree(link.target))
        }
        tabs.filter { it === tab || file.isRead(it.part) || mentions(it.part, tab.name) }.forEach { other ->
            other.tree.all("controlPr").forEach { e -> for (key in listOf("linkedCell", "listFillRange")) e[key]?.let { old -> val new = follow(old, other.name); if (new != old) { e[key] = new; file.change(other.part) } } }
        }
    }

    /** Pictures, charts and comments, which count from 0. */
    private fun moveDrawings(tab: Tab, shift: Shift) {
        val axis = if (shift.rows) "row" else "col"
        fun moved(n: Int) = (shift.moved(n + 1) ?: shift.at) - 1
        fun moveAnchor(anchor: Element) = listOf("from", "to").mapNotNull { anchor.child(it)?.child(axis) }.forEach { e -> e.text.trim().toIntOrNull()?.let { e.text = "${moved(it)}" } }
        tab.tree.elements.filter { it.name != "sheetData" }.flatMap { it.all("anchor") }.forEach(::moveAnchor)
        file.links(tab.part).filter { !it.outside && it.target in file }.forEach { link ->
            when (link.kind) {
                "drawing" -> file.change(link.target).elements.filter { it["editAs"] != "absolute" }.forEach(::moveAnchor)
                "comments", "threadedComment" -> file.change(link.target).all("comment", "threadedComment").forEach { c ->
                    c["ref"]?.let(Area::of)?.let { area -> shift.moved(area).let { if (it == null) c.remove() else c["ref"] = "$it" } }
                }
                // Not always proper XML, so it's changed as text.
                "vmlDrawing" -> {
                    val row = Regex(if (shift.rows) "(<x:Row>)(\\d{1,7})(</x:Row>)" else "(<x:Column>)(\\d{1,7})(</x:Column>)")
                    val text = file.text(link.target).replace(row) { it.groupValues[1] + moved(it.groupValues[2].toInt()) + it.groupValues[3] }
                        .replace(Regex("(<x:Anchor>)([\\d\\s,]{1,200})(</x:Anchor>)")) { m ->
                            val places = m.groupValues[2].split(',').map { it.trim().toIntOrNull() ?: 0 }.toMutableList()
                            if (places.size == 8) for (i in if (shift.rows) listOf(2, 6) else listOf(0, 4)) places[i] = moved(places[i])
                            m.groupValues[1] + places.joinToString() + m.groupValues[3]
                        }
                    file.put(link.target, text.encodeToByteArray())
                }
            }
        }
    }

    // Afterwards

    /** A table's columns have to be called what its top row says, or Excel calls the file damaged. */
    private fun nameColumns(tab: Tab) = tab.tables.filter { it in file }.forEach { part ->
        val table = file.tree(part)
        val top = heading(table) ?: return@forEach
        val taken = HashSet<String>()
        names(table).forEachIndexed { i, column ->
            val cell = tab.rows[top.top]?.cells?.get(top.left + i)
            val said = cell?.let(::words)?.let { Line(it, Flavour.CELL).text }.orEmpty()
            val old = column["name"].orEmpty()
            val same = old.replace("_x000a_", "\n", ignoreCase = true).replace("_x000d_", "", ignoreCase = true) == said.replace("\r", "")
            if (!taken.add(said.lowercase()) || said.isBlank()) { if (same) return@forEachIndexed; throw ChatException("Nothing was changed: every column of the table ${table["displayName"]} needs a name of its own in ${tab.name}!${column(top.left + i - 1)}${top.top}.") }
            if (same) return@forEachIndexed
            if (used(table["displayName"] ?: table["name"].orEmpty(), old)) throw ChatException("Nothing was changed: formulas go by the column name \"$old\" of the table ${table["displayName"]}, so rename it in Excel, which changes those too.")
            column["name"] = said.replace("\n", "_x000a_")
            file.change(part)
        }
    }

    private fun used(table: String, column: String?): Boolean = (tabs.map { it.part } + tabs.flatMap { it.tables } + BOOK).filter { it in file && mentions(it, table) }.any { p ->
        fun has(e: Element): Boolean = (e.name in FORMULAS && goesBy(e.text, table, column)) || e.elements.any(::has)
        has(file.tree(p))
    }

    /** Remembers that [cell] no longer has its text. */
    private fun leave(cell: Element) { if (cell["t"] == "s") cell.child("v")?.text?.trim()?.toIntOrNull()?.let(dropped::add) }

    /** Texts are kept apart from cells. One that no cell has any more would still be in the file for anyone who looks. */
    private fun forget() {
        val part = stringsPart ?: return
        for (tab in tabs) {
            if (dropped.isEmpty()) return
            if (file.isRead(tab.part)) tab.tree.child("sheetData")?.let { tab.rows.values.forEach { row -> row.cells.values.forEach { c -> if (c["t"] == "s") c.child("v")?.text?.trim()?.toIntOrNull()?.let(dropped::remove) } } }
            else HAS_NUMBER.findAll(file.text(tab.part)).forEach { it.groupValues[1].toIntOrNull()?.let(dropped::remove) }
        }
        dropped.mapNotNull(strings::getOrNull).ifEmpty { return }.forEach { it.children.clear(); it.add(Element("${it.prefix}t")) }
        file.change(part)
    }

    /** What formulas came to is out of date, and an old total is worse than none, so Excel is left to work them out when it opens the file. */
    private fun workOutAgain() {
        tabs.forEach { tab ->
            if (!file.isRead(tab.part) && !HAS_FORMULA.containsMatchIn(file.text(tab.part))) return@forEach
            if (tab.tree.child("sheetData") == null) return@forEach
            var any = false
            tab.data.walk { cell ->
                if (cell.name == "c" && cell.child("f") != null) { cell.child("v")?.remove(); cell["t"] = null; any = true }
                cell.name == "row"
            }
            if (any) file.change(tab.part)
        }
        val calc = file.change(BOOK).child("calcPr") ?: Element("${book.prefix}calcPr").also { book.addInOrder(it, BOOK_ORDER) }
        calc["fullCalcOnLoad"] = "1"
        // The order Excel worked things out in. It makes a new one.
        file.links(BOOK).filter { it.kind == "calcChain" }.forEach { it.element.remove(); file.change(file.linksOf(BOOK)); if (it.target in file) file.remove(it.target) }
    }

    private companion object {
        const val BOOK = "xl/workbook.xml"
        const val MAIN = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
        const val MAX_CELLS = 100_000L
        const val MAX_ADDED = 5_000
        val TRUE = setOf("1", "true")
        val NUMBER = Regex("(-?\\$?|\\$-)\\s?(\\d{1,3}(?:,\\d{3})+(?:\\.\\d+)?|\\d+(?:\\.\\d+)?|\\.\\d+)\\s?(%?)")
        val HAS_FORMULA = Regex("<(\\w+:)?f[ >/]")
        val HAS_NUMBER = Regex("<(?:\\w+:)?v>\\s*(\\d{1,9})\\s*<")
        /** Sheets from one to another, as in Jan:Mar!A1. */
        val STRETCH = Regex(":(?:[\\p{L}\\p{N}_.]{1,31}|[^:<>!\"]{1,60}(?:'|&apos;|&#39;))!")
        val IN_VML = Regex("(<x:Fmla(?:Link|Range|Group|Txbx|Pict)>)([^<]{1,8200})(</x:)")
        val RULES = setOf("formula", "formula1", "formula2", "f")
        val FORMULAS = setOf("f", "calculatedColumnFormula", "totalsRowFormula", "formula", "formula1", "formula2", "definedName")
        val COUNTED = setOf("mergeCells", "dataValidations", "hyperlinks", "rowBreaks", "colBreaks", "tableParts")
        val BOOK_ORDER = "fileVersion fileSharing workbookPr workbookProtection bookViews sheets functionGroups externalReferences definedNames calcPr oleSize customWorkbookViews pivotCaches smartTagPr smartTagTypes webPublishing fileRecoveryPr webPublishObjects extLst".split(' ')
    }
}
