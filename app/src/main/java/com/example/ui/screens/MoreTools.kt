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
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.*
import java.io.File

private fun ocr(c: Context, uri: Uri, tree: String?): String {
    val reader = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    val text = StringBuilder()
    try {
        PdfRendererEngine.renderPdfPages(
            resolver = c.contentResolver, uri = uri, outputFormat = OutputFormat.JPG,
            scaleFactor = 3f, jpegQuality = 95
        ) { page, _, bytes ->
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            val found = com.google.android.gms.tasks.Tasks.await(reader.process(InputImage.fromBitmap(bitmap, 0)))
            text.append("--- Page $page ---\n").append(found.text).append("\n\n")
            bitmap.recycle()
        }
    } finally {
        reader.close()
    }
    val saved = OutputStorage(c).writeUniqueFile(
        stem = "scanned_text", ext = "txt", mimeType = "text/plain", customTreeUri = tree
    ) { it.write(text.toString().toByteArray()) }
    return "Saved ${saved.fileName}"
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
fun ToolsButtons(customTreeUri: String?, onStatus: (String) -> Unit) {
    val activity = LocalContext.current
    val c = activity.applicationContext
    val scope = rememberCoroutineScope()
    var web by remember { mutableStateOf<WebView?>(null) }

    fun work(job: suspend () -> Unit) {
        onStatus("Working…")
        scope.launch {
            try { job() } catch (e: Throwable) { onStatus("Error: ${e.message}") }
        }
    }

    suspend fun copy(uri: Uri, name: String) = withContext(Dispatchers.IO) {
        File(c.cacheDir, name).also { f ->
            c.contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { i.copyTo(it) } }
        }
    }

    val scan = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if (uri != null) work { onStatus(withContext(Dispatchers.IO) { ocr(c, uri, customTreeUri) }) }
    }

    val slides = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if (uri != null) work {
            val page = withContext(Dispatchers.IO) { office(c, File(c.cacheDir, "in.pptx").also { f ->
                c.contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { i.copyTo(it) } }
            }, "pptx") }
            web = offscreen(activity, page) { view ->
                view.evaluateJavascript("window.slideSize") { json ->
                    val size = json.trim('[', ']').split(",").mapNotNull { it.toFloatOrNull() }
                    if (size.size != 2) {
                        onStatus("Error: cannot read these slides")
                    } else {
                        val media = PrintAttributes.MediaSize(
                            "slide", "Slide", (size[0] * 1000 / 72).toInt(), (size[1] * 1000 / 72).toInt()
                        )
                        val attributes = PrintAttributes.Builder()
                            .setMediaSize(media)
                            .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
                            .build()
                        (activity.getSystemService(Context.PRINT_SERVICE) as PrintManager)
                            .print("slides", view.createPrintDocumentAdapter("slides"), attributes)
                        onStatus("Choose Save as PDF")
                    }
                }
            }
        }
    }

    val xls = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if (uri != null) work {
            val source = copy(uri, "in.xls")
            val page = withContext(Dispatchers.IO) {
                val library = c.assets.open("sheetjs.js").bufferedReader().use { it.readText() }
                val data = Base64.encodeToString(source.readBytes(), Base64.NO_WRAP)
                File(c.cacheDir, "xls.html").apply {
                    writeText("<meta charset='utf-8'><script>$library</script><script>" +
                        "try{window.result=XLSX.write(XLSX.read('$data',{type:'base64',cellNF:true}),{type:'base64',bookType:'xlsx'})}" +
                        "catch(e){window.result=''}document.title='ready'</script>")
                }
            }
            web = offscreen(activity, page) { view ->
                view.evaluateJavascript("window.result") { json ->
                    work {
                        val data = json.trim('"').replace("\\/", "/")
                        require(data.isNotEmpty() && data != "null") { "Cannot read this XLS file" }
                        val message = withContext(Dispatchers.IO) {
                            val saved = OutputStorage(c).writeUniqueFile(
                                stem = "converted", ext = "xlsx",
                                mimeType = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                                customTreeUri = customTreeUri
                            ) { it.write(Base64.decode(data, Base64.DEFAULT)) }
                            "Saved ${saved.fileName}"
                        }
                        onStatus(message)
                    }
                }
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        AyoButton({ scan.launch(arrayOf("application/pdf")) }, Modifier.fillMaxWidth().height(52.dp), shape = MaterialTheme.shapes.medium) { Text("Scanned PDF to text") }
        AyoButton({ slides.launch(arrayOf("application/vnd.openxmlformats-officedocument.presentationml.presentation")) }, Modifier.fillMaxWidth().height(52.dp), shape = MaterialTheme.shapes.medium) { Text("PPTX to PDF") }
        AyoButton({ xls.launch(arrayOf("application/vnd.ms-excel")) }, Modifier.fillMaxWidth().height(52.dp), shape = MaterialTheme.shapes.medium) { Text("XLS to XLSX") }
    }
}
