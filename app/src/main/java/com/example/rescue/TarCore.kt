package com.example.rescue

import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

/** Result of a streaming gunzip; [truncated] marks a damaged or capped output. */
internal data class GunzipResult(val bytes: Long, val truncated: Boolean)

/**
 * TAR / TAR.GZ / gzip salvage. Every entry is copied through a 64 KB buffer and
 * capped at [RescueLimits.MAX_ARCHIVE_ENTRY_BYTES]; entries are never assembled
 * into one archive-sized byte array. A damaged entry stream stops that entry
 * with [ZipRepackCore.EntrySink] flag `partial = true`; earlier entries already
 * handed to the sink are kept.
 */
internal object TarCore {

    /** Walk an uncompressed tar stream. @return entries delivered to the sink. */
    fun walkTar(
        input: InputStream,
        sink: ZipRepackCore.EntrySink,
        maxEntryBytes: Int = RescueLimits.MAX_ARCHIVE_ENTRY_BYTES.toInt()
    ): Int {
        var count = 0
        TarArchiveInputStream(BufferedInputStream(input, RescueLimits.BUFFER)).use { tis ->
            var stop = false
            while (!stop) {
                val entry = runCatching { tis.nextTarEntry }.getOrNull() ?: break
                if (entry.isDirectory) continue
                val (payload, partial) = copyCapped(tis, maxEntryBytes)
                sink.entry(entry.name, payload, partial)
                count++
                if (partial) {
                    sink.log("Tar entry damaged or capped: ${entry.name}")
                    stop = true
                }
            }
        }
        return count
    }

    /** Walk a gzip-compressed tar stream (.tar.gz / .tgz). */
    fun walkTarGz(
        input: InputStream,
        sink: ZipRepackCore.EntrySink,
        maxEntryBytes: Int = RescueLimits.MAX_ARCHIVE_ENTRY_BYTES.toInt()
    ): Int {
        val gz = java.util.zip.GZIPInputStream(BufferedInputStream(input, RescueLimits.BUFFER))
        return walkTar(gz, sink, maxEntryBytes)
    }

    /**
     * Decompress a plain gzip stream straight into [output] (no intermediate
     * archive byte array). [truncated] is true when the stream failed early or
     * hit the safety cap; the intact prefix written so far is still valid.
     */
    fun gunzip(
        input: InputStream,
        output: OutputStream,
        maxBytes: Long = RescueLimits.MAX_ARCHIVE_ENTRY_BYTES
    ): GunzipResult {
        val buffer = ByteArray(RescueLimits.BUFFER)
        var total = 0L
        var truncated = false
        java.util.zip.GZIPInputStream(BufferedInputStream(input, RescueLimits.BUFFER)).use { gz ->
            while (true) {
                val read = runCatching { gz.read(buffer) }
                    .onFailure { truncated = true }
                    .getOrNull() ?: break
                if (read < 0) break
                total += read
                if (total > maxBytes) {
                    truncated = true
                    break
                }
                output.write(buffer, 0, read)
            }
        }
        return GunzipResult(total, truncated)
    }

    private fun copyCapped(input: InputStream, maxEntryBytes: Int): Pair<ByteArray, Boolean> {
        val buffer = ByteArray(RescueLimits.BUFFER)
        val out = ByteArrayOutputStream(RescueLimits.BUFFER)
        var total = 0
        var partial = false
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
        return out.toByteArray() to partial
    }
}
