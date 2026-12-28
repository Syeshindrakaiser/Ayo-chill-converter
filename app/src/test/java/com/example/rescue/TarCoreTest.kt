package com.example.rescue

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

/** Pure JVM tests for [TarCore]: valid tar, tar.gz, and a damaged/truncated tar. */
class TarCoreTest {

    private class Recorder : ZipRepackCore.EntrySink {
        val entries = mutableListOf<Pair<String, ByteArray>>()
        override fun entry(name: String, bytes: ByteArray, partial: Boolean) {
            entries += name to bytes
        }
        override fun log(message: String) {}
    }

    private fun tarBytes(entries: Map<String, ByteArray>, gzip: Boolean = false): ByteArray {
        val bos = ByteArrayOutputStream()
        val target = if (gzip) GZIPOutputStream(bos) else bos
        TarArchiveOutputStream(target).use { tos ->
            for ((name, payload) in entries) {
                val entry = TarArchiveEntry(name)
                entry.size = payload.size.toLong()
                tos.putArchiveEntry(entry)
                tos.write(payload)
                tos.closeArchiveEntry()
            }
        }
        return bos.toByteArray()
    }

    @Test
    fun `valid tar streams both entries with original payloads`() {
        val a = "hello tar\n".toByteArray()
        val b = ByteArray(40_000) { (it % 7).toByte() }
        val sink = Recorder()

        val count = TarCore.walkTar(
            ByteArrayInputStream(tarBytes(mapOf("notes/a.txt" to a, "data/blob.bin" to b))), sink
        )

        assertEquals(2, count)
        assertArrayEquals(a, sink.entries.first { it.first.endsWith("a.txt") }.second)
        assertArrayEquals(b, sink.entries.first { it.first.endsWith("blob.bin") }.second)
    }

    @Test
    fun `gzipped tar walks every entry`() {
        val a = "inside tgz".toByteArray()
        val sink = Recorder()

        val count = TarCore.walkTarGz(
            ByteArrayInputStream(tarBytes(mapOf("a.txt" to a), gzip = true)), sink
        )

        assertEquals(1, count)
        assertArrayEquals(a, sink.entries.single().second)
    }

    @Test
    fun `truncated tar keeps the intact prefix entry`() {
        val good = tarBytes(
            mapOf("first.txt" to "keep me".toByteArray(), "second.txt" to "late".toByteArray())
        )
        val damaged = good.copyOfRange(0, (good.size * 0.55).toInt()) +
            ByteArray(64) { 0xDD.toByte() }
        val sink = Recorder()

        val count = TarCore.walkTar(ByteArrayInputStream(damaged), sink)

        assertTrue("expected at least the prefix entry, got $count", count >= 1)
        assertTrue(sink.entries.any { it.first.endsWith("first.txt") })
    }
}
