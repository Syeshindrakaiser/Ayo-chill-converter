package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.packettracer.*
import kotlin.math.floor
import kotlin.math.hypot

/** Represents a rendered edge on the canvas (either a real link or a collapsed pass-through across passive cabling). */
internal data class TopologyDisplayLink(
    val fromDeviceIndex: Int,
    val toDeviceIndex: Int,
    val cableType: PtCableType,
    val functional: Boolean,
    val sourceLinkIndices: List<Int>,
    val fromPort: String,
    val toPort: String,
    val isPassThrough: Boolean = false
)

internal data class TopologyBounds(
    val minX: Float,
    val minY: Float,
    val maxX: Float,
    val maxY: Float
)

/** Distinct, legible category accent used in minimap dots, search chips, and priority styling. */
internal fun deviceCategoryAccent(category: PtDeviceCategory): Color = when (category) {
    PtDeviceCategory.ROUTER -> Color(0xFF0284C7)
    PtDeviceCategory.MULTILAYER_SWITCH -> Color(0xFF0D9488)
    PtDeviceCategory.SWITCH -> Color(0xFF1D4ED8)
    PtDeviceCategory.FIREWALL -> Color(0xFFDC2626)
    PtDeviceCategory.SERVER -> Color(0xFF7C3AED)
    PtDeviceCategory.CLOUD -> Color(0xFF38BDF8)
    PtDeviceCategory.WLC -> Color(0xFF0891B2)
    PtDeviceCategory.CONTROLLER -> Color(0xFF4F46E5)
    PtDeviceCategory.CELL_TOWER -> Color(0xFF0369A1)
    PtDeviceCategory.WIRELESS_ROUTER, PtDeviceCategory.ACCESS_POINT -> Color(0xFF0E8A5F)
    PtDeviceCategory.IOT -> Color(0xFF059669)
    PtDeviceCategory.MEDIA_CONVERTER -> Color(0xFF0F766E)
    PtDeviceCategory.TV, PtDeviceCategory.CAMERA -> Color(0xFF475569)
    PtDeviceCategory.PATCH_PANEL, PtDeviceCategory.WALL_MOUNT, PtDeviceCategory.POWER_PDU -> Color(0xFF94A3B8)
    PtDeviceCategory.PC, PtDeviceCategory.LAPTOP, PtDeviceCategory.TABLET, PtDeviceCategory.SMARTPHONE -> Color(0xFF334155)
    else -> Color(0xFF64748B)
}

/**
 * Label placement priority (lower number = placed first and kept visible when zoomed out).
 * Core infrastructure and active/focused devices stay crisp while passive cabling & end hosts yield gracefully.
 */
internal fun deviceLabelPriority(dev: PtDevice): Int = when {
    dev.isPassiveCabling() || dev.category == PtDeviceCategory.POWER_PDU -> 5
    dev.category in setOf(
        PtDeviceCategory.ROUTER,
        PtDeviceCategory.FIREWALL,
        PtDeviceCategory.MULTILAYER_SWITCH,
        PtDeviceCategory.CLOUD,
        PtDeviceCategory.WLC,
        PtDeviceCategory.CONTROLLER
    ) -> 1
    dev.category in setOf(
        PtDeviceCategory.SWITCH,
        PtDeviceCategory.SERVER,
        PtDeviceCategory.WIRELESS_ROUTER,
        PtDeviceCategory.CELL_TOWER
    ) -> 2
    dev.category in setOf(
        PtDeviceCategory.ACCESS_POINT,
        PtDeviceCategory.HUB,
        PtDeviceCategory.MODEM,
        PtDeviceCategory.PRINTER,
        PtDeviceCategory.IP_PHONE,
        PtDeviceCategory.MEDIA_CONVERTER,
        PtDeviceCategory.TV,
        PtDeviceCategory.CAMERA,
        PtDeviceCategory.IOT
    ) -> 3
    else -> 4
}

/**
 * Builds the list of edges to draw. When passive cabling (Patch Panels / Wall Mounts) is hidden,
 * walks across chains of passive nodes so active endpoints remain cleanly connected by pass-through lines.
 */
internal fun computeDisplayLinks(
    doc: PtDocument,
    hiddenDeviceIndices: Set<Int>
): List<TopologyDisplayLink> {
    if (hiddenDeviceIndices.isEmpty()) {
        return doc.links.map {
            TopologyDisplayLink(
                fromDeviceIndex = it.fromDeviceIndex,
                toDeviceIndex = it.toDeviceIndex,
                cableType = it.cableType,
                functional = it.functional,
                sourceLinkIndices = listOf(it.index),
                fromPort = it.fromPort,
                toPort = it.toPort,
                isPassThrough = false
            )
        }
    }

    val passiveHidden = hiddenDeviceIndices.filter { idx ->
        doc.devices.getOrNull(idx)?.isPassiveCabling() == true
    }.toSet()

    val adj = mutableMapOf<Int, MutableList<PtLink>>()
    for (l in doc.links) {
        adj.getOrPut(l.fromDeviceIndex) { mutableListOf() }.add(l)
        adj.getOrPut(l.toDeviceIndex) { mutableListOf() }.add(l)
    }

    val result = mutableListOf<TopologyDisplayLink>()
    val seenPairs = mutableSetOf<Long>()

    fun pairKey(a: Int, b: Int): Long {
        val lo = minOf(a, b).toLong()
        val hi = maxOf(a, b).toLong()
        return (lo shl 32) or (hi and 0xFFFFFFFFL)
    }

    for (l in doc.links) {
        val fromHidden = l.fromDeviceIndex in hiddenDeviceIndices
        val toHidden = l.toDeviceIndex in hiddenDeviceIndices
        if (!fromHidden && !toHidden) {
            result.add(
                TopologyDisplayLink(
                    fromDeviceIndex = l.fromDeviceIndex,
                    toDeviceIndex = l.toDeviceIndex,
                    cableType = l.cableType,
                    functional = l.functional,
                    sourceLinkIndices = listOf(l.index),
                    fromPort = l.fromPort,
                    toPort = l.toPort,
                    isPassThrough = false
                )
            )
            seenPairs.add(pairKey(l.fromDeviceIndex, l.toDeviceIndex))
            continue
        }

        // Only expand pass-through chains starting from a visible endpoint entering a hidden passive node
        val visibleStart: Int
        val firstHidden: Int
        val startPort: String
        if (!fromHidden && toHidden && l.toDeviceIndex in passiveHidden) {
            visibleStart = l.fromDeviceIndex
            firstHidden = l.toDeviceIndex
            startPort = l.fromPort
        } else if (!toHidden && fromHidden && l.fromDeviceIndex in passiveHidden) {
            visibleStart = l.toDeviceIndex
            firstHidden = l.fromDeviceIndex
            startPort = l.toPort
        } else {
            continue
        }

        // Short bounded BFS across passive cabling nodes only
        data class WalkState(
            val node: Int,
            val linkIndices: List<Int>,
            val allUp: Boolean,
            val cableType: PtCableType
        )
        val visited = mutableSetOf(visibleStart, firstHidden)
        val queue = ArrayDeque<WalkState>()
        queue.add(WalkState(firstHidden, listOf(l.index), l.functional, l.cableType))
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            if (cur.linkIndices.size > 6) continue
            // A jack or panel port only passes through to the port with the same number
            val via = doc.links.first { it.index == cur.linkIndices.last() }
            val entryPort = if (via.toDeviceIndex == cur.node) via.toPort else via.fromPort
            fun portNo(p: String) = p.takeLastWhile { it.isDigit() }
            val others = adj[cur.node].orEmpty().filter { it.index != via.index }
            val paired = others.filter {
                val p = if (it.fromDeviceIndex == cur.node) it.fromPort else it.toPort
                portNo(p).isNotEmpty() && portNo(p) == portNo(entryPort)
            }
            for (nextLink in paired.ifEmpty { if (others.size == 1) others else emptyList() }) {
                val neighbor = if (nextLink.fromDeviceIndex == cur.node) nextLink.toDeviceIndex else nextLink.fromDeviceIndex
                val neighborPort = if (nextLink.fromDeviceIndex == cur.node) nextLink.toPort else nextLink.fromPort
                if (neighbor == visibleStart) continue
                val nextIndices = cur.linkIndices + nextLink.index
                val nextUp = cur.allUp && nextLink.functional
                val nextCable = if (cur.cableType == PtCableType.FIBER || nextLink.cableType == PtCableType.FIBER) {
                    PtCableType.FIBER
                } else {
                    cur.cableType
                }
                if (neighbor !in hiddenDeviceIndices) {
                    val key = pairKey(visibleStart, neighbor)
                    if (seenPairs.add(key)) {
                        result.add(
                            TopologyDisplayLink(
                                fromDeviceIndex = visibleStart,
                                toDeviceIndex = neighbor,
                                cableType = nextCable,
                                functional = nextUp,
                                sourceLinkIndices = nextIndices,
                                fromPort = startPort,
                                toPort = neighborPort,
                                isPassThrough = true
                            )
                        )
                    }
                } else if (neighbor in passiveHidden && visited.add(neighbor)) {
                    queue.add(WalkState(neighbor, nextIndices, nextUp, nextCable))
                }
            }
        }
    }

    return result
}

/**
 * Counts how many device pairs sit tightly overlapping in raw coordinates so the UI knows when declutter helps.
 */
internal fun countOverlappingPairs(devices: List<PtDevice>, minSpacing: Float = 86f): Int {
    if (devices.size < 2) return 0
    val minDistSq = minSpacing * minSpacing
    val grid = HashMap<Long, MutableList<Int>>(devices.size * 2)
    fun cellKey(cx: Int, cy: Int): Long = (cx.toLong() shl 32) or (cy.toLong() and 0xFFFFFFFFL)
    for (i in devices.indices) {
        val d = devices[i]
        val cx = floor(d.x / minSpacing).toInt()
        val cy = floor(d.y / minSpacing).toInt()
        grid.getOrPut(cellKey(cx, cy)) { ArrayList(4) }.add(i)
    }
    var count = 0
    for (i in devices.indices) {
        val a = devices[i]
        val cx = floor(a.x / minSpacing).toInt()
        val cy = floor(a.y / minSpacing).toInt()
        for (ox in -1..1) {
            for (oy in -1..1) {
                val bucket = grid[cellKey(cx + ox, cy + oy)] ?: continue
                for (k in 0 until bucket.size) {
                    val j = bucket[k]
                    if (j <= i) continue
                    val b = devices[j]
                    val dx = a.x - b.x
                    val dy = a.y - b.y
                    if (dx * dx + dy * dy < minDistSq) {
                        count++
                    }
                }
            }
        }
    }
    return count
}

/**
 * Lightweight, deterministic local repulsion pass using a spatial hash grid (O(iterations * N))
 * that gently spreads overlapping devices while preserving the overall floorplan/campus layout.
 */
internal fun computeDeclutteredPositions(
    devices: List<PtDevice>,
    minSpacing: Float = 110f,
    iterations: Int = 18
): Map<Int, Offset> {
    if (devices.isEmpty()) return emptyMap()
    val n = devices.size
    val xs = FloatArray(n) { devices[it].x }
    val ys = FloatArray(n) { devices[it].y }
    val origX = FloatArray(n) { devices[it].x }
    val origY = FloatArray(n) { devices[it].y }
    val dispX = FloatArray(n)
    val dispY = FloatArray(n)
    val passive = BooleanArray(n) { devices[it].isPassiveCabling() }

    val minDistSq = minSpacing * minSpacing
    val minActiveSq = minDistSq * 0.45f
    val cellSize = minSpacing.coerceAtLeast(16f)
    val grid = HashMap<Long, ArrayList<Int>>(n * 2)
    val activeBuckets = ArrayList<ArrayList<Int>>(n)
    fun cellKey(cx: Int, cy: Int): Long = (cx.toLong() shl 32) or (cy.toLong() and 0xFFFFFFFFL)

    repeat(iterations) {
        dispX.fill(0f)
        dispY.fill(0f)
        for (b in activeBuckets) b.clear()
        grid.clear()
        for (i in 0 until n) {
            val cx = floor(xs[i] / cellSize).toInt()
            val cy = floor(ys[i] / cellSize).toInt()
            val key = cellKey(cx, cy)
            var bucket = grid[key]
            if (bucket == null) {
                bucket = ArrayList(4)
                grid[key] = bucket
                activeBuckets.add(bucket)
            }
            bucket.add(i)
        }

        for (i in 0 until n) {
            val cx = floor(xs[i] / cellSize).toInt()
            val cy = floor(ys[i] / cellSize).toInt()
            for (ox in -1..1) {
                for (oy in -1..1) {
                    val bucket = grid[cellKey(cx + ox, cy + oy)] ?: continue
                    for (k in 0 until bucket.size) {
                        val j = bucket[k]
                        if (j <= i) continue
                        val target = if (passive[i] || passive[j]) minSpacing * 0.72f else minSpacing
                        val targetSq = target * target
                        var dx = xs[j] - xs[i]
                        var dy = ys[j] - ys[i]
                        val dSq = dx * dx + dy * dy
                        if (dSq < targetSq.coerceAtLeast(minActiveSq)) {
                            val d = if (dSq < 1f) {
                                val angle = ((i * 7 + j * 13) % 360) * (Math.PI / 180.0)
                                dx = kotlin.math.cos(angle).toFloat()
                                dy = kotlin.math.sin(angle).toFloat()
                                1f
                            } else {
                                kotlin.math.sqrt(dSq)
                            }
                            val push = (target - d) * 0.42f
                            val ux = dx / d
                            val uy = dy / d
                            val wi = if (passive[i]) 0.75f else 0.5f
                            val wj = if (passive[j]) 0.75f else 0.5f
                            dispX[i] -= ux * push * wi
                            dispY[i] -= uy * push * wi
                            dispX[j] += ux * push * wj
                            dispY[j] += uy * push * wj
                        }
                    }
                }
            }
        }
        for (i in 0 until n) {
            // Soft spring back toward original layout keeps campus zones recognizable
            val springX = (origX[i] - xs[i]) * 0.06f
            val springY = (origY[i] - ys[i]) * 0.06f
            xs[i] += (dispX[i] + springX).coerceIn(-38f, 38f)
            ys[i] += (dispY[i] + springY).coerceIn(-38f, 38f)
        }
    }

    return buildMap(n) {
        for (i in 0 until n) {
            put(devices[i].index, Offset(xs[i], ys[i]))
        }
    }
}

internal fun PtDevice.primaryIpOrModel(): String {
    val ip = interfaces.firstOrNull { !it.ipAddress.isNullOrBlank() }?.ipAddress
    return ip ?: model ?: category.displayLabel
}

/** Floating search overlay to find any device by name, model, type, or IP and jump straight to it. */
@Composable
internal fun TopologySearchOverlay(
    query: String,
    matches: List<PtDevice>,
    onQueryChange: (String) -> Unit,
    onSelectDevice: (PtDevice) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 8.dp),
        shape = RoundedCornerShape(14.dp),
        color = Color.White.copy(alpha = 0.98f),
        shadowElevation = 8.dp,
        border = BorderStroke(1.dp, Color(0xFFCBD5E1))
    ) {
        Column(modifier = Modifier.padding(bottom = if (matches.isNotEmpty() || query.isNotBlank()) 6.dp else 0.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Rounded.Search,
                    contentDescription = null,
                    tint = Color(0xFF2563EB),
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Box(modifier = Modifier.weight(1f)) {
                    if (query.isEmpty()) {
                        Text(
                            "Search device name, model, or IP…",
                            fontSize = 13.sp,
                            color = Color(0xFF94A3B8),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    BasicTextField(
                        value = query,
                        onValueChange = onQueryChange,
                        singleLine = true,
                        textStyle = TextStyle(
                            fontSize = 13.sp,
                            color = Color(0xFF0F172A),
                            fontWeight = FontWeight.Medium
                        ),
                        cursorBrush = SolidColor(Color(0xFF2563EB)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 10.dp)
                            .testTag("pt_topology_search_input")
                    )
                }
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.testTag("pt_topology_search_close")
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = "Close search", tint = Color(0xFF475569))
                }
            }

            if (query.isNotBlank() && matches.isEmpty()) {
                Text(
                    "No matching devices found.",
                    fontSize = 11.5.sp,
                    color = Color(0xFF64748B),
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                )
            } else if (matches.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 10.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    matches.take(18).forEach { dev ->
                        val accent = deviceCategoryAccent(dev.category)
                        Surface(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { onSelectDevice(dev) },
                            shape = RoundedCornerShape(10.dp),
                            color = Color(0xFFF8FAFC),
                            border = BorderStroke(1.dp, Color(0xFFE2E8F0))
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .background(accent, CircleShape)
                                )
                                Column {
                                    Text(
                                        text = dev.name,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color(0xFF0F172A),
                                        maxLines = 1
                                    )
                                    Text(
                                        text = dev.primaryIpOrModel(),
                                        fontSize = 9.5.sp,
                                        color = Color(0xFF64748B),
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Interactive corner minimap shown on dense topologies when zoomed in beyond overview fit.
 * Tapping or dragging anywhere inside jumps the main viewport smoothly to that location.
 */
@Composable
internal fun TopologyMinimap(
    devices: List<PtDevice>,
    displayLinks: List<TopologyDisplayLink>,
    positions: Map<Int, Offset>,
    bounds: TopologyBounds,
    canvasSize: IntSize,
    scaleProvider: () -> Float,
    offsetProvider: () -> Offset,
    focusedDeviceIndex: Int?,
    pathDeviceIndices: Set<Int>,
    onJumpToWorld: (Float, Float) -> Unit,
    compact: Boolean = false,
    modifier: Modifier = Modifier
) {
    if (canvasSize.width <= 0 || canvasSize.height <= 0 || devices.isEmpty()) return

    val worldW = (bounds.maxX - bounds.minX).coerceAtLeast(100f)
    val worldH = (bounds.maxY - bounds.minY).coerceAtLeast(100f)
    val latestBounds by rememberUpdatedState(bounds)
    val latestJump by rememberUpdatedState(onJumpToWorld)
    var miniSize by remember { mutableStateOf(IntSize.Zero) }

    // Pre-render static links & device dots into a single ImageBitmap so pan/zoom only blits 1 bitmap + viewport box
    val baseBitmap = remember(devices, displayLinks, positions, bounds, miniSize, focusedDeviceIndex, pathDeviceIndices) {
        if (miniSize.width <= 0 || miniSize.height <= 0) return@remember null
        val bmp = ImageBitmap(miniSize.width, miniSize.height)
        val drawCanvas = Canvas(bmp)
        val scope = CanvasDrawScope()
        val s = minOf(miniSize.width / worldW, miniSize.height / worldH)
        val padX = (miniSize.width - worldW * s) / 2f
        val padY = (miniSize.height - worldH * s) / 2f
        fun toMini(pos: Offset): Offset = Offset(
            padX + (pos.x - bounds.minX) * s,
            padY + (pos.y - bounds.minY) * s
        )
        scope.draw(
            density = Density(1f, 1f),
            layoutDirection = LayoutDirection.Ltr,
            canvas = drawCanvas,
            size = Size(miniSize.width.toFloat(), miniSize.height.toFloat())
        ) {
            val linkColor = Color(0xFF94A3B8).copy(alpha = 0.28f)
            for (link in displayLinks) {
                val p1 = positions[link.fromDeviceIndex] ?: continue
                val p2 = positions[link.toDeviceIndex] ?: continue
                drawLine(color = linkColor, start = toMini(p1), end = toMini(p2), strokeWidth = 0.75f)
            }
            for (dev in devices) {
                val pos = positions[dev.index] ?: Offset(dev.x, dev.y)
                val mp = toMini(pos)
                val isFocus = dev.index == focusedDeviceIndex
                val isPath = dev.index in pathDeviceIndices
                val dotColor = when {
                    isFocus -> Color(0xFFF59E0B)
                    isPath -> Color(0xFF16A34A)
                    dev.isPassiveCabling() -> Color(0xFF94A3B8).copy(alpha = 0.55f)
                    else -> deviceCategoryAccent(dev.category)
                }
                val dotR = when {
                    isFocus -> 3.6f
                    isPath -> 2.8f
                    dev.isPassiveCabling() -> 1.2f
                    deviceLabelPriority(dev) <= 2 -> 2.4f
                    else -> 1.7f
                }
                drawCircle(dotColor, radius = dotR, center = mp)
            }
        }
        bmp
    }

    Surface(
        modifier = modifier
            .size(
                width = if (compact) 88.dp else 116.dp,
                height = if (compact) 56.dp else 78.dp
            )
            .testTag("pt_topology_minimap"),
        shape = RoundedCornerShape(10.dp),
        color = Color.White.copy(alpha = 0.90f),
        shadowElevation = 4.dp,
        border = BorderStroke(1.dp, Color(0xFFCBD5E1))
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .padding(5.dp)
                .onSizeChanged { miniSize = it }
                .pointerInput(Unit) {
                    detectTapGestures { tap ->
                        val b = latestBounds
                        val w = (b.maxX - b.minX).coerceAtLeast(100f)
                        val h = (b.maxY - b.minY).coerceAtLeast(100f)
                        val s = minOf(size.width / w, size.height / h)
                        val padX = (size.width - w * s) / 2f
                        val padY = (size.height - h * s) / 2f
                        val wx = b.minX + (tap.x - padX) / s
                        val wy = b.minY + (tap.y - padY) / s
                        latestJump(wx, wy)
                    }
                }
                .pointerInput(Unit) {
                    detectDragGestures { change, _ ->
                        change.consume()
                        val b = latestBounds
                        val w = (b.maxX - b.minX).coerceAtLeast(100f)
                        val h = (b.maxY - b.minY).coerceAtLeast(100f)
                        val s = minOf(size.width / w, size.height / h)
                        val padX = (size.width - w * s) / 2f
                        val padY = (size.height - h * s) / 2f
                        val wx = b.minX + (change.position.x - padX) / s
                        val wy = b.minY + (change.position.y - padY) / s
                        latestJump(wx, wy)
                    }
                }
        ) {
            baseBitmap?.let { drawImage(it) }

            val curScale = scaleProvider()
            val curOffset = offsetProvider()
            val s = minOf(size.width / worldW, size.height / worldH)
            val padX = (size.width - worldW * s) / 2f
            val padY = (size.height - worldH * s) / 2f
            val viewLeft = -curOffset.x / curScale
            val viewTop = -curOffset.y / curScale
            val viewRight = (canvasSize.width - curOffset.x) / curScale
            val viewBottom = (canvasSize.height - curOffset.y) / curScale
            val tlX = padX + (viewLeft - bounds.minX) * s
            val tlY = padY + (viewTop - bounds.minY) * s
            val brX = padX + (viewRight - bounds.minX) * s
            val brY = padY + (viewBottom - bounds.minY) * s
            val clampedL = tlX.coerceIn(0f, size.width)
            val clampedT = tlY.coerceIn(0f, size.height)
            val clampedR = brX.coerceIn(0f, size.width)
            val clampedB = brY.coerceIn(0f, size.height)
            val rw = (clampedR - clampedL).coerceAtLeast(8f)
            val rh = (clampedB - clampedT).coerceAtLeast(6f)
            drawRect(
                color = Color(0xFF2563EB).copy(alpha = 0.14f),
                topLeft = Offset(clampedL, clampedT),
                size = Size(rw, rh)
            )
            drawRect(
                color = Color(0xFF2563EB),
                topLeft = Offset(clampedL, clampedT),
                size = Size(rw, rh),
                style = Stroke(width = 1.4f)
            )
        }
    }
}

internal fun segmentIntersectsRect(
    p1: Offset,
    p2: Offset,
    minX: Float,
    minY: Float,
    maxX: Float,
    maxY: Float
): Boolean {
    if (p1.x < minX && p2.x < minX) return false
    if (p1.x > maxX && p2.x > maxX) return false
    if (p1.y < minY && p2.y < minY) return false
    if (p1.y > maxY && p2.y > maxY) return false
    return true
}

internal fun deviceDistanceToScreenPoint(
    screenPos: Offset,
    tap: Offset
): Float = hypot(screenPos.x - tap.x, screenPos.y - tap.y)
