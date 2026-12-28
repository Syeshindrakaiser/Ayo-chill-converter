package com.example.rescue

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * JVM test for [RescueBytes.detectKind]. It reads only file head bytes and the
 * fallback extension, so it runs without Android services.
 */
class DetectKindTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun write(name: String, bytes: ByteArray): File =
        temp.newFile(name).apply { writeBytes(bytes) }

    @Test
    fun `magic bytes win over extension`() {
        assertEquals(RescueKind.AUDIO, RescueBytes.detectKind(write("song.mp3", byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x40, 0)), "song.mp3"))
        assertEquals(RescueKind.VIDEO, RescueBytes.detectKind(write("clip.mp4", byteArrayOf(0, 0, 0, 24, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())), "clip.mp4"))
        assertEquals(RescueKind.ARCHIVE, RescueBytes.detectKind(write("bundle.zip", byteArrayOf(0x50, 0x4B, 3, 4)), "bundle.zip"))
        assertEquals(RescueKind.DOCUMENT, RescueBytes.detectKind(write("doc.pdf", "%PDF-1.4\n".toByteArray()), "doc.pdf"))
    }

    @Test
    fun `extension fallback when header destroyed`() {
        val garbage = ByteArray(64) { (it * 13 and 0xFF).toByte() }
        assertEquals(RescueKind.TEXT, RescueBytes.detectKind(write("notes.txt", garbage), "notes.txt"))
        assertEquals(RescueKind.AUDIO, RescueBytes.detectKind(write("song.mp3", garbage), "song.mp3"))
        assertEquals(RescueKind.VIDEO, RescueBytes.detectKind(write("clip.mkv", garbage), "clip.mkv"))
        assertEquals(RescueKind.UNKNOWN, RescueBytes.detectKind(write("mystery.xyz", garbage), "mystery.xyz"))
    }
}
