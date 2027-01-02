package com.example.packettracer

/** Fills empty ports from the addressing plan drawn on the map: subnet notes and ".N" labels. */
object AddressPlan {
    private class Subnet(val net: Long, val mask: Long, val x: Float, val y: Float, val text: String)
    private class Label(val host: Long, val x: Float, val y: Float)
    private data class End(val device: String, val port: String, val peer: String)

    private fun num(ip: String) = ip.split('.').fold(0L) { a, p -> a * 256 + p.toLong() }
    private fun dotted(n: Long) = listOf(24, 16, 8, 0).joinToString(".") { ((n shr it) and 255).toString() }
    private fun d2(ax: Float, ay: Float, bx: Float, by: Float) = (ax - bx) * (ax - bx) + (ay - by) * (ay - by)

    fun apply(doc: PtDocument, cli: PtCli): List<String> {
        val subnetRegex = Regex("(\\d{1,3}(?:\\.\\d{1,3}){3})\\s+(255(?:\\.\\d{1,3}){3})")
        val cidrRegex = Regex("(\\d{1,3}(?:\\.\\d{1,3}){3})/(\\d{1,2})(?!\\d)")
        fun cidrMask(prefix: Int): Long = if (prefix <= 0) 0L else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
        val subnets = doc.notes.mapNotNull { n ->
            subnetRegex.find(n.text)?.let {
                Subnet(num(it.groupValues[1]), num(it.groupValues[2]), n.x, n.y, n.text)
            } ?: cidrRegex.find(n.text)?.let { m ->
                val p = m.groupValues[2].toIntOrNull()
                if (p != null && p in 8..30) Subnet(num(m.groupValues[1]), cidrMask(p), n.x, n.y, n.text) else null
            }
        }
        val labels = doc.notes.mapNotNull { n ->
            Regex("^\\s*\\.(\\d{1,3})\\s*$").find(n.text)?.let { Label(it.groupValues[1].toLong(), n.x, n.y) }
        }
        if (subnets.isEmpty() || labels.isEmpty()) return emptyList()

        val net = cli.net
        val type = net.devices.associate { it.name to it.type }
        val pos = doc.devices.associate { it.name to (it.x to it.y) }

        // A segment is everything joined through switches
        val parent = mutableMapOf<String, String>()
        fun find(k: String): String = parent[k]?.let { if (it == k) k else find(it) } ?: k
        fun key(d: String, p: String) = if (type[d] == "Switch") d else "$d|$p"
        val ends = mutableListOf<End>()
        for (l in net.links) {
            val a = find(key(l.a, l.aPort))
            val b = find(key(l.b, l.bPort))
            if (a != b) parent[a] = b
            if (type[l.a] != "Switch") ends.add(End(l.a, l.aPort, l.b))
            if (type[l.b] != "Switch") ends.add(End(l.b, l.bPort, l.a))
        }
        val segments = ends.groupBy { find(key(it.device, it.port)) }.values.toList()

        // A note naming every device of a segment wins, then the nearest note
        fun cost(seg: List<End>, s: Subnet): Float {
            if (seg.all { Regex("\\b" + Regex.escape(it.device) + "\\b").containsMatchIn(s.text) }) return -1f
            val points = seg.mapNotNull { pos[it.device] }
            if (points.isEmpty()) return Float.MAX_VALUE
            return d2(points.map { it.first }.average().toFloat(), points.map { it.second }.average().toFloat(), s.x, s.y)
        }
        val chosen = mutableMapOf<Int, Subnet>()
        val pairs = segments.indices.flatMap { i -> subnets.map { Triple(cost(segments[i], it), i, it) } }
        for ((_, i, s) in pairs.sortedBy { it.first }) {
            if (i !in chosen && s !in chosen.values) chosen[i] = s
        }

        // Each port takes the closest label whose number fits its subnet
        class Match(val distance: Float, val end: End, val label: Label, val ip: Long, val mask: Long)
        val matches = mutableListOf<Match>()
        for ((i, s) in chosen) {
            val low = s.net and s.mask
            val high = low or (s.mask xor 0xFFFFFFFFL)
            for (end in segments[i]) {
                val from = pos[end.device] ?: continue
                val to = pos[end.peer] ?: continue
                val px = from.first + (to.first - from.first) * 0.2f
                val py = from.second + (to.second - from.second) * 0.2f
                for (label in labels) {
                    val ip = (low and 0xFFFFFF00L) + label.host
                    if (ip > low && ip < high) matches.add(Match(d2(px, py, label.x, label.y), end, label, ip, s.mask))
                }
            }
        }
        val assigned = mutableMapOf<End, Match>()
        val used = mutableSetOf<Label>()
        for (m in matches.sortedBy { it.distance }) {
            if (m.end !in assigned && m.label !in used) { assigned[m.end] = m; used.add(m.label) }
        }

        val changes = mutableListOf<String>()
        fun run(device: String, commands: List<String>) {
            val before = cli.net
            cli.fix(device, commands)
            if (cli.net != before) changes.add("$device: ${commands.joinToString(" > ")}")
        }
        val routers = assigned.filterKeys { type[it.device] == "Router" }
        for ((end, m) in routers) {
            val lines = cli.blocks(cli.device(end.device), "interface ${end.port}").firstOrNull()?.second.orEmpty()
            if (lines.any { it.startsWith("ip address ") }) continue
            run(end.device, listOf("interface ${end.port}", "ip address ${dotted(m.ip)} ${dotted(m.mask)}", "no shutdown"))
        }
        for ((end, m) in assigned) {
            if (type[end.device] == "Router" || cli.device(end.device).ip?.isNotBlank() == true) continue
            val segment = find(key(end.device, end.port))
            val gateway = routers.entries.firstOrNull { find(key(it.key.device, it.key.port)) == segment }?.value
            run(end.device, listOf("ipconfig ${dotted(m.ip)} ${dotted(m.mask)}" + (gateway?.let { " " + dotted(it.ip) } ?: "")))
        }

        // Add OSPF only when the notes ask for it and no router runs a routing protocol yet
        val wantsOspf = doc.notes.any { it.text.contains("ospf", true) }
        val hasRouting = cli.net.devices.any { d -> d.config.any { it.startsWith("router ") } }
        if (wantsOspf && !hasRouting && changes.isNotEmpty()) {
            for ((router, list) in routers.entries.groupBy { it.key.device }) {
                val networks = list.map { (_, m) ->
                    "network ${dotted(m.ip and m.mask)} ${dotted(m.mask xor 0xFFFFFFFFL)} area 0"
                }
                run(router, listOf("router ospf 1") + networks)
            }
        }
        return changes
    }
}
