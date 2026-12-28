package com.example.ui.screens

import com.example.ui.components.AyoButton
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.example.converter.DocxToPdf
import com.example.converter.OutputFormat
import com.example.converter.OutputStorage
import com.example.converter.PdfRendererEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Built-in terminal: pick a PDF and Python runs automatically. */
@Composable
fun TerminalScreen(customTreeUri: String?, modifier: Modifier = Modifier) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var log by remember { mutableStateOf("$ ready\n") }
    var busy by remember { mutableStateOf(false) }

    fun run(uri: Uri) {
        busy = true
        log = "$ python pages_to_docx.py\n"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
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
                    "$output\nDone. Saved: ${saved.fileName}\n"
                } catch (e: Throwable) {
                    "Error: ${e.message}\n"
                } finally {
                    work.deleteRecursively()
                }
            }
            log += result
            busy = false
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) run(uri)
    }

    fun runDocx(uri: Uri) {
        busy = true
        log = "$ docx2pdf\n"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                val temp = File(context.cacheDir, "docx2pdf.pdf")
                try {
                    val count = context.contentResolver.openInputStream(uri)!!.use { input ->
                        temp.outputStream().use { DocxToPdf.convert(input, it) }
                    }
                    val saved = OutputStorage(context).writeUniqueFile(
                        stem = "terminal_output",
                        ext = "pdf",
                        mimeType = "application/pdf",
                        customTreeUri = customTreeUri
                    ) { stream -> temp.inputStream().use { it.copyTo(stream) } }
                    "$count page(s)\nDone. Saved: ${saved.fileName}\n"
                } catch (e: Throwable) {
                    "Error: ${e.message}\n"
                } finally {
                    temp.delete()
                }
            }
            log += result
            busy = false
        }
    }

    val docxPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runDocx(uri)
    }

    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(text = "Tools", style = MaterialTheme.typography.headlineMedium)
        Text(
            text = log,
            color = Color(0xFFE6E6E6),
            fontFamily = FontFamily.Monospace,
            fontSize = 13.sp,
            modifier = Modifier
                .fillMaxWidth()
                .height(220.dp)
                .background(Color(0xFF1E1E1E))
                .verticalScroll(rememberScrollState())
                .padding(12.dp)
        )
        AyoButton(
            onClick = { picker.launch(arrayOf("application/pdf")) },
            enabled = !busy,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth().height(52.dp)
        ) {
            Text(text = if (busy) "Running…" else "PDF to DOCX")
        }
        AyoButton(
            onClick = { docxPicker.launch(arrayOf(OutputFormat.DOCX.mimeType)) },
            enabled = !busy,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth().height(52.dp)
        ) {
            Text(text = if (busy) "Running…" else "DOCX to PDF")
        }
        ToolsButtons(customTreeUri) { log = "$ ready\n$it\n" }
    }
}
