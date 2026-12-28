package com.example.rescue

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Pure JVM test for [ZipRawScan]: a valid ZIP whose central directory/EOCD were
 * truncated away must still yield surviving local-header entries.
 */
class ZipRawScanTest {

    private fun buildZip(): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            zos.putNextEntry(ZipEntry("notes/todo.txt"))
            zos.write("1. buy milk\n2. repair archive\n3. call home\n".repeat(8).toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("data/scores.csv"))
            zos.write("name,score\nAna,91\nBen,84\nCarl,77\n".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("icon.bin"))
            zos.write(ByteArray(64) { (it * 3 and 0xFF).toByte() })
            zos.closeEntry()
        }
        return bos.toByteArray()
    }

    @Test
    fun `truncated central directory still recovers local entries`() {
        val full = buildZip()
        val broken = full.copyOf((full.size * 0.55).toInt()) // central dir + EOCD gone

        val entries = ZipRawScan.scan(broken)

        assertTrue("at least one local entry should survive", entries.isNotEmpty())
        val names = entries.map { it.name }
        assertTrue("todo entry name survives (possibly as .broken.bin)",
            names.any { it.startsWith("notes/todo") })
        val todo = entries.firstOrNull { it.name.startsWith("notes/todo") }
        assertNotNull(todo)
        val text = String(todo!!.payload, Charsets.UTF_8)
        assertTrue("todo text or compressed payload present",
            text.contains("buy milk") || todo.partial || todo.payload.isNotEmpty())
    }

    @Test
    fun `random bytes produce no crash and empty list`() {
        val garbage = ByteArray(4_000) { (it * 31 and 0xFF).toByte() }
        assertTrue(ZipRawScan.scan(garbage).isEmpty())
    }
}
