package com.example.rescue

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Robolectric smoke test covering the Android-touching entry [RescueManager]
 * surface that does not require MediaStore: format detection and object wiring.
 * MediaExtractor, PdfBox loading and OutputStorage writes are exercised on device
 * and are not executed here (see delivery notes).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RescueManagerRobolectricTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `manager object loads and detects mp3 by header`() {
        assertNotNull(RescueManager)
        val file = temp.newFile("broken.mp3").apply {
            writeBytes(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x40, 0x00))
        }
        assertEquals(RescueKind.AUDIO, RescueBytes.detectKind(file, "broken.mp3"))
    }

    @Test
    fun `detects truncated zip by local header`() {
        val file = temp.newFile("broken.zip").apply {
            writeBytes(byteArrayOf(0x50, 0x4B, 3, 4, 0, 0, 0, 0))
        }
        assertEquals(RescueKind.ARCHIVE, RescueBytes.detectKind(file, "broken.zip"))
    }
}
