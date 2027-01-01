package com.example.ui.screens

import com.example.packettracer.PtDevice
import com.example.packettracer.PtSwitchportMode

/** Structured summary of what is already configured (inputted) on a Packet Tracer device. */
data class DeviceConfigSummary(
    val sourceLabel: String, // "Running config", "Startup config", or "Device fields"
    val items: List<Pair<String, String>>,
    val routingBlocks: List<Pair<String, List<String>>>,
    val staticRoutes: List<String>,
    val dhcpPools: List<String>,
    val lineAccess: List<String>,
    val aclNames: List<String>
) {
    val isEmpty: Boolean
        get() = items.isEmpty() && routingBlocks.isEmpty() && staticRoutes.isEmpty() &&
            dhcpPools.isEmpty() && lineAccess.isEmpty() && aclNames.isEmpty()
}

internal fun extractDeviceConfigSummary(device: PtDevice): DeviceConfigSummary {
    val cfgText = device.runningConfig?.takeIf { it.isNotBlank() }
        ?: device.startupConfig?.takeIf { it.isNotBlank() }
    val sourceLabel = when {
        !device.runningConfig.isNullOrBlank() -> "From running-config"
        !device.startupConfig.isNullOrBlank() -> "From startup-config"
        else -> "From saved device fields"
    }

    val items = mutableListOf<Pair<String, String>>()
    val routingBlocks = mutableListOf<Pair<String, List<String>>>()
    val staticRoutes = mutableListOf<String>()
    val dhcpPools = mutableListOf<String>()
    val lineAccess = mutableListOf<String>()
    val aclNames = linkedSetOf<String>()

    val startupStatus = if (!device.startupConfig.isNullOrBlank()) "Saved in NVRAM" else "Not saved"
    items.add("NVRAM Startup" to startupStatus)

    var configuredIfaces = 0
    var shutdownIfaces = 0
    var trunkCount = 0
    var accessNonDefaultCount = 0
    for (iface in device.interfaces) {
        if (!iface.ipAddress.isNullOrBlank()) configuredIfaces++
        if (iface.adminUp == false) shutdownIfaces++
        if (iface.switchportMode == PtSwitchportMode.TRUNK) trunkCount++
        if (iface.switchportMode == PtSwitchportMode.ACCESS && iface.accessVlan != null && iface.accessVlan != 1) {
            accessNonDefaultCount++
        }
    }
    if (configuredIfaces > 0) items.add("IP Interfaces" to "$configuredIfaces addressed")
    if (shutdownIfaces > 0) items.add("Shutdown Ports" to "$shutdownIfaces shut down")
    if (trunkCount > 0) items.add("Trunk Ports" to "$trunkCount trunk")
    if (accessNonDefaultCount > 0) items.add("Access VLANs" to "$accessNonDefaultCount non-default")
    device.gateway?.let { items.add("Default Gateway" to it) }
    device.dnsServer?.let { items.add("DNS Server" to it) }

    if (cfgText == null) {
        if (device.staticRoutes.isNotEmpty()) {
            device.staticRoutes.forEach {
                staticRoutes.add("${it.destination} ${it.mask} via ${it.nextHop ?: it.exitInterface ?: "?"}")
            }
        }
        return DeviceConfigSummary(
            sourceLabel = sourceLabel,
            items = items,
            routingBlocks = routingBlocks,
            staticRoutes = staticRoutes,
            dhcpPools = dhcpPools,
            lineAccess = lineAccess,
            aclNames = aclNames.toList()
        )
    }

    var hostname: String? = null
    var domain: String? = null
    var hasBanner = false
    var enableSecretType: String? = null
    var hasEnablePass = false
    var passEncrypted = false
    var userCount = 0
    var natRuleCount = 0
    var hasIpRouting = device.hasIpRouting
    var sshHint = false
    var dhcpExcludedCount = 0

    // Block parsers
    var curRouterHeader: String? = null
    val curRouterLines = mutableListOf<String>()
    var curLineHeader: String? = null
    val curLineDetails = mutableListOf<String>()
    var curPoolName: String? = null
    val curPoolDetails = mutableListOf<String>()
    var inInterface = false

    fun flushBlocks() {
        curRouterHeader?.let { hdr ->
            routingBlocks.add(hdr to curRouterLines.toList())
        }
        curRouterHeader = null
        curRouterLines.clear()

        curLineHeader?.let { hdr ->
            val summary = if (curLineDetails.isEmpty()) "configured" else curLineDetails.joinToString(" · ")
            lineAccess.add("$hdr: $summary")
        }
        curLineHeader = null
        curLineDetails.clear()

        curPoolName?.let { name ->
            val summary = if (curPoolDetails.isEmpty()) "pool defined" else curPoolDetails.joinToString(" · ")
            dhcpPools.add("$name ($summary)")
        }
        curPoolName = null
        curPoolDetails.clear()
        inInterface = false
    }

    for (rawLine in cfgText.lines()) {
        val line = rawLine.trim()
        if (line.isEmpty()) continue
        if (line == "!") {
            flushBlocks()
            continue
        }
        val indented = rawLine.startsWith(" ")

        if (indented) {
            if (curRouterHeader != null) {
                when {
                    line.startsWith("network ", true) ||
                        line.startsWith("passive-interface ", true) ||
                        line.startsWith("no auto-summary", true) ||
                        line.startsWith("auto-summary", true) ||
                        line.startsWith("router-id ", true) ||
                        line.startsWith("version ", true) ||
                        line.startsWith("default-information", true) ||
                        line.startsWith("redistribute ", true) -> {
                        if (curRouterLines.size < 12) curRouterLines.add(line)
                    }
                }
            } else if (curLineHeader != null) {
                when {
                    line.startsWith("transport input ", true) -> curLineDetails.add(line)
                    line.equals("login local", true) -> curLineDetails.add("login local")
                    line.equals("login", true) -> curLineDetails.add("login")
                    line.startsWith("password ", true) -> curLineDetails.add("password set")
                    line.equals("logging synchronous", true) -> curLineDetails.add("log sync")
                }
            } else if (curPoolName != null) {
                when {
                    line.startsWith("network ", true) ||
                        line.startsWith("default-router ", true) ||
                        line.startsWith("dns-server ", true) -> curPoolDetails.add(line)
                }
            }
            continue
        }

        // Top-level command starts a new section
        flushBlocks()
        when {
            line.startsWith("interface ", true) -> inInterface = true
            line.startsWith("hostname ", true) -> hostname = line.substringAfter(" ").trim()
            line.startsWith("ip domain-name ", true) || line.startsWith("ip domain name ", true) -> {
                domain = line.substringAfterLast(" ").trim()
            }
            line.equals("ip routing", true) -> hasIpRouting = true
            line.startsWith("service password-encryption", true) -> passEncrypted = true
            line.startsWith("enable secret ", true) -> {
                val parts = line.split(Regex("\\s+"))
                enableSecretType = parts.getOrNull(2)?.takeIf { it.all(Char::isDigit) }?.let { "type $it" } ?: "set"
            }
            line.startsWith("enable password ", true) -> hasEnablePass = true
            line.startsWith("username ", true) -> userCount++
            line.startsWith("banner ", true) -> hasBanner = true
            line.startsWith("ip ssh ", true) -> sshHint = true
            line.startsWith("ip dhcp excluded-address ", true) -> dhcpExcludedCount++
            line.startsWith("ip dhcp pool ", true) -> {
                curPoolName = line.substringAfter("pool ").trim()
            }
            line.startsWith("router ", true) -> {
                curRouterHeader = line
            }
            line.startsWith("line ", true) -> {
                curLineHeader = line
            }
            line.startsWith("ip route ", true) -> {
                staticRoutes.add(line.removePrefix("ip route ").trim())
            }
            line.startsWith("ip nat ", true) -> natRuleCount++
            line.startsWith("access-list ", true) -> {
                val id = line.split(Regex("\\s+")).getOrNull(1)
                if (!id.isNullOrBlank()) aclNames.add("ACL $id")
            }
            line.startsWith("ip access-list ", true) -> {
                val name = line.split(Regex("\\s+")).drop(2).joinToString(" ")
                if (name.isNotBlank()) aclNames.add(name)
            }
        }
    }
    flushBlocks()

    hostname?.let { items.add(0, "Hostname" to it) }
    domain?.let { items.add("Domain" to it) }
    if (hasIpRouting && routingBlocks.isEmpty() && staticRoutes.isEmpty()) {
        items.add("IP Routing" to "Enabled")
    }
    enableSecretType?.let { items.add("Enable Secret" to "Configured ($it)") }
    if (hasEnablePass && enableSecretType == null) items.add("Enable Password" to "Configured")
    if (passEncrypted) items.add("Pass Encryption" to "Enabled")
    if (userCount > 0) items.add("Local Users" to "$userCount configured")
    if (sshHint) items.add("SSH" to "Configured")
    if (hasBanner) items.add("Banner" to "Configured")
    if (dhcpExcludedCount > 0) items.add("DHCP Excluded" to "$dhcpExcludedCount range(s)")
    if (natRuleCount > 0) items.add("NAT Rules" to "$natRuleCount rule(s)")

    return DeviceConfigSummary(
        sourceLabel = sourceLabel,
        items = items,
        routingBlocks = routingBlocks,
        staticRoutes = staticRoutes,
        dhcpPools = dhcpPools,
        lineAccess = lineAccess,
        aclNames = aclNames.toList()
    )
}
