package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FitScreen
import androidx.compose.material.icons.rounded.HealthAndSafety
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Search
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
import androidx.compose.ui.graphics.PointMode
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.packettracer.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.hypot
import kotlin.math.roundToInt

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
    val passiveCablingCount = remember(doc) { doc.devices.count { it.isPassiveCabling() } }
    val rawOverlapCount = remember(doc) { countOverlappingPairs(doc.devices, minSpacing = 84f) }

    var showPorts by remember(doc) { mutableStateOf(doc.devices.size <= 14) }
    var showNotes by remember(doc) { mutableStateOf(true) }
    var showModels by remember(doc) { mutableStateOf(false) }
    var showGrid by remember(doc) { mutableStateOf(true) }
    var showLegend by remember(doc) { mutableStateOf(false) }
    var showPowerRacks by remember(doc) { mutableStateOf(false) }
    var showCabling by remember(doc) { mutableStateOf(passiveCablingCount == 0 || doc.devices.size < 40) }
    var spreadOverlaps by remember(doc) { mutableStateOf(doc.devices.size >= 24 && rawOverlapCount >= 4) }

    // Search & Focus state
    var showSearch by remember(doc) { mutableStateOf(false) }
    var searchQuery by remember(doc) { mutableStateOf("") }
    var focusedDeviceIndex by remember(doc) { mutableStateOf<Int?>(null) }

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
    var multiPingJob by remember(doc) { mutableStateOf<Job?>(null) }
    var multiPingCancel by remember(doc) { mutableStateOf<AtomicBoolean?>(null) }
    var isMultiComputing by remember(doc) { mutableStateOf(false) }
    var multiError by remember(doc) { mutableStateOf<String?>(null) }

    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    var lastFitIsLandscape by remember(doc) { mutableStateOf<Boolean?>(null) }
    // Keep camera transform in explicit State holders so panning/pinching only invalidates the Canvas draw phase (0 recompositions/frame).
    val scaleState = remember(doc) { mutableFloatStateOf(1f) }
    val fitScaleRefState = remember(doc) { mutableFloatStateOf(1f) }
    val offsetState = remember(doc) { mutableStateOf(Offset.Zero) }
    var didInitialFit by remember(doc) { mutableStateOf(false) }
    var diagnosticDialogResult by remember(doc) { mutableStateOf<ConnectivityResult?>(null) }
    val scope = rememberCoroutineScope()
    val toastContext = androidx.compose.ui.platform.LocalContext.current
    val iconSpriteCache = remember { DeviceIconSpriteCache() }
    val textCache = remember(doc) { TopologyTextCache() }
    val drawScratch = remember { TopologyDrawScratch() }

    fun cancelMultiPingCompute() {
        multiPingCancel?.set(true)
        multiPingJob?.cancel()
        multiPingJob = null
        multiPingCancel = null
        isMultiComputing = false
    }

    fun launchMultiPing(
        senders: List<Int>,
        receivers: List<Int>,
        useBestEffort: Boolean,
        clearOverlayFirst: Boolean
    ) {
        if (senders.isEmpty() || receivers.isEmpty()) return
        if (isMultiComputing) return
        val pairCount = senders.size * receivers.size
        if (pairCount >= 10) {
            android.widget.Toast.makeText(
                toastContext,
                "Computing $pairCount pings...",
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
        multiError = null
        val cancelFlag = AtomicBoolean(false)
        multiPingCancel = cancelFlag
        isMultiComputing = true
        multiPingJob = scope.launch {
            try {
                val built = withContext(Dispatchers.Default) {
                    buildMultiPingPairs(
                        doc = doc,
                        senderIndices = senders,
                        receiverIndices = receivers,
                        bestEffort = useBestEffort,
                        shouldCancel = { cancelFlag.get() }
                    )
                }
                if (cancelFlag.get()) return@launch
                if (built.isNotEmpty()) {
                    if (clearOverlayFirst) onClearConnectivityOverlay()
                    multiPairs = built
                    multiRunToken++
                    isMultiPlaying = true
                } else {
                    multiError = "No valid ping pairs found."
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (!cancelFlag.get()) {
                    multiError = e.message?.takeIf { it.isNotBlank() } ?: e::class.java.simpleName
                }
            } finally {
                if (multiPingCancel === cancelFlag) {
                    multiPingCancel = null
                    multiPingJob = null
                    isMultiComputing = false
                }
            }
        }
    }

    DisposableEffect(doc) {
        onDispose {
            cancelMultiPingCompute()
        }
    }

    // Auto-exit Multi Ping overlay if a single ping is launched externally (e.g. Check tab)
    LaunchedEffect(pingRunToken, connectivityResult) {
        if (connectivityResult != null && multiPairs.isNotEmpty()) {
            multiPairs = emptyList()
            isMultiPlaying = false
        }
    }

    val totalRackCount = remember(doc) { countUnlinkedPowerRacks(doc) }
    val visibleDevices = remember(doc, showPowerRacks, showCabling) {
        computeVisibleDevices(doc, includePowerRacks = showPowerRacks, includePassiveCabling = showCabling)
    }
    val visibleIndexSet = remember(visibleDevices) { visibleDevices.map { it.index }.toSet() }
    val hiddenDeviceIndices = remember(doc, visibleIndexSet) {
        doc.devices.asSequence().map { it.index }.filter { it !in visibleIndexSet }.toSet()
    }
    val hiddenRackCount = if (showPowerRacks) 0 else totalRackCount
    val hiddenCablingCount = if (showCabling) 0 else passiveCablingCount

    // Compute display links (pass-through across collapsed passive cabling when hidden)
    val displayLinks = remember(doc, hiddenDeviceIndices) {
        computeDisplayLinks(doc, hiddenDeviceIndices)
    }

    // Fan out parallel links (e.g., EtherChannel bundles) so redundant cables are visibly distinct
    val parallelIndexOffsets = remember(displayLinks) {
        val groups = mutableMapOf<Long, MutableList<Int>>()
        displayLinks.forEachIndexed { i, link ->
            val a = minOf(link.fromDeviceIndex, link.toDeviceIndex).toLong()
            val b = maxOf(link.fromDeviceIndex, link.toDeviceIndex).toLong()
            groups.getOrPut((a shl 32) or (b and 0xFFFFFFFFL)) { mutableListOf() }.add(i)
        }
        val offsets = FloatArray(displayLinks.size)
        for (indices in groups.values) {
            if (indices.size <= 1) continue
            val mid = (indices.size - 1) / 2f
            val step = if (indices.size <= 6) 1f else (6f / indices.size.toFloat())
            indices.forEachIndexed { k, linkPos ->
                val link = displayLinks[linkPos]
                // Keep consistent normal direction regardless of from/to ordering
                val sign = if (link.fromDeviceIndex <= link.toDeviceIndex) 1f else -1f
                offsets[linkPos] = (k - mid) * step * sign
            }
        }
        offsets
    }

    // Compute effective device coordinates (raw or lightly decluttered to stop icon pile-ups)
    val devicePositions = remember(doc, visibleDevices, spreadOverlaps) {
        if (spreadOverlaps && visibleDevices.size > 1) {
            computeDeclutteredPositions(visibleDevices, minSpacing = 108f, iterations = 16)
        } else {
            visibleDevices.associate { it.index to Offset(it.x, it.y) }
        }
    }

    // Keep full fallback lookup for animated ping envelopes even if a hop passes through a hidden passive node
    val anyDevicePos: (Int) -> Offset? = remember(doc, devicePositions) {
        { idx ->
            devicePositions[idx] ?: doc.devices.getOrNull(idx)?.let { Offset(it.x, it.y) }
        }
    }

    val bounds = remember(doc, visibleDevices, devicePositions) {
        computeBounds(doc, visibleDevices, devicePositions)
    }

    // Precompute neighbor set for the focused device so unrelated nodes dim cleanly
    val focusedNeighborIndices = remember(focusedDeviceIndex, displayLinks) {
        val f = focusedDeviceIndex ?: return@remember emptySet<Int>()
        buildSet {
            add(f)
            for (l in displayLinks) {
                if (l.fromDeviceIndex == f) add(l.toDeviceIndex)
                if (l.toDeviceIndex == f) add(l.fromDeviceIndex)
            }
        }
    }

    // Filtered search matches (name, model, type, IP)
    val searchMatches = remember(doc, visibleDevices, searchQuery) {
        val q = searchQuery.trim().lowercase()
        val pool = if (q.isEmpty()) {
            visibleDevices.sortedWith(compareBy({ deviceLabelPriority(it) }, { it.name.lowercase() }))
        } else {
            visibleDevices.filter { d ->
                d.name.lowercase().contains(q) ||
                    d.model.orEmpty().lowercase().contains(q) ||
                    d.category.displayLabel.lowercase().contains(q) ||
                    d.interfaces.any { it.ipAddress?.contains(q) == true }
            }.sortedWith(compareBy({ !it.name.lowercase().startsWith(q) }, { deviceLabelPriority(it) }, { it.name.lowercase() }))
        }
        pool.take(24)
    }

    // Pre-sort visible devices for clean priority-ordered label placement
    val devicesByPriority = remember(visibleDevices) {
        visibleDevices.sortedWith(compareBy({ deviceLabelPriority(it) }, { it.name.lowercase() }))
    }

    val shapeColors = remember(doc) {
        doc.shapes.map { (parseHexColor(it.strokeHex) ?: Color(0xFF94A3B8)) to parseHexColor(it.fillHex) }
    }

    val linkEndpointUp = remember(doc, displayLinks) {
        BooleanArray(displayLinks.size) { pos ->
            val link = displayLinks[pos]
            val fromDev = doc.devices.getOrNull(link.fromDeviceIndex)
            val toDev = doc.devices.getOrNull(link.toDeviceIndex)
            if (fromDev == null || toDev == null) {
                false
            } else {
                val fromIface = fromDev.interfaces.firstOrNull { it.name.equals(link.fromPort, true) }
                val toIface = toDev.interfaces.firstOrNull { it.name.equals(link.toPort, true) }
                link.functional && fromDev.isPoweredOn && (fromIface?.adminUp != false) && toDev.isPoweredOn && (toIface?.adminUp != false)
            }
        }
    }

    val multiSenderOrder = remember(multiSenders) {
        buildMap(multiSenders.size) { multiSenders.forEachIndexed { idx, devIdx -> put(devIdx, idx) } }
    }
    val multiReceiverOrder = remember(multiReceivers) {
        buildMap(multiReceivers.size) { multiReceivers.forEachIndexed { idx, devIdx -> put(devIdx, idx) } }
    }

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
    val latestVisibleDevices by rememberUpdatedState(visibleDevices)
    val latestPositions by rememberUpdatedState(devicePositions)

    fun fitToScreen(size: IntSize) {
        if (size.width <= 0 || size.height <= 0) return
        val contentW = (bounds.maxX - bounds.minX).coerceAtLeast(240f)
        val contentH = (bounds.maxY - bounds.minY).coerceAtLeast(200f)
        val padX = 96f
        val padY = when {
            multiPairs.isNotEmpty() -> 228f
            connectivityResult != null -> 208f
            else -> 118f
        }
        val fitScale = minOf(
            (size.width - padX).coerceAtLeast(100f) / contentW,
            (size.height - padY).coerceAtLeast(100f) / contentH
        ).coerceIn(0.20f, 3.0f)
        val centerX = (bounds.minX + bounds.maxX) / 2f
        val centerY = (bounds.minY + bounds.maxY) / 2f
        val verticalShift = when {
            multiPairs.isNotEmpty() -> -44f
            connectivityResult != null -> -36f
            else -> 8f
        }
        fitScaleRefState.floatValue = fitScale
        scaleState.floatValue = fitScale
        offsetState.value = Offset(
            size.width / 2f - centerX * fitScale,
            size.height / 2f - centerY * fitScale + verticalShift
        )
        lastFitIsLandscape = size.width > size.height
    }

    fun animateCameraToWorld(wx: Float, wy: Float, targetScale: Float) {
        if (canvasSize.width <= 0 || canvasSize.height <= 0) return
        val clampedScale = targetScale.coerceIn(0.18f, 8.0f)
        val targetOffset = Offset(
            canvasSize.width / 2f - wx * clampedScale,
            canvasSize.height / 2f - wy * clampedScale
        )
        val startScale = scaleState.floatValue
        val startOffset = offsetState.value
        scope.launch {
            animate(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing)
            ) { t, _ ->
                scaleState.floatValue = startScale + (clampedScale - startScale) * t
                offsetState.value = Offset(
                    startOffset.x + (targetOffset.x - startOffset.x) * t,
                    startOffset.y + (targetOffset.y - startOffset.y) * t
                )
            }
        }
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

    BoxWithConstraints(modifier = modifier.fillMaxSize().background(Color(0xFFF6F8FB))) {
        val isWide = maxWidth > maxHeight
        val compactLandscape = isWide && maxHeight < 460.dp
        val canShowCompactMinimap = !compactLandscape || maxHeight >= 180.dp
    Column(modifier = Modifier.fillMaxSize()) {
        // Sleek horizontal action & layer strip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = if (compactLandscape) 2.dp else 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Find / Search device chip
            Surface(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable {
                        showSearch = !showSearch
                        if (!showSearch) searchQuery = ""
                    }
                    .testTag("pt_topology_search_chip"),
                shape = RoundedCornerShape(10.dp),
                color = if (showSearch || focusedDeviceIndex != null) Color(0xFF0F172A) else Color(0xFFF1F5F9),
                border = BorderStroke(1.dp, if (showSearch || focusedDeviceIndex != null) Color(0xFF0F172A) else Color(0xFFE2E8F0))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        Icons.Rounded.Search,
                        contentDescription = "Search devices",
                        modifier = Modifier.size(14.dp),
                        tint = if (showSearch || focusedDeviceIndex != null) Color.White else Color(0xFF334155)
                    )
                    Text(
                        "Find",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (showSearch || focusedDeviceIndex != null) Color.White else Color(0xFF334155),
                        maxLines = 1
                    )
                }
            }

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

            // Multi Ping mode chip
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

            // Diagnose chip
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

            if (passiveCablingCount > 0) {
                TopologyToggleChip(
                    label = if (showCabling) "Cabling" else "Cabling ($passiveCablingCount)",
                    selected = showCabling,
                    testTag = "pt_topology_cabling_chip"
                ) {
                    showCabling = !showCabling
                    // Clear focus if focused device just got hidden
                    if (!showCabling && focusedDeviceIndex?.let { doc.devices.getOrNull(it)?.isPassiveCabling() } == true) {
                        focusedDeviceIndex = null
                    }
                }
            }

            if (doc.devices.size >= 8) {
                TopologyToggleChip(
                    label = "Spread",
                    selected = spreadOverlaps,
                    testTag = "pt_topology_spread_chip"
                ) {
                    spreadOverlaps = !spreadOverlaps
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
                        cancelMultiPingCompute()
                        multiError = null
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
                isComputing = isMultiComputing,
                errorText = multiError,
                onSelectTapTarget = { multiTapTarget = it },
                onSelectRunStyle = { style ->
                    multiRunStyle = style
                    if (multiPairs.isNotEmpty()) {
                        multiRunToken++
                        isMultiPlaying = true
                    }
                },
                onClearSelection = {
                    cancelMultiPingCompute()
                    multiError = null
                    multiSenders = emptyList()
                    multiReceivers = emptyList()
                    multiPairs = emptyList()
                    isMultiPlaying = false
                    multiTapTarget = MultiTapTarget.SENDER
                },
                onRunPing = {
                    launchMultiPing(
                        senders = multiSenders.toList(),
                        receivers = multiReceivers.toList(),
                        useBestEffort = bestEffort,
                        clearOverlayFirst = true
                    )
                },
                onExitMode = {
                    cancelMultiPingCompute()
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

        val multiActive = multiPairs.isNotEmpty()
        val denseMap = visibleDevices.size > 18
        val pathDevSet = remember(multiActive, multiPairs, connectivityResult) {
            if (multiActive) {
                multiPairs.flatMap { it.result.pathDeviceIndices }.toSet()
            } else {
                connectivityResult?.pathDeviceIndices?.toSet().orEmpty()
            }
        }
        val multiLinkStatuses = remember(multiActive, multiPairs) {
            if (!multiActive) {
                emptyMap()
            } else {
                val map = HashMap<Int, LinkCheckStatus>()
                for (pair in multiPairs) {
                    val status = when (pair.result.verdict) {
                        ConnectivityVerdict.LIKELY_REACHABLE -> LinkCheckStatus.PATH_OK
                        ConnectivityVerdict.LIKELY_UNREACHABLE -> LinkCheckStatus.PATH_FAIL
                        ConnectivityVerdict.CANNOT_DETERMINE -> LinkCheckStatus.PATH_UNCERTAIN
                    }
                    for (linkIdx in pair.result.pathLinkIndices) {
                        val prev = map[linkIdx]
                        if (prev == null || status == LinkCheckStatus.PATH_FAIL || (prev == LinkCheckStatus.PATH_OK && status == LinkCheckStatus.PATH_UNCERTAIN)) {
                            map[linkIdx] = status
                        }
                    }
                }
                map
            }
        }
        val pathLinkSet = remember(multiActive, multiLinkStatuses, connectivityResult) {
            if (multiActive) multiLinkStatuses.keys else connectivityResult?.pathLinkIndices?.toSet().orEmpty()
        }
        val inPathLinkFlags = remember(displayLinks, pathLinkSet) {
            BooleanArray(displayLinks.size) { pos ->
                if (pathLinkSet.isEmpty()) false
                else displayLinks[pos].sourceLinkIndices.any { it in pathLinkSet }
            }
        }
        val linkDisplayStatuses = remember(displayLinks, multiActive, multiLinkStatuses, connectivityResult) {
            if (!multiActive && connectivityResult == null) {
                emptyArray()
            } else {
                Array(displayLinks.size) { pos ->
                    val link = displayLinks[pos]
                    var found: LinkCheckStatus? = null
                    for (idx in link.sourceLinkIndices) {
                        val st = if (multiActive) multiLinkStatuses[idx] else connectivityResult?.linkStatuses?.get(idx)
                        if (st != null) {
                            found = st
                            break
                        }
                    }
                    found
                }
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clipToBounds()
                .onSizeChanged { canvasSize = it }
                .pointerInput(doc) {
                    detectTransformGestures { centroid, pan, zoom, _ ->
                        val curScale = scaleState.floatValue
                        val curOffset = offsetState.value
                        val newScale = (curScale * zoom).coerceIn(0.18f, 8.0f)
                        val factor = newScale / curScale
                        offsetState.value = centroid - (centroid - curOffset) * factor + pan
                        scaleState.floatValue = newScale
                    }
                }
                .pointerInput(doc) {
                    detectTapGestures(
                        onTap = { tap ->
                            val curScale = scaleState.floatValue
                            val curOffset = offsetState.value
                            val curDense = latestVisibleDevices.size > 18
                            val positions = latestPositions
                            var hit: PtDevice? = null
                            var bestScore = Float.MAX_VALUE
                            for (dev in latestVisibleDevices) {
                                val wPos = positions[dev.index] ?: Offset(dev.x, dev.y)
                                val sPos = worldToScreen(wPos.x, wPos.y, curScale, curOffset)
                                val dist = deviceDistanceToScreenPoint(sPos, tap)
                                val r = deviceEffectiveRadius(dev, curScale, curDense)
                                val maxHit = maxOf(28f, r * 1.45f)
                                if (dist <= maxHit) {
                                    val score = dist + if (dev.isPassiveCabling()) 10f else 0f
                                    if (score < bestScore) {
                                        bestScore = score
                                        hit = dev
                                    }
                                }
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
                                        if (multiPairs.isNotEmpty() || isMultiPlaying) {
                                            multiPairs = emptyList()
                                            isMultiPlaying = false
                                        }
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
                            } else if (focusedDeviceIndex != null && latestToolMode == PingToolMode.INSPECT) {
                                // Tap empty canvas space to dismiss focus highlight quickly
                                focusedDeviceIndex = null
                            }
                        },
                        onDoubleTap = { tap ->
                            val curScale = scaleState.floatValue
                            if (curScale > 2.4f) {
                                fitToScreen(canvasSize)
                            } else {
                                val targetScale = (curScale * 1.9f).coerceIn(0.45f, 6.0f)
                                val factor = targetScale / curScale
                                offsetState.value = tap - (tap - offsetState.value) * factor
                                scaleState.floatValue = targetScale
                            }
                        }
                    )
                }
                .testTag("pt_topology_canvas")
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val scale = scaleState.floatValue
                val offset = offsetState.value
                val cullMargin = 140f
                val viewMinX = -cullMargin
                val viewMinY = -cullMargin
                val viewMaxX = size.width + cullMargin
                val viewMaxY = size.height + cullMargin

                // 1. Subtle engineering dot grid (single batched drawPoints GPU call)
                if (showGrid) {
                    drawWorldGrid(scale, offset, size, drawScratch.gridPoints)
                }

                // 2. Workspace shapes (culled to viewport, pre-parsed colors)
                for (i in doc.shapes.indices) {
                    val shape = doc.shapes[i]
                    val sp1 = worldToScreen(shape.x1, shape.y1, scale, offset)
                    val sp2 = worldToScreen(shape.x2, shape.y2, scale, offset)
                    if (!segmentIntersectsRect(sp1, sp2, viewMinX, viewMinY, viewMaxX, viewMaxY)) continue
                    val (strokeCol, fillCol) = shapeColors[i]
                    drawPtShape(shape, sp1, sp2, strokeCol, fillCol, scale)
                }

                // 3. Links / Cables (reused Path/PathEffect buffers & precomputed status arrays)
                val hasFocus = focusedDeviceIndex != null
                val hasActiveDimOverlay = hasFocus || (denseMap && (multiActive || connectivityResult != null))
                val highlightedLinks = drawScratch.highlightedLinks
                highlightedLinks.clear()

                for (linkPos in displayLinks.indices) {
                    val link = displayLinks[linkPos]
                    val fromDev = doc.devices.getOrNull(link.fromDeviceIndex) ?: continue
                    val toDev = doc.devices.getOrNull(link.toDeviceIndex) ?: continue
                    val wp1 = devicePositions[fromDev.index] ?: Offset(fromDev.x, fromDev.y)
                    val wp2 = devicePositions[toDev.index] ?: Offset(toDev.x, toDev.y)
                    val p1 = worldToScreen(wp1.x, wp1.y, scale, offset)
                    val p2 = worldToScreen(wp2.x, wp2.y, scale, offset)
                    if (!segmentIntersectsRect(p1, p2, viewMinX, viewMinY, viewMaxX, viewMaxY)) continue

                    val inCheckPath = inPathLinkFlags[linkPos]
                    val touchesFocus = hasFocus && (link.fromDeviceIndex == focusedDeviceIndex || link.toDeviceIndex == focusedDeviceIndex)
                    if (inCheckPath || touchesFocus) {
                        highlightedLinks.add(Triple(linkPos, p1, p2))
                        continue
                    }

                    val linkStatus = if (linkDisplayStatuses.isNotEmpty()) linkDisplayStatuses[linkPos] else null
                    drawPtLinkStrokeAndMarkers(
                        link = link,
                        fromDev = fromDev,
                        toDev = toDev,
                        p1 = p1,
                        p2 = p2,
                        scale = scale,
                        denseMap = denseMap,
                        linkStatus = linkStatus,
                        inCheckPath = false,
                        isFocusedEdge = false,
                        dimFactor = if (hasActiveDimOverlay) 0.22f else 1f,
                        parallelSlot = parallelIndexOffsets[linkPos],
                        endpointUp = linkEndpointUp[linkPos],
                        scratch = drawScratch
                    )
                }

                for (h in 0 until highlightedLinks.size) {
                    val (linkPos, p1, p2) = highlightedLinks[h]
                    val link = displayLinks[linkPos]
                    val fromDev = doc.devices.getOrNull(link.fromDeviceIndex) ?: continue
                    val toDev = doc.devices.getOrNull(link.toDeviceIndex) ?: continue
                    val inCheckPath = inPathLinkFlags[linkPos]
                    val touchesFocus = hasFocus && (link.fromDeviceIndex == focusedDeviceIndex || link.toDeviceIndex == focusedDeviceIndex)
                    val linkStatus = if (linkDisplayStatuses.isNotEmpty()) linkDisplayStatuses[linkPos] else null
                    drawPtLinkStrokeAndMarkers(
                        link = link,
                        fromDev = fromDev,
                        toDev = toDev,
                        p1 = p1,
                        p2 = p2,
                        scale = scale,
                        denseMap = denseMap,
                        linkStatus = linkStatus,
                        inCheckPath = inCheckPath,
                        isFocusedEdge = touchesFocus,
                        dimFactor = 1f,
                        parallelSlot = parallelIndexOffsets[linkPos],
                        endpointUp = linkEndpointUp[linkPos],
                        scratch = drawScratch
                    )
                }

                // 4. Text Notes (drawn softly behind device icons & labels, layout-cached)
                if (showNotes) {
                    for (note in doc.notes) {
                        val pos = worldToScreen(note.x, note.y, scale, offset)
                        if (pos.x < viewMinX - 180f || pos.x > viewMaxX + 180f || pos.y < viewMinY - 60f || pos.y > viewMaxY + 60f) continue
                        drawPtNote(note, pos, scale, textMeasurer, textCache, denseMap = denseMap)
                    }
                }

                // 5. Device Icons Pass (sprite-cached GPU blits; populates spatial collision grid directly)
                val showMultiBadges = pingToolMode == PingToolMode.MULTI_PING || multiActive
                val labelGrid = drawScratch.labelGrid
                labelGrid.clear()
                val forcedMeta = ArrayList<DeviceScreenMeta>(8)
                val normalMeta = ArrayList<DeviceScreenMeta>(visibleDevices.size)

                for (dev in devicesByPriority) {
                    val wp = devicePositions[dev.index] ?: Offset(dev.x, dev.y)
                    val pos = worldToScreen(wp.x, wp.y, scale, offset)
                    if (pos.x < viewMinX || pos.x > viewMaxX || pos.y < viewMinY || pos.y > viewMaxY) continue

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
                    val isFocused = dev.index == focusedDeviceIndex
                    val isNeighbor = hasFocus && dev.index in focusedNeighborIndices
                    val sPos = if (showMultiBadges) multiSenderOrder[dev.index] ?: -1 else -1
                    val rPos = if (showMultiBadges) multiReceiverOrder[dev.index] ?: -1 else -1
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
                    val dimAlpha = when {
                        !dev.isPoweredOn -> 0.42f
                        hasFocus && !isNeighbor -> 0.22f
                        denseMap && (multiActive || connectivityResult != null) && !inPath && !isSrc && !isDst && sPos < 0 && rPos < 0 -> 0.34f
                        else -> 1f
                    }

                    val r = deviceEffectiveRadius(dev, scale, denseMap)
                    val (hw, hh) = deviceVisualHalfExtent(dev, r)
                    labelGrid.add(Rect(pos.x - hw - 2f, pos.y - hh - 2f, pos.x + hw + 2f, pos.y + hh + 2f), heavy = true)

                    if (isFocused || isPathHalo(inPath, isSrc, isDst, sPos, rPos, isActiveHop)) {
                        val haloColor = when {
                            isActiveHop -> Color(0xFF0EA5E9)
                            isFocused -> Color(0xFFF59E0B)
                            isSrc || sPos >= 0 -> Color(0xFF2563EB)
                            isDst || rPos >= 0 -> Color(0xFF0E8A5F)
                            else -> Color(0xFF16A34A)
                        }
                        drawCircle(
                            color = haloColor.copy(alpha = if (isActiveHop || isFocused) 0.26f else 0.16f),
                            radius = r * if (isActiveHop || isFocused) 1.75f else 1.48f,
                            center = pos
                        )
                        drawCircle(
                            color = haloColor,
                            radius = r * if (isFocused) 1.48f else 1.38f,
                            center = pos,
                            style = Stroke(width = if (isActiveHop || isFocused) 3f else 2f)
                        )
                    }

                    iconSpriteCache.drawDevice(this, dev, pos, r, dimAlpha)

                    val forceLabel = isFocused || inPath || isSrc || isDst || sPos >= 0 || rPos >= 0 || isActiveHop
                    val meta = DeviceScreenMeta(
                        dev = dev,
                        pos = pos,
                        r = r,
                        hw = hw,
                        hh = hh,
                        dimAlpha = dimAlpha,
                        isImportant = isFocused || isNeighbor || inPath || isSrc || isDst || sPos >= 0 || rPos >= 0 || isActiveHop,
                        forceLabel = forceLabel,
                        isFocused = isFocused,
                        badgeLabel = badgeLabel,
                        badgeColor = badgeColor,
                        priority = if (isFocused || isSrc || isDst || sPos >= 0 || rPos >= 0) 0 else if (isNeighbor || inPath) 1 else deviceLabelPriority(dev)
                    )
                    if (forceLabel) forcedMeta.add(meta) else normalMeta.add(meta)
                }

                // 6. Priority-Ordered Collision-Free Device Labels Pass (no per-frame string sorting; O(1) grid overlap checks)
                val totalLabelCandidates = forcedMeta.size + normalMeta.size
                for (i in 0 until totalLabelCandidates) {
                    val meta = if (i < forcedMeta.size) forcedMeta[i] else normalMeta[i - forcedMeta.size]
                    val dev = meta.dev
                    val shouldConsiderLabel = when {
                        meta.forceLabel -> true
                        hasFocus && !meta.isImportant -> false
                        !denseMap -> true
                        dev.isPassiveCabling() -> scale >= 1.05f
                        meta.priority <= 1 -> true // Routers, Firewalls, L3 Switches, Clouds, WLCs
                        meta.priority == 2 -> scale >= 0.36f // Switches, Servers, Wireless Routers
                        meta.priority == 3 -> scale >= 0.56f // APs, Hubs, Modems, Printers, Phones
                        else -> scale >= 0.72f // PCs, Laptops, Tablets, Smartphones
                    }
                    if (!shouldConsiderLabel) continue

                    val labelFontSp = when {
                        meta.isFocused -> 12f * scale.coerceIn(0.95f, 1.3f)
                        denseMap && meta.priority <= 1 -> 10.5f * scale.coerceIn(0.76f, 1.2f)
                        denseMap -> 9.8f * scale.coerceIn(0.70f, 1.15f)
                        else -> 11.2f * scale.coerceIn(0.82f, 1.24f)
                    }
                    val isBoldLabel = meta.priority <= 2 || meta.forceLabel
                    val labelColor = if (meta.isFocused) Color(0xFF92400E) else Color(0xFF0F172A).copy(alpha = if (dev.isPassiveCabling()) 0.78f else 0.96f)
                    val displayName = if (denseMap && scale < 0.75f && !meta.forceLabel && dev.name.length > 20) {
                        dev.name.take(18) + "…"
                    } else {
                        dev.name
                    }
                    val nameLayout = textCache.measure(
                        textMeasurer = textMeasurer,
                        text = displayName,
                        fontSizeSp = labelFontSp,
                        styleTag = if (isBoldLabel) 1 else 2,
                        color = labelColor
                    ) { qSp, col ->
                        TextStyle(
                            fontSize = qSp.sp,
                            fontWeight = if (isBoldLabel) FontWeight.Bold else FontWeight.SemiBold,
                            color = col
                        )
                    }
                    val padH = if (denseMap) 4f else 5f
                    val padV = if (denseMap) 1.5f else 2f
                    val pillW = nameLayout.size.width + padH * 2f
                    val pillH = nameLayout.size.height + padV * 2f
                    val gapY = 6f * scale.coerceIn(if (denseMap) 0.8f else 0.9f, 1.35f)
                    val pillMargin = 1.5f

                    val belowTL = Offset(meta.pos.x - pillW / 2f, meta.pos.y + meta.hh + gapY)
                    val aboveTL = Offset(meta.pos.x - pillW / 2f, meta.pos.y - meta.hh - gapY - pillH)
                    val belowRect = Rect(belowTL.x - pillMargin, belowTL.y - pillMargin, belowTL.x + pillW + pillMargin, belowTL.y + pillH + pillMargin)
                    val aboveRect = Rect(aboveTL.x - pillMargin, aboveTL.y - pillMargin, aboveTL.x + pillW + pillMargin, aboveTL.y + pillH + pillMargin)

                    val chosenTL: Offset
                    val chosenRect: Rect
                    when {
                        meta.forceLabel -> {
                            if (!labelGrid.hasOverlap(belowRect)) {
                                chosenTL = belowTL; chosenRect = belowRect
                            } else if (!labelGrid.hasOverlap(aboveRect)) {
                                chosenTL = aboveTL; chosenRect = aboveRect
                            } else {
                                chosenTL = belowTL; chosenRect = belowRect
                            }
                        }
                        !labelGrid.hasOverlap(belowRect) -> {
                            chosenTL = belowTL; chosenRect = belowRect
                        }
                        !labelGrid.hasOverlap(aboveRect) -> {
                            chosenTL = aboveTL; chosenRect = aboveRect
                        }
                        else -> continue
                    }

                    val pillBg = when {
                        meta.isFocused -> Color(0xFFFEF3C7).copy(alpha = 0.98f)
                        meta.priority <= 1 && denseMap -> Color.White.copy(alpha = 0.96f)
                        else -> Color.White.copy(alpha = 0.90f)
                    }
                    val pillBorder = when {
                        meta.isFocused -> Color(0xFFF59E0B)
                        meta.priority <= 1 && denseMap -> deviceCategoryAccent(dev.category).copy(alpha = 0.45f)
                        else -> Color(0xFFE2E8F0)
                    }

                    drawRoundRect(pillBg, chosenTL, Size(pillW, pillH), CornerRadius(4.5f, 4.5f))
                    drawRoundRect(
                        color = pillBorder,
                        topLeft = chosenTL,
                        size = Size(pillW, pillH),
                        cornerRadius = CornerRadius(4.5f, 4.5f),
                        style = Stroke(width = if (meta.isFocused) 1.4f else 0.75f)
                    )
                    drawText(nameLayout, topLeft = chosenTL + Offset(padH, padV))
                    labelGrid.add(chosenRect, heavy = true)

                    if (showModels && !dev.model.isNullOrBlank() && (!denseMap || scale >= 0.85f || meta.isFocused)) {
                        val modelLayout = textCache.measure(
                            textMeasurer = textMeasurer,
                            text = dev.model,
                            fontSizeSp = 8.8f * scale.coerceIn(0.75f, 1.1f),
                            styleTag = 3,
                            color = Color(0xFF64748B)
                        ) { qSp, col ->
                            TextStyle(fontSize = qSp.sp, fontFamily = FontFamily.Monospace, color = col)
                        }
                        val modelPos = Offset(meta.pos.x - modelLayout.size.width / 2f, chosenTL.y + pillH + 3f)
                        val modelRect = Rect(modelPos.x - 1f, modelPos.y - 1f, modelPos.x + modelLayout.size.width + 1f, modelPos.y + modelLayout.size.height + 1f)
                        if (meta.forceLabel || !labelGrid.hasOverlap(modelRect)) {
                            drawText(modelLayout, topLeft = modelPos)
                            labelGrid.add(modelRect, heavy = true)
                        }
                    }

                    // Compact SRC / DST / S1 / R1 badge above icon when ping overlay active
                    val badgeLabel = meta.badgeLabel
                    val badgeColor = meta.badgeColor
                    if (badgeLabel != null && badgeColor != null) {
                        val tagLayout = textCache.measure(
                            textMeasurer = textMeasurer,
                            text = badgeLabel,
                            fontSizeSp = 8.5f,
                            styleTag = 4,
                            color = Color.White
                        ) { qSp, col ->
                            TextStyle(fontSize = qSp.sp, fontWeight = FontWeight.ExtraBold, color = col)
                        }
                        val tagTL = Offset(meta.pos.x - tagLayout.size.width / 2f - 5f, meta.pos.y - meta.hh - tagLayout.size.height - 9f)
                        val tagSize = Size(tagLayout.size.width + 10f, tagLayout.size.height + 3f)
                        drawRoundRect(badgeColor, tagTL, tagSize, CornerRadius(5f, 5f))
                        drawText(tagLayout, topLeft = tagTL + Offset(5f, 1.5f))
                        labelGrid.add(Rect(tagTL.x - 2f, tagTL.y - 2f, tagTL.x + tagSize.width + 2f, tagTL.y + tagSize.height + 2f), heavy = true)
                    }
                }

                // 7. Port labels rendered cleanly above icons/cables with O(1) collision avoidance and dense-map cap
                val minPortScale = if (denseMap) 1.18f else 0.48f
                if (showPorts && scale >= minPortScale) {
                    val maxPortLabels = if (denseMap) 80 else 400
                    var drawnPortLabels = 0
                    val allowPassivePortLabels = !denseMap || scale >= 1.85f
                    // Pass A: active path / focused links always get priority
                    for (h in 0 until highlightedLinks.size) {
                        if (drawnPortLabels >= maxPortLabels) break
                        val (linkPos, p1, p2) = highlightedLinks[h]
                        val link = displayLinks[linkPos]
                        val fromDev = doc.devices.getOrNull(link.fromDeviceIndex) ?: continue
                        val toDev = doc.devices.getOrNull(link.toDeviceIndex) ?: continue
                        drawnPortLabels += drawPtLinkPortLabels(
                            doc = doc,
                            link = link,
                            fromDev = fromDev,
                            toDev = toDev,
                            p1 = p1,
                            p2 = p2,
                            scale = scale,
                            denseMap = denseMap,
                            strictNoOverlap = false,
                            textMeasurer = textMeasurer,
                            textCache = textCache,
                            labelGrid = labelGrid
                        )
                    }
                    // Pass B: non-overlapping labels on remaining visible links
                    for (linkPos in displayLinks.indices) {
                        if (drawnPortLabels >= maxPortLabels) break
                        if (hasFocus && displayLinks[linkPos].fromDeviceIndex != focusedDeviceIndex && displayLinks[linkPos].toDeviceIndex != focusedDeviceIndex) continue
                        if (inPathLinkFlags[linkPos]) continue
                        val link = displayLinks[linkPos]
                        val fromDev = doc.devices.getOrNull(link.fromDeviceIndex) ?: continue
                        val toDev = doc.devices.getOrNull(link.toDeviceIndex) ?: continue
                        if (!allowPassivePortLabels && (fromDev.isPassiveCabling() || toDev.isPassiveCabling())) continue
                        val wp1 = devicePositions[fromDev.index] ?: Offset(fromDev.x, fromDev.y)
                        val wp2 = devicePositions[toDev.index] ?: Offset(toDev.x, toDev.y)
                        val p1 = worldToScreen(wp1.x, wp1.y, scale, offset)
                        val p2 = worldToScreen(wp2.x, wp2.y, scale, offset)
                        if (!segmentIntersectsRect(p1, p2, viewMinX, viewMinY, viewMaxX, viewMaxY)) continue
                        drawnPortLabels += drawPtLinkPortLabels(
                            doc = doc,
                            link = link,
                            fromDev = fromDev,
                            toDev = toDev,
                            p1 = p1,
                            p2 = p2,
                            scale = scale,
                            denseMap = denseMap,
                            strictNoOverlap = denseMap,
                            textMeasurer = textMeasurer,
                            textCache = textCache,
                            labelGrid = labelGrid
                        )
                    }
                }

                // 8. Live animated ICMP PDU envelope(s) & outcome burst(s) (text & path cached)
                if (multiActive && multiFrame.active) {
                    for (env in multiFrame.envelopes) {
                        val wp1 = anyDevicePos(env.fromIdx) ?: continue
                        val wp2 = anyDevicePos(env.toIdx) ?: continue
                        val a = worldToScreen(wp1.x, wp1.y, scale, offset)
                        val b = worldToScreen(wp2.x, wp2.y, scale, offset)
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
                            textMeasurer = textMeasurer,
                            textCache = textCache,
                            scratchPath = drawScratch.path
                        )
                    }
                    for (burst in multiFrame.bursts) {
                        val wp = anyDevicePos(burst.deviceIdx) ?: continue
                        val bPos = worldToScreen(wp.x, wp.y, scale, offset)
                        drawPacketOutcomeBurst(
                            center = bPos,
                            progress = burst.progress,
                            kind = burst.kind,
                            label = burst.label,
                            scale = scale,
                            textMeasurer = textMeasurer,
                            textCache = textCache,
                            scratchPath = drawScratch.path
                        )
                    }
                } else if (pingFrame.active) {
                    val fromIdx = pingFrame.currentFromIdx
                    val toIdx = pingFrame.currentToIdx
                    if (fromIdx != null && toIdx != null) {
                        val wp1 = anyDevicePos(fromIdx)
                        val wp2 = anyDevicePos(toIdx)
                        if (wp1 != null && wp2 != null) {
                            val a = worldToScreen(wp1.x, wp1.y, scale, offset)
                            val b = worldToScreen(wp2.x, wp2.y, scale, offset)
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
                                textMeasurer = textMeasurer,
                                textCache = textCache,
                                scratchPath = drawScratch.path
                            )
                        }
                    }

                    val burstIdx = pingFrame.burstDeviceIdx
                    val burstKind = pingFrame.burstKind
                    if (burstIdx != null && burstKind != null) {
                        val wp = anyDevicePos(burstIdx)
                        if (wp != null) {
                            val bPos = worldToScreen(wp.x, wp.y, scale, offset)
                            drawPacketOutcomeBurst(
                                center = bPos,
                                progress = pingFrame.burstProgress,
                                kind = burstKind,
                                label = pingFrame.burstLabel,
                                scale = scale,
                                textMeasurer = textMeasurer,
                                textCache = textCache,
                                scratchPath = drawScratch.path
                            )
                        }
                    }
                }
            }

            // Floating Search Overlay
            androidx.compose.animation.AnimatedVisibility(
                visible = showSearch,
                modifier = Modifier.align(Alignment.TopCenter)
            ) {
                TopologySearchOverlay(
                    query = searchQuery,
                    matches = searchMatches,
                    onQueryChange = { searchQuery = it },
                    onSelectDevice = { dev ->
                        focusedDeviceIndex = dev.index
                        showSearch = false
                        val wp = devicePositions[dev.index] ?: Offset(dev.x, dev.y)
                        val targetScale = maxOf(scaleState.floatValue, if (denseMap) 1.25f else 1.15f)
                        animateCameraToWorld(wp.x, wp.y, targetScale)
                    },
                    onClose = {
                        showSearch = false
                        searchQuery = ""
                    }
                )
            }

            // Active Focus Chip (top-left, clears search highlight cleanly)
            val focusedDev = focusedDeviceIndex?.let { doc.devices.getOrNull(it) }
            if (!showSearch && focusedDev != null) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(
                            top = if (isWide && !showSearch) 62.dp else 8.dp,
                            start = 10.dp
                        )
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { onDeviceTap(focusedDev) }
                        .testTag("pt_topology_focus_chip"),
                    shape = RoundedCornerShape(12.dp),
                    color = Color(0xFFFEF3C7).copy(alpha = 0.96f),
                    shadowElevation = 4.dp,
                    border = BorderStroke(1.dp, Color(0xFFF59E0B))
                ) {
                    Row(
                        modifier = Modifier.padding(start = 10.dp, end = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .background(deviceCategoryAccent(focusedDev.category), CircleShape)
                        )
                        Text(
                            text = focusedDev.name,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF78350F),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 140.dp)
                        )
                        IconButton(
                            onClick = { focusedDeviceIndex = null }
                        ) {
                            Icon(
                                Icons.Rounded.Close,
                                contentDescription = "Clear focus",
                                modifier = Modifier.size(16.dp),
                                tint = Color(0xFF92400E)
                            )
                        }
                    }
                }
            }

            // Legend overlay
            if (showLegend && !showSearch) {
                val legendTop = when {
                    isWide && focusedDev != null -> 116.dp
                    isWide || focusedDev != null -> 62.dp
                    else -> 10.dp
                }
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(top = legendTop, start = 10.dp, end = 12.dp)
                        .widthIn(max = 250.dp),
                    shape = RoundedCornerShape(14.dp),
                    color = Color.White.copy(alpha = 0.96f),
                    shadowElevation = 6.dp,
                    border = BorderStroke(1.dp, Color(0xFFE2E8F0))
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Text("Topology Legend", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = Color(0xFF14202B))
                        LegendRow(Color(0xFF0284C7), "Router", isDot = true)
                        LegendRow(Color(0xFF0D9488), "L3 Switch / Multilayer", isDot = true)
                        LegendRow(Color(0xFF1D4ED8), "Switch (L2)", isDot = true)
                        LegendRow(Color(0xFFDC2626), "Firewall / ASA", isDot = true)
                        LegendRow(Color(0xFF7C3AED), "Server", isDot = true)
                        LegendRow(Color(0xFF334155), "Solid — Straight-Through")
                        LegendRow(Color(0xFF334155), "Dashed — Cross-Over / Wi-Fi")
                        LegendRow(Color(0xFFDC2626), "Red Zigzag — Serial Link")
                        LegendRow(Color(0xFF0284C7), "Cyan Curve — Console")
                        LegendRow(Color(0xFFEA580C), "Orange — Fiber Optic")
                        Text(
                            "Zoom in for host names & ports. Tap Find to jump.",
                            fontSize = 10.5.sp,
                            color = Color(0xFF5A6B7B)
                        )
                    }
                }
            }

            // Compact zoom bar (-, Fit, +): TopStart in wide/landscape (away from minimap), TopEnd in portrait
            if (!showSearch) {
                Surface(
                    modifier = Modifier
                        .align(if (isWide) Alignment.TopStart else Alignment.TopEnd)
                        .padding(
                            top = 8.dp,
                            start = if (isWide) 10.dp else 0.dp,
                            end = if (isWide) 0.dp else 10.dp
                        ),
                    shape = RoundedCornerShape(14.dp),
                    color = Color.White.copy(alpha = 0.94f),
                    shadowElevation = 4.dp,
                    border = BorderStroke(1.dp, Color(0xFFE2E8F0))
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = {
                                val center = Offset(canvasSize.width / 2f, canvasSize.height / 2f)
                                val curScale = scaleState.floatValue
                                val newScale = (curScale / 1.35f).coerceIn(0.18f, 8.0f)
                                offsetState.value = center - (center - offsetState.value) * (newScale / curScale)
                                scaleState.floatValue = newScale
                            },
                            modifier = Modifier.testTag("pt_zoom_out")
                        ) {
                            Icon(Icons.Rounded.Remove, contentDescription = "Zoom out", tint = Color(0xFF14202B))
                        }
                        Box(Modifier.width(1.dp).height(20.dp).background(Color(0xFFE2E8F0)))
                        IconButton(
                            onClick = { fitToScreen(canvasSize) },
                            modifier = Modifier.testTag("pt_zoom_fit")
                        ) {
                            Icon(Icons.Rounded.FitScreen, contentDescription = "Fit topology", tint = Color(0xFF2563EB))
                        }
                        Box(Modifier.width(1.dp).height(20.dp).background(Color(0xFFE2E8F0)))
                        IconButton(
                            onClick = {
                                val center = Offset(canvasSize.width / 2f, canvasSize.height / 2f)
                                val curScale = scaleState.floatValue
                                val newScale = (curScale * 1.35f).coerceIn(0.18f, 8.0f)
                                offsetState.value = center - (center - offsetState.value) * (newScale / curScale)
                                scaleState.floatValue = newScale
                            },
                            modifier = Modifier.testTag("pt_zoom_in")
                        ) {
                            Icon(Icons.Rounded.Add, contentDescription = "Zoom in", tint = Color(0xFF14202B))
                        }
                    }
                }
            }

            // Active Multi Ping HUD, Single Ping HUD, or concise bottom HUD + interactive Minimap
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
                        onRetryBestEffort = if (!bestEffort && connectivityResult.supportsBestEffortRetry()) {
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
                    val showMinimap by remember(denseMap, canShowCompactMinimap) {
                        derivedStateOf {
                            canShowCompactMinimap && denseMap && scaleState.floatValue > fitScaleRefState.floatValue * 1.15f
                        }
                    }
                    val zoomPct by remember {
                        derivedStateOf { (scaleState.floatValue * 100f).roundToInt() }
                    }
                    // Bottom-left crisp, single-line status pill (tap toggles power racks if present)
                    Surface(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(
                                start = 10.dp,
                                bottom = if (compactLandscape) 6.dp else 10.dp,
                                end = if (showMinimap) (if (compactLandscape) 108.dp else 136.dp) else 10.dp
                            )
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
                        shadowElevation = 2.dp,
                        border = BorderStroke(1.dp, Color(0xFFE2E8F0))
                    ) {
                        val parts = buildList {
                            add("${visibleDevices.size} devices")
                            if (hiddenCablingCount > 0) add("+$hiddenCablingCount cabl.")
                            if (hiddenRackCount > 0) add("+$hiddenRackCount rack")
                            else if (totalRackCount > 0) add("racks on")
                            add("${displayLinks.size} links")
                            add("$zoomPct%")
                        }
                        Text(
                            text = parts.joinToString(" · "),
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = Color(0xFF334155),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    // Bottom-right interactive minimap when zoomed into a dense topology
                    if (showMinimap) {
                        TopologyMinimap(
                            devices = visibleDevices,
                            displayLinks = displayLinks,
                            positions = devicePositions,
                            bounds = bounds,
                            canvasSize = canvasSize,
                            scaleProvider = { scaleState.floatValue },
                            offsetProvider = { offsetState.value },
                            focusedDeviceIndex = focusedDeviceIndex,
                            pathDeviceIndices = pathDevSet,
                            compact = compactLandscape,
                            onJumpToWorld = { wx, wy ->
                                if (canvasSize.width > 0 && canvasSize.height > 0) {
                                    val curScale = scaleState.floatValue
                                    offsetState.value = Offset(
                                        canvasSize.width / 2f - wx * curScale,
                                        canvasSize.height / 2f - wy * curScale
                                    )
                                }
                            },
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(end = 10.dp, bottom = if (compactLandscape) 6.dp else 10.dp)
                        )
                    }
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
                        launchMultiPing(
                            senders = multiSenders.toList(),
                            receivers = multiReceivers.toList(),
                            useBestEffort = true,
                            clearOverlayFirst = false
                        )
                    } else {
                        onRetryBestEffort?.invoke()
                    }
                }
            } else null,
            onDismiss = { diagnosticDialogResult = null }
        )
    }
}

private data class DeviceScreenMeta(
    val dev: PtDevice,
    val pos: Offset,
    val r: Float,
    val hw: Float,
    val hh: Float,
    val dimAlpha: Float,
    val isImportant: Boolean,
    val forceLabel: Boolean,
    val isFocused: Boolean,
    val badgeLabel: String?,
    val badgeColor: Color?,
    val priority: Int
)

private fun isPathHalo(
    inPath: Boolean,
    isSrc: Boolean,
    isDst: Boolean,
    sPos: Int,
    rPos: Int,
    isActiveHop: Boolean
): Boolean = inPath || isSrc || isDst || sPos >= 0 || rPos >= 0 || isActiveHop

@Composable
private fun TopologyToggleChip(
    label: String,
    selected: Boolean,
    testTag: String? = null,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .let { if (testTag != null) it.testTag(testTag) else it },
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
            Box(Modifier.size(9.dp).background(color, CircleShape))
        }
        Text(label, fontSize = 11.sp, color = Color(0xFF334155))
    }
}

private fun countUnlinkedPowerRacks(doc: PtDocument): Int {
    val linked = mutableSetOf<Int>()
    for (l in doc.links) {
        linked.add(l.fromDeviceIndex)
        linked.add(l.toDeviceIndex)
    }
    return doc.devices.count { it.isPowerRack() && it.index !in linked }
}

private fun computeVisibleDevices(
    doc: PtDocument,
    includePowerRacks: Boolean,
    includePassiveCabling: Boolean
): List<PtDevice> {
    if (doc.devices.isEmpty()) return emptyList()
    val linkedIndices = mutableSetOf<Int>()
    for (link in doc.links) {
        linkedIndices.add(link.fromDeviceIndex)
        linkedIndices.add(link.toDeviceIndex)
    }
    val filtered = doc.devices.filterNot { d ->
        (!includePowerRacks && d.isPowerRack() && d.index !in linkedIndices) ||
            (!includePassiveCabling && d.isPassiveCabling())
    }
    return filtered.ifEmpty { doc.devices }
}

private fun computeBounds(
    doc: PtDocument,
    devices: List<PtDevice>,
    positions: Map<Int, Offset>
): TopologyBounds {
    if (devices.isEmpty()) return TopologyBounds(0f, 0f, 600f, 400f)
    var minX = Float.MAX_VALUE
    var minY = Float.MAX_VALUE
    var maxX = -Float.MAX_VALUE
    var maxY = -Float.MAX_VALUE
    val dense = devices.size > 18
    for (d in devices) {
        val pos = positions[d.index] ?: Offset(d.x, d.y)
        val namePad = if (dense) 54f else maxOf(80f, d.name.length * 6.2f)
        minX = minOf(minX, pos.x - namePad)
        minY = minOf(minY, pos.y - if (dense) 54f else 78f)
        maxX = maxOf(maxX, pos.x + namePad)
        maxY = maxOf(maxY, pos.y + if (dense) 64f else 98f)
    }
    val devMinX = minX
    val devMinY = minY
    val devMaxX = maxX
    val devMaxY = maxY
    val spanMargin = 280f
    for (n in doc.notes) {
        if (n.x < devMinX - spanMargin || n.x > devMaxX + spanMargin ||
            n.y < devMinY - spanMargin || n.y > devMaxY + spanMargin
        ) continue
        minX = minOf(minX, n.x - 16f)
        minY = minOf(minY, n.y - 16f)
        maxX = maxOf(maxX, n.x + 120f)
        maxY = maxOf(maxY, n.y + 44f)
    }
    return TopologyBounds(minX, minY, maxX, maxY)
}

private fun worldToScreen(wx: Float, wy: Float, scale: Float, offset: Offset): Offset =
    Offset(wx * scale + offset.x, wy * scale + offset.y)

private fun DrawScope.drawWorldGrid(
    scale: Float,
    offset: Offset,
    canvasSize: Size,
    points: MutableList<Offset>
) {
    val step = 50f * scale
    if (step < 14f) return
    points.clear()
    var x = offset.x % step
    if (x < 0f) x += step
    while (x < canvasSize.width) {
        var y = offset.y % step
        if (y < 0f) y += step
        while (y < canvasSize.height) {
            points.add(Offset(x, y))
            y += step
        }
        x += step
    }
    if (points.isNotEmpty()) {
        drawPoints(
            points = points,
            pointMode = PointMode.Points,
            color = Color(0xFFCBD5E1).copy(alpha = 0.65f),
            strokeWidth = 2.6f,
            cap = StrokeCap.Round
        )
    }
}

private fun DrawScope.drawPtShape(
    shape: PtShape,
    p1: Offset,
    p2: Offset,
    strokeColor: Color,
    fillColor: Color?,
    scale: Float
) {
    when (shape.kind) {
        PtShapeKind.LINE -> drawLine(strokeColor, p1, p2, strokeWidth = maxOf(1.2f, 1.8f * scale))
        PtShapeKind.RECTANGLE -> {
            val topLeft = Offset(minOf(p1.x, p2.x), minOf(p1.y, p2.y))
            val sz = Size(kotlin.math.abs(p2.x - p1.x), kotlin.math.abs(p2.y - p1.y))
            if (fillColor != null) drawRect(fillColor.copy(alpha = 0.22f), topLeft, sz)
            drawRect(strokeColor, topLeft, sz, style = Stroke(width = maxOf(1.1f, 1.4f * scale)))
        }
        PtShapeKind.ELLIPSE -> {
            val topLeft = Offset(minOf(p1.x, p2.x), minOf(p1.y, p2.y))
            val sz = Size(kotlin.math.abs(p2.x - p1.x), kotlin.math.abs(p2.y - p1.y))
            if (fillColor != null) drawOval(fillColor.copy(alpha = 0.22f), topLeft, sz)
            drawOval(strokeColor, topLeft, sz, style = Stroke(width = maxOf(1.1f, 1.4f * scale)))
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
    link: TopologyDisplayLink,
    fromDev: PtDevice,
    toDev: PtDevice,
    p1: Offset,
    p2: Offset,
    scale: Float,
    denseMap: Boolean,
    linkStatus: LinkCheckStatus?,
    inCheckPath: Boolean,
    isFocusedEdge: Boolean,
    dimFactor: Float,
    parallelSlot: Float = 0f,
    endpointUp: Boolean,
    scratch: TopologyDrawScratch
) {
    val dx = p2.x - p1.x
    val dy = p2.y - p1.y
    val dist = hypot(dx, dy)
    if (dist < 1f) return

    val isConsole = link.cableType == PtCableType.CONSOLE
    val denseAlpha = when {
        inCheckPath || isFocusedEdge -> 1f
        !denseMap -> 0.92f
        scale < 0.42f -> 0.28f
        scale < 0.78f -> 0.42f
        else -> 0.62f
    } * dimFactor

    val rawColor = when {
        inCheckPath && linkStatus == LinkCheckStatus.PATH_OK -> Color(0xFF16A34A)
        inCheckPath && linkStatus == LinkCheckStatus.PATH_FAIL -> Color(0xFFDC2626)
        inCheckPath && linkStatus == LinkCheckStatus.PATH_UNCERTAIN -> Color(0xFFD97706)
        isFocusedEdge -> Color(0xFFF59E0B)
        linkStatus == LinkCheckStatus.LINK_DOWN -> Color(0xFFEF4444)
        link.cableType == PtCableType.SERIAL -> Color(0xFFDC2626)
        link.cableType == PtCableType.CONSOLE -> Color(0xFF0284C7)
        link.cableType == PtCableType.FIBER -> Color(0xFFEA580C)
        link.cableType == PtCableType.WIRELESS -> Color(0xFF7C3AED)
        denseMap -> Color(0xFF64748B)
        else -> Color(0xFF334155)
    }
    val baseColor = rawColor.copy(alpha = (rawColor.alpha * denseAlpha).coerceIn(0.06f, 1f))

    val baseStroke = when {
        inCheckPath -> 4.2f
        isFocusedEdge -> 3.0f
        denseMap && scale < 0.6f -> 1.25f
        denseMap -> 1.55f
        else -> 2.15f
    }
    val strokeW = baseStroke * scale.coerceIn(if (denseMap) 0.72f else 0.75f, 1.75f)
    val fanScale = scale.coerceIn(0.65f, 1.35f)
    val maxFanOffset = 68f * fanScale
    val curveOffset = (parallelSlot * 14f * fanScale).coerceIn(-maxFanOffset, maxFanOffset)
    val nx = -dy / dist
    val ny = dx / dist
    val midX = (p1.x + p2.x) * 0.5f
    val midY = (p1.y + p2.y) * 0.5f
    val ctrlX = midX + nx * curveOffset
    val ctrlY = midY + ny * curveOffset
    val path = scratch.path

    if (inCheckPath || isFocusedEdge) {
        if (kotlin.math.abs(curveOffset) > 1f) {
            path.rewind()
            path.moveTo(p1.x, p1.y)
            path.quadraticTo(ctrlX, ctrlY, p2.x, p2.y)
            drawPath(path, rawColor.copy(alpha = 0.22f), style = Stroke(width = strokeW * 2.6f, cap = StrokeCap.Round))
        } else {
            drawLine(
                color = rawColor.copy(alpha = 0.22f),
                start = p1,
                end = p2,
                strokeWidth = strokeW * 2.6f,
                cap = StrokeCap.Round
            )
        }
    }

    when {
        link.cableType == PtCableType.SERIAL -> {
            val ux = dx / dist
            val uy = dy / dist
            val zigHalf = minOf(dist * 0.14f, 16f * scale)
            val amp = 7f * scale
            val cMidX = midX + nx * curveOffset * 0.5f
            val cMidY = midY + ny * curveOffset * 0.5f
            path.rewind()
            path.moveTo(p1.x, p1.y)
            path.lineTo(cMidX - ux * zigHalf, cMidY - uy * zigHalf)
            path.lineTo(cMidX - ux * (zigHalf * 0.25f) + nx * amp, cMidY - uy * (zigHalf * 0.25f) + ny * amp)
            path.lineTo(cMidX + ux * (zigHalf * 0.25f) - nx * amp, cMidY + uy * (zigHalf * 0.25f) - ny * amp)
            path.lineTo(cMidX + ux * zigHalf, cMidY + uy * zigHalf)
            path.lineTo(p2.x, p2.y)
            drawPath(path, baseColor, style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        isConsole -> {
            val cAmp = 26f * scale + curveOffset
            path.rewind()
            path.moveTo(p1.x, p1.y)
            path.quadraticTo(midX + nx * cAmp, midY + ny * cAmp, p2.x, p2.y)
            drawPath(path, baseColor, style = Stroke(width = strokeW * 0.85f, cap = StrokeCap.Round))
        }
        kotlin.math.abs(curveOffset) > 1f -> {
            val effect = if (link.cableType == PtCableType.CROSSOVER || link.cableType == PtCableType.WIRELESS) {
                scratch.dashEffect(8f * scale.coerceIn(0.6f, 1.8f))
            } else null
            path.rewind()
            path.moveTo(p1.x, p1.y)
            path.quadraticTo(ctrlX, ctrlY, p2.x, p2.y)
            drawPath(path, baseColor, style = Stroke(width = strokeW, cap = StrokeCap.Round, pathEffect = effect))
        }
        link.cableType == PtCableType.CROSSOVER || link.cableType == PtCableType.WIRELESS -> {
            drawLine(
                color = baseColor,
                start = p1,
                end = p2,
                strokeWidth = strokeW,
                pathEffect = scratch.dashEffect(8f * scale.coerceIn(0.6f, 1.8f))
            )
        }
        else -> {
            drawLine(color = baseColor, start = p1, end = p2, strokeWidth = strokeW, cap = StrokeCap.Round)
        }
    }

    // Status triangles only when legible (avoid green-dot noise on zoomed-out 172-device views)
    val showMarkers = !isConsole && (inCheckPath || isFocusedEdge || !denseMap || scale >= 0.90f)
    if (!showMarkers) return

    val ux = dx / dist
    val uy = dy / dist
    val r1 = deviceEffectiveRadius(fromDev, scale, denseMap)
    val r2 = deviceEffectiveRadius(toDev, scale, denseMap)
    val (hw1, hh1) = deviceVisualHalfExtent(fromDev, r1)
    val (hw2, hh2) = deviceVisualHalfExtent(toDev, r2)
    val off1 = maxOf(kotlin.math.abs(ux) * hw1 + kotlin.math.abs(uy) * hh1, r1 * 0.85f) + 5f
    val off2 = maxOf(kotlin.math.abs(ux) * hw2 + kotlin.math.abs(uy) * hh2, r2 * 0.85f) + 5f
    if (dist > off1 + off2 + 12f) {
        val triSize = 4.4f * scale.coerceIn(if (denseMap) 0.56f else 0.75f, 1.3f)
        val t1 = (off1 / dist).coerceIn(0f, 0.45f)
        val t2 = (1f - off2 / dist).coerceIn(0.55f, 1f)
        val mt1 = 1f - t1
        val q1 = Offset(
            mt1 * mt1 * p1.x + 2f * mt1 * t1 * ctrlX + t1 * t1 * p2.x,
            mt1 * mt1 * p1.y + 2f * mt1 * t1 * ctrlY + t1 * t1 * p2.y
        )
        val mt2 = 1f - t2
        val q2 = Offset(
            mt2 * mt2 * p1.x + 2f * mt2 * t2 * ctrlX + t2 * t2 * p2.x,
            mt2 * mt2 * p1.y + 2f * mt2 * t2 * ctrlY + t2 * t2 * p2.y
        )
        drawStatusTriangle(q1, endpointUp, triSize, dimFactor, path)
        drawStatusTriangle(q2, endpointUp, triSize, dimFactor, path)
    }
}

private val PORT_ALONG_STEPS = floatArrayOf(0f, 14f, 28f, 42f, 58f, 76f)
private val PORT_SIDE_STEPS = floatArrayOf(1f, -1f, 0f, 2f, -2f)

private fun DrawScope.drawPtLinkPortLabels(
    doc: PtDocument,
    link: TopologyDisplayLink,
    fromDev: PtDevice,
    toDev: PtDevice,
    p1: Offset,
    p2: Offset,
    scale: Float,
    denseMap: Boolean,
    strictNoOverlap: Boolean,
    textMeasurer: TextMeasurer,
    textCache: TopologyTextCache,
    labelGrid: SpatialRectIndex
): Int {
    val dx = p2.x - p1.x
    val dy = p2.y - p1.y
    val dist = hypot(dx, dy)
    if (dist < 42f) return 0
    val r1 = deviceEffectiveRadius(fromDev, scale, denseMap)
    val r2 = deviceEffectiveRadius(toDev, scale, denseMap)
    val (hw1, hh1) = deviceVisualHalfExtent(fromDev, r1)
    val (hw2, hh2) = deviceVisualHalfExtent(toDev, r2)
    val ux = dx / dist
    val uy = dy / dist
    val isConsole = link.cableType == PtCableType.CONSOLE

    val fontSizeSp = 8.2f * scale.coerceIn(0.80f, 1.15f)
    val labelColor = if (isConsole) Color(0xFF0369A1) else Color(0xFF1E293B)
    val styleTag = if (isConsole) 11 else 10
    val pillBg = if (isConsole) Color(0xFFE0F2FE).copy(alpha = 0.94f) else Color.White.copy(alpha = 0.96f)
    val pillEdge = if (isConsole) Color(0xFF7DD3FC) else Color(0xFFCBD5E1)

    val m1 = textCache.measure(textMeasurer, doc.abbreviatedPort(link.fromPort), fontSizeSp, styleTag, labelColor) { qSp, col ->
        TextStyle(fontSize = qSp.sp, fontFamily = FontFamily.SansSerif, color = col, fontWeight = FontWeight.SemiBold, letterSpacing = 0.05.sp)
    }
    val m2 = textCache.measure(textMeasurer, doc.abbreviatedPort(link.toPort), fontSizeSp, styleTag, labelColor) { qSp, col ->
        TextStyle(fontSize = qSp.sp, fontFamily = FontFamily.SansSerif, color = col, fontWeight = FontWeight.SemiBold, letterSpacing = 0.05.sp)
    }

    val clampedClearScale = scale.coerceIn(0.8f, 1.2f)
    val baseClear1 = maxOf(kotlin.math.abs(ux) * hw1 + kotlin.math.abs(uy) * hh1, r1) +
        (if (uy > 0.25f) 26f else 12f) * clampedClearScale
    val baseClear2 = maxOf(kotlin.math.abs(ux) * hw2 + kotlin.math.abs(uy) * hh2, r2) +
        (if (uy < -0.25f) 26f else 12f) * clampedClearScale
    val midGuard = dist * 0.48f

    val normalBase = if (isConsole) 14f * clampedClearScale else 10f * scale.coerceIn(0.8f, 1.18f)
    val perpX = -uy
    val perpY = ux
    val alongScale = scale.coerceIn(0.75f, 1.15f)

    fun placeLabel(anchor: Offset, dirX: Float, dirY: Float, baseClear: Float, layout: androidx.compose.ui.text.TextLayoutResult): Int {
        val boxW = layout.size.width + 5f
        val boxH = layout.size.height + 2.5f
        val pad = 3.5f
        val isNearVertical = kotlin.math.abs(dirY) > 0.65f
        val lateralBase = if (isNearVertical) maxOf(normalBase, boxW * 0.5f + 5f) else normalBase

        var bestTL: Offset? = null
        var bestRect: Rect? = null
        var bestScore = Float.MAX_VALUE

        for (alongAdd in PORT_ALONG_STEPS) {
            val clear = (baseClear + alongAdd * alongScale).coerceAtMost(midGuard)
            if (clear < 12f || clear > midGuard) continue
            for (side in PORT_SIDE_STEPS) {
                val nShift = lateralBase * side
                val cx = anchor.x + dirX * clear + perpX * nShift
                val cy = anchor.y + dirY * clear + perpY * nShift
                val boxTL = Offset(cx - boxW / 2f, cy - boxH / 2f)
                val rect = Rect(boxTL.x - pad, boxTL.y - pad, boxTL.x + boxW + pad, boxTL.y + boxH + pad)
                val score = labelGrid.overlapPenalty(rect)
                if (score == 0f) {
                    labelGrid.add(rect, heavy = false)
                    drawRoundRect(pillBg, boxTL, Size(boxW, boxH), CornerRadius(4f, 4f))
                    drawRoundRect(pillEdge, boxTL, Size(boxW, boxH), CornerRadius(4f, 4f), style = Stroke(width = 0.8f))
                    drawText(layout, topLeft = boxTL + Offset(2.5f, 1.25f))
                    return 1
                }
                if (!strictNoOverlap && score < bestScore) {
                    bestScore = score
                    bestTL = boxTL
                    bestRect = rect
                }
            }
        }
        if (!strictNoOverlap && bestTL != null && bestRect != null && (!denseMap || bestScore < 40f)) {
            labelGrid.add(bestRect, heavy = false)
            drawRoundRect(pillBg, bestTL, Size(boxW, boxH), CornerRadius(4f, 4f))
            drawRoundRect(pillEdge, bestTL, Size(boxW, boxH), CornerRadius(4f, 4f), style = Stroke(width = 0.8f))
            drawText(layout, topLeft = bestTL + Offset(2.5f, 1.25f))
            return 1
        }
        return 0
    }

    return placeLabel(p1, ux, uy, minOf(baseClear1, midGuard), m1) +
        placeLabel(p2, -ux, -uy, minOf(baseClear2, midGuard), m2)
}

private fun DrawScope.drawStatusTriangle(
    center: Offset,
    isUp: Boolean,
    r: Float,
    alpha: Float,
    path: Path
) {
    val color = (if (isUp) Color(0xFF16A34A) else Color(0xFFDC2626)).copy(alpha = alpha)
    path.rewind()
    if (isUp) {
        path.moveTo(center.x, center.y - r)
        path.lineTo(center.x - r, center.y + r * 0.8f)
        path.lineTo(center.x + r, center.y + r * 0.8f)
    } else {
        path.moveTo(center.x, center.y + r)
        path.lineTo(center.x - r, center.y - r * 0.8f)
        path.lineTo(center.x + r, center.y - r * 0.8f)
    }
    path.close()
    drawPath(path, color)
}

private fun DrawScope.drawPtNote(
    note: PtNote,
    pos: Offset,
    scale: Float,
    textMeasurer: TextMeasurer,
    textCache: TopologyTextCache,
    denseMap: Boolean = false
) {
    if (scale < if (denseMap) 0.62f else 0.25f) return
    val fontSizeSp = (if (denseMap) 8.5f else 10.5f) * scale.coerceIn(if (denseMap) 0.72f else 0.75f, 1.2f)
    val noteColor = Color(0xFF1E293B).copy(alpha = if (denseMap) 0.74f else 1f)
    val maxChars = if (denseMap) 44 else 120
    val padX = if (denseMap) 3.5f else 6f
    val padY = if (denseMap) 2f else 4f
    val layout = textCache.measure(textMeasurer, note.text.take(maxChars), fontSizeSp, 20, noteColor) { qSp, col ->
        TextStyle(fontSize = qSp.sp, color = col, fontWeight = FontWeight.Normal)
    }
    drawRoundRect(
        color = Color(0xFFFEF9C3).copy(alpha = if (denseMap) 0.56f else 0.9f),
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
