package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

private enum class ToolsTab(val label: String) {
    CONVERTERS("Converters"), IMAGES("Images"), RESCUE("Rescue"), MARIADB("Database")
}

/**
 * One tab row for converters, image tools, File Rescue, and the full-height SQL Database workspace.
 * When Database is active, chrome auto-collapses so the zoomable table canvas and line-numbered
 * SQL pad get almost the entire phone screen.
 */
@Composable
fun ToolsScreen(
    customTreeUri: String?,
    onSetFullWorkspace: (Boolean) -> Unit = {}
) {
    var tab by rememberSaveable { mutableStateOf(ToolsTab.CONVERTERS) }
    var showChromeInDb by rememberSaveable { mutableStateOf(false) }

    val fullWorkspace = tab == ToolsTab.MARIADB && !showChromeInDb
    LaunchedEffect(fullWorkspace) {
        onSetFullWorkspace(fullWorkspace)
    }
    DisposableEffect(Unit) {
        onDispose { onSetFullWorkspace(false) }
    }
    BackHandler(enabled = fullWorkspace) {
        showChromeInDb = true
    }

    Column(Modifier.fillMaxSize()) {
        if (!fullWorkspace) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilterChip(selected = tab == ToolsTab.CONVERTERS, onClick = { tab = ToolsTab.CONVERTERS },
                    label = { Text(ToolsTab.CONVERTERS.label) })
                FilterChip(selected = tab == ToolsTab.IMAGES, onClick = { tab = ToolsTab.IMAGES },
                    label = { Text(ToolsTab.IMAGES.label) })
                FilterChip(selected = tab == ToolsTab.RESCUE, onClick = { tab = ToolsTab.RESCUE },
                    label = { Text(ToolsTab.RESCUE.label) })
                FilterChip(selected = tab == ToolsTab.MARIADB, onClick = {
                    tab = ToolsTab.MARIADB
                    showChromeInDb = false
                }, label = { Text(ToolsTab.MARIADB.label) })
            }
        }
        Column(Modifier.weight(1f)) {
            when (tab) {
                ToolsTab.CONVERTERS -> TerminalScreen(customTreeUri)
                ToolsTab.IMAGES -> ImagesScreen(customTreeUri)
                ToolsTab.RESCUE -> RescueScreen(customTreeUri)
                ToolsTab.MARIADB -> MariaDbScreen(
                    customTreeUri = customTreeUri,
                    isChromeVisible = showChromeInDb,
                    onToggleChrome = { showChromeInDb = !showChromeInDb }
                )
            }
        }
    }
}
