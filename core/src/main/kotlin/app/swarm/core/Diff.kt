package app.swarm.core

import kotlinx.serialization.json.JsonObject

/**
 * One line of a comparison, as it was and as it is now. Both when it's the
 * same or was changed, one when it was added or taken out, and neither when
 * [skipped] lines that didn't change are left out here.
 */
data class DiffRow(val left: Int?, val old: String?, val right: Int?, val new: String?, val skipped: Int = 0) {
    val same: Boolean get() = old != null && old == new
}

/** The changes to one file, from a patch. */
data class DiffFile(val name: String, val rows: List<DiffRow>)

/** More pairs of lines than this to compare takes too long, so the whole part counts as replaced. */
private const val MAX_PAIRS = 4_000_000L
private const val CONTEXT = 3

/** Compares two texts line by line, leaving out long stretches that are the same. Hidden characters show. */
fun compare(before: String, after: String): List<DiffRow> {
    val a = lines(before)
    val b = lines(after)
    var start = 0
    while (start < a.size && start < b.size && a[start] == b[start]) start++
    var end = 0
    while (end < a.size - start && end < b.size - start && a[a.size - 1 - end] == b[b.size - 1 - end]) end++
    val rows = mutableListOf<DiffRow>()
    for (i in 0 until start) rows += DiffRow(i + 1, a[i], i + 1, b[i])
    val n = a.size - start - end
    val m = b.size - start - end
    val gone = mutableListOf<Int>()
    val added = mutableListOf<Int>()
    fun settle() {
        for (i in 0 until maxOf(gone.size, added.size)) {
            val l = gone.getOrNull(i)
            val r = added.getOrNull(i)
            rows += DiffRow(l?.plus(1), l?.let(a::get), r?.plus(1), r?.let(b::get))
        }
        gone.clear(); added.clear()
    }
    if (n.toLong() * m <= MAX_PAIRS) {
        // How many lines the rest of each has in common, from every pair of places.
        val common = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) for (j in m - 1 downTo 0) {
            common[i][j] = if (a[start + i] == b[start + j]) common[i + 1][j + 1] + 1 else maxOf(common[i + 1][j], common[i][j + 1])
        }
        var i = 0
        var j = 0
        while (i < n || j < m) when {
            i < n && j < m && a[start + i] == b[start + j] -> { settle(); rows += DiffRow(start + i + 1, a[start + i], start + j + 1, b[start + j]); i++; j++ }
            j == m || (i < n && common[i + 1][j] >= common[i][j + 1]) -> gone += start + i++
            else -> added += start + j++
        }
    } else {
        gone += start until start + n
        added += start until start + m
    }
    settle()
    for (i in end downTo 1) rows += DiffRow(a.size - i + 1, a[a.size - i], b.size - i + 1, b[b.size - i])
    return folded(rows)
}

private fun lines(text: String) = if (text.isEmpty()) emptyList() else visible(text).removeSuffix("\n").split('\n')

private fun folded(rows: List<DiffRow>): List<DiffRow> {
    val near = BooleanArray(rows.size)
    rows.forEachIndexed { i, row -> if (!row.same) for (k in maxOf(0, i - CONTEXT)..minOf(rows.lastIndex, i + CONTEXT)) near[k] = true }
    val out = mutableListOf<DiffRow>()
    var skipped = 0
    fun gap() { if (skipped > 0) out += DiffRow(null, null, null, null, skipped); skipped = 0 }
    rows.forEachIndexed { i, row -> if (near[i]) { gap(); out += row } else skipped++ }
    gap()
    return out
}

internal const val OURS = "<<<<<<<"
internal const val THEIRS = ">>>>>>>"

/** Which line of [b] each line of [a] is, or -1 for those that went. */
private fun matches(a: List<String>, b: List<String>): IntArray {
    val out = IntArray(a.size) { -1 }
    var start = 0
    while (start < a.size && start < b.size && a[start] == b[start]) { out[start] = start; start++ }
    var end = 0
    while (end < a.size - start && end < b.size - start && a[a.size - 1 - end] == b[b.size - 1 - end]) { out[a.size - 1 - end] = b.size - 1 - end; end++ }
    val n = a.size - start - end
    val m = b.size - start - end
    if (n == 0 || m == 0 || n.toLong() * m > MAX_PAIRS) return out
    val common = Array(n + 1) { IntArray(m + 1) }
    for (i in n - 1 downTo 0) for (j in m - 1 downTo 0) common[i][j] = if (a[start + i] == b[start + j]) common[i + 1][j + 1] + 1 else maxOf(common[i + 1][j], common[i][j + 1])
    var i = 0
    var j = 0
    while (i < n && j < m) when {
        a[start + i] == b[start + j] -> { out[start + i] = start + j; i++; j++ }
        common[i + 1][j] >= common[i][j + 1] -> i++
        else -> j++
    }
    return out
}

/** What [before] comes to with the changes of both, and how many places they clash in. Those have both versions, marked the way Git does. */
internal fun merged(before: String, ours: String, theirs: String, us: String, them: String): Pair<String, Int> {
    val a = before.split('\n')
    val o = ours.split('\n')
    val t = theirs.split('\n')
    val inOurs = matches(a, o)
    val inTheirs = matches(a, t)
    val out = mutableListOf<String>()
    var clashes = 0
    var i = 0
    var j = 0
    var k = 0
    while (i < a.size || j < o.size || k < t.size) {
        if (i < a.size && inOurs[i] == j && inTheirs[i] == k) { out += a[i]; i++; j++; k++; continue }
        // On to the next line that all three have.
        val next = (i until a.size).firstOrNull { inOurs[it] >= j && inTheirs[it] >= k }
        val was = a.subList(i, next ?: a.size)
        val mine = o.subList(j, next?.let(inOurs::get) ?: o.size)
        val other = t.subList(k, next?.let(inTheirs::get) ?: t.size)
        when {
            mine == other || other == was -> out += mine
            mine == was -> out += other
            else -> { clashes++; out += "$OURS $us"; out += mine; out += "======="; out += other; out += "$THEIRS $them" }
        }
        i += was.size; j += mine.size; k += other.size
    }
    return out.joinToString("\n") to clashes
}

private val HUNK = Regex("^@@ -(\\d{1,9})(?:,\\d+)? \\+(\\d{1,9})(?:,\\d+)? @@")

/** Reads a patch as git writes them, or as models do, with parts missing. Empty if there's nothing like one in it. */
fun parsePatch(text: String): List<DiffFile> {
    val files = mutableListOf<DiffFile>()
    var name = ""
    var rows = mutableListOf<DiffRow>()
    var left: Int? = null
    var right: Int? = null
    val gone = mutableListOf<Pair<Int?, String>>()
    val added = mutableListOf<Pair<Int?, String>>()
    fun settle() {
        for (i in 0 until maxOf(gone.size, added.size)) rows += DiffRow(gone.getOrNull(i)?.first, gone.getOrNull(i)?.second, added.getOrNull(i)?.first, added.getOrNull(i)?.second)
        gone.clear(); added.clear()
    }
    fun finish() {
        settle()
        if (rows.isNotEmpty()) files += DiffFile(name, rows)
        rows = mutableListOf(); left = null; right = null
    }
    fun named(line: String) = line.drop(4).substringBefore('\t').trim().removePrefix("a/").removePrefix("b/")
    val all = visible(text).trimEnd('\n').split('\n')
    var at = 0
    while (at < all.size) {
        val line = all[at++]
        val hunk = HUNK.find(line)
        when {
            line.startsWith("diff --git ") -> { finish(); name = line.substringAfterLast(" b/") }
            line.startsWith("--- ") && all.getOrNull(at)?.startsWith("+++ ") == true -> {
                if (rows.isNotEmpty() || gone.isNotEmpty() || added.isNotEmpty()) finish()
                val new = named(all[at++])
                name = if (new == "/dev/null") named(line) else new
            }
            hunk != null -> {
                settle()
                val from = hunk.groupValues[1].toInt()
                val skipped = from - (left ?: 1)
                if (rows.isNotEmpty() || skipped > 0) rows += DiffRow(null, null, null, null, maxOf(1, skipped))
                left = from
                right = hunk.groupValues[2].toInt()
            }
            line.startsWith("@@") || line.startsWith("\\ No newline") -> Unit
            line.startsWith("-") -> { if (added.isNotEmpty()) settle(); gone += left to line.drop(1); left = left?.plus(1) }
            line.startsWith("+") -> { added += right to line.drop(1); right = right?.plus(1) }
            left == null && (line.startsWith("index ") || line.startsWith("new file") || line.startsWith("deleted file") || line.startsWith("similarity ") || line.startsWith("rename ") || line.startsWith("old mode") || line.startsWith("new mode")) -> Unit
            else -> { settle(); rows += DiffRow(left, line.removePrefix(" "), right, line.removePrefix(" ")); left = left?.plus(1); right = right?.plus(1) }
        }
    }
    finish()
    return if (files.any { file -> file.rows.any { it.skipped == 0 && !it.same } }) files else emptyList()
}

/** What a call does to a file, line by line, or null if it isn't that kind of call or all of it couldn't be shown. */
fun fileChange(call: ToolCall): List<DiffRow>? {
    val arguments = parse(call.arguments) as? JsonObject ?: return null
    return when (call.name) {
        "edit_file", "edit_github_file" -> compare(arguments.text("old_text") ?: return null, arguments.text("new_text") ?: return null)
            // It's a piece from somewhere in the file, so its lines have no numbers.
            .map { it.copy(left = null, right = null) }
        "update_project_doc" -> if (!arguments.text("old_text").isNullOrEmpty()) compare(arguments.text("old_text")!!, arguments.text("new_text").orEmpty()).map { it.copy(left = null, right = null) }
            else compare(call.before ?: return null, arguments.text("content") ?: return null)
        "write_file" -> compare(call.before ?: return null, arguments.text("content") ?: return null)
        else -> null
    }?.takeIf { rows -> rows.any { it.skipped == 0 } }
}
