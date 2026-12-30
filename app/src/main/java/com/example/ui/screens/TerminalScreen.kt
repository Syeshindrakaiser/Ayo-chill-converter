package com.example.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.example.converter.DocxToPdf
import com.example.converter.OutputFormat
import com.example.converter.OutputStorage
import com.example.converter.PdfRendererEngine
import com.example.ui.components.AyoButton
import com.example.ui.components.ConversionCanvasState
import com.example.ui.components.ConversionDesignCanvas
import com.example.ui.components.ConversionStage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Built-in offline converters with a visual blueprint-style conversion canvas. */
@Composable
fun TerminalScreen(customTreeUri: String?, modifier: Modifier = Modifier) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var canvasState by remember { mutableStateOf(ConversionCanvasState()) }
    var busy by remember { mutableStateOf(false) }

    fun run(uri: Uri) {
        if (busy) return
        busy = true
        canvasState = ConversionCanvasState(
            stage = ConversionStage.WORKING,
            title = "Converting PDF to DOCX",
            sourceLabel = "PDF",
            targetLabel = "DOCX",
            detail = "Rendering pages and building your editable Word document offline…"
        )
        scope.launch {
            val nextState = withContext(Dispatchers.IO) {
                val work = File(context.cacheDir, "terminal_pages")
                try {
                    work.deleteRecursively()
                    work.mkdirs()
                    PdfRendererEngine.renderPdfPages(
                        resolver = context.contentResolver,
                        uri = uri,
                        outputFormat = OutputFormat.JPG,
                        scaleFactor = 2f,
                        jpegQuality = 92
                    ) { page, _, bytes -> File(work, "$page.jpg").writeBytes(bytes) }

                    if (!Python.isStarted()) Python.start(AndroidPlatform(context))
                    val temp = File(work, "out.docx")
                    val output = Python.getInstance().getModule("pages_to_docx")
                        .callAttr("convert", work.absolutePath, temp.absolutePath).toString()
                    val saved = OutputStorage(context).writeUniqueFile(
                        stem = "terminal_output",
                        ext = "docx",
                        mimeType = OutputFormat.DOCX.mimeType,
                        customTreeUri = customTreeUri
                    ) { stream -> temp.inputStream().use { it.copyTo(stream) } }
                    ConversionCanvasState(
                        stage = ConversionStage.DONE,
                        title = "PDF to DOCX Complete",
                        sourceLabel = "PDF",
                        targetLabel = "DOCX",
                        detail = output.trim().ifBlank { "Your document was saved safely to Downloads/Ayo Converter." },
                        outputFileName = saved.fileName
                    )
                } catch (e: Throwable) {
                    ConversionCanvasState(
                        stage = ConversionStage.ERROR,
                        title = "PDF to DOCX Failed",
                        sourceLabel = "PDF",
                        targetLabel = "DOCX",
                        detail = e.message ?: "Could not convert this PDF."
                    )
                } finally {
                    work.deleteRecursively()
                }
            }
            canvasState = nextState
            busy = false
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) run(uri)
    }

    fun runDocx(uri: Uri) {
        if (busy) return
        busy = true
        canvasState = ConversionCanvasState(
            stage = ConversionStage.WORKING,
            title = "Converting DOCX to PDF",
            sourceLabel = "DOCX",
            targetLabel = "PDF",
            detail = "Laying out pages and exporting PDF privately on your device…"
        )
        scope.launch {
            val nextState = withContext(Dispatchers.IO) {
                val temp = File(context.cacheDir, "docx2pdf.pdf")
                try {
                    val input = context.contentResolver.openInputStream(uri)
                        ?: error("Could not open selected document.")
                    val count = input.use { stream ->
                        temp.outputStream().use { DocxToPdf.convert(stream, it) }
                    }
                    val saved = OutputStorage(context).writeUniqueFile(
                        stem = "terminal_output",
                        ext = "pdf",
                        mimeType = "application/pdf",
                        customTreeUri = customTreeUri
                    ) { stream -> temp.inputStream().use { it.copyTo(stream) } }
                    ConversionCanvasState(
                        stage = ConversionStage.DONE,
                        title = "DOCX to PDF Complete",
                        sourceLabel = "DOCX",
                        targetLabel = "PDF",
                        detail = "Rendered $count page(s) and saved to Downloads/Ayo Converter.",
                        outputFileName = saved.fileName
                    )
                } catch (e: Throwable) {
                    ConversionCanvasState(
                        stage = ConversionStage.ERROR,
                        title = "DOCX to PDF Failed",
                        sourceLabel = "DOCX",
                        targetLabel = "PDF",
                        detail = e.message ?: "Could not convert this Word document."
                    )
                } finally {
                    temp.delete()
                }
            }
            canvasState = nextState
            busy = false
        }
    }

    val docxPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runDocx(uri)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(text = "Tools", style = MaterialTheme.typography.headlineMedium)

        ConversionDesignCanvas(state = canvasState)

        AyoButton(
            onClick = { picker.launch(arrayOf("application/pdf")) },
            enabled = !busy,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .testTag("tool_pdf_to_docx_button")
        ) {
            Text(text = if (busy) "Running…" else "PDF to DOCX")
        }
        AyoButton(
            onClick = { docxPicker.launch(arrayOf(OutputFormat.DOCX.mimeType)) },
            enabled = !busy,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .testTag("tool_docx_to_pdf_button")
        ) {
            Text(text = if (busy) "Running…" else "DOCX to PDF")
        }
        ToolsButtons(
            customTreeUri = customTreeUri,
            enabled = !busy,
            onCanvasState = { next ->
                canvasState = next
                busy = next.stage == ConversionStage.WORKING
            }
        )
    }
}
