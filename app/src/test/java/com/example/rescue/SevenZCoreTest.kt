package com.example.rescue

import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Tests for [SevenZCore] using commons-compress' own writer so no external 7-Zip
 * binary is required. The corrupted-tail case only asserts the walk degrades
 * safely (no crash); exact survivors depend on the container's CRC state.
 */
class SevenZCoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private class Recorder : ZipRepackCore.EntrySink {
        val entries = mutableListOf<Pair<String, ByteArray>>()
        override fun entry(name: String, bytes: ByteArray, partial: Boolean) {
            entries += name to bytes
        }
        override fun log(message: String) {}
    }

    private fun writeSevenZ(file: File, entries: Map<String, ByteArray>) {
        SevenZOutputFile(file).use { out ->
            for ((name, payload) in entries) {
                val entry = SevenZArchiveEntry()
                entry.name = name
                entry.size = payload.size.toLong()
                out.putArchiveEntry(entry)
                out.write(payload)
                out.closeArchiveEntry()
            }
        }
    }

    @Test
    fun `valid seven z walks both entries intact`() {
        val file = temp.newFile("good.7z")
        val a = "seven seven".toByteArray()
        val b = ByteArray(5_000) { 3 }
        writeSevenZ(file, mapOf("notes/a.txt" to a, "data/blob.bin" to b))

        val sink = Recorder()
        val count = SevenZCore.walk(file, sink)

        assertEquals(2, count)
        assertArrayEquals(a, sink.entries.first { it.first.endsWith("a.txt") }.second)
        assertArrayEquals(b, sink.entries.first { it.first.endsWith("blob.bin") }.second)
    }

    @Test
    fun `corrupted tail does not crash the walk`() {
        val file = temp.newFile("broken.7z")
        writeSevenZ(file, mapOf("a.txt" to "ok".toByteArray()))

        val bytes = file.readBytes()
        file.writeBytes(bytes.copyOfRange(0, bytes.size - 8) + ByteArray(8) { 0xFF.toByte() })

        val sink = Recorder()
        val count = SevenZCore.walk(file, sink)

        assertTrue("walk should return a count, not throw", count >= 0)
    }
}
