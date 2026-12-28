package com.example.rescue

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream

/**
 * Low-level, offline byte utilities. Whole-file byte arrays are avoided here:
 * [copyToCache] streams to disk, [detectKind] reads 16 bytes, and [headCapped]
 * reads only the engine-specific ceiling from [RescueLimits].
 */
internal object RescueBytes {

    private const val MAX_COPY_BYTES = 1_500_000_000L

    /** Copy the picked Uri into app cache with a 64 KB buffer; the source is never written. */
    fun copyToCache(context: Context, uri: Uri, tag: String): File {
        val dir = File(context.cacheDir, "converted/rescue").apply { mkdirs() }
        val name = displayName(context, uri).ifBlank { "source" }
        val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80).ifBlank { "source" }
        val out = File(dir, "${tag}_${System.currentTimeMillis()}_$safe")
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(out).use { output ->
                val buf = ByteArray(RescueLimits.BUFFER)
                var total = 0L
                while (true) {
                    val r = input.read(buf)
                    if (r < 0) break
                    total += r
                    if (total > MAX_COPY_BYTES) break
                    output.write(buf, 0, r)
                }
                output.flush()
            }
        } ?: throw IllegalStateException("Could not read the selected file.")
        return out
    }

    fun displayName(context: Context, uri: Uri): String = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull().orEmpty()

    fun extension(name: String): String =
        name.substringAfterLast('.', "").lowercase().trim()

    /** First [limit] bytes; never throws on short files. */
    fun headCapped(file: File, limit: Long): ByteArray {
        val want = RescueLimits.cap(file.length(), limit)
        if (want == 0) return ByteArray(0)
        file.inputStream().use { input ->
            val out = ByteArray(want)
            var read = 0
            while (read < want) {
                val r = input.read(out, read, want - read)
                if (r < 0) break
                read += r
            }
            return if (read == want) out else out.copyOf(read)
        }
    }

    /** Magic bytes first; extension fallback when the header itself is destroyed. */
    fun detectKind(file: File, fallbackName: String): RescueKind {
        val head = headCapped(file, 16)
        val ext = extension(fallbackName)
        fun p(vararg sig: Int): Boolean {
            if (head.size < sig.size) return false
            for (i in sig.indices) if ((head[i].toInt() and 0xFF) != sig[i]) return false
            return true
        }
        val riffWav = p(0x52, 0x49, 0x46, 0x46) && head.size >= 12 &&
            head[8] == 'W'.code.toByte() && head[11] == 'E'.code.toByte()
        val riffAvi = p(0x52, 0x49, 0x46, 0x46) && head.size >= 12 &&
            head[8] == 'A'.code.toByte() && head[9] == 'V'.code.toByte()
        val ftyp = head.size >= 12 && head[4] == 'f'.code.toByte() && head[5] == 't'.code.toByte() &&
            head[6] == 'y'.code.toByte() && head[7] == 'p'.code.toByte()

        return when {
            p(0xFF, 0xD8, 0xFF) || p(0x89, 0x50, 0x4E, 0x47) ||
                p(0x47, 0x49, 0x46, 0x38) || p(0x42, 0x4D) -> RescueKind.IMAGE
            head.size >= 12 && head[8] == 'W'.code.toByte() && head[11] == 'P'.code.toByte() -> RescueKind.IMAGE

            p(0x50, 0x4B, 0x03, 0x04) || p(0x50, 0x4B, 0x05, 0x06) ||
                p(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C) || p(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07) ||
                p(0x1F, 0x8B) || p(0x42, 0x5A, 0x68) || p(0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00) ->
                RescueKind.ARCHIVE

            ftyp -> if (ext in listOf("mp3", "m4a", "aac", "ogg", "flac", "wav", "amr", "opus", "mka"))
                RescueKind.AUDIO else RescueKind.VIDEO
            p(0x1A, 0x45, 0xDF, 0xA3) -> RescueKind.VIDEO
            riffAvi -> RescueKind.VIDEO

            p(0x49, 0x44, 0x33) || p(0xFF, 0xFB) || p(0xFF, 0xF3) || p(0xFF, 0xF2) ||
                p(0x4F, 0x67, 0x67, 0x53) || p(0x66, 0x4C, 0x61, 0x43) || riffWav -> RescueKind.AUDIO

            p(0x25, 0x50, 0x44, 0x46) || p(0xD0, 0xCF, 0x11, 0xE0) ||
                p(0x3C, 0x3F, 0x78, 0x6D, 0x6C) -> RescueKind.DOCUMENT

            else -> when (ext) {
                "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif" -> RescueKind.IMAGE
                "mp3", "wav", "ogg", "flac", "m4a", "aac", "opus", "amr", "mka" -> RescueKind.AUDIO
                "mp4", "mkv", "webm", "mov", "avi", "3gp", "m4v", "flv", "wmv", "ts", "m2ts" -> RescueKind.VIDEO
                "zip", "jar", "apk", "aab", "xapk", "apks", "7z", "rar", "tar", "gz", "tgz",
                "bz2", "tbz2", "xz", "txz", "lzma", "tlz", "deb" -> RescueKind.ARCHIVE
                "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp", "rtf", "epub" ->
                    RescueKind.DOCUMENT
                "txt", "csv", "tsv", "md", "json", "xml", "html", "htm", "log", "srt", "vtt" -> RescueKind.TEXT
                else -> RescueKind.UNKNOWN
            }
        }
    }

    fun readableText(data: ByteArray, maxChars: Int = RescueLimits.MAX_TEXT_CHARS): String =
        ByteFacts.extractReadableText(data, maxChars)
}
