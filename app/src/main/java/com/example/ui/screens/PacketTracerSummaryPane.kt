package com.example.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.packettracer.PtDevice
import com.example.packettracer.PtDocument

/** Every device with everything saved in it. Tap a card for the full config. */
@Composable
internal fun PacketTracerSummaryPane(doc: PtDocument) {
    val devices = remember(doc) { doc.devices.filterNot { it.isPowerRack() || it.isPassiveCabling() } }
    var open by remember { mutableStateOf(setOf<Int>()) }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(devices, key = { it.index }) { d ->
            val expanded = d.index in open
            val text = remember(d) { describe(d) }
            OutlinedCard(
                Modifier.fillMaxWidth().clickable { open = if (expanded) open - d.index else open + d.index }
            ) {
                Column(Modifier.padding(12.dp)) {
                    Text("${d.name} · ${d.model ?: d.rawType}", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    SelectionContainer { Text(text, fontSize = 12.sp) }
                    val config = d.runningConfig
                    if (!config.isNullOrBlank()) {
                        Text(if (expanded) "Hide full config" else "Show full config", color = Color(0xFF2563EB), fontSize = 12.sp)
                        if (expanded) SelectionContainer { Text(config, fontSize = 11.sp, fontFamily = FontFamily.Monospace) }
                    }
                }
            }
        }
    }
}

private fun describe(d: PtDevice): String {
    val out = mutableListOf(if (d.isPoweredOn) "Power: on" else "Power: off")
    d.gateway?.takeIf { it.isNotBlank() }?.let { out.add("Gateway: $it") }
    d.dnsServer?.takeIf { it.isNotBlank() }?.let { out.add("DNS: $it") }
    if (d.ssids.isNotEmpty()) out.add("SSID: ${d.ssids.joinToString()}")
    val s = extractDeviceConfigSummary(d)
    s.items.forEach { out.add("${it.first}: ${it.second}") }
    s.routingBlocks.forEach { (title, lines) -> out.add(title); lines.forEach { out.add("  $it") } }
    fun section(title: String, lines: List<String>) {
        if (lines.isNotEmpty()) { out.add(title); lines.forEach { out.add("  $it") } }
    }
    section("Static routes", s.staticRoutes)
    section("DHCP pools", s.dhcpPools)
    section("ACLs", s.aclNames)
    section("Line access", s.lineAccess)
    // Firewall (ASA), server and service lines from the saved config
    section("Security and services", d.runningConfig.orEmpty().lines().map { it.trim() }.filter { l ->
        listOf("nameif ", "security-level ", "object network ", "crypto ", "zone ", "class-map ", "policy-map ",
            "service-policy ", "ntp ", "logging ", "snmp-server ", "ip domain", "username ").any { l.startsWith(it) }
    })
    if (d.interfaces.isNotEmpty()) out.add("Ports: ${d.interfaces.size} (details under Show full config or tap the device on the map)")
    return out.joinToString("\n")
}
