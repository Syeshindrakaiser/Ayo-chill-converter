package com.example.packettracer

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RealTopologiesTest {

    private val assetFiles = listOf(
        "activity6.4.3.3.pka" to "public/assets/aistudio/activity6.4.3.3.pka_e2a2b5a4.txt",
        "activity8.2.1.4.pka" to "public/assets/aistudio/activity8.2.1.4.pka_74331477.txt",
        "trunks-802-1q-native-vlan-broken.pkt" to "public/assets/aistudio/trunks-802-1q-native-vlan-broken_1b28a143.xml"
    )

    private fun resolveAsset(relPath: String): File {
        val candidates = listOf(
            File(relPath),
            File("../$relPath"),
            File("../../$relPath")
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("Could not locate $relPath from cwd=${File(".").absolutePath}")
    }

    @Test
    fun `decode parse diagnose and ping all bundled real Packet Tracer topologies`() {
        for ((displayName, relPath) in assetFiles) {
            val file = resolveAsset(relPath)
            val bytes = file.readBytes()
            val decode = PacketTracerCrypto.decodeBytes(bytes, displayName)
            println("================================================================")
            println("FILE: $displayName (${bytes.size} bytes) -> ${decode::class.simpleName}")
            assertTrue(
                "Failed to decode $displayName: $decode",
                decode is PacketTracerDecodeResult.Success
            )
            decode as PacketTracerDecodeResult.Success
            println("  pipeline=${decode.pipelineUsed}, isActivity=${decode.isActivity}, xmlChars=${decode.rawXmlCharCount}")
            val doc = PacketTracerParser.parse(displayName, decode)
            println("  devices=${doc.devices.size}, links=${doc.links.size}, notes=${doc.notes.size}, shapes=${doc.shapes.size}, instrPages=${doc.instructionPages.size}")
            assertTrue("Expected devices in $displayName", doc.devices.isNotEmpty())

            // Print device summary
            for (d in doc.devices) {
                val ifSummary = d.interfaces.filter {
                    !it.ipAddress.isNullOrBlank() || !it.ipv6Address.isNullOrBlank() || it.dhcpEnabled || it.accessVlan != null || it.switchportMode != PtSwitchportMode.UNKNOWN
                }.joinToString(", ") { i ->
                    buildString {
                        append(i.name)
                        if (!i.ipAddress.isNullOrBlank()) append("=${i.ipAddress}/${i.subnetMask ?: ""}")
                        if (!i.ipv6Address.isNullOrBlank()) append(" v6=${i.ipv6Address}/${i.ipv6PrefixLength ?: 64}")
                        if (i.dhcpEnabled) append(" [DHCP]")
                        if (i.switchportMode == PtSwitchportMode.TRUNK) append(" [trunk nat=${i.nativeVlan} allow=${i.allowedVlans}]")
                        if (i.switchportMode == PtSwitchportMode.ACCESS && i.accessVlan != null) append(" [acc=${i.accessVlan}]")
                        if (i.adminUp == false) append(" [DOWN]")
                    }
                }
                val wlcNote = if (d.wlcWlans.isNotEmpty()) " wlcWlans=${d.wlcWlans}" else ""
                val ssidNote = if (d.ssids.isNotEmpty()) " ssids=${d.ssids}" else ""
                println("  DEV ${d.name} [${d.category} raw='${d.rawType}' model='${d.model}' pwr=${d.isPoweredOn} gw=${d.gateway}]$wlcNote$ssidNote :: $ifSummary")
            }

            // Diagnose (normal + best-effort)
            val net = PingEngine.toNet(doc)
            val issuesNormal = PingEngine.diagnose(net, bestEffort = false)
            println("  DIAGNOSE (normal): ${issuesNormal.size} issue(s)")
            for (iss in issuesNormal) {
                println("    [${iss.source}/${iss.code}] ${iss.device}: ${iss.what} ${if (iss.line.isNotBlank()) "| line='${iss.line}'" else ""}")
            }

            // Ping matrix across all non-passive, non-switch/hub/ap/cloud endpoints (or router SVIs)
            val endpoints = net.devices.filter {
                !it.isPassiveWiring && (it.type == "Pc" || it.type == "Server" || it.type == "Router")
            }
            var okCount = 0
            var failCount = 0
            var appErrCount = 0
            val sampledPairs = mutableListOf<Pair<PtNetDevice, PtNetDevice>>()
            for (i in endpoints.indices) {
                for (j in i + 1 until endpoints.size) {
                    sampledPairs.add(endpoints[i] to endpoints[j])
                }
            }
            println("  PING PAIRS (normal): ${sampledPairs.size} pair(s)")
            for ((a, b) in sampledPairs) {
                val res = PingEngine.ping(net, a.name, b.name, bestEffort = false)
                when (res.ok) {
                    true -> okCount++
                    false -> failCount++
                    null -> appErrCount++
                }
                println("    ${a.name} -> ${b.name}: ok=${res.ok} [${res.source}/${res.code}] ${res.what} | path=${res.path} | why=${res.why}")
                if (res.code == "APP_CRASH") {
                    throw AssertionError("APP_CRASH pinging ${a.name} -> ${b.name} in $displayName: ${res.why}")
                }
            }
            println("  SUMMARY normal: ok=$okCount fail=$failCount cannotJudge=$appErrCount")

            // Also run ConnectivityEstimator on up to 5 endpoint pairs so there are no crashes there either
            val estEndpoints = doc.devices.filter {
                !PingEngine.isPassiveWiring(it) && (it.category == PtDeviceCategory.PC || it.category == PtDeviceCategory.SERVER)
            }
            var estChecked = 0
            for (i in estEndpoints.indices) {
                for (j in i + 1 until estEndpoints.size) {
                    if (estChecked++ >= 5) break
                    val est = ConnectivityEstimator.estimate(doc, estEndpoints[i].index, estEndpoints[j].index)
                    println("  EST ${estEndpoints[i].name} -> ${estEndpoints[j].name}: ${est.verdict} | ${est.summary}")
                }
            }

            // Also check IPv6 tags/addresses present in raw XML
            val hasIpv6Xml = decode.sanitizedXml.contains("<IPV6_ADDRESS>", ignoreCase = true) ||
                decode.sanitizedXml.contains("ipv6 address", ignoreCase = true)
            val hasWlcXml = decode.sanitizedXml.contains("<CAPWAP_AC>", ignoreCase = true)
            val hasAsaXml = decode.sanitizedXml.contains("security-level", ignoreCase = true)
            val hasBgpXml = decode.sanitizedXml.contains("router bgp", ignoreCase = true)
            val hasPatchXml = decode.sanitizedXml.contains("Patch Panel", ignoreCase = true) ||
                decode.sanitizedXml.contains("Wall Mount", ignoreCase = true)
            println("  FEATURES IN XML: ipv6=$hasIpv6Xml wlc=$hasWlcXml asa=$hasAsaXml bgp=$hasBgpXml passiveWiring=$hasPatchXml")

            // If file has IPv6 addresses, test explicit IPv6 pings between every pair that has IPv6
            val v6Endpoints = net.devices.filter {
                !it.ipv6.isNullOrBlank() || it.config.any { line -> line.trim().startsWith("ipv6 address ", ignoreCase = true) }
            }
            if (v6Endpoints.isNotEmpty()) {
                println("  IPV6 ENDPOINTS: ${v6Endpoints.map { "${it.name}(${it.ipv6 ?: "cli"})" }}")
                for (i in v6Endpoints.indices) {
                    for (j in i + 1 until v6Endpoints.size) {
                        val a = v6Endpoints[i]
                        val b = v6Endpoints[j]
                        val target = b.ipv6 ?: continue
                        val res = PingEngine.ping(net, a.name, target)
                        println("    [v6] ${a.name} -> ${b.name} ($target): ok=${res.ok} [${res.source}/${res.code}] ${res.what} | why=${res.why}")
                    }
                }
            }
        }
    }
}
