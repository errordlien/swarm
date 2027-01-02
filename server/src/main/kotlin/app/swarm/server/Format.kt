package app.swarm.server

import app.swarm.core.Block
import app.swarm.core.Span
import app.swarm.core.parseInline
import app.swarm.core.parseMarkdown

fun escape(text: String): String = buildString {
    text.forEach { c -> append(when (c) { '&' -> "&amp;"; '<' -> "&lt;"; '>' -> "&gt;"; '"' -> "&quot;"; '\'' -> "&#39;"; else -> c }) }
}

/** What a model wrote as HTML, using only tags that Matrix allows. Everything in it is escaped, so it's safe on a page too. */
fun html(markdown: String): String = blocks(parseMarkdown(markdown))

internal fun blocks(all: List<Block>): String = buildString {
    // The lists that are open, by their tag.
    val lists = ArrayDeque<String>()
    fun close(depth: Int) { while (lists.size > depth) append("</li></${lists.removeLast()}>") }
    all.forEach { block ->
        if (block !is Block.Item) close(0)
        when (block) {
            is Block.Paragraph -> append("<p>${inline(block.text)}</p>")
            is Block.Heading -> append("<h${block.level}>${inline(block.text)}</h${block.level}>")
            is Block.Code -> append("<pre><code${if (Regex("[A-Za-z0-9+#-]{1,30}").matches(block.language)) " class=\"language-${block.language}\"" else ""}>${escape(block.code)}</code></pre>")
            is Block.Quote -> append("<blockquote>${blocks(block.blocks)}</blockquote>")
            is Block.Table -> append("<table>" + block.rows.mapIndexed { i, row -> "<tr>" + row.joinToString("") { if (i == 0) "<th>${inline(it)}</th>" else "<td>${inline(it)}</td>" } + "</tr>" }.joinToString("") + "</table>")
            Block.Rule -> append("<hr>")
            is Block.Item -> {
                val tag = if (block.marker[0].isDigit()) "ol" else "ul"
                val depth = minOf(block.depth, lists.size)
                close(depth + 1)
                if (lists.size == depth + 1 && lists.last() != tag) close(depth)
                if (lists.size == depth + 1) append("</li>") else {
                    val from = block.marker.dropLast(1).toIntOrNull()?.takeIf { tag == "ol" && it != 1 }
                    append(if (from != null) "<ol start=\"$from\">" else "<$tag>")
                    lists.addLast(tag)
                }
                append("<li>${inline(block.text)}")
            }
        }
    }
    close(0)
}

private fun inline(text: String) = parseInline(text).joinToString("", transform = ::span)

private fun span(span: Span): String {
    var out = escape(span.text).replace("\n", "<br>")
    if (span.code) out = "<code>$out</code>"
    if (span.strike) out = "<del>$out</del>"
    if (span.italic) out = "<em>$out</em>"
    if (span.bold) out = "<strong>$out</strong>"
    return span.link?.let { "<a href=\"${escape(it)}\">$out</a>" } ?: out
}

/** A long answer in parts that fit in a message, cut between paragraphs where it can be. */
fun parts(markdown: String, limit: Int = 12_000): List<String> {
    if (markdown.length <= limit) return listOf(markdown)
    val out = mutableListOf<String>()
    val part = StringBuilder()
    // Inside a block of code, the line that opened it.
    var fence: String? = null
    fun end() {
        if (part.isBlank()) return
        out += part.toString().trimEnd() + if (fence != null) "\n```" else ""
        part.clear()
        fence?.let { part.append(it).append('\n') }
    }
    markdown.lineSequence().flatMap { line -> if (line.length <= limit / 2) sequenceOf(line) else line.chunked(limit / 2).asSequence() }.forEach { line ->
        val full = part.length + line.length + 5 > limit
        if (full || (line.isBlank() && fence == null && part.length > limit * 3 / 4)) end()
        part.append(line).append('\n')
        if (line.trimStart().startsWith("```")) fence = if (fence == null) line else null
    }
    fence = null
    end()
    return out
}
