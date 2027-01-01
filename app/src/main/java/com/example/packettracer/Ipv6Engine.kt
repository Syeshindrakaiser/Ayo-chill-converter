package com.example.packettracer

import java.util.ArrayDeque

/** Compact 128-bit IPv6 address represented as two unsigned 64-bit longs (hi = upper 64 bits, lo = lower 64 bits). */
data class Ipv6Address(val hi: Long, val lo: Long) {

    fun isUnspecified(): Boolean = hi == 0L && lo == 0L

    fun isLinkLocal(): Boolean = (hi and 0xFFC0_0000_0000_0000UL.toLong()) == 0xFE80_0000_0000_0000UL.toLong()

    fun prefixMatches(other: Ipv6Address, prefixLen: Int): Boolean {
        val len = prefixLen.coerceIn(0, 128)
        if (len == 0) return true
        if (len <= 64) {
            val mask = if (len == 64) -1L else (-1L shl (64 - len))
            return (hi and mask) == (other.hi and mask)
        }
        if (hi != other.hi) return false
        val lowBits = len - 64
        val mask = if (lowBits == 64) -1L else (-1L shl (64 - lowBits))
        return (lo and mask) == (other.lo and mask)
    }

    fun toCompressedString(): String {
        val g = IntArray(8)
        for (i in 0..3) {
            g[i] = ((hi ushr ((3 - i) * 16)) and 0xFFFFL).toInt()
            g[i + 4] = ((lo ushr ((3 - i) * 16)) and 0xFFFFL).toInt()
        }
        // Find longest run of zeros (length >= 2)
        var bestStart = -1
        var bestLen = 0
        var curStart = -1
        var curLen = 0
        for (i in 0..7) {
            if (g[i] == 0) {
                if (curStart == -1) curStart = i
                curLen++
                if (curLen > bestLen) {
                    bestStart = curStart
                    bestLen = curLen
                }
            } else {
                curStart = -1
                curLen = 0
            }
        }
        if (bestLen < 2) bestStart = -1
        val sb = StringBuilder()
        var i = 0
        while (i < 8) {
            if (i == bestStart) {
                sb.append("::")
                i += bestLen
                continue
            }
            if (sb.isNotEmpty() && sb.last() != ':') sb.append(':')
            sb.append(g[i].toString(16))
            i++
        }
        return sb.toString()
    }

    companion object {
        fun parse(raw: String?): Ipv6Address? {
            if (raw.isNullOrBlank()) return null
            val s = raw.trim().substringBefore('%').substringBefore('/').lowercase()
            if (s.isEmpty() || !s.contains(':')) return null
            if (s.contains(":::")) return null
            val doubleColonCount = s.windowed(2).count { it == "::" }
            if (doubleColonCount > 1) return null

            val groups = if (doubleColonCount == 1) {
                val leftStr = s.substringBefore("::")
                val rightStr = s.substringAfter("::")
                val left = if (leftStr.isEmpty()) emptyList() else leftStr.split(':')
                val right = if (rightStr.isEmpty()) emptyList() else rightStr.split(':')
                val missing = 8 - (left.size + right.size)
                if (missing < 0) return null
                left + List(missing) { "0" } + right
            } else {
                val parts = s.split(':')
                if (parts.size != 8) return null
                parts
            }
            if (groups.size != 8) return null
            val vals = LongArray(8)
            for (i in 0..7) {
                val g = groups[i]
                if (g.isEmpty() || g.length > 4) return null
                val parsed = g.toLongOrNull(16) ?: return null
                if (parsed !in 0..0xFFFFL) return null
                vals[i] = parsed
            }
            val hi = (vals[0] shl 48) or (vals[1] shl 32) or (vals[2] shl 16) or vals[3]
            val lo = (vals[4] shl 48) or (vals[5] shl 32) or (vals[6] shl 16) or vals[7]
            return Ipv6Address(hi, lo)
        }

        fun parsePrefix(raw: String?): Pair<Ipv6Address, Int>? {
            if (raw.isNullOrBlank() || !raw.contains('/')) return null
            val addrPart = raw.substringBefore('/').trim()
            val lenPart = raw.substringAfter('/').trim().toIntOrNull() ?: return null
            if (lenPart !in 0..128) return null
            val addr = parse(addrPart) ?: return null
            return addr to lenPart
        }

        /** Builds an IPv6 address from a /64 prefix and a 48-bit MAC address using RFC 4291 EUI-64. */
        fun applyEui64(prefix: Ipv6Address, mac: String?): Ipv6Address? {
            if (mac.isNullOrBlank()) return null
            val hex = mac.filter { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }
            if (hex.length != 12) return null
            val bytes = IntArray(6) { idx -> hex.substring(idx * 2, idx * 2 + 2).toInt(16) }
            bytes[0] = bytes[0] xor 0x02
            val iid = (bytes[0].toLong() shl 56) or
                (bytes[1].toLong() shl 48) or
                (bytes[2].toLong() shl 40) or
                (0xFFL shl 32) or
                (0xFEL shl 24) or
                (bytes[3].toLong() shl 16) or
                (bytes[4].toLong() shl 8) or
                bytes[5].toLong()
            return Ipv6Address(prefix.hi, iid)
        }
    }
}

/**
 * Converged-state IPv6 ping engine supporting:
 * - `ipv6 unicast-routing`
 * - `ipv6 address <addr>/<len> [eui-64]` and `link-local`
 * - `ipv6 route <prefix>/<len> <next-hop | exit-if> [AD]` including floating static routes
 * - Host IPv6 settings imported from XML `<PORT>` `IPV6_*` tags
 * - L2 VLAN access/trunk reachability and full echo + echo-reply verification
 */
object Ipv6Engine {

    private val WS_START = Regex("^\\s")
    private val WS_SPLIT = Regex("\\s+")
    private val IFACE_RE = Regex("^interface (\\S+)", RegexOption.IGNORE_CASE)
    private val IPV6_ADDR_RE = Regex("^ipv6\\s+address\\s+(\\S+)(?:\\s+(eui-64|link-local))?", RegexOption.IGNORE_CASE)
    private val IPV6_ROUTE_RE = Regex("^ipv6\\s+route\\s+(\\S+)\\s+(\\S+)(?:\\s+(\\S+))?(?:\\s+(\\d+))?", RegexOption.IGNORE_CASE)
    private val SW_MODE_RE = Regex("^switchport mode (access|trunk)", RegexOption.IGNORE_CASE)
    private val SW_ACCESS_RE = Regex("^switchport access vlan (\\d+)", RegexOption.IGNORE_CASE)
    private val SW_NATIVE_RE = Regex("^switchport trunk native vlan (\\d+)", RegexOption.IGNORE_CASE)
    private val DOT1Q_RE = Regex("^encapsulation dot1[qQ] (\\d+)( native)?", RegexOption.IGNORE_CASE)

    fun isIpv6(raw: String?): Boolean = Ipv6Address.parse(raw) != null

    /** Derives the effective IPv6 address for a configured `ipv6 address` line (including EUI-64). */
    fun deriveAddress(addrWithPrefix: String, modifier: String?, mac: String?): Pair<Ipv6Address, Int>? {
        val mod = modifier?.lowercase()
        if (mod == "link-local") {
            val addr = Ipv6Address.parse(addrWithPrefix) ?: return null
            return addr to 64
        }
        val (addr, len) = Ipv6Address.parsePrefix(addrWithPrefix) ?: return null
        return if (mod == "eui-64") {
            val eui = Ipv6Address.applyEui64(addr, mac) ?: return null
            eui to len
        } else {
            addr to len
        }
    }

    private data class V6If(
        val name: String,
        var down: Boolean = false,
        var addr: Ipv6Address? = null,
        var prefixLen: Int = 64,
        var linkLocal: Ipv6Address? = null,
        var mode: String? = null,
        var access: Int = 1,
        var native: Int = 1,
        var tag: Int? = null,
        var isNative: Boolean = false
    )

    private data class V6Static(
        val prefix: Ipv6Address,
        val prefixLen: Int,
        val via: Ipv6Address?,
        val exit: String?,
        val ad: Int,
        val line: String
    )

    private data class V6Dev(
        val name: String,
        val type: String,
        val power: Boolean,
        val hostAddr: Ipv6Address?,
        val hostPrefixLen: Int,
        val hostGw: Ipv6Address?,
        val hasUnicastRouting: Boolean,
        val ifs: List<V6If>,
        val statics: List<V6Static>
    )

    private data class V6SegHit(val d: V6Dev, val ifc: V6If)

    private data class V6RouteCandidate(
        val prefix: Ipv6Address,
        val prefixLen: Int,
        val ad: Int,
        val out: V6If,
        val via: Ipv6Address?,
        val connected: Boolean,
        val nextDev: V6Dev?,
        val nextIf: V6If?,
        val line: String
    )

    private fun normIf(raw: String): String {
        val s = raw.trim().lowercase().replace(" ", "")
        return when {
            s.startsWith("tengigabitethernet") -> "te" + s.removePrefix("tengigabitethernet")
            s.startsWith("gigabitethernet") -> "gi" + s.removePrefix("gigabitethernet")
            s.startsWith("fastethernet") -> "fa" + s.removePrefix("fastethernet")
            s.startsWith("ethernet") -> "eth" + s.removePrefix("ethernet")
            s.startsWith("serial") -> "se" + s.removePrefix("serial")
            s.startsWith("loopback") -> "lo" + s.removePrefix("loopback")
            s.startsWith("vlan") -> "vlan" + s.removePrefix("vlan")
            s.startsWith("gig") -> "gi" + s.removePrefix("gig")
            s.startsWith("fast") -> "fa" + s.removePrefix("fast")
            else -> s
        }
    }

    private fun phys(name: String): String = name.substringBefore('.')
    private fun isSvi(name: String): Boolean = name.startsWith("Vlan", ignoreCase = true)
    private fun isLoopback(name: String): Boolean = name.startsWith("Loopback", ignoreCase = true)
    private fun sviVlanId(name: String): Int? = if (isSvi(name)) name.substring(4).trim().toIntOrNull() else null

    private fun parseDev(d: PtNetDevice): V6Dev {
        var unicastRouting = false
        val ifs = mutableListOf<V6If>()
        val statics = mutableListOf<V6Static>()
        var cur: V6If? = null
        var macIdx = 0

        for (raw in d.config) {
            val l = raw.trim()
            if (l.isEmpty()) continue
            if (!WS_START.containsMatchIn(raw)) cur = null
            if (l.equals("ipv6 unicast-routing", ignoreCase = true)) {
                unicastRouting = true
                continue
            }
            if (l.equals("no ipv6 unicast-routing", ignoreCase = true)) {
                unicastRouting = false
                continue
            }
            var m: MatchResult?
            when {
                IFACE_RE.find(l).also { m = it } != null -> {
                    val newIf = V6If(name = m!!.groupValues[1])
                    ifs.add(newIf)
                    cur = newIf
                }
                IPV6_ROUTE_RE.find(l).also { m = it } != null -> {
                    val (pfx, len) = Ipv6Address.parsePrefix(m!!.groupValues[1]) ?: continue
                    val t2 = m!!.groupValues[2]
                    val t3 = m!!.groupValues[3].takeIf { it.isNotEmpty() }
                    val t4 = m!!.groupValues[4].takeIf { it.isNotEmpty() }
                    var via: Ipv6Address? = null
                    var exit: String? = null
                    var ad = 1
                    val t2Ip = Ipv6Address.parse(t2)
                    if (t2Ip != null) {
                        via = t2Ip
                        t3?.toIntOrNull()?.takeIf { it in 1..255 }?.let { ad = it }
                    } else {
                        exit = t2
                        val t3Ip = Ipv6Address.parse(t3)
                        if (t3Ip != null) {
                            via = t3Ip
                            t4?.toIntOrNull()?.takeIf { it in 1..255 }?.let { ad = it }
                        } else {
                            t3?.toIntOrNull()?.takeIf { it in 1..255 }?.let { ad = it }
                        }
                    }
                    statics.add(V6Static(pfx, len, via, exit, ad, l))
                }
                cur != null -> {
                    val c = cur!!
                    when {
                        l.equals("shutdown", ignoreCase = true) -> c.down = true
                        l.equals("no shutdown", ignoreCase = true) -> c.down = false
                        IPV6_ADDR_RE.find(l).also { m = it } != null -> {
                            val rawAddr = m!!.groupValues[1]
                            val mod = m!!.groupValues[2].takeIf { it.isNotEmpty() }
                            val ifMac = d.ifMacs.entries.firstOrNull { normIf(it.key) == normIf(c.name) }?.value
                                ?: d.mac
                                ?: "0000.0c00.${(macIdx++ + 1).toString(16).padStart(4, '0')}"
                            val derived = deriveAddress(rawAddr, mod, ifMac)
                            if (derived != null) {
                                if (mod.equals("link-local", ignoreCase = true)) {
                                    c.linkLocal = derived.first
                                } else {
                                    c.addr = derived.first
                                    c.prefixLen = derived.second
                                }
                            }
                        }
                        SW_MODE_RE.find(l).also { m = it } != null -> c.mode = m!!.groupValues[1].lowercase()
                        SW_ACCESS_RE.find(l).also { m = it } != null -> c.access = m!!.groupValues[1].toIntOrNull() ?: 1
                        SW_NATIVE_RE.find(l).also { m = it } != null -> c.native = m!!.groupValues[1].toIntOrNull() ?: 1
                        DOT1Q_RE.find(l).also { m = it } != null -> {
                            c.tag = m!!.groupValues[1].toIntOrNull()
                            c.isNative = m!!.groupValues[2].isNotEmpty()
                        }
                    }
                }
            }
        }

        val parsedHostAddr = Ipv6Address.parse(d.ipv6)
        val hostPrefixLen = d.ipv6PrefixLen ?: d.ipv6?.substringAfter('/', "")?.toIntOrNull() ?: 64
        val hostGw = Ipv6Address.parse(d.ipv6Gw)
        val effectiveType = if (d.type == "Switch" && unicastRouting && ifs.any { it.addr != null }) "Router" else d.type
        return V6Dev(
            name = d.name,
            type = effectiveType,
            power = d.power,
            hostAddr = parsedHostAddr,
            hostPrefixLen = hostPrefixLen,
            hostGw = hostGw,
            hasUnicastRouting = unicastRouting,
            ifs = ifs,
            statics = statics
        )
    }

    private fun fail(
        code: String,
        device: String,
        what: String,
        why: String,
        how: String,
        path: List<String> = emptyList(),
        line: String = ""
    ) = PingEngineResult(
        ok = false,
        source = "PKA",
        code = code,
        device = device,
        line = line,
        what = what,
        why = why,
        how = how,
        path = path
    )

    fun pingV6(net: PtNet, fromName: String, to: String): PingEngineResult {
        val devs = net.devices.associate { it.name to parseDev(it) }
        val adj = mutableMapOf<String, MutableList<Triple<String, String, String>>>()
        for (l in net.links) {
            adj.getOrPut(l.a) { mutableListOf() }.add(Triple(l.aPort, l.b, l.bPort))
            adj.getOrPut(l.b) { mutableListOf() }.add(Triple(l.bPort, l.a, l.aPort))
        }
        fun links(name: String): List<Triple<String, String, String>> = adj[name].orEmpty()
        fun iface(d: V6Dev?, port: String): V6If? = d?.ifs?.firstOrNull { normIf(it.name) == normIf(port) }
        fun up(d: V6Dev): List<V6If> {
            if (!d.power) return emptyList()
            val myLinks = links(d.name)
            val hasAnyLive = myLinks.any { devs[it.second]?.power == true }
            return d.ifs.filter { i ->
                if (i.down || (i.addr == null && i.linkLocal == null)) return@filter false
                when {
                    isLoopback(i.name) -> true
                    isSvi(i.name) -> hasAnyLive
                    else -> {
                        val base = phys(i.name)
                        iface(d, base)?.down != true &&
                            myLinks.any { (mp, nb, _) -> normIf(mp) == normIf(base) && devs[nb]?.power == true }
                    }
                }
            }
        }

        fun matchesIf(i: V6If, addr: Ipv6Address): Boolean = i.addr == addr || i.linkLocal == addr

        fun segment(startName: String, startPort: String?, startTag: Int?): List<V6SegHit> {
            val out = mutableListOf<V6SegHit>()
            val seen = mutableSetOf<String>()
            val q = ArrayDeque<Triple<String, String?, Int?>>()
            q.add(Triple(startName, startPort, startTag))
            var guard = 0
            while (q.isNotEmpty() && guard++ < 4000) {
                val (n, p, t) = q.removeFirst()
                val srcDev = devs[n] ?: continue
                for ((mine, other, theirs) in links(n)) {
                    if (p != null && normIf(mine) != normIf(p)) continue
                    val d = devs[other] ?: continue
                    if (!d.power) continue
                    val inP = iface(d, theirs) ?: V6If(name = theirs)
                    if (inP.down) continue
                    val dIsSwitchLike = d.type == "Switch" || (d.type == "Router" && d.ifs.any { isSvi(it.name) })
                    if (d.type == "Router") {
                        if (other != startName) {
                            val ifc = d.ifs.firstOrNull { i ->
                                normIf(phys(i.name)) == normIf(theirs) &&
                                    if (t == null) ((!i.name.contains('.') && (i.addr != null || i.linkLocal != null)) || i.isNative)
                                    else (i.tag == t && !i.isNative)
                            }
                            if (ifc != null && (ifc.addr != null || ifc.linkLocal != null)) {
                                if (!ifc.down) out.add(V6SegHit(d, ifc))
                                continue
                            }
                        }
                        if (!dIsSwitchLike) continue
                    } else if (!dIsSwitchLike) {
                        if (other != startName && d.hostAddr != null && t == null) {
                            out.add(V6SegHit(d, V6If(name = theirs, addr = d.hostAddr, prefixLen = d.hostPrefixLen)))
                        }
                        continue
                    }
                    val peer = iface(srcDev, mine)
                    val isTrunk = inP.mode == "trunk" || (inP.mode == null && srcDev.type == "Switch" && peer?.mode == "trunk")
                    val v = if (isTrunk) t ?: inP.native else {
                        if (t != null) continue
                        inP.access
                    }
                    if (!seen.add("$other/$v")) continue
                    if ((d.type == "Router" || d.type == "Switch") && other != startName) {
                        val svi = d.ifs.firstOrNull { sviVlanId(it.name) == v && !it.down && it.addr != null }
                        if (svi != null) out.add(V6SegHit(d, svi))
                    }
                    for ((sp, nb, nbPort) in links(other)) {
                        if (nb == n && normIf(nbPort) == normIf(mine)) continue
                        if (normIf(sp) == normIf(theirs)) continue
                        val o = iface(d, sp) ?: V6If(name = sp)
                        if (o.down) continue
                        val farDev = devs[nb]
                        val far = iface(farDev, nbPort)
                        val oTrunk = o.mode == "trunk" || (o.mode == null && farDev?.type == "Switch" && far?.mode == "trunk")
                        if (oTrunk) q.add(Triple(other, sp, if (v == o.native) null else v))
                        else if (o.access == v) q.add(Triple(other, sp, null))
                    }
                }
            }
            return out
        }

        fun seg(d: V6Dev, i: V6If): List<V6SegHit> = when {
            isSvi(i.name) -> {
                val vid = sviVlanId(i.name) ?: return emptyList()
                val out = mutableListOf<V6SegHit>()
                for ((sp, _, _) in links(d.name)) {
                    val o = iface(d, sp) ?: continue
                    if (o.down) continue
                    if (o.mode == "trunk") out.addAll(segment(d.name, sp, if (vid == o.native) null else vid))
                    else if (o.access == vid) out.addAll(segment(d.name, sp, null))
                }
                out
            }
            i.tag != null -> segment(d.name, phys(i.name), if (i.isNative) null else i.tag)
            else -> segment(d.name, i.name, null)
        }

        fun lookupRoute(r: V6Dev, dst: Ipv6Address): V6RouteCandidate? {
            val candidates = mutableListOf<V6RouteCandidate>()
            for (i in up(r)) {
                val addr = i.addr ?: continue
                if (addr.prefixMatches(dst, i.prefixLen)) {
                    val hit = seg(r, i).firstOrNull { matchesIf(it.ifc, dst) }
                    candidates.add(
                        V6RouteCandidate(addr, i.prefixLen, ad = 0, out = i, via = null, connected = true, nextDev = hit?.d, nextIf = hit?.ifc, line = "connected ${i.name}")
                    )
                }
            }
            for (s in r.statics) {
                if (!s.prefix.prefixMatches(dst, s.prefixLen)) continue
                val matchedIf: V6If?
                val hit: V6SegHit?
                if (s.exit != null) {
                    val outIf = up(r).firstOrNull { normIf(it.name) == normIf(s.exit) } ?: continue
                    val target = s.via ?: dst
                    hit = seg(r, outIf).firstOrNull { matchesIf(it.ifc, target) }
                        ?: if (s.via == null) seg(r, outIf).firstOrNull { it.d.type == "Router" } else null
                    matchedIf = outIf
                } else {
                    val via = s.via ?: continue
                    var foundOut: V6If? = null
                    var foundHit: V6SegHit? = null
                    for (i in up(r)) {
                        val h = seg(r, i).firstOrNull { matchesIf(it.ifc, via) }
                        if (h != null) {
                            foundOut = i
                            foundHit = h
                            break
                        }
                    }
                    matchedIf = foundOut
                    hit = foundHit
                }
                if (matchedIf != null && hit != null) {
                    candidates.add(
                        V6RouteCandidate(s.prefix, s.prefixLen, s.ad, matchedIf, s.via, connected = false, nextDev = hit.d, nextIf = hit.ifc, line = s.line)
                    )
                }
            }
            return candidates.minWithOrNull(
                compareByDescending<V6RouteCandidate> { it.prefixLen }
                    .thenBy { it.ad }
                    .thenBy { if (it.connected) 0 else 1 }
            )
        }

        val from = devs[fromName]
            ?: return fail("BAD_DEVICE", fromName, "Unknown source", "No device named $fromName.", "Pick a device from the list.")
        val targetDev = devs[to]
        val dstAddr = Ipv6Address.parse(to)
            ?: targetDev?.hostAddr
            ?: targetDev?.let { up(it).firstOrNull { i -> i.addr != null }?.addr }
            ?: return fail("NO_DEST_IP", to, "$to has no IPv6 address", "No IPv6 address is configured on $to.", "Assign an IPv6 address on $to.")
        val srcAddr = if (from.type == "Router") {
            lookupRoute(from, dstAddr)?.out?.addr ?: up(from).firstOrNull { it.addr != null }?.addr
        } else {
            from.hostAddr
        } ?: return fail("NO_IP", fromName, "$fromName has no IPv6 address", "No IPv6 address is configured on $fromName.", "Assign an IPv6 address on $fromName.")

        fun sendV6(startDev: V6Dev, src: Ipv6Address, dst: Ipv6Address): Pair<List<String>, PingEngineResult?> {
            val path = mutableListOf(startDev.name)
            var at = startDev
            if (at.type != "Router") {
                if (!at.power) return path to fail("POWER_OFF", at.name, "${at.name} is off", "Power is off.", "Turn on ${at.name}.", path)
                if (links(at.name).isEmpty()) return path to fail("NO_CABLE", at.name, "${at.name} has no cable", "No link exists.", "Connect a cable.", path)
                val local = at.hostAddr?.prefixMatches(dst, at.hostPrefixLen) == true || dst.isLinkLocal()
                val hop = if (local) dst else at.hostGw
                    ?: return path to fail("NO_GATEWAY", at.name, "${at.name} has no IPv6 default gateway", "${dst.toCompressedString()} is on another prefix.", "Set the IPv6 default gateway on ${at.name}.", path)
                val next = segment(at.name, null, null).firstOrNull { matchesIf(it.ifc, hop) }
                    ?: return path to fail(
                        if (local) "HOST_UNREACHABLE" else "GATEWAY_UNREACHABLE",
                        at.name,
                        "${at.name} cannot reach ${hop.toCompressedString()}",
                        "No live IPv6 port with that address is reachable on the same link.",
                        "Check cables, power, shutdown, VLAN, and IPv6 address configuration.",
                        path
                    )
                at = next.d
                path.add(at.name)
            }

            repeat(30) {
                if (at.type != "Router") {
                    return if (at.hostAddr == dst) path to null
                    else path to fail("HOST_UNREACHABLE", at.name, "Unexpected host ${at.name}", "Reached ${at.name} instead of ${dst.toCompressedString()}.", "Check IPv6 addressing.", path)
                }
                if (up(at).any { matchesIf(it, dst) }) return path to null
                if (!at.hasUnicastRouting && at.name != startDev.name) {
                    return path to fail(
                        "IPV6_ROUTING_OFF",
                        at.name,
                        "${at.name} is not routing IPv6",
                        "\"ipv6 unicast-routing\" is not enabled on ${at.name}.",
                        "Run \"ipv6 unicast-routing\" in global configuration mode on ${at.name}.",
                        path
                    )
                }
                val rt = lookupRoute(at, dst)
                    ?: return path to fail(
                        "NO_ROUTE",
                        at.name,
                        "${at.name} has no IPv6 route to ${dst.toCompressedString()}",
                        "No connected or reachable static IPv6 route matches.",
                        "Check \"ipv6 route\", interface status, and next-hop reachability on ${at.name}.",
                        path
                    )
                val nextDev = rt.nextDev
                    ?: return path to fail(
                        "NEXT_HOP_DOWN",
                        at.name,
                        "${at.name} cannot reach ${(rt.via ?: dst).toCompressedString()}",
                        "No live device answers on ${rt.out.name}.",
                        "Check the link, power, shutdown state, and IPv6 address.",
                        path,
                        rt.line
                    )
                at = nextDev
                path.add(at.name)
            }
            return path to fail("LOOP", at.name, "IPv6 routing loop", "The packet passed 30 hops.", "Check static IPv6 routes for loops.", path)
        }

        val (goPath, goErr) = sendV6(from, srcAddr, dstAddr)
        if (goErr != null) return goErr
        val endDev = devs[goPath.lastOrNull()]
            ?: return fail("APP_CRASH", to, "Destination missing on return path", "Could not resolve return node.", "Check topology.")
        val (_, backErr) = sendV6(endDev, dstAddr, srcAddr)
        if (backErr != null) {
            return backErr.copy(what = "Reply failed: ${backErr.what}", path = goPath + backErr.path.drop(1))
        }
        return PingEngineResult(
            ok = true,
            source = null,
            code = "OK",
            device = "",
            line = "",
            what = "IPv6 ping success",
            why = "IPv6 request (${srcAddr.toCompressedString()} -> ${dstAddr.toCompressedString()}) and reply both arrive.",
            how = "",
            path = goPath
        )
    }
}
