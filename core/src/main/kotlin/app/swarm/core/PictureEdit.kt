package app.swarm.core

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** The pictures in a Word, Excel or PowerPoint file, in [parts] with what to call each. New ones come from [find], by their name in the chat. */
internal class PictureEdit(private val file: OfficePackage, parts: List<Pair<String, String>>, private val find: (String) -> ByteArray?) {
    private class One(val part: String, val where: String, val element: Element)

    /** Numbered from 1 for the model. */
    private val all = ArrayList<One>()
    private var numbered = 0

    init {
        parts.forEach { (part, where) ->
            file.tree(part).walk { e ->
                if (e.name == "pic" && blip(e) != null) all += One(part, where, e)
                e.name !in setOf("Fallback", "del", "moveFrom")
            }
        }
        numbered = all.size
    }

    private fun blip(pic: Element): Element? = pic.child("blipFill")?.child("blip")
    /** The attribute with the link to it, whatever its prefix. */
    private fun Element.embed(): String? = attributeNames().firstOrNull { it.substringAfter(':') == "embed" }
    private fun link(one: One): OfficePackage.Link? = blip(one.element)?.let { b -> b.embed()?.let { b[it] } }?.let { id -> file.links(one.part).firstOrNull { it.id == id && !it.outside && it.target in file } }
    /** What says its name and what it shows: Word keeps that twice. */
    private fun abouts(pic: Element) = listOfNotNull(pic.elements.firstOrNull { it.name.startsWith("nv") }?.child("cNvPr"), (pic.up("inline") ?: pic.up("anchor"))?.takeIf { it.all("pic").size == 1 }?.child("docPr"))
    private fun about(pic: Element) = abouts(pic).firstNotNullOfOrNull { a -> a["descr"]?.trim()?.ifEmpty { null } } ?: abouts(pic).firstNotNullOfOrNull { it["name"] }.orEmpty()
    private fun frame(pic: Element): Pair<Long, Long>? = pic.child("spPr")?.child("xfrm")?.child("ext")?.let { e -> (e["cx"]?.toLongOrNull() ?: 0) to (e["cy"]?.toLongOrNull() ?: 0) }?.takeIf { it.first > 0 && it.second > 0 }

    /** The list, or nothing if there are none. [near] says which paragraph a picture is in. */
    fun show(near: (Element) -> Int? = { null }): String = if (all.isEmpty()) "" else "Pictures:\n" + fitting(all.take(MAX_LISTED).mapIndexed { i, one ->
        val size = frame(one.element)?.let { (w, h) -> ", ${cm(w)} by ${cm(h)} cm" }.orEmpty()
        val at = near(one.element)?.let { ", in paragraph $it" }.orEmpty()
        val same = link(one)?.let { l -> all.count { it !== one && link(it)?.target == l.target } }?.takeIf { it > 0 }?.let { ", used ${it + 1} times" }.orEmpty()
        "[picture ${i + 1}] ${visible(about(one.element)).replace('\n', ' ').take(200).ifEmpty { "no description" }} (${one.where}$at$size$same)"
    })

    /** As many as leave room for the words. */
    private fun fitting(lines: List<String>): String {
        var room = MAX_LETTERS
        val some = lines.takeWhile { room -= it.length + 1; room >= 0 }
        return some.joinToString("\n") + if (some.size < all.size) "\n[${all.size - some.size} more, up to number ${all.size}. look_at_pictures shows them by number.]" else ""
    }

    /** The pictures themselves, and the numbers of those that can't be shown. */
    fun looks(numbers: List<Int>): Pair<List<Look>, List<Int>> {
        val shown = mutableListOf<Look>()
        val not = mutableListOf<Int>()
        var size = 0L
        (numbers.ifEmpty { (1..numbered).toList() }).forEach { n ->
            val bytes = if (shown.size < MAX_LOOKS) all.getOrNull(n - 1)?.let(::link)?.let { file.whole(it.target) } else null
            val type = bytes?.let(SwarmController::imageType)
            if (bytes == null || type == null || size + bytes.size > MAX_LOOKED) not += n else { size += bytes.size; shown += Look("picture $n", type, bytes) }
        }
        return shown to not
    }

    /** Whether it's still there, as edits to words and slides can take it along. */
    private fun here(one: One) = one.part in file && generateSequence(one.element) { it.parent }.last() === file.tree(one.part)

    private fun need(edit: Edit): One {
        val n = edit.number("picture") ?: edit.wrong("\"picture\" is missing. It's the number of a picture, from open_document")
        if (n !in 1..numbered) edit.wrong(if (numbered == 0) "there are no pictures in it that can be changed" else "there's no picture $n. They go from 1 to $numbered")
        return all[n - 1].also { if (!here(it)) edit.wrong("an earlier edit took picture $n out") }
    }

    class New(val bytes: ByteArray, val type: String, val width: Int, val height: Int, val name: String, val about: String, val sideways: Boolean)

    private fun new(edit: Edit): New {
        val name = edit.need("image")
        val bytes = find(name) ?: edit.wrong("there's no picture called \"$name\" in this chat")
        val type = SwarmController.imageType(bytes)?.takeIf { it in ENDINGS }
        val (w, h) = pictureSize(bytes)?.takeIf { type != null && it.first > 0 && it.second > 0 } ?: edit.wrong("\"$name\" isn't a PNG or JPEG")
        return New(bytes, type!!, w, h, name, edit.text("about")?.trim()?.ifEmpty { null } ?: name, type == "image/jpeg" && turned(bytes))
    }

    private fun New.note() = if (sideways) " This photo relies on a note in it to be shown the right way up, which Office may ignore, so it could be on its side. Tell the person." else ""

    /** Puts [new] in the file and returns its link from [part]. */
    private fun store(part: String, new: New): String {
        val top = part.substringBefore('/')
        val name = file.free("$top/media/image.${ENDINGS.getValue(new.type)}")
        file.put(name, new.bytes)
        file.type(name, new.type)
        // Files in ISO's strict form have another name for it.
        val strict = file.links(part).any { it.element["Type"].orEmpty().startsWith(STRICT) }
        return file.link(part, if (strict) "$STRICT/relationships/image" else IMAGE, name)
    }

    /** Changes what's in the frame. The frame stays, so nothing around it moves, and a picture of another shape is fitted in whole. */
    private fun swap(edit: Edit): String {
        val asked = need(edit)
        val new = new(edit)
        val old = link(asked)?.target
        val these = if (edit.yes("all") == true && old != null) all.filter { here(it) && link(it)?.target == old } else listOf(asked)
        val lost = these.groupBy { it.part }.flatMap { (part, some) ->
            val id = store(part, new)
            val before = some.mapNotNull(::link)
            val shapes = some.map { shape(it) }
            some.forEachIndexed { i, one ->
                val blip = blip(one.element)!!
                val embed = blip.embed() ?: edit.wrong("that picture isn't in the file, only linked to")
                blip[embed] = id
                blip.drop("link")
                // Another copy of the old one, as a drawing, which would be shown instead.
                blip.child("extLst")?.remove()
                fit(one.element, shapes[i], new)
                abouts(one.element).forEach { it["descr"] = new.about; if (it["title"] != null) it["title"] = null }
                settle(one)
            }
            unlink(part, before)
        }
        file.removeUnused(lost)
        val n = edit.number("picture")
        return "Picture $n is now \"${new.name}\", in the same place and size.${if (these.size > 1) " It was used ${these.size} times, and all are changed." else ""}${new.note()}"
    }

    /** How wide its frame is for its height. One in a slide's placeholder may only have it in the layout, and then the part of the old picture that shows has the same shape. */
    private fun shape(one: One): Double? {
        frame(one.element)?.let { (w, h) -> return w.toDouble() / h }
        val (w, h) = link(one)?.let { pictureSize(file.whole(it.target)) } ?: return null
        val cut = one.element.child("blipFill")?.child("srcRect")
        fun left(a: String, b: String) = 1 - listOf(a, b).sumOf { cut?.get(it)?.toDoubleOrNull() ?: 0.0 } / 100_000
        return (w * left("l", "r") / (h * left("t", "b"))).takeIf { it > 0 && it.isFinite() }
    }

    private fun fit(pic: Element, shape: Double?, new: New) {
        val fill = pic.child("blipFill")!!
        fill.child("srcRect")?.remove()
        if (shape == null) return
        val own = new.width.toDouble() / new.height
        if (abs(own / shape - 1) < 0.01) return
        // Less than nothing cut off leaves room beside it.
        val rect = Element("${blip(pic)!!.prefix}srcRect")
        if (own > shape) (-(own / shape - 1) / 2 * 100_000).roundToInt().let { rect["t"] = "$it"; rect["b"] = "$it" }
        else (-(shape / own - 1) / 2 * 100_000).roundToInt().let { rect["l"] = "$it"; rect["r"] = "$it" }
        blip(pic)!!.addAfter(rect)
    }

    private fun settle(one: One) {
        file.change(one.part)
        generateSequence(one.element.up("Choice")) { it.up("Choice") }.toList().forEach { choice -> choice.parent?.child("Fallback")?.remove() }
    }

    /** Takes out those of [links] that nothing in [part] uses any more. */
    private fun unlink(part: String, links: List<OfficePackage.Link>): List<OfficePackage.Link> {
        val ids = links.mapTo(HashSet()) { it.id }
        fun keep(e: Element) { e.attributeNames().forEach { name -> e[name]?.let(ids::remove) }; e.elements.forEach(::keep) }
        keep(file.tree(part))
        val lost = links.filter { it.id in ids }.distinctBy { it.id }
        if (lost.isNotEmpty()) { lost.forEach { it.element.remove() }; file.change(file.linksOf(part)) }
        return lost
    }

    private fun delete(edit: Edit): String {
        val one = need(edit)
        val pic = one.element
        val id = abouts(pic).firstOrNull()?.get("id")
        if (id != null && file.tree(one.part).child("timing")?.all("spTgt")?.any { it["spid"] == id } == true) edit.wrong("that picture is animated, and taking it out would damage the slide. Swap it, or ask the person to take it out in PowerPoint")
        val before = listOfNotNull(link(one))
        settle(one)
        // The whole of what holds it, unless it's one of several there.
        val holder = listOf("drawing", "twoCellAnchor", "oneCellAnchor", "absoluteAnchor").firstNotNullOfOrNull { pic.up(it) }?.takeIf { it.all("pic", "sp", "wsp", "graphicFrame", "grpSp", "wgp", "cxnSp").let { inside -> inside.size == 1 && inside[0] === pic } }
        val out = holder ?: pic
        val wrapped = out.parent?.takeIf { it.name == "Choice" && it.elements.size == 1 }?.parent
        (wrapped ?: out).remove()
        file.removeUnused(unlink(one.part, before))
        return "Took out picture ${edit.number("picture")}."
    }

    /** Puts a new one in [part] by way of [place], which gets its id there, its link and its size. */
    fun add(edit: Edit, part: String, widest: Long, tallest: Long = Long.MAX_VALUE, place: (New, id: String, width: Long, height: Long) -> Unit): String {
        // Files in ISO's strict form call everything by other names.
        if (file.tree(part).attributeNames().any { it.startsWith("xmlns") && "purl.oclc.org" in file.tree(part)[it].orEmpty() }) edit.wrong("it's saved as a strict Open XML file, which can't have pictures added here. Ask the person to save it as an ordinary one")
        val new = new(edit)
        val asked = edit.text("width")?.let { (it.trim().removeSuffix("cm").trim().toDoubleOrNull()?.takeIf { n -> n in 0.1..200.0 } ?: edit.wrong("\"width\" should be a number of cm")) * CM }
        var width = asked ?: minOf(new.width * PIXEL.toDouble(), widest.toDouble())
        var height = width * new.height / new.width
        if (asked == null && height > tallest) { height = tallest.toDouble(); width = height * new.width / new.height }
        place(new, store(part, new), maxOf(1, width.roundToLong()), maxOf(1, height.roundToLong()))
        file.change(part)
        return "Added \"${new.name}\", ${cm(width.roundToLong())} by ${cm(height.roundToLong())} cm.${new.note()}"
    }

    /** Does [edit], or returns null if it's not about pictures. */
    fun make(edit: Edit): String? = when (edit.what) { "swap_picture" -> swap(edit); "delete_picture" -> delete(edit); else -> null }

    companion object {
        /** In the units Office measures pictures in. */
        const val CM = 360_000L
        /** At 96 to the inch. */
        const val PIXEL = 9_525L
        fun cm(size: Long): String = "%.1f".format(java.util.Locale.ROOT, size.toDouble() / CM).removeSuffix(".0")
        private const val IMAGE = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/image"
        private const val STRICT = "http://purl.oclc.org/ooxml/officeDocument"
        private val ENDINGS = mapOf("image/png" to "png", "image/jpeg" to "jpeg")
        private const val MAX_LISTED = 200
        private const val MAX_LETTERS = 8_000
        private const val MAX_LOOKS = 20
        private const val MAX_LOOKED = 12L * 1024 * 1024

        /** Whether a JPEG has a note, as phones write, that says to turn it before showing it. */
        fun turned(b: ByteArray): Boolean {
            fun at(i: Int) = if (i in b.indices) b[i].toInt() and 0xFF else 0
            var i = 2
            while (i + 9 < b.size && at(i) == 0xFF && at(i + 1) != 0xDA) {
                if (at(i + 1) == 0xE1 && at(i + 4) == 'E'.code && at(i + 5) == 'x'.code) {
                    val start = i + 10
                    val small = at(start) == 'I'.code
                    fun two(p: Int) = if (small) at(p) or (at(p + 1) shl 8) else (at(p) shl 8) or at(p + 1)
                    val list = start + if (small) two(start + 4) or (two(start + 6) shl 16) else (two(start + 4) shl 16) or two(start + 6)
                    if (list !in b.indices) return false
                    return (0 until minOf(two(list), 200)).map { list + 2 + it * 12 }.any { two(it) == 0x112 && two(it + 8) in 2..8 }
                }
                i += 2 + maxOf(2, (at(i + 2) shl 8) or at(i + 3))
            }
            return false
        }
    }
}
