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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.converter.FileFormatUtils
import com.example.data.ViewerSavedFile
import com.example.ui.components.FormatExtensionBadge
import com.example.ui.theme.StatusError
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
    refreshTick: Long,
    onQueryChange: (String) -> Unit,
    onFilterChange: (ViewerLibraryFilter) -> Unit,
    onOpenSaved: (ViewerSavedFile) -> Unit,
    onTogglePin: (ViewerSavedFile) -> Unit,
    onRefreshFromOriginal: (ViewerSavedFile) -> Unit,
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
                Text(
                    text = "RECENTLY VIEWED (${items.size})",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp)
                )

                OutlinedTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    modifier = Modifier.fillMaxWidth().testTag("viewer_search_input"),
                    singleLine = true,
                    placeholder = { Text("Search recently viewed files…") },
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
                            "No matching files",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            "Try clearing your search or open a new file above.",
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
                    onRefreshFromOriginal = { onRefreshFromOriginal(item) },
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
    onRefreshFromOriginal: () -> Unit,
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
                    if (item.hasUpdateAvailable) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = StatusWarning.copy(alpha = 0.12f)
                        ) {
                            Text(
                                text = "Updated",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold, fontSize = 10.sp),
                                color = StatusWarning,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                maxLines = 1
                            )
                        }
                    }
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
                            text = { Text("Refresh copy") },
                            leadingIcon = { Icon(Icons.Rounded.Sync, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onRefreshFromOriginal()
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
                        text = { Text("Remove from recent", color = StatusError) },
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
