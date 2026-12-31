package app.swarm.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * A Word, Excel or PowerPoint file being changed. Parts are only read when
 * asked for, and those nobody changes are copied as they are, so pictures,
 * macros, charts and whatever Swarm knows nothing of stay in it.
 */
internal class OfficePackage(private val bytes: ByteArray) {
    private val source = HashMap<String, ByteArray>()
    private val trees = LinkedHashMap<String, Element>()
    private val changed = LinkedHashSet<String>()
    private val made = LinkedHashMap<String, ByteArray>()
    private val gone = HashSet<String>()
    private val names = LinkedHashSet<String>()
    private var room = MAX_TREES

    init {
        unzip(bytes, { it.endsWith(".xml") || it.endsWith(".rels") || it.endsWith(".vml") }) { name, part -> names += name; if (part != null) source[name] = part; true }
    }

    val parts: List<String> get() = names.filter { it !in gone }
    operator fun contains(name: String) = name in names && name !in gone
    val signed: Boolean get() = parts.any { it.startsWith("_xmlsignatures/") }

    /** Whether [tree] has already read it. */
    fun isRead(name: String) = name in trees

    fun text(name: String): String {
        if (name in changed) return "${trees[name]}"
        val part = made[name] ?: source[name] ?: throw ChatException(Element.DAMAGED)
        return plain(part) ?: throw ChatException(Element.DAMAGED)
    }

    /** What's in a part. Say so with [change] after changing it. */
    fun tree(name: String): Element = trees.getOrPut(name) {
        val text = text(name)
        room -= text.length
        if (room < 0) throw ChatException("It's too big to change on this device.")
        Element.read(text)
    }

    fun change(name: String): Element = tree(name).also { changed += name }

    /** All of a part, pictures and other things in no list of ours included. */
    fun whole(name: String): ByteArray {
        made[name]?.let { return it }
        var found: ByteArray? = null
        unzip(bytes, { it == name }) { _, part -> if (part != null) found = part; part == null }
        return found ?: throw ChatException(Element.DAMAGED)
    }

    fun put(name: String, bytes: ByteArray) { names += name; gone -= name; trees -= name; changed -= name; made[name] = bytes }
    fun put(name: String, tree: Element) { names += name; gone -= name; trees[name] = tree; changed += name }

    /** Takes a part out, with its links and what says its type. */
    fun remove(name: String) {
        gone += name
        gone += linksOf(name)
        types().elements.filter { it.name == "Override" && it["PartName"]?.removePrefix("/") == name }.forEach { it.remove() }
    }

    /** Takes out what [of] linked to, on and on, unless the rest of the file still uses it. What people take out shouldn't go along unseen. */
    fun removeUnused(of: Collection<Link>) {
        fun reach(from: Collection<Link>) = HashSet<String>().also { found ->
            val next = ArrayDeque(from)
            while (next.isNotEmpty()) next.removeFirst().let { if (!it.outside && it.target in this && found.add(it.target)) next += links(it.target) }
        }
        val asked = reach(of)
        val top = links("")
        if (asked.isNotEmpty() && top.isNotEmpty()) (asked - reach(top)).forEach(::remove)
    }

    private fun types() = change("[Content_Types].xml")

    fun typeOf(name: String): String? = tree("[Content_Types].xml").elements.let { all ->
        all.firstOrNull { it.name == "Override" && it["PartName"]?.removePrefix("/") == name } ?: all.firstOrNull { it.name == "Default" && it["Extension"].equals(name.substringAfterLast('.'), ignoreCase = true) }
    }?.get("ContentType")

    fun type(name: String, type: String) = types().let { it.add(Element.of("<${it.prefix}Override PartName=\"/${xml(name)}\" ContentType=\"${xml(type)}\"/>")) }

    /** A name like [like] that nothing has yet: slide3.xml gives slide12.xml. */
    fun free(like: String): String {
        val end = like.substringAfterLast('/').let { if ('.' in it) "." + it.substringAfterLast('.') else "" }
        val base = like.removeSuffix(end).trimEnd { it in '0'..'9' }
        return generateSequence(1) { it + 1 }.map { "$base$it$end" }.first { name -> names.none { it.equals(name, ignoreCase = true) } }
    }

    class Link(val id: String, val kind: String, val target: String, val outside: Boolean, val element: Element)

    fun linksOf(name: String) = name.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" } + "_rels/${name.substringAfterLast('/')}.rels"

    fun links(of: String): List<Link> {
        val rels = linksOf(of)
        if (rels !in this) return emptyList()
        return tree(rels).elements.filter { it.name == "Relationship" }.map {
            val outside = it["TargetMode"] == "External"
            val target = it["Target"].orEmpty()
            Link(it["Id"].orEmpty(), it["Type"].orEmpty().substringAfterLast('/'), if (outside) target else if (target.startsWith("/")) target.drop(1) else tidyPath("${of.substringBeforeLast('/', "")}/$target"), outside, it)
        }
    }

    /** Links [of] to another part, and returns the id for it. [type] is the whole kind, as in others of the same kind. */
    fun link(of: String, type: String, target: String): String {
        val rels = linksOf(of)
        if (rels !in this) put(rels, Element.of("<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"/>"))
        val all = change(rels)
        val taken = all.elements.mapNotNullTo(HashSet()) { it["Id"]?.lowercase() }
        val id = generateSequence(1) { it + 1 }.map { "rId$it" }.first { it.lowercase() !in taken }
        all.add(Element.of("<${all.prefix}Relationship Id=\"$id\" Type=\"${xml(type)}\" Target=\"/${xml(target)}\"/>"))
        return id
    }

    /** The file as it is now. */
    fun finish(): ByteArray {
        val out = ByteArrayOutputStream(bytes.size + 64 * 1024)
        ZipOutputStream(out).use { zip ->
            fun now(name: String): ByteArray? = if (name in changed) StringBuilder(HEAD).also(trees.getValue(name)::write).toString().encodeToByteArray() else made[name]
            val written = HashSet<String>()
            val buffer = ByteArray(16 * 1024)
            var left = MAX_COPIED
            ZipInputStream(ByteArrayInputStream(bytes)).use { old ->
                for (entry in generateSequence { old.nextEntry }) {
                    if (entry.name in gone || entry.isDirectory) continue
                    // Two of one name: programs differ on which counts, so there's no telling what the person sees.
                    if (!written.add(entry.name)) throw ChatException(Element.DAMAGED)
                    zip.putNextEntry(ZipEntry(entry.name))
                    val new = now(entry.name)
                    if (new != null) zip.write(new) else while (true) {
                        val count = old.read(buffer)
                        if (count < 0) break
                        left -= count
                        if (left < 0) throw ChatException("It's too big once unpacked.")
                        zip.write(buffer, 0, count)
                    }
                    zip.closeEntry()
                }
            }
            (made.keys + changed).filter { it !in gone && written.add(it) }.forEach { name -> zip.putNextEntry(ZipEntry(name)); zip.write(now(name)!!); zip.closeEntry() }
        }
        return out.toByteArray()
    }

    private companion object {
        const val HEAD = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
        /** In letters. As a tree it takes several times that. */
        const val MAX_TREES = 32 * 1024 * 1024
        const val MAX_COPIED = 256L * 1024 * 1024
    }
}

/** Follows the .. in a path inside the file. */
internal fun tidyPath(path: String): String {
    val out = ArrayDeque<String>()
    path.split('/').forEach { if (it == "..") out.removeLastOrNull() else if (it != "." && it.isNotEmpty()) out.addLast(it) }
    return out.joinToString("/")
}
