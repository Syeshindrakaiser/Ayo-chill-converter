package com.example.packettracer

/** Fix, reload, re-check, repeat. Only repairs that follow from the network itself; no guessing. */
object AutoFix {
    private data class Addr(val dev: String, val header: String, val ip: String, val mask: String)
    data class Result(val net: PtNet, val changes: List<String>, val unfixed: List<String> = emptyList())

    private fun num(ip: String) = ip.split('.').fold(0L) { a, p -> a * 256 + (p.toLongOrNull() ?: 0) }
    private fun dotted(n: Long) = listOf(24, 16, 8, 0).joinToString(".") { ((n shr it) and 255).toString() }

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
            else -> s
        }
    }

    fun apply(cli: PtCli, bestEffort: Boolean): Result {
        val changes = mutableListOf<String>()
        fun fix(dev: String, vararg commands: String) {
            val before = cli.net
            cli.fix(dev, commands.toList())
            if (cli.net != before) changes.add("$dev: ${commands.joinToString(" > ")}")
        }
        for (pass in 1..8) {
            val start = cli.net
            for (d in start.devices) if (!d.power) fix(d.name, "power on")
            // A default route known to one router is shared with its routing neighbors
            fun hasDefault(dev: PtNetDevice) = dev.config.any { it.startsWith("ip route 0.0.0.0 0.0.0.0 ") }
            for (d in cli.net.devices.filter { hasDefault(it) }) {
                for (p in listOf("ospf", "eigrp", "rip")) {
                    val (header, body) = cli.blocks(d, "router $p").firstOrNull() ?: continue
                    val line = if (p == "eigrp") "redistribute static" else "default-information originate"
                    if (body.any { it.startsWith(line) }) continue
                    if (cli.net.devices.any { !hasDefault(it) && cli.blocks(it, "router $p").isNotEmpty() }) fix(d.name, header, line)
                }
            }
            // Cabled ports and addressed interfaces must be up
            for (d in cli.net.devices.filter { it.type == "Router" || it.type == "Switch" }) {
                val ports = start.links.flatMap { listOf(it.a to it.aPort, it.b to it.bPort) }
                    .filter { it.first == d.name }.map { normIf(it.second) }.toSet()
                for ((header, body) in cli.blocks(d, "interface ")) {
                    val n = header.removePrefix("interface ")
                    if ("shutdown" in body && (normIf(n) in ports || body.any { it.trim().startsWith("ip address ") })) fix(d.name, header, "no shutdown")
                }
            }
            for (issue in PingEngine.diagnose(cli.net, bestEffort)) {
                val d = cli.net.devices.firstOrNull { it.name == issue.device } ?: continue
                when (issue.code) {
                    "SUBNET_MISMATCH" -> {
                        // Re-address only the end that is clearly wrong; if both look plausible, leave it
                        val m = Regex("^(.+?) (\\S+) and (.+?) (\\S+) are in different").find(issue.what)?.groupValues ?: continue
                        val all = cli.net.devices.flatMap { dev ->
                            cli.blocks(dev, "interface ").mapNotNull { (header, body) ->
                                val a = body.firstOrNull { it.startsWith("ip address ") }?.split(Regex("\\s+"))
                                if (a != null && a.size >= 4 && a[2].first().isDigit()) Addr(dev.name, header, a[2], a[3]) else null
                            }
                        }
                        fun end(name: String, port: String) =
                            all.firstOrNull { it.dev == name && normIf(it.header.removePrefix("interface ")) == normIf(port) }
                        val x = end(m[1], m[2]) ?: continue
                        val y = end(m[3], m[4]) ?: continue
                        fun overlaps(a: Addr) =
                            all.any { it != x && it != y && (num(it.ip) and num(a.mask)) == (num(a.ip) and num(a.mask)) }
                        fun advertised(a: Addr) = cli.net.devices.filter { it.name == a.dev }.any { dev ->
                            cli.blocks(dev, "router ").any { (_, body) ->
                                body.any { entry ->
                                    val t = entry.split(Regex("\\s+"))
                                    t.size >= 3 && t[0] == "network" && '.' in t[2] &&
                                        (num(t[2]) xor 0xFFFFFFFFL).let { keep -> (num(a.ip) and keep) == (num(t[1]) and keep) }
                                }
                            }
                        }
                        val bad = when {
                            overlaps(x) != overlaps(y) -> if (overlaps(x)) x else y
                            advertised(x) != advertised(y) -> if (advertised(x)) y else x
                            else -> {
                                fun score(a: Addr) = all.count { it != x && it != y && num(it.ip) / 256 == num(a.ip) / 256 }
                                // Either end repairs the link, so never give up. Routing statements anywhere decide first.
                                fun covered(a: Addr) = cli.net.devices.sumOf { dev ->
                                    cli.blocks(dev, "router ").sumOf { (_, body) ->
                                        body.count { entry ->
                                            val t = entry.trim().split(Regex("\\s+"))
                                            t.size >= 3 && t[0] == "network" && '.' in t[2] &&
                                                num(t[1]) == (num(a.ip) and (num(t[2]) xor 0xFFFFFFFFL))
                                        }
                                    }
                                }
                                when {
                                    covered(x) != covered(y) -> if (covered(x) < covered(y)) x else y
                                    score(x) < score(y) -> x
                                    else -> y
                                }
                            }
                        }
                        val good = if (bad == x) y else x
                        val free = findFreeIpInSubnet(good.ip, good.mask, collectUsedIps(cli.net)) ?: continue
                        val count = changes.size
                        fix(bad.dev, bad.header, "ip address $free ${good.mask}")
                        if (changes.size > count) changes[count] = changes[count] + " (please check this address)"
                        continue
                    }
                    "DUPLICATE_IP" -> {
                        val dup = issue.what.substringBefore(' ').trim()
                        val used = collectUsedIps(cli.net)
                        val sameDeviceConflict = issue.what.contains("is also on ${d.name} (")
                        val ifaceMatches = cli.blocks(d, "interface ").mapNotNull { (header, body) ->
                            val a = body.map { it.trim().split(Regex("\\s+")) }
                                .firstOrNull { it.size >= 4 && it[0] == "ip" && it[1] == "address" && it[2] == dup }
                            if (a != null) header to a[3] else null
                        }
                        if (ifaceMatches.isNotEmpty()) {
                            // If two interfaces on the same device collide, update the second one so the primary gateway IP stays intact.
                            val (header, maskStr) = if (sameDeviceConflict && ifaceMatches.size > 1) ifaceMatches.last() else ifaceMatches.first()
                            val free = findFreeIpInSubnet(dup, maskStr, used)
                            if (free != null) {
                                fix(d.name, header, "ip address $free $maskStr")
                            }
                        } else if ((d.type == "Pc" || d.type == "Server") && d.ip == dup && !d.mask.isNullOrBlank()) {
                            val free = findFreeIpInSubnet(dup, d.mask, used)
                            if (free != null) {
                                val cmd = listOfNotNull("ipconfig", free, d.mask, d.gw).joinToString(" ")
                                fix(d.name, cmd)
                            }
                        }
                        continue
                    }
                    "OSPF_DUPLICATE_RID" -> {
                        val routerBlock = cli.blocks(d, "router ospf").firstOrNull()
                        if (routerBlock != null) {
                            val used = collectUsedIps(cli.net).toMutableSet()
                            cli.net.devices.forEach { dev ->
                                cli.blocks(dev, "router ospf").forEach { (_, body) ->
                                    body.firstOrNull { it.startsWith("router-id ") }
                                        ?.substringAfter("router-id ")?.trim()?.let { used.add(it) }
                                }
                            }
                            val candidate = (1..254).map { "10.255.255.$it" }.firstOrNull { it !in used }
                            if (candidate != null) {
                                fix(d.name, routerBlock.first, "router-id $candidate")
                            }
                        }
                        continue
                    }
                    "NO_IP" -> {
                        if (d.type == "Pc" || d.type == "Server") {
                            val suggested = PingEngine.suggestHostIpConfig(cli.net, d.name)
                            if (suggested != null) {
                                fix(d.name, "ipconfig ${suggested.first} ${suggested.second} ${suggested.third}")
                            }
                        }
                        continue
                    }
                    "GATEWAY_UNKNOWN" -> {
                        if ((d.type == "Pc" || d.type == "Server") && !d.ip.isNullOrBlank() && !d.mask.isNullOrBlank() && !d.gw.isNullOrBlank()) {
                            repairGatewayUnknown(cli.net, d, ::fix)
                        }
                        continue
                    }
                    "TRUNK_MISMATCH" -> {
                        val port = issue.line.substringAfter("interface ", "").substringBefore(" /").trim()
                        if (port.isNotEmpty()) fix(d.name, "interface $port", "switchport mode trunk")
                        continue
                    }
                    "VLAN_NOT_ALLOWED" -> {
                        val vlan = Regex("^VLAN (\\d+) ").find(issue.what)?.groupValues?.getOrNull(1)?.toIntOrNull()
                        val port = issue.line.substringAfter("interface ", "").trim()
                        if (vlan != null && port.isNotEmpty()) {
                            fix(d.name, "interface $port", "switchport trunk allowed vlan add $vlan")
                        }
                        continue
                    }
                    "NATIVE_VLAN_MISMATCH" -> {
                        val swPair = Regex("mismatch: (.+?) (\\S+) \\(VLAN (\\d+)\\) vs (.+?) (\\S+) \\(VLAN (\\d+)\\)")
                            .find(issue.what)?.groupValues
                        if (swPair != null) {
                            val devA = swPair[1]
                            val ifA = swPair[2]
                            val natA = swPair[3].toIntOrNull()
                            val devB = swPair[4]
                            val ifB = swPair[5]
                            val natB = swPair[6].toIntOrNull()
                            if (natA != null && natB != null && (natA == 1) != (natB == 1)) {
                                if (natA == 1) fix(devA, "interface $ifA", "switchport trunk native vlan $natB")
                                else fix(devB, "interface $ifB", "switchport trunk native vlan $natA")
                            }
                        } else {
                            val rtrNat = Regex("dot1Q native \\(VLAN (\\d+)\\)").find(issue.what)?.groupValues?.getOrNull(1)?.toIntOrNull()
                            val port = issue.line.substringAfter("interface ", "").trim()
                            if (rtrNat != null && port.isNotEmpty()) {
                                fix(d.name, "interface $port", "switchport trunk native vlan $rtrNat")
                            }
                        }
                        continue
                    }
                }
                val proto = issue.what.substringBefore(':')
                val ends = Regex("between (.+?) (\\S+) and (.+?) (\\S+)(?: is not.*)?$").find(issue.what)?.groupValues ?: continue
                val port = if (ends[1] == d.name) ends[2] else ends[4]
                val router = cli.blocks(d, "router $proto").firstOrNull() ?: continue
                if (issue.code == "PASSIVE") {
                    for ((name, p) in listOf(ends[1] to ends[2], ends[3] to ends[4])) {
                        val target = cli.net.devices.firstOrNull { it.name == name } ?: continue
                        val h = cli.blocks(target, "router $proto").firstOrNull() ?: continue
                        fix(name, h.first, "no passive-interface $p")
                    }
                } else if (issue.code == "NOT_ADVERTISED") {
                    val a = (cli.blocks(d, "interface $port").firstOrNull()
                        ?: cli.blocks(d, "interface ").firstOrNull { normIf(it.first.removePrefix("interface ")) == normIf(port) })
                        ?.second
                        ?.firstOrNull { it.trim().startsWith("ip address ") }
                        ?.trim()?.split(Regex("\\s+")) ?: continue
                    if (a.size < 4) continue
                    val mask = num(a[3])
                    val net = dotted(num(a[2]) and mask)
                    val wild = dotted(mask xor 0xFFFFFFFFL)
                    // A side with no network statements takes the area its neighbor on this link uses
                    fun areasOf(lines: List<String>) = lines.filter { it.startsWith("network ") && " area " in it }.map { it.substringAfter(" area ") }.distinct()
                    val peerName = if (ends[1] == d.name) ends[3] else ends[1]
                    val peer = cli.net.devices.firstOrNull { it.name == peerName }
                    val areas = areasOf(router.second).ifEmpty { peer?.let { p -> cli.blocks(p, "router $proto").firstOrNull()?.second }?.let { areasOf(it) }.orEmpty() }
                    when (proto) {
                        "ospf" -> if (areas.size == 1) fix(d.name, router.first, "network $net $wild area ${areas[0]}")
                        "eigrp" -> fix(d.name, router.first, "network $net $wild")
                        "rip" -> fix(d.name, router.first, "network $net")
                    }
                }
            }
            completeRouting(cli, bestEffort, ::fix)
            // A host gateway is certain when exactly one router address shares its subnet
            val routerIps = cli.net.devices.filter { it.type == "Router" || it.type == "Switch" }
                .flatMap { it.config }.map { it.trim().split(Regex("\\s+")) }
                .filter { it.size >= 4 && it[0] == "ip" && it[1] == "address" }.map { it[2] }
            for (h in cli.net.devices.filter { (it.type == "Pc" || it.type == "Server") && !it.dhcp }) {
                val ip = h.ip ?: continue
                val mask = h.mask ?: continue
                val near = routerIps.filter { (num(it) and num(mask)) == (num(ip) and num(mask)) }.distinct()
                if (near.size == 1 && h.gw != near[0]) fix(h.name, "ipconfig $ip $mask ${near[0]}")
            }
            if (cli.net == start) break
        }
        val left = PingEngine.diagnose(cli.net, bestEffort).map {
            "${it.device}: ${it.what}\nWhy not fixed: ${why(it.code)}\nDo this: ${it.how.substringBefore('\n')}"
        }
        val unconfigured = cli.net.devices.none { d ->
            !d.ip.isNullOrBlank() || d.config.any { it.trim().startsWith("ip address ") }
        }
        val note = if (unconfigured) listOf("Unconfigured lab: no IP addresses are set.\nWhy not fixed: Auto Fix will not invent an address plan.\nDo this: Follow the lab instructions to set IPs and routing.") else emptyList()
        return Result(cli.net, changes, note + left)
    }

    /** Fills routing gaps: missing network statements, or static routes on routers with no protocol. */
    private fun completeRouting(cli: PtCli, bestEffort: Boolean, fix: (String, Array<out String>) -> Unit) {
        if (PingEngine.diagnose(cli.net, bestEffort).any { it.code == "SUBNET_MISMATCH" || it.code == "DUPLICATE_IP" }) return
        val routers = cli.net.devices.filter { it.type == "Router" }
        if (routers.size !in 2..20) return
        val space = Regex("\\s+")
        val ifs = routers.associate { r ->
            r.name to cli.blocks(r, "interface ").mapNotNull { (header, body) ->
                val a = body.map { it.trim().split(space) }
                    .firstOrNull { it.size >= 4 && it[0] == "ip" && it[1] == "address" && it[2].first().isDigit() }
                if (a == null || body.any { it.trim() == "shutdown" }) null else Addr(r.name, header, a[2], a[3])
            }
        }
        fun netOf(a: Addr) = num(a.ip) and num(a.mask)
        fun classful(ip: Long) = ip and when {
            (ip shr 24) < 128 -> 0xFF000000L
            (ip shr 24) < 192 -> 0xFFFF0000L
            else -> 0xFFFFFF00L
        }
        for (r in routers) {
            val own = ifs[r.name].orEmpty()
            val proto = listOf("ospf", "eigrp", "rip").firstOrNull { cli.blocks(r, "router $it").isNotEmpty() }
            if (proto != null) {
                val (header, body) = cli.blocks(r, "router $proto").first()
                val entries = body.map { it.trim().split(space) }.filter { it.size >= 2 && it[0] == "network" }
                val areas = entries.filter { it.size >= 5 }.map { it[4] }.distinct()
                // Leave the link toward a static default route (the ISP side) out of the routing protocol
                val exits = r.config.map { it.trim().split(space) }
                    .filter { it.size >= 5 && it[0] == "ip" && it[1] == "route" && it[2] == "0.0.0.0" && it[4].first().isDigit() }
                    .map { num(it[4]) }
                for (a in own) {
                    if (exits.any { (it and num(a.mask)) == netOf(a) }) continue
                    val known = entries.any { t ->
                        if (t.size >= 3 && '.' in t[2]) num(t[1]) == (num(a.ip) and (num(t[2]) xor 0xFFFFFFFFL))
                        else num(t[1]) == classful(num(a.ip))
                    }
                    if (known) continue
                    val net = dotted(netOf(a))
                    val wild = dotted(num(a.mask) xor 0xFFFFFFFFL)
                    when (proto) {
                        "ospf" -> if (areas.size == 1) fix(r.name, arrayOf(header, "network $net $wild area ${areas[0]}"))
                        "eigrp" -> fix(r.name, arrayOf(header, "network $net $wild"))
                        else -> fix(r.name, arrayOf(header, "network ${dotted(classful(num(a.ip)))}"))
                    }
                }
            } else {
                // Breadth-first walk over routers that share a subnet; remember the first hop
                val hop = hashMapOf(r.name to "")
                val queue = ArrayDeque(listOf(r.name))
                while (queue.isNotEmpty()) {
                    val cur = queue.removeFirst()
                    for (a in ifs[cur].orEmpty()) for ((other, list) in ifs) {
                        if (other in hop) continue
                        val peer = list.firstOrNull { it.mask == a.mask && netOf(it) == netOf(a) } ?: continue
                        hop[other] = if (cur == r.name) peer.ip else hop.getValue(cur)
                        queue.add(other)
                    }
                }
                val done = own.map { netOf(it) to it.mask }.toHashSet()
                for ((other, next) in hop) {
                    if (other == r.name) continue
                    for (a in ifs[other].orEmpty()) {
                        if (!done.add(netOf(a) to a.mask)) continue
                        val route = "ip route ${dotted(netOf(a))} ${a.mask} "
                        if (r.config.none { it.trim().startsWith(route) }) fix(r.name, arrayOf(route + next))
                    }
                }
            }
        }
    }

    private fun why(code: String) = when (code) {
        "NO_IP" -> "No safe address found. The DHCP server, relay or address plan is missing or not simulated."
        "SUBNET_MISMATCH" -> "Cannot tell which end has the wrong address."
        "DUPLICATE_IP" -> "No free address found, or this address cannot be changed by command here."
        "GATEWAY_UNKNOWN" -> "Cannot tell which device should own the gateway address."
        else -> "No safe automatic command for this problem."
    }

    private fun repairGatewayUnknown(
        net: PtNet,
        host: PtNetDevice,
        fix: (String, Array<out String>) -> Unit
    ) {
        val ip = host.ip ?: return
        val mask = host.mask ?: return
        val gw = host.gw ?: return
        val maskNum = num(mask)
        if ((num(ip) and maskNum) != (num(gw) and maskNum)) return

        val byName = net.devices.associateBy { it.name }
        val adj = mutableMapOf<String, MutableList<Triple<String, String, String>>>()
        for (l in net.links) {
            adj.getOrPut(l.a) { mutableListOf() }.add(Triple(l.aPort, l.b, l.bPort))
            adj.getOrPut(l.b) { mutableListOf() }.add(Triple(l.bPort, l.a, l.aPort))
        }

        fun isWrWanPortName(port: String): Boolean {
            val low = port.lowercase()
            return low.startsWith("internet") || low.startsWith("wan")
        }

        // BFS across L2 links from host to discover attached Routers/WirelessRouters and sibling hosts
        val visited = hashSetOf(host.name)
        val q = ArrayDeque<String>()
        q.add(host.name)
        val l3Attachments = mutableListOf<Pair<PtNetDevice, String>>()
        val segmentHosts = mutableListOf(host)

        while (q.isNotEmpty()) {
            val curName = q.removeFirst()
            for ((_, nbName, nbPort) in adj[curName].orEmpty()) {
                val nb = byName[nbName] ?: continue
                if (!nb.power) continue
                if (nb.isWirelessRouter) {
                    if (!isWrWanPortName(nbPort) && l3Attachments.none { it.first.name == nb.name }) {
                        l3Attachments.add(nb to nbPort)
                    }
                    if (visited.add(nbName)) {
                        // Traverse WirelessRouter's other LAN/wireless ports to see sibling hosts and switches
                        for ((wrPort, otherNb, _) in adj[nbName].orEmpty()) {
                            if (isWrWanPortName(wrPort)) continue
                            val otherDev = byName[otherNb] ?: continue
                            if (!otherDev.power) continue
                            if (visited.add(otherNb)) {
                                if (otherDev.type == "Pc" || otherDev.type == "Server") {
                                    segmentHosts.add(otherDev)
                                    q.add(otherNb)
                                } else if (otherDev.type == "Switch" || otherDev.isAccessPoint || otherDev.isPassiveWiring || otherDev.passThroughL2) {
                                    q.add(otherNb)
                                }
                            }
                        }
                    }
                    continue
                }
                if (nb.type == "Router") {
                    l3Attachments.add(nb to nbPort)
                    continue
                }
                if (visited.add(nbName)) {
                    if (nb.type == "Pc" || nb.type == "Server") {
                        segmentHosts.add(nb)
                    }
                    if (nb.type == "Switch" || nb.isAccessPoint || nb.isPassiveWiring || nb.passThroughL2) {
                        q.add(nbName)
                    }
                }
            }
        }

        fun configuredIps(d: PtNetDevice): List<Pair<String, String>> {
            val out = mutableListOf<Pair<String, String>>()
            var curIf = ""
            for (raw in d.config) {
                val t = raw.trim()
                if (!raw.startsWith(" ") && !raw.startsWith("\t")) {
                    curIf = if (t.startsWith("interface ", true)) t.substringAfter(" ").trim() else ""
                } else if (curIf.isNotEmpty() && t.startsWith("ip address ", true)) {
                    val parts = t.split(Regex("\\s+"))
                    if (parts.size >= 4 && parts[2].contains('.')) {
                        out.add(curIf to parts[2])
                    }
                }
            }
            return out
        }

        // 1. If a router on this L2 segment already has a port in host's subnet, align static host gateway
        val matchingSegmentIps = l3Attachments.flatMap { (r, _) ->
            configuredIps(r).map { it.second }
        }.filter { (num(it) and maskNum) == (num(ip) and maskNum) }.distinct()
        if (matchingSegmentIps.size == 1 && !host.dhcp && host.gw != matchingSegmentIps[0]) {
            fix(host.name, arrayOf("ipconfig $ip $mask ${matchingSegmentIps[0]}"))
            return
        }

        // 2. Otherwise check if hosts on this segment share gw and an attached WirelessRouter or Router port lacks it
        val usedIps = collectUsedIps(net) - segmentHosts.mapNotNull { it.gw }.toSet()
        if (gw in usedIps) return

        val conflictingHost = segmentHosts.any { other ->
            val oIp = other.ip
            val oMask = other.mask
            val oGw = other.gw
            !oIp.isNullOrBlank() && !oMask.isNullOrBlank() && !oGw.isNullOrBlank() &&
                (num(oIp) and maskNum) == (num(gw) and maskNum) && oGw != gw
        }
        if (conflictingHost) return

        val wrCandidates = l3Attachments.map { it.first }.distinctBy { it.name }.filter { it.isWirelessRouter }
        if (wrCandidates.size == 1 && l3Attachments.distinctBy { it.first.name }.size == 1) {
            val wr = wrCandidates[0]
            val ifIps = configuredIps(wr)
            val vlanIf = ifIps.firstOrNull { it.first.startsWith("Vlan", true) }
            val anyHostInOldVlan = vlanIf != null && segmentHosts.any { sh ->
                !sh.ip.isNullOrBlank() && !sh.mask.isNullOrBlank() &&
                    (num(sh.ip) and num(sh.mask)) == (num(vlanIf.second) and num(sh.mask))
            }
            if (vlanIf == null || (!anyHostInOldVlan && vlanIf.second != gw)) {
                val wanIfName = ifIps.firstOrNull {
                    it.first.startsWith("Internet", true) || it.first.startsWith("Wan", true) || !it.first.startsWith("Vlan", true)
                }?.first
                fix(wr.name, arrayOf("ip routing"))
                val cmds = mutableListOf("interface Vlan1", "ip address $gw $mask", "ip nat inside", "no shutdown")
                fix(wr.name, cmds.toTypedArray())
                if (wanIfName != null && wr.config.none { it.trim().startsWith("ip nat inside source ", true) }) {
                    fix(wr.name, arrayOf("access-list 1 permit any"))
                    fix(wr.name, arrayOf("ip nat inside source list 1 interface $wanIfName overload"))
                }
                return
            }
        }

        val unaddressedRouters = l3Attachments.filter { (r, port) ->
            !r.isWirelessRouter && configuredIps(r).none { normIf(it.first) == normIf(port) }
        }
        if (unaddressedRouters.size == 1) {
            val (r, port) = unaddressedRouters[0]
            if (!port.contains("wireless", true)) {
                fix(r.name, arrayOf("interface $port", "ip address $gw $mask", "no shutdown"))
            }
        }
    }

    private fun collectUsedIps(net: PtNet): Set<String> = buildSet {
        for (dev in net.devices) {
            dev.ip?.takeIf { it.isNotBlank() }?.let(::add)
            dev.gw?.takeIf { it.isNotBlank() }?.let(::add)
            for (raw in dev.config) {
                val parts = raw.trim().split(Regex("\\s+"))
                if (parts.size >= 3 && parts[0] == "ip" && parts[1] == "address") {
                    add(parts[2])
                } else if (parts.size >= 4 && parts[0] == "standby" && parts[2] == "ip") {
                    add(parts[3])
                }
            }
        }
    }

    private fun findFreeIpInSubnet(ipStr: String, maskStr: String, used: Set<String>): String? {
        val mask = num(maskStr) and 0xFFFFFFFFL
        val base = (num(ipStr) and mask) and 0xFFFFFFFFL
        val top = (base or (mask xor 0xFFFFFFFFL)) and 0xFFFFFFFFL
        if (top <= base + 1L) return null
        val highStart = top - 1L
        val highEnd = maxOf(base + 1L, highStart - 2048L)
        for (addr in highStart downTo highEnd) {
            val s = dotted(addr)
            if (s !in used) return s
        }
        val lowStart = base + 1L
        val lowEnd = minOf(top - 1L, lowStart + 2048L)
        for (addr in lowStart..lowEnd) {
            val s = dotted(addr)
            if (s !in used) return s
        }
        return null
    }
}
