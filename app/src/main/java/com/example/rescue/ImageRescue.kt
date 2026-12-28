package com.example.rescue

import com.example.rescue.ByteFacts.hasPrefix

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import com.example.converter.OutputFileRef
import com.example.converter.OutputStorage

/**
 * Image rescue, RAM-conscious:
 *  - decode directly from the file with inSampleSize (no full-resolution byte[]);
 *  - truncated JPEGs are repaired only inside a capped head buffer before decode;
 *  - the rebuilt JPEG streams into [OutputStorage] and never sits in a big byte[];
 *  - cut bottom rows are stretched from the last good row; transparency flattens
 *    on white.
 */
internal object ImageRescue {

    private val JPEG_SOI = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
    private val JPEG_EOI = byteArrayOf(0xFF.toByte(), 0xD9.toByte())

    fun rescue(context: Context, ref: FileRef, storage: OutputStorage, treeUri: String?): EngineResult {
        val lines = mutableListOf<String>()
        val outputs = mutableListOf<SalvagedOutput>()
        val head = RescueBytes.headCapped(ref.file, RescueLimits.MAX_IMAGE_SCAN_BYTES)
        lines += RescueLog.line("Read head of ${ref.file.length() / 1024} KB for picture scan")

        val primary = decodeBest(ref.file, head)
        if (primary == null) {
            val text = RescueBytes.readableText(head)
            val textOut = if (text.length > 40) listOf(
                writeText(storage, treeUri, ref.stem, text, "Extracted readable text")
            ) else emptyList()
            return EngineResult(
                textOut, 0.02,
                lines + RescueLog.line("No picture pixels could be decoded"),
                "The image data was too damaged to decode; readable text was kept."
            )
        }

        outputs += writeJpeg(storage, treeUri, ref.stem, primary, "Repaired image")
        lines += RescueLog.line("Decoded picture ${primary.width}x${primary.height}")

        // Extra embedded pictures kept as raw segments (bounded by head buffer).
        var extra = 0
        val starts = ByteFacts.indexOfAll(head, JPEG_SOI)
        for (so in starts) {
            if (extra >= 3) break
            val rel = ByteFacts.lastIndexOfSig(head.copyOfRange(so, head.size), JPEG_EOI)
            if (rel < 0) continue
            val seg = head.copyOfRange(so, so + rel + JPEG_EOI.size)
            val out = storage.writeUniqueFile("${ref.stem}_part${extra + 1}", "jpg", "image/jpeg", treeUri) {
                it.write(seg)
            }
            outputs += SalvagedOutput("Embedded picture ${extra + 1}", out.fileName, out.uri, out.mimeType, out.sizeBytes)
            extra++
        }
        if (extra > 0) lines += RescueLog.line("Extra embedded pictures: $extra")

        val fraction = (primary.width.toDouble() * primary.height.toDouble())
            .coerceAtMost(12_000_000.0) / 12_000_000.0
        primary.recycle()
        return EngineResult(outputs, fraction.coerceIn(0.05, 1.0), lines, "")
    }

    private fun decodeBest(file: java.io.File, head: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            // Truncated/torn file: repair the capped head segment and decode that.
            val repaired = repairHeadJpeg(head) ?: return null
            BitmapFactory.decodeByteArray(repaired, 0, repaired.size, bounds)
            if (bounds.outWidth <= 0) return null
        }
        var sample = 1
        val big = maxOf(bounds.outWidth, bounds.outHeight)
        while (big / sample > RescueLimits.MAX_IMAGE_DIMENSION) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inTempStorage = ByteArray(32 * 1024)
        }
        val fromFile = BitmapFactory.decodeFile(file.absolutePath, opts)
        if (fromFile != null) return fillCutRows(fromFile, bounds)

        val repaired = repairHeadJpeg(head) ?: return null
        val fromHead = BitmapFactory.decodeByteArray(repaired, 0, repaired.size, opts) ?: return null
        return fillCutRows(fromHead, bounds)
    }

    /** Append a closing FFD9 to the first JPEG segment found in the head buffer. */
    private fun repairHeadJpeg(head: ByteArray): ByteArray? {
        val so = ByteFacts.indexOfAll(head, JPEG_SOI).firstOrNull() ?: return null
        val eoi = ByteFacts.lastIndexOfSig(head.copyOfRange(so, head.size), JPEG_EOI)
        val seg = if (eoi >= 0) head.copyOfRange(so, so + eoi + JPEG_EOI.size)
        else head.copyOfRange(so, head.size)
        return if (seg.hasPrefix(JPEG_SOI) && !seg.endsWith(JPEG_EOI)) seg + JPEG_EOI else seg
    }

    private fun ByteArray.endsWith(sig: ByteArray): Boolean {
        if (size < sig.size) return false
        for (i in sig.indices) if (this[size - sig.size + i] != sig[i]) return false
        return true
    }

    /** Stretch the last good row over a decoder-truncated bottom band. */
    private fun fillCutRows(bm: Bitmap, declared: BitmapFactory.Options): Bitmap {
        val gap = declared.outHeight - bm.height
        if (gap <= 0 || gap > bm.height * 2 || declared.outHeight > RescueLimits.MAX_IMAGE_DIMENSION) return bm
        val target = Bitmap.createBitmap(bm.width, declared.outHeight, Bitmap.Config.ARGB_8888)
        Canvas(target).apply { drawColor(Color.WHITE); drawBitmap(bm, 0f, 0f, null) }
        val lastRow = Bitmap.createBitmap(bm, 0, bm.height - 1, bm.width, 1)
        val scaled = Bitmap.createScaledBitmap(lastRow, bm.width, gap, true)
        Canvas(target).drawBitmap(scaled, 0f, bm.height.toFloat(), null)
        lastRow.recycle(); scaled.recycle(); bm.recycle()
        return target
    }

    private fun writeJpeg(
        storage: OutputStorage, treeUri: String?, stem: String, bm: Bitmap, label: String
    ): SalvagedOutput {
        val flat = if (bm.hasAlpha()) {
            val f = Bitmap.createBitmap(bm.width, bm.height, Bitmap.Config.ARGB_8888)
            Canvas(f).apply { drawColor(Color.WHITE); drawBitmap(bm, 0f, 0f, null) }
            bm.recycle(); f
        } else bm
        val ref: OutputFileRef = storage.writeUniqueFile(stem, "jpg", "image/jpeg", treeUri) { stream ->
            flat.compress(Bitmap.CompressFormat.JPEG, 90, stream)
            stream.flush()
        }
        flat.recycle()
        return SalvagedOutput(label, ref.fileName, ref.uri, ref.mimeType, ref.sizeBytes)
    }

    private fun writeText(
        storage: OutputStorage, treeUri: String?, stem: String, text: String, label: String
    ): SalvagedOutput {
        val ref = storage.writeUniqueFile(stem, "txt", "text/plain", treeUri) { it.write(text.toByteArray()) }
        return SalvagedOutput(label, ref.fileName, ref.uri, ref.mimeType, ref.sizeBytes)
    }

}
