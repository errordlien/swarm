package app.swarm.core

import org.apache.pdfbox.Loader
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
        file.documentCatalog.acroForm?.fieldTree?.asSequence()?.filter { it is PDTextField || it is PDButton && it !is PDPushButton || it is PDChoice }?.take(500)?.map { field ->
            val options = when (field) {
                is PDCheckBox -> listOf("yes", "no")
                is PDRadioButton -> field.exportValues.ifEmpty { field.onValues.toList() }
                is PDChoice -> field.options
                else -> emptyList()
            }
            PdfField(field.fullyQualifiedName, field.alternateFieldName.orEmpty(), if (field is PDCheckBox) (if (field.isChecked) "yes" else "no") else if (field is PDChoice) field.value.joinToString() else field.valueAsString.orEmpty(), options, field.isReadOnly)
        }?.toList().orEmpty()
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
                    is PDCheckBox -> if (value.trim().lowercase() in setOf("yes", "true", "on", "x", "1", field.onValue.lowercase())) field.check() else field.unCheck()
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
            repeat(all.size) { file.removePage(0) }
            pages.forEach { pick -> file.addPage(all[pick.page].also { it.rotation = Math.floorMod(it.rotation + pick.turn, 360) }) }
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
                saved(new)
            }
        } finally {
            open.forEach { it.close() }
        }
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
