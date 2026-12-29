package com.example.ui.screens

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.converter.FileFormatUtils
import com.example.converter.OutputStorage
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Storage
import com.example.database.SqlCanvasEntry
import com.example.database.SqlOutputBlock
import com.example.database.SqlOutputParser
import com.example.database.SqlTableImageExporter
import com.example.database.mariadb.MariaDbConfig
import com.example.database.mariadb.MariaDbManager
import com.example.database.mariadb.MariaDbServerState
import com.example.database.mariadb.MariaDbService
import com.example.ui.components.AutoRefreshOnResume
import com.example.ui.components.AyoButton
import com.example.ui.components.AyoOutlinedButton
import com.example.ui.components.AyoPullToRefreshBox
import com.example.ui.components.AyoShape
import com.example.ui.components.AyoTextButton
import com.example.ui.components.ExportTableImageDialog
import com.example.ui.components.SqlCanvasFeed
import com.example.ui.components.SqlCodePad
import com.example.ui.components.SqlFullScreenCanvasDialog
import com.example.ui.components.SqlFullScreenEditorDialog
import com.example.ui.components.SqlPadToolbar
import com.example.ui.components.SqlSnippetsDialog
import com.example.ui.components.TableShortcutsDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun queryMariaDisplayName(context: Context, uri: Uri): String {
    val queried = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) c.getString(idx) else null
                } else null
            }
    }.getOrNull()
    return queried?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "import.sql"
}

private fun formatMariaNow(): String =
    SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

/**
 * Full-height MariaDB SQL workspace: compact status/action bar, pinch-zoomable visual
 * table output on top, draggable divider, and line-numbered SQL code pad below.
 */
@Composable
fun MariaDbRealPanel(
    customTreeUri: String?,
    onSwitchToSqliteWithFile: (Uri, String) -> Unit,
    onSwitchToSqlite: () -> Unit
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val manager = remember { MariaDbManager.getInstance(context) }
    val storage = remember { OutputStorage(context) }
    val serverState by manager.state.collectAsStateWithLifecycle()
    val density = LocalDensity.current

    var activeSession by remember { mutableIntStateOf(1) }
    var nextEntryId by remember { mutableLongStateOf(1L) }
    var entriesS1 by remember { mutableStateOf(listOf<SqlCanvasEntry>()) }
    var entriesS2 by remember { mutableStateOf(listOf<SqlCanvasEntry>()) }
    var input by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(listOf<String>()) }
    var historyIndex by remember { mutableIntStateOf(-1) }
    var outputFraction by rememberSaveable { mutableFloatStateOf(0.56f) }
    var showExportDialog by remember { mutableStateOf(false) }
    var exportTables by remember { mutableStateOf(listOf<String>()) }
    var showDbDialog by remember { mutableStateOf(false) }
    var dbList by remember { mutableStateOf(listOf<String>()) }
    var newDbName by remember { mutableStateOf("") }
    var showTablesDialog by remember { mutableStateOf(false) }
    var shortcutTables by remember { mutableStateOf(listOf<String>()) }
    var showSnippetsDialog by remember { mutableStateOf(false) }
    var pendingTableImage by remember { mutableStateOf<Pair<SqlOutputBlock.Table, String>?>(null) }
    var fullScreenOutput by remember { mutableStateOf(false) }
    var fullScreenEditor by remember { mutableStateOf(false) }

    val notifLauncher = rememberLauncherForActivityResult(RequestPermission()) {
        MariaDbService.start(context)
    }

    fun startServerSafely() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        MariaDbService.start(context)
    }

    var isRechecking by remember { mutableStateOf(false) }

    fun recheckBinaries(manual: Boolean = false) {
        if (isRechecking) return
        scope.launch {
            if (manual) isRechecking = true
            try {
                withContext(Dispatchers.IO) { manager.refreshBinaryStatus() }
                if (manual) delay(280)
            } finally {
                isRechecking = false
            }
        }
    }

    LaunchedEffect(Unit) {
        manager.refreshBinaryStatus()
    }

    AutoRefreshOnResume {
        if (serverState is MariaDbServerState.MissingBinaries) {
            recheckBinaries(manual = false)
        }
    }

    fun pushEntry(session: Int, badge: String, query: String, rawOutput: String, ok: Boolean) {
        val entry = SqlCanvasEntry(
            id = nextEntryId++,
            badge = badge,
            query = query,
            blocks = SqlOutputParser.parse(rawOutput, ok),
            ok = ok,
            timeLabel = formatMariaNow()
        )
        if (session == 1) entriesS1 = (entriesS1 + entry).takeLast(50)
        else entriesS2 = (entriesS2 + entry).takeLast(50)
    }

    fun runSql(sql: String) {
        val trimmed = sql.trim()
        if (busy || trimmed.isEmpty()) return
        val session = activeSession
        busy = true
        history = (listOf(trimmed) + history.filterNot { it == trimmed }).take(30)
        historyIndex = -1
        scope.launch {
            val res = withContext(Dispatchers.IO) { manager.execute(session, trimmed) }
            pushEntry(session, "${manager.activeDbFor(session)} · S$session", trimmed, res.output, res.ok)
            busy = false
        }
    }

    val importPicker = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if (uri == null || busy) return@rememberLauncherForActivityResult
        val fileName = queryMariaDisplayName(context, uri)
        val ext = FileFormatUtils.extensionOf(fileName)
        if (ext in setOf("db", "sqlite", "sqlite3")) {
            onSwitchToSqliteWithFile(uri, fileName)
            return@rememberLauncherForActivityResult
        }
        val session = activeSession
        busy = true
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                manager.importFile(session, context.contentResolver, uri, fileName)
            }
            if (res.routeToSqlite) {
                busy = false
                onSwitchToSqliteWithFile(uri, fileName)
            } else {
                pushEntry(session, "IMPORT · S$session", "IMPORT '$fileName'", res.output, res.ok)
                busy = false
            }
        }
    }

    fun openExport() {
        if (busy) return
        val session = activeSession
        scope.launch {
            exportTables = withContext(Dispatchers.IO) { manager.listTables(session) }
            showExportDialog = true
        }
    }

    fun openDbDialog() {
        if (busy) return
        val session = activeSession
        scope.launch {
            dbList = withContext(Dispatchers.IO) { manager.listDatabases(session) }
            showDbDialog = true
        }
    }

    fun openTablesDialog() {
        if (busy) return
        val session = activeSession
        scope.launch {
            shortcutTables = withContext(Dispatchers.IO) { manager.listTables(session) }
            showTablesDialog = true
        }
    }

    fun exportTableCsvNow(table: String) {
        if (busy) return
        val session = activeSession
        val dbName = manager.activeDbFor(session)
        busy = true
        scope.launch {
            val (msg, ok) = withContext(Dispatchers.IO) {
                runCatching {
                    val out = manager.exportTableCsv(session, storage, dbName, table, customTreeUri)
                    "Saved CSV: ${out.fileName} (${FileFormatUtils.formatBytes(out.sizeBytes)}) in ${storage.locationLabel(customTreeUri, null)}" to true
                }.getOrElse { "Export failed: ${it.message}" to false }
            }
            pushEntry(session, "EXPORT", "EXPORT '$table' AS .csv", msg, ok)
            busy = false
        }
    }

    val state = serverState
    val currentEntries = if (activeSession == 1) entriesS1 else entriesS2

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 10.dp, vertical = 2.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (state is MariaDbServerState.MissingBinaries) {
            AyoPullToRefreshBox(
                isRefreshing = isRechecking,
                onRefresh = { recheckBinaries(manual = true) },
                modifier = Modifier.fillMaxSize()
            ) {
                MissingMariaDbCard(
                    missing = state.missingFiles,
                    expectedDir = state.expectedDir,
                    onSwitchToSqlite = onSwitchToSqlite,
                    onRecheck = { recheckBinaries(manual = true) }
                )
            }
            return@Column
        }

        // One slim scrollable row starting with Import DB on the left per wireframe
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            AyoButton(
                onClick = { importPicker.launch(arrayOf("*/*")) },
                enabled = !busy,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                modifier = Modifier.minimumInteractiveComponentSize().testTag("mariadb_import_button")
            ) { Text("Import DB", fontSize = 12.sp) }
            val dotColor = when (state) {
                is MariaDbServerState.Running -> Color(0xFF10B981)
                is MariaDbServerState.Starting -> Color(0xFFF59E0B)
                MariaDbServerState.Stopped -> Color(0xFF64748B)
                is MariaDbServerState.Error -> Color(0xFFEF4444)
                is MariaDbServerState.MissingBinaries -> Color(0xFFEF4444)
            }
            Box(
                modifier = Modifier
                    .padding(horizontal = 4.dp)
                    .size(9.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            if (state is MariaDbServerState.Running) {
                AyoOutlinedButton(
                    onClick = { MariaDbService.stop(context) },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier.minimumInteractiveComponentSize().testTag("mariadb_stop_button")
                ) {
                    Icon(Icons.Rounded.Stop, contentDescription = "Stop server", modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(2.dp))
                    Text("Stop", fontSize = 11.sp)
                }
            } else {
                AyoOutlinedButton(
                    onClick = { startServerSafely() },
                    enabled = state !is MariaDbServerState.Starting,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier.minimumInteractiveComponentSize().testTag("mariadb_start_button")
                ) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = "Start server", modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(2.dp))
                    Text("Start", fontSize = 11.sp)
                }
            }
            FilterChip(
                selected = activeSession == 1,
                onClick = { activeSession = 1 },
                label = { Text("S1", fontSize = 11.sp) },
                modifier = Modifier.testTag("mariadb_session_1")
            )
            FilterChip(
                selected = activeSession == 2,
                onClick = { activeSession = 2 },
                label = { Text("S2", fontSize = 11.sp) },
                modifier = Modifier.testTag("mariadb_session_2")
            )
            Surface(
                onClick = { openDbDialog() },
                enabled = !busy && state is MariaDbServerState.Running,
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("mariadb_db_selector")
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Storage,
                        contentDescription = "Switch MariaDB database",
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = manager.activeDbFor(activeSession),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                }
            }
            AyoTextButton(
                onClick = { openDbDialog() },
                enabled = !busy && state is MariaDbServerState.Running,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.testTag("mariadb_databases_button")
            ) { Text("DBs", fontSize = 12.sp) }
            AyoTextButton(
                onClick = { openTablesDialog() },
                enabled = !busy && state is MariaDbServerState.Running,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.testTag("mariadb_tables_button")
            ) { Text("Tables", fontSize = 12.sp) }
            AyoTextButton(
                onClick = { openExport() },
                enabled = !busy && state is MariaDbServerState.Running,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.testTag("mariadb_export_button")
            ) { Text("Export", fontSize = 12.sp) }
            AyoTextButton(
                onClick = { runSql("HELP;") },
                enabled = !busy,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.testTag("mariadb_help_button")
            ) { Text("Help", fontSize = 12.sp) }
            AyoTextButton(
                onClick = {
                    if (activeSession == 1) entriesS1 = emptyList()
                    else entriesS2 = emptyList()
                },
                enabled = !busy,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.testTag("mariadb_clear_button")
            ) { Text("Clear", fontSize = 12.sp) }
        }

        if (state is MariaDbServerState.Error) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    state.message + (if (state.logTail.isNotBlank()) "\n${state.logTail}" else ""),
                    modifier = Modifier.padding(8.dp),
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 3
                )
            }
        }

        if (busy || state is MariaDbServerState.Starting) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        // Resizable split: Zoomable Output Canvas (top) | Line-Numbered SQL Pad (bottom)
        BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth()) {
            val totalPx = with(density) { maxHeight.toPx().coerceAtLeast(1f) }
            Column(modifier = Modifier.fillMaxSize()) {
                SqlCanvasFeed(
                    entries = currentEntries,
                    emptyTitle = "MariaDB Output · S$activeSession",
                    emptySubtitle = "Pinch or tap Fit to see whole tables.",
                    quickQueries = listOf(
                        "SHOW DATABASES;",
                        "SHOW TABLES;",
                        "SELECT VERSION();"
                    ),
                    onRunQuery = { runSql(it) },
                    onSaveTableImage = { table, title -> pendingTableImage = table to title },
                    onToggleFullScreen = { fullScreenOutput = true },
                    modifier = Modifier
                        .weight(outputFraction)
                        .fillMaxWidth()
                        .testTag("mariadb_canvas_feed")
                )

                SqlSplitHandle { deltaPx ->
                    outputFraction = (outputFraction + (deltaPx / totalPx)).coerceIn(0.26f, 0.76f)
                }

                Column(
                    modifier = Modifier
                        .weight(1f - outputFraction)
                        .fillMaxWidth()
                        .padding(bottom = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    SqlPadToolbar(
                        lineCount = maxOf(1, input.count { it == '\n' } + 1),
                        canRun = !busy && input.isNotBlank(),
                        hasHistory = history.isNotEmpty(),
                        onHistoryPrev = {
                            val next = (historyIndex + 1).coerceAtMost(history.lastIndex)
                            historyIndex = next
                            input = history[next]
                        },
                        onInsert = { snippet -> input += snippet },
                        onClearInput = { input = "" },
                        onRun = {
                            val toRun = input
                            runSql(toRun)
                        },
                        onOpenSnippets = { showSnippetsDialog = true },
                        onExpandEditor = { fullScreenEditor = true }
                    )
                    SqlCodePad(
                        value = input,
                        onValueChange = { input = it },
                        placeholder = "-- MariaDB S$activeSession (supports DELIMITER //)\nSELECT * FROM ...;",
                        enabled = !busy,
                        minDisplayLines = 6,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }

    if (fullScreenOutput) {
        SqlFullScreenCanvasDialog(
            entries = currentEntries,
            emptyTitle = "MariaDB Output · S$activeSession",
            emptySubtitle = "Pinch or tap Fit to see whole tables.",
            quickQueries = listOf(
                "SHOW DATABASES;",
                "SHOW TABLES;",
                "SELECT VERSION();"
            ),
            onRunQuery = { runSql(it) },
            onSaveTableImage = { table, title -> pendingTableImage = table to title },
            onDismiss = { fullScreenOutput = false }
        )
    }

    if (fullScreenEditor) {
        SqlFullScreenEditorDialog(
            title = "Edit text · MariaDB S$activeSession",
            value = input,
            onValueChange = { input = it },
            placeholder = "-- MariaDB S$activeSession (supports DELIMITER //)\nSELECT * FROM ...;",
            canRun = !busy && input.isNotBlank(),
            hasHistory = history.isNotEmpty(),
            onHistoryPrev = {
                val next = (historyIndex + 1).coerceAtMost(history.lastIndex)
                historyIndex = next
                input = history[next]
            },
            onOpenSnippets = { showSnippetsDialog = true },
            onRun = { runSql(input) },
            onDismiss = { fullScreenEditor = false }
        )
    }

    if (showExportDialog) {
        val dbName = manager.activeDbFor(activeSession)
        ExportMariaDbDialog(
            dbName = dbName,
            tables = exportTables,
            onExportSql = {
                showExportDialog = false
                busy = true
                scope.launch {
                    val (msg, ok) = withContext(Dispatchers.IO) {
                        runCatching {
                            val out = manager.exportSqlDump(storage, dbName, customTreeUri)
                            "Saved dump: ${out.fileName} (${FileFormatUtils.formatBytes(out.sizeBytes)}) in ${storage.locationLabel(customTreeUri, null)}" to true
                        }.getOrElse { "Export failed: ${it.message}" to false }
                    }
                    pushEntry(activeSession, "EXPORT", "EXPORT '$dbName' AS .sql", msg, ok)
                    busy = false
                }
            },
            onExportCsv = { table ->
                showExportDialog = false
                exportTableCsvNow(table)
            },
            onDismiss = { showExportDialog = false }
        )
    }

    if (showDbDialog) {
        val currentDb = manager.activeDbFor(activeSession)
        AlertDialog(
            onDismissRequest = { showDbDialog = false },
            title = { Text("MariaDB databases") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 220.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        dbList.forEach { db ->
                            val isActive = db == currentDb
                            Surface(
                                shape = AyoShape,
                                color = if (isActive) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clip(AyoShape)
                                    .clickable {
                                        showDbDialog = false
                                        runSql("USE ${MariaDbConfig.quoteMariaIdent(db)};")
                                    }
                            ) {
                                Box(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    contentAlignment = Alignment.CenterStart
                                ) {
                                    Text(
                                        text = if (isActive) "$db (active)" else db,
                                        fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal,
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                }
                            }
                        }
                    }
                    HorizontalDivider()
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OutlinedTextField(
                            value = newDbName,
                            onValueChange = { newDbName = it },
                            modifier = Modifier.weight(1f),
                            placeholder = { Text("New database name") },
                            singleLine = true,
                            shape = AyoShape
                        )
                        IconButton(
                            onClick = {
                                val trimmed = newDbName.trim()
                                if (trimmed.isNotEmpty()) {
                                    newDbName = ""
                                    showDbDialog = false
                                    runSql("CREATE DATABASE ${MariaDbConfig.quoteMariaIdent(trimmed)} CHARACTER SET utf8mb4;")
                                }
                            },
                            enabled = newDbName.isNotBlank()
                        ) {
                            Icon(Icons.Rounded.Add, contentDescription = "Create MariaDB database")
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showDbDialog = false }) { Text("Close") }
            }
        )
    }

    if (showTablesDialog) {
        val dbName = manager.activeDbFor(activeSession)
        TableShortcutsDialog(
            dbName = dbName,
            tables = shortcutTables,
            onView = { table ->
                showTablesDialog = false
                runSql("SELECT * FROM ${MariaDbConfig.quoteMariaIdent(table)} LIMIT 100;")
            },
            onDescribe = { table ->
                showTablesDialog = false
                runSql("DESCRIBE ${MariaDbConfig.quoteMariaIdent(table)};")
            },
            onCount = { table ->
                showTablesDialog = false
                runSql("SELECT COUNT(*) AS row_count FROM ${MariaDbConfig.quoteMariaIdent(table)};")
            },
            onExportCsv = { table ->
                showTablesDialog = false
                exportTableCsvNow(table)
            },
            onDismiss = { showTablesDialog = false }
        )
    }

    if (showSnippetsDialog) {
        SqlSnippetsDialog(
            onPick = { template ->
                input = if (input.isBlank()) template else "$input\n$template"
                showSnippetsDialog = false
            },
            onDismiss = { showSnippetsDialog = false }
        )
    }

    pendingTableImage?.let { (table, title) ->
        ExportTableImageDialog(
            tableColumns = table.columns.size,
            tableRows = table.rows.size,
            onPickFormat = { format ->
                pendingTableImage = null
                val session = activeSession
                busy = true
                scope.launch {
                    val (msg, ok) = withContext(Dispatchers.IO) {
                        runCatching {
                            val out = SqlTableImageExporter.export(storage, table, title, format, customTreeUri)
                            "Saved table image: ${out.fileName} (${FileFormatUtils.formatBytes(out.sizeBytes)}) in ${storage.locationLabel(customTreeUri, null)}" to true
                        }.getOrElse { "Image export failed: ${it.message}" to false }
                    }
                    pushEntry(session, "IMAGE · ${format.ext.uppercase()}", "SAVE TABLE AS ${format.ext.uppercase()}", msg, ok)
                    busy = false
                }
            },
            onDismiss = { pendingTableImage = null }
        )
    }
}

@Composable
private fun MissingMariaDbCard(
    missing: List<String>,
    expectedDir: String,
    onSwitchToSqlite: () -> Unit,
    onRecheck: () -> Unit
) {
    Surface(
        shape = AyoShape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f), AyoShape)
            .verticalScroll(rememberScrollState())
            .testTag("mariadb_missing_card")
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.primaryContainer
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Info,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(8.dp).size(20.dp)
                    )
                }
                Column {
                    Text(
                        "Add MariaDB Engine Files",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        "Offline arm64-v8a build required",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Text(
                "MariaDB already runs 100% offline inside Ayo over a private Unix socket (zero internet, no Termux). Unlike SQLite, Android does not include MariaDB in the OS, so the arm64-v8a engine must be packed inside the APK.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    "Note: Downloaded .deb packages (such as Termux MariaDB) cannot be imported directly because Android 10+ blocks executing binaries from app storage and .deb files depend on Termux paths.",
                    modifier = Modifier.padding(10.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer
                )
            }

            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        "Missing in $expectedDir",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    for (file in missing) {
                        Text(
                            "• $file",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    Text(
                        "• ${MariaDbConfig.LIB_DUMP} (optional, for .sql export)",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                StepChecklistItem("1. Run GitHub Actions → Build MariaDB Android once")
                StepChecklistItem("2. It publishes the offline bundle to this repo")
                StepChecklistItem("3. Run Build APK — MariaDB is bundled automatically")
                StepChecklistItem("4. Install the new APK and tap Start (fully offline)")
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AyoButton(
                    onClick = onSwitchToSqlite,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("switch_to_sqlite_button")
                ) {
                    Text("Open SQLite .db")
                }
                AyoOutlinedButton(
                    onClick = onRecheck,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("mariadb_recheck_card_button")
                ) {
                    Text("Recheck")
                }
            }
        }
    }
}

@Composable
private fun StepChecklistItem(text: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            imageVector = Icons.Rounded.CheckCircle,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
            modifier = Modifier.size(15.dp)
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun ExportMariaDbDialog(
    dbName: String,
    tables: List<String>,
    onExportSql: () -> Unit,
    onExportCsv: (String) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Export MariaDB '$dbName'") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "Exports include routines, triggers, and events and never overwrite existing files.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                AyoButton(
                    onClick = onExportSql,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("mariadb_export_sql_button")
                ) {
                    Text("Export .sql dump (mariadb-dump)")
                }
                if (tables.isNotEmpty()) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    Text("Export a table as CSV", style = MaterialTheme.typography.labelLarge)
                    for (t in tables) {
                        AyoTextButton(
                            onClick = { onExportCsv(t) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("mariadb_export_csv_$t")
                        ) {
                            Text("$t.csv")
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
