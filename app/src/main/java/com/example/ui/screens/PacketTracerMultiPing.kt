package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.packettracer.ConnectivityResult
import com.example.packettracer.ConnectivityVerdict
import com.example.packettracer.PtDocument

enum class PingToolMode {
    INSPECT,
    SINGLE_PING,
    MULTI_PING
}

enum class MultiTapTarget {
    SENDER,
    RECEIVER
}

enum class MultiPingRunStyle(val label: String) {
    CHAIN("Chain"),
    ALL_AT_ONCE("All at Once")
}

data class MultiPingPair(
    val id: Int,
    val sourceIdx: Int,
    val destIdx: Int,
    val result: ConnectivityResult,
    val tint: Color
)

data class ActiveEnvelopeDraw(
    val fromIdx: Int,
    val toIdx: Int,
    val progress: Float,
    val isReply: Boolean,
    val color: Color,
    val laneOffsetPx: Float = 0f
)

data class ActiveBurstDraw(
    val deviceIdx: Int,
    val progress: Float,
    val kind: PingOutcomeKind,
    val label: String?
)

data class MultiPingFrame(
    val active: Boolean,
    val finished: Boolean,
    val isPlaying: Boolean,
    val envelopes: List<ActiveEnvelopeDraw>,
    val bursts: List<ActiveBurstDraw>,
    val activeHopIndices: Set<Int>,
    val sent: Int,
    val received: Int,
    val lost: Int,
    val unknown: Int,
    val totalPairs: Int,
    val statusText: String
)

private val SenderEnvelopePalette = listOf(
    Color(0xFF2563EB), // Royal Blue
    Color(0xFF7C3AED), // Violet
    Color(0xFF0891B2), // Cyan
    Color(0xFFDB2777), // Magenta
    Color(0xFF4F46E5), // Indigo
    Color(0xFF0D9488)  // Teal
)

fun buildMultiPingPairs(
    doc: PtDocument,
    senderIndices: List<Int>,
    receiverIndices: List<Int>,
    bestEffort: Boolean = false,
    shouldCancel: () -> Boolean = { false }
): List<MultiPingPair> {
    val specs = mutableListOf<Triple<Int, Int, Color>>()
    senderIndices.forEachIndexed { sPos, sIdx ->
        val baseColor = SenderEnvelopePalette[sPos % SenderEnvelopePalette.size]
        for (rIdx in receiverIndices) {
            if (sIdx == rIdx && senderIndices.size > 1 && receiverIndices.size > 1) continue
            specs.add(Triple(sIdx, rIdx, baseColor))
        }
    }
    if (specs.isEmpty()) return emptyList()
    val results = com.example.packettracer.ConnectivityEstimator.estimateBatch(
        doc = doc,
        pairs = specs.map { it.first to it.second },
        bestEffort = bestEffort,
        shouldCancel = shouldCancel
    )
    if (shouldCancel()) return emptyList()
    return results.mapIndexed { id, res ->
        val (sIdx, rIdx, color) = specs[id]
        MultiPingPair(id, sIdx, rIdx, res, color)
    }
}

@Composable
fun rememberMultiPingFrame(
    doc: PtDocument,
    pairs: List<MultiPingPair>,
    runStyle: MultiPingRunStyle,
    isPlaying: Boolean,
    speedMultiplier: Float,
    runToken: Int,
    onFinished: () -> Unit
): MultiPingFrame {
    var tick by remember(runToken, pairs, runStyle) { mutableFloatStateOf(0f) }

    val perHop = 0.62f
    val burstDur = 0.62f
    val gapDur = 0.22f

    val cachedRoutes = remember(doc, pairs) {
        pairs.map { pair ->
            val raw = pair.result.pathDeviceIndices.filter { it in doc.devices.indices }
            when {
                raw.size >= 2 -> raw
                raw.size == 1 -> raw
                pair.sourceIdx in doc.devices.indices -> listOf(pair.sourceIdx)
                else -> emptyList()
            }
        }
    }

    val cachedDurations = remember(cachedRoutes, pairs) {
        pairs.mapIndexed { idx, pair ->
            val segs = (cachedRoutes[idx].size - 1).coerceAtLeast(0)
            val ok = pair.result.verdict == ConnectivityVerdict.LIKELY_REACHABLE
            val wait = if (segs == 0) 0.3f else 0f
            wait + segs * perHop + burstDur + (if (ok) segs * perHop + burstDur else 0f)
        }
    }

    fun pairRoute(pair: MultiPingPair): List<Int> = cachedRoutes.getOrNull(pair.id).orEmpty()

    fun pairDuration(pair: MultiPingPair): Float = cachedDurations.getOrNull(pair.id) ?: 0f

    val totalDur = remember(cachedDurations, runStyle) {
        if (cachedDurations.isEmpty()) 0f
        else when (runStyle) {
            MultiPingRunStyle.CHAIN -> cachedDurations.sumOf { (it + gapDur).toDouble() }.toFloat()
            MultiPingRunStyle.ALL_AT_ONCE -> cachedDurations.max()
        }
    }

    LaunchedEffect(runToken, pairs, runStyle, isPlaying, speedMultiplier) {
        if (pairs.isEmpty() || !isPlaying || totalDur <= 0f) return@LaunchedEffect
        if (tick >= totalDur) tick = 0f
        var last = withFrameNanos { it }
        while (tick < totalDur) {
            val now = withFrameNanos { it }
            if (now - last < 33_000_000L) continue
            val dt = ((now - last) / 1_000_000_000f).coerceIn(0f, 0.08f)
            last = now
            tick = (tick + dt * speedMultiplier).coerceAtMost(totalDur)
            if (tick >= totalDur) {
                onFinished()
                break
            }
        }
    }

    if (pairs.isEmpty()) {
        return MultiPingFrame(
            active = false, finished = false, isPlaying = false,
            envelopes = emptyList(), bursts = emptyList(), activeHopIndices = emptySet(),
            sent = 0, received = 0, lost = 0, unknown = 0, totalPairs = 0,
            statusText = "Ready"
        )
    }

    val finished = tick >= totalDur - 0.001f
    val envelopes = ArrayList<ActiveEnvelopeDraw>(minOf(pairs.size, 32))
    val bursts = ArrayList<ActiveBurstDraw>(minOf(pairs.size, 32))
    val burstByDevice = HashMap<Int, Int>(minOf(pairs.size, 32)) // deviceIdx -> index in bursts
    val activeHops = HashSet<Int>(minOf(pairs.size * 2, 64))
    val envelopeEdgeCounts = HashMap<Long, Int>(32)
    val maxEnvelopesPerFrame = 28
    var sent = 0
    var received = 0
    var lost = 0
    var unknown = 0
    var activeLabel = ""

    fun outcomeSeverity(kind: PingOutcomeKind): Int = when (kind) {
        PingOutcomeKind.LOST -> 3
        PingOutcomeKind.UNKNOWN -> 2
        PingOutcomeKind.RECEIVED -> 1
    }

    fun addOrUpgradeBurst(burst: ActiveBurstDraw) {
        val existingIdx = burstByDevice[burst.deviceIdx]
        if (existingIdx == null) {
            burstByDevice[burst.deviceIdx] = bursts.size
            bursts.add(burst)
        } else if (outcomeSeverity(burst.kind) > outcomeSeverity(bursts[existingIdx].kind)) {
            bursts[existingIdx] = burst
        }
    }

    fun addCappedEnvelope(env: ActiveEnvelopeDraw) {
        if (envelopes.size >= maxEnvelopesPerFrame) return
        val dirKey = (env.fromIdx.toLong() shl 32) or (env.toIdx.toLong() and 0xFFFFFFFFL)
        val count = envelopeEdgeCounts[dirKey] ?: 0
        if (count >= 3) return
        envelopeEdgeCounts[dirKey] = count + 1
        envelopes.add(env)
    }

    fun evalPair(pair: MultiPingPair, localT: Float, laneIdx: Int) {
        val route = pairRoute(pair)
        if (route.isEmpty()) return
        val dur = pairDuration(pair)
        val segs = (route.size - 1).coerceAtLeast(0)
        val ok = pair.result.verdict == ConnectivityVerdict.LIKELY_REACHABLE
        val unk = pair.result.verdict == ConnectivityVerdict.CANNOT_DETERMINE
        val kind = when {
            ok -> PingOutcomeKind.RECEIVED
            unk -> PingOutcomeKind.UNKNOWN
            else -> PingOutcomeKind.LOST
        }
        val laneOffset = if (runStyle == MultiPingRunStyle.ALL_AT_ONCE && pairs.size > 1) {
            val spreadCount = minOf(pairs.size, 7)
            val slot = laneIdx % spreadCount
            (slot - (spreadCount - 1) / 2f) * 6f
        } else 0f

        val src = route.first()
        val dst = route.last()
        val srcName = doc.devices.getOrNull(pair.sourceIdx)?.name ?: "Src"
        val dstName = doc.devices.getOrNull(pair.destIdx)?.name ?: "Dst"

        if (localT >= 0f) sent++
        if (localT >= dur - 0.001f) {
            when (kind) {
                PingOutcomeKind.RECEIVED -> received++
                PingOutcomeKind.LOST -> lost++
                PingOutcomeKind.UNKNOWN -> unknown++
            }
            if (finished) {
                addOrUpgradeBurst(
                    ActiveBurstDraw(
                        deviceIdx = if (ok) src else dst,
                        progress = 0.35f,
                        kind = kind,
                        label = when (kind) {
                            PingOutcomeKind.RECEIVED -> "OK"
                            PingOutcomeKind.LOST -> "LOST"
                            PingOutcomeKind.UNKNOWN -> "?"
                        }
                    )
                )
            }
            return
        }

        val wait = if (segs == 0) 0.3f else 0f
        if (localT < wait) {
            activeHops.add(src)
            addCappedEnvelope(ActiveEnvelopeDraw(src, src, 0f, false, if (ok) pair.tint else if (unk) Color(0xFFD97706) else Color(0xFFDC2626), laneOffset))
            activeLabel = "$srcName > $dstName: Sending…"
            return
        }
        val t1 = localT - wait
        val fwdDur = segs * perHop
        if (t1 < fwdDur && segs > 0) {
            val seg = (t1 / perHop).toInt().coerceIn(0, segs - 1)
            val segP = ((t1 - seg * perHop) / perHop).coerceIn(0f, 1f)
            val f = route[seg]
            val to = route[seg + 1]
            activeHops.add(if (segP > 0.7f) to else f)
            addCappedEnvelope(ActiveEnvelopeDraw(f, to, segP, false, if (ok) pair.tint else if (unk) Color(0xFFD97706) else Color(0xFFDC2626), laneOffset))
            activeLabel = "$srcName > $dstName"
            return
        }
        val t2 = t1 - fwdDur
        if (t2 < burstDur) {
            activeHops.add(dst)
            addOrUpgradeBurst(
                ActiveBurstDraw(
                    deviceIdx = dst,
                    progress = (t2 / burstDur).coerceIn(0f, 1f),
                    kind = kind,
                    label = when (kind) {
                        PingOutcomeKind.RECEIVED -> "Received!"
                        PingOutcomeKind.LOST -> "LOST · ${pair.result.shortBurstLabel}"
                        PingOutcomeKind.UNKNOWN -> pair.result.shortBurstLabel
                    }
                )
            )
            activeLabel = when (kind) {
                PingOutcomeKind.RECEIVED -> "$dstName received from $srcName!"
                PingOutcomeKind.LOST -> "LOST: $srcName > $dstName"
                PingOutcomeKind.UNKNOWN -> "Unknown: $srcName > $dstName"
            }
            return
        }
        val t3 = t2 - burstDur
        if (ok && t3 < fwdDur && segs > 0) {
            val rev = route.asReversed()
            val seg = (t3 / perHop).toInt().coerceIn(0, segs - 1)
            val segP = ((t3 - seg * perHop) / perHop).coerceIn(0f, 1f)
            val f = rev[seg]
            val to = rev[seg + 1]
            activeHops.add(if (segP > 0.7f) to else f)
            addCappedEnvelope(ActiveEnvelopeDraw(f, to, segP, true, Color(0xFF0E8A5F), laneOffset))
            activeLabel = "Reply: $dstName > $srcName"
            return
        }
        val t4 = t3 - fwdDur
        if (ok && t4 < burstDur) {
            activeHops.add(src)
            addOrUpgradeBurst(ActiveBurstDraw(src, (t4 / burstDur).coerceIn(0f, 1f), PingOutcomeKind.RECEIVED, "Reply OK"))
            activeLabel = "$srcName got reply from $dstName!"
        }
    }

    when (runStyle) {
        MultiPingRunStyle.CHAIN -> {
            var cursor = 0f
            for ((idx, pair) in pairs.withIndex()) {
                val dur = pairDuration(pair)
                when {
                    tick >= cursor + dur + gapDur -> {
                        sent++
                        when (pair.result.verdict) {
                            ConnectivityVerdict.LIKELY_REACHABLE -> received++
                            ConnectivityVerdict.LIKELY_UNREACHABLE -> lost++
                            ConnectivityVerdict.CANNOT_DETERMINE -> unknown++
                        }
                        if (finished && idx == pairs.lastIndex) {
                            val route = pairRoute(pair)
                            if (route.isNotEmpty()) {
                                val ok = pair.result.verdict == ConnectivityVerdict.LIKELY_REACHABLE
                                val unk = pair.result.verdict == ConnectivityVerdict.CANNOT_DETERMINE
                                val kind = when {
                                    ok -> PingOutcomeKind.RECEIVED
                                    unk -> PingOutcomeKind.UNKNOWN
                                    else -> PingOutcomeKind.LOST
                                }
                                bursts.add(
                                    ActiveBurstDraw(
                                        deviceIdx = if (ok) route.first() else route.last(),
                                        progress = 0.35f,
                                        kind = kind,
                                        label = when (kind) {
                                            PingOutcomeKind.RECEIVED -> "OK"
                                            PingOutcomeKind.LOST -> "LOST"
                                            PingOutcomeKind.UNKNOWN -> "?"
                                        }
                                    )
                                )
                            }
                        }
                    }
                    tick >= cursor -> {
                        val local = (tick - cursor).coerceAtMost(dur)
                        evalPair(pair, local, idx)
                        if (activeLabel.isNotEmpty()) {
                            activeLabel = "Chain ${idx + 1}/${pairs.size}: $activeLabel"
                        }
                    }
                }
                cursor += dur + gapDur
            }
        }
        MultiPingRunStyle.ALL_AT_ONCE -> {
            pairs.forEachIndexed { idx, pair ->
                evalPair(pair, tick.coerceAtMost(pairDuration(pair)), idx)
            }
            activeLabel = if (finished) {
                "All-at-once done · $received OK · $lost lost" + (if (unknown > 0) " · $unknown ?" else "")
            } else {
                "All at once: ${pairs.size} pings running…"
            }
        }
    }

    val statusText = when {
        finished -> "Done · $received/${pairs.size} OK · $lost lost" + (if (unknown > 0) " · $unknown unknown" else "")
        activeLabel.isNotEmpty() -> activeLabel
        else -> "Running ${pairs.size} pings…"
    }

    return MultiPingFrame(
        active = true,
        finished = finished,
        isPlaying = isPlaying,
        envelopes = envelopes,
        bursts = bursts,
        activeHopIndices = activeHops,
        sent = sent.coerceAtMost(pairs.size),
        received = received,
        lost = lost,
        unknown = unknown,
        totalPairs = pairs.size,
        statusText = statusText
    )
}

/** Compact toolbar directly above the canvas for selecting multi-senders, multi-receivers, and Chain vs All-at-Once. */
@Composable
fun MultiPingControlBar(
    senderCount: Int,
    receiverCount: Int,
    tapTarget: MultiTapTarget,
    runStyle: MultiPingRunStyle,
    isComputing: Boolean = false,
    errorText: String? = null,
    onSelectTapTarget: (MultiTapTarget) -> Unit,
    onSelectRunStyle: (MultiPingRunStyle) -> Unit,
    onClearSelection: () -> Unit,
    onRunPing: () -> Unit,
    onExitMode: () -> Unit
) {
    val pairCount = senderCount * receiverCount
    val canRun = senderCount > 0 && receiverCount > 0 && !isComputing

    Surface(
        color = Color(0xFFEEF2FF),
        border = BorderStroke(1.dp, Color(0xFFC7D2FE))
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ModePill(
                    label = "Senders ($senderCount)",
                    selected = tapTarget == MultiTapTarget.SENDER,
                    selectedColor = Color(0xFF2563EB),
                    testTag = "pt_multi_pick_sender"
                ) { onSelectTapTarget(MultiTapTarget.SENDER) }
                ModePill(
                    label = "Receivers ($receiverCount)",
                    selected = tapTarget == MultiTapTarget.RECEIVER,
                    selectedColor = Color(0xFF0E8A5F),
                    testTag = "pt_multi_pick_receiver"
                ) { onSelectTapTarget(MultiTapTarget.RECEIVER) }

                Box(Modifier.width(1.dp).height(20.dp).background(Color(0xFFCBD5E1)))

                ModePill(
                    label = "Chain",
                    selected = runStyle == MultiPingRunStyle.CHAIN,
                    selectedColor = Color(0xFF4F46E5),
                    testTag = "pt_multi_mode_chain"
                ) { onSelectRunStyle(MultiPingRunStyle.CHAIN) }
                ModePill(
                    label = "All at Once",
                    selected = runStyle == MultiPingRunStyle.ALL_AT_ONCE,
                    selectedColor = Color(0xFF7C3AED),
                    testTag = "pt_multi_mode_all"
                ) { onSelectRunStyle(MultiPingRunStyle.ALL_AT_ONCE) }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = when {
                        !errorText.isNullOrBlank() -> errorText
                        isComputing -> "Computing $pairCount ping path(s)…"
                        senderCount == 0 -> "1st tap on a device picks Sender"
                        receiverCount == 0 -> "Now tap Receiver device(s)"
                        else -> "Tap more to add/remove · ${runStyle.label}"
                    },
                    fontSize = 11.sp,
                    color = if (!errorText.isNullOrBlank()) Color(0xFFB91C1C) else Color(0xFF3730A3),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (senderCount > 0 || receiverCount > 0) {
                        TextButton(
                            onClick = onClearSelection,
                            modifier = Modifier.heightIn(min = 48.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp)
                        ) {
                            Text("Clear", fontSize = 12.sp)
                        }
                    }
                    Button(
                        onClick = onRunPing,
                        enabled = canRun,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("pt_multi_run_ping"),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        if (isComputing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = Color.White
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("Running…", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        } else {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (senderCount > 0 && receiverCount > 0) "Run Ping ($pairCount)" else "Run Ping", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    IconButton(onClick = onExitMode) {
                        Icon(Icons.Rounded.Close, contentDescription = "Exit multi ping", modifier = Modifier.size(18.dp), tint = Color(0xFF475569))
                    }
                }
            }
        }
    }
}

@Composable
private fun ModePill(
    label: String,
    selected: Boolean,
    selectedColor: Color,
    testTag: String,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .testTag(testTag),
        shape = RoundedCornerShape(10.dp),
        color = if (selected) selectedColor else Color.White,
        border = if (selected) null else BorderStroke(1.dp, Color(0xFFCBD5E1))
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (selected) Color.White else Color(0xFF334155),
            maxLines = 1
        )
    }
}

/** Floating bottom HUD for Multi Ping runs (Chain or All-at-Once). */
@Composable
fun MultiPingHud(
    doc: PtDocument,
    pairs: List<MultiPingPair>,
    runStyle: MultiPingRunStyle,
    frame: MultiPingFrame,
    speed: Float,
    onTogglePlay: () -> Unit,
    onReplay: () -> Unit,
    onCycleSpeed: () -> Unit,
    onInspectPair: (MultiPingPair) -> Unit = {},
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val accent = when {
        frame.lost > 0 && frame.received == 0 -> Color(0xFFC43B3B)
        frame.lost > 0 -> Color(0xFFD97706)
        frame.unknown > 0 && frame.received == 0 -> Color(0xFFB56C10)
        else -> Color(0xFF0E8A5F)
    }
    Surface(
        modifier = modifier
            .widthIn(max = 600.dp)
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 8.dp),
        shape = RoundedCornerShape(14.dp),
        color = Color.White.copy(alpha = 0.97f),
        shadowElevation = 8.dp,
        border = BorderStroke(1.2.dp, accent.copy(alpha = 0.35f))
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Box(Modifier.size(8.dp).background(accent, CircleShape))
                    Text(
                        frame.statusText,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = accent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Surface(shape = RoundedCornerShape(6.dp), color = Color(0xFFEEF2FF)) {
                    Text(
                        "${runStyle.label} · Sim",
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFF4338CA)
                    )
                }
            }

            // Scrollable per-pair result chips (LazyRow so 50-500+ pairs never stall composition)
            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(items = pairs, key = { it.id }) { p ->
                    val sName = doc.devices.getOrNull(p.sourceIdx)?.name ?: "S"
                    val rName = doc.devices.getOrNull(p.destIdx)?.name ?: "R"
                    val (bg, fg, sym) = when (p.result.verdict) {
                        ConnectivityVerdict.LIKELY_REACHABLE -> Triple(Color(0xFFDFF5EC), Color(0xFF0E8A5F), "OK")
                        ConnectivityVerdict.LIKELY_UNREACHABLE -> {
                            val tag = if (p.result.diagnosticSource == com.example.packettracer.DiagnosticSource.APP_LIMITATION) {
                                "APP"
                            } else if (doc.isActivity) {
                                "PKA"
                            } else {
                                "PKT"
                            }
                            Triple(Color(0xFFFCE6E6), Color(0xFFC43B3B), "$tag:${p.result.code}")
                        }
                        ConnectivityVerdict.CANNOT_DETERMINE -> Triple(Color(0xFFFDF0DA), Color(0xFFB56C10), "APP:${p.result.code}")
                    }
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = bg,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { onInspectPair(p) }
                    ) {
                        Text(
                            "$sName > $rName [$sym]",
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                            fontSize = 10.5.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            color = fg
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MultiStatMini("Sent", "${frame.sent}/${frame.totalPairs}", Color(0xFF334155))
                    MultiStatMini("OK", "${frame.received}", Color(0xFF0E8A5F))
                    MultiStatMini("Lost", "${frame.lost}", if (frame.lost > 0) Color(0xFFC43B3B) else Color(0xFF64748B))
                    if (frame.unknown > 0) {
                        MultiStatMini("Unk", "${frame.unknown}", Color(0xFFB56C10))
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onTogglePlay, modifier = Modifier.testTag("pt_multi_play_pause")) {
                        Icon(
                            if (frame.isPlaying && !frame.finished) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = if (frame.isPlaying && !frame.finished) "Pause" else "Play",
                            tint = Color(0xFF2563EB)
                        )
                    }
                    IconButton(onClick = onReplay, modifier = Modifier.testTag("pt_multi_replay")) {
                        Icon(Icons.Rounded.Replay, contentDescription = "Replay multi ping", tint = Color(0xFF334155))
                    }
                    TextButton(
                        onClick = onCycleSpeed,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("pt_multi_speed"),
                        contentPadding = PaddingValues(horizontal = 6.dp)
                    ) {
                        Text("${if (speed == 1f) "1" else speed}×", fontSize = 12.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                    }
                    IconButton(onClick = onClose, modifier = Modifier.testTag("pt_multi_close")) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close multi ping HUD", tint = Color(0xFF64748B))
                    }
                }
            }
        }
    }
}

@Composable
private fun MultiStatMini(label: String, value: String, color: Color) {
    Column(horizontalAlignment = Alignment.Start) {
        Text(label, fontSize = 9.5.sp, color = Color(0xFF64748B))
        Text(value, fontSize = 11.5.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = color)
    }
}
