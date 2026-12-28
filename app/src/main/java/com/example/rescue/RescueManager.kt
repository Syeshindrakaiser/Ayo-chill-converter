package com.example.rescue

import android.content.Context
import android.net.Uri
import com.example.converter.OutputStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Entry point for the offline File Rescue feature.
 *
 * The picked Uri is streamed into cache (the original bytes are never modified);
 * [RescueBytes.detectKind] reads only 16 bytes; each engine runs on
 * [Dispatchers.IO] and writes through [OutputStorage]. No network permission and
 * no cloud call is used anywhere in this package.
 */
object RescueManager {

    private val JPEG_SOI = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
    private val JPEG_EOI = byteArrayOf(0xFF.toByte(), 0xD9.toByte())

    suspend fun run(
        context: Context,
        uri: Uri,
        customTreeUri: String?,
        onLog: (String) -> Unit,
        onFraction: (Double) -> Unit
    ): RescueReport = withContext(Dispatchers.IO) {
        val name = RescueBytes.displayName(context, uri).ifBlank { "broken_file" }
        val src = RescueBytes.copyToCache(context, uri, "rescue")
        val stem = name.substringBeforeLast('.')
            .replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "rescued" }
        val ref = FileRef(src, stem, name, uri, src.length())
        val storage = OutputStorage(context.applicationContext)

        val kind = RescueBytes.detectKind(src, name)
        onLog(RescueLog.line("Format detected: ${kind.label}"))
        onLog(RescueLog.line("Size: " + "%.1f KB".format(src.length() / 1024.0)))

        val result = when (kind) {
            RescueKind.IMAGE -> ImageRescue.rescue(context.applicationContext, ref, storage, customTreeUri)
            RescueKind.AUDIO -> AudioRescue.rescue(ref, storage, customTreeUri)
            RescueKind.VIDEO -> VideoRescue.rescue(context.applicationContext, ref, storage, customTreeUri)
            RescueKind.ARCHIVE -> ArchiveRescue.rescue(ref, storage, customTreeUri)
            RescueKind.DOCUMENT -> DocumentRescue.rescue(context.applicationContext, ref, storage, customTreeUri)
            RescueKind.TEXT -> TextRescue.rescue(ref, storage, customTreeUri)
            RescueKind.UNKNOWN -> genericSalvage(ref, storage, customTreeUri)
        }

        result.lines.forEach(onLog)
        onFraction(result.fraction.coerceIn(0.0, 1.0))
        RescueReport(
            kind = kind,
            originalName = name,
            originalSizeBytes = src.length(),
            salvagedFraction = result.fraction,
            logLines = result.lines,
            outputs = result.outputs,
            note = result.note
        )
    }

    /** Unknown type: recover embedded pictures from a capped head and readable text. */
    private fun genericSalvage(ref: FileRef, storage: OutputStorage, treeUri: String?): EngineResult {
        val lines = mutableListOf<String>()
        val outputs = mutableListOf<SalvagedOutput>()
        val head = RescueBytes.headCapped(ref.file, RescueLimits.MAX_IMAGE_SCAN_BYTES)

        var pics = 0
        for (so in ByteFacts.indexOfAll(head, JPEG_SOI).take(4)) {
            val rel = ByteFacts.lastIndexOfSig(head.copyOfRange(so, head.size), JPEG_EOI)
            if (rel < 0) continue
            val payload = head.copyOfRange(so, so + rel + JPEG_EOI.size)
            val out = storage.writeUniqueFile("${ref.stem}_pic${pics + 1}", "jpg", "image/jpeg", treeUri) { it.write(payload) }
            outputs += SalvagedOutput("Embedded picture ${pics + 1}", out.fileName, out.uri, out.mimeType, out.sizeBytes)
            pics++
        }
        if (pics > 0) lines += RescueLog.line("Pictures recovered: $pics")

        val text = RescueBytes.readableText(head)
        if (text.length > 40) {
            val out = storage.writeUniqueFile(ref.stem, "txt", "text/plain", treeUri) { it.write(text.toByteArray()) }
            outputs += SalvagedOutput("Readable text", out.fileName, out.uri, out.mimeType, out.sizeBytes)
            lines += RescueLog.line("Readable text recovered")
        }
        if (outputs.isEmpty()) lines += RescueLog.line("Nothing recoverable in this file")
        return EngineResult(
            outputs,
            if (outputs.isEmpty()) 0.0 else 0.2,
            lines,
            if (outputs.isEmpty()) "Format not recognized and no content could be recovered." else "Best-effort salvage only."
        )
    }
}
