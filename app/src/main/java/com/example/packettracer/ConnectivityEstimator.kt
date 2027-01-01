package com.example.packettracer

enum class ConnectivityVerdict(val label: String) {
    LIKELY_REACHABLE("Likely reachable"),
    LIKELY_UNREACHABLE("Likely unreachable"),
    CANNOT_DETERMINE("Cannot determine")
}

enum class DiagnosticSource(val label: String) {
    NONE("OK"),
    APP_LIMITATION("APP"),
    PKA_CONFIG("PKA")
}

enum class LinkCheckStatus {
    PATH_OK,
    PATH_FAIL,
    PATH_UNCERTAIN,
    LINK_UP,
    LINK_DOWN,
    CONSOLE,
    NEUTRAL
}

data class ConnectivityHop(
    val title: String,
    val detail: String,
    val status: ConnectivityVerdict
)

data class ConnectivityResult(
    val sourceDeviceIndex: Int,
    val destDeviceIndex: Int,
    val sourceIp: String?,
    val destIp: String?,
    val verdict: ConnectivityVerdict,
    val headline: String,
    val summary: String,
    val hops: List<ConnectivityHop>,
    val pathDeviceIndices: List<Int>,
    val pathLinkIndices: List<Int>,
    val linkStatuses: Map<Int, LinkCheckStatus>,
    val uncertaintyReasons: List<String>,
    val diagnosticSource: DiagnosticSource = when (verdict) {
        ConnectivityVerdict.LIKELY_REACHABLE -> DiagnosticSource.NONE
        ConnectivityVerdict.CANNOT_DETERMINE -> DiagnosticSource.APP_LIMITATION
        ConnectivityVerdict.LIKELY_UNREACHABLE -> DiagnosticSource.PKA_CONFIG
    },
    val shortBurstLabel: String = when (verdict) {
        ConnectivityVerdict.LIKELY_REACHABLE -> "Reply OK"
        ConnectivityVerdict.CANNOT_DETERMINE -> "APP limit"
        ConnectivityVerdict.LIKELY_UNREACHABLE -> "Packet Lost"
    },
    val whatHappened: String = headline,
    val whyItHappened: String = summary,
    val howToFix: String = when (verdict) {
        ConnectivityVerdict.LIKELY_REACHABLE -> "No action needed — echo and reply both arrived."
        ConnectivityVerdict.CANNOT_DETERMINE -> "Tap Diagnose or enable Best-Effort mode, or verify live in Cisco Packet Tracer."
        ConnectivityVerdict.LIKELY_UNREACHABLE -> "Inspect the highlighted device and config line, then fix it in Cisco Packet Tracer."
    },
    val code: String = when (verdict) {
        ConnectivityVerdict.LIKELY_REACHABLE -> "OK"
        ConnectivityVerdict.CANNOT_DETERMINE -> "UNSUPPORTED"
        ConnectivityVerdict.LIKELY_UNREACHABLE -> "FAIL"
    },
    val device: String = "",
    val line: String = "",
    val bypassedLines: List<String> = emptyList()
) {
    fun supportsBestEffortRetry(): Boolean =
        code == "UNSUPPORTED" ||
            ((code == "NO_IP" || code == "NO_DEST_IP") &&
                howToFix.contains("Best-Effort", ignoreCase = true))
}

/**
 * Offline connectivity evaluator powered by [PingEngine] (Kotlin port of pingEngine v2).
 * Supports connected, static (AD + exit interface), EIGRP, OSPF, RIP, VLAN/trunk/native/allowed,
 * dot1Q subinterfaces, inbound/outbound ACLs, static/dynamic NAT, and full echo + reply paths.
 *
 * Every error is caught so this estimator never crashes or returns blank error messages.
 */
object ConnectivityEstimator {

    fun estimate(
        doc: PtDocument,
        sourceIndex: Int,
        destIndex: Int,
        bestEffort: Boolean = false
    ): ConnectivityResult {
        val baseLinkStatuses = computeBaseLinkStatuses(doc)
        return try {
            val source = doc.devices.getOrNull(sourceIndex)
            val dest = doc.devices.getOrNull(destIndex)
            if (source == null || dest == null) {
                return ConnectivityResult(
                    sourceDeviceIndex = sourceIndex,
                    destDeviceIndex = destIndex,
                    sourceIp = null,
                    destIp = null,
                    verdict = ConnectivityVerdict.CANNOT_DETERMINE,
                    headline = "Select source and destination",
                    summary = "Pick two valid devices from the topology to run ping analysis.",
                    hops = emptyList(),
                    pathDeviceIndices = emptyList(),
                    pathLinkIndices = emptyList(),
                    linkStatuses = baseLinkStatuses,
                    uncertaintyReasons = listOf("Devices not selected"),
                    diagnosticSource = DiagnosticSource.APP_LIMITATION,
                    shortBurstLabel = "Pick pair",
                    whatHappened = "Source or destination device is not selected.",
                    whyItHappened = "Two valid topology devices are required to trace a ping.",
                    howToFix = "Pick both a source and a destination device.",
                    code = "BAD_DEVICE"
                )
            }

            val srcIp = bestEndpointIp(source)?.ipAddress
            val dstIp = bestEndpointIp(dest)?.ipAddress

            if (sourceIndex == destIndex) {
                val ok = source.isPoweredOn
                return ConnectivityResult(
                    sourceDeviceIndex = sourceIndex,
                    destDeviceIndex = destIndex,
                    sourceIp = srcIp,
                    destIp = dstIp,
                    verdict = if (ok) ConnectivityVerdict.LIKELY_REACHABLE else ConnectivityVerdict.LIKELY_UNREACHABLE,
                    headline = if (ok) "Loopback / same device" else "${source.name} is off",
                    summary = if (ok) "Local loopback on ${source.name} succeeded." else "Power is off on ${source.name}.",
                    hops = listOf(
                        ConnectivityHop(
                            source.name,
                            if (ok) "Powered on (${srcIp ?: "no IP"})" else "POWER_OFF",
                            if (ok) ConnectivityVerdict.LIKELY_REACHABLE else ConnectivityVerdict.LIKELY_UNREACHABLE
                        )
                    ),
                    pathDeviceIndices = listOf(sourceIndex),
                    pathLinkIndices = emptyList(),
                    linkStatuses = baseLinkStatuses,
                    uncertaintyReasons = emptyList(),
                    diagnosticSource = if (ok) DiagnosticSource.NONE else DiagnosticSource.PKA_CONFIG,
                    shortBurstLabel = if (ok) "Reply OK" else "POWER_OFF",
                    whatHappened = if (ok) "Loopback ping succeeded." else "${source.name} is off",
                    whyItHappened = if (ok) "Source and destination are the same powered-on device." else "Power is off.",
                    howToFix = if (ok) "No action needed." else "Turn on ${source.name}.",
                    code = if (ok) "OK" else "POWER_OFF",
                    device = source.name
                )
            }

            val net = PingEngine.toNet(doc)
            val engineRes = PingEngine.ping(net, source.name, dest.name, bestEffort = bestEffort)

            val pathDeviceIndices = mapPathDevices(doc, engineRes.path, sourceIndex, destIndex)
            val pathLinkIndices = mapPathLinks(doc, pathDeviceIndices)

            val verdict = when (engineRes.ok) {
                true -> ConnectivityVerdict.LIKELY_REACHABLE
                false -> ConnectivityVerdict.LIKELY_UNREACHABLE
                null -> ConnectivityVerdict.CANNOT_DETERMINE
            }
            val diagSource = when {
                engineRes.ok == true -> DiagnosticSource.NONE
                engineRes.source.equals("APP", ignoreCase = true) -> DiagnosticSource.APP_LIMITATION
                engineRes.ok == null -> DiagnosticSource.APP_LIMITATION
                else -> DiagnosticSource.PKA_CONFIG
            }
            val linkStatus = when (verdict) {
                ConnectivityVerdict.LIKELY_REACHABLE -> LinkCheckStatus.PATH_OK
                ConnectivityVerdict.LIKELY_UNREACHABLE -> LinkCheckStatus.PATH_FAIL
                ConnectivityVerdict.CANNOT_DETERMINE -> LinkCheckStatus.PATH_UNCERTAIN
            }
            val coloredLinks = colorPath(baseLinkStatuses, pathLinkIndices, linkStatus)

            val hops = buildList {
                pathDeviceIndices.forEachIndexed { i, devIdx ->
                    val d = doc.devices.getOrNull(devIdx) ?: return@forEachIndexed
                    val isLast = i == pathDeviceIndices.lastIndex
                    val status = when {
                        verdict == ConnectivityVerdict.LIKELY_REACHABLE -> ConnectivityVerdict.LIKELY_REACHABLE
                        isLast -> verdict
                        else -> ConnectivityVerdict.LIKELY_REACHABLE
                    }
                    val detail = when {
                        i == 0 -> "Start (${srcIp ?: "no IP"})"
                        isLast && verdict == ConnectivityVerdict.LIKELY_REACHABLE -> "Reached (${dstIp ?: d.name}) · reply returned"
                        isLast -> buildString {
                            append(engineRes.code)
                            if (engineRes.what.isNotBlank()) append(" — ${engineRes.what}")
                        }
                        else -> "Forwarded via ${d.name}"
                    }
                    add(ConnectivityHop(title = d.name, detail = detail, status = status))
                }
                if (isEmpty()) {
                    add(ConnectivityHop(engineRes.device.ifBlank { source.name }, engineRes.what, verdict))
                }
            }

            val what = engineRes.what.ifBlank {
                if (verdict == ConnectivityVerdict.LIKELY_REACHABLE) "Ping success" else "Ping failed (${engineRes.code})"
            }
            val why = engineRes.why.ifBlank {
                if (verdict == ConnectivityVerdict.LIKELY_REACHABLE) "Request and reply both arrived." else "No extra detail returned."
            }
            val how = engineRes.how.ifBlank {
                if (verdict == ConnectivityVerdict.LIKELY_REACHABLE) "No action needed." else "Tap Diagnose or inspect the device Running config."
            }

            val uncertainties = when {
                engineRes.ok == null -> listOf(why)
                engineRes.bypassedLines.isNotEmpty() -> {
                    val (dhcpNotes, skippedLines) = engineRes.bypassedLines.partition { it.contains(" DHCP=") }
                    buildList {
                        if (dhcpNotes.isNotEmpty()) add("Simulated DHCP lease: ${dhcpNotes.joinToString("; ")}")
                        if (skippedLines.isNotEmpty()) add("Best-Effort skipped ${skippedLines.size} unsimulated line(s).")
                    }
                }
                else -> emptyList()
            }

            ConnectivityResult(
                sourceDeviceIndex = sourceIndex,
                destDeviceIndex = destIndex,
                sourceIp = srcIp,
                destIp = dstIp,
                verdict = verdict,
                headline = what,
                summary = why,
                hops = hops,
                pathDeviceIndices = pathDeviceIndices,
                pathLinkIndices = pathLinkIndices,
                linkStatuses = coloredLinks,
                uncertaintyReasons = uncertainties,
                diagnosticSource = diagSource,
                shortBurstLabel = shortLabelForCode(engineRes.code, engineRes.ok),
                whatHappened = what,
                whyItHappened = why,
                howToFix = how,
                code = engineRes.code.ifBlank { if (verdict == ConnectivityVerdict.LIKELY_REACHABLE) "OK" else "ERROR" },
                device = engineRes.device,
                line = engineRes.line,
                bypassedLines = engineRes.bypassedLines
            )
        } catch (e: Throwable) {
            val msg = e.message?.takeIf { it.isNotBlank() } ?: e::class.java.simpleName
            ConnectivityResult(
                sourceDeviceIndex = sourceIndex,
                destDeviceIndex = destIndex,
                sourceIp = null,
                destIp = null,
                verdict = ConnectivityVerdict.CANNOT_DETERMINE,
                headline = "App error, the activity was not judged",
                summary = msg,
                hops = listOf(ConnectivityHop("APP_CRASH", msg, ConnectivityVerdict.CANNOT_DETERMINE)),
                pathDeviceIndices = listOfNotNull(doc.devices.getOrNull(sourceIndex)?.index),
                pathLinkIndices = emptyList(),
                linkStatuses = baseLinkStatuses,
                uncertaintyReasons = listOf(msg),
                diagnosticSource = DiagnosticSource.APP_LIMITATION,
                shortBurstLabel = "APP_CRASH",
                whatHappened = "App error, the activity was not judged",
                whyItHappened = msg,
                howToFix = "Report this text with the .pka file.",
                code = "APP_CRASH",
                device = "",
                line = ""
            )
        }
    }

    private fun shortLabelForCode(code: String, ok: Boolean?): String = when {
        ok == true -> "Reply OK"
        code == "NO_ROUTE" -> "No route"
        code == "ACL_IN" || code == "ACL_OUT" -> "ACL block"
        code == "NEXT_HOP_DOWN" -> "Next-hop down"
        code == "GATEWAY_UNREACHABLE" -> "GW unreachable"
        code == "HOST_UNREACHABLE" -> "Host unreachable"
        code == "VLAN_NOT_ALLOWED" -> "VLAN blocked"
        code == "TRUNK_MISMATCH" -> "Trunk mismatch"
        code == "NATIVE_VLAN_MISMATCH" -> "Native VLAN"
        code == "VLAN_MISMATCH" -> "VLAN mismatch"
        code == "SHUTDOWN" -> "Port shut"
        code == "NO_GATEWAY" -> "No gateway"
        code == "GATEWAY_SUBNET" -> "Bad gateway"
        code == "POWER_OFF" -> "Power off"
        code == "NO_CABLE" -> "No cable"
        code == "NO_IP" || code == "NO_DEST_IP" -> "No IP"
        code == "ALL_DOWN" -> "All down"
        code == "LOOP" -> "Loop"
        code == "UNSUPPORTED" -> "Unsimulated"
        code == "BAD_DEVICE" -> "Bad device"
        code == "APP_CRASH" -> "APP_CRASH"
        else -> code.ifBlank { "Failed" }
    }

    private fun mapPathDevices(
        doc: PtDocument,
        pathNames: List<String>,
        sourceIndex: Int,
        destIndex: Int
    ): List<Int> {
        if (pathNames.isEmpty()) return listOf(sourceIndex)
        val byName = doc.devices.associateBy { it.name }
        val result = mutableListOf<Int>()
        for (name in pathNames) {
            val d = byName[name]
            if (d != null) {
                result.add(d.index)
            }
        }
        if (result.isEmpty()) {
            result.add(sourceIndex)
            if (destIndex != sourceIndex) result.add(destIndex)
        }
        // Expand direct router-to-router / host-to-router hops through intermediate L2 switches
        // so the animated envelope visually travels along actual cables instead of cutting across empty space.
        if (result.size < 2) return result
        val expanded = mutableListOf(result.first())
        for (i in 0 until result.size - 1) {
            val a = result[i]
            val b = result[i + 1]
            if (findDirectLink(doc, a, b) != null) {
                expanded.add(b)
            } else {
                val bridge = findShortestSwitchPath(doc, a, b)
                if (bridge != null && bridge.size >= 2) {
                    expanded.addAll(bridge.drop(1))
                } else {
                    expanded.add(b)
                }
            }
        }
        return expanded
    }

    private fun findDirectLink(doc: PtDocument, a: Int, b: Int): PtLink? =
        doc.links.firstOrNull {
            it.cableType != PtCableType.CONSOLE &&
                ((it.fromDeviceIndex == a && it.toDeviceIndex == b) ||
                    (it.fromDeviceIndex == b && it.toDeviceIndex == a))
        }

    private fun findShortestSwitchPath(doc: PtDocument, start: Int, goal: Int): List<Int>? {
        val adj = mutableMapOf<Int, MutableList<Int>>()
        for (l in doc.links) {
            if (l.cableType == PtCableType.CONSOLE) continue
            adj.getOrPut(l.fromDeviceIndex) { mutableListOf() }.add(l.toDeviceIndex)
            adj.getOrPut(l.toDeviceIndex) { mutableListOf() }.add(l.fromDeviceIndex)
        }
        val queue = ArrayDeque<List<Int>>()
        val visited = mutableSetOf(start)
        queue.add(listOf(start))
        while (queue.isNotEmpty()) {
            val p = queue.removeFirst()
            val cur = p.last()
            if (cur == goal) return p
            if (p.size > 10) continue
            for (next in adj[cur].orEmpty()) {
                if (!visited.add(next)) continue
                val d = doc.devices.getOrNull(next) ?: continue
                val isL2 = d.category in setOf(
                    PtDeviceCategory.SWITCH,
                    PtDeviceCategory.MULTILAYER_SWITCH,
                    PtDeviceCategory.HUB,
                    PtDeviceCategory.ACCESS_POINT,
                    PtDeviceCategory.IP_PHONE
                ) || PingEngine.isPassiveWiring(d)
                if (next == goal || isL2) {
                    queue.add(p + next)
                }
            }
        }
        return null
    }

    private fun mapPathLinks(doc: PtDocument, pathDevices: List<Int>): List<Int> {
        val links = mutableListOf<Int>()
        for (i in 0 until pathDevices.size - 1) {
            val a = pathDevices[i]
            val b = pathDevices[i + 1]
            findDirectLink(doc, a, b)?.let { links.add(it.index) }
        }
        return links
    }

    private fun bestEndpointIp(dev: PtDevice): PtInterface? =
        dev.interfaces.firstOrNull { it.adminUp != false && !it.ipAddress.isNullOrBlank() && !it.subnetMask.isNullOrBlank() }
            ?: dev.interfaces.firstOrNull { !it.ipAddress.isNullOrBlank() }

    private fun computeBaseLinkStatuses(doc: PtDocument): Map<Int, LinkCheckStatus> {
        return doc.links.associate { link ->
            val fromDev = doc.devices.getOrNull(link.fromDeviceIndex)
            val toDev = doc.devices.getOrNull(link.toDeviceIndex)
            val fromIface = fromDev?.interfaces?.firstOrNull { it.name.equals(link.fromPort, true) }
            val toIface = toDev?.interfaces?.firstOrNull { it.name.equals(link.toPort, true) }
            val status = when {
                link.cableType == PtCableType.CONSOLE -> LinkCheckStatus.CONSOLE
                !link.functional || fromDev?.isPoweredOn == false || toDev?.isPoweredOn == false ||
                    fromIface?.adminUp == false || toIface?.adminUp == false -> LinkCheckStatus.LINK_DOWN
                else -> LinkCheckStatus.LINK_UP
            }
            link.index to status
        }
    }

    private fun colorPath(
        base: Map<Int, LinkCheckStatus>,
        pathLinks: List<Int>,
        status: LinkCheckStatus
    ): Map<Int, LinkCheckStatus> {
        val m = base.toMutableMap()
        for (idx in pathLinks) {
            m[idx] = status
        }
        return m
    }

    internal fun ipv4ToInt(ip: String): Int? {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return null
        var acc = 0
        for (p in parts) {
            val octet = p.toIntOrNull() ?: return null
            if (octet !in 0..255) return null
            acc = (acc shl 8) or octet
        }
        return acc
    }
}
