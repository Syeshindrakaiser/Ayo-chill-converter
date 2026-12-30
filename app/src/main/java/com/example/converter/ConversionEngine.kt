package com.example.converter

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.WebChromeClient
import android.webkit.WebView
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Orchestrates all offline document and image conversions on Dispatchers.IO.
 * Never alters or overwrites source files or existing outputs.
 */
class ConversionEngine(private val context: Context) {

    private val storage = OutputStorage(context)

    /** Joins wrapped PDF lines back into paragraphs. A short line ends a paragraph. */
    private fun reflow(page: String): String {
        val lines = page.trimEnd().lines().map { it.trimEnd() }
        val widest = lines.maxOfOrNull { it.length } ?: 0
        return buildString {
            lines.forEachIndexed { i, line ->
                append(line)
                if (i < lines.lastIndex) {
                    val wrapped = line.length > widest * 0.8 && lines[i + 1].isNotBlank()
                    append(if (wrapped) ' ' else '\n')
                }
            }
        }
    }

    suspend fun inspectUri(uri: Uri): QueuedFile = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        var displayName = "document"
        var sizeBytes = -1L

        if (uri.scheme == "file") {
            val file = uri.path?.let { java.io.File(it) }
            if (file != null) {
                displayName = file.name
                sizeBytes = file.length()
            }
        } else {
            runCatching {
                resolver.query(uri, null, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                            displayName = cursor.getString(nameIdx)
                        }
                        val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                            sizeBytes = cursor.getLong(sizeIdx)
                        }
                    }
                }
            }
        }

        val mime = resolver.getType(uri)
        var ext = FileFormatUtils.extensionOf(displayName)
        if (ext.isEmpty()) {
            ext = FileFormatUtils.extensionFromMime(mime)
            if (ext.isNotEmpty() && !displayName.contains('.')) {
                displayName = "$displayName.$ext"
            }
        }
        val category = ConversionMatrix.categoryForExtension(ext)
        val targets = ConversionMatrix.supportedOutputsFor(ext)
        val pageCount = if (category == FileCategory.PDF) {
            PdfRendererEngine.readPdfPageCount(resolver, uri)
        } else null

        QueuedFile(
            id = UUID.randomUUID().toString(),
            uri = uri,
            displayName = displayName,
            sizeBytes = sizeBytes,
            mimeType = mime,
            extension = ext,
            category = category,
            supportedTargets = targets,
            pdfPageCount = pageCount
        )
    }

    suspend fun convertSingle(
        file: QueuedFile,
        target: OutputFormat,
        options: ConversionOptions,
        onStep: (stepLabel: String, fraction: Float) -> Unit
    ): ConversionOutcome = withContext(Dispatchers.IO) {
        val startMs = System.currentTimeMillis()
        val resolver = context.contentResolver
        val location = storage.locationLabel(options.customTreeUri, options.customFolderLabel)
        val outputs = mutableListOf<OutputFileRef>()

        when {
            file.category == FileCategory.PDF && (target == OutputFormat.PNG || target == OutputFormat.JPG) -> {
                val total = file.pdfPageCount ?: 1
                PdfRendererEngine.renderPdfPages(
                    resolver = resolver,
                    uri = file.uri,
                    outputFormat = target,
                    scaleFactor = options.pdfRenderScale.factor,
                    jpegQuality = options.imageQuality
                ) { pageIdx, totalPages, bytes ->
                    onStep("Rendering page $pageIdx of $totalPages", pageIdx.toFloat() / totalPages.coerceAtLeast(1))
                    val stem = if (totalPages == 1) file.baseName else "${file.baseName}_page$pageIdx"
                    val ref = storage.writeUniqueFile(
                        stem = stem,
                        ext = target.ext,
                        mimeType = target.mimeType,
                        customTreeUri = options.customTreeUri
                    ) { stream ->
                        stream.write(bytes)
                    }
                    outputs.add(ref)
                }
                if (outputs.isEmpty() && total > 0) {
                    throw IOException("PDF conversion produced no image files.")
                }
            }

            file.category == FileCategory.PDF && target == OutputFormat.DOCX_EXACT -> {
                val ref = storage.writeUniqueFile(
                    stem = file.baseName,
                    ext = target.ext,
                    mimeType = target.mimeType,
                    customTreeUri = options.customTreeUri
                ) { stream ->
                    PageDocx(stream).use { docx ->
                        PdfRendererEngine.renderPdfPages(
                            resolver = resolver,
                            uri = file.uri,
                            outputFormat = OutputFormat.JPG,
                            scaleFactor = 2f,
                            jpegQuality = options.imageQuality
                        ) { pageIdx, totalPages, bytes ->
                            onStep("Adding page $pageIdx of $totalPages", pageIdx.toFloat() / totalPages.coerceAtLeast(1))
                            val size = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
                            docx.addPage(bytes, size.outWidth / 2f, size.outHeight / 2f)
                        }
                    }
                }
                outputs.add(ref)
            }

            file.category == FileCategory.PDF && (target == OutputFormat.TXT || target == OutputFormat.DOCX) -> {
                onStep("Extracting PDF text…", 0.4f)
                PDFBoxResourceLoader.init(context.applicationContext)
                val text = resolver.openInputStream(file.uri)?.use { input ->
                    PDDocument.load(input).use { doc ->
                        val stripper = PDFTextStripper()
                        val pageBreak = if (target == OutputFormat.DOCX) "\n\u000C\n" else "\n\n"
                        (1..doc.numberOfPages).joinToString(pageBreak) { n ->
                            stripper.startPage = n
                            stripper.endPage = n
                            reflow(stripper.getText(doc))
                        }
                    }
                } ?: throw IOException("Unable to read PDF file.")
                if (text.isBlank()) {
                    throw IOException("No embedded text found. Try \"TXT (OCR)\" or \"DOCX exact\" instead.")
                }
                val ref = storage.writeUniqueFile(
                    stem = file.baseName,
                    ext = target.ext,
                    mimeType = target.mimeType,
                    customTreeUri = options.customTreeUri
                ) { stream ->
                    if (target == OutputFormat.DOCX) {
                        val input = resolver.openInputStream(file.uri)
                            ?: throw IOException("Unable to read PDF file.")
                        input.use { PDDocument.load(it).use { doc -> PdfToDocx.write(doc, stream) } }
                    }
                    else stream.write(text.toByteArray(Charsets.UTF_8))
                }
                outputs.add(ref)
            }

            file.category == FileCategory.PDF && target == OutputFormat.OCR_TXT -> {
                val reader = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                val text = StringBuilder()
                try {
                    PdfRendererEngine.renderPdfPages(
                        resolver = resolver,
                        uri = file.uri,
                        outputFormat = OutputFormat.JPG,
                        scaleFactor = 3f,
                        jpegQuality = 95
                    ) { pageIdx, totalPages, bytes ->
                        onStep("Scanning page $pageIdx of $totalPages (OCR)…", pageIdx.toFloat() / totalPages.coerceAtLeast(1))
                        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@renderPdfPages
                        try {
                            val found = Tasks.await(reader.process(InputImage.fromBitmap(bitmap, 0)))
                            text.append("--- Page $pageIdx ---\n").append(found.text).append("\n\n")
                        } finally {
                            bitmap.recycle()
                        }
                    }
                } finally {
                    reader.close()
                }
                val ref = storage.writeUniqueFile(
                    stem = "${file.baseName}_ocr",
                    ext = OutputFormat.TXT.ext,
                    mimeType = OutputFormat.TXT.mimeType,
                    customTreeUri = options.customTreeUri
                ) { stream ->
                    stream.write(text.toString().toByteArray(Charsets.UTF_8))
                }
                outputs.add(ref)
            }

            file.category == FileCategory.XLS && target == OutputFormat.XLSX -> {
                onStep("Converting legacy spreadsheet…", 0.35f)
                val sourceBytes = resolver.openInputStream(file.uri)?.use { it.readBytes() }
                    ?: throw IOException("Unable to read XLS file.")
                val xlsxBytes = convertXlsToXlsxBytes(sourceBytes)
                onStep("Saving XLSX workbook…", 0.8f)
                val ref = storage.writeUniqueFile(
                    stem = file.baseName,
                    ext = OutputFormat.XLSX.ext,
                    mimeType = OutputFormat.XLSX.mimeType,
                    customTreeUri = options.customTreeUri
                ) { stream ->
                    stream.write(xlsxBytes)
                }
                outputs.add(ref)
            }

            file.category == FileCategory.IMAGE -> {
                onStep("Decoding & converting image…", 0.4f)
                val ref = storage.writeUniqueFile(
                    stem = file.baseName,
                    ext = target.ext,
                    mimeType = target.mimeType,
                    customTreeUri = options.customTreeUri
                ) { stream ->
                    ImageEngine.convertImage(resolver, file.uri, target, options.imageQuality, stream)
                }
                outputs.add(ref)
            }

            file.category == FileCategory.DOCX && target == OutputFormat.TXT -> {
                onStep("Extracting paragraphs & tables…", 0.45f)
                val text = resolver.openInputStream(file.uri)?.use { OoxmlEngine.docxToText(it) }
                    ?: throw IOException("Unable to read DOCX file.")
                val ref = storage.writeUniqueFile(
                    stem = file.baseName,
                    ext = OutputFormat.TXT.ext,
                    mimeType = OutputFormat.TXT.mimeType,
                    customTreeUri = options.customTreeUri
                ) { stream ->
                    stream.write(text.toByteArray(Charsets.UTF_8))
                }
                outputs.add(ref)
            }

            file.category == FileCategory.DOCX && target == OutputFormat.PDF -> {
                // Uses the page size and margins saved in the document
                onStep("Rendering PDF pages…", 0.5f)
                val ref = storage.writeUniqueFile(
                    stem = file.baseName,
                    ext = OutputFormat.PDF.ext,
                    mimeType = OutputFormat.PDF.mimeType,
                    customTreeUri = options.customTreeUri
                ) { stream ->
                    (resolver.openInputStream(file.uri) ?: throw IOException("Unable to read DOCX file."))
                        .use { DocxToPdf.convert(it, stream) }
                }
                outputs.add(ref)
            }

            file.category == FileCategory.TXT && target == OutputFormat.PDF -> {
                onStep("Decoding Unicode text…", 0.3f)
                val raw = resolver.openInputStream(file.uri)?.use { it.readBytes() }
                    ?: throw IOException("Unable to read text file.")
                val decoded = TextDecoderAndCsv.decodeBytes(raw)
                onStep("Laying out PDF pages…", 0.7f)
                val ref = storage.writeUniqueFile(
                    stem = file.baseName,
                    ext = OutputFormat.PDF.ext,
                    mimeType = OutputFormat.PDF.mimeType,
                    customTreeUri = options.customTreeUri
                ) { stream ->
                    PdfRendererEngine.textToPdf(decoded, file.displayName, options.pdfPageSize, stream)
                }
                outputs.add(ref)
            }

            file.category == FileCategory.TXT && target == OutputFormat.DOCX -> {
                onStep("Decoding text & building DOCX…", 0.5f)
                val raw = resolver.openInputStream(file.uri)?.use { it.readBytes() }
                    ?: throw IOException("Unable to read text file.")
                val decoded = TextDecoderAndCsv.decodeBytes(raw)
                val ref = storage.writeUniqueFile(
                    stem = file.baseName,
                    ext = OutputFormat.DOCX.ext,
                    mimeType = OutputFormat.DOCX.mimeType,
                    customTreeUri = options.customTreeUri
                ) { stream ->
                    OoxmlEngine.textToDocx(decoded, stream)
                }
                outputs.add(ref)
            }

            file.category == FileCategory.CSV && target == OutputFormat.XLSX -> {
                onStep("Parsing CSV rows…", 0.35f)
                val raw = resolver.openInputStream(file.uri)?.use { it.readBytes() }
                    ?: throw IOException("Unable to read CSV file.")
                val rows = TextDecoderAndCsv.parseCsv(TextDecoderAndCsv.decodeBytes(raw))
                onStep("Writing XLSX preserving text values…", 0.75f)
                val ref = storage.writeUniqueFile(
                    stem = file.baseName,
                    ext = OutputFormat.XLSX.ext,
                    mimeType = OutputFormat.XLSX.mimeType,
                    customTreeUri = options.customTreeUri
                ) { stream ->
                    OoxmlEngine.csvToXlsx(rows, file.baseName, stream)
                }
                outputs.add(ref)
            }

            file.category == FileCategory.CSV && target == OutputFormat.PDF -> {
                onStep("Parsing CSV table…", 0.35f)
                val raw = resolver.openInputStream(file.uri)?.use { it.readBytes() }
                    ?: throw IOException("Unable to read CSV file.")
                val rows = TextDecoderAndCsv.parseCsv(TextDecoderAndCsv.decodeBytes(raw))
                onStep("Rendering table PDF…", 0.75f)
                val ref = storage.writeUniqueFile(
                    stem = file.baseName,
                    ext = OutputFormat.PDF.ext,
                    mimeType = OutputFormat.PDF.mimeType,
                    customTreeUri = options.customTreeUri
                ) { stream ->
                    PdfRendererEngine.sheetsToPdf(
                        sheets = listOf(SpreadsheetSheet(file.baseName, rows)),
                        title = file.displayName,
                        pageSize = options.pdfPageSize,
                        output = stream
                    )
                }
                outputs.add(ref)
            }

            file.category == FileCategory.CSV && target == OutputFormat.TXT -> {
                onStep("Exporting tab-separated text…", 0.5f)
                val raw = resolver.openInputStream(file.uri)?.use { it.readBytes() }
                    ?: throw IOException("Unable to read CSV file.")
                val rows = TextDecoderAndCsv.parseCsv(TextDecoderAndCsv.decodeBytes(raw))
                val txt = rows.joinToString("\n") { it.joinToString("\t") }
                val ref = storage.writeUniqueFile(
                    stem = file.baseName,
                    ext = OutputFormat.TXT.ext,
                    mimeType = OutputFormat.TXT.mimeType,
                    customTreeUri = options.customTreeUri
                ) { stream ->
                    stream.write(txt.toByteArray(Charsets.UTF_8))
                }
                outputs.add(ref)
            }

            file.category == FileCategory.XLSX && target == OutputFormat.CSV -> {
                onStep("Reading XLSX sheets…", 0.35f)
                val sheets = resolver.openInputStream(file.uri)?.use { OoxmlEngine.readXlsxSheets(it) }
                    ?: throw IOException("Unable to read XLSX file.")
                sheets.forEachIndexed { idx, sheet ->
                    onStep("Exporting sheet ${idx + 1} of ${sheets.size} (${sheet.name})", (idx + 1f) / sheets.size)
                    val stem = if (sheets.size == 1) file.baseName else "${file.baseName}_${sheet.name}"
                    val bytes = TextDecoderAndCsv.writeCsvBytes(sheet.rows)
                    val ref = storage.writeUniqueFile(
                        stem = stem,
                        ext = OutputFormat.CSV.ext,
                        mimeType = OutputFormat.CSV.mimeType,
                        customTreeUri = options.customTreeUri
                    ) { stream ->
                        stream.write(bytes)
                    }
                    outputs.add(ref)
                }
            }

            file.category == FileCategory.XLSX && target == OutputFormat.TXT -> {
                onStep("Reading XLSX sheets…", 0.45f)
                val sheets = resolver.openInputStream(file.uri)?.use { OoxmlEngine.readXlsxSheets(it) }
                    ?: throw IOException("Unable to read XLSX file.")
                val text = sheets.joinToString("\n\n") { sheet ->
                    val header = if (sheets.size > 1) "=== ${sheet.name} ===\n" else ""
                    header + sheet.rows.joinToString("\n") { it.joinToString("\t") }
                }
                val ref = storage.writeUniqueFile(
                    stem = file.baseName,
                    ext = OutputFormat.TXT.ext,
                    mimeType = OutputFormat.TXT.mimeType,
                    customTreeUri = options.customTreeUri
                ) { stream ->
                    stream.write(text.toByteArray(Charsets.UTF_8))
                }
                outputs.add(ref)
            }

            file.category == FileCategory.XLSX && target == OutputFormat.PDF -> {
                onStep("Reading XLSX workbook…", 0.35f)
                val sheets = resolver.openInputStream(file.uri)?.use { OoxmlEngine.readXlsxSheets(it) }
                    ?: throw IOException("Unable to read XLSX file.")
                onStep("Rendering workbook PDF…", 0.75f)
                val ref = storage.writeUniqueFile(
                    stem = file.baseName,
                    ext = OutputFormat.PDF.ext,
                    mimeType = OutputFormat.PDF.mimeType,
                    customTreeUri = options.customTreeUri
                ) { stream ->
                    PdfRendererEngine.sheetsToPdf(sheets, file.displayName, options.pdfPageSize, stream)
                }
                outputs.add(ref)
            }

            file.category == FileCategory.PPTX && target == OutputFormat.TXT -> {
                onStep("Extracting slide text…", 0.45f)
                val slides = resolver.openInputStream(file.uri)?.use { OoxmlEngine.readPptxSlides(it) }
                    ?: throw IOException("Unable to read PPTX file.")
                val text = slides.joinToString("\n\n") { s ->
                    buildString {
                        append("--- Slide ").append(s.number).append(": ").append(s.title).append(" ---")
                        if (s.lines.isNotEmpty()) {
                            append('\n')
                            append(s.lines.joinToString("\n"))
                        }
                    }
                }
                val ref = storage.writeUniqueFile(
                    stem = file.baseName,
                    ext = OutputFormat.TXT.ext,
                    mimeType = OutputFormat.TXT.mimeType,
                    customTreeUri = options.customTreeUri
                ) { stream ->
                    stream.write(text.toByteArray(Charsets.UTF_8))
                }
                outputs.add(ref)
            }

            file.category == FileCategory.PPTX && target == OutputFormat.PDF -> {
                onStep("Reading presentation slides…", 0.35f)
                val slides = resolver.openInputStream(file.uri)?.use { OoxmlEngine.readPptxSlides(it) }
                    ?: throw IOException("Unable to read PPTX file.")
                val size = resolver.openInputStream(file.uri)?.use { slideSize(it) }
                onStep("Rendering slide summary PDF…", 0.75f)
                val ref = storage.writeUniqueFile(
                    stem = file.baseName,
                    ext = OutputFormat.PDF.ext,
                    mimeType = OutputFormat.PDF.mimeType,
                    customTreeUri = options.customTreeUri
                ) { stream ->
                    PdfRendererEngine.slidesToPdf(slides, file.displayName, stream, size)
                }
                outputs.add(ref)
            }

            else -> throw UnsupportedOperationException(
                "${file.extension.uppercase()} to ${target.label} is not supported on Android yet."
            )
        }

        val totalOutSize = outputs.filter { it.sizeBytes >= 0 }.sumOf { it.sizeBytes }
        ConversionOutcome(
            sourceName = file.displayName,
            sourceExt = file.extension.uppercase(),
            targetFormat = target,
            outputs = outputs,
            inputSizeBytes = file.sizeBytes,
            outputSizeBytes = if (outputs.any { it.sizeBytes >= 0 }) totalOutSize else -1L,
            durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L),
            locationLabel = location
        )
    }

    suspend fun mergeImagesToPdf(
        files: List<QueuedFile>,
        options: ConversionOptions,
        onStep: (stepLabel: String, fraction: Float) -> Unit
    ): ConversionOutcome = withContext(Dispatchers.IO) {
        val startMs = System.currentTimeMillis()
        val stem = if (files.size == 1) files.first().baseName else "${files.first().baseName}_merged"
        val location = storage.locationLabel(options.customTreeUri, options.customFolderLabel)
        val ref = storage.writeUniqueFile(
            stem = stem,
            ext = OutputFormat.PDF.ext,
            mimeType = OutputFormat.PDF.mimeType,
            customTreeUri = options.customTreeUri
        ) { stream ->
            ImageEngine.mergeImagesToPdf(context.contentResolver, files.map { it.uri }, stream) { idx, total ->
                onStep("Adding image $idx of $total", idx.toFloat() / total.coerceAtLeast(1))
            }
        }
        val inputTotal = files.filter { it.sizeBytes >= 0 }.sumOf { it.sizeBytes }
        ConversionOutcome(
            sourceName = "${files.size} images merged",
            sourceExt = "IMG",
            targetFormat = OutputFormat.PDF,
            outputs = listOf(ref),
            inputSizeBytes = if (files.any { it.sizeBytes >= 0 }) inputTotal else -1L,
            outputSizeBytes = ref.sizeBytes,
            durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L),
            locationLabel = location
        )
    }

    /** Converts a legacy binary .xls workbook to modern .xlsx offline via bundled SheetJS in a headless WebView. */
    private suspend fun convertXlsToXlsxBytes(sourceBytes: ByteArray): ByteArray {
        val page = withContext(Dispatchers.IO) {
            val library = context.assets.open("sheetjs.js").bufferedReader().use { it.readText() }
            val data = Base64.encodeToString(sourceBytes, Base64.NO_WRAP)
            File(context.cacheDir, "xls_convert_${System.nanoTime()}.html").apply {
                writeText(
                    "<meta charset='utf-8'><script>$library</script><script>" +
                        "try{window.result=XLSX.write(XLSX.read('$data',{type:'base64',cellNF:true}),{type:'base64',bookType:'xlsx'})}" +
                        "catch(e){window.result=''}document.title='ready'</script>"
                )
            }
        }
        return try {
            withTimeout(30_000L) {
                withContext(Dispatchers.Main) {
                    suspendCancellableCoroutine { cont ->
                        val web = WebView(context.applicationContext)
                        var finished = false
                        fun cleanup() {
                            web.stopLoading()
                            web.destroy()
                        }
                        cont.invokeOnCancellation {
                            if (!finished) {
                                finished = true
                                cleanup()
                            }
                        }
                        web.settings.javaScriptEnabled = true
                        web.settings.blockNetworkLoads = true
                        web.settings.allowFileAccess = true
                        web.webChromeClient = object : WebChromeClient() {
                            override fun onReceivedTitle(view: WebView, title: String) {
                                if (title != "ready" || finished) return
                                view.evaluateJavascript("window.result") { json ->
                                    if (finished) return@evaluateJavascript
                                    finished = true
                                    cleanup()
                                    val cleaned = json?.trim('"')?.replace("\\/", "/").orEmpty()
                                    if (cleaned.isEmpty() || cleaned == "null") {
                                        cont.resumeWithException(IOException("Cannot read this XLS file."))
                                    } else {
                                        runCatching { Base64.decode(cleaned, Base64.DEFAULT) }
                                            .onSuccess { cont.resume(it) }
                                            .onFailure { cont.resumeWithException(IOException("Failed to decode converted XLSX.")) }
                                    }
                                }
                            }
                        }
                        web.layout(0, 0, 1000, 1400)
                        web.loadUrl("file://${page.path}")
                    }
                }
            }
        } finally {
            page.delete()
        }
    }

    /** Slide width and height in points, as saved in the presentation. */
    private fun slideSize(input: java.io.InputStream): Pair<Int, Int>? {
        java.util.zip.ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: return null
                if (entry.name != "ppt/presentation.xml") continue
                val tag = Regex("<p:sldSz[^>]*>").find(zip.readBytes().decodeToString())?.value ?: return null
                fun points(name: String) = Regex("\\b$name=\"(\\d+)\"").find(tag)?.groupValues?.get(1)?.toLong()?.div(12700)?.toInt()
                return (points("cx") ?: return null) to (points("cy") ?: return null)
            }
        }
    }
}
