package com.example.ui.screens

import com.example.ui.components.AyoButton
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.print.PrintAttributes
import android.print.PrintManager
import android.util.Base64
import android.webkit.WebChromeClient
import android.webkit.WebView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.example.converter.*
import com.example.ui.components.ConversionCanvasState
import com.example.ui.components.ConversionStage
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.*
import java.io.File

private fun ocr(c: Context, uri: Uri, tree: String?): Pair<String, String> {
    val reader = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    val text = StringBuilder()
    var pages = 0
    try {
        PdfRendererEngine.renderPdfPages(
            resolver = c.contentResolver, uri = uri, outputFormat = OutputFormat.JPG,
            scaleFactor = 3f, jpegQuality = 95
        ) { page, _, bytes ->
            pages++
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@renderPdfPages
            try {
                val found = com.google.android.gms.tasks.Tasks.await(reader.process(InputImage.fromBitmap(bitmap, 0)))
                text.append("--- Page $page ---\n").append(found.text).append("\n\n")
            } finally {
                bitmap.recycle()
            }
        }
    } finally {
        reader.close()
    }
    val saved = OutputStorage(c).writeUniqueFile(
        stem = "scanned_text", ext = "txt", mimeType = "text/plain", customTreeUri = tree
    ) { it.write(text.toString().toByteArray()) }
    return saved.fileName to "Extracted text from $pages page(s) offline."
}

/** Loads a page offscreen and calls ready once its script sets the title. */
private fun offscreen(c: Context, page: File, ready: (WebView) -> Unit) = WebView(c).apply {
    settings.javaScriptEnabled = true
    settings.blockNetworkLoads = true
    settings.allowFileAccess = true
    webChromeClient = object : WebChromeClient() {
        override fun onReceivedTitle(view: WebView, title: String) {
            if (title == "ready") ready(view)
        }
    }
    layout(0, 0, 1000, 1400)
    loadUrl("file://" + page.path)
}

@Composable
fun ToolsButtons(
    customTreeUri: String?,
    enabled: Boolean = true,
    onCanvasState: (ConversionCanvasState) -> Unit
) {
    val activity = LocalContext.current
    val c = activity.applicationContext
    val scope = rememberCoroutineScope()
    var web by remember { mutableStateOf<WebView?>(null) }

    fun replaceWeb(next: WebView) {
        web?.destroy()
        web = next
    }

    DisposableEffect(Unit) {
        onDispose {
            web?.destroy()
            web = null
        }
    }

    fun work(title: String, source: String, target: String, detail: String, job: suspend () -> Unit) {
        onCanvasState(
            ConversionCanvasState(
                stage = ConversionStage.WORKING,
                title = title,
                sourceLabel = source,
                targetLabel = target,
                detail = detail
            )
        )
        scope.launch {
            try {
                job()
            } catch (e: Throwable) {
                onCanvasState(
                    ConversionCanvasState(
                        stage = ConversionStage.ERROR,
                        title = "$source to $target Failed",
                        sourceLabel = source,
                        targetLabel = target,
                        detail = e.message ?: "Conversion error."
                    )
                )
            }
        }
    }

    suspend fun copy(uri: Uri, name: String) = withContext(Dispatchers.IO) {
        File(c.cacheDir, name).also { f ->
            val input = c.contentResolver.openInputStream(uri) ?: error("Could not read selected file.")
            input.use { i -> f.outputStream().use { i.copyTo(it) } }
        }
    }

    val scan = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if (uri != null) {
            work("Scanning PDF Text", "PDF", "TXT", "Running on-device text recognition across pages…") {
                val (fileName, detail) = withContext(Dispatchers.IO) { ocr(c, uri, customTreeUri) }
                onCanvasState(
                    ConversionCanvasState(
                        stage = ConversionStage.DONE,
                        title = "Scanned PDF to Text Complete",
                        sourceLabel = "PDF",
                        targetLabel = "TXT",
                        detail = detail,
                        outputFileName = fileName
                    )
                )
            }
        }
    }

    val slides = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if (uri != null) {
            work("Rendering Slides", "PPTX", "PDF", "Preparing slide layouts for print-quality PDF export…") {
                val page = withContext(Dispatchers.IO) {
                    office(c, File(c.cacheDir, "in.pptx").also { f ->
                        val input = c.contentResolver.openInputStream(uri) ?: error("Could not read selected slides.")
                        input.use { i -> f.outputStream().use { i.copyTo(it) } }
                    }, "pptx")
                }
                replaceWeb(offscreen(activity, page) { view ->
                    view.evaluateJavascript("window.slideSize") { json ->
                        val size = json.trim('[', ']').split(",").mapNotNull { it.toFloatOrNull() }
                        if (size.size != 2) {
                            onCanvasState(
                                ConversionCanvasState(
                                    stage = ConversionStage.ERROR,
                                    title = "PPTX to PDF Failed",
                                    sourceLabel = "PPTX",
                                    targetLabel = "PDF",
                                    detail = "Cannot read these slides. Try another .pptx file."
                                )
                            )
                        } else {
                            val wMils = (size[0] * 1000 / 72).toInt().coerceAtLeast(1000)
                            val hMils = (size[1] * 1000 / 72).toInt().coerceAtLeast(1000)
                            val rawMedia = if (wMils > hMils) {
                                PrintAttributes.MediaSize("slide_land", "Slide Landscape", hMils, wMils).asLandscape()
                            } else {
                                PrintAttributes.MediaSize("slide_port", "Slide", wMils, hMils)
                            }
                            val attributes = PrintAttributes.Builder()
                                .setMediaSize(rawMedia)
                                .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
                                .build()
                            (activity.getSystemService(Context.PRINT_SERVICE) as PrintManager)
                                .print("slides", view.createPrintDocumentAdapter("slides"), attributes)
                            onCanvasState(
                                ConversionCanvasState(
                                    stage = ConversionStage.PREVIEW,
                                    title = "Slides Ready to Save",
                                    sourceLabel = "PPTX",
                                    targetLabel = "PDF",
                                    detail = "Choose \"Save as PDF\" in the print preview to export full slides."
                                )
                            )
                        }
                    }
                })
            }
        }
    }

    val xls = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if (uri != null) {
            work("Converting Spreadsheet", "XLS", "XLSX", "Rebuilding workbook in modern XLSX format offline…") {
                val source = copy(uri, "in.xls")
                val page = withContext(Dispatchers.IO) {
                    val library = c.assets.open("sheetjs.js").bufferedReader().use { it.readText() }
                    val data = Base64.encodeToString(source.readBytes(), Base64.NO_WRAP)
                    File(c.cacheDir, "xls.html").apply {
                        writeText(
                            "<meta charset='utf-8'><script>$library</script><script>" +
                                "try{window.result=XLSX.write(XLSX.read('$data',{type:'base64',cellNF:true}),{type:'base64',bookType:'xlsx'})}" +
                                "catch(e){window.result=''}document.title='ready'</script>"
                        )
                    }
                }
                replaceWeb(offscreen(activity, page) { view ->
                    view.evaluateJavascript("window.result") { json ->
                        work("Saving Workbook", "XLS", "XLSX", "Writing converted spreadsheet safely…") {
                            val data = json.trim('"').replace("\\/", "/")
                            require(data.isNotEmpty() && data != "null") { "Cannot read this XLS file" }
                            val fileName = withContext(Dispatchers.IO) {
                                val saved = OutputStorage(c).writeUniqueFile(
                                    stem = "converted", ext = "xlsx",
                                    mimeType = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                                    customTreeUri = customTreeUri
                                ) { it.write(Base64.decode(data, Base64.DEFAULT)) }
                                saved.fileName
                            }
                            onCanvasState(
                                ConversionCanvasState(
                                    stage = ConversionStage.DONE,
                                    title = "XLS to XLSX Complete",
                                    sourceLabel = "XLS",
                                    targetLabel = "XLSX",
                                    detail = "Workbook saved safely to Downloads/Ayo Converter.",
                                    outputFileName = fileName
                                )
                            )
                        }
                    }
                })
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        AyoButton(
            onClick = { scan.launch(arrayOf("application/pdf")) },
            enabled = enabled,
            modifier = Modifier.fillMaxWidth().height(52.dp),
            shape = MaterialTheme.shapes.medium
        ) { Text("Scanned PDF to text") }
        AyoButton(
            onClick = { slides.launch(arrayOf("application/vnd.openxmlformats-officedocument.presentationml.presentation")) },
            enabled = enabled,
            modifier = Modifier.fillMaxWidth().height(52.dp),
            shape = MaterialTheme.shapes.medium
        ) { Text("PPTX to PDF") }
        AyoButton(
            onClick = { xls.launch(arrayOf("application/vnd.ms-excel")) },
            enabled = enabled,
            modifier = Modifier.fillMaxWidth().height(52.dp),
            shape = MaterialTheme.shapes.medium
        ) { Text("XLS to XLSX") }
    }
}
