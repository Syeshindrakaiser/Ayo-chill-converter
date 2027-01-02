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

    private fun isL3Device(d: PtNetDevice): Boolean =
        d.type == "Router" || (d.type == "Switch" && d.config.any { it.trim().equals("ip routing", ignoreCase = true) })

    private fun parsePairEnds(text: String, devs: List<PtNetDevice>): Pair<Pair<String, String>, Pair<String, String>>? {
        val sortedNames = devs.map { it.name }.sortedByDescending { it.length }
        for (aName in sortedNames) {
            if (!text.startsWith("$aName ")) continue
            val restAfterA = text.removePrefix("$aName ")
            val portA = restAfterA.substringBefore(" and ")
            if (portA == restAfterA || portA.isBlank() || ' ' in portA) continue
            val afterAnd = restAfterA.substringAfter(" and ")
            for (bName in sortedNames) {
                if (!afterAnd.startsWith("$bName ")) continue
                val restAfterB = afterAnd.removePrefix("$bName ")
                val portB = restAfterB.substringBefore(' ')
                if (portB.isNotBlank()) {
                    return (aName to portA) to (bName to portB)
                }
            }
        }
        val m = Regex("^(.+?) (\\S+) and (.+?) (\\S+)").find(text)?.groupValues ?: return null
        return (m[1] to m[2]) to (m[3] to m[4])
    }

    fun apply(cli: PtCli, bestEffort: Boolean, doc: PtDocument? = null): Result {
        val changes = mutableListOf<String>()
        fun fix(dev: String, vararg commands: String) {
            val before = cli.net
            cli.fix(dev, commands.toList())
            if (cli.net != before) changes.add("$dev: ${commands.joinToString(" > ")}")
        }
        // Power on devices first so cabling and instructions can act on them
        for (d in cli.net.devices) if (!d.power) fix(d.name, "power on")

        // Automatically cable lost / rogue end devices (PCs, Laptops, Servers, Printers, etc.)
        cableLostDevices(doc, cli, changes, ::fix)

        // Read HTML activity instructions & topology notes (Addressing, VLANs, DHCP, RIPv2, NAT, floating routes)
        val instructionNotes = mutableListOf<String>()
        val vlsmUnfixed = mutableListOf<String>()
        if (doc != null && (doc.instructionPages.isNotEmpty() || doc.notes.isNotEmpty())) {
            val plan = InstructionPlan.apply(doc, cli)
            changes.addAll(plan.changes)
            instructionNotes.addAll(plan.notes)

            // Carve VLSM / FLSM subnets for any remaining unaddressed LANs & WAN links requested by instructions
            val vlsm = VlsmPlanner.apply(doc, cli)
            changes.addAll(vlsm.changes)
            vlsmUnfixed.addAll(vlsm.unfixed)
        }

        for (pass in 1..10) {
            val start = cli.net
            for (d in start.devices) if (!d.power) fix(d.name, "power on")

            // Promote Multilayer Switches that already have multiple SVIs or L3 features (routing, HSRP, DHCP relay)
            for (d in cli.net.devices.filter { it.type == "Switch" }) {
                val hasIpRouting = d.config.any { it.trim().equals("ip routing", ignoreCase = true) }
                if (hasIpRouting) continue
                val ifBlocks = cli.blocks(d, "interface ")
                val addressedIfs = ifBlocks.count { (_, body) ->
                    body.any { it.trim().startsWith("ip address ") }
                }
                val hasL3Features = d.config.any { raw ->
                    val t = raw.trim().lowercase()
                    t.startsWith("router ") || t.startsWith("ip route ") ||
                        t.startsWith("standby ") || t.startsWith("ip helper-address ")
                }
                if (addressedIfs >= 2 || (addressedIfs >= 1 && hasL3Features)) {
                    fix(d.name, "ip routing")
                }
            }

            // A default route known to one L3 device is shared with its routing neighbors
            fun hasDefault(dev: PtNetDevice) = dev.config.any { it.trim().startsWith("ip route 0.0.0.0 0.0.0.0 ") }
            for (d in cli.net.devices.filter { isL3Device(it) && hasDefault(it) }) {
                for (p in listOf("ospf", "eigrp", "rip")) {
                    val (header, body) = cli.blocks(d, "router $p").firstOrNull() ?: continue
                    val line = if (p == "eigrp") "redistribute static" else "default-information originate"
                    if (body.any { it.startsWith(line) }) continue
                    if (cli.net.devices.any { isL3Device(it) && !hasDefault(it) && cli.blocks(it, "router $p").isNotEmpty() }) {
                        fix(d.name, header, line)
                    }
                }
            }

            // Cabled ports, addressed interfaces/SVIs, and parent interfaces of active subinterfaces must be up
            for (d in cli.net.devices.filter { it.type == "Router" || it.type == "Switch" || it.type == "Asa" }) {
                val ports = start.links.flatMap { listOf(it.a to it.aPort, it.b to it.bPort) }
                    .filter { it.first == d.name }.map { normIf(it.second) }.toSet()
                val ifBlocks = cli.blocks(d, "interface ")
                val activeSubParents = ifBlocks.mapNotNull { (header, body) ->
                    val n = header.removePrefix("interface ").trim()
                    if ('.' in n && ("shutdown" !in body || body.any { it.trim().startsWith("ip address ") })) {
                        normIf(n.substringBefore('.'))
                    } else null
                }.toSet()
                val usedVlans = ifBlocks.flatMap { (_, body) ->
                    body.mapNotNull { line ->
                        val t = line.trim()
                        when {
                            t.startsWith("switchport access vlan ") -> t.substringAfterLast(' ').toIntOrNull()
                            t.startsWith("switchport voice vlan ") -> t.substringAfterLast(' ').toIntOrNull()
                            else -> null
                        }
                    }
                }.toSet()
                for ((header, body) in ifBlocks) {
                    val n = header.removePrefix("interface ").trim()
                    val sviVlan = if (n.startsWith("Vlan", ignoreCase = true)) n.substring(4).toIntOrNull() else null
                    val shouldBeUp = normIf(n) in ports ||
                        normIf(n) in activeSubParents ||
                        body.any { it.trim().startsWith("ip address ") } ||
                        (sviVlan != null && sviVlan in usedVlans)
                    if ("shutdown" in body && shouldBeUp) {
                        fix(d.name, header, "no shutdown")
                    }
                }
            }

            // Switch <-> Switch links with unset mode when both switches carry non-default VLANs (> 1)
            configureMultiVlanSwitchTrunks(cli, ::fix)

            // Configure missing ip helper-address on gateway interfaces/SVIs for remote DHCP pools before NO_IP static fallback
            configureDhcpRelays(cli, ::fix)

            for (issue in PingEngine.diagnose(cli.net, bestEffort)) {
                val d = cli.net.devices.firstOrNull { it.name == issue.device } ?: continue
                when (issue.code) {
                    "SUBNET_MISMATCH" -> {
                        val parsedEnds = parsePairEnds(issue.what, cli.net.devices) ?: continue
                        val all = cli.net.devices.flatMap { dev ->
                            cli.blocks(dev, "interface ").mapNotNull { (header, body) ->
                                val a = body.firstOrNull { it.trim().startsWith("ip address ") }?.trim()?.split(Regex("\\s+"))
                                if (a != null && a.size >= 4 && a[2].first().isDigit()) Addr(dev.name, header, a[2], a[3]) else null
                            }
                        }
                        fun end(name: String, port: String) =
                            all.firstOrNull { it.dev == name && normIf(it.header.removePrefix("interface ")) == normIf(port) }
                        val x = end(parsedEnds.first.first, parsedEnds.first.second) ?: continue
                        val y = end(parsedEnds.second.first, parsedEnds.second.second) ?: continue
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
                        val usedWithoutBad = collectUsedIps(cli.net) - bad.ip
                        val goodMask = num(good.mask) and 0xFFFFFFFFL
                        val goodBase = (num(good.ip) and goodMask) and 0xFFFFFFFFL
                        val goodTop = (goodBase or (goodMask xor 0xFFFFFFFFL)) and 0xFFFFFFFFL
                        val badIpNum = num(bad.ip) and 0xFFFFFFFFL
                        val badIpFitsGoodMask = bad.ip != good.ip &&
                            badIpNum > goodBase && badIpNum < goodTop &&
                            bad.ip !in usedWithoutBad

                        if (badIpFitsGoodMask) {
                            val count = changes.size
                            fix(bad.dev, bad.header, "ip address ${bad.ip} ${good.mask}")
                            if (changes.size > count) changes[count] = changes[count] + " (aligned subnet mask)"
                        } else {
                            val freeForBad = findFreeIpInSubnet(good.ip, good.mask, usedWithoutBad)
                            if (freeForBad != null) {
                                val count = changes.size
                                fix(bad.dev, bad.header, "ip address $freeForBad ${good.mask}")
                                if (changes.size > count) changes[count] = changes[count] + " (please check this address)"
                            } else {
                                val usedWithoutGood = collectUsedIps(cli.net) - good.ip
                                val freeForGood = findFreeIpInSubnet(bad.ip, bad.mask, usedWithoutGood)
                                if (freeForGood != null) {
                                    val count = changes.size
                                    fix(good.dev, good.header, "ip address $freeForGood ${bad.mask}")
                                    if (changes.size > count) changes[count] = changes[count] + " (please check this address)"
                                }
                            }
                        }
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
                    "AS_MISMATCH" -> {
                        repairEigrpAsMismatch(cli, d, issue.what, ::fix)
                        continue
                    }
                    "AREA_MISMATCH" -> {
                        repairOspfAreaMismatch(cli, d, issue.what, ::fix)
                        continue
                    }
                    "NO_IP" -> {
                        if (d.type == "Pc" || d.type == "Server") {
                            val suggested = PingEngine.suggestHostIpConfig(cli.net, d.name)
                            if (suggested != null) {
                                val gwPart = suggested.third.takeIf { it.isNotBlank() } ?: "none"
                                fix(d.name, "ipconfig ${suggested.first} ${suggested.second} $gwPart")
                            }
                        }
                        continue
                    }
                    "GATEWAY_SUBNET" -> {
                        if ((d.type == "Pc" || d.type == "Server") && !d.ip.isNullOrBlank() && !d.mask.isNullOrBlank()) {
                            repairGatewaySubnet(cli.net, d, ::fix)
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
                            if (natA != null && natB != null) {
                                if ((natA == 1) != (natB == 1)) {
                                    if (natA == 1) fix(devA, "interface $ifA", "switchport trunk native vlan $natB")
                                    else fix(devB, "interface $ifB", "switchport trunk native vlan $natA")
                                } else if (natA != 1 && natB != 1) {
                                    val votes = collectNativeVlanVotes(cli)
                                    val vA = votes[natA] ?: 0
                                    val vB = votes[natB] ?: 0
                                    if (vA > vB) fix(devB, "interface $ifB", "switchport trunk native vlan $natA")
                                    else if (vB > vA) fix(devA, "interface $ifA", "switchport trunk native vlan $natB")
                                }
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
                val parsedEnds = parsePairEnds(issue.what.substringAfter(": ").removePrefix("the link between ").removePrefix("passive interface between "), cli.net.devices)
                    ?: continue
                val endA = parsedEnds.first
                val endB = parsedEnds.second
                val port = if (endA.first == d.name) endA.second else endB.second
                val router = cli.blocks(d, "router $proto").firstOrNull() ?: continue
                if (issue.code == "PASSIVE") {
                    for ((name, p) in listOf(endA, endB)) {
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
                    fun areasOf(lines: List<String>) = lines.filter { it.startsWith("network ") && " area " in it }.map { it.substringAfter(" area ").trim() }.distinct()
                    val peerName = if (endA.first == d.name) endB.first else endA.first
                    val peer = cli.net.devices.firstOrNull { it.name == peerName }
                    val areas = areasOf(router.second).ifEmpty {
                        peer?.let { p -> cli.blocks(p, "router $proto").firstOrNull()?.second }?.let { areasOf(it) }.orEmpty()
                    }
                    when (proto) {
                        "ospf" -> if (areas.size == 1) fix(d.name, router.first, "network $net $wild area ${areas[0]}")
                        "eigrp" -> fix(d.name, router.first, "network $net $wild")
                        "rip" -> fix(d.name, router.first, "network $net")
                    }
                }
            }

            // Complete dynamic & static routing across Routers and L3 Switches
            completeRouting(cli, bestEffort, ::fix)

            // A host gateway is certain when its L2 segment reaches a single unambiguous router/HSRP gateway matching its subnet
            for (h in cli.net.devices.filter { (it.type == "Pc" || it.type == "Server") && !it.dhcp }) {
                val ip = h.ip ?: continue
                val mask = h.mask ?: continue
                if (ip.startsWith("169.254.")) continue
                val segGws = PingEngine.segmentGatewayOptions(cli.net, h.name)
                    .filter { (gwIp, _) -> (num(gwIp) and num(mask)) == (num(ip) and num(mask)) }
                    .map { it.first }
                    .distinct()
                if (segGws.size == 1 && h.gw != segGws[0]) {
                    fix(h.name, "ipconfig $ip $mask ${segGws[0]}")
                }
            }

            if (cli.net == start) break
        }

        val left = PingEngine.diagnose(cli.net, bestEffort).map {
            "${it.device}: ${it.what}\n${why(cli.net, it)}\nHow to fix manually: ${it.how.substringBefore('\n')}"
        }
        val unconfigured = cli.net.devices.none { d ->
            !d.ip.isNullOrBlank() || d.config.any { it.trim().startsWith("ip address ") }
        }
        val note = if (unconfigured) {
            listOf("Unconfigured lab: no IP addresses are set.\nAuto Fix cannot do this fix yet: starter labs without an addressing scheme require an explicit address plan.\nHow to fix manually: Follow the lab instructions to set IPs and routing.")
        } else emptyList()
        val instrHints = instructionNotes.map { "Note from activity instructions: $it" }
        val overlapWarnings = VlsmPlanner.findOverlaps(cli.net).map { (a, b) ->
            "Overlapping subnets: ${a.label} and ${b.label}\n" +
                "Auto Fix cannot do this fix yet: Two routed subnets overlap (${a.cidr} and ${b.cidr}); reassign one block using non-overlapping VLSM boundaries."
        }
        return Result(cli.net, changes, note + instrHints + vlsmUnfixed + overlapWarnings + left)
    }

    /**
     * Automatically connects lost/uncabled end hosts (PCs, Laptops, Servers, Printers, Tablets,
     * Smartphones) to an explicit instructed port, matching-subnet switch/router, wireless AP/router,
     * or nearest free access switch port. Passive wiring (PDUs, patch panels, wall mounts) is skipped.
     */
    private fun cableLostDevices(
        doc: PtDocument?,
        cli: PtCli,
        changes: MutableList<String>,
        fix: (String, Array<out String>) -> Unit
    ) {
        val docByName = doc?.devices?.associateBy { it.name }.orEmpty()
        val hints = doc?.let { InstructionPlan.parse(it).connectionHints }.orEmpty()
        val skipCategories = setOf(
            PtDeviceCategory.POWER_PDU,
            PtDeviceCategory.PATCH_PANEL,
            PtDeviceCategory.WALL_MOUNT,
            PtDeviceCategory.CELL_TOWER,
            PtDeviceCategory.CONTROLLER,
            PtDeviceCategory.WLC
        )

        fun isPortBusy(devName: String, port: String): Boolean {
            val np = normIf(port)
            return cli.net.links.any {
                (it.a == devName && normIf(it.aPort) == np) || (it.b == devName && normIf(it.bPort) == np)
            }
        }

        fun dist2(aName: String, bName: String): Float {
            val pa = docByName[aName] ?: return Float.MAX_VALUE / 2f
            val pb = docByName[bName] ?: return Float.MAX_VALUE / 2f
            val dx = pa.x - pb.x
            val dy = pa.y - pb.y
            return dx * dx + dy * dy
        }

        fun isWirelessOnly(d: PtNetDevice): Boolean {
            val docDev = docByName[d.name]
            if (docDev?.category == PtDeviceCategory.TABLET || docDev?.category == PtDeviceCategory.SMARTPHONE) {
                return true
            }
            val ifs = docDev?.interfaces.orEmpty()
            return ifs.isNotEmpty() &&
                ifs.any { it.name.contains("wireless", true) } &&
                ifs.none { it.name.contains("ethernet", true) }
        }

        fun hostPortFor(d: PtNetDevice, wireless: Boolean): String {
            val ifs = docByName[d.name]?.interfaces.orEmpty()
            if (wireless) {
                return ifs.firstOrNull { it.name.contains("wireless", true) }?.name ?: "Wireless0"
            }
            return ifs.firstOrNull {
                val low = it.name.lowercase()
                (low.startsWith("fastethernet") || low.startsWith("gigabitethernet") || low.startsWith("ethernet")) &&
                    !isPortBusy(d.name, it.name)
            }?.name ?: "FastEthernet0"
        }

        fun freePortOn(target: PtNetDevice): String? {
            if (target.isAccessPoint) return "Port 1"
            if (target.isWirelessRouter) {
                val candidates = listOf("Ethernet 1", "Ethernet 2", "Ethernet 3", "Ethernet 4", "FastEthernet1", "FastEthernet2", "FastEthernet3", "FastEthernet4")
                val docPorts = docByName[target.name]?.interfaces
                    ?.map { it.name }
                    ?.filter { !it.contains("internet", true) && !it.contains("wan", true) && !it.contains("vlan", true) && !it.contains("wireless", true) }
                    .orEmpty()
                return (docPorts.ifEmpty { candidates }).firstOrNull { !isPortBusy(target.name, it) }
            }
            val ifBlocks = cli.blocks(target, "interface ")
            val blockMap = ifBlocks.associate { normIf(it.first.removePrefix("interface ")) to it.second }
            val docPorts = docByName[target.name]?.interfaces
                ?.map { it.name }
                ?.filter {
                    val low = it.lowercase()
                    (low.startsWith("fastethernet") || low.startsWith("gigabitethernet") || low.startsWith("ethernet")) &&
                        '.' !in it
                }.orEmpty()
            val cfgPorts = ifBlocks.map { it.first.removePrefix("interface ").trim() }.filter {
                val low = it.lowercase()
                (low.startsWith("fastethernet") || low.startsWith("gigabitethernet") || low.startsWith("ethernet")) &&
                    '.' !in it
            }
            val pool = (docPorts + cfgPorts).distinctBy { normIf(it) }.ifEmpty {
                if (target.type == "Switch") (1..24).map { "FastEthernet0/$it" }
                else listOf("GigabitEthernet0/0", "GigabitEthernet0/1", "FastEthernet0/0", "FastEthernet0/1")
            }
            // Prefer non-trunk, non-routed, non-shutdown ports first; fall back to any free access/unaddressed port
            val safe = pool.filter { p ->
                if (isPortBusy(target.name, p)) return@filter false
                val body = blockMap[normIf(p)].orEmpty()
                val isTrunk = body.any { it.contains("mode trunk", true) }
                val isRoutedWithIp = target.type == "Switch" && body.any { it.equals("no switchport", true) || it.startsWith("ip address ", true) }
                val routerWithOtherIp = target.type == "Router" && body.any { it.startsWith("ip address ", true) }
                !isTrunk && !isRoutedWithIp && !routerWithOtherIp
            }
            return safe.firstOrNull { "shutdown" !in blockMap[normIf(it)].orEmpty() } ?: safe.firstOrNull()
        }

        val lostHosts = cli.net.devices.filter { d ->
            if (!d.power) return@filter false
            if (d.type != "Pc" && d.type != "Server") return@filter false
            if (d.isPassiveWiring || d.isAccessPoint || d.isWlc || d.isIpPhone || d.isWirelessRouter) return@filter false
            val docDev = docByName[d.name]
            if (docDev != null && (docDev.isPowerRack() || docDev.isPassiveCabling() || docDev.category in skipCategories)) {
                return@filter false
            }
            cli.net.links.none { it.a == d.name || it.b == d.name }
        }

        for (host in lostHosts) {
            // 1) Explicit instruction connection hint
            val hint = hints.firstOrNull {
                it.devA.equals(host.name, true) || it.devB.equals(host.name, true)
            }
            if (hint != null) {
                val (hPort, targetName, tPort) = if (hint.devA.equals(host.name, true)) {
                    Triple(hint.portA, hint.devB, hint.portB)
                } else {
                    Triple(hint.portB, hint.devA, hint.portA)
                }
                val target = cli.net.devices.firstOrNull { it.name.equals(targetName, true) && it.power }
                if (target != null && cli.addLink(host.name, hPort, target.name, tPort)) {
                    if (target.type == "Switch" || target.type == "Router") {
                        fix(target.name, arrayOf("interface $tPort", "no shutdown"))
                    }
                    changes.add("[Auto-Cable] Connected ${host.name} ($hPort) -> ${target.name} ($tPort)")
                    continue
                }
            }

            // 2) Wireless-only end devices (Tablets, Smartphones) connect to nearest AP or Wireless Router
            if (isWirelessOnly(host)) {
                val wirelessTarget = cli.net.devices
                    .filter { it.power && (it.isAccessPoint || it.isWirelessRouter) }
                    .minByOrNull { dist2(host.name, it.name) }
                if (wirelessTarget != null) {
                    val hPort = hostPortFor(host, wireless = true)
                    val tPort = if (wirelessTarget.isWirelessRouter) "Wireless0" else "Port 1"
                    if (cli.addLink(host.name, hPort, wirelessTarget.name, tPort)) {
                        changes.add("[Auto-Cable] Connected ${host.name} ($hPort) -> ${wirelessTarget.name} ($tPort)")
                        continue
                    }
                }
            }

            // 3) Matching subnet preference if host already has a non-APIPA IP
            val hostIp = host.ip?.takeIf { it.isNotBlank() && !it.startsWith("169.254.") }
            val hostMask = host.mask?.takeIf { it.isNotBlank() }
            val candidates = cli.net.devices
                .filter { it.power && (it.type == "Switch" || it.isWirelessRouter || it.type == "Router") }
                .sortedWith(
                    compareBy<PtNetDevice> { dev ->
                        when {
                            dev.type == "Switch" -> 0
                            dev.isWirelessRouter -> 1
                            else -> 2
                        }
                    }.thenBy { dev ->
                        if (hostIp != null && hostMask != null) {
                            val m = num(hostMask)
                            val net = num(hostIp) and m
                            val devMatchesSubnet = cli.net.links
                                .mapNotNull { l -> if (l.a == dev.name) l.b else if (l.b == dev.name) l.a else null }
                                .any { nbName ->
                                    val nb = cli.net.devices.firstOrNull { it.name == nbName } ?: return@any false
                                    (!nb.ip.isNullOrBlank() && (num(nb.ip) and m) == net) ||
                                        cli.blocks(nb, "interface ").any { (_, body) ->
                                            val a = body.map { it.trim().split(Regex("\\s+")) }
                                                .firstOrNull { it.size >= 4 && it[0] == "ip" && it[1] == "address" && it[2].contains('.') }
                                            a != null && (num(a[2]) and m) == net
                                        }
                                }
                            if (devMatchesSubnet) 0 else 1
                        } else 0
                    }.thenBy { dist2(host.name, it.name) }
                )

            var connected = false
            for (target in candidates) {
                val tPort = freePortOn(target) ?: continue
                val hPort = hostPortFor(host, wireless = false)
                if (cli.addLink(host.name, hPort, target.name, tPort)) {
                    if (target.type == "Switch" || target.type == "Router") {
                        fix(target.name, arrayOf("interface $tPort", "no shutdown"))
                    }
                    changes.add("[Auto-Cable] Connected ${host.name} ($hPort) -> ${target.name} ($tPort)")
                    connected = true
                    break
                }
            }
            if (!connected) {
                val wirelessFallback = cli.net.devices
                    .filter { it.power && (it.isAccessPoint || it.isWirelessRouter) }
                    .minByOrNull { dist2(host.name, it.name) }
                if (wirelessFallback != null) {
                    val hPort = "Wireless0"
                    val tPort = if (wirelessFallback.isWirelessRouter) "Wireless0" else "Port 1"
                    if (cli.addLink(host.name, hPort, wirelessFallback.name, tPort)) {
                        changes.add("[Auto-Cable] Connected ${host.name} ($hPort) -> ${wirelessFallback.name} ($tPort)")
                    }
                }
            }
        }
    }

    private fun configureMultiVlanSwitchTrunks(
        cli: PtCli,
        fix: (String, Array<out String>) -> Unit
    ) {
        val byName = cli.net.devices.associateBy { it.name }
        fun vlansOnSwitch(d: PtNetDevice): Set<Int> {
            val out = mutableSetOf<Int>()
            for ((header, body) in cli.blocks(d, "interface ")) {
                val name = header.removePrefix("interface ").trim()
                if (name.startsWith("Vlan", ignoreCase = true)) {
                    name.substring(4).toIntOrNull()?.takeIf { it > 1 }?.let { out.add(it) }
                }
                for (line in body) {
                    val t = line.trim()
                    if (t.startsWith("switchport access vlan ")) {
                        t.substringAfterLast(' ').toIntOrNull()?.takeIf { it > 1 }?.let { out.add(it) }
                    } else if (t.startsWith("switchport voice vlan ")) {
                        t.substringAfterLast(' ').toIntOrNull()?.takeIf { it > 1 }?.let { out.add(it) }
                    }
                }
            }
            return out
        }

        for (link in cli.net.links) {
            val da = byName[link.a] ?: continue
            val db = byName[link.b] ?: continue
            if (!da.power || !db.power) continue
            if (da.type != "Switch" || db.type != "Switch") continue
            val bA = cli.blocks(da, "interface ").firstOrNull { normIf(it.first.removePrefix("interface ")) == normIf(link.aPort) }
            val bB = cli.blocks(db, "interface ").firstOrNull { normIf(it.first.removePrefix("interface ")) == normIf(link.bPort) }
            val bodyA = bA?.second.orEmpty()
            val bodyB = bB?.second.orEmpty()
            if ("shutdown" in bodyA || "shutdown" in bodyB) continue
            if (bodyA.any { it.startsWith("ip address ") } || bodyB.any { it.startsWith("ip address ") }) continue
            val hasModeA = bodyA.any { it.startsWith("switchport mode ") }
            val hasModeB = bodyB.any { it.startsWith("switchport mode ") }
            if (hasModeA || hasModeB) continue
            val vlA = vlansOnSwitch(da)
            val vlB = vlansOnSwitch(db)
            if (vlA.isNotEmpty() && vlB.isNotEmpty() && (vlA intersect vlB).isNotEmpty()) {
                fix(da.name, arrayOf("interface ${link.aPort}", "switchport mode trunk"))
                fix(db.name, arrayOf("interface ${link.bPort}", "switchport mode trunk"))
            }
        }
    }

    private fun collectNativeVlanVotes(cli: PtCli): Map<Int, Int> {
        val counts = mutableMapOf<Int, Int>()
        for (d in cli.net.devices) {
            for ((_, body) in cli.blocks(d, "interface ")) {
                val isTrunk = body.any { it == "switchport mode trunk" }
                if (!isTrunk) continue
                val nativeLine = body.firstOrNull { it.startsWith("switchport trunk native vlan ") }
                val nat = nativeLine?.substringAfterLast(' ')?.toIntOrNull()
                if (nat != null && nat != 1) counts[nat] = (counts[nat] ?: 0) + 1
            }
            for ((_, body) in cli.blocks(d, "interface ")) {
                val dot1qNative = body.firstOrNull { it.startsWith("encapsulation dot1Q ") && it.endsWith(" native") }
                val v = dot1qNative?.split(Regex("\\s+"))?.getOrNull(2)?.toIntOrNull()
                if (v != null && v != 1) counts[v] = (counts[v] ?: 0) + 2
            }
        }
        return counts
    }

    private fun configureDhcpRelays(
        cli: PtCli,
        fix: (String, Array<out String>) -> Unit
    ) {
        val space = Regex("\\s+")
        data class PoolInfo(val dev: PtNetDevice, val net: Long, val mask: Long, val relayTargetIp: String, val serverIps: Set<String>)

        val allActiveDeviceIps = mutableSetOf<String>()
        for (d in cli.net.devices) {
            if (!d.power) continue
            for ((_, body) in cli.blocks(d, "interface ")) {
                if ("shutdown" in body) continue
                val a = body.map { it.trim().split(space) }.firstOrNull { it.size >= 4 && it[0] == "ip" && it[1] == "address" && it[2].contains('.') }
                if (a != null) allActiveDeviceIps.add(a[2])
            }
        }

        val pools = mutableListOf<PoolInfo>()
        for (d in cli.net.devices) {
            if (!d.power) continue
            val dhcpBlocks = cli.blocks(d, "ip dhcp pool ")
            if (dhcpBlocks.isEmpty()) continue
            val ifAddrs = cli.blocks(d, "interface ").mapNotNull { (header, body) ->
                if ("shutdown" in body) null
                else body.map { it.trim().split(space) }
                    .firstOrNull { it.size >= 4 && it[0] == "ip" && it[1] == "address" && it[2].contains('.') }
                    ?.let { header.removePrefix("interface ").trim() to it[2] }
            }
            val targetIp = ifAddrs.firstOrNull { it.first.startsWith("Loopback", ignoreCase = true) }?.second
                ?: ifAddrs.firstOrNull()?.second
                ?: continue
            val serverIps = ifAddrs.map { it.second }.toSet()
            for ((_, body) in dhcpBlocks) {
                val netLine = body.map { it.trim().split(space) }
                    .firstOrNull { it.size >= 3 && it[0] == "network" && it[1].contains('.') && it[2].contains('.') }
                    ?: continue
                val m = num(netLine[2]) and 0xFFFFFFFFL
                val n = (num(netLine[1]) and m) and 0xFFFFFFFFL
                pools.add(PoolInfo(d, n, m, targetIp, serverIps))
            }
        }
        if (pools.isEmpty()) return

        // Find subnets that currently have DHCP or unaddressed/APIPA end hosts needing a lease
        val needyHostSegments = cli.net.devices
            .filter { (it.type == "Pc" || it.type == "Server") && it.power && (it.dhcp || it.ip.isNullOrBlank() || it.ip.startsWith("169.254.")) }
            .flatMap { h -> PingEngine.segmentGatewayOptions(cli.net, h.name) }
            .map { (gwIp, gwMask) ->
                val m = num(gwMask) and 0xFFFFFFFFL
                ((num(gwIp) and m) and 0xFFFFFFFFL) to m
            }.toSet()

        if (needyHostSegments.isEmpty()) return

        for (d in cli.net.devices.filter { it.power && isL3Device(it) }) {
            for ((header, body) in cli.blocks(d, "interface ")) {
                if ("shutdown" in body) continue
                val a = body.map { it.trim().split(space) }
                    .firstOrNull { it.size >= 4 && it[0] == "ip" && it[1] == "address" && it[2].contains('.') && it[3].contains('.') }
                    ?: continue
                val m = num(a[3]) and 0xFFFFFFFFL
                val n = (num(a[2]) and m) and 0xFFFFFFFFL
                if ((n to m) !in needyHostSegments) continue
                val matchingPool = pools.firstOrNull { it.net == n && it.mask == m && it.dev.name != d.name } ?: continue
                val existingHelpers = body.filter { it.startsWith("ip helper-address ") }
                    .map { it.substringAfter("ip helper-address ").trim() }
                if (existingHelpers.any { it in matchingPool.serverIps }) continue
                for (badHelper in existingHelpers) {
                    if (badHelper !in allActiveDeviceIps) {
                        fix(d.name, arrayOf(header, "no ip helper-address $badHelper"))
                    }
                }
                fix(d.name, arrayOf(header, "ip helper-address ${matchingPool.relayTargetIp}"))
            }
        }
    }

    private fun repairEigrpAsMismatch(
        cli: PtCli,
        reportedDev: PtNetDevice,
        what: String,
        fix: (String, Array<out String>) -> Unit
    ) {
        val m = Regex("EIGRP AS (\\d+) and (\\d+)").find(what)?.groupValues ?: return
        val asA = m[1].toIntOrNull() ?: return
        val asB = m[2].toIntOrNull() ?: return
        if (asA == asB) return

        val asCounts = mutableMapOf<Int, Int>()
        val devAsMap = mutableMapOf<String, Int>()
        for (dev in cli.net.devices) {
            if (!isL3Device(dev)) continue
            val block = cli.blocks(dev, "router eigrp").firstOrNull() ?: continue
            val id = block.first.removePrefix("router eigrp ").trim().toIntOrNull() ?: continue
            devAsMap[dev.name] = id
            asCounts[id] = (asCounts[id] ?: 0) + 1
        }
        val countA = asCounts[asA] ?: 0
        val countB = asCounts[asB] ?: 0
        val reportedAs = devAsMap[reportedDev.name] ?: return

        val targetAs = when {
            countA > countB -> asA
            countB > countA -> asB
            else -> if (reportedAs == asA) asB else asA
        }
        if (reportedAs == targetAs) {
            // Find the other connected device using the losing AS
            val losingAs = if (targetAs == asA) asB else asA
            val other = cli.net.devices.firstOrNull { devAsMap[it.name] == losingAs } ?: return
            rewriteEigrpAs(cli, other, losingAs, targetAs, fix)
        } else {
            rewriteEigrpAs(cli, reportedDev, reportedAs, targetAs, fix)
        }
    }

    private fun rewriteEigrpAs(
        cli: PtCli,
        dev: PtNetDevice,
        oldAs: Int,
        newAs: Int,
        fix: (String, Array<out String>) -> Unit
    ) {
        val oldBlock = cli.blocks(dev, "router eigrp $oldAs").firstOrNull() ?: return
        val bodyLines = oldBlock.second.filter { it.isNotBlank() }
        fix(dev.name, arrayOf("no router eigrp $oldAs"))
        fix(dev.name, (listOf("router eigrp $newAs") + bodyLines).toTypedArray())
    }

    private fun repairOspfAreaMismatch(
        cli: PtCli,
        reportedDev: PtNetDevice,
        what: String,
        fix: (String, Array<out String>) -> Unit
    ) {
        val m = Regex("OSPF areas (\\S+) and (\\S+)").find(what)?.groupValues ?: return
        val areaA = m[1]
        val areaB = m[2]
        if (areaA == areaB) return

        // Count global OSPF network area occurrences across all routers/L3 switches
        val areaCounts = mutableMapOf<String, Int>()
        for (dev in cli.net.devices) {
            if (!isL3Device(dev)) continue
            for ((_, body) in cli.blocks(dev, "router ospf")) {
                for (line in body) {
                    val t = line.trim().split(Regex("\\s+"))
                    if (t.size >= 5 && t[0] == "network" && t[3] == "area") {
                        areaCounts[t[4]] = (areaCounts[t[4]] ?: 0) + 1
                    }
                }
            }
            for ((_, body) in cli.blocks(dev, "interface ")) {
                val ifArea = body.firstOrNull { it.trim().startsWith("ip ospf ") && " area " in it }
                    ?.substringAfter(" area ")?.trim()
                if (!ifArea.isNullOrBlank()) areaCounts[ifArea] = (areaCounts[ifArea] ?: 0) + 1
            }
        }

        val cA = areaCounts[areaA] ?: 0
        val cB = areaCounts[areaB] ?: 0
        val targetArea = when {
            cA > cB -> areaA
            cB > cA -> areaB
            areaA == "0" -> "0"
            areaB == "0" -> "0"
            else -> if ((areaA.toIntOrNull() ?: Int.MAX_VALUE) <= (areaB.toIntOrNull() ?: Int.MAX_VALUE)) areaA else areaB
        }
        val wrongArea = if (targetArea == areaA) areaB else areaA

        // Update matching network statements / interface ospf area on devices holding wrongArea ONLY where they have no other peer expecting wrongArea?
        // Safer: find devices participating in wrongArea and flip ONLY statements/interfaces sharing a link with a peer in targetArea.
        val space = Regex("\\s+")
        val l3s = cli.net.devices.filter { isL3Device(it) && cli.blocks(it, "router ospf").isNotEmpty() }
        data class OspfIf(val dev: PtNetDevice, val ifHeader: String, val ip: String, val mask: String, val area: String?, val routerHdr: String?, val netLine: String?)

        val allOspfIfs = mutableListOf<OspfIf>()
        for (dev in l3s) {
            val rBlock = cli.blocks(dev, "router ospf").firstOrNull()
            val rHdr = rBlock?.first
            val netLines = rBlock?.second?.filter { it.startsWith("network ") && " area " in it }.orEmpty()
            for ((ifHdr, ifBody) in cli.blocks(dev, "interface ")) {
                if ("shutdown" in ifBody) continue
                val a = ifBody.map { it.trim().split(space) }.firstOrNull { it.size >= 4 && it[0] == "ip" && it[1] == "address" && it[2].contains('.') }
                    ?: continue
                val ifOspfArea = ifBody.firstOrNull { it.startsWith("ip ospf ") && " area " in it }
                    ?.substringAfter(" area ")?.trim()
                var matchedNetLine: String? = null
                var matchedNetArea: String? = null
                for (nl in netLines) {
                    val t = nl.split(space)
                    if (t.size >= 5 && t[2].contains('.')) {
                        val keep = num(t[2]) xor 0xFFFFFFFFL
                        if ((num(a[2]) and keep) == (num(t[1]) and keep)) {
                            matchedNetLine = nl
                            matchedNetArea = t[4]
                            break
                        }
                    }
                }
                val area = ifOspfArea ?: matchedNetArea
                if (area != null) {
                    allOspfIfs.add(OspfIf(dev, ifHdr, a[2], a[3], area, rHdr, if (ifOspfArea != null) null else matchedNetLine))
                }
            }
        }

        // Find any OSPF interface with wrongArea on the same subnet as an OSPF interface with targetArea
        val wrongEnds = allOspfIfs.filter { w ->
            w.area == wrongArea && allOspfIfs.any { peer ->
                peer.dev.name != w.dev.name && peer.area == targetArea &&
                    w.mask == peer.mask && (num(w.ip) and num(w.mask)) == (num(peer.ip) and num(peer.mask))
            }
        }
        val toFix = wrongEnds.firstOrNull { it.dev.name == reportedDev.name } ?: wrongEnds.firstOrNull() ?: return
        if (toFix.netLine != null && toFix.routerHdr != null) {
            val t = toFix.netLine.split(space)
            val updatedNetLine = "network ${t[1]} ${t[2]} area $targetArea"
            fix(toFix.dev.name, arrayOf(toFix.routerHdr, "no ${toFix.netLine}", updatedNetLine))
        } else {
            val pid = cli.blocks(toFix.dev, "router ospf").firstOrNull()?.first?.substringAfter("router ospf ")?.trim() ?: "1"
            fix(toFix.dev.name, arrayOf(toFix.ifHeader, "no ip ospf $pid area $wrongArea", "ip ospf $pid area $targetArea"))
        }
    }

    private fun repairGatewaySubnet(
        net: PtNet,
        host: PtNetDevice,
        fix: (String, Array<out String>) -> Unit
    ) {
        val ip = host.ip ?: return
        val mask = host.mask ?: return
        val maskNum = num(mask)
        val gwOpts = PingEngine.segmentGatewayOptions(net, host.name)
        if (gwOpts.size == 1) {
            val (segGw, segMask) = gwOpts[0]
            val segMaskNum = num(segMask)
            if ((num(ip) and segMaskNum) == (num(segGw) and segMaskNum) && mask == segMask) {
                if (host.gw != segGw) fix(host.name, arrayOf("ipconfig $ip $segMask $segGw"))
                return
            }
            // Host IP or mask didn't match the segment's real router gateway — reassign IP/mask/gw to segment
            val suggested = PingEngine.suggestHostIpConfig(net, host.name)
            if (suggested != null) {
                val gwPart = suggested.third.takeIf { it.isNotBlank() } ?: "none"
                fix(host.name, arrayOf("ipconfig ${suggested.first} ${suggested.second} $gwPart"))
            }
            return
        }
        val matchingGws = gwOpts.filter { (segGw, segMask) ->
            (num(ip) and num(segMask)) == (num(segGw) and num(segMask)) && num(segMask) == maskNum
        }.map { it.first }.distinct()
        if (matchingGws.size == 1 && host.gw != matchingGws[0]) {
            fix(host.name, arrayOf("ipconfig $ip $mask ${matchingGws[0]}"))
        }
    }

    /** Fills routing gaps: missing network statements, ASBR redistribution, or static routes on routers with no protocol. */
    private fun completeRouting(cli: PtCli, bestEffort: Boolean, fix: (String, Array<out String>) -> Unit) {
        if (PingEngine.diagnose(cli.net, bestEffort).any { it.code == "SUBNET_MISMATCH" || it.code == "DUPLICATE_IP" }) return
        val routers = cli.net.devices.filter { it.power && isL3Device(it) }
        if (routers.size !in 2..64) return
        val space = Regex("\\s+")
        val ifs = routers.associate { r ->
            val ifBlocks = cli.blocks(r, "interface ")
            val downParents = ifBlocks.mapNotNull { (header, body) ->
                val n = header.removePrefix("interface ").trim()
                if ('.' !in n && "shutdown" in body) normIf(n) else null
            }.toSet()
            r.name to ifBlocks.mapNotNull { (header, body) ->
                val n = header.removePrefix("interface ").trim()
                val parentDown = '.' in n && normIf(n.substringBefore('.')) in downParents
                val a = body.map { it.trim().split(space) }
                    .firstOrNull { it.size >= 4 && it[0] == "ip" && it[1] == "address" && it[2].first().isDigit() }
                if (a == null || body.any { it.trim() == "shutdown" } || parentDown) null
                else Addr(r.name, header, a[2], a[3])
            }
        }
        fun netOf(a: Addr) = num(a.ip) and num(a.mask)
        fun classful(ip: Long) = ip and when {
            (ip shr 24) < 128 -> 0xFF000000L
            (ip shr 24) < 192 -> 0xFFFF0000L
            else -> 0xFFFFFF00L
        }
        val devProtos = routers.associate { r ->
            r.name to listOf("ospf", "eigrp", "rip").filter { cli.blocks(r, "router $it").isNotEmpty() }
        }

        for (r in routers) {
            val own = ifs[r.name].orEmpty()
            val protos = devProtos[r.name].orEmpty()
            if (protos.isNotEmpty()) {
                // Mutual redistribution on ASBRs running multiple routing protocols
                if (protos.size >= 2) {
                    for (p1 in protos) {
                        val (hdr1, body1) = cli.blocks(r, "router $p1").firstOrNull() ?: continue
                        for (p2 in protos) {
                            if (p1 == p2) continue
                            if (body1.any { it.startsWith("redistribute $p2") }) continue
                            val id2 = cli.blocks(r, "router $p2").firstOrNull()?.first
                                ?.removePrefix("router $p2")?.trim().orEmpty()
                            val idPart = if (p2 != "rip" && id2.isNotEmpty()) " $id2" else ""
                            val cmd = when (p1) {
                                "ospf" -> "redistribute $p2$idPart subnets"
                                "eigrp" -> "redistribute $p2$idPart metric 10000 100 255 1 1500"
                                else -> "redistribute $p2$idPart metric 1"
                            }
                            fix(r.name, arrayOf(hdr1, cmd))
                        }
                    }
                }

                // Leave any link toward a static default route (the ISP side) out of dynamic routing
                val defaultRoutes = r.config.map { it.trim().split(space) }
                    .filter { it.size >= 5 && it[0] == "ip" && it[1] == "route" && it[2] == "0.0.0.0" }
                val exits = defaultRoutes.filter { it[4].first().isDigit() }.map { num(it[4]) }
                val exitIfs = defaultRoutes.filter { !it[4].first().isDigit() }.map { normIf(it[4]) }.toSet()

                for (proto in protos) {
                    val (header, body) = cli.blocks(r, "router $proto").first()
                    val entries = body.map { it.trim().split(space) }.filter { it.size >= 2 && it[0] == "network" }
                    var areas = entries.filter { it.size >= 5 }.map { it[4] }.distinct()
                    if (proto == "ospf" && areas.isEmpty()) {
                        // Infer area from OSPF peers on connected subnets (prefer backbone 0 if ambiguous)
                        val peerAreas = mutableSetOf<String>()
                        for (a in own) {
                            for ((other, otherList) in ifs) {
                                if (other == r.name || "ospf" !in devProtos[other].orEmpty()) continue
                                if (otherList.none { it.mask == a.mask && netOf(it) == netOf(a) }) continue
                                val otherDev = routers.firstOrNull { it.name == other } ?: continue
                                cli.blocks(otherDev, "router ospf").firstOrNull()?.second.orEmpty()
                                    .filter { it.startsWith("network ") && " area " in it }
                                    .forEach { nl -> peerAreas.add(nl.substringAfter(" area ").trim()) }
                            }
                        }
                        if (peerAreas.size == 1) areas = listOf(peerAreas.first())
                        else if ("0" in peerAreas) areas = listOf("0")
                    }

                    val pid = header.removePrefix("router $proto ").trim()
                    val ifaceHasOspfArea = cli.blocks(r, "interface ").associate { (ifHdr, ifBody) ->
                        ifHdr to ifBody.any { it.startsWith("ip ospf $pid area ") }
                    }

                    for (a in own) {
                        if (exits.any { (it and num(a.mask)) == netOf(a) }) continue
                        if (normIf(a.header.removePrefix("interface ")) in exitIfs) continue
                        if (proto == "ospf" && ifaceHasOspfArea[a.header] == true) continue
                        val known = entries.any { t ->
                            if (t.size >= 3 && '.' in t[2]) num(t[1]) == (num(a.ip) and (num(t[2]) xor 0xFFFFFFFFL))
                            else num(t[1]) == classful(num(a.ip))
                        }
                        if (known) continue

                        if (protos.size > 1) {
                            // On an ASBR, don't advertise an interface belonging exclusively to a peer of another protocol
                            val peerProtos = ifs.entries.flatMap { (other, otherList) ->
                                if (other == r.name) emptyList()
                                else if (otherList.any { it.mask == a.mask && netOf(it) == netOf(a) }) devProtos[other].orEmpty()
                                else emptyList()
                            }.distinct()
                            val belongsOnlyToOther = peerProtos.isNotEmpty() && proto !in peerProtos && peerProtos.any { it in protos }
                            if (belongsOnlyToOther) continue
                            // For stub networks on an ASBR already covered by one of our other protocols, avoid duplicate injection
                            val alreadyInOtherProto = protos.any { otherP ->
                                otherP != proto && cli.blocks(r, "router $otherP").firstOrNull()?.second.orEmpty()
                                    .map { it.trim().split(space) }
                                    .filter { it.size >= 2 && it[0] == "network" }
                                    .any { t ->
                                        if (t.size >= 3 && '.' in t[2]) num(t[1]) == (num(a.ip) and (num(t[2]) xor 0xFFFFFFFFL))
                                        else num(t[1]) == classful(num(a.ip))
                                    }
                            }
                            if (alreadyInOtherProto) continue
                        }

                        val net = dotted(netOf(a))
                        val wild = dotted(num(a.mask) xor 0xFFFFFFFFL)
                        when (proto) {
                            "ospf" -> if (areas.size == 1) fix(r.name, arrayOf(header, "network $net $wild area ${areas[0]}"))
                            "eigrp" -> fix(r.name, arrayOf(header, "network $net $wild"))
                            else -> fix(r.name, arrayOf(header, "network ${dotted(classful(num(a.ip)))}"))
                        }
                    }
                }
            } else {
                // Breadth-first walk over L3 devices that share a subnet; install next-hop static routes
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

    private fun why(net: PtNet, issue: DiagnoseIssue): String {
        val code = issue.code
        return when (code) {
            "NO_IP" -> {
                val emptyWlc = PingEngine.emptyWlcBlocker(net, issue.device)
                when {
                    emptyWlc != null ->
                        "Auto Fix cannot do this fix yet: Wireless LAN Controller $emptyWlc has no WLAN (SSID and VLAN) configured, so wireless clients cannot receive a safe address."
                    PingEngine.segmentGatewayOptions(net, issue.device).size > 1 ->
                        "Auto Fix cannot do this fix yet: Multiple different gateway subnets exist on ${issue.device}'s segment, so the right address cannot be chosen without guessing."
                    else ->
                        "Auto Fix cannot do this fix yet: No active gateway, DHCP pool/relay, or address plan exists for ${issue.device}'s segment."
                }
            }
            "SUBNET_MISMATCH" ->
                "Auto Fix cannot do this fix yet: Neither end has an unambiguous routing/address anchor, or the shared subnet has no free host IP available."
            "DUPLICATE_IP" ->
                "Auto Fix cannot do this fix yet: No free IP remains in this subnet, or this interface cannot be reassigned safely."
            "GATEWAY_UNKNOWN" ->
                "Auto Fix cannot do this fix yet: Multiple routers or conflicting hosts make it unclear which router owns the gateway address."
            "GATEWAY_SUBNET" ->
                "Auto Fix cannot do this fix yet: ${issue.device}'s segment has no single unambiguous router gateway to align with."
            "NATIVE_VLAN_MISMATCH" ->
                "Auto Fix cannot do this fix yet: Both trunk ports use different non-default native VLANs with no clear majority across other trunks."
            "VLAN_MISMATCH" ->
                "Auto Fix cannot do this fix yet: Hosts are in different VLANs with no router/L3 switch present to route between them."
            "ACL_IN", "ACL_OUT" ->
                "Auto Fix cannot do this fix yet: Security ACL rules intentionally block packets and will not be deleted automatically."
            "ASA_SEC_LEVEL", "ASA_NO_INSPECT_ICMP", "ASA_ACL_IN", "ASA_ACL_OUT" ->
                "Auto Fix cannot do this fix yet: Firewall security policy rules must be reviewed manually."
            "NO_CABLE" ->
                "Auto Fix cannot do this fix yet: No free switch, wireless router, or access point port is available to connect ${issue.device}."
            "UNSUPPORTED" ->
                "Auto Fix cannot do this fix yet: This Cisco IOS command is not simulated (turn on Best-Effort Mode to skip it)."
            else ->
                "Auto Fix cannot do this fix yet: No safe unambiguous automatic command applies cleanly to this issue."
        }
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

        val matchingSegmentIps = l3Attachments.flatMap { (r, _) ->
            configuredIps(r).map { it.second }
        }.filter { (num(it) and maskNum) == (num(ip) and maskNum) }.distinct()
        if (matchingSegmentIps.size == 1 && !host.dhcp && host.gw != matchingSegmentIps[0]) {
            fix(host.name, arrayOf("ipconfig $ip $mask ${matchingSegmentIps[0]}"))
            return
        }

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
            dev.ip?.takeIf { it.isNotBlank() && !it.startsWith("169.254.") }?.let(::add)
            dev.gw?.takeIf { it.isNotBlank() }?.let(::add)
            for (raw in dev.config) {
                val parts = raw.trim().split(Regex("\\s+"))
                if (parts.size >= 3 && parts[0] == "ip" && parts[1] == "address" && parts[2].contains('.')) {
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
