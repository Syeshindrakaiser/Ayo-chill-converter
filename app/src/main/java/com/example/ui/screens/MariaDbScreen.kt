package com.example.ui.screens

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CloseFullscreen
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.converter.FileFormatUtils
import com.example.converter.OutputStorage
import com.example.database.LocalDbInfo
import com.example.database.LocalSqlEngine
import com.example.database.SqlCanvasEntry
import com.example.database.SqlOutputBlock
import com.example.database.SqlOutputParser
import com.example.database.SqlScriptHelper
import com.example.database.SqlTableImageExporter
import com.example.ui.components.AutoRefreshOnResume
import com.example.ui.components.AyoButton
import com.example.ui.components.AyoOutlinedButton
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class DbEngineMode(val label: String) {
    MARIADB("MariaDB"),
    SQLITE("SQLite .db")
}

private fun queryDisplayName(context: Context, uri: Uri): String {
    val queried = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) c.getString(idx) else null
                } else null
            }
    }.getOrNull()
    return queried?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "import"
}

private fun formatNowTime(): String =
    SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

/**
 * Full-height dual-mode Database workspace:
 *  - Ultra-compact 1-row top bar with nav toggle & [MariaDB | SQLite .db] switch
 *  - Upper pinch-zoomable visual output canvas (no black screen or ASCII dashes)
 *  - Draggable split bar
 *  - Lower line-numbered SQL code pad with quick inserts and Run button
 */
@Composable
fun MariaDbScreen(
    customTreeUri: String? = null,
    isChromeVisible: Boolean = false,
    onToggleChrome: () -> Unit = {}
) {
    var mode by rememberSaveable { mutableStateOf(DbEngineMode.MARIADB) }
    var pendingSqliteImport by remember { mutableStateOf<Pair<Uri, String>?>(null) }

    Column(modifier = Modifier.fillMaxSize()) {
        // Ultra-compact single top strip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            IconButton(
                onClick = onToggleChrome,
                modifier = Modifier.testTag("db_toggle_chrome_button")
            ) {
                Icon(
                    imageVector = if (isChromeVisible) Icons.Rounded.CloseFullscreen else Icons.Rounded.Menu,
                    contentDescription = if (isChromeVisible) "Hide navigation bars" else "Show navigation bars"
                )
            }
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                DbEngineMode.entries.forEach { entry ->
                    val selected = mode == entry
                    Surface(
                        onClick = { mode = entry },
                        shape = RoundedCornerShape(8.dp),
                        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag(if (entry == DbEngineMode.MARIADB) "engine_mode_mariadb" else "engine_mode_sqlite")
                    ) {
                        Text(
                            text = entry.label,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            Text(
                text = "Offline",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(end = 6.dp)
            )
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (mode) {
                DbEngineMode.MARIADB -> MariaDbRealPanel(
                    customTreeUri = customTreeUri,
                    onSwitchToSqliteWithFile = { uri, name ->
                        pendingSqliteImport = uri to name
                        mode = DbEngineMode.SQLITE
                    },
                    onSwitchToSqlite = { mode = DbEngineMode.SQLITE }
                )
                DbEngineMode.SQLITE -> SqliteLocalPanel(
                    customTreeUri = customTreeUri,
                    pendingImport = pendingSqliteImport,
                    onPendingImportConsumed = { pendingSqliteImport = null }
                )
            }
        }
    }
}

@Composable
internal fun SqlSplitHandle(
    onDragFractionDelta: (Float) -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(20.dp)
            .pointerInput(Unit) {
                detectVerticalDragGestures { change, dragAmount ->
                    change.consume()
                    onDragFractionDelta(dragAmount)
                }
            }
            .testTag("sql_split_drag_handle"),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .width(44.dp)
                .height(4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(MaterialTheme.colorScheme.outlineVariant)
        )
    }
}

@Composable
private fun SqliteLocalPanel(
    customTreeUri: String?,
    pendingImport: Pair<Uri, String>?,
    onPendingImportConsumed: () -> Unit
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val engine = remember { LocalSqlEngine(context) }
    val storage = remember { OutputStorage(context) }
    val density = LocalDensity.current

    var activeDb by remember { mutableStateOf(engine.resolveActiveDb(LocalSqlEngine.DEFAULT_DB)) }
    var databases by remember { mutableStateOf(engine.listDatabases()) }
    var entries by remember { mutableStateOf(listOf<SqlCanvasEntry>()) }
    var nextId by remember { mutableLongStateOf(1L) }
    var input by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var commandHistory by remember { mutableStateOf(listOf<String>()) }
    var historyCursor by remember { mutableIntStateOf(-1) }
    var outputFraction by rememberSaveable { mutableFloatStateOf(0.56f) }

    var showDbDialog by remember { mutableStateOf(false) }
    var newDbName by remember { mutableStateOf("") }
    var showExportDialog by remember { mutableStateOf(false) }
    var exportTables by remember { mutableStateOf(listOf<String>()) }
    var showTablesDialog by remember { mutableStateOf(false) }
    var shortcutTables by remember { mutableStateOf(listOf<String>()) }
    var showSnippetsDialog by remember { mutableStateOf(false) }
    var pendingTableImage by remember { mutableStateOf<Pair<SqlOutputBlock.Table, String>?>(null) }
    var fullScreenOutput by remember { mutableStateOf(false) }
    var fullScreenEditor by remember { mutableStateOf(false) }

    fun refreshDatabases() {
        databases = engine.listDatabases()
        activeDb = engine.resolveActiveDb(activeDb)
    }

    AutoRefreshOnResume {
        if (!busy) {
            scope.launch {
                val updated = withContext(Dispatchers.IO) { engine.listDatabases() }
                val resolved = withContext(Dispatchers.IO) { engine.resolveActiveDb(activeDb) }
                databases = updated
                activeDb = resolved
            }
        }
    }

    fun pushEntry(badge: String, query: String, rawOutput: String, ok: Boolean) {
        val entry = SqlCanvasEntry(
            id = nextId++,
            badge = badge,
            query = query,
            blocks = SqlOutputParser.parse(rawOutput, ok),
            ok = ok,
            timeLabel = formatNowTime()
        )
        entries = (entries + entry).takeLast(50)
    }

    fun handleImport(uri: Uri, fileName: String) {
        if (busy) return
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                engine.importFile(context.contentResolver, uri, fileName, activeDb)
            }
            activeDb = result.activeDb
            databases = withContext(Dispatchers.IO) { engine.listDatabases() }
            pushEntry("IMPORT · $activeDb", "IMPORT '$fileName'", result.output, result.ok)
            busy = false
        }
    }

    LaunchedEffect(pendingImport) {
        if (pendingImport != null) {
            val (uri, name) = pendingImport
            onPendingImportConsumed()
            handleImport(uri, name)
        }
    }

    fun runSql(sql: String) {
        val trimmed = sql.trim()
        if (busy || trimmed.isEmpty()) return
        busy = true
        commandHistory = (listOf(trimmed) + commandHistory.filterNot { it == trimmed }).take(30)
        historyCursor = -1
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                engine.execute(activeDb, trimmed)
            }
            activeDb = result.activeDb
            databases = withContext(Dispatchers.IO) { engine.listDatabases() }
            pushEntry(activeDb, trimmed, result.output, result.ok)
            busy = false
        }
    }

    val importPicker = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if (uri == null || busy) return@rememberLauncherForActivityResult
        handleImport(uri, queryDisplayName(context, uri))
    }

    fun openExportDialog() {
        if (busy) return
        scope.launch {
            exportTables = withContext(Dispatchers.IO) { engine.listTables(activeDb) }
            showExportDialog = true
        }
    }

    fun openTablesDialog() {
        if (busy) return
        scope.launch {
            shortcutTables = withContext(Dispatchers.IO) { engine.listTables(activeDb) }
            showTablesDialog = true
        }
    }

    fun exportTableCsvNow(tableName: String) {
        if (busy) return
        busy = true
        scope.launch {
            val (msg, ok) = withContext(Dispatchers.IO) {
                runCatching {
                    val out = engine.exportTableCsv(storage, activeDb, tableName, customTreeUri)
                    "Saved CSV: ${out.fileName} (${FileFormatUtils.formatBytes(out.sizeBytes)}) in ${storage.locationLabel(customTreeUri, null)}" to true
                }.getOrElse { "Export failed: ${it.message}" to false }
            }
            pushEntry("EXPORT · $activeDb", "EXPORT '$tableName' AS .csv", msg, ok)
            busy = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 10.dp, vertical = 2.dp)
    ) {
        // One slim action strip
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
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("sql_import_button"),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text("Import DB", fontSize = 12.sp)
            }
            Surface(
                onClick = {
                    refreshDatabases()
                    showDbDialog = true
                },
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("db_selector_button")
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Storage,
                        contentDescription = "Active database",
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        text = activeDb,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                }
            }
            AyoTextButton(
                onClick = { runSql("SHOW DATABASES;") },
                enabled = !busy,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                modifier = Modifier.testTag("sql_databases_button")
            ) { Text("DBs", fontSize = 12.sp) }
            AyoTextButton(
                onClick = { openTablesDialog() },
                enabled = !busy,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                modifier = Modifier.testTag("sql_tables_button")
            ) { Text("Tables", fontSize = 12.sp) }
            AyoTextButton(
                onClick = { openExportDialog() },
                enabled = !busy,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                modifier = Modifier.testTag("sql_export_button")
            ) { Text("Export", fontSize = 12.sp) }
            AyoTextButton(
                onClick = { runSql("HELP;") },
                enabled = !busy,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                modifier = Modifier.testTag("sql_help_button")
            ) { Text("Help", fontSize = 12.sp) }
            AyoTextButton(
                onClick = { entries = emptyList() },
                enabled = !busy,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                modifier = Modifier.testTag("sql_clear_button")
            ) { Text("Clear", fontSize = 12.sp) }
        }

        if (busy) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp))
        }

        // Resizable split: Zoomable Table Output (top) | Line-Numbered SQL Pad (bottom)
        BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth()) {
            val totalPx = with(density) { maxHeight.toPx().coerceAtLeast(1f) }
            Column(modifier = Modifier.fillMaxSize()) {
                SqlCanvasFeed(
                    entries = entries,
                    emptyTitle = "SQLite Output",
                    emptySubtitle = "Pinch or tap Fit to see whole tables.",
                    quickQueries = listOf(
                        "SHOW DATABASES;",
                        "SHOW TABLES;",
                        "SELECT sqlite_version() AS version;"
                    ),
                    onRunQuery = { runSql(it) },
                    onSaveTableImage = { table, title -> pendingTableImage = table to title },
                    onToggleFullScreen = { fullScreenOutput = true },
                    modifier = Modifier
                        .weight(outputFraction)
                        .fillMaxWidth()
                        .testTag("sql_canvas_feed")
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
                        hasHistory = commandHistory.isNotEmpty(),
                        onHistoryPrev = {
                            val next = (historyCursor + 1).coerceAtMost(commandHistory.lastIndex)
                            historyCursor = next
                            input = commandHistory[next]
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
                        placeholder = "-- Write SQL on lines below\nSELECT * FROM ...;",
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
            entries = entries,
            emptyTitle = "SQLite Output",
            emptySubtitle = "Pinch or tap Fit to see whole tables.",
            quickQueries = listOf(
                "SHOW DATABASES;",
                "SHOW TABLES;",
                "SELECT sqlite_version() AS version;"
            ),
            onRunQuery = { runSql(it) },
            onSaveTableImage = { table, title -> pendingTableImage = table to title },
            onDismiss = { fullScreenOutput = false }
        )
    }

    if (fullScreenEditor) {
        SqlFullScreenEditorDialog(
            title = "Edit text · $activeDb",
            value = input,
            onValueChange = { input = it },
            placeholder = "-- Write SQL on lines below\nSELECT * FROM ...;",
            canRun = !busy && input.isNotBlank(),
            hasHistory = commandHistory.isNotEmpty(),
            onHistoryPrev = {
                val next = (historyCursor + 1).coerceAtMost(commandHistory.lastIndex)
                historyCursor = next
                input = commandHistory[next]
            },
            onOpenSnippets = { showSnippetsDialog = true },
            onRun = { runSql(input) },
            onDismiss = { fullScreenEditor = false }
        )
    }

    if (showDbDialog) {
        DatabaseSwitcherDialog(
            databases = databases,
            activeDb = activeDb,
            newDbName = newDbName,
            onNewDbNameChange = { newDbName = it },
            onSelectDb = { name ->
                showDbDialog = false
                runSql("USE $name;")
            },
            onCreateDb = {
                val trimmed = newDbName.trim()
                if (trimmed.isNotEmpty()) {
                    newDbName = ""
                    showDbDialog = false
                    runSql("CREATE DATABASE $trimmed;")
                }
            },
            onDismiss = { showDbDialog = false }
        )
    }

    if (showExportDialog) {
        ExportSqlDialog(
            activeDb = activeDb,
            tables = exportTables,
            onExportSql = {
                showExportDialog = false
                busy = true
                scope.launch {
                    val (msg, ok) = withContext(Dispatchers.IO) {
                        runCatching {
                            val out = engine.exportSqlDump(storage, activeDb, customTreeUri)
                            "Saved SQL dump: ${out.fileName} (${FileFormatUtils.formatBytes(out.sizeBytes)}) in ${storage.locationLabel(customTreeUri, null)}" to true
                        }.getOrElse { "Export failed: ${it.message}" to false }
                    }
                    pushEntry("EXPORT · $activeDb", "EXPORT '$activeDb' AS .sql", msg, ok)
                    busy = false
                }
            },
            onExportDb = {
                showExportDialog = false
                busy = true
                scope.launch {
                    val (msg, ok) = withContext(Dispatchers.IO) {
                        runCatching {
                            val out = engine.exportDbFile(storage, activeDb, customTreeUri)
                            "Saved DB copy: ${out.fileName} (${FileFormatUtils.formatBytes(out.sizeBytes)}) in ${storage.locationLabel(customTreeUri, null)}" to true
                        }.getOrElse { "Export failed: ${it.message}" to false }
                    }
                    pushEntry("EXPORT · $activeDb", "EXPORT '$activeDb' AS .db", msg, ok)
                    busy = false
                }
            },
            onExportCsv = { tableName ->
                showExportDialog = false
                exportTableCsvNow(tableName)
            },
            onDismiss = { showExportDialog = false }
        )
    }

    if (showTablesDialog) {
        TableShortcutsDialog(
            dbName = activeDb,
            tables = shortcutTables,
            onView = { table ->
                showTablesDialog = false
                runSql("SELECT * FROM ${SqlScriptHelper.quoteIdent(table)} LIMIT 100;")
            },
            onDescribe = { table ->
                showTablesDialog = false
                runSql("DESCRIBE ${SqlScriptHelper.quoteIdent(table)};")
            },
            onCount = { table ->
                showTablesDialog = false
                runSql("SELECT COUNT(*) AS row_count FROM ${SqlScriptHelper.quoteIdent(table)};")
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
                busy = true
                scope.launch {
                    val (msg, ok) = withContext(Dispatchers.IO) {
                        runCatching {
                            val out = SqlTableImageExporter.export(storage, table, title, format, customTreeUri)
                            "Saved table image: ${out.fileName} (${FileFormatUtils.formatBytes(out.sizeBytes)}) in ${storage.locationLabel(customTreeUri, null)}" to true
                        }.getOrElse { "Image export failed: ${it.message}" to false }
                    }
                    pushEntry("IMAGE · ${format.ext.uppercase()}", "SAVE TABLE AS ${format.ext.uppercase()}", msg, ok)
                    busy = false
                }
            },
            onDismiss = { pendingTableImage = null }
        )
    }
}

@Composable
private fun DatabaseSwitcherDialog(
    databases: List<LocalDbInfo>,
    activeDb: String,
    newDbName: String,
    onNewDbNameChange: (String) -> Unit,
    onSelectDb: (String) -> Unit,
    onCreateDb: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Local SQLite databases") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 220.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    for (info in databases) {
                        val isActive = info.name == activeDb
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
                                .clickable { onSelectDb(info.name) }
                                .testTag("db_item_${info.name}")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = if (isActive) "${info.name} (active)" else info.name,
                                    fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal,
                                    style = MaterialTheme.typography.bodyMedium
                                )
                                Text(
                                    text = FileFormatUtils.formatBytes(info.sizeBytes),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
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
                        onValueChange = onNewDbNameChange,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("new_db_name_input"),
                        placeholder = { Text("New database name") },
                        singleLine = true,
                        shape = AyoShape
                    )
                    IconButton(
                        onClick = onCreateDb,
                        enabled = newDbName.isNotBlank(),
                        modifier = Modifier.testTag("create_db_button")
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = "Create database")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}

@Composable
private fun ExportSqlDialog(
    activeDb: String,
    tables: List<String>,
    onExportSql: () -> Unit,
    onExportDb: () -> Unit,
    onExportCsv: (String) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Export '$activeDb'") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "Files are saved safely without overwriting existing files.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                AyoButton(
                    onClick = onExportSql,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("export_sql_dump_button")
                ) {
                    Text("Export .sql dump")
                }
                AyoOutlinedButton(
                    onClick = onExportDb,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("export_db_copy_button")
                ) {
                    Text("Export .db file copy")
                }
                if (tables.isNotEmpty()) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    Text(
                        "Export a table as CSV",
                        style = MaterialTheme.typography.labelLarge
                    )
                    for (t in tables) {
                        AyoTextButton(
                            onClick = { onExportCsv(t) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("export_csv_$t")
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
