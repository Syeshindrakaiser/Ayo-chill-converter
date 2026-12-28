package com.example.rescue

import com.example.converter.OutputStorage

/** Plain-text / CSV / log rescue: bounded head scan, printable runs kept as UTF-8. */
internal object TextRescue {

    fun rescue(ref: FileRef, storage: OutputStorage, treeUri: String?): EngineResult {
        val head = RescueBytes.headCapped(ref.file, RescueLimits.MAX_TEXT_SCAN_BYTES)
        val lines = mutableListOf(RescueLog.line("Scanned ${head.size / 1024} KB for readable text"))
        val text = RescueBytes.readableText(head)
        if (text.isBlank()) {
            return EngineResult(emptyList(), 0.0, lines + RescueLog.line("No readable text found"), "No text content survived.")
        }
        val out = storage.writeUniqueFile(ref.stem, "txt", "text/plain", treeUri) {
            it.write(text.toByteArray(Charsets.UTF_8))
        }
        lines += RescueLog.line("Readable text saved: ${text.length} chars")
        val ratio = (text.length.toDouble() / head.size.coerceAtLeast(1)).coerceIn(0.05, 1.0)
        return EngineResult(
            listOf(SalvagedOutput("Recovered text", out.fileName, out.uri, out.mimeType, out.sizeBytes)),
            ratio, lines, ""
        )
    }
}
