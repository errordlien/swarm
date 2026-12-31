package app.swarm.core

/** Something in an XML file that can be changed while the rest is written back exactly as it was. */
internal sealed class Node { var parent: Element? = null }

/** Text between tags, a comment or anything else that isn't an element, as it was written. */
internal class Raw(val source: String) : Node() {
    val text: String get() = StringBuilder().also { out -> readXml(source) { if (it is Xml.Text) out.append(it.text) } }.toString()
}

/** [tag] is what's between the < and > of its opening tag, without a closing slash. */
internal class Element(private var tag: String) : Node() {
    val children = ArrayList<Node>()
    /** With its prefix, like "w:p". */
    val fullName: String get() = tag.substring(0, nameEnd())
    val name: String = fullName.substringAfter(':')
    /** "w:" or "", for making others like it. */
    val prefix: String get() = fullName.let { if (':' in it) it.substringBefore(':') + ":" else "" }

    private fun nameEnd(): Int { var i = 0; while (i < tag.length && !tag[i].isWhitespace()) i++; return i }

    /** Where each attribute's name and value are in [tag]. */
    private inline fun attributes(each: (name: String, start: Int, from: Int, to: Int) -> Boolean) {
        var at = nameEnd()
        while (at < tag.length) {
            while (at < tag.length && tag[at].isWhitespace()) at++
            val start = at
            val equals = tag.indexOf('=', at)
            if (equals < 0) return
            var open = equals + 1
            while (open < tag.length && tag[open].isWhitespace()) open++
            val close = if (open < tag.length && (tag[open] == '"' || tag[open] == '\'')) tag.indexOf(tag[open], open + 1) else -1
            if (close < 0) throw ChatException(DAMAGED)
            if (!each(tag.substring(start, equals).trimEnd(), start, open + 1, close)) return
            at = close + 1
        }
    }

    /** By its whole name, or else by the part after the prefix. */
    operator fun get(wanted: String): String? {
        var found: String? = null
        attributes { name, _, from, to ->
            if (name == wanted || (found == null && name.substringAfter(':') == wanted && !name.startsWith("xmlns"))) found = tag.substring(from, to)
            name != wanted
        }
        return found?.let { Raw(it).text }
    }

    /** Sets the attribute with this whole name, or drops it if [value] is null. */
    operator fun set(wanted: String, value: String?) {
        var done = false
        attributes { name, start, from, to ->
            if (name != wanted) return@attributes true
            tag = if (value == null) tag.substring(0, start).trimEnd() + tag.substring(to + 1) else tag.substring(0, from - 1) + "\"${xml(value)}\"" + tag.substring(to + 1)
            done = true
            false
        }
        if (!done && value != null) tag = tag.trimEnd() + " $wanted=\"${xml(value)}\""
    }

    /** Drops the attributes whose name, without the prefix, is one of [names]. */
    fun drop(vararg names: String) {
        val gone = mutableListOf<String>()
        attributes { name, _, _, _ -> if (name.substringAfter(':') in names) gone += name; true }
        gone.forEach { this[it] = null }
    }

    /** The names of its attributes, spaces declared here included. */
    fun attributeNames(): List<String> = buildList { attributes { name, _, _, _ -> add(name); true } }

    val elements: List<Element> get() = children.filterIsInstance<Element>()
    fun child(name: String): Element? = children.firstOrNull { it is Element && it.name == name } as Element?

    /** Everything under it with this name, not looking inside those it finds. */
    fun all(vararg names: String): List<Element> = buildList { walk { if (it.name in names) { add(it); false } else true } }

    /** Goes through all that's under it, and into what [each] says yes to. */
    fun walk(each: (Element) -> Boolean) { for (c in children.toList()) if (c is Element && each(c)) c.walk(each) }

    fun up(name: String): Element? = generateSequence(parent) { it.parent }.firstOrNull { it.name == name }

    /** The words directly in it. */
    var text: String
        get() = children.joinToString("") { (it as? Raw)?.text.orEmpty() }
        set(value) { children.clear(); if (value.isNotEmpty()) add(Raw(xml(value))) }

    fun <T : Node> add(node: T, at: Int = children.size): T { node.parent = this; children.add(at, node); return node }
    fun indexOf(node: Node): Int = children.indexOfFirst { it === node }

    fun copy(): Element = Element(tag).also { new -> children.forEach { new.add(if (it is Element) it.copy() else Raw((it as Raw).source)) } }

    /** The same, attributes and all, under another [name]. */
    fun copyAs(name: String): Element = copy().let { old -> Element(prefix + name + tag.substring(nameEnd())).also { new -> old.children.toList().forEach(new::add) } }

    fun write(out: StringBuilder) {
        out.append('<').append(tag)
        if (children.isEmpty()) { out.append("/>"); return }
        out.append('>')
        children.forEach { if (it is Element) it.write(out) else out.append((it as Raw).source) }
        out.append("</").append(fullName).append('>')
    }

    override fun toString() = StringBuilder().also(::write).toString()

    companion object {
        const val DAMAGED = "It looks damaged."
        /** Deeper than any real file, and safe to go down by calls. */
        private const val MAX_DEEP = 300

        /** Reads a whole file, whose first element this is. Unlike [readXml] it's strict, as what it can't follow it could spoil. */
        fun read(source: String): Element {
            var root: Element? = null
            var open: Element? = null
            var deep = 0
            var at = 0
            while (at < source.length) {
                val start = source.indexOf('<', at).let { if (it < 0) source.length else it }
                if (start > at) open?.add(Raw(source.substring(at, start)))
                if (start == source.length) break
                fun after(end: String, from: Int) = source.indexOf(end, from).let { if (it < 0) throw ChatException(DAMAGED) else it + end.length }
                if (source.startsWith("<!--", start) || source.startsWith("<![CDATA[", start) || source.startsWith("<?", start)) {
                    at = if (source[start + 1] == '?') after("?>", start) else if (source[start + 2] == '-') after("-->", start + 4) else after("]]>", start + 9)
                    open?.add(Raw(source.substring(start, at)))
                    continue
                }
                // A list of its own abbreviations, which no office program writes.
                if (source.startsWith("<!", start)) throw ChatException(DAMAGED)
                val end = endOfTag(source, start)
                if (end == source.length) throw ChatException(DAMAGED)
                at = end + 1
                if (source[start + 1] == '/') {
                    if (open == null || source.substring(start + 2, end).trimEnd() != open.fullName) throw ChatException(DAMAGED)
                    open = open.parent
                    deep--
                    continue
                }
                val closed = source[end - 1] == '/'
                val new = Element(source.substring(start + 1, if (closed) end - 1 else end).trimEnd())
                if (new.name.isEmpty() || (open == null && root != null)) throw ChatException(DAMAGED)
                open?.add(new)
                if (root == null) root = new
                if (!closed) { open = new; if (++deep > MAX_DEEP) throw ChatException(DAMAGED) }
            }
            return root?.takeIf { open == null } ?: throw ChatException(DAMAGED)
        }

        /** A piece written here, in the prefixes of where it's going. */
        fun of(source: String): Element = read(source)
    }
}

internal fun Node.remove() { parent?.children?.let { all -> all.removeAt(all.indexOfFirst { it === this }) }; parent = null }
internal fun Node.replaceWith(others: List<Node>) { val into = parent!!; var at = into.indexOf(this); remove(); others.forEach { into.add(it, at++) } }
internal fun <T : Node> Node.addAfter(new: T): T = parent!!.let { it.add(new, it.indexOf(this) + 1) }
internal fun <T : Node> Node.addBefore(new: T): T = parent!!.let { it.add(new, it.indexOf(this)) }

/** Puts [new] in [this] where [order] says it goes. Office calls a file damaged when some things are out of order. */
internal fun Element.addInOrder(new: Element, order: List<String>): Element {
    val place = order.indexOf(new.name)
    val before = children.indexOfFirst { it is Element && order.indexOf(it.name).let { other -> other > place } }
    return add(new, if (before < 0) children.size else before)
}
