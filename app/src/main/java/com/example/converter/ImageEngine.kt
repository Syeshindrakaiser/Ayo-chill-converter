package com.example.converter

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import java.io.IOException
import java.io.OutputStream
import kotlin.math.max

/**
 * Offline image decoding & conversion engine.
 * Fixes from YO HYDROGEN v2:
 * - Respects EXIF orientation via ImageDecoder (API 28+)
 * - Composites alpha transparency onto a solid white background for JPG/PDF so transparent PNGs never turn black
 * - Downsamples huge photos safely to prevent OutOfMemoryError
 * - Supports merging multiple images into a single multi-page PDF
 */
object ImageEngine {

    private const val MAX_IMAGE_DIM = 3000

    fun decodeBitmap(resolver: ContentResolver, uri: Uri): Bitmap {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val source = ImageDecoder.createSource(resolver, uri)
            return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val big = max(info.size.width, info.size.height)
                if (big > MAX_IMAGE_DIM) {
                    decoder.setTargetSampleSize((big + MAX_IMAGE_DIM - 1) / MAX_IMAGE_DIM)
                }
            }
        }

        // Legacy API 24–27 path
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val big = max(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (big / sample > MAX_IMAGE_DIM) sample *= 2

        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, opts)
        } ?: throw IOException("Unable to decode image.")
    }

    fun flattenOnWhite(source: Bitmap): Bitmap {
        val result = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(source, 0f, 0f, null)
        return result
    }

    fun convertImage(
        resolver: ContentResolver,
        uri: Uri,
        target: OutputFormat,
        quality: Int,
        output: OutputStream
    ) {
        val decoded = decodeBitmap(resolver, uri)
        try {
            when (target) {
                OutputFormat.PDF -> writeBitmapsAsPdf(listOf(decoded), output)
                OutputFormat.PNG -> {
                    decoded.compress(Bitmap.CompressFormat.PNG, 100, output)
                }
                OutputFormat.JPG -> {
                    val flat = flattenOnWhite(decoded)
                    try {
                        flat.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(70, 100), output)
                    } finally {
                        flat.recycle()
                    }
                }
                OutputFormat.WEBP -> {
                    val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        Bitmap.CompressFormat.WEBP_LOSSY
                    } else {
                        @Suppress("DEPRECATION")
                        Bitmap.CompressFormat.WEBP
                    }
                    decoded.compress(format, quality.coerceIn(70, 100), output)
                }
                else -> throw IllegalArgumentException("Unsupported image target: ${target.label}")
            }
        } finally {
            decoded.recycle()
        }
    }

    fun mergeImagesToPdf(
        resolver: ContentResolver,
        uris: List<Uri>,
        output: OutputStream,
        onImageAdded: (index: Int, total: Int) -> Unit
    ) {
        if (uris.isEmpty()) throw IllegalArgumentException("No images selected.")
        val doc = PdfDocument()
        try {
            uris.forEachIndexed { idx, uri ->
                val bm = decodeBitmap(resolver, uri)
                try {
                    val page = doc.startPage(
                        PdfDocument.PageInfo.Builder(bm.width, bm.height, idx + 1).create()
                    )
                    page.canvas.drawColor(Color.WHITE)
                    page.canvas.drawBitmap(bm, 0f, 0f, null)
                    doc.finishPage(page)
                } finally {
                    bm.recycle()
                }
                onImageAdded(idx + 1, uris.size)
            }
            doc.writeTo(output)
        } finally {
            doc.close()
        }
    }

    private fun writeBitmapsAsPdf(bitmaps: List<Bitmap>, output: OutputStream) {
        val doc = PdfDocument()
        try {
            bitmaps.forEachIndexed { idx, bm ->
                val page = doc.startPage(
                    PdfDocument.PageInfo.Builder(bm.width, bm.height, idx + 1).create()
                )
                page.canvas.drawColor(Color.WHITE)
                page.canvas.drawBitmap(bm, 0f, 0f, null)
                doc.finishPage(page)
            }
            doc.writeTo(output)
        } finally {
            doc.close()
        }
    }
}
