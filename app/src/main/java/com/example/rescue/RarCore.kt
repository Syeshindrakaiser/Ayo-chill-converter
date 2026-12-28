package com.example.rescue

import com.github.junrar.Archive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream

/**
 * RAR salvage on top of junrar [Archive]. The archive object reads the file
 * from disk; only the current entry passes through a bounded stream, never the
 * whole container. A failed entry (damaged block, unsupported compression,
 * cap reached) is reported as `partial = true` and the walk continues while
 * junrar can hand over the next header.
 */
internal object RarCore {

    fun walk(
        file: File,
        sink: ZipRepackCore.EntrySink,
        maxEntryBytes: Int = RescueLimits.MAX_ARCHIVE_ENTRY_BYTES.toInt()
    ): Int {
        val archive = runCatching { Archive(file) }.getOrNull() ?: run {
            // Byte 6 of the signature is 1 for RAR5, which junrar cannot read
            val head = ByteArray(8)
            runCatching { file.inputStream().use { it.read(head) } }
            sink.log(if (head[6] == 1.toByte()) "This is a RAR5 file. This app can't open RAR5 yet."
                else "RAR container could not be opened")
            return 0
        }
        var count = 0
        try {
            var header = runCatching { archive.nextFileHeader() }.getOrNull()
            while (header != null) {
                if (!header.isDirectory) {
                    val name = header.fileNameString
                    val out = ByteArrayOutputStream(RescueLimits.BUFFER)
                    val bounded = BoundedStream(out, maxEntryBytes) {
                        sink.log("RAR entry capped at ${maxEntryBytes / (1024 * 1024)} MB: $name")
                    }
                    val ok = runCatching { archive.extractFile(header, bounded) }.isSuccess
                    sink.entry(name, out.toByteArray(), !ok || bounded.limited)
                    count++
                }
                header = runCatching { archive.nextFileHeader() }.getOrNull() ?: break
            }
        } finally {
            runCatching { archive.close() }
        }
        return count
    }

    /** Drops bytes past [limit] instead of letting one entry exhaust heap. */
    private class BoundedStream(
        private val out: ByteArrayOutputStream,
        private val limit: Int,
        private val onLimit: () -> Unit
    ) : OutputStream() {
        var limited = false
            private set
        private var total = 0

        override fun write(b: Int) {
            if (limited) return
            if (total >= limit) {
                limited = true
                onLimit()
                return
            }
            out.write(b)
            total++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (limited) return
            val room = limit - total
            if (room <= 0) {
                limited = true
                onLimit()
                return
            }
            val take = minOf(len, room)
            out.write(b, off, take)
            total += take
            if (take < len) {
                limited = true
                onLimit()
            }
        }
    }
}
