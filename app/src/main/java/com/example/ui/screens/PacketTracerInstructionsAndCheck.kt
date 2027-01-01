package com.example.ui.screens

import android.webkit.WebSettings
import android.webkit.WebView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.HealthAndSafety
import androidx.compose.material.icons.rounded.Help
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Tune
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.packettracer.*

@Composable
fun PacketTracerInstructionsPane(
    doc: PtDocument,
    onShowTopology: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (doc.instructionPages.isEmpty()) {
        Column(
            modifier = modifier.fillMaxSize().background(Color.White).padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(Icons.Rounded.Info, contentDescription = null, modifier = Modifier.size(48.dp), tint = Color(0xFF2563EB))
            Spacer(Modifier.height(12.dp))
            Text(
                "No Activity Instructions",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = Color(0xFF14202B)
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "This file does not contain student activity instructions. Displaying the network topology only.",
                style = MaterialTheme.typography.bodyMedium,
                color = Color(0xFF5A6B7B)
            )
            Spacer(Modifier.height(16.dp))
            Button(onClick = onShowTopology) {
                Text("View Network Topology")
            }
        }
        return
    }

    var pageIndex by remember(doc) { mutableIntStateOf(0) }
    val safePage = pageIndex.coerceIn(0, doc.instructionPages.lastIndex)
    val html = doc.instructionPages[safePage]

    Column(modifier = modifier.fillMaxSize().background(Color.White)) {
        if (doc.instructionPages.size > 1) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFFF8FAFC))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    "Instruction Page ${safePage + 1} of ${doc.instructionPages.size}",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF14202B)
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { if (pageIndex > 0) pageIndex-- },
                        enabled = safePage > 0,
                        modifier = Modifier.height(48.dp)
                    ) { Text("Prev") }
                    OutlinedButton(
                        onClick = { if (pageIndex < doc.instructionPages.lastIndex) pageIndex++ },
                        enabled = safePage < doc.instructionPages.lastIndex,
                        modifier = Modifier.height(48.dp)
                    ) { Text("Next") }
                }
            }
            HorizontalDivider(color = Color(0xFFE2E8F0))
        }

        AndroidView(
            factory = { ctx ->
                WebView(ctx).apply {
                    settings.javaScriptEnabled = false
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.blockNetworkLoads = true
                    settings.loadsImagesAutomatically = true
                    settings.useWideViewPort = false
                    settings.loadWithOverviewMode = true
                    settings.cacheMode = WebSettings.LOAD_NO_CACHE
                    settings.builtInZoomControls = true
                    settings.displayZoomControls = false
                }
            },
            update = { webView ->
                if (webView.tag != html) {
                    webView.tag = html
                    webView.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
                }
            },
            modifier = Modifier.weight(1f).fillMaxWidth().testTag("pt_instructions_webview")
        )
    }
}

@Composable
fun PacketTracerConnectivityPane(
    doc: PtDocument,
    sourceIndex: Int,
    destIndex: Int,
    result: ConnectivityResult?,
    onSelectSource: (Int) -> Unit,
    onSelectDest: (Int) -> Unit,
    onSwap: () -> Unit,
    onRunCheck: () -> Unit,
    onViewOnTopology: () -> Unit,
    bestEffort: Boolean = false,
    onToggleBestEffort: (Boolean) -> Unit = {},
    onOpenDiagnose: () -> Unit = {},
    diagnoseIssueCount: Int = 0,
    onRetryBestEffort: () -> Unit = { onToggleBestEffort(true); onRunCheck() },
    modifier: Modifier = Modifier
) {
    val clipboard = LocalClipboardManager.current
    var copiedCli by remember(result) { mutableStateOf(false) }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    var jump by remember { mutableStateOf(0) }
    // The result card sits below the fold, so bring it into view
    androidx.compose.runtime.LaunchedEffect(jump, result) {
        if (jump > 0 && result != null) listState.animateScrollToItem(2)
    }
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize().background(Color(0xFFF8FAFC)),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Explicit Estimate Disclaimer Banner
        item {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Color(0xFFEFF6FF),
                border = BorderStroke(1.dp, Color(0xFFBFDBFE))
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(Icons.Rounded.Info, contentDescription = null, tint = Color(0xFF1D4ED8))
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            "Offline Ping Engine (pingEngine v2)",
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            color = Color(0xFF1E3A8A)
                        )
                        Text(
                            "Simulates connected, static (with AD), EIGRP, OSPF, RIP, VLANs/trunks/dot1Q, inbound/outbound ACLs, static/dynamic NAT, and full echo + reply paths directly from the first network's running configs, power, and links.",
                            fontSize = 12.sp,
                            color = Color(0xFF1E40AF)
                        )
                    }
                }
            }
        }

        // Source & Destination Selector Card
        item {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = Color.White,
                border = BorderStroke(1.dp, Color(0xFFE2E8F0))
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    DeviceDropdownField(
                        label = "Source Device",
                        devices = doc.devices,
                        selectedIndex = sourceIndex,
                        onSelect = onSelectSource,
                        testTag = "pt_check_source_picker"
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(onClick = onSwap, modifier = Modifier.height(48.dp)) {
                            Icon(Icons.Rounded.SwapHoriz, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Swap")
                        }
                    }

                    DeviceDropdownField(
                        label = "Destination Device",
                        devices = doc.devices,
                        selectedIndex = destIndex,
                        onSelect = onSelectDest,
                        testTag = "pt_check_dest_picker"
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { onRunCheck(); jump++ },
                            enabled = doc.devices.size >= 2,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("pt_check_run_button"),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                        ) {
                            Text("Check Path", maxLines = 1)
                        }
                        Button(
                            onClick = onViewOnTopology,
                            enabled = doc.devices.size >= 2,
                            modifier = Modifier.weight(1.25f).heightIn(min = 48.dp).testTag("pt_check_animate_ping"),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                        ) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Animate Ping", maxLines = 1)
                        }
                    }

                    HorizontalDivider(color = Color(0xFFE2E8F0))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            Icons.Rounded.Tune,
                            contentDescription = null,
                            tint = if (bestEffort) Color(0xFFB45309) else Color(0xFF475569),
                            modifier = Modifier.size(18.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "Best-Effort (Bypass Limits)",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFF0F172A)
                            )
                            Text(
                                "Skip unsupported lines instead of halting",
                                fontSize = 10.5.sp,
                                color = Color(0xFF64748B)
                            )
                        }
                        Switch(
                            checked = bestEffort,
                            onCheckedChange = onToggleBestEffort,
                            modifier = Modifier.testTag("pt_check_best_effort_switch")
                        )
                    }

                    OutlinedButton(
                        onClick = onOpenDiagnose,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("pt_check_diagnose_button"),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Icon(Icons.Rounded.HealthAndSafety, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            if (diagnoseIssueCount > 0) "Diagnose Network ($diagnoseIssueCount issues)" else "Diagnose Network",
                            maxLines = 1
                        )
                    }
                }
            }
        }

        // Result Card
        if (result != null) {
            item {
                val (bg, border, fg, icon) = when (result.verdict) {
                    ConnectivityVerdict.LIKELY_REACHABLE ->
                        QuadStyle(Color(0xFFDFF5EC), Color(0xFF86EFAC), Color(0xFF0E8A5F), Icons.Rounded.CheckCircle)
                    ConnectivityVerdict.LIKELY_UNREACHABLE ->
                        QuadStyle(Color(0xFFFCE6E6), Color(0xFFFCA5A5), Color(0xFFC43B3B), Icons.Rounded.Error)
                    ConnectivityVerdict.CANNOT_DETERMINE ->
                        QuadStyle(Color(0xFFFDF0DA), Color(0xFFFCD34D), Color(0xFFB56C10), Icons.Rounded.Help)
                }

                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = bg,
                    border = BorderStroke(1.dp, border),
                    modifier = Modifier.testTag("pt_check_result_card")
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(icon, contentDescription = null, tint = fg)
                            Column {
                                Text(
                                    result.verdict.label.uppercase(),
                                    fontWeight = FontWeight.ExtraBold,
                                    fontSize = 12.sp,
                                    color = fg
                                )
                                Text(
                                    result.headline,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 16.sp,
                                    color = Color(0xFF14202B)
                                )
                            }
                        }

                        if (!result.sourceIp.isNullOrBlank() || !result.destIp.isNullOrBlank()) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    "Sim ping: ${result.sourceIp ?: "No IP"}",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    color = Color(0xFF334155)
                                )
                                Icon(
                                    Icons.AutoMirrored.Rounded.ArrowForward,
                                    contentDescription = "to",
                                    modifier = Modifier.size(14.dp),
                                    tint = Color(0xFF475569)
                                )
                                Text(
                                    result.destIp ?: "No IP",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    color = Color(0xFF334155)
                                )
                            }
                        }

                        Text(result.summary, fontSize = 13.sp, color = Color(0xFF1E293B))

                        if (result.verdict != ConnectivityVerdict.LIKELY_REACHABLE) {
                            val isAppLimit = result.diagnosticSource == DiagnosticSource.APP_LIMITATION
                            val badgeCode = if (isAppLimit) "APP" else "PKA"
                            val badgeLabel = if (isAppLimit) "APP" else if (doc.isActivity) "PKA" else "PKT"
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = Color.White.copy(alpha = 0.92f),
                                border = BorderStroke(1.dp, border)
                            ) {
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        SourceBadgePill(source = badgeCode, text = badgeLabel)
                                        Surface(shape = RoundedCornerShape(6.dp), color = Color(0xFFF1F5F9)) {
                                            Text(
                                                result.code.ifBlank { "ERROR" },
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                fontSize = 10.sp,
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
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = Color(0xFF1D4ED8)
                                                )
                                            }
                                        }
                                    }
                                    Text("What: ${result.whatHappened.ifBlank { result.headline }}", fontSize = 12.sp, color = Color(0xFF0F172A))
                                    Text("Why: ${result.whyItHappened.ifBlank { result.summary }}", fontSize = 12.sp, color = Color(0xFF334155))
                                    Text(
                                        "${if (isAppLimit) "How to check / overcome" else "How to fix"}: ${result.howToFix}",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = Color(0xFF0F172A)
                                    )
                                    if (result.line.isNotBlank()) {
                                        Surface(
                                            shape = RoundedCornerShape(6.dp),
                                            color = Color(0xFF0F172A),
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Text(
                                                result.line,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                                fontSize = 11.sp,
                                                fontFamily = FontFamily.Monospace,
                                                color = Color(0xFFE2E8F0)
                                            )
                                        }
                                    }
                                    if (result.code == "UNSUPPORTED") {
                                        Button(
                                            onClick = onRetryBestEffort,
                                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB45309))
                                        ) {
                                            Text("Simulate Best-Effort (Skip Limit)", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                        }
                                    }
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
                                    add("Best-Effort skipped ${skippedLines.size} line(s): ${skippedLines.joinToString("; ")}")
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

                        OutlinedButton(
                            onClick = {
                                clipboard.setText(AnnotatedString(PingEngine.verificationCommands(result)))
                                copiedCli = true
                            },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("pt_check_copy_cli")
                        ) {
                            Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (copiedCli) "PT CLI Commands Copied!" else "Copy PT Verification CLI", fontSize = 12.sp)
                        }

                        Button(
                            onClick = onViewOnTopology,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("pt_check_show_topology"),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
                        ) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Watch Live Packet Animation on Topology", maxLines = 2)
                        }
                    }
                }
            }

            if (result.hops.isNotEmpty()) {
                item {
                    Text(
                        "Estimated Path Trace (${result.hops.size} steps)",
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                        color = Color(0xFF14202B)
                    )
                }
                items(result.hops) { hop ->
                    val hopColor = when (hop.status) {
                        ConnectivityVerdict.LIKELY_REACHABLE -> Color(0xFF0E8A5F)
                        ConnectivityVerdict.LIKELY_UNREACHABLE -> Color(0xFFC43B3B)
                        ConnectivityVerdict.CANNOT_DETERMINE -> Color(0xFFB56C10)
                    }
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = Color.White,
                        border = BorderStroke(1.dp, Color(0xFFE2E8F0))
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Box(
                                Modifier
                                    .padding(top = 4.dp)
                                    .size(10.dp)
                                    .background(hopColor, androidx.compose.foundation.shape.CircleShape)
                            )
                            Column(Modifier.weight(1f)) {
                                Text(hop.title, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, color = Color(0xFF14202B))
                                Text(hop.detail, fontSize = 12.sp, color = Color(0xFF475569))
                            }
                        }
                    }
                }
            }
        }
    }
}

private data class QuadStyle(
    val bg: Color,
    val border: Color,
    val fg: Color,
    val icon: androidx.compose.ui.graphics.vector.ImageVector
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DeviceDropdownField(
    label: String,
    devices: List<PtDevice>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    testTag: String
) {
    var expanded by remember { mutableStateOf(false) }
    val selectedDev = devices.getOrNull(selectedIndex)
    val ipHint = selectedDev?.interfaces?.firstOrNull { !it.ipAddress.isNullOrBlank() }?.ipAddress

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = !expanded }
    ) {
        OutlinedTextField(
            value = selectedDev?.let { "${it.name} (${it.category.displayLabel}${ipHint?.let { ip -> " · $ip" } ?: ""})" } ?: "Select device",
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier
                .fillMaxWidth()
                .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                .testTag(testTag)
        )
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            devices.forEach { dev ->
                val ip = dev.interfaces.firstOrNull { !it.ipAddress.isNullOrBlank() }?.ipAddress
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(dev.name, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            Text(
                                "${dev.category.displayLabel}${ip?.let { " · $it" } ?: ""}",
                                fontSize = 12.sp,
                                color = Color(0xFF5A6B7B)
                            )
                        }
                    },
                    onClick = {
                        onSelect(dev.index)
                        expanded = false
                    }
                )
            }
        }
    }
}
