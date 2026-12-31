package app.swarm.core

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/** Changes a PowerPoint file: its words, tables and notes, and which slides there are. */
internal class SlidesEdit(file: OfficePackage, find: (String) -> ByteArray? = { null }) : WordsEdit(file, Flavour.SLIDE, find) {
    override fun pictured() = slides.map { it.part }
    override fun whose(part: String) = titles[part].orEmpty().removeSurrounding("[", "]").lowercase().ifEmpty { "a slide" }

    private fun addPicture(edit: Edit): String {
        val slide = slide(edit, "slide")
        val tree = file.tree(slide.part).child("cSld")?.child("spTree") ?: edit.wrong("that slide is damaged")
        val (wide, high) = deck.child("sldSz")?.let { s -> s["cx"]?.toLongOrNull()?.let { w -> s["cy"]?.toLongOrNull()?.let { h -> w to h } } } ?: (9_144_000L to 6_858_000L)
        fun cm(name: String) = edit.text(name)?.let { it.trim().removeSuffix("cm").trim().toDoubleOrNull()?.times(PictureEdit.CM)?.toLong() ?: edit.wrong("\"$name\" should be a number of cm") }
        val left = cm("left")
        val top = cm("top")
        if (left == null || top == null || edit.text("width") == null) {
            val taken = tree.elements.mapNotNull { e -> area(slide.part, e)?.let { (x, y, w, h) -> "\"${visible(name(e)).take(60)}\" from ${PictureEdit.cm(x)}, ${PictureEdit.cm(y)} to ${PictureEdit.cm(x + w)}, ${PictureEdit.cm(y + h)}" } }
            edit.wrong("say where it goes, with left, top and width in cm. The slide is ${PictureEdit.cm(wide)} wide and ${PictureEdit.cm(high)} high. ${if (taken.isEmpty()) "It's empty" else "On it, as left, top to right, bottom: ${taken.joinToString("; ")}"}. Pick free space, or make room first with less text")
        }
        return pictures.add(edit, slide.part, wide) { new, id, width, height ->
            if (left < 0 || top < 0 || left + width > wide * 1.001 || top + height > high * 1.001) edit.wrong("it would run off the slide, which is ${PictureEdit.cm(wide)} by ${PictureEdit.cm(high)} cm. At that width the picture is ${PictureEdit.cm(height)} cm high")
            val p = tree.prefix
            val number = 1 + mutableListOf(1L).also { ids -> tree.walk { e -> if (e.name == "cNvPr") e["id"]?.toLongOrNull()?.takeIf { it < Int.MAX_VALUE - 1L }?.let(ids::add); true } }.max()
            val pic = Element.of(
                "<${p}pic><${p}nvPicPr><${p}cNvPr id=\"$number\" name=\"Picture $number\" descr=\"${xml(new.about)}\"/><${p}cNvPicPr><a:picLocks xmlns:a=\"$DRAWING\" noChangeAspect=\"1\"/></${p}cNvPicPr><${p}nvPr/></${p}nvPicPr>" +
                    "<${p}blipFill><a:blip xmlns:a=\"$DRAWING\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\" r:embed=\"$id\"/><a:stretch xmlns:a=\"$DRAWING\"><a:fillRect/></a:stretch></${p}blipFill>" +
                    "<${p}spPr><a:xfrm xmlns:a=\"$DRAWING\"><a:off x=\"$left\" y=\"$top\"/><a:ext cx=\"$width\" cy=\"$height\"/></a:xfrm><a:prstGeom xmlns:a=\"$DRAWING\" prst=\"rect\"><a:avLst/></a:prstGeom></${p}spPr></${p}pic>",
            )
            tree.child("extLst")?.addBefore(pic) ?: tree.add(pic)
        }
    }

    private fun name(shape: Element) = shape.elements.firstOrNull { it.name.startsWith("nv") }?.child("cNvPr")?.get("name").orEmpty()

    /** Left, top, width and height of something on a slide, from its layout or master if it has none itself. */
    private fun area(part: String, shape: Element): List<Long>? {
        val xfrm = shape.child("xfrm") ?: shape.child("spPr")?.child("xfrm") ?: shape.child("grpSpPr")?.child("xfrm")
        if (xfrm != null) return listOf("off" to "x", "off" to "y", "ext" to "cx", "ext" to "cy").map { (e, a) -> xfrm.child(e)?.get(a)?.toLongOrNull() ?: return null }
        val holder = shape.elements.firstOrNull { it.name.startsWith("nv") }?.child("nvPr")?.child("ph") ?: return null
        val above = file.links(part).firstOrNull { it.kind in setOf("slideLayout", "slideMaster") && it.target in file && !part.startsWith("ppt/slideMasters/") }?.target ?: return null
        val others = file.tree(above).child("cSld")?.child("spTree")?.elements.orEmpty().mapNotNull { e -> e.elements.firstOrNull { it.name.startsWith("nv") }?.child("nvPr")?.child("ph")?.let { it to e } }
        val same = others.firstOrNull { (ph, _) -> holder["idx"] != null && ph["idx"] == holder["idx"] } ?: others.firstOrNull { (ph, _) -> (ph["type"] ?: "body").replace("ctrTitle", "title") == (holder["type"] ?: "body").replace("ctrTitle", "title") }
        return same?.let { area(above, it.second) }
    }

    private class SlideRef(val part: String, val entry: Element, val number: Int?)

    private val deck get() = file.tree(MAIN)
    private val list = deck.child("sldIdLst") ?: throw ChatException("There are no slides in it.")
    /** As they are now, in order. */
    private val slides = ArrayList<SlideRef>()
    /** Which slide each part was, notes included, for headings. */
    private val titles = HashMap<String, String>()

    init {
        val links = file.links(MAIN).associate { it.id to it.target }
        list.elements.filter { it.name == "sldId" }.forEach { entry ->
            val part = entry.attributeNames().firstOrNull { it.endsWith(":id") }?.let { links[entry[it]] }?.takeIf { it in file } ?: throw ChatException(Element.DAMAGED)
            slides += SlideRef(part, entry, slides.size + 1)
        }
        slides.forEach { slide ->
            titles[slide.part] = "[Slide ${slide.number}${if (file.tree(slide.part)["show"] == "0") ", hidden" else ""}]"
            collect(slide.part)
            file.links(slide.part).firstOrNull { it.kind == "notesSlide" && it.target in file }?.let { notes ->
                titles[notes.target] = "[Slide ${slide.number}, notes]"
                boxes(notes.target).filter { it.first == "body" }.forEach { (_, body) -> body.elements.filter { it.name == "p" }.forEach { places += Place(notes.target, it, "") } }
            }
        }
    }

    /** What each box with words is, and what holds its paragraphs. */
    private fun boxes(part: String): List<Pair<String, Element>> = file.tree(part).child("cSld")?.child("spTree")?.let { tree ->
        val found = mutableListOf<Pair<String, Element>>()
        tree.walk { e ->
            if (e.name == "txBody" && e.up("tc") == null) {
                val shape = e.parent!!
                val about = shape.elements.firstOrNull { it.name.startsWith("nv") }
                val holder = about?.child("nvPr")?.child("ph")
                val kind = holder?.let { it["type"] ?: "content" } ?: about?.child("cNvPr")?.get("name").orEmpty()
                if (kind !in WORKED_OUT) found += kind to e
            }
            e.name != "Fallback"
        }
        found
    }.orEmpty()

    private fun collect(part: String) {
        val tree = file.tree(part).child("cSld")?.child("spTree") ?: return
        val named = boxes(part).associate { (kind, body) -> body to (KINDS[kind] ?: visible(kind).take(60)) }
        var tables = 0
        tree.walk { e ->
            if (e.name == "tbl") {
                val table = ++tables
                e.rows().forEachIndexed { r, row -> row.elements.filter { it.name == "tc" }.forEachIndexed { c, cell -> cell.child("txBody")?.elements?.filter { it.name == "p" }?.forEach { places += Place(part, it, "table $table, row ${r + 1}, column ${c + 1}") } } }
            } else named[e]?.let { where -> e.elements.filter { it.name == "p" }.forEach { places += Place(part, it, where) } }
            e.name != "Fallback" && e.name != "tbl"
        }
    }

    override fun heading(place: Place) = titles[place.part].orEmpty()

    override fun like(edit: Edit, anchor: Place, model: Place?): (String) -> Element {
        if (edit.text("style") != null) edit.wrong("slides have no named styles. Use like, with the number of a paragraph that looks right")
        return line(model ?: anchor)::like
    }

    override fun letters(run: Element, looks: Looks) {
        val p = run.prefix
        val look = run.child("rPr") ?: run.add(Element("${p}rPr"), 0)
        looks.bold?.let { look["b"] = if (it) "1" else "0" }
        looks.italic?.let { look["i"] = if (it) "1" else "0" }
        looks.underline?.let { look["u"] = if (it) "sng" else "none" }
        looks.strike?.let { look["strike"] = if (it) "sngStrike" else "noStrike" }
        looks.size?.let { look["sz"] = "${Math.round(it * 100)}" }
        looks.colour?.let { colour ->
            look.elements.filter { it.name.endsWith("Fill") }.forEach { it.remove() }
            look.addInOrder(Element.of("<${p}solidFill><${p}srgbClr val=\"$colour\"/></${p}solidFill>"), LETTERS)
        }
        looks.fill?.let { colour ->
            look.child("highlight")?.remove()
            look.addInOrder(Element.of("<${p}highlight><${p}srgbClr val=\"$colour\"/></${p}highlight>"), LETTERS)
        }
        looks.font?.let { font -> look.child("latin")?.remove(); look.addInOrder(Element.of("<${p}latin typeface=\"${xml(font)}\"/>"), LETTERS) }
    }

    override fun whole(edit: Edit, p: Element, looks: Looks, style: String?) {
        if (style != null) edit.wrong("slides have no named styles")
        looks.align?.let { (p.child("pPr") ?: p.add(Element("${p.prefix}pPr"), 0))["algn"] = when (it) { "center" -> "ctr"; "right" -> "r"; "justify" -> "just"; else -> "l" } }
    }

    // Whole slides

    private fun slide(edit: Edit, name: String): SlideRef {
        val n = edit.number(name) ?: edit.wrong("\"$name\" is missing. It's the number of a slide")
        return slides.firstOrNull { it.number == n } ?: edit.wrong("there's no slide $n${if (slides.any { it.number != null && it.number > n }) " any more" else ""}")
    }

    /** Where a slide goes: after this many of those there are now. */
    private fun after(slide: SlideRef?): Int {
        var at = if (slide == null) 0 else slides.indexOf(slide) + 1
        // Behind what earlier edits put there, so they come in the order they were asked for.
        while (slides.getOrNull(at).let { it != null && it in placed[slide].orEmpty() }) at++
        return at
    }
    private val placed = HashMap<SlideRef?, HashSet<SlideRef>>()
    private fun anchor(edit: Edit) = if (edit.number("after") == 0) null else slide(edit, "after")

    /** Puts a slide's number in [entry] into the section of the slides next to it. One in none, or out of order, would make PowerPoint repair the file. */
    private fun section(slide: SlideRef, entry: Element) {
        val all = deck.all("sectionLst").flatMap { it.all("sldId") }
        fun of(at: Int) = slides.getOrNull(at)?.entry?.get("id")?.let { id -> all.firstOrNull { it["id"] == id && it !== entry } }
        val at = slides.indexOf(slide)
        of(at - 1)?.addAfter(entry) ?: of(at + 1)?.addBefore(entry)
    }

    override fun other(edit: Edit): String = when (edit.what) {
        "add_slide" -> add(edit)
        "add_picture" -> addPicture(edit)
        "delete_slide" -> {
            val slide = slide(edit, "slide")
            if (slides.size == 1) edit.wrong("it's the only slide")
            take(slide)
            "Took out slide ${slide.number}."
        }
        "move_slide" -> {
            val slide = slide(edit, "slide")
            val anchor = anchor(edit)
            val to = after(anchor)
            val from = slides.indexOf(slide)
            slides.removeAt(from)
            slides.add(if (to > from) to - 1 else to, slide)
            order()
            placed.values.forEach { it -= slide }
            if (anchor !== slide) placed.getOrPut(anchor) { HashSet() } += slide
            deck.all("sectionLst").flatMap { it.all("sldId") }.firstOrNull { it["id"] == slide.entry["id"] }?.let { entry ->
                val held = entry.parent!!
                val was = held.indexOf(entry)
                entry.remove()
                section(slide, entry)
                if (entry.parent == null) held.add(entry, was)
            }
            "Moved slide ${slide.number}."
        }
        else -> edit.wrong("there's no such thing to do")
    }

    private fun order() {
        file.change(MAIN)
        slides.forEach { it.entry.remove() }
        slides.forEachIndexed { i, slide -> list.add(slide.entry, i) }
    }

    private fun take(slide: SlideRef) {
        val links = file.links(slide.part)
        val entry = slide.entry
        val id = entry.attributeNames().first { it.endsWith(":id") }.let { entry[it] }
        entry.remove()
        // Sections and custom shows list slides too.
        deck.all("sectionLst").flatMap { it.all("sldId") }.filter { it["id"] == entry["id"] }.forEach { it.remove() }
        deck.all("custShowLst").flatMap { it.all("sld") }.filter { it["r:id"] == id }.forEach { it.remove() }
        file.change(MAIN)
        file.links(MAIN).filter { it.id == id }.forEach { it.element.remove() }
        file.change(file.linksOf(MAIN))
        val used = links + links.filter { it.kind == "notesSlide" && it.target in file }.flatMap { notes -> file.links(notes.target).also { file.remove(notes.target) } }
        file.remove(slide.part)
        // The file also has the titles of its slides, and a picture of the first.
        file.links("").filter { it.target in file }.forEach { link ->
            if (link.kind == "extended-properties") file.change(link.target).elements.filter { it.name in setOf("TitlesOfParts", "HeadingPairs") }.forEach { it.remove() }
            if (link.kind == "thumbnail" && slides.first() === slide) { link.element.remove(); file.change(file.linksOf("")); file.remove(link.target) }
        }
        slides.remove(slide)
        // Links to it on other slides would lead nowhere, which PowerPoint calls damage.
        (slides.map { it.part } + slides.flatMap { s -> file.links(s.part).filter { it.kind == "notesSlide" }.map { it.target } }).filter { it in file }.forEach { part ->
            file.links(part).filter { !it.outside && it.target == slide.part }.forEach { link ->
                val used = mutableListOf<Element>()
                file.tree(part).walk { if (it.name.startsWith("hlink") && it["r:id"] == link.id) used += it; true }
                used.forEach { it.remove() }
                link.element.remove()
                file.change(part)
                file.change(file.linksOf(part))
            }
        }
        file.removeUnused(used)
        places.forEach { if (it.part == slide.part || links.any { l -> l.kind == "notesSlide" && l.target == it.part }) it.gone = true }
    }

    private fun add(edit: Edit): String {
        val like = slide(edit, "like")
        val anchor = if (edit.text("after") == null) like else anchor(edit)
        val at = after(anchor)
        val part = copy(like.part, HashMap())
        file.change(part).also { new -> new.walk { if (it.name == "creationId") it["val"] = "${(1..Int.MAX_VALUE).random()}"; true } }
        val old = file.links(MAIN).first { it.target == like.part }
        val link = file.link(MAIN, old.element["Type"]!!, part)
        val id = maxOf(256, (list.elements.maxOfOrNull { it["id"]?.toLongOrNull() ?: 0 } ?: 0) + 1)
        if (id >= 2_147_483_648) edit.wrong("PowerPoint has run out of numbers for slides in this file")
        val entry = like.entry.copy()
        entry["id"] = "$id"
        entry[entry.attributeNames().first { it.endsWith(":id") }] = link
        val new = SlideRef(part, entry, null)
        slides.add(at, new)
        placed.getOrPut(anchor) { HashSet() } += new
        order()
        deck.all("sectionLst").flatMap { it.all("sldId") }.firstOrNull()?.let { section(new, it.copy().also { mine -> mine["id"] = "$id" }) }

        val texts = edit.json.list("texts")
        val boxes = boxes(part).sortedBy { if ("itle" in it.first && "sub" !in it.first) 0 else 1 }
        if (texts.size > boxes.size) edit.wrong("slide ${like.number} has ${boxes.size} boxes for text, and there were ${texts.size} texts")
        val kept = mutableListOf<String>()
        boxes.forEachIndexed { i, (kind, body) ->
            val text = texts.getOrNull(i)?.takeIf { it !is JsonNull }?.let { (it as? JsonPrimitive)?.content ?: it.toString() }
            if (text != null) fill(body, text.replace("\r\n", "\n")) else body.elements.filter { it.name == "p" }.joinToString(" / ") { Line(it, flavour).text }.trim().ifEmpty { null }?.let { kept += "${KINDS[kind] ?: visible(kind).take(60)}: ${short(it)}" }
        }
        return "Added a slide like slide ${like.number}, as slide ${at + 1} of ${slides.size}." + if (kept.isEmpty()) "" else " These boxes still say what they did there: ${kept.joinToString("; ")}."
    }

    /** Puts a line in each paragraph, as they each have their own look, with more like the last if there's more to say. */
    private fun fill(body: Element, text: String) {
        val old = body.elements.filter { it.name == "p" }
        val lines = text.trimEnd('\n').split('\n')
        val model = old.lastOrNull { Line(it, flavour).text.isNotBlank() } ?: old.lastOrNull() ?: throw ChatException(Element.DAMAGED)
        val more = Line(model, flavour).let { line -> lines.drop(old.size).map(line::like) }
        old.zip(lines).forEach { (p, new) -> Line(p, flavour).say(new) }
        old.drop(lines.size).forEach { it.remove() }
        var last = old.last()
        more.forEach { last = last.addAfter(it) }
    }

    /** Copies a part and what only it may use, like a chart. Pictures and layouts are shared. */
    private fun copy(part: String, done: MutableMap<String, String>): String = done.getOrPut(part) {
        if (done.size > 200) throw ChatException("That slide is too complicated to copy.")
        val name = file.free(part)
        if (part.endsWith(".xml")) file.put(name, file.tree(part).copy()) else file.put(name, file.whole(part))
        done[part] = name
        file.typeOf(part)?.let { file.type(name, it) }
        if (file.linksOf(part) in file) {
            val links = file.tree(file.linksOf(part)).copy()
            file.links(part).forEach { link ->
                val mine = links.elements.first { it["Id"] == link.id }
                when {
                    link.outside -> Unit
                    link.kind in setOf("notesSlide", "comments", "comment") || link.target !in file -> if (link.kind != "slide") mine.remove()
                    link.kind in SHARED -> mine["Target"] = "/${link.target}"
                    else -> mine["Target"] = "/${copy(link.target, done)}"
                }
            }
            file.put(file.linksOf(name), links)
        }
        name
    }

    private companion object {
        const val DRAWING = "http://schemas.openxmlformats.org/drawingml/2006/main"
        const val MAIN = "ppt/presentation.xml"
        val WORKED_OUT = setOf("sldNum", "dt", "ftr", "hdr")
        val SHARED = setOf("slideLayout", "slideMaster", "slide", "image", "media", "audio", "video", "hdphoto", "font", "theme", "notesMaster")
        val KINDS = mapOf("title" to "title", "ctrTitle" to "title", "subTitle" to "subtitle", "body" to "text", "content" to "text")
        val LETTERS = "ln noFill solidFill gradFill blipFill pattFill grpFill effectLst effectDag highlight uLnTx uLn uFillTx uFill latin ea cs sym hlinkClick hlinkMouseOver rtl extLst".split(' ')
    }
}
