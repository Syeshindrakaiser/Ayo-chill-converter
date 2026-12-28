package com.example.rescue

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Streaming ZIP walk: entries are copied one at a time through [EntrySink] and
 * never held as one big archive in memory. Used for valid ZIPs, APKs and OOXML
 * containers; the damaged-central-directory path uses [ZipRawScan].
 */
internal object ZipRepackCore {

    interface EntrySink {
        fun entry(name: String, bytes: ByteArray, partial: Boolean)
        fun log(message: String)
    }

    /** @return number of entries handed to the sink. */
    fun walkValidZip(
        input: InputStream,
        sink: EntrySink,
        maxEntryBytes: Int = RescueLimits.MAX_ARCHIVE_ENTRY_BYTES.toInt()
    ): Int {
        var count = 0
        ZipInputStream(input.buffered(RescueLimits.BUFFER)).use { zis ->
            while (true) {
                val entry = runCatching { zis.nextEntry }.getOrNull() ?: break
                if (entry.isDirectory) continue
                val buffer = ByteArray(RescueLimits.BUFFER)
                val out = ByteArrayOutputStream(RescueLimits.BUFFER)
                var total = 0
                var partial = false
                while (true) {
                    val r = zis.read(buffer)
                    if (r < 0) break
                    total += r
                    if (total > maxEntryBytes) { partial = true; break }
                    out.write(buffer, 0, r)
                }
                sink.entry(entry.name, out.toByteArray(), partial)
                count++
            }
        }
        return count
    }
}
