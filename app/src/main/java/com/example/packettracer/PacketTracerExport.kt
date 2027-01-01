package com.example.packettracer

import android.content.Context
import com.example.converter.OutputFileRef
import com.example.converter.OutputStorage
import com.example.data.SettingsStore

/**
 * Step 4 & Step 6:
 * Exports all saved device configs & interface summaries as a single TXT file
 * grouped by device name, written to the output folder configured in Settings.
 * Never exports answer networks, scoring comparisons, locking data, or activity passwords.
 */
object PacketTracerExport {

    fun buildConfigsText(doc: PtDocument): String = buildString {
        appendLine("=================================================================")
        appendLine("Ayo Converter — Packet Tracer Device Configurations Export")
        appendLine("Source File : ${doc.fileName}")
        doc.ptVersion?.let { appendLine("PT Version  : $it") }
        appendLine("Devices     : ${doc.devices.size}")
        appendLine("Read-Only   : Student/current network only (no answer network or passwords)")
        appendLine("=================================================================")
        appendLine()

        val sortedDevices = doc.devices.sortedBy { it.name.lowercase() }
        for (dev in sortedDevices) {
            appendLine("#################################################################")
            appendLine("DEVICE: ${dev.name}")
            appendLine("Type  : ${dev.category.displayLabel}${dev.model?.let { " ($it)" } ?: ""}")
            appendLine("Power : ${if (dev.isPoweredOn) "On" else "Off"}")

            val isEndHost = dev.category in setOf(
                PtDeviceCategory.PC,
                PtDeviceCategory.LAPTOP,
                PtDeviceCategory.SERVER,
                PtDeviceCategory.PRINTER,
                PtDeviceCategory.IP_PHONE
            )
            if (isEndHost) {
                val primaryIface = dev.interfaces.firstOrNull { !it.ipAddress.isNullOrBlank() } ?: dev.interfaces.firstOrNull()
                appendLine("IP Address : ${primaryIface?.ipAddress ?: "Not saved"}")
                appendLine("Subnet Mask: ${primaryIface?.subnetMask ?: "Not saved"}")
                appendLine("Gateway    : ${dev.gateway ?: primaryIface?.gateway ?: "Not saved"}")
                appendLine("DNS Server : ${dev.dnsServer ?: primaryIface?.dnsServer ?: "Not saved"}")
            }

            if (dev.interfaces.isNotEmpty()) {
                appendLine()
                appendLine("Interfaces:")
                for (iface in dev.interfaces) {
                    val status = when (iface.adminUp) {
                        true -> "up"
                        false -> "shutdown"
                        null -> "not saved"
                    }
                    val ipInfo = if (!iface.ipAddress.isNullOrBlank()) {
                        "${iface.ipAddress} / ${iface.subnetMask ?: "mask not saved"}"
                    } else if (iface.dhcpEnabled) {
                        "DHCP (no IP saved)"
                    } else {
                        "no IP saved"
                    }
                    val vlanInfo = when (iface.switchportMode) {
                        PtSwitchportMode.ACCESS -> " [access VLAN ${iface.accessVlan ?: 1}]"
                        PtSwitchportMode.TRUNK -> {
                            val allowed = iface.allowedVlans?.sorted()?.joinToString(",") ?: "all"
                            " [trunk native ${iface.nativeVlan ?: 1}, allowed $allowed]"
                        }
                        PtSwitchportMode.ROUTED -> iface.encapsulationDot1Q?.let { " [dot1Q VLAN $it]" }.orEmpty()
                        PtSwitchportMode.UNKNOWN -> ""
                    }
                    appendLine("  - ${iface.name}: $status | $ipInfo$vlanInfo")
                }
            }

            if (dev.vlans.isNotEmpty()) {
                appendLine()
                appendLine("VLANs: " + dev.vlans.joinToString(", ") { "${it.id} (${it.name})" })
            }

            appendLine()
            appendLine("--- Running Configuration (${dev.name}) ---")
            if (!dev.runningConfig.isNullOrBlank()) {
                appendLine(dev.runningConfig.trimEnd())
            } else {
                appendLine("[Running configuration not saved for this device]")
            }

            appendLine()
            appendLine("--- Startup Configuration (${dev.name}) ---")
            if (!dev.startupConfig.isNullOrBlank()) {
                appendLine(dev.startupConfig.trimEnd())
            } else {
                appendLine("[Startup configuration not saved / empty NVRAM]")
            }
            appendLine()
        }
    }

    fun exportToSettingsFolder(context: Context, doc: PtDocument): OutputFileRef {
        val settings = SettingsStore(context).options.value
        val storage = OutputStorage(context)
        val stem = doc.fileName.substringBeforeLast('.').ifBlank { "topology" } + "_configs"
        val txt = buildConfigsText(doc)
        return storage.writeUniqueFile(
            stem = stem,
            ext = "txt",
            mimeType = "text/plain",
            customTreeUri = settings.customTreeUri
        ) { out ->
            out.write(txt.toByteArray(Charsets.UTF_8))
        }
    }
}
