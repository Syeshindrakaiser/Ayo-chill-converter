package com.example.rescue

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM test for [Mp3FrameScanner]. Synthesizes a valid MPEG-1 Layer III frame
 * chain, inserts a garbage block and an invalid sync header, then checks that the
 * salvage keeps the real chain and drops the noise.
 */
class Mp3FrameScannerTest {

    private fun validFrame(length: Int = 182): ByteArray {
        // FF FB 40 00: MPEG1, Layer III, 56 kbps, 44.1 kHz, mono
        val header = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x40.toByte(), 0x00.toByte())
        val payload = ByteArray(length - 4) { (it and 0xFF).toByte() }
        return header + payload
    }

    private fun invalidSync(): ByteArray =
        // brIdx = 0 -> bitrate 0, rejected by the collector
        byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x00.toByte(), 0x00.toByte())

    @Test
    fun `keeps both frame chains and drops garbage block`() {
        val marker = ByteArray(24) { 0x5A.toByte() }
        val first = ByteArray(4 * 182).also { out ->
            repeat(4) { validFrame().copyInto(out, it * 182) }
        }
        val second = ByteArray(4 * 182).also { out ->
            repeat(4) { validFrame().copyInto(out, it * 182) }
        }
        val data = first + invalidSync() + marker + second

        val scan = Mp3FrameScanner.scan(data)

        assertEquals("both four-frame chains should survive", 8, scan.frameCount)
        assertTrue("salvaged bytes must be non-empty", scan.keptBytes > 4 * 182)
        val leakedMarker = scan.bytes.toList().windowed(marker.size)
            .any { win -> win == marker.toList() }
        assertFalse("24-byte garbage marker must not survive in output", leakedMarker)
    }

    @Test
    fun `empty noise yields empty salvage`() {
        val noise = ByteArray(20_000) { (it * 7 and 0xFF).toByte() }
        val scan = Mp3FrameScanner.scan(noise)
        assertEquals(0, scan.frameCount)
        assertEquals(0, scan.keptBytes)
    }
}
