package com.example.ui.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

private enum class ToolsTab(val label: String) {
    CONVERTERS("Converters"), IMAGES("Images"), RESCUE("Rescue"), MARIADB("MariaDB")
}

/** One tab row for converters, image tools, and the offline File Rescue engine. */
@Composable
fun ToolsScreen(customTreeUri: String?) {
    var tab by rememberSaveable { mutableStateOf(ToolsTab.CONVERTERS) }
    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(selected = tab == ToolsTab.CONVERTERS, onClick = { tab = ToolsTab.CONVERTERS },
                label = { Text(ToolsTab.CONVERTERS.label) })
            FilterChip(selected = tab == ToolsTab.IMAGES, onClick = { tab = ToolsTab.IMAGES },
                label = { Text(ToolsTab.IMAGES.label) })
            FilterChip(selected = tab == ToolsTab.RESCUE, onClick = { tab = ToolsTab.RESCUE },
                label = { Text(ToolsTab.RESCUE.label) })
            FilterChip(selected = tab == ToolsTab.MARIADB, onClick = { tab = ToolsTab.MARIADB },
                label = { Text(ToolsTab.MARIADB.label) })
        }
        Column(Modifier.weight(1f)) {
            when (tab) {
                ToolsTab.CONVERTERS -> TerminalScreen(customTreeUri)
                ToolsTab.IMAGES -> ImagesScreen(customTreeUri)
                ToolsTab.RESCUE -> RescueScreen(customTreeUri)
                ToolsTab.MARIADB -> MariaDbScreen()
            }
        }
    }
}
