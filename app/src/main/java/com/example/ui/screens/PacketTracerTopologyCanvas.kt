package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.BorderStroke
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FitScreen
import androidx.compose.material.icons.rounded.HealthAndSafety
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.packettracer.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.hypot

@Composable
fun PacketTracerTopologyCanvas(
    doc: PtDocument,
    connectivityResult: ConnectivityResult?,
    pingSourceIndex: Int,
    pingDestIndex: Int,
    showQuickPingBar: Boolean,
    pingRunToken: Int,
    isPingPlaying: Boolean,
    pingSpeed: Float,
    onToggleQuickPingBar: () -> Unit,
    onSelectPingSource: (Int) -> Unit,
    onSelectPingDest: (Int) -> Unit,
    onSwapPingEndpoints: () -> Unit,
    onSendAnimatedPing: () -> Unit,
    onTogglePingPlay: () -> Unit,
    onReplayPing: () -> Unit,
    onCyclePingSpeed: () -> Unit,
    onPingFinished: () -> Unit,
    onDeviceTap: (PtDevice) -> Unit,
    onClearConnectivityOverlay: () -> Unit,
    onOpenCheckTab: () -> Unit = {},
    bestEffort: Boolean = false,
    onToggleBestEffort: (Boolean) -> Unit = {},
    onRetryBestEffort: (() -> Unit)? = null,
    onOpenDiagnose: () -> Unit = {},
    diagnoseIssueCount: Int = 0,
    modifier: Modifier = Modifier
) {
    var showPorts by remember(doc) { mutableStateOf(doc.devices.size <= 14) }
    var showNotes by remember(doc) { mutableStateOf(true) }
    var showModels by remember(doc) { mutableStateOf(false) }
    var showGrid by remember(doc) { mutableStateOf(true) }
    var showLegend by remember(doc) { mutableStateOf(false) }

    // Interactive Ping / Multi Ping tap-selection state
    var pingToolMode by remember(doc) { mutableStateOf(PingToolMode.INSPECT) }
    var singlePingSender by remember(doc) { mutableStateOf<Int?>(null) }
    var multiSenders by remember(doc) { mutableStateOf<List<Int>>(emptyList()) }
    var multiReceivers by remember(doc) { mutableStateOf<List<Int>>(emptyList()) }
    var multiTapTarget by remember(doc) { mutableStateOf(MultiTapTarget.SENDER) }
    var multiRunStyle by remember(doc) { mutableStateOf(MultiPingRunStyle.CHAIN) }
    var multiPairs by remember(doc) { mutableStateOf<List<MultiPingPair>>(emptyList()) }
    var multiRunToken by remember(doc) { mutableIntStateOf(0) }
    var isMultiPlaying by remember(doc) { mutableStateOf(false) }
    var multiSpeed by remember(doc) { mutableFloatStateOf(1f) }

    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    var lastFitIsLandscape by remember(doc) { mutableStateOf<Boolean?>(null) }
    var scale by remember(doc) { mutableStateOf(1f) }
    var offset by remember(doc) { mutableStateOf(Offset.Zero) }
    var didInitialFit by remember(doc) { mutableStateOf(false) }
    var diagnosticDialogResult by remember(doc) { mutableStateOf<ConnectivityResult?>(null) }
    val scope = rememberCoroutineScope()

    // Auto-exit Multi Ping overlay if a single ping is launched externally (e.g. Check tab)
    LaunchedEffect(pingRunToken, connectivityResult) {
        if (connectivityResult != null && multiPairs.isNotEmpty()) {
            multiPairs = emptyList()
            isMultiPlaying = false
        }
    }

    var showPowerRacks by remember(doc) { mutableStateOf(false) }
    val totalRackCount = remember(doc) { countUnlinkedPowerRacks(doc) }
    val visibleDevices = remember(doc, showPowerRacks) { computeVisibleDevices(doc, includePowerRacks = showPowerRacks) }
    val hiddenRackCount = if (showPowerRacks) 0 else totalRackCount
    val bounds = remember(doc, visibleDevices) { computeBounds(doc, visibleDevices) }
    val pingFrame = rememberPingSimulationFrame(
        doc = doc,
        result = if (multiPairs.isEmpty()) connectivityResult else null,
        isPlaying = isPingPlaying && multiPairs.isEmpty(),
        speedMultiplier = pingSpeed,
        runToken = pingRunToken,
        onFinished = onPingFinished
    )
    val multiFrame = rememberMultiPingFrame(
        doc = doc,
        pairs = multiPairs,
        runStyle = multiRunStyle,
        isPlaying = isMultiPlaying,
        speedMultiplier = multiSpeed,
        runToken = multiRunToken,
        onFinished = { isMultiPlaying = false }
    )

    val latestToolMode by rememberUpdatedState(pingToolMode)
    val latestSingleSender by rememberUpdatedState(singlePingSender)
    val latestMultiTarget by rememberUpdatedState(multiTapTarget)
    val latestMultiSenders by rememberUpdatedState(multiSenders)
    val latestMultiReceivers by rememberUpdatedState(multiReceivers)

    fun fitToScreen(size: IntSize) {
        if (size.width <= 0 || size.height <= 0) return
        val contentW = (bounds.maxX - bounds.minX).coerceAtLeast(240f)
        val contentH = (bounds.maxY - bounds.minY).coerceAtLeast(200f)
        val padX = 128f
        val padY = when {
            multiPairs.isNotEmpty() -> 240f
            connectivityResult != null -> 216f
            else -> 136f
        }
        val fitScale = minOf(
            (size.width - padX).coerceAtLeast(100f) / contentW,
            (size.height - padY).coerceAtLeast(100f) / contentH
        ).coerceIn(0.24f, 3.0f)
        val centerX = (bounds.minX + bounds.maxX) / 2f
        val centerY = (bounds.minY + bounds.maxY) / 2f
        val verticalShift = when {
            multiPairs.isNotEmpty() -> -44f
            connectivityResult != null -> -36f
            else -> 12f
        }
        scale = fitScale
        offset = Offset(
            size.width / 2f - centerX * fitScale,
            size.height / 2f - centerY * fitScale + verticalShift
        )
        lastFitIsLandscape = size.width > size.height
    }

    LaunchedEffect(canvasSize, doc) {
        if (canvasSize.width > 0 && canvasSize.height > 0) {
            val isLand = canvasSize.width > canvasSize.height
            if (!didInitialFit || (lastFitIsLandscape != null && lastFitIsLandscape != isLand)) {
                fitToScreen(canvasSize)
                didInitialFit = true
            }
        }
    }

    val textMeasurer = rememberTextMeasurer()

    Column(modifier = modifier.fillMaxSize().background(Color(0xFFF6F8FB))) {
        // Toggle chip strip with Ping quick action
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 1-tap Sender, 2-tap Receiver Ping mode chip
            val singleActive = pingToolMode == PingToolMode.SINGLE_PING
            Surface(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable {
                        if (singleActive) {
                            pingToolMode = PingToolMode.INSPECT
                            singlePingSender = null
                        } else {
                            pingToolMode = PingToolMode.SINGLE_PING
                            singlePingSender = null
                            multiPairs = emptyList()
                            isMultiPlaying = false
                        }
                    }
                    .testTag("pt_topology_single_ping_chip"),
                shape = RoundedCornerShape(10.dp),
                color = if (singleActive) Color(0xFF0E8A5F) else Color(0xFFDFF5EC)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        Icons.Rounded.NetworkCheck,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = if (singleActive) Color.White else Color(0xFF0E8A5F)
                    )
                    Text(
                        "Ping",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (singleActive) Color.White else Color(0xFF0E8A5F),
                        maxLines = 1
                    )
                }
            }

            // Multi Ping mode chip (multi sender / multi receiver, Chain or All at Once)
            val multiActive = pingToolMode == PingToolMode.MULTI_PING || multiPairs.isNotEmpty()
            Surface(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable {
                        if (pingToolMode == PingToolMode.MULTI_PING) {
                            pingToolMode = PingToolMode.INSPECT
                        } else {
                            pingToolMode = PingToolMode.MULTI_PING
                            singlePingSender = null
                            multiTapTarget = if (multiSenders.isEmpty()) MultiTapTarget.SENDER else MultiTapTarget.RECEIVER
                            if (connectivityResult != null) {
                                onClearConnectivityOverlay()
                            }
                        }
                    }
                    .testTag("pt_topology_multi_ping_chip"),
                shape = RoundedCornerShape(10.dp),
                color = if (multiActive) Color(0xFF4F46E5) else Color(0xFFEEF2FF)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        Icons.Rounded.Hub,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = if (multiActive) Color.White else Color(0xFF4F46E5)
                    )
                    Text(
                        "Multi Ping",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (multiActive) Color.White else Color(0xFF4F46E5),
                        maxLines = 1
                    )
                }
            }

            // Diagnose chip (runs pingEngine v2 diagnose(net))
            Surface(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onOpenDiagnose)
                    .testTag("pt_topology_diagnose_chip"),
                shape = RoundedCornerShape(10.dp),
                color = if (diagnoseIssueCount > 0) Color(0xFFFEF3C7) else Color(0xFFEFF6FF),
                border = BorderStroke(1.dp, if (diagnoseIssueCount > 0) Color(0xFFF59E0B) else Color(0xFFBFDBFE))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        Icons.Rounded.HealthAndSafety,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = if (diagnoseIssueCount > 0) Color(0xFF92400E) else Color(0xFF1D4ED8)
                    )
                    Text(
                        if (diagnoseIssueCount > 0) "Diagnose ($diagnoseIssueCount)" else "Diagnose",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (diagnoseIssueCount > 0) Color(0xFF92400E) else Color(0xFF1D4ED8),
                        maxLines = 1
                    )
                }
            }

            if (bestEffort) {
                Surface(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onToggleBestEffort(false) }
                        .testTag("pt_topology_best_effort_chip"),
                    shape = RoundedCornerShape(10.dp),
                    color = Color(0xFFB45309)
                ) {
                    Text(
                        "Best-Effort ×",
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        maxLines = 1
                    )
                }
            }

            TopologyToggleChip("Ports", showPorts) { showPorts = !showPorts }
            TopologyToggleChip("Notes", showNotes) { showNotes = !showNotes }
            TopologyToggleChip("Models", showModels) { showModels = !showModels }
            TopologyToggleChip("Grid", showGrid) { showGrid = !showGrid }
            TopologyToggleChip("Legend", showLegend) { showLegend = !showLegend }
            if (connectivityResult != null || multiPairs.isNotEmpty()) {
                FilterChip(
                    selected = true,
                    onClick = {
                        multiPairs = emptyList()
                        isMultiPlaying = false
                        singlePingSender = null
                        onClearConnectivityOverlay()
                    },
                    label = { Text("Clear ×", fontSize = 12.sp) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = if (multiPairs.isNotEmpty()) {
                            Color(0xFF4F46E5)
                        } else when (connectivityResult?.verdict) {
                            ConnectivityVerdict.LIKELY_REACHABLE -> Color(0xFF0E8A5F)
                            ConnectivityVerdict.LIKELY_UNREACHABLE -> Color(0xFFC43B3B)
                            else -> Color(0xFFB56C10)
                        },
                        selectedLabelColor = Color.White
                    )
                )
            }
        }

        // Prompt banner when tap-to-ping (single) is armed
        AnimatedVisibility(visible = pingToolMode == PingToolMode.SINGLE_PING) {
            val senderName = singlePingSender?.let { doc.devices.getOrNull(it)?.name }
            Surface(
                color = Color(0xFFDFF5EC),
                border = BorderStroke(1.dp, Color(0xFF86EFAC))
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (senderName == null) {
                            "Tap Sender device on the map"
                        } else {
                            "Sender: $senderName — now tap Receiver"
                        },
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFF065F46),
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = {
                            pingToolMode = PingToolMode.INSPECT
                            singlePingSender = null
                        },
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Text("Cancel", fontSize = 12.sp, color = Color(0xFF065F46))
                    }
                }
            }
        }

        // Control bar when Multi Ping mode is armed
        AnimatedVisibility(visible = pingToolMode == PingToolMode.MULTI_PING) {
            MultiPingControlBar(
                senderCount = multiSenders.size,
                receiverCount = multiReceivers.size,
                tapTarget = multiTapTarget,
                runStyle = multiRunStyle,
                onSelectTapTarget = { multiTapTarget = it },
                onSelectRunStyle = { multiRunStyle = it },
                onClearSelection = {
                    multiSenders = emptyList()
                    multiReceivers = emptyList()
                    multiPairs = emptyList()
                    isMultiPlaying = false
                    multiTapTarget = MultiTapTarget.SENDER
                },
                onRunPing = {
                    val senders = multiSenders.toList()
                    val receivers = multiReceivers.toList()
                    scope.launch {
                        val built = withContext(Dispatchers.Default) {
                            buildMultiPingPairs(doc, senders, receivers, bestEffort = bestEffort)
                        }
                        if (built.isNotEmpty()) {
                            onClearConnectivityOverlay()
                            multiPairs = built
                            multiRunToken++
                            isMultiPlaying = true
                        }
                    }
                },
                onExitMode = {
                    pingToolMode = PingToolMode.INSPECT
                }
            )
        }

        AnimatedVisibility(visible = showQuickPingBar) {
            QuickPingBar(
                devices = doc.devices,
                sourceIndex = pingSourceIndex,
                destIndex = pingDestIndex,
                onSelectSource = onSelectPingSource,
                onSelectDest = onSelectPingDest,
                onSwap = onSwapPingEndpoints,
                onSendPing = onSendAnimatedPing,
                onDismiss = onToggleQuickPingBar
            )
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clipToBounds()
                .onSizeChanged { canvasSize = it }
                .pointerInput(doc) {
                    detectTransformGestures { centroid, pan, zoom, _ ->
                        val newScale = (scale * zoom).coerceIn(0.18f, 8.0f)
                        val factor = newScale / scale
                        offset = centroid - (centroid - offset) * factor + pan
                        scale = newScale
                    }
                }
                .pointerInput(doc, bounds) {
                    detectTapGestures(
                        onTap = { tap ->
                            val worldX = (tap.x - offset.x) / scale
                            val worldY = (tap.y - offset.y) / scale
                            val hitRadius = maxOf(52f, 64f / scale)
                            val hit = visibleDevices.minByOrNull { dev ->
                                hypot(dev.x - worldX, dev.y - worldY)
                            }?.takeIf { dev ->
                                hypot(dev.x - worldX, dev.y - worldY) <= hitRadius
                            }
                            if (hit != null) {
                                when (latestToolMode) {
                                    PingToolMode.INSPECT -> onDeviceTap(hit)
                                    PingToolMode.SINGLE_PING -> {
                                        val sender = latestSingleSender
                                        if (sender == null) {
                                            singlePingSender = hit.index
                                        } else if (hit.index != sender) {
                                            multiPairs = emptyList()
                                            isMultiPlaying = false
                                            onSelectPingSource(sender)
                                            onSelectPingDest(hit.index)
                                            onSendAnimatedPing()
                                            singlePingSender = null
                                            pingToolMode = PingToolMode.INSPECT
                                        } else {
                                            singlePingSender = null
                                        }
                                    }
                                    PingToolMode.MULTI_PING -> {
                                        val idx = hit.index
                                        if (latestMultiTarget == MultiTapTarget.SENDER) {
                                            val curS = latestMultiSenders
                                            if (idx in curS) {
                                                multiSenders = curS - idx
                                            } else {
                                                val wasEmpty = curS.isEmpty()
                                                multiSenders = curS + idx
                                                multiReceivers = latestMultiReceivers - idx
                                                if (wasEmpty && latestMultiReceivers.isEmpty()) {
                                                    multiTapTarget = MultiTapTarget.RECEIVER
                                                }
                                            }
                                        } else {
                                            val curR = latestMultiReceivers
                                            if (idx in curR) {
                                                multiReceivers = curR - idx
                                            } else {
                                                multiReceivers = curR + idx
                                                multiSenders = latestMultiSenders - idx
                                            }
                                        }
                                    }
                                }
                            }
                        },
                        onDoubleTap = { tap ->
                            if (scale > 2.2f) {
                                fitToScreen(canvasSize)
                            } else {
                                val targetScale = (scale * 1.9f).coerceIn(0.45f, 6.0f)
                                val factor = targetScale / scale
                                offset = tap - (tap - offset) * factor
                                scale = targetScale
                            }
                        }
                    )
                }
                .testTag("pt_topology_canvas")
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                // 1. Subtle engineering dot grid
                if (showGrid) {
                    drawWorldGrid(scale, offset, size)
                }

                // 2. Workspace shapes (lines, rectangles, ellipses)
                for (shape in doc.shapes) {
                    drawPtShape(shape, scale, offset)
                }

                // 3. Links / Cables (draw labels after all cable strokes so lines never cross through pills)
                val multiActive = multiPairs.isNotEmpty()
                val multiLinkStatuses = mutableMapOf<Int, LinkCheckStatus>()
                if (multiActive) {
                    for (pair in multiPairs) {
                        val status = when (pair.result.verdict) {
                            ConnectivityVerdict.LIKELY_REACHABLE -> LinkCheckStatus.PATH_OK
                            ConnectivityVerdict.LIKELY_UNREACHABLE -> LinkCheckStatus.PATH_FAIL
                            ConnectivityVerdict.CANNOT_DETERMINE -> LinkCheckStatus.PATH_UNCERTAIN
                        }
                        for (linkIdx in pair.result.pathLinkIndices) {
                            val prev = multiLinkStatuses[linkIdx]
                            if (prev == null || status == LinkCheckStatus.PATH_FAIL || (prev == LinkCheckStatus.PATH_OK && status == LinkCheckStatus.PATH_UNCERTAIN)) {
                                multiLinkStatuses[linkIdx] = status
                            }
                        }
                    }
                }
                val pathLinkSet = if (multiActive) multiLinkStatuses.keys else connectivityResult?.pathLinkIndices?.toSet().orEmpty()
                val denseMap = visibleDevices.size > 18
                for (link in doc.links) {
                    val fromDev = doc.devices.getOrNull(link.fromDeviceIndex) ?: continue
                    val toDev = doc.devices.getOrNull(link.toDeviceIndex) ?: continue
                    val p1 = worldToScreen(fromDev.x, fromDev.y, scale, offset)
                    val p2 = worldToScreen(toDev.x, toDev.y, scale, offset)
                    val linkStatus = if (multiActive) multiLinkStatuses[link.index] else connectivityResult?.linkStatuses?.get(link.index)
                    val inCheckPath = link.index in pathLinkSet

                    drawPtLinkStrokeAndMarkers(
                        link = link,
                        fromDev = fromDev,
                        toDev = toDev,
                        p1 = p1,
                        p2 = p2,
                        scale = scale,
                        denseMap = denseMap,
                        linkStatus = linkStatus,
                        inCheckPath = inCheckPath
                    )
                }

                // 4. Text Notes (drawn softly behind device icons & labels so names stay readable)
                if (showNotes) {
                    for (note in doc.notes) {
                        val pos = worldToScreen(note.x, note.y, scale, offset)
                        drawPtNote(note, pos, scale, textMeasurer, denseMap = denseMap)
                    }
                }

                // 5. Device Nodes (Enhanced Cisco 3D Vector Icons + Full Unclipped Name)
                val pathDevSet = if (multiActive) {
                    multiPairs.flatMap { it.result.pathDeviceIndices }.toSet()
                } else {
                    connectivityResult?.pathDeviceIndices?.toSet().orEmpty()
                }
                val showMultiBadges = pingToolMode == PingToolMode.MULTI_PING || multiActive
                val labelOccupiedRects = mutableListOf<Rect>()
                for (dev in visibleDevices) {
                    val pos = worldToScreen(dev.x, dev.y, scale, offset)
                    val isSrc = when {
                        pingToolMode == PingToolMode.SINGLE_PING -> singlePingSender == dev.index
                        showMultiBadges -> false
                        else -> connectivityResult?.sourceDeviceIndex == dev.index
                    }
                    val isDst = !showMultiBadges && pingToolMode != PingToolMode.SINGLE_PING && connectivityResult?.destDeviceIndex == dev.index
                    val inPath = dev.index in pathDevSet
                    val isActiveHop = if (multiActive) {
                        dev.index in multiFrame.activeHopIndices
                    } else {
                        pingFrame.active && pingFrame.activeHopDeviceIdx == dev.index
                    }
                    val sPos = if (showMultiBadges) multiSenders.indexOf(dev.index) else -1
                    val rPos = if (showMultiBadges) multiReceivers.indexOf(dev.index) else -1
                    val badgeLabel = when {
                        sPos >= 0 -> "S${sPos + 1}"
                        rPos >= 0 -> "R${rPos + 1}"
                        isSrc -> "SRC"
                        isDst -> "DST"
                        else -> null
                    }
                    val badgeColor = when {
                        sPos >= 0 -> Color(0xFF2563EB)
                        rPos >= 0 -> Color(0xFF0E8A5F)
                        isSrc -> Color(0xFF2563EB)
                        isDst -> Color(0xFF0E8A5F)
                        else -> null
                    }
                    val devRects = drawPtDevice(
                        dev = dev,
                        center = pos,
                        scale = scale,
                        denseMap = denseMap,
                        showModels = showModels,
                        isPathHighlighted = inPath,
                        isSource = isSrc || sPos >= 0,
                        isDest = isDst || rPos >= 0,
                        isActiveHop = isActiveHop,
                        badgeLabel = badgeLabel,
                        badgeColor = badgeColor,
                        textMeasurer = textMeasurer
                    )
                    labelOccupiedRects.addAll(devRects)
                }

                // 6. Port labels rendered cleanly above icons/cables with collision avoidance against names & other pills
                val minPortScale = if (denseMap) 0.85f else 0.48f
                if (showPorts && scale >= minPortScale) {
                    val drawnLabelRects = labelOccupiedRects.toMutableList()
                    for (link in doc.links) {
                        val fromDev = doc.devices.getOrNull(link.fromDeviceIndex) ?: continue
                        val toDev = doc.devices.getOrNull(link.toDeviceIndex) ?: continue
                        val p1 = worldToScreen(fromDev.x, fromDev.y, scale, offset)
                        val p2 = worldToScreen(toDev.x, toDev.y, scale, offset)
                        drawPtLinkPortLabels(
                            doc = doc,
                            link = link,
                            fromDev = fromDev,
                            toDev = toDev,
                            p1 = p1,
                            p2 = p2,
                            scale = scale,
                            denseMap = denseMap,
                            textMeasurer = textMeasurer,
                            occupiedRects = drawnLabelRects
                        )
                    }
                }

                // 7. Live Cisco-style animated ICMP PDU envelope(s) & outcome burst(s)
                if (multiActive && multiFrame.active) {
                    for (env in multiFrame.envelopes) {
                        val fromDev = doc.devices.getOrNull(env.fromIdx) ?: continue
                        val toDev = doc.devices.getOrNull(env.toIdx) ?: continue
                        val a = worldToScreen(fromDev.x, fromDev.y, scale, offset)
                        val b = worldToScreen(toDev.x, toDev.y, scale, offset)
                        val t = env.progress.coerceIn(0f, 1f)
                        val eased = t * t * (3f - 2f * t)
                        val dx = b.x - a.x
                        val dy = b.y - a.y
                        val dist = hypot(dx, dy).coerceAtLeast(1f)
                        val nx = -dy / dist * env.laneOffsetPx
                        val ny = dx / dist * env.laneOffsetPx
                        val envPos = Offset(
                            a.x + dx * eased + nx,
                            a.y + dy * eased + ny - 10f * scale.coerceIn(0.8f, 1.3f)
                        )
                        drawPduEnvelope(
                            center = envPos,
                            fillColor = env.color,
                            isReply = env.isReply,
                            scale = scale,
                            textMeasurer = textMeasurer
                        )
                    }
                    for (burst in multiFrame.bursts) {
                        val bDev = doc.devices.getOrNull(burst.deviceIdx) ?: continue
                        val bPos = worldToScreen(bDev.x, bDev.y, scale, offset)
                        drawPacketOutcomeBurst(
                            center = bPos,
                            progress = burst.progress,
                            kind = burst.kind,
                            label = burst.label,
                            scale = scale,
                            textMeasurer = textMeasurer
                        )
                    }
                } else if (pingFrame.active) {
                    val fromIdx = pingFrame.currentFromIdx
                    val toIdx = pingFrame.currentToIdx
                    if (fromIdx != null && toIdx != null) {
                        val fromDev = doc.devices.getOrNull(fromIdx)
                        val toDev = doc.devices.getOrNull(toIdx)
                        if (fromDev != null && toDev != null) {
                            val a = worldToScreen(fromDev.x, fromDev.y, scale, offset)
                            val b = worldToScreen(toDev.x, toDev.y, scale, offset)
                            val t = pingFrame.segmentProgress.coerceIn(0f, 1f)
                            val eased = t * t * (3f - 2f * t)
                            val envPos = Offset(
                                a.x + (b.x - a.x) * eased,
                                a.y + (b.y - a.y) * eased - 10f * scale.coerceIn(0.8f, 1.3f)
                            )
                            val envColor = when {
                                pingFrame.isReplyLeg -> Color(0xFF0E8A5F)
                                connectivityResult?.verdict == ConnectivityVerdict.LIKELY_UNREACHABLE -> Color(0xFFDC2626)
                                connectivityResult?.verdict == ConnectivityVerdict.CANNOT_DETERMINE -> Color(0xFFD97706)
                                else -> Color(0xFF2563EB)
                            }
                            drawPduEnvelope(
                                center = envPos,
                                fillColor = envColor,
                                isReply = pingFrame.isReplyLeg,
                                scale = scale,
                                textMeasurer = textMeasurer
                            )
                        }
                    }

                    val burstIdx = pingFrame.burstDeviceIdx
                    val burstKind = pingFrame.burstKind
                    if (burstIdx != null && burstKind != null) {
                        val bDev = doc.devices.getOrNull(burstIdx)
                        if (bDev != null) {
                            val bPos = worldToScreen(bDev.x, bDev.y, scale, offset)
                            drawPacketOutcomeBurst(
                                center = bPos,
                                progress = pingFrame.burstProgress,
                                kind = burstKind,
                                label = pingFrame.burstLabel,
                                scale = scale,
                                textMeasurer = textMeasurer
                            )
                        }
                    }
                }
            }

            // Legend overlay (offset below TopEnd zoom pill so they never collide)
            if (showLegend) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(top = 64.dp, start = 12.dp, end = 12.dp)
                        .widthIn(max = 260.dp),
                    shape = RoundedCornerShape(14.dp),
                    color = Color.White.copy(alpha = 0.96f),
                    shadowElevation = 6.dp
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Text("Topology Legend", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = Color(0xFF14202B))
                        LegendRow(Color(0xFF1E293B), "Solid — Straight-Through")
                        LegendRow(Color(0xFF334155), "Dashed — Cross-Over")
                        LegendRow(Color(0xFFDC2626), "Red Zigzag — Serial Link")
                        LegendRow(Color(0xFF0284C7), "Cyan Curve — Console")
                        LegendRow(Color(0xFFEA580C), "Orange — Fiber Optic")
                        LegendRow(Color(0xFF2563EB), "Blue Envelope — ICMP Request", isDot = true)
                        LegendRow(Color(0xFF0E8A5F), "Green ✓ — Reply Received", isDot = true)
                        LegendRow(Color(0xFFDC2626), "Red ✗ — Packet Dropped/Lost", isDot = true)
                        Text(
                            "Tap any device to inspect IPs, VLANs & configs.",
                            fontSize = 11.sp,
                            color = Color(0xFF5A6B7B)
                        )
                    }
                }
            }

            // Compact top-right zoom bar (-, Fit, +) so bottom HUDs and edge devices are never covered
            Surface(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 8.dp, end = 10.dp),
                shape = RoundedCornerShape(14.dp),
                color = Color.White.copy(alpha = 0.96f),
                shadowElevation = 4.dp,
                border = BorderStroke(1.dp, Color(0xFFE2E8F0))
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = {
                            val center = Offset(canvasSize.width / 2f, canvasSize.height / 2f)
                            val newScale = (scale / 1.35f).coerceIn(0.18f, 8.0f)
                            offset = center - (center - offset) * (newScale / scale)
                            scale = newScale
                        },
                        modifier = Modifier.testTag("pt_zoom_out")
                    ) {
                        Icon(Icons.Rounded.Remove, contentDescription = "Zoom out", tint = Color(0xFF14202B))
                    }
                    Box(Modifier.width(1.dp).height(22.dp).background(Color(0xFFE2E8F0)))
                    IconButton(
                        onClick = { fitToScreen(canvasSize) },
                        modifier = Modifier.testTag("pt_zoom_fit")
                    ) {
                        Icon(Icons.Rounded.FitScreen, contentDescription = "Fit topology", tint = Color(0xFF2563EB))
                    }
                    Box(Modifier.width(1.dp).height(22.dp).background(Color(0xFFE2E8F0)))
                    IconButton(
                        onClick = {
                            val center = Offset(canvasSize.width / 2f, canvasSize.height / 2f)
                            val newScale = (scale * 1.35f).coerceIn(0.18f, 8.0f)
                            offset = center - (center - offset) * (newScale / scale)
                            scale = newScale
                        },
                        modifier = Modifier.testTag("pt_zoom_in")
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = "Zoom in", tint = Color(0xFF14202B))
                    }
                }
            }

            // Active Multi Ping HUD, Single Ping HUD, or compact bottom-left hint pill
            when {
                multiPairs.isNotEmpty() -> {
                    MultiPingHud(
                        doc = doc,
                        pairs = multiPairs,
                        runStyle = multiRunStyle,
                        frame = multiFrame,
                        speed = multiSpeed,
                        onTogglePlay = {
                            if (multiFrame.finished) {
                                multiRunToken++
                                isMultiPlaying = true
                            } else {
                                isMultiPlaying = !isMultiPlaying
                            }
                        },
                        onReplay = {
                            multiRunToken++
                            isMultiPlaying = true
                        },
                        onCycleSpeed = {
                            multiSpeed = when (multiSpeed) {
                                0.5f -> 1f
                                1f -> 1.75f
                                else -> 0.5f
                            }
                        },
                        onInspectPair = { pair ->
                            diagnosticDialogResult = pair.result
                        },
                        onClose = {
                            multiPairs = emptyList()
                            isMultiPlaying = false
                        },
                        modifier = Modifier.align(Alignment.BottomCenter)
                    )
                }
                connectivityResult != null -> {
                    PingSimulationHud(
                        doc = doc,
                        result = connectivityResult,
                        frame = pingFrame,
                        speed = pingSpeed,
                        onTogglePlay = onTogglePingPlay,
                        onReplay = onReplayPing,
                        onCycleSpeed = onCyclePingSpeed,
                        onInspectDetails = { diagnosticDialogResult = connectivityResult },
                        onRetryBestEffort = if (!bestEffort && (
                                connectivityResult.verdict == ConnectivityVerdict.CANNOT_DETERMINE ||
                                    connectivityResult.code == "NO_IP" ||
                                    connectivityResult.code == "NO_DEST_IP"
                                )
                        ) {
                            {
                                onToggleBestEffort(true)
                                onRetryBestEffort?.invoke()
                            }
                        } else null,
                        onClose = onClearConnectivityOverlay,
                        modifier = Modifier.align(Alignment.BottomCenter)
                    )
                }
                else -> {
                    Surface(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(12.dp)
                            .let { base ->
                                if (totalRackCount > 0) {
                                    base
                                        .minimumInteractiveComponentSize()
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { showPowerRacks = !showPowerRacks }
                                        .testTag("pt_toggle_power_racks")
                                } else base
                            },
                        shape = RoundedCornerShape(10.dp),
                        color = Color.White.copy(alpha = 0.92f),
                        shadowElevation = 2.dp
                    ) {
                        val rackNote = when {
                            hiddenRackCount > 0 -> " (+$hiddenRackCount rack · tap)"
                            totalRackCount > 0 -> " (racks shown · tap)"
                            else -> ""
                        }
                        Text(
                            text = "${visibleDevices.size} devices$rackNote · ${doc.links.size} links · Tap device, Ping, or Multi Ping",
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            fontSize = 11.sp,
                            color = Color(0xFF475569)
                        )
                    }
                }
            }
        }
    }

    diagnosticDialogResult?.let { diag ->
        ConnectivityDiagnosticDialog(
            doc = doc,
            result = diag,
            onOpenCheckTab = if (multiPairs.isEmpty()) onOpenCheckTab else null,
            onRetryBestEffort = if (!bestEffort) {
                {
                    onToggleBestEffort(true)
                    if (multiPairs.isNotEmpty()) {
                        val senders = multiSenders.toList()
                        val receivers = multiReceivers.toList()
                        scope.launch {
                            val rebuilt = withContext(Dispatchers.Default) {
                                buildMultiPingPairs(doc, senders, receivers, bestEffort = true)
                            }
                            if (rebuilt.isNotEmpty()) {
                                multiPairs = rebuilt
                                multiRunToken++
                                isMultiPlaying = true
                            }
                        }
                    } else {
                        onRetryBestEffort?.invoke()
                    }
                }
            } else null,
            onDismiss = { diagnosticDialogResult = null }
        )
    }
}

@Composable
private fun TopologyToggleChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(10.dp),
        color = if (selected) Color(0xFF2563EB) else Color(0xFFF1F3F5)
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            color = if (selected) Color.White else Color(0xFF334155),
            maxLines = 1
        )
    }
}

@Composable
private fun LegendRow(color: Color, label: String, isDot: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!isDot) {
            Box(Modifier.width(18.dp).height(3.dp).background(color, RoundedCornerShape(2.dp)))
        } else {
            Box(Modifier.size(10.dp).background(color, CircleShape))
        }
        Text(label, fontSize = 11.sp, color = Color(0xFF334155))
    }
}

private data class TopologyBounds(val minX: Float, val minY: Float, val maxX: Float, val maxY: Float)

private fun PtDevice.isPowerRack(): Boolean =
    rawType.contains("Power Distribution", ignoreCase = true) ||
        name.startsWith("Power Distribution", ignoreCase = true)

private fun countUnlinkedPowerRacks(doc: PtDocument): Int {
    val linked = mutableSetOf<Int>()
    for (l in doc.links) {
        linked.add(l.fromDeviceIndex)
        linked.add(l.toDeviceIndex)
    }
    return doc.devices.count { it.isPowerRack() && it.index !in linked }
}

private fun computeVisibleDevices(doc: PtDocument, includePowerRacks: Boolean): List<PtDevice> {
    if (doc.devices.isEmpty()) return emptyList()
    if (includePowerRacks) return doc.devices
    val linkedIndices = mutableSetOf<Int>()
    for (link in doc.links) {
        linkedIndices.add(link.fromDeviceIndex)
        linkedIndices.add(link.toDeviceIndex)
    }
    val filtered = doc.devices.filterNot { d ->
        d.isPowerRack() && d.index !in linkedIndices
    }
    return filtered.ifEmpty { doc.devices }
}

private fun computeBounds(doc: PtDocument, devices: List<PtDevice>): TopologyBounds {
    if (devices.isEmpty()) return TopologyBounds(0f, 0f, 600f, 400f)
    var minX = Float.MAX_VALUE
    var minY = Float.MAX_VALUE
    var maxX = -Float.MAX_VALUE
    var maxY = -Float.MAX_VALUE
    for (d in devices) {
        val namePad = maxOf(88f, d.name.length * 6.5f)
        minX = minOf(minX, d.x - namePad)
        minY = minOf(minY, d.y - 80f)
        maxX = maxOf(maxX, d.x + namePad)
        maxY = maxOf(maxY, d.y + 102f)
    }
    val devMinX = minX
    val devMinY = minY
    val devMaxX = maxX
    val devMaxY = maxY
    val spanMargin = 320f
    for (n in doc.notes) {
        // Ignore far-off physical-rack notes that would shrink the logical diagram into a corner
        if (n.x < devMinX - spanMargin || n.x > devMaxX + spanMargin ||
            n.y < devMinY - spanMargin || n.y > devMaxY + spanMargin
        ) continue
        minX = minOf(minX, n.x - 16f)
        minY = minOf(minY, n.y - 16f)
        maxX = maxOf(maxX, n.x + 140f)
        maxY = maxOf(maxY, n.y + 48f)
    }
    return TopologyBounds(minX, minY, maxX, maxY)
}

private fun worldToScreen(wx: Float, wy: Float, scale: Float, offset: Offset): Offset =
    Offset(wx * scale + offset.x, wy * scale + offset.y)

private fun DrawScope.drawWorldGrid(scale: Float, offset: Offset, canvasSize: Size) {
    val step = 50f * scale
    if (step < 14f) return
    val dotColor = Color(0xFFCBD5E1).copy(alpha = 0.72f)
    var x = offset.x % step
    if (x < 0f) x += step
    while (x < canvasSize.width) {
        var y = offset.y % step
        if (y < 0f) y += step
        while (y < canvasSize.height) {
            drawCircle(dotColor, radius = 1.4f, center = Offset(x, y))
            y += step
        }
        x += step
    }
}

private fun DrawScope.drawPtShape(shape: PtShape, scale: Float, offset: Offset) {
    val strokeColor = parseHexColor(shape.strokeHex) ?: Color(0xFF94A3B8)
    val fillColor = parseHexColor(shape.fillHex)
    val p1 = worldToScreen(shape.x1, shape.y1, scale, offset)
    val p2 = worldToScreen(shape.x2, shape.y2, scale, offset)
    when (shape.kind) {
        PtShapeKind.LINE -> drawLine(strokeColor, p1, p2, strokeWidth = maxOf(1.5f, 2f * scale))
        PtShapeKind.RECTANGLE -> {
            val topLeft = Offset(minOf(p1.x, p2.x), minOf(p1.y, p2.y))
            val sz = Size(kotlin.math.abs(p2.x - p1.x), kotlin.math.abs(p2.y - p1.y))
            if (fillColor != null) drawRect(fillColor.copy(alpha = 0.25f), topLeft, sz)
            drawRect(strokeColor, topLeft, sz, style = Stroke(width = maxOf(1.2f, 1.5f * scale)))
        }
        PtShapeKind.ELLIPSE -> {
            val topLeft = Offset(minOf(p1.x, p2.x), minOf(p1.y, p2.y))
            val sz = Size(kotlin.math.abs(p2.x - p1.x), kotlin.math.abs(p2.y - p1.y))
            if (fillColor != null) drawOval(fillColor.copy(alpha = 0.25f), topLeft, sz)
            drawOval(strokeColor, topLeft, sz, style = Stroke(width = maxOf(1.2f, 1.5f * scale)))
        }
        PtShapeKind.POLYGON -> Unit
    }
}

private fun parseHexColor(hex: String?): Color? {
    if (hex.isNullOrBlank()) return null
    val cleaned = hex.trim().removePrefix("#")
    return runCatching {
        when (cleaned.length) {
            6 -> Color(0xFF000000.toInt() or cleaned.toInt(16))
            8 -> Color(cleaned.toLong(16).toInt())
            else -> null
        }
    }.getOrNull()
}

private fun DrawScope.drawPtLinkStrokeAndMarkers(
    link: PtLink,
    fromDev: PtDevice,
    toDev: PtDevice,
    p1: Offset,
    p2: Offset,
    scale: Float,
    denseMap: Boolean,
    linkStatus: LinkCheckStatus?,
    inCheckPath: Boolean
) {
    val dx = p2.x - p1.x
    val dy = p2.y - p1.y
    val dist = hypot(dx, dy)
    if (dist < 1f) return

    val isConsole = link.cableType == PtCableType.CONSOLE
    val baseColor = when {
        inCheckPath && linkStatus == LinkCheckStatus.PATH_OK -> Color(0xFF16A34A)
        inCheckPath && linkStatus == LinkCheckStatus.PATH_FAIL -> Color(0xFFDC2626)
        inCheckPath && linkStatus == LinkCheckStatus.PATH_UNCERTAIN -> Color(0xFFD97706)
        linkStatus == LinkCheckStatus.LINK_DOWN -> Color(0xFFEF4444).copy(alpha = 0.7f)
        link.cableType == PtCableType.SERIAL -> Color(0xFFDC2626)
        link.cableType == PtCableType.CONSOLE -> Color(0xFF0284C7)
        link.cableType == PtCableType.FIBER -> Color(0xFFEA580C)
        link.cableType == PtCableType.WIRELESS -> Color(0xFF7C3AED)
        else -> Color(0xFF334155)
    }

    val strokeW = (if (inCheckPath) 4.2f else 2.2f) * scale.coerceIn(0.75f, 1.8f)

    if (inCheckPath) {
        drawLine(
            color = baseColor.copy(alpha = 0.22f),
            start = p1,
            end = p2,
            strokeWidth = strokeW * 2.8f,
            cap = StrokeCap.Round
        )
    }

    when {
        link.cableType == PtCableType.SERIAL -> {
            val ux = dx / dist
            val uy = dy / dist
            val nx = -uy
            val ny = ux
            val mid = Offset((p1.x + p2.x) / 2f, (p1.y + p2.y) / 2f)
            val zigHalf = minOf(dist * 0.14f, 16f * scale)
            val amp = 7f * scale
            val a = Offset(mid.x - ux * zigHalf, mid.y - uy * zigHalf)
            val b = Offset(mid.x - ux * (zigHalf * 0.25f) + nx * amp, mid.y - uy * (zigHalf * 0.25f) + ny * amp)
            val c = Offset(mid.x + ux * (zigHalf * 0.25f) - nx * amp, mid.y + uy * (zigHalf * 0.25f) - ny * amp)
            val d = Offset(mid.x + ux * zigHalf, mid.y + uy * zigHalf)
            val path = Path().apply {
                moveTo(p1.x, p1.y); lineTo(a.x, a.y); lineTo(b.x, b.y)
                lineTo(c.x, c.y); lineTo(d.x, d.y); lineTo(p2.x, p2.y)
            }
            drawPath(path, baseColor, style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        isConsole -> {
            val nx = -dy / dist
            val ny = dx / dist
            val curveAmp = 26f * scale
            val ctrl = Offset((p1.x + p2.x) / 2f + nx * curveAmp, (p1.y + p2.y) / 2f + ny * curveAmp)
            val path = Path().apply {
                moveTo(p1.x, p1.y)
                quadraticTo(ctrl.x, ctrl.y, p2.x, p2.y)
            }
            drawPath(path, baseColor, style = Stroke(width = strokeW * 0.85f, cap = StrokeCap.Round))
        }
        link.cableType == PtCableType.CROSSOVER || link.cableType == PtCableType.WIRELESS -> {
            val dash = 8f * scale.coerceIn(0.6f, 1.8f)
            drawLine(
                color = baseColor,
                start = p1,
                end = p2,
                strokeWidth = strokeW,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(dash, dash * 0.7f))
            )
        }
        else -> {
            drawLine(color = baseColor, start = p1, end = p2, strokeWidth = strokeW, cap = StrokeCap.Round)
        }
    }

    // Status triangles placed just outside each device icon edge
    val ux = dx / dist
    val uy = dy / dist
    val r = deviceIconRadius(scale, denseMap)
    val (hw1, hh1) = deviceIconHalfExtent(fromDev.category, r)
    val (hw2, hh2) = deviceIconHalfExtent(toDev.category, r)
    val off1 = maxOf(kotlin.math.abs(ux) * hw1 + kotlin.math.abs(uy) * hh1, r * 0.9f) + 6f
    val off2 = maxOf(kotlin.math.abs(ux) * hw2 + kotlin.math.abs(uy) * hh2, r * 0.9f) + 6f
    if (dist > off1 + off2 + 12f && !isConsole) {
        val fromIface = fromDev.interfaces.firstOrNull { it.name.equals(link.fromPort, true) }
        val toIface = toDev.interfaces.firstOrNull { it.name.equals(link.toPort, true) }
        val fromUp = link.functional && fromDev.isPoweredOn && (fromIface?.adminUp != false) && toDev.isPoweredOn && (toIface?.adminUp != false)
        val triSize = 4.8f * scale.coerceIn(if (denseMap) 0.58f else 0.75f, 1.35f)
        drawStatusTriangle(Offset(p1.x + ux * off1, p1.y + uy * off1), fromUp, triSize)
        drawStatusTriangle(Offset(p2.x - ux * off2, p2.y - uy * off2), fromUp, triSize)
    }
}

private fun DrawScope.drawPtLinkPortLabels(
    doc: PtDocument,
    link: PtLink,
    fromDev: PtDevice,
    toDev: PtDevice,
    p1: Offset,
    p2: Offset,
    scale: Float,
    denseMap: Boolean,
    textMeasurer: TextMeasurer,
    occupiedRects: MutableList<Rect>
) {
    val dx = p2.x - p1.x
    val dy = p2.y - p1.y
    val dist = hypot(dx, dy)
    if (dist < 4f) return
    val r = deviceIconRadius(scale, denseMap)
    val (hw1, hh1) = deviceIconHalfExtent(fromDev.category, r)
    val (hw2, hh2) = deviceIconHalfExtent(toDev.category, r)
    val ux = dx / dist
    val uy = dy / dist
    val isConsole = link.cableType == PtCableType.CONSOLE

    val fontSize = (8.2f * scale.coerceIn(0.80f, 1.15f)).sp
    val labelColor = if (isConsole) Color(0xFF0369A1) else Color(0xFF1E293B)
    val style = TextStyle(
        fontSize = fontSize,
        fontFamily = FontFamily.SansSerif,
        color = labelColor,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.05.sp
    )
    val pillBg = if (isConsole) Color(0xFFE0F2FE).copy(alpha = 0.94f) else Color.White.copy(alpha = 0.96f)
    val pillEdge = if (isConsole) Color(0xFF7DD3FC) else Color(0xFFCBD5E1)

    val m1 = textMeasurer.measure(doc.abbreviatedPort(link.fromPort), style)
    val m2 = textMeasurer.measure(doc.abbreviatedPort(link.toPort), style)

    val baseClear1 = maxOf(kotlin.math.abs(ux) * hw1 + kotlin.math.abs(uy) * hh1, r) +
        (if (uy > 0.25f) 28f else 13f) * scale.coerceIn(0.8f, 1.25f)
    val baseClear2 = maxOf(kotlin.math.abs(ux) * hw2 + kotlin.math.abs(uy) * hh2, r) +
        (if (uy < -0.25f) 28f else 13f) * scale.coerceIn(0.8f, 1.25f)
    val midGuard = dist * 0.48f
    if (dist < 42f) return

    val normalBase = if (isConsole) 14f * scale.coerceIn(0.8f, 1.2f) else 10f * scale.coerceIn(0.8f, 1.18f)
    val perpX = -uy
    val perpY = ux
    val deviceOccupiedCount = occupiedRects.size

    fun overlapPenalty(candidate: Rect): Float {
        var score = 0f
        occupiedRects.forEachIndexed { idx, other ->
            if (other.overlaps(candidate)) {
                val ix = (minOf(candidate.right, other.right) - maxOf(candidate.left, other.left)).coerceAtLeast(0f)
                val iy = (minOf(candidate.bottom, other.bottom) - maxOf(candidate.top, other.top)).coerceAtLeast(0f)
                val weight = if (idx < deviceOccupiedCount) 6f else 1f
                score += ix * iy * weight
            }
        }
        return score
    }

    fun placeLabel(anchor: Offset, dirX: Float, dirY: Float, baseClear: Float, layout: androidx.compose.ui.text.TextLayoutResult) {
        val boxW = layout.size.width + 5f
        val boxH = layout.size.height + 2.5f
        val pad = 3.5f
        val isNearVertical = kotlin.math.abs(dirY) > 0.65f
        val lateralBase = if (isNearVertical) maxOf(normalBase, boxW * 0.5f + 5f) else normalBase
        val alongSteps = listOf(0f, 14f, 28f, 42f, 58f, 76f, 96f, -6f)
        val sideSteps = listOf(1f, -1f, 0f, 2f, -2f, 3f)

        var bestTL: Offset? = null
        var bestRect: Rect? = null
        var bestScore = Float.MAX_VALUE

        for (alongAdd in alongSteps) {
            val clear = (baseClear + alongAdd * scale.coerceIn(0.75f, 1.15f)).coerceAtMost(midGuard)
            if (clear < r * 0.7f || clear > midGuard) continue
            for (side in sideSteps) {
                val nShift = lateralBase * side
                val cx = anchor.x + dirX * clear + perpX * nShift
                val cy = anchor.y + dirY * clear + perpY * nShift
                val boxTL = Offset(cx - boxW / 2f, cy - boxH / 2f)
                val rect = Rect(
                    left = boxTL.x - pad,
                    top = boxTL.y - pad,
                    right = boxTL.x + boxW + pad,
                    bottom = boxTL.y + boxH + pad
                )
                val score = overlapPenalty(rect)
                if (score == 0f) {
                    occupiedRects.add(rect)
                    drawRoundRect(pillBg, boxTL, Size(boxW, boxH), CornerRadius(4f, 4f))
                    drawRoundRect(pillEdge, boxTL, Size(boxW, boxH), CornerRadius(4f, 4f), style = Stroke(width = 0.8f))
                    drawText(layout, topLeft = boxTL + Offset(2.5f, 1.25f))
                    return
                }
                if (score < bestScore) {
                    bestScore = score
                    bestTL = boxTL
                    bestRect = rect
                }
            }
        }
        if (bestTL != null && bestRect != null) {
            occupiedRects.add(bestRect)
            drawRoundRect(pillBg, bestTL, Size(boxW, boxH), CornerRadius(4f, 4f))
            drawRoundRect(pillEdge, bestTL, Size(boxW, boxH), CornerRadius(4f, 4f), style = Stroke(width = 0.8f))
            drawText(layout, topLeft = bestTL + Offset(2.5f, 1.25f))
        }
    }

    placeLabel(p1, ux, uy, minOf(baseClear1, midGuard), m1)
    placeLabel(p2, -ux, -uy, minOf(baseClear2, midGuard), m2)
}

private fun DrawScope.drawStatusTriangle(center: Offset, isUp: Boolean, r: Float) {
    val color = if (isUp) Color(0xFF16A34A) else Color(0xFFDC2626)
    val path = Path().apply {
        if (isUp) {
            moveTo(center.x, center.y - r)
            lineTo(center.x - r, center.y + r * 0.8f)
            lineTo(center.x + r, center.y + r * 0.8f)
        } else {
            moveTo(center.x, center.y + r)
            lineTo(center.x - r, center.y - r * 0.8f)
            lineTo(center.x + r, center.y - r * 0.8f)
        }
        close()
    }
    drawPath(path, color)
}

private fun DrawScope.drawPtNote(
    note: PtNote,
    pos: Offset,
    scale: Float,
    textMeasurer: TextMeasurer,
    denseMap: Boolean = false
) {
    if (scale < if (denseMap) 0.48f else 0.25f) return
    val style = TextStyle(
        fontSize = ((if (denseMap) 8.5f else 10.5f) * scale.coerceIn(if (denseMap) 0.72f else 0.75f, 1.25f)).sp,
        color = Color(0xFF1E293B).copy(alpha = if (denseMap) 0.80f else 1f),
        fontWeight = FontWeight.Normal
    )
    val maxChars = if (denseMap) 48 else 120
    val padX = if (denseMap) 3.5f else 6f
    val padY = if (denseMap) 2f else 4f
    val layout = textMeasurer.measure(note.text.take(maxChars), style)
    drawRoundRect(
        color = Color(0xFFFEF9C3).copy(alpha = if (denseMap) 0.62f else 0.9f),
        topLeft = pos - Offset(padX, padY),
        size = Size(layout.size.width + padX * 2f, layout.size.height + padY * 2f),
        cornerRadius = CornerRadius(5f, 5f)
    )
    drawRoundRect(
        color = Color(0xFFEAB308).copy(alpha = if (denseMap) 0.22f else 0.45f),
        topLeft = pos - Offset(padX, padY),
        size = Size(layout.size.width + padX * 2f, layout.size.height + padY * 2f),
        cornerRadius = CornerRadius(5f, 5f),
        style = Stroke(width = 1f)
    )
    drawText(layout, topLeft = pos)
}

private fun DrawScope.drawPtDevice(
    dev: PtDevice,
    center: Offset,
    scale: Float,
    denseMap: Boolean,
    showModels: Boolean,
    isPathHighlighted: Boolean,
    isSource: Boolean,
    isDest: Boolean,
    isActiveHop: Boolean,
    badgeLabel: String?,
    badgeColor: Color?,
    textMeasurer: TextMeasurer
): List<Rect> {
    val r = deviceIconRadius(scale, denseMap)
    val (hw, hh) = deviceIconHalfExtent(dev.category, r)
    val occupied = ArrayList<Rect>(4)
    occupied.add(Rect(center.x - hw - 4f, center.y - hh - 4f, center.x + hw + 4f, center.y + hh + 4f))

    // Path highlight or live packet hop halo
    if (isPathHighlighted || isSource || isDest || isActiveHop) {
        val haloColor = when {
            isActiveHop -> Color(0xFF0EA5E9)
            isSource -> Color(0xFF2563EB)
            isDest -> Color(0xFF0E8A5F)
            else -> Color(0xFF16A34A)
        }
        drawCircle(haloColor.copy(alpha = if (isActiveHop) 0.28f else 0.16f), radius = r * if (isActiveHop) 1.72f else 1.5f, center = center)
        drawCircle(haloColor, radius = r * 1.42f, center = center, style = Stroke(width = if (isActiveHop) 3f else 2f))
    }

    // Enhanced 3D Cisco Packet Tracer vector icon
    val dimAlpha = if (dev.isPoweredOn) 1f else 0.48f
    drawEnhancedPtDeviceIcon(dev, center, r, dimAlpha)

    // Full unclipped device name pill directly below icon
    val labelStyle = TextStyle(
        fontSize = (11.5f * scale.coerceIn(if (denseMap) 0.58f else 0.84f, 1.28f)).sp,
        fontWeight = FontWeight.Bold,
        color = Color(0xFF0F172A)
    )
    val nameLayout = textMeasurer.measure(dev.name, labelStyle)
    val namePos = Offset(
        center.x - nameLayout.size.width / 2f,
        center.y + hh + 5f * scale.coerceIn(if (denseMap) 0.55f else 0.75f, 1.2f)
    )
    val nameTL = namePos - Offset(5f, 2f)
    val nameSize = Size(nameLayout.size.width + 10f, nameLayout.size.height + 4f)
    drawRoundRect(
        color = Color.White.copy(alpha = 0.94f),
        topLeft = nameTL,
        size = nameSize,
        cornerRadius = CornerRadius(5f, 5f)
    )
    drawRoundRect(
        color = Color(0xFFE2E8F0),
        topLeft = nameTL,
        size = nameSize,
        cornerRadius = CornerRadius(5f, 5f),
        style = Stroke(width = 0.9f)
    )
    drawText(nameLayout, topLeft = namePos)
    occupied.add(Rect(nameTL.x - 2f, nameTL.y - 2f, nameTL.x + nameSize.width + 2f, nameTL.y + nameSize.height + 2f))

    if (showModels && !dev.model.isNullOrBlank()) {
        val modelStyle = TextStyle(
            fontSize = (9f * scale.coerceIn(0.78f, 1.15f)).sp,
            fontFamily = FontFamily.Monospace,
            color = Color(0xFF64748B)
        )
        val modelLayout = textMeasurer.measure(dev.model, modelStyle)
        val modelPos = Offset(center.x - modelLayout.size.width / 2f, namePos.y + nameLayout.size.height + 4f)
        drawText(modelLayout, topLeft = modelPos)
        occupied.add(Rect(modelPos.x - 2f, modelPos.y - 1f, modelPos.x + modelLayout.size.width + 2f, modelPos.y + modelLayout.size.height + 2f))
    }

    // Compact SRC / DST / S1 / R1 role badge above icon when ping overlay active
    if (badgeLabel != null && badgeColor != null) {
        val tagLayout = textMeasurer.measure(badgeLabel, TextStyle(fontSize = 8.5.sp, fontWeight = FontWeight.ExtraBold, color = Color.White))
        val tagTL = Offset(center.x - tagLayout.size.width / 2f - 5f, center.y - hh - tagLayout.size.height - 9f)
        val tagSize = Size(tagLayout.size.width + 10f, tagLayout.size.height + 3f)
        drawRoundRect(badgeColor, tagTL, tagSize, CornerRadius(5f, 5f))
        drawText(tagLayout, topLeft = tagTL + Offset(5f, 1.5f))
        occupied.add(Rect(tagTL.x - 2f, tagTL.y - 2f, tagTL.x + tagSize.width + 2f, tagTL.y + tagSize.height + 2f))
    }
    return occupied
}
