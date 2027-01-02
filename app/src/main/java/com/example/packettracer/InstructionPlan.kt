package com.example.packettracer

/**
 * Reads Packet Tracer activity HTML instructions and topology notes so Auto Fix knows
 * what addressing, VLANs/trunks, subinterfaces, DHCP pools/relays, RIPv2, static/floating
 * default routes, static NAT, and device connections the activity asks for.
 *
 * Rows or values containing NetAcad template variables like `[[R1Name]]` are skipped safely.
 */
object InstructionPlan {
    data class AddressRow(
        val device: String,
        val iface: String,
        val ip: String,
        val mask: String?,
        val gateway: String?,
        val isDhcp: Boolean
    )

    data class VlanRow(
        val vlanId: Int,
        val name: String,
        val interfaces: List<String>,
        val isNative: Boolean,
        val deviceHint: String?
    )

    data class ConnectionHint(
        val devA: String,
        val portA: String,
        val devB: String,
        val portB: String
    )

    data class ParsedInstructions(
        val addressRows: List<AddressRow>,
        val vlanRows: List<VlanRow>,
        val connectionHints: List<ConnectionHint>,
        val plainText: String
    )

    data class ApplyResult(
        val changes: List<String>,
        val notes: List<String> = emptyList()
    )

    private val ipv4Re = Regex("""\b(\d{1,3}(?:\.\d{1,3}){3})\b""")
    private val placeholderRe = Regex("""\[\[[^\]]+\]\]""")
    private val tableRe = Regex("""<table\b[^>]*>([\s\S]*?)</table>""", RegexOption.IGNORE_CASE)
    private val trRe = Regex("""<tr\b[^>]*>([\s\S]*?)</tr>""", RegexOption.IGNORE_CASE)
    private val cellRe = Regex("""<t[hd]\b[^>]*>([\s\S]*?)</t[hd]>""", RegexOption.IGNORE_CASE)
    private val tagRe = Regex("""<[^>]+>""")
    private val spaceRe = Regex("""\s+""")

    private fun decodeHtml(raw: String): String = raw
        .replace(Regex("""<style\b[^>]*>[\s\S]*?</style>""", RegexOption.IGNORE_CASE), " ")
        .replace(Regex("""<script\b[^>]*>[\s\S]*?</script>""", RegexOption.IGNORE_CASE), " ")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&ndash;", "-")
        .replace("&mdash;", "-")
        .replace("&#x2013;", "-")
        .replace("&#x2014;", "-")
        .replace("&#x2019;", "'")
        .replace("&rsquo;", "'")
        .replace("&lsquo;", "'")
        .replace("&middot;", "·")
        .replace(Regex("""&#(\d+);""")) { m ->
            val code = m.groupValues[1].toIntOrNull()
            if (code != null && code in 32..126) code.toChar().toString() else " "
        }

    private fun cleanCell(html: String): String =
        decodeHtml(html.replace(tagRe, " ")).replace(spaceRe, " ").trim()

    private fun toPlainText(pages: List<String>): String = pages.joinToString("\n") { page ->
        decodeHtml(
            page.replace(Regex("""</?(?:p|div|br|li|tr|h[1-6])\b[^>]*>""", RegexOption.IGNORE_CASE), "\n")
                .replace(tagRe, " ")
        ).lines().joinToString("\n") { it.replace(spaceRe, " ").trim() }.replace(Regex("\n{2,}"), "\n")
    }

    private fun isValidIp(s: String): Boolean {
        val parts = s.trim().split('.')
        return parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }
    }

    private fun isValidMask(s: String): Boolean {
        if (!isValidIp(s)) return false
        val n = num(s)
        val inv = (n xor 0xFFFFFFFFL) and 0xFFFFFFFFL
        return n != 0L && (inv and (inv + 1L)) == 0L
    }

    private fun num(ip: String): Long =
        ip.trim().split('.').fold(0L) { a, p -> (a shl 8) or (p.toLongOrNull() ?: 0L) }

    private fun dotted(n: Long): String =
        listOf(24, 16, 8, 0).joinToString(".") { ((n shr it) and 0xFFL).toString() }

    private fun cidrToMask(prefix: Int): String =
        dotted(if (prefix <= 0) 0L else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL)

    private fun classful(ip: Long): Long = ip and when {
        (ip shr 24) < 128L -> 0xFF000000L
        (ip shr 24) < 192L -> 0xFFFF0000L
        else -> 0xFFFFFF00L
    }

    private fun normIf(raw: String): String {
        val s = raw.trim().lowercase().replace(" ", "")
        return when {
            s.startsWith("tengigabitethernet") -> "te" + s.removePrefix("tengigabitethernet")
            s.startsWith("gigabitethernet") -> "gi" + s.removePrefix("gigabitethernet")
            s.startsWith("fastethernet") -> "fa" + s.removePrefix("fastethernet")
            s.startsWith("ethernet") -> "eth" + s.removePrefix("ethernet")
            s.startsWith("serial") -> "se" + s.removePrefix("serial")
            s.startsWith("loopback") -> "lo" + s.removePrefix("loopback")
            s.startsWith("port-channel") -> "po" + s.removePrefix("port-channel")
            s.startsWith("vlan") -> "vl" + s.removePrefix("vlan")
            s.startsWith("gig") -> "gi" + s.removePrefix("gig")
            s.startsWith("fast") -> "fa" + s.removePrefix("fast")
            s.startsWith("g") && s.length > 1 && s[1].isDigit() -> "gi" + s.substring(1)
            s.startsWith("f") && s.length > 1 && s[1].isDigit() -> "fa" + s.substring(1)
            s.startsWith("s") && s.length > 1 && s[1].isDigit() -> "se" + s.substring(1)
            else -> s
        }
    }

    private fun fullIfName(raw: String): String {
        val s = raw.trim().replace(Regex("\\s+"), "")
        val m = Regex("""^([A-Za-z-]+)(\d+(?:/\d+)*(?:\.\d+)?)$""").find(s) ?: return raw.trim()
        val prefix = m.groupValues[1].lowercase()
        val numPart = m.groupValues[2]
        val full = when {
            prefix == "g" || prefix == "gi" || prefix == "gig" || prefix.startsWith("gigabit") -> "GigabitEthernet"
            prefix == "f" || prefix == "fa" || prefix == "fast" || prefix.startsWith("fasteth") -> "FastEthernet"
            prefix == "te" || prefix.startsWith("tengig") -> "TenGigabitEthernet"
            prefix == "e" || prefix == "eth" || prefix.startsWith("ethernet") -> "Ethernet"
            prefix == "s" || prefix == "se" || prefix == "ser" || prefix.startsWith("serial") -> "Serial"
            prefix == "lo" || prefix.startsWith("loopback") -> "Loopback"
            prefix == "vl" || prefix.startsWith("vlan") -> "Vlan"
            prefix == "po" || prefix.startsWith("port-ch") -> "Port-channel"
            else -> m.groupValues[1]
        }
        return "$full$numPart"
    }

    private fun expandPortList(spec: String): List<String> {
        val out = mutableListOf<String>()
        val parts = spec.split(Regex("[,;\\s]+")).map { it.trim() }.filter { it.isNotEmpty() }
        for (part in parts) {
            val rangeMatch = Regex("""^([A-Za-z]+\d+/)(\d+)-(\d+)$""").find(part)
            if (rangeMatch != null) {
                val base = rangeMatch.groupValues[1]
                val a = rangeMatch.groupValues[2].toIntOrNull()
                val b = rangeMatch.groupValues[3].toIntOrNull()
                if (a != null && b != null && a <= b && (b - a) <= 64) {
                    for (i in a..b) out.add(fullIfName("$base$i"))
                    continue
                }
            }
            val threeRange = Regex("""^([A-Za-z]+\d+/\d+/)(\d+)-(\d+)$""").find(part)
            if (threeRange != null) {
                val base = threeRange.groupValues[1]
                val a = threeRange.groupValues[2].toIntOrNull()
                val b = threeRange.groupValues[3].toIntOrNull()
                if (a != null && b != null && a <= b && (b - a) <= 64) {
                    for (i in a..b) out.add(fullIfName("$base$i"))
                    continue
                }
            }
            if (Regex("""^[A-Za-z]+\s*\d+(?:/\d+)*(?:\.\d+)?$""").matches(part) &&
                !part.lowercase().startsWith("vlan")
            ) {
                out.add(fullIfName(part))
            }
        }
        return out.distinct()
    }

    private fun cleanVlanName(raw: String): String {
        val cleaned = raw.trim().replace(Regex("[^A-Za-z0-9_/-]"), "")
        return cleaned.take(32).ifBlank { "VLAN" }
    }

    private fun isHeaderUseful(row: List<String>, needle: String): Int =
        row.indexOfFirst { it.lowercase().contains(needle) }

    fun parse(doc: PtDocument): ParsedInstructions {
        val pages = doc.instructionPages
        if (pages.isEmpty()) return ParsedInstructions(emptyList(), emptyList(), emptyList(), "")

        val addressRows = mutableListOf<AddressRow>()
        val vlanRows = mutableListOf<VlanRow>()
        val connectionHints = mutableListOf<ConnectionHint>()
        val devNames = doc.devices.map { it.name }.sortedByDescending { it.length }

        fun resolveDevice(raw: String): String? {
            val cleaned = raw.trim()
            if (cleaned.isEmpty() || placeholderRe.containsMatchIn(cleaned)) return null
            return devNames.firstOrNull { it.equals(cleaned, ignoreCase = true) }
                ?: devNames.firstOrNull { cleaned.equals(it.replace(" ", ""), ignoreCase = true) }
        }

        val fullHtml = pages.joinToString("\n")
        val rowspanRe = Regex("""rowspan\s*=\s*["']?(\d+)""", RegexOption.IGNORE_CASE)
        for (tableMatch in tableRe.findAll(fullHtml)) {
            val activeSpans = mutableMapOf<Int, Pair<Int, String>>()
            val rows = mutableListOf<List<String>>()
            for (tr in trRe.findAll(tableMatch.groupValues[1])) {
                val rawCells = cellRe.findAll(tr.groupValues[1]).toList()
                if (rawCells.isEmpty()) continue
                val row = mutableListOf<String>()
                var col = 0
                var cellIdx = 0
                while (cellIdx < rawCells.size || col in activeSpans) {
                    val span = activeSpans[col]
                    if (span != null) {
                        row.add(span.second)
                        if (span.first <= 1) activeSpans.remove(col) else activeSpans[col] = (span.first - 1) to span.second
                        col++
                    } else {
                        val m = rawCells[cellIdx++]
                        val text = cleanCell(m.groupValues[1])
                        val openTag = m.value.substringBefore('>')
                        val rs = rowspanRe.find(openTag)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
                        row.add(text)
                        if (rs > 1) activeSpans[col] = (rs - 1) to text
                        col++
                    }
                }
                if (row.isNotEmpty()) rows.add(row)
            }
            if (rows.size < 2) continue

            val hdr = rows.first()
            val devIdx = isHeaderUseful(hdr, "device")
            val ifIdx = hdr.indexOfFirst {
                val l = it.lowercase()
                l.contains("interface") || l == "port" || l.startsWith("port ")
            }
            val ipIdx = hdr.indexOfFirst {
                val l = it.lowercase()
                l.contains("ipv4") || l.contains("ip address") || l == "ip"
            }
            val maskIdx = hdr.indexOfFirst { it.lowercase().contains("mask") }
            val gwIdx = hdr.indexOfFirst { it.lowercase().contains("gateway") }
            val vlanIdx = hdr.indexOfFirst { it.lowercase() == "vlan" || it.lowercase().startsWith("vlan ") }
            val nameIdx = hdr.indexOfFirst { it.lowercase() == "name" || it.lowercase().contains("vlan name") }
            val remoteDevIdx = hdr.indexOfFirst {
                val l = it.lowercase()
                l.contains("connect") || l.contains("remote") || l.contains("to device")
            }

            // 1) Addressing Table
            if (devIdx >= 0 && ifIdx >= 0 && ipIdx >= 0 && vlanIdx < 0) {
                var lastDevice = ""
                for (row in rows.drop(1)) {
                    if (row.any { placeholderRe.containsMatchIn(it) }) continue
                    val rawDev = row.getOrNull(devIdx).orEmpty().trim()
                    if (rawDev.isNotEmpty()) lastDevice = rawDev
                    val dev = lastDevice
                    if (dev.isEmpty() || placeholderRe.containsMatchIn(dev)) continue
                    val iface = row.getOrNull(ifIdx).orEmpty().trim()
                    val ipCell = row.getOrNull(ipIdx).orEmpty().trim()
                    val maskCell = if (maskIdx >= 0) row.getOrNull(maskIdx).orEmpty().trim() else ""
                    val gwCell = if (gwIdx >= 0) row.getOrNull(gwIdx).orEmpty().trim() else ""
                    if (iface.isEmpty()) continue
                    val isDhcp = ipCell.contains("dhcp", ignoreCase = true)
                    if (isDhcp) {
                        addressRows.add(AddressRow(dev, iface, "DHCP", null, null, isDhcp = true))
                    } else if (ipCell.contains('/')) {
                        val ipPart = ipCell.substringBefore('/').trim()
                        val pref = ipCell.substringAfter('/').trim().toIntOrNull()
                        if (isValidIp(ipPart) && pref != null && pref in 8..30) {
                            val gw = gwCell.takeIf { isValidIp(it) }
                            addressRows.add(AddressRow(dev, iface, ipPart, cidrToMask(pref), gw, isDhcp = false))
                        }
                    } else if (isValidIp(ipCell)) {
                        val mask = maskCell.takeIf { isValidMask(it) }
                        val gw = gwCell.takeIf { isValidIp(it) }
                        addressRows.add(AddressRow(dev, iface, ipCell, mask, gw, isDhcp = false))
                    }
                }
            }

            // 2) VLAN and Port Assignments Table
            if (vlanIdx >= 0 && ifIdx >= 0) {
                var lastDev = ""
                for (row in rows.drop(1)) {
                    if (row.any { placeholderRe.containsMatchIn(it) }) continue
                    val vlanId = row.getOrNull(vlanIdx)?.trim()?.toIntOrNull() ?: continue
                    if (vlanId !in 1..4094) continue
                    val vName = if (nameIdx >= 0) row.getOrNull(nameIdx).orEmpty().trim() else "VLAN$vlanId"
                    val ifSpec = row.getOrNull(ifIdx).orEmpty().trim()
                    val ports = expandPortList(ifSpec)
                    val isNative = vName.contains("native", ignoreCase = true)
                    val devHint = if (devIdx >= 0) {
                        val rd = row.getOrNull(devIdx).orEmpty().trim()
                        if (rd.isNotEmpty()) lastDev = rd
                        lastDev.takeIf { it.isNotEmpty() }
                    } else null
                    vlanRows.add(VlanRow(vlanId, cleanVlanName(vName), ports, isNative, devHint))
                }
            }

            // 3) Device Connection Table
            if (devIdx >= 0 && ifIdx >= 0 && remoteDevIdx >= 0) {
                var lastDev = ""
                val remotePortIdx = hdr.indexOfLast {
                    val l = it.lowercase()
                    (l.contains("interface") || l.contains("port")) && hdr.indexOf(it) != ifIdx
                }.takeIf { it > ifIdx } ?: -1
                for (row in rows.drop(1)) {
                    if (row.any { placeholderRe.containsMatchIn(it) }) continue
                    val rd = row.getOrNull(devIdx).orEmpty().trim()
                    if (rd.isNotEmpty()) lastDev = rd
                    val devA = resolveDevice(lastDev) ?: continue
                    val portA = row.getOrNull(ifIdx)?.trim().orEmpty()
                    val remoteText = row.getOrNull(remoteDevIdx)?.trim().orEmpty()
                    if (portA.isEmpty() || remoteText.isEmpty()) continue
                    if (remotePortIdx >= 0) {
                        val devB = resolveDevice(remoteText) ?: continue
                        val portB = row.getOrNull(remotePortIdx)?.trim().orEmpty()
                        if (portB.isNotEmpty()) connectionHints.add(ConnectionHint(devA, fullIfName(portA), devB, fullIfName(portB)))
                    } else {
                        val parts = remoteText.split(Regex("""\s+|:""")).filter { it.isNotBlank() }
                        val devB = parts.firstOrNull()?.let(::resolveDevice)
                        val portB = parts.getOrNull(1)
                        if (devB != null && !portB.isNullOrBlank()) {
                            connectionHints.add(ConnectionHint(devA, fullIfName(portA), devB, fullIfName(portB)))
                        }
                    }
                }
            }
        }

        return ParsedInstructions(addressRows, vlanRows, connectionHints, toPlainText(pages))
    }

    fun apply(doc: PtDocument, cli: PtCli): ApplyResult {
        if (doc.instructionPages.isEmpty() && doc.notes.isEmpty()) return ApplyResult(emptyList())
        val parsed = parse(doc)
        val changes = mutableListOf<String>()
        val notes = mutableListOf<String>()

        fun fix(dev: String, vararg commands: String) {
            val before = cli.net
            cli.fix(dev, commands.toList())
            if (cli.net != before) changes.add("[Instructions] $dev: ${commands.joinToString(" > ")}")
        }

        fun findDev(name: String): PtNetDevice? =
            cli.net.devices.firstOrNull { it.name.equals(name, ignoreCase = true) }

        fun peerOnPort(devName: String, portName: String): Pair<PtNetDevice, String>? {
            val np = normIf(portName)
            for (l in cli.net.links) {
                if (l.a == devName && normIf(l.aPort) == np) {
                    return cli.net.devices.firstOrNull { it.name == l.b }?.let { it to l.bPort }
                }
                if (l.b == devName && normIf(l.bPort) == np) {
                    return cli.net.devices.firstOrNull { it.name == l.a }?.let { it to l.aPort }
                }
            }
            return null
        }

        fun ifIpMask(dev: PtNetDevice, portName: String): Pair<String, String>? {
            val np = normIf(portName)
            val block = cli.blocks(dev, "interface ").firstOrNull {
                normIf(it.first.removePrefix("interface ")) == np
            } ?: return null
            val parts = block.second.map { it.trim().split(spaceRe) }
                .firstOrNull { it.size >= 4 && it[0] == "ip" && it[1] == "address" && isValidIp(it[2]) }
                ?: return null
            return parts[2] to parts[3]
        }

        fun isRouterLike(d: PtNetDevice): Boolean =
            d.type == "Router" || (d.type == "Switch" && d.config.any { it.trim().equals("ip routing", true) })

        val nativeVlans = parsed.vlanRows.filter { it.isNative }.map { it.vlanId }.toSet()

        // 1) Apply VLAN & Port Assignments Table to target switch(es)
        if (parsed.vlanRows.isNotEmpty()) {
            val switches = cli.net.devices.filter { it.type == "Switch" && it.power }
            val reqTargetSwitch = Regex("""(?:VLANs?|trunk)\s+on\s+([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
                .find(parsed.plainText)?.groupValues?.getOrNull(1)
                ?.let { n -> switches.firstOrNull { it.name.equals(n, ignoreCase = true) } }
            val defaultSwitch = reqTargetSwitch ?: switches.singleOrNull()
            val bySwitch = parsed.vlanRows.groupBy { row ->
                row.deviceHint?.let { h -> switches.firstOrNull { it.name.equals(h, ignoreCase = true) } } ?: defaultSwitch
            }
            val disableUnused = Regex("""(?:unused|not assigned to a vlan)[^.\n]{0,40}(?:disabled|shut\s*down)""", RegexOption.IGNORE_CASE)
                .containsMatchIn(parsed.plainText)

            for ((sw, rows) in bySwitch) {
                if (sw == null) continue
                val assignedAccessPorts = mutableSetOf<String>()
                val trunkPorts = mutableSetOf<String>()
                val allVlanIds = rows.map { it.vlanId }.distinct().sorted()
                val swNative = rows.firstOrNull { it.isNative }?.vlanId

                // Create and name VLANs
                for (row in rows.distinctBy { it.vlanId }) {
                    val existing = cli.blocks(sw, "vlan ${row.vlanId}").firstOrNull()
                    if (existing == null || existing.second.none { it.startsWith("name ", true) }) {
                        fix(sw.name, "vlan ${row.vlanId}", "name ${row.name}")
                    }
                }
                // Assign access ports and identify native/trunk ports
                for (row in rows) {
                    if (row.isNative) {
                        for (port in row.interfaces) {
                            trunkPorts.add(normIf(port))
                            val full = fullIfName(port)
                            fix(sw.name, "interface $full", "switchport mode trunk")
                            fix(sw.name, "interface $full", "switchport trunk native vlan ${row.vlanId}")
                            fix(sw.name, "interface $full", "switchport trunk allowed vlan ${allVlanIds.joinToString(",")}")
                            fix(sw.name, "interface $full", "no shutdown")
                        }
                    } else {
                        for (port in row.interfaces) {
                            val np = normIf(port)
                            assignedAccessPorts.add(np)
                            val full = fullIfName(port)
                            fix(sw.name, "interface $full", "switchport mode access")
                            fix(sw.name, "interface $full", "switchport access vlan ${row.vlanId}")
                            fix(sw.name, "interface $full", "no shutdown")
                        }
                    }
                }
                // Also ensure any link from this switch to a router with subinterfaces is a trunk
                for (link in cli.net.links) {
                    val (swPort, otherName) = when {
                        link.a == sw.name -> link.aPort to link.b
                        link.b == sw.name -> link.bPort to link.a
                        else -> continue
                    }
                    val other = cli.net.devices.firstOrNull { it.name == otherName } ?: continue
                    val hasSubRow = parsed.addressRows.any {
                        it.device.equals(other.name, true) && '.' in it.iface
                    }
                    if (other.type == "Router" && (hasSubRow || cli.blocks(other, "interface ").any { '.' in it.first })) {
                        trunkPorts.add(normIf(swPort))
                        val full = fullIfName(swPort)
                        fix(sw.name, "interface $full", "switchport mode trunk")
                        if (swNative != null) fix(sw.name, "interface $full", "switchport trunk native vlan $swNative")
                        if (allVlanIds.isNotEmpty()) {
                            fix(sw.name, "interface $full", "switchport trunk allowed vlan ${allVlanIds.joinToString(",")}")
                        }
                        fix(sw.name, "interface $full", "no shutdown")
                    }
                }
                // Disable unassigned physical ports if instructions ask for it
                if (disableUnused) {
                    val latestSw = findDev(sw.name) ?: sw
                    for ((hdr, body) in cli.blocks(latestSw, "interface ")) {
                        val ifN = hdr.removePrefix("interface ").trim()
                        if (ifN.startsWith("Vlan", true) || ifN.startsWith("Loopback", true)) continue
                        val np = normIf(ifN)
                        if (np in assignedAccessPorts || np in trunkPorts) continue
                        val peer = peerOnPort(latestSw.name, ifN)
                        if (peer != null && (peer.first.type == "Router" || peer.first.type == "Switch")) continue
                        if ("shutdown" !in body) {
                            fix(latestSw.name, hdr, "shutdown")
                        }
                    }
                }
            }
        }

        // 2) Apply Addressing Table (skipping conflicting masks where existing config already matches peer!)
        for (row in parsed.addressRows) {
            val dev = findDev(row.device) ?: continue
            if (!dev.power) continue
            if (dev.type == "Pc" || dev.type == "Server") {
                if (row.isDhcp) {
                    if (!dev.dhcp) fix(dev.name, "ipconfig dhcp")
                } else if (row.mask != null) {
                    val needsUpdate = dev.ip.isNullOrBlank() || dev.ip.startsWith("169.254.") ||
                        dev.mask != row.mask || (row.gateway != null && dev.gw != row.gateway) || dev.ip != row.ip
                    if (needsUpdate && !dev.dhcp) {
                        val gwPart = row.gateway ?: dev.gw ?: "none"
                        fix(dev.name, "ipconfig ${row.ip} ${row.mask} $gwPart")
                    }
                }
            } else if (dev.type == "Router" || dev.type == "Switch") {
                val fullIf = fullIfName(row.iface)
                if (row.isDhcp) {
                    val existing = ifIpMask(dev, fullIf)
                    val alreadyDhcp = cli.blocks(dev, "interface ").firstOrNull {
                        normIf(it.first.removePrefix("interface ")) == normIf(fullIf)
                    }?.second?.any { it.trim().equals("ip address dhcp", true) } == true
                    if (existing == null && !alreadyDhcp) {
                        fix(dev.name, "interface $fullIf", "ip address dhcp", "no shutdown")
                    }
                } else if (row.mask != null) {
                    val existing = ifIpMask(dev, fullIf)
                    // Guard against typos in NetAcad addressing tables (e.g. Chapter8a R3 S0/0/1 /24 vs R2 /30)
                    if (existing != null && existing.first == row.ip && existing.second != row.mask) {
                        val peer = peerOnPort(dev.name, fullIf)
                        val peerMask = peer?.let { ifIpMask(it.first, it.second)?.second }
                        if (peerMask != null && peerMask == existing.second && peerMask != row.mask) {
                            notes.add("Skipped conflicting table mask on ${dev.name} $fullIf (${row.mask}); kept working mask ${existing.second} matching ${peer.first.name}.")
                            continue
                        }
                    }
                    if ('.' in fullIf) {
                        val parent = fullIf.substringBefore('.')
                        val subId = fullIf.substringAfter('.').toIntOrNull()
                        val parentBlock = cli.blocks(dev, "interface ").firstOrNull {
                            normIf(it.first.removePrefix("interface ")) == normIf(parent)
                        }
                        if (parentBlock == null || "shutdown" in parentBlock.second) {
                            fix(dev.name, "interface $parent", "no shutdown")
                        }
                        // If the parent interface erroneously has this subinterface's IP, remove it
                        if (parentBlock != null && parentBlock.second.any { it.trim().startsWith("ip address ${row.ip} ") }) {
                            fix(dev.name, "interface $parent", "no ip address")
                        }
                        val cmds = mutableListOf("interface $fullIf")
                        if (subId != null && subId in 1..4094) {
                            val natSuffix = if (subId in nativeVlans) " native" else ""
                            cmds.add("encapsulation dot1Q $subId$natSuffix")
                        }
                        cmds.add("ip address ${row.ip} ${row.mask}")
                        cmds.add("no shutdown")
                        if (existing == null || existing.first != row.ip || existing.second != row.mask) {
                            fix(dev.name, *cmds.toTypedArray())
                        }
                    } else if (existing == null || existing.first != row.ip || existing.second != row.mask) {
                        val cmds = mutableListOf("interface $fullIf", "ip address ${row.ip} ${row.mask}", "no shutdown")
                        fix(dev.name, *cmds.toTypedArray())
                    }
                    if (dev.type == "Switch" && fullIf.startsWith("Vlan", true) && row.gateway != null) {
                        val hasGw = dev.config.any { it.trim().startsWith("ip default-gateway ") }
                        if (!hasGw) fix(dev.name, "ip default-gateway ${row.gateway}")
                    }
                }
            }
        }

        // 3) Static NAT from topology notes + instructions (e.g. Chapter9b & Chapter10f)
        applyStaticNat(doc, parsed.plainText, cli, ::findDev, ::isRouterLike, ::fix)

        // 4) DHCP Pools, Exclusions, Relay & DHCP Client from instructions (e.g. Chapter8a)
        applyDhcpDirectives(parsed, cli, ::findDev, ::isRouterLike, ::fix)

        // 5) RIPv2 from instructions (e.g. Chapter3a)
        applyRipV2Directives(parsed.plainText, cli, ::findDev, ::isRouterLike, ::fix)

        // 6) Static & Floating Static Default Routes from instructions (e.g. Chapter2c)
        applyFloatingDefaultRoutes(parsed.plainText, cli, ::findDev, ::fix)

        return ApplyResult(changes, notes)
    }

    private fun applyStaticNat(
        doc: PtDocument,
        plainText: String,
        cli: PtCli,
        findDev: (String) -> PtNetDevice?,
        isRouterLike: (PtNetDevice) -> Boolean,
        fix: (String, Array<out String>) -> Unit
    ) {
        if (!plainText.contains("static nat", ignoreCase = true)) return
        val natPairRe = Regex("""Inside:\s*(\d{1,3}(?:\.\d{1,3}){3})\s*[|,;\s]+Outside:\s*(\d{1,3}(?:\.\d{1,3}){3})""", RegexOption.IGNORE_CASE)
        val pairs = doc.notes.mapNotNull { n ->
            natPairRe.find(n.text)?.let { m ->
                val inside = m.groupValues[1]
                val outside = m.groupValues[2]
                if (isValidIp(inside) && isValidIp(outside)) inside to outside else null
            }
        }.distinct()
        if (pairs.isEmpty()) return

        for ((insideIp, outsideIp) in pairs) {
            val inNum = num(insideIp)
            val routers = cli.net.devices.filter { it.power && isRouterLike(it) }
            val owner = routers.firstOrNull { r ->
                cli.blocks(r, "interface ").any { (_, body) ->
                    val a = body.map { it.trim().split(spaceRe) }
                        .firstOrNull { it.size >= 4 && it[0] == "ip" && it[1] == "address" && isValidIp(it[2]) && isValidMask(it[3]) }
                        ?: return@any false
                    val mask = num(a[3])
                    (inNum and mask) == (num(a[2]) and mask)
                }
            } ?: continue
            val alreadyRule = owner.config.any {
                it.trim().equals("ip nat inside source static $insideIp $outsideIp", ignoreCase = true)
            }
            if (!alreadyRule) {
                fix(owner.name, arrayOf("ip nat inside source static $insideIp $outsideIp"))
            }
            val latest = findDev(owner.name) ?: owner
            for ((hdr, body) in cli.blocks(latest, "interface ")) {
                if ("shutdown" in body) continue
                val a = body.map { it.trim().split(spaceRe) }
                    .firstOrNull { it.size >= 4 && it[0] == "ip" && it[1] == "address" && isValidIp(it[2]) && isValidMask(it[3]) }
                    ?: continue
                val mask = num(a[3])
                val isInsideIf = (inNum and mask) == (num(a[2]) and mask)
                if (isInsideIf && body.none { it.trim().equals("ip nat inside", true) }) {
                    fix(latest.name, arrayOf(hdr, "ip nat inside"))
                } else if (!isInsideIf && body.none { it.trim().equals("ip nat outside", true) }) {
                    fix(latest.name, arrayOf(hdr, "ip nat outside"))
                }
            }
        }
    }

    private fun applyDhcpDirectives(
        parsed: ParsedInstructions,
        cli: PtCli,
        findDev: (String) -> PtNetDevice?,
        isRouterLike: (PtNetDevice) -> Boolean,
        fix: (String, Array<out String>) -> Unit
    ) {
        val text = parsed.plainText
        if (!text.contains("dhcp", ignoreCase = true)) return

        // Find DNS server IP from addressing table or device named DNS
        val dnsIp = parsed.addressRows.firstOrNull {
            it.device.contains("dns", ignoreCase = true) && !it.isDhcp && isValidIp(it.ip)
        }?.ip ?: cli.net.devices.firstOrNull {
            it.type == "Server" && it.name.contains("dns", ignoreCase = true) && !it.ip.isNullOrBlank()
        }?.ip

        // Helper: find primary LAN interface (Ethernet/Gig/Fast with IP, not Serial/Loopback) on a router
        fun lanInterfaceOf(devName: String): Triple<String, String, String>? {
            val dev = findDev(devName) ?: return null
            val blocks = cli.blocks(dev, "interface ")
            val cand = blocks.firstOrNull { (hdr, body) ->
                val ifN = hdr.removePrefix("interface ").trim()
                (ifN.startsWith("GigabitEthernet", true) || ifN.startsWith("FastEthernet", true) || ifN.startsWith("Vlan", true)) &&
                    body.any { it.trim().startsWith("ip address ") && !it.contains("dhcp", true) }
            } ?: return null
            val a = cand.second.map { it.trim().split(spaceRe) }
                .firstOrNull { it.size >= 4 && it[0] == "ip" && it[1] == "address" && isValidIp(it[2]) }
                ?: return null
            return Triple(cand.first.removePrefix("interface ").trim(), a[2], a[3])
        }

        // Parse pool creation directives: "Create a DHCP pool on <srv> for the <lanDev> LAN. ... named <NAME>"
        val poolMatches = Regex(
            """DHCP\s+pool\s+on\s+([A-Za-z0-9_-]+)\s+for\s+(?:the\s+)?([A-Za-z0-9_-]+)\s+LAN[\s\S]{0,160}?named\s+([A-Za-z0-9_-]+)""",
            setOf(RegexOption.IGNORE_CASE)
        ).findAll(text).toList()

        val dhcpServers = mutableSetOf<String>()
        for (m in poolMatches) {
            val srvName = findDev(m.groupValues[1])?.name ?: continue
            val lanDevName = findDev(m.groupValues[2])?.name ?: continue
            val poolName = m.groupValues[3].trim()
            if (placeholderRe.containsMatchIn(poolName)) continue
            val lan = lanInterfaceOf(lanDevName) ?: continue
            val maskNum = num(lan.third)
            val netIp = dotted(num(lan.second) and maskNum)
            dhcpServers.add(srvName)

            val cmds = mutableListOf(
                "ip dhcp pool $poolName",
                "network $netIp ${lan.third}",
                "default-router ${lan.second}"
            )
            if (dnsIp != null) cmds.add("dns-server $dnsIp")
            fix(srvName, cmds.toTypedArray())
        }

        // Exclusions: "Configure <srv> to exclude the first <N> addresses from the <A> and <B> LANs"
        val exclMatch = Regex(
            """([A-Za-z0-9_-]+)\s+to\s+exclude\s+the\s+first\s+(\d+)\s+addresses\s+from\s+(?:the\s+)?([A-Za-z0-9_-]+)(?:\s+and\s+([A-Za-z0-9_-]+))?\s+LAN""",
            RegexOption.IGNORE_CASE
        ).find(text)
        if (exclMatch != null) {
            val srvName = findDev(exclMatch.groupValues[1])?.name
            val count = exclMatch.groupValues[2].toIntOrNull()
            val targetDevs = listOfNotNull(
                exclMatch.groupValues[3].takeIf { it.isNotBlank() },
                exclMatch.groupValues[4].takeIf { it.isNotBlank() }
            ).mapNotNull { findDev(it)?.name }
            if (srvName != null && count != null && count in 1..254) {
                for (ld in targetDevs) {
                    val lan = lanInterfaceOf(ld) ?: continue
                    val base = num(lan.second) and num(lan.third)
                    val first = dotted(base + 1L)
                    val last = dotted(base + count.toLong())
                    val srv = findDev(srvName) ?: continue
                    if (srv.config.none { it.trim().startsWith("ip dhcp excluded-address $first $last") }) {
                        fix(srvName, arrayOf("ip dhcp excluded-address $first $last"))
                    }
                }
            }
        }

        // Relay agents: "Configure <A> and <B> as a DHCP relay agent"
        val relayMatch = Regex(
            """Configure\s+([A-Za-z0-9_-]+)(?:\s+and\s+([A-Za-z0-9_-]+))?\s+as\s+a?\s*DHCP\s+relay\s+agent""",
            RegexOption.IGNORE_CASE
        ).find(text)
        if (relayMatch != null && dhcpServers.isNotEmpty()) {
            val srvName = dhcpServers.first()
            val srvDev = findDev(srvName)
            val relayDevs = listOfNotNull(
                relayMatch.groupValues[1].takeIf { it.isNotBlank() },
                relayMatch.groupValues[2].takeIf { it.isNotBlank() }
            ).mapNotNull { findDev(it) }
            if (srvDev != null) {
                for (rd in relayDevs) {
                    val lan = lanInterfaceOf(rd.name) ?: continue
                    // Pick the server interface IP facing rd (same subnet on a direct link), else first active server IP
                    val directLink = cli.net.links.firstOrNull {
                        (it.a == rd.name && it.b == srvName) || (it.b == rd.name && it.a == srvName)
                    }
                    val srvPort = directLink?.let { if (it.a == srvName) it.aPort else it.bPort }
                    val targetIp = srvPort?.let { port ->
                        cli.blocks(srvDev, "interface ").firstOrNull {
                            normIf(it.first.removePrefix("interface ")) == normIf(port)
                        }?.second?.map { it.trim().split(spaceRe) }
                            ?.firstOrNull { it.size >= 4 && it[0] == "ip" && it[1] == "address" && isValidIp(it[2]) }
                            ?.get(2)
                    } ?: cli.blocks(srvDev, "interface ").firstNotNullOfOrNull { (_, body) ->
                        body.map { it.trim().split(spaceRe) }
                            .firstOrNull { it.size >= 4 && it[0] == "ip" && it[1] == "address" && isValidIp(it[2]) }
                            ?.get(2)
                    }
                    if (targetIp != null) {
                        val existingBlock = cli.blocks(rd, "interface ").firstOrNull {
                            normIf(it.first.removePrefix("interface ")) == normIf(lan.first)
                        }
                        if (existingBlock?.second?.none { it.trim() == "ip helper-address $targetIp" } == true) {
                            fix(rd.name, arrayOf("interface ${lan.first}", "ip helper-address $targetIp"))
                        }
                    }
                }
            }
        }

        // Router interface DHCP client: "Configure the Gigabit Ethernet 0/1 interface on R2 to receive IP addressing from DHCP"
        val rtrDhcpRe = Regex(
            """Configure\s+(?:the\s+)?((?:Gigabit|Fast)?\s*Ethernet\s*\d+(?:/\d+)*)\s+interface\s+on\s+([A-Za-z0-9_-]+)\s+to\s+receive\s+IP[^.\n]*DHCP""",
            RegexOption.IGNORE_CASE
        )
        for (m in rtrDhcpRe.findAll(text)) {
            val ifName = fullIfName(m.groupValues[1])
            val dev = findDev(m.groupValues[2]) ?: continue
            if (!isRouterLike(dev)) continue
            val block = cli.blocks(dev, "interface ").firstOrNull {
                normIf(it.first.removePrefix("interface ")) == normIf(ifName)
            }
            val alreadyDhcp = block?.second?.any { it.trim().equals("ip address dhcp", true) } == true
            val isDown = block?.second?.any { it.trim().equals("shutdown", true) } == true
            if (!alreadyDhcp || isDown) {
                fix(dev.name, arrayOf("interface $ifName", "ip address dhcp", "no shutdown"))
            }
        }

        // Host DHCP: "Set PC1 and PC2 to receive IP addressing information from DHCP"
        val hostDhcpRe = Regex(
            """Set\s+([A-Za-z0-9_-]+)(?:\s+and\s+([A-Za-z0-9_-]+))?\s+to\s+receive\s+IP[^.\n]*DHCP""",
            RegexOption.IGNORE_CASE
        )
        for (m in hostDhcpRe.findAll(text)) {
            for (raw in listOfNotNull(m.groupValues[1], m.groupValues[2].takeIf { it.isNotBlank() })) {
                val h = findDev(raw) ?: continue
                if ((h.type == "Pc" || h.type == "Server") && !h.dhcp) {
                    fix(h.name, arrayOf("ipconfig dhcp"))
                }
            }
        }
    }

    private fun applyRipV2Directives(
        plainText: String,
        cli: PtCli,
        findDev: (String) -> PtNetDevice?,
        isRouterLike: (PtNetDevice) -> Boolean,
        fix: (String, Array<out String>) -> Unit
    ) {
        val wantsRipV2 = Regex("""\bRIP\s*(?:v(?:ersion)?\s*2|v2)\b""", RegexOption.IGNORE_CASE).containsMatchIn(plainText)
        if (!wantsRipV2) return
        // Only auto-create RIPv2 when no dynamic routing protocol is already running
        if (cli.net.devices.any { d -> d.config.any { it.trim().startsWith("router ", true) } }) return

        val routers = cli.net.devices.filter { it.power && isRouterLike(it) }
        if (routers.size < 2) return

        // Step 1: check default route instruction: "default route on R1 ... exit ... through S0/0/1"
        val defRouteRe = Regex(
            """default\s+route\s+on\s+([A-Za-z0-9_-]+)[\s\S]{0,100}?(?:through|via|out)\s+([A-Za-z]+\s*\d+(?:/\d+)*)""",
            RegexOption.IGNORE_CASE
        )
        val defaultExitByRouter = mutableMapOf<String, String>()
        for (m in defRouteRe.findAll(plainText)) {
            val r = findDev(m.groupValues[1]) ?: continue
            val exitIf = fullIfName(m.groupValues[2])
            defaultExitByRouter[r.name] = normIf(exitIf)
            if (r.config.none { it.trim().startsWith("ip route 0.0.0.0 0.0.0.0 ") }) {
                fix(r.name, arrayOf("ip route 0.0.0.0 0.0.0.0 $exitIf"))
            }
        }

        // Determine which routers belong to the RIP domain (mentioned in "Configure RIPv2 on X" / "Repeat ... on Y")
        val mentioned = mutableSetOf<String>()
        Regex("""(?:Configure\s+RIPv2\s+on|Repeat\s+Step\s+\d+\s+on)\s+([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
            .findAll(plainText).forEach { m -> findDev(m.groupValues[1])?.let { mentioned.add(it.name) } }

        val targetRouters = if (mentioned.isNotEmpty()) {
            routers.filter { it.name in mentioned }
        } else {
            // Exclude routers whose name looks like ISP or Cloud when instructions didn't name them
            routers.filter { !it.name.contains("isp", true) && !it.name.contains("internet", true) }
        }
        val noAuto = plainText.contains("disable the summarization", true) ||
            plainText.contains("no auto-summary", true) ||
            plainText.contains("disable auto-summar", true)
        val wantsPassive = plainText.contains("passive", true) || plainText.contains("contains no routers", true)
        val wantsDefOrig = plainText.contains("default-information originate", true) ||
            plainText.contains("advertise the default route", true)

        fun isNeighborRouter(devName: String, portName: String): Boolean {
            val np = normIf(portName)
            for (l in cli.net.links) {
                val other = when {
                    l.a == devName && normIf(l.aPort) == np -> l.b
                    l.b == devName && normIf(l.bPort) == np -> l.a
                    else -> continue
                }
                val otherDev = findDev(other) ?: continue
                if (isRouterLike(otherDev)) return true
            }
            return false
        }

        for (r in targetRouters) {
            val latest = findDev(r.name) ?: r
            val exitNorm = defaultExitByRouter[r.name]
            val cmds = mutableListOf("router rip", "version 2")
            if (noAuto) cmds.add("no auto-summary")
            val classfulNets = mutableSetOf<String>()
            val passiveIfs = mutableListOf<String>()
            for ((hdr, body) in cli.blocks(latest, "interface ")) {
                val ifN = hdr.removePrefix("interface ").trim()
                if ("shutdown" in body) continue
                val a = body.map { it.trim().split(spaceRe) }
                    .firstOrNull { it.size >= 4 && it[0] == "ip" && it[1] == "address" && isValidIp(it[2]) }
                    ?: continue
                if (exitNorm != null && normIf(ifN) == exitNorm) continue
                classfulNets.add(dotted(classful(num(a[2]))))
                if (wantsPassive && !ifN.startsWith("Serial", true) && !ifN.startsWith("Loopback", true) && !isNeighborRouter(latest.name, ifN)) {
                    passiveIfs.add(ifN)
                }
            }
            classfulNets.sorted().forEach { cmds.add("network $it") }
            passiveIfs.forEach { cmds.add("passive-interface $it") }
            if (wantsDefOrig && latest.config.any { it.trim().startsWith("ip route 0.0.0.0 0.0.0.0 ") }) {
                cmds.add("default-information originate")
            }
            if (classfulNets.isNotEmpty()) {
                fix(latest.name, cmds.toTypedArray())
            }
        }
    }

    private fun applyFloatingDefaultRoutes(
        plainText: String,
        cli: PtCli,
        findDev: (String) -> PtNetDevice?,
        fix: (String, Array<out String>) -> Unit
    ) {
        // Primary static default route: "static default route from Edge_Router ... through ISP1"
        val primaryRe = Regex(
            """static\s+default\s+route\s+from\s+([A-Za-z0-9_-]+)[\s\S]{0,140}?through\s+([A-Za-z0-9_-]+)""",
            RegexOption.IGNORE_CASE
        )
        var lastEdgeRouter: PtNetDevice? = null
        val pm = primaryRe.find(plainText)
        if (pm != null) {
            val edge = findDev(pm.groupValues[1])
            val isp1 = findDev(pm.groupValues[2])
            if (edge != null && isp1 != null) {
                lastEdgeRouter = edge
                val link = cli.net.links.firstOrNull {
                    (it.a == edge.name && it.b == isp1.name) || (it.b == edge.name && it.a == isp1.name)
                }
                val exitIf = link?.let { if (it.a == edge.name) it.aPort else it.bPort }
                if (exitIf != null && edge.config.none { it.trim().startsWith("ip route 0.0.0.0 0.0.0.0 $exitIf") }) {
                    fix(edge.name, arrayOf("ip route 0.0.0.0 0.0.0.0 $exitIf"))
                }
            }
        }

        // Floating static default route: "floating static default route ... administrative distance of 5 ... point to ISP2"
        val floatRe = Regex(
            """floating\s+static\s+(?:default\s+)?route[\s\S]{0,140}?administrative\s+distance\s+of\s+(\d+)[\s\S]{0,90}?(?:to|through|via)\s+([A-Za-z0-9_-]+)""",
            RegexOption.IGNORE_CASE
        )
        val fm = floatRe.find(plainText)
        val edge = lastEdgeRouter
        if (fm != null && edge != null) {
            val ad = fm.groupValues[1].toIntOrNull()
            val isp2 = findDev(fm.groupValues[2])
            if (ad != null && ad in 2..255 && isp2 != null) {
                val link = cli.net.links.firstOrNull {
                    (it.a == edge.name && it.b == isp2.name) || (it.b == edge.name && it.a == isp2.name)
                }
                val exitIf = link?.let { if (it.a == edge.name) it.aPort else it.bPort }
                val latest = findDev(edge.name) ?: edge
                if (exitIf != null && latest.config.none { it.trim().startsWith("ip route 0.0.0.0 0.0.0.0 $exitIf $ad") }) {
                    fix(edge.name, arrayOf("ip route 0.0.0.0 0.0.0.0 $exitIf $ad"))
                }
            }
        }
    }
}
