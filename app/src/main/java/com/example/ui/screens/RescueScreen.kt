package com.example.ui.screens

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.playMedia
import com.example.rescue.RescueManager
import com.example.rescue.SalvagedOutput
import com.example.ui.components.AyoButton
import com.example.ui.components.AyoShape
import com.example.ui.theme.StatusWarning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Built-in offline "File Rescue" tool.
 * Pick any broken file; the engine repairs/salvages what it can without network access,
 * lists every produced artifact, and opens audio/video through the built-in player.
 */
@Composable
fun RescueScreen(customTreeUri: String?) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()

    var log by remember { mutableStateOf("Ready — choose a broken file to inspect and salvage offline.") }
    var busy by remember { mutableStateOf(false) }
    var fraction by remember { mutableDoubleStateOf(0.0) }
    var outputs by remember { mutableStateOf<List<SalvagedOutput>>(emptyList()) }
    var note by remember { mutableStateOf("") }

    fun open(out: SalvagedOutput) {
        if (out.mimeType.startsWith("audio/") || out.mimeType.startsWith("video/")) {
            if (playMedia(context, out.uri)) return
        }
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(out.uri, out.mimeType.ifBlank { "*/*" })
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    fun share(out: SalvagedOutput) {
        val send = Intent(Intent.ACTION_SEND)
            .setType(out.mimeType.ifBlank { "*/*" })
            .putExtra(Intent.EXTRA_STREAM, out.uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(Intent.createChooser(send, "Share ${out.fileName}")) }
    }

    val picker = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if (uri == null || busy) return@rememberLauncherForActivityResult
        busy = true
        outputs = emptyList()
        fraction = 0.0
        note = ""
        log = "Scanning file offline…"
        val logBuffer = StringBuilder("Starting offline repair…\n")
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    RescueManager.run(
                        context = context,
                        uri = uri,
                        customTreeUri = customTreeUri,
                        onLog = { line ->
                            val snapshot = synchronized(logBuffer) {
                                logBuffer.append(line).append('\n')
                                logBuffer.toString()
                            }
                            scope.launch(Dispatchers.Main.immediate) { log = snapshot }
                        },
                        onFraction = { value ->
                            scope.launch(Dispatchers.Main.immediate) { fraction = value }
                        }
                    )
                }
            }
            val report = result.getOrElse {
                note = "Rescue failed: ${it.message ?: "Unable to read this file."}"
                busy = false
                return@launch
            }
            outputs = report.outputs
            note = report.note.ifBlank {
                if (report.outputs.isEmpty()) "Nothing playable could be recovered from this file." else ""
            }
            busy = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("File Rescue", style = MaterialTheme.typography.headlineMedium)
        Text(
            "Offline repair for broken images, audio, video, ZIP/RAR/7z archives, PDFs, and documents. " +
                "Salvaged pieces are rebuilt into openable files; the original is never changed.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (busy) {
            LinearProgressIndicator(
                progress = { fraction.toFloat().coerceIn(0.02f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(6.dp))
            )
        }

        Surface(
            shape = AyoShape,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = if (busy) "Scanning & repairing…" else "Repair Report",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
                SelectionContainer {
                    Text(
                        text = log.ifBlank { "Choose a broken file below to inspect and salvage it offline." },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(148.dp)
                            .verticalScroll(rememberScrollState())
                    )
                }
            }
        }

        AyoButton(
            onClick = {
                picker.launch(
                    arrayOf("image/*", "audio/*", "video/*", "application/*", "text/*")
                )
            },
            enabled = !busy,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .testTag("rescue_pick_button")
        ) {
            Text(if (busy) "Rescuing…" else "Choose a broken file")
        }

        if (note.isNotBlank()) {
            Text(
                text = note,
                style = MaterialTheme.typography.bodySmall,
                color = StatusWarning
            )
        }

        outputs.forEach { out ->
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(out.label, style = MaterialTheme.typography.titleSmall)
                        Text(
                            text = out.fileName,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    OutlinedButton(
                        onClick = { open(out) },
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) { Text("Open") }
                    OutlinedButton(
                        onClick = { share(out) },
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) { Text("Share") }
                }
            }
        }
    }
}
