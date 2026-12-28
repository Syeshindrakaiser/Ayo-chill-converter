package com.example.rescue

/**
 * Memory ceilings for every rescue engine.
 *
 * The goal is "salvage a glimpse", not transcode a 4 GB movie on a phone:
 *  - never hold an entire large file in a [ByteArray];
 *  - stream archives, PDFs and WAV PCM where the format allows;
 *  - cap the byte arrays that must be in memory (frame scans, image segments,
 *    text extraction, partial entries).
 */
internal object RescueLimits {
    /** Whole-file safety cap when a byte array is unavoidable (bytes). */
    const val MAX_BYTE_ARRAY_BYTES: Long = 64L * 1024L * 1024L

    /** First bytes scanned for image segments / embedded pictures. */
    const val MAX_IMAGE_SCAN_BYTES: Long = 24L * 1024L * 1024L

    /** First bytes scanned for audio frame syncs. */
    const val MAX_AUDIO_SCAN_BYTES: Long = 48L * 1024L * 1024L

    /** Raw bytes kept for a PDF before PdfBox streaming load. */
    const val MAX_PDF_RAW_BYTES: Long = 16L * 1024L * 1024L

    /** Raw local-header scan window for a damaged archive. */
    const val MAX_ARCHIVE_SCAN_BYTES: Long = 64L * 1024L * 1024L

    /** One archive entry kept in memory while repacking. */
    const val MAX_ARCHIVE_ENTRY_BYTES: Long = 256L * 1024L * 1024L

    /** Text characters recovered from a damaged document/text file. */
    const val MAX_TEXT_CHARS = 500_000

    /** Bytes read for text recovery before switching to "head only". */
    const val MAX_TEXT_SCAN_BYTES: Long = 8L * 1024L * 1024L

    /** Largest decoded image dimension (BitmapFactory sample size keeps RAM bounded). */
    const val MAX_IMAGE_DIMENSION = 3000

    /** Stream copy buffer. */
    const val BUFFER = 64 * 1024

    fun cap(available: Long, limit: Long): Int = available.coerceAtMost(limit).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
}
