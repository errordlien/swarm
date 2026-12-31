package app.swarm.core

import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Writes the zip that Word, Excel and PowerPoint files are. */
private class Package {
    private val types = LinkedHashMap<String, String>()
    private val out = ByteArrayOutputStream()
    private val zip = ZipOutputStream(out)

    fun add(name: String, type: String?, content: String) {
        if (type != null) types[name] = type
        add(name, content.encodeToByteArray())
    }

    fun add(name: String, bytes: ByteArray) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(bytes)
        zip.closeEntry()
    }

    /** [links] are id, kind and target. A target with a scheme is out on the web. */
    fun links(of: String, links: List<Triple<String, String, String>>) = add(
        of.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" } + "_rels/${of.substringAfterLast('/')}.rels", null,
        "$HEAD<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" + links.joinToString("") { (id, kind, target) ->
            "<Relationship Id=\"$id\" Type=\"${if (kind == "core") "http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties" else "$REL/$kind"}\" Target=\"${xml(target)}\"${if (':' in target) " TargetMode=\"External\"" else ""}/>"
        } + "</Relationships>",
    )

    fun finish(main: String, title: String): ByteArray {
        add("docProps/core.xml", "application/vnd.openxmlformats-package.core-properties+xml", "$HEAD<cp:coreProperties xmlns:cp=\"http://schemas.openxmlformats.org/package/2006/metadata/core-properties\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><dc:title>${xml(title)}</dc:title><dc:creator>Swarm</dc:creator></cp:coreProperties>")
        links("", listOf(Triple("rId1", "officeDocument", main), Triple("rId2", "core", "docProps/core.xml")))
        add("[Content_Types].xml", null, "$HEAD<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default Extension=\"xml\" ContentType=\"application/xml\"/><Default Extension=\"png\" ContentType=\"image/png\"/><Default Extension=\"jpeg\" ContentType=\"image/jpeg\"/>" +
            types.entries.joinToString("") { (name, type) -> "<Override PartName=\"/$name\" ContentType=\"$type\"/>" } + "</Types>")
        zip.close()
        return out.toByteArray()
    }
}

private const val HEAD = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
private const val REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
private const val DRAWING = "http://schemas.openxmlformats.org/drawingml/2006"
private const val OFFICE = "application/vnd.openxmlformats-officedocument"
/** Office measures in these: 12,700 to a point. */
private const val POINT = 12_700L

private fun extension(bytes: ByteArray) = SwarmController.imageType(bytes)!!.substringAfter('/')

// Word

/** A Word document from Markdown. [picture] finds a picture by its file name. */
internal fun wordFile(blocks: List<Block>, title: String, picture: (String) -> ByteArray?): ByteArray {
    val file = Package()
    val links = mutableListOf(Triple("rId1", "styles", "styles.xml"), Triple("rId2", "numbering", "numbering.xml"), Triple("rId3", "footer", "footer1.xml"))
    val body = StringBuilder()
    var lists = 1
    var counting = false
    var pictures = 0

    fun link(kind: String, target: String): String = links.firstOrNull { it.second == kind && it.third == target }?.first ?: "rId${links.size + 1}".also { links += Triple(it, kind, target) }

    fun runs(text: String, bold: Boolean = false): String = parseInline(text).joinToString("") { span ->
        val look = buildString {
            if (span.link != null) append("<w:rStyle w:val=\"Hyperlink\"/>")
            if (span.code) append("<w:rFonts w:ascii=\"Consolas\" w:hAnsi=\"Consolas\" w:cs=\"Consolas\"/>")
            if (span.bold || bold) append("<w:b/>")
            if (span.italic) append("<w:i/>")
            if (span.strike) append("<w:strike/>")
        }
        val run = "<w:r>${if (look.isEmpty()) "" else "<w:rPr>$look</w:rPr>"}" + span.text.split('\n').joinToString("<w:br/>") { "<w:t xml:space=\"preserve\">${xml(it)}</w:t>" } + "</w:r>"
        if (span.link != null) "<w:hyperlink r:id=\"${link("hyperlink", span.link)}\">$run</w:hyperlink>" else run
    }

    fun paragraph(style: String?, content: String, extra: String = "") {
        body.append("<w:p><w:pPr>${style?.let { "<w:pStyle w:val=\"$it\"/>" }.orEmpty()}$extra</w:pPr>$content</w:p>")
    }

    fun show(name: String) {
        val bytes = picture(name) ?: throw ChatException("There's no picture called \"$name\" in this chat to put in it.")
        val (w, h) = pictureSize(bytes) ?: throw ChatException("\"$name\" can't go in a document. It has to be a PNG or JPEG.")
        val scale = minOf(0.75, 451.0 / w, 560.0 / h)
        val size = "cx=\"${(w * scale * POINT).toLong()}\" cy=\"${(h * scale * POINT).toLong()}\""
        val n = ++pictures
        val part = "media/image$n.${extension(bytes)}"
        file.add("word/$part", bytes)
        paragraph(null, "<w:r><w:drawing><wp:inline distT=\"0\" distB=\"0\" distL=\"0\" distR=\"0\"><wp:extent $size/><wp:docPr id=\"$n\" name=\"Picture $n\" descr=\"${xml(name)}\"/><a:graphic xmlns:a=\"$DRAWING/main\"><a:graphicData uri=\"$DRAWING/picture\"><pic:pic xmlns:pic=\"$DRAWING/picture\"><pic:nvPicPr><pic:cNvPr id=\"$n\" name=\"${xml(name)}\"/><pic:cNvPicPr/></pic:nvPicPr><pic:blipFill><a:blip r:embed=\"${link("image", part)}\"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill><pic:spPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext $size/></a:xfrm><a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></pic:spPr></pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing></w:r>")
    }

    fun put(block: Block, quoted: Boolean) {
        if (block !is Block.Item) counting = false
        val indent = if (quoted) "Quote" else null
        when (block) {
            is Block.Heading -> paragraph("Heading${block.level}", runs(block.text))
            is Block.Paragraph -> pictureIn(block.text)?.let(::show) ?: paragraph(indent, runs(block.text))
            is Block.Item -> {
                val numbered = block.marker[0].isDigit()
                // Every numbered list counts for itself.
                if (numbered && block.depth == 0 && (!counting || block.marker.dropLast(1) == "1")) lists++
                if (block.depth == 0) counting = numbered
                paragraph("ListParagraph", runs(block.text), "<w:numPr><w:ilvl w:val=\"${block.depth.coerceAtMost(8)}\"/><w:numId w:val=\"${if (numbered) maxOf(lists, 2) else 1}\"/></w:numPr>")
            }
            is Block.Code -> paragraph("Code", "<w:r>" + block.code.lines().joinToString("<w:br/>") { "<w:t xml:space=\"preserve\">${xml(it)}</w:t>" } + "</w:r>")
            is Block.Quote -> block.blocks.forEach { put(it, true) }
            is Block.Table -> {
                val columns = block.rows.first().size
                body.append("<w:tbl><w:tblPr><w:tblStyle w:val=\"TableGrid\"/><w:tblW w:w=\"5000\" w:type=\"pct\"/><w:tblCellMar><w:top w:w=\"60\" w:type=\"dxa\"/><w:left w:w=\"100\" w:type=\"dxa\"/><w:bottom w:w=\"60\" w:type=\"dxa\"/><w:right w:w=\"100\" w:type=\"dxa\"/></w:tblCellMar></w:tblPr><w:tblGrid>${"<w:gridCol w:w=\"${9026 / columns}\"/>".repeat(columns)}</w:tblGrid>")
                block.rows.forEachIndexed { i, row ->
                    body.append("<w:tr><w:trPr><w:cantSplit/>${if (i == 0) "<w:tblHeader/>" else ""}</w:trPr>")
                    row.forEach { cell ->
                        val text = runs(cell.replace(Regex("<br\\s*/?>"), "\n"), bold = i == 0)
                        body.append("<w:tc><w:tcPr>${if (i == 0) "<w:shd w:val=\"clear\" w:color=\"auto\" w:fill=\"EEF1F4\"/>" else ""}</w:tcPr><w:p><w:pPr><w:spacing w:after=\"0\"/></w:pPr>$text</w:p></w:tc>")
                    }
                    body.append("</w:tr>")
                }
                body.append("</w:tbl><w:p><w:pPr><w:spacing w:after=\"60\"/></w:pPr></w:p>")
            }
            Block.Rule -> paragraph(null, "", "<w:pBdr><w:bottom w:val=\"single\" w:sz=\"6\" w:space=\"1\" w:color=\"C4CAD0\"/></w:pBdr>")
        }
    }
    blocks.forEach { put(it, false) }

    val w = "xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\" xmlns:r=\"$REL\""
    file.add("word/document.xml", "$OFFICE.wordprocessingml.document.main+xml", "$HEAD<w:document $w xmlns:wp=\"$DRAWING/wordprocessingDrawing\"><w:body>$body<w:sectPr><w:footerReference w:type=\"default\" r:id=\"rId3\"/><w:pgSz w:w=\"11906\" w:h=\"16838\"/><w:pgMar w:top=\"1440\" w:right=\"1440\" w:bottom=\"1440\" w:left=\"1440\" w:header=\"708\" w:footer=\"708\" w:gutter=\"0\"/></w:sectPr></w:body></w:document>")
    file.add("word/footer1.xml", "$OFFICE.wordprocessingml.footer+xml", "$HEAD<w:ftr $w><w:p><w:pPr><w:jc w:val=\"center\"/></w:pPr><w:r><w:fldChar w:fldCharType=\"begin\"/></w:r><w:r><w:instrText xml:space=\"preserve\"> PAGE </w:instrText></w:r><w:r><w:fldChar w:fldCharType=\"separate\"/></w:r><w:r><w:t>1</w:t></w:r><w:r><w:fldChar w:fldCharType=\"end\"/></w:r></w:p></w:ftr>")
    file.add("word/styles.xml", "$OFFICE.wordprocessingml.styles+xml", "$HEAD<w:styles $w><w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:ascii=\"Calibri\" w:hAnsi=\"Calibri\" w:eastAsia=\"Calibri\" w:cs=\"Calibri\"/><w:sz w:val=\"22\"/><w:szCs w:val=\"22\"/><w:lang w:val=\"en-AU\"/></w:rPr></w:rPrDefault><w:pPrDefault><w:pPr><w:spacing w:after=\"140\" w:line=\"276\" w:lineRule=\"auto\"/></w:pPr></w:pPrDefault></w:docDefaults>" +
        "<w:style w:type=\"paragraph\" w:default=\"1\" w:styleId=\"Normal\"><w:name w:val=\"Normal\"/><w:qFormat/></w:style>" +
        listOf(40, 30, 26, 24, 22, 22).mapIndexed { i, size -> "<w:style w:type=\"paragraph\" w:styleId=\"Heading${i + 1}\"><w:name w:val=\"heading ${i + 1}\"/><w:basedOn w:val=\"Normal\"/><w:next w:val=\"Normal\"/><w:qFormat/><w:pPr><w:keepNext/><w:keepLines/><w:spacing w:before=\"${if (i == 0) 0 else 280}\" w:after=\"100\"/><w:outlineLvl w:val=\"$i\"/></w:pPr><w:rPr><w:b/><w:color w:val=\"1F3A5F\"/><w:sz w:val=\"$size\"/><w:szCs w:val=\"$size\"/></w:rPr></w:style>" }.joinToString("") +
        "<w:style w:type=\"paragraph\" w:styleId=\"ListParagraph\"><w:name w:val=\"List Paragraph\"/><w:basedOn w:val=\"Normal\"/><w:qFormat/><w:pPr><w:spacing w:after=\"60\"/></w:pPr></w:style>" +
        "<w:style w:type=\"paragraph\" w:styleId=\"Quote\"><w:name w:val=\"Quote\"/><w:basedOn w:val=\"Normal\"/><w:qFormat/><w:pPr><w:pBdr><w:left w:val=\"single\" w:sz=\"18\" w:space=\"10\" w:color=\"C4CAD0\"/></w:pBdr><w:ind w:left=\"360\"/></w:pPr><w:rPr><w:color w:val=\"4A5159\"/></w:rPr></w:style>" +
        "<w:style w:type=\"paragraph\" w:customStyle=\"1\" w:styleId=\"Code\"><w:name w:val=\"Code\"/><w:basedOn w:val=\"Normal\"/><w:pPr><w:shd w:val=\"clear\" w:color=\"auto\" w:fill=\"F1F3F5\"/><w:spacing w:line=\"240\" w:lineRule=\"auto\"/></w:pPr><w:rPr><w:rFonts w:ascii=\"Consolas\" w:hAnsi=\"Consolas\" w:cs=\"Consolas\"/><w:sz w:val=\"18\"/></w:rPr></w:style>" +
        "<w:style w:type=\"character\" w:styleId=\"Hyperlink\"><w:name w:val=\"Hyperlink\"/><w:rPr><w:color w:val=\"0563C1\"/><w:u w:val=\"single\"/></w:rPr></w:style>" +
        "<w:style w:type=\"table\" w:default=\"1\" w:styleId=\"TableNormal\"><w:name w:val=\"Normal Table\"/></w:style>" +
        "<w:style w:type=\"table\" w:styleId=\"TableGrid\"><w:name w:val=\"Table Grid\"/><w:basedOn w:val=\"TableNormal\"/><w:tblPr><w:tblBorders>${listOf("top", "left", "bottom", "right", "insideH", "insideV").joinToString("") { "<w:$it w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"C4CAD0\"/>" }}</w:tblBorders></w:tblPr></w:style></w:styles>")
    fun levels(format: (Int) -> String) = (0..8).joinToString("") { "<w:lvl w:ilvl=\"$it\"><w:start w:val=\"1\"/>${format(it)}<w:lvlJc w:val=\"left\"/><w:pPr><w:ind w:left=\"${(it + 1) * 420}\" w:hanging=\"360\"/></w:pPr></w:lvl>" }
    file.add("word/numbering.xml", "$OFFICE.wordprocessingml.numbering+xml", "$HEAD<w:numbering $w>" +
        "<w:abstractNum w:abstractNumId=\"0\"><w:multiLevelType w:val=\"hybridMultilevel\"/>${levels { "<w:numFmt w:val=\"bullet\"/><w:lvlText w:val=\"${if (it % 2 == 0) "•" else "–"}\"/>" }}</w:abstractNum>" +
        "<w:abstractNum w:abstractNumId=\"1\"><w:multiLevelType w:val=\"hybridMultilevel\"/>${levels { "<w:numFmt w:val=\"${listOf("decimal", "lowerLetter", "lowerRoman")[it % 3]}\"/><w:lvlText w:val=\"%${it + 1}.\"/>" }}</w:abstractNum>" +
        "<w:num w:numId=\"1\"><w:abstractNumId w:val=\"0\"/></w:num>" + (2..maxOf(lists, 2)).joinToString("") { "<w:num w:numId=\"$it\"><w:abstractNumId w:val=\"1\"/>${(0..8).joinToString("") { level -> "<w:lvlOverride w:ilvl=\"$level\"><w:startOverride w:val=\"1\"/></w:lvlOverride>" }}</w:num>" } + "</w:numbering>")
    file.links("word/document.xml", links)
    return file.finish("word/document.xml", title)
}

// Excel

/** One sheet. A cell is text, a number, "=a formula", "TRUE" or a date like 2026-12-30. */
internal class Sheet(val name: String, val rows: List<List<Any?>>, val formats: List<String>, val header: Boolean)

/** Formulas that reach outside the workbook. A page or file the model read could be what's behind one. */
internal val REACHING = Regex("\\b(WEBSERVICE|IMAGE|RTD|CALL|EXEC|REGISTER(\\.ID)?|HYPERLINK|IMPORT[A-Z]*|STOCKHISTORY|SQL\\.REQUEST)\\s*\\(|\\||://|\\\\\\\\", RegexOption.IGNORE_CASE)

/** Ways to show a number, by names a model can use. */
internal val NUMBER_LOOKS = listOf("" to "General", "date" to "yyyy\\-mm\\-dd", "time" to "yyyy\\-mm\\-dd hh:mm", "currency" to "\"$\"#,##0.00", "percent" to "0.0%", "number" to "#,##0.00", "whole" to "#,##0", "text" to "@")

internal fun column(index: Int): String = (if (index >= 26) column(index / 26 - 1) else "") + ('A' + index % 26)

internal fun sheetFile(sheets: List<Sheet>, title: String): ByteArray {
    val file = Package()
    val formats = NUMBER_LOOKS
    fun style(format: String, header: Boolean) = formats.indexOfFirst { it.first == format }.coerceAtLeast(0) + if (header) formats.size else 0
    val used = HashSet<String>()
    val names = sheets.mapIndexed { i, sheet ->
        sheetName(sheet.name, "Sheet ${i + 1}", used)
    }
    sheets.forEachIndexed { n, sheet ->
        val columns = sheet.rows.maxOfOrNull { it.size } ?: 0
        if (columns > 1000 || sheet.rows.size > 100_000) throw ChatException("\"${names[n]}\" is too big. Keep it under 1000 columns and 100,000 rows.")
        val body = StringBuilder()
        sheet.rows.forEachIndexed { r, row ->
            body.append("<row r=\"${r + 1}\">")
            row.forEachIndexed { c, value ->
                val header = r == 0 && sheet.header
                val format = if (header) "" else sheet.formats.getOrNull(c)?.lowercase().orEmpty()
                val at = "r=\"${column(c)}${r + 1}\""
                val text = value?.toString().orEmpty()
                val day = if (value is String && format != "text" && text.length in 10..19) serial(text) else null
                val number = (value as? Number)?.toDouble() ?: text.takeIf { format in setOf("currency", "percent", "number", "whole") }?.replace(Regex("[$,\\s]"), "")?.let { t -> if (t.endsWith("%")) t.dropLast(1).toDoubleOrNull()?.div(100) else t.toDoubleOrNull() }
                when {
                    text.isEmpty() -> body.append("<c $at s=\"${style(format, header)}\"/>")
                    value is Boolean -> body.append("<c $at t=\"b\" s=\"${style(format, header)}\"><v>${if (value) 1 else 0}</v></c>")
                    number != null && !number.isNaN() && !number.isInfinite() -> body.append("<c $at s=\"${style(format, header)}\"><v>${if (value is Number) text else number}</v></c>")
                    day != null -> body.append("<c $at s=\"${style(format.ifEmpty { if (day % 1.0 == 0.0) "date" else "time" }, header)}\"><v>$day</v></c>")
                    text.startsWith("=") && text.length > 1 && format != "text" -> {
                        if (REACHING.containsMatchIn(text)) throw ChatException("The formula in ${column(c)}${r + 1} of \"${names[n]}\" reaches outside the workbook, which Swarm doesn't put in files. Use the values themselves.")
                        body.append("<c $at s=\"${style(format, header)}\"><f>${xml(text.drop(1))}</f></c>")
                    }
                    else -> body.append("<c $at t=\"inlineStr\" s=\"${style(format, header)}\"><is><t xml:space=\"preserve\">${xml(text.take(32_767))}</t></is></c>")
                }
            }
            body.append("</row>")
        }
        val widths = (0 until columns).joinToString("") { c ->
            val longest = sheet.rows.take(500).maxOf { row -> row.getOrNull(c)?.toString()?.let { if (it.startsWith("=")) 10 else it.length } ?: 0 }
            "<col min=\"${c + 1}\" max=\"${c + 1}\" width=\"${(longest + 3).coerceIn(9, 60)}\" customWidth=\"1\"/>"
        }
        val whole = "A1:${column(maxOf(0, columns - 1))}${maxOf(1, sheet.rows.size)}"
        file.add("xl/worksheets/sheet${n + 1}.xml", "$OFFICE.spreadsheetml.worksheet+xml", "$HEAD<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetViews><sheetView workbookViewId=\"0\"${if (n == 0) " tabSelected=\"1\"" else ""}>${if (sheet.header) "<pane ySplit=\"1\" topLeftCell=\"A2\" activePane=\"bottomLeft\" state=\"frozen\"/>" else ""}</sheetView></sheetViews>" +
            (if (widths.isEmpty()) "" else "<cols>$widths</cols>") + "<sheetData>$body</sheetData>${if (sheet.header && sheet.rows.size > 1) "<autoFilter ref=\"$whole\"/>" else ""}</worksheet>")
    }
    val main = "xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\""
    file.add("xl/workbook.xml", "$OFFICE.spreadsheetml.sheet.main+xml", "$HEAD<workbook $main xmlns:r=\"$REL\"><sheets>" + names.mapIndexed { i, name -> "<sheet name=\"${xml(name)}\" sheetId=\"${i + 1}\" r:id=\"rId${i + 1}\"/>" }.joinToString("") + "</sheets><calcPr calcId=\"191029\" fullCalcOnLoad=\"1\"/></workbook>")
    file.add("xl/styles.xml", "$OFFICE.spreadsheetml.styles+xml", "$HEAD<styleSheet $main><numFmts count=\"${formats.size - 1}\">" + formats.drop(1).mapIndexed { i, (_, code) -> "<numFmt numFmtId=\"${164 + i}\" formatCode=\"${xml(code)}\"/>" }.joinToString("") +
        "</numFmts><fonts count=\"2\"><font><sz val=\"11\"/><name val=\"Calibri\"/></font><font><b/><sz val=\"11\"/><color rgb=\"FFFFFFFF\"/><name val=\"Calibri\"/></font></fonts><fills count=\"3\"><fill><patternFill patternType=\"none\"/></fill><fill><patternFill patternType=\"gray125\"/></fill><fill><patternFill patternType=\"solid\"><fgColor rgb=\"FF1F3A5F\"/></patternFill></fill></fills><borders count=\"1\"><border/></borders><cellStyleXfs count=\"1\"><xf/></cellStyleXfs><cellXfs count=\"${formats.size * 2}\">" +
        listOf(false, true).joinToString("") { header -> formats.indices.joinToString("") { i -> "<xf numFmtId=\"${if (i == 0) 0 else 163 + i}\" fontId=\"${if (header) 1 else 0}\" fillId=\"${if (header) 2 else 0}\" borderId=\"0\" xfId=\"0\" applyNumberFormat=\"1\"${if (header) " applyFont=\"1\" applyFill=\"1\"" else ""}/>" } } + "</cellXfs><cellStyles count=\"1\"><cellStyle name=\"Normal\" xfId=\"0\" builtinId=\"0\"/></cellStyles></styleSheet>")
    file.links("xl/workbook.xml", sheets.indices.map { Triple("rId${it + 1}", "worksheet", "worksheets/sheet${it + 1}.xml") } + Triple("rId${sheets.size + 1}", "styles", "styles.xml"))
    return file.finish("xl/workbook.xml", title)
}

/** A name Excel allows, that isn't one of those [used] in small letters. Adds it to them. */
internal fun sheetName(wanted: String, otherwise: String, used: MutableSet<String>): String {
    val base = wanted.replace(Regex("[\\\\/?*\\[\\]:]"), " ").trim().trim('\'').take(31).ifEmpty { otherwise }
    return generateSequence(1) { it + 1 }.map { if (it == 1) base else "${base.take(27)} $it" }.first { used.add(it.lowercase()) }
}

/** Excel's number for a date like 2026-12-30 or 2026-12-30 14:05, or null if that isn't one. */
internal fun serial(text: String): Double? = runCatching {
    val start = LocalDate.of(1899, 12, 30)
    if (text.length == 10) ChronoUnit.DAYS.between(start, LocalDate.parse(text)).toDouble()
    else ChronoUnit.SECONDS.between(start.atStartOfDay(), LocalDateTime.parse(text.replace(' ', 'T'))) / 86_400.0
}.getOrNull()?.takeIf { it > 60 }

// PowerPoint

/** One slide. [body] is Markdown: bullets, a table, or a picture beside the text. */
internal class Slide(val title: String, val body: String, val notes: String)

/** Widescreen, 13.33 by 7.5 inches, in points. */
private const val SLIDE_W = 960
private const val SLIDE_H = 540

internal fun slidesFile(slides: List<Slide>, title: String, accent: String, picture: (String) -> ByteArray?): ByteArray {
    val file = Package()
    val spaces = "xmlns:a=\"$DRAWING/main\" xmlns:r=\"$REL\" xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\""
    fun pt(points: Number) = (points.toDouble() * POINT).toLong()
    fun place(x: Number, y: Number, w: Number, h: Number, tag: String = "a") = "<$tag:xfrm><a:off x=\"${pt(x)}\" y=\"${pt(y)}\"/><a:ext cx=\"${pt(w)}\" cy=\"${pt(h)}\"/></$tag:xfrm>"
    fun fill(colour: String) = "<a:solidFill><a:schemeClr val=\"$colour\"/></a:solidFill>"
    val tree = "<p:nvGrpSpPr><p:cNvPr id=\"1\" name=\"\"/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/>"
    fun holder(id: Int, name: String, type: String, xywh: List<Int>?, text: String, look: String = "<a:bodyPr/>") =
        "<p:sp><p:nvSpPr><p:cNvPr id=\"$id\" name=\"$name\"/><p:cNvSpPr><a:spLocks noGrp=\"1\"/></p:cNvSpPr><p:nvPr><p:ph $type/></p:nvPr></p:nvSpPr><p:spPr>${xywh?.let { (x, y, w, h) -> place(x, y, w, h) }.orEmpty()}</p:spPr><p:txBody>$look<a:lstStyle/>$text</p:txBody></p:sp>"
    fun bar(id: Int, x: Int, y: Int, w: Int, h: Int) = "<p:sp><p:nvSpPr><p:cNvPr id=\"$id\" name=\"Accent\"/><p:cNvSpPr/><p:nvPr userDrawn=\"1\"/></p:nvSpPr><p:spPr>${place(x, y, w, h)}<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom>${fill("accent1")}<a:ln><a:noFill/></a:ln></p:spPr></p:sp>"

    val titleAt = listOf(56, 34, SLIDE_W - 112, 64)
    val bodyAt = listOf(56, 116, SLIDE_W - 112, SLIDE_H - 164)

    fun size(points: Double) = "sz=\"${(points * 100).toInt()}\""
    fun runs(text: String, look: String, bold: Boolean = false, colour: String = ""): String = parseInline(text.replace('\n', ' ')).joinToString("") {
        "<a:r><a:rPr lang=\"en-AU\" $look${if (it.bold || bold) " b=\"1\"" else ""}${if (it.italic) " i=\"1\"" else ""}${if (it.strike) " strike=\"sngStrike\"" else ""}>$colour${if (it.code) "<a:latin typeface=\"Consolas\"/>" else ""}</a:rPr><a:t>${xml(it.text)}</a:t></a:r>"
    }

    slides.forEachIndexed { n, slide ->
        val links = mutableListOf<Triple<String, String, String>>()
        val blocks = parseMarkdown(slide.body)
        val shown = blocks.firstNotNullOfOrNull { (it as? Block.Paragraph)?.let { p -> pictureIn(p.text) } }
        val table = blocks.firstNotNullOfOrNull { it as? Block.Table }
        val said = blocks.filter { it !is Block.Table && !(it is Block.Paragraph && pictureIn(it.text) != null) }
        // The first slide, and any that only has a line or two of plain text, stands as a title.
        val opening = n == 0 && shown == null && table == null && said.all { it is Block.Paragraph } && slide.body.length < 200
        val shapes = StringBuilder()
        if (opening) {
            shapes.append(holder(2, "Title", "type=\"ctrTitle\"", null, "<a:p>${runs(slide.title, "")}</a:p>"))
            if (said.isNotEmpty()) shapes.append(holder(3, "Subtitle", "type=\"subTitle\" idx=\"1\"", null, said.joinToString("") { "<a:p>${runs((it as Block.Paragraph).text, "")}</a:p>" }))
            links += Triple("rId1", "slideLayout", "../slideLayouts/slideLayout1.xml")
        } else {
            links += Triple("rId1", "slideLayout", "../slideLayouts/slideLayout2.xml")
            shapes.append(holder(2, "Title", "type=\"title\"", null, "<a:p>${runs(slide.title, "")}</a:p>"))
            val (left, top, width, height) = bodyAt
            val beside = shown != null && said.isNotEmpty()
            val textWidth = if (beside) width * 52 / 100 else width
            // What the text gets, with a table under it.
            val rows = table?.rows.orEmpty()
            val textHeight = if (table == null) height else if (said.isEmpty()) 0 else height * 38 / 100
            if (said.isNotEmpty()) {
                val lines = said.flatMap { block -> if (block is Block.Quote) block.blocks else listOf(block) }.flatMap { block ->
                    when (block) {
                        is Block.Item -> listOf(Triple(block.text, block.depth.coerceAtMost(4), if (block.marker[0].isDigit()) 2 else 1))
                        is Block.Paragraph -> listOf(Triple(block.text, 0, 0))
                        is Block.Heading -> listOf(Triple("**${block.text.replace("**", "")}**", 0, 0))
                        is Block.Code -> block.code.lines().map { Triple("`${it.replace("`", "'")}`", 0, 0) }
                        else -> emptyList()
                    }
                }
                // PowerPoint only shrinks text once someone edits it, so find a size that fits now.
                val points = generateSequence(22.0) { it - 1 }.first { size -> size <= 11 || lines.sumOf { (text, depth, _) -> kotlin.math.ceil(maxOf(1, text.length) * size * 0.5 / (textWidth - 24 - depth * 22)) * size * 1.2 + size * 0.45 } <= textHeight }
                shapes.append(holder(3, "Content", "idx=\"1\"", listOf(left, top, textWidth, textHeight), lines.joinToString("") { (text, depth, mark) ->
                    val indent = if (mark == 0) "marL=\"0\" indent=\"0\"" else "marL=\"${pt(20 + depth * 22)}\" indent=\"-${pt(20)}\""
                    "<a:p><a:pPr $indent lvl=\"$depth\"><a:spcBef><a:spcPts val=\"${(points * 45).toInt()}\"/></a:spcBef>${when (mark) { 0 -> "<a:buNone/>"; 1 -> "<a:buFont typeface=\"Arial\"/><a:buChar char=\"${if (depth % 2 == 0) "•" else "–"}\"/>"; else -> "<a:buFont typeface=\"+mj-lt\"/><a:buAutoNum type=\"arabicPeriod\"/>" }}</a:pPr>${runs(text, size(maxOf(10.0, points - depth * 2)))}</a:p>"
                }, "<a:bodyPr><a:normAutofit/></a:bodyPr>"))
            }
            if (table != null) {
                val y = top + textHeight + if (textHeight > 0) 10 else 0
                val each = ((top + height - y) / rows.size).coerceIn(14, 34)
                val points = (each * 0.45).coerceIn(8.0, 15.0)
                val columns = rows.first().size
                val tableWidth = if (beside) textWidth else width
                shapes.append("<p:graphicFrame><p:nvGraphicFramePr><p:cNvPr id=\"4\" name=\"Table\"/><p:cNvGraphicFramePr><a:graphicFrameLocks noGrp=\"1\"/></p:cNvGraphicFramePr><p:nvPr/></p:nvGraphicFramePr>${place(left, y, tableWidth, each * rows.size, "p")}<a:graphic><a:graphicData uri=\"$DRAWING/table\"><a:tbl><a:tblPr firstRow=\"1\"/><a:tblGrid>${"<a:gridCol w=\"${pt(tableWidth) / columns}\"/>".repeat(columns)}</a:tblGrid>" +
                    rows.mapIndexed { i, row -> "<a:tr h=\"${pt(each)}\">" + row.joinToString("") { "<a:tc><a:txBody><a:bodyPr/><a:p>${runs(it, size(points), bold = i == 0, colour = fill(if (i == 0) "bg1" else "tx1"))}</a:p></a:txBody><a:tcPr anchor=\"ctr\"><a:lnB w=\"6350\"><a:solidFill><a:srgbClr val=\"C4CAD0\"/></a:solidFill></a:lnB>${if (i == 0) fill("accent1") else "<a:noFill/>"}</a:tcPr></a:tc>" } + "</a:tr>" }.joinToString("") +
                    "</a:tbl></a:graphicData></a:graphic></p:graphicFrame>")
            }
            if (shown != null) {
                val bytes = picture(shown) ?: throw ChatException("There's no picture called \"$shown\" in this chat to put on slide ${n + 1}.")
                val (w, h) = pictureSize(bytes) ?: throw ChatException("\"$shown\" can't go on a slide. It has to be a PNG or JPEG.")
                val part = "media/image${n + 1}.${extension(bytes)}"
                file.add("ppt/$part", bytes)
                links += Triple("rId2", "image", "../$part")
                val x = if (beside) left + textWidth + 24 else left
                val room = left + width - x
                val scale = minOf(room.toDouble() / w, height.toDouble() / h)
                shapes.append("<p:pic><p:nvPicPr><p:cNvPr id=\"5\" name=\"Picture\" descr=\"${xml(shown)}\"/><p:cNvPicPr><a:picLocks noChangeAspect=\"1\"/></p:cNvPicPr><p:nvPr/></p:nvPicPr><p:blipFill><a:blip r:embed=\"rId2\"/><a:stretch><a:fillRect/></a:stretch></p:blipFill><p:spPr>${place(x + (room - w * scale) / 2, top + (height - h * scale) / 2, w * scale, h * scale)}<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></p:spPr></p:pic>")
            }
        }
        if (slide.notes.isNotBlank()) {
            links += Triple("rId3", "notesSlide", "../notesSlides/notesSlide${n + 1}.xml")
            file.add("ppt/notesSlides/notesSlide${n + 1}.xml", "$OFFICE.presentationml.notesSlide+xml", "$HEAD<p:notes $spaces><p:cSld><p:spTree>$tree" + holder(2, "Notes", "type=\"body\" idx=\"1\"", null, slide.notes.lines().joinToString("") { "<a:p><a:r><a:rPr lang=\"en-AU\"/><a:t>${xml(it)}</a:t></a:r></a:p>" }) + "</p:spTree></p:cSld></p:notes>")
            file.links("ppt/notesSlides/notesSlide${n + 1}.xml", listOf(Triple("rId1", "notesMaster", "../notesMasters/notesMaster1.xml"), Triple("rId2", "slide", "../slides/slide${n + 1}.xml")))
        }
        file.add("ppt/slides/slide${n + 1}.xml", "$OFFICE.presentationml.slide+xml", "$HEAD<p:sld $spaces><p:cSld><p:spTree>$tree$shapes</p:spTree></p:cSld></p:sld>")
        file.links("ppt/slides/slide${n + 1}.xml", links)
    }

    val map = "bg1=\"lt1\" tx1=\"dk1\" bg2=\"lt2\" tx2=\"dk2\" ${(1..6).joinToString(" ") { "accent$it=\"accent$it\"" }} hlink=\"hlink\" folHlink=\"folHlink\""
    val blank = "<a:p><a:endParaRPr lang=\"en-AU\"/></a:p>"
    fun back(colour: String) = "<p:bg><p:bgPr>${fill(colour)}<a:effectLst/></p:bgPr></p:bg>"
    fun look(size: Int, colour: String, bold: Boolean = false) = "<a:lvl1pPr algn=\"l\"><a:buNone/><a:defRPr sz=\"$size\"${if (bold) " b=\"1\"" else ""}>${fill(colour)}</a:defRPr></a:lvl1pPr>"
    fun styled(shape: String, style: String) = shape.replace("<a:lstStyle/>", "<a:lstStyle>$style</a:lstStyle>")
    file.add("ppt/slideLayouts/slideLayout1.xml", "$OFFICE.presentationml.slideLayout+xml", "$HEAD<p:sldLayout $spaces type=\"title\"><p:cSld name=\"Title\">${back("tx2")}<p:spTree>$tree${bar(9, 56, 292, 72, 5)}" +
        styled(holder(2, "Title", "type=\"ctrTitle\"", listOf(56, 130, SLIDE_W - 112, 148), blank, "<a:bodyPr anchor=\"b\"><a:normAutofit/></a:bodyPr>"), look(4400, "bg1", true)) +
        styled(holder(3, "Subtitle", "type=\"subTitle\" idx=\"1\"", listOf(56, 312, SLIDE_W - 112, 110), blank), look(2000, "bg2")) + "</p:spTree></p:cSld></p:sldLayout>")
    file.add("ppt/slideLayouts/slideLayout2.xml", "$OFFICE.presentationml.slideLayout+xml", "$HEAD<p:sldLayout $spaces type=\"obj\"><p:cSld name=\"Title and content\"><p:spTree>$tree${holder(2, "Title", "type=\"title\"", null, blank)}${holder(3, "Content", "idx=\"1\"", null, blank)}</p:spTree></p:cSld></p:sldLayout>")
    listOf(1, 2).forEach { file.links("ppt/slideLayouts/slideLayout$it.xml", listOf(Triple("rId1", "slideMaster", "../slideMasters/slideMaster1.xml"))) }
    val number = "<p:sp><p:nvSpPr><p:cNvPr id=\"4\" name=\"Number\"/><p:cNvSpPr txBox=\"1\"/><p:nvPr userDrawn=\"1\"/></p:nvSpPr><p:spPr>${place(SLIDE_W - 116, SLIDE_H - 36, 60, 22)}<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></p:spPr><p:txBody><a:bodyPr/><a:p><a:pPr algn=\"r\"/><a:fld id=\"{B6F15528-21DE-4FAA-801E-634DDDAF4B2B}\" type=\"slidenum\"><a:rPr lang=\"en-AU\" sz=\"1000\"/><a:t>1</a:t></a:fld></a:p></p:txBody></p:sp>"
    file.add("ppt/slideMasters/slideMaster1.xml", "$OFFICE.presentationml.slideMaster+xml", "$HEAD<p:sldMaster $spaces><p:cSld>${back("bg1")}<p:spTree>$tree${bar(5, 0, 0, 12, SLIDE_H)}${holder(2, "Title", "type=\"title\"", titleAt, blank, "<a:bodyPr anchor=\"ctr\"><a:normAutofit/></a:bodyPr>")}${holder(3, "Content", "type=\"body\" idx=\"1\"", bodyAt, blank, "<a:bodyPr><a:normAutofit/></a:bodyPr>")}$number</p:spTree></p:cSld><p:clrMap $map/><p:sldLayoutIdLst><p:sldLayoutId id=\"2147483649\" r:id=\"rId1\"/><p:sldLayoutId id=\"2147483650\" r:id=\"rId2\"/></p:sldLayoutIdLst>" +
        "<p:txStyles><p:titleStyle><a:lvl1pPr algn=\"l\"><a:defRPr sz=\"3000\" b=\"1\">${fill("tx2")}<a:latin typeface=\"+mj-lt\"/></a:defRPr></a:lvl1pPr></p:titleStyle><p:bodyStyle>${(1..5).joinToString("") { "<a:lvl${it}pPr><a:defRPr sz=\"2000\">${fill("tx1")}<a:latin typeface=\"+mn-lt\"/></a:defRPr></a:lvl${it}pPr>" }}</p:bodyStyle><p:otherStyle/></p:txStyles></p:sldMaster>")
    file.links("ppt/slideMasters/slideMaster1.xml", listOf(Triple("rId1", "slideLayout", "../slideLayouts/slideLayout1.xml"), Triple("rId2", "slideLayout", "../slideLayouts/slideLayout2.xml"), Triple("rId3", "theme", "../theme/theme1.xml")))
    val colours = listOf("dk1" to "1F2328", "lt1" to "FFFFFF", "dk2" to "16263C", "lt2" to "E6EAEE", "accent1" to accent, "accent2" to "2E86AB", "accent3" to "4C9F70", "accent4" to "E07A5F", "accent5" to "7D5BA6", "accent6" to "5C6770", "hlink" to "0563C1", "folHlink" to "7D5BA6")
    val solid = "<a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill>"
    val theme = "$HEAD<a:theme xmlns:a=\"$DRAWING/main\" name=\"Swarm\"><a:themeElements><a:clrScheme name=\"Swarm\">${colours.joinToString("") { (name, value) -> "<a:$name><a:srgbClr val=\"$value\"/></a:$name>" }}</a:clrScheme><a:fontScheme name=\"Swarm\">${listOf("major", "minor").joinToString("") { "<a:${it}Font><a:latin typeface=\"Calibri\"/><a:ea typeface=\"\"/><a:cs typeface=\"\"/></a:${it}Font>" }}</a:fontScheme><a:fmtScheme name=\"Swarm\"><a:fillStyleLst>${solid.repeat(3)}</a:fillStyleLst><a:lnStyleLst>${"<a:ln w=\"6350\">$solid</a:ln>".repeat(3)}</a:lnStyleLst><a:effectStyleLst>${"<a:effectStyle><a:effectLst/></a:effectStyle>".repeat(3)}</a:effectStyleLst><a:bgFillStyleLst>${solid.repeat(3)}</a:bgFillStyleLst></a:fmtScheme></a:themeElements></a:theme>"
    file.add("ppt/theme/theme1.xml", "$OFFICE.theme+xml", theme)
    val links = mutableListOf(Triple("rId1", "slideMaster", "slideMasters/slideMaster1.xml"))
    slides.indices.forEach { links += Triple("rId${it + 10}", "slide", "slides/slide${it + 1}.xml") }
    val noted = slides.any { it.notes.isNotBlank() }
    if (noted) {
        file.add("ppt/theme/theme2.xml", "$OFFICE.theme+xml", theme)
        file.add("ppt/notesMasters/notesMaster1.xml", "$OFFICE.presentationml.notesMaster+xml", "$HEAD<p:notesMaster $spaces><p:cSld>${back("bg1")}<p:spTree>$tree<p:sp><p:nvSpPr><p:cNvPr id=\"3\" name=\"Slide\"/><p:cNvSpPr><a:spLocks noGrp=\"1\" noRot=\"1\" noChangeAspect=\"1\"/></p:cNvSpPr><p:nvPr><p:ph type=\"sldImg\"/></p:nvPr></p:nvSpPr><p:spPr>${place(54, 54, 432, 243)}<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></p:spPr></p:sp>${holder(2, "Notes", "type=\"body\" idx=\"1\"", listOf(54, 320, 432, 350), blank)}</p:spTree></p:cSld><p:clrMap $map/></p:notesMaster>")
        file.links("ppt/notesMasters/notesMaster1.xml", listOf(Triple("rId1", "theme", "../theme/theme2.xml")))
        links += Triple("rId2", "notesMaster", "notesMasters/notesMaster1.xml")
    }
    file.add("ppt/presentation.xml", "$OFFICE.presentationml.presentation.main+xml", "$HEAD<p:presentation $spaces><p:sldMasterIdLst><p:sldMasterId id=\"2147483648\" r:id=\"rId1\"/></p:sldMasterIdLst>${if (noted) "<p:notesMasterIdLst><p:notesMasterId r:id=\"rId2\"/></p:notesMasterIdLst>" else ""}<p:sldIdLst>${slides.indices.joinToString("") { "<p:sldId id=\"${256 + it}\" r:id=\"rId${it + 10}\"/>" }}</p:sldIdLst><p:sldSz cx=\"${pt(SLIDE_W)}\" cy=\"${pt(SLIDE_H)}\"/><p:notesSz cx=\"${pt(540)}\" cy=\"${pt(720)}\"/></p:presentation>")
    file.links("ppt/presentation.xml", links)
    return file.finish("ppt/presentation.xml", title)
}
