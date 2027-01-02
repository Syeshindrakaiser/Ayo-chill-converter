package com.example.ui.screens

import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.HealthAndSafety
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.example.converter.OutputFileRef
import com.example.packettracer.AutoFix
import com.example.packettracer.DiagnoseIssue
import com.example.packettracer.PingEngine
import com.example.packettracer.PingEngineResult
import com.example.packettracer.PkaSave
import com.example.packettracer.PtCli
import com.example.packettracer.PtDocument

/**
 * Modal dialog displaying all issues found by [PingEngine.diagnose], separated clearly
 * by [PKA] (activity config) vs [APP] (engine limitation / crash), plus a Best-Effort
 * toggle to overcome unsimulated-feature stops.
 */
@Composable
fun PacketTracerDiagnoseDialog(
    doc: PtDocument,
    bestEffort: Boolean,
    onToggleBestEffort: (Boolean) -> Unit,
    onOpenDevice: (String) -> Unit,
    onDismiss: () -> Unit,
    pingSourceIndex: Int? = null,
    pingDestIndex: Int? = null,
    sharedCli: PtCli? = null,
    externalWriteMode: Boolean? = null,
    onToggleWriteMode: ((Boolean) -> Unit)? = null,
    onNetworkEdited: (() -> Unit)? = null,
    onOpenSavedFile: ((Uri, String) -> Unit)? = null,
    onShareSavedFile: ((Uri, String, String) -> Unit)? = null
) {
    val producedCli by produceState<PtCli?>(initialValue = sharedCli, doc, sharedCli) {
        value = sharedCli ?: withContext(Dispatchers.Default) { PtCli.forDoc(doc) }
    }
    val cli = sharedCli ?: producedCli
    val net = cli?.original
    var rev by remember { mutableIntStateOf(0) }
    var showCli by remember { mutableStateOf(false) }
    var localWriteMode by remember(cli) { mutableStateOf(cli?.writeMode ?: false) }
    val writeMode = externalWriteMode ?: localWriteMode
    var status by remember { mutableStateOf("") }
    var autoFixBusy by remember { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var autoFixResult by remember(net) { mutableStateOf<AutoFix.Result?>(null) }
    var autoFixSaveResult by remember(net) { mutableStateOf<PkaSave.SaveResult?>(null) }
    val activeNet = remember(cli, rev) { cli?.net }
    val fileBadgeLabel = if (doc.isActivity) "PKA" else "PKT"
    val pingPair = remember(doc, pingSourceIndex, pingDestIndex) {
        val srcName = pingSourceIndex?.let { doc.devices.getOrNull(it)?.name }
            ?: doc.devices.firstOrNull { it.category.name in setOf("PC", "LAPTOP", "SERVER") }?.name
            ?: doc.devices.firstOrNull()?.name
        val dstName = pingDestIndex?.let { doc.devices.getOrNull(it)?.name }
            ?: doc.devices.lastOrNull { it.name != srcName && it.category.name in setOf("PC", "LAPTOP", "SERVER") }?.name
            ?: doc.devices.firstOrNull { it.name != srcName }?.name
        if (srcName != null && dstName != null) srcName to dstName else null
    }
    val fixedPingResult by produceState<PingEngineResult?>(
        initialValue = null,
        autoFixResult,
        activeNet,
        rev,
        pingPair,
        bestEffort
    ) {
        val currentNet = activeNet
        val fixed = autoFixResult
        val pair = pingPair
        value = if (fixed == null || currentNet == null || pair == null) {
            null
        } else {
            withContext(Dispatchers.Default) {
                try {
                    PingEngine.ping(currentNet, pair.first, pair.second, bestEffort = bestEffort)
                } catch (e: Throwable) {
                    PingEngineResult(
                        ok = null,
                        source = "APP",
                        code = "APP_CRASH",
                        device = "",
                        line = "",
                        what = e.message?.takeIf { it.isNotBlank() } ?: e::class.java.simpleName,
                        why = "Error while rerunning ping on the fixed copy.",
                        how = "Report this text with the file.",
                        path = emptyList()
                    )
                }
            }
        }
    }
    val diagnoseState by produceState<Pair<List<DiagnoseIssue>, Int>?>(
        initialValue = activeNet?.let { PingEngine.getCachedDiagnose(it, bestEffort) },
        activeNet,
        rev,
        bestEffort
    ) {
        val currentNet = activeNet
        if (currentNet == null) {
            value = null
            return@produceState
        }
        PingEngine.getCachedDiagnose(currentNet, bestEffort)?.let { cached ->
            value = cached
            return@produceState
        }
        value = null
        val cancelled = AtomicBoolean(false)
        val completionHandle = coroutineContext.job.invokeOnCompletion { cancelled.set(true) }
        try {
            val result = withContext(Dispatchers.Default) {
                try {
                    PingEngine.diagnoseWithCount(
                        net = currentNet,
                        bestEffort = bestEffort,
                        shouldCancel = { cancelled.get() }
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    listOf(
                        DiagnoseIssue(
                            source = "APP",
                            code = "APP_CRASH",
                            device = "",
                            what = e.message?.takeIf { it.isNotBlank() } ?: e::class.java.simpleName,
                            how = "Report this text with the file."
                        )
                    ) to 0
                }
            }
            if (!cancelled.get()) {
                value = result
            }
        } finally {
            completionHandle.dispose()
        }
    }
    val issues = remember(diagnoseState, doc) {
        diagnoseState?.first.orEmpty().map {
            it.copy(how = it.how + "\n" + com.example.packettracer.Explain.note(doc, it.source == "APP", it.code, it.device))
        }
    }
    val bypassedCount = diagnoseState?.second ?: 0
    val isLoadingDiagnose = cli == null || diagnoseState == null
    val isUnconfiguredNetwork = remember(activeNet, rev) {
        val current = activeNet ?: return@remember false
        current.devices.isNotEmpty() && current.devices.none { d ->
            !d.ip.isNullOrBlank() ||
                d.dhcp ||
                d.config.any { it.trim().startsWith("ip address ", ignoreCase = true) }
        }
    }
    val pkaCount = remember(issues) { issues.count { it.source == "PKA" } }
    val appCount = remember(issues) { issues.count { it.source != "PKA" } }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .widthIn(max = 620.dp)
                .fillMaxHeight(0.88f),
            shape = RoundedCornerShape(18.dp),
            color = Color(0xFFF8FAFC),
            shadowElevation = 12.dp
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Header
                Surface(color = Color.White, shadowElevation = 2.dp) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            Icons.Rounded.HealthAndSafety,
                            contentDescription = null,
                            tint = Color(0xFF1D4ED8),
                            modifier = Modifier.size(22.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "Network Diagnose",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF0F172A),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                SourceBadgePill(source = "PKA", text = "$fileBadgeLabel: $pkaCount")
                                SourceBadgePill(source = "APP", text = "APP: $appCount")
                            }
                        }
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier.testTag("pt_diagnose_close")
                        ) {
                            Icon(Icons.Rounded.Close, contentDescription = "Close diagnose")
                        }
                    }
                }

                // Best-Effort mode toggle card (overcome unsimulated limits)
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    shape = RoundedCornerShape(12.dp),
                    color = if (bestEffort) Color(0xFFFEF3C7) else Color.White,
                    border = BorderStroke(1.dp, if (bestEffort) Color(0xFFF59E0B) else Color(0xFFE2E8F0))
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            Icons.Rounded.Tune,
                            contentDescription = null,
                            tint = if (bestEffort) Color(0xFFB45309) else Color(0xFF475569),
                            modifier = Modifier.size(20.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "Best-Effort Mode (Bypass Limits)",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF0F172A)
                            )
                            Text(
                                text = if (bestEffort && bypassedCount > 0) {
                                    "Bypassing $bypassedCount remaining unsimulated line(s) (e.g. PBR, VRF)."
                                } else {
                                    "Skip remaining unsimulated lines (e.g. PBR, QoS, VRF) instead of halting."
                                },
                                fontSize = 11.sp,
                                color = if (bestEffort) Color(0xFF92400E) else Color(0xFF475569),
                                fontWeight = if (bestEffort) FontWeight.Medium else FontWeight.Normal,
                                lineHeight = 15.sp
                            )
                        }
                        Switch(
                            checked = bestEffort,
                            onCheckedChange = onToggleBestEffort,
                            modifier = Modifier.testTag("pt_diagnose_best_effort_switch")
                        )
                    }
                }

                // Safe in-memory Auto Fix & Reset actions (.pka file is never modified)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        enabled = !autoFixBusy && cli != null,
                        onClick = {
                            val currentCli = cli ?: return@Button
                            autoFixBusy = true
                            scope.launch {
                                val applied = withContext(Dispatchers.Default) {
                                    // Addresses from the map come first, then instruction-reading + auto-cabling + usual repairs
                                    val addressed = com.example.packettracer.AddressPlan.apply(doc, currentCli)
                                    val repaired = AutoFix.apply(currentCli, bestEffort, doc = doc)
                                    repaired.copy(changes = addressed + repaired.changes)
                                }
                                autoFixResult = applied
                                autoFixSaveResult = if (applied.changes.isNotEmpty() && doc.sourcePath != null) {
                                    withContext(Dispatchers.IO) {
                                        PkaSave.saveWithResult(
                                            context = context.applicationContext,
                                            doc = doc,
                                            before = currentCli.original,
                                            after = currentCli.net,
                                            bestEffort = bestEffort
                                        )
                                    }
                                } else {
                                    null
                                }
                                autoFixBusy = false
                                rev++
                                onNetworkEdited?.invoke()
                            }
                        },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("pt_diagnose_auto_fix_button"),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1D4ED8))
                    ) {
                        Icon(
                            Icons.Rounded.AutoFixHigh,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            if (autoFixBusy) "Fixing & Saving..." else "Auto Fix",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                    if (autoFixResult != null || (cli?.hasEdits() == true)) {
                        OutlinedButton(
                            onClick = {
                                cli?.reset()
                                autoFixResult = null
                                autoFixSaveResult = null
                                status = ""
                                rev++
                                onNetworkEdited?.invoke()
                            },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("pt_diagnose_reset_button"),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Icon(
                                Icons.Rounded.RestartAlt,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("Reset", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
                        }
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        enabled = cli != null,
                        onClick = { showCli = !showCli },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("pt_diagnose_cli_button")
                    ) {
                        Text(if (showCli) "Issues" else "CLI", maxLines = 1, softWrap = false)
                    }
                    Text(
                        text = if (writeMode) "Read / Write" else "Read-Only",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (writeMode) Color(0xFF1D4ED8) else Color(0xFF475569),
                        maxLines = 1,
                        softWrap = false
                    )
                    Switch(
                        checked = writeMode,
                        enabled = cli != null,
                        onCheckedChange = { enabled ->
                            localWriteMode = enabled
                            cli?.writeMode = enabled
                            onToggleWriteMode?.invoke(enabled)
                        },
                        modifier = Modifier.testTag("pt_diagnose_write_switch")
                    )
                    TextButton(
                        enabled = cli != null,
                        onClick = {
                            val currentCli = cli ?: return@TextButton
                            clipboard.setText(androidx.compose.ui.text.AnnotatedString(currentCli.script()))
                            status = "Commands copied"
                        },
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) { Text("Copy", maxLines = 1, softWrap = false) }
                    TextButton(
                        enabled = writeMode && cli != null && net != null && cli.hasEdits(),
                        onClick = {
                            val currentCli = cli ?: return@TextButton
                            val origNet = net ?: return@TextButton
                            status = "Saving..."
                            val changed = currentCli.net
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    PkaSave.saveWithResult(context.applicationContext, doc, origNet, changed, bestEffort)
                                }
                                autoFixSaveResult = res
                                status = res.message
                            }
                        },
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) { Text("Save", maxLines = 1, softWrap = false) }
                }
                if (status.isNotEmpty()) Text(status, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 12.dp))

                if (showCli && cli != null) {
                    PacketTracerCliPanel(
                        cli = cli,
                        onChanged = {
                            rev++
                            onNetworkEdited?.invoke()
                        },
                        writeMode = writeMode,
                        modifier = Modifier.weight(1f).fillMaxWidth().padding(bottom = 8.dp)
                    )
                } else if (isLoadingDiagnose) {
                    Box(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            CircularProgressIndicator()
                            Text("Analyzing network configuration...", fontSize = 12.5.sp, color = Color(0xFF475569))
                        }
                    }
                } else if (issues.isEmpty() && autoFixResult == null) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(24.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            if (isUnconfiguredNetwork) Icons.Rounded.Info else Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = if (isUnconfiguredNetwork) Color(0xFFB45309) else Color(0xFF0E8A5F),
                            modifier = Modifier.size(48.dp)
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(
                            if (isUnconfiguredNetwork) {
                                "Unconfigured lab — no IP addresses set"
                            } else {
                                "No configuration problems found"
                            },
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp,
                            color = Color(0xFF0F172A),
                            textAlign = TextAlign.Center
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            if (isUnconfiguredNetwork) {
                                "None of the ${doc.devices.size} devices have IP addresses or DHCP enabled yet, so pings cannot run. Configure IPs in Packet Tracer or toggle Read / Write to edit."
                            } else {
                                "All checks in pingEngine v2 diagnose passed for ${doc.devices.size} devices."
                            },
                            fontSize = 12.5.sp,
                            color = Color(0xFF475569),
                            textAlign = TextAlign.Center
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .testTag("pt_diagnose_list"),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        autoFixResult?.let { fixed ->
                            item(key = "auto_fix_summary") {
                                AutoFixSummaryCard(
                                    unfixed = fixed.unfixed,
                                    changes = fixed.changes,
                                    fileExtension = if (doc.isActivity) ".pka" else ".pkt",
                                    hasRemainingIssues = issues.isNotEmpty(),
                                    pingPair = pingPair,
                                    pingResult = fixedPingResult,
                                    saveResult = autoFixSaveResult,
                                    onOpenSavedFile = onOpenSavedFile?.let { opener ->
                                        { ref ->
                                            onDismiss()
                                            opener(ref.uri, ref.mimeType)
                                        }
                                    },
                                    onShareSavedFile = onShareSavedFile?.let { sharer ->
                                        { ref -> sharer(ref.uri, ref.mimeType, ref.fileName) }
                                    }
                                )
                            }
                        }
                        if (issues.isEmpty()) {
                            item(key = "no_issues_after_fix") {
                                val pingStillFailing = fixedPingResult?.ok == false
                                val showWarning = isUnconfiguredNetwork || pingStillFailing
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (showWarning) Color(0xFFFEF3C7) else Color(0xFFDFF5EC),
                                    border = BorderStroke(1.dp, if (showWarning) Color(0xFFF59E0B) else Color(0xFF86EFAC))
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Icon(
                                            if (showWarning) Icons.Rounded.Info else Icons.Rounded.CheckCircle,
                                            contentDescription = null,
                                            tint = if (showWarning) Color(0xFFB45309) else Color(0xFF0E8A5F),
                                            modifier = Modifier.size(20.dp)
                                        )
                                        Text(
                                            text = when {
                                                isUnconfiguredNetwork ->
                                                    "Ports were updated in memory, but this starter lab still has no IP addresses configured. Static IPs or DHCP must be configured manually."
                                                pingStillFailing ->
                                                    "Auto Fix repaired all fixable configuration conflicts, though ${pingPair?.first} > ${pingPair?.second} still stops (${fixedPingResult?.code?.ifBlank { "FAIL" }} — Auto Fix cannot do this fix yet)."
                                                else ->
                                                    "No configuration problems remain on the in-memory fixed copy."
                                            },
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (showWarning) Color(0xFF92400E) else Color(0xFF065F46)
                                        )
                                    }
                                }
                            }
                        } else {
                            items(issues) { issue ->
                                DiagnoseIssueCard(
                                    issue = issue,
                                    fileBadgeLabel = fileBadgeLabel,
                                    canInspect = issue.device.isNotBlank() && doc.devices.any { it.name == issue.device },
                                    onInspect = {
                                        onDismiss()
                                        onOpenDevice(issue.device)
                                    }
                                )
                            }
                        }
                        item { Spacer(Modifier.height(8.dp)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun AutoFixSummaryCard(
    changes: List<String>,
    unfixed: List<String>,
    fileExtension: String,
    hasRemainingIssues: Boolean,
    pingPair: Pair<String, String>?,
    pingResult: PingEngineResult?,
    saveResult: PkaSave.SaveResult? = null,
    onOpenSavedFile: ((OutputFileRef) -> Unit)? = null,
    onShareSavedFile: ((OutputFileRef) -> Unit)? = null
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("pt_diagnose_auto_fix_summary"),
        shape = RoundedCornerShape(12.dp),
        color = Color(0xFFEFF6FF),
        border = BorderStroke(1.dp, Color(0xFFBFDBFE))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    "Auto Fix Applied (${changes.size} change${if (changes.size == 1) "" else "s"})",
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFF1E3A8A),
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                SourceBadgePill(
                    source = if (saveResult?.success == true) "SAVED" else "MEM",
                    text = if (saveResult?.success == true) "FILE WRITTEN" else "IN-MEMORY"
                )
            }
            if (pingResult != null && pingResult.ok == false) {
                Text(
                    "Auto Fix cannot do this fix yet for ping ${pingPair?.first} > ${pingPair?.second}: ${pingResult.what}\nWhy: ${pingResult.why}\nHow to fix manually: ${pingResult.how.substringBefore('\n')}",
                    fontSize = 11.sp, color = Color(0xFF991B1B)
                )
            }
            if (unfixed.isNotEmpty()) {
                Text("Auto Fix cannot fix yet (${unfixed.size})", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color(0xFF991B1B))
                unfixed.forEach { Text(it, fontSize = 11.sp, color = Color(0xFF991B1B)) }
            }
            if (saveResult != null) {
                val savedOk = saveResult.success
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (savedOk) Color(0xFFDFF5EC) else Color(0xFFFCE6E6),
                    border = BorderStroke(1.dp, if (savedOk) Color(0xFF86EFAC) else Color(0xFFFCA5A5)),
                    modifier = Modifier.fillMaxWidth().testTag("pt_diagnose_saved_file_banner")
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            saveResult.message,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (savedOk) Color(0xFF065F46) else Color(0xFF991B1B)
                        )
                        saveResult.fileRef?.let { ref ->
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (onOpenSavedFile != null) {
                                    FilledTonalButton(
                                        onClick = { onOpenSavedFile(ref) },
                                        modifier = Modifier.heightIn(min = 48.dp).testTag("pt_diagnose_open_fixed"),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                    ) {
                                        Icon(Icons.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(15.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Open Fixed $fileExtension", fontSize = 11.5.sp, maxLines = 1, softWrap = false)
                                    }
                                }
                                if (onShareSavedFile != null) {
                                    OutlinedButton(
                                        onClick = { onShareSavedFile(ref) },
                                        modifier = Modifier.heightIn(min = 48.dp).testTag("pt_diagnose_share_fixed"),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                    ) {
                                        Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(15.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Share", fontSize = 11.5.sp, maxLines = 1, softWrap = false)
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                Text(
                    "Original $fileExtension file is unchanged. Tap Reset to restore.",
                    fontSize = 11.sp,
                    color = Color(0xFF1E40AF)
                )
            }
            if (changes.isEmpty()) {
                Text(
                    if (hasRemainingIssues) {
                        "Auto Fix cannot do the remaining fix(es) yet — see the reasons above."
                    } else {
                        "No safe power-on, port, trunk, or routing changes needed."
                    },
                    fontSize = 11.5.sp,
                    color = Color(0xFF334155)
                )
            } else {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Color(0xFF0F172A),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        changes.forEach { change ->
                            Text(
                                text = "• $change",
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = Color(0xFFE2E8F0)
                            )
                        }
                    }
                }
            }
            if (pingPair != null && pingResult != null) {
                val (src, dst) = pingPair
                val pingOk = pingResult.ok == true
                val pingSource = when (pingResult.source) {
                    "APP" -> "APP"
                    "PKA" -> "PKA"
                    else -> if (pingOk) "OK" else "APP"
                }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (pingOk) Color(0xFFDFF5EC) else Color.White,
                    border = BorderStroke(
                        1.dp,
                        if (pingOk) Color(0xFF86EFAC) else Color(0xFFE2E8F0)
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("pt_diagnose_fixed_ping_result")
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            SourceBadgePill(
                                source = pingSource,
                                text = if (pingOk) "OK" else pingResult.code.ifBlank { "FAIL" }
                            )
                            Text(
                                "Ping rerun: $src > $dst",
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (pingOk) Color(0xFF065F46) else Color(0xFF0F172A),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text(
                            pingResult.what.ifBlank { if (pingOk) "Ping success" else "Ping failed" },
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = Color(0xFF0F172A)
                        )
                        if (pingResult.why.isNotBlank()) {
                            Text(
                                pingResult.why,
                                fontSize = 11.sp,
                                color = Color(0xFF334155),
                                lineHeight = 15.sp
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DiagnoseIssueCard(
    issue: DiagnoseIssue,
    fileBadgeLabel: String,
    canInspect: Boolean,
    onInspect: () -> Unit
) {
    val isPka = issue.source == "PKA"
    val border = if (isPka) Color(0xFFFCA5A5) else Color(0xFFFCD34D)
    val accent = if (isPka) Color(0xFF991B1B) else Color(0xFF92400E)

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Color.White,
        border = BorderStroke(1.dp, border)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                SourceBadgePill(
                    source = issue.source,
                    text = if (isPka) fileBadgeLabel else issue.source
                )
                Surface(shape = RoundedCornerShape(6.dp), color = Color(0xFFF1F5F9)) {
                    Text(
                        issue.code.ifBlank { "ERROR" },
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF0F172A),
                        maxLines = 1
                    )
                }
                if (canInspect) {
                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                        TextButton(
                            onClick = onInspect,
                            modifier = Modifier.heightIn(min = 48.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                        ) {
                            Text(
                                "${issue.device} >",
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = accent,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                } else if (issue.device.isNotBlank()) {
                    Text(
                        issue.device,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = accent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.End,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            Text(
                issue.what.ifBlank { "Issue detected (${issue.code})" },
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color(0xFF0F172A)
            )
            if (issue.line.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = Color(0xFF0F172A),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        issue.line,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFFE2E8F0)
                    )
                }
            }
            if (issue.how.isNotBlank()) {
                Text(
                    "How: ${issue.how}",
                    fontSize = 11.5.sp,
                    color = Color(0xFF334155),
                    lineHeight = 16.sp
                )
            }
        }
    }
}

@Composable
fun SourceBadgePill(source: String, text: String = source) {
    val (bg, fg) = when (source.uppercase()) {
        "PKA" -> Color(0xFFFEE2E2) to Color(0xFF991B1B)
        "APP" -> Color(0xFFFEF3C7) to Color(0xFF92400E)
        else -> Color(0xFFDFF5EC) to Color(0xFF065F46)
    }
    Surface(shape = RoundedCornerShape(6.dp), color = bg) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            fontSize = 10.sp,
            fontWeight = FontWeight.ExtraBold,
            color = fg,
            maxLines = 1
        )
    }
}
