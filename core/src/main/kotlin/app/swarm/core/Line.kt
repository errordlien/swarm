package app.swarm.core

/** Whose rules a paragraph follows: Word's, PowerPoint's, or a cell's in Excel. */
internal enum class Flavour { WORD, SLIDE, CELL }

/** Swap the letters from [from] up to [to] for [new]. */
internal class Swap(val from: Int, val to: Int, val new: String)

/**
 * The words of one paragraph, spread over pieces that each have their own look.
 * Changing some of them leaves every other piece, and pictures, footnotes, links
 * and marks between them, as they are.
 */
internal class Line(val element: Element, private val flavour: Flavour) {
    /** [element] holds the words, or is a tab or line break by itself. [run] is the piece with the look. */
    private class Seg(val element: Element, val run: Element?, val start: Int, val text: String) { val end get() = start + text.length }

    private var segs = find()
    val text: String get() = segs.joinToString("") { it.text }

    private fun find(): List<Seg> = buildList {
        var at = 0
        fun add(element: Element, run: Element?, text: String) { if (text.isNotEmpty()) { add(Seg(element, run, at, text)); at += text.length } }
        fun go(from: Element, run: Element?) {
            for (e in from.elements) when {
                e.name in NOT_WORDS -> Unit
                e.name == "r" -> go(e, e)
                flavour == Flavour.SLIDE -> if (e.name == "t") add(e, run, e.text) else if (e.name == "br") add(e, null, "\n")
                flavour == Flavour.CELL -> if (e.name == "t") add(e, run, e.text)
                e.name == "t" -> if (run != null) add(e, run, e.text)
                e.name == "tab" -> add(e, run, "\t")
                e.name == "cr" || (e.name == "br" && (e["type"] ?: "textWrapping") == "textWrapping") -> add(e, run, "\n")
                e.name == "noBreakHyphen" -> add(e, run, "\u2011")
                e.name !in setOf("br") -> go(e, run)
            }
        }
        go(element, null)
    }

    /** Makes the changes, which are in order and apart. New words look like most of those they replace, or else like the letter before. */
    fun change(swaps: List<Swap>) {
        if (swaps.isEmpty()) return
        if (segs.isEmpty()) return start(swaps.joinToString("") { it.new })
        val touching = HashMap<Int, MutableList<Swap>>()
        val owners = HashMap<Swap, Int>()
        var first = 0
        for (swap in swaps) {
            while (first < segs.lastIndex && segs[first].end <= swap.from) first++
            if (swap.to == swap.from) {
                val before = if (first > 0 && segs[first].start == swap.from) first - 1 else first
                owners[swap] = before
                touching.getOrPut(before) { mutableListOf() } += swap
                continue
            }
            var at = first
            var most = 0
            while (at < segs.size && segs[at].start < swap.to) {
                touching.getOrPut(at) { mutableListOf() } += swap
                val share = minOf(segs[at].end, swap.to) - maxOf(segs[at].start, swap.from)
                if (share > most) { most = share; owners[swap] = at }
                at++
            }
        }
        for ((i, all) in touching) {
            val seg = segs[i]
            val new = StringBuilder()
            var at = seg.start
            for (swap in all) {
                val to = swap.from.coerceIn(at, seg.end)
                new.append(seg.text, at - seg.start, to - seg.start)
                if (owners[swap] == i) new.append(swap.new)
                at = maxOf(at, minOf(swap.to, seg.end))
            }
            new.append(seg.text, at - seg.start, seg.text.length)
            if (new.toString() != seg.text) put(seg, new.toString())
        }
        segs = find()
    }

    /** Makes it say [new], touching only the words that differ. */
    fun say(new: String) = change(differences(text, new).ifEmpty { differences(text, new, exact = true) })

    private fun put(seg: Seg, new: String) {
        val p = seg.element.prefix
        when (flavour) {
            Flavour.WORD -> {
                seg.element.replaceWith(wordPieces(p, new))
                if (seg.run!!.elements.all { it.name == "rPr" }) seg.run.remove()
            }
            Flavour.SLIDE -> {
                val look = seg.run?.child("rPr") ?: seg.element.child("rPr")
                (seg.run ?: seg.element).replaceWith(slidePieces(p, look, new))
                // Without this an emptied box goes back to the size its text would have had.
                if (look != null && element.elements.none { it.name in setOf("r", "br", "fld", "endParaRPr") }) element.add(look.copyAs("endParaRPr"))
            }
            Flavour.CELL -> {
                if (new.isEmpty() && seg.run != null) seg.run.remove() else { seg.element.text = new; seg.element["xml:space"] = "preserve" }
                if (element.elements.none { it.name == "t" || it.name == "r" }) element.add(Element.of("<${element.prefix}t/>"), 0)
            }
        }
    }

    /** The first words in an empty paragraph. */
    private fun start(new: String) {
        if (new.isEmpty()) return
        val p = element.prefix
        when (flavour) {
            Flavour.WORD -> element.add(Element("${p}r").also { run ->
                element.child("pPr")?.child("rPr")?.let { run.add(clean(it.copy())) }
                wordPieces(p, new).forEach(run::add)
            })
            Flavour.SLIDE -> {
                val end = element.child("endParaRPr")
                val pieces = slidePieces(p, end?.copyAs("rPr"), new)
                var at = if (end == null) element.children.size else element.indexOf(end)
                pieces.forEach { element.add(it, at++) }
            }
            Flavour.CELL -> (element.child("t") ?: element.add(Element("${p}t"), 0)).let { it.text = new; it["xml:space"] = "preserve" }
        }
        segs = find()
    }

    /** The pieces with exactly the letters from [from] up to [to], cutting up those that have others too. */
    fun runs(from: Int, to: Int): List<Element> {
        cut(from)
        cut(to)
        return segs.filter { it.start >= from && it.end <= to }.mapNotNull { it.run }.distinct()
    }

    private fun cut(at: Int) {
        val i = segs.indexOfFirst { at > it.start && at < it.end }
        if (i >= 0) {
            val seg = segs[i]
            val rest = seg.element.copy()
            rest.text = seg.text.substring(at - seg.start)
            seg.element.text = seg.text.substring(0, at - seg.start)
            if (flavour == Flavour.WORD) { seg.element["xml:space"] = "preserve"; rest["xml:space"] = "preserve" }
            seg.element.addAfter(rest)
            segs = find()
        }
        val after = segs.firstOrNull { it.start == at } ?: return
        val run = after.run ?: return
        if (segs.none { it.end == at && it.run === run }) return
        val new = run.addAfter(Element(run.fullName))
        run.child("rPr")?.let { new.add(it.copy()) }
        run.children.drop(run.indexOf(after.element)).forEach { it.remove(); new.add(it) }
        segs = find()
    }

    /** The look most of it has, for new words that should match. A link's look isn't one to copy. */
    fun look(): Element? {
        val run = segs.filter { it.run != null && it.element.up("hyperlink") == null }.groupBy { it.run }.maxByOrNull { (_, all) -> all.sumOf { it.text.length } }?.key
        val look = if (run != null) run.child("rPr") else if (flavour == Flavour.SLIDE) element.child("endParaRPr")?.copyAs("rPr") else element.child("pPr")?.child("rPr")
        return look?.copy()?.let(::clean)
    }

    /** A paragraph like this one, saying [new]. */
    fun like(new: String, look: Element? = look()): Element {
        val p = element.prefix
        val made = Element("${p}p")
        element.child("pPr")?.copy()?.let { props ->
            props.elements.filter { it.name in setOf("sectPr", "pPrChange", "framePr", "pageBreakBefore") }.forEach { it.remove() }
            props.child("rPr")?.let(::clean)
            made.add(props)
        }
        if (new.isEmpty()) { if (flavour == Flavour.SLIDE && look != null) made.add(look.copyAs("endParaRPr")); return made }
        if (flavour == Flavour.SLIDE) slidePieces(p, look, new).forEach(made::add)
        else made.add(Element("${p}r").also { run -> look?.let { run.add(it.copy()) }; wordPieces(p, new).forEach(run::add) })
        return made
    }

    companion object {
        /** Words in these aren't the paragraph's own, or are worked out by Office. */
        private val NOT_WORDS = setOf(
            "pPr", "rPr", "del", "moveFrom", "drawing", "pict", "object", "AlternateContent", "oMath", "oMathPara", "rt", "fld", "endParaRPr", "rPh", "phoneticPr", "footnoteReference", "sdtPr", "sdtEndPr",
        )

        /** Leaves out what's about someone's tracked changes, or a link. */
        fun clean(look: Element): Element = look.also { l -> l.elements.filter { it.name in setOf("ins", "del", "moveFrom", "moveTo", "rPrChange", "hlinkClick", "hlinkMouseOver") }.forEach { it.remove() } }

        private fun wordPieces(p: String, text: String): List<Element> = buildList {
            val now = StringBuilder()
            fun end() { if (now.isNotEmpty()) { add(Element.of("<${p}t xml:space=\"preserve\">${xml(now.toString())}</${p}t>")); now.clear() } }
            for (c in text) when (c) {
                '\t' -> { end(); add(Element("${p}tab")) }
                '\n' -> { end(); add(Element("${p}br")) }
                '\u2011' -> { end(); add(Element("${p}noBreakHyphen")) }
                else -> now.append(c)
            }
            end()
        }

        private fun slidePieces(p: String, look: Element?, text: String): List<Element> = buildList {
            text.split('\n').forEachIndexed { i, part ->
                if (i > 0) add(Element("${p}br").also { br -> look?.let { br.add(it.copy()) } })
                if (part.isNotEmpty()) add(Element("${p}r").also { run -> look?.let { run.add(it.copy()) }; run.add(Element("${p}t")).text = part })
            }
        }

        /** For comparing: models write plain quotes, hyphens and spaces whatever the file has. */
        private fun simple(c: Char): Char = if (c == '\t' || c == '\n' || c == '\r') ' ' else soft(c)
        private fun soft(c: Char): Char = when (c) {
            '\u2018', '\u2019', '\u201B' -> '\''
            '\u201C', '\u201D' -> '"'
            '\u2010', '\u2011' -> '-'
            '\u00A0', '\u202F' -> ' '
            else -> c
        }
        fun simple(text: String): String = String(CharArray(text.length) { simple(text[it]) })

        /** Every place [wanted] is in [text], one after the other. */
        fun places(text: String, wanted: String): List<Int> {
            fun at(text: String, wanted: String) = generateSequence(text.indexOf(wanted).takeIf { it >= 0 }) { text.indexOf(wanted, it + wanted.length).takeIf { next -> next >= 0 } }.toList()
            return at(text, wanted).ifEmpty { at(simple(text), simple(wanted)) }
        }

        private fun words(text: String): List<String> = buildList {
            var at = 0
            while (at < text.length) {
                var end = at + 1
                if (text[at].isLetterOrDigit()) while (end < text.length && text[end].isLetterOrDigit()) end++
                add(text.substring(at, end))
                at = end
            }
        }

        /**
         * The fewest words to swap to get from [old] to [new], or all of them if little stays the same. Unless it's
         * to be [exact], another kind of quote or hyphen isn't a difference: nobody asked for that.
         */
        fun differences(old: String, new: String, exact: Boolean = false): List<Swap> {
            val a = words(old)
            val b = words(new)
            fun same(i: Int, j: Int) = if (exact) a[i] == b[j] else a[i].length == b[j].length && a[i].indices.all { soft(a[i][it]) == soft(b[j][it]) }
            var start = 0
            while (start < a.size && start < b.size && same(start, start)) start++
            var end = 0
            while (end < a.size - start && end < b.size - start && same(a.size - 1 - end, b.size - 1 - end)) end++
            val n = a.size - start - end
            val m = b.size - start - end
            val from = (0 until start).sumOf { a[it].length }
            if (n == 0 && m == 0) return emptyList()
            val whole = Swap(from, from + (start until start + n).sumOf { a[it].length }, b.subList(start, start + m).joinToString(""))
            if (n == 0 || m == 0 || n.toLong() * m > MAX_PAIRS) return listOf(whole)
            val best = Array(n + 1) { IntArray(m + 1) }
            // Only whole words count, or two sentences would seem alike for their spaces.
            fun worth(i: Int) = if (a[i][0].isLetterOrDigit()) a[i].length * 2 else 1
            for (i in n - 1 downTo 0) for (j in m - 1 downTo 0) {
                best[i][j] = maxOf(best[i + 1][j], best[i][j + 1])
                if (same(start + i, start + j)) best[i][j] = maxOf(best[i][j], best[i + 1][j + 1] + worth(start + i))
            }
            if (best[0][0] < maxOf(whole.to - whole.from, whole.new.length) * 2 * 2 / 5) return listOf(whole)
            val swaps = mutableListOf<Swap>()
            var i = 0
            var j = 0
            var at = from
            var gone = at
            val put = StringBuilder()
            fun settle() { if (at > gone || put.isNotEmpty()) swaps += Swap(gone, at, put.toString()); put.clear() }
            while (i < n || j < m) {
                if (i < n && j < m && same(start + i, start + j) && best[i][j] == best[i + 1][j + 1] + worth(start + i)) {
                    settle()
                    at += a[start + i].length
                    gone = at
                    i++; j++
                } else if (j < m && (i == n || best[i][j + 1] >= best[i + 1][j])) { put.append(b[start + j]); j++ }
                else { at += a[start + i].length; i++ }
            }
            settle()
            return swaps
        }

        private const val MAX_PAIRS = 1_000_000L
    }
}
