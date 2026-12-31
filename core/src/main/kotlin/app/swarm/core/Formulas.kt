package app.swarm.core

internal const val LAST_ROW = 1_048_576
internal const val LAST_COLUMN = 16_384

/** A corner of a range. Zero for the one that whole rows or columns don't have. Counted from 1. */
internal data class Corner(val column: Int, val row: Int, val fixedColumn: Boolean = false, val fixedRow: Boolean = false) {
    override fun toString() = (if (column > 0) (if (fixedColumn) "$" else "") + column(column - 1) else "") + (if (row > 0) (if (fixedRow) "$" else "") + row else "")

    companion object {
        /** Reads "B12", "\$B\$12", "B" or "12". Null for anything else. */
        fun of(text: String): Corner? {
            var i = 0
            val fixedFirst = text.startsWith("$").also { if (it) i++ }
            var column = 0
            val letters = i
            while (i < text.length && (text[i] in 'A'..'Z' || text[i] in 'a'..'z')) { column = column * 26 + (text[i].uppercaseChar() - 'A' + 1); if (++i - letters > 3) return null }
            val hasColumn = i > letters
            val fixedRow = if (hasColumn) i < text.length && text[i] == '$' && i + 1 < text.length else fixedFirst
            if (hasColumn && fixedRow) i++
            val digits = text.substring(i)
            if (digits.length > 7 || !digits.all { it in '0'..'9' } || digits.startsWith("0") || (digits.isEmpty() && !hasColumn)) return null
            val row = digits.ifEmpty { "0" }.toInt()
            if (column > LAST_COLUMN || row > LAST_ROW) return null
            return Corner(column, row, hasColumn && fixedFirst, fixedRow)
        }
    }
}

/** Cells from one corner to another, which are the same for one cell. */
internal data class Area(val from: Corner, val to: Corner, val single: Boolean) {
    override fun toString() = if (single) "$from" else "$from:$to"
    val top get() = if (from.row == 0) 1 else minOf(from.row, to.row)
    val bottom get() = if (from.row == 0) LAST_ROW else maxOf(from.row, to.row)
    val left get() = if (from.column == 0) 1 else minOf(from.column, to.column)
    val right get() = if (from.column == 0) LAST_COLUMN else maxOf(from.column, to.column)
    fun has(column: Int, row: Int) = column in left..right && row in top..bottom
    fun meets(other: Area) = left <= other.right && other.left <= right && top <= other.bottom && other.top <= bottom

    companion object {
        fun of(text: String): Area? {
            val colon = text.indexOf(':')
            if (colon < 0) return Corner.of(text)?.takeIf { it.column > 0 && it.row > 0 }?.let { Area(it, it, true) }
            val from = Corner.of(text.substring(0, colon)) ?: return null
            val to = Corner.of(text.substring(colon + 1)) ?: return null
            return Area(from, to, false).takeIf { (from.column > 0) == (to.column > 0) && (from.row > 0) == (to.row > 0) }
        }
    }
}

/** What a formula says in front of cells that are on another sheet. */
internal class SheetName(val written: String) {
    val name: String = written.removeSurrounding("'").replace("''", "'")
    /** In another file, or on a stretch of sheets. */
    val elsewhere = '[' in written
    val several = ':' in name
}

private fun Char.inName() = isLetterOrDigit() || this == '_' || this == '.' || this == '$' || this == '\\' || this == '?'

/**
 * Goes through a formula once and swaps the cells it names for what [each]
 * makes of them. Text in quotes, functions, names and table columns stay as
 * they are. Null from [each] means those cells are gone.
 */
internal fun changeCells(formula: String, each: (SheetName?, Area) -> Area?): String {
    val out = StringBuilder(formula.length + 16)
    var sheet: SheetName? = null
    var at = 0
    fun word(from: Int): Int { var i = from; while (i < formula.length && formula[i].inName()) i++; return i }
    fun quoted(from: Int): Int {
        var i = from + 1
        while (i < formula.length) { if (formula[i] == formula[from]) { if (formula.getOrNull(i + 1) == formula[from]) i++ else return i + 1 }; i++ }
        return i
    }
    fun bracketed(from: Int): Int {
        var deep = 0
        var i = from
        while (i < formula.length) {
            // A quote mark lets the next character through in a column's name.
            when (formula[i]) { '\'' -> i++; '[' -> deep++; ']' -> if (--deep == 0) return i + 1 }
            i++
        }
        return formula.length
    }
    while (at < formula.length) {
        val c = formula[at]
        var end: Int
        when {
            c == '"' -> { end = quoted(at); out.append(formula, at, end) }
            c == '#' -> {
                // An error like #REF!, whose ! isn't a sheet's. By itself it's the rest of a list that spills.
                end = ERRORS.firstOrNull { formula.startsWith(it, at) }?.let { at + it.length } ?: (at + 1)
                out.append(formula, at, end)
            }
            c == '\'' || c == '[' || c.inName() -> {
                end = when (c) { '\'' -> quoted(at); '[' -> bracketed(at).let { if (formula.getOrNull(it)?.inName() == true) word(it) else it }; else -> word(at) }
                // Sheets from one to another, as in Jan:Mar!A1.
                if (c != '\'' && c != '[' && formula.getOrNull(end) == ':') word(end + 1).let { if (it > end + 1 && formula.getOrNull(it) == '!') end = it }
                val text = formula.substring(at, end)
                if (formula.getOrNull(end) == '!') {
                    sheet = SheetName(text)
                    out.append(text).append('!')
                    at = end + 1
                    continue
                }
                val next = if (formula.getOrNull(end) == ':') word(end + 1) else end
                val area = if (c == '\'' || c == '[' || formula.getOrNull(end) == '(') null
                    else (if (next > end + 1 && formula.getOrNull(next).let { it != '(' && it != '!' && it != '[' }) Area.of(formula.substring(at, next)) else null)?.also { end = next } ?: Area.of(text)?.takeIf { formula.getOrNull(end) != '[' }
                if (area == null) out.append(formula, at, end) else out.append(each(sheet, area)?.toString() ?: "#REF!")
            }
            else -> { end = at + 1; out.append(c) }
        }
        sheet = null
        at = end
    }
    return out.toString()
}

private val ERRORS = listOf("#REF!", "#DIV/0!", "#N/A", "#NAME?", "#NULL!", "#NUM!", "#VALUE!", "#SPILL!", "#CALC!", "#GETTING_DATA")

/** The same formula for a cell further [down] and to the [right], as when copying it in Excel. */
internal fun copyFormula(formula: String, right: Int, down: Int): String {
    fun move(c: Corner): Corner? {
        val column = if (c.column == 0 || c.fixedColumn) c.column else c.column + right
        val row = if (c.row == 0 || c.fixedRow) c.row else c.row + down
        return if ((c.column > 0 && column !in 1..LAST_COLUMN) || (c.row > 0 && row !in 1..LAST_ROW)) null else c.copy(column = column, row = row)
    }
    return changeCells(formula) { _, area -> move(area.from)?.let { from -> move(area.to)?.let { Area(from, it, area.single) } } }
}

/** Rows or columns going in or out: [count] of them from [at] on. */
internal class Shift(val rows: Boolean, val at: Int, val count: Int, val adding: Boolean) {
    private val last = if (rows) LAST_ROW else LAST_COLUMN

    /** Where row or column [n] is now, or null if it's gone. */
    fun moved(n: Int): Int? = when {
        n < at -> n
        adding -> (n + count).takeIf { it <= last }
        n < at + count -> null
        else -> n - count
    }

    /** Where [area] is now. With [grow], one that ended right before the new ones takes them in, as a total should. */
    fun moved(area: Area, grow: Boolean = false): Area? {
        val from = if (rows) area.from.row else area.from.column
        val to = if (rows) area.to.row else area.to.column
        if (from == 0) return area
        val low = minOf(from, to)
        val high = maxOf(from, to)
        val newLow: Int
        val newHigh: Int
        if (adding) {
            newLow = moved(low) ?: return null
            newHigh = if (high == last) last else if (grow && high == at - 1 && high > low) high + count else moved(high) ?: return null
        } else {
            if (low >= at && high < at + count) return null
            newLow = moved(low) ?: at
            newHigh = if (high == last && low < last) last else moved(high) ?: (at - 1)
        }
        fun Corner.with(n: Int) = if (rows) copy(row = n) else copy(column = n)
        return Area(area.from.with(if (from <= to) newLow else newHigh), area.to.with(if (from <= to) newHigh else newLow), area.single)
    }
}

/** Newer functions have a longer name in files. Without it Excel shows #NAME? until someone edits the cell. */
private val NEWER = (
    "ACOT ACOTH AGGREGATE ARABIC ARRAYTOTEXT BASE BETA.DIST BETA.INV BINOM.DIST BINOM.DIST.RANGE BINOM.INV BITAND BITLSHIFT BITOR BITRSHIFT BITXOR " +
    "CEILING.MATH CEILING.PRECISE CHISQ.DIST CHISQ.DIST.RT CHISQ.INV CHISQ.INV.RT CHISQ.TEST COMBINA CONCAT CONFIDENCE.NORM CONFIDENCE.T COT COTH " +
    "COVARIANCE.P COVARIANCE.S CSC CSCH DAYS DECIMAL ERF.PRECISE ERFC.PRECISE EXPON.DIST F.DIST F.DIST.RT F.INV F.INV.RT F.TEST FILTERXML FLOOR.MATH " +
    "FLOOR.PRECISE FORECAST.ETS FORECAST.ETS.CONFINT FORECAST.ETS.SEASONALITY FORECAST.ETS.STAT FORECAST.LINEAR FORMULATEXT GAMMA GAMMA.DIST GAMMA.INV " +
    "GAMMALN.PRECISE GAUSS HYPGEOM.DIST IFNA IFS IMCOSH IMCOT IMCSC IMCSCH IMSEC IMSECH IMSINH IMTAN ISFORMULA ISOWEEKNUM LOGNORM.DIST LOGNORM.INV MAXIFS " +
    "MINIFS MODE.MULT MODE.SNGL MUNIT NEGBINOM.DIST NORM.DIST NORM.INV NORM.S.DIST NORM.S.INV NUMBERVALUE PDURATION PERCENTILE.EXC PERCENTILE.INC " +
    "PERCENTRANK.EXC PERCENTRANK.INC PERMUTATIONA PHI POISSON.DIST QUARTILE.EXC QUARTILE.INC RANK.AVG RANK.EQ RRI SEC SECH SHEET SHEETS SKEW.P STDEV.P " +
    "STDEV.S SWITCH T.DIST T.DIST.2T T.DIST.RT T.INV T.INV.2T T.TEST TEXTAFTER TEXTBEFORE TEXTJOIN UNICHAR UNICODE VALUETOTEXT VAR.P VAR.S WEIBULL.DIST " +
    "XLOOKUP XMATCH XOR Z.TEST"
).split(' ').toSet()
private val CALLED = Regex("(?<![\\w.])([A-Za-z][A-Za-z0-9.]*)(?=\\()")

/** Functions whose answers fill several cells need more in the file than Swarm writes. */
private val SPILLING = Regex("(?<![\\w.])(FILTER|SORT|SORTBY|UNIQUE|SEQUENCE|RANDARRAY|LET|LAMBDA|VSTACK|HSTACK|TEXTSPLIT|TOCOL|TOROW|GROUPBY|PIVOTBY|MAP|BYROW|BYCOL|REDUCE|SCAN|MAKEARRAY|TAKE|DROP|CHOOSECOLS|CHOOSEROWS|EXPAND|WRAPROWS|WRAPCOLS|TRIMRANGE)\\(", RegexOption.IGNORE_CASE)

/** [formula] as files have it, or null if it's one Swarm can't write. Text in quotes isn't looked at. */
internal fun storedFormula(formula: String): String? {
    val parts = formula.split('"')
    if (parts.filterIndexed { i, _ -> i % 2 == 0 }.any { SPILLING.containsMatchIn(it) }) return null
    return parts.mapIndexed { i, part -> if (i % 2 == 1) part else CALLED.replace(part) { if (it.value.uppercase() in NEWER) "_xlfn." + it.value.uppercase() else it.value } }.joinToString("\"")
}

/** Whether a formula's answer is for one cell, for one cell but by way of a list of answers, or for several. */
internal enum class Answers { ONE, FROM_MANY, MANY }

/**
 * What Excel makes of [formula]. Files say when one goes through a range cell
 * by cell, as in SUM(B2:B9*C2:C9). If this one doesn't, Excel takes only one
 * cell of each range and the answer is wrong.
 */
internal fun answers(formula: String): Answers {
    class Frame(val name: String, val start: Int) { var argument = 0; var bare = false }
    val frames = arrayListOf(Frame("", 0))
    var found = Answers.ONE
    /** Whether a list of answers in this place gives a list too, and not something made of all of them. */
    fun Frame.passes(): Boolean = when (name) {
        "" -> true
        "COUNTIF", "SUMIF", "AVERAGEIF", "LARGE", "SMALL" -> argument == 1
        "COUNTIFS" -> argument % 2 == 1
        "SUMIFS", "AVERAGEIFS", "MAXIFS", "MINIFS" -> argument >= 2 && argument % 2 == 0
        "VLOOKUP", "HLOOKUP", "MATCH", "XLOOKUP", "XMATCH" -> argument == 0
        else -> name in EACH
    }
    fun sign(from: Int, step: Int): Boolean { var i = from; while (formula.getOrNull(i) == ' ') i += step; return formula.getOrNull(i).let { it != null && (it in "+-*/^&=<>" || (step > 0 && it == '%')) } }
    fun many(from: Int, to: Int, always: Boolean = false) {
        val top = frames.last()
        if (!always && !sign(from - 1, -1) && !sign(to, 1) && (top.name == "" || !top.passes())) { if (top.name == "") top.bare = true; return }
        // This one goes through ranges by itself, but an IF in it doesn't.
        if (frames.any { it.name == "SUMPRODUCT" } && frames.none { it.name == "IF" }) return
        if (frames.all { it.passes() }) found = Answers.MANY else if (found == Answers.ONE) found = Answers.FROM_MANY
    }
    var at = 0
    var start = -1
    fun quoted(): Int { var i = at + 1; while (i < formula.length) { if (formula[i] == formula[at]) { if (formula.getOrNull(i + 1) == formula[at]) i++ else return i + 1 }; i++ }; return i }
    fun word(from: Int): Int { var i = from; while (i < formula.length && formula[i].inName()) i++; return i }
    while (at < formula.length) {
        val c = formula[at]
        val from = if (start >= 0) start else at
        start = -1
        when {
            c == '"' -> at = quoted()
            c == '{' -> at = formula.indexOf('}', at).let { if (it < 0) formula.length else it + 1 }
            c == '\'' -> { at = quoted(); if (formula.getOrNull(at) == '!') { start = from; at++ } }
            c == '(' -> { frames += Frame("", at); at++ }
            c == ')' -> {
                at++
                if (frames.size > 1) frames.removeAt(frames.lastIndex).let { if (it.name == "" && it.bare) many(it.start, at) else if (it.name in SEVERAL) many(it.start, at, always = frames.size > 1) }
            }
            c == ',' || c == ';' -> { frames.last().argument++; at++ }
            c == '[' || c.inName() -> {
                var end = word(at)
                val next = formula.getOrNull(end)
                if (next == '!') { start = from; at = end + 1; continue }
                if (next == '(') { frames += Frame(formula.substring(at, end).uppercase().removePrefix("_XLFN."), from); at = end + 1; continue }
                if (next == '[') {
                    val open = end
                    end = closing(formula, end)
                    // A column of a table, unless it's only what this row has in it.
                    if (formula.substring(open, end).let { part -> '@' !in part && listOf("#This Row", "#Totals", "#Headers").none { part.contains(it, ignoreCase = true) } } && formula.getOrNull(end)?.inName() != true) many(from, end)
                } else {
                    if (next == ':') word(end + 1).let { if (it > end + 1) end = it }
                    if (Area.of(formula.substring(at, end))?.single == false) many(from, end)
                }
                at = maxOf(end, at + 1)
            }
            else -> at++
        }
    }
    if (frames.first().bare) return Answers.MANY
    return found
}

/** Where the bracket at [from] ends. A quote mark lets the next character through in a column's name. */
private fun closing(formula: String, from: Int): Int {
    var deep = 0
    var i = from
    while (i < formula.length) {
        when (formula[i]) { '\'' -> i++; '[' -> deep++; ']' -> if (--deep == 0) return i + 1 }
        i++
    }
    return formula.length
}

/** Functions that work on one thing at a time, and so give an answer for each in a range. */
private val EACH = (
    "ABS SIGN SQRT EXP LN LOG LOG10 POWER MOD INT TRUNC ROUND ROUNDUP ROUNDDOWN MROUND CEILING FLOOR EVEN ODD FACT SIN COS TAN ASIN ACOS ATAN RADIANS DEGREES " +
        "LEN LEFT RIGHT MID TRIM CLEAN UPPER LOWER PROPER TEXT VALUE NUMBERVALUE FIND SEARCH SUBSTITUTE REPLACE REPT EXACT CHAR CODE UNICHAR UNICODE TEXTBEFORE TEXTAFTER " +
        "YEAR MONTH DAY HOUR MINUTE SECOND WEEKDAY WEEKNUM ISOWEEKNUM DATE TIME DATEVALUE TIMEVALUE EDATE EOMONTH DAYS DATEDIF " +
        "IF IFS SWITCH CHOOSE IFERROR IFNA NOT N T ISNUMBER ISTEXT ISNONTEXT ISBLANK ISERROR ISERR ISNA ISEVEN ISODD ISLOGICAL ROW COLUMN"
).split(' ').toSet()
/** Functions whose own answer is a list. */
private val SEVERAL = setOf("TRANSPOSE", "MMULT", "MINVERSE", "MUNIT", "FREQUENCY", "LINEST", "LOGEST", "TREND", "GROWTH", "MODE.MULT")

/** Whether [formula] goes by the name of [table], or of its [column] if there is one. */
internal fun goesBy(formula: String, table: String, column: String?): Boolean {
    val written = column?.replace(Regex("['\\[\\]#@]")) { "'" + it.value }
    var at = 0
    while (at < formula.length) {
        val c = formula[at]
        if (c == '"' || c == '\'') { at = formula.indexOf(c, at + 1).let { if (it < 0) formula.length else it + 1 }; continue }
        if (c != '[' && !c.inName()) { at++; continue }
        var end = at
        while (end < formula.length && formula[end].inName()) end++
        val name = formula.substring(at, end)
        val part = if (formula.getOrNull(end) == '[') closing(formula, end).let { to -> formula.substring(end, to).also { end = to } } else ""
        if (name.equals(table, ignoreCase = true) || (name.isEmpty() && written != null)) {
            if (written == null) return true
            if (part.contains("[$written]", ignoreCase = true) || part.contains("[@$written]", ignoreCase = true)) return true
        }
        at = maxOf(end, at + 1)
    }
    return false
}

/** Whether [code] is a way to show numbers that Excel knows. With any other it calls the file damaged. */
internal fun isNumberFormat(code: String): Boolean {
    val parts = mutableListOf(StringBuilder())
    var at = 0
    while (at < code.length) {
        when (val c = code[at]) {
            '"' -> { at = code.indexOf('"', at + 1); if (at < 0) return false }
            '\\', '_', '*' -> if (++at >= code.length) return false
            '[' -> { val end = code.indexOf(']', at); if (end < 0 || !IN_BRACKETS.matches(code.substring(at + 1, end))) return false; if (code.substring(at + 1, end).all { it in "hmsHMS" }) parts.last().append(code[at + 1]); at = end }
            ';' -> parts += StringBuilder()
            else -> parts.last().append(c)
        }
        at++
    }
    return parts.size <= 4 && parts.all { part ->
        val rest = part.toString().replace(Regex("AM/PM|A/P", RegexOption.IGNORE_CASE), "h")
        if (rest.trim().equals("General", ignoreCase = true) || rest.count { it == '@' } == 1 && rest.none { it.isLetterOrDigit() || it == '#' || it == '?' }) return@all true
        val plain = rest.replace(Regex("E[+-](?=[0#?])", RegexOption.IGNORE_CASE), "")
        if ('@' in plain || plain.any { it.isLetter() && it !in "dmyhsDMYHS" }) return@all false
        // Fractions of a second are the only digits a date has.
        plain.none { it.isLetter() } || plain.replace(Regex("(?<=[sS])\\.0{1,3}"), "").none { it in "0123456789#?" }
    }
}
private val IN_BRACKETS = Regex("(black|blue|cyan|green|magenta|red|white|yellow|color ?\\d{1,2}|h{1,2}|m{1,2}|s{1,2}|(<|>|=|<=|>=|<>)-?\\d+(\\.\\d+)?|\\$[^\\[\\]\"]{0,20})", RegexOption.IGNORE_CASE)
