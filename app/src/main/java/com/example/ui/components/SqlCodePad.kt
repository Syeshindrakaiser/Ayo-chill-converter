package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Multi-line SQL code editor pad with a synchronized line-number gutter.
 * Sharing the exact same verticalScroll state and line height keeps numbers locked 1:1
 * to every SQL line even when scrolling long procedures or scripts.
 */
@Composable
fun SqlCodePad(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    enabled: Boolean = true,
    minDisplayLines: Int = 6,
    modifier: Modifier = Modifier
) {
    val verticalScroll = rememberScrollState()
    val horizontalScroll = rememberScrollState()

    val lineCount = remember(value, minDisplayLines) {
        maxOf(minDisplayLines, value.count { it == '\n' } + 1)
    }
    val gutterWidth = remember(lineCount) {
        val digits = lineCount.toString().length
        (digits * 9 + 18).coerceAtLeast(34).dp
    }
    val lineHeightSp = 20.sp
    val fontSizeSp = 13.sp
    val textColor = MaterialTheme.colorScheme.onSurface
    val mutedColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
    val borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.8f)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(AyoShape)
            .border(1.dp, borderColor, AyoShape),
        shape = AyoShape,
        color = MaterialTheme.colorScheme.surface
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(verticalScroll)
        ) {
            // Synchronized line number gutter
            Column(
                modifier = Modifier
                    .width(gutterWidth)
                    .fillMaxHeight()
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(top = 10.dp, bottom = 10.dp, end = 8.dp, start = 4.dp),
                horizontalAlignment = Alignment.End
            ) {
                for (num in 1..lineCount) {
                    Text(
                        text = num.toString(),
                        style = TextStyle(
                            fontFamily = FontFamily.Monospace,
                            fontSize = fontSizeSp,
                            lineHeight = lineHeightSp,
                            fontWeight = FontWeight.Medium,
                            color = mutedColor,
                            textAlign = TextAlign.End
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            // Subtle divider separating line numbers from SQL code
            Box(
                modifier = Modifier
                    .width(1.dp)
                    .height(((lineCount * 20) + 20).dp)
                    .background(borderColor)
            )

            // Horizontally scrollable monospace SQL input
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .horizontalScroll(horizontalScroll)
                    .padding(horizontal = 10.dp, vertical = 10.dp)
            ) {
                if (value.isEmpty()) {
                    Text(
                        text = placeholder,
                        style = TextStyle(
                            fontFamily = FontFamily.Monospace,
                            fontSize = fontSizeSp,
                            lineHeight = lineHeightSp,
                            color = mutedColor
                        )
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    enabled = enabled,
                    textStyle = TextStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = fontSizeSp,
                        lineHeight = lineHeightSp,
                        color = textColor
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minWidth = 280.dp, minHeight = (minDisplayLines * 20).dp)
                        .testTag("sql_code_pad_input")
                )
            }
        }
    }
}

/**
 * Slim helper pill bar for the SQL code pad (quick inserts + line count + Run).
 */
@Composable
fun SqlPadToolbar(
    lineCount: Int,
    canRun: Boolean,
    hasHistory: Boolean,
    onHistoryPrev: () -> Unit,
    onInsert: (String) -> Unit,
    onClearInput: () -> Unit,
    onRun: () -> Unit,
    onOpenSnippets: (() -> Unit)? = null,
    onExpandEditor: (() -> Unit)? = null,
    title: String = "Edit text",
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Edit,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(15.dp)
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh
                ) {
                    Text(
                        text = "$lineCount ln",
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (onExpandEditor != null) {
                    IconButton(
                        onClick = onExpandEditor,
                        modifier = Modifier.testTag("sql_expand_editor_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Fullscreen,
                            contentDescription = "Expand SQL text pad",
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                AyoButton(
                    onClick = onRun,
                    enabled = canRun,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("sql_run_button"),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)
                ) {
                    Text("Run", fontWeight = FontWeight.SemiBold)
                }
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (onOpenSnippets != null) {
                CompactPadChip(label = "Snippets", onClick = onOpenSnippets, tag = "sql_pad_snippets")
            }
            if (hasHistory) {
                CompactPadChip(label = "Prev", onClick = onHistoryPrev, tag = "sql_pad_prev")
            }
            CompactPadChip(label = ";", onClick = { onInsert(";") }, tag = "sql_pad_semi")
            CompactPadChip(label = "Tab", onClick = { onInsert("  ") }, tag = "sql_pad_tab")
            CompactPadChip(label = "Clear", onClick = onClearInput, tag = "sql_pad_clear")
        }
    }
}

/**
 * Full-screen SQL text pad modal for writing multi-line queries and stored routines comfortably.
 */
@Composable
fun SqlFullScreenEditorDialog(
    title: String = "Edit text",
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    canRun: Boolean,
    hasHistory: Boolean,
    onHistoryPrev: () -> Unit,
    onOpenSnippets: () -> Unit,
    onRun: () -> Unit,
    onDismiss: () -> Unit
) {
    val lineCount = maxOf(1, value.count { it == '\n' } + 1)
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding(),
            color = MaterialTheme.colorScheme.background
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "$title · $lineCount ln",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        AyoButton(
                            onClick = {
                                onRun()
                                onDismiss()
                            },
                            enabled = canRun,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("sql_fullscreen_run_button")
                        ) {
                            Text("Run")
                        }
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier.testTag("sql_fullscreen_editor_close")
                        ) {
                            Icon(Icons.Rounded.Close, contentDescription = "Close editor")
                        }
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    CompactPadChip(label = "Snippets", onClick = onOpenSnippets, tag = "sql_fs_snippets")
                    if (hasHistory) {
                        CompactPadChip(label = "Prev", onClick = onHistoryPrev, tag = "sql_fs_prev")
                    }
                    CompactPadChip(label = ";", onClick = { onValueChange("$value;") }, tag = "sql_fs_semi")
                    CompactPadChip(label = "Tab", onClick = { onValueChange("$value  ") }, tag = "sql_fs_tab")
                    CompactPadChip(label = "Clear", onClick = { onValueChange("") }, tag = "sql_fs_clear")
                }
                SqlCodePad(
                    value = value,
                    onValueChange = onValueChange,
                    placeholder = placeholder,
                    minDisplayLines = 18,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun CompactPadChip(
    label: String,
    onClick: () -> Unit,
    tag: String
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.1f),
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .testTag(tag)
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary
        )
    }
}
