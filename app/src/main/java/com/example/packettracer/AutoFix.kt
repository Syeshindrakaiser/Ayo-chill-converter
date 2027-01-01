package com.example.packettracer

/** Fix, reload, re-check, repeat. Only repairs that follow from the network itself; no guessing. */
object AutoFix {
    data class Result(val net: PtNet, val changes: List<String>)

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
                val ends = Regex("between (.+) (\\S+) and (.+) (\\S+?)(?: is not.*)?$").find(issue.what)?.groupValues ?: continue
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
                    val areas = router.second.filter { it.startsWith("network ") && " area " in it }.map { it.substringAfter(" area ") }.distinct()
                    when (proto) {
                        "ospf" -> if (areas.size == 1) fix(d.name, router.first, "network $net $wild area ${areas[0]}")
                        "eigrp" -> fix(d.name, router.first, "network $net $wild")
                        "rip" -> fix(d.name, router.first, "network $net")
                    }
                }
            }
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
        return Result(cli.net, changes)
    }
}
