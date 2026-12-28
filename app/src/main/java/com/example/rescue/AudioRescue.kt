package com.example.rescue

import com.example.rescue.ByteFacts.hasPrefix
import com.example.converter.OutputFileRef
import com.example.converter.OutputStorage
import java.io.BufferedInputStream

/**
 * Audio rescue, RAM-conscious:
 *  - MP3 / AAC frame scans run on a capped head buffer; valid frames are written
 *    out without buffering the whole file;
 *  - WAV rebuilds a correct PCM header and streams sample bytes from disk in
 *    64 KB chunks (zeroed/corrupt regions remain as silence);
 *  - OGG/FLAC keep the recoverable prefix; embedded JPEG covers are extracted.
 */
internal object AudioRescue {

    private val JPEG_SOI = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
    private val JPEG_EOI = byteArrayOf(0xFF.toByte(), 0xD9.toByte())

    fun rescue(ref: FileRef, storage: OutputStorage, treeUri: String?): EngineResult {
        val lines = mutableListOf<String>()
        val outputs = mutableListOf<SalvagedOutput>()
        val head = RescueBytes.headCapped(ref.file, RescueLimits.MAX_AUDIO_SCAN_BYTES)
        val total = ref.file.length().coerceAtLeast(1L)
        var kept = 0L

        val mp3 = Mp3FrameScanner.scan(head)
        val aac = AdtsAacScanner.scan(head)
        val fmt = WaveRepair.parseFmt(head)

        when {
            mp3.keptBytes >= 400 -> {
                val out: OutputFileRef = storage.writeUniqueFile(
                    ref.stem, "mp3", "audio/mpeg", treeUri
                ) { it.write(mp3.bytes) }
                outputs += SalvagedOutput("Salvaged MP3 frames", out.fileName, out.uri, out.mimeType, out.sizeBytes)
                kept = mp3.keptBytes.toLong()
                lines += RescueLog.line("MP3 frames kept: ${mp3.frameCount} frames, $kept bytes")
            }
            aac.frameCount > 0 && (head.size > 1 && head[0] == 0xFF.toByte()) -> {
                val out: OutputFileRef = storage.writeUniqueFile(
                    ref.stem, "aac", "audio/aac", treeUri
                ) { it.write(aac.bytes) }
                outputs += SalvagedOutput("Salvaged AAC frames", out.fileName, out.uri, out.mimeType, out.sizeBytes)
                kept = aac.keptBytes.toLong()
                lines += RescueLog.line("AAC frames kept: ${aac.frameCount} frames")
            }
            fmt != null -> {
                var copied = 0L
                val out: OutputFileRef = storage.writeUniqueFile(
                    ref.stem, "wav", "audio/wav", treeUri
                ) { stream ->
                    val header = WaveRepair.buildHeader(fmt.channels, fmt.sampleRate, fmt.bitsPerSample, 0)
                    // Size placeholder; players tolerate a slightly large data chunk.
                    stream.write(header)
                    BufferedInputStream(ref.file.inputStream(), RescueLimits.BUFFER).use { input ->
                        skipFully(input, fmt.pcmOffset.toLong())
                        val buf = ByteArray(RescueLimits.BUFFER)
                        val cap = RescueLimits.MAX_AUDIO_SCAN_BYTES
                        while (copied < cap) {
                            val r = input.read(buf)
                            if (r < 0) break
                            stream.write(buf, 0, r); copied += r
                        }
                    }
                    stream.flush()
                }
                outputs += SalvagedOutput("Rebuilt WAV", out.fileName, out.uri, out.mimeType, out.sizeBytes)
                kept = copied
                lines += RescueLog.line("WAV rebuilt: ${fmt.channels}ch @ ${fmt.sampleRate} Hz, $copied PCM bytes")
            }
            head.hasPrefix("OggS".toByteArray()) -> {
                val out: OutputFileRef = storage.writeUniqueFile(
                    ref.stem, "ogg", "audio/ogg", treeUri
                ) { it.write(head) }
                outputs += SalvagedOutput("Salvaged OGG prefix", out.fileName, out.uri, out.mimeType, out.sizeBytes)
                kept = head.size.toLong()
                lines += RescueLog.line("OGG recoverable prefix kept")
            }
            head.hasPrefix("fLaC".toByteArray()) -> {
                val out: OutputFileRef = storage.writeUniqueFile(
                    ref.stem, "flac", "audio/flac", treeUri
                ) { it.write(head) }
                outputs += SalvagedOutput("FLAC metadata prefix", out.fileName, out.uri, out.mimeType, out.sizeBytes)
                kept = head.size.toLong()
                lines += RescueLog.line("FLAC metadata prefix kept")
            }
            else -> lines += RescueLog.line("No standard audio container header; scanning covers/text")
        }

        // Embedded cover pictures from the capped head.
        var covers = 0
        for (so in ByteFacts.indexOfAll(head, JPEG_SOI)) {
            if (covers >= 3) break
            val rel = ByteFacts.lastIndexOfSig(head.copyOfRange(so, head.size), JPEG_EOI)
            if (rel < 0) continue
            val seg = head.copyOfRange(so, so + rel + JPEG_EOI.size)
            val out = storage.writeUniqueFile("${ref.stem}_cover${covers + 1}", "jpg", "image/jpeg", treeUri) { it.write(seg) }
            outputs += SalvagedOutput("Cover picture ${covers + 1}", out.fileName, out.uri, out.mimeType, out.sizeBytes)
            covers++
        }

        if (outputs.isEmpty()) {
            val text = RescueBytes.readableText(head)
            if (text.length > 40) {
                val out = storage.writeUniqueFile(ref.stem, "txt", "text/plain", treeUri) { it.write(text.toByteArray()) }
                outputs += SalvagedOutput("Recovered metadata text", out.fileName, out.uri, out.mimeType, out.sizeBytes)
            }
            return EngineResult(
                outputs, 0.03,
                lines + RescueLog.line("No playable audio frames survived"),
                "No playable audio frames survived; a cover or metadata snippet may be attached."
            )
        }

        val fraction = (kept.toDouble() / total).coerceIn(0.02, 1.0)
        val note = if (fraction < 0.5) "Corrupt frames were skipped; gaps play as silence." else ""
        return EngineResult(outputs, fraction, lines, note)
    }

    private fun skipFully(input: java.io.InputStream, bytes: Long) {
        var remaining = bytes
        while (remaining > 0) {
            val r = input.skip(remaining)
            if (r <= 0) break
            remaining -= r
        }
    }
}
