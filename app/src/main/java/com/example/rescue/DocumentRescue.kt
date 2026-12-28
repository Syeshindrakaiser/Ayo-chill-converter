package com.example.rescue

import com.example.rescue.ByteFacts.hasPrefix
import android.content.Context
import com.example.converter.OutputStorage
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument

/**
 * Document rescue:
 *  - PDF: init tom-roush PDFBox once, stream-load the document and re-save;
 *    on failure keep the [PdfRepair] trailer-repaired capped bytes;
 *  - DOCX/XLSX/PPTX/ODF (ZIP families): delegate to [ArchiveRescue], then keep
 *    readable text;
 *  - legacy OLE / unknown documents: embedded pictures + readable text.
 * No whole-file byte array for successful PDFs; the repair fallback is capped.
 */
internal object DocumentRescue {

    private val JPEG_SOI = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
    private val JPEG_EOI = byteArrayOf(0xFF.toByte(), 0xD9.toByte())

    private val officeZipExt = setOf("docx", "xlsx", "pptx", "odt", "ods", "odp")

    fun rescue(context: Context, ref: FileRef, storage: OutputStorage, treeUri: String?): EngineResult {
        val lines = mutableListOf<String>()
        val outputs = mutableListOf<SalvagedOutput>()
        val ext = RescueBytes.extension(ref.originalName)
        val head = RescueBytes.headCapped(ref.file, RescueLimits.MAX_PDF_RAW_BYTES)

        when {
            ext == "pdf" || head.hasPrefix("%PDF".toByteArray()) -> {
                runCatching { PDFBoxResourceLoader.init(context.applicationContext) }
                    .onFailure { lines += RescueLog.line("PDFBox init warning: ${it.message}") }

                val saved = runCatching {
                    storage.writeUniqueFile(ref.stem, "pdf", "application/pdf", treeUri) { stream ->
                        ref.file.inputStream().buffered(RescueLimits.BUFFER).use { input ->
                            PDDocument.load(input).use { doc -> doc.save(stream) }
                        }
                    }
                }
                if (saved.isSuccess) {
                    val out = saved.getOrThrow()
                    outputs += SalvagedOutput("Repaired PDF", out.fileName, out.uri, out.mimeType, out.sizeBytes)
                    lines += RescueLog.line("PDF parsed and re-saved by PDFBox")
                } else {
                    val repaired = PdfRepair.appendTrailer(head)
                    val out = storage.writeUniqueFile(ref.stem, "pdf", "application/pdf", treeUri) { it.write(repaired) }
                    outputs += SalvagedOutput("Trailer-repaired PDF (try viewer)", out.fileName, out.uri, out.mimeType, out.sizeBytes)
                    lines += RescueLog.line("PDFBox could not parse; raw trailer repair kept (${repaired.size / 1024} KB)")
                }
                addPictures(head, storage, treeUri, ref.stem, outputs, lines, 3)
                val text = RescueBytes.readableText(head)
                if (text.length > 40) {
                    val out = storage.writeUniqueFile("${ref.stem}_pdf_text", "txt", "text/plain", treeUri) {
                        it.write(text.toByteArray(Charsets.UTF_8))
                    }
                    outputs += SalvagedOutput("Recovered PDF text", out.fileName, out.uri, out.mimeType, out.sizeBytes)
                }
            }

            ext in officeZipExt -> {
                val arc = ArchiveRescue.rescue(ref, storage, treeUri)
                outputs += arc.outputs
                lines += arc.lines
                val text = RescueBytes.readableText(head)
                if (text.length > 40) {
                    val out = storage.writeUniqueFile("${ref.stem}_document_text", "txt", "text/plain", treeUri) {
                        it.write(text.toByteArray(Charsets.UTF_8))
                    }
                    outputs += SalvagedOutput("Recovered document text", out.fileName, out.uri, out.mimeType, out.sizeBytes)
                    lines += RescueLog.line("Readable text recovered: ${text.length} chars")
                }
            }

            head.size >= 4 && head[0] == 0xD0.toByte() && head[1] == 0xCF.toByte() &&
                head[2] == 0x11.toByte() && head[3] == 0xE0.toByte() -> {
                lines += RescueLog.line("Legacy OLE document: extracting pictures and text")
                addPictures(head, storage, treeUri, ref.stem, outputs, lines, 3)
                val text = RescueBytes.readableText(head)
                if (text.length > 40) {
                    val out = storage.writeUniqueFile("${ref.stem}_ole_text", "txt", "text/plain", treeUri) {
                        it.write(text.toByteArray(Charsets.UTF_8))
                    }
                    outputs += SalvagedOutput("Recovered legacy text", out.fileName, out.uri, out.mimeType, out.sizeBytes)
                }
            }

            else -> {
                val text = RescueBytes.readableText(head)
                if (text.isNotBlank()) {
                    val out = storage.writeUniqueFile("${ref.stem}_document_text", "txt", "text/plain", treeUri) {
                        it.write(text.toByteArray(Charsets.UTF_8))
                    }
                    outputs += SalvagedOutput("Recovered text", out.fileName, out.uri, out.mimeType, out.sizeBytes)
                }
                addPictures(head, storage, treeUri, ref.stem, outputs, lines, 3)
            }
        }

        val fraction = when {
            outputs.any { it.mimeType == "application/pdf" } -> 0.75
            outputs.any { it.label.contains("text", true) } -> 0.45
            outputs.isNotEmpty() -> 0.25
            else -> 0.0
        }
        val note = if (outputs.isEmpty()) "Document content was too damaged to recover." else ""
        return EngineResult(outputs, fraction, lines, note)
    }

    private fun addPictures(
        head: ByteArray, storage: OutputStorage, treeUri: String?, stem: String,
        outputs: MutableList<SalvagedOutput>, lines: MutableList<String>, max: Int
    ) {
        var count = 0
        for (so in ByteFacts.indexOfAll(head, JPEG_SOI)) {
            if (count >= max) break
            val rel = ByteFacts.lastIndexOfSig(head.copyOfRange(so, head.size), JPEG_EOI)
            if (rel < 0) continue
            val seg = head.copyOfRange(so, so + rel + JPEG_EOI.size)
            val out = storage.writeUniqueFile("${stem}_docpic${count + 1}", "jpg", "image/jpeg", treeUri) { it.write(seg) }
            outputs += SalvagedOutput("Document picture ${count + 1}", out.fileName, out.uri, out.mimeType, out.sizeBytes)
            count++
        }
        if (count > 0) lines += RescueLog.line("Embedded pictures extracted: $count")
    }
}
