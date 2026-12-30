package com.example.ui.screens

import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Healing
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.rescue.RescueManager
import com.example.rescue.SalvagedOutput
import com.example.ui.components.AyoShape
import com.example.ui.theme.StatusWarning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Automatically activated whenever a user tries to open a broken/corrupted file.
 * Runs [RescueManager] immediately offline and presents repaired outputs for Open/Share.
 */
@Composable
fun AutoRescueView(
    uri: Uri,
    fileName: String,
    reason: String,
    customTreeUri: String?,
    onOpenOutput: (SalvagedOutput) -> Unit,
    onShareOutput: (SalvagedOutput) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current.applicationContext

    var log by remember(uri) { mutableStateOf("Broken file detected — starting offline File Rescue…") }
    var busy by remember(uri) { mutableStateOf(true) }
    var fraction by remember(uri) { mutableDoubleStateOf(0.05) }
    var outputs by remember(uri) { mutableStateOf<List<SalvagedOutput>>(emptyList()) }
    var note by remember(uri) { mutableStateOf("") }

    LaunchedEffect(uri) {
        busy = true
        outputs = emptyList()
        fraction = 0.05
        note = ""
        val logBuffer = StringBuilder("Broken file: $fileName\nReason: $reason\nStarting offline repair…\n")
        log = logBuffer.toString()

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
                        launch(Dispatchers.Main.immediate) { log = snapshot }
                    },
                    onFraction = { value ->
                        launch(Dispatchers.Main.immediate) { fraction = value }
                    }
                )
            }
        }

        result.onSuccess { report ->
            outputs = report.outputs
            note = report.note.ifBlank {
                if (report.outputs.isEmpty()) "Nothing playable or readable could be recovered from this file."
                else ""
            }
        }.onFailure { err ->
            note = "Rescue failed: ${err.message ?: "Unable to read this damaged file."}"
        }
        busy = false
    }

    Column(
        modifier = modifier
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(20.dp)
            .testTag("auto_rescue_view"),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.primaryContainer
            ) {
                Icon(
                    imageVector = Icons.Rounded.Healing,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .padding(10.dp)
                        .size(24.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (busy) "File Rescue activated" else "File Rescue complete",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = "This file could not open normally ($reason). Salvaging recoverable parts offline without modifying the original.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (busy) {
            LinearProgressIndicator(
                progress = { fraction.toFloat().coerceIn(0.05f, 1f) },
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
                        text = log,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 96.dp, max = 180.dp)
                            .verticalScroll(rememberScrollState())
                    )
                }
            }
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
                        onClick = { onOpenOutput(out) },
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) { Text("Open") }
                    OutlinedButton(
                        onClick = { onShareOutput(out) },
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) { Text("Share") }
                }
            }
        }
    }
}
