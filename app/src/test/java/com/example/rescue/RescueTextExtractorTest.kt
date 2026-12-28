package com.example.rescue

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM test for [ByteFacts.extractReadableText]. */
class RescueTextExtractorTest {

    @Test
    fun `keeps readable runs and drops NUL noise`() {
        val noise = byteArrayOf(0x00, 0xFF.toByte(), 0x00, 0x01, 0x02)
        val line1 = "RECOVERED LINE ONE\n".toByteArray()
        val binaryBlock = ByteArray(64) { 0xEE.toByte() }
        val line2 = "second line 42\n".toByteArray()
        val data = noise + line1 + binaryBlock + line2

        val out = ByteFacts.extractReadableText(data)

        assertTrue(out.contains("RECOVERED LINE ONE"))
        assertTrue(out.contains("second line 42"))
        assertFalse("no NUL bytes in recovered text", out.contains('\u0000'))
    }
}
