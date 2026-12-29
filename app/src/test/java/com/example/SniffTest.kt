package com.example

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SniffTest {

    private fun writeZip(file: File, vararg entries: Pair<String, String>) {
        ZipOutputStream(file.outputStream()).use { zos ->
            for ((name, body) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(body.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
    }

    @Test
    fun sniff_detectsDocxInsideTempExtension() {
        val dir = createTempDirectory("sniff_test").toFile()
        try {
            val f = File(dir, "mfi70F0.temp")
            writeZip(f, "word/document.xml" to "<w:document/>")
            assertEquals("docx", sniff(f))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun sniff_detectsDocxByContentTypesOrMixedCase() {
        val dir = createTempDirectory("sniff_test_ct").toFile()
        try {
            val ct = File(dir, "hidden.tmp")
            writeZip(
                ct,
                "[Content_Types].xml" to """<Types><Override ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>"""
            )
            assertEquals("docx", sniff(ct))

            val mixed = File(dir, "mixed.bin")
            writeZip(mixed, "Word\\Document.xml" to "<w:document/>")
            assertEquals("docx", sniff(mixed))

            val ppt = File(dir, "deck.temp")
            writeZip(ppt, "ppt/presentation.xml" to "<p:presentation/>")
            assertEquals("pptx", sniff(ppt))

            val xls = File(dir, "sheet.temp")
            writeZip(xls, "xl/workbook.xml" to "<workbook/>")
            assertEquals("xlsx", sniff(xls))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun sniff_detectsLegacyOleWordDocument() {
        val dir = createTempDirectory("sniff_ole").toFile()
        try {
            val f = File(dir, "old.temp")
            val header = byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(), 0xA1.toByte(), 0xB1.toByte(), 0x1A, 0xE1.toByte())
            val padding = ByteArray(64)
            val marker = "WordDocument".toByteArray(Charsets.UTF_16LE)
            f.writeBytes(header + padding + marker)
            assertEquals("doc", sniff(f))
        } finally {
            dir.deleteRecursively()
        }
    }
}
