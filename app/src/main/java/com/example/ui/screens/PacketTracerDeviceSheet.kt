package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloseFullscreen
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.packettracer.*
import kotlin.math.roundToInt

/**
 * Floating rectangular Cisco Packet Tracer-style device inspector window.
 * Rendered as a draggable overlay over the live topology canvas instead of a bottom sheet.
 */
@Composable
fun PacketTracerDeviceSheet(
    doc: PtDocument,
    device: PtDevice,
    cli: PtCli,
    writeMode: Boolean,
    onToggleWriteMode: (Boolean) -> Unit,
    onCliChanged: () -> Unit,
    onDismiss: () -> Unit,
    onStartConnectivityFromHere: (PtDevice) -> Unit
) {
    BackHandler(onBack = onDismiss)

    var tab by remember(device.name) { mutableIntStateOf(0) }
    var notice by remember(device.name) { mutableStateOf<String?>(null) }
    var maximized by remember(device.name) { mutableStateOf(false) }
    var dragX by remember(device.name) { mutableFloatStateOf(0f) }
    var dragY by remember(device.name) { mutableFloatStateOf(0f) }
    var customWidthDp by remember(device.name) { mutableStateOf<Float?>(null) }
    var customHeightDp by remember(device.name) { mutableStateOf<Float?>(null) }
    val clipboard = LocalClipboardManager.current
    val density = LocalDensity.current

    val titleIcon = when (device.category) {
        PtDeviceCategory.ROUTER, PtDeviceCategory.WIRELESS_ROUTER, PtDeviceCategory.MODEM -> Icons.Rounded.Router
        PtDeviceCategory.SWITCH, PtDeviceCategory.MULTILAYER_SWITCH, PtDeviceCategory.HUB -> Icons.Rounded.Hub
        PtDeviceCategory.SERVER -> Icons.Rounded.Dns
        else -> Icons.Rounded.Computer
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0x1E0F172A))
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss
            ),
        contentAlignment = Alignment.Center
    ) {
        val availW = maxWidth.value.coerceAtLeast(260f)
        val availH = maxHeight.value.coerceAtLeast(240f)
        val isLandscape = availW > availH
        val minW = 240f.coerceAtMost(availW * 0.96f)
        val minH = 220f.coerceAtMost(availH * 0.94f)
        val maxW = availW * 0.98f
        val maxH = availH * 0.95f

        val defaultW = if (isLandscape) (availW * 0.62f).coerceIn(minW, maxW) else (availW * 0.92f).coerceIn(minW, maxW)
        val defaultH = if (isLandscape) (availH * 0.86f).coerceIn(minH, maxH) else (availH * 0.70f).coerceIn(minH, maxH)

        val winWidth = if (maximized) maxW else (customWidthDp ?: defaultW).coerceIn(minW, maxW)
        val winHeight = if (maximized) maxH else (customHeightDp ?: defaultH).coerceIn(minH, maxH)

        val maxOffsetX = with(density) { ((availW - winWidth) / 2f).coerceAtLeast(0f).dp.toPx() }
        val maxOffsetY = with(density) { ((availH - winHeight) / 2f).coerceAtLeast(0f).dp.toPx() }

        LaunchedEffect(maxOffsetX, maxOffsetY, maximized) {
            if (maximized) {
                dragX = 0f
                dragY = 0f
            } else {
                dragX = dragX.coerceIn(-maxOffsetX, maxOffsetX)
                dragY = dragY.coerceIn(-maxOffsetY, maxOffsetY)
            }
        }

        Surface(
            modifier = Modifier
                .offset {
                    if (maximized) IntOffset.Zero
                    else IntOffset(dragX.roundToInt(), dragY.roundToInt())
                }
                .size(width = winWidth.dp, height = winHeight.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {} // absorb taps inside window so backdrop doesn't dismiss
                )
                .testTag("pt_device_floating_window"),
            shape = RoundedCornerShape(6.dp),
            color = Color(0xFFF1F5F9),
            shadowElevation = 14.dp,
            border = BorderStroke(1.2.dp, Color(0xFF94A3B8))
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Classic Cisco window title bar (draggable)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color.White)
                        .pointerInput(maximized, device, maxOffsetX, maxOffsetY) {
                            if (!maximized) {
                                detectDragGestures { change, dragAmount ->
                                    change.consume()
                                    dragX = (dragX + dragAmount.x).coerceIn(-maxOffsetX, maxOffsetX)
                                    dragY = (dragY + dragAmount.y).coerceIn(-maxOffsetY, maxOffsetY)
                                }
                            }
                        }
                        .padding(start = 10.dp, end = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = when (device.category) {
                            PtDeviceCategory.FIREWALL -> Color(0xFFDC2626)
                            PtDeviceCategory.SERVER -> Color(0xFF7C3AED)
                            PtDeviceCategory.MULTILAYER_SWITCH -> Color(0xFF0D9488)
                            PtDeviceCategory.SWITCH -> Color(0xFF1D4ED8)
                            PtDeviceCategory.WLC -> Color(0xFF0891B2)
                            PtDeviceCategory.CONTROLLER -> Color(0xFF4F46E5)
                            PtDeviceCategory.IOT -> Color(0xFF059669)
                            PtDeviceCategory.MEDIA_CONVERTER -> Color(0xFF0F766E)
                            PtDeviceCategory.PATCH_PANEL, PtDeviceCategory.WALL_MOUNT, PtDeviceCategory.POWER_PDU -> Color(0xFF64748B)
                            else -> Color(0xFF0284C7)
                        },
                        modifier = Modifier.size(22.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                titleIcon,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    Column(modifier = Modifier.weight(1f).padding(vertical = 5.dp)) {
                        Text(
                            text = device.name,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp,
                            color = Color(0xFF0F172A),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "${device.category.displayLabel}${device.model?.let { " · $it" } ?: ""} · ${if (device.isPoweredOn) "Powered On" else "Off"}",
                            fontSize = 10.5.sp,
                            color = Color(0xFF64748B),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(
                        onClick = {
                            maximized = !maximized
                            if (maximized) {
                                dragX = 0f
                                dragY = 0f
                            }
                        },
                        modifier = Modifier.testTag("pt_dev_window_maximize")
                    ) {
                        Icon(
                            if (maximized) Icons.Rounded.CloseFullscreen else Icons.Rounded.OpenInFull,
                            contentDescription = if (maximized) "Restore window size" else "Maximize window",
                            modifier = Modifier.size(18.dp),
                            tint = Color(0xFF475569)
                        )
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("pt_dev_window_close")
                    ) {
                        Icon(
                            Icons.Rounded.Close,
                            contentDescription = "Close device window",
                            modifier = Modifier.size(20.dp),
                            tint = Color(0xFF0F172A)
                        )
                    }
                }

                HorizontalDivider(color = Color(0xFFCBD5E1))

                // Classic Cisco folder-style tabs bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFFE2E8F0))
                        .padding(start = 8.dp, end = 8.dp, top = 5.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    CiscoWindowTab("Summary", selected = tab == 0, testTag = "pt_dev_tab_interfaces") { tab = 0 }
                    CiscoWindowTab("Running", selected = tab == 1, testTag = "pt_dev_tab_running") { tab = 1 }
                    CiscoWindowTab("Startup", selected = tab == 2, testTag = "pt_dev_tab_startup") { tab = 2 }
                    CiscoWindowTab("CLI", selected = tab == 3, testTag = "pt_dev_tab_cli") { tab = 3 }
                }

                // White framed inner content area matching Cisco Packet Tracer dialog interior
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .background(Color.White)
                        .padding(horizontal = 10.dp, vertical = 8.dp)
                ) {
                    notice?.let { msg ->
                        Surface(
                            modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                            shape = RoundedCornerShape(4.dp),
                            color = Color(0xFFDFF5EC),
                            border = BorderStroke(1.dp, Color(0xFF86EFAC))
                        ) {
                            Text(
                                text = msg,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                fontSize = 11.5.sp,
                                color = Color(0xFF0E8A5F),
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }

                    when (tab) {
                        0 -> DeviceOverviewTab(
                            doc = doc,
                            device = device,
                            onStartConnectivityFromHere = { onStartConnectivityFromHere(device) },
                            modifier = Modifier.weight(1f).fillMaxWidth()
                        )
                        1 -> DeviceConfigTab(
                            configText = device.runningConfig,
                            missingMessage = "Running configuration is not saved for ${device.name}.",
                            onCopy = { text ->
                                clipboard.setText(AnnotatedString(text))
                                notice = "Copied running config for ${device.name}."
                            },
                            modifier = Modifier.weight(1f).fillMaxWidth()
                        )
                        2 -> DeviceConfigTab(
                            configText = device.startupConfig,
                            missingMessage = "Startup configuration is not saved (empty NVRAM) for ${device.name}.",
                            onCopy = { text ->
                                clipboard.setText(AnnotatedString(text))
                                notice = "Copied startup config for ${device.name}."
                            },
                            modifier = Modifier.weight(1f).fillMaxWidth()
                        )
                        3 -> Column(
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = if (writeMode) Color(0xFFEFF6FF) else Color(0xFFF8FAFC),
                                border = BorderStroke(
                                    1.dp,
                                    if (writeMode) Color(0xFF93C5FD) else Color(0xFFE2E8F0)
                                ),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 10.dp, vertical = 4.dp),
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
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = Color(0xFF0F172A)
                                        )
                                        Text(
                                            text = if (writeMode) {
                                                "Run IOS or host commands; errors show exact fixes."
                                            } else {
                                                "Show & ping work. Enable switch to configure commands."
                                            },
                                            fontSize = 10.5.sp,
                                            color = Color(0xFF475569),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Switch(
                                        checked = writeMode,
                                        onCheckedChange = onToggleWriteMode,
                                        modifier = Modifier.testTag("pt_dev_cli_write_switch")
                                    )
                                }
                            }
                            PacketTracerCliPanel(
                                cli = cli,
                                onChanged = onCliChanged,
                                lockedDevice = device.name,
                                writeMode = writeMode,
                                modifier = Modifier.weight(1f).fillMaxWidth()
                            )
                        }
                    }
                }

                // Classic thin window footer with drag-to-resize bottom-right corner grip
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFFE2E8F0)),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = when {
                            writeMode -> "Read / Write · Live in-memory edits"
                            maximized -> "Read-only inspector"
                            else -> "Drag title to move · Corner to resize"
                        },
                        fontSize = 10.sp,
                        color = Color(0xFF475569),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(start = 10.dp, top = 6.dp, bottom = 6.dp)
                    )
                    if (!maximized) {
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .size(width = 48.dp, height = 28.dp)
                                .pointerInput(device, minW, minH, maxW, maxH) {
                                    detectDragGestures { change, dragAmount ->
                                        change.consume()
                                        val dxDp = with(density) { dragAmount.x.toDp().value }
                                        val dyDp = with(density) { dragAmount.y.toDp().value }
                                        customWidthDp = ((customWidthDp ?: defaultW) + dxDp).coerceIn(minW, maxW)
                                        customHeightDp = ((customHeightDp ?: defaultH) + dyDp).coerceIn(minH, maxH)
                                    }
                                }
                                .drawBehind {
                                    val c = Color(0xFF475569)
                                    val pad = 5.dp.toPx()
                                    for (i in 0..2) {
                                        val d = (i * 4.5f).dp.toPx()
                                        drawLine(
                                            color = c,
                                            start = Offset(size.width - pad - d - 4.dp.toPx(), size.height - pad),
                                            end = Offset(size.width - pad, size.height - pad - d - 4.dp.toPx()),
                                            strokeWidth = 1.6.dp.toPx()
                                        )
                                    }
                                }
                                .testTag("pt_dev_window_resize_handle")
                        )
                    } else {
                        Text(
                            text = "${doc.devices.size} devices",
                            fontSize = 10.sp,
                            color = Color(0xFF64748B),
                            modifier = Modifier.padding(end = 10.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RowScope.CiscoWindowTab(
    label: String,
    selected: Boolean,
    testTag: String,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .weight(1f)
            .minimumInteractiveComponentSize()
            .heightIn(min = 38.dp)
            .clip(RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp))
            .border(
                width = 1.dp,
                color = if (selected) Color(0xFF94A3B8) else Color(0xFFCBD5E1),
                shape = RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp)
            )
            .clickable(onClick = onClick)
            .testTag(testTag),
        shape = RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp),
        color = if (selected) Color.White else Color(0xFFEDF2F7)
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(if (selected) 2.5.dp else 0.dp)
                    .background(Color(0xFF0033CC))
            )
            Box(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    fontSize = 12.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    color = if (selected) Color(0xFF0F172A) else Color(0xFF475569)
                )
            }
        }
    }
}

@Composable
private fun CiscoSectionBanner(title: String) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(2.dp),
        color = Color(0xFF1D4ED8)
    ) {
        Text(
            text = title,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Bold,
            color = Color.White
        )
    }
}

@Composable
private fun CiscoReadOnlyFieldRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = label,
            fontSize = 11.5.sp,
            color = Color(0xFF334155),
            modifier = Modifier.width(106.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Surface(
            modifier = Modifier.weight(1f),
            shape = RoundedCornerShape(2.dp),
            color = Color.White,
            border = BorderStroke(1.dp, Color(0xFFCBD5E1))
        ) {
            Text(
                text = value,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                fontSize = 11.5.sp,
                fontFamily = FontFamily.Monospace,
                color = if (value.startsWith("Not saved")) Color(0xFF94A3B8) else Color(0xFF0F172A),
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun DeviceOverviewTab(
    doc: PtDocument,
    device: PtDevice,
    onStartConnectivityFromHere: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isEndHost = device.category in setOf(
        PtDeviceCategory.PC,
        PtDeviceCategory.LAPTOP,
        PtDeviceCategory.SERVER,
        PtDeviceCategory.PRINTER,
        PtDeviceCategory.IP_PHONE
    )
    val peerByPort = remember(doc, device) {
        val map = mutableMapOf<String, String>()
        for (link in doc.links) {
            if (link.fromDeviceIndex == device.index) {
                val peer = doc.devices.getOrNull(link.toDeviceIndex)?.name ?: "Unknown"
                map[link.fromPort.lowercase()] = "$peer (${doc.abbreviatedPort(link.toPort)})"
            } else if (link.toDeviceIndex == device.index) {
                val peer = doc.devices.getOrNull(link.fromDeviceIndex)?.name ?: "Unknown"
                map[link.toPort.lowercase()] = "$peer (${doc.abbreviatedPort(link.fromPort)})"
            }
        }
        map
    }

    val configSummary = remember(device) { extractDeviceConfigSummary(device) }

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            OutlinedButton(
                onClick = onStartConnectivityFromHere,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                shape = RoundedCornerShape(4.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Icon(Icons.Rounded.NetworkCheck, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Ping / Check From ${device.name}", fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }

        // Configured Inputs Summary card (shows what's already inputted on Router / Switch / Server / PC)
        if (!configSummary.isEmpty) {
            item {
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = Color(0xFFF8FAFC),
                    border = BorderStroke(1.dp, Color(0xFFCBD5E1))
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        CiscoSectionBanner("Configured Inputs (${configSummary.sourceLabel})")
                        Column(
                            Modifier.fillMaxWidth().padding(9.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            for ((k, v) in configSummary.items) {
                                InfoPairRow(k, v)
                            }
                            if (configSummary.routingBlocks.isNotEmpty()) {
                                HorizontalDivider(color = Color(0xFFE2E8F0), modifier = Modifier.padding(vertical = 3.dp))
                                Text("Routing Protocols", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFF1D4ED8))
                                for ((hdr, lines) in configSummary.routingBlocks) {
                                    Text(hdr, fontSize = 11.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, color = Color(0xFF0F172A))
                                    for (ln in lines) {
                                        Text("  $ln", fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, color = Color(0xFF334155))
                                    }
                                }
                            }
                            if (configSummary.staticRoutes.isNotEmpty()) {
                                HorizontalDivider(color = Color(0xFFE2E8F0), modifier = Modifier.padding(vertical = 3.dp))
                                Text("Static Routes (${configSummary.staticRoutes.size})", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFF1D4ED8))
                                for (r in configSummary.staticRoutes) {
                                    Text("ip route $r", fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, color = Color(0xFF0F172A))
                                }
                            }
                            if (configSummary.dhcpPools.isNotEmpty()) {
                                HorizontalDivider(color = Color(0xFFE2E8F0), modifier = Modifier.padding(vertical = 3.dp))
                                Text("DHCP Pools (${configSummary.dhcpPools.size})", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFF1D4ED8))
                                for (p in configSummary.dhcpPools) {
                                    Text(p, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, color = Color(0xFF0F172A))
                                }
                            }
                            if (configSummary.aclNames.isNotEmpty()) {
                                HorizontalDivider(color = Color(0xFFE2E8F0), modifier = Modifier.padding(vertical = 3.dp))
                                InfoPairRow("ACLs", configSummary.aclNames.joinToString(", "))
                            }
                            if (configSummary.lineAccess.isNotEmpty()) {
                                HorizontalDivider(color = Color(0xFFE2E8F0), modifier = Modifier.padding(vertical = 3.dp))
                                Text("Console / VTY Lines", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFF1D4ED8))
                                for (l in configSummary.lineAccess) {
                                    Text(l, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, color = Color(0xFF334155))
                                }
                            }
                        }
                    }
                }
            }
        }

        if (isEndHost) {
            val primary = device.interfaces.firstOrNull { !it.ipAddress.isNullOrBlank() } ?: device.interfaces.firstOrNull()
            item {
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = Color(0xFFF8FAFC),
                    border = BorderStroke(1.dp, Color(0xFFCBD5E1))
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        CiscoSectionBanner("IP Configuration")
                        Column(
                            Modifier.fillMaxWidth().padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            CiscoReadOnlyFieldRow("IPv4 Address", primary?.ipAddress ?: if (primary?.dhcpEnabled == true) "DHCP (not saved)" else "Not saved")
                            CiscoReadOnlyFieldRow("Subnet Mask", primary?.subnetMask ?: "Not saved")
                            CiscoReadOnlyFieldRow("Default Gateway", device.gateway ?: primary?.gateway ?: "Not saved")
                            CiscoReadOnlyFieldRow("DNS Server", device.dnsServer ?: primary?.dnsServer ?: "Not saved")
                        }
                    }
                }
            }
        }

        item {
            CiscoSectionBanner("Interfaces (${device.interfaces.size})")
        }

        if (device.interfaces.isEmpty()) {
            item {
                Text("No interfaces saved for this device.", fontSize = 12.5.sp, color = Color(0xFF5A6B7B))
            }
        } else {
            items(device.interfaces) { iface ->
                val connectedTo = peerByPort[(iface.parentInterfaceName ?: iface.name).lowercase()]
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = Color(0xFFF8FAFC),
                    border = BorderStroke(1.dp, Color(0xFFCBD5E1))
                ) {
                    Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                iface.name,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.5.sp,
                                color = Color(0xFF0F172A)
                            )
                            val (statusText, statusBg, statusFg) = when (iface.adminUp) {
                                true -> Triple("UP", Color(0xFFDFF5EC), Color(0xFF0E8A5F))
                                false -> Triple("SHUTDOWN", Color(0xFFFCE6E6), Color(0xFFC43B3B))
                                null -> Triple("NOT SAVED", Color(0xFFF1F5F9), Color(0xFF64748B))
                            }
                            Surface(shape = RoundedCornerShape(3.dp), color = statusBg) {
                                Text(
                                    statusText,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = statusFg
                                )
                            }
                        }
                        if (!iface.ipAddress.isNullOrBlank()) {
                            InfoPairRow("IP / Mask", "${iface.ipAddress} / ${iface.subnetMask ?: "Mask not saved"}")
                        } else if (iface.dhcpEnabled) {
                            InfoPairRow("IP / Mask", "DHCP (no IP saved)")
                        } else {
                            InfoPairRow("IP / Mask", "Not saved / unconfigured")
                        }
                        when (iface.switchportMode) {
                            PtSwitchportMode.ACCESS -> InfoPairRow("Switchport", "Access · VLAN ${iface.accessVlan ?: 1}")
                            PtSwitchportMode.TRUNK -> {
                                val allowed = iface.allowedVlans?.sorted()?.joinToString(",") ?: "all"
                                InfoPairRow("Switchport", "Trunk · Native ${iface.nativeVlan ?: 1} · Allowed $allowed")
                            }
                            PtSwitchportMode.ROUTED -> iface.encapsulationDot1Q?.let {
                                InfoPairRow("Encapsulation", "802.1Q VLAN $it")
                            }
                            PtSwitchportMode.UNKNOWN -> Unit
                        }
                        iface.macAddress?.let { InfoPairRow("MAC", it) }
                        connectedTo?.let { InfoPairRow("Connected", it) }
                        if (iface.appliedAcls.isNotEmpty()) {
                            InfoPairRow("ACLs", iface.appliedAcls.joinToString(", "))
                        }
                        if (iface.hasNat) {
                            InfoPairRow("NAT", "Configured")
                        }
                    }
                }
            }
        }

        item {
            CiscoSectionBanner("VLANs (${device.vlans.size})")
        }

        if (device.vlans.isEmpty()) {
            item {
                Text("No VLAN database saved for this device.", fontSize = 12.5.sp, color = Color(0xFF5A6B7B))
            }
        } else {
            item {
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = Color(0xFFF8FAFC),
                    border = BorderStroke(1.dp, Color(0xFFCBD5E1))
                ) {
                    Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (v in device.vlans) {
                            InfoPairRow("VLAN ${v.id}", v.name)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InfoPairRow(label: String, value: String) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        Text(label, fontSize = 11.5.sp, color = Color(0xFF5A6B7B))
        Spacer(Modifier.width(10.dp))
        Text(
            value,
            modifier = Modifier.weight(1f, fill = false),
            fontSize = 11.5.sp,
            fontFamily = FontFamily.Monospace,
            color = if (value.startsWith("Not saved")) Color(0xFF94A3B8) else Color(0xFF0F172A),
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End
        )
    }
}

@Composable
private fun DeviceConfigTab(
    configText: String?,
    missingMessage: String,
    onCopy: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    if (configText.isNullOrBlank()) {
        Box(modifier.padding(24.dp), contentAlignment = Alignment.Center) {
            Text(missingMessage, color = Color(0xFF5A6B7B), fontSize = 13.sp)
        }
        return
    }

    var query by remember(configText) { mutableStateOf("") }
    val lines = remember(configText) { configText.lines() }
    val trimmed = query.trim()
    val matchCount = remember(lines, trimmed) {
        if (trimmed.isEmpty()) 0
        else lines.sumOf { line ->
            var idx = line.indexOf(trimmed, ignoreCase = true)
            var count = 0
            while (idx >= 0) {
                count++
                idx = line.indexOf(trimmed, idx + trimmed.length, ignoreCase = true)
            }
            count
        }
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            // Compact single-line search bar (never wraps placeholder onto 2 tall lines; 48dp touch area)
            Box(
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    modifier = Modifier.fillMaxWidth().height(38.dp),
                    shape = RoundedCornerShape(4.dp),
                    color = Color(0xFFF8FAFC),
                    border = BorderStroke(1.dp, Color(0xFF94A3B8))
                ) {
                    Row(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            Icons.Rounded.Search,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = Color(0xFF64748B)
                        )
                        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                            if (query.isEmpty()) {
                                Text(
                                    "Search config...",
                                    fontSize = 12.sp,
                                    color = Color(0xFF94A3B8),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            BasicTextField(
                                value = query,
                                onValueChange = { query = it },
                                singleLine = true,
                                textStyle = TextStyle(fontSize = 12.sp, color = Color(0xFF0F172A)),
                                cursorBrush = SolidColor(Color(0xFF1D4ED8)),
                                modifier = Modifier.fillMaxWidth().testTag("pt_config_search")
                            )
                        }
                        if (trimmed.isNotEmpty()) {
                            Text(
                                "$matchCount",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF1D4ED8)
                            )
                        }
                    }
                }
            }
            FilledTonalButton(
                onClick = { onCopy(configText) },
                shape = RoundedCornerShape(4.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.heightIn(min = 48.dp).testTag("pt_config_copy")
            ) {
                Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy config", modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(4.dp))
                Text("Copy", fontSize = 11.5.sp, maxLines = 1)
            }
        }

        Surface(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            shape = RoundedCornerShape(4.dp),
            color = Color(0xFF0F172A),
            border = BorderStroke(1.dp, Color(0xFF334155))
        ) {
            SelectionContainer {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    items(lines) { line ->
                        Text(
                            text = highlightConfigLine(line, trimmed),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.5.sp,
                            lineHeight = 16.sp,
                            color = Color(0xFFE2E8F0)
                        )
                    }
                }
            }
        }
    }
}

private fun highlightConfigLine(line: String, query: String): AnnotatedString = buildAnnotatedString {
    append(line)
    if (query.isEmpty()) return@buildAnnotatedString
    var idx = line.indexOf(query, ignoreCase = true)
    while (idx >= 0) {
        addStyle(
            SpanStyle(
                color = Color(0xFF0F172A),
                background = Color(0xFFFDE047),
                fontWeight = FontWeight.Bold
            ),
            idx,
            idx + query.length
        )
        idx = line.indexOf(query, idx + query.length, ignoreCase = true)
    }
}
