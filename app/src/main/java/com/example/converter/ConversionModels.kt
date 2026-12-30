package com.example.converter

import android.net.Uri
import java.util.Locale

enum class FileCategory(val label: String) {
    PDF("PDF"),
    DOCX("DOCX"),
    XLSX("XLSX"),
    XLS("XLS"),
    PPTX("PPTX"),
    TXT("TXT"),
    CSV("CSV"),
    IMAGE("IMAGE"),
    UNSUPPORTED("OTHER")
}

enum class OutputFormat(val ext: String, val label: String, val mimeType: String) {
    PDF("pdf", "PDF", "application/pdf"),
    PNG("png", "PNG", "image/png"),
    JPG("jpg", "JPG", "image/jpeg"),
    WEBP("webp", "WEBP", "image/webp"),
    TXT("txt", "TXT", "text/plain"),
    DOCX("docx", "DOCX", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
    XLSX("xlsx", "XLSX", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
    CSV("csv", "CSV", "text/csv"),
    DOCX_EXACT("docx", "DOCX exact", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
    OCR_TXT("txt", "TXT (OCR)", "text/plain")
}

enum class PdfPageSize(val label: String, val widthPt: Int, val heightPt: Int) {
    A4("A4 (210 × 297 mm)", 595, 842),
    LETTER("US Letter (8.5 × 11 in)", 612, 792)
}

enum class PdfRenderScale(val label: String, val factor: Float) {
    STANDARD("Standard (1.5×)", 1.5f),
    HIGH("High (2×)", 2.0f),
    PRINT("Print (3×)", 3.0f),
    ULTRA("Ultra (up to 3600 px)", 5f)
}

data class ConversionOptions(
    val pdfRenderScale: PdfRenderScale = PdfRenderScale.HIGH,
    val pdfPageSize: PdfPageSize = PdfPageSize.A4,
    val imageQuality: Int = 95,
    val customTreeUri: String? = null,
    val customFolderLabel: String? = null
)

data class QueuedFile(
    val id: String,
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
    val mimeType: String?,
    val extension: String,
    val category: FileCategory,
    val supportedTargets: List<OutputFormat>,
    val pdfPageCount: Int? = null
) {
    val isSupported: Boolean get() = supportedTargets.isNotEmpty()
    val baseName: String
        get() = FileFormatUtils.baseNameWithoutExtension(displayName)
}

data class OutputFileRef(
    val fileName: String,
    val uri: Uri,
    val mimeType: String,
    val sizeBytes: Long
)

data class ConversionOutcome(
    val sourceName: String,
    val sourceExt: String,
    val targetFormat: OutputFormat,
    val outputs: List<OutputFileRef>,
    val inputSizeBytes: Long,
    val outputSizeBytes: Long,
    val durationMs: Long,
    val locationLabel: String
)

data class ConversionProgress(
    val fileIndex: Int,
    val totalFiles: Int,
    val currentFileName: String,
    val stepLabel: String,
    val fraction: Float
)

object ConversionMatrix {
    val imageExtensions = setOf("jpg", "jpeg", "png", "webp", "bmp")

    fun categoryForExtension(ext: String): FileCategory = when (ext.lowercase(Locale.ROOT)) {
        "pdf" -> FileCategory.PDF
        "docx" -> FileCategory.DOCX
        "xlsx" -> FileCategory.XLSX
        "xls" -> FileCategory.XLS
        "pptx" -> FileCategory.PPTX
        "txt" -> FileCategory.TXT
        "csv" -> FileCategory.CSV
        in imageExtensions -> FileCategory.IMAGE
        else -> FileCategory.UNSUPPORTED
    }

    fun supportedOutputsFor(ext: String): List<OutputFormat> =
        when (ext.lowercase(Locale.ROOT)) {
            "pdf" -> listOf(
                OutputFormat.DOCX,
                OutputFormat.DOCX_EXACT,
                OutputFormat.TXT,
                OutputFormat.OCR_TXT,
                OutputFormat.PNG,
                OutputFormat.JPG
            )
            "pptx" -> listOf(OutputFormat.PDF, OutputFormat.TXT)
            "docx" -> listOf(OutputFormat.TXT, OutputFormat.PDF)
            "xlsx" -> listOf(OutputFormat.CSV, OutputFormat.PDF, OutputFormat.TXT)
            "xls" -> listOf(OutputFormat.XLSX)
            "txt" -> listOf(OutputFormat.PDF, OutputFormat.DOCX)
            "csv" -> listOf(OutputFormat.XLSX, OutputFormat.PDF, OutputFormat.TXT)
            "jpg", "jpeg" -> listOf(OutputFormat.PDF, OutputFormat.PNG, OutputFormat.WEBP)
            "png" -> listOf(OutputFormat.PDF, OutputFormat.JPG, OutputFormat.WEBP)
            "webp", "bmp" -> listOf(OutputFormat.PDF, OutputFormat.PNG, OutputFormat.JPG)
            else -> emptyList()
        }

    fun commonTargetsFor(files: List<QueuedFile>): List<OutputFormat> {
        val supported = files.filter { it.isSupported }
        if (supported.isEmpty()) return emptyList()
        return supported
            .map { it.supportedTargets.toSet() }
            .reduce { acc, next -> acc.intersect(next) }
            .let { intersection ->
                supported.first().supportedTargets.filter { it in intersection }
            }
    }

    val desktopOnlyNotes: List<Pair<String, String>> = emptyList()
}

object FileFormatUtils {
    fun extensionOf(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        return if (dot in 1 until fileName.lastIndex) {
            fileName.substring(dot + 1).lowercase(Locale.ROOT)
        } else {
            ""
        }
    }

    fun baseNameWithoutExtension(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        return if (dot > 0) fileName.substring(0, dot) else fileName
    }

    fun sanitizeFilePart(raw: String): String {
        val cleaned = raw
            .replace(Regex("""[\\/:*?"<>|\u0000-\u001F]"""), "_")
            .trim()
            .trim('.')
        return cleaned.ifEmpty { "file" }.take(80)
    }

    fun uniqueFileName(stem: String, ext: String, exists: (String) -> Boolean): String {
        val cleanStem = sanitizeFilePart(stem)
        val cleanExt = ext.lowercase(Locale.ROOT).trimStart('.')
        var candidate = "$cleanStem.$cleanExt"
        var index = 1
        while (exists(candidate)) {
            candidate = "${cleanStem}_${index}.$cleanExt"
            index++
        }
        return candidate
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 0) return "—"
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        return String.format(Locale.US, "%.2f MB", mb)
    }

    fun formatDuration(ms: Long): String {
        return if (ms < 1000) "${ms} ms"
        else String.format(Locale.US, "%.1f s", ms / 1000.0)
    }

    fun extensionFromMime(mimeType: String?): String = when (mimeType?.lowercase(Locale.ROOT)) {
        "application/pdf" -> "pdf"
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx"
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> "xlsx"
        "application/vnd.ms-excel" -> "xls"
        "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> "pptx"
        "text/plain" -> "txt"
        "text/csv", "text/comma-separated-values", "application/csv" -> "csv"
        "image/jpeg" -> "jpg"
        "image/png" -> "png"
        "image/webp" -> "webp"
        "image/bmp" -> "bmp"
        "image/gif" -> "gif"
        else -> ""
    }
}
