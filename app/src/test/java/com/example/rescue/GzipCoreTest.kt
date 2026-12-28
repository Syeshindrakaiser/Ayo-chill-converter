package com.example.rescue

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

/** Pure JVM tests for [TarCore.gunzip]: valid round trip and a truncated stream. */
class GzipCoreTest {

    @Test
    fun `valid payload decompresses byte for byte`() {
        val payload = ("line\n".repeat(200)).toByteArray()
        val gz = ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use { it.write(payload) }
        }.toByteArray()
        val out = ByteArrayOutputStream()

        val result = TarCore.gunzip(ByteArrayInputStream(gz), out)

        assertEquals(payload.size.toLong(), result.bytes)
        assertFalse(result.truncated)
        assertArrayEquals(payload, out.toByteArray())
    }

    @Test
    fun `truncated gzip salvages the intact prefix`() {
        val payload = ByteArray(20_000).also { java.util.Random(1).nextBytes(it) }
        val gz = ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use { it.write(payload) }
        }.toByteArray()
        val cut = gz.copyOf(gz.size - 40)
        val out = ByteArrayOutputStream()

        val result = TarCore.gunzip(ByteArrayInputStream(cut), out)

        assertTrue("expected some prefix bytes, got ${result.bytes}", result.bytes > 0)
        assertTrue("damaged gzip must report truncation", result.truncated)
    }
}
