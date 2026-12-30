package com.example

import com.example.converter.PagesToDocx
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile
import kotlin.io.path.createTempDirectory

class PagesToDocxTest {

    private fun minimalJpeg(width: Int, height: Int): ByteArray {
        return byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), // SOI
            0xFF.toByte(), 0xC0.toByte(), // SOF0
            0x00, 0x0B,                   // segment length = 11
            0x08,                         // precision
            ((height ushr 8) and 0xFF).toByte(),
            (height and 0xFF).toByte(),
            ((width ushr 8) and 0xFF).toByte(),
            (width and 0xFF).toByte(),
            0x01, 0x01, 0x11, 0x00,
            0xFF.toByte(), 0xD9.toByte()  // EOI
        )
    }

    @Test
    fun convert_createsValidDocxFromOrderedPageJpegs() {
        val dir = createTempDirectory("pages_docx_test").toFile()
        try {
            File(dir, "1.jpg").writeBytes(minimalJpeg(800, 1200))
            File(dir, "2.jpg").writeBytes(minimalJpeg(1600, 1000))
            val out = File(dir, "result.docx")

            val log = PagesToDocx.convert(dir, out)

            assertEquals("page 1/2 added\npage 2/2 added", log)
            assertTrue(out.exists() && out.length() > 0)

            ZipFile(out).use { zip ->
                val entries = zip.entries().toList().map { it.name }.toSet()
                assertTrue("word/document.xml" in entries)
                assertTrue("[Content_Types].xml" in entries)
                assertTrue("_rels/.rels" in entries)
                assertTrue("word/_rels/document.xml.rels" in entries)
                assertTrue("word/media/1.jpg" in entries)
                assertTrue("word/media/2.jpg" in entries)

                val docXml = zip.getInputStream(zip.getEntry("word/document.xml")!!).bufferedReader().readText()
                assertTrue(docXml.contains("r:embed=\"img1\""))
                assertTrue(docXml.contains("r:embed=\"img2\""))
                assertTrue(docXml.contains("w:orient=\"landscape\""))
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
