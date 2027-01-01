package com.example

import android.content.Context
import android.net.Uri
import java.io.File
import java.util.zip.ZipFile

/** The real type of a file, read from its first bytes. For names with no useful extension. */
internal fun sniffExt(h: ByteArray): String? {
    val s = String(h, Charsets.ISO_8859_1)
    fun at(i: Int, m: String) = s.startsWith(m, i)
    fun bytesAt(i: Int, vararg b: Int): Boolean =
        h.size >= i + b.size && b.indices.all { (h[i + it].toInt() and 0xFF) == b[it] }
    val start = s.take(256).trimStart().lowercase()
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
        at(0, "PK\u0003\u0004") || at(0, "PK\u0005\u0006") || at(0, "PK\u0007\u0008") -> "zip"
        bytesAt(0, 0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1) -> "ole"
        bytesAt(0, 0x1F, 0x8B) -> "gz"
        at(0, "BZh") -> "bz2"
        bytesAt(0, 0xFD, 0x37, 0x7A, 0x58, 0x5A) -> "xz"
        bytesAt(0, 0x37, 0x7A, 0xBC, 0xAF) -> "7z"
        at(0, "Rar!") -> "rar"
        at(257, "ustar") -> "tar"
        at(0, "SQLite format 3") -> "db"
        bytesAt(0, 0xD9, 0xD5, 0x05, 0xF9, 0x20, 0xA1, 0x63, 0xD7) -> "dbjournal"
        bytesAt(0, 0x37, 0x7F, 0x06, 0x82) || bytesAt(0, 0x37, 0x7F, 0x06, 0x83) -> "dbwal"
        at(0, "GGUF") -> "gguf"
        bytesAt(0, 0xFE, 0xED, 0xFE, 0xED) -> "jks"
        bytesAt(0, 0xCE, 0xCE, 0xCE, 0xCE) -> "jceks"
        at(0, "{\\rtf") -> "rtf"
        start.removePrefix("\u00ef\u00bb\u00bf").trimStart().let { clean ->
            clean.startsWith("<!doctype html") ||
                clean.startsWith("<html") ||
                (clean.startsWith("<!--") && (clean.contains("<!doctype html") || clean.contains("<html"))) ||
                (clean.startsWith("<?xml") && clean.contains("<html")) ||
                clean.startsWith("<head") ||
                clean.startsWith("<body") ||
                clean.startsWith("<meta ") ||
                clean.startsWith("<script") ||
                clean.startsWith("<style")
        } -> "html"
        start.startsWith("<svg") -> "svg"
        start.contains("<relationships") && (start.startsWith("<?xml") || start.startsWith("<relationships")) -> "rels"
        start.startsWith("<packettracer") || (start.startsWith("<?xml") && start.contains("<packettracer")) -> "pkt"
        start.startsWith("<?xml") -> "xml"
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
    if (ext == "ole") return sniffOle(f)
    if (ext != "zip") return ext
    return runCatching {
        ZipFile(f).use { z ->
            val names = z.entries().toList().map { it.name.replace('\\', '/').lowercase() }.toSet()
            fun has(n: String) = n.lowercase() in names
            fun anyPrefix(p: String) = names.any { it.startsWith(p) }
            val ct = z.getEntry("[Content_Types].xml")
                ?.let { runCatching { z.getInputStream(it).readBytes().toString(Charsets.UTF_8) }.getOrNull() }
                .orEmpty()
                .lowercase()
            when {
                has("word/document.xml") || has("word/document2.xml") || ct.contains("wordprocessingml") || anyPrefix("word/") -> "docx"
                has("xl/workbook.xml") || ct.contains("spreadsheetml") || anyPrefix("xl/") -> "xlsx"
                has("ppt/presentation.xml") || ct.contains("presentationml") || anyPrefix("ppt/") -> "pptx"
                has("androidmanifest.xml") && has("classes.dex") -> "apk"
                has("content.xml") && has("mimetype") -> "odt"
                else -> "zip"
            }
        }
    }.getOrDefault("zip")
}

private fun sniffOle(f: File): String? = runCatching {
    val bytes = f.inputStream().use { s ->
        val buf = ByteArray(minOf(f.length().toInt().coerceAtLeast(0), 256 * 1024))
        var read = 0
        while (read < buf.size) {
            val n = s.read(buf, read, buf.size - read)
            if (n < 0) break
            read += n
        }
        buf.copyOf(read)
    }
    val latin = String(bytes, Charsets.ISO_8859_1)
    // OLE2 directory entries are stored as UTF-16LE strings
    fun hasUtf16(name: String): Boolean {
        val pat = String(name.toByteArray(Charsets.UTF_16LE), Charsets.ISO_8859_1)
        return latin.contains(pat)
    }
    when {
        hasUtf16("WordDocument") -> "doc"
        hasUtf16("Workbook") || hasUtf16("Book") -> "xls"
        hasUtf16("PowerPoint Document") -> "ppt"
        else -> null
    }
}.getOrNull()

internal fun sniffMedia(c: Context, uri: Uri): String? = runCatching {
    val ext = sniffExt(firstBytes { c.contentResolver.openInputStream(uri) ?: throw java.io.IOException("Unreadable URI") })
    when (ext) {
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
