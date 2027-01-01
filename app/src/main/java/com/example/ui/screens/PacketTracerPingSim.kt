package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.packettracer.ConnectivityResult
import com.example.packettracer.ConnectivityVerdict
import com.example.packettracer.DiagnosticSource
import com.example.packettracer.PingEngine
import com.example.packettracer.PtDevice
import com.example.packettracer.PtDocument
import kotlinx.coroutines.delay

enum class PingOutcomeKind { RECEIVED, LOST, UNKNOWN }

/** Frame snapshot of the animated ICMP PDU simulation drawn on the topology canvas. */
data class PingAnimFrame(
    val active: Boolean,
    val isPlaying: Boolean,
    val packetNumber: Int,      // 1..totalPackets
    val totalPackets: Int,
    val sent: Int,
    val received: Int,
    val lost: Int,
    val unknown: Int,
    val isReplyLeg: Boolean,
    val currentFromIdx: Int?,
    val currentToIdx: Int?,
    val segmentProgress: Float, // 0..1 between currentFromIdx and currentToIdx
    val activeHopDeviceIdx: Int?,
    val burstDeviceIdx: Int?,
    val burstProgress: Float,   // 0..1
    val burstKind: PingOutcomeKind?,
    val burstLabel: String?,
    val finished: Boolean,
    val statusText: String
)

/**
 * Pure offline simulation timeline for 4 ICMP ping packets based on [ConnectivityResult].
 * Mirrors Cisco Packet Tracer's Simulation Mode PDU envelope animation.
 */
@Composable
fun rememberPingSimulationFrame(
    doc: PtDocument,
    result: ConnectivityResult?,
    isPlaying: Boolean,
    speedMultiplier: Float,
    runToken: Int,
    onFinished: () -> Unit
): PingAnimFrame {
    val totalPackets = 4
    // Build the hop list once per connectivity result
    val routeDevices = remember(doc, result) {
        if (result == null) emptyList()
        else {
            val raw = result.pathDeviceIndices.filter { it in doc.devices.indices }
            when {
                raw.size >= 2 -> raw
                raw.size == 1 -> raw
                result.sourceDeviceIndex in doc.devices.indices -> listOf(result.sourceDeviceIndex)
                else -> emptyList()
            }
        }
    }

    // Time cursor measured in abstract ticks (0f .. totalDuration)
    var tick by remember(runToken, result) { mutableFloatStateOf(0f) }

    val forwardSegments = (routeDevices.size - 1).coerceAtLeast(0)
    val isReachable = result?.verdict == ConnectivityVerdict.LIKELY_REACHABLE
    val isUnknown = result?.verdict == ConnectivityVerdict.CANNOT_DETERMINE
    val perHopDuration = 0.72f
    val burstDuration = 0.65f
    val interPacketPause = 0.28f

    val forwardDur = forwardSegments * perHopDuration
    val replyDur = if (isReachable) forwardSegments * perHopDuration else 0f
    // If there are no links (fails right at source), add a brief reveal before bursting
    val preBurstWait = if (forwardSegments == 0) 0.35f else 0f
    val onePacketDur = preBurstWait + forwardDur + burstDuration + replyDur + (if (isReachable) burstDuration else 0f) + interPacketPause
    val totalDur = onePacketDur * totalPackets

    LaunchedEffect(runToken, result, isPlaying, speedMultiplier) {
        if (result == null || routeDevices.isEmpty() || !isPlaying) return@LaunchedEffect
        if (tick >= totalDur) tick = 0f
        var last = withFrameNanos { it }
        while (tick < totalDur) {
            val now = withFrameNanos { it }
            val dt = ((now - last) / 1_000_000_000f).coerceIn(0f, 0.08f)
            last = now
            tick = (tick + dt * speedMultiplier).coerceAtMost(totalDur)
            if (tick >= totalDur) {
                onFinished()
                break
            }
        }
    }

    if (result == null || routeDevices.isEmpty()) {
        return PingAnimFrame(
            active = false, isPlaying = false,
            packetNumber = 0, totalPackets = totalPackets,
            sent = 0, received = 0, lost = 0, unknown = 0,
            isReplyLeg = false,
            currentFromIdx = null, currentToIdx = null, segmentProgress = 0f,
            activeHopDeviceIdx = null,
            burstDeviceIdx = null, burstProgress = 0f, burstKind = null, burstLabel = null,
            finished = false, statusText = "Ready"
        )
    }

    val finished = tick >= totalDur - 0.001f
    val pktIdx = (tick / onePacketDur).toInt().coerceIn(0, totalPackets - 1)
    val pktTime = (tick - pktIdx * onePacketDur).coerceIn(0f, onePacketDur)
    val completedPackets = if (finished) totalPackets else pktIdx

    val outcomeKind = when {
        isReachable -> PingOutcomeKind.RECEIVED
        isUnknown -> PingOutcomeKind.UNKNOWN
        else -> PingOutcomeKind.LOST
    }
    val shortReason = when {
        isReachable -> "Reply!"
        isUnknown -> result.shortBurstLabel
        else -> "LOST: ${result.shortBurstLabel}"
    }

    val dropNode = routeDevices.last()
    val srcNode = routeDevices.first()

    // Compute counts reflecting exact moment a packet bursts/completes
    val burstReachedThisPkt = if (isReachable) {
        pktTime >= preBurstWait + forwardDur + burstDuration + replyDur
    } else {
        pktTime >= preBurstWait + forwardDur
    }
    val countedSoFar = (completedPackets + if (!finished && burstReachedThisPkt) 1 else 0).coerceAtMost(totalPackets)
    val sentCount = (pktIdx + 1).coerceAtMost(totalPackets)

    val received = if (isReachable) countedSoFar else 0
    val lost = if (!isReachable && !isUnknown) countedSoFar else 0
    val unknown = if (isUnknown) countedSoFar else 0

    if (finished) {
        val fileTag = if (doc.isActivity) "PKA" else "PKT"
        val srcTag = if (result.diagnosticSource == DiagnosticSource.APP_LIMITATION) "APP" else fileTag
        val status = when {
            isReachable -> "Done · $received/$totalPackets received (0% loss)"
            isUnknown -> "Done · $srcTag · ${result.code}"
            else -> "Done · $srcTag · $lost/$totalPackets lost (${result.code})"
        }
        return PingAnimFrame(
            active = true, isPlaying = false,
            packetNumber = totalPackets, totalPackets = totalPackets,
            sent = totalPackets, received = received, lost = lost, unknown = unknown,
            isReplyLeg = false,
            currentFromIdx = null, currentToIdx = null, segmentProgress = 0f,
            activeHopDeviceIdx = null,
            burstDeviceIdx = if (isReachable) srcNode else dropNode,
            burstProgress = 0.35f,
            burstKind = outcomeKind,
            burstLabel = shortReason,
            finished = true,
            statusText = status
        )
    }

    // Phase 0: Pre-burst wait (fails at source)
    if (pktTime < preBurstWait) {
        return PingAnimFrame(
            active = true, isPlaying = isPlaying,
            packetNumber = pktIdx + 1, totalPackets = totalPackets,
            sent = sentCount, received = received, lost = lost, unknown = unknown,
            isReplyLeg = false,
            currentFromIdx = srcNode, currentToIdx = srcNode, segmentProgress = 0f,
            activeHopDeviceIdx = srcNode,
            burstDeviceIdx = null, burstProgress = 0f, burstKind = null, burstLabel = null,
            finished = false, statusText = "Packet #${pktIdx + 1}/$totalPackets: Sending from ${doc.devices.getOrNull(srcNode)?.name ?: "source"}…"
        )
    }

    val t1 = pktTime - preBurstWait
    // Phase 1: Forward request travel
    if (t1 < forwardDur && forwardSegments > 0) {
        val seg = (t1 / perHopDuration).toInt().coerceIn(0, forwardSegments - 1)
        val segP = ((t1 - seg * perHopDuration) / perHopDuration).coerceIn(0f, 1f)
        val fromIdx = routeDevices[seg]
        val toIdx = routeDevices[seg + 1]
        val fromName = doc.devices.getOrNull(fromIdx)?.name ?: "hop"
        val toName = doc.devices.getOrNull(toIdx)?.name ?: "hop"
        return PingAnimFrame(
            active = true, isPlaying = isPlaying,
            packetNumber = pktIdx + 1, totalPackets = totalPackets,
            sent = sentCount, received = received, lost = lost, unknown = unknown,
            isReplyLeg = false,
            currentFromIdx = fromIdx, currentToIdx = toIdx, segmentProgress = segP,
            activeHopDeviceIdx = if (segP > 0.75f) toIdx else fromIdx,
            burstDeviceIdx = null, burstProgress = 0f, burstKind = null, burstLabel = null,
            finished = false, statusText = "Packet #${pktIdx + 1}/$totalPackets: $fromName > $toName"
        )
    }

    val t2 = t1 - forwardDur
    // Phase 2: Burst at destination (or drop/uncertain point)
    if (t2 < burstDuration) {
        val bp = (t2 / burstDuration).coerceIn(0f, 1f)
        val label = when {
            isReachable -> "Received!"
            isUnknown -> result.shortBurstLabel
            else -> "LOST · ${result.shortBurstLabel}"
        }
        return PingAnimFrame(
            active = true, isPlaying = isPlaying,
            packetNumber = pktIdx + 1, totalPackets = totalPackets,
            sent = sentCount, received = received, lost = lost, unknown = unknown,
            isReplyLeg = false,
            currentFromIdx = null, currentToIdx = null, segmentProgress = 0f,
            activeHopDeviceIdx = dropNode,
            burstDeviceIdx = dropNode,
            burstProgress = bp,
            burstKind = outcomeKind,
            burstLabel = label,
            finished = false,
            statusText = "Packet #${pktIdx + 1}/$totalPackets: $label"
        )
    }

    val t3 = t2 - burstDuration
    // Phase 3: Return reply envelope (only if reachable)
    if (isReachable && t3 < replyDur && forwardSegments > 0) {
        val revRoute = routeDevices.asReversed()
        val seg = (t3 / perHopDuration).toInt().coerceIn(0, forwardSegments - 1)
        val segP = ((t3 - seg * perHopDuration) / perHopDuration).coerceIn(0f, 1f)
        val fromIdx = revRoute[seg]
        val toIdx = revRoute[seg + 1]
        val fromName = doc.devices.getOrNull(fromIdx)?.name ?: "hop"
        val toName = doc.devices.getOrNull(toIdx)?.name ?: "hop"
        return PingAnimFrame(
            active = true, isPlaying = isPlaying,
            packetNumber = pktIdx + 1, totalPackets = totalPackets,
            sent = sentCount, received = received, lost = lost, unknown = unknown,
            isReplyLeg = true,
            currentFromIdx = fromIdx, currentToIdx = toIdx, segmentProgress = segP,
            activeHopDeviceIdx = if (segP > 0.75f) toIdx else fromIdx,
            burstDeviceIdx = null, burstProgress = 0f, burstKind = null, burstLabel = null,
            finished = false, statusText = "Reply #${pktIdx + 1}/$totalPackets: $fromName > $toName"
        )
    }

    val t4 = t3 - replyDur
    // Phase 4: Source received burst (reachable)
    if (isReachable && t4 < burstDuration) {
        return PingAnimFrame(
            active = true, isPlaying = isPlaying,
            packetNumber = pktIdx + 1, totalPackets = totalPackets,
            sent = sentCount, received = received, lost = lost, unknown = unknown,
            isReplyLeg = true,
            currentFromIdx = null, currentToIdx = null, segmentProgress = 0f,
            activeHopDeviceIdx = srcNode,
            burstDeviceIdx = srcNode,
            burstProgress = (t4 / burstDuration).coerceIn(0f, 1f),
            burstKind = PingOutcomeKind.RECEIVED,
            burstLabel = "Reply OK",
            finished = false,
            statusText = "Packet #${pktIdx + 1}/$totalPackets received!"
        )
    }

    // Inter-packet pause
    return PingAnimFrame(
        active = true, isPlaying = isPlaying,
        packetNumber = pktIdx + 1, totalPackets = totalPackets,
        sent = sentCount, received = received, lost = lost, unknown = unknown,
        isReplyLeg = false,
        currentFromIdx = null, currentToIdx = null, segmentProgress = 0f,
        activeHopDeviceIdx = null,
        burstDeviceIdx = null, burstProgress = 0f, burstKind = null, burstLabel = null,
        finished = false,
        statusText = "Preparing packet #${(pktIdx + 2).coerceAtMost(totalPackets)}…"
    )
}

/** Compact floating HUD showing live simulated ping stats and Cisco-style playback controls. */
@Composable
fun PingSimulationHud(
    doc: PtDocument,
    result: ConnectivityResult,
    frame: PingAnimFrame,
    speed: Float,
    onTogglePlay: () -> Unit,
    onReplay: () -> Unit,
    onCycleSpeed: () -> Unit,
    onInspectDetails: () -> Unit,
    onRetryBestEffort: (() -> Unit)? = null,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val srcName = doc.devices.getOrNull(result.sourceDeviceIndex)?.name ?: "Src"
    val dstName = doc.devices.getOrNull(result.destDeviceIndex)?.name ?: "Dst"
    val accent = when (result.verdict) {
        ConnectivityVerdict.LIKELY_REACHABLE -> Color(0xFF0E8A5F)
        ConnectivityVerdict.LIKELY_UNREACHABLE -> Color(0xFFC43B3B)
        ConnectivityVerdict.CANNOT_DETERMINE -> Color(0xFFB56C10)
    }
    val lossPct = if (frame.sent > 0 && result.verdict != ConnectivityVerdict.CANNOT_DETERMINE) {
        (frame.lost * 100) / frame.sent
    } else 0

    Surface(
        modifier = modifier
            .widthIn(max = 560.dp)
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 8.dp),
        shape = RoundedCornerShape(14.dp),
        color = Color.White.copy(alpha = 0.97f),
        shadowElevation = 8.dp,
        border = BorderStroke(1.2.dp, accent.copy(alpha = 0.35f))
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Box(Modifier.size(8.dp).background(accent, CircleShape))
                Text(
                    srcName,
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp,
                    color = Color(0xFF0F172A),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Icon(
                    Icons.AutoMirrored.Rounded.ArrowForward,
                    contentDescription = null,
                    modifier = Modifier.size(13.dp),
                    tint = Color(0xFF64748B)
                )
                Text(
                    dstName,
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp,
                    color = Color(0xFF0F172A),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Spacer(Modifier.weight(1f))
                if (result.verdict != ConnectivityVerdict.LIKELY_REACHABLE) {
                    val fileTag = if (doc.isActivity) "PKA" else "PKT"
                    SourceBadgePill(
                        source = if (result.diagnosticSource == DiagnosticSource.APP_LIMITATION) "APP" else "PKA",
                        text = if (result.diagnosticSource == DiagnosticSource.APP_LIMITATION) "APP" else fileTag
                    )
                }
                Surface(shape = RoundedCornerShape(6.dp), color = Color(0xFFEFF6FF)) {
                    Text(
                        "Offline Sim",
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFF1D4ED8),
                        maxLines = 1
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    frame.statusText,
                    fontSize = 11.5.sp,
                    color = accent,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                val canTryBestEffort = onRetryBestEffort != null && (
                    result.verdict == ConnectivityVerdict.CANNOT_DETERMINE ||
                        result.code == "NO_IP" ||
                        result.code == "NO_DEST_IP"
                    )
                if (canTryBestEffort) {
                    FilledTonalButton(
                        onClick = onRetryBestEffort!!,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("pt_ping_best_effort_button"),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = Color(0xFFFEF3C7),
                            contentColor = Color(0xFF92400E)
                        )
                    ) {
                        Text("Best-Effort", fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    }
                }
                if (result.verdict != ConnectivityVerdict.LIKELY_REACHABLE) {
                    TextButton(
                        onClick = onInspectDetails,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("pt_ping_why_button"),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Icon(Icons.Rounded.Info, contentDescription = null, modifier = Modifier.size(14.dp), tint = accent)
                        Spacer(Modifier.width(3.dp))
                        Text("Why?", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = accent, maxLines = 1)
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                // Live packet counters
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatMini("Sent", "${frame.sent}", Color(0xFF334155))
                    StatMini("Rcvd", "${frame.received}", Color(0xFF0E8A5F))
                    if (result.verdict == ConnectivityVerdict.CANNOT_DETERMINE) {
                        StatMini("Unk", "${frame.unknown}", Color(0xFFB56C10))
                    } else {
                        StatMini("Lost", "${frame.lost} ($lossPct%)", if (frame.lost > 0) Color(0xFFC43B3B) else Color(0xFF64748B))
                    }
                }

                // Playback controls (all 48dp accessible touch targets)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = onTogglePlay,
                        modifier = Modifier.testTag("pt_ping_play_pause")
                    ) {
                        Icon(
                            if (frame.isPlaying && !frame.finished) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = if (frame.isPlaying && !frame.finished) "Pause simulation" else "Play simulation",
                            tint = Color(0xFF2563EB)
                        )
                    }
                    IconButton(
                        onClick = onReplay,
                        modifier = Modifier.testTag("pt_ping_replay")
                    ) {
                        Icon(Icons.Rounded.Replay, contentDescription = "Replay ping", tint = Color(0xFF334155))
                    }
                    TextButton(
                        onClick = onCycleSpeed,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("pt_ping_speed"),
                        contentPadding = PaddingValues(horizontal = 6.dp)
                    ) {
                        Text("${if (speed == 1f) "1" else speed}×", fontSize = 12.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                    }
                    IconButton(
                        onClick = onClose,
                        modifier = Modifier.testTag("pt_ping_close")
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = "Stop simulation", tint = Color(0xFF64748B))
                    }
                }
            }
        }
    }
}

/** Modal breakdown explaining PKA vs APP, code, device, config line, what, why, how, plus Best-Effort & PT CLI copy. */
@Composable
fun ConnectivityDiagnosticDialog(
    doc: PtDocument,
    result: ConnectivityResult,
    onOpenCheckTab: (() -> Unit)? = null,
    onRetryBestEffort: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    var copiedCli by remember(result) { mutableStateOf(false) }

    val srcName = doc.devices.getOrNull(result.sourceDeviceIndex)?.name ?: "Source"
    val dstName = doc.devices.getOrNull(result.destDeviceIndex)?.name ?: "Destination"
    val isAppLimit = result.diagnosticSource == DiagnosticSource.APP_LIMITATION
    val fileTag = if (doc.isActivity) "PKA" else "PKT"
    val sourceCode = when (result.diagnosticSource) {
        DiagnosticSource.APP_LIMITATION -> "APP"
        DiagnosticSource.PKA_CONFIG -> "PKA"
        DiagnosticSource.NONE -> "OK"
    }
    val sourceBadgeLabel = when (result.diagnosticSource) {
        DiagnosticSource.APP_LIMITATION -> "APP"
        DiagnosticSource.PKA_CONFIG -> fileTag
        DiagnosticSource.NONE -> "OK"
    }
    val cliCommands = remember(result) { PingEngine.verificationCommands(result) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("$srcName > $dstName", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SourceBadgePill(source = sourceCode, text = sourceBadgeLabel)
                    Surface(shape = RoundedCornerShape(6.dp), color = Color(0xFFF1F5F9)) {
                        Text(
                            result.code.ifBlank { if (result.verdict == ConnectivityVerdict.LIKELY_REACHABLE) "OK" else "ERROR" },
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            fontSize = 10.5.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF0F172A)
                        )
                    }
                    if (result.device.isNotBlank()) {
                        Surface(shape = RoundedCornerShape(6.dp), color = Color(0xFFEFF6FF)) {
                            Text(
                                result.device,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF1D4ED8)
                            )
                        }
                    }
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                DiagnosticRow("What happened", result.whatHappened.ifBlank { result.headline.ifBlank { "No summary returned." } })
                DiagnosticRow("Why", result.whyItHappened.ifBlank { result.summary.ifBlank { "See details above." } })
                DiagnosticRow(if (isAppLimit) "How to check / overcome" else "How to fix", result.howToFix.ifBlank { "Inspect the device Running config." })

                if (result.line.isNotBlank()) {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("CONFIG LINE", fontSize = 10.sp, fontWeight = FontWeight.ExtraBold, color = Color(0xFF475569))
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = Color(0xFF0F172A),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                result.line,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                fontSize = 11.5.sp,
                                fontFamily = FontFamily.Monospace,
                                color = Color(0xFFE2E8F0)
                            )
                        }
                    }
                }

                if (result.bypassedLines.isNotEmpty()) {
                    val (dhcpNotes, skippedLines) = result.bypassedLines.partition { it.contains(" DHCP=") }
                    val noteText = buildList {
                        if (dhcpNotes.isNotEmpty()) {
                            add("Simulated DHCP lease: ${dhcpNotes.joinToString("; ")}")
                        }
                        if (skippedLines.isNotEmpty()) {
                            add("Best-Effort bypassed ${skippedLines.size} line(s): ${skippedLines.joinToString("; ")}")
                        }
                    }.joinToString("\n")
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = Color(0xFFFEF3C7),
                        border = BorderStroke(1.dp, Color(0xFFF59E0B))
                    ) {
                        Text(
                            noteText,
                            modifier = Modifier.padding(8.dp),
                            fontSize = 11.sp,
                            color = Color(0xFF92400E)
                        )
                    }
                }

                val canUseBestEffort = result.code == "UNSUPPORTED" || result.code == "NO_IP" || result.code == "NO_DEST_IP"
                if (canUseBestEffort && onRetryBestEffort != null) {
                    Button(
                        onClick = {
                            onDismiss()
                            onRetryBestEffort()
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("pt_diag_best_effort_btn"),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB45309))
                    ) {
                        Text(
                            if (result.code == "UNSUPPORTED") "Simulate Best-Effort (Skip Limit)" else "Enable Best-Effort (Auto DHCP)",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                OutlinedButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(cliCommands))
                        copiedCli = true
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("pt_diag_copy_cli_btn")
                ) {
                    Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (copiedCli) "PT CLI Commands Copied!" else "Copy PT Verification CLI", fontSize = 12.sp)
                }
            }
        },
        confirmButton = {
            if (onOpenCheckTab != null) {
                TextButton(onClick = {
                    onDismiss()
                    onOpenCheckTab()
                }) { Text("Full Path Trace") }
            } else {
                TextButton(onClick = onDismiss) { Text("OK") }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}

@Composable
private fun DiagnosticRow(title: String, body: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title.uppercase(), fontSize = 10.sp, fontWeight = FontWeight.ExtraBold, color = Color(0xFF475569))
        Text(body, fontSize = 12.5.sp, color = Color(0xFF0F172A), lineHeight = 17.sp)
    }
}

@Composable
private fun StatMini(label: String, value: String, color: Color) {
    Column(horizontalAlignment = Alignment.Start) {
        Text(label, fontSize = 9.5.sp, color = Color(0xFF64748B))
        Text(value, fontSize = 11.5.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = color)
    }
}

/** Compact inline Source -> Destination Ping selector bar right above the topology canvas. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QuickPingBar(
    devices: List<PtDevice>,
    sourceIndex: Int,
    destIndex: Int,
    onSelectSource: (Int) -> Unit,
    onSelectDest: (Int) -> Unit,
    onSwap: () -> Unit,
    onSendPing: () -> Unit,
    onDismiss: () -> Unit
) {
    Surface(
        color = Color(0xFFEFF6FF),
        border = BorderStroke(1.dp, Color(0xFFBFDBFE))
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                MiniDeviceSelector(
                    label = "From",
                    devices = devices,
                    selectedIndex = sourceIndex,
                    onSelect = onSelectSource,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = onSwap, modifier = Modifier.testTag("pt_quick_ping_swap")) {
                    Icon(Icons.Rounded.SwapHoriz, contentDescription = "Swap source and destination", tint = Color(0xFF1D4ED8))
                }
                MiniDeviceSelector(
                    label = "To",
                    devices = devices,
                    selectedIndex = destIndex,
                    onSelect = onSelectDest,
                    modifier = Modifier.weight(1f)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    "Simulates 4 ICMP packets offline",
                    fontSize = 11.sp,
                    color = Color(0xFF1E40AF)
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text("Close", fontSize = 12.sp)
                    }
                    Button(
                        onClick = onSendPing,
                        enabled = devices.size >= 2,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("pt_quick_ping_send"),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                    ) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Ping", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MiniDeviceSelector(
    label: String,
    devices: List<PtDevice>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }
    val dev = devices.getOrNull(selectedIndex)
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = !expanded },
        modifier = modifier
    ) {
        OutlinedTextField(
            value = dev?.name ?: "Pick",
            onValueChange = {},
            readOnly = true,
            singleLine = true,
            label = { Text(label, fontSize = 11.sp) },
            textStyle = LocalTextStyle.current.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = Color.White,
                unfocusedContainerColor = Color.White
            ),
            modifier = Modifier
                .fillMaxWidth()
                .menuAnchor(MenuAnchorType.PrimaryNotEditable)
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            devices.forEach { d ->
                val ip = d.interfaces.firstOrNull { !it.ipAddress.isNullOrBlank() }?.ipAddress
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(d.name, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                            Text("${d.category.displayLabel}${ip?.let { " · $it" } ?: ""}", fontSize = 11.sp, color = Color(0xFF64748B))
                        }
                    },
                    onClick = {
                        onSelect(d.index)
                        expanded = false
                    }
                )
            }
        }
    }
}
