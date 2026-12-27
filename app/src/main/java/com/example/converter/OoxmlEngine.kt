package com.example.converter

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.StringReader
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

sealed class DocxBlock {
    data class Paragraph(
        val text: String,
        val headingLevel: Int = 0,
        val isBold: Boolean = false
    ) : DocxBlock()

    data class Table(val rows: List<List<String>>) : DocxBlock()
}

data class SpreadsheetSheet(
    val name: String,
    val rows: List<List<String>>
)

data class SlideContent(
    val number: Int,
    val title: String,
    val lines: List<String>
)

/**
 * Pure Kotlin OOXML (DOCX / XLSX / PPTX) parser & generator using ZipInputStream/ZipOutputStream
 * and Android XmlPullParser. Protects against oversized zip entries.
 */
object OoxmlEngine {

    private const val MAX_ENTRY_BYTES = 32 * 1024 * 1024 // 32 MB per XML entry guard
    private const val MAX_TOTAL_BYTES = 96 * 1024 * 1024 // 96 MB total extracted XML guard

    private fun readZipEntries(
        input: InputStream,
        predicate: (String) -> Boolean
    ): Map<String, ByteArray> {
        val entries = linkedMapOf<String, ByteArray>()
        var totalBytes = 0L
        ZipInputStream(input).use { zip ->
            var entry: ZipEntry? = zip.nextEntry
            while (entry != null) {
                val name = entry.name.replace('\\', '/').trimStart('/')
                if (!entry.isDirectory && predicate(name)) {
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    var entryBytes = 0L
                    var read = zip.read(buffer)
                    while (read > 0) {
                        entryBytes += read
                        totalBytes += read
                        if (entryBytes > MAX_ENTRY_BYTES || totalBytes > MAX_TOTAL_BYTES) {
                            throw IOException("Document XML exceeds safe local processing limit.")
                        }
                        out.write(buffer, 0, read)
                        read = zip.read(buffer)
                    }
                    entries[name] = out.toByteArray()
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        return entries
    }

    private fun newParser(xml: String): XmlPullParser {
        val factory = XmlPullParserFactory.newInstance().apply {
            isNamespaceAware = false
        }
        return factory.newPullParser().apply {
            setInput(StringReader(xml))
        }
    }

    private fun localName(rawName: String?): String {
        if (rawName == null) return ""
        val colon = rawName.indexOf(':')
        return if (colon >= 0) rawName.substring(colon + 1) else rawName
    }

    private fun attrValue(parser: XmlPullParser, localTarget: String): String? {
        for (i in 0 until parser.attributeCount) {
            if (localName(parser.getAttributeName(i)) == localTarget) {
                return parser.getAttributeValue(i)
            }
        }
        return null
    }

    // -------------------------------------------------------------------------
    // DOCX -> Blocks / Plain Text
    // -------------------------------------------------------------------------

    fun readDocxBlocks(input: InputStream): List<DocxBlock> {
        val entries = readZipEntries(input) { it == "word/document.xml" }
        val docBytes = entries["word/document.xml"]
            ?: throw IOException("Not a valid DOCX file (missing word/document.xml).")
        val xml = String(docBytes, Charsets.UTF_8)
        return parseWordDocumentXml(xml)
    }

    fun docxToText(input: InputStream): String {
        val blocks = readDocxBlocks(input)
        val lines = mutableListOf<String>()
        for (block in blocks) {
            when (block) {
                is DocxBlock.Paragraph -> lines.add(block.text)
                is DocxBlock.Table -> {
                    for (row in block.rows) {
                        lines.add(row.joinToString("\t"))
                    }
                }
            }
        }
        return lines.joinToString("\n")
    }

    private fun parseWordDocumentXml(xml: String): List<DocxBlock> {
        val parser = newParser(xml)
        val blocks = mutableListOf<DocxBlock>()

        var inBody = false
        var inTable = false
        var inRow = false
        var inCell = false
        var inParagraph = false
        var inText = false
        var inPPr = false
        var inRPr = false

        val paraBuffer = StringBuilder()
        var paraHeading = 0
        var paraBold = false
        var paraHasNonBoldText = false

        var currentTable = mutableListOf<List<String>>()
        var currentRow = mutableListOf<String>()
        var currentCellParagraphs = mutableListOf<String>()

        var runBold = false
        var runHasText = false

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            val tag = if (event == XmlPullParser.START_TAG || event == XmlPullParser.END_TAG) {
                localName(parser.name)
            } else ""

            when (event) {
                XmlPullParser.START_TAG -> when (tag) {
                    "body" -> inBody = true
                    "tbl" -> if (inBody && !inTable) {
                        inTable = true
                        currentTable = mutableListOf()
                    }
                    "tr" -> if (inTable) {
                        inRow = true
                        currentRow = mutableListOf()
                    }
                    "tc" -> if (inRow) {
                        inCell = true
                        currentCellParagraphs = mutableListOf()
                    }
                    "p" -> if (inBody) {
                        inParagraph = true
                        paraBuffer.setLength(0)
                        paraHeading = 0
                        paraBold = false
                        paraHasNonBoldText = false
                    }
                    "pPr" -> if (inParagraph) inPPr = true
                    "pStyle" -> if (inPPr) {
                        val styleVal = attrValue(parser, "val")?.lowercase().orEmpty()
                        paraHeading = when {
                            styleVal.contains("title") -> 1
                            styleVal.startsWith("heading") -> styleVal.removePrefix("heading").toIntOrNull()?.coerceIn(1, 3) ?: 1
                            else -> 0
                        }
                    }
                    "rPr" -> if (inParagraph && !inPPr) {
                        inRPr = true
                        runBold = false
                        runHasText = false
                    }
                    "b" -> if (inRPr) {
                        val bVal = attrValue(parser, "val")
                        runBold = bVal == null || (bVal != "0" && bVal != "false")
                    }
                    "t" -> if (inParagraph) inText = true
                    "tab" -> if (inParagraph && !inPPr) paraBuffer.append('\t')
                    "br", "cr" -> if (inParagraph) paraBuffer.append('\n')
                }

                XmlPullParser.TEXT -> if (inText && inParagraph) {
                    val t = parser.text.orEmpty()
                    paraBuffer.append(t)
                    if (t.isNotBlank()) {
                        runHasText = true
                        if (runBold) paraBold = true else paraHasNonBoldText = true
                    }
                }

                XmlPullParser.END_TAG -> when (tag) {
                    "t" -> inText = false
                    "rPr" -> inRPr = false
                    "r" -> {
                        if (runHasText && !runBold) paraHasNonBoldText = true
                        runBold = false
                        runHasText = false
                    }
                    "pPr" -> inPPr = false
                    "p" -> if (inParagraph) {
                        val text = paraBuffer.toString()
                        if (inCell) {
                            currentCellParagraphs.add(text)
                        } else {
                            blocks.add(
                                DocxBlock.Paragraph(
                                    text = text,
                                    headingLevel = paraHeading,
                                    isBold = paraBold && !paraHasNonBoldText && text.isNotBlank()
                                )
                            )
                        }
                        inParagraph = false
                    }
                    "tc" -> if (inCell) {
                        currentRow.add(currentCellParagraphs.joinToString("\n"))
                        inCell = false
                    }
                    "tr" -> if (inRow) {
                        currentTable.add(currentRow)
                        inRow = false
                    }
                    "tbl" -> if (inTable) {
                        if (currentTable.isNotEmpty()) {
                            blocks.add(DocxBlock.Table(currentTable))
                        }
                        inTable = false
                    }
                    "body" -> inBody = false
                }
            }
            event = parser.next()
        }

        return blocks
    }

    // -------------------------------------------------------------------------
    // TXT -> DOCX
    // -------------------------------------------------------------------------

    fun textToDocx(text: String, output: OutputStream) {
        val normalized = text.replace("\r\n", "\n").replace("\r", "\n")
        val lines = normalized.split('\n')

        val docXml = StringBuilder().apply {
            append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
            append("""<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>""")
            for (line in lines) {
                if (line == "\u000C") {
                    append("<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>")
                    continue
                }
                val safeLine = TextDecoderAndCsv.stripIllegalXmlChars(line)
                if (safeLine.isEmpty()) {
                    append("<w:p/>")
                } else {
                    append("<w:p><w:r>")
                    val tabParts = safeLine.split('\t')
                    tabParts.forEachIndexed { idx, part ->
                        if (idx > 0) append("<w:tab/>")
                        if (part.isNotEmpty()) {
                            append("""<w:t xml:space="preserve">""")
                            append(TextDecoderAndCsv.escapeXml(part))
                            append("</w:t>")
                        }
                    }
                    append("</w:r></w:p>")
                }
            }
            append("""<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr>""")
            append("</w:body></w:document>")
        }.toString()

        val contentTypes = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
  <Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/>
</Types>"""

        val rootRels = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
</Relationships>"""

        val wordRels = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
</Relationships>"""

        val stylesXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
  <w:docDefaults>
    <w:rPrDefault><w:rPr><w:rFonts w:ascii="Calibri" w:hAnsi="Calibri" w:cs="Calibri"/><w:sz w:val="22"/><w:szCs w:val="22"/></w:rPr></w:rPrDefault>
  </w:docDefaults>
  <w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/></w:style>
</w:styles>"""

        ZipOutputStream(output).use { zip ->
            zip.putUtf8("[Content_Types].xml", contentTypes)
            zip.putUtf8("_rels/.rels", rootRels)
            zip.putUtf8("word/_rels/document.xml.rels", wordRels)
            zip.putUtf8("word/styles.xml", stylesXml)
            zip.putUtf8("word/document.xml", docXml)
        }
    }

    // -------------------------------------------------------------------------
    // CSV -> XLSX (stores every cell as inlineStr so leading zeros & formulas stay literal text)
    // -------------------------------------------------------------------------

    fun csvToXlsx(rows: List<List<String>>, sheetName: String, output: OutputStream) {
        val cleanSheet = FileFormatUtils.sanitizeFilePart(sheetName).take(31).ifEmpty { "Sheet1" }
        val escapedSheet = TextDecoderAndCsv.escapeXml(cleanSheet)

        val sheetXml = StringBuilder().apply {
            append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
            append("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""")
            rows.forEachIndexed { rowIdx, row ->
                val rNum = rowIdx + 1
                append("""<row r="$rNum">""")
                row.forEachIndexed { colIdx, value ->
                    val ref = "${TextDecoderAndCsv.excelColumnName(colIdx)}$rNum"
                    append("""<c r="$ref" t="inlineStr"><is><t xml:space="preserve">""")
                    append(TextDecoderAndCsv.escapeXml(value))
                    append("</t></is></c>")
                }
                append("</row>")
            }
            append("</sheetData></worksheet>")
        }.toString()

        val contentTypes = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
  <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
  <Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>
</Types>"""

        val rootRels = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
</Relationships>"""

        val workbookXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
  <sheets><sheet name="$escapedSheet" sheetId="1" r:id="rId1"/></sheets>
</workbook>"""

        val workbookRels = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
  <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
</Relationships>"""

        val stylesXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
  <fonts count="1"><font><sz val="11"/><name val="Calibri"/></font></fonts>
  <fills count="1"><fill><patternFill patternType="none"/></fill></fills>
  <borders count="1"><border/></borders>
  <cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>
  <cellXfs count="1"><xf numFmtId="49" fontId="0" fillId="0" borderId="0" xfId="0" applyNumberFormat="1"/></cellXfs>
</styleSheet>"""

        ZipOutputStream(output).use { zip ->
            zip.putUtf8("[Content_Types].xml", contentTypes)
            zip.putUtf8("_rels/.rels", rootRels)
            zip.putUtf8("xl/workbook.xml", workbookXml)
            zip.putUtf8("xl/_rels/workbook.xml.rels", workbookRels)
            zip.putUtf8("xl/styles.xml", stylesXml)
            zip.putUtf8("xl/worksheets/sheet1.xml", sheetXml)
        }
    }

    // -------------------------------------------------------------------------
    // XLSX -> Sheets
    // -------------------------------------------------------------------------

    fun readXlsxSheets(input: InputStream): List<SpreadsheetSheet> {
        val entries = readZipEntries(input) { name ->
            name == "xl/workbook.xml" ||
                name == "xl/_rels/workbook.xml.rels" ||
                name == "xl/sharedStrings.xml" ||
                name.startsWith("xl/worksheets/")
        }

        val workbookBytes = entries["xl/workbook.xml"]
            ?: throw IOException("Not a valid XLSX file (missing xl/workbook.xml).")
        val sharedStrings = entries["xl/sharedStrings.xml"]
            ?.let { parseSharedStrings(String(it, Charsets.UTF_8)) }
            ?: emptyList()
        val rels = entries["xl/_rels/workbook.xml.rels"]
            ?.let { parseRelationships(String(it, Charsets.UTF_8)) }
            ?: emptyMap()

        val sheetMeta = parseWorkbookSheets(String(workbookBytes, Charsets.UTF_8))
        if (sheetMeta.isEmpty()) {
            throw IOException("Workbook contains no readable worksheets.")
        }

        val results = mutableListOf<SpreadsheetSheet>()
        sheetMeta.forEachIndexed { idx, (name, relId) ->
            val target = rels[relId] ?: "worksheets/sheet${idx + 1}.xml"
            val normalizedPath = normalizeRelativePath("xl", target)
            val sheetBytes = entries[normalizedPath]
                ?: entries["xl/worksheets/sheet${idx + 1}.xml"]
                ?: return@forEachIndexed
            val rows = parseWorksheetXml(String(sheetBytes, Charsets.UTF_8), sharedStrings)
            results.add(SpreadsheetSheet(name = name, rows = rows))
        }
        if (results.isEmpty()) {
            throw IOException("Could not read worksheet data from XLSX.")
        }
        return results
    }

    private fun parseSharedStrings(xml: String): List<String> {
        val parser = newParser(xml)
        val strings = mutableListOf<String>()
        var inSi = false
        var inT = false
        var inRPh = false
        val sb = StringBuilder()

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            val tag = if (event == XmlPullParser.START_TAG || event == XmlPullParser.END_TAG) localName(parser.name) else ""
            when (event) {
                XmlPullParser.START_TAG -> when (tag) {
                    "si" -> { inSi = true; sb.setLength(0) }
                    "rPh" -> inRPh = true
                    "t" -> if (inSi && !inRPh) inT = true
                }
                XmlPullParser.TEXT -> if (inT) sb.append(parser.text.orEmpty())
                XmlPullParser.END_TAG -> when (tag) {
                    "t" -> inT = false
                    "rPh" -> inRPh = false
                    "si" -> {
                        if (inSi) strings.add(sb.toString())
                        inSi = false
                    }
                }
            }
            event = parser.next()
        }
        return strings
    }

    private fun parseRelationships(xml: String): Map<String, String> {
        val parser = newParser(xml)
        val map = mutableMapOf<String, String>()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && localName(parser.name) == "Relationship") {
                val id = attrValue(parser, "Id")
                val target = attrValue(parser, "Target")
                if (!id.isNullOrEmpty() && !target.isNullOrEmpty()) {
                    map[id] = target
                }
            }
            event = parser.next()
        }
        return map
    }

    private fun parseWorkbookSheets(xml: String): List<Pair<String, String>> {
        val parser = newParser(xml)
        val list = mutableListOf<Pair<String, String>>()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && localName(parser.name) == "sheet") {
                val name = attrValue(parser, "name") ?: "Sheet${list.size + 1}"
                val rid = attrValue(parser, "id") ?: ""
                list.add(name to rid)
            }
            event = parser.next()
        }
        return list
    }

    private fun parseWorksheetXml(xml: String, sharedStrings: List<String>): List<List<String>> {
        val parser = newParser(xml)
        val rows = mutableListOf<List<String>>()
        var currentRow = mutableListOf<String>()
        var inRow = false
        var inCell = false
        var cellType = ""
        var cellColIndex = -1
        var inValue = false
        var inInlineText = false
        val valueBuffer = StringBuilder()

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            val tag = if (event == XmlPullParser.START_TAG || event == XmlPullParser.END_TAG) localName(parser.name) else ""
            when (event) {
                XmlPullParser.START_TAG -> when (tag) {
                    "row" -> {
                        inRow = true
                        currentRow = mutableListOf()
                    }
                    "c" -> if (inRow) {
                        inCell = true
                        cellType = attrValue(parser, "t").orEmpty()
                        val ref = attrValue(parser, "r").orEmpty()
                        cellColIndex = TextDecoderAndCsv.excelColumnIndex(ref)
                        valueBuffer.setLength(0)
                    }
                    "v" -> if (inCell) inValue = true
                    "t" -> if (inCell && cellType == "inlineStr") inInlineText = true
                }
                XmlPullParser.TEXT -> {
                    if (inValue || inInlineText) valueBuffer.append(parser.text.orEmpty())
                }
                XmlPullParser.END_TAG -> when (tag) {
                    "v" -> inValue = false
                    "t" -> inInlineText = false
                    "c" -> if (inCell) {
                        val raw = valueBuffer.toString()
                        val resolved = when (cellType) {
                            "s" -> raw.toIntOrNull()?.let { sharedStrings.getOrNull(it) }.orEmpty()
                            "b" -> if (raw == "1") "TRUE" else "FALSE"
                            else -> raw
                        }
                        if (cellColIndex >= 0) {
                            while (currentRow.size < cellColIndex) currentRow.add("")
                            if (cellColIndex < currentRow.size) currentRow[cellColIndex] = resolved
                            else currentRow.add(resolved)
                        } else {
                            currentRow.add(resolved)
                        }
                        inCell = false
                    }
                    "row" -> if (inRow) {
                        rows.add(currentRow)
                        inRow = false
                    }
                }
            }
            event = parser.next()
        }
        return rows
    }

    // -------------------------------------------------------------------------
    // PPTX -> Slides
    // -------------------------------------------------------------------------

    fun readPptxSlides(input: InputStream): List<SlideContent> {
        val entries = readZipEntries(input) { name ->
            name == "ppt/presentation.xml" ||
                name == "ppt/_rels/presentation.xml.rels" ||
                (name.startsWith("ppt/slides/slide") && name.endsWith(".xml"))
        }

        val orderedPaths = mutableListOf<String>()
        val presBytes = entries["ppt/presentation.xml"]
        val rels = entries["ppt/_rels/presentation.xml.rels"]
            ?.let { parseRelationships(String(it, Charsets.UTF_8)) }
            ?: emptyMap()

        if (presBytes != null) {
            val parser = newParser(String(presBytes, Charsets.UTF_8))
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && localName(parser.name) == "sldId") {
                    val rid = (0 until parser.attributeCount)
                        .firstOrNull { parser.getAttributeName(it).endsWith(":id") }
                        ?.let { parser.getAttributeValue(it) }
                    if (rid != null && rels.containsKey(rid)) {
                        orderedPaths.add(normalizeRelativePath("ppt", rels.getValue(rid)))
                    }
                }
                event = parser.next()
            }
        }

        val paths = orderedPaths.ifEmpty {
            entries.keys
                .filter { it.startsWith("ppt/slides/slide") && it.endsWith(".xml") }
                .sortedBy {
                    it.removePrefix("ppt/slides/slide").removeSuffix(".xml").toIntOrNull() ?: Int.MAX_VALUE
                }
        }

        if (paths.isEmpty()) {
            throw IOException("Not a valid PPTX file (no slides found).")
        }

        return paths.mapIndexedNotNull { idx, path ->
            val bytes = entries[path] ?: return@mapIndexedNotNull null
            parseSlideXml(idx + 1, String(bytes, Charsets.UTF_8))
        }
    }

    private fun parseSlideXml(slideNumber: Int, xml: String): SlideContent {
        val parser = newParser(xml)
        val lines = mutableListOf<String>()
        var inParagraph = false
        var inText = false
        val pBuf = StringBuilder()

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            val tag = if (event == XmlPullParser.START_TAG || event == XmlPullParser.END_TAG) localName(parser.name) else ""
            when (event) {
                XmlPullParser.START_TAG -> when (tag) {
                    "p" -> { inParagraph = true; pBuf.setLength(0) }
                    "t" -> if (inParagraph) inText = true
                    "br" -> if (inParagraph) pBuf.append('\n')
                    "tab" -> if (inParagraph) pBuf.append('\t')
                }
                XmlPullParser.TEXT -> if (inText) pBuf.append(parser.text.orEmpty())
                XmlPullParser.END_TAG -> when (tag) {
                    "t" -> inText = false
                    "p" -> if (inParagraph) {
                        val cleaned = pBuf.toString().trim()
                        if (cleaned.isNotEmpty()) lines.add(cleaned)
                        inParagraph = false
                    }
                }
            }
            event = parser.next()
        }

        val title = lines.firstOrNull().orEmpty().ifEmpty { "Slide $slideNumber" }
        val body = if (lines.size > 1) lines.drop(1) else emptyList()
        return SlideContent(number = slideNumber, title = title, lines = body)
    }

    private fun normalizeRelativePath(baseDir: String, target: String): String {
        val clean = target.replace('\\', '/')
        if (clean.startsWith("/")) return clean.trimStart('/')
        val combined = "$baseDir/$clean".split('/')
        val resolved = ArrayDeque<String>()
        for (part in combined) {
            when (part) {
                "", "." -> Unit
                ".." -> if (resolved.isNotEmpty()) resolved.removeLast()
                else -> resolved.addLast(part)
            }
        }
        return resolved.joinToString("/")
    }

    private fun ZipOutputStream.putUtf8(name: String, content: String) {
        putNextEntry(ZipEntry(name))
        write(content.toByteArray(Charsets.UTF_8))
        closeEntry()
    }
}
