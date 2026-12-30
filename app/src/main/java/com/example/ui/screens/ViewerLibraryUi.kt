package com.example.ui.screens

import android.text.format.DateUtils
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.converter.FileFormatUtils
import com.example.data.ViewerSavedFile
import com.example.ui.components.AyoButton
import com.example.ui.components.AyoOutlinedButton
import com.example.ui.components.AyoShape
import com.example.ui.components.FormatExtensionBadge
import com.example.ui.theme.StatusError
import com.example.ui.theme.StatusSuccess
import com.example.ui.theme.StatusWarning

enum class ViewerLibraryFilter(val label: String) {
    ALL("All"),
    PINNED("Pinned"),
    DOCS("Docs"),
    PDF("PDF"),
    OTHER("Other")
}

@Composable
internal fun ViewerLibraryList(
    items: List<ViewerSavedFile>,
    query: String,
    filter: ViewerLibraryFilter,
    autoSaveEnabled: Boolean,
    refreshTick: Long,
    onQueryChange: (String) -> Unit,
    onFilterChange: (ViewerLibraryFilter) -> Unit,
    onToggleAutoSave: (Boolean) -> Unit,
    onOpenSaved: (ViewerSavedFile) -> Unit,
    onTogglePin: (ViewerSavedFile) -> Unit,
    onUpdateFromOriginal: (ViewerSavedFile) -> Unit,
    onDeleteOriginal: (ViewerSavedFile) -> Unit,
    onSendToConvert: (ViewerSavedFile) -> Unit,
    onShareSaved: (ViewerSavedFile) -> Unit,
    onRemoveSaved: (ViewerSavedFile) -> Unit,
    modifier: Modifier = Modifier
) {
    val filtered = remember(items, query, filter) {
        val q = query.trim().lowercase()
        items.filter { item ->
            val matchesQuery = q.isEmpty() ||
                item.displayName.lowercase().contains(q) ||
                item.extension.lowercase().contains(q)
            val ext = item.extension.lowercase()
            val matchesFilter = when (filter) {
                ViewerLibraryFilter.ALL -> true
                ViewerLibraryFilter.PINNED -> item.pinned
                ViewerLibraryFilter.DOCS -> ext in setOf("docx", "docm", "doc", "xlsx", "xlsm", "xls", "pptx", "ppt", "odt", "ods", "odp", "txt", "csv", "tsv", "rtf")
                ViewerLibraryFilter.PDF -> ext == "pdf"
                ViewerLibraryFilter.OTHER -> ext != "pdf" && ext !in setOf("docx", "docm", "doc", "xlsx", "xlsm", "xls", "pptx", "ppt", "odt", "ods", "odp", "txt", "csv", "tsv", "rtf")
            }
            matchesQuery && matchesFilter
        }
    }

    LazyColumn(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(bottom = 16.dp)
    ) {
        item(key = "viewer_controls") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "RECENT & SAVED (${items.size})",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FilterChip(
                        selected = autoSaveEnabled,
                        onClick = { onToggleAutoSave(!autoSaveEnabled) },
                        label = {
                            Text(
                                if (autoSaveEnabled) "Auto-save: On" else "Auto-save: Off",
                                style = MaterialTheme.typography.labelSmall
                            )
                        },
                        leadingIcon = {
                            Icon(
                                if (autoSaveEnabled) Icons.Rounded.CheckCircle else Icons.Rounded.SaveAlt,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                        },
                        modifier = Modifier.testTag("viewer_autosave_chip")
                    )
                }

                OutlinedTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    modifier = Modifier.fillMaxWidth().testTag("viewer_search_input"),
                    singleLine = true,
                    placeholder = { Text("Search saved files…") },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { onQueryChange("") }) {
                                Icon(Icons.Rounded.Close, contentDescription = "Clear search")
                            }
                        }
                    },
                    shape = RoundedCornerShape(14.dp)
                )

                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ViewerLibraryFilter.entries.forEach { tab ->
                        FilterChip(
                            selected = filter == tab,
                            onClick = { onFilterChange(tab) },
                            label = { Text(tab.label, maxLines = 1) }
                        )
                    }
                }
            }
        }

        if (filtered.isEmpty()) {
            item(key = "viewer_no_matches") {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            "No matching saved files",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            "Try clearing the filter or tap Open any file above.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else {
            items(filtered, key = { it.id }) { item ->
                ViewerSavedCard(
                    item = item,
                    refreshTick = refreshTick,
                    onOpen = { onOpenSaved(item) },
                    onTogglePin = { onTogglePin(item) },
                    onUpdateFromOriginal = { onUpdateFromOriginal(item) },
                    onDeleteOriginal = { onDeleteOriginal(item) },
                    onSendToConvert = { onSendToConvert(item) },
                    onShare = { onShareSaved(item) },
                    onRemove = { onRemoveSaved(item) }
                )
            }
        }
    }
}

@Composable
private fun ViewerSavedCard(
    item: ViewerSavedFile,
    refreshTick: Long,
    onOpen: () -> Unit,
    onTogglePin: () -> Unit,
    onUpdateFromOriginal: () -> Unit,
    onDeleteOriginal: () -> Unit,
    onSendToConvert: () -> Unit,
    onShare: () -> Unit,
    onRemove: () -> Unit
) {
    var menuOpen by remember { mutableStateOf(false) }
    val relTime = remember(item.lastOpenedAt, refreshTick) {
        DateUtils.getRelativeTimeSpanString(
            item.lastOpenedAt,
            System.currentTimeMillis(),
            DateUtils.MINUTE_IN_MILLIS
        ).toString()
    }
    val hasLinkedOriginal = !item.sourceUri.isNullOrBlank() && !item.originalDeleted

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = 1.dp,
            color = if (item.hasUpdateAvailable) {
                StatusWarning.copy(alpha = 0.65f)
            } else {
                MaterialTheme.colorScheme.outlineVariant
            }
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .testTag("viewer_saved_card_${item.id}")
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FormatExtensionBadge(label = item.extension)
            Spacer(Modifier.width(12.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = item.displayName,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "${FileFormatUtils.formatBytes(item.sizeBytes)} · $relTime",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    ViewerStatusTag(
                        hasUpdate = item.hasUpdateAvailable,
                        originalDeleted = item.originalDeleted,
                        hasOriginal = hasLinkedOriginal
                    )
                }
            }
            IconButton(
                onClick = onTogglePin,
                modifier = Modifier.testTag("viewer_pin_button_${item.id}")
            ) {
                Icon(
                    imageVector = if (item.pinned) Icons.Rounded.PushPin else Icons.Outlined.PushPin,
                    contentDescription = if (item.pinned) "Unpin file" else "Pin file",
                    tint = if (item.pinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
            }
            Box {
                IconButton(
                    onClick = { menuOpen = true },
                    modifier = Modifier.testTag("viewer_more_button_${item.id}")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.MoreVert,
                        contentDescription = "File options",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                }
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false }
                ) {
                    if (hasLinkedOriginal) {
                        DropdownMenuItem(
                            text = { Text(if (item.hasUpdateAvailable) "Update copy (new changes)" else "Update copy from original") },
                            leadingIcon = { Icon(Icons.Rounded.Sync, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onUpdateFromOriginal()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Delete original (keep in Ayo)") },
                            leadingIcon = { Icon(Icons.Rounded.DeleteSweep, contentDescription = null, tint = StatusWarning) },
                            onClick = {
                                menuOpen = false
                                onDeleteOriginal()
                            }
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("Convert this file") },
                        leadingIcon = { Icon(Icons.Rounded.SwapHoriz, contentDescription = null) },
                        onClick = {
                            menuOpen = false
                            onSendToConvert()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Share") },
                        leadingIcon = { Icon(Icons.Rounded.Share, contentDescription = null) },
                        onClick = {
                            menuOpen = false
                            onShare()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Remove from Viewer", color = StatusError) },
                        leadingIcon = { Icon(Icons.Rounded.DeleteOutline, contentDescription = null, tint = StatusError) },
                        onClick = {
                            menuOpen = false
                            onRemove()
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun ViewerStatusTag(
    hasUpdate: Boolean,
    originalDeleted: Boolean,
    hasOriginal: Boolean
) {
    val (label, tint) = when {
        hasUpdate -> "Update available" to StatusWarning
        originalDeleted || !hasOriginal -> "Offline only" to StatusSuccess
        else -> "Saved" to MaterialTheme.colorScheme.primary
    }
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = tint.copy(alpha = 0.12f)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold, fontSize = 10.sp),
            color = tint,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            maxLines = 1
        )
    }
}

/**
 * Floating "Update" pill shown inside the document Viewer so the user can update their
 * saved copy from the original or delete the external original to prevent duplicates.
 */
@Composable
internal fun FloatingUpdatePill(
    savedItem: ViewerSavedFile?,
    busy: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val hasUpdate = savedItem?.hasUpdateAvailable == true
    val containerColor = when {
        hasUpdate -> StatusWarning
        savedItem == null -> Color(0xFF1E293B)
        else -> Color(0xFF1D4ED8)
    }
    val label = when {
        busy -> "Working…"
        savedItem == null -> "Save local"
        hasUpdate -> "Update available"
        else -> "Update"
    }
    val icon = when {
        savedItem == null -> Icons.Rounded.SaveAlt
        else -> Icons.Rounded.Sync
    }

    Surface(
        onClick = { if (!busy) onClick() },
        shape = RoundedCornerShape(50),
        color = containerColor,
        contentColor = Color.White,
        shadowElevation = 6.dp,
        modifier = modifier
            .heightIn(min = 48.dp)
            .testTag("viewer_floating_update_button")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (busy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = Color.White
                )
            } else {
                Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                maxLines = 1
            )
        }
    }
}

@Composable
internal fun ViewerCopyOptionsDialog(
    fileName: String,
    savedItem: ViewerSavedFile?,
    busy: Boolean,
    statusNote: String?,
    onSaveNow: () -> Unit,
    onUpdateFromOriginal: () -> Unit,
    onDeleteOriginal: () -> Unit,
    onSendToConvert: () -> Unit,
    onRemoveSavedCopy: () -> Unit,
    onDismiss: () -> Unit
) {
    var confirmDeleteOriginal by remember { mutableStateOf(false) }
    val hasLinkedOriginal = savedItem != null && !savedItem.sourceUri.isNullOrBlank() && !savedItem.originalDeleted

    if (confirmDeleteOriginal) {
        AlertDialog(
            onDismissRequest = { confirmDeleteOriginal = false },
            title = { Text("Delete original file?") },
            text = {
                Text(
                    "Your offline copy stays safely saved inside Ayo Converter's Viewer, and the original copy on device storage will be removed so there are no duplicates."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDeleteOriginal = false
                        onDeleteOriginal()
                    }
                ) {
                    Text("Delete original", color = StatusError)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteOriginal = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = fileName,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleMedium
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val summary = when {
                    savedItem == null ->
                        "This file is only open temporarily. Save a deduplicated local copy inside Viewer so you can reopen it anytime without searching."
                    savedItem.originalDeleted ->
                        "Saved offline in Ayo Converter (${FileFormatUtils.formatBytes(savedItem.sizeBytes)}). External original was deleted — zero duplicates."
                    savedItem.sourceUri.isNullOrBlank() ->
                        "Saved offline in Ayo Converter (${FileFormatUtils.formatBytes(savedItem.sizeBytes)})."
                    savedItem.hasUpdateAvailable ->
                        "The original file on storage changed. Tap Update copy below to refresh Ayo Converter's copy in place (no duplicates)."
                    else ->
                        "Saved locally in Ayo Converter (${FileFormatUtils.formatBytes(savedItem.sizeBytes)}). Reopening never creates duplicates."
                }
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (!statusNote.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.1f)
                    ) {
                        Text(
                            text = statusNote,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.fillMaxWidth().padding(10.dp)
                        )
                    }
                }

                if (savedItem == null) {
                    AyoButton(
                        onClick = onSaveNow,
                        enabled = !busy,
                        shape = AyoShape,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) {
                        Icon(Icons.Rounded.SaveAlt, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                        Text("Save locally to Viewer")
                    }
                } else {
                    if (hasLinkedOriginal) {
                        AyoButton(
                            onClick = onUpdateFromOriginal,
                            enabled = !busy,
                            shape = AyoShape,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        ) {
                            Icon(Icons.Rounded.Sync, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                            Text("Update copy from original")
                        }
                        AyoOutlinedButton(
                            onClick = { confirmDeleteOriginal = true },
                            enabled = !busy,
                            shape = AyoShape,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        ) {
                            Icon(
                                Icons.Rounded.DeleteSweep,
                                contentDescription = null,
                                tint = StatusWarning,
                                modifier = Modifier.padding(end = 8.dp)
                            )
                            Text("Delete original (avoid duplicate)", color = StatusWarning)
                        }
                    }
                    AyoOutlinedButton(
                        onClick = onSendToConvert,
                        enabled = !busy,
                        shape = AyoShape,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) {
                        Icon(Icons.Rounded.SwapHoriz, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                        Text("Convert this file")
                    }
                    TextButton(
                        onClick = onRemoveSavedCopy,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) {
                        Icon(
                            Icons.Rounded.DeleteOutline,
                            contentDescription = null,
                            tint = StatusError,
                            modifier = Modifier.padding(end = 8.dp)
                        )
                        Text("Remove saved copy from Viewer", color = StatusError)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Done")
            }
        }
    )
}
