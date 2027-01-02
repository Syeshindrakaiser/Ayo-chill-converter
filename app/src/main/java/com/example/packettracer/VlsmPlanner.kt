package com.example.packettracer

import kotlin.math.ceil
import kotlin.math.log2

/**
 * Deterministic IPv4 VLSM / FLSM subnetting planner for Auto Fix.
 *
 * Reads base address blocks, host-count requirements (prose or HTML tables), equal-subnet
 * FLSM requests, and gateway placement conventions from activity instructions and topology
 * notes, carves exact non-overlapping subnets around any already-assigned networks, and
 * applies them to unaddressed router interfaces, point-to-point links, and end hosts.
 */
object VlsmPlanner {
    data class SubnetRange(
        val network: Long,
        val prefix: Int,
        val label: String = ""
    ) {
        val mask: Long = prefixToMaskLong(prefix)
        val maskStr: String = dotted(mask)
        val wildcardStr: String = dotted((mask xor 0xFFFFFFFFL) and 0xFFFFFFFFL)
        val size: Long = 1L shl (32 - prefix)
        val broadcast: Long = network or (size - 1L)
        val firstUsable: Long = if (prefix <= 30) network + 1L else network
        val lastUsable: Long = if (prefix <= 30) broadcast - 1L else broadcast
        val networkStr: String = dotted(network)
        val broadcastStr: String = dotted(broadcast)
        val cidr: String = "$networkStr/$prefix"

        fun overlaps(other: SubnetRange): Boolean =
            network <= other.broadcast && other.network <= broadcast

        fun contains(ip: Long): Boolean = ip in network..broadcast
    }

    data class HostRequirement(
        val label: String,
        val hostsNeeded: Int,
        val isPointToPoint: Boolean = false,
        val deviceHint: String? = null,
        val peerDeviceHint: String? = null,
        val vlanHint: Int? = null
    )

    data class AllocatedSubnet(
        val requirement: HostRequirement,
        val range: SubnetRange,
        val gatewayOnLastUsable: Boolean = false
    ) {
        val usableHosts: Long = (range.size - 2L).coerceAtLeast(0L)
        val gatewayIp: Long = if (gatewayOnLastUsable) range.lastUsable else range.firstUsable
    }

    data class AllocationResult(
        val allocated: List<AllocatedSubnet>,
        val unallocated: List<HostRequirement>
    )

    data class ParsedPlan(
        val baseBlock: SubnetRange?,
        val requirements: List<HostRequirement>,
        val equalSubnetsCount: Int? = null,
        val gatewayLastUsable: Boolean = false
    )

    data class ApplyResult(
        val changes: List<String>,
        val allocated: List<AllocatedSubnet>,
        val unfixed: List<String>
    )

    private data class RouterPort(val dev: PtNetDevice, val port: String, val peer: PtNetDevice, val peerPort: String)

    private val placeholderRe = Regex("""\[\[[^\]]+\]\]""")
    private val cidrRe = Regex("""\b(\d{1,3}(?:\.\d{1,3}){3})\s*/\s*(\d{1,2})\b""")
    private val ipMaskRe = Regex("""\b(\d{1,3}(?:\.\d{1,3}){3})\s+(255(?:\.\d{1,3}){3})\b""")
    private val tableRe = Regex("""<table\b[^>]*>([\s\S]*?)</table>""", RegexOption.IGNORE_CASE)
    private val trRe = Regex("""<tr\b[^>]*>([\s\S]*?)</tr>""", RegexOption.IGNORE_CASE)
    private val cellRe = Regex("""<t[hd]\b[^>]*>([\s\S]*?)</t[hd]>""", RegexOption.IGNORE_CASE)
    private val tagRe = Regex("""<[^>]+>""")
    private val spaceRe = Regex("""\s+""")

    fun ipToLong(ip: String): Long =
        ip.trim().split('.').fold(0L) { acc, part -> (acc shl 8) or (part.toLongOrNull() ?: 0L) }

    fun dotted(n: Long): String =
        listOf(24, 16, 8, 0).joinToString(".") { ((n shr it) and 0xFFL).toString() }

    fun prefixToMaskLong(prefix: Int): Long =
        if (prefix <= 0) 0L else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL

    fun maskToPrefix(mask: String): Int? {
        if (!isValidMask(mask)) return null
        val n = ipToLong(mask)
        var bits = 0
        var shifted = n
        while (shifted != 0L) {
            bits += (shifted and 1L).toInt()
            shifted = shifted ushr 1
        }
        return bits
    }

    fun isValidIp(s: String): Boolean {
        val parts = s.trim().split('.')
        return parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }
    }

    fun isValidMask(s: String): Boolean {
        if (!isValidIp(s)) return false
        val n = ipToLong(s)
        val inv = (n xor 0xFFFFFFFFL) and 0xFFFFFFFFL
        return n != 0L && (inv and (inv + 1L)) == 0L
    }

    fun requiredPrefixForHosts(hosts: Int): Int {
        val neededTotal = (hosts.coerceAtLeast(1) + 2).toLong()
        val hostBits = ceil(log2(neededTotal.toDouble())).toInt().coerceAtLeast(2)
        return (32 - hostBits).coerceIn(8, 30)
    }

    fun requiredPrefixForEqualSubnets(basePrefix: Int, count: Int): Int? {
        if (count < 2) return basePrefix.takeIf { it in 8..30 }
        val extraBits = ceil(log2(count.toDouble())).toInt()
        val newPrefix = basePrefix + extraBits
        return newPrefix.takeIf { it in basePrefix..30 }
    }

    /**
     * Carves non-overlapping VLSM subnets from [base] (largest requirement first), avoiding
     * every range in [reserved]. Returns both succeeded allocations and any requirements
     * that did not fit.
     */
    fun allocate(
        base: SubnetRange,
        requirements: List<HostRequirement>,
        reserved: List<SubnetRange> = emptyList(),
        gatewayLastUsable: Boolean = false
    ): AllocationResult {
        if (requirements.isEmpty()) return AllocationResult(emptyList(), emptyList())
        val occupied = reserved.filter { it.overlaps(base) }.toMutableList()
        val allocated = mutableListOf<AllocatedSubnet>()
        val unallocated = mutableListOf<HostRequirement>()

        // Classic VLSM ordering: largest host requirement first, point-to-point /30 links last.
        val sorted = requirements.sortedWith(
            compareByDescending<HostRequirement> { it.hostsNeeded }
                .thenBy { if (it.isPointToPoint) 1 else 0 }
                .thenBy { it.label }
        )

        for (req in sorted) {
            val prefix = requiredPrefixForHosts(req.hostsNeeded)
            if (prefix < base.prefix) {
                unallocated.add(req)
                continue
            }
            val blockSize = 1L shl (32 - prefix)
            var candidate = base.network
            var placed: SubnetRange? = null
            while (candidate + blockSize - 1L <= base.broadcast) {
                val test = SubnetRange(candidate, prefix, req.label)
                val blocker = occupied.firstOrNull { it.overlaps(test) }
                if (blocker == null) {
                    placed = test
                    break
                }
                // Jump past the blocking subnet and align up to the next blockSize boundary
                val afterBlocker = blocker.broadcast + 1L
                val rem = (afterBlocker - base.network) % blockSize
                candidate = if (rem == 0L) afterBlocker else afterBlocker + (blockSize - rem)
            }
            if (placed != null) {
                occupied.add(placed)
                allocated.add(AllocatedSubnet(req, placed, gatewayLastUsable))
            } else {
                unallocated.add(req)
            }
        }
        return AllocationResult(allocated, unallocated)
    }

    /** Equal-sized FLSM allocation for instructions asking to split a block into N equal subnets. */
    fun allocateEqualSubnets(
        base: SubnetRange,
        count: Int,
        reserved: List<SubnetRange> = emptyList(),
        gatewayLastUsable: Boolean = false
    ): AllocationResult {
        val prefix = requiredPrefixForEqualSubnets(base.prefix, count)
            ?: return AllocationResult(
                emptyList(),
                listOf(HostRequirement("Split ${base.cidr} into $count equal subnets", 2))
            )
        val hostsPerSubnet = ((1L shl (32 - prefix)) - 2L).coerceAtLeast(2L).toInt()
        val reqs = (1..count).map { idx -> HostRequirement("Subnet $idx", hostsPerSubnet) }
        return allocate(base, reqs, reserved, gatewayLastUsable)
    }

    /** Returns pairs of distinct routed/L3-switch interfaces whose subnets illegally overlap. */
    fun findOverlaps(net: PtNet): List<Pair<SubnetRange, SubnetRange>> {
        val ranges = mutableListOf<SubnetRange>()
        for (d in net.devices) {
            if (!d.power) continue
            val isL3 = d.type == "Router" || (d.type == "Switch" && d.config.any { it.trim().equals("ip routing", true) })
            if (!isL3) continue
            var curIf = ""
            var isDown = false
            var ip: String? = null
            var mask: String? = null
            fun flush() {
                val curIp = ip
                val curMask = mask
                if (curIf.isNotEmpty() && !isDown && curIp != null && curMask != null && isValidIp(curIp) && isValidMask(curMask)) {
                    val pref = maskToPrefix(curMask) ?: return
                    val n = ipToLong(curIp) and prefixToMaskLong(pref)
                    ranges.add(SubnetRange(n, pref, "${d.name} $curIf ($curIp/$pref)"))
                }
            }
            for (raw in d.config) {
                val t = raw.trim()
                if (!raw.startsWith(' ') && !raw.startsWith('\t')) {
                    flush()
                    curIf = if (t.startsWith("interface ", true)) t.substringAfter(" ").trim() else ""
                    isDown = false
                    ip = null
                    mask = null
                } else if (curIf.isNotEmpty()) {
                    if (t.equals("shutdown", true)) isDown = true
                    else if (t.startsWith("ip address ", true)) {
                        val parts = t.split(spaceRe)
                        if (parts.size >= 4 && isValidIp(parts[2]) && isValidMask(parts[3])) {
                            ip = parts[2]
                            mask = parts[3]
                        }
                    }
                }
            }
            flush()
        }

        // Only report overlaps between DIFFERENT subnets (interfaces on the exact same CIDR share a LAN/WAN link legitimately).
        val distinct = ranges.distinctBy { it.network to it.prefix }
        val overlaps = mutableListOf<Pair<SubnetRange, SubnetRange>>()
        for (i in distinct.indices) {
            for (j in i + 1 until distinct.size) {
                if (distinct[i].overlaps(distinct[j])) {
                    overlaps.add(distinct[i] to distinct[j])
                }
            }
        }
        return overlaps
    }

    private fun decodeHtml(raw: String): String = raw
        .replace(Regex("""<style\b[^>]*>[\s\S]*?</style>""", RegexOption.IGNORE_CASE), " ")
        .replace(Regex("""<script\b[^>]*>[\s\S]*?</script>""", RegexOption.IGNORE_CASE), " ")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&ndash;", "-")
        .replace("&mdash;", "-")

    private fun cleanText(html: String): String =
        decodeHtml(html.replace(Regex("""</?(?:p|div|br|li|tr|h[1-6])\b[^>]*>""", RegexOption.IGNORE_CASE), "\n").replace(tagRe, " "))
            .lines().joinToString("\n") { it.replace(spaceRe, " ").trim() }

    private fun isPrivateIp(ip: Long): Boolean {
        val a = (ip shr 24) and 0xFFL
        val b = (ip shr 16) and 0xFFL
        return a == 10L || (a == 172L && b in 16L..31L) || (a == 192L && b == 168L)
    }

    /** Extracts a VLSM/FLSM plan from HTML instructions and topology notes (skipping `[[...]]` placeholders). */
    fun parsePlan(doc: PtDocument): ParsedPlan {
        if (doc.instructionPages.isEmpty() && doc.notes.isEmpty()) {
            return ParsedPlan(null, emptyList())
        }
        val html = doc.instructionPages.joinToString("\n")
        val plain = buildString {
            append(cleanText(html))
            if (doc.notes.isNotEmpty()) {
                append('\n')
                doc.notes.forEach { appendLine(it.text) }
            }
        }
        val relevantLines = plain.lines().filter { !placeholderRe.containsMatchIn(it) }
        val cleanPlain = relevantLines.joinToString("\n")
        val mentionsSubnetting = Regex("""\b(vlsm|subnet(?:ting|s|ted)?|address\s+space|equal(?:-sized)?\s+subnets?)\b""", RegexOption.IGNORE_CASE)
            .containsMatchIn(cleanPlain)
        if (!mentionsSubnetting) return ParsedPlan(null, emptyList())

        val devNames = doc.devices.map { it.name }.sortedByDescending { it.length }
        fun findDeviceInText(text: String): String? =
            devNames.firstOrNull { Regex("""\b${Regex.escape(it)}\b""", RegexOption.IGNORE_CASE).containsMatchIn(text) }

        fun findAllDevicesInText(text: String): List<String> =
            devNames.filter { Regex("""\b${Regex.escape(it)}\b""", RegexOption.IGNORE_CASE).containsMatchIn(text) }
                .distinct()

        // 1) Pick base address block from lines mentioning subnet/VLSM/address space/assigned, preferring private largest block
        data class CandidateBase(val range: SubnetRange, val score: Int)
        val candidates = mutableListOf<CandidateBase>()
        for (line in relevantLines) {
            val low = line.lowercase()
            val bonus = (if (low.contains("vlsm") || low.contains("address space") || low.contains("base network") || low.contains("divide") || low.contains("split")) 10 else 0) +
                (if (low.contains("subnet") || low.contains("assigned") || low.contains("block")) 5 else 0)
            for (m in cidrRe.findAll(line)) {
                val ip = m.groupValues[1]
                val pref = m.groupValues[2].toIntOrNull() ?: continue
                if (!isValidIp(ip) || pref !in 8..29) continue
                val n = ipToLong(ip) and prefixToMaskLong(pref)
                val priv = if (isPrivateIp(n)) 8 else 0
                candidates.add(CandidateBase(SubnetRange(n, pref), bonus + priv + (32 - pref)))
            }
            for (m in ipMaskRe.findAll(line)) {
                val ip = m.groupValues[1]
                val mask = m.groupValues[2]
                val pref = maskToPrefix(mask) ?: continue
                if (!isValidIp(ip) || pref !in 8..29) continue
                val n = ipToLong(ip) and prefixToMaskLong(pref)
                val priv = if (isPrivateIp(n)) 8 else 0
                candidates.add(CandidateBase(SubnetRange(n, pref), bonus + priv + (32 - pref)))
            }
        }
        val baseBlock = candidates.maxByOrNull { it.score }?.range

        // 2) Equal-sized FLSM check: e.g. "divide 192.168.10.0/24 into 4 equal subnets" or "create 4 equal-sized subnets"
        val equalCount = Regex(
            """(?:divide|split|create|need[s]?|into)\s+(?:[^.\n]{0,40}?\s+)?(\d+)\s+equal(?:-sized)?\s+subnets?""",
            RegexOption.IGNORE_CASE
        ).find(cleanPlain)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it in 2..64 }

        // 3) Gateway convention check
        val gwLast = Regex("""(?:last|highest)\s+(?:usable|host|valid)\s+(?:ip|address)[^.\n]{0,40}?(?:gateway|router)""", RegexOption.IGNORE_CASE)
            .containsMatchIn(cleanPlain) ||
            Regex("""(?:gateway|router)[^.\n]{0,40}?(?:last|highest)\s+(?:usable|host|valid)\s+(?:ip|address)""", RegexOption.IGNORE_CASE)
                .containsMatchIn(cleanPlain)

        // 4) Extract host-count requirements from HTML tables first
        val requirements = mutableListOf<HostRequirement>()
        val seenKeys = mutableSetOf<String>()
        fun addReq(req: HostRequirement) {
            val key = req.label.lowercase().replace(spaceRe, " ").trim()
            if (req.hostsNeeded in 1..16777214 && seenKeys.add(key)) {
                requirements.add(req)
            }
        }

        val rowspanRe = Regex("""rowspan\s*=\s*["']?(\d+)""", RegexOption.IGNORE_CASE)
        for (tableMatch in tableRe.findAll(html)) {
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
                        val text = decodeHtml(m.groupValues[1].replace(tagRe, " ")).replace(spaceRe, " ").trim()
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
            val labelIdx = hdr.indexOfFirst {
                val l = it.lowercase()
                l.contains("subnet") || l.contains("lan") || l.contains("segment") ||
                    l.contains("network") || l.contains("description") || l.contains("name") || l.contains("vlan")
            }
            val hostIdx = hdr.indexOfFirst {
                val l = it.lowercase()
                l.contains("host") || l.contains("needed") || l.contains("required") || l.contains("size")
            }
            if (labelIdx >= 0 && hostIdx >= 0 && labelIdx != hostIdx) {
                for (row in rows.drop(1)) {
                    if (row.any { placeholderRe.containsMatchIn(it) }) continue
                    val label = row.getOrNull(labelIdx)?.trim().orEmpty()
                    val countText = row.getOrNull(hostIdx)?.trim().orEmpty()
                    val count = Regex("""\d+""").find(countText)?.value?.toIntOrNull() ?: continue
                    if (label.isEmpty()) continue
                    val devs = findAllDevicesInText(label)
                    val vlan = Regex("""VLAN\s*(\d+)""", RegexOption.IGNORE_CASE).find(label)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    val isP2p = count == 2 || label.contains("wan", true) || label.contains("link", true) || label.contains("point-to-point", true)
                    addReq(
                        HostRequirement(
                            label = label,
                            hostsNeeded = count,
                            isPointToPoint = isP2p,
                            deviceHint = devs.getOrNull(0),
                            peerDeviceHint = devs.getOrNull(1),
                            vlanHint = vlan
                        )
                    )
                }
            }
        }

        // 5) Extract host-count requirements from prose lines (e.g., "R1 LAN requires 50 hosts", "Branch-A: 25 hosts")
        val prosePatterns = listOf(
            Regex("""([A-Za-z0-9_/\-\s]{2,40}?)\s+(?:requires?|needs?|must\s+support|should\s+accommodate|with|has)\s+(?:at\s+least\s+)?(\d+)\s+(?:usable\s+)?host(?:\s+address(?:es)?|s)?\b""", RegexOption.IGNORE_CASE),
            Regex("""([A-Za-z0-9_/\-\s]{2,36}?)\s*[:\-–]\s*(\d+)\s+(?:usable\s+)?host(?:\s+address(?:es)?|s)?\b""", RegexOption.IGNORE_CASE)
        )
        for (line in relevantLines) {
            if (line.length > 220) continue
            for (pat in prosePatterns) {
                for (m in pat.findAll(line)) {
                    val rawLabel = m.groupValues[1].trim()
                        .removePrefix("The ").removePrefix("the ")
                        .removePrefix("Create ").removePrefix("create ")
                        .removePrefix("Subnet ").removePrefix("subnet ")
                        .trim()
                    val count = m.groupValues[2].toIntOrNull() ?: continue
                    if (rawLabel.length < 2 || rawLabel.equals("it", true) || rawLabel.equals("each", true)) continue
                    val devs = findAllDevicesInText(rawLabel)
                    val vlan = Regex("""VLAN\s*(\d+)""", RegexOption.IGNORE_CASE).find(rawLabel)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    val isP2p = count == 2 || rawLabel.contains("wan", true) || rawLabel.contains("link", true) || rawLabel.contains("serial", true) || rawLabel.contains("point-to-point", true)
                    // Avoid duplicate requirement when table already captured the same device/VLAN + host count
                    val dupAlready = requirements.any { existing ->
                        existing.hostsNeeded == count && (
                            (vlan != null && existing.vlanHint == vlan) ||
                                (devs.size == 1 && existing.deviceHint == devs[0] && existing.peerDeviceHint == null && !isP2p && !existing.isPointToPoint) ||
                                (devs.size >= 2 && setOf(existing.deviceHint, existing.peerDeviceHint) == setOf(devs[0], devs[1]))
                            )
                    }
                    if (!dupAlready) {
                        addReq(
                            HostRequirement(
                                label = rawLabel,
                                hostsNeeded = count,
                                isPointToPoint = isP2p,
                                deviceHint = devs.getOrNull(0) ?: findDeviceInText(line),
                                peerDeviceHint = devs.getOrNull(1),
                                vlanHint = vlan
                            )
                        )
                    }
                }
            }
        }

        return ParsedPlan(baseBlock, requirements, equalCount, gwLast)
    }

    /**
     * Parses and applies a VLSM / FLSM subnet plan from [doc] to unaddressed interfaces and
     * end hosts in [cli]. Never overwrites already-configured working subnets.
     */
    fun apply(doc: PtDocument, cli: PtCli): ApplyResult {
        val parsed = parsePlan(doc)
        val base = parsed.baseBlock ?: return ApplyResult(emptyList(), emptyList(), emptyList())
        if (parsed.requirements.isEmpty() && parsed.equalSubnetsCount == null) {
            return ApplyResult(emptyList(), emptyList(), emptyList())
        }

        // Collect all currently addressed subnets so VLSM never collides with existing working networks
        val reserved = mutableListOf<SubnetRange>()
        for (d in cli.net.devices) {
            if (!d.power) continue
            for ((_, body) in cli.blocks(d, "interface ")) {
                val parts = body.map { it.trim().split(spaceRe) }
                    .firstOrNull { it.size >= 4 && it[0] == "ip" && it[1] == "address" && isValidIp(it[2]) && isValidMask(it[3]) }
                    ?: continue
                val pref = maskToPrefix(parts[3]) ?: continue
                reserved.add(SubnetRange(ipToLong(parts[2]) and prefixToMaskLong(pref), pref, "${d.name}"))
            }
        }

        // Identify unaddressed L3 segments (router-to-router links & router LAN links)
        val l3Devs = cli.net.devices.filter {
            it.power && (it.type == "Router" || (it.type == "Switch" && it.config.any { c -> c.trim().equals("ip routing", true) }))
        }
        val byName = cli.net.devices.associateBy { it.name }
        fun normIf(raw: String): String {
            val s = raw.trim().lowercase().replace(" ", "")
            return when {
                s.startsWith("gigabitethernet") -> "gi" + s.removePrefix("gigabitethernet")
                s.startsWith("fastethernet") -> "fa" + s.removePrefix("fastethernet")
                s.startsWith("tengigabitethernet") -> "te" + s.removePrefix("tengigabitethernet")
                s.startsWith("ethernet") -> "eth" + s.removePrefix("ethernet")
                s.startsWith("serial") -> "se" + s.removePrefix("serial")
                s.startsWith("vlan") -> "vl" + s.removePrefix("vlan")
                else -> s
            }
        }
        fun isPortAddressed(dev: PtNetDevice, port: String): Boolean {
            val np = normIf(port)
            val block = cli.blocks(dev, "interface ").firstOrNull { normIf(it.first.removePrefix("interface ")) == np }
            return block?.second?.any { it.trim().startsWith("ip address ", true) && !it.contains("dhcp", true) } == true
        }
        fun isL3(d: PtNetDevice) = l3Devs.any { it.name == d.name }

        val unaddressedP2pLinks = mutableListOf<Pair<RouterPort, RouterPort>>()
        val seenP2p = mutableSetOf<Set<String>>()
        val unaddressedLanPorts = mutableListOf<RouterPort>()

        for (l in cli.net.links) {
            val da = byName[l.a] ?: continue
            val db = byName[l.b] ?: continue
            if (!da.power || !db.power) continue
            if (isL3(da) && isL3(db)) {
                val key = setOf("${da.name}:${normIf(l.aPort)}", "${db.name}:${normIf(l.bPort)}")
                if (seenP2p.add(key) && !isPortAddressed(da, l.aPort) && !isPortAddressed(db, l.bPort)) {
                    unaddressedP2pLinks.add(RouterPort(da, l.aPort, db, l.bPort) to RouterPort(db, l.bPort, da, l.aPort))
                }
            } else if (isL3(da) && !isL3(db) && !db.isPassiveWiring && !isPortAddressed(da, l.aPort)) {
                unaddressedLanPorts.add(RouterPort(da, l.aPort, db, l.bPort))
            } else if (isL3(db) && !isL3(da) && !da.isPassiveWiring && !isPortAddressed(db, l.bPort)) {
                unaddressedLanPorts.add(RouterPort(db, l.bPort, da, l.aPort))
            }
        }

        // Only run VLSM allocation if there are unaddressed links/LANs needing addresses
        if (unaddressedP2pLinks.isEmpty() && unaddressedLanPorts.isEmpty()) {
            return ApplyResult(emptyList(), emptyList(), emptyList())
        }

        val allocRes = if (parsed.requirements.isNotEmpty()) {
            allocate(base, parsed.requirements, reserved, parsed.gatewayLastUsable)
        } else {
            allocateEqualSubnets(base, parsed.equalSubnetsCount!!, reserved, parsed.gatewayLastUsable)
        }

        val changes = mutableListOf<String>()
        val unfixed = mutableListOf<String>()
        fun fix(dev: String, vararg commands: String) {
            val before = cli.net
            cli.fix(dev, commands.toList())
            if (cli.net != before) changes.add("[VLSM] $dev: ${commands.joinToString(" > ")}")
        }

        for (miss in allocRes.unallocated) {
            unfixed.add(
                "VLSM ${miss.label} (${miss.hostsNeeded} hosts)\n" +
                    "Auto Fix cannot do this fix yet: Base block ${base.cidr} does not have enough contiguous unreserved space for ${miss.hostsNeeded} hosts."
            )
        }

        val remainingP2p = unaddressedP2pLinks.toMutableList()
        val remainingLans = unaddressedLanPorts.toMutableList()

        // Helper: find hosts reachable from a LAN router port (through switches/APs)
        fun hostsBehind(rp: RouterPort): List<PtNetDevice> {
            val visited = hashSetOf(rp.dev.name, rp.peer.name)
            val q = ArrayDeque<PtNetDevice>()
            val hosts = mutableListOf<PtNetDevice>()
            if (rp.peer.type == "Pc" || rp.peer.type == "Server") {
                if (!rp.peer.isPassiveWiring) hosts.add(rp.peer)
            } else if (rp.peer.type == "Switch" || rp.peer.isAccessPoint || rp.peer.passThroughL2) {
                q.add(rp.peer)
            }
            while (q.isNotEmpty()) {
                val cur = q.removeFirst()
                for (l in cli.net.links) {
                    val nbName = when {
                        l.a == cur.name -> l.b
                        l.b == cur.name -> l.a
                        else -> continue
                    }
                    if (!visited.add(nbName)) continue
                    val nb = byName[nbName] ?: continue
                    if (!nb.power || nb.isPassiveWiring) continue
                    if (nb.type == "Pc" || nb.type == "Server") hosts.add(nb)
                    else if (nb.type == "Switch" || nb.isAccessPoint || nb.passThroughL2) q.add(nb)
                }
            }
            return hosts
        }

        // First assign explicit point-to-point matches, then explicit LAN device matches, then remaining by size
        val pendingAllocs = allocRes.allocated.toMutableList()
        val assignedAllocs = mutableListOf<AllocatedSubnet>()

        // Pass 1: P2P links with matching router pair
        for (alloc in pendingAllocs.toList()) {
            if (!alloc.requirement.isPointToPoint) continue
            val d1 = alloc.requirement.deviceHint
            val d2 = alloc.requirement.peerDeviceHint
            val match = if (d1 != null && d2 != null) {
                remainingP2p.firstOrNull { (a, b) ->
                    (a.dev.name.equals(d1, true) && b.dev.name.equals(d2, true)) ||
                        (a.dev.name.equals(d2, true) && b.dev.name.equals(d1, true))
                }
            } else null
            if (match != null) {
                val ipA = dotted(alloc.range.firstUsable)
                val ipB = dotted(alloc.range.lastUsable)
                val m = alloc.range.maskStr
                fix(match.first.dev.name, "interface ${match.first.port}", "ip address $ipA $m", "no shutdown")
                fix(match.second.dev.name, "interface ${match.second.port}", "ip address $ipB $m", "no shutdown")
                remainingP2p.remove(match)
                pendingAllocs.remove(alloc)
                assignedAllocs.add(alloc)
            }
        }

        // Pass 2: LAN ports matching deviceHint
        for (alloc in pendingAllocs.toList()) {
            if (alloc.requirement.isPointToPoint) continue
            val hint = alloc.requirement.deviceHint ?: continue
            val match = remainingLans.firstOrNull {
                it.dev.name.equals(hint, true) || it.peer.name.equals(hint, true)
            }
            if (match != null) {
                applyLan(match.dev.name, match.port, hostsBehind(match), alloc, ::fix)
                remainingLans.remove(match)
                pendingAllocs.remove(alloc)
                assignedAllocs.add(alloc)
            }
        }

        // Pass 3: Remaining P2P allocations onto remaining unaddressed P2P links
        for (alloc in pendingAllocs.toList()) {
            if (!alloc.requirement.isPointToPoint || remainingP2p.isEmpty()) continue
            val match = remainingP2p.removeAt(0)
            val ipA = dotted(alloc.range.firstUsable)
            val ipB = dotted(alloc.range.lastUsable)
            val m = alloc.range.maskStr
            fix(match.first.dev.name, "interface ${match.first.port}", "ip address $ipA $m", "no shutdown")
            fix(match.second.dev.name, "interface ${match.second.port}", "ip address $ipB $m", "no shutdown")
            pendingAllocs.remove(alloc)
            assignedAllocs.add(alloc)
        }

        // Pass 4: Remaining LAN allocations sorted largest-first onto remaining LANs sorted by connected host count
        val lansBySize = remainingLans.sortedByDescending { hostsBehind(it).size }.toMutableList()
        val lanAllocsBySize = pendingAllocs.filter { !it.requirement.isPointToPoint }
            .sortedByDescending { it.requirement.hostsNeeded }
        for (alloc in lanAllocsBySize) {
            if (lansBySize.isEmpty()) break
            val match = lansBySize.removeAt(0)
            applyLan(match.dev.name, match.port, hostsBehind(match), alloc, ::fix)
            pendingAllocs.remove(alloc)
            assignedAllocs.add(alloc)
        }

        return ApplyResult(changes, assignedAllocs, unfixed)
    }

    private fun applyLan(
        devName: String,
        portName: String,
        hosts: List<PtNetDevice>,
        alloc: AllocatedSubnet,
        fix: (String, Array<out String>) -> Unit
    ) {
        val gwIp = dotted(alloc.gatewayIp)
        val mask = alloc.range.maskStr
        fix(devName, arrayOf("interface $portName", "ip address $gwIp $mask", "no shutdown"))

        var nextHost = if (alloc.gatewayOnLastUsable) alloc.range.firstUsable else alloc.range.firstUsable + 1L
        val upperLimit = if (alloc.gatewayOnLastUsable) alloc.range.lastUsable - 1L else alloc.range.lastUsable
        for (h in hosts) {
            if (!h.ip.isNullOrBlank() && !h.ip.startsWith("169.254.")) continue
            if (h.dhcp) continue
            if (nextHost > upperLimit) break
            val ip = dotted(nextHost++)
            fix(h.name, arrayOf("ipconfig $ip $mask $gwIp"))
        }
    }
}
