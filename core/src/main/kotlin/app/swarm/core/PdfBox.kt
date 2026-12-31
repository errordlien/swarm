package app.swarm.core

import org.apache.pdfbox.Loader
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSNull
import org.apache.pdfbox.io.IOUtils
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.PDResources
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.font.PDType0Font
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject
import org.apache.pdfbox.pdmodel.interactive.action.PDActionURI
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import org.apache.pdfbox.pdmodel.interactive.annotation.PDBorderStyleDictionary
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineNode
import org.apache.pdfbox.pdmodel.interactive.form.PDButton
import org.apache.pdfbox.pdmodel.interactive.form.PDCheckBox
import org.apache.pdfbox.pdmodel.interactive.form.PDChoice
import org.apache.pdfbox.pdmodel.interactive.form.PDPushButton
import org.apache.pdfbox.pdmodel.interactive.form.PDRadioButton
import org.apache.pdfbox.pdmodel.interactive.form.PDTextField
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import org.apache.pdfbox.text.PDFTextStripper
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Collections
import java.util.IdentityHashMap
import javax.imageio.ImageIO

/** PDFs on a computer, with Apache's PDFBox. PdfBoxAndroid is the same with its Android edition: keep the two alike. */
object PdfBox : PdfTools {
    override fun text(bytes: ByteArray, pages: Int): List<String> = Loader.loadPDF(bytes).use { file ->
        val stripper = PDFTextStripper().apply { sortByPosition = true }
        readPages(minOf(pages, file.numberOfPages)) { page ->
            stripper.startPage = page
            stripper.endPage = page
            stripper.getText(file)
        }
    }

    override fun pictures(bytes: ByteArray, pages: Int): List<ByteArray> = Loader.loadPDF(bytes).use { file ->
        val renderer = PDFRenderer(file)
        (0 until minOf(pages, file.numberOfPages)).map { page ->
            val box = file.getPage(page).cropBox
            // Big enough to read, however large the page says it is.
            val scale = 1500f / maxOf(box.width, box.height, 1f)
            ByteArrayOutputStream().also { ImageIO.write(renderer.renderImage(page, scale, ImageType.RGB), "jpeg", it) }.toByteArray()
        }
    }

    /** Opens a file to change it, unless that would undo what its author wanted. */
    private fun <T> change(bytes: ByteArray, work: (PDDocument) -> T): T = Loader.loadPDF(bytes).use { file ->
        if (file.isEncrypted) throw ChatException("It's protected against changes.")
        if (file.signatureDictionaries.isNotEmpty()) throw ChatException("It's signed, and any change would break the signature.")
        work(file)
    }

    private fun saved(file: PDDocument) = ByteArrayOutputStream().also(file::save).toByteArray()

    override fun count(bytes: ByteArray): Int = Loader.loadPDF(bytes).use { it.numberOfPages }

    override fun fields(bytes: ByteArray): List<PdfField> = Loader.loadPDF(bytes).use { file ->
        file.documentCatalog.acroForm?.fieldTree?.asSequence()?.filter { it is PDTextField || it is PDButton && it !is PDPushButton || it is PDChoice }?.take(MAX_FIELDS)?.map { field ->
            val options = when (field) {
                is PDCheckBox -> field.onValues.toList().let { if (it.size > 1) it + "off" else listOf("yes", "no") }
                is PDRadioButton -> field.exportValues.ifEmpty { field.onValues.toList() }
                is PDChoice -> field.options
                else -> emptyList()
            }
            PdfField(field.fullyQualifiedName, field.alternateFieldName.orEmpty(), if (field is PDCheckBox) state(field) else if (field is PDChoice) field.value.joinToString() else field.valueAsString.orEmpty(), options, field.isReadOnly)
        }?.toList().orEmpty()
    }

    private fun state(box: PDCheckBox): String {
        val now = box.value.let { v -> v.toIntOrNull()?.let(box.exportValues::getOrNull) ?: v }
        return if (box.onValues.size > 1) now.replace("Off", "off") else if (now == "Off" || now.isEmpty()) "no" else "yes"
    }

    override fun fill(bytes: ByteArray, values: Map<String, String>): ByteArray = change(bytes) { file ->
        val form = file.documentCatalog.acroForm ?: throw ChatException("It has no form to fill in.")
        if (form.xfaIsDynamic()) throw ChatException("It's a kind of form only Adobe's own programs can fill in.")
        // The same form again in another shape, which would go on showing the old answers.
        if (form.hasXFA()) form.xfa = null
        for ((name, value) in values) {
            val field = form.getField(name) ?: throw ChatException("There's no field \"$name\" in it.")
            if (field.isReadOnly) throw ChatException("The field \"$name\" can't be changed.")
            try {
                when (field) {
                    is PDCheckBox -> field.setValue(tickFor(value, field.onValues.toList()) ?: throw ChatException("\"$value\" isn't an answer for \"$name\". Use ${if (field.onValues.size > 1) field.onValues.joinToString() + " or off" else "yes or no"}."))
                    else -> field.setValue(value)
                }
            } catch (e: IllegalArgumentException) {
                throw ChatException("The field \"$name\" can't hold \"$value\". It only takes certain answers, or its font doesn't have those letters.", e)
            }
        }
        saved(file)
    }

    override fun arrange(files: List<ByteArray>, pages: List<PdfPick>): ByteArray {
        // Pages say some things only through the file they're in.
        fun PDPage.settle() { val (r, m, c, t) = listOf(resources, mediaBox, cropBox, rotation); resources = r as PDResources?; mediaBox = m as PDRectangle; cropBox = c as PDRectangle; rotation = t as Int }
        if (files.size == 1 && pages.distinctBy { it.page }.size == pages.size) return change(files.single()) { file ->
            // Within one file, so its form and bookmarks stay.
            val all = (0 until file.numberOfPages).map(file::getPage)
            all.forEach { it.settle() }
            val picked = pages.mapTo(HashSet()) { it.page }
            val gone = all.filterIndexed { i, _ -> i !in picked }
            repeat(all.size) { file.removePage(0) }
            pages.forEach { pick -> file.addPage(all[pick.page].also { it.rotation = Math.floorMod(it.rotation + pick.turn, 360) }) }
            if (gone.isNotEmpty()) forget(file, gone.map { it.cosObject })
            saved(file)
        }
        val open = mutableListOf<PDDocument>()
        try {
            files.forEach { bytes -> open += Loader.loadPDF(bytes).also { if (it.isEncrypted) { it.close(); throw ChatException("One of them is protected against changes.") } } }
            return PDDocument(IOUtils.createMemoryOnlyStreamCache()).use { new ->
                pages.forEach { pick ->
                    val old = open[pick.file].getPage(pick.page)
                    new.importPage(old).also { it.resources = old.resources; it.rotation = Math.floorMod(old.rotation + pick.turn, 360) }
                }
                // Links and forms lead back to the files they came from, all of whose pages would come along.
                val places = IdentityHashMap<COSBase, COSBase?>()
                open.forEach { old -> for (page in old.pages) places[page.cosObject] = null }
                pages.forEachIndexed { i, pick -> open[pick.file].getPage(pick.page).cosObject.let { if (places[it] == null) places[it] = new.getPage(i).cosObject } }
                new.pages.forEach { page ->
                    page.cosObject.removeItem(COSName.getPDFName("B"))
                    boxes(page.cosObject).forEach { if (it.getNameAsString(COSName.SUBTYPE) == "Widget") it.removeItem(COSName.PARENT) }
                }
                repoint(new, places)
                saved(new)
            }
        } finally {
            open.forEach { it.close() }
        }
    }

    /** What's on top of a page: links, notes and the boxes of a form. */
    private fun boxes(page: COSDictionary): List<COSDictionary> = (page.getDictionaryObject(COSName.ANNOTS) as? COSArray).dictionaries()
    private fun COSArray?.dictionaries(): List<COSDictionary> = if (this == null) emptyList() else (0 until size()).mapNotNull { getObject(it) as? COSDictionary }

    /** Everything in [file] that names a page in [places] names what's there for it instead, or nothing. What nothing names isn't saved. */
    private fun repoint(file: PDDocument, places: Map<COSBase, COSBase?>) {
        val seen = Collections.newSetFromMap(IdentityHashMap<COSBase, Boolean>())
        val next = ArrayDeque<COSBase>().apply { add(file.document.trailer) }
        fun visit(it: COSBase?) { if ((it is COSDictionary || it is COSArray) && seen.add(it)) next += it }
        while (next.isNotEmpty()) when (val at = next.removeLast()) {
            is COSDictionary -> for (key in at.keySet().toList()) at.getDictionaryObject(key).let { if (it != null && it in places) { val new = places[it]; if (new == null) at.removeItem(key) else at.setItem(key, new) } else visit(it) }
            is COSArray -> for (i in 0 until at.size()) at.getObject(i).let { if (it != null && it in places) at.set(i, places[it] ?: COSNull.NULL) else visit(it) }
        }
    }

    /** Leaves nothing of the pages that are [gone]: people take pages out so others won't see them. */
    private fun forget(file: PDDocument, gone: List<COSDictionary>) {
        val pages = Collections.newSetFromMap(IdentityHashMap<COSBase, Boolean>()).also { it += gone }
        val catalog = file.documentCatalog
        // For screen readers: it says what's on every page, again.
        catalog.cosObject.removeItem(COSName.STRUCT_TREE_ROOT)
        catalog.cosObject.removeItem(COSName.getPDFName("MarkInfo"))
        catalog.cosObject.removeItem(COSName.getPDFName("Threads"))

        val outline = catalog.documentOutline
        if (outline != null) {
            val seen = Collections.newSetFromMap(IdentityHashMap<COSBase, Boolean>())
            fun copy(from: PDOutlineNode, deep: Int): List<PDOutlineItem> = buildList {
                var item = from.firstChild
                while (item != null && deep < 100 && seen.add(item.cosObject)) {
                    val under = copy(item, deep + 1)
                    val page = try { item.findDestinationPage(file)?.cosObject } catch (_: IOException) { null } catch (_: RuntimeException) { null }
                    val lost = page != null && page in pages
                    if (!lost || under.isNotEmpty()) add(PDOutlineItem().also { new ->
                        (listOf("Title", "C", "F") + if (lost) emptyList() else listOf("Dest", "A")).forEach { key -> item!!.cosObject.getItem(COSName.getPDFName(key))?.let { new.cosObject.setItem(COSName.getPDFName(key), it) } }
                        under.forEach(new::addLast)
                    })
                    item = item.nextSibling
                }
            }
            val left = copy(outline, 0)
            catalog.documentOutline = if (left.isEmpty()) null else PDDocumentOutline().also { new -> left.forEach(new::addLast) }
        }

        catalog.acroForm?.let { form ->
            // The answers once more, in another shape.
            if (form.hasXFA()) form.xfa = null
            val widgets = Collections.newSetFromMap(IdentityHashMap<COSBase, Boolean>()).also { all -> gone.forEach { all += boxes(it) } }
            val seen = Collections.newSetFromMap(IdentityHashMap<COSBase, Boolean>())
            val lost = Collections.newSetFromMap(IdentityHashMap<COSBase, Boolean>())
            fun prune(all: COSArray, deep: Int) {
                for (i in all.size() - 1 downTo 0) {
                    val field = all.getObject(i) as? COSDictionary ?: continue
                    if (!seen.add(field)) continue
                    val kids = (field.getDictionaryObject(COSName.KIDS) as? COSArray)?.takeIf { it.size() > 0 }
                    if (kids != null && deep < 100) prune(kids, deep + 1)
                    val none = if (kids != null) kids.size() == 0 else field in widgets || field.getDictionaryObject(COSName.P).let { it != null && it in pages }
                    if (none) { lost += field; all.remove(i) }
                }
            }
            (form.cosObject.getDictionaryObject(COSName.FIELDS) as? COSArray)?.let { prune(it, 0) }
            (form.cosObject.getDictionaryObject(COSName.getPDFName("CO")) as? COSArray)?.let { order -> for (i in order.size() - 1 downTo 0) if (order.getObject(i).let { it != null && it in lost }) order.remove(i) }
        }
        repoint(file, IdentityHashMap<COSBase, COSBase?>().also { all -> gone.forEach { page -> all[page] = null } })
        gone.forEach { it.clear() }
    }

    override fun canvas(): PdfCanvas = Canvas()

    private class Canvas : PdfCanvas {
        private val file = PDDocument(IOUtils.createMemoryOnlyStreamCache())
        private val fonts = HashMap<PdfFont, PDType0Font>()
        private var page = PDPage()
        private var pen: PDPageContentStream? = null
        private var height = 0f

        private fun font(font: PdfFont) = fonts.getOrPut(font) { font.open().use { PDType0Font.load(file, it) } }
        private fun colour(it: Int) = pen!!.setNonStrokingColor((it shr 16 and 0xFF) / 255f, (it shr 8 and 0xFF) / 255f, (it and 0xFF) / 255f)

        override fun newPage(width: Float, height: Float) {
            pen?.close()
            this.height = height
            page = PDPage(PDRectangle(width, height)).also(file::addPage)
            pen = PDPageContentStream(file, page)
        }

        override fun has(font: PdfFont, character: Int) = runCatching { font(font).encode(String(Character.toChars(character))) }.isSuccess
        override fun width(font: PdfFont, size: Float, text: String) = font(font).getStringWidth(text) / 1000 * size

        override fun text(font: PdfFont, size: Float, text: String, x: Float, y: Float, colour: Int) = pen!!.run {
            colour(colour)
            beginText()
            setFont(font(font), size)
            newLineAtOffset(x, height - y)
            showText(text)
            endText()
        }

        override fun box(x: Float, y: Float, width: Float, height: Float, colour: Int) = pen!!.run {
            colour(colour)
            addRect(x, this@Canvas.height - y - height, width, height)
            fill()
        }

        override fun picture(bytes: ByteArray, x: Float, y: Float, width: Float, height: Float) =
            pen!!.drawImage(PDImageXObject.createFromByteArray(file, bytes, null), x, this.height - y - height, width, height)

        override fun link(url: String, x: Float, y: Float, width: Float, height: Float) {
            page.annotations.add(PDAnnotationLink().apply {
                rectangle = PDRectangle(x, this@Canvas.height - y - height, width, height)
                borderStyle = PDBorderStyleDictionary().apply { this.width = 0f }
                action = PDActionURI().apply { uri = url }
            })
        }

        override fun finish(title: String): ByteArray {
            pen?.close()
            file.documentInformation.title = title
            file.documentInformation.producer = "Swarm"
            return ByteArrayOutputStream().also(file::save).toByteArray()
        }

        override fun close() = file.close()
    }
}
