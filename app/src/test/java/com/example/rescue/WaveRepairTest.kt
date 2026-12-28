package com.example.rescue

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Pure JVM test for [WaveRepair]: corrupt RIFF size + zeroed PCM middle. */
class WaveRepairTest {

    private fun le32(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

    @Test
    fun `rebuilds valid header from damaged wav bytes`() {
        val pcm = ByteArray(2 * 22050) { (it and 0xFF).toByte() }
        val good = WaveRepair.buildHeader(1, 22050, 16, pcm.size) + pcm

        val damaged = good.copyOf()
        // Lies about the RIFF chunk size, like a truncated/overwritten encoder.
        damaged[4] = 0xEF.toByte(); damaged[5] = 0xBE.toByte()
        damaged[6] = 0xAD.toByte(); damaged[7] = 0xDE.toByte()
        // Zero a middle PCM region (silence gaps are acceptable salvage).
        for (i in 20_000 until 24_000) damaged[44 + i] = 0

        val rebuilt = WaveRepair.rebuild(damaged)
        assertNotNull(rebuilt)
        val (bytes, pcmBytes, fmt) = rebuilt!!

        assertEquals(1, fmt.channels)
        assertEquals(22050, fmt.sampleRate)
        assertEquals(16, fmt.bitsPerSample)
        assertEquals(44, fmt.pcmOffset)
        assertEquals(pcm.size, pcmBytes)
        assertArrayEquals("WAVE".toByteArray(), bytes.copyOfRange(8, 12))
        assertEquals("byteRate", 44_100, le32(bytes, 28))
        assertEquals("blockAlign", 2, bytes[32].toInt() and 0xFF)
        assertEquals("bitsPerSample", 16, bytes[34].toInt() and 0xFF)
    }

    @Test
    fun `non-wav header returns null`() {
        val broken = WaveRepair.rebuild(ByteArray(1_000) { 0x77 })
        assertNull(broken)
    }
}
