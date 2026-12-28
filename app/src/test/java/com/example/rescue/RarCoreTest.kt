package com.example.rescue

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * [RarCore] safety tests. The app/test classpath has no RAR *writer*, so a
 * happy-path extraction round trip cannot be asserted here; these tests cover
 * the failure surface (opening a non-RAR file, detection by magic).
 */
class RarCoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private class Recorder : ZipRepackCore.EntrySink {
        val entries = mutableListOf<Pair<String, ByteArray>>()
        override fun entry(name: String, bytes: ByteArray, partial: Boolean) {
            entries += name to bytes
        }
        override fun log(message: String) {}
    }

    @Test
    fun `non rar file yields zero entries without throwing`() {
        val file = temp.newFile("not.rar").apply {
            writeBytes("plain text with no rar structure".toByteArray())
        }
        val sink = Recorder()
        assertEquals(0, RarCore.walk(file, sink))
    }

    @Test
    fun `rar magic classifies at archive level`() {
        val head = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00)
        assertEquals(ArchiveSubKind.RAR, ArchiveDetect.detect(head, "lost.rar"))
    }
}
