package app.swarm.core

import org.apache.pdfbox.Loader
import org.apache.pdfbox.io.IOUtils
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.font.PDType0Font
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject
import org.apache.pdfbox.pdmodel.interactive.action.PDActionURI
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import org.apache.pdfbox.pdmodel.interactive.annotation.PDBorderStyleDictionary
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
