package com.example.rescue

import com.example.converter.OutputFileRef
import com.example.converter.OutputStorage
import java.io.FileInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Archive rescue dispatcher (ZIP/JAR/APK/OOXML, RAR, 7-Zip, TAR, TAR.GZ, gzip).
 *
 * Memory rules:
 *  - ZIP streams entry-by-entry through [ZipRepackCore]; damaged central
 *    directories fall back to [ZipRawScan] over a capped 64 MB head;
 *  - RAR uses junrar with a bounded per-entry stream ([RarCore]);
 *  - 7-Zip opens with random access and streams entries ([SevenZCore]);
 *  - TAR / TAR.GZ stream through commons-compress ([TarCore]);
 *  - plain gzip decompresses straight into the output stream ([TarCore.gunzip]);
 *  - survivors are repacked into one clean ZIP while streaming; no container
 *    ever exists as one whole-file byte array.
 */
internal object ArchiveRescue {

    fun rescue(ref: FileRef, storage: OutputStorage, treeUri: String?): EngineResult {
        val lines = mutableListOf<String>()
        val entries = mutableListOf<Pair<String, Boolean>>()
        val head = RescueBytes.headCapped(ref.file, 16)
        val sub = ArchiveDetect.detect(head, ref.originalName)
        lines += RescueLog.line("Archive subtype: ${sub.label}")

        if (sub == ArchiveSubKind.GZIP) {
            return gzipOnlyRescue(ref, storage, treeUri, lines)
        }

        val cap = RescueLimits.MAX_ARCHIVE_ENTRY_BYTES.toInt()
        val refOut: OutputFileRef = storage.writeUniqueFile(
            ref.stem, "zip", "application/zip", treeUri
        ) { stream ->
            ZipOutputStream(stream.buffered(RescueLimits.BUFFER)).use { zos ->
                val sink = object : ZipRepackCore.EntrySink {
                    override fun entry(name: String, bytes: ByteArray, partial: Boolean) {
                        val safe = name.replace('\\', '/').removePrefix("/")
                            .replace("..", "_").ifBlank { "file" }
                        val finalName =
                            if (partial && !safe.endsWith(".broken.bin")) "$safe.broken.bin" else safe
                        runCatching {
                            zos.putNextEntry(ZipEntry(finalName))
                            if (bytes.isNotEmpty()) zos.write(bytes)
                            zos.closeEntry()
                        }.onFailure { lines += RescueLog.line("Skipped while repacking: $finalName") }
                        entries += finalName to partial
                    }
                    override fun log(message: String) { lines += RescueLog.line(message) }
                }

                var count = when (sub) {
                    ArchiveSubKind.ZIP -> runCatching {
                        ZipRepackCore.walkValidZip(FileInputStream(ref.file), sink, cap)
                    }.onFailure { lines += RescueLog.line("ZIP walk failed: ${it.message}") }
                        .getOrDefault(0).also { lines += RescueLog.line("Streamed ZIP entries: $it") }

                    ArchiveSubKind.RAR -> runCatching { RarCore.walk(ref.file, sink, cap) }
                        .onFailure { lines += RescueLog.line("RAR walk failed: ${it.message}") }
                        .getOrDefault(0)
                        .also { lines += RescueLog.line("Streamed RAR entries: $it") }

                    ArchiveSubKind.SEVEN_Z -> runCatching { SevenZCore.walk(ref.file, sink, cap) }
                        .onFailure { lines += RescueLog.line("7-Zip walk failed: ${it.message}") }
                        .getOrDefault(0)
                        .also { lines += RescueLog.line("Streamed 7-Zip entries: $it") }

                    ArchiveSubKind.TAR -> runCatching {
                        FileInputStream(ref.file).use { TarCore.walkTar(it, sink, cap) }
                    }.onFailure { lines += RescueLog.line("TAR walk failed: ${it.message}") }
                        .getOrDefault(0)
                        .also { lines += RescueLog.line("Streamed TAR entries: $it") }

                    ArchiveSubKind.TAR_GZ -> runCatching {
                        FileInputStream(ref.file).use { TarCore.walkTarGz(it, sink, cap) }
                    }.onFailure { lines += RescueLog.line("TAR.GZ walk failed: ${it.message}") }
                        .getOrDefault(0)
                        .also { lines += RescueLog.line("Streamed TAR.GZ entries: $it") }

                    ArchiveSubKind.GZIP, ArchiveSubKind.UNKNOWN -> 0.also {
                        lines += RescueLog.line("Subtype not repacked directly; scanning readable content")
                    }
                }

                if (sub == ArchiveSubKind.ZIP && count == 0) {
                    val rawHead = RescueBytes.headCapped(ref.file, RescueLimits.MAX_ARCHIVE_SCAN_BYTES)
                    val raw = ZipRawScan.scan(rawHead)
                    raw.forEach { sink.entry(it.name, it.payload, it.partial) }
                    lines += RescueLog.line("Raw PK header scan recovered ${raw.size} entries")
                    count = raw.size
                }

                if (count == 0 && sub != ArchiveSubKind.ZIP) {
                    val rawHead = RescueBytes.headCapped(ref.file, RescueLimits.MAX_ARCHIVE_SCAN_BYTES)
                    val text = RescueBytes.readableText(rawHead)
                    if (text.length > 40) {
                        sink.entry("extracted_text.txt", text.toByteArray(Charsets.UTF_8), false)
                        lines += RescueLog.line("Kept readable text found in the damaged archive")
                    }
                }

                zos.putNextEntry(ZipEntry("RESCUE_REPORT.txt"))
                zos.write(buildReport(ref.originalName, entries, sub.label).toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }

        if (entries.isEmpty()) {
            val rawHead = RescueBytes.headCapped(ref.file, RescueLimits.MAX_ARCHIVE_SCAN_BYTES)
            val text = RescueBytes.readableText(rawHead)
            val finalOutputs = if (text.isBlank()) emptyList() else {
                val out = storage.writeUniqueFile(ref.stem, "txt", "text/plain", treeUri) {
                    it.write(text.toByteArray(Charsets.UTF_8))
                }
                listOf(SalvagedOutput("Recovered readable text", out.fileName, out.uri, out.mimeType, out.sizeBytes))
            }
            return EngineResult(
                finalOutputs, 0.02,
                lines + RescueLog.line("No archive entry survived"),
                "Archive index and entries were too damaged; readable text was kept."
            )
        }

        val partials = entries.count { it.second }
        val note = buildString {
            append("Recovered entries were repacked into a clean ZIP.")
            if (partials > 0) append(" $partials entr(ies) are partial `.broken.bin` payloads.")
            append(" Bytes absent from the original cannot be reconstructed.")
        }
        val fraction = (entries.size.coerceAtMost(64).toDouble() / 64.0).coerceIn(0.05, 1.0)
        return EngineResult(
            listOf(SalvagedOutput("Rebuilt archive", refOut.fileName, refOut.uri, refOut.mimeType, refOut.sizeBytes)),
            fraction, lines, note
        )
    }

    /** Plain gzip: decompress the stream itself; there is no entry table to repack. */
    private fun gzipOnlyRescue(
        ref: FileRef,
        storage: OutputStorage,
        treeUri: String?,
        lines: MutableList<String>
    ): EngineResult {
        val stripped = ref.originalName.removeSuffix(".gz").removeSuffix(".gzip")
        val outExt = RescueBytes.extension(stripped).ifBlank { "bin" }
        var truncated = false
        var bytes = 0L

        val outRef = runCatching {
            storage.writeUniqueFile(ref.stem, outExt, "application/octet-stream", treeUri) { output ->
                FileInputStream(ref.file).use { input ->
                    val res = TarCore.gunzip(input, output.buffered(RescueLimits.BUFFER))
                    truncated = res.truncated
                    bytes = res.bytes
                }
            }
        }.getOrNull()

        if (outRef == null || bytes == 0L) {
            val rawHead = RescueBytes.headCapped(ref.file, RescueLimits.MAX_ARCHIVE_SCAN_BYTES)
            val text = RescueBytes.readableText(rawHead)
            val outputs = if (text.isBlank()) emptyList() else listOf(
                storage.writeUniqueFile(ref.stem, "txt", "text/plain", treeUri) { o -> o.write(text.toByteArray()) }.let {
                    SalvagedOutput("Recovered readable text", it.fileName, it.uri, it.mimeType, it.sizeBytes)
                }
            )
            return EngineResult(
                outputs, 0.02,
                lines + RescueLog.line("gzip payload was empty or unreadable"),
                "gzip stream was too damaged to decompress; readable text was kept."
            )
        }

        lines += RescueLog.line("Decompressed bytes: $bytes")
        if (truncated) lines += RescueLog.line("Stream was damaged; output ends at the last intact byte")
        val outputs = listOf(
            SalvagedOutput(
                if (truncated) "Partially decompressed file" else "Decompressed file",
                outRef.fileName, outRef.uri, outRef.mimeType, outRef.sizeBytes,
                openable = !truncated
            )
        )
        val note = if (truncated)
            "The gzip stream was damaged; the intact prefix was kept and missing bytes cannot be rebuilt."
        else "gzip payload decompressed and saved."
        return EngineResult(outputs, if (truncated) 0.45 else 0.8, lines, note)
    }

    private fun buildReport(
        original: String,
        entries: List<Pair<String, Boolean>>,
        subtypeLabel: String
    ): String = buildString {
        appendLine("FILE RESCUE REPORT")
        appendLine("Source: $original")
        appendLine("Subtype: $subtypeLabel")
        appendLine("Recovered entries: ${entries.size}")
        appendLine()
        entries.forEachIndexed { i, (name, partial) ->
            appendLine("%02d. %s%s".format(i + 1, name, if (partial) "  [PARTIAL]" else ""))
        }
        appendLine()
        appendLine("Only bytes that existed in the damaged file were kept; missing parts")
        appendLine("cannot be reconstructed offline.")
    }
}
