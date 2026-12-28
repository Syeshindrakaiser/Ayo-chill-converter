package com.example.rescue

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import com.example.converter.OutputFileRef
import com.example.converter.OutputStorage
import java.io.File

/**
 * Video rescue, offline and streaming:
 *  - [MediaExtractor] pulls samples one at a time; [MediaMuxer] writes a fresh
 *    playable MP4; corrupt samples are skipped (black/silent gaps in player);
 *  - if no track can be muxed, embedded JPEG pictures are recovered from a
 *    capped head buffer instead of loading the whole file.
 */
internal object VideoRescue {

    fun rescue(context: Context, ref: FileRef, storage: OutputStorage, treeUri: String?): EngineResult {
        val lines = mutableListOf<String>()
        val outputs = mutableListOf<SalvagedOutput>()
        val workDir = File(context.cacheDir, "converted/rescue").apply { mkdirs() }
        val outMp4 = File(workDir, "${ref.stem}_salvaged.mp4")

        var kept = 0L; var total = 0L
        val muxed = runCatching { muxSalvaged(ref.file, outMp4) { k, t, msg -> kept = k; total = t; lines += msg } }

        if (muxed.isSuccess && outMp4.length() > 0) {
            val refOut: OutputFileRef = storage.writeUniqueFile(
                ref.stem, "mp4", "video/mp4", treeUri
            ) { out -> outMp4.inputStream().use { it.copyTo(out, RescueLimits.BUFFER) } }
            outputs += SalvagedOutput("Salvaged playable video", refOut.fileName, refOut.uri, refOut.mimeType, refOut.sizeBytes)
            lines += RescueLog.line("Saved playable MP4 (${refOut.sizeBytes / 1024} KB)")
            outMp4.delete()
            val fraction = if (total > 0) (kept.toDouble() / total).coerceIn(0.02, 1.0) else 0.2
            val note = if (fraction < 0.6) "Broken chunks were skipped; expect short black/silent gaps." else ""
            return EngineResult(outputs, fraction, lines, note)
        }
        lines += RescueLog.line("No muxable track: ${muxed.exceptionOrNull()?.message ?: "unknown"}")
        outMp4.delete()

        val head = RescueBytes.headCapped(ref.file, RescueLimits.MAX_IMAGE_SCAN_BYTES)
        val jpegSoi = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
        val jpegEoi = byteArrayOf(0xFF.toByte(), 0xD9.toByte())
        var pics = 0
        for (so in ByteFacts.indexOfAll(head, jpegSoi).take(4)) {
            val rel = ByteFacts.lastIndexOfSig(head.copyOfRange(so, head.size), jpegEoi)
            if (rel < 0) continue
            val seg = head.copyOfRange(so, so + rel + jpegEoi.size)
            val out = storage.writeUniqueFile("${ref.stem}_frame${pics + 1}", "jpg", "image/jpeg", treeUri) { it.write(seg) }
            outputs += SalvagedOutput("Recovered picture ${pics + 1}", out.fileName, out.uri, out.mimeType, out.sizeBytes)
            pics++
        }
        if (pics > 0) lines += RescueLog.line("Embedded pictures recovered: $pics")

        val fraction = if (outputs.isNotEmpty()) 0.15 else 0.0
        val note = if (outputs.isEmpty()) "The video stream was too damaged; no frame or track survived."
        else "Video could not be rebuilt; embedded pictures were recovered."
        return EngineResult(outputs, fraction, lines, note)
    }

    private fun muxSalvaged(
        src: File, dst: File, progress: (kept: Long, total: Long, message: String) -> Unit
    ) {
        val extractor = MediaExtractor()
        extractor.setDataSource(src.absolutePath)
        val muxer = MediaMuxer(dst.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val map = HashMap<Int, Int>()
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("video/") && !mime.startsWith("audio/")) continue
                runCatching { map[i] = muxer.addTrack(fmt) }
                    .onFailure { progress(0, 0, "Skipped unsupported track $i ($mime)") }
            }
            if (map.isEmpty()) throw IllegalStateException("No playable video/audio track")
            map.keys.forEach { extractor.selectTrack(it) }
            muxer.start()

            val buffers = map.mapValues { entry ->
                val fmt = extractor.getTrackFormat(entry.key)
                val size = fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
                    .coerceIn(64 * 1024, 1024 * 1024)
                java.nio.ByteBuffer.allocate(size)
            }
            val info = MediaCodec.BufferInfo()
            var kept = 0L; var total = 0L
            while (true) {
                val ti = extractor.sampleTrackIndex
                if (ti < 0) break
                total++
                val dstTrack = map[ti]
                if (dstTrack != null) {
                    val buf = buffers[ti]!!
                    val n = extractor.readSampleData(buf, 0)
                    if (n > 0) {
                        info.offset = 0
                        info.size = n
                        info.presentationTimeUs = extractor.sampleTime
                        info.flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                            MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        runCatching { muxer.writeSampleData(dstTrack, buf, info) }
                            .onSuccess { kept++ }
                    }
                }
                if (!extractor.advance()) break
            }
            progress(kept, total, "Samples kept: $kept / $total")
            muxer.stop()
        } finally {
            runCatching { muxer.release() }
            runCatching { extractor.release() }
        }
        if (dst.length() <= 0) throw IllegalStateException("Muxer produced an empty file")
    }
}
