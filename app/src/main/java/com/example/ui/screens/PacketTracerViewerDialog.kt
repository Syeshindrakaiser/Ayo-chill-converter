package com.example.ui.screens

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.SaveAs
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.converter.OutputFileRef
import com.example.packettracer.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class PtViewerTab(val title: String) {
    TOPOLOGY("Topology"),
    INSTRUCTIONS("Instructions"),
    CHECK("Check"),
    XML("XML")
}

@Composable
fun PacketTracerViewerDialog(
    doc: PtDocument,
    onDismiss: () -> Unit,
    onOpenExportedFile: (Uri, String) -> Unit,
    onShareExportedFile: (Uri, String, String) -> Unit
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()

    val cli = remember(doc) { PtCli.forDoc(doc) }
    var writeMode by remember(doc) { mutableStateOf(cli.writeMode) }
    var cliRev by remember(doc) { mutableIntStateOf(0) }
    val liveDoc = remember(doc, cliRev) { PacketTracerParser.applyCliToDocument(doc, cli) }
    val hasEdits = remember(cliRev) { cli.hasEdits() }

    val availableTabs = remember(doc) {
        buildList {
            add(PtViewerTab.TOPOLOGY)
            if (doc.isActivity || doc.instructionPages.isNotEmpty()) {
                add(PtViewerTab.INSTRUCTIONS)
            }
            add(PtViewerTab.CHECK)
            add(PtViewerTab.XML)
        }
    }

    var activeTab by remember(doc) { mutableStateOf(PtViewerTab.TOPOLOGY) }
    var selectedDeviceName by remember(doc) { mutableStateOf<String?>(null) }
    val selectedDevice = selectedDeviceName?.let { n -> liveDoc.devices.firstOrNull { it.name == n } }

    var sourceIdx by remember(doc) {
        mutableIntStateOf(
            doc.devices.indexOfFirst {
                it.category in setOf(PtDeviceCategory.PC, PtDeviceCategory.LAPTOP, PtDeviceCategory.SERVER)
            }.takeIf { it >= 0 } ?: 0
        )
    }
    var destIdx by remember(doc) {
        mutableIntStateOf(
            doc.devices.indexOfLast {
                it.index != sourceIdx && !it.interfaces.all { iface -> iface.ipAddress.isNullOrBlank() }
            }.takeIf { it >= 0 } ?: if (doc.devices.size > 1) 1 else 0
        )
    }
    var connectivityResult by remember(doc) { mutableStateOf<ConnectivityResult?>(null) }
    var pingRunToken by remember(doc) { mutableIntStateOf(0) }
    var isPingPlaying by remember(doc) { mutableStateOf(false) }
    var pingSpeed by remember(doc) { mutableFloatStateOf(1f) }
    var showQuickPingBar by remember(doc) { mutableStateOf(false) }
    var bestEffort by remember(doc) { mutableStateOf(false) }
    var showDiagnoseDialog by remember(doc) { mutableStateOf(false) }
    var saveNotice by remember(doc) { mutableStateOf<String?>(null) }
    var saveBusy by remember(doc) { mutableStateOf(false) }

    val activeNet = remember(cli, cliRev) { cli.net }
    val diagnoseIssueCount by produceState(
        initialValue = PingEngine.getCachedDiagnose(activeNet, bestEffort)?.first?.size ?: 0,
        activeNet,
        bestEffort
    ) {
        PingEngine.getCachedDiagnose(activeNet, bestEffort)?.let { cached ->
            value = cached.first.size
            return@produceState
        }
        val cancelled = AtomicBoolean(false)
        val handle = coroutineContext.job.invokeOnCompletion { cancelled.set(true) }
        try {
            val count = withContext(Dispatchers.Default) {
                try {
                    PingEngine.diagnoseWithCount(
                        net = activeNet,
                        bestEffort = bestEffort,
                        shouldCancel = { cancelled.get() }
                    ).first.size
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    1
                }
            }
            if (!cancelled.get()) {
                value = count
            }
        } finally {
            handle.dispose()
        }
    }
    var pingEstimateJob by remember(doc) { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    DisposableEffect(doc) {
        onDispose {
            pingEstimateJob?.cancel()
            PingEngine.clearCaches()
            ConnectivityEstimator.clearCache()
        }
    }

    fun setWriteModeEnabled(enabled: Boolean) {
        writeMode = enabled
        cli.writeMode = enabled
    }

    fun estimateAsync(
        from: Int = sourceIdx,
        to: Int = destIdx,
        forceBestEffort: Boolean = bestEffort,
        animateOnTopology: Boolean = false
    ) {
        pingEstimateJob?.cancel()
        pingEstimateJob = scope.launch {
            val est = withContext(Dispatchers.Default) {
                ConnectivityEstimator.estimate(liveDoc, from, to, bestEffort = forceBestEffort)
            }
            connectivityResult = est
            if (animateOnTopology) {
                pingRunToken++
                isPingPlaying = true
                activeTab = PtViewerTab.TOPOLOGY
            }
        }
    }

    fun notifyCliChanged() {
        cliRev++
        if (connectivityResult != null) {
            estimateAsync(sourceIdx, destIdx, bestEffort, animateOnTopology = false)
        }
    }

    fun launchPingAnimation(from: Int = sourceIdx, to: Int = destIdx, forceBestEffort: Boolean = bestEffort) {
        sourceIdx = from
        destIdx = to
        estimateAsync(from, to, forceBestEffort, animateOnTopology = true)
    }

    var exportBusy by remember { mutableStateOf(false) }
    var exportedRef by remember { mutableStateOf<OutputFileRef?>(null) }
    var exportError by remember { mutableStateOf<String?>(null) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        MaterialTheme(colorScheme = lightColorScheme()) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = Color(0xFFF1F5F9)
            ) {
                BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val isWide = maxWidth > maxHeight
                val compactLandscape = isWide && maxHeight < 520.dp
                Column(modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                    // Top Bar (collapses into one slim row on landscape phones to maximize map area)
                    Surface(color = Color.White, shadowElevation = 3.dp) {
                        if (compactLandscape) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 8.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = Color(0xFF2563EB)
                                ) {
                                    Text(
                                        text = if (doc.isActivity) "PKA" else "PKT",
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                                        color = Color.White,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                Text(
                                    text = doc.fileName,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 12.5.sp,
                                    color = Color(0xFF14202B),
                                    modifier = Modifier.widthIn(max = 170.dp)
                                )
                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .horizontalScroll(rememberScrollState()),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    availableTabs.forEach { tab ->
                                        val selected = activeTab == tab
                                        Surface(
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .clickable { activeTab = tab }
                                                .testTag("pt_tab_${tab.name.lowercase()}"),
                                            shape = RoundedCornerShape(8.dp),
                                            color = if (selected) Color(0xFFDBEAFE) else Color(0xFFF1F5F9)
                                        ) {
                                            Text(
                                                text = tab.title,
                                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                                maxLines = 1,
                                                softWrap = false,
                                                fontSize = 11.5.sp,
                                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                                color = if (selected) Color(0xFF1D4ED8) else Color(0xFF334155)
                                            )
                                        }
                                    }
                                }
                                if (hasEdits) {
                                    IconButton(
                                        onClick = {
                                            cli.reset()
                                            saveNotice = null
                                            notifyCliChanged()
                                        },
                                        modifier = Modifier.testTag("pt_viewer_reset_edits")
                                    ) {
                                        Icon(Icons.Rounded.RestartAlt, contentDescription = "Reset edits", modifier = Modifier.size(18.dp))
                                    }
                                }
                                if (writeMode && hasEdits && doc.sourcePath != null) {
                                    IconButton(
                                        enabled = !saveBusy,
                                        onClick = {
                                            saveBusy = true
                                            saveNotice = null
                                            val beforeNet = cli.original
                                            val afterNet = cli.net
                                            scope.launch {
                                                val msg = withContext(Dispatchers.IO) {
                                                    PkaSave.save(context, doc, beforeNet, afterNet, bestEffort)
                                                }
                                                saveNotice = msg
                                                saveBusy = false
                                            }
                                        },
                                        modifier = Modifier.testTag("pt_viewer_save_copy")
                                    ) {
                                        Icon(Icons.Rounded.SaveAs, contentDescription = "Save copy", modifier = Modifier.size(18.dp))
                                    }
                                }
                                Icon(
                                    imageVector = if (writeMode) Icons.Rounded.Edit else Icons.Rounded.Lock,
                                    contentDescription = if (writeMode) "Read / Write mode" else "Read-Only mode",
                                    modifier = Modifier.size(14.dp),
                                    tint = if (writeMode) Color(0xFF1D4ED8) else Color(0xFF0E8A5F)
                                )
                                Switch(
                                    checked = writeMode,
                                    onCheckedChange = { setWriteModeEnabled(it) },
                                    modifier = Modifier.testTag("pt_read_write_switch")
                                )
                                IconButton(
                                    onClick = {
                                        if (exportBusy) return@IconButton
                                        exportBusy = true
                                        exportError = null
                                        scope.launch {
                                            val res = withContext(Dispatchers.IO) {
                                                runCatching { PacketTracerExport.exportToSettingsFolder(context, liveDoc) }
                                            }
                                            exportBusy = false
                                            res.onSuccess { exportedRef = it }
                                                .onFailure { exportError = it.message ?: "Export failed." }
                                        }
                                    },
                                    enabled = !exportBusy,
                                    modifier = Modifier.testTag("pt_export_txt_button")
                                ) {
                                    Icon(Icons.Rounded.Download, contentDescription = "Export", modifier = Modifier.size(18.dp))
                                }
                                IconButton(
                                    onClick = onDismiss,
                                    modifier = Modifier.testTag("pt_viewer_close")
                                ) {
                                    Icon(Icons.Rounded.Close, contentDescription = "Close Packet Tracer Viewer", modifier = Modifier.size(19.dp))
                                }
                            }
                        } else {
                        Column {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = Color(0xFF2563EB)
                                ) {
                                    Text(
                                        text = if (doc.isActivity) "PKA" else "PKT",
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        color = Color.White,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                Column(
                                    modifier = Modifier.weight(1f).padding(horizontal = 10.dp)
                                ) {
                                    Text(
                                        text = doc.fileName,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 15.sp,
                                        color = Color(0xFF14202B)
                                    )
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Icon(
                                            imageVector = if (writeMode) Icons.Rounded.Edit else Icons.Rounded.Lock,
                                            contentDescription = null,
                                            modifier = Modifier.size(12.dp),
                                            tint = if (writeMode) Color(0xFF1D4ED8) else Color(0xFF0E8A5F)
                                        )
                                        Text(
                                            text = buildString {
                                                append(if (writeMode) "Read / Write" else "Read-only")
                                                if (hasEdits) append(" · Edited")
                                                append(" · Offline · ${liveDoc.devices.size} devices")
                                            },
                                            fontSize = 11.sp,
                                            color = if (writeMode) Color(0xFF1D4ED8) else Color(0xFF5A6B7B),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                FilledTonalButton(
                                    onClick = {
                                        if (exportBusy) return@FilledTonalButton
                                        exportBusy = true
                                        exportError = null
                                        scope.launch {
                                            val res = withContext(Dispatchers.IO) {
                                                runCatching { PacketTracerExport.exportToSettingsFolder(context, liveDoc) }
                                            }
                                            exportBusy = false
                                            res.onSuccess { exportedRef = it }
                                                .onFailure { exportError = it.message ?: "Export failed." }
                                        }
                                    },
                                    enabled = !exportBusy,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                    modifier = Modifier.heightIn(min = 48.dp).testTag("pt_export_txt_button")
                                ) {
                                    Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(if (exportBusy) "Saving" else "Export", fontSize = 12.sp, maxLines = 1)
                                }
                                IconButton(
                                    onClick = onDismiss,
                                    modifier = Modifier.testTag("pt_viewer_close")
                                ) {
                                    Icon(Icons.Rounded.Close, contentDescription = "Close Packet Tracer Viewer")
                                }
                            }

                            PtHeaderRows(
                                wide = isWide,
                                first = {
                            // Compact Read-Only / Read & Write mode bar (gives maximum vertical space to the map)
                            Surface(
                                color = if (writeMode) Color(0xFFEFF6FF) else Color(0xFFF8FAFC),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = if (writeMode) Icons.Rounded.Edit else Icons.Rounded.Lock,
                                        contentDescription = null,
                                        tint = if (writeMode) Color(0xFF1D4ED8) else Color(0xFF0E8A5F),
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Text(
                                        text = if (writeMode) {
                                            "Read / Write · Tap device → CLI"
                                        } else {
                                            "Read-Only Mode"
                                        },
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (writeMode) Color(0xFF1E3A8A) else Color(0xFF334155),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (hasEdits) {
                                        TextButton(
                                            onClick = {
                                                cli.reset()
                                                saveNotice = null
                                                notifyCliChanged()
                                            },
                                            modifier = Modifier.heightIn(min = 48.dp).testTag("pt_viewer_reset_edits"),
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                        ) {
                                            Icon(Icons.Rounded.RestartAlt, contentDescription = null, modifier = Modifier.size(15.dp))
                                            Spacer(Modifier.width(3.dp))
                                            Text("Reset", fontSize = 11.5.sp)
                                        }
                                    }
                                    if (writeMode && hasEdits && doc.sourcePath != null) {
                                        FilledTonalButton(
                                            enabled = !saveBusy,
                                            onClick = {
                                                saveBusy = true
                                                saveNotice = null
                                                val beforeNet = cli.original
                                                val afterNet = cli.net
                                                scope.launch {
                                                    val msg = withContext(Dispatchers.IO) {
                                                        PkaSave.save(context, doc, beforeNet, afterNet, bestEffort)
                                                    }
                                                    saveNotice = msg
                                                    saveBusy = false
                                                }
                                            },
                                            modifier = Modifier.heightIn(min = 48.dp).testTag("pt_viewer_save_copy"),
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                        ) {
                                            Icon(Icons.Rounded.SaveAs, contentDescription = null, modifier = Modifier.size(15.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text(if (saveBusy) "Saving" else "Save Copy", fontSize = 11.5.sp, maxLines = 1)
                                        }
                                    }
                                    Switch(
                                        checked = writeMode,
                                        onCheckedChange = { setWriteModeEnabled(it) },
                                        modifier = Modifier.testTag("pt_read_write_switch")
                                    )
                                }
                            }
                                },
                                second = {
                            // Tab Strip (scrollable so "Instructions" is never clipped on narrow phones)
                            PrimaryScrollableTabRow(
                                selectedTabIndex = availableTabs.indexOf(activeTab).coerceAtLeast(0),
                                containerColor = Color.White,
                                edgePadding = 6.dp
                            ) {
                                availableTabs.forEach { tab ->
                                    Tab(
                                        selected = activeTab == tab,
                                        onClick = { activeTab = tab },
                                        text = {
                                            Text(
                                                tab.title,
                                                maxLines = 1,
                                                softWrap = false,
                                                fontSize = 13.sp,
                                                fontWeight = if (activeTab == tab) FontWeight.SemiBold else FontWeight.Medium
                                            )
                                        },
                                        modifier = Modifier.testTag("pt_tab_${tab.name.lowercase()}")
                                    )
                                }
                            }
                                }
                            )
                        }
                        }
                    }

                    saveNotice?.let { noticeMsg ->
                        val isErr = noticeMsg.startsWith("Save failed", ignoreCase = true)
                        Surface(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
                            shape = RoundedCornerShape(10.dp),
                            color = if (isErr) Color(0xFFFCE6E6) else Color(0xFFDFF5EC)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    noticeMsg,
                                    modifier = Modifier.weight(1f),
                                    fontSize = 12.sp,
                                    color = if (isErr) Color(0xFFC43B3B) else Color(0xFF0E8A5F)
                                )
                                TextButton(onClick = { saveNotice = null }) { Text("OK") }
                            }
                        }
                    }

                    // Export status banner
                    exportedRef?.let { ref ->
                        Surface(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                            shape = RoundedCornerShape(12.dp),
                            color = Color(0xFFDFF5EC)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    "Saved ${ref.fileName}",
                                    modifier = Modifier.weight(1f),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = Color(0xFF0E8A5F)
                                )
                                TextButton(onClick = { onOpenExportedFile(ref.uri, ref.mimeType) }) {
                                    Text("Open")
                                }
                                TextButton(onClick = { onShareExportedFile(ref.uri, ref.mimeType, ref.fileName) }) {
                                    Text("Share")
                                }
                                IconButton(onClick = { exportedRef = null }) {
                                    Icon(Icons.Rounded.Close, contentDescription = "Dismiss export notice", modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }

                    exportError?.let { err ->
                        Surface(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                            shape = RoundedCornerShape(12.dp),
                            color = Color(0xFFFCE6E6)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(err, modifier = Modifier.weight(1f), fontSize = 12.sp, color = Color(0xFFC43B3B))
                                TextButton(onClick = { exportError = null }) { Text("OK") }
                            }
                        }
                    }

                    // Active Tab Content
                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        when (activeTab) {
                            PtViewerTab.TOPOLOGY -> PacketTracerTopologyCanvas(
                                doc = liveDoc,
                                connectivityResult = connectivityResult,
                                pingSourceIndex = sourceIdx,
                                pingDestIndex = destIdx,
                                showQuickPingBar = showQuickPingBar,
                                pingRunToken = pingRunToken,
                                isPingPlaying = isPingPlaying,
                                pingSpeed = pingSpeed,
                                onToggleQuickPingBar = { showQuickPingBar = !showQuickPingBar },
                                onSelectPingSource = { sourceIdx = it },
                                onSelectPingDest = { destIdx = it },
                                onSwapPingEndpoints = {
                                    val tmp = sourceIdx
                                    sourceIdx = destIdx
                                    destIdx = tmp
                                },
                                onSendAnimatedPing = { launchPingAnimation(sourceIdx, destIdx) },
                                onTogglePingPlay = { isPingPlaying = !isPingPlaying },
                                onReplayPing = {
                                    pingRunToken++
                                    isPingPlaying = true
                                },
                                onCyclePingSpeed = {
                                    pingSpeed = when (pingSpeed) {
                                        0.5f -> 1f
                                        1f -> 2f
                                        else -> 0.5f
                                    }
                                },
                                onPingFinished = { isPingPlaying = false },
                                onDeviceTap = { selectedDeviceName = it.name },
                                onClearConnectivityOverlay = {
                                    connectivityResult = null
                                    isPingPlaying = false
                                    showQuickPingBar = false
                                },
                                onOpenCheckTab = { activeTab = PtViewerTab.CHECK },
                                bestEffort = bestEffort,
                                onToggleBestEffort = { enabled ->
                                    bestEffort = enabled
                                    if (connectivityResult != null) {
                                        estimateAsync(sourceIdx, destIdx, enabled, animateOnTopology = false)
                                    }
                                },
                                onRetryBestEffort = {
                                    bestEffort = true
                                    launchPingAnimation(sourceIdx, destIdx, forceBestEffort = true)
                                },
                                onOpenDiagnose = { showDiagnoseDialog = true },
                                diagnoseIssueCount = diagnoseIssueCount
                            )
                            PtViewerTab.INSTRUCTIONS -> PacketTracerInstructionsPane(
                                doc = liveDoc,
                                onShowTopology = { activeTab = PtViewerTab.TOPOLOGY }
                            )
                            PtViewerTab.CHECK -> PacketTracerConnectivityPane(
                                doc = liveDoc,
                                sourceIndex = sourceIdx,
                                destIndex = destIdx,
                                result = connectivityResult,
                                onSelectSource = { sourceIdx = it },
                                onSelectDest = { destIdx = it },
                                onSwap = {
                                    val tmp = sourceIdx
                                    sourceIdx = destIdx
                                    destIdx = tmp
                                    estimateAsync(sourceIdx, destIdx, bestEffort, animateOnTopology = false)
                                },
                                onRunCheck = {
                                    estimateAsync(sourceIdx, destIdx, bestEffort, animateOnTopology = false)
                                },
                                onViewOnTopology = {
                                    launchPingAnimation(sourceIdx, destIdx, forceBestEffort = bestEffort)
                                },
                                bestEffort = bestEffort,
                                onToggleBestEffort = { enabled ->
                                    bestEffort = enabled
                                    if (connectivityResult != null) {
                                        estimateAsync(sourceIdx, destIdx, enabled, animateOnTopology = false)
                                    }
                                },
                                onOpenDiagnose = { showDiagnoseDialog = true },
                                diagnoseIssueCount = diagnoseIssueCount,
                                onRetryBestEffort = {
                                    bestEffort = true
                                    estimateAsync(sourceIdx, destIdx, forceBestEffort = true, animateOnTopology = false)
                                }
                            )
                            PtViewerTab.XML -> PacketTracerXmlPane(
                                doc = doc,
                                onOpenExportedFile = onOpenExportedFile,
                                onShareExportedFile = onShareExportedFile
                            )
                        }
                    }
                }

                selectedDevice?.let { dev ->
                    PacketTracerDeviceSheet(
                        doc = liveDoc,
                        device = dev,
                        cli = cli,
                        writeMode = writeMode,
                        onToggleWriteMode = { setWriteModeEnabled(it) },
                        onCliChanged = { notifyCliChanged() },
                        onDismiss = { selectedDeviceName = null },
                        onStartConnectivityFromHere = { picked ->
                            selectedDeviceName = null
                            sourceIdx = picked.index
                            connectivityResult = null
                            activeTab = PtViewerTab.CHECK
                        }
                    )
                }

                if (showDiagnoseDialog) {
                    PacketTracerDiagnoseDialog(
                        doc = liveDoc,
                        bestEffort = bestEffort,
                        pingSourceIndex = sourceIdx,
                        pingDestIndex = destIdx,
                        sharedCli = cli,
                        externalWriteMode = writeMode,
                        onToggleWriteMode = { setWriteModeEnabled(it) },
                        onNetworkEdited = { notifyCliChanged() },
                        onToggleBestEffort = { enabled ->
                            bestEffort = enabled
                            if (connectivityResult != null) {
                                estimateAsync(sourceIdx, destIdx, enabled, animateOnTopology = false)
                            }
                        },
                        onOpenDevice = { devName ->
                            liveDoc.devices.firstOrNull { it.name == devName }?.let {
                                activeTab = PtViewerTab.TOPOLOGY
                                selectedDeviceName = it.name
                            }
                        },
                        onOpenSavedFile = onOpenExportedFile,
                        onShareSavedFile = onShareExportedFile,
                        onDismiss = { showDiagnoseDialog = false }
                    )
                }
                }
            }
        }
    }
}

/**
 * XML tab with a compact-by-default, collapsible, and drag-resizable metadata header
 * so long stripped-section lists never crowd out the XML viewer.
 */
@Composable
private fun PtHeaderRows(
    wide: Boolean,
    first: @Composable () -> Unit,
    second: @Composable () -> Unit
) {
    if (wide) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { first() }
            Box(Modifier.weight(1f)) { second() }
        }
    } else {
        Column {
            first()
            second()
        }
    }
}

@Composable
private fun PacketTracerXmlPane(
    doc: PtDocument,
    onOpenExportedFile: (Uri, String) -> Unit,
    onShareExportedFile: (Uri, String, String) -> Unit
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val totalChars = maxOf(doc.sanitizedXmlTotalChars, doc.sanitizedXml.length)
    val totalKb = (totalChars / 1024).coerceAtLeast(1)
    val isPreview = totalChars > doc.sanitizedXml.length
    val needsFullDialog = totalChars > PacketTracerExport.XML_CLIPBOARD_SAFE_CHARS
    val strippedCount = doc.strippedSections.size

    var showFullXmlDialog by remember(doc) { mutableStateOf(false) }
    var xmlStatus by remember(doc) { mutableStateOf<String?>(null) }
    var savingXml by remember(doc) { mutableStateOf(false) }

    val previewSuffix = if (isPreview) " (preview · tap Save XML or Copy All)" else ""
    val compactSummary = buildString {
        append("${doc.pipelineUsed} · ${doc.rawXmlCharCount / 1024}→${totalChars / 1024} KB$previewSuffix")
        if (strippedCount > 0) append(" · $strippedCount stripped")
    }
    val fullDetails = buildString {
        append("Pipeline: ${doc.pipelineUsed} · ")
        append("Raw XML: ${doc.rawXmlCharCount / 1024} KB · ")
        append("Sanitized: ${totalChars / 1024} KB")
        if (isPreview) {
            append(" (showing 200 KB preview · full $totalKb KB available via Save XML or Copy All)")
        }
        if (strippedCount > 0) {
            append("\nStripped ($strippedCount): ${doc.strippedSections.joinToString(", ")}")
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.White)
    ) {
        val minHeaderDp = 58f
        val defaultExpandedDp = 180f
        val maxHeaderDp = (maxHeight.value * 0.55f).coerceAtLeast(minHeaderDp + 40f)
        var headerHeightDp by remember(doc) { mutableFloatStateOf(minHeaderDp) }
        val isExpanded = headerHeightDp > minHeaderDp + 16f

        Column(modifier = Modifier.fillMaxSize()) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 8.dp, end = 8.dp, top = 4.dp)
                    .height(headerHeightDp.coerceIn(minHeaderDp, maxHeaderDp).dp)
                    .testTag("pt_xml_meta_card"),
                shape = RoundedCornerShape(10.dp),
                color = Color(0xFFF8FAFC)
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    if (!isExpanded) {
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .clickable { headerHeightDp = defaultExpandedDp.coerceAtMost(maxHeaderDp) }
                                .padding(start = 10.dp, end = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = compactSummary,
                                modifier = Modifier.weight(1f),
                                fontSize = 11.sp,
                                color = Color(0xFF475569),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            IconButton(
                                onClick = { headerHeightDp = defaultExpandedDp.coerceAtMost(maxHeaderDp) },
                                modifier = Modifier.testTag("pt_xml_meta_toggle")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ExpandMore,
                                    contentDescription = "Expand XML summary",
                                    tint = Color(0xFF475569),
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    } else {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { headerHeightDp = minHeaderDp }
                                .padding(start = 10.dp, end = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "XML Info & Stripped Sections",
                                modifier = Modifier.weight(1f),
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFF0F172A),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            IconButton(
                                onClick = { headerHeightDp = minHeaderDp },
                                modifier = Modifier.testTag("pt_xml_meta_toggle")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ExpandLess,
                                    contentDescription = "Collapse XML summary",
                                    tint = Color(0xFF475569),
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                        Text(
                            text = fullDetails,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState())
                                .padding(start = 10.dp, end = 10.dp, bottom = 4.dp),
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            color = Color(0xFF475569)
                        )
                    }

                    // Slim drag grip on the bottom edge of the summary card
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(10.dp)
                            .pointerInput(maxHeaderDp, density) {
                                detectVerticalDragGestures { _, dragAmount ->
                                    val deltaDp = dragAmount / density.density
                                    headerHeightDp = (headerHeightDp + deltaDp).coerceIn(minHeaderDp, maxHeaderDp)
                                }
                            }
                            .semantics { contentDescription = "Drag to resize XML info header" }
                            .testTag("pt_xml_meta_resize_handle"),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .width(38.dp)
                                .height(3.dp)
                                .background(Color(0xFFCBD5E1), RoundedCornerShape(2.dp))
                        )
                    }
                }
            }

            Spacer(Modifier.height(2.dp))

            TextPad(
                text = doc.sanitizedXml,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                copyLabel = if (needsFullDialog) "Copy All ($totalKb KB)" else "Copy",
                onCopyOverride = {
                    if (!needsFullDialog) {
                        val ok = PacketTracerExport.copyPlainTextToClipboard(
                            context = context,
                            label = doc.fileName,
                            text = doc.sanitizedXml
                        )
                        if (ok) {
                            xmlStatus = "Copied all XML ($totalKb KB)"
                        } else {
                            showFullXmlDialog = true
                        }
                    } else {
                        showFullXmlDialog = true
                    }
                },
                extraActionLabel = if (savingXml) "Saving..." else if (needsFullDialog) "Save XML" else null,
                onExtraAction = if (needsFullDialog) {
                    { showFullXmlDialog = true }
                } else {
                    null
                },
                statusMessage = xmlStatus
            )
        }
    }

    if (showFullXmlDialog) {
        FullXmlCopyDialog(
            doc = doc,
            totalChars = totalChars,
            onDismiss = { showFullXmlDialog = false },
            onOpenExportedFile = onOpenExportedFile,
            onShareExportedFile = onShareExportedFile,
            onSavedStatus = { msg -> xmlStatus = msg },
            onBusyChanged = { busy -> savingXml = busy }
        )
    }
}

@Composable
private fun FullXmlCopyDialog(
    doc: PtDocument,
    totalChars: Int,
    onDismiss: () -> Unit,
    onOpenExportedFile: (Uri, String) -> Unit,
    onShareExportedFile: (Uri, String, String) -> Unit,
    onSavedStatus: (String) -> Unit,
    onBusyChanged: (Boolean) -> Unit
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val chunkSize = PacketTracerExport.XML_CLIPBOARD_SAFE_CHARS
    val totalKb = (totalChars / 1024).coerceAtLeast(1)
    val totalParts = remember(totalChars) { PacketTracerExport.xmlChunkCount(totalChars, chunkSize) }

    var busy by remember { mutableStateOf(false) }
    var savedRef by remember(doc) { mutableStateOf<OutputFileRef?>(null) }
    var feedback by remember(doc) { mutableStateOf<String?>(null) }
    var isError by remember(doc) { mutableStateOf(false) }
    var nextPart by remember(doc) { mutableIntStateOf(0) }
    val copiedParts = remember(doc) { mutableStateListOf<Int>() }

    fun setBusyState(value: Boolean) {
        busy = value
        onBusyChanged(value)
    }

    fun copyPart(index: Int) {
        if (busy) return
        val clamped = index.coerceIn(0, totalParts - 1)
        setBusyState(true)
        isError = false
        feedback = "Reading part ${clamped + 1} of $totalParts..."
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { PacketTracerExport.readXmlChunk(context, doc, clamped, chunkSize) }
            }
            setBusyState(false)
            result.onSuccess { chunk ->
                val ok = PacketTracerExport.copyPlainTextToClipboard(
                    context = context,
                    label = "${doc.fileName} (part ${clamped + 1}/$totalParts)",
                    text = chunk
                )
                if (ok) {
                    if (clamped !in copiedParts) copiedParts.add(clamped)
                    val partKb = (chunk.length / 1024).coerceAtLeast(1)
                    isError = false
                    feedback = "Copied part ${clamped + 1} of $totalParts ($partKb KB)."
                    onSavedStatus("Copied part ${clamped + 1}/$totalParts ($partKb KB)")
                    if (clamped + 1 < totalParts) nextPart = clamped + 1
                } else {
                    isError = true
                    feedback = "Clipboard rejected this part. Use Save Full .xml File or Share Full .xml instead."
                }
            }.onFailure { err ->
                isError = true
                feedback = err.message ?: "Failed to read XML part."
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Full XML ($totalKb KB)", fontSize = 18.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Android's clipboard only allows ~250 KB per paste, so a $totalKb KB XML file can't fit in one copy. Save or share the entire file in one tap, or copy every part in order.",
                    fontSize = 12.5.sp,
                    color = Color(0xFF475569),
                    lineHeight = 18.sp
                )

                Button(
                    enabled = !busy,
                    onClick = {
                        setBusyState(true)
                        isError = false
                        feedback = "Saving full $totalKb KB XML..."
                        scope.launch {
                            val res = withContext(Dispatchers.IO) {
                                runCatching { PacketTracerExport.exportXmlToSettingsFolder(context, doc) }
                            }
                            setBusyState(false)
                            res.onSuccess { ref ->
                                savedRef = ref
                                isError = false
                                feedback = "Saved full XML: ${ref.fileName}"
                                onSavedStatus("Saved full XML: ${ref.fileName}")
                            }.onFailure { err ->
                                isError = true
                                feedback = err.message ?: "Could not save full XML file."
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("pt_xml_save_full_button")
                ) {
                    Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Save Full .xml File ($totalKb KB)")
                }

                savedRef?.let { ref ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        color = Color(0xFFDFF5EC)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(Icons.Rounded.Check, contentDescription = null, tint = Color(0xFF0E8A5F), modifier = Modifier.size(16.dp))
                            Text(
                                text = ref.fileName,
                                modifier = Modifier.weight(1f),
                                fontSize = 11.5.sp,
                                color = Color(0xFF0E8A5F),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            TextButton(onClick = { onShareExportedFile(ref.uri, ref.mimeType, ref.fileName) }) {
                                Text("Share", fontSize = 12.sp)
                            }
                            TextButton(onClick = { onOpenExportedFile(ref.uri, ref.mimeType) }) {
                                Text("Open", fontSize = 12.sp)
                            }
                        }
                    }
                }

                OutlinedButton(
                    enabled = !busy,
                    onClick = {
                        setBusyState(true)
                        isError = false
                        feedback = "Preparing full XML to share..."
                        scope.launch {
                            val res = withContext(Dispatchers.IO) {
                                runCatching { PacketTracerExport.prepareShareableXmlFile(context, doc) }
                            }
                            setBusyState(false)
                            res.onSuccess { (uri, name) ->
                                feedback = null
                                onShareExportedFile(uri, "application/xml", name)
                            }.onFailure { err ->
                                isError = true
                                feedback = err.message ?: "Could not share full XML."
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("pt_xml_share_full_button")
                ) {
                    Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Share Full .xml File")
                }

                HorizontalDivider(color = Color(0xFFE2E8F0))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Copy All in Parts (~${chunkSize / 1024} KB each)",
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFF0F172A)
                    )
                    Text(
                        text = "${copiedParts.size}/$totalParts",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF2563EB)
                    )
                }

                LinearProgressIndicator(
                    progress = { (copiedParts.size.toFloat() / totalParts.toFloat()).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth()
                )

                FilledTonalButton(
                    enabled = !busy,
                    onClick = { copyPart(nextPart) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("pt_xml_copy_next_part_button")
                ) {
                    Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (copiedParts.size >= totalParts) "All $totalParts Parts Copied (Tap to Copy Part ${nextPart + 1})"
                        else "Copy Part ${nextPart + 1} of $totalParts"
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    for (idx in 0 until totalParts) {
                        val isCopied = idx in copiedParts
                        val isCurrent = idx == nextPart
                        FilterChip(
                            selected = isCurrent || isCopied,
                            onClick = {
                                nextPart = idx
                                copyPart(idx)
                            },
                            label = {
                                Text(
                                    if (isCopied) "✓ ${idx + 1}" else "${idx + 1}",
                                    fontSize = 12.sp
                                )
                            },
                            enabled = !busy,
                            modifier = Modifier.testTag("pt_xml_part_${idx + 1}")
                        )
                    }
                }

                if (busy) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }

                feedback?.let { msg ->
                    Text(
                        text = msg,
                        fontSize = 12.sp,
                        color = if (isError) Color(0xFFC43B3B) else Color(0xFF0E8A5F),
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("pt_xml_full_dialog_done")) {
                Text("Done")
            }
        }
    )
}

@Composable
fun PacketTracerErrorDialog(
    failure: PacketTracerDecodeResult.Failure,
    onDismiss: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Cannot Decode Packet Tracer File") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(failure.message, fontSize = 14.sp)
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = Color(0xFFF8FAFC)
                ) {
                    Text(
                        text = failure.copyableReport(),
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                        fontSize = 11.sp,
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                        color = Color(0xFF334155)
                    )
                }
                if (copied) {
                    Text("Diagnostics copied to clipboard.", fontSize = 12.sp, color = Color(0xFF0E8A5F))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                clipboard.setText(AnnotatedString(failure.copyableReport()))
                copied = true
            }) {
                Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Copy Diagnostics")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Close")
            }
        }
    )
}
