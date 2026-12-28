package com.example

import android.content.Context
import android.net.Uri
import java.io.File
import java.util.zip.ZipFile

/** The real type of a file, read from its first bytes. For names with no useful extension. */
internal fun sniffExt(h: ByteArray): String? {
    val s = String(h, Charsets.ISO_8859_1)
    fun at(i: Int, m: String) = s.startsWith(m, i)
    val start = s.take(200).trimStart().lowercase()
    return when {
        at(0, "%PDF") -> "pdf"
        at(0, "\u0089PNG") -> "png"
        at(0, "\u00FF\u00D8\u00FF") -> "jpg"
        at(0, "GIF8") -> "gif"
        at(0, "BM") && at(6, "\u0000\u0000\u0000\u0000") -> "bmp"
        at(0, "RIFF") && at(8, "WEBP") -> "webp"
        at(0, "RIFF") && at(8, "WAVE") -> "wav"
        at(0, "RIFF") && at(8, "AVI ") -> "avi"
        at(4, "ftyp") -> when {
            at(8, "heic") || at(8, "heix") || at(8, "mif1") -> "heic"
            at(8, "avif") -> "avif"
            at(8, "M4A") -> "m4a"
            else -> "mp4"
        }
        at(4, "moov") || at(4, "mdat") -> "mp4"
        at(0, "\u001AE\u00DF\u00A3") -> "mkv"
        at(0, "OggS") -> "ogg"
        at(0, "fLaC") -> "flac"
        at(0, "ID3") || at(0, "\u00FF\u00FB") || at(0, "\u00FF\u00F3") -> "mp3"
        at(0, "\u00FF\u00F1") || at(0, "\u00FF\u00F9") -> "aac"
        at(0, "#!AMR") -> "amr"
        at(0, "MThd") -> "mid"
        at(0, "FLV\u0001") -> "flv"
        at(0, "0&\u00B2u") -> "wmv"
        at(0, "\u0000\u0000\u0001\u00BA") || (at(0, "G") && at(188, "G") && at(376, "G")) -> "mpg"
        at(0, "PK\u0003\u0004") -> "zip"
        at(0, "\u001F\u008B") -> "gz"
        at(0, "BZh") -> "bz2"
        at(0, "\u00FD7zXZ") -> "xz"
        at(0, "7z\u00BC\u00AF") -> "7z"
        at(0, "Rar!") -> "rar"
        at(257, "ustar") -> "tar"
        at(0, "SQLite format 3") -> "db"
        at(0, "{\\rtf") -> "rtf"
        start.startsWith("<!doctype html") || start.startsWith("<html") -> "html"
        start.startsWith("<svg") -> "svg"
        else -> null
    }
}

private fun firstBytes(open: () -> java.io.InputStream): ByteArray = open().use { s ->
    val b = ByteArray(4096); var got = 0
    while (got < b.size) { val r = s.read(b, got, b.size - got); if (r < 0) break; got += r }
    b.copyOf(got)
}

/** Like [sniffExt], and also looks inside ZIPs to tell Word, Excel, slides and APKs apart. */
internal fun sniff(f: File): String? {
    val ext = sniffExt(firstBytes { f.inputStream() }) ?: return null
    if (ext != "zip") return ext
    return runCatching {
        ZipFile(f).use { z ->
            fun has(n: String) = z.getEntry(n) != null
            when {
                has("word/document.xml") -> "docx"
                has("xl/workbook.xml") -> "xlsx"
                has("ppt/presentation.xml") -> "pptx"
                has("AndroidManifest.xml") && has("classes.dex") -> "apk"
                has("content.xml") && has("mimetype") -> "odt"
                else -> "zip"
            }
        }
    }.getOrDefault("zip")
}

internal fun sniffMedia(c: Context, uri: Uri): String? = runCatching {
    when (sniffExt(firstBytes { c.contentResolver.openInputStream(uri)!! })) {
        "mp4" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "avi" -> "video/avi"
        "mpg" -> "video/mpeg"
        "flv" -> "video/x-flv"
        "wmv" -> "video/x-ms-wmv"
        "m4a" -> "audio/mp4"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "ogg" -> "audio/ogg"
        "flac" -> "audio/flac"
        "aac" -> "audio/aac"
        "amr" -> "audio/amr"
        "mid" -> "audio/midi"
        else -> null
    }
}.getOrNull()
