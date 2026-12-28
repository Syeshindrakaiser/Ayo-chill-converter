package com.example.rescue

import org.junit.Assert.assertEquals
import org.junit.Test

/** Pure classification tests for [ArchiveDetect]; no Android classes needed. */
class ArchiveDetectTest {

    private fun hdr(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

    @Test
    fun `rar v4 magic classifies as RAR`() {
        assertEquals(ArchiveSubKind.RAR,
            ArchiveDetect.detect(hdr(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00), "lost.rar"))
    }

    @Test
    fun `rar v5 magic classifies as RAR`() {
        assertEquals(ArchiveSubKind.RAR,
            ArchiveDetect.detect(hdr(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00), "lost.rar"))
    }

    @Test
    fun `seven z magic classifies as SEVEN_Z`() {
        assertEquals(ArchiveSubKind.SEVEN_Z,
            ArchiveDetect.detect(hdr(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C), "packed.7z"))
    }

    @Test
    fun `plain gzip magic classifies as GZIP`() {
        assertEquals(ArchiveSubKind.GZIP,
            ArchiveDetect.detect(hdr(0x1F, 0x8B, 0x08, 0x00), "dump.gz"))
    }

    @Test
    fun `gzip magic with tar gz name classifies as TAR_GZ`() {
        assertEquals(ArchiveSubKind.TAR_GZ,
            ArchiveDetect.detect(hdr(0x1F, 0x8B, 0x08, 0x00), "bundle.tar.gz"))
    }

    @Test
    fun `ustar magic at offset 257 classifies as TAR`() {
        val head = ByteArray(512)
        "ustar".forEachIndexed { i, c -> head[257 + i] = c.code.toByte() }
        assertEquals(ArchiveSubKind.TAR, ArchiveDetect.detect(head, "bundle.tar"))
    }

    @Test
    fun `zip local header classifies as ZIP`() {
        assertEquals(ArchiveSubKind.ZIP,
            ArchiveDetect.detect(hdr(0x50, 0x4B, 0x03, 0x04), "app.apk"))
    }

    @Test
    fun `extension fallback works when header is destroyed`() {
        val empty = ByteArray(0)
        assertEquals(ArchiveSubKind.RAR, ArchiveDetect.detect(empty, "lost.rar"))
        assertEquals(ArchiveSubKind.SEVEN_Z, ArchiveDetect.detect(empty, "lost.7z"))
        assertEquals(ArchiveSubKind.TAR, ArchiveDetect.detect(empty, "lost.tar"))
        assertEquals(ArchiveSubKind.TAR_GZ, ArchiveDetect.detect(empty, "lost.tgz"))
        assertEquals(ArchiveSubKind.GZIP, ArchiveDetect.detect(empty, "lost.gz"))
        assertEquals(ArchiveSubKind.ZIP, ArchiveDetect.detect(empty, "lost.zip"))
        assertEquals(ArchiveSubKind.UNKNOWN, ArchiveDetect.detect(empty, "lost.dat"))
    }
}
