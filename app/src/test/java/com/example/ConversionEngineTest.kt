package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.converter.ConversionMatrix
import com.example.converter.DocxBlock
import com.example.converter.FileFormatUtils
import com.example.converter.ImageEngine
import com.example.converter.OoxmlEngine
import com.example.converter.OutputFormat
import com.example.converter.PdfPageSize
import com.example.converter.PdfRendererEngine
import com.example.converter.SpreadsheetSheet
import com.example.converter.TextDecoderAndCsv
import com.example.data.AppDatabase
import com.example.data.ConversionRecord
import com.example.data.ConversionRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversionEngineTest {

    private fun isPdfHeader(bytes: ByteArray): Boolean {
        if (bytes.size < 5) return false
        return String(bytes, 0, 5, Charsets.US_ASCII) == "%PDF-"
    }

    @Test
    fun `unique filename guard never overwrites existing files`() {
        val existing = mutableSetOf("i.jpg")
        val first = FileFormatUtils.uniqueFileName("i", "jpg") { it in existing }
        assertEquals("i_1.jpg", first)
        existing.add(first)
        val second = FileFormatUtils.uniqueFileName("i", "jpg") { it in existing }
        assertEquals("i_2.jpg", second)
    }

    @Test
    fun `text decoder handles utf16 bom utf8 bom and cp1252`() {
        val sample = "Hello ñ 中文\n    indented\n"
        val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            sample.toByteArray(Charsets.UTF_8)
        assertEquals(sample, TextDecoderAndCsv.decodeBytes(utf8Bom))

        val utf16Le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            sample.toByteArray(Charsets.UTF_16LE)
        assertEquals(sample, TextDecoderAndCsv.decodeBytes(utf16Le))

        val cp1252Bytes = byteArrayOf(0x63, 0x61, 0x66, 0xE9.toByte()) // café
        assertEquals("café", TextDecoderAndCsv.decodeBytes(cp1252Bytes))
    }

    @Test
    fun `docx to txt preserves paragraphs and table cells in order`() {
        val docXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
  <w:body>
    <w:p><w:r><w:t>before</w:t></w:r></w:p>
    <w:tbl><w:tr><w:tc><w:p><w:r><w:t>cell</w:t></w:r></w:p></w:tc></w:tr></w:tbl>
    <w:p><w:r><w:t>after</w:t></w:r></w:p>
  </w:body>
</w:document>"""
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("word/document.xml"))
            zip.write(docXml.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        val text = OoxmlEngine.docxToText(ByteArrayInputStream(out.toByteArray()))
        assertEquals(listOf("before", "cell", "after"), text.split("\n"))
    }

    @Test
    fun `docx to txt decodes xml entities tabs and line breaks`() {
        val docXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
  <w:body>
    <w:p><w:r><w:t>A &amp; B &lt; C</w:t><w:tab/><w:t>tabbed</w:t><w:br/><w:t>line2</w:t></w:r></w:p>
  </w:body>
</w:document>"""
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("word/document.xml"))
            zip.write(docXml.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        val text = OoxmlEngine.docxToText(ByteArrayInputStream(out.toByteArray()))
        assertEquals("A & B < C\ttabbed\nline2", text)
    }

    @Test
    fun `txt to docx round trip preserves unicode and indentation`() {
        val input = "Hello ñ 中文\n    indented\n\twith tab"
        val docxOut = ByteArrayOutputStream()
        OoxmlEngine.textToDocx(input, docxOut)
        val docxBytes = docxOut.toByteArray()
        assertTrue("DOCX output should be non-empty zip", docxBytes.size > 200)

        val roundTripped = OoxmlEngine.docxToText(ByteArrayInputStream(docxBytes))
        assertEquals(input, roundTripped)
    }

    @Test
    fun `csv to xlsx preserves leading zeros quotes and formula strings`() {
        val csvInput = "id,name\n007,\"a,b\"\n=1+1,x\n"
        val parsed = TextDecoderAndCsv.parseCsv(csvInput)
        assertEquals(3, parsed.size)
        assertEquals(listOf("007", "a,b"), parsed[1])
        assertEquals(listOf("=1+1", "x"), parsed[2])

        val xlsxOut = ByteArrayOutputStream()
        OoxmlEngine.csvToXlsx(parsed, "test", xlsxOut)
        val xlsxBytes = xlsxOut.toByteArray()

        val sheetXml = extractZipText(xlsxBytes, "xl/worksheets/sheet1.xml")
        assertTrue("Expected inlineStr cell type in worksheet XML", sheetXml.contains("""t="inlineStr""""))
        assertTrue("Expected 007 preserved", sheetXml.contains(">007<"))
        assertTrue("Expected =1+1 preserved as text", sheetXml.contains(">=1+1<"))

        val sheets = OoxmlEngine.readXlsxSheets(ByteArrayInputStream(xlsxBytes))
        assertEquals(1, sheets.size)
        assertEquals("007", sheets[0].rows[1][0])
        assertEquals("a,b", sheets[0].rows[1][1])
        assertEquals("=1+1", sheets[0].rows[2][0])
    }

    @Test
    fun `xlsx multi sheet export reads both sheets and serializes utf8 bom csv`() {
        val xlsxBytes = buildTwoSheetXlsx()
        val sheets = OoxmlEngine.readXlsxSheets(ByteArrayInputStream(xlsxBytes))
        assertEquals(2, sheets.size)
        assertEquals("One", sheets[0].name)
        assertEquals(listOf("1", "2"), sheets[0].rows[0])
        assertEquals("two", sheets[1].name)
        assertEquals(listOf("3", "", "sparse"), sheets[1].rows[0])

        val csvBytes = TextDecoderAndCsv.writeCsvBytes(sheets[0].rows)
        assertEquals(0xEF.toByte(), csvBytes[0])
        assertEquals(0xBB.toByte(), csvBytes[1])
        assertEquals(0xBF.toByte(), csvBytes[2])
        assertTrue(String(csvBytes, 3, csvBytes.size - 3, Charsets.UTF_8).startsWith("1,2"))
    }

    @Test
    fun `transparent png to jpg composites onto pure white background`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val srcFile = File(context.cacheDir, "transparent.png")
        val transparent = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888)
        transparent.eraseColor(Color.TRANSPARENT)
        srcFile.outputStream().use { transparent.compress(Bitmap.CompressFormat.PNG, 100, it) }
        transparent.recycle()

        val jpgOut = ByteArrayOutputStream()
        ImageEngine.convertImage(
            context.contentResolver,
            Uri.fromFile(srcFile),
            OutputFormat.JPG,
            95,
            jpgOut
        )
        val jpgBytes = jpgOut.toByteArray()
        assertTrue("JPG should be non-empty", jpgBytes.size > 100)

        val decoded = BitmapFactory.decodeByteArray(jpgBytes, 0, jpgBytes.size)
        val px = decoded.getPixel(5, 5)
        assertEquals(255, Color.red(px))
        assertEquals(255, Color.green(px))
        assertEquals(255, Color.blue(px))
        decoded.recycle()

        val pngOut = ByteArrayOutputStream()
        ImageEngine.convertImage(
            context.contentResolver,
            Uri.fromFile(srcFile),
            OutputFormat.PNG,
            100,
            pngOut
        )
        assertTrue("PNG should be non-empty", pngOut.size() > 50)

        val webpOut = ByteArrayOutputStream()
        ImageEngine.convertImage(
            context.contentResolver,
            Uri.fromFile(srcFile),
            OutputFormat.WEBP,
            90,
            webpOut
        )
        assertTrue("WEBP should be non-empty", webpOut.size() > 30)

        srcFile.delete()
    }

    @Test
    fun `room history repository inserts queries and clears records`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val repo = ConversionRepository(db.conversionDao())
            val id = repo.insert(
                ConversionRecord(
                    sourceName = "report.docx",
                    sourceExt = "DOCX",
                    targetExt = "TXT",
                    outputNamesCsv = "report.txt",
                    outputUrisCsv = "content://test/report.txt",
                    primaryMimeType = "text/plain",
                    outputCount = 1,
                    inputSizeBytes = 1024,
                    outputSizeBytes = 256,
                    durationMs = 42,
                    locationLabel = "Downloads/Ayo Converter",
                    status = ConversionRecord.STATUS_COMPLETED
                )
            )
            assertTrue(id > 0)
            val list = repo.allRecords.first()
            assertEquals(1, list.size)
            assertEquals("report.docx", list[0].sourceName)
            repo.clearAll()
            assertTrue(repo.allRecords.first().isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun `supported format matrix includes xls and pdf ocr outputs`() {
        assertEquals(listOf(OutputFormat.PDF, OutputFormat.TXT), ConversionMatrix.supportedOutputsFor("pptx"))
        assertEquals(listOf(OutputFormat.XLSX), ConversionMatrix.supportedOutputsFor("xls"))
        assertTrue(ConversionMatrix.supportedOutputsFor("pdf").contains(OutputFormat.DOCX))
        assertTrue(ConversionMatrix.supportedOutputsFor("pdf").contains(OutputFormat.DOCX_EXACT))
        assertTrue(ConversionMatrix.supportedOutputsFor("pdf").contains(OutputFormat.TXT))
        assertTrue(ConversionMatrix.supportedOutputsFor("pdf").contains(OutputFormat.OCR_TXT))
        assertTrue(ConversionMatrix.supportedOutputsFor("pdf").contains(OutputFormat.PNG))
        assertTrue(ConversionMatrix.supportedOutputsFor("docx").contains(OutputFormat.TXT))
        assertTrue(ConversionMatrix.supportedOutputsFor("docx").contains(OutputFormat.PDF))
        assertTrue(ConversionMatrix.supportedOutputsFor("txt").contains(OutputFormat.PDF))
        assertTrue(ConversionMatrix.supportedOutputsFor("png").contains(OutputFormat.PDF))
    }

    @Ignore("Robolectric 4.16.1 does not shadow native android.graphics.pdf.PdfDocument handles; verify on Android 10+ device.")
    @Test
    fun `pdf generation conversions require android runtime`() {
        val txtPdf = ByteArrayOutputStream()
        PdfRendererEngine.textToPdf("Hello ñ 中文\n    indented", "t.txt", PdfPageSize.A4, txtPdf)
        assertTrue("TXT->PDF header valid", isPdfHeader(txtPdf.toByteArray()))

        val docxPdf = ByteArrayOutputStream()
        PdfRendererEngine.docxBlocksToPdf(
            listOf(
                DocxBlock.Paragraph("Title", headingLevel = 1),
                DocxBlock.Paragraph("Body paragraph"),
                DocxBlock.Table(listOf(listOf("H1", "H2"), listOf("V1", "V2")))
            ),
            "w.docx",
            PdfPageSize.A4,
            docxPdf
        )
        assertTrue("DOCX->PDF header valid", isPdfHeader(docxPdf.toByteArray()))

        val sheetPdf = ByteArrayOutputStream()
        PdfRendererEngine.sheetsToPdf(
            listOf(SpreadsheetSheet("Sheet1", listOf(listOf("id", "name"), listOf("007", "a,b")))),
            "c.csv",
            PdfPageSize.A4,
            sheetPdf
        )
        assertTrue("CSV/XLSX->PDF header valid", isPdfHeader(sheetPdf.toByteArray()))
    }

    @Ignore("Robolectric 4.16.1 does not shadow native android.graphics.pdf.PdfRenderer/PdfDocument handles; verify on Android 10+ device.")
    @Test
    fun `pdf renderer multi page png export requires android runtime`() {
        val doc = PdfDocument()
        val p1 = doc.startPage(PdfDocument.PageInfo.Builder(200, 300, 1).create())
        p1.canvas.drawColor(Color.RED)
        doc.finishPage(p1)
        val p2 = doc.startPage(PdfDocument.PageInfo.Builder(200, 300, 2).create())
        p2.canvas.drawColor(Color.BLUE)
        doc.finishPage(p2)
        val out = ByteArrayOutputStream()
        doc.writeTo(out)
        doc.close()
        assertTrue(isPdfHeader(out.toByteArray()))
    }

    private fun extractZipText(zipBytes: ByteArray, entryName: String): String {
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zip ->
            var e = zip.nextEntry
            while (e != null) {
                if (e.name == entryName) return zip.readBytes().toString(Charsets.UTF_8)
                e = zip.nextEntry
            }
        }
        error("Entry $entryName not found in zip")
    }

    private fun buildTwoSheetXlsx(): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putUtf8(
                "xl/workbook.xml",
                """<?xml version="1.0" encoding="UTF-8"?>
<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
          xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
  <sheets>
    <sheet name="One" sheetId="1" r:id="rId1"/>
    <sheet name="two" sheetId="2" r:id="rId2"/>
  </sheets>
</workbook>"""
            )
            zip.putUtf8(
                "xl/_rels/workbook.xml.rels",
                """<?xml version="1.0" encoding="UTF-8"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Target="worksheets/sheet1.xml"/>
  <Relationship Id="rId2" Target="worksheets/sheet2.xml"/>
</Relationships>"""
            )
            zip.putUtf8(
                "xl/sharedStrings.xml",
                """<?xml version="1.0" encoding="UTF-8"?>
<sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><si><t>sparse</t></si></sst>"""
            )
            zip.putUtf8(
                "xl/worksheets/sheet1.xml",
                """<?xml version="1.0" encoding="UTF-8"?>
<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
  <sheetData><row r="1"><c r="A1"><v>1</v></c><c r="B1"><v>2</v></c></row></sheetData>
</worksheet>"""
            )
            zip.putUtf8(
                "xl/worksheets/sheet2.xml",
                """<?xml version="1.0" encoding="UTF-8"?>
<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
  <sheetData><row r="1"><c r="A1"><v>3</v></c><c r="C1" t="s"><v>0</v></c></row></sheetData>
</worksheet>"""
            )
        }
        return out.toByteArray()
    }

    private fun ZipOutputStream.putUtf8(name: String, content: String) {
        putNextEntry(ZipEntry(name))
        write(content.toByteArray(Charsets.UTF_8))
        closeEntry()
    }
}
