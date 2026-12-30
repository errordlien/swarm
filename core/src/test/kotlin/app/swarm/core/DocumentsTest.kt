package app.swarm.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO

class DocumentsTest {
    private val chart = ByteArrayOutputStream().also { out ->
        ImageIO.write(BufferedImage(640, 400, BufferedImage.TYPE_INT_RGB).apply { createGraphics().run { color = Color.ORANGE; fillRect(60, 60, 300, 280) } }, "png", out)
    }.toByteArray()
    private val files = ChatFiles(listOf(Attachment("1", "chart.png", "image/png", chart.size.toLong(), AttachmentKind.IMAGE))) { chart }

    private fun make(tool: String, arguments: String): ToolResult = runBlocking {
        makeTools(PdfBox, files).first { it.name == tool }.run(parse(arguments) as JsonObject)
    }.also { result ->
        // To look at them: SWARM_KEEP=/some/folder
        System.getenv("SWARM_KEEP")?.let { dir -> result.files.forEach { File(dir, it.name).writeBytes(it.bytes) } }
    }

    private fun text(result: ToolResult): String {
        assertFalse(result.text, result.failed)
        return documentText(result.files.single().name, result.files.single().bytes, PdfBox)!!
    }

    private val report = """
        # Quarterly report & plan <draft>

        Sales rose **12%** in *Brisbane*, see [the ABS](https://www.abs.gov.au/?a=1&b=2) and `code`.

        ## Steps

        1. First
        2. Second
           - Inner

        Then:

        1. Again

        | Item | Cost |
        | --- | --- |
        | Tea & cake | ${'$'}4.50 |
        | A much longer thing that has to wrap because it says a great deal about very little | ${'$'}1,000.00 |

        > Quoted words

        ```python
        print("hi")
        ```

        ![A chart](chart.png)
    """.trimIndent()

    private fun quoted(text: String) = kotlinx.serialization.json.JsonPrimitive(text).toString()

    @Test fun `a Word document reads back as it was written`() {
        val made = make("make_document", """{"file_name":"../Report: Q4.docx","markdown":${quoted(report)}}""")
        assertEquals("Report Q4.docx", made.files.single().name)
        val text = text(made)
        listOf("# Quarterly report & plan <draft>", "Sales rose 12% in Brisbane, see the ABS and code.", "## Steps", "- First", "  - Inner", "| Tea & cake | \$4.50 |", "Quoted words", "print(\"hi\")").forEach { assertTrue("$it in $text", it in text) }
    }

    @Test fun `a PDF has the words, on as many pages as it takes`() {
        val long = report + "\n\n" + (1..120).joinToString("\n\n") { "Paragraph $it, which goes on for a while so that it has to be broken over a couple of lines on the page, as most paragraphs do." }
        val made = make("make_document", """{"file_name":"Report.PDF","markdown":${quoted(long)}}""")
        val text = text(made)
        listOf("[Page 1]\nQuarterly report & plan <draft>", "Sales rose 12% in Brisbane, see the ABS and code.", "Tea & cake", "[Page 4]", "Paragraph 120,").forEach { assertTrue("$it in $text", it in text) }
        assertTrue(SwarmController.imageType(PdfBox.pictures(made.files.single().bytes, 1).single()) == "image/jpeg")
        assertTrue(make("make_document", """{"file_name":"x.pdf","markdown":"Hello 世界"}""").text.contains("世 界"))
    }

    @Test fun `a spreadsheet keeps numbers, dates and formulas`() {
        val made = make("make_spreadsheet", """{"file_name":"Budget","sheets":[{"name":"Costs: 2026","rows":[["When","What","Cost","Paid"],["2026-12-30","Tea",4.5,true],["2026-12-31","=not","${'$'}1,000",false],["","Total","=SUM(C2:C3)",null]],"formats":["date","text","currency"]},{"name":"costs  2026","rows":"[[1,2]]"}]}""")
        val text = text(made)
        listOf("[Sheet: Costs  2026]", "A2: 2026-12-30 | B2: Tea | C2: 4.5 | D2: TRUE", "B3: =not | C3: 1000.0", "(=SUM(C2:C3))", "[Sheet: costs  2026 2]", "A1: 1 | B1: 2").forEach { assertTrue("$it in $text", it in text) }
    }

    @Test fun `a spreadsheet can't reach out`() {
        listOf("=WEBSERVICE(\\\"https://example.org\\\")", "=cmd|'/c calc'!A1", "='\\\\\\\\192.0.2.1\\\\x[a.xlsx]S'!A1", "=1+image (A1)").forEach { formula ->
            val e = assertThrows(formula, ChatException::class.java) { make("make_spreadsheet", """{"file_name":"x","sheets":[{"name":"a","rows":[["h"],["$formula"]]}]}""") }
            assertTrue(e.message!!.contains("A2"))
        }
    }

    @Test fun `slides have their words, table, picture and notes`() {
        val body = "- One\n- Two **bold**\n  - Under two"
        val made = make("make_slides", """{"file_name":"Talk","slides":[{"title":"Hello","body":"A short talk","notes":""},{"title":"Points","body":${quoted(body)},"notes":"Say this\nand that"},{"title":"Both","body":${quoted("- Left\n- Side\n\n![c](chart.png)")}},{"title":"Table","body":${quoted("| A | B |\n|---|---|\n| 1 | 2 |")}}]}""")
        val text = text(made)
        listOf("[Slide 1]\nHello\nA short talk", "Two bold", "Under two", "[Notes]\nSay this\nand that", "[Slide 4]\nTable\nA\nB\n1\n2").forEach { assertTrue("$it in $text", it in text) }
    }

    @Test fun `says when a picture isn't in the chat`() {
        val e = assertThrows(ChatException::class.java) { make("make_document", """{"file_name":"x.docx","markdown":"![x](nope.png)"}""") }
        assertTrue(e.message!!.contains("nope.png"))
    }

    private fun zip(vararg parts: Pair<String, String>) = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip -> parts.forEach { (name, text) -> zip.putNextEntry(ZipEntry(name)); zip.write(text.encodeToByteArray()) } }
    }.toByteArray()

    @Test fun `isn't fooled by a hostile document`() {
        val doc = """<?xml version="1.0"?><!DOCTYPE x [<!ENTITY a SYSTEM "file:///etc/passwd">]><w:document><w:body><w:p a="x>y"><w:r><w:t>one &a; &amp; &#65;</w:t><w:delText>gone</w:delText></w:r></w:p><w:p><w:r><w:t>two"""
        assertEquals("one &a; & A", documentText("a.docx", zip("word/document.xml" to doc), null))
        val bomb = zip("word/document.xml" to "<w:document>" + " ".repeat(100 * 1024 * 1024))
        assertTrue(bomb.size < 1_000_000)
        assertTrue(assertThrows(ChatException::class.java) { documentText("b.docx", bomb, null) }.message!!.contains("too big"))
        assertNull(documentText("c.zip", zip("a.txt" to "x"), null))
        assertThrows(ChatException::class.java) { documentText("d.pdf", "%PDF-1.7 nonsense".encodeToByteArray(), PdfBox) }
    }

    private val rels = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"

    private fun sheet(cells: String, styles: String = "<styleSheet/>", strings: String = "<sst/>", names: Int = 1) = zip(
        "xl/workbook.xml" to "<workbook xmlns:r=\"$rels\"><sheets>" + (1..names).joinToString("") { "<sheet name=\"S$it\" r:id=\"r1\"/>" } + "</sheets></workbook>",
        "xl/_rels/workbook.xml.rels" to "<Relationships><Relationship Id=\"r1\" Target=\"worksheets/a.xml\"/></Relationships>",
        "xl/worksheets/a.xml" to "<worksheet><sheetData><row>$cells</row></sheetData></worksheet>", "xl/styles.xml" to styles, "xl/sharedStrings.xml" to strings,
    )

    @Test(timeout = 20_000) fun `reads files made to take forever in moments`() {
        val long = 3_000_000
        fun read(bytes: ByteArray) = documentText("x", bytes, PdfBox)!!.also { assertTrue(it.length < MAX_DOCUMENT_TEXT + 1000) }
        // A number format that a pattern goes over again and again.
        read(sheet("<c s=\"0\"><v>1</v></c>", styles = "<styleSheet><numFmts><numFmt numFmtId=\"170\" formatCode=\"${"[".repeat(long)}\"/></numFmts><cellXfs>${"<xf numFmtId=\"170\"/>".repeat(100_000)}</cellXfs></styleSheet>"))
        // The same for a tag.
        read(sheet("<c ${"a".repeat(long)} =1><v>1</v></c>"))
        read(sheet("<c ${"a=".repeat(long / 2)}><v>1</v></c>"))
        // A million cells of one long text, and one sheet under a great many names.
        assertTrue(read(sheet("<c t=\"s\"><v>0</v></c>".repeat(500_000), strings = "<sst><si><t>${"x".repeat(1_000_000)}</t></si></sst>")).contains("Cut short"))
        read(sheet("<c><v></v></c>".repeat(200_000), names = 20_000))
        // One text in very many pieces.
        read(sheet("<c t=\"inlineStr\"><is>${"<r><t>ab</t></r>".repeat(400_000)}</is></c>"))
        val deep = zip("word/document.xml" to "<w:document><w:body>${"<w:tbl><w:tr><w:tc>".repeat(50_000)}<w:p><w:r><w:t>x</w:t></w:r></w:p>")
        assertThrows(ChatException::class.java) { read(deep) }
        val slides = zip(
            "ppt/presentation.xml" to "<p:presentation xmlns:r=\"$rels\">${"<p:sldId r:id=\"r1\"/>".repeat(100_000)}</p:presentation>",
            "ppt/_rels/presentation.xml.rels" to "<Relationships><Relationship Id=\"r1\" Target=\"slides/a.xml\"/></Relationships>",
            "ppt/slides/a.xml" to "<p:sld>${"<a:p><a:r><a:t>word</a:t></a:r></a:p>".repeat(20_000)}</p:sld>",
        )
        assertTrue(read(slides).startsWith("[Slide 1]"))
    }

    @Test(timeout = 20_000) fun `won't unpack without end`() {
        val zeros = ByteArray(1 shl 20)
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("media/a.bin"))
            repeat(600) { zip.write(zeros) }
            zip.putNextEntry(ZipEntry("word/document.xml"))
            zip.write("<w:document/>".encodeToByteArray())
        }
        assertNull(documentKind(out.toByteArray()))
    }

    @Test fun `reads cells, dates and plain text`() {
        val words = "<sst><si/><si><t>Due</t></si><si><r><t>Co</t></r><r><t>st</t></r><rPh><t>x</t></rPh></si></sst>"
        val styles = "<styleSheet><numFmts><numFmt numFmtId=\"164\" formatCode=\"d mmm yyyy h:mm\"/><numFmt numFmtId=\"165\" formatCode=\"&quot;days&quot; 0.0\"/></numFmts><cellStyleXfs><xf numFmtId=\"14\"/></cellStyleXfs><cellXfs><xf numFmtId=\"0\"/><xf numFmtId=\"14\"/><xf numFmtId=\"164\"/><xf numFmtId=\"165\"/></cellXfs></styleSheet>"
        val row = "<c r=\"A1\" t=\"s\"><v>1</v></c><c r=\"B1\" t=\"s\"><v>0</v></c><c r=\"C1\" s=\"1\"><v>46023</v></c><c r=\"D1\" s=\"2\"><v>46023.5</v></c><c r=\"E1\" s=\"3\"><v>46023</v></c><c r=\"F1\" t=\"s\"><v>2</v></c><c r=\"G1\"><f>1+1</f><v>2</v></c>"
        assertEquals("[Sheet: S1]\nA1: Due | C1: 2026-01-01 | D1: 2026-01-01 12:00 | E1: 46023 | F1: Cost | G1: 2 (=1+1)", documentText("b.xlsx", sheet(row, styles, words), null))
        assertEquals("Hi", wordsIn("notes", "\uFEFFHi".encodeToByteArray(), null))
        assertEquals("Hi", wordsIn("page.html", "<p>Hi</p>".encodeToByteArray(), null)!!.trim())
        assertNull(wordsIn("a.pdf", byteArrayOf(0x25, 0x50, 0, 1), null))
        assertEquals("not a zip", wordsIn("a.docx", "not a zip".encodeToByteArray(), null))
    }

    /** From the security review of what read these before. */
    @Test(timeout = 20_000) fun `files made to be hard to read don't stop it`() {
        val formats = "<styleSheet><numFmts>${"<numFmt numFmtId=\"164\" formatCode=\"${"[".repeat(240)}\"/>".repeat(80_000)}</numFmts></styleSheet>"
        assertEquals("[Sheet: S1]\n: 1", documentText("a.xlsx", sheet("<c><v>1</v></c>", formats), null))
        val sheets = 2_000
        val repeats = zip(
            "xl/workbook.xml" to "<workbook xmlns:r=\"$rels\"><sheets>" + (1..sheets).joinToString("") { "<sheet name=\"S$it\" r:id=\"r$it\"/>" } + "</sheets></workbook>",
            "xl/_rels/workbook.xml.rels" to "<Relationships>" + (1..sheets).joinToString("") { "<Relationship Id=\"r$it\" Target=\"worksheets/sheet$it.xml\"/>" } + "</Relationships>",
            "xl/sharedStrings.xml" to "<sst><si><t>${"a".repeat(5_000_000)}</t></si></sst>",
            *Array(sheets) { "xl/worksheets/sheet${it + 1}.xml" to "<row><c t=\"s\"><v>0</v></c></row>" },
        )
        assertTrue(documentText("a.xlsx", repeats, null)!!.length < MAX_DOCUMENT_TEXT + 100)
        assertTrue(documentText("a.xlsx", sheet("<c t=\"inlineStr\">${"<t>a</t>".repeat(2_500_000)}</c>"), null)!!.length < MAX_DOCUMENT_TEXT + 100)
        val slides = zip(
            "ppt/presentation.xml" to "<p:presentation xmlns:r=\"$rels\">" + (1..20).joinToString("") { "<p:sldId r:id=\"r$it\"/>" } + "</p:presentation>",
            "ppt/_rels/presentation.xml.rels" to "<Relationships>" + (1..20).joinToString("") { "<Relationship Id=\"r$it\" Target=\"slides/slide$it.xml\"/>" } + "</Relationships>",
            *Array(20) { "ppt/slides/slide${it + 1}.xml" to "<p><t>${"a".repeat(500_000)}</t></p>" },
        )
        assertTrue(documentText("a.pptx", slides, null)!!.length < MAX_DOCUMENT_TEXT + 100)
    }
}
