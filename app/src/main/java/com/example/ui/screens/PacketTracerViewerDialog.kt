package com.example.ui.screens

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.SaveAs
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
import kotlinx.coroutines.Dispatchers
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

    val diagnoseIssueCount by produceState(initialValue = 0, liveDoc, bestEffort) {
        value = withContext(Dispatchers.Default) {
            try {
                PingEngine.diagnose(PingEngine.toNet(liveDoc), bestEffort = bestEffort).size
            } catch (_: Throwable) {
                1
            }
        }
    }
    var pingEstimateJob by remember(doc) { mutableStateOf<kotlinx.coroutines.Job?>(null) }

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
                Box(modifier = Modifier.fillMaxSize()) {
                Column(modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                    // Top Bar
                    Surface(color = Color.White, shadowElevation = 3.dp) {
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

                            // Read-Only / Read & Write mode bar
                            Surface(
                                color = if (writeMode) Color(0xFFEFF6FF) else Color(0xFFF8FAFC),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = if (writeMode) Icons.Rounded.Edit else Icons.Rounded.Lock,
                                        contentDescription = null,
                                        tint = if (writeMode) Color(0xFF1D4ED8) else Color(0xFF0E8A5F),
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = if (writeMode) "Read / Write Mode" else "Read-Only Mode",
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = Color(0xFF0F172A),
                                            maxLines = 1
                                        )
                                        Text(
                                            text = if (writeMode) {
                                                "Tap any device -> CLI tab to configure. Original file stays untouched."
                                            } else {
                                                "Config edits locked. Toggle ON to run configure commands."
                                            },
                                            fontSize = 10.5.sp,
                                            color = Color(0xFF475569),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    if (hasEdits) {
                                        TextButton(
                                            onClick = {
                                                cli.reset()
                                                saveNotice = null
                                                notifyCliChanged()
                                            },
                                            modifier = Modifier.heightIn(min = 48.dp).testTag("pt_viewer_reset_edits"),
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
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
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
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
                            PtViewerTab.XML -> PacketTracerXmlPane(doc = doc)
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
private fun PacketTracerXmlPane(doc: PtDocument) {
    val density = LocalDensity.current
    val previewSuffix = if (doc.sanitizedXmlTotalChars > doc.sanitizedXml.length) " (preview)" else ""
    val strippedCount = doc.strippedSections.size
    val compactSummary = buildString {
        append("${doc.pipelineUsed} · ${doc.rawXmlCharCount / 1024}→${doc.sanitizedXmlTotalChars / 1024} KB$previewSuffix")
        if (strippedCount > 0) append(" · $strippedCount stripped")
    }
    val fullDetails = buildString {
        append("Pipeline: ${doc.pipelineUsed} · ")
        append("Raw XML: ${doc.rawXmlCharCount / 1024} KB · ")
        append("Sanitized: ${doc.sanitizedXmlTotalChars / 1024} KB")
        if (doc.sanitizedXmlTotalChars > doc.sanitizedXml.length) {
            append(" (showing preview)")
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
                    .fillMaxWidth()
            )
        }
    }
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
