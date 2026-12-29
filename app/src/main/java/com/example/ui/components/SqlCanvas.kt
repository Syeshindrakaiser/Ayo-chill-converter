package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.TableChart
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.database.SqlCanvasEntry
import com.example.database.SqlOutputBlock
import kotlin.math.roundToInt

/**
 * Pinch-zoomable visual SQL output canvas replacing the old black dashed ASCII terminal.
 * Users can pinch to zoom out (down to 45%) to view entire wide tables at once, or zoom in
 * (up to 250%) with razor-sharp vector text scaling — plus compact - / % / + buttons.
 */
@Composable
fun SqlCanvasFeed(
    entries: List<SqlCanvasEntry>,
    emptyTitle: String,
    emptySubtitle: String,
    quickQueries: List<String>,
    onRunQuery: (String) -> Unit,
    onSaveTableImage: ((SqlOutputBlock.Table, String) -> Unit)? = null,
    isFullScreen: Boolean = false,
    onToggleFullScreen: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val listState = rememberLazyListState()
    var zoom by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }
    var inspectedRow by remember { mutableStateOf<Pair<List<String>, List<String>>?>(null) }

    val widestTableNaturalDp = remember(entries) {
        entries.asSequence()
            .flatMap { it.blocks.asSequence() }
            .filterIsInstance<SqlOutputBlock.Table>()
            .map { table -> estimateTableNaturalWidthDp(table) }
            .maxOrNull() ?: 0f
    }

    LaunchedEffect(entries.size) {
        if (entries.isNotEmpty()) {
            listState.animateScrollToItem(entries.lastIndex)
        }
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(AyoShape)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f), AyoShape),
        shape = AyoShape,
        color = MaterialTheme.colorScheme.surfaceContainerLowest
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val availableWidthDp = (maxWidth.value - 44f).coerceAtLeast(180f)
            val fitZoom = remember(widestTableNaturalDp, availableWidthDp) {
                if (widestTableNaturalDp <= 0f) 1f
                else (availableWidthDp / widestTableNaturalDp).coerceIn(0.35f, 1f)
            }

            Column(modifier = Modifier.fillMaxSize()) {
                // Compact output header with zoom controls + Fit whole-table chip
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .padding(start = 12.dp, end = 6.dp, top = 2.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (entries.isEmpty()) "Output" else "Output (${entries.size})",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(0.dp)
                    ) {
                        if (widestTableNaturalDp > 0f) {
                            Surface(
                                onClick = {
                                    zoom = fitZoom
                                    panOffset = Offset.Zero
                                },
                                shape = RoundedCornerShape(6.dp),
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .padding(end = 4.dp)
                                    .testTag("sql_zoom_fit_button")
                            ) {
                                Text(
                                    text = "Fit",
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                        IconButton(
                            onClick = {
                                val next = (zoom - 0.15f).coerceIn(0.35f, 2.2f)
                                zoom = next
                                if (next <= 1f) panOffset = Offset.Zero
                            },
                            modifier = Modifier.testTag("sql_zoom_out_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Remove,
                                contentDescription = "Zoom out output",
                                modifier = Modifier.size(16.dp)
                            )
                        }
                        Text(
                            text = "${(zoom * 100).roundToInt()}%",
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(6.dp))
                                .clickable {
                                    zoom = 1f
                                    panOffset = Offset.Zero
                                }
                                .padding(horizontal = 4.dp, vertical = 2.dp)
                                .testTag("sql_zoom_reset_button"),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        IconButton(
                            onClick = { zoom = (zoom + 0.15f).coerceIn(0.35f, 2.2f) },
                            modifier = Modifier.testTag("sql_zoom_in_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Add,
                                contentDescription = "Zoom in output",
                                modifier = Modifier.size(16.dp)
                            )
                        }
                        if (onToggleFullScreen != null) {
                            Surface(
                                onClick = onToggleFullScreen,
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.primaryContainer,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .padding(start = 2.dp)
                                    .testTag(if (isFullScreen) "sql_exit_fullscreen_button" else "sql_fullscreen_button")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    Icon(
                                        imageVector = if (isFullScreen) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                                        contentDescription = if (isFullScreen) "Exit full screen" else "Full screen output",
                                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Text(
                                        text = if (isFullScreen) "Exit" else "Full",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                }
                            }
                        }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                // Strictly two-finger pinch-zoom with centroid-preserving pan (avoids one-point zoom)
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(bottomStart = 12.dp, bottomEnd = 12.dp))
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false)
                                var pastTouchSlop = false
                                do {
                                    val event = awaitPointerEvent()
                                    val pressedCount = event.changes.count { it.pressed && it.previousPressed }
                                    if (pressedCount >= 2) {
                                        val gestureZoom = event.calculateZoom()
                                        val gesturePan = event.calculatePan()
                                        val centroid = event.calculateCentroid(useCurrent = false)
                                        if (!pastTouchSlop && (gestureZoom != 1f || gesturePan != Offset.Zero)) {
                                            pastTouchSlop = true
                                        }
                                        if (pastTouchSlop) {
                                            val oldZoom = zoom
                                            val newZoom = (oldZoom * gestureZoom).coerceIn(0.35f, 2.2f)
                                            val center = Offset(size.width / 2f, size.height / 2f)
                                            val focalDelta = centroid - center
                                            val zoomRatio = if (oldZoom > 0f) newZoom / oldZoom else 1f
                                            val nextPan = if (newZoom <= 1f) {
                                                Offset.Zero
                                            } else {
                                                val maxX = size.width * ((newZoom - 1f) * 0.45f)
                                                val maxY = size.height * ((newZoom - 1f) * 0.25f)
                                                val shifted = (panOffset - focalDelta) * zoomRatio + focalDelta + gesturePan
                                                Offset(
                                                    x = shifted.x.coerceIn(-maxX, maxX),
                                                    y = shifted.y.coerceIn(-maxY, maxY)
                                                )
                                            }
                                            zoom = newZoom
                                            panOffset = nextPan
                                            event.changes.forEach { it.consume() }
                                        }
                                    }
                                } while (event.changes.any { it.pressed })
                            }
                        }
                        .pointerInput(fitZoom) {
                            detectTapGestures(
                                onDoubleTap = {
                                    val toFit = zoom > 0.9f && fitZoom < 0.9f
                                    zoom = if (toFit) fitZoom else 1f
                                    panOffset = Offset.Zero
                                }
                            )
                        }
                ) {
                    if (entries.isEmpty()) {
                        SqlEmptyCanvas(
                            title = emptyTitle,
                            subtitle = emptySubtitle,
                            quickQueries = quickQueries,
                            onRunQuery = onRunQuery
                        )
                    } else {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    translationX = panOffset.x
                                    translationY = panOffset.y
                                },
                            contentPadding = PaddingValues(10.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            items(entries, key = { it.id }) { entry ->
                                SqlEntryCard(
                                    entry = entry,
                                    zoom = zoom,
                                    onRunQuery = onRunQuery,
                                    onInspectRow = { cols, row -> inspectedRow = cols to row },
                                    onSaveTableImage = onSaveTableImage?.let { cb ->
                                        { table -> cb(table, entry.query) }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    inspectedRow?.let { (cols, row) ->
        RowInspectorDialog(
            columns = cols,
            row = row,
            onDismiss = { inspectedRow = null }
        )
    }
}

@Composable
private fun SqlEmptyCanvas(
    title: String,
    subtitle: String,
    quickQueries: List<String>,
    onRunQuery: (String) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
            modifier = Modifier.size(44.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Rounded.TableChart,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp)
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (quickQueries.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                quickQueries.forEach { sql ->
                    Surface(
                        shape = AyoShape,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .clip(AyoShape)
                            .clickable { onRunQuery(sql) }
                            .testTag("quick_sql_chip")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = sql,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1
                            )
                            Icon(
                                imageVector = Icons.Rounded.PlayArrow,
                                contentDescription = "Run query",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(15.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SqlEntryCard(
    entry: SqlCanvasEntry,
    zoom: Float,
    onRunQuery: (String) -> Unit,
    onInspectRow: (List<String>, List<String>) -> Unit,
    onSaveTableImage: ((SqlOutputBlock.Table) -> Unit)? = null
) {
    val clipboard = LocalClipboardManager.current
    Surface(
        shape = AyoShape,
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        modifier = Modifier
            .fillMaxWidth()
            .border(
                1.dp,
                if (entry.ok) MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.75f)
                else MaterialTheme.colorScheme.error.copy(alpha = 0.45f),
                AyoShape
            )
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = if (entry.ok) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.errorContainer
                        }
                    ) {
                        Text(
                            text = entry.badge,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = if (entry.ok) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                MaterialTheme.colorScheme.onErrorContainer
                            }
                        )
                    }
                    Text(
                        text = entry.timeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = { clipboard.setText(AnnotatedString(entry.query)) },
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .size(34.dp)
                            .testTag("copy_query_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ContentCopy,
                            contentDescription = "Copy query",
                            modifier = Modifier.size(15.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(
                        onClick = { onRunQuery(entry.query) },
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .size(34.dp)
                            .testTag("rerun_query_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = "Re-run query",
                            modifier = Modifier.size(17.dp),
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            SelectionContainer {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = entry.query,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                        fontFamily = FontFamily.Monospace,
                        fontSize = (11.5f * zoom.coerceIn(0.75f, 1.35f)).sp,
                        lineHeight = (15.5f * zoom.coerceIn(0.75f, 1.35f)).sp,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            for (block in entry.blocks) {
                when (block) {
                    is SqlOutputBlock.Table -> VisualDataTable(
                        table = block,
                        zoom = zoom,
                        onRowClick = { row -> onInspectRow(block.columns, row) },
                        onSaveImage = onSaveTableImage?.let { cb -> { cb(block) } }
                    )
                    is SqlOutputBlock.Status -> StatusResultCard(block, zoom)
                    is SqlOutputBlock.Code -> CodeResultCard(block, zoom)
                    is SqlOutputBlock.Text -> SelectionContainer {
                        Text(
                            text = block.text,
                            fontSize = (12f * zoom.coerceIn(0.7f, 1.4f)).sp,
                            lineHeight = (17f * zoom.coerceIn(0.7f, 1.4f)).sp,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        }
    }
}

private fun estimateTableNaturalWidthDp(table: SqlOutputBlock.Table): Float {
    return table.columns.indices.sumOf { idx ->
        val maxChars = maxOf(
            table.columns[idx].length,
            table.rows.take(40).maxOfOrNull { it.getOrElse(idx) { "" }.length } ?: 0
        )
        ((maxChars * 8.2f) + 24f).coerceIn(66f, 220f).toDouble()
    }.toFloat()
}

@Composable
private fun VisualDataTable(
    table: SqlOutputBlock.Table,
    zoom: Float,
    onRowClick: (List<String>) -> Unit,
    onSaveImage: (() -> Unit)? = null
) {
    val colWidths = remember(table, zoom) {
        table.columns.indices.map { idx ->
            val maxChars = maxOf(
                table.columns[idx].length,
                table.rows.take(40).maxOfOrNull { it.getOrElse(idx) { "" }.length } ?: 0
            )
            val baseDp = ((maxChars * 8.2f) + 24f).coerceIn(66f, 220f)
            (baseDp * zoom).dp
        }
    }
    val cellPadH = (10f * zoom).coerceIn(4f, 16f).dp
    val cellPadV = (8f * zoom).coerceIn(3f, 14f).dp
    val fontSize = (12f * zoom).coerceIn(6.5f, 20f).sp
    val headerFontSize = (11.5f * zoom).coerceIn(6.5f, 19f).sp

    val borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)
    val headerBg = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
    val zebraBg = MaterialTheme.colorScheme.surfaceContainerLow

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .border(1.dp, borderColor, RoundedCornerShape(10.dp))
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
        ) {
            Column {
                Row(
                    modifier = Modifier
                        .background(headerBg)
                        .padding(vertical = cellPadV)
                ) {
                    table.columns.forEachIndexed { idx, col ->
                        TableCellText(
                            text = col,
                            width = colWidths[idx],
                            padH = cellPadH,
                            fontSize = headerFontSize,
                            isHeader = true,
                            isNull = false
                        )
                    }
                }
                HorizontalDivider(color = borderColor, thickness = 1.dp)

                if (table.rows.isEmpty()) {
                    Text(
                        text = "No rows returned",
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        fontSize = fontSize,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    table.rows.forEachIndexed { rowIdx, row ->
                        Row(
                            modifier = Modifier
                                .background(if (rowIdx % 2 == 1) zebraBg else Color.Transparent)
                                .clickable { onRowClick(row) }
                                .padding(vertical = cellPadV),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            table.columns.indices.forEach { colIdx ->
                                val raw = row.getOrElse(colIdx) { "" }
                                val isNull = raw.equals("NULL", ignoreCase = true)
                                TableCellText(
                                    text = raw,
                                    width = colWidths[colIdx],
                                    padH = cellPadH,
                                    fontSize = fontSize,
                                    isHeader = false,
                                    isNull = isNull
                                )
                            }
                        }
                        if (rowIdx < table.rows.lastIndex) {
                            HorizontalDivider(color = borderColor.copy(alpha = 0.45f), thickness = 0.75.dp)
                        }
                    }
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .padding(horizontal = 10.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = (table.footer ?: "${table.rows.size} rows") + " · ${table.columns.size} cols",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (onSaveImage != null) {
                Surface(
                    onClick = onSaveImage,
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("table_save_image_button")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Image,
                            contentDescription = "Save whole table as PNG or JPEG",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = "PNG / JPG",
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TableCellText(
    text: String,
    width: Dp,
    padH: Dp,
    fontSize: androidx.compose.ui.unit.TextUnit,
    isHeader: Boolean,
    isNull: Boolean
) {
    Box(
        modifier = Modifier
            .width(width)
            .padding(horizontal = padH),
        contentAlignment = Alignment.CenterStart
    ) {
        if (isNull && !isHeader) {
            Surface(
                shape = RoundedCornerShape(4.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHighest
            ) {
                Text(
                    text = "NULL",
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                    fontFamily = FontFamily.Monospace,
                    fontSize = (fontSize.value * 0.85f).coerceAtLeast(6f).sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            Text(
                text = text,
                fontSize = fontSize,
                fontWeight = if (isHeader) FontWeight.Bold else FontWeight.Normal,
                color = if (isHeader) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun StatusResultCard(block: SqlOutputBlock.Status, zoom: Float) {
    val bg = if (block.isError) {
        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f)
    } else {
        Color(0xFF10B981).copy(alpha = 0.12f)
    }
    val fg = if (block.isError) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val iconTint = if (block.isError) {
        MaterialTheme.colorScheme.error
    } else {
        Color(0xFF059669)
    }

    SelectionContainer {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = bg,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Top
            ) {
                Icon(
                    imageVector = if (block.isError) Icons.Rounded.ErrorOutline else Icons.Rounded.CheckCircle,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(16.dp).padding(top = 1.dp)
                )
                Text(
                    text = block.message,
                    fontSize = (12f * zoom.coerceIn(0.75f, 1.4f)).sp,
                    color = fg,
                    lineHeight = (17f * zoom.coerceIn(0.75f, 1.4f)).sp
                )
            }
        }
    }
}

@Composable
private fun CodeResultCard(block: SqlOutputBlock.Code, zoom: Float) {
    val clipboard = LocalClipboardManager.current
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = block.title,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
                IconButton(
                    onClick = { clipboard.setText(AnnotatedString(block.sql)) }
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = "Copy SQL",
                        modifier = Modifier.size(15.dp)
                    )
                }
            }
            SelectionContainer {
                Text(
                    text = block.sql,
                    fontFamily = FontFamily.Monospace,
                    fontSize = (11.5f * zoom.coerceIn(0.65f, 1.5f)).sp,
                    lineHeight = (16f * zoom.coerceIn(0.65f, 1.5f)).sp,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

@Composable
private fun RowInspectorDialog(
    columns: List<String>,
    row: List<String>,
    onDismiss: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Row details") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                columns.forEachIndexed { idx, col ->
                    val value = row.getOrElse(idx) { "" }
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = col,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                            SelectionContainer {
                                Text(
                                    text = value,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = {
                val tsv = columns.zip(row).joinToString("\n") { (c, v) -> "$c: $v" }
                clipboard.setText(AnnotatedString(tsv))
            }) { Text("Copy row") }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}

/**
 * Full-screen dialog wrapper for viewing wide database tables with Fit, two-finger pinch-zoom,
 * and PNG/JPG export without losing screen space to the SQL editor pad.
 */
@Composable
fun SqlFullScreenCanvasDialog(
    entries: List<SqlCanvasEntry>,
    emptyTitle: String,
    emptySubtitle: String,
    quickQueries: List<String>,
    onRunQuery: (String) -> Unit,
    onSaveTableImage: ((SqlOutputBlock.Table, String) -> Unit)? = null,
    onDismiss: () -> Unit
) {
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
            SqlCanvasFeed(
                entries = entries,
                emptyTitle = emptyTitle,
                emptySubtitle = emptySubtitle,
                quickQueries = quickQueries,
                onRunQuery = onRunQuery,
                onSaveTableImage = onSaveTableImage,
                isFullScreen = true,
                onToggleFullScreen = onDismiss,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(6.dp)
            )
        }
    }
}
