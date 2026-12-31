package app.swarm.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.apache.pdfbox.Loader
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSStream
import org.apache.pdfbox.pdfwriter.compress.CompressParameters
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.PDResources
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageFitDestination
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import org.apache.pdfbox.pdmodel.interactive.form.PDAcroForm
import org.apache.pdfbox.pdmodel.interactive.form.PDTextField
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** The files are from resources/edit/make.py. */
class EditToolsTest {
    private val store = HashMap<String, ByteArray>()
    private val files = ChatFiles(listOf("contract.docx", "budget.xlsx", "deck.pptx", "form.pdf").map { put(it, javaClass.getResourceAsStream("/edit/$it")!!.readBytes()) }, store::get)

    private fun put(name: String, bytes: ByteArray): Attachment { val id = "${store.size}"; store[id] = bytes; return Attachment(id, name, "", bytes.size.toLong(), AttachmentKind.FILE) }

    private var tools = editTools(PdfBox, files, { put(it.name, it.bytes) }, null)

    private fun use(tool: String, arguments: String): ToolResult = runBlocking {
        tools.first { it.name == tool }.run(parse(arguments) as JsonObject)
    }.also { result -> result.kept.forEach(files::add); result.files.forEach { file ->
        files.add(put(file.name, file.bytes))
        // To look at them: SWARM_KEEP=/some/folder
        System.getenv("SWARM_KEEP")?.let { dir -> File(dir, "${Thread.currentThread().stackTrace.first { "Test" in it.className && ' ' in it.methodName && '$' !in it.methodName }.methodName.take(40)}-${file.name}").writeBytes(file.bytes) }
    } }

    private fun edit(name: String, vararg edits: String): String {
        val tool = if (name.endsWith("xlsx")) "edit_spreadsheet" else "edit_document"
        val result = use(tool, """{"file_name":"$name","edits":[${edits.joinToString()}]}""")
        assertFalse(result.text, result.failed)
        return result.text
    }
    private fun refused(name: String, vararg edits: String): String {
        val result = use(if (name.endsWith("xlsx")) "edit_spreadsheet" else "edit_document", """{"file_name":"$name","edits":[${edits.joinToString()}]}""")
        assertTrue(result.text, result.failed)
        assertTrue(result.files.isEmpty())
        return result.text
    }
    private fun open(name: String) = use("open_document", """{"file_name":"$name"}""").also { assertFalse(it.text, it.failed) }.text
    private fun number(name: String, words: String): Int = open(name).lines().first { words in it }.let { Regex("^\\[(\\d+)]").find(it)!!.groupValues[1].toInt() }
    private fun parts(bytes: ByteArray): Map<String, ByteArray> = buildMap { ZipInputStream(ByteArrayInputStream(bytes)).use { zip -> generateSequence { zip.nextEntry }.forEach { put(it.name, zip.readBytes()) } } }
    private fun parts(name: String) = parts(files.bytes(name)!!)
    private fun part(name: String, part: String) = parts(name).getValue(part).decodeToString()
    private fun has(text: String, vararg wanted: String) = wanted.forEach { assertTrue("$it in\n$text", it in text) }

    // Pictures

    private fun image(width: Int, height: Int, type: String = "png", colour: Int = 0x2E8B57) = ByteArrayOutputStream().also { out ->
        val image = java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_INT_RGB)
        for (x in 0 until width) for (y in 0 until height) image.setRGB(x, y, if (x < 6 || y < 6 || x >= width - 6 || y >= height - 6) 0xCC0000 else colour)
        javax.imageio.ImageIO.write(image, type, out)
    }.toByteArray()
    private fun media(name: String) = parts(name).filterKeys { "/media/" in it }

    @Test fun `pictures are swapped in place, and the old ones are gone from the file`() {
        val new = image(200, 200)
        files.add(put("roof.png", new))
        for (name in listOf("contract.docx", "deck.pptx", "budget.xlsx")) {
            has(open(name), "Pictures:\n[picture 1] ")
            val old = media(name)
            assertEquals(1, old.size)
            has(edit(name, """{"do":"swap_picture","picture":1,"image":"roof.png","about":"The new roof"}"""), "now \"roof.png\"")
            assertEquals(name, listOf(new.size), media(name).values.map { it.size })
            assertTrue(old.keys.none { it in parts(name) && parts(name)[it].contentEquals(old[it]) })
            has(open(name), "[picture 1] The new roof")
        }
        // The frame was twice as wide as high, so a square gets room at both sides.
        has(part("contract.docx", "word/document.xml"), "<a:srcRect l=\"-50000\" r=\"-50000\"/>")
        val seen = use("look_at_pictures", """{"file_name":"contract.docx"}""")
        assertEquals(listOf("picture 1"), seen.looks.map { it.name })
        assertTrue(new.contentEquals(seen.looks.single().bytes))
    }

    @Test fun `pictures are added and taken out`() {
        files.add(put("wide.jpg", image(900, 300, "jpg")))
        val cell = number("contract.docx", "Router")
        has(edit("contract.docx", """{"do":"add_picture","image":"wide.jpg","after":${number("contract.docx", "The fee is")}}""", """{"do":"add_picture","image":"wide.jpg","after":$cell,"width":2}"""), "Added \"wide.jpg\", 15.2 by 5.1 cm.", "2 by 0.7 cm")
        val shown = open("contract.docx")
        has(shown, "[picture 3]", "wide.jpg (document, in paragraph")
        // The second was put there later but stands first or after, whichever: take out the logo.
        val logo = shown.lines().first { it.startsWith("[picture") && "wide.jpg" !in it }.let { Regex("\\d+").find(it)!!.value }
        edit("contract.docx", """{"do":"delete_picture","picture":$logo}""")
        assertEquals(2, media("contract.docx").size)
        assertFalse("[picture 3]" in open("contract.docx"))

        has(open("deck.pptx"), "(slide 3")
        has(refused("deck.pptx", """{"do":"add_picture","image":"wide.jpg","slide":1}"""), "25.4 wide and 19", "\"Title 1\" from ")
        has(refused("deck.pptx", """{"do":"add_picture","image":"wide.jpg","slide":1,"left":20,"top":1,"width":12}"""), "off the slide")
        edit("deck.pptx", """{"do":"add_picture","image":"wide.jpg","slide":1,"left":8,"top":1,"width":9}""", """{"do":"delete_picture","picture":1}""")
        assertEquals(1, media("deck.pptx").size)
        has(open("deck.pptx"), "wide.jpg (slide 1, 9 by 3 cm)")

        open("budget.xlsx")
        edit("budget.xlsx", """{"do":"delete_picture","picture":1}""")
        assertTrue(media("budget.xlsx").isEmpty())
        // The chart in the same drawing stays.
        assertTrue(parts("budget.xlsx").keys.any { "/charts/" in it })
    }

    @Test fun `a picture fits the page of its own section`() {
        files.add(put("wide.jpg", image(1600, 600, "jpg")))
        fun page(width: Int, height: Int) = "<w:sectPr><w:pgSz w:w=\"$width\" w:h=\"$height\"/><w:pgMar w:top=\"1440\" w:bottom=\"1440\" w:left=\"1440\" w:right=\"1440\"/></w:sectPr>"
        files.add(put("a.docx", word("<w:p><w:r><w:t>First</w:t></w:r></w:p><w:p><w:pPr>${page(11906, 16838)}</w:pPr></w:p><w:p><w:r><w:t>Second</w:t></w:r></w:p>${page(16838, 11906)}")))
        has(edit("a.docx", """{"do":"add_picture","image":"wide.jpg","after":${number("a.docx", "First")}}"""), "15.9 by 6 cm")
        has(edit("a.docx", """{"do":"add_picture","image":"wide.jpg","after":${number("a.docx", "Second")}}"""), "24.6 by 9.2 cm")
    }

    @Test fun `pictures that don't fit are refused, and pages of a PDF can be seen`() {
        has(refused("contract.docx", """{"do":"swap_picture","picture":1,"image":"x.png"}"""), "Open \"contract.docx\"")
        open("contract.docx")
        has(refused("contract.docx", """{"do":"swap_picture","picture":1,"image":"x.png"}"""), "no picture called")
        has(refused("contract.docx", """{"do":"swap_picture","picture":1,"image":"budget.xlsx"}"""), "isn't a PNG or JPEG")
        has(refused("contract.docx", """{"do":"swap_picture","picture":9,"image":"x.png"}"""), "from 1 to 1")
        assertEquals(listOf("page 3"), use("look_at_pictures", """{"file_name":"form.pdf","pictures":[3,9]}""").also { has(it.text, "9") }.looks.map { it.name })
        // A phone's photo, with a note to turn it.
        val plain = image(40, 20, "jpg")
        fun note(turn: Int) = byteArrayOf(-1, 0xE1.toByte(), 0, 34) + "Exif".encodeToByteArray() + byteArrayOf(0, 0) + "MM".encodeToByteArray() + byteArrayOf(0, 42, 0, 0, 0, 8, 0, 1, 1, 0x12, 0, 3, 0, 0, 0, 1, 0, turn.toByte(), 0, 0, 0, 0, 0, 0)
        assertFalse(PictureEdit.turned(plain))
        assertFalse(PictureEdit.turned(plain.copyOf(2) + note(1) + plain.drop(2)))
        val photo = plain.copyOf(2) + note(6) + plain.drop(2)
        assertTrue(PictureEdit.turned(photo))
        files.add(put("photo.jpg", photo))
        has(edit("contract.docx", """{"do":"swap_picture","picture":1,"image":"photo.jpg"}"""), "on its side")
    }

    // Word

    @Test fun `words change and everything else in the file is the same to the byte`() {
        val before = parts("contract.docx")
        has(edit("contract.docx", """{"do":"replace","find":"The fee is $4,500 per month","with":"The fee is $5,000 per month"}"""), "The fee is \$5,000 per month, plus GST.")
        val after = parts("contract.docx")
        assertEquals(before.keys.toList(), after.keys.toList())
        assertEquals(listOf("word/document.xml"), before.keys.filter { !before.getValue(it).contentEquals(after.getValue(it)) })
        fun shape(all: Map<String, ByteArray>) = all.getValue("word/document.xml").decodeToString().substringAfter("<w:document").replace(Regex("<w:t[^>]*>[^<]*</w:t>"), "<w:t/>")
        assertEquals(shape(before), shape(after))
    }

    @Test fun `new words look like those they replace, and headers change too`() {
        edit("contract.docx", """{"do":"replace","find":"Acme Pty Ltd","with":"Apex Limited","all":true}""", """{"do":"replace","find":"it's renewed yearly","with":"it's renewed every two years"}""")
        val text = part("contract.docx", "word/document.xml")
        assertTrue(Regex("<w:r><w:rPr><w:b/><w:color w:val=\"C00000\"/></w:rPr><w:t[^>]*>Apex Limited</w:t></w:r>").containsMatchIn(text))
        // The curly apostrophe nobody asked to change.
        has(text, "it’s renewed every two years", "Signed for Apex Limited")
        has(part("contract.docx", "word/header1.xml"), "Apex Limited — Confidential")
    }

    @Test fun `paragraphs, list items and rows go in looking like their neighbours`() {
        val fix = number("contract.docx", "Fix faults")
        val duties = number("contract.docx", "Duties")
        val switch = number("contract.docx", "Switch")
        val report = number("contract.docx", "Report monthly")
        edit(
            "contract.docx", """{"do":"insert","after":$fix,"text":"Keep records\nTrain staff"}""", """{"do":"insert","after":$duties,"text":"The Client expects:"}""",
            """{"do":"insert","before":$duties,"text":"Fees","style":"heading 1"}""", """{"do":"insert_row","after":$switch,"cells":["Cable","10","$4.50"]}""", """{"do":"delete","at":$report}""",
            """{"do":"format","find":"plus GST","bold":true}""",
        )
        val shown = open("contract.docx")
        has(shown, "(List Bullet) Keep records", "(List Bullet) Train staff", "(heading 1) Fees", "(table 1, row 4, column 1) Cable", "(table 1, row 4, column 3) \$4.50")
        assertFalse("Report monthly" in shown)
        // What follows a heading isn't one.
        assertFalse("(List Bullet) The Client expects" in shown)
        val lines = shown.lines()
        fun at(words: String) = lines.indexOfFirst { words in it }
        assertTrue(at("Fees") < at("Duties") && at("Duties") < at("The Client expects") && at("Fix faults") < at("Keep records") && at("Keep records") < at("Train staff"))
        has(part("contract.docx", "word/document.xml"), "<w:rPr><w:b w:val=\"1\"/><w:bCs w:val=\"1\"/></w:rPr>")
    }

    @Test fun `numbers only count for the file they came from`() {
        has(refused("contract.docx", """{"do":"rewrite","at":3,"text":"x"}"""), "open_document first")
        val at = number("contract.docx", "Last page")
        edit("contract.docx", """{"do":"rewrite","at":$at,"text":"The last page."}""")
        has(refused("contract.docx", """{"do":"rewrite","at":$at,"text":"x"}"""), "open_document first")
    }

    @Test fun `one edit that fails stops them all, and says which`() {
        has(refused("contract.docx", """{"do":"replace","find":"yearly","with":"monthly"}""", """{"do":"replace","find":"Acme Pty Ltd","with":"X"}"""), "Edit 2 (replace)", "3 times", "Nothing was changed")
        has(refused("contract.docx", """{"do":"replace","find":"not there","with":"X"}"""), "isn't in any one paragraph")
        has(refused("contract.docx", """{"do":"sing"}"""), "no such thing")
    }

    @Test fun `marks that reach over several paragraphs outlive one of them`() {
        val p = "<w:p><w:bookmarkStart w:id=\"1\" w:name=\"a\"/><w:r><w:t>one</w:t></w:r></w:p>"
        val field = "<w:p><w:r><w:fldChar w:fldCharType=\"begin\"/></w:r><w:r><w:t>contents</w:t></w:r></w:p><w:p><w:r><w:fldChar w:fldCharType=\"end\"/></w:r></w:p>"
        files.add(put("a.docx", word("$p<w:p><w:r><w:t>two</w:t></w:r><w:bookmarkEnd w:id=\"1\"/></w:p>$field")))
        val one = number("a.docx", "one")
        edit("a.docx", """{"do":"delete","at":$one}""")
        has(part("a.docx", "word/document.xml"), "<w:body><w:bookmarkStart w:id=\"1\" w:name=\"a\"/><w:p>")
        val contents = number("a.docx", "contents")
        has(refused("a.docx", """{"do":"delete","at":$contents}"""), "table of contents")
    }

    @Test fun `tracked changes, links and text boxes are left alone or followed`() {
        val box = "<w:p><w:r><mc:AlternateContent><mc:Choice Requires=\"wps\"><w:drawing><w:txbxContent><w:p><w:r><w:t>In a box</w:t></w:r></w:p></w:txbxContent></w:drawing></mc:Choice><mc:Fallback><w:pict><w:txbxContent><w:p><w:r><w:t>In a box</w:t></w:r></w:p></w:txbxContent></w:pict></mc:Fallback></mc:AlternateContent></w:r></w:p>"
        val tracked = "<w:p><w:r><w:t xml:space=\"preserve\">Pay </w:t></w:r><w:del><w:r><w:delText>ten</w:delText></w:r></w:del><w:ins><w:r><w:t>five</w:t></w:r></w:ins><w:hyperlink r:id=\"r1\"><w:r><w:rPr><w:rStyle w:val=\"Hyperlink\"/></w:rPr><w:t xml:space=\"preserve\"> now</w:t></w:r></w:hyperlink></w:p>"
        files.add(put("a.docx", word(box + tracked)))
        assertEquals(1, open("a.docx").split("In a box").size - 1)
        edit("a.docx", """{"do":"replace","find":"box","with":"frame"}""", """{"do":"replace","find":"Pay five now","with":"Pay six now"}""")
        val text = part("a.docx", "word/document.xml")
        has(text, "In a frame", "<w:delText>ten</w:delText></w:r></w:del><w:ins><w:r><w:t xml:space=\"preserve\">six</w:t></w:r></w:ins><w:hyperlink")
        assertFalse("Fallback" in text)
    }

    @Test fun `cells that run over several rows still do when a row comes or goes`() {
        fun cell(text: String, merge: String = "") = "<w:tc><w:tcPr>$merge</w:tcPr><w:p><w:r><w:t>$text</w:t></w:r></w:p></w:tc>"
        val top = "<w:vMerge w:val=\"restart\"/>"
        files.add(put("a.docx", word("<w:tbl><w:tr>${cell("Tall", top)}${cell("one")}</w:tr><w:tr>${cell("", "<w:vMerge/>")}${cell("two")}</w:tr><w:tr>${cell("x")}${cell("three")}</w:tr></w:tbl>")))
        fun merges() = Regex("<w:tr>.*?</w:tr>").findAll(part("a.docx", "word/document.xml")).map { row -> Regex("<w:vMerge[^>]*>").find(row.value)?.value }.toList()
        val one = number("a.docx", "one"); val two = number("a.docx", "two")
        edit("a.docx", """{"do":"insert_row","after":$one,"cells":["","new"]}""", """{"do":"insert_row","after":$two,"cells":["","last"]}""")
        assertEquals(listOf(top, "<w:vMerge/>", "<w:vMerge/>", null, null), merges())
        val again = number("a.docx", "one")
        edit("a.docx", """{"do":"delete_row","at":$again}""")
        assertEquals(listOf(top, "<w:vMerge/>", null, null), merges())

        fun box(text: String, more: String = "") = "<a:tc$more><a:txBody><a:p><a:r><a:t>$text</a:t></a:r></a:p></a:txBody></a:tc>"
        files.add(put("a.pptx", zip(
            "[Content_Types].xml" to "<Types/>", "ppt/presentation.xml" to "<p:presentation><p:sldIdLst><p:sldId id=\"256\" r:id=\"r1\"/></p:sldIdLst></p:presentation>",
            "ppt/_rels/presentation.xml.rels" to "<Relationships><Relationship Id=\"r1\" Type=\"x/slide\" Target=\"slides/slide1.xml\"/></Relationships>",
            "ppt/slides/slide1.xml" to "<p:sld><p:cSld><p:spTree><p:graphicFrame><p:xfrm><a:ext cx=\"9\" cy=\"20\"/></p:xfrm><a:tbl><a:tr h=\"10\">${box("Tall", " rowSpan=\"2\"")}${box("one")}</a:tr><a:tr h=\"10\">${box("", " vMerge=\"1\"")}${box("two")}</a:tr></a:tbl></p:graphicFrame></p:spTree></p:cSld></p:sld>",
        )))
        fun spans() = Regex("<a:tc[^>]*>|cy=\"\\d+\"").findAll(part("a.pptx", "ppt/slides/slide1.xml")).map { it.value }.toList()
        val first = number("a.pptx", "one")
        edit("a.pptx", """{"do":"insert_row","after":$first,"cells":["","new"]}""")
        assertEquals(listOf("cy=\"30\"", "<a:tc rowSpan=\"3\">", "<a:tc>", "<a:tc vMerge=\"1\">", "<a:tc>", "<a:tc vMerge=\"1\">", "<a:tc>"), spans())
        val gone = number("a.pptx", "one")
        edit("a.pptx", """{"do":"delete_row","at":$gone}""")
        assertEquals(listOf("cy=\"20\"", "<a:tc rowSpan=\"2\">", "<a:tc>", "<a:tc vMerge=\"1\">", "<a:tc>"), spans())
    }

    @Test fun `words that come from elsewhere in the file don't come back`() {
        files.add(put("a.docx", word("<w:sdt><w:sdtPr><w:alias w:val=\"Title\"/><w:dataBinding w:xpath=\"x\"/><w:text/></w:sdtPr><w:sdtContent><w:p><w:r><w:t>Old title</w:t></w:r></w:p></w:sdtContent></w:sdt>")))
        edit("a.docx", """{"do":"replace","find":"Old","with":"New"}""")
        val text = part("a.docx", "word/document.xml")
        assertTrue(text, "New title" in text && "dataBinding" !in text && "<w:text/>" in text)
    }

    private fun word(body: String) = zip(
        "[Content_Types].xml" to "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"/>",
        "word/document.xml" to "<w:document xmlns:w=\"w\" xmlns:r=\"r\" xmlns:mc=\"mc\"><w:body>$body</w:body></w:document>",
    )
    private fun zip(vararg parts: Pair<String, String>) = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip -> parts.forEach { (name, text) -> zip.putNextEntry(ZipEntry(name)); zip.write(text.encodeToByteArray()) } }
    }.toByteArray()

    @Test fun `quotes and breaks change when that's what's asked`() {
        files.add(put("a.docx", word("<w:p><w:r><w:t>Say \"hi\" it\u2019s</w:t><w:br/><w:t>late</w:t></w:r></w:p>")))
        edit("a.docx", """{"do":"replace","find":"\"hi\"","with":"\u201Chi\u201D"}""")
        has(part("a.docx", "word/document.xml"), "Say \u201Chi\u201D it\u2019s")
        val at = number("a.docx", "Say")
        edit("a.docx", """{"do":"rewrite","at":$at,"text":"Say \"hi\" it's late"}""")
        // The kind of quote stays, as nobody asked.
        has(part("a.docx", "word/document.xml"), "Say \u201Chi\u201D it\u2019s")
        assertFalse("<w:br/>" in part("a.docx", "word/document.xml"))
    }

    @Test fun `what goes in one after the other stays in that order`() {
        files.add(put("a.docx", word("<w:p><w:r><w:t>one</w:t></w:r></w:p><w:p><w:r><w:t>two</w:t></w:r></w:p>")))
        open("a.docx")
        edit("a.docx", """{"do":"insert","after":1,"text":"A"}""", """{"do":"insert","after":1,"text":"B\nC"}""", """{"do":"insert","before":2,"text":"D"}""", """{"do":"insert","after":1,"text":"E"}""")
        assertEquals(listOf("one", "A", "B", "C", "E", "D", "two"), Regex("<w:t[^>]*>([^<]*)").findAll(part("a.docx", "word/document.xml")).map { it.groupValues[1] }.toList())
    }

    @Test fun `tables go with their last words, and cells never end in one`() {
        fun p(text: String) = "<w:p><w:r><w:t>$text</w:t></w:r></w:p>"
        val table = "<w:tbl><w:tr><w:tc>${p("in")}</w:tc><w:tc>${p("side")}</w:tc></w:tr></w:tbl>"
        files.add(put("a.docx", word(p("before") + table + p("after") + "<w:tbl><w:tr><w:tc>${p("top")}$table${p("last")}</w:tc></w:tr></w:tbl>")))
        val last = number("a.docx", "last")
        val before = number("a.docx", "before")
        has(edit("a.docx", """{"do":"delete","at":$last}""", """{"do":"delete","at":$before,"to":${before + 2}}"""), "the table they were in")
        assertEquals("<w:body>${p("after")}<w:tbl><w:tr><w:tc>${p("top")}$table<w:p/></w:tc></w:tr></w:tbl></w:body>", part("a.docx", "word/document.xml").substringAfter("mc=\"mc\">").substringBefore("</w:document>"))
    }

    @Test fun `pictures, notes and comments don't outlive what they were in`() {
        assertTrue(parts("contract.docx").keys.any { "media/" in it })
        val picture = number("contract.docx", "[picture]")
        edit("contract.docx", """{"do":"delete","at":$picture}""")
        assertFalse(parts("contract.docx").keys.any { "media/" in it })
        files.add(put("a.docx", zip(
            "[Content_Types].xml" to "<Types/>", "_rels/.rels" to "<Relationships><Relationship Id=\"a\" Type=\"x/officeDocument\" Target=\"word/document.xml\"/></Relationships>",
            "word/document.xml" to "<w:document><w:body><w:p><w:r><w:t>one</w:t><w:footnoteReference w:id=\"2\"/><w:commentReference w:id=\"0\"/></w:r></w:p><w:p><w:r><w:t>two</w:t></w:r></w:p></w:body></w:document>",
            "word/_rels/document.xml.rels" to "<Relationships><Relationship Id=\"r1\" Type=\"x/footnotes\" Target=\"footnotes.xml\"/><Relationship Id=\"r2\" Type=\"x/comments\" Target=\"comments.xml\"/></Relationships>",
            "word/footnotes.xml" to "<w:footnotes><w:footnote w:id=\"2\"><w:p><w:r><w:t>secret</w:t></w:r></w:p></w:footnote><w:footnote w:id=\"3\"><w:p><w:r><w:t>stays</w:t></w:r></w:p></w:footnote></w:footnotes>",
            "word/comments.xml" to "<w:comments><w:comment w:id=\"0\"><w:p><w:r><w:t>secret</w:t></w:r></w:p></w:comment></w:comments>",
        )))
        open("a.docx")
        edit("a.docx", """{"do":"delete","at":1}""")
        assertFalse(parts("a.docx").values.any { "secret" in it.decodeToString() })
        has(part("a.docx", "word/footnotes.xml"), "stays")
    }

    // Excel

    /** A workbook with these sheets, by name, and other parts. */
    private fun book(vararg sheets: Pair<String, String>, more: List<Pair<String, String>> = emptyList(), rels: String = "") = zip(
        "[Content_Types].xml" to "<Types/>", "xl/workbook.xml" to "<workbook><sheets>${sheets.indices.joinToString("") { "<sheet name=\"${sheets[it].first}\" sheetId=\"${it + 1}\" r:id=\"r$it\"/>" }}</sheets></workbook>",
        "xl/_rels/workbook.xml.rels" to "<Relationships>${sheets.indices.joinToString("") { "<Relationship Id=\"r$it\" Type=\"x/worksheet\" Target=\"worksheets/s$it.xml\"/>" }}<Relationship Id=\"st\" Type=\"x/styles\" Target=\"styles.xml\"/>$rels</Relationships>",
        "xl/styles.xml" to "<styleSheet><cellXfs><xf/></cellXfs></styleSheet>", *sheets.mapIndexed { i, it -> "xl/worksheets/s$i.xml" to "<worksheet>${it.second}</worksheet>" }.toTypedArray(), *more.toTypedArray(),
    )

    @Test fun `rules go on counting from their first cell`() {
        fun rules(at: String, formula: String) = "<conditionalFormatting sqref=\"$at\"><cfRule><formula>$formula</formula></cfRule></conditionalFormatting>"
        fun after(formula: String, edit: String, at: String = "A2:D9"): String {
            val name = "r${store.size}.xlsx"
            files.add(put(name, book("S" to "<sheetData/>${rules(at, formula)}", "T" to "<sheetData/>")))
            edit(name, edit)
            return Regex("sqref=\"([^\"]*)\".*<formula>(.*)</formula>").find(part(name, "xl/worksheets/s0.xml"))!!.let { it.groupValues[1] + " " + it.groupValues[2] }
        }
        fun rows(at: Int) = """{"do":"delete_rows","sheet":"S","at":$at}"""
        assertEquals("A2:D8 \$D2&gt;100".replace("&gt;", ">"), after("\$D2&gt;100", rows(2)).replace("&gt;", ">"))
        assertEquals("A2:D8 A2=A1", after("A2=A1", rows(2)))
        assertEquals("A2:D8 A2=A3", after("A2=A3", rows(3)))
        assertEquals("A2:D8 A2=\$F\$19", after("A2=\$F\$20", rows(2)))
        assertEquals("A2:D8 A2=T!A3", after("A2=T!A2", rows(2)))
        assertEquals("A3:D7 A3=1", after("A4=1", """{"do":"delete_rows","sheet":"S","at":3,"to":5}""", "A4:D10"))
        assertEquals("A2:D10 A2=A3", after("A2=A3", """{"do":"insert_rows","sheet":"S","after":2}"""))
        assertEquals("A3:D10 A3=A4", after("A2=A3", """{"do":"insert_rows","sheet":"S","after":0}"""))
        assertEquals("A2:C9 A2=1", after("A2=1", """{"do":"delete_columns","sheet":"S","at":"A"}"""))
    }

    @Test fun `totals over several sheets aren't left wrong`() {
        val cell = "<sheetData><row r=\"5\"><c r=\"B5\"><v>1</v></c></row></sheetData>"
        fun sum(range: String) = "<sheetData><row r=\"1\"><c r=\"A1\"><f>SUM($range!B5)</f></c></row></sheetData>"
        files.add(put("q.xlsx", book("Jan" to cell, "Feb" to cell, "Mar" to cell, "Apr" to cell, "Sum" to sum("Jan:Mar"))))
        has(refused("q.xlsx", """{"do":"insert_rows","sheet":"Feb","after":2}"""), "several sheets")
        edit("q.xlsx", """{"do":"insert_rows","sheet":"Feb","after":7}""", """{"do":"insert_rows","sheet":"Apr","after":2}""")
        has(part("q.xlsx", "xl/worksheets/s4.xml"), "SUM(Jan:Mar!B5)")
    }

    @Test fun `columns formulas go by name don't disappear`() {
        has(refused("budget.xlsx", """{"do":"delete_columns","sheet":"People list","at":"C"}"""), "column \"Pay\"")
        has(refused("budget.xlsx", """{"do":"set","sheet":"Summary","cell":"F9","value":"=ROWS(People)"}""", """{"do":"delete_rows","sheet":"People list","at":1,"to":3}"""), "name of the table People")
        edit("budget.xlsx", """{"do":"delete_columns","sheet":"People list","at":"B"}""")
        assertTrue(goesBy("SUM(People[[#This Row],[Pay]])", "People", "Pay") && goesBy("SUM(people[pay])", "People", "Pay") && goesBy("ROWS(People)", "People", null) && goesBy("[@Pay]*2", "People", "Pay") && goesBy("T[a'#b]", "T", "a#b"))
        assertFalse(goesBy("SUM(Other[Pay])", "People", "Pay") || goesBy("\"People[Pay]\"", "People", "Pay") || goesBy("SUM(People[Name])", "People", "Pay"))
    }

    @Test fun `filters and controls follow their cells`() {
        val more = listOf(
            "xl/worksheets/_rels/s0.xml.rels" to "<Relationships><Relationship Id=\"c\" Type=\"x/ctrlProp\" Target=\"../ctrlProps/ctrlProp1.xml\"/><Relationship Id=\"v\" Type=\"x/vmlDrawing\" Target=\"../drawings/v.vml\"/></Relationships>",
            "xl/ctrlProps/ctrlProp1.xml" to "<formControlPr fmlaLink=\"\$C\$5\" fmlaRange='&apos;S&apos;!\$C\$6:\$C\$8'/>", "xl/drawings/v.vml" to "<xml><x:FmlaLink>\$C\$5</x:FmlaLink></xml>",
        )
        files.add(put("f.xlsx", book("S" to "<sheetData/><autoFilter ref=\"A1:E9\"><filterColumn colId=\"1\"/><filterColumn colId=\"3\"/></autoFilter>", more = more)))
        edit("f.xlsx", """{"do":"delete_columns","at":"B"}""", """{"do":"insert_rows","after":2}""")
        has(part("f.xlsx", "xl/worksheets/s0.xml"), "<autoFilter ref=\"A1:D10\"><filterColumn colId=\"2\"/></autoFilter>")
        has(part("f.xlsx", "xl/ctrlProps/ctrlProp1.xml"), "fmlaLink=\"\$B\$6\"", "fmlaRange=\"'S'!\$B\$7:\$B\$9\"")
        has(part("f.xlsx", "xl/drawings/v.vml"), "<x:FmlaLink>\$B\$6<")
    }

    @Test fun `formulas are stored the way Excel needs them`() {
        assertEquals("_xlfn.STDEV.S(B2:B9)+_xlfn.FORECAST.LINEAR(1,A1:A2,B1:B2)+SUM(A1)", storedFormula("stdev.s(B2:B9)+FORECAST.LINEAR(1,A1:A2,B1:B2)+SUM(A1)"))
        assertNull(storedFormula("TAKE(A1:A9,2)"))
        for (one in listOf("SUM(B2:B9)*2", "SUMPRODUCT((A2:A9=\"x\")*B2:B9)", "VLOOKUP(A1,B:C,2,FALSE)", "COUNTIF(A1:A9,\">5\")", "SUM(B2:B9)/COUNT(B2:B9)", "INDEX(B:B,MATCH(A1,A:A,0))", "[@Pay]*2", "T[[#This Row],[Pay]]*2", "SUM(LARGE(A1:A9,{1,2}))", "IF(SUM(A1:A9)>5,1,2)", "A1*'My sheet'!B2", "ROW(A1)")) assertEquals(one, Answers.ONE, answers(one))
        for (from in listOf("SUM(B2:B9*C2:C9)", "MAX(IF(A2:A9=\"x\",B2:B9))", "SUM(LEN(A1:A9))", "SUM(1/COUNTIF(A2:A9,A2:A9))", "SUM(People[Pay]*People[Qty])", "SUM((B2:B9)*2)", "INDEX(C:C,MATCH(1,(A:A=\"x\")*(B:B=1),0))", "SUM('My sheet'!A1:A3*2)", "SUM(TRANSPOSE(A1:A3))", "SUMPRODUCT(IF(A1:A3>1,1,0))")) assertEquals(from, Answers.FROM_MANY, answers(from))
        for (many in listOf("B2:B9*2", "IF(A2:A9=\"x\",1,0)", "A1:A9", "(A1:A9)", "LEN(A1:A9)", "TRANSPOSE(A1:B2)", "COUNTIF(A:A,B2:B9)", "People[Pay]")) assertEquals(many, Answers.MANY, answers(many))
        edit("budget.xlsx", """{"do":"set","sheet":"Summary","cell":"F9","value":"=SUM(B1:B2*B1:B2)"}""")
        has(part("budget.xlsx", "xl/worksheets/sheet2.xml"), "<f t=\"array\" ref=\"F9\">SUM(B1:B2*B1:B2)</f>")
        has(refused("budget.xlsx", """{"do":"set","sheet":"Summary","cell":"F9","value":"=B1:B2*2"}"""), "fill several")
    }

    @Test fun `only number formats Excel knows`() {
        for (good in listOf("0.000", "#,##0.00;[Red]-#,##0.00", "\"$\"#,##0.00", "yyyy\\-mm\\-dd hh:mm", "d mmm yyyy", "h:mm AM/PM", "[h]:mm:ss", "mm:ss.0", "0.00E+00", "# ?/?", "0 \"units\"", "General", "@", "[\$-C09]d/mm/yyyy", "[>=100]0;0.0", "0.0%", "_-* #,##0_-", ";;;", "[Magenta]0")) assertTrue(good, isNumberFormat(good))
        for (bad in listOf("integer", "decimal", "accounting", "0 units", "\"open", "[what]0", "0\\", "0;0;0;0;0", "days", "yyyy0")) assertFalse(bad, isNumberFormat(bad))
        has(refused("budget.xlsx", """{"do":"format","sheet":"Budget","cells":"C4:C5","number":"integer"}"""), "currency")
    }

    @Test fun `a table that went is gone for the edits after it, and null leaves cells alone`() {
        edit("budget.xlsx", """{"do":"set","sheet":"People list","cell":"E1","value":""}""", """{"do":"delete_rows","sheet":"People list","at":1,"to":3}""", """{"do":"set","sheet":"People list","cell":"A1","value":"=1+1"}""", """{"do":"delete_rows","sheet":"People list","at":1}""")
        assertFalse(parts("budget.xlsx").keys.any { "tables/" in it })
        has(refused("budget.xlsx", """{"do":"set","sheet":"Budget","cell":"B4","value":null}"""), "leaves a cell as it is")
    }

    @Test fun `texts no cell has any more are out of the file`() {
        val sheet = "<sheetData><row r=\"1\"><c r=\"A1\" t=\"s\"><v>0</v></c><c r=\"B1\" t=\"s\"><v>1</v></c></row><row r=\"2\"><c r=\"A2\" t=\"s\"><v>2</v></c><c r=\"B2\" t=\"s\"><v>1</v></c></row></sheetData>"
        files.add(put("t.xlsx", book("S" to sheet, "T" to "<sheetData><row r=\"1\"><c r=\"A1\" t=\"s\"><v>3</v></c></row></sheetData>", rels = "<Relationship Id=\"ss\" Type=\"x/sharedStrings\" Target=\"sharedStrings.xml\"/>",
            more = listOf("xl/sharedStrings.xml" to "<sst>${listOf("secret one", "kept", "secret two", "other").joinToString("") { "<si><t>$it</t></si>" }}</sst>"))))
        edit("t.xlsx", """{"do":"set","sheet":"S","cell":"A1","value":"new"}""", """{"do":"delete_rows","sheet":"S","at":2}""")
        assertEquals("<sst><si><t/></si><si><t>kept</t></si><si><t/></si><si><t>other</t></si></sst>", part("t.xlsx", "xl/sharedStrings.xml").substringAfter("?>\n"))
        assertEquals("[Sheet: S]\nA1: new | B1: kept\n\n[Sheet: T]\nA1: other", documentText("t.xlsx", files.bytes("t.xlsx")!!, null))
    }

    @Test fun `a new row in a list moves what's below and every total takes it in`() {
        val said = edit("budget.xlsx", """{"do":"insert_rows","sheet":"Budget","after":7,"rows":[["Paint",3,"$20.00"],["Tape",2,5]]}""")
        has(said, "rows 8 to 9", "Budget!D10 =SUM(D4:D9)", "Columns D, E got the formula")
        val text = documentText("b.xlsx", files.bytes("budget.xlsx")!!, null)!!
        has(text, "A8: Paint | B8: 3 | C8: 20 | D8:  (=B8*C8) | E8:  (=SUM(D\$4:D8))", "A9: Tape", "D9:  (=B9*C9)", "A10: Total | D10:  (=SUM(D4:D9))", "D12:  (=D10*0.1)", "A13: Due | D13: 2026-06-30",
            // A running total that ended in its own row still does.
            "E7:  (=SUM(D\$4:D7))",
            // Other sheets, with the words in quotes as they were.
            "(=Budget!D10)", "(=COUNTA(Budget!A4:A9))", "Budget!\$A\$4:\$D\$9,4,FALSE)", "(=\"Budget!D8 is \"&Budget!D10)")
        has(part("budget.xlsx", "xl/workbook.xml"), "Budget!\$D\$4:\$D\$9", "'Budget'!\$A\$1:\$E\$13", "fullCalcOnLoad=\"1\"")
        val sheet = part("budget.xlsx", "xl/worksheets/sheet1.xml")
        has(sheet, "sqref=\"D4:D9\"", "<formula>\$D\$12</formula>", "sqref=\"B4:B9\"", "<mergeCell ref=\"A1:E1\"/>")
        has(part("budget.xlsx", "xl/charts/chart1.xml"), "'Budget'!\$D\$4:\$D\$9", "'Budget'!D3<")
        has(parts("budget.xlsx").entries.first { it.key.startsWith("xl/comments") || "/comment" in it.key && it.key.endsWith(".xml") }.value.decodeToString(), "ref=\"C4\"", "ref=\"A13\"")
        // The chart was next to row 9, and the picture stays next to row 2.
        assertEquals(listOf("10", "1"), Regex("from>.*?row>(\\d+)<").findAll(part("budget.xlsx", "xl/drawings/drawing1.xml")).map { it.groupValues[1] }.toList())
        // The new rows look like the one above them.
        fun look(cell: String) = Regex("<c r=\"$cell\"[^>]* s=\"(\\d+)\"").find(sheet)?.groupValues?.get(1)
        assertEquals(look("C7"), look("C8")); assertEquals(look("D7"), look("D9"))
    }

    @Test fun `setting a cell keeps its look and leaves other parts alone`() {
        val before = parts("budget.xlsx")
        edit("budget.xlsx", """{"do":"set","sheet":"budget","cell":"C5","value":"$1,175.50"}""", """{"do":"set","sheet":"Budget","cell":"D11","value":"2026-07-31"}""", """{"do":"set","sheet":"Summary","cell":"E2","rows":[["15","0412","$5"]]}""", """{"do":"set","sheet":"Summary","cell":"C1","rows":[["a",null,true],["=IFS(B1>0,\"y\")"]]}""")
        val after = parts("budget.xlsx")
        assertEquals(setOf("xl/worksheets/sheet1.xml", "xl/worksheets/sheet2.xml", "xl/worksheets/sheet3.xml", "xl/workbook.xml"), before.keys.filter { !before.getValue(it).contentEquals(after.getValue(it)) }.toSet())
        val text = documentText("b.xlsx", files.bytes("budget.xlsx")!!, null)!!
        has(text, "C5: 1175.5", "D11: 2026-07-31", "C1: a | E1: TRUE", "E2: 15 | F2: 0412 | G2: \$5", "C2:  (=_xlfn.IFS(B1>0,\"y\"))")
        fun look(all: Map<String, ByteArray>) = Regex("<c r=\"(C5|D11)\"[^>]* s=\"(\\d+)\"").findAll(all.getValue("xl/worksheets/sheet1.xml").decodeToString()).map { it.groupValues[2] }.toList()
        assertEquals(look(before), look(after))
    }

    @Test fun `tables grow, and their columns keep the names their headings have`() {
        edit("budget.xlsx", """{"do":"insert_rows","sheet":"People list","after":3,"rows":[["Cy","Acme",30]]}""", """{"do":"insert_columns","sheet":"People list","after":"B"}""", """{"do":"set","sheet":"People list","cell":"C1","rows":[["Level"],["Lead"]]}""", """{"do":"replace","find":"Acme","with":"Apex","all":true}""")
        val table = part("budget.xlsx", "xl/tables/table1.xml")
        has(table, "ref=\"A1:D4\"", "name=\"Level\"", "count=\"4\"")
        assertEquals(listOf("Name", "Team", "Level", "Pay"), Regex("<tableColumn [^>]*name=\"([^\"]*)\"").findAll(table).map { it.groupValues[1] }.toList())
        val text = documentText("b.xlsx", files.bytes("budget.xlsx")!!, null)!!
        has(text, "A4: Cy | B4: Apex | D4: 30", "C2: Lead | D2: 10", "F1:  (=SUM(People[Pay]))", "(=SUM('People list'!D2:D4))", "A5: Apex D8 text")
        has(refused("budget.xlsx", """{"do":"set","sheet":"People list","cell":"D1","value":"Wage"}"""), "column name \"Pay\"")
        has(refused("budget.xlsx", """{"do":"delete_rows","sheet":"People list","at":1}"""), "headings of the table")
    }

    @Test fun `rows and columns that go leave no wrong numbers behind`() {
        edit("budget.xlsx", """{"do":"delete_rows","sheet":"Budget","at":5,"to":6}""", """{"do":"delete_columns","sheet":"Budget","at":"E"}""", """{"do":"add_sheet","sheet":"Notes","rows":[["Hello",1]]}""", """{"do":"format","sheet":"Notes","cells":"A1:B2","bold":true,"fill":"yellow","number":"currency"}""")
        val text = documentText("b.xlsx", files.bytes("budget.xlsx")!!, null)!!
        has(text, "A5: Labour | B5: 8 | C5: 95 | D5:  (=B5*C5)", "D6:  (=SUM(D4:D5))", "[Sheet: Notes]\nA1: Hello | B1: 1", "(=COUNTA(Budget!A4:A5))")
        assertFalse(text, "#REF!" in text)
        has(part("budget.xlsx", "xl/worksheets/sheet1.xml"), "<mergeCell ref=\"A1:D1\"/>")
    }

    @Test fun `won't do what would spoil a workbook`() {
        has(refused("budget.xlsx", """{"do":"set","sheet":"Budget","cell":"B1","value":1}"""), "merged cells A1:E1")
        has(refused("budget.xlsx", """{"do":"set","sheet":"Budget","cell":"B12","value":"=WEBSERVICE(\"https://example.org\")"}"""), "outside the workbook")
        has(refused("budget.xlsx", """{"do":"set","cell":"B12","value":1}"""), "say which sheet: Budget, Summary, People list")
        has(refused("budget.xlsx", """{"do":"replace","find":"Acme","with":"X"}"""), "3 cells", "Summary!A5", "People list!B2")
    }

    @Test fun `follows cells in formulas and nothing that only looks like them`() {
        fun moved(formula: String) = changeCells(formula) { sheet, area -> if (sheet == null || sheet.name == "It's") Shift(true, 5, 2, true).moved(area, true) else area }
        mapOf(
            "SUM(A1:A4)" to "SUM(A1:A6)", "A5+a10" to "A7+A12", "\$B\$5&\"A5\"" to "\$B\$7&\"A5\"", "LOG10(A5)" to "LOG10(A7)", "Other!A5+'It''s'!A5" to "Other!A5+'It''s'!A7", "T1[A5]+T1[[#This Row],[B5]]" to "T1[A5]+T1[[#This Row],[B5]]",
            "SUM(5:6)" to "SUM(7:8)", "SUM(A:C)" to "SUM(A:C)", "[1]S!A5" to "[1]S!A5", "A5_x+Rate.A5" to "A5_x+Rate.A5", "#REF!+A5" to "#REF!+A7", "1.5E5+A4" to "1.5E5+A4", "SUM(B2:INDEX(B:B,5))" to "SUM(B2:INDEX(B:B,5))", "A5#" to "A7#", "IF(A9>5,A1:B9,)" to "IF(A11>5,A1:B11,)",
        ).forEach { (from, to) -> assertEquals(to, moved(from)) }
        assertEquals("#REF!+SUM(A5:A7)", changeCells("A6+SUM(A5:A9)") { _, a -> Shift(true, 6, 2, false).moved(a) })
        assertEquals("B3+\$A\$1+C\$1", copyFormula("A2+\$A\$1+B\$1", 1, 1))
        assertEquals("#REF!", copyFormula("A1", 0, -1))
        assertNull(storedFormula("SORT(A1:A9)"))
    }

    @Test fun `formulas kept as one become their own when rows move`() {
        val sheet = "<worksheet><sheetData><row r=\"1\"><c r=\"A1\"><v>1</v></c><c r=\"B1\"><f t=\"shared\" ref=\"B1:B3\" si=\"0\">A1*2</f><v>2</v></c></row><row r=\"2\"><c r=\"A2\"><v>2</v></c><c r=\"B2\"><f t=\"shared\" si=\"0\"/><v>4</v></c></row><row><c><v>3</v></c><c><f t=\"shared\" si=\"0\"/><v>6</v></c></row></sheetData></worksheet>"
        files.add(put("s.xlsx", zip(
            "[Content_Types].xml" to "<Types/>", "xl/workbook.xml" to "<workbook><sheets><sheet name=\"S\" sheetId=\"1\" r:id=\"r1\"/></sheets></workbook>",
            "xl/_rels/workbook.xml.rels" to "<Relationships><Relationship Id=\"r1\" Type=\"x/worksheet\" Target=\"worksheets/a.xml\"/><Relationship Id=\"r2\" Type=\"x/styles\" Target=\"styles.xml\"/></Relationships>",
            "xl/worksheets/a.xml" to sheet, "xl/styles.xml" to "<styleSheet><cellXfs><xf/></cellXfs></styleSheet>",
        )))
        edit("s.xlsx", """{"do":"insert_rows","after":1,"rows":[[9]]}""")
        assertEquals("[Sheet: S]\nA1: 1 | B1:  (=A1*2)\nA2: 9 | B2:  (=A2*2)\nA3: 2 | B3:  (=A3*2)\nA4: 3 | B4:  (=A4*2)", documentText("s.xlsx", files.bytes("s.xlsx")!!, null))
    }

    // PowerPoint

    @Test fun `slides change, copy, move and go`() {
        val brisbane = number("deck.pptx", "Mostly in Brisbane")
        val south = number("deck.pptx", "South")
        edit("deck.pptx", """{"do":"rewrite","at":$brisbane,"text":"Mostly on the Gold Coast"}""", """{"do":"insert","after":$brisbane,"text":"And Cairns"}""", """{"do":"insert_row","after":$south,"cells":["West","30"]}""",
            """{"do":"add_slide","like":2,"after":3,"texts":["Next steps","Hire two people\nIn July\nOpen Cairns\nTell the board"]}""", """{"do":"add_slide","like":3,"texts":["More numbers"]}""", """{"do":"move_slide","slide":2,"after":3}""", """{"do":"replace","find":"Acme","with":"Apex","all":true}""")
        val text = documentText("d.pptx", files.bytes("deck.pptx")!!, null)!!
        has(text, "[Slide 1]\nApex review", "[Slide 2]\nNumbers\nRegion\nSales\nNorth\n10\nSouth\n20\nWest\n30", "[Slide 5]\nResults\nSales up 12%\nMostly on the Gold Coast\nAnd Cairns\nCosts flat\n[Notes]\nSay thanks to Apex", "[Slide 4]\nMore numbers", "[Slide 3]\nNext steps\nHire two people\nIn July\nOpen Cairns\nTell the board")
        val parts = parts("deck.pptx")
        assertEquals(2, parts.keys.count { Regex("ppt/charts/chart[^/]*\\.xml").matches(it) })
        assertEquals(2, Regex("C00000[^/]*/></a:solidFill></a:rPr><a:t>(Mostly on the Gold Coast|And Cairns)").findAll(parts.getValue("ppt/slides/slide2.xml").decodeToString()).count())
        edit("deck.pptx", """{"do":"delete_slide","slide":5}""")
        assertFalse("Gold Coast" in documentText("d.pptx", files.bytes("deck.pptx")!!, null)!!)
        assertFalse("ppt/slides/slide2.xml" in parts("deck.pptx"))
    }

    @Test fun `slides that go take what only they had, and sections follow`() {
        edit("deck.pptx", """{"do":"delete_slide","slide":3}""")
        assertFalse(parts("deck.pptx").keys.any { "charts/" in it || "embeddings/" in it || "media/" in it })
        assertTrue(parts("deck.pptx").keys.any { "slideLayouts/" in it })
        fun slide(n: Int) = "ppt/slides/slide$n.xml" to "<p:sld><p:cSld><p:spTree/></p:cSld></p:sld>"
        files.add(put("s.pptx", zip(
            "[Content_Types].xml" to "<Types/>", "ppt/presentation.xml" to "<p:presentation><p:sldIdLst>${(1..4).joinToString("") { "<p:sldId id=\"${255 + it}\" r:id=\"r$it\"/>" }}</p:sldIdLst><p:extLst><p:ext><p14:sectionLst><p14:section name=\"A\"><p14:sldIdLst><p14:sldId id=\"256\"/><p14:sldId id=\"257\"/></p14:sldIdLst></p14:section><p14:section name=\"B\"><p14:sldIdLst><p14:sldId id=\"258\"/><p14:sldId id=\"259\"/></p14:sldIdLst></p14:section></p14:sectionLst></p:ext></p:extLst></p:presentation>",
            "ppt/_rels/presentation.xml.rels" to "<Relationships>${(1..4).joinToString("") { "<Relationship Id=\"r$it\" Type=\"x/slide\" Target=\"slides/slide$it.xml\"/>" }}</Relationships>", slide(1), slide(2), slide(3), slide(4),
        )))
        fun ids(tag: String) = Regex("<$tag:sldId [^>]*?id=\"(\\d+)\"").findAll(part("s.pptx", "ppt/presentation.xml")).map { it.groupValues[1].toInt() - 255 }.toList()
        edit("s.pptx", """{"do":"move_slide","slide":4,"after":1}""", """{"do":"add_slide","like":3,"after":1}""", """{"do":"move_slide","slide":2,"after":0}""")
        assertEquals(listOf(2, 1, 4, 5, 3), ids("p"))
        assertEquals(ids("p"), ids("p14"))
    }

    // PDF

    @Test fun `a form is filled in and pages move`() {
        has(open("form.pdf"), "3 pages", "full_name", "agree", "One of: QLD, NSW, VIC")
        val filled = use("edit_pdf", """{"file_name":"form.pdf","fields":{"full_name":"Errol Example","agree":"yes","state":"NSW","plan":"B"},"pages":[{"pages":"3"},{"pages":"1","turn":90}],"save_as":"Filled"}""")
        assertFalse(filled.text, filled.failed)
        assertEquals("Filled.pdf", filled.files.single().name)
        val fields = PdfBox.fields(filled.files.single().bytes).associate { it.name to it.value }
        assertEquals(mapOf("full_name" to "Errol Example", "agree" to "yes", "state" to "NSW", "plan" to "B"), fields)
        val text = PdfBox.text(filled.files.single().bytes, 10)
        assertEquals(2, text.size)
        has(text[0], "This is page 3"); has(text[1], "Application form")
        val joined = use("edit_pdf", """{"file_name":"form.pdf","pages":[{"pages":"2-"},{"file":"Filled.pdf","pages":"1"}]}""")
        has(joined.text, "3 pages")
        has(PdfBox.text(joined.files.single().bytes, 10).last(), "This is page 3")
        assertTrue(use("edit_pdf", """{"file_name":"form.pdf","fields":{"state":"WA"}}""").failed)
        assertEquals(listOf(1, 2, 3, 7, 5, 4), pageNumbers("1-3, 7, 5-4", 7))
    }

    @Test fun `pages taken out are gone, with all that led to them`() {
        fun made(words: List<String>) = PDDocument().use { file ->
            val form = PDAcroForm(file).also { file.documentCatalog.acroForm = it; it.defaultResources = PDResources() }
            val outline = PDDocumentOutline().also { file.documentCatalog.documentOutline = it }
            words.forEach { word ->
                val page = PDPage().also(file::addPage)
                PDPageContentStream(file, page, PDPageContentStream.AppendMode.OVERWRITE, false).use { it.beginText(); it.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 12f); it.newLineAtOffset(50f, 500f); it.showText(word); it.endText() }
                outline.addLast(PDOutlineItem().apply { title = "About $word"; destination = PDPageFitDestination().also { it.page = page } })
                val field = PDTextField(form).apply { partialName = "field_$word"; cosObject.setString(COSName.V, "answer $word") }
                field.widgets.single().let { it.rectangle = PDRectangle(50f, 400f, 100f, 20f); it.page = page; page.annotations.add(it) }
                form.fields.add(field)
            }
            // The first page leads to the last.
            file.getPage(0).annotations.add(PDAnnotationLink().apply { rectangle = PDRectangle(1f, 1f, 9f, 9f); destination = PDPageFitDestination().also { it.page = file.getPage(words.size - 1) } })
            file.documentCatalog.cosObject.setItem(COSName.STRUCT_TREE_ROOT, COSDictionary().apply { setString(COSName.ALT, "spoken ${words.last()}"); setItem(COSName.PG, file.getPage(words.size - 1)) })
            ByteArrayOutputStream().also { file.save(it, CompressParameters.NO_COMPRESSION) }.toByteArray()
        }
        /** All text in the file, however it's packed. */
        fun all(bytes: ByteArray) = Loader.loadPDF(bytes).use { file ->
            val streams = file.document.xrefTable.keys.toList().mapNotNull { file.document.getObjectFromPool(it).`object` as? COSStream }.joinToString("\n") { it.createInputStream().readBytes().toString(Charsets.ISO_8859_1) }
            streams + ByteArrayOutputStream().also { file.save(it, CompressParameters.NO_COMPRESSION) }.toByteArray().toString(Charsets.ISO_8859_1)
        }
        files.add(put("a.pdf", made(listOf("open", "secret"))))
        has(all(files.bytes("a.pdf")!!), "(secret)", "answer secret", "spoken secret", "About secret")
        val cut = use("edit_pdf", """{"file_name":"a.pdf","pages":[{"pages":"1"}],"save_as":"cut"}""")
        assertFalse(cut.text, cut.failed)
        has(cut.text, "1 page", "gone from it for good")
        all(cut.files.single().bytes).let { has(it, "(open)", "answer open", "About open"); assertFalse(it, "secret" in it) }
        assertEquals(listOf("field_open"), PdfBox.fields(cut.files.single().bytes).map { it.name })

        files.add(put("b.pdf", made(listOf("plain", "hidden"))))
        val joined = use("edit_pdf", """{"file_name":"a.pdf","pages":[{"pages":"1"},{"file":"b.pdf","pages":"1"}],"save_as":"joined"}""")
        assertFalse(joined.text, joined.failed)
        all(joined.files.single().bytes).let { has(it, "(open)", "(plain)"); assertFalse(it, "secret" in it || "hidden" in it) }
        assertEquals(2, PdfBox.count(joined.files.single().bytes))
        // Within what's kept, links still lead somewhere.
        val both = use("edit_pdf", """{"file_name":"a.pdf","pages":[{"pages":"all"},{"file":"b.pdf","pages":"all"}],"save_as":"both"}""").files.single().bytes
        Loader.loadPDF(both).use { file -> assertEquals(1, file.pages.indexOf(((file.getPage(0).annotations.first { it is PDAnnotationLink } as PDAnnotationLink).destination as PDPageFitDestination).page)) }
    }

    @Test fun `boxes to tick take clear answers only`() {
        assertEquals(listOf("Yes", "Yes", "Off", "Off", null), listOf("yes", "Checked", "no", "", "maybe").map { tickFor(it, listOf("Yes")) })
        assertEquals(listOf("No", "Yes", "Off", null), listOf("no", "YES", "off", "true").map { tickFor(it, listOf("Yes", "No")) })
        has(use("edit_pdf", """{"file_name":"form.pdf","fields":{"agree":"maybe"}}""").text, "yes or no")
        assertEquals("yes", PdfBox.fields(use("edit_pdf", """{"file_name":"form.pdf","fields":{"agree":"ticked"}}""").files.single().bytes).first { it.name == "agree" }.value)
    }

    @Test fun `two files with one name are both joined`() {
        val folder = Files.createTempDirectory("edit").toFile()
        File(folder, "form.pdf").writeBytes(use("edit_pdf", """{"file_name":"form.pdf","pages":[{"pages":"3"}],"save_as":"x"}""").files.single().bytes)
        tools = editTools(PdfBox, files, { put(it.name, it.bytes) }, Spots(listOf(Mount("Work", folder.path, "k", false, LocalFiles(folder), folder)), true))
        val joined = use("edit_pdf", """{"path":"Work/form.pdf","pages":[{"pages":"all"},{"file":"form.pdf","pages":"1"},{"file":"Work/form.pdf","pages":"1"}],"save_as":"y"}""")
        assertFalse(joined.text, joined.failed)
        val text = PdfBox.text(joined.files.single().bytes, 9)
        has(text[0], "page 3"); has(text[1], "Application form"); has(text[2], "page 3")
    }

    // Folders

    @Test fun `a file in a folder is changed where it is, with the old one kept in the chat`() {
        val folder = Files.createTempDirectory("edit").toFile()
        val file = File(folder, "budget.xlsx").apply { writeBytes(files.bytes("budget.xlsx")!!) }
        val old = file.readBytes()
        fun mount(readOnly: Boolean) = Spots(listOf(Mount("Work", folder.path, "k", readOnly, LocalFiles(folder), folder)), true)
        tools = editTools(PdfBox, files, { put(it.name, it.bytes) }, mount(false))
        val tool = tools.first { it.name == "edit_spreadsheet" }
        val call = """{"path":"Work/budget.xlsx","edits":[{"do":"set","sheet":"Budget","cell":"B4","value":7}]}"""
        assertTrue(tool.asks && !tool.known(parse(call) as JsonObject) && tool.known(parse("""{"file_name":"budget.xlsx"}""") as JsonObject))
        assertEquals(folder.path, tool.about(parse(call) as JsonObject))
        val result = use("edit_spreadsheet", call)
        assertFalse(result.text, result.failed)
        assertEquals("budget (before).xlsx", result.kept.single().name)
        assertTrue(files.bytes("budget (before).xlsx")!!.contentEquals(old))
        has(documentText("b", file.readBytes(), null)!!, "B4: 7")
        assertTrue(use("edit_spreadsheet", call).kept.isEmpty())
        // Another name asks for a copy, which changes nothing in the folder.
        val now = file.readBytes()
        val copy = call.dropLast(1) + ""","save_as":"Copy"}"""
        assertTrue(tool.known(parse(copy) as JsonObject))
        assertEquals("Copy.xlsx", use("edit_spreadsheet", copy).files.single().name)
        assertTrue(file.readBytes().contentEquals(now))
        // No room for the old one, no change.
        tools = editTools(PdfBox, files, { throw java.io.IOException("full") }, mount(false))
        val stuck = use("edit_spreadsheet", call)
        assertTrue(stuck.failed && "Nothing was changed" in stuck.text && file.readBytes().contentEquals(now))
        tools = editTools(PdfBox, files, { put(it.name, it.bytes) }, mount(false))
        use("edit_spreadsheet", call)
        // Someone else saves it meanwhile.
        file.writeBytes(old)
        has(use("edit_spreadsheet", call).text, "changed since you opened it")
        tools = editTools(PdfBox, files, { put(it.name, it.bytes) }, mount(true))
        assertTrue(tools.first { it.name == "edit_spreadsheet" }.known(parse(call) as JsonObject))
        assertEquals("budget.xlsx", use("edit_spreadsheet", call).files.single().name)
        assertTrue(file.readBytes().contentEquals(old))
    }

    @Test fun `asking shows each edit on a line of its own`() {
        val shown = toolArguments("""{"path":"a.docx","edits":[{"do":"replace","find":"a\n2. do: \"x\"","with":"b"},{"do":"delete","at":3}]}""").toMap()
        assertEquals("1. do: \"replace\", find: \"a\\n2. do: \\\"x\\\"\", with: \"b\"\n2. do: \"delete\", at: 3", shown["Edits"])
    }

    @Test fun `only there when there's something to change, and clear about old files`() {
        assertTrue(editTools(PdfBox, ChatFiles(emptyList()) { null }, { error("") }, null).isEmpty())
        val one = ChatFiles(listOf(Attachment("1", "a.PPTX", "", 1, AttachmentKind.FILE))) { null }
        assertEquals(listOf("open_document", "look_at_pictures", "edit_document"), editTools(PdfBox, one, { error("") }, null).map { it.name })
        files.add(put("old.doc", byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(), 0, 0, 0, 0, 0)))
        has(use("open_document", """{"file_name":"old.doc"}""").text, "before 2007")
        assertTrue(use("edit_document", """{"file_name":"form.pdf","edits":[{"do":"replace"}]}""").text.contains("Use edit_spreadsheet or edit_pdf"))
    }

    @Test(timeout = 30_000) fun `files made to be hard don't stop it`() {
        fun attempt(name: String, bytes: ByteArray, edit: String) { files.add(put(name, bytes)); use(if (name.endsWith("x") && name.startsWith("s")) "edit_spreadsheet" else "edit_document", """{"file_name":"$name","edits":[$edit]}""") }
        attempt("d1.docx", word("<w:p>".repeat(200_000)), """{"do":"replace","find":"x","with":"y"}""")
        attempt("d2.docx", word("<w:p><w:r><w:t>${"a ".repeat(1_000_000)}</w:t></w:r></w:p>"), """{"do":"replace","find":"a","with":"b","all":true}""")
        attempt("d3.docx", word("<w:p>${"<w:r><w:t>a</w:t></w:r>".repeat(200_000)}</w:p>"), """{"do":"replace","find":"a","with":"b","all":true}""")
        attempt("d4.docx", word("<w:p ${"a=".repeat(1_000_000)}/>"), """{"do":"replace","find":"a","with":"b","all":true}""")
        assertEquals("(".repeat(100_000) + "A2", changeCells("(".repeat(100_000) + "A1") { _, a -> Shift(true, 1, 1, true).moved(a) })
        changeCells("[".repeat(300_000)) { _, a -> a }
        changeCells("'".repeat(300_000)) { _, a -> a }
        changeCells("A:".repeat(300_000)) { _, a -> a }
        Line.differences("a b ".repeat(200_000), "b a ".repeat(200_000))
    }
}
