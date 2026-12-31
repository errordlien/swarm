package app.swarm.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import app.swarm.core.ChatException
import app.swarm.core.PdfCanvas
import app.swarm.core.PdfField
import app.swarm.core.PdfFont
import app.swarm.core.PdfPick
import app.swarm.core.PdfTools
import app.swarm.core.readPages
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionURI
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDBorderStyleDictionary
import com.tom_roush.pdfbox.pdmodel.interactive.form.PDButton
import com.tom_roush.pdfbox.pdmodel.interactive.form.PDCheckBox
import com.tom_roush.pdfbox.pdmodel.interactive.form.PDChoice
import com.tom_roush.pdfbox.pdmodel.interactive.form.PDPushButton
import com.tom_roush.pdfbox.pdmodel.interactive.form.PDRadioButton
import com.tom_roush.pdfbox.pdmodel.interactive.form.PDTextField
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.ByteArrayOutputStream
import java.io.File

/** PDFs on Android, with the Android edition of PDFBox. Core has the same for computers: keep the two alike. */
class PdfBoxAndroid(private val context: Context) : PdfTools {
    // It keeps lists of characters among the app's assets. Not until it's needed: most chats have no PDF.
    private val ready by lazy { PDFBoxResourceLoader.init(context) }

    override fun text(bytes: ByteArray, pages: Int): List<String> = ready.let { PDDocument.load(bytes) }.use { file ->
        val stripper = PDFTextStripper().apply { sortByPosition = true }
        readPages(minOf(pages, file.numberOfPages)) { page ->
            stripper.startPage = page
            stripper.endPage = page
            stripper.getText(file)
        }
    }

    /** Android has its own for this, which does its work outside the app. */
    override fun pictures(bytes: ByteArray, pages: Int): List<ByteArray> {
        val file = File.createTempFile("scan", ".pdf", context.cacheDir)
        try {
            file.writeBytes(bytes)
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { open ->
                PdfRenderer(open).use { renderer ->
                    (0 until minOf(pages, renderer.pageCount)).map { number ->
                        renderer.openPage(number).use { page ->
                            // Big enough to read, however large the page says it is.
                            val scale = 1500f / maxOf(page.width, page.height, 1)
                            val bitmap = Bitmap.createBitmap((page.width * scale).toInt().coerceAtLeast(1), (page.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                            bitmap.eraseColor(Color.WHITE)
                            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it); bitmap.recycle() }.toByteArray()
                        }
                    }
                }
            }
        } finally {
            file.delete()
        }
    }

    /** Opens a file to change it, unless that would undo what its author wanted. */
    private fun <T> change(bytes: ByteArray, work: (PDDocument) -> T): T = ready.let { PDDocument.load(bytes) }.use { file ->
        if (file.isEncrypted) throw ChatException("It's protected against changes.")
        if (file.signatureDictionaries.isNotEmpty()) throw ChatException("It's signed, and any change would break the signature.")
        work(file)
    }

    private fun saved(file: PDDocument) = ByteArrayOutputStream().also(file::save).toByteArray()

    override fun count(bytes: ByteArray): Int = ready.let { PDDocument.load(bytes) }.use { it.numberOfPages }

    override fun fields(bytes: ByteArray): List<PdfField> = ready.let { PDDocument.load(bytes) }.use { file ->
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
            files.forEach { bytes -> open += ready.let { PDDocument.load(bytes) }.also { if (it.isEncrypted) { it.close(); throw ChatException("One of them is protected against changes.") } } }
            return PDDocument(MemoryUsageSetting.setupMainMemoryOnly()).use { new ->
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

    override fun canvas(): PdfCanvas = ready.let { Canvas() }

    private class Canvas : PdfCanvas {
        private val file = PDDocument(MemoryUsageSetting.setupMainMemoryOnly())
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
