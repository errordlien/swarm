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
}
