package app.swarm.core

/** The parts of Markdown that models actually write. Anything else stays as text. */
sealed interface Block {
    data class Paragraph(val text: String) : Block
    data class Heading(val level: Int, val text: String) : Block
    /** [name] is the file name some models put after the language. It's not [closed] while it's still being written. */
    data class Code(val language: String, val code: String, val name: String? = null, val closed: Boolean = true) : Block
    data class Quote(val blocks: List<Block>) : Block
    /** [marker] is a bullet or the number as written; [depth] starts at 0. */
    data class Item(val marker: String, val depth: Int, val text: String) : Block
    data class Table(val rows: List<List<String>>) : Block
    data object Rule : Block
}

data class Span(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val strike: Boolean = false,
    val code: Boolean = false,
    val link: String? = null,
)

private val FENCE = Regex("^(\\s*)(`{3,}|~{3,})\\s*([^`]*)$")
private val CODE_NAME = Regex("(?:^|\\s)(?:name|title|file|filename)\\s*=\\s*(?:\"([^\"]+)\"|'([^']+)'|(\\S+))", RegexOption.IGNORE_CASE)
private val HEADING = Regex("^ {0,3}(#{1,6})\\s+(.*?)\\s*#*$")
private val ITEM = Regex("^(\\s*)([-*+]|\\d{1,9}[.)])\\s+(.*)$")
private val RULE = Regex("^ {0,3}([-*_])(\\s*\\1){2,}\\s*$")
private val TABLE_LINE = Regex("^\\s*\\|?\\s*:?-+:?\\s*(\\|\\s*:?-+:?\\s*)*\\|?\\s*$")

fun parseMarkdown(text: String, quoteDepth: Int = 0): List<Block> {
    val lines = text.replace("\r\n", "\n").split('\n')
    val out = mutableListOf<Block>()
    val paragraph = mutableListOf<String>()
    val indents = ArrayDeque<Int>()
    fun flush() {
        if (paragraph.isNotEmpty()) out += Block.Paragraph(paragraph.joinToString("\n"))
        paragraph.clear()
    }
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val fence = FENCE.find(line)
        val item = ITEM.find(line)
        if (fence == null && item == null && line.isNotBlank() && !line.startsWith(" ")) indents.clear()
        when {
            fence != null -> {
                flush()
                val (indent, mark, info) = fence.destructured
                val code = mutableListOf<String>()
                i++
                while (i < lines.size && !(lines[i].trim().let { it.length >= mark.length && it.all { c -> c == mark[0] } })) {
                    code += lines[i].let { l -> l.drop(l.takeWhile { it == ' ' }.length.coerceAtMost(indent.length)) }
                    i++
                }
                val first = info.trim().substringBefore(' ').takeIf { '=' !in it }.orEmpty()
                // Some write ```html:index.html instead.
                val name = CODE_NAME.find(info)?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() } ?: first.substringAfter(':', "")
                out += Block.Code(first.substringBefore(':'), code.joinToString("\n"), name.trim().take(120).ifEmpty { null }, closed = i < lines.size)
            }
            line.isBlank() -> flush()
            HEADING.matches(line) -> {
                flush()
                val (marks, title) = HEADING.find(line)!!.destructured
                out += Block.Heading(marks.length, title)
            }
            RULE.matches(line) -> {
                flush()
                out += Block.Rule
            }
            line.trimStart().startsWith(">") && quoteDepth < 5 -> {
                flush()
                val quoted = mutableListOf<String>()
                while (i < lines.size && lines[i].trimStart().startsWith(">")) {
                    quoted += lines[i].trimStart().drop(1).removePrefix(" ")
                    i++
                }
                i--
                out += Block.Quote(parseMarkdown(quoted.joinToString("\n"), quoteDepth + 1))
            }
            item != null -> {
                flush()
                val (space, marker, body) = item.destructured
                val indent = space.replace("\t", "    ").length
                while (indents.isNotEmpty() && indents.last() > indent) indents.removeLast()
                if (indents.isEmpty() || indents.last() < indent) indents.addLast(indent)
                out += Block.Item(if (marker[0].isDigit()) marker else "•", indents.size - 1, body)
            }
            '|' in line && i + 1 < lines.size && '|' in lines[i + 1] && TABLE_LINE.matches(lines[i + 1]) -> {
                flush()
                val rows = mutableListOf(cells(line))
                i += 2
                while (i < lines.size && '|' in lines[i]) rows += cells(lines[i++])
                i--
                val width = rows.first().size
                out += Block.Table(rows.map { row -> List(width) { row.getOrElse(it) { "" } } })
            }
            // An indented line under a list item carries it on.
            line.startsWith(" ") && paragraph.isEmpty() && out.lastOrNull() is Block.Item && lines.getOrNull(i - 1)?.isNotBlank() == true -> {
                val last = out.removeAt(out.size - 1) as Block.Item
                out += last.copy(text = last.text + "\n" + line.trim())
            }
            else -> paragraph += line.trim()
        }
        i++
    }
    flush()
    return out
}

private fun cells(line: String): List<String> {
    val body = line.trim().removePrefix("|").let { if (it.endsWith("|") && !it.endsWith("\\|")) it.dropLast(1) else it }
    return body.split(Regex("(?<!\\\\)\\|")).map { it.trim().replace("\\|", "|") }
}

private val LINK = Regex("^\\[([^\\[\\]]+)]\\(\\s*((?:[^\\s()]|\\([^\\s()]*\\))+)(?:\\s+\"[^\"]*\")?\\s*\\)")
private val BARE_LINK = Regex("^https?://[^\\s<>\"`]+")

fun parseInline(text: String): List<Span> = buildList { inline(text, Span(""), this, 0) }

private fun inline(text: String, style: Span, out: MutableList<Span>, depth: Int) {
    val plain = StringBuilder()
    fun flush() {
        if (plain.isNotEmpty()) out += style.copy(text = plain.toString())
        plain.clear()
    }
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c == '\\' && i + 1 < text.length && text[i + 1] in "\\`*_{}[]()#+-.!|~>") {
            plain.append(text[i + 1])
            i += 2
            continue
        }
        if (c == '`') {
            val ticks = text.drop(i).takeWhile { it == '`' }
            val end = text.indexOf(ticks, i + ticks.length)
            if (end > 0) {
                flush()
                out += style.copy(text = text.substring(i + ticks.length, end).trim(), code = true)
                i = end + ticks.length
            } else {
                plain.append(ticks)
                i += ticks.length
            }
            continue
        }
        if (style.link == null && depth < MAX_DEPTH) {
            if (c == '[') {
                val link = LINK.find(text.substring(i))
                if (link != null) {
                    flush()
                    inline(link.groupValues[1], style.copy(link = safeLink(link.groupValues[2])), out, depth + 1)
                    i += link.value.length
                    continue
                }
            }
            if (c == 'h' && (i == 0 || !text[i - 1].isLetterOrDigit())) {
                val url = BARE_LINK.find(text.substring(i))?.value?.let(::trimUrl)
                if (url != null) {
                    flush()
                    out += style.copy(text = url, link = url)
                    i += url.length
                    continue
                }
            }
        }
        val mark = when {
            depth >= MAX_DEPTH -> null
            text.startsWith("**", i) -> "**"
            text.startsWith("__", i) -> "__"
            text.startsWith("~~", i) -> "~~"
            c == '*' || c == '_' -> c.toString()
            else -> null
        }
        val end = mark?.let { closing(text, i, it) }
        if (mark != null && end != null) {
            flush()
            val inner = when (mark) {
                "**", "__" -> style.copy(bold = true)
                "~~" -> style.copy(strike = true)
                else -> style.copy(italic = true)
            }
            inline(text.substring(i + mark.length, end), inner, out, depth + 1)
            i = end + mark.length
        } else {
            plain.append(mark ?: c)
            i += mark?.length ?: 1
        }
    }
    flush()
}

/** Where emphasis opened at [start] closes, or null if this isn't emphasis (`2 * 3`, `snake_case`). */
private fun closing(text: String, start: Int, mark: String): Int? {
    val from = start + mark.length
    if (from >= text.length || text[from].isWhitespace()) return null
    val underscore = mark[0] == '_'
    if (underscore && start > 0 && text[start - 1].isLetterOrDigit()) return null
    // Stars and underscores inside `code` don't count.
    val code = CODE.findAll(text, from).map { it.range }.toList()
    var at = text.indexOf(mark, from + 1)
    while (at > 0) {
        val inside = code.firstOrNull { at in it }
        if (inside != null) {
            at = text.indexOf(mark, inside.last + 1)
            continue
        }
        val after = text.getOrNull(at + mark.length)
        val single = mark.length == 1 && (after == mark[0] || text[at - 1] == mark[0])
        val inWord = underscore && after?.isLetterOrDigit() == true
        if (!text[at - 1].isWhitespace() && text[at - 1] != '\\' && !single && !inWord) {
            // In ***both***, the last two stars close the bold.
            return if (mark.length == 2 && after == mark[0]) at + 1 else at
        }
        at = text.indexOf(mark, at + if (single) 2 else 1)
    }
    return null
}

/** Models can write any address, so only ones a browser or mail app handles are clickable. */
private fun safeLink(url: String): String? =
    url.takeIf { listOf("https://", "http://", "mailto:").any { p -> it.startsWith(p, ignoreCase = true) } }

private val CODE = Regex("(`+)(?!`).+?(?<!`)\\1(?!`)")

/** Drops the punctuation that ends a sentence, but keeps a bracket that belongs, as in `/Mercury_(planet)`. */
private fun trimUrl(url: String): String {
    var out = url
    while (out.last() in ".,;:!?*_" || (out.last() == ')' && out.count { it == ')' } > out.count { it == '(' })) out = out.dropLast(1)
    return out
}

private const val MAX_DEPTH = 8
