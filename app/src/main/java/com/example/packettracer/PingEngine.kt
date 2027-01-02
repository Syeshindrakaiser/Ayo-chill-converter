package com.example.packettracer

import java.util.ArrayDeque
import kotlin.math.floor
import kotlin.math.max

/** Input network model mirroring pingEngine v2 exactly (running config, power, links unchanged). */
data class PtNetDevice(
    val name: String,
    val type: String, // "Router" | "Switch" | "Pc" | "Server"
    val power: Boolean,
    val config: List<String>,
    val ip: String?,
    val mask: String?,
    val gw: String?,
    val dhcp: Boolean = false,
    val passThroughL2: Boolean = false,
    val isWirelessRouter: Boolean = false,
    val isIpPhone: Boolean = false,
    val isAccessPoint: Boolean = false,
    val isPassiveWiring: Boolean = false,
    val isWlc: Boolean = false,
    val isLightweightAp: Boolean = false,
    val wlcWlans: List<PtWlcWlan> = emptyList(),
    val ssids: List<String> = emptyList(),
    val ipv6: String? = null,
    val ipv6PrefixLen: Int? = null,
    val ipv6Gw: String? = null,
    val mac: String? = null,
    val ifMacs: Map<String, String> = emptyMap()
)

data class PtNetLink(
    val a: String,
    val aPort: String,
    val b: String,
    val bPort: String
)

data class PtNet(
    val devices: List<PtNetDevice>,
    val links: List<PtNetLink>
)

/** Exact output contract matching pingEngine v2: ok, source('PKA'|'APP'|null), code, device, line, what, why, how, path. */
data class PingEngineResult(
    val ok: Boolean?, // true = success, false = failed (PKA/BAD_DEVICE), null = cannot judge (APP)
    val source: String?, // "PKA", "APP", or null
    val code: String,
    val device: String,
    val line: String,
    val what: String,
    val why: String,
    val how: String,
    val path: List<String>,
    val bypassedLines: List<String> = emptyList()
)

data class DiagnoseIssue(
    val source: String, // "PKA" or "APP"
    val code: String,
    val device: String,
    val what: String,
    val how: String,
    val line: String = ""
)

/**
 * Faithful Kotlin port of pingEngine v2 (converged-state ping & diagnosis).
 * Supports connected, static (with AD & exit interface), EIGRP, OSPF, RIP,
 * VLAN access/trunk/native/allowed, dot1Q subinterfaces, inbound/outbound ACLs,
 * static & dynamic NAT, and full echo + echo-reply return-path verification.
 *
 * Also supports [bestEffort = true] to overcome remaining UNSUPPORTED feature
 * limits (e.g., skipping unsimulated lines like `ip routing` or `port-security`
 * and warning transparently instead of halting).
 */
object PingEngine {

    private val UNSUPPORTED = listOf(
        Regex("^ip policy "),
        Regex("^ip vrf"),
        Regex("^zone-member")
    )

    private val IP_REGEX = Regex("^(\\d{1,3}\\.){3}\\d{1,3}$")
    private val WS_START = Regex("^\\s")
    private val WS_SPLIT = Regex("\\s+")
    private val IFACE_RE = Regex("^interface (\\S+)")
    private val ROUTER_RE = Regex("^router (eigrp|ospf|rip)(?: (\\d+))?")
    private val NAMED_ACL_RE = Regex("^ip access-list (standard|extended) (\\S+)")
    private val NUM_ACL_RE = Regex("^access-list (\\d+) ((?:permit|deny) .*)")
    private val ACL_RULE_RE = Regex("^(?:\\d+ )?((?:permit|deny) .*)")
    private val IP_ROUTE_PREFIX = "ip route "
    private val IP_DEFAULT_NET_RE = Regex("^ip default-network ([\\d.]+)", RegexOption.IGNORE_CASE)
    private val NAT_STATIC_RE = Regex("^ip nat inside source static ([\\d.]+) ([\\d.]+)")
    private val NAT_DYN_RE = Regex("^ip nat inside source list (\\S+) (interface|pool) (\\S+)")
    private val NAT_POOL_RE = Regex("^ip nat pool (\\S+) ([\\d.]+)")
    private val IP_ADDR_RE = Regex("^ip\\s+address\\s+([\\d.]+)\\s+([\\d.]+)$")
    private val SW_MODE_RE = Regex("^switchport mode (access|trunk)")
    private val SW_ACCESS_RE = Regex("^switchport access vlan (\\d+)")
    private val SW_VOICE_RE = Regex("^switchport voice vlan (\\d+)")
    private val SW_NATIVE_RE = Regex("^switchport trunk native vlan (\\d+)")
    private val SW_ALLOWED_RE = Regex("^switchport trunk allowed vlan (.+)$", RegexOption.IGNORE_CASE)
    private val DOT1Q_RE = Regex("^encapsulation dot1[qQ] (\\d+)( native)?")
    private val ACL_GRP_RE = Regex("^ip access-group (\\S+) (in|out)")
    private val NAT_DIR_RE = Regex("^ip nat (inside|outside)")
    private val OSPF_COST_RE = Regex("^ip ospf cost (\\d+)")
    private val OSPF_HELLO_RE = Regex("^ip ospf hello-interval (\\d+)")
    private val BW_RE = Regex("^bandwidth (\\d+)")
    private val NET_RE = Regex("^network ([\\d.]+)(?: ([\\d.]+))?(?: area (\\S+))?")
    private val NO_PASSIVE_RE = Regex("^no passive-interface (\\S+)")
    private val PASSIVE_RE = Regex("^passive-interface (\\S+)")
    private val ACL_PORT_OP_RE = Regex("^(eq|gt|lt|range)$")
    private val ROUTER_ID_RE = Regex("^router-id\\s+([\\d.]+)", RegexOption.IGNORE_CASE)

    private val REDIST_RE = Regex("^redistribute (static|connected|ospf|eigrp|rip|bgp)(?:\\s+\\d+)?", RegexOption.IGNORE_CASE)
    private val CRYPTO_MAP_RE = Regex("^crypto map (\\S+)", RegexOption.IGNORE_CASE)
    private val HSRP_VIP_RE = Regex("^(?:standby|vrrp|glbp)(?:\\s+\\d+)?\\s+ip\\s+([\\d.]+)", RegexOption.IGNORE_CASE)
    private val CHANNEL_GRP_RE = Regex("^channel-group\\s+(\\d+)", RegexOption.IGNORE_CASE)
    private val IF_OSPF_AREA_RE = Regex("^ip\\s+ospf\\s+(\\d+)\\s+area\\s+(\\S+)", RegexOption.IGNORE_CASE)
    private val DHCP_POOL_RE = Regex("^ip\\s+dhcp\\s+pool\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val DHCP_NET_RE = Regex("^network\\s+([\\d.]+)\\s+([\\d.]+)", RegexOption.IGNORE_CASE)
    private val DHCP_GW_RE = Regex("^default-router\\s+([\\d.]+)", RegexOption.IGNORE_CASE)
    private val PORT_CH_RE = Regex("^port-channel(\\d+)$", RegexOption.IGNORE_CASE)

    private val BGP_RE = Regex("^router bgp (\\d+)")
    private val BGP_NBR_RE = Regex("^neighbor ([\\d.]+) remote-as (\\d+)")
    private val BGP_NBR_DOWN_RE = Regex("^neighbor ([\\d.]+) shutdown")
    private val ASA_NAMEIF_RE = Regex("^nameif\\s+(\\S+)", RegexOption.IGNORE_CASE)
    private val ASA_SEC_LEVEL_RE = Regex("^security-level\\s+(\\d+)", RegexOption.IGNORE_CASE)
    private val ASA_ROUTE_RE = Regex("^route\\s+(\\S+)\\s+([\\d.]+)\\s+([\\d.]+)\\s+([\\d.]+)(?:\\s+(\\d+))?$", RegexOption.IGNORE_CASE)
    private val ASA_ACL_EXT_RE = Regex("^access-list\\s+(\\S+)\\s+extended\\s+((?:permit|deny)\\s+.+)$", RegexOption.IGNORE_CASE)
    private val ASA_ACL_GRP_RE = Regex("^access-group\\s+(\\S+)\\s+(in|out)\\s+interface\\s+(\\S+)", RegexOption.IGNORE_CASE)
    private val ASA_POLICY_MAP_RE = Regex("^policy-map\\s+(\\S+)", RegexOption.IGNORE_CASE)
    private val ASA_SERVICE_POLICY_RE = Regex("^service-policy\\s+(\\S+)\\s+(?:global|interface\\s+(\\S+))", RegexOption.IGNORE_CASE)
    private val ASA_INSPECT_ICMP_RE = Regex("^inspect\\s+icmp(?:\\s+.*)?$", RegexOption.IGNORE_CASE)
    private val BGP_NET_RE = Regex("^network ([\\d.]+)(?: mask ([\\d.]+))?")
    private val BGP_REDIST_RE = Regex("^redistribute (connected|static|ospf|eigrp|rip)")
    private val DHCP_EXCLUDED_RE = Regex("^ip dhcp excluded-address ([\\d.]+)(?: ([\\d.]+))?")
    private val PASSIVE_WIRING_RE = Regex("patch\\s*panel|wall\\s*mount|power\\s*distribution", RegexOption.IGNORE_CASE)

    /** Patch panels, wall mounts and power strips: copper pass-through, never an IP endpoint. */
    fun isPassiveWiring(d: PtDevice): Boolean =
        PASSIVE_WIRING_RE.containsMatchIn("${d.rawType} ${d.model.orEmpty()}")

    private fun throughPort(port: String): String? = when {
        port.startsWith("Jack", ignoreCase = true) -> "PunchDown" + port.substring(4)
        port.startsWith("PunchDown", ignoreCase = true) -> "Jack" + port.substring(9)
        else -> null
    }

    /** Links between real devices, following Jack N <-> PunchDown N through any passive wiring. */
    private fun wiredLinks(doc: PtDocument): List<PtNetLink> {
        val passive = doc.devices.indices.filter { isPassiveWiring(doc.devices[it]) }.toSet()
        val peer = mutableMapOf<Pair<Int, String>, Pair<Int, String>>()
        for (l in doc.links) {
            peer[l.fromDeviceIndex to l.fromPort.lowercase()] = l.toDeviceIndex to l.toPort
            peer[l.toDeviceIndex to l.toPort.lowercase()] = l.fromDeviceIndex to l.fromPort
        }
        val seen = mutableSetOf<Set<Pair<Int, String>>>()
        return doc.links.mapNotNull { l ->
            var a = l.fromDeviceIndex to l.fromPort
            var b = l.toDeviceIndex to l.toPort
            if (a.first in passive) {
                val t = a
                a = b
                b = t
            }
            if (a.first in passive) return@mapNotNull null
            var hops = 0
            while (b.first in passive && hops++ < 16) {
                val exit = throughPort(b.second) ?: break
                b = peer[b.first to exit.lowercase()] ?: break
            }
            if (b.first in passive) return@mapNotNull null
            val key = setOf(a.first to a.second.lowercase(), b.first to b.second.lowercase())
            if (!seen.add(key)) return@mapNotNull null
            val aName = doc.devices.getOrNull(a.first)?.name ?: return@mapNotNull null
            val bName = doc.devices.getOrNull(b.first)?.name ?: return@mapNotNull null
            PtNetLink(a = aName, aPort = a.second, b = bName, bPort = b.second)
        }
    }

    private fun normIfName(raw: String): String {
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

    /** Builds [PtNet] passing each device's running config, power, and links unchanged. */
    fun toNet(doc: PtDocument): PtNet {
        val devices = doc.devices.map { d ->
            val addressedIfs = d.interfaces.filter { !it.ipAddress.isNullOrBlank() }
            val primary = if (d.category == PtDeviceCategory.WIRELESS_ROUTER) {
                addressedIfs.firstOrNull { isPrivateIp(it.ipAddress) } ?: addressedIfs.firstOrNull()
            } else {
                addressedIfs.firstOrNull { it.adminUp != false } ?: addressedIfs.firstOrNull()
            } ?: d.interfaces.firstOrNull()
            val mappedType = when (d.category) {
                PtDeviceCategory.ROUTER,
                PtDeviceCategory.WIRELESS_ROUTER,
                PtDeviceCategory.FIREWALL -> "Router"
                PtDeviceCategory.SWITCH,
                PtDeviceCategory.MULTILAYER_SWITCH,
                PtDeviceCategory.HUB,
                PtDeviceCategory.ACCESS_POINT,
                PtDeviceCategory.MODEM,
                // A cloud only passes traffic through; it never has its own IP
                PtDeviceCategory.CLOUD -> "Switch"
                PtDeviceCategory.SERVER,
                PtDeviceCategory.WLC -> "Server"
                else -> "Pc"
            }
            val wanIf = if (d.category == PtDeviceCategory.WIRELESS_ROUTER) {
                addressedIfs.firstOrNull {
                    it.name.startsWith("Internet", ignoreCase = true) ||
                        it.name.startsWith("Wan", ignoreCase = true) ||
                        (!it.isSvi && !it.name.equals("LAN", ignoreCase = true) && it != primary)
                }
            } else null
            val cfgLines = (d.runningConfig?.takeIf { it.isNotBlank() } ?: d.startupConfig?.takeIf { it.isNotBlank() })
                ?.split('\n')
                ?.map { it.trimEnd('\r') }
                ?.takeIf { it.isNotEmpty() }
                ?: buildList {
                    if (d.hasIpRouting && d.category != PtDeviceCategory.ROUTER) {
                        add("ip routing")
                    }
                    for (ifc in d.interfaces) {
                        val hasDetails = !ifc.ipAddress.isNullOrBlank() ||
                            ifc.adminUp == false ||
                            ifc.switchportMode != PtSwitchportMode.UNKNOWN ||
                            ifc.accessVlan != null ||
                            ifc.voiceVlan != null ||
                            ifc.nativeVlan != null ||
                            ifc.allowedVlans != null ||
                            ifc.encapsulationDot1Q != null ||
                            ifc.appliedAcls.isNotEmpty() ||
                            (d.category == PtDeviceCategory.WIRELESS_ROUTER && d.hasNat && !ifc.ipAddress.isNullOrBlank())
                        if (!hasDetails) continue
                        add("interface ${ifc.name}")
                        if (ifc.encapsulationDot1Q != null) {
                            add(" encapsulation dot1Q ${ifc.encapsulationDot1Q}")
                        }
                        if (!ifc.ipAddress.isNullOrBlank()) {
                            add(" ip address ${ifc.ipAddress} ${ifc.subnetMask ?: "255.255.255.0"}")
                        }
                        if (ifc.adminUp == false) {
                            add(" shutdown")
                        }
                        when (ifc.switchportMode) {
                            PtSwitchportMode.ACCESS -> add(" switchport mode access")
                            PtSwitchportMode.TRUNK -> add(" switchport mode trunk")
                            else -> Unit
                        }
                        if (ifc.accessVlan != null) add(" switchport access vlan ${ifc.accessVlan}")
                        if (ifc.voiceVlan != null) add(" switchport voice vlan ${ifc.voiceVlan}")
                        if (ifc.nativeVlan != null) add(" switchport trunk native vlan ${ifc.nativeVlan}")
                        if (ifc.allowedVlans != null) {
                            add(" switchport trunk allowed vlan ${ifc.allowedVlans.sorted().joinToString(",")}")
                        }
                        for (acl in ifc.appliedAcls) {
                            add(" ip access-group $acl")
                        }
                        if (d.category == PtDeviceCategory.WIRELESS_ROUTER && d.hasNat && !ifc.ipAddress.isNullOrBlank()) {
                            if (wanIf != null && ifc.name == wanIf.name) {
                                add(" ip nat outside")
                            } else {
                                add(" ip nat inside")
                            }
                        }
                    }
                    for (sr in d.staticRoutes) {
                        val viaOrExit = listOfNotNull(sr.exitInterface, sr.nextHop).joinToString(" ")
                        if (viaOrExit.isNotBlank()) {
                            add("ip route ${sr.destination} ${sr.mask} $viaOrExit")
                        }
                    }
                    if (d.category == PtDeviceCategory.WIRELESS_ROUTER && d.hasNat && wanIf != null) {
                        add("access-list 1 permit any")
                        add("ip nat inside source list 1 interface ${wanIf.name} overload")
                    }
                }
            PtNetDevice(
                name = d.name,
                type = mappedType,
                power = d.isPoweredOn,
                config = cfgLines,
                ip = primary?.ipAddress?.trim()?.takeIf { it.isNotEmpty() },
                mask = primary?.subnetMask?.trim()?.takeIf { it.isNotEmpty() },
                gw = (d.gateway ?: primary?.gateway)?.trim()?.takeIf { it.isNotEmpty() },
                dhcp = d.interfaces.any { it.dhcpEnabled } ||
                    (d.category == PtDeviceCategory.ACCESS_POINT && primary?.ipAddress.isNullOrBlank()),
                passThroughL2 = d.category == PtDeviceCategory.IP_PHONE,
                isWirelessRouter = d.category == PtDeviceCategory.WIRELESS_ROUTER,
                isIpPhone = d.category == PtDeviceCategory.IP_PHONE,
                isAccessPoint = d.category == PtDeviceCategory.ACCESS_POINT,
                isPassiveWiring = isPassiveWiring(d),
                isWlc = d.category == PtDeviceCategory.WLC,
                isLightweightAp = d.category == PtDeviceCategory.ACCESS_POINT && (
                    d.rawType.contains("lap", ignoreCase = true) ||
                        d.rawType.contains("lightweight", ignoreCase = true) ||
                        d.model.orEmpty().contains("lap", ignoreCase = true) ||
                        d.model.orEmpty().contains("3702", ignoreCase = true) ||
                        d.model.orEmpty().contains("capwap", ignoreCase = true) ||
                        d.name.startsWith("LAP", ignoreCase = true)
                    ),
                wlcWlans = d.wlcWlans,
                ssids = d.ssids,
                ipv6 = (d.interfaces.firstOrNull { !it.ipv6Address.isNullOrBlank() }?.ipv6Address)?.trim(),
                ipv6PrefixLen = d.interfaces.firstOrNull { !it.ipv6Address.isNullOrBlank() }?.ipv6PrefixLength,
                ipv6Gw = d.interfaces.firstNotNullOfOrNull { it.ipv6Gateway }?.trim(),
                mac = primary?.macAddress?.trim()?.takeIf { it.isNotEmpty() },
                ifMacs = d.interfaces.mapNotNull { i -> i.macAddress?.trim()?.takeIf { it.isNotEmpty() }?.let { i.name to it } }.toMap()
            )
        }
        return PtNet(devices = devices, links = wiredLinks(doc))
    }

    private fun num(s: String): Long {
        var acc = 0L
        for (o in s.split('.')) {
            acc = (acc * 256L) + (o.toLongOrNull() ?: 0L)
        }
        return acc and 0xFFFF_FFFFL
    }

    private fun str(n: Long): String =
        listOf(24, 16, 8, 0).joinToString(".") { shift -> ((n ushr shift) and 0xFFL).toString() }

    private fun isIP(s: String?): Boolean {
        if (s == null || !IP_REGEX.matches(s)) return false
        return s.split('.').all { (it.toIntOrNull() ?: 256) < 256 }
    }

    private fun isPrivateIp(s: String?): Boolean {
        if (!isIP(s)) return false
        val oct = s!!.split('.').mapNotNull { it.toIntOrNull() }
        if (oct.size != 4) return false
        return oct[0] == 10 || (oct[0] == 192 && oct[1] == 168) || (oct[0] == 172 && oct[1] in 16..31)
    }

    private fun same(a: String?, b: String?, m: String?): Boolean {
        if (!isIP(a) || !isIP(b) || !isIP(m)) return false
        val mask = num(m!!)
        return ((num(a!!) and mask) and 0xFFFF_FFFFL) == ((num(b!!) and mask) and 0xFFFF_FFFFL)
    }

    private fun inv(m: String): String = str((num(m).inv()) and 0xFFFF_FFFFL)

    private fun classful(ip: String): String {
        val f = ip.substringBefore('.').toIntOrNull() ?: 192
        return when {
            f < 128 -> "255.0.0.0"
            f < 192 -> "255.255.0.0"
            else -> "255.255.255.0"
        }
    }

    private fun res(
        ok: Boolean?,
        source: String?,
        code: String,
        device: String,
        what: String,
        why: String,
        how: String,
        path: List<String> = emptyList(),
        line: String = "",
        bypassedLines: List<String> = emptyList()
    ) = PingEngineResult(
        ok = ok,
        source = source,
        code = code.ifBlank { if (ok == true) "OK" else "ERROR" },
        device = device,
        line = line,
        what = what.ifBlank { if (ok == true) "Ping success" else "Ping check failed" },
        why = why.ifBlank { if (ok == true) "Request and reply both arrived." else "See diagnostic details." },
        how = how.ifBlank { if (ok == true) "" else "Inspect device config or test in Cisco Packet Tracer." },
        path = path,
        bypassedLines = bypassedLines
    )

    private data class AclRule(
        val action: String,
        val text: String,
        val proto: String,
        val src: (String) -> Boolean,
        val dst: (String) -> Boolean,
        val kind: String?
    )

    private fun consumeSpec(tokens: ArrayDeque<String>, useSubnetMask: Boolean = false): (String) -> Boolean {
        val a = tokens.pollFirst() ?: return { false }
        if (a.equals("any", ignoreCase = true) || a.equals("any4", ignoreCase = true)) return { true }
        if (a.equals("host", ignoreCase = true)) {
            val h = tokens.pollFirst() ?: return { false }
            return { ip -> ip == h }
        }
        val firstNext = tokens.peekFirst()
        val w = if (isIP(firstNext)) tokens.pollFirst()!! else if (useSubnetMask) "255.255.255.255" else "0.0.0.0"
        if (!isIP(a)) return { false }
        val mask = if (useSubnetMask) w else inv(w)
        return { ip -> same(ip, a, mask) }
    }

    private data class ParsedIf(
        val name: String,
        var down: Boolean = false,
        var access: Int = 1,
        var voice: Int = 1,
        var native: Int = 1,
        var ip: String? = null,
        var mask: String? = null,
        var mode: String? = null,
        var allowed: List<Pair<Int, Int>>? = null,
        var tag: Int? = null,
        var isNative: Boolean = false,
        var aclIn: String? = null,
        var aclOut: String? = null,
        var nat: String? = null,
        var cost: Int? = null,
        var hello: Int? = null,
        var bw: Long? = null,
        var portSecurity: Boolean = false,
        var cryptoMap: String? = null,
        val virtualIps: MutableSet<String> = mutableSetOf(),
        var channelGroup: Int? = null,
        var ospfPid: String? = null,
        var ospfArea: String? = null,
        var dhcpClient: Boolean = false,
        var nameif: String? = null,
        var securityLevel: Int? = null
    ) {
        fun matchesIp(candidate: String?): Boolean =
            candidate != null && (ip == candidate || candidate in virtualIps)
    }

    private data class DhcpPool(
        val name: String,
        var network: String? = null,
        var mask: String? = null,
        var defaultRouter: String? = null
    )

    private class BgpCfg(val asn: Int) {
        val neighbors = mutableMapOf<String, Int>()
        val shutdown = mutableSetOf<String>()
        val networks = mutableListOf<Pair<String, String>>()
        val redist = mutableSetOf<String>()
    }

    private data class NetStmt(val ip: String, val mask: String, val area: String?)

    private data class ProtoCfg(
        val id: String?,
        val nets: MutableList<NetStmt> = mutableListOf(),
        val passive: MutableList<String> = mutableListOf(),
        val active: MutableList<String> = mutableListOf(),
        val redist: MutableSet<String> = mutableSetOf(),
        var allPassive: Boolean = false,
        var dflt: Boolean = false,
        var dfltAlways: Boolean = false,
        var routerId: String? = null
    )

    private data class StaticEntry(
        val net: String,
        val mask: String,
        val via: String?,
        val exit: String?,
        val ad: Int,
        val line: String
    )

    private data class NatStatic(val local: String, val global: String)
    private data class NatDyn(val acl: String, val kind: String, val ref: String)

    private data class ParsedDev(
        val name: String,
        val type: String,
        val power: Boolean,
        val ip: String?,
        val mask: String?,
        val gw: String?,
        val ifs: MutableList<ParsedIf> = mutableListOf(),
        val statics: MutableList<StaticEntry> = mutableListOf(),
        val acls: MutableMap<String, MutableList<AclRule>> = mutableMapOf(),
        val natStatic: MutableList<NatStatic> = mutableListOf(),
        val natDyn: MutableList<NatDyn> = mutableListOf(),
        val pools: MutableMap<String, String> = mutableMapOf(),
        val dhcpPools: MutableList<DhcpPool> = mutableListOf(),
        val proto: MutableMap<String, ProtoCfg> = mutableMapOf(),
        val odd: MutableList<String> = mutableListOf(),
        val defaultNets: MutableList<String> = mutableListOf(),
        val hasIpRouting: Boolean = false,
        val isDhcpClient: Boolean = false,
        val passThroughL2: Boolean = false,
        val isWirelessRouter: Boolean = false,
        val isIpPhone: Boolean = false,
        val isAccessPoint: Boolean = false,
        var bgp: BgpCfg? = null,
        val dhcpExcluded: MutableList<Pair<Long, Long>> = mutableListOf(),
        var isAsa: Boolean = false,
        var inspectIcmp: Boolean = false,
        val isPassiveWiring: Boolean = false,
        val hasIpv6: Boolean = false,
        val isWlc: Boolean = false,
        val isLightweightAp: Boolean = false,
        val wlcWlans: List<PtWlcWlan> = emptyList(),
        val ssids: List<String> = emptyList()
    )

    private fun parse(d: PtNetDevice, bestEffort: Boolean): ParsedDev {
        var effectiveType = d.type
        val r = ParsedDev(
            name = d.name,
            type = effectiveType,
            power = d.power,
            ip = d.ip,
            mask = d.mask,
            gw = d.gw,
            isDhcpClient = d.dhcp,
            passThroughL2 = d.passThroughL2,
            isWirelessRouter = d.isWirelessRouter,
            isIpPhone = d.isIpPhone,
            isAccessPoint = d.isAccessPoint,
            isPassiveWiring = d.isPassiveWiring || PASSIVE_WIRING_RE.containsMatchIn(d.name),
            hasIpv6 = !d.ipv6.isNullOrBlank() || d.config.any { it.trim().startsWith("ipv6 address ", ignoreCase = true) },
            isWlc = d.isWlc,
            isLightweightAp = d.isLightweightAp,
            wlcWlans = d.wlcWlans,
            ssids = d.ssids
        )
        var cur: ParsedIf? = null
        var curDhcpPool: DhcpPool? = null
        var proto: ProtoCfg? = null
        var bgp: BgpCfg? = null
        var aclId: String? = null
        var aclExt = false
        var hasIpRouting = false
        var curPolicyMap: String? = null
        val policyMapsWithInspectIcmp = mutableSetOf<String>()
        val appliedServicePolicies = mutableSetOf<String>()
        val pendingAsaRoutes = mutableListOf<Triple<String, StaticEntry, String>>()
        val pendingAsaAclGroups = mutableListOf<Triple<String, String, String>>()

        fun addRule(id: String, text: String, ext: Boolean, useSubnetMask: Boolean = false) {
            val parts = text.split(WS_SPLIT).filter { it.isNotEmpty() }
            if (parts.isEmpty()) return
            val tokens = ArrayDeque(parts)
            val action = tokens.pollFirst()?.lowercase() ?: return
            val protoTok: String
            val srcFn: (String) -> Boolean
            val dstFn: (String) -> Boolean
            val kindTok: String?
            if (ext) {
                protoTok = tokens.pollFirst()?.lowercase() ?: "ip"
                srcFn = consumeSpec(tokens, useSubnetMask)
                val maybeOp = tokens.peekFirst()
                if (maybeOp != null && ACL_PORT_OP_RE.matches(maybeOp)) {
                    val removeCount = if (maybeOp == "range") 3 else 2
                    repeat(removeCount) { if (tokens.isNotEmpty()) tokens.pollFirst() }
                }
                dstFn = consumeSpec(tokens, useSubnetMask)
                val rawKind = tokens.peekFirst()?.lowercase()
                kindTok = if (rawKind == "eq") {
                    tokens.pollFirst()
                    tokens.peekFirst()?.lowercase()
                } else {
                    rawKind
                }
            } else {
                protoTok = "ip"
                srcFn = consumeSpec(tokens, useSubnetMask)
                dstFn = { true }
                kindTok = null
            }
            r.acls.getOrPut(id) { mutableListOf() }.add(
                AclRule(action, "access-list $id $text", protoTok, srcFn, dstFn, kindTok)
            )
        }

        for (raw in d.config) {
            val l = raw.trim()
            if (l.isEmpty()) continue
            if (!WS_START.containsMatchIn(raw)) {
                cur = null
                curDhcpPool = null
                proto = null
                bgp = null
                aclId = null
                curPolicyMap = null
            }
            if (l.equals("ip routing", ignoreCase = true)) hasIpRouting = true
            if (UNSUPPORTED.any { it.containsMatchIn(l) }) r.odd.add(l)

            var m: MatchResult?
            when {
                IFACE_RE.find(l).also { m = it } != null -> {
                    val n = m!!.groupValues[1]
                    val newIf = ParsedIf(name = n)
                    r.ifs.add(newIf)
                    cur = newIf
                }
                ROUTER_RE.find(l).also { m = it } != null -> {
                    val pName = m!!.groupValues[1]
                    val pId = m!!.groupValues[2].takeIf { it.isNotEmpty() }
                    val pCfg = ProtoCfg(id = pId)
                    r.proto[pName] = pCfg
                    proto = pCfg
                }
                BGP_RE.find(l).also { m = it } != null -> {
                    val cfg = BgpCfg(m!!.groupValues[1].toIntOrNull() ?: 0)
                    r.bgp = cfg
                    bgp = cfg
                }
                bgp != null -> {
                    val b = bgp!!
                    when {
                        BGP_NBR_RE.find(l).also { m = it } != null ->
                            b.neighbors[m!!.groupValues[1]] = m!!.groupValues[2].toIntOrNull() ?: 0
                        BGP_NBR_DOWN_RE.find(l).also { m = it } != null -> b.shutdown.add(m!!.groupValues[1])
                        BGP_NET_RE.find(l).also { m = it } != null -> {
                            val ip = m!!.groupValues[1]
                            val mask = m!!.groupValues[2].takeIf { it.isNotEmpty() } ?: classful(ip)
                            if (isIP(ip) && isIP(mask)) b.networks.add(ip to mask)
                        }
                        BGP_REDIST_RE.find(l).also { m = it } != null -> b.redist.add(m!!.groupValues[1])
                    }
                }
                ASA_ACL_EXT_RE.find(l).also { m = it } != null -> {
                    r.isAsa = true
                    addRule(m!!.groupValues[1], m!!.groupValues[2], ext = true, useSubnetMask = true)
                }
                ASA_ACL_GRP_RE.find(l).also { m = it } != null -> {
                    r.isAsa = true
                    pendingAsaAclGroups.add(
                        Triple(m!!.groupValues[1], m!!.groupValues[2].lowercase(), m!!.groupValues[3])
                    )
                }
                ASA_ROUTE_RE.find(l).also { m = it } != null -> {
                    r.isAsa = true
                    val nameif = m!!.groupValues[1]
                    val net = m!!.groupValues[2]
                    val mask = m!!.groupValues[3]
                    val via = m!!.groupValues[4]
                    val adCandidate = m!!.groupValues[5].toIntOrNull()
                    val ad = if (adCandidate != null && adCandidate in 1..255) adCandidate else 1
                    pendingAsaRoutes.add(Triple(nameif, StaticEntry(net, mask, via, null, ad, l), l))
                }
                ASA_POLICY_MAP_RE.find(l).also { m = it } != null -> {
                    curPolicyMap = m!!.groupValues[1]
                }
                curPolicyMap != null && ASA_INSPECT_ICMP_RE.matches(l) -> {
                    policyMapsWithInspectIcmp.add(curPolicyMap!!)
                }
                ASA_SERVICE_POLICY_RE.find(l).also { m = it } != null -> {
                    appliedServicePolicies.add(m!!.groupValues[1])
                }
                NAMED_ACL_RE.find(l).also { m = it } != null -> {
                    aclExt = m!!.groupValues[1] == "extended"
                    aclId = m!!.groupValues[2]
                }
                NUM_ACL_RE.find(l).also { m = it } != null -> {
                    val idStr = m!!.groupValues[1]
                    val numId = idStr.toIntOrNull() ?: 0
                    val ext = (numId in 100..199) || numId >= 2000
                    addRule(idStr, m!!.groupValues[2], ext)
                }
                aclId != null && ACL_RULE_RE.find(l).also { m = it } != null -> {
                    addRule(aclId!!, m!!.groupValues[1], aclExt)
                }
                l.startsWith(IP_ROUTE_PREFIX, ignoreCase = true) -> {
                    val parts = l.split(WS_SPLIT).filter { it.isNotEmpty() }
                    if (parts.size >= 5 && isIP(parts[2]) && isIP(parts[3])) {
                        val net = parts[2]
                        val mask = parts[3]
                        val t3 = parts[4]
                        var via: String? = null
                        var exit: String? = null
                        var nextIdx = 5
                        if (isIP(t3)) {
                            via = t3
                        } else {
                            exit = t3
                            val maybeVia = parts.getOrNull(nextIdx)
                            if (maybeVia != null && isIP(maybeVia)) {
                                via = maybeVia
                                nextIdx++
                            }
                        }
                        val adCandidate = parts.getOrNull(nextIdx)?.toIntOrNull()
                        val ad = if (adCandidate != null && adCandidate in 1..255) adCandidate else 1
                        r.statics.add(StaticEntry(net, mask, via, exit, ad, l))
                    }
                }
                IP_DEFAULT_NET_RE.find(l).also { m = it } != null -> {
                    val netIp = m!!.groupValues[1]
                    if (isIP(netIp)) r.defaultNets.add(netIp)
                }
                NAT_STATIC_RE.find(l).also { m = it } != null -> {
                    r.natStatic.add(NatStatic(m!!.groupValues[1], m!!.groupValues[2]))
                }
                NAT_DYN_RE.find(l).also { m = it } != null -> {
                    r.natDyn.add(NatDyn(m!!.groupValues[1], m!!.groupValues[2], m!!.groupValues[3]))
                }
                NAT_POOL_RE.find(l).also { m = it } != null -> {
                    r.pools[m!!.groupValues[1]] = m!!.groupValues[2]
                }
                DHCP_EXCLUDED_RE.find(l).also { m = it } != null -> {
                    val first = m!!.groupValues[1]
                    val last = m!!.groupValues[2].takeIf { it.isNotEmpty() } ?: first
                    r.dhcpExcluded.add(num(first) to num(last))
                }
                DHCP_POOL_RE.find(l).also { m = it } != null -> {
                    val pool = DhcpPool(name = m!!.groupValues[1].trim())
                    r.dhcpPools.add(pool)
                    curDhcpPool = pool
                }
                curDhcpPool != null -> {
                    val pool = curDhcpPool!!
                    when {
                        DHCP_NET_RE.find(l).also { m = it } != null -> {
                            pool.network = m!!.groupValues[1]
                            pool.mask = m!!.groupValues[2]
                        }
                        DHCP_GW_RE.find(l).also { m = it } != null -> {
                            pool.defaultRouter = m!!.groupValues[1]
                        }
                    }
                }
                cur != null -> {
                    val c = cur!!
                    when {
                        l == "ip address dhcp" -> c.dhcpClient = true
                        IP_ADDR_RE.find(l).also { m = it } != null -> {
                            c.ip = m!!.groupValues[1]
                            c.mask = m!!.groupValues[2]
                        }
                        l == "shutdown" -> c.down = true
                        l.equals("no switchport", ignoreCase = true) -> c.mode = "routed"
                        SW_MODE_RE.find(l).also { m = it } != null -> c.mode = m!!.groupValues[1]
                        SW_ACCESS_RE.find(l).also { m = it } != null -> c.access = m!!.groupValues[1].toIntOrNull() ?: 1
                        SW_VOICE_RE.find(l).also { m = it } != null -> c.voice = m!!.groupValues[1].toIntOrNull() ?: 1
                        SW_NATIVE_RE.find(l).also { m = it } != null -> c.native = m!!.groupValues[1].toIntOrNull() ?: 1
                        SW_ALLOWED_RE.find(l).also { m = it } != null -> {
                            val spec = m!!.groupValues[1].trim()
                            fun parseRanges(rawList: String): List<Pair<Int, Int>> =
                                rawList.split(',').mapNotNull { tok ->
                                    val parts = tok.trim().split('-').mapNotNull { it.trim().toIntOrNull() }
                                    when {
                                        parts.size == 1 -> parts[0] to parts[0]
                                        parts.size >= 2 -> minOf(parts[0], parts[1]) to maxOf(parts[0], parts[1])
                                        else -> null
                                    }
                                }
                            fun expandSet(ranges: List<Pair<Int, Int>>?): MutableSet<Int> {
                                val set = mutableSetOf<Int>()
                                if (ranges == null) {
                                    for (v in 1..4094) set.add(v)
                                } else {
                                    for ((a, b) in ranges) for (v in a.coerceIn(1, 4094)..b.coerceIn(1, 4094)) set.add(v)
                                }
                                return set
                            }
                            fun compactRanges(set: Set<Int>): List<Pair<Int, Int>> {
                                val sorted = set.sorted()
                                if (sorted.isEmpty()) return emptyList()
                                val outRanges = mutableListOf<Pair<Int, Int>>()
                                var start = sorted.first()
                                var prev = start
                                for (v in sorted.drop(1)) {
                                    if (v == prev + 1) prev = v
                                    else { outRanges.add(start to prev); start = v; prev = v }
                                }
                                outRanges.add(start to prev)
                                return outRanges
                            }
                            val lowerSpec = spec.lowercase()
                            when {
                                lowerSpec == "all" -> c.allowed = null
                                lowerSpec == "none" -> c.allowed = emptyList()
                                lowerSpec.startsWith("add ") -> {
                                    val addRanges = parseRanges(spec.substring(4))
                                    if (addRanges.isNotEmpty() && c.allowed != null) {
                                        val merged = expandSet(c.allowed)
                                        merged.addAll(expandSet(addRanges))
                                        c.allowed = compactRanges(merged)
                                    }
                                }
                                lowerSpec.startsWith("remove ") -> {
                                    val remRanges = parseRanges(spec.substring(7))
                                    if (remRanges.isNotEmpty()) {
                                        val current = expandSet(c.allowed)
                                        current.removeAll(expandSet(remRanges))
                                        c.allowed = compactRanges(current)
                                    }
                                }
                                lowerSpec.startsWith("except ") -> {
                                    val excRanges = parseRanges(spec.substring(7))
                                    if (excRanges.isNotEmpty()) {
                                        val current = expandSet(null)
                                        current.removeAll(expandSet(excRanges))
                                        c.allowed = compactRanges(current)
                                    }
                                }
                                else -> {
                                    val ranges = parseRanges(spec)
                                    if (ranges.isNotEmpty()) c.allowed = ranges
                                }
                            }
                        }
                        DOT1Q_RE.find(l).also { m = it } != null -> {
                            c.tag = m!!.groupValues[1].toIntOrNull()
                            c.isNative = m!!.groupValues[2].isNotEmpty()
                        }
                        ACL_GRP_RE.find(l).also { m = it } != null -> {
                            if (m!!.groupValues[2] == "in") c.aclIn = m!!.groupValues[1]
                            else c.aclOut = m!!.groupValues[1]
                        }
                        NAT_DIR_RE.find(l).also { m = it } != null -> c.nat = m!!.groupValues[1]
                        OSPF_COST_RE.find(l).also { m = it } != null -> c.cost = m!!.groupValues[1].toIntOrNull()
                        OSPF_HELLO_RE.find(l).also { m = it } != null -> c.hello = m!!.groupValues[1].toIntOrNull()
                        BW_RE.find(l).also { m = it } != null -> c.bw = m!!.groupValues[1].toLongOrNull()
                        l.startsWith("switchport port-security", ignoreCase = true) -> c.portSecurity = true
                        CRYPTO_MAP_RE.find(l).also { m = it } != null -> c.cryptoMap = m!!.groupValues[1]
                        HSRP_VIP_RE.find(l).also { m = it } != null -> {
                            val vip = m!!.groupValues[1]
                            if (isIP(vip)) c.virtualIps.add(vip)
                        }
                        CHANNEL_GRP_RE.find(l).also { m = it } != null -> {
                            c.channelGroup = m!!.groupValues[1].toIntOrNull()
                        }
                        IF_OSPF_AREA_RE.find(l).also { m = it } != null -> {
                            c.ospfPid = m!!.groupValues[1]
                            c.ospfArea = m!!.groupValues[2]
                        }
                        ASA_NAMEIF_RE.find(l).also { m = it } != null -> {
                            c.nameif = m!!.groupValues[1]
                            r.isAsa = true
                        }
                        ASA_SEC_LEVEL_RE.find(l).also { m = it } != null -> {
                            c.securityLevel = m!!.groupValues[1].toIntOrNull()?.coerceIn(0, 100)
                            r.isAsa = true
                        }
                    }
                }
                proto != null -> {
                    val p = proto!!
                    when {
                        NET_RE.find(l).also { m = it } != null -> {
                            val netIp = m!!.groupValues[1]
                            val wild = m!!.groupValues[2].takeIf { it.isNotEmpty() }
                            val area = m!!.groupValues[3].takeIf { it.isNotEmpty() }
                            val mask = if (wild != null && isIP(wild)) inv(wild) else classful(netIp)
                            p.nets.add(NetStmt(netIp, mask, area))
                        }
                        REDIST_RE.find(l).also { m = it } != null -> p.redist.add(m!!.groupValues[1].lowercase())
                        l == "passive-interface default" -> p.allPassive = true
                        NO_PASSIVE_RE.find(l).also { m = it } != null -> p.active.add(m!!.groupValues[1])
                        PASSIVE_RE.find(l).also { m = it } != null -> p.passive.add(m!!.groupValues[1])
                        l.startsWith("default-information originate", ignoreCase = true) -> {
                            p.dflt = true
                            if (l.contains(" always", ignoreCase = true)) p.dfltAlways = true
                        }
                        ROUTER_ID_RE.find(l).also { m = it } != null -> {
                            val rid = m!!.groupValues[1]
                            if (isIP(rid)) p.routerId = rid
                        }
                    }
                }
            }
        }

        // Inherit EtherChannel Port-channel L2/L3 settings onto member physical ports
        val portChannels = mutableMapOf<Int, ParsedIf>()
        for (ifc in r.ifs) {
            PORT_CH_RE.find(ifc.name)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { ch ->
                portChannels[ch] = ifc
            }
        }
        if (portChannels.isNotEmpty()) {
            for (ifc in r.ifs) {
                val ch = ifc.channelGroup ?: continue
                val po = portChannels[ch] ?: continue
                if (ifc.mode == null && po.mode != null) ifc.mode = po.mode
                if (ifc.access == 1 && po.access != 1) ifc.access = po.access
                if (ifc.native == 1 && po.native != 1) ifc.native = po.native
                if (ifc.allowed == null && po.allowed != null) ifc.allowed = po.allowed
                if (ifc.ip == null && po.ip != null) {
                    ifc.ip = po.ip
                    ifc.mask = po.mask
                }
                if (ifc.virtualIps.isEmpty() && po.virtualIps.isNotEmpty()) {
                    ifc.virtualIps.addAll(po.virtualIps)
                }
                if (ifc.ospfArea == null && po.ospfArea != null) {
                    ifc.ospfPid = po.ospfPid
                    ifc.ospfArea = po.ospfArea
                }
            }
        }

        // Resolve ASA nameif defaults, static routes, access-groups, and ICMP inspection
        if (r.isAsa || pendingAsaRoutes.isNotEmpty() || pendingAsaAclGroups.isNotEmpty()) {
            val nameifMap = mutableMapOf<String, ParsedIf>()
            for (ifc in r.ifs) {
                val nif = ifc.nameif ?: continue
                if (ifc.securityLevel == null) {
                    ifc.securityLevel = if (nif.equals("inside", ignoreCase = true)) 100 else 0
                }
                nameifMap[nif.lowercase()] = ifc
            }
            for ((nif, entry, _) in pendingAsaRoutes) {
                val exitName = nameifMap[nif.lowercase()]?.name ?: nif
                r.statics.add(entry.copy(exit = exitName))
            }
            for ((acl, dir, nif) in pendingAsaAclGroups) {
                val ifc = nameifMap[nif.lowercase()]
                    ?: r.ifs.firstOrNull { it.name.equals(nif, ignoreCase = true) }
                    ?: continue
                if (dir == "in") ifc.aclIn = acl else ifc.aclOut = acl
            }
            r.inspectIcmp = appliedServicePolicies.any { it in policyMapsWithInspectIcmp }
        }

        // Multilayer switches with `ip routing` and at least one addressed interface forward L3 routes natively.
        return if (effectiveType == "Switch" && hasIpRouting && r.ifs.any { !it.ip.isNullOrBlank() }) {
            r.copy(type = "Router", hasIpRouting = true)
        } else {
            r.copy(hasIpRouting = hasIpRouting)
        }
    }

    private data class AdjEntry(val to: String, val via: String, val out: ParsedIf)
    private data class SegHit(val d: ParsedDev, val ifc: ParsedIf)
    private data class RouteEntry(
        val net: String,
        val mask: String,
        val ad: Int,
        val metric: Long,
        val out: ParsedIf,
        val via: String?,
        val src: String,
        val line: String = ""
    )
    private data class Pkt(val src: String, val dst: String, val type: String)
    private data class BgpRoute(
        val asPath: List<Int>,
        val via: String?,
        val out: ParsedIf?,
        val ibgp: Boolean,
        val local: Boolean
    )
    private data class BgpSession(val local: ParsedDev, val peer: ParsedDev, val via: String, val out: ParsedIf)

    private class BuiltNet(net: PtNet, bestEffort: Boolean) {
        val dev: Map<String, ParsedDev> = net.devices.associate { it.name to parse(it, bestEffort) }
        val allLinks: List<PtNetLink> = net.links
        val routers: List<ParsedDev> = dev.values.filter { it.type == "Router" }
        private val linksByDevice: Map<String, List<Triple<String, String, String>>> = buildMap {
            val tmp = HashMap<String, MutableList<Triple<String, String, String>>>(net.devices.size * 2)
            for (k in allLinks) {
                tmp.getOrPut(k.a) { mutableListOf() }.add(Triple(k.aPort, k.b, k.bPort))
                tmp.getOrPut(k.b) { mutableListOf() }.add(Triple(k.bPort, k.a, k.aPort))
            }
            for ((name, list) in tmp) put(name, list)
        }
        private val cacheLock = Any()
        private val normCache = HashMap<String, String>(64)
        private val upCache = HashMap<String, List<ParsedIf>>()
        private val segmentCache = HashMap<Triple<String, String?, Int?>, List<SegHit>>()
        private val bestPathCache = HashMap<Pair<String, String>, Map<String, BestPath>>()
        private val ribCache = HashMap<Triple<String, Int, Boolean>, List<RouteEntry>>()
        private val lookupCache = HashMap<Pair<String, String>, RouteEntry?>()
        val adj: Map<String, MutableMap<String, MutableList<AdjEntry>>> = mapOf(
            "eigrp" to mutableMapOf(),
            "ospf" to mutableMapOf(),
            "rip" to mutableMapOf()
        )
        private val bgpTables: Map<String, Map<Pair<String, String>, BgpRoute>> by lazy { buildBgpTables() }

        private fun norm(raw: String): String {
            synchronized(cacheLock) { normCache[raw]?.let { return it } }
            val computed = normIfName(raw)
            synchronized(cacheLock) { normCache[raw] = computed }
            return computed
        }

        fun iface(d: ParsedDev?, n: String): ParsedIf? {
            if (d == null) return null
            val normN = norm(n)
            return d.ifs.firstOrNull { it.name == n } ?: d.ifs.firstOrNull { norm(it.name) == normN }
        }
        fun on(d: ParsedDev?): Boolean = d != null && d.power
        fun phys(n: String): String = n.substringBefore('.')
        fun allows(p: ParsedIf, v: Int): Boolean =
            p.allowed == null || p.allowed!!.any { (a, b) -> v in a..b }

        fun links(name: String): List<Triple<String, String, String>> = linksByDevice[name].orEmpty()

        fun isSvi(n: String): Boolean = n.startsWith("Vlan", ignoreCase = true)
        fun isLoopback(n: String): Boolean = n.startsWith("Loopback", ignoreCase = true)
        fun isTunnel(n: String): Boolean = n.startsWith("Tunnel", ignoreCase = true)
        fun sviVlanId(n: String): Int? =
            if (isSvi(n)) n.substring(4).trim().toIntOrNull() else null

        fun up(d: ParsedDev): List<ParsedIf> {
            if (!on(d)) return emptyList()
            synchronized(cacheLock) { upCache[d.name]?.let { return it } }
            val myLinks = links(d.name)
            val hasAnyLiveLink = myLinks.any { (_, peerName, _) -> on(dev[peerName]) }
            val result = d.ifs.filter { i ->
                if (i.ip.isNullOrBlank() || i.down) return@filter false
                when {
                    isLoopback(i.name) || isTunnel(i.name) -> true
                    isSvi(i.name) -> hasAnyLiveLink
                    else -> {
                        val base = phys(i.name)
                        iface(d, base)?.down != true &&
                            myLinks.any { (myPort, peerName, _) -> norm(myPort) == norm(base) && on(dev[peerName]) }
                    }
                }
            }
            synchronized(cacheLock) { upCache[d.name] = result }
            return result
        }

        fun isWrWanPort(portName: String, d: ParsedDev): Boolean {
            if (!d.isWirelessRouter) return false
            val low = portName.lowercase()
            if (low.startsWith("internet") || low.startsWith("wan")) return true
            if (low.startsWith("wireless") || low.startsWith("wlan") || low.startsWith("vlan")) return false
            val ifc = iface(d, portName) ?: return false
            val lanSvi = d.ifs.firstOrNull { isSvi(it.name) && !it.ip.isNullOrBlank() }
            return !ifc.ip.isNullOrBlank() && (lanSvi == null || !same(ifc.ip, lanSvi.ip, lanSvi.mask ?: "255.255.255.0"))
        }

        fun isWirelessPortName(portName: String): Boolean {
            val low = portName.lowercase()
            return low.contains("wireless") || low.contains("wlan") || low.contains("dot11") || low.contains("wifi")
        }

        fun wrLanIfc(d: ParsedDev): ParsedIf? =
            d.ifs.firstOrNull { isSvi(it.name) && !it.down && !it.ip.isNullOrBlank() }
                ?: d.ifs.firstOrNull { !isWrWanPort(it.name, d) && !it.down && !it.ip.isNullOrBlank() }
                ?: if (isIP(d.ip)) ParsedIf(name = "Vlan1", ip = d.ip, mask = d.mask ?: "255.255.255.0") else null

        val liveWlcs: List<ParsedDev> = dev.values.filter { it.isWlc && on(it) }

        fun clientWlcInfo(client: ParsedDev): Pair<ParsedDev, PtWlcWlan?>? {
            if (liveWlcs.isEmpty() || client.isWlc || client.isAccessPoint || client.type == "Router" || client.type == "Switch") {
                return null
            }
            val ap = links(client.name)
                .mapNotNull { (_, nb, _) -> dev[nb] }
                .firstOrNull { it.isAccessPoint && on(it) }
                ?: return null
            if (client.ssids.isNotEmpty()) {
                for (wlc in liveWlcs) {
                    val match = wlc.wlcWlans.firstOrNull { wlan ->
                        client.ssids.any { cs -> cs.equals(wlan.ssid, ignoreCase = true) }
                    }
                    if (match != null) return wlc to match
                }
            }
            if (ap.isLightweightAp) {
                val wlc = liveWlcs.firstOrNull { it.wlcWlans.isNotEmpty() } ?: liveWlcs.first()
                return wlc to wlc.wlcWlans.firstOrNull()
            }
            if (liveWlcs.all { it.wlcWlans.isEmpty() }) {
                return liveWlcs.first() to null
            }
            return null
        }

        fun clientWlanVlan(client: ParsedDev): Int? =
            clientWlcInfo(client)?.second?.vlanId?.takeIf { it > 0 }

        fun isBlockedByEmptyWlc(client: ParsedDev): ParsedDev? {
            val info = clientWlcInfo(client) ?: return null
            return if (info.first.wlcWlans.isEmpty()) info.first else null
        }

        fun segment(name: String, port: String?, tag: Int?): List<SegHit> {
            val cacheKey = Triple(name, port?.let { norm(it) }, tag)
            synchronized(cacheLock) { segmentCache[cacheKey]?.let { return it } }
            val out = mutableListOf<SegHit>()
            val seen = mutableSetOf<String>()
            val queued = mutableSetOf(cacheKey)
            val q = ArrayDeque<Triple<String, String?, Int?>>()
            q.add(Triple(name, port, tag))
            fun enqueue(dName: String, pName: String?, vTag: Int?) {
                val k = Triple(dName, pName?.let { norm(it) }, vTag)
                if (queued.add(k)) q.add(Triple(dName, pName, vTag))
            }
            var guard = 0
            while (q.isNotEmpty() && guard++ < 4000) {
                val (n, p, t) = q.removeFirst()
                val pNorm = p?.let { norm(it) }
                for ((mine, other, theirs) in links(n)) {
                    if (pNorm != null && norm(mine) != pNorm) continue
                    val d = dev[other]
                    if (!on(d) || d == null) continue
                    val inP = iface(d, theirs) ?: ParsedIf(name = theirs)
                    if (inP.down) continue
                    val wrLanSwitch = d.isWirelessRouter && !isWrWanPort(theirs, d)
                    val dIsSwitchLike = d.type == "Switch" || d.passThroughL2 || wrLanSwitch ||
                        (d.type == "Router" && !d.isWirelessRouter && d.ifs.any { isSvi(it.name) })
                    if (d.type == "Router" && !wrLanSwitch) {
                        if (other != name) {
                            val ifc = d.ifs.firstOrNull { i ->
                                normIfName(phys(i.name)) == normIfName(theirs) &&
                                    if (t == null) ((!i.name.contains('.') && i.ip != null) || i.isNative)
                                    else (i.tag == t && !i.isNative)
                            } ?: if (d.ifs.isEmpty() && t == null && isIP(d.ip)) {
                                ParsedIf(name = theirs, ip = d.ip, mask = d.mask)
                            } else null
                            if (ifc != null && !ifc.ip.isNullOrBlank()) {
                                if (!ifc.down) out.add(SegHit(d, ifc))
                                continue
                            }
                        }
                        if (!dIsSwitchLike) continue
                    } else if (!dIsSwitchLike) {
                        if (other == name) continue
                        val okUntaggedOrVoice = (t == null) || d.isIpPhone || (t != null && clientWlanVlan(d) == t)
                        val ifc = if (okUntaggedOrVoice) ParsedIf(name = theirs, ip = d.ip, mask = d.mask) else null
                        if (ifc != null && !ifc.down && !ifc.ip.isNullOrBlank()) {
                            out.add(SegHit(d, ifc))
                        }
                        if (d.isWlc && t != null && t > 0) {
                            for (wc in dev.values) {
                                if (wc.name == name || !on(wc) || !isIP(wc.ip)) continue
                                val info = clientWlcInfo(wc) ?: continue
                                if (info.first.name == d.name && info.second?.vlanId == t) {
                                    out.add(SegHit(wc, ParsedIf(name = "Wireless0", ip = wc.ip, mask = wc.mask)))
                                }
                            }
                        }
                        continue
                    }
                    // IP Phones bridge PC <-> Switch ports transparently (data VLAN) while remaining pingable on data or voice VLAN.
                    if (d.passThroughL2) {
                        if (other != name && (t == null || d.isIpPhone) && isIP(d.ip)) {
                            out.add(SegHit(d, ParsedIf(name = theirs, ip = d.ip, mask = d.mask)))
                        }
                        val phoneKey = "$other/pass/${t ?: 0}"
                        if (seen.add(phoneKey)) {
                            for ((sp, _, _) in links(other)) {
                                if (normIfName(sp) == normIfName(theirs)) continue
                                val o = iface(d, sp)
                                if (o?.down == true) continue
                                enqueue(other, sp, t)
                            }
                        }
                        continue
                    }
                    // Wireless router LAN & wireless ports bridge L2 frames across VLAN 1 and reach its LAN SVI.
                    if (wrLanSwitch) {
                        if (t != null) continue
                        val key = "$other/wr-lan"
                        if (!seen.add(key)) continue
                        if (other != name) {
                            wrLanIfc(d)?.let { out.add(SegHit(d, it)) }
                        }
                        for ((sp, nb, nbPort) in links(other)) {
                            if (nb == n && norm(nbPort) == norm(mine)) continue
                            if (norm(sp) == norm(theirs) && !isWirelessPortName(sp)) continue
                            if (isWrWanPort(sp, d)) continue
                            val o = iface(d, sp)
                            if (o?.down == true) continue
                            enqueue(other, sp, null)
                        }
                        continue
                    }
                    // If a router-promoted multilayer switch receives on a routed physical port (`no switchport` with IP), match directly.
                    if (d.type == "Router" && t == null && (inP.mode == "routed" || (!inP.ip.isNullOrBlank() && inP.mode == null))) {
                        if (other != name && !inP.ip.isNullOrBlank()) out.add(SegHit(d, inP))
                        continue
                    }
                    val srcDev = dev[n] ?: continue
                    val peer = iface(srcDev, mine)
                    val isTrunk = inP.mode == "trunk" ||
                        (inP.mode == null && (srcDev.type == "Switch" || srcDev.ifs.any { isSvi(it.name) }) && peer?.mode == "trunk")
                    val v: Int
                    val srcWlanVlan = if (d.isAccessPoint && n == name && t == null) clientWlanVlan(srcDev) else null
                    if (srcWlanVlan != null) {
                        v = srcWlanVlan
                    } else if (isTrunk) {
                        v = t ?: inP.native
                        if (!allows(inP, v)) continue
                    } else if (srcDev.isIpPhone && n == name && inP.voice != 1 && (t == null || t == inP.voice)) {
                        // Originating IP phone talks on the voice VLAN when configured.
                        v = inP.voice
                    } else if (t != null && t == inP.voice && inP.voice != 1) {
                        v = t
                    } else {
                        if (t != null) continue
                        v = inP.access
                    }
                    val key = "$other/$v"
                    if (!seen.add(key)) continue
                    // Emit live SVI on L3 multilayer switches and L2 management switches for this VLAN,
                    // or the management IP of an Access Point reached untagged.
                    if ((d.type == "Router" || d.type == "Switch") && other != name) {
                        val svi = d.ifs.firstOrNull { sviVlanId(it.name) == v && !it.down && !it.ip.isNullOrBlank() }
                        if (svi != null) {
                            out.add(SegHit(d, svi))
                        } else if (d.isAccessPoint && t == null) {
                            val apIf = when {
                                isIP(inP.ip) && !inP.down -> inP
                                isIP(d.ip) -> ParsedIf(name = theirs, ip = d.ip, mask = d.mask)
                                else -> null
                            }
                            if (apIf != null) out.add(SegHit(d, apIf))
                        }
                    }
                    for ((sp, nb, nbPort) in links(other)) {
                        if (nb == n && norm(nbPort) == norm(mine)) continue
                        val sharedWirelessPort = norm(sp) == norm(theirs) && (d.isAccessPoint || isWirelessPortName(sp))
                        if (norm(sp) == norm(theirs) && !sharedWirelessPort) continue
                        val o = iface(d, sp) ?: ParsedIf(name = sp)
                        if (o.down || o.mode == "routed" || !o.ip.isNullOrBlank()) continue
                        val farDev = dev[nb]
                        val far = iface(farDev, nbPort)
                        val oTrunk = o.mode == "trunk" ||
                            (o.mode == null && farDev != null && (farDev.type == "Switch" || farDev.ifs.any { isSvi(it.name) }) && far?.mode == "trunk")
                        if (oTrunk) {
                            if (allows(o, v)) enqueue(other, sp, if (v == o.native) null else v)
                        } else {
                            if (o.access == v) enqueue(other, sp, null)
                            if (farDev?.isIpPhone == true && o.voice != 1 && o.voice == v) {
                                enqueue(other, sp, v)
                            }
                        }
                    }
                }
            }
            synchronized(cacheLock) { segmentCache[cacheKey] = out }
            return out
        }

        fun seg(d: ParsedDev, i: ParsedIf): List<SegHit> {
            if (d.isWirelessRouter) {
                val lanSvi = wrLanIfc(d)
                val isLanIfc = isSvi(i.name) || (lanSvi != null && normIfName(i.name) == normIfName(lanSvi.name) && !isWrWanPort(i.name, d))
                if (isLanIfc) {
                    val hits = mutableListOf<SegHit>()
                    val seenHits = mutableSetOf<String>()
                    for ((sp, _, _) in links(d.name)) {
                        if (isWrWanPort(sp, d)) continue
                        val o = iface(d, sp)
                        if (o?.down == true) continue
                        for (hit in segment(d.name, sp, null)) {
                            if (seenHits.add("${hit.d.name}/${hit.ifc.name}/${hit.ifc.ip}")) {
                                hits.add(hit)
                            }
                        }
                    }
                    return hits
                }
                return segment(d.name, phys(i.name), null)
            }
            val vlanId = sviVlanId(i.name)
            if (vlanId != null) {
                val hits = mutableListOf<SegHit>()
                val seenHits = mutableSetOf<String>()
                for ((sp, _, _) in links(d.name)) {
                    val o = iface(d, sp) ?: ParsedIf(name = sp)
                    if (o.down || o.mode == "routed" || !o.ip.isNullOrBlank()) continue
                    val tag: Int? = if (o.mode == "trunk") {
                        if (!allows(o, vlanId)) continue
                        if (vlanId == o.native) null else vlanId
                    } else {
                        when {
                            o.access == vlanId -> null
                            o.voice != 1 && o.voice == vlanId -> vlanId
                            else -> continue
                        }
                    }
                    for (hit in segment(d.name, sp, tag)) {
                        if (seenHits.add("${hit.d.name}/${hit.ifc.name}/${hit.ifc.ip}")) {
                            hits.add(hit)
                        }
                    }
                }
                return hits
            }
            return segment(d.name, phys(i.name), if (i.tag != null && !i.isNative) i.tag else null)
        }

        fun bandwidth(i: ParsedIf): Long = i.bw ?: when {
            i.name.startsWith("Gig") -> 1_000_000L
            i.name.startsWith("Fast") -> 100_000L
            i.name.startsWith("Serial") -> 1_544L
            else -> 10_000L
        }

        fun match(r: ParsedDev, p: String, i: ParsedIf): NetStmt? {
            val proto = r.proto[p] ?: return null
            val ip = i.ip ?: return null
            if (p == "ospf" && i.ospfArea != null && (proto.id == null || i.ospfPid == proto.id)) {
                return NetStmt(ip, i.mask ?: "255.255.255.0", i.ospfArea)
            }
            return proto.nets.firstOrNull { same(ip, it.ip, it.mask) }
        }

        fun passive(r: ParsedDev, p: String, i: ParsedIf): Boolean {
            val proto = r.proto[p] ?: return false
            val norm = normIfName(i.name)
            val isExplicitPassive = proto.passive.any { normIfName(it) == norm }
            val isExplicitActive = proto.active.any { normIfName(it) == norm }
            return isExplicitPassive || (proto.allPassive && !isExplicitActive)
        }

        /** `ip address dhcp` router ports: lease from a pool on the same segment, as IOS does at boot. */
        private fun leaseRouterPorts() {
            for (r in routers) {
                for (i in r.ifs) {
                    if (!i.dhcpClient || i.down || i.ip != null) continue
                    for ((server, serverIf) in segment(r.name, phys(i.name), null)) {
                        val pool = server.dhcpPools.firstOrNull { same(serverIf.ip, it.network, it.mask) } ?: continue
                        val mask = pool.mask ?: continue
                        val network = num(pool.network!!) and num(mask)
                        val broadcast = network or (num(mask).inv() and 0xFFFF_FFFFL)
                        val used = dev.values.flatMap { d -> d.ifs.mapNotNull { it.ip } }.toSet()
                        var cur = network + 1
                        var guard = 0
                        while (cur < broadcast && guard++ < 4096 &&
                            (str(cur) in used || server.dhcpExcluded.any { (a, b) -> cur in a..b })
                        ) cur++
                        if (cur >= broadcast) continue
                        i.ip = str(cur)
                        i.mask = mask
                        val gateway = pool.defaultRouter
                        if (gateway != null && isIP(gateway)) {
                            r.statics.add(
                                StaticEntry("0.0.0.0", "0.0.0.0", gateway, null, 254, "ip address dhcp (DHCP default route)")
                            )
                        }
                        break
                    }
                }
            }
        }

        private fun netKey(ip: String, mask: String): Pair<String, String> = str(num(ip) and num(mask)) to mask

        /** Converged eBGP/iBGP tables: working sessions, originated prefixes, shortest AS path. */
        private fun buildBgpTables(): Map<String, Map<Pair<String, String>, BgpRoute>> {
            val speakers = routers.filter { it.bgp != null && on(it) }
            val tables = speakers.associate { it.name to mutableMapOf<Pair<String, String>, BgpRoute>() }
            val sessions = mutableListOf<BgpSession>()
            for (r in speakers) {
                val cfg = r.bgp!!
                val igpRoutes = rib(r, withBgp = false)
                val wanted = cfg.networks.map { netKey(it.first, it.second) }.toSet()
                for (e in igpRoutes) {
                    val key = netKey(e.net, e.mask)
                    val baseSrc = e.src.substringBefore("-ext-")
                    val isFromBgp = e.src == "bgp" || e.src.endsWith("-ext-bgp")
                    val redistributed = e.mask != "0.0.0.0" && !isFromBgp && (
                        e.src in cfg.redist ||
                            baseSrc in cfg.redist ||
                            (e.src == "connected" && cfg.redist.any { match(r, it, e.out) != null })
                        )
                    if (key in wanted || redistributed) {
                        tables.getValue(r.name)[key] = BgpRoute(emptyList(), null, null, ibgp = false, local = true)
                    }
                }
                for ((ip, remoteAs) in cfg.neighbors) {
                    if (ip in cfg.shutdown) continue
                    val peer = speakers.firstOrNull { p ->
                        p !== r && p.bgp!!.asn == remoteAs && up(p).any { it.ip == ip }
                    } ?: continue
                    val peerCfg = peer.bgp!!
                    val answers = peerCfg.neighbors.any { (address, asn) ->
                        asn == cfg.asn && address !in peerCfg.shutdown && up(r).any { it.ip == address }
                    }
                    if (!answers) continue
                    val route = igpRoutes.filter { same(it.net, ip, it.mask) }.maxByOrNull { num(it.mask) } ?: continue
                    sessions.add(BgpSession(r, peer, route.via ?: ip, route.out))
                }
            }
            repeat(16) {
                for (s in sessions) {
                    val mine = tables.getValue(s.local.name)
                    val localAs = s.local.bgp!!.asn
                    val peerAs = s.peer.bgp!!.asn
                    val ibgp = localAs == peerAs
                    for ((key, route) in tables.getValue(s.peer.name).toList()) {
                        if (ibgp && route.ibgp) continue
                        val path = if (ibgp) route.asPath else listOf(peerAs) + route.asPath
                        if (!ibgp && localAs in path) continue
                        val best = mine[key]
                        if (best == null || (!best.local && path.size < best.asPath.size)) {
                            mine[key] = BgpRoute(path, s.via, s.out, ibgp, local = false)
                        }
                    }
                }
            }
            return tables
        }

        init {
            leaseRouterPorts()
            for (p in adj.keys) {
                for (r in routers) {
                    val list = mutableListOf<AdjEntry>()
                    adj[p]!![r.name] = list
                    for (i in up(r)) {
                        val a = match(r, p, i) ?: continue
                        if (passive(r, p, i)) continue
                        for ((d, ifc) in seg(r, i)) {
                            if (d.type != "Router" || !same(i.ip, ifc.ip, i.mask)) continue
                            val b = match(d, p, ifc) ?: continue
                            if (passive(d, p, ifc)) continue
                            if (p == "eigrp" && r.proto["eigrp"]?.id != d.proto["eigrp"]?.id) continue
                            if (p == "ospf" && (a.area != b.area || i.mask != ifc.mask || (i.hello ?: 10) != (ifc.hello ?: 10))) continue
                            val viaIp = ifc.ip ?: continue
                            list.add(AdjEntry(to = d.name, via = viaIp, out = i))
                        }
                    }
                }
            }
        }

        private data class BestPath(val m: Long, val via: String?, val out: ParsedIf?)

        private fun protoBestPaths(r: ParsedDev, p: String): Map<String, BestPath> {
            val cacheKey = r.name to p
            synchronized(cacheLock) { bestPathCache[cacheKey]?.let { return it } }
            val best = mutableMapOf(r.name to BestPath(0L, null, null))
            val q = ArrayDeque<String>()
            q.add(r.name)
            var guard = 0
            while (q.isNotEmpty() && guard++ < 5000) {
                val x = q.removeFirst()
                val cur = best[x] ?: continue
                for (n in adj[p]?.get(x).orEmpty()) {
                    val o = n.out
                    val bw = max(1L, bandwidth(o))
                    val step: Long = when (p) {
                        "rip" -> 1L
                        "ospf" -> o.cost?.toLong() ?: max(1L, floor(100_000.0 / bw.toDouble()).toLong())
                        else -> floor(10_000_000.0 / bw.toDouble()).toLong() * 256L +
                            if (o.name.startsWith("Serial")) 512_000L else 256L
                    }
                    val m = cur.m + step
                    if (p == "rip" && m > 15L) continue
                    val prev = best[n.to]
                    if (prev == null || m < prev.m) {
                        val via = if (x == r.name) n.via else cur.via
                        val outIf = if (x == r.name) o else cur.out
                        best[n.to] = BestPath(m, via, outIf)
                        q.add(n.to)
                    }
                }
            }
            synchronized(cacheLock) { bestPathCache[cacheKey] = best }
            return best
        }

        fun rib(r: ParsedDev, depth: Int = 0, withBgp: Boolean = true): List<RouteEntry> {
            val cacheKey = Triple(r.name, depth, withBgp)
            synchronized(cacheLock) { ribCache[cacheKey]?.let { return it } }
            val computed = computeRib(r, depth, withBgp)
            synchronized(cacheLock) { ribCache[cacheKey] = computed }
            return computed
        }

        private fun computeRib(r: ParsedDev, depth: Int, withBgp: Boolean): List<RouteEntry> {
            val table = mutableListOf<RouteEntry>()
            for (i in up(r)) {
                val ip = i.ip ?: continue
                val mask = i.mask ?: continue
                table.add(RouteEntry(ip, mask, ad = 0, metric = 0, out = i, via = null, src = "connected"))
            }
            for (s in r.statics) {
                var via = s.via
                var out = if (s.exit != null) {
                    up(r).firstOrNull { it.name == s.exit }
                } else {
                    up(r).firstOrNull { same(it.ip, s.via, it.mask) }
                }
                // Recursive static: the next hop is reached through another static or default route
                if (out == null && s.exit == null && s.via != null) {
                    val through = r.statics
                        .filter { it !== s && it.via != null && same(it.net, s.via, it.mask) }
                        .maxByOrNull { num(it.mask) }
                    if (through != null) {
                        out = up(r).firstOrNull { same(it.ip, through.via, it.mask) }
                        via = through.via
                    }
                }
                if (out != null) {
                    table.add(RouteEntry(s.net, s.mask, ad = s.ad, metric = 0, out = out, via = via, src = "static", line = s.line))
                }
            }
            val protos = listOf("eigrp" to 90, "ospf" to 110, "rip" to 120)
            for ((p, ad) in protos) {
                if (!r.proto.containsKey(p)) continue
                val best = protoBestPaths(r, p)
                for ((name, b) in best) {
                    if (name == r.name) continue
                    val d = dev[name] ?: continue
                    val outIf = b.out ?: continue
                    val dProto = d.proto[p]
                    for (i in up(d)) {
                        if ((match(d, p, i) != null || dProto?.redist?.contains("connected") == true) &&
                            i.ip != null && i.mask != null
                        ) {
                            table.add(RouteEntry(i.ip!!, i.mask!!, ad = ad, metric = b.m, out = outIf, via = b.via, src = p))
                        }
                    }
                    if (dProto?.dflt == true && (dProto.dfltAlways || d.statics.any { it.net == "0.0.0.0" })) {
                        table.add(RouteEntry("0.0.0.0", "0.0.0.0", ad = ad, metric = b.m, out = outIf, via = b.via, src = p))
                    }
                    // Loop-safe route redistribution (static & mutual OSPF/EIGRP/RIP)
                    if (dProto != null && dProto.redist.isNotEmpty() && depth == 0) {
                        if ("static" in dProto.redist) {
                            for (s in d.statics) {
                                table.add(
                                    RouteEntry(
                                        s.net, s.mask,
                                        ad = if (p == "eigrp") 170 else ad,
                                        metric = b.m + 1,
                                        out = outIf, via = b.via,
                                        src = "$p-ext-static", line = s.line
                                    )
                                )
                            }
                        }
                        for (srcP in listOf("eigrp", "ospf", "rip")) {
                            if (srcP != p && srcP in dProto.redist && d.proto.containsKey(srcP)) {
                                val peerBest = protoBestPaths(d, srcP)
                                for ((remoteName, _) in peerBest) {
                                    if (remoteName == r.name || remoteName == d.name) continue
                                    val remoteDev = dev[remoteName] ?: continue
                                    for (ri in up(remoteDev)) {
                                        if (match(remoteDev, srcP, ri) != null && ri.ip != null && ri.mask != null) {
                                            table.add(
                                                RouteEntry(
                                                    ri.ip!!, ri.mask!!,
                                                    ad = if (p == "eigrp") 170 else ad,
                                                    metric = b.m + 10,
                                                    out = outIf, via = b.via,
                                                    src = "$p-ext-$srcP"
                                                )
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (withBgp) {
                if (r.bgp != null) {
                    for ((key, route) in bgpTables[r.name].orEmpty()) {
                        val outIf = route.out ?: continue
                        if (route.local) continue
                        table.add(
                            RouteEntry(
                                key.first, key.second,
                                ad = if (route.ibgp) 200 else 20,
                                metric = route.asPath.size.toLong(),
                                out = outIf, via = route.via, src = "bgp"
                            )
                        )
                    }
                }
                // eBGP routes that a border router redistributes into this router's IGP
                for ((p, extAd) in listOf("eigrp" to 170, "ospf" to 110, "rip" to 120)) {
                    if (!r.proto.containsKey(p)) continue
                    for ((name, b) in protoBestPaths(r, p)) {
                        val border = dev[name] ?: continue
                        val outIf = b.out ?: continue
                        if (name == r.name || border.bgp == null || border.proto[p]?.redist?.contains("bgp") != true) continue
                        for ((key, route) in bgpTables[name].orEmpty()) {
                            if (route.local || route.ibgp) continue
                            table.add(
                                RouteEntry(
                                    key.first, key.second,
                                    ad = extAd, metric = b.m + 20,
                                    out = outIf, via = b.via, src = "$p-ext-bgp"
                                )
                            )
                        }
                    }
                }
            }
            for (defNet in r.defaultNets) {
                val bestMatch = table.filter { it.net != "0.0.0.0" && same(it.net, defNet, it.mask) }.minByOrNull { it.ad }
                if (bestMatch != null && table.none { it.net == "0.0.0.0" && it.mask == "0.0.0.0" }) {
                    table.add(
                        RouteEntry(
                            "0.0.0.0",
                            "0.0.0.0",
                            ad = bestMatch.ad + 1,
                            metric = bestMatch.metric,
                            out = bestMatch.out,
                            via = bestMatch.via,
                            src = "default-network"
                        )
                    )
                }
            }
            return table
        }

        fun lookup(r: ParsedDev, ip: String): RouteEntry? {
            val cacheKey = r.name to ip
            synchronized(cacheLock) {
                if (lookupCache.containsKey(cacheKey)) return lookupCache[cacheKey]
            }
            val found = rib(r)
                .filter { same(it.net, ip, it.mask) }
                .minWithOrNull(
                    compareByDescending<RouteEntry> { num(it.mask) }
                        .thenBy { it.ad }
                        .thenBy { it.metric }
                        // Equal routes: a next-hop address beats a bare exit interface
                        .thenBy { if (it.via == null && it.src != "connected") 1 else 0 }
                )
            synchronized(cacheLock) { lookupCache[cacheKey] = found }
            return found
        }
    }

    private fun filterAcl(r: ParsedDev, id: String, pkt: Pkt): String? {
        val rules = r.acls[id]
        if (rules.isNullOrEmpty()) return null
        for (x in rules) {
            val kindOk = x.kind == null || x.kind == "log" || x.kind == pkt.type
            if ((x.proto == "ip" || x.proto == "icmp") && kindOk && x.src(pkt.src) && x.dst(pkt.dst)) {
                return if (x.action == "deny") x.text else null
            }
        }
        return "implicit \"deny any\" at the end of access-list $id"
    }

    private sealed class SendOutcome {
        data class Ok(val path: List<String>, val pkt: Pkt) : SendOutcome()
        data class Stop(val result: PingEngineResult) : SendOutcome()
    }

    private fun send(
        n: BuiltNet,
        from: ParsedDev,
        startPkt: Pkt,
        nat: MutableMap<String, String>,
        bestEffort: Boolean,
        bypassed: MutableSet<String>,
        asaAllowedFlows: MutableSet<String> = mutableSetOf()
    ): SendOutcome {
        var pkt = startPkt
        val path = mutableListOf(from.name)
        fun fail(code: String, d: ParsedDev, what: String, why: String, how: String, line: String = "") =
            SendOutcome.Stop(res(false, "PKA", code, d.name, what, why, how, path.toList(), line, bypassed.toList()))

        fun checkOdd(d: ParsedDev): SendOutcome.Stop? {
            if (d.odd.isEmpty()) return null
            if (bestEffort) {
                bypassed.addAll(d.odd.map { "${d.name}: $it" })
                return null
            }
            val firstOdd = d.odd.first()
            return SendOutcome.Stop(
                res(
                    ok = null,
                    source = "APP",
                    code = "UNSUPPORTED",
                    device = d.name,
                    what = "Cannot judge ${d.name}",
                    why = "The app does not simulate \"$firstOdd\".",
                    how = "Tap \"Simulate Best-Effort\" to continue anyway (skipping this line), or test live in Cisco Packet Tracer.",
                    path = path.toList(),
                    line = firstOdd
                )
            )
        }

        var at = from
        var inIf: ParsedIf? = null
        if (from.type != "Router") {
            if (!n.on(from)) return fail("POWER_OFF", from, "${from.name} is off", "Power is off.", "Turn on ${from.name}.")
            if (n.links(from.name).isEmpty()) return fail("NO_CABLE", from, "${from.name} has no cable", "No link exists.", "Connect a cable.")
            val hasAnySvi = from.type == "Switch" && from.ifs.any { n.isSvi(it.name) && !it.ip.isNullOrBlank() }
            val activeSvi = if (hasAnySvi) {
                from.ifs.firstOrNull { n.isSvi(it.name) && !it.down && it.matchesIp(pkt.src) }
                    ?: from.ifs.firstOrNull { n.isSvi(it.name) && !it.down && !it.ip.isNullOrBlank() }
                    ?: run {
                        val shutSvi = from.ifs.first { n.isSvi(it.name) && !it.ip.isNullOrBlank() }
                        return fail(
                            "SHUTDOWN", from,
                            "${from.name} ${shutSvi.name} is shut down",
                            "Management interface ${shutSvi.name} on ${from.name} is administratively down.",
                            "Run \"no shutdown\" on ${from.name} ${shutSvi.name}.",
                            "interface ${shutSvi.name} / shutdown"
                        )
                    }
            } else null
            val originIp = activeSvi?.ip ?: from.ip
            val originMask = activeSvi?.mask ?: from.mask
            val local = same(originIp, pkt.dst, originMask)
            val hop = if (local) pkt.dst else from.gw
            if (!isIP(hop)) return fail("NO_GATEWAY", from, "${from.name} has no gateway", "${pkt.dst} is on another network.", "Set the default gateway.")
            if (!same(originIp, hop, originMask)) {
                val noL3Hint = if (n.routers.isEmpty()) " Note: there is no router or L3 switch in this topology for inter-VLAN routing." else ""
                return fail(
                    "GATEWAY_SUBNET",
                    from,
                    "Gateway is outside the subnet",
                    "$hop is not in the network of $originIp $originMask.$noL3Hint",
                    "Fix the IP, mask or gateway."
                )
            }
            val wlcInfo = n.clientWlcInfo(from)
            val wlcVlan = wlcInfo?.second?.vlanId?.takeIf { it > 0 }
            val segHits = when {
                activeSvi != null -> n.seg(from, activeSvi)
                wlcVlan != null && wlcInfo != null -> {
                    val direct = n.segment(from.name, null, null)
                    val viaWlc = n.segment(wlcInfo.first.name, null, wlcVlan)
                    (direct + viaWlc).distinctBy { it.d.name to it.ifc.name }
                }
                else -> n.segment(from.name, null, null)
            }
            val next = segHits.firstOrNull { it.ifc.matchesIp(hop) }
                ?: return (explainL2Block(n, from, hop!!, local, path, activeSvi?.let { n.sviVlanId(it.name) } ?: wlcVlan) ?: fail(
                    if (local) "HOST_UNREACHABLE" else "GATEWAY_UNREACHABLE",
                    from,
                    "${from.name} cannot reach $hop",
                    "No live port with that IP is in the same VLAN.",
                    "Check \"no shutdown\", power, cables, access VLAN, trunk allowed list and native VLAN."
                ))
            at = next.d
            inIf = next.ifc
            path.add(at.name)
        }

        repeat(30) {
            checkOdd(at)?.let { return it }
            if (at.type != "Router") return SendOutcome.Ok(path.toList(), pkt)
            val curIn = inIf
            val isInspectedReply = at.isAsa && at.inspectIcmp && pkt.type == "echo-reply" &&
                "${at.name}|${pkt.dst}|${pkt.src}" in asaAllowedFlows
            val preNatSrc = pkt.src
            val preNatDst = pkt.dst
            if (curIn?.aclIn != null && !isInspectedReply) {
                val hit = filterAcl(at, curIn.aclIn!!, pkt)
                if (hit != null) {
                    return fail(
                        "ACL_IN", at,
                        "${at.name} blocked it inbound on ${curIn.nameif ?: curIn.name}",
                        "ACL ${curIn.aclIn} denied ${pkt.src} to ${pkt.dst}.",
                        "Add a permit above that rule, or remove the access-group.",
                        hit
                    )
                }
            }
            if (curIn?.nat == "outside") {
                val s = at.natStatic.firstOrNull { it.global == pkt.dst }
                val t = nat[at.name + pkt.dst]
                if (s != null) pkt = pkt.copy(dst = s.local)
                else if (t != null) pkt = pkt.copy(dst = t)
            }
            if (n.up(at).any { it.ip == pkt.dst }) return SendOutcome.Ok(path.toList(), pkt)
            val rt = n.lookup(at, pkt.dst)
                ?: return fail(
                    "NO_ROUTE", at,
                    "${at.name} has no route to ${pkt.dst}",
                    "No connected, static, EIGRP, OSPF or RIP route matches.",
                    "Check interface status, network statements, AS or area numbers, passive interfaces and static next hops. Tap Diagnose."
                )
            val out = rt.out
            if (at.isAsa && curIn != null && !isInspectedReply) {
                val inSec = curIn.securityLevel ?: 0
                val outSec = out.securityLevel ?: 0
                val inLabel = curIn.nameif ?: curIn.name
                val outLabel = out.nameif ?: out.name
                if (inSec < outSec && curIn.aclIn == null) {
                    return if (pkt.type == "echo-reply" && !at.inspectIcmp) {
                        fail(
                            "ASA_SEC_LEVEL", at,
                            "${at.name} blocked ICMP echo-reply ($inLabel sec $inSec -> $outLabel sec $outSec)",
                            "ASA does not inspect ICMP by default, so echo replies from lower to higher security require \"inspect icmp\" or an access-list.",
                            "Add \"inspect icmp\" under policy-map inspection_default with \"service-policy\", or add an extended access-list permitting echo-reply on $inLabel."
                        )
                    } else {
                        fail(
                            "ASA_SEC_LEVEL", at,
                            "${at.name} blocked lower-to-higher traffic ($inLabel sec $inSec -> $outLabel sec $outSec)",
                            "ASA blocks traffic from security-level $inSec to $outSec unless permitted by an access-list.",
                            "Configure an extended access-list and \"access-group <acl> in interface $inLabel\"."
                        )
                    }
                }
            }
            if (curIn?.nat == "inside" && out.nat == "outside") {
                val s = at.natStatic.firstOrNull { it.local == pkt.src }
                val dyn = at.natDyn.firstOrNull { at.acls.containsKey(it.acl) && filterAcl(at, it.acl, pkt) == null }
                val g = s?.global ?: dyn?.let {
                    if (it.kind == "pool") at.pools[it.ref]
                    else n.up(at).firstOrNull { iface -> iface.name == it.ref }?.ip
                }
                if (g != null) {
                    nat[at.name + g] = pkt.src
                    pkt = pkt.copy(src = g)
                }
            }
            if (curIn != null && out.aclOut != null && !isInspectedReply) {
                val hit = filterAcl(at, out.aclOut!!, pkt)
                if (hit != null) {
                    return fail(
                        "ACL_OUT", at,
                        "${at.name} blocked it outbound on ${out.nameif ?: out.name}",
                        "ACL ${out.aclOut} denied ${pkt.src} to ${pkt.dst}.",
                        "Add a permit above that rule, or remove the access-group.",
                        hit
                    )
                }
            }
            if (at.isAsa && at.inspectIcmp && pkt.type == "echo") {
                asaAllowedFlows.add("${at.name}|$preNatSrc|$preNatDst")
                asaAllowedFlows.add("${at.name}|${pkt.src}|${pkt.dst}")
            }
            val want = if (rt.src == "connected" || rt.via == null) pkt.dst else rt.via
            val next = n.seg(at, out).firstOrNull { it.ifc.matchesIp(want) }
                // Exit-interface static: accept neighbor router owning pkt.dst OR able to forward pkt.dst onward
                ?: (if (rt.via == null && rt.src != "connected") {
                    n.seg(at, out).firstOrNull { hit ->
                        if (hit.d.type != "Router") {
                            false
                        } else if (n.up(hit.d).any { it.matchesIp(pkt.dst) }) {
                            true
                        } else {
                            val onward = n.lookup(hit.d, pkt.dst)
                            onward != null && onward.out.name != hit.ifc.name
                        }
                    }
                } else null)
                ?: return fail(
                    "NEXT_HOP_DOWN", at,
                    "${at.name} cannot reach $want",
                    "No live device answers on ${out.name}.",
                    "Check the other side: IP, cable, power, shutdown and VLAN.",
                    rt.line
                )
            at = next.d
            inIf = next.ifc
            path.add(at.name)
        }
        return fail("LOOP", at, "Routing loop", "The packet passed 30 hops.", "Check static and default routes that point to each other.")
    }

    /**
     * Traces why an L2 frame from [from] failed to reach [targetIp] on the same broadcast domain
     * so students get the exact switch, trunk interface, and blocking VLAN/shutdown reason.
     */
    private fun explainL2Block(
        n: BuiltNet,
        from: ParsedDev,
        targetIp: String,
        local: Boolean,
        basePath: List<String>,
        originSviVlan: Int? = null
    ): SendOutcome.Stop? {
        val targetDev = n.dev.values.firstOrNull { d ->
            d.name != from.name && (d.ip == targetIp || d.ifs.any { it.matchesIp(targetIp) })
        }
        val targetName = targetDev?.name ?: targetIp

        // Find the VLAN & switch path originating from `from`
        var startVlan: Int? = originSviVlan
        val visitedSw = mutableSetOf<String>()
        val parent = mutableMapOf<String, String?>()
        val q = ArrayDeque<Triple<String, String?, Int?>>()
        parent[from.name] = null

        data class L2FailureCandidate(
            val code: String,
            val devName: String,
            val what: String,
            val why: String,
            val how: String,
            val line: String,
            val path: List<String>
        )

        fun buildPathTo(devName: String): List<String> {
            val out = mutableListOf<String>()
            var cur: String? = devName
            var guard = 0
            while (cur != null && guard++ < 40) {
                out.add(cur)
                cur = parent[cur]
            }
            return out.asReversed().ifEmpty { basePath }
        }

        val trunkAllowsBlocks = mutableListOf<L2FailureCandidate>()
        val trunkModeBlocks = mutableListOf<L2FailureCandidate>()
        val nativeBlocks = mutableListOf<L2FailureCandidate>()
        val downBlocks = mutableListOf<L2FailureCandidate>()

        if (originSviVlan != null) {
            visitedSw.add("${from.name}/$originSviVlan")
            for ((sp, nb, nbPort) in n.links(from.name)) {
                val o = n.iface(from, sp) ?: ParsedIf(name = sp)
                val farDev = n.dev[nb]
                if (o.down) {
                    if (nb == targetName || farDev?.type == "Switch" || targetDev == null) {
                        downBlocks.add(
                            L2FailureCandidate(
                                code = "SHUTDOWN",
                                devName = from.name,
                                what = "${from.name} ${o.name} is shut down",
                                why = "Interface ${o.name} on ${from.name} is administratively down.",
                                how = "Run \"no shutdown\" on ${from.name} ${o.name}.",
                                line = "interface ${o.name} / shutdown",
                                path = listOf(from.name)
                            )
                        )
                    }
                    continue
                }
                val far = n.iface(farDev, nbPort)
                val oTrunk = o.mode == "trunk" ||
                    (o.mode == null && farDev != null && (farDev.type == "Switch" || farDev.ifs.any { n.isSvi(it.name) }) && far?.mode == "trunk")
                if (oTrunk) {
                    if (!n.allows(o, originSviVlan)) {
                        trunkAllowsBlocks.add(
                            L2FailureCandidate(
                                code = "VLAN_NOT_ALLOWED",
                                devName = from.name,
                                what = "VLAN $originSviVlan blocked on ${from.name} ${o.name}",
                                why = "${from.name} ${o.name} trunk allowed VLAN list excludes VLAN $originSviVlan.",
                                how = "Run \"switchport trunk allowed vlan add $originSviVlan\" on ${from.name} ${o.name}.",
                                line = "interface ${o.name}",
                                path = listOf(from.name)
                            )
                        )
                    } else {
                        q.add(Triple(from.name, sp, if (originSviVlan == o.native) null else originSviVlan))
                    }
                } else if (o.access == originSviVlan) {
                    q.add(Triple(from.name, sp, null))
                } else if (farDev?.isIpPhone == true && o.voice != 1 && o.voice == originSviVlan) {
                    q.add(Triple(from.name, sp, originSviVlan))
                }
            }
        } else {
            q.add(Triple(from.name, null, null))
        }

        var guard = 0
        while (q.isNotEmpty() && guard++ < 1000) {
            val (curName, portFilter, tag) = q.removeFirst()
            val curDev = n.dev[curName] ?: continue
            for ((mine, other, theirs) in n.links(curName)) {
                if (portFilter != null && normIfName(mine) != normIfName(portFilter)) continue
                val d = n.dev[other] ?: continue
                if (!n.on(d)) {
                    if (other == targetName) {
                        return SendOutcome.Stop(
                            res(false, "PKA", "POWER_OFF", d.name, "${d.name} is off", "Power is off.", "Turn on ${d.name}.", buildPathTo(curName) + d.name)
                        )
                    }
                    continue
                }
                val inP = n.iface(d, theirs) ?: ParsedIf(name = theirs)
                if (inP.down) {
                    if (other == targetName || d.type == "Switch" || targetDev == null) {
                        downBlocks.add(
                            L2FailureCandidate(
                                code = "SHUTDOWN",
                                devName = d.name,
                                what = "${d.name} ${inP.name} is shut down",
                                why = "Interface ${inP.name} on ${d.name} is administratively down.",
                                how = "Run \"no shutdown\" on ${d.name} ${inP.name}.",
                                line = "interface ${inP.name} / shutdown",
                                path = buildPathTo(curName) + d.name
                            )
                        )
                    }
                    continue
                }
                if (d.passThroughL2) {
                    if (visitedSw.add("$other/pass/${tag ?: 0}")) {
                        if (other !in parent) parent[other] = curName
                        for ((sp, _, _) in n.links(other)) {
                            if (normIfName(sp) == normIfName(theirs)) continue
                            q.add(Triple(other, sp, tag))
                        }
                    }
                    continue
                }
                if (d.type != "Switch" && !(d.type == "Router" && d.ifs.any { n.isSvi(it.name) })) continue
                val peer = n.iface(curDev, mine)
                val isTrunk = inP.mode == "trunk" ||
                    (inP.mode == null && (curDev.type == "Switch" || curDev.ifs.any { n.isSvi(it.name) }) && peer?.mode == "trunk")
                val v = if (isTrunk) {
                    val tv = tag ?: inP.native
                    if (!n.allows(inP, tv)) {
                        trunkAllowsBlocks.add(
                            L2FailureCandidate(
                                code = "VLAN_NOT_ALLOWED",
                                devName = d.name,
                                what = "VLAN $tv blocked on ${d.name} ${inP.name}",
                                why = "${d.name} ${inP.name} trunk allowed VLAN list excludes VLAN $tv.",
                                how = "Run \"switchport trunk allowed vlan add $tv\" on ${d.name} ${inP.name}.",
                                line = "interface ${inP.name}",
                                path = buildPathTo(curName) + d.name
                            )
                        )
                        continue
                    }
                    if (tag == null && peer?.mode == "trunk" && peer.native != inP.native) {
                        nativeBlocks.add(
                            L2FailureCandidate(
                                code = "NATIVE_VLAN_MISMATCH",
                                devName = d.name,
                                what = "Native VLAN mismatch on ${d.name} ${inP.name}",
                                why = "${curDev.name} ${mine} uses native VLAN ${peer.native} while ${d.name} ${inP.name} uses native VLAN ${inP.native}.",
                                how = "Match \"switchport trunk native vlan\" on both trunk ends.",
                                line = "switchport trunk native vlan ${inP.native}",
                                path = buildPathTo(curName) + d.name
                            )
                        )
                    }
                    tv
                } else {
                    if (peer?.mode == "trunk" && tag != null) {
                        trunkModeBlocks.add(
                            L2FailureCandidate(
                                code = "TRUNK_MISMATCH",
                                devName = d.name,
                                what = "${d.name} ${inP.name} is access mode (not trunk)",
                                why = "${curDev.name} ${mine} sent tagged VLAN $tag to ${d.name} ${inP.name}, which is in access mode.",
                                how = "Configure \"switchport mode trunk\" on ${d.name} ${inP.name}.",
                                line = "interface ${inP.name}",
                                path = buildPathTo(curName) + d.name
                            )
                        )
                        continue
                    }
                    if (tag != null && tag != inP.voice) continue
                    inP.access
                }
                if (startVlan == null && curName == from.name) startVlan = v
                if (!visitedSw.add("$other/$v")) continue
                if (other !in parent) parent[other] = curName
                for ((sp, nb, nbPort) in n.links(other)) {
                    if (nb == curName && normIfName(nbPort) == normIfName(mine)) continue
                    val sharedWireless = normIfName(sp) == normIfName(theirs) && (d.isAccessPoint || n.isWirelessPortName(sp))
                    if (normIfName(sp) == normIfName(theirs) && !sharedWireless) continue
                    val o = n.iface(d, sp) ?: ParsedIf(name = sp)
                    val farDev = n.dev[nb]
                    if (o.down) {
                        if (nb == targetName || farDev?.type == "Switch" || targetDev == null) {
                            downBlocks.add(
                                L2FailureCandidate(
                                    code = "SHUTDOWN",
                                    devName = d.name,
                                    what = "${d.name} ${o.name} is shut down",
                                    why = "Interface ${o.name} on ${d.name} is administratively down.",
                                    how = "Run \"no shutdown\" on ${d.name} ${o.name}.",
                                    line = "interface ${o.name} / shutdown",
                                    path = buildPathTo(other)
                                )
                            )
                        }
                        continue
                    }
                    val far = n.iface(farDev, nbPort)
                    val oTrunk = o.mode == "trunk" ||
                        (o.mode == null && farDev != null && (farDev.type == "Switch" || farDev.ifs.any { n.isSvi(it.name) }) && far?.mode == "trunk")
                    if (oTrunk) {
                        if (!n.allows(o, v)) {
                            trunkAllowsBlocks.add(
                                L2FailureCandidate(
                                    code = "VLAN_NOT_ALLOWED",
                                    devName = d.name,
                                    what = "VLAN $v blocked on ${d.name} ${o.name}",
                                    why = "${d.name} ${o.name} trunk allowed VLAN list excludes VLAN $v.",
                                    how = "Run \"switchport trunk allowed vlan add $v\" on ${d.name} ${o.name}.",
                                    line = "interface ${o.name}",
                                    path = buildPathTo(other)
                                )
                            )
                        } else {
                            q.add(Triple(other, sp, if (v == o.native) null else v))
                        }
                    } else {
                        if (o.mode == "access" && far?.mode == "trunk") {
                            trunkModeBlocks.add(
                                L2FailureCandidate(
                                    code = "TRUNK_MISMATCH",
                                    devName = d.name,
                                    what = "${d.name} ${o.name} is access mode (not trunk)",
                                    why = "${d.name} ${o.name} is access while ${farDev?.name} ${nbPort} is trunk.",
                                    how = "Configure \"switchport mode trunk\" on ${d.name} ${o.name}.",
                                    line = "interface ${o.name}",
                                    path = buildPathTo(other)
                                )
                            )
                        } else if (o.access == v) {
                            q.add(Triple(other, sp, null))
                        }
                    }
                }
            }
        }

        // Determine target's VLAN if target is an access host or L2 switch SVI
        val targetVlan: Int? = if (targetDev != null && targetDev.type != "Router") {
            val targetSviVlan = targetDev.ifs.firstOrNull { n.isSvi(it.name) && !it.down && it.matchesIp(targetIp) }
                ?.let { n.sviVlanId(it.name) }
            targetSviVlan ?: n.links(targetDev.name).firstNotNullOfOrNull { (_, nb, nbPort) ->
                val sw = n.dev[nb]
                val swIf = n.iface(sw, nbPort)
                when {
                    sw == null || swIf == null -> null
                    targetDev.isIpPhone && swIf.voice != 1 -> swIf.voice
                    swIf.mode != "trunk" -> swIf.access
                    else -> null
                }
            }
        } else null

        val chosen = when {
            startVlan != null && targetVlan != null && startVlan != targetVlan -> {
                val swName = parent.entries.firstOrNull { it.value == from.name }?.key ?: from.name
                L2FailureCandidate(
                    code = "VLAN_MISMATCH",
                    devName = swName,
                    what = "Different VLANs (VLAN $startVlan vs VLAN $targetVlan)",
                    why = "${from.name} is on VLAN $startVlan while $targetName is on VLAN $targetVlan (no router/SVI bridges them).",
                    how = "Place both ports in the same VLAN, or configure a router/SVI for inter-VLAN routing.",
                    line = "switchport access vlan $startVlan",
                    path = buildPathTo(swName)
                )
            }
            trunkModeBlocks.isNotEmpty() -> trunkModeBlocks.first()
            trunkAllowsBlocks.isNotEmpty() -> trunkAllowsBlocks.first()
            nativeBlocks.isNotEmpty() -> nativeBlocks.first()
            downBlocks.isNotEmpty() -> downBlocks.first()
            else -> null
        } ?: return null

        val prefixCode = if (!local && chosen.code == "SHUTDOWN") "GATEWAY_UNREACHABLE" else chosen.code
        return SendOutcome.Stop(
            res(
                ok = false,
                source = "PKA",
                code = prefixCode,
                device = chosen.devName,
                what = chosen.what,
                why = chosen.why,
                how = chosen.how,
                path = chosen.path,
                line = chosen.line
            )
        )
    }

    private fun allocateBestEffortDhcp(net: PtNet, requireSource: Boolean = false): Pair<PtNet, Map<String, String>> {
        val needsLease = net.devices.any { dev ->
            val canLease = dev.dhcp && (
                dev.type == "Pc" || dev.type == "Server" || dev.isIpPhone || dev.isAccessPoint
            )
            val hasUsableIp = isIP(dev.ip) && !dev.ip!!.startsWith("169.254.") && isIP(dev.mask)
            canLease && !hasUsableIp
        }
        if (!needsLease) return net to emptyMap()
        val base = BuiltNet(net, bestEffort = true)
        val usedIps = mutableSetOf<String>()
        for (d in base.dev.values) {
            if (isIP(d.ip)) usedIps.add(d.ip!!)
            for (ifc in d.ifs) {
                if (isIP(ifc.ip)) usedIps.add(ifc.ip!!)
                usedIps.addAll(ifc.virtualIps)
            }
        }
        val allDhcpPools = base.dev.values.flatMap { it.dhcpPools }
        val assigned = mutableMapOf<String, String>()
        val updatedDevices = net.devices.map { dev ->
            val canLease = dev.dhcp && (
                dev.type == "Pc" || dev.type == "Server" || dev.isIpPhone || dev.isAccessPoint
            )
            val hasUsableIp = isIP(dev.ip) && !dev.ip!!.startsWith("169.254.") && isIP(dev.mask)
            if (!canLease || hasUsableIp) {
                return@map dev
            }
            val parsed = base.dev[dev.name] ?: return@map dev
            if (base.isBlockedByEmptyWlc(parsed) != null) {
                return@map dev
            }
            val wlcInfo = base.clientWlcInfo(parsed)
            val wlcVlan = wlcInfo?.second?.vlanId?.takeIf { it > 0 }
            val segHits = if (wlcVlan != null && wlcInfo != null) {
                val direct = base.segment(parsed.name, null, null)
                val viaWlc = base.segment(wlcInfo.first.name, null, wlcVlan)
                (viaWlc + direct).distinctBy { it.d.name to it.ifc.name }
            } else {
                base.segment(parsed.name, null, null)
            }
            // Find any live L3 router/MLS gateway reachable on this client's L2 VLAN segment (including IP Phone pass-through & Port-channels)
            val l3Hits = segHits.filter {
                (it.d.type == "Router" || (it.d.type == "Switch" && it.d.hasIpRouting)) &&
                    isIP(it.ifc.ip) && isIP(it.ifc.mask)
            }
            val gwHit = l3Hits.firstOrNull { hit -> isIP(dev.gw) && hit.ifc.matchesIp(dev.gw) }
                ?: l3Hits.firstOrNull()
            val poolFallback = if (!requireSource && gwHit == null && isIP(dev.gw)) {
                allDhcpPools.firstOrNull { it.defaultRouter == dev.gw && isIP(it.network) && isIP(it.mask) }
            } else null

            val gwIp: String
            val mask: String
            if (gwHit != null) {
                val vip = gwHit.ifc.virtualIps.firstOrNull { it == dev.gw } ?: gwHit.ifc.virtualIps.firstOrNull()
                gwIp = vip ?: gwHit.ifc.ip!!
                mask = gwHit.ifc.mask!!
            } else if (poolFallback != null) {
                gwIp = poolFallback.defaultRouter!!
                mask = poolFallback.mask!!
            } else {
                return@map dev
            }

            val netNum = num(gwIp) and num(mask)
            // Normal mode: lease only when the file shows a DHCP source (a pool for this subnet, or a relay).
            if (requireSource) {
                val hasPool = allDhcpPools.any {
                    isIP(it.network) && isIP(it.mask) &&
                        num(it.mask!!) == num(mask) &&
                        (num(it.network!!) and num(it.mask!!)) == netNum
                }
                val hasRelay = gwHit != null && net.devices.any { x ->
                    x.name == gwHit.d.name && run {
                        var inTarget = false
                        x.config.any { raw ->
                            val trimmed = raw.trim()
                            if (trimmed.isEmpty()) return@any false
                            if (!raw.startsWith(' ') && !raw.startsWith('\t')) {
                                inTarget = trimmed.startsWith("interface ", ignoreCase = true) &&
                                    normIfName(trimmed.substringAfter(" ")) == normIfName(gwHit.ifc.name)
                                false
                            } else {
                                inTarget && trimmed.startsWith("ip helper-address ", ignoreCase = true)
                            }
                        }
                    }
                }
                if (!hasPool && !hasRelay) return@map dev
            }
            val bcastNum = netNum or (num(mask).inv() and 0xFFFF_FFFFL)
            var candidate: String? = null
            var cur = netNum + 2L
            var guard = 0
            while (cur < bcastNum && guard++ < 512) {
                val ipStr = str(cur)
                if (ipStr != gwIp && ipStr !in usedIps) {
                    candidate = ipStr
                    usedIps.add(ipStr)
                    break
                }
                cur++
            }
            if (candidate == null) return@map dev
            assigned[dev.name] = candidate
            dev.copy(ip = candidate, mask = mask, gw = gwIp)
        }
        return if (assigned.isEmpty()) net to emptyMap() else net.copy(devices = updatedDevices) to assigned
    }

    /** Reusable pre-built network graph so Multi Ping runs N pairs on a single BuiltNet. */
    interface PingSession {
        fun ping(fromName: String, to: String): PingEngineResult
    }

    /** Builds or returns a cached [PingSession] (DHCP allocation + BuiltNet graph) for batch pings. */
    fun prepareSession(net: PtNet, bestEffort: Boolean = false): PingSession {
        val key = DiagKey(net, bestEffort)
        synchronized(sessionCache) { sessionCache[key]?.let { return it } }
        val (effectiveNet, dhcpLeases) = allocateBestEffortDhcp(net, requireSource = !bestEffort)
        val built = BuiltNet(effectiveNet, bestEffort)
        val session = object : PingSession {
            override fun ping(fromName: String, to: String): PingEngineResult =
                pingOnBuilt(effectiveNet, dhcpLeases, built, fromName, to, bestEffort)
        }
        synchronized(sessionCache) { sessionCache[key] = session }
        return session
    }

    /** Executes pingEngine v2 ping(net, fromName, toNameOrIp). Never throws or returns blank text. */
    fun ping(net: PtNet, fromName: String, to: String, bestEffort: Boolean = false): PingEngineResult {
        return try {
            val (effectiveNet, dhcpLeases) = allocateBestEffortDhcp(net, requireSource = !bestEffort)
            val n = BuiltNet(effectiveNet, bestEffort)
            pingOnBuilt(effectiveNet, dhcpLeases, n, fromName, to, bestEffort)
        } catch (e: Throwable) {
            res(
                ok = null,
                source = "APP",
                code = "APP_CRASH",
                device = "",
                what = "App error, the activity was not judged",
                why = e.message?.takeIf { it.isNotBlank() } ?: e::class.java.simpleName,
                how = "Report this text with the .pka file."
            )
        }
    }

    private fun pingOnBuilt(
        effectiveNet: PtNet,
        dhcpLeases: Map<String, String>,
        n: BuiltNet,
        fromName: String,
        to: String,
        bestEffort: Boolean
    ): PingEngineResult {
        return try {
            val from = n.dev[fromName]
                ?: return res(false, "APP", "BAD_DEVICE", fromName, "Unknown source", "No device has that name.", "Pick a device from the list.")
            val target = n.dev[to]
            val targetMultiIps = if (!isIP(to) && (target?.type == "Router" || (target?.type == "Switch" && target.ifs.any { n.isSvi(it.name) && !it.ip.isNullOrBlank() }))) {
                n.up(target).mapNotNull { it.ip }.distinct()
            } else emptyList()
            val dst = if (isIP(to)) to else target?.let {
                if (targetMultiIps.isNotEmpty()) targetMultiIps.first() else it.ip
            }
            val src = if (from.type == "Router") null else from.ip
            val cabling = effectiveNet.devices.firstOrNull { it.isPassiveWiring && (it.name == fromName || it.name == to) }
            if (cabling != null) {
                return res(
                    false, "PKA", "NO_IP", cabling.name,
                    "${cabling.name} is passive cabling",
                    "Patch panels, wall mounts and power strips have no IP address.",
                    "Pick a PC, server, router or switch instead."
                )
            }
            val fromNetDev = effectiveNet.devices.firstOrNull { it.name == fromName }
            val toNetDev = effectiveNet.devices.firstOrNull { it.name == to }
            val fromHasV6 = !fromNetDev?.ipv6.isNullOrBlank() ||
                fromNetDev?.config?.any { it.trim().startsWith("ipv6 address ", ignoreCase = true) } == true
            val toHasV6 = !toNetDev?.ipv6.isNullOrBlank() ||
                toNetDev?.config?.any { it.trim().startsWith("ipv6 address ", ignoreCase = true) } == true
            if (Ipv6Engine.isIpv6(to) || (!isIP(src) && !isIP(dst) && fromHasV6 && toHasV6)) {
                return Ipv6Engine.pingV6(effectiveNet, fromName, to)
            }
            if (!isIP(dst)) {
                val isEndDevice = target?.type == "Pc" || target?.type == "Server"
                val dhcpTarget = target?.isDhcpClient == true
                val emptyWlcTgt = target?.let { n.isBlockedByEmptyWlc(it) }
                return when {
                    emptyWlcTgt != null -> res(
                        false, "PKA", "NO_DEST_IP", to,
                        "$to has no IP address",
                        "Wireless LAN Controller ${emptyWlcTgt.name} has no WLAN configured, so clients receive no address.",
                        "Configure a WLAN (SSID and VLAN) on ${emptyWlcTgt.name}."
                    )
                    target?.isIpPhone == true -> res(
                        false, "PKA", if (dhcpTarget) "NO_DEST_IP" else "NO_DEST_IP", to,
                        "$to has no IP address",
                        if (dhcpTarget) "IP Phone has no saved DHCP lease in the file." else "IP Phone has no IP configured.",
                        "Enable Best-Effort mode or configure switchport voice vlan + DHCP pool for the IP Phone."
                    )
                    target?.isAccessPoint == true && !dhcpTarget -> res(
                        false, "PKA", "NO_DEST_IP", to,
                        "$to has no management IP",
                        "Access Point has no static or DHCP IP.",
                        "Configure a static management IP or DHCP on $to."
                    )
                    dhcpTarget -> res(
                        false, "PKA", "NO_DEST_IP", to,
                        "$to has no saved DHCP IP",
                        "Packet Tracer does not save live DHCP leases inside .pka files.",
                        "Enable Best-Effort mode to auto-assign a DHCP lease from its VLAN gateway, or renew DHCP in Packet Tracer."
                    )
                    isEndDevice -> res(
                        false, "PKA", "NO_DEST_IP", to,
                        "$to has no IP address",
                        "No static IP is configured on $to.",
                        "Assign an IP and subnet mask in $to Desktop > IP Configuration."
                    )
                    else -> res(
                        false, "PKA", "NO_DEST_IP", to,
                        "$to has no usable IP",
                        "It has no IP or every interface is down.",
                        "Set an IP and use \"no shutdown\"."
                    )
                }
            }
            if (from.type != "Router" && !(isIP(src) && isIP(from.mask))) {
                val emptyWlcSrc = n.isBlockedByEmptyWlc(from)
                return when {
                    emptyWlcSrc != null -> res(
                        false, "PKA", "NO_IP", fromName,
                        "$fromName has no IP address",
                        "Wireless LAN Controller ${emptyWlcSrc.name} has no WLAN configured, so clients receive no address.",
                        "Configure a WLAN (SSID and VLAN) on ${emptyWlcSrc.name}."
                    )
                    from.isIpPhone -> res(
                        false, "PKA", "NO_IP", fromName,
                        "$fromName has no IP address",
                        "IP Phone has no saved DHCP lease in the file.",
                        "Enable Best-Effort mode or configure switchport voice vlan + DHCP pool for $fromName."
                    )
                    from.isAccessPoint && !from.isDhcpClient -> res(
                        false, "PKA", "NO_IP", fromName,
                        "$fromName has no management IP",
                        "IP or mask is empty on this Access Point.",
                        "Set a management IP or DHCP on $fromName."
                    )
                    from.isDhcpClient -> res(
                        false, "PKA", "NO_IP", fromName,
                        "$fromName has no saved DHCP IP",
                        "Packet Tracer does not save live DHCP leases inside .pka files.",
                        "Enable Best-Effort mode to auto-assign a DHCP lease from its VLAN gateway, or renew DHCP in Packet Tracer."
                    )
                    else -> res(
                        false, "PKA", "NO_IP", fromName,
                        "$fromName has no IP",
                        "IP or mask is empty.",
                        "Set the IP and mask in $fromName Desktop > IP Configuration."
                    )
                }
            }

            val selfSource = src?.startsWith("169.254.") == true
            val selfDest = dst!!.startsWith("169.254.")
            if (selfSource != selfDest) {
                val who = if (selfDest) to else fromName
                return res(
                    false, "PKA", if (selfDest) "NO_DEST_IP" else "NO_IP", who,
                    "$who has only a 169.254 self-assigned address",
                    "DHCP had not answered when the file was saved. Wireless controller WLANs are not simulated.",
                    "Renew DHCP in Packet Tracer, or set a static IP."
                )
            }

            fun runAttempt(targetIp: String): PingEngineResult {
                val first = src ?: run {
                    val rt = n.lookup(from, targetIp)
                    rt?.out?.ip ?: n.up(from).firstOrNull()?.ip ?: from.ip
                }
                if (!isIP(first)) {
                    return res(false, "PKA", "ALL_DOWN", fromName, "$fromName has no active interface", "All interfaces are down.", "Use \"no shutdown\" and check cables.")
                }

                val nat = mutableMapOf<String, String>()
                val asaAllowedFlows = mutableSetOf<String>()
                val bypassed = linkedSetOf<String>()
                val leaseNotes = buildList {
                    dhcpLeases[fromName]?.let { add("$fromName DHCP=$it") }
                    dhcpLeases[to]?.let { add("$to DHCP=$it") }
                }
                if (leaseNotes.isNotEmpty()) bypassed.addAll(leaseNotes)

                val go = send(n, from, Pkt(src = first!!, dst = targetIp, type = "echo"), nat, bestEffort, bypassed, asaAllowedFlows)
                if (go is SendOutcome.Stop) return go.result
                val goOk = go as SendOutcome.Ok
                val endName = goOk.path.lastOrNull() ?: to
                val end = n.dev[endName]
                    ?: return res(null, "APP", "APP_CRASH", endName, "Destination missing on return path", "Could not resolve $endName.", "Report this text with the .pka file.")

                val back = send(n, end, Pkt(src = goOk.pkt.dst, dst = goOk.pkt.src, type = "echo-reply"), nat, bestEffort, bypassed, asaAllowedFlows)
                if (back is SendOutcome.Stop) {
                    val r = back.result
                    val mergedPath = goOk.path + r.path.drop(1)
                    return r.copy(what = "Reply failed: ${r.what}", path = mergedPath, bypassedLines = bypassed.toList())
                }
                val whyText = when {
                    leaseNotes.isNotEmpty() -> "Request and reply both arrive (simulated DHCP lease: ${leaseNotes.joinToString(", ")})."
                    bypassed.isNotEmpty() -> "Request and reply both arrive (best-effort; skipped ${bypassed.size} unsimulated line(s))."
                    else -> "Request and reply both arrive."
                }
                return res(true, null, "OK", "", "Ping success", whyText, "", goOk.path, bypassedLines = bypassed.toList())
            }

            val candidates = if (targetMultiIps.size > 1) targetMultiIps else listOf(dst!!)
            var bestResult = runAttempt(candidates.first())
            if (bestResult.ok != true && candidates.size > 1) {
                for (altIp in candidates.drop(1)) {
                    val altResult = runAttempt(altIp)
                    if (altResult.ok == true) {
                        bestResult = altResult
                        break
                    }
                }
            }
            if (bestResult.ok == false) {
                val gwCandidates = listOfNotNull(from.gw, target?.gw)
                    .filter { isIP(it) }
                    .distinct()
                val dupNotes = gwCandidates.mapNotNull { gw ->
                    val owners = n.dev.values
                        .filter { d ->
                            n.on(d) && (d.ifs.any { !it.down && it.ip == gw } || (d.ifs.none { it.ip == gw } && d.ip == gw))
                        }
                        .map { it.name }
                        .distinct()
                        .sorted()
                    if (owners.size >= 2) {
                        "Duplicate gateway: $gw is configured on ${owners.joinToString(", ")}."
                    } else null
                }
                if (dupNotes.isNotEmpty()) {
                    val note = dupNotes.joinToString(" ")
                    val mergedWhy = if (bestResult.why.isBlank()) note else "${bestResult.why} $note"
                    bestResult = bestResult.copy(why = mergedWhy)
                }
            }
            bestResult
        } catch (e: Throwable) {
            res(
                ok = null,
                source = "APP",
                code = "APP_CRASH",
                device = "",
                what = "App error, the activity was not judged",
                why = e.message?.takeIf { it.isNotBlank() } ?: e::class.java.simpleName,
                how = "Report this text with the .pka file."
            )
        }
    }

    /** Counts unsimulated IOS lines across the network (shown when Best-Effort mode bypasses them). */
    fun countUnsupportedLines(net: PtNet): Int = try {
        val n = BuiltNet(net, bestEffort = false)
        n.dev.values.sumOf { it.odd.size }
    } catch (_: Throwable) {
        0
    }

    /** Executes pingEngine v2 diagnose(net). Never throws or returns blank text. */
    fun diagnose(net: PtNet, bestEffort: Boolean = false): List<DiagnoseIssue> =
        diagnoseWithCount(net, bestEffort = bestEffort).first

    /** Returns a cached diagnose result for this exact [PtNet] instance if already computed. */
    fun getCachedDiagnose(net: PtNet, bestEffort: Boolean): Pair<List<DiagnoseIssue>, Int>? =
        synchronized(diagnoseCache) { diagnoseCache[DiagKey(net, bestEffort)] }

    /**
     * Single-pass diagnose returning `(issues, unsupportedLineCount)` using one [BuiltNet].
     * Checks [shouldCancel] periodically so toggling Best-Effort or closing Diagnose aborts stale work.
     */
    fun diagnoseWithCount(
        net: PtNet,
        bestEffort: Boolean = false,
        shouldCancel: () -> Boolean = { false }
    ): Pair<List<DiagnoseIssue>, Int> {
        synchronized(diagnoseCache) { diagnoseCache[DiagKey(net, bestEffort)]?.let { return it } }
        return try {
            val n = BuiltNet(net, bestEffort = bestEffort)
            val unsupportedCount = n.dev.values.sumOf { it.odd.size }
            if (shouldCancel()) return emptyList<DiagnoseIssue>() to unsupportedCount
            val l3Devices = n.dev.values.filter { it.type == "Router" || (it.type == "Switch" && it.hasIpRouting) }
            val connectedDevNames = n.allLinks.flatMap { listOf(it.a, it.b) }.toHashSet()
            val networkHasAddressing = n.dev.values.any { dev ->
                isIP(dev.ip) || dev.dhcpPools.isNotEmpty() || dev.ifs.any { iface -> isIP(iface.ip) } || dev.hasIpv6
            }
            val out = mutableListOf<DiagnoseIssue>()
            val ips = mutableMapOf<String, Pair<String, String>>()
            fun add(code: String, device: String, what: String, how: String, line: String = "") {
                out.add(DiagnoseIssue(source = "PKA", code = code, device = device, what = what, how = how, line = line))
            }

            for (d in n.dev.values) {
                if (!n.on(d)) add("POWER_OFF", d.name, "Device is off", "Turn it on.")
                val isEndHost = (d.type == "Pc" || d.type == "Server") &&
                    !d.isPassiveWiring && !d.isIpPhone && !d.isAccessPoint && !d.isWlc
                if (n.on(d) && isEndHost && d.name !in connectedDevNames) {
                    add(
                        "NO_CABLE",
                        d.name,
                        "${d.name} is not connected to any network device",
                        "Connect ${d.name} to a switch, wireless router, or access point port."
                    )
                }
                if (networkHasAddressing && n.on(d) && isEndHost && d.name in connectedDevNames) {
                    if (!d.isDhcpClient && !isIP(d.ip) && !d.hasIpv6) {
                        add(
                            "NO_IP",
                            d.name,
                            "${d.name} has no IP address or DHCP enabled",
                            "Assign an IPv4 address and subnet mask (or enable DHCP) in ${d.name} Desktop > IP Configuration."
                        )
                    } else if (d.ip?.startsWith("169.254.") == true) {
                        add(
                            "NO_IP",
                            d.name,
                            "${d.name} has only a 169.254 self-assigned APIPA address",
                            "Verify DHCP server/relay or assign a static IP in ${d.name} Desktop > IP Configuration."
                        )
                    }
                }
                val ipIfs = if (isIP(d.ip) && d.ifs.none { it.ip == d.ip }) {
                    d.ifs + ParsedIf(name = "NIC", ip = d.ip)
                } else {
                    d.ifs
                }
                for (i in ipIfs) {
                    val ip = i.ip ?: continue
                    // EtherChannel members inherit the Port-channel IP; that is one address, not a duplicate
                    if (i.channelGroup != null && ipIfs.any { it !== i && it.ip == ip && it.name.startsWith("Port-channel", ignoreCase = true) }) continue
                    val prev = ips[ip]
                    if (prev != null && !(prev.first == d.name && prev.second == i.name)) {
                        val otherLabel = if (prev.first == d.name) "${d.name} (${prev.second})" else prev.first
                        add("DUPLICATE_IP", d.name, "$ip is also on $otherLabel", "Give each port a unique IP.")
                    } else {
                        ips[ip] = d.name to i.name
                    }
                    if (i.down) add("SHUTDOWN", d.name, "${i.name} has an IP but is shut down", "interface ${i.name}, then no shutdown")
                }
                if ((d.type == "Pc" || d.type == "Server") && isIP(d.gw)) {
                    if (isIP(d.ip) && isIP(d.mask) && !same(d.ip, d.gw, d.mask)) {
                        val noRouterNote = if (l3Devices.isEmpty()) {
                            " Note: there is no router or L3 switch in this topology for inter-VLAN routing."
                        } else ""
                        add(
                            "GATEWAY_SUBNET",
                            d.name,
                            "Gateway ${d.gw} is outside subnet ${d.ip} ${d.mask}",
                            "Change the IP, subnet mask, or default gateway so they share one subnet.$noRouterNote"
                        )
                    } else if (l3Devices.none { r -> r.ifs.any { it.matchesIp(d.gw) } || r.ip == d.gw }) {
                        add("GATEWAY_UNKNOWN", d.name, "No router port uses gateway ${d.gw}", "Fix the gateway or the router IP.")
                    }
                }
                if (!bestEffort) {
                    for (l in d.odd) {
                        out.add(
                            DiagnoseIssue(
                                source = "APP",
                                code = "UNSUPPORTED",
                                device = d.name,
                                what = "Not simulated: $l",
                                how = "Enable Best-Effort mode to skip this line, or verify in Packet Tracer.",
                                line = l
                            )
                        )
                    }
                }
            }

            for (r in n.routers) {
                if (shouldCancel()) return emptyList<DiagnoseIssue>() to unsupportedCount
                for (i in n.up(r)) {
                    for ((d, ifc) in n.seg(r, i)) {
                        if (d.type != "Router" || r.name > d.name) continue
                        val pair = "${r.name} ${i.name} and ${d.name} ${ifc.name}"
                        if (!same(i.ip, ifc.ip, i.mask) || !same(i.ip, ifc.ip, ifc.mask) ||
                            (isIP(i.mask) && isIP(ifc.mask) && i.mask != ifc.mask)
                        ) {
                            add("SUBNET_MISMATCH", r.name, "$pair are in different subnets", "Put both ends in one subnet.")
                            continue
                        }
                        for (p in listOf("eigrp", "ospf", "rip")) {
                            // Only compare when BOTH routers run protocol `p`
                            // (ASBR/edge links between OSPF<->EIGRP or MIU-GW<->ISP are intentionally unadvertised)
                            if (!r.proto.containsKey(p) || !d.proto.containsKey(p)) continue
                            val a = n.match(r, p, i)
                            val b = n.match(d, p, ifc)
                            // A provider-facing link reached by a default route does not belong in the protocol
                            val edgeSide = if (a == null) r to i else d to ifc
                            val isEdge = (a == null) != (b == null) && edgeSide.first.statics.any {
                                it.net == "0.0.0.0" && (it.exit == edgeSide.second.name || same(it.via, edgeSide.second.ip, edgeSide.second.mask))
                            }
                            when {
                                isEdge -> Unit
                                a == null && b == null -> Unit
                                a == null || b == null -> add(
                                    "NOT_ADVERTISED",
                                    if (a != null) d.name else r.name,
                                    "$p: the link between $pair is not covered by a network statement",
                                    "Add the network under the routing protocol."
                                )
                                n.passive(r, p, i) || n.passive(d, p, ifc) -> {
                                    // HSRP/user SVIs between L3 switches are intentionally passive when they already peer via transit links
                                    val alreadyPeers = n.isSvi(i.name) && n.isSvi(ifc.name) &&
                                        !n.adj[p]?.get(r.name).isNullOrEmpty() && !n.adj[p]?.get(d.name).isNullOrEmpty()
                                    if (!alreadyPeers) {
                                        add(
                                            "PASSIVE", r.name,
                                            "$p: passive interface between $pair",
                                            "Use no passive-interface."
                                        )
                                    }
                                }
                                p == "eigrp" && r.proto["eigrp"]?.id != d.proto["eigrp"]?.id -> add(
                                    "AS_MISMATCH", d.name,
                                    "EIGRP AS ${r.proto["eigrp"]?.id} and ${d.proto["eigrp"]?.id}",
                                    "Use one AS number."
                                )
                                p == "ospf" && a.area != b.area -> add(
                                    "AREA_MISMATCH", d.name,
                                    "OSPF areas ${a.area} and ${b.area}",
                                    "Use the same area on the link."
                                )
                            }
                        }
                    }
                }
            }

            // Duplicate explicit OSPF router-id check
            val ospfRids = mutableMapOf<String, MutableList<String>>()
            for (r in n.routers) {
                if (!n.on(r)) continue
                val rid = r.proto["ospf"]?.routerId ?: continue
                ospfRids.getOrPut(rid) { mutableListOf() }.add(r.name)
            }
            for ((rid, names) in ospfRids) {
                if (names.size > 1) {
                    val sorted = names.sorted()
                    add(
                        "OSPF_DUPLICATE_RID",
                        sorted.first(),
                        "Duplicate OSPF router-id $rid on ${sorted.joinToString(", ")}",
                        "Assign a unique router-id to each OSPF router."
                    )
                }
            }

            // L2 802.1Q trunk, native VLAN, and allowed VLAN checks across switch links
            for (link in n.allLinks) {
                val da = n.dev[link.a] ?: continue
                val db = n.dev[link.b] ?: continue
                if (!n.on(da) || !n.on(db)) continue
                val ia = n.iface(da, link.aPort) ?: ParsedIf(name = link.aPort)
                val ib = n.iface(db, link.bPort) ?: ParsedIf(name = link.bPort)
                if (ia.down || ib.down) continue
                val aIsSw = da.type == "Switch" || (da.type == "Router" && da.hasIpRouting && ia.ip == null)
                val bIsSw = db.type == "Switch" || (db.type == "Router" && db.hasIpRouting && ib.ip == null)
                if (aIsSw && bIsSw) {
                    val aMode = ia.mode
                    val bMode = ib.mode
                    if ((aMode == "trunk" && bMode == "access") || (bMode == "trunk" && aMode == "access")) {
                        val accessDev = if (aMode == "access") da else db
                        val accessIf = if (aMode == "access") ia else ib
                        val trunkDev = if (aMode == "trunk") da else db
                        val trunkIf = if (aMode == "trunk") ia else ib
                        add(
                            "TRUNK_MISMATCH",
                            accessDev.name,
                            "${trunkDev.name} ${trunkIf.name} is trunk while ${accessDev.name} ${accessIf.name} is access",
                            "Configure \"switchport mode trunk\" on ${accessDev.name} ${accessIf.name}.",
                            "interface ${accessIf.name} / switchport mode access"
                        )
                    } else if (aMode == "trunk" || bMode == "trunk") {
                        if (ia.native != ib.native) {
                            add(
                                "NATIVE_VLAN_MISMATCH",
                                da.name,
                                "802.1Q native VLAN mismatch: ${da.name} ${ia.name} (VLAN ${ia.native}) vs ${db.name} ${ib.name} (VLAN ${ib.native})",
                                "Configure the same \"switchport trunk native vlan <id>\" on both trunk ports.",
                                "interface ${ia.name} / switchport trunk native vlan ${ia.native}"
                            )
                        }
                        val localVlans = (da.ifs.mapNotNull { if (it.mode != "trunk" && !n.isSvi(it.name)) it.access else null } +
                            db.ifs.mapNotNull { if (it.mode != "trunk" && !n.isSvi(it.name)) it.access else null })
                            .filter { it > 1 }.distinct()
                        for (v in localVlans) {
                            if (!n.allows(ia, v)) {
                                add(
                                    "VLAN_NOT_ALLOWED",
                                    da.name,
                                    "VLAN $v is blocked by trunk allowed list on ${da.name} ${ia.name}",
                                    "Run \"switchport trunk allowed vlan add $v\" on ${da.name} ${ia.name}.",
                                    "interface ${ia.name}"
                                )
                            } else if (!n.allows(ib, v)) {
                                add(
                                    "VLAN_NOT_ALLOWED",
                                    db.name,
                                    "VLAN $v is blocked by trunk allowed list on ${db.name} ${ib.name}",
                                    "Run \"switchport trunk allowed vlan add $v\" on ${db.name} ${ib.name}.",
                                    "interface ${ib.name}"
                                )
                            }
                        }
                    }
                } else if (aIsSw != bIsSw) {
                    val sw = if (aIsSw) da else db
                    val swIf = if (aIsSw) ia else ib
                    val rtr = if (aIsSw) db else da
                    val rtrPort = if (aIsSw) link.bPort else link.aPort
                    val subIfs = rtr.ifs.filter {
                        normIfName(n.phys(it.name)) == normIfName(rtrPort) && !it.down && it.tag != null
                    }
                    if (subIfs.isNotEmpty()) {
                        if (swIf.mode == "access" || (swIf.mode == null && subIfs.any { !it.isNative })) {
                            add(
                                "TRUNK_MISMATCH",
                                sw.name,
                                "${sw.name} ${swIf.name} is ${if (swIf.mode == "access") "in access mode" else "not configured as trunk"} toward router ${rtr.name} subinterfaces",
                                "Configure \"switchport mode trunk\" on ${sw.name} ${swIf.name}.",
                                "interface ${swIf.name}"
                            )
                        } else if (swIf.mode == "trunk") {
                            val rtrNative = subIfs.firstOrNull { it.isNative }?.tag
                            if (rtrNative != null && rtrNative != swIf.native) {
                                add(
                                    "NATIVE_VLAN_MISMATCH",
                                    sw.name,
                                    "Native VLAN mismatch between ${sw.name} ${swIf.name} (VLAN ${swIf.native}) and ${rtr.name} dot1Q native (VLAN $rtrNative)",
                                    "Match the native VLAN ID on ${sw.name} ${swIf.name} and ${rtr.name}.",
                                    "switchport trunk native vlan ${swIf.native}"
                                )
                            }
                            for (sub in subIfs) {
                                val v = sub.tag ?: continue
                                if (!n.allows(swIf, v)) {
                                    add(
                                        "VLAN_NOT_ALLOWED",
                                        sw.name,
                                        "VLAN $v for ${rtr.name} ${sub.name} is blocked on ${sw.name} ${swIf.name}",
                                        "Run \"switchport trunk allowed vlan add $v\" on ${sw.name} ${swIf.name}.",
                                        "interface ${swIf.name}"
                                    )
                                }
                            }
                        }
                    }
                }
            }
            val result = out to unsupportedCount
            synchronized(diagnoseCache) { diagnoseCache[DiagKey(net, bestEffort)] = result }
            result
        } catch (e: Throwable) {
            listOf(
                DiagnoseIssue(
                    source = "APP",
                    code = "APP_CRASH",
                    device = "",
                    what = e.message?.takeIf { it.isNotBlank() } ?: e::class.java.simpleName,
                    how = "Report this with the .pka file."
                )
            ) to 0
        }
    }

    private class DiagKey(val net: PtNet, val bestEffort: Boolean) {
        override fun equals(other: Any?): Boolean =
            other is DiagKey && other.bestEffort == bestEffort && other.net === net
        override fun hashCode(): Int = System.identityHashCode(net) * 31 + bestEffort.hashCode()
    }

    private val sessionCache = object : LinkedHashMap<DiagKey, PingSession>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<DiagKey, PingSession>?): Boolean = size > 2
    }

    private val diagnoseCache = object : LinkedHashMap<DiagKey, Pair<List<DiagnoseIssue>, Int>>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<DiagKey, Pair<List<DiagnoseIssue>, Int>>?): Boolean = size > 4
    }

    /** Returns the WLC device name if [hostName] is a wireless client blocked by an unconfigured WLC (no WLANs). */
    fun emptyWlcBlocker(net: PtNet, hostName: String): String? = try {
        val base = BuiltNet(net, bestEffort = true)
        val parsed = base.dev[hostName] ?: return null
        base.isBlockedByEmptyWlc(parsed)?.name
    } catch (_: Throwable) {
        null
    }

    /** Returns distinct `(gatewayIp, mask)` options reachable on [hostName]'s L2 broadcast domain (including via WLC). */
    fun segmentGatewayOptions(net: PtNet, hostName: String): List<Pair<String, String>> = try {
        val base = BuiltNet(net, bestEffort = true)
        val parsed = base.dev[hostName] ?: return emptyList()
        if (parsed.isPassiveWiring || parsed.isIpPhone || parsed.isAccessPoint || parsed.isWlc) return emptyList()
        val wlcInfo = base.clientWlcInfo(parsed)
        val wlcVlan = wlcInfo?.second?.vlanId?.takeIf { it > 0 }
        val segHits = if (wlcVlan != null && wlcInfo != null) {
            val direct = base.segment(parsed.name, null, null)
            val viaWlc = base.segment(wlcInfo.first.name, null, wlcVlan)
            (viaWlc + direct).distinctBy { it.d.name to it.ifc.name }
        } else {
            base.segment(parsed.name, null, null)
        }
        segHits.filter {
            (it.d.type == "Router" || (it.d.type == "Switch" && it.d.hasIpRouting)) &&
                isIP(it.ifc.ip) && isIP(it.ifc.mask)
        }.map { hit ->
            val vip = hit.ifc.virtualIps.firstOrNull { isIP(it) }
            (vip ?: hit.ifc.ip!!) to hit.ifc.mask!!
        }.distinct()
    } catch (_: Throwable) {
        emptyList()
    }

    /**
     * Deterministically suggests `(ip, mask, gateway)` for an unaddressed or APIPA end-host when its
     * L2 broadcast domain (including behind a WLC/LWAP) reaches an unambiguous router/L3-switch gateway
     * or addressed sibling-host subnet. `gateway` may be empty (`""`) on isolated L2 segments.
     */
    fun suggestHostIpConfig(net: PtNet, hostName: String): Triple<String, String, String>? = try {
        val base = BuiltNet(net, bestEffort = true)
        val parsed = base.dev[hostName] ?: return null
        if (parsed.isPassiveWiring || parsed.isIpPhone || parsed.isAccessPoint || parsed.isWlc) return null
        if (base.isBlockedByEmptyWlc(parsed) != null) return null

        val wlcInfo = base.clientWlcInfo(parsed)
        val wlcVlan = wlcInfo?.second?.vlanId?.takeIf { it > 0 }
        val segHits = if (wlcVlan != null && wlcInfo != null) {
            val direct = base.segment(parsed.name, null, null)
            val viaWlc = base.segment(wlcInfo.first.name, null, wlcVlan)
            (viaWlc + direct).distinctBy { it.d.name to it.ifc.name }
        } else {
            base.segment(parsed.name, null, null)
        }

        val l3Hits = segHits.filter {
            (it.d.type == "Router" || (it.d.type == "Switch" && it.d.hasIpRouting)) &&
                isIP(it.ifc.ip) && isIP(it.ifc.mask)
        }

        var netNum: Long? = null
        var mask: String? = null
        var gwIp = ""

        if (l3Hits.isNotEmpty()) {
            val subnets = l3Hits.map {
                (num(it.ifc.ip!!) and num(it.ifc.mask!!)) to num(it.ifc.mask!!)
            }.distinct()
            if (subnets.size != 1) return null
            val gwHit = l3Hits.firstOrNull { isIP(parsed.gw) && it.ifc.matchesIp(parsed.gw) } ?: l3Hits.first()
            mask = gwHit.ifc.mask!!
            val maskNum = num(mask)
            val hitIp = gwHit.ifc.ip!!
            netNum = num(hitIp) and maskNum
            val matchingPool = base.dev.values.flatMap { it.dhcpPools }.firstOrNull { pool ->
                isIP(pool.network) && isIP(pool.mask) &&
                    num(pool.mask!!) == maskNum &&
                    (num(pool.network!!) and maskNum) == netNum &&
                    isIP(pool.defaultRouter) &&
                    (num(pool.defaultRouter!!) and maskNum) == netNum
            }
            val vip = gwHit.ifc.virtualIps.firstOrNull { isIP(it) && it == parsed.gw }
                ?: gwHit.ifc.virtualIps.firstOrNull { isIP(it) }
            gwIp = matchingPool?.defaultRouter ?: vip ?: hitIp
        } else {
            // Fallback for pure L2 segments: infer subnet from addressed sibling hosts on the same segment/VLAN
            val siblingHosts = segHits.filter {
                (it.d.type == "Pc" || it.d.type == "Server") &&
                    isIP(it.ifc.ip) && !it.ifc.ip!!.startsWith("169.254.") && isIP(it.ifc.mask)
            }
            if (siblingHosts.isNotEmpty()) {
                val subnets = siblingHosts.map {
                    (num(it.ifc.ip!!) and num(it.ifc.mask!!)) to num(it.ifc.mask!!)
                }.distinct()
                if (subnets.size != 1) return null
                netNum = subnets[0].first
                mask = siblingHosts[0].ifc.mask!!
                val maskNum = num(mask)
                val sibGw = siblingHosts.mapNotNull { it.d.gw?.takeIf { g -> isIP(g) && (num(g) and maskNum) == netNum } }.distinct()
                gwIp = if (sibGw.size == 1) sibGw[0] else ""
            } else {
                // Fallback if a switch has a management SVI on this VLAN without ip routing enabled
                val sviHits = segHits.filter {
                    it.d.type == "Switch" && base.isSvi(it.ifc.name) && isIP(it.ifc.ip) && isIP(it.ifc.mask)
                }
                val subnets = sviHits.map {
                    (num(it.ifc.ip!!) and num(it.ifc.mask!!)) to num(it.ifc.mask!!)
                }.distinct()
                if (subnets.size != 1) return null
                netNum = subnets[0].first
                mask = sviHits[0].ifc.mask!!
                gwIp = ""
            }
        }

        val resolvedNet = netNum ?: return null
        val resolvedMask = mask ?: return null
        val maskNum = num(resolvedMask)
        val bcastNum = resolvedNet or (maskNum.inv() and 0xFFFF_FFFFL)
        val usedIps = mutableSetOf<String>()
        for (d in base.dev.values) {
            if (isIP(d.ip) && !d.ip!!.startsWith("169.254.")) usedIps.add(d.ip!!)
            if (isIP(d.gw)) usedIps.add(d.gw!!)
            for (ifc in d.ifs) {
                if (isIP(ifc.ip)) usedIps.add(ifc.ip!!)
                usedIps.addAll(ifc.virtualIps)
            }
        }
        val excluded = base.dev.values.flatMap { it.dhcpExcluded }
        fun isFree(addr: Long): Boolean {
            if (addr <= resolvedNet || addr >= bcastNum) return false
            val s = str(addr)
            if (s == gwIp || s in usedIps) return false
            if (excluded.any { (a, b) -> addr in a..b }) return false
            return true
        }
        var cur = resolvedNet + 2L
        var guard = 0
        while (cur < bcastNum && guard++ < 2048) {
            if (isFree(cur)) return Triple(str(cur), resolvedMask, gwIp)
            cur++
        }
        if (isFree(resolvedNet + 1L)) {
            return Triple(str(resolvedNet + 1L), resolvedMask, gwIp)
        }
        null
    } catch (_: Throwable) {
        null
    }

    /** Clears cached PingSessions / diagnose results (called automatically on eviction or new edits). */
    fun clearCaches() {
        synchronized(sessionCache) { sessionCache.clear() }
        synchronized(diagnoseCache) { diagnoseCache.clear() }
    }

    /** Ready-to-paste Cisco Packet Tracer CLI commands to verify or overcome limits directly. */
    fun verificationCommands(result: ConnectivityResult): String = buildString {
        if (!result.destIp.isNullOrBlank()) appendLine("ping ${result.destIp}")
        appendLine("show ip interface brief")
        appendLine("show ip route")
        when (result.code) {
            "NO_ROUTE", "NOT_ADVERTISED", "AS_MISMATCH", "PASSIVE" -> {
                appendLine("show ip eigrp neighbors")
                appendLine("show ip ospf neighbor")
                appendLine("show ip protocols")
            }
            "ACL_IN", "ACL_OUT" -> appendLine("show access-lists")
            "HOST_UNREACHABLE", "GATEWAY_UNREACHABLE", "VLAN_NOT_ALLOWED", "TRUNK_MISMATCH", "NATIVE_VLAN_MISMATCH", "VLAN_MISMATCH" -> {
                appendLine("show vlan brief")
                appendLine("show interfaces trunk")
            }
            "UNSUPPORTED" -> {
                appendLine("show running-config")
                appendLine("show ip protocols")
            }
        }
    }.trim()
}
