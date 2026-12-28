package com.example.rescue

import java.io.ByteArrayOutputStream
import java.util.zip.Inflater

/**
 * Pure fallback for ZIP/JAR/APK/DOCX files whose central directory (and data
 * descriptors) are gone: scan raw `PK\x03\x04` local-file headers and recover
 * whatever entry bytes are present. Partial/inflatable-failed entries are kept
 * as `*.broken.bin` rather than discarded. No Android imports.
 */
internal object ZipRawScan {

    data class RawEntry(val name: String, val payload: ByteArray, val partial: Boolean)

    private val LOCAL = byteArrayOf(0x50, 0x4B, 0x03, 0x04)
    private val DESCRIPTOR = byteArrayOf(0x50, 0x4B, 0x07, 0x08)

    private fun le16(b: ByteArray, at: Int) =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun le32(b: ByteArray, at: Int) =
        le16(b, at) or (le16(b, at + 2) shl 16)

    fun scan(data: ByteArray, maxEntryBytes: Int = RescueLimits.MAX_ARCHIVE_ENTRY_BYTES.toInt()): List<RawEntry> {
        val entries = ArrayList<RawEntry>()
        val positions = ByteFacts.indexOfAll(data, LOCAL)
        for (off in positions) {
            if (off + 30 > data.size) break
            val method = le16(data, off + 8)
            val csize = le32(data, off + 18)
            val nameLen = le16(data, off + 26)
            val extraLen = le16(data, off + 28)
            if (nameLen <= 0 || off + 30 + nameLen + extraLen > data.size) continue
            val name = String(data, off + 30, nameLen, Charsets.UTF_8)
            val start = off + 30 + nameLen + extraLen

            val raw: ByteArray = when {
                csize > 0 && start + csize <= data.size -> data.copyOfRange(start, start + csize)
                else -> {
                    val next = positions.firstOrNull { it > start } ?: data.size
                    var end = next
                    val rel = ByteFacts.lastIndexOfSig(data.copyOfRange(start, end), DESCRIPTOR)
                    if (rel >= 0) end = start + rel
                    data.copyOfRange(start, end.coerceAtMost(data.size))
                }
            }
            if (raw.isEmpty()) continue

            try {
                if (method == 8) {
                    val inflater = Inflater(true)
                    inflater.setInput(raw)
                    val out = ByteArrayOutputStream(raw.size * 4)
                    val buf = ByteArray(8192)
                    while (!inflater.finished() && !inflater.needsInput()) {
                        val r = inflater.inflate(buf)
                        if (r <= 0) break
                        out.write(buf, 0, r)
                        if (out.size() > maxEntryBytes) throw IllegalStateException("entry over memory cap")
                    }
                    if (!inflater.finished() || out.size() == 0) throw IllegalStateException("incomplete deflate")
                    entries += RawEntry(name, out.toByteArray(), partial = false)
                } else {
                    entries += RawEntry(name, raw.copyOf(raw.size.coerceAtMost(maxEntryBytes)), partial = raw.size > maxEntryBytes)
                }
            } catch (e: Exception) {
                entries += RawEntry("$name.broken.bin", raw.copyOf(raw.size.coerceAtMost(maxEntryBytes)), partial = true)
            }
        }
        return entries
    }
}
