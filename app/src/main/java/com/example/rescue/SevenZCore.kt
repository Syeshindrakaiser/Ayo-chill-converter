package com.example.rescue

import org.apache.commons.compress.archivers.sevenz.SevenZFile
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * 7-Zip salvage on top of commons-compress [SevenZFile], which opens the file
 * with random access rather than reading it whole. Each entry is streamed into a
 * capped [ByteArrayOutputStream]; an entry that fails to open or read after the
 * header was listed is handed to the sink as an empty `partial` entry so the
 * report still names it.
 */
internal object SevenZCore {

    fun walk(
        file: File,
        sink: ZipRepackCore.EntrySink,
        maxEntryBytes: Int = RescueLimits.MAX_ARCHIVE_ENTRY_BYTES.toInt()
    ): Int {
        val archive = runCatching { SevenZFile.builder().setFile(file).get() }
            .getOrNull() ?: run {
                sink.log("7-Zip container could not be opened")
                return 0
            }
        var count = 0
        try {
            for (entry in archive.entries) {
                if (entry.isDirectory) continue
                val payload: ByteArray
                var partial = false
                val opened = runCatching { archive.getInputStream(entry) }.getOrNull()
                if (opened == null) {
                    sink.entry(entry.name, ByteArray(0), true)
                    count++
                    continue
                }
                opened.use { input ->
                    val buffer = ByteArray(RescueLimits.BUFFER)
                    val out = ByteArrayOutputStream(RescueLimits.BUFFER)
                    var total = 0
                    while (true) {
                        val read = runCatching { input.read(buffer) }
                            .onFailure { partial = true }
                            .getOrNull() ?: break
                        if (read < 0) break
                        total += read
                        if (total > maxEntryBytes) {
                            partial = true
                            break
                        }
                        out.write(buffer, 0, read)
                    }
                    payload = out.toByteArray()
                }
                sink.entry(entry.name, payload, partial)
                count++
            }
        } finally {
            runCatching { archive.close() }
        }
        return count
    }
}
