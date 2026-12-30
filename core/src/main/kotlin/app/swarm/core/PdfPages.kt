package app.swarm.core

import java.io.InputStream

enum class PdfFont(private val file: String) {
    REGULAR("LiberationSans-Regular"), BOLD("LiberationSans-Bold"), ITALIC("LiberationSans-Italic"), BOLD_ITALIC("LiberationSans-BoldItalic"), MONO("LiberationMono-Regular");

    fun open(): InputStream = PdfFont::class.java.getResourceAsStream("/app/swarm/fonts/$file.ttf")!!
}

/** Draws a PDF. Everything is in points from the top left of the page. */
interface PdfCanvas : AutoCloseable {
    fun newPage(width: Float, height: Float)
    /** Whether [font] has this character. */
    fun has(font: PdfFont, character: Int): Boolean
    fun width(font: PdfFont, size: Float, text: String): Float
    /** [y] is the line the letters stand on, and [colour] is 0xRRGGBB. */
    fun text(font: PdfFont, size: Float, text: String, x: Float, y: Float, colour: Int)
    fun box(x: Float, y: Float, width: Float, height: Float, colour: Int)
    /** A PNG or JPEG. */
    fun picture(bytes: ByteArray, x: Float, y: Float, width: Float, height: Float)
    fun link(url: String, x: Float, y: Float, width: Float, height: Float)
    fun finish(title: String): ByteArray
}

/** Lays Markdown out on A4 pages. Remembers characters its fonts don't have in [missing]. */
internal class PdfPages(private val canvas: PdfCanvas, private val picture: (String) -> ByteArray?) {
    private var y = 0f
    private var page = 0
    val missing = LinkedHashSet<String>()

    private class Word(val text: String, val font: PdfFont, val size: Float, val colour: Int, val link: String?, val width: Float, val space: Boolean, val strike: Boolean)

    fun write(blocks: List<Block>, title: String): ByteArray {
        turn()
        blocks.forEachIndexed { i, block -> put(block, blocks.getOrNull(i + 1), LEFT) }
        return canvas.finish(title)
    }

    private fun turn() {
        canvas.newPage(WIDTH, HEIGHT)
        page++
        y = TOP
        val number = page.toString()
        canvas.text(PdfFont.REGULAR, 9f, number, (WIDTH - canvas.width(PdfFont.REGULAR, 9f, number)) / 2, HEIGHT - 30, QUIET)
    }

    private fun room(height: Float) { if (y + height > BOTTOM && y > TOP) turn() }

    private fun put(block: Block, next: Block?, left: Float) {
        when (block) {
            is Block.Heading -> {
                val size = floatArrayOf(22f, 17f, 14f, 12.5f, 11.5f, 11f)[block.level - 1]
                if (y > TOP) y += size * 0.6f
                // A heading alone at the foot of a page belongs with what comes after it.
                room(size * 1.3f + 40)
                words(block.text, size, left, bold = true)
                y += size * 0.35f
            }
            is Block.Paragraph -> {
                val shown = pictureIn(block.text)
                if (shown != null) image(shown, left) else { words(block.text, BODY, left); y += 7 }
            }
            is Block.Item -> {
                val indent = left + 14 + block.depth * 16
                room(BODY * LINE)
                draw(PdfFont.REGULAR, BODY, block.marker, indent - 5 - canvas.width(PdfFont.REGULAR, BODY, clean(PdfFont.REGULAR, block.marker)), y + BODY, INK)
                words(block.text, BODY, indent)
                y += if (next is Block.Item) 2 else 7
            }
            is Block.Code -> {
                val room = WIDTH - RIGHT - left - 16
                val each = canvas.width(PdfFont.MONO, 9f, "0")
                val lines = block.code.replace("\t", "    ").lines().flatMap { if (it.isEmpty()) listOf("") else it.chunked((room / each).toInt()) }
                lines.forEach { line ->
                    room(13f)
                    canvas.box(left, y, WIDTH - RIGHT - left, 13f, SHADE)
                    draw(PdfFont.MONO, 9f, line, left + 8, y + 9.5f, INK)
                    y += 13
                }
                y += 9
            }
            is Block.Quote -> {
                val from = y
                val on = page
                block.blocks.forEachIndexed { i, inner -> put(inner, block.blocks.getOrNull(i + 1), left + 14) }
                val top = if (page == on) from else TOP
                canvas.box(left + 2, top, 2.5f, maxOf(0f, y - top - 6), RULE)
            }
            is Block.Table -> table(block.rows, left)
            Block.Rule -> { room(16f); canvas.box(left, y + 6, WIDTH - RIGHT - left, 0.7f, RULE); y += 16 }
        }
    }

    private fun image(name: String, left: Float) {
        val bytes = picture(name) ?: throw ChatException("There's no picture called \"$name\" in this chat to put in it.")
        val (w, h) = pictureSize(bytes) ?: throw ChatException("\"$name\" can't go in a document. It has to be a PNG or JPEG.")
        val scale = minOf(1f, (WIDTH - RIGHT - left) / (w * 0.75f), (BOTTOM - TOP) * 0.8f / (h * 0.75f)) * 0.75f
        room(h * scale)
        canvas.picture(bytes, left, y, w * scale, h * scale)
        y += h * scale + 10
    }

    private fun split(text: String, size: Float, bold: Boolean = false): List<List<Word>> = text.split('\n').map { line ->
        parseInline(line).flatMap { span ->
            val strong = bold || span.bold
            val font = if (span.code) PdfFont.MONO else if (strong && span.italic) PdfFont.BOLD_ITALIC else if (strong) PdfFont.BOLD else if (span.italic) PdfFont.ITALIC else PdfFont.REGULAR
            val shown = if (span.code) size * 0.92f else size
            Regex("\\S+\\s*|\\s+").findAll(span.text).map { match ->
                val word = clean(font, match.value.trimEnd())
                Word(word, font, shown, if (span.link != null) BLUE else INK, span.link, canvas.width(font, shown, word), match.value.last().isWhitespace(), span.strike)
            }.toList()
        }
    }

    /** Breaks words into lines no wider than [room]. */
    private fun wrap(all: List<List<Word>>, room: Float): List<List<Word>> = all.flatMap { words ->
        val lines = mutableListOf(mutableListOf<Word>())
        var used = 0f
        words.flatMap { if (it.width <= room) listOf(it) else pieces(it, room) }.forEach { word ->
            val joined = lines.last().lastOrNull()?.space == false
            if (used + word.width > room && lines.last().isNotEmpty()) {
                // Two spans with no space between them stay together.
                val carry = if (joined) lines.last().takeLastWhile { !it.space }.takeIf { it.size < lines.last().size }.orEmpty() else emptyList()
                repeat(carry.size) { lines.last().removeLast() }
                lines += carry.toMutableList()
                used = carry.sumOf { it.width.toDouble() }.toFloat()
            }
            lines.last() += word
            used += word.width + if (word.space) gap(word) else 0f
        }
        lines
    }

    private fun pieces(word: Word, room: Float): List<Word> {
        val out = mutableListOf<Word>()
        var rest = word.text
        while (rest.isNotEmpty()) {
            var n = rest.length
            while (n > 1 && canvas.width(word.font, word.size, rest.take(n)) > room) n = (n * 3 / 4).coerceAtLeast(1)
            if (n < rest.length && rest[n - 1].isHighSurrogate()) n = if (n > 1) n - 1 else 2
            val part = rest.take(n)
            rest = rest.drop(n)
            out += Word(part, word.font, word.size, word.colour, word.link, canvas.width(word.font, word.size, part), word.space && rest.isEmpty(), word.strike)
        }
        return out
    }

    private fun gap(word: Word) = canvas.width(PdfFont.REGULAR, word.size, " ")

    private fun words(text: String, size: Float, left: Float, bold: Boolean = false) {
        wrap(split(text, size, bold), WIDTH - RIGHT - left).forEach { line ->
            room(size * LINE)
            line(line, left, y + size)
            y += size * LINE
        }
    }

    private fun line(words: List<Word>, left: Float, base: Float) {
        var x = left
        words.forEach { word ->
            if (word.text.isNotEmpty()) canvas.text(word.font, word.size, word.text, x, base, word.colour)
            val end = word.width + if (word.space) gap(word) else 0f
            if (word.strike) canvas.box(x, base - word.size * 0.3f, end, 0.6f, word.colour)
            word.link?.let { canvas.box(x, base + 1.5f, end, 0.5f, word.colour); canvas.link(it, x, base - word.size, end, word.size * 1.25f) }
            x += end
        }
    }

    private fun table(rows: List<List<String>>, left: Float) {
        val size = 9.5f
        val columns = rows.first().size
        val room = WIDTH - RIGHT - left
        val cells = rows.mapIndexed { i, row -> row.map { split(it.replace(Regex("<br\\s*/?>"), "\n"), size, bold = i == 0) } }
        // As wide as the text wants, squeezed to fit, but never narrower than a longest word or a fair share.
        fun want(column: Int) = cells.maxOf { row -> row[column].maxOf { line -> line.sumOf { (it.width + gapOf(it)).toDouble() } } }.toFloat() + 2 * PAD
        fun least(column: Int) = minOf(room / columns, cells.maxOf { row -> row[column].flatten().maxOfOrNull { it.width } ?: 0f } + 2 * PAD)
        val wants = List(columns, ::want)
        val leasts = List(columns, ::least)
        val spare = maxOf(0f, room - leasts.sum())
        val over = wants.zip(leasts) { w, l -> maxOf(0f, w - l) }
        val widths = if (wants.sum() <= room) wants.map { it * minOf(room / wants.sum(), 1.6f) } else leasts.zip(over) { l, o -> l + if (over.sum() > 0) spare * o / over.sum() else 0f }
        y += 2
        cells.forEachIndexed { i, row ->
            val lines = row.mapIndexed { c, cell -> wrap(cell, widths[c] - 2 * PAD + 0.1f) }
            val height = lines.maxOf { it.size }
            room(minOf(height, 3) * size * LINE + 2 * PAD)
            canvas.box(left, y, widths.sum(), 0.6f, RULE)
            if (i == 0) canvas.box(left, y + 0.6f, widths.sum(), PAD + size * LINE * height, SHADE)
            y += PAD
            repeat(height) { n ->
                if (y + size * LINE > BOTTOM) turn()
                var x = left
                lines.forEachIndexed { c, cell -> cell.getOrNull(n)?.let { line(it, x + PAD, y + size) }; x += widths[c] }
                y += size * LINE
            }
            y += PAD / 2
        }
        canvas.box(left, y, widths.sum(), 0.6f, RULE)
        y += 12
    }

    private fun gapOf(word: Word) = if (word.space) gap(word) else 0f

    private fun draw(font: PdfFont, size: Float, text: String, x: Float, y: Float, colour: Int) = clean(font, text).let { if (it.isNotEmpty()) canvas.text(font, size, it, x, y, colour) }

    private fun clean(font: PdfFont, text: String): String {
        if (text.all { it.code in 0x20..0x7E }) return text
        return buildString {
            text.codePoints().forEach { c ->
                when {
                    canvas.has(font, c) -> appendCodePoint(c)
                    c < 0x20 || Character.getType(c) == Character.FORMAT.toInt() || c in 0xFE00..0xFE0F -> Unit
                    Character.isSpaceChar(c) -> append(' ')
                    else -> { append('?'); if (missing.size < 20) missing += String(Character.toChars(c)) }
                }
            }
        }
    }

    private companion object {
        const val WIDTH = 595.28f
        const val HEIGHT = 841.89f
        const val LEFT = 62f
        const val RIGHT = 62f
        const val TOP = 62f
        const val BOTTOM = HEIGHT - 58
        const val BODY = 11f
        const val LINE = 1.38f
        const val PAD = 5f
        const val INK = 0x1F2328
        const val QUIET = 0x7A828A
        const val BLUE = 0x1A5FB4
        const val SHADE = 0xF1F3F5
        const val RULE = 0xC4CAD0
    }
}

private val PICTURE = Regex("^!\\[([^]]*)]\\(\\s*<?([^)>]+?)>?\\s*\\)$")

/** The file a paragraph shows, if all it does is show a picture. */
internal fun pictureIn(paragraph: String): String? = PICTURE.find(paragraph.trim())?.groupValues?.get(2)

/** Width and height of a PNG or JPEG in pixels, or null if it's neither. */
internal fun pictureSize(bytes: ByteArray): Pair<Int, Int>? {
    fun at(i: Int) = bytes[i].toInt() and 0xFF
    fun two(i: Int) = at(i) shl 8 or at(i + 1)
    val size = when (SwarmController.imageType(bytes)) {
        "image/png" -> if (bytes.size < 24) null else (two(16) shl 16 or two(18)) to (two(20) shl 16 or two(22))
        "image/jpeg" -> {
            var i = 2
            var found: Pair<Int, Int>? = null
            while (found == null && i + 9 < bytes.size && at(i) == 0xFF) {
                val marker = at(i + 1)
                if (marker in 0xC0..0xCF && marker !in setOf(0xC4, 0xC8, 0xCC)) found = two(i + 7) to two(i + 5)
                i += if (marker == 0xFF) 1 else 2 + two(i + 2)
            }
            found
        }
        else -> null
    }
    return size?.takeIf { (w, h) -> w in 1..30_000 && h in 1..30_000 }
}
