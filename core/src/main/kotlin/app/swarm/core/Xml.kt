package app.swarm.core

/** One thing met while reading XML from front to back. */
internal sealed interface Xml {
    /** [name] is without its prefix. [attributes] go by their whole names, and by those without the prefix unless that's another one's. */
    data class Open(val name: String, val attributes: Map<String, String>) : Xml
    data class Close(val name: String) : Xml
    data class Text(val text: String) : Xml
}

private val REFERENCE = Regex("&(#x[0-9a-fA-F]{1,6}|#[0-9]{1,7}|lt|gt|amp|quot|apos);")

private fun unescape(text: String): String = if ('&' !in text) text else REFERENCE.replace(text) { match ->
    when (val name = match.groupValues[1]) {
        "lt" -> "<"
        "gt" -> ">"
        "amp" -> "&"
        "quot" -> "\""
        "apos" -> "'"
        else -> (if (name[1] == 'x') name.drop(2).toInt(16) else name.drop(1).toInt()).takeIf { it != 0 && Character.isValidCodePoint(it) }?.let { String(Character.toChars(it)) }.orEmpty()
    }
}

/** Where the tag that starts at [open] ends. A quoted value may have a > in it. */
internal fun endOfTag(text: String, open: Int): Int {
    var quote = ' '
    for (i in open + 1 until text.length) {
        val c = text[i]
        if (quote != ' ') { if (c == quote) quote = ' ' } else if (c == '"' || c == '\'') quote = c else if (c == '>') return i
    }
    return text.length
}

/** What's in a tag after its name. Goes through it once: a pattern can take forever on a tag made for that. */
private fun attributes(tag: String, from: Int): List<Pair<String, String>> {
    val found = mutableListOf<Pair<String, String>>()
    var at = from
    while (true) {
        val equals = tag.indexOf('=', at)
        if (equals < 0) return found
        val name = tag.substring(at, equals).trim().substringAfterLast(' ')
        val open = (equals + 1 until tag.length).firstOrNull { !tag[it].isWhitespace() } ?: return found
        if (tag[open] != '"' && tag[open] != '\'') { at = open; continue }
        val close = tag.indexOf(tag[open], open + 1)
        if (close < 0) return found
        found += name to unescape(tag.substring(open + 1, close))
        at = close + 1
    }
}

/**
 * Reads XML from a file someone else made. It knows nothing of DTDs, so a file
 * can't use one to fetch things or to grow without end, and it goes through the
 * text once, whatever is in it.
 */
internal fun readXml(text: String, each: (Xml) -> Unit) {
    var at = 0
    while (at < text.length) {
        val open = text.indexOf('<', at).let { if (it < 0) text.length else it }
        if (open > at) each(Xml.Text(unescape(text.substring(at, open))))
        if (open == text.length) return
        fun after(end: String, from: Int) = text.indexOf(end, from).let { if (it < 0) text.length else it + end.length }
        when {
            text.startsWith("<!--", open) -> at = after("-->", open + 4)
            text.startsWith("<![CDATA[", open) -> {
                at = after("]]>", open + 9)
                each(Xml.Text(text.substring(open + 9, maxOf(open + 9, at - 3))))
            }
            text.startsWith("<!", open) || text.startsWith("<?", open) -> at = after(">", open)
            else -> {
                val end = endOfTag(text, open)
                at = minOf(end + 1, text.length)
                val tag = text.substring(open + 1, end)
                if (tag.startsWith("/")) {
                    each(Xml.Close(tag.drop(1).trim().substringAfter(':')))
                } else {
                    val name = tag.takeWhile { !it.isWhitespace() && it != '/' }
                    val attributes = if ('=' !in tag) emptyMap() else HashMap<String, String>().also { all ->
                        val found = attributes(tag, name.length)
                        all.putAll(found)
                        found.forEach { (long, value) -> all.putIfAbsent(long.substringAfter(':'), value) }
                    }
                    each(Xml.Open(name.substringAfter(':'), attributes))
                    if (tag.endsWith("/")) each(Xml.Close(name.substringAfter(':')))
                }
            }
        }
    }
}

/** Text for putting in XML. Drops what XML has no way to hold. */
internal fun xml(text: String): String = buildString(text.length + 16) {
    var i = 0
    while (i < text.length) {
        val c = text.codePointAt(i)
        i += Character.charCount(c)
        when {
            c == '&'.code -> append("&amp;")
            c == '<'.code -> append("&lt;")
            c == '>'.code -> append("&gt;")
            c == '"'.code -> append("&quot;")
            c == 9 || c == 10 || c == 13 || c in 0x20..0xD7FF || c in 0xE000..0xFFFD || c in 0x10000..0x10FFFF -> appendCodePoint(c)
        }
    }
}
