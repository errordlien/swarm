package app.swarm.core

/** How cells look in an Excel file. A cell only has a number for its look, and looks are never changed here, as others share them: new ones go after. */
internal class SheetStyles(private val file: OfficePackage, private val part: String) {
    private val sheet = file.tree(part)
    private val looks = sheet.child("cellXfs") ?: throw ChatException(Element.DAMAGED)
    private val known = looks.elements.toMutableList()
    private val codes = sheet.child("numFmts")?.elements.orEmpty().associateTo(HashMap()) { (it["numFmtId"]?.toIntOrNull() ?: -1) to it["formatCode"].orEmpty() }
    private val made = HashMap<Pair<Int, Any>, Int>()

    private fun format(look: Int): Int = known.getOrNull(look)?.get("numFmtId")?.toIntOrNull() ?: 0
    fun isDate(look: Int): Boolean = format(look).let { it in 14..22 || it in 27..36 || it in 45..47 || it in 50..58 || codes[it]?.let(::dated) != null }
    fun isText(look: Int): Boolean = format(look).let { it == 49 || codes[it] == "@" }
    /** Whether it's for numbers and nothing else, so "1,200" there means a number. */
    fun isNumber(look: Int): Boolean = format(look).let { !isDate(look) && (it in 1..13 || it in 37..44 || it == 48 || codes[it]?.any { c -> c == '0' || c == '#' } == true) }

    /** The number for a look like [look] but showing numbers as [code]. */
    fun withFormat(look: Int, code: String): Int = made.getOrPut(look to code) {
        add(look) { xf ->
            val id = BUILT_IN[code] ?: codes.entries.firstOrNull { it.value == code }?.key ?: maxOf(164, (codes.keys.maxOrNull() ?: 0) + 1).also { id ->
                codes[id] = code
                val all = sheet.child("numFmts") ?: sheet.add(Element("${sheet.prefix}numFmts"), 0)
                all.add(Element.of("<${sheet.prefix}numFmt numFmtId=\"$id\" formatCode=\"${xml(code)}\"/>"))
                all["count"] = "${all.elements.size}"
            }
            xf["numFmtId"] = "$id"
            xf["applyNumberFormat"] = "1"
        }
    }

    fun with(look: Int, new: Looks): Int = made.getOrPut(look to new) {
        add(look) { xf ->
            val p = sheet.prefix
            if (listOf(new.bold, new.italic, new.underline, new.strike, new.colour, new.size, new.font).any { it != null }) {
                val fonts = sheet.child("fonts") ?: throw ChatException(Element.DAMAGED)
                val font = fonts.elements.getOrNull(xf["fontId"]?.toIntOrNull() ?: 0)?.copy() ?: Element("${p}font")
                fun set(name: String, attribute: String?, value: String?) {
                    font.child(name)?.remove()
                    if (attribute != null) font.addInOrder(Element.of("<$p$name $attribute=\"${xml(value!!)}\"/>"), FONT)
                }
                fun mark(name: String, on: Boolean?) { if (on == null) return; font.child(name)?.remove(); if (on) font.addInOrder(Element("$p$name"), FONT) }
                mark("b", new.bold); mark("i", new.italic); mark("strike", new.strike); mark("u", new.underline)
                new.colour?.let { set("color", "rgb", "FF$it") }
                new.size?.let { set("sz", "val", "$it".removeSuffix(".0")) }
                new.font?.let { set("scheme", null, null); set("name", "val", it) }
                fonts.add(font)
                fonts["count"] = "${fonts.elements.size}"
                xf["fontId"] = "${fonts.elements.size - 1}"
                xf["applyFont"] = "1"
            }
            new.fill?.let { colour ->
                val fills = sheet.child("fills") ?: throw ChatException(Element.DAMAGED)
                fills.add(Element.of("<${p}fill><${p}patternFill patternType=\"solid\"><${p}fgColor rgb=\"FF$colour\"/><${p}bgColor indexed=\"64\"/></${p}patternFill></${p}fill>"))
                fills["count"] = "${fills.elements.size}"
                xf["fillId"] = "${fills.elements.size - 1}"
                xf["applyFill"] = "1"
            }
            new.align?.let { (xf.child("alignment") ?: xf.add(Element("${p}alignment"), 0))["horizontal"] = it; xf["applyAlignment"] = "1" }
        }
    }

    private fun add(like: Int, change: (Element) -> Unit): Int {
        // Excel's own limit.
        if (known.size >= 65_000) throw ChatException("This workbook has as many different looks as Excel allows.")
        val new = known.getOrNull(like)?.copy() ?: Element.of("<${sheet.prefix}xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\"/>")
        change(new)
        looks.add(new)
        known += new
        looks["count"] = "${known.size}"
        file.change(part)
        return known.size - 1
    }

    private companion object {
        val BUILT_IN = mapOf("General" to 0, "0" to 1, "0.00" to 2, "#,##0" to 3, "#,##0.00" to 4, "0%" to 9, "0.00%" to 10, "@" to 49)
        val FONT = "b i strike condense extend outline shadow u vertAlign sz color name family charset scheme".split(' ')
    }
}
