package com.example.packettracer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PingEngineCampusTest {

    @Test
    fun `hsrp vip on mls svi resolves gateway unknown and routes dhcp clients across ip phone and port-channel`() {
        val pc1 = PtNetDevice(
            name = "PC1",
            type = "Pc",
            power = true,
            config = emptyList(),
            ip = null,
            mask = null,
            gw = "10.1.0.1",
            dhcp = true
        )
        val phone1 = PtNetDevice(
            name = "Phone1",
            type = "Pc",
            power = true,
            config = emptyList(),
            ip = null,
            mask = null,
            gw = null,
            dhcp = false,
            passThroughL2 = true
        )
        val asw1 = PtNetDevice(
            name = "ASW-A1",
            type = "Switch",
            power = true,
            config = listOf(
                "interface FastEthernet0/1",
                " switchport mode access",
                " switchport access vlan 10",
                "interface GigabitEthernet0/1",
                " channel-group 1 mode active",
                "interface Port-channel1",
                " switchport mode trunk"
            ),
            ip = null,
            mask = null,
            gw = null
        )
        val dsw1 = PtNetDevice(
            name = "DSW-A1",
            type = "Switch",
            power = true,
            config = listOf(
                "ip routing",
                "interface GigabitEthernet1/0/1",
                " channel-group 1 mode active",
                "interface Port-channel1",
                " switchport mode trunk",
                "interface Vlan10",
                " ip address 10.1.0.2 255.255.255.0",
                " standby 10 ip 10.1.0.1",
                "interface Vlan20",
                " ip address 10.2.0.2 255.255.255.0",
                " standby 20 ip 10.2.0.1",
                "interface GigabitEthernet1/0/2",
                " switchport mode access",
                " switchport access vlan 20",
                "router ospf 1",
                " passive-interface Vlan10",
                " passive-interface Vlan20"
            ),
            ip = null,
            mask = null,
            gw = null
        )
        val pc2 = PtNetDevice(
            name = "PC2",
            type = "Pc",
            power = true,
            config = emptyList(),
            ip = null,
            mask = null,
            gw = "10.2.0.1",
            dhcp = true
        )
        val net = PtNet(
            devices = listOf(pc1, phone1, asw1, dsw1, pc2),
            links = listOf(
                PtNetLink("PC1", "FastEthernet0", "Phone1", "PC"),
                PtNetLink("Phone1", "Switch", "ASW-A1", "FastEthernet0/1"),
                PtNetLink("ASW-A1", "GigabitEthernet0/1", "DSW-A1", "GigabitEthernet1/0/1"),
                PtNetLink("DSW-A1", "GigabitEthernet1/0/2", "PC2", "FastEthernet0")
            )
        )

        val issues = PingEngine.diagnose(net, bestEffort = false)
        assertTrue(
            "Expected no GATEWAY_UNKNOWN for HSRP VIPs, got: $issues",
            issues.none { it.code == "GATEWAY_UNKNOWN" }
        )

        val strict = PingEngine.ping(net, "PC1", "PC2", bestEffort = false)
        assertEquals("NO_DEST_IP", strict.code)

        val bestEffort = PingEngine.ping(net, "PC1", "PC2", bestEffort = true)
        assertEquals("Expected Best-Effort ping to succeed, got: $bestEffort", true, bestEffort.ok)
        assertEquals("OK", bestEffort.code)
        assertTrue(bestEffort.bypassedLines.any { it.contains("PC1 DHCP=") })
        assertTrue(bestEffort.bypassedLines.any { it.contains("PC2 DHCP=") })
    }

    @Test
    fun `interface level ospf forms adjacency and routes across l3 switches`() {
        val dsw1 = PtNetDevice(
            name = "DSW-A1",
            type = "Switch",
            power = true,
            config = listOf(
                "ip routing",
                "interface Vlan10",
                " ip address 10.1.0.1 255.255.255.0",
                " ip ospf 1 area 0",
                "interface GigabitEthernet1/0/24",
                " no switchport",
                " ip address 10.255.0.1 255.255.255.252",
                " ip ospf 1 area 0",
                "router ospf 1",
                " passive-interface Vlan10"
            ),
            ip = null, mask = null, gw = null
        )
        val dsw2 = PtNetDevice(
            name = "DSW-B1",
            type = "Switch",
            power = true,
            config = listOf(
                "ip routing",
                "interface Vlan30",
                " ip address 10.3.0.1 255.255.255.0",
                " ip ospf 1 area 0",
                "interface GigabitEthernet1/0/24",
                " no switchport",
                " ip address 10.255.0.2 255.255.255.252",
                " ip ospf 1 area 0",
                "router ospf 1",
                " passive-interface Vlan30"
            ),
            ip = null, mask = null, gw = null
        )
        val pcA = PtNetDevice("PCA", "Pc", true, emptyList(), "10.1.0.10", "255.255.255.0", "10.1.0.1")
        val pcB = PtNetDevice("PCB", "Pc", true, emptyList(), "10.3.0.10", "255.255.255.0", "10.3.0.1")
        val net = PtNet(
            devices = listOf(pcA, dsw1, dsw2, pcB),
            links = listOf(
                PtNetLink("PCA", "FastEthernet0", "DSW-A1", "GigabitEthernet1/0/1"),
                PtNetLink("DSW-A1", "GigabitEthernet1/0/24", "DSW-B1", "GigabitEthernet1/0/24"),
                PtNetLink("DSW-B1", "GigabitEthernet1/0/1", "PCB", "FastEthernet0")
            )
        )
        // Give access VLANs on Gi1/0/1
        val netWithVlans = net.copy(
            devices = net.devices.map { d ->
                when (d.name) {
                    "DSW-A1" -> d.copy(config = d.config + listOf("interface GigabitEthernet1/0/1", " switchport mode access", " switchport access vlan 10"))
                    "DSW-B1" -> d.copy(config = d.config + listOf("interface GigabitEthernet1/0/1", " switchport mode access", " switchport access vlan 30"))
                    else -> d
                }
            }
        )
        val res = PingEngine.ping(netWithVlans, "PCA", "PCB", bestEffort = true)
        assertEquals("Expected interface-level OSPF ping to succeed, got: $res", true, res.ok)
        val issues = PingEngine.diagnose(netWithVlans, bestEffort = true)
        assertTrue("Expected no NOT_ADVERTISED or PASSIVE issues, got: $issues", issues.isEmpty())
    }

    @Test
    fun `router with default shutdown Vlan1 matches dot1Q subinterface and abbreviated port names`() {
        val pc10 = PtNetDevice("PC10", "Pc", true, emptyList(), "10.10.0.10", "255.255.255.0", "10.10.0.1")
        val branchGw = PtNetDevice(
            name = "Branch_GW",
            type = "Router",
            power = true,
            config = listOf(
                "ip dhcp pool VLAN2",
                " network 192.168.2.0 255.255.255.0",
                " default-router 192.168.2.1",
                "interface Vlan1",
                " shutdown",
                "interface GigabitEthernet0/1",
                " ip address 10.10.0.1 255.255.255.0",
                "interface GigabitEthernet0/3",
                "interface GigabitEthernet0/3.2",
                " encapsulation dot1Q 2",
                " ip address 192.168.2.1 255.255.255.0"
            ),
            ip = null,
            mask = null,
            gw = null
        )
        val sw = PtNetDevice(
            name = "B_S1",
            type = "Switch",
            power = true,
            config = listOf(
                "interface GigabitEthernet0/1",
                " switchport mode trunk",
                "interface FastEthernet0/2",
                " switchport mode access",
                " switchport access vlan 2"
            ),
            ip = null,
            mask = null,
            gw = null
        )
        val pc11 = PtNetDevice("PC11", "Pc", true, emptyList(), null, null, "192.168.2.1", dhcp = true)
        val net = PtNet(
            devices = listOf(pc10, branchGw, sw, pc11),
            links = listOf(
                PtNetLink("PC10", "FastEthernet0", "Branch_GW", "Gig0/1"),
                PtNetLink("Branch_GW", "Gig0/3", "B_S1", "GigabitEthernet0/1"),
                PtNetLink("B_S1", "Fa0/2", "PC11", "FastEthernet0")
            )
        )

        val res = PingEngine.ping(net, "PC10", "PC11", bestEffort = false)
        assertEquals("Expected strict ROAS ping with default Vlan1 to succeed, got: $res", true, res.ok)
        assertEquals("OK", res.code)
        assertTrue(res.why.contains("simulated DHCP lease:"))
        assertFalse(res.why.contains("Best-Effort"))
    }

    @Test
    fun `strict dhcp relay scoping requires ip helper-address on gateway interface`() {
        val pc10 = PtNetDevice("PC10", "Pc", true, emptyList(), "10.10.0.10", "255.255.255.0", "10.10.0.1")
        val baseRouterConfig = listOf(
            "interface Vlan1",
            " shutdown",
            "interface GigabitEthernet0/1",
            " ip address 10.10.0.1 255.255.255.0",
            "interface GigabitEthernet0/3",
            "interface GigabitEthernet0/3.2",
            " encapsulation dot1Q 2",
            " ip address 192.168.2.1 255.255.255.0",
            "interface GigabitEthernet0/9",
            " ip address 10.99.0.2 255.255.255.0",
            " ip helper-address 10.99.0.1"
        )
        val sw = PtNetDevice(
            name = "B_S1",
            type = "Switch",
            power = true,
            config = listOf(
                "interface GigabitEthernet0/1",
                " switchport mode trunk",
                "interface FastEthernet0/2",
                " switchport mode access",
                " switchport access vlan 2"
            ),
            ip = null,
            mask = null,
            gw = null
        )
        val pc11 = PtNetDevice("PC11", "Pc", true, emptyList(), null, null, "192.168.2.1", dhcp = true)
        val links = listOf(
            PtNetLink("PC10", "FastEthernet0", "Branch_GW", "GigabitEthernet0/1"),
            PtNetLink("Branch_GW", "GigabitEthernet0/3", "B_S1", "GigabitEthernet0/1"),
            PtNetLink("B_S1", "FastEthernet0/2", "PC11", "FastEthernet0")
        )

        val unrelatedRelayNet = PtNet(
            devices = listOf(pc10, PtNetDevice("Branch_GW", "Router", true, baseRouterConfig, null, null, null), sw, pc11),
            links = links
        )
        val blocked = PingEngine.ping(unrelatedRelayNet, "PC10", "PC11", bestEffort = false)
        assertEquals("Expected unrelated helper-address not to lease PC11, got: $blocked", false, blocked.ok)
        assertEquals("NO_DEST_IP", blocked.code)

        val scopedRelayConfig = baseRouterConfig.toMutableList().apply {
            val idx = indexOf("interface GigabitEthernet0/3.2")
            add(idx + 3, " ip helper-address 10.99.0.1")
        }
        val scopedRelayNet = PtNet(
            devices = listOf(pc10, PtNetDevice("Branch_GW", "Router", true, scopedRelayConfig, null, null, null), sw, pc11),
            links = links
        )
        val allowed = PingEngine.ping(scopedRelayNet, "PC10", "PC11", bestEffort = false)
        assertEquals("Expected gateway interface helper-address to allow DHCP lease, got: $allowed", true, allowed.ok)
        assertEquals("OK", allowed.code)
    }

    @Test
    fun `connectivity estimator labels simulated dhcp lease without best-effort skipped wording`() {
        val pc10 = PtDevice(
            index = 0, name = "PC10", rawType = "Pc", model = "PC-PT", category = PtDeviceCategory.PC,
            isPoweredOn = true, x = 0f, y = 0f,
            interfaces = listOf(PtInterface("FastEthernet0", "10.10.0.10", "255.255.255.0", adminUp = true, gateway = "10.10.0.1")),
            vlans = emptyList(), gateway = "10.10.0.1", dnsServer = null, runningConfig = null, startupConfig = null,
            staticRoutes = emptyList(), hasIpRouting = false, dynamicRoutingProtocols = emptyList(), hasNat = false
        )
        val gwCfg = listOf(
            "ip dhcp pool VLAN2",
            " network 192.168.2.0 255.255.255.0",
            " default-router 192.168.2.1",
            "interface Vlan1",
            " shutdown",
            "interface GigabitEthernet0/1",
            " ip address 10.10.0.1 255.255.255.0",
            "interface GigabitEthernet0/3",
            "interface GigabitEthernet0/3.2",
            " encapsulation dot1Q 2",
            " ip address 192.168.2.1 255.255.255.0"
        ).joinToString("\n")
        val gw = PtDevice(
            index = 1, name = "Branch_GW", rawType = "Router", model = "1941", category = PtDeviceCategory.ROUTER,
            isPoweredOn = true, x = 100f, y = 0f,
            interfaces = listOf(
                PtInterface("GigabitEthernet0/1", "10.10.0.1", "255.255.255.0", adminUp = true),
                PtInterface("GigabitEthernet0/3", adminUp = true),
                PtInterface("GigabitEthernet0/3.2", "192.168.2.1", "255.255.255.0", adminUp = true, encapsulationDot1Q = 2, isSubinterface = true, parentInterfaceName = "GigabitEthernet0/3")
            ),
            vlans = emptyList(), gateway = null, dnsServer = null, runningConfig = gwCfg, startupConfig = null,
            staticRoutes = emptyList(), hasIpRouting = true, dynamicRoutingProtocols = emptyList(), hasNat = false
        )
        val swCfg = listOf(
            "interface GigabitEthernet0/1",
            " switchport mode trunk",
            "interface FastEthernet0/2",
            " switchport mode access",
            " switchport access vlan 2"
        ).joinToString("\n")
        val sw = PtDevice(
            index = 2, name = "B_S1", rawType = "Switch", model = "2960-24TT", category = PtDeviceCategory.SWITCH,
            isPoweredOn = true, x = 200f, y = 0f,
            interfaces = listOf(
                PtInterface("GigabitEthernet0/1", adminUp = true, switchportMode = PtSwitchportMode.TRUNK),
                PtInterface("FastEthernet0/2", adminUp = true, switchportMode = PtSwitchportMode.ACCESS, accessVlan = 2)
            ),
            vlans = listOf(PtVlan(2, "VLAN0002")), gateway = null, dnsServer = null, runningConfig = swCfg, startupConfig = null,
            staticRoutes = emptyList(), hasIpRouting = false, dynamicRoutingProtocols = emptyList(), hasNat = false
        )
        val pc11 = PtDevice(
            index = 3, name = "PC11", rawType = "Pc", model = "PC-PT", category = PtDeviceCategory.PC,
            isPoweredOn = true, x = 300f, y = 0f,
            interfaces = listOf(PtInterface("FastEthernet0", adminUp = true, dhcpEnabled = true, gateway = "192.168.2.1")),
            vlans = emptyList(), gateway = "192.168.2.1", dnsServer = null, runningConfig = null, startupConfig = null,
            staticRoutes = emptyList(), hasIpRouting = false, dynamicRoutingProtocols = emptyList(), hasNat = false
        )
        val doc = PtDocument(
            fileName = "branch.pka", ptVersion = "9.0.0", isActivity = false, sanitizedXml = "<PACKETTRACER5/>",
            pipelineUsed = "Test", rawByteCount = 100, rawXmlCharCount = 100, strippedSections = emptyList(),
            devices = listOf(pc10, gw, sw, pc11),
            links = listOf(
                PtLink(0, 0, "FastEthernet0", 1, "Gig0/1", PtCableType.CROSSOVER, true),
                PtLink(1, 1, "Gig0/3", 2, "GigabitEthernet0/1", PtCableType.STRAIGHT_THROUGH, true),
                PtLink(2, 2, "Fa0/2", 3, "FastEthernet0", PtCableType.STRAIGHT_THROUGH, true)
            ),
            notes = emptyList(), shapes = emptyList(), instructionPages = emptyList()
        )

        val est = ConnectivityEstimator.estimate(doc, 0, 3, bestEffort = false)
        assertEquals("Expected reachable verdict, got: $est", ConnectivityVerdict.LIKELY_REACHABLE, est.verdict)
        assertTrue(
            "Expected Simulated DHCP lease wording, got: ${est.uncertaintyReasons}",
            est.uncertaintyReasons.any { it.startsWith("Simulated DHCP lease:") }
        )
        assertFalse(
            "Did not expect Best-Effort skipped wording, got: ${est.uncertaintyReasons}",
            est.uncertaintyReasons.any { it.contains("Best-Effort skipped") }
        )
    }

    @Test
    fun `autofix normalizes abbreviated ports and handles extra whitespace safely`() {
        val router = PtNetDevice(
            name = "R1",
            type = "Router",
            power = true,
            config = listOf(
                "interface GigabitEthernet0/0",
                " ip address   10.0.0.1   255.255.255.0",
                " shutdown"
            ),
            ip = null,
            mask = null,
            gw = null
        )
        val host = PtNetDevice("PC1", "Pc", true, emptyList(), "10.0.0.10", "255.255.255.0", null)
        val net = PtNet(
            devices = listOf(router, host),
            links = listOf(PtNetLink("R1", "Gig0/0", "PC1", "FastEthernet0"))
        )

        val result = AutoFix.apply(PtCli(net), bestEffort = false)
        val fixedRouter = result.net.devices.first { it.name == "R1" }
        val fixedHost = result.net.devices.first { it.name == "PC1" }
        assertFalse("Expected shutdown to be removed from GigabitEthernet0/0", " shutdown" in fixedRouter.config)
        assertEquals("10.0.0.1", fixedHost.gw)
        assertTrue(result.changes.any { it.contains("no shutdown") })
    }

    @Test
    fun `diagnose detects trunk mismatch, native vlan mismatch, vlan not allowed, and gateway subnet error`() {
        val pcA1 = PtNetDevice("PC-A1", "Pc", true, emptyList(), "192.168.10.11", "255.255.255.0", "192.168.10.1")
        val pcB2 = PtNetDevice("PC-B2", "Pc", true, emptyList(), "192.168.20.12", "255.255.255.0", "192.168.1.1")
        val sw1 = PtNetDevice(
            name = "SW1",
            type = "Switch",
            power = true,
            config = listOf(
                "interface FastEthernet0/1",
                " switchport mode access",
                " switchport access vlan 10",
                "interface GigabitEthernet0/1",
                " switchport mode trunk",
                " switchport trunk native vlan 99",
                " switchport trunk allowed vlan 10"
            ),
            ip = null,
            mask = null,
            gw = null
        )
        val sw2 = PtNetDevice(
            name = "SW2",
            type = "Switch",
            power = true,
            config = listOf(
                "interface GigabitEthernet0/1",
                " switchport mode trunk",
                " switchport trunk native vlan 1",
                " switchport trunk allowed vlan 10,20",
                "interface FastEthernet0/2",
                " switchport mode access",
                " switchport access vlan 20",
                "interface GigabitEthernet0/2",
                " switchport mode access",
                " switchport access vlan 1"
            ),
            ip = null,
            mask = null,
            gw = null
        )
        val r1 = PtNetDevice(
            name = "R1",
            type = "Router",
            power = true,
            config = listOf(
                "interface GigabitEthernet0/0",
                "interface GigabitEthernet0/0.20",
                " encapsulation dot1Q 20",
                " ip address 192.168.20.1 255.255.255.0"
            ),
            ip = null,
            mask = null,
            gw = null
        )
        val net = PtNet(
            devices = listOf(pcA1, sw1, sw2, pcB2, r1),
            links = listOf(
                PtNetLink("PC-A1", "FastEthernet0", "SW1", "FastEthernet0/1"),
                PtNetLink("SW1", "GigabitEthernet0/1", "SW2", "GigabitEthernet0/1"),
                PtNetLink("SW2", "FastEthernet0/2", "PC-B2", "FastEthernet0"),
                PtNetLink("SW2", "GigabitEthernet0/2", "R1", "GigabitEthernet0/0")
            )
        )

        val issues = PingEngine.diagnose(net, bestEffort = false)
        val codes = issues.map { it.code }.toSet()
        assertTrue("Expected GATEWAY_SUBNET in $codes", "GATEWAY_SUBNET" in codes)
        assertTrue("Expected NATIVE_VLAN_MISMATCH in $codes", "NATIVE_VLAN_MISMATCH" in codes)
        assertTrue("Expected TRUNK_MISMATCH in $codes", "TRUNK_MISMATCH" in codes)
        assertTrue("Expected VLAN_NOT_ALLOWED in $codes", "VLAN_NOT_ALLOWED" in codes)
    }

    @Test
    fun `wireless router bridges wlan clients at l2 and routes wan traffic with nat overload`() {
        val wirelessRouter = PtDevice(
            index = 0,
            name = "Wireless Router0",
            rawType = "WirelessRouter",
            model = "WRT300N",
            category = PtDeviceCategory.WIRELESS_ROUTER,
            isPoweredOn = true,
            x = 100f,
            y = 100f,
            interfaces = listOf(
                PtInterface("Vlan1", "192.168.0.1", "255.255.255.0", adminUp = true, isSvi = true),
                PtInterface("Internet", "209.165.200.2", "255.255.255.252", adminUp = true, switchportMode = PtSwitchportMode.ROUTED),
                PtInterface("Wireless0", adminUp = true)
            ),
            vlans = emptyList(),
            gateway = null,
            dnsServer = null,
            runningConfig = null,
            startupConfig = null,
            staticRoutes = listOf(PtStaticRoute("0.0.0.0", "0.0.0.0", "209.165.200.1", null)),
            hasIpRouting = true,
            dynamicRoutingProtocols = emptyList(),
            hasNat = true
        )
        val tablet = PtDevice(
            index = 1,
            name = "Tablet PC0",
            rawType = "WirelessEndDevice",
            model = "TabletPC-PT",
            category = PtDeviceCategory.PC,
            isPoweredOn = true,
            x = 60f,
            y = 200f,
            interfaces = listOf(PtInterface("Wireless0", "192.168.0.101", "255.255.255.0", adminUp = true, gateway = "192.168.0.1")),
            vlans = emptyList(),
            gateway = "192.168.0.1",
            dnsServer = null,
            runningConfig = null,
            startupConfig = null,
            staticRoutes = emptyList(),
            hasIpRouting = false,
            dynamicRoutingProtocols = emptyList(),
            hasNat = false
        )
        val phone = PtDevice(
            index = 2,
            name = "Smartphone0",
            rawType = "WirelessEndDevice",
            model = "Smartphone-PT",
            category = PtDeviceCategory.PC,
            isPoweredOn = true,
            x = 140f,
            y = 200f,
            interfaces = listOf(PtInterface("Wireless0", "192.168.0.102", "255.255.255.0", adminUp = true, gateway = "192.168.0.1")),
            vlans = emptyList(),
            gateway = "192.168.0.1",
            dnsServer = null,
            runningConfig = null,
            startupConfig = null,
            staticRoutes = emptyList(),
            hasIpRouting = false,
            dynamicRoutingProtocols = emptyList(),
            hasNat = false
        )
        val server = PtDevice(
            index = 3,
            name = "Web Server",
            rawType = "Server",
            model = "Server-PT",
            category = PtDeviceCategory.SERVER,
            isPoweredOn = true,
            x = 260f,
            y = 100f,
            interfaces = listOf(PtInterface("FastEthernet0", "209.165.200.1", "255.255.255.252", adminUp = true)),
            vlans = emptyList(),
            gateway = null,
            dnsServer = null,
            runningConfig = null,
            startupConfig = null,
            staticRoutes = emptyList(),
            hasIpRouting = false,
            dynamicRoutingProtocols = emptyList(),
            hasNat = false
        )
        val doc = PtDocument(
            fileName = "wireless.pka",
            ptVersion = "8.2",
            isActivity = true,
            sanitizedXml = "<PACKETTRACER5/>",
            pipelineUsed = "Test",
            rawByteCount = 100,
            rawXmlCharCount = 100,
            strippedSections = emptyList(),
            devices = listOf(wirelessRouter, tablet, phone, server),
            links = listOf(
                PtLink(0, 1, "Wireless0", 0, "Wireless0", PtCableType.WIRELESS, true),
                PtLink(1, 2, "Wireless0", 0, "Wireless0", PtCableType.WIRELESS, true),
                PtLink(2, 0, "Internet", 3, "FastEthernet0", PtCableType.CROSSOVER, true)
            ),
            notes = emptyList(),
            shapes = emptyList(),
            instructionPages = emptyList()
        )
        val net = PingEngine.toNet(doc)
        val l2Ping = PingEngine.ping(net, "Tablet PC0", "Smartphone0", bestEffort = false)
        assertEquals("Expected WLAN L2 ping to succeed, got: $l2Ping", true, l2Ping.ok)

        val wanPing = PingEngine.ping(net, "Smartphone0", "Web Server", bestEffort = false)
        assertEquals("Expected WAN NAT overload ping to succeed, got: $wanPing", true, wanPing.ok)
    }

    @Test
    fun `ip phone voice vlan receives dhcp lease while pc shares access vlan and ospf default-information originate always routes to isp`() {
        val pc = PtNetDevice("PC1", "Pc", true, emptyList(), "10.1.0.10", "255.255.255.0", "10.1.0.1")
        val phone = PtNetDevice(
            name = "Phone1",
            type = "Pc",
            power = true,
            config = emptyList(),
            ip = null,
            mask = null,
            gw = null,
            dhcp = true,
            passThroughL2 = true,
            isIpPhone = true
        )
        val sw = PtNetDevice(
            name = "ASW1",
            type = "Switch",
            power = true,
            config = listOf(
                "interface FastEthernet0/1",
                " switchport mode access",
                " switchport access vlan 10",
                " switchport voice vlan 50",
                "interface GigabitEthernet0/1",
                " switchport mode trunk"
            ),
            ip = null,
            mask = null,
            gw = null
        )
        val r2 = PtNetDevice(
            name = "R2",
            type = "Router",
            power = true,
            config = listOf(
                "ip dhcp pool VOICE",
                " network 10.50.0.0 255.255.255.0",
                " default-router 10.50.0.1",
                "interface GigabitEthernet0/0",
                "interface GigabitEthernet0/0.10",
                " encapsulation dot1Q 10",
                " ip address 10.1.0.1 255.255.255.0",
                "interface GigabitEthernet0/0.50",
                " encapsulation dot1Q 50",
                " ip address 10.50.0.1 255.255.255.0",
                "interface GigabitEthernet0/1",
                " ip address 10.255.12.2 255.255.255.252",
                "router ospf 1",
                " network 10.1.0.0 0.0.0.255 area 0",
                " network 10.50.0.0 0.0.0.255 area 0",
                " network 10.255.12.0 0.0.0.3 area 0"
            ),
            ip = null,
            mask = null,
            gw = null
        )
        val r1 = PtNetDevice(
            name = "R1",
            type = "Router",
            power = true,
            config = listOf(
                "ip route 0.0.0.0 0.0.0.0 203.0.113.2 permanent name ISP_A",
                "interface GigabitEthernet0/1",
                " ip address 10.255.12.1 255.255.255.252",
                "interface GigabitEthernet0/0",
                " ip address 203.0.113.1 255.255.255.252",
                "interface Loopback0",
                " ip address 1.1.1.1 255.255.255.255",
                "router ospf 1",
                " network 10.255.12.0 0.0.0.3 area 0",
                " default-information originate always"
            ),
            ip = null,
            mask = null,
            gw = null
        )
        val isp = PtNetDevice(
            name = "ISP-A",
            type = "Router",
            power = true,
            config = listOf(
                "ip route 10.0.0.0 255.0.0.0 GigabitEthernet0/0 203.0.113.1",
                "interface GigabitEthernet0/0",
                " ip address 203.0.113.2 255.255.255.252",
                "interface Loopback0",
                " ip address 8.8.8.8 255.255.255.255"
            ),
            ip = null,
            mask = null,
            gw = null
        )
        val net = PtNet(
            devices = listOf(pc, phone, sw, r2, r1, isp),
            links = listOf(
                PtNetLink("PC1", "FastEthernet0", "Phone1", "PC"),
                PtNetLink("Phone1", "Switch", "ASW1", "FastEthernet0/1"),
                PtNetLink("ASW1", "GigabitEthernet0/1", "R2", "GigabitEthernet0/0"),
                PtNetLink("R2", "GigabitEthernet0/1", "R1", "GigabitEthernet0/1"),
                PtNetLink("R1", "GigabitEthernet0/0", "ISP-A", "GigabitEthernet0/0")
            )
        )

        val pcToPhone = PingEngine.ping(net, "PC1", "Phone1", bestEffort = false)
        assertEquals("Expected PC1 -> Phone1 (voice VLAN DHCP) ping to succeed, got: $pcToPhone", true, pcToPhone.ok)
        assertTrue(pcToPhone.why.contains("10.50.0."))

        val pcToIsp = PingEngine.ping(net, "PC1", "ISP-A", bestEffort = false)
        assertEquals("Expected PC1 -> ISP-A via OSPF default-information originate always to succeed, got: $pcToIsp", true, pcToIsp.ok)

        val r1ToIsp = PingEngine.ping(net, "R1", "ISP-A", bestEffort = false)
        assertEquals("Expected R1 -> ISP-A (multi-interface router target) ping to succeed, got: $r1ToIsp", true, r1ToIsp.ok)
    }

    @Test
    fun `parser synthesizes wireless link for laptop with wireless module`() {
        val xml = """
            <PACKETTRACER5>
              <VERSION>8.2.2</VERSION>
              <NETWORK>
                <DEVICES>
                  <DEVICE>
                    <ENGINE>
                      <NAME>LWAP1</NAME>
                      <TYPE model="3702i" customModel="">AccessPoint</TYPE>
                      <POWER>true</POWER>
                      <MODULE>
                        <SLOT>
                          <PORT><TYPE>FastEthernet0</TYPE></PORT>
                          <PORT><TYPE>Dot11Radio0</TYPE></PORT>
                        </SLOT>
                      </MODULE>
                    </ENGINE>
                    <WORKSPACE><LOGICAL><X>100</X><Y>100</Y></LOGICAL></WORKSPACE>
                  </DEVICE>
                  <DEVICE>
                    <ENGINE>
                      <NAME>Laptop1</NAME>
                      <TYPE model="Laptop-PT" customModel="">Laptop</TYPE>
                      <POWER>true</POWER>
                      <MODULE>
                        <SLOT>
                          <NAME>PT-LAPTOP-NM-1W</NAME>
                          <PORT>
                            <TYPE>Wireless0</TYPE>
                            <IP>10.1.0.50</IP>
                            <SUBNET>255.255.255.0</SUBNET>
                          </PORT>
                        </SLOT>
                      </MODULE>
                    </ENGINE>
                    <WORKSPACE><LOGICAL><X>160</X><Y>140</Y></LOGICAL></WORKSPACE>
                  </DEVICE>
                </DEVICES>
                <LINKS/>
              </NETWORK>
            </PACKETTRACER5>
        """.trimIndent()
        val decoded = PacketTracerDecodeResult.Success(
            sanitizedXml = xml,
            rawByteCount = xml.length,
            rawXmlCharCount = xml.length,
            pipelineUsed = "Test",
            isActivity = false,
            strippedSections = emptyList()
        )
        val doc = PacketTracerParser.parse("campus.pka", decoded)
        assertEquals(PtDeviceCategory.ACCESS_POINT, doc.devices.first { it.name == "LWAP1" }.category)
        assertEquals(PtDeviceCategory.LAPTOP, doc.devices.first { it.name == "Laptop1" }.category)
        assertTrue(
            "Expected synthesized wireless link between Laptop1 and LWAP1, got: ${doc.links}",
            doc.links.any { l ->
                l.cableType == PtCableType.WIRELESS &&
                    setOf(doc.devices[l.fromDeviceIndex].name, doc.devices[l.toDeviceIndex].name) == setOf("Laptop1", "LWAP1")
            }
        )
    }

    @Test
    fun `l2 trunk lab pinpoints vlan_not_allowed switchport on same-subnet ping and strips pt9 script bloat`() {
        val sw1 = PtNetDevice(
            name = "SW1",
            type = "Switch",
            power = true,
            config = listOf(
                "interface FastEthernet0/1",
                " switchport mode access",
                " switchport access vlan 10",
                "interface FastEthernet0/2",
                " switchport mode access",
                " switchport access vlan 20",
                "interface GigabitEthernet0/1",
                " switchport mode trunk",
                " switchport trunk native vlan 99",
                " switchport trunk allowed vlan 10,99"
            ),
            ip = null, mask = null, gw = null
        )
        val sw2 = PtNetDevice(
            name = "SW2",
            type = "Switch",
            power = true,
            config = listOf(
                "interface FastEthernet0/1",
                " switchport mode access",
                " switchport access vlan 10",
                "interface FastEthernet0/2",
                " switchport mode access",
                " switchport access vlan 20",
                "interface GigabitEthernet0/1",
                " switchport mode trunk",
                " switchport trunk native vlan 1",
                " switchport trunk allowed vlan 10,20,99"
            ),
            ip = null, mask = null, gw = null
        )
        val pcA1 = PtNetDevice("PC-A1", "Pc", true, emptyList(), "192.168.10.11", "255.255.255.0", "192.168.1.1")
        val pcB1 = PtNetDevice("PC-B1", "Pc", true, emptyList(), "192.168.20.11", "255.255.255.0", "192.168.1.1")
        val pcA2 = PtNetDevice("PC-A2", "Pc", true, emptyList(), "192.168.10.12", "255.255.255.0", "192.168.1.1")
        val pcB2 = PtNetDevice("PC-B2", "Pc", true, emptyList(), "192.168.20.12", "255.255.255.0", "192.168.1.1")
        val net = PtNet(
            devices = listOf(sw1, sw2, pcA1, pcB1, pcA2, pcB2),
            links = listOf(
                PtNetLink("SW1", "GigabitEthernet0/1", "SW2", "GigabitEthernet0/1"),
                PtNetLink("SW1", "FastEthernet0/1", "PC-A1", "FastEthernet0"),
                PtNetLink("SW1", "FastEthernet0/2", "PC-B1", "FastEthernet0"),
                PtNetLink("SW2", "FastEthernet0/1", "PC-A2", "FastEthernet0"),
                PtNetLink("SW2", "FastEthernet0/2", "PC-B2", "FastEthernet0")
            )
        )

        val b1ToB2 = PingEngine.ping(net, "PC-B1", "PC-B2", bestEffort = false)
        assertEquals(false, b1ToB2.ok)
        assertEquals("VLAN_NOT_ALLOWED", b1ToB2.code)
        assertEquals("SW1", b1ToB2.device)
        assertTrue("Expected path to reach SW1, got: ${b1ToB2.path}", b1ToB2.path == listOf("PC-B1", "SW1"))
        assertTrue("Expected Gi0/1 in reason: ${b1ToB2.why}", b1ToB2.why.contains("GigabitEthernet0/1"))

        val a1ToB1 = PingEngine.ping(net, "PC-A1", "PC-B1", bestEffort = false)
        assertEquals(false, a1ToB1.ok)
        assertEquals("GATEWAY_SUBNET", a1ToB1.code)
        assertTrue("Expected no-router hint: ${a1ToB1.why}", a1ToB1.why.contains("no router", ignoreCase = true))

        val rawXml = """
            <PACKETTRACER5>
              <VERSION>9.0.0.0810</VERSION>
              <PIXMAPBANK>HUGE_PIXMAP_DATA</PIXMAPBANK>
              <NETWORK><DEVICES/><LINKS/></NETWORK>
              <OPTIONS>
                <IPC_MANAGER><TRUSTED_PUBLISHERS><CERTIFICATE>SECRET_CERT</CERTIFICATE></TRUSTED_PUBLISHERS></IPC_MANAGER>
                <SCRIPT_MODULE_MANAGER><SCRIPT_MODULES><SCRIPT_MODULE><CONTENT>BIG_BASE64</CONTENT></SCRIPT_MODULE></SCRIPT_MODULES></SCRIPT_MODULE_MANAGER>
              </OPTIONS>
            </PACKETTRACER5>
        """.trimIndent()
        val decoded = PacketTracerCrypto.decodeBytes(rawXml.toByteArray(Charsets.UTF_8), "trunks.pkt") as PacketTracerDecodeResult.Success
        assertFalse(decoded.sanitizedXml.contains("HUGE_PIXMAP_DATA"))
        assertFalse(decoded.sanitizedXml.contains("SECRET_CERT"))
        assertFalse(decoded.sanitizedXml.contains("BIG_BASE64"))
        assertTrue("SCRIPT_MODULE_MANAGER" in decoded.strippedSections)

        // Diagnose line formatting checks
        val diagBefore = PingEngine.diagnose(net, bestEffort = false)
        val nativeIssue = diagBefore.first { it.code == "NATIVE_VLAN_MISMATCH" }
        assertFalse("Config line should not look like invalid CLI '!=': ${nativeIssue.line}", nativeIssue.line.contains("!="))
        assertTrue(diagBefore.first { it.code == "GATEWAY_SUBNET" }.how.contains("no router", ignoreCase = true))

        // AutoFix repairs VLAN_NOT_ALLOWED and unambiguous NATIVE_VLAN_MISMATCH (99 vs default 1)
        val autoFixed = AutoFix.apply(PtCli(net), bestEffort = false)
        assertTrue("Expected AutoFix changes, got empty", autoFixed.changes.isNotEmpty())
        assertEquals(true, PingEngine.ping(autoFixed.net, "PC-B1", "PC-B2", bestEffort = false).ok)
        assertEquals(true, PingEngine.ping(autoFixed.net, "PC-A1", "PC-A2", bestEffort = false).ok)
        val diagAfter = PingEngine.diagnose(autoFixed.net, bestEffort = false)
        assertFalse("Expected VLAN_NOT_ALLOWED resolved after AutoFix", diagAfter.any { it.code == "VLAN_NOT_ALLOWED" })
        assertFalse("Expected NATIVE_VLAN_MISMATCH resolved after AutoFix", diagAfter.any { it.code == "NATIVE_VLAN_MISMATCH" })

        // PtCli `switchport trunk allowed vlan add 20` preserves existing 10,99
        val manualCli = PtCli(net).apply { writeMode = true }
        manualCli.run("SW1", "enable")
        manualCli.run("SW1", "configure terminal")
        manualCli.run("SW1", "interface GigabitEthernet0/1")
        manualCli.run("SW1", "switchport trunk allowed vlan add 20")
        assertEquals(true, PingEngine.ping(manualCli.net, "PC-B1", "PC-B2", bestEffort = false).ok)
        assertEquals(true, PingEngine.ping(manualCli.net, "PC-A1", "PC-A2", bestEffort = false).ok)
    }

    @Test
    fun `static unconfigured devices do not offer Best-Effort Auto DHCP retry`() {
        val staticBlankPc1 = PtDevice(
            index = 0, name = "PC1", rawType = "Pc", model = "PC-PT", category = PtDeviceCategory.PC,
            isPoweredOn = true, x = 0f, y = 0f,
            interfaces = listOf(PtInterface("FastEthernet0", adminUp = true, dhcpEnabled = false)),
            vlans = emptyList(), gateway = null, dnsServer = null, runningConfig = null, startupConfig = null,
            staticRoutes = emptyList(), hasIpRouting = false, dynamicRoutingProtocols = emptyList(), hasNat = false
        )
        val staticBlankPc2 = PtDevice(
            index = 1, name = "PC2", rawType = "Pc", model = "PC-PT", category = PtDeviceCategory.PC,
            isPoweredOn = true, x = 100f, y = 0f,
            interfaces = listOf(PtInterface("FastEthernet0", adminUp = true, dhcpEnabled = false)),
            vlans = emptyList(), gateway = null, dnsServer = null, runningConfig = null, startupConfig = null,
            staticRoutes = emptyList(), hasIpRouting = false, dynamicRoutingProtocols = emptyList(), hasNat = false
        )
        val sw = PtDevice(
            index = 2, name = "SW1", rawType = "Switch", model = "2960-24TT", category = PtDeviceCategory.SWITCH,
            isPoweredOn = true, x = 50f, y = 0f,
            interfaces = listOf(
                PtInterface("FastEthernet0/1", adminUp = true),
                PtInterface("FastEthernet0/2", adminUp = true)
            ),
            vlans = emptyList(), gateway = null, dnsServer = null, runningConfig = null, startupConfig = null,
            staticRoutes = emptyList(), hasIpRouting = false, dynamicRoutingProtocols = emptyList(), hasNat = false
        )
        val doc = PtDocument(
            fileName = "starter.pkt", ptVersion = "8.2.2", isActivity = false, sanitizedXml = "<PACKETTRACER5/>",
            pipelineUsed = "Test", rawByteCount = 100, rawXmlCharCount = 100, strippedSections = emptyList(),
            devices = listOf(staticBlankPc1, staticBlankPc2, sw),
            links = listOf(
                PtLink(0, 0, "FastEthernet0", 2, "FastEthernet0/1", PtCableType.STRAIGHT_THROUGH, true),
                PtLink(1, 1, "FastEthernet0", 2, "FastEthernet0/2", PtCableType.STRAIGHT_THROUGH, true)
            ),
            notes = emptyList(), shapes = emptyList(), instructionPages = emptyList()
        )
        val staticEst = ConnectivityEstimator.estimate(doc, 0, 1, bestEffort = false)
        assertEquals("NO_DEST_IP", staticEst.code)
        assertFalse(
            "Static unconfigured endpoint must not offer Best-Effort Auto DHCP button",
            staticEst.supportsBestEffortRetry()
        )

        val dhcpBlankPc2 = staticBlankPc2.copy(
            interfaces = listOf(PtInterface("FastEthernet0", adminUp = true, dhcpEnabled = true))
        )
        val dhcpDoc = doc.copy(devices = listOf(staticBlankPc1, dhcpBlankPc2, sw))
        val dhcpEst = ConnectivityEstimator.estimate(dhcpDoc, 0, 1, bestEffort = false)
        assertEquals("NO_DEST_IP", dhcpEst.code)
        assertTrue(
            "DHCP client without lease should offer Best-Effort Auto DHCP button",
            dhcpEst.supportsBestEffortRetry()
        )
    }

    @Test
    fun `autofix repairs duplicate ips, ospf duplicate router-ids, and unambiguous no_ip hosts`() {
        val mls1 = PtNetDevice(
            name = "MLS1",
            type = "Switch",
            power = true,
            config = listOf(
                "ip routing",
                "interface Vlan10",
                " ip address 192.168.10.1 255.255.255.0",
                "interface GigabitEthernet0/1",
                " switchport mode trunk",
                " switchport trunk allowed vlan 10,20",
                "interface GigabitEthernet0/2",
                " switchport mode access",
                " switchport access vlan 10",
                "router ospf 1",
                " router-id 1.1.1.1"
            ),
            ip = null,
            mask = null,
            gw = null
        )
        val mls2 = PtNetDevice(
            name = "MLS2",
            type = "Switch",
            power = true,
            config = listOf(
                "ip routing",
                "interface Vlan10",
                " ip address 192.168.10.1 255.255.255.0",
                "interface GigabitEthernet0/1",
                " switchport mode trunk",
                " switchport trunk allowed vlan 10",
                "interface GigabitEthernet0/2",
                " switchport mode access",
                " switchport access vlan 10",
                "router ospf 1",
                " router-id 1.1.1.1"
            ),
            ip = null,
            mask = null,
            gw = null
        )
        val pcFixed = PtNetDevice("PC1", "Pc", true, emptyList(), "192.168.10.11", "255.255.255.0", "192.168.10.1")
        val pcNoIp = PtNetDevice("PC3", "Pc", true, emptyList(), null, null, null, dhcp = false)
        val net = PtNet(
            devices = listOf(mls1, mls2, pcFixed, pcNoIp),
            links = listOf(
                PtNetLink("MLS1", "GigabitEthernet0/1", "MLS2", "GigabitEthernet0/1"),
                PtNetLink("MLS1", "GigabitEthernet0/2", "PC1", "FastEthernet0"),
                PtNetLink("MLS2", "GigabitEthernet0/2", "PC3", "FastEthernet0")
            )
        )

        val beforeIssues = PingEngine.diagnose(net, bestEffort = false).map { it.code }.toSet()
        assertTrue("Expected DUPLICATE_IP in $beforeIssues", "DUPLICATE_IP" in beforeIssues)
        assertTrue("Expected OSPF_DUPLICATE_RID in $beforeIssues", "OSPF_DUPLICATE_RID" in beforeIssues)
        assertTrue("Expected NO_IP in $beforeIssues", "NO_IP" in beforeIssues)

        val result = AutoFix.apply(PtCli(net), bestEffort = false)
        assertTrue("Expected AutoFix changes, got empty", result.changes.isNotEmpty())
        val afterIssues = PingEngine.diagnose(result.net, bestEffort = false)
        assertTrue(
            "Expected 0 remaining issues after AutoFix, got: $afterIssues",
            afterIssues.isEmpty()
        )
        val pc3After = result.net.devices.first { it.name == "PC3" }
        assertTrue("Expected PC3 to receive 192.168.10.x IP, got ${pc3After.ip}", pc3After.ip?.startsWith("192.168.10.") == true)
        assertTrue("Expected PC3 gateway on 192.168.10.0/24, got ${pc3After.gw}", pc3After.gw in setOf("192.168.10.1", "192.168.10.254"))
        assertEquals(true, PingEngine.ping(result.net, "PC1", "PC3", bestEffort = false).ok)
    }

    @Test
    fun `pka writer round-trips autofix duplicate ip and no_ip fixes cleanly`() {
        val rawXml = """
            <PACKETTRACER5>
              <VERSION>9.0.0.0810</VERSION>
              <NETWORK>
                <DEVICES>
                  <DEVICE>
                    <ENGINE>
                      <NAME>R1</NAME>
                      <TYPE model="2911" customModel="">Router</TYPE>
                      <POWER>true</POWER>
                      <RUNNINGCONFIG>
                        <LINE>interface GigabitEthernet0/0</LINE>
                        <LINE> no ip address</LINE>
                        <LINE>interface GigabitEthernet0/1</LINE>
                        <LINE> ip address 192.168.1.2 255.255.255.0</LINE>
                      </RUNNINGCONFIG>
                      <STARTUPCONFIG>
                        <LINE>interface GigabitEthernet0/0</LINE>
                        <LINE> no ip address</LINE>
                        <LINE>interface GigabitEthernet0/1</LINE>
                        <LINE> ip address 192.168.1.2 255.255.255.0</LINE>
                      </STARTUPCONFIG>
                      <MODULE><SLOT>
                        <PORT><TYPE>eCopperGigabitEthernet</TYPE><IP/><SUBNET/></PORT>
                        <PORT><TYPE>eCopperGigabitEthernet</TYPE><IP>192.168.1.2</IP><SUBNET>255.255.255.0</SUBNET></PORT>
                      </SLOT></MODULE>
                    </ENGINE>
                    <WORKSPACE><LOGICAL><X>100</X><Y>100</Y></LOGICAL></WORKSPACE>
                  </DEVICE>
                  <DEVICE>
                    <ENGINE>
                      <NAME>ASA4</NAME>
                      <TYPE model="5506-X" customModel="">ASA</TYPE>
                      <POWER>true</POWER>
                      <RUNNINGCONFIG>
                        <LINE>interface GigabitEthernet1/1</LINE>
                        <LINE> ip address 192.168.1.2 255.255.255.0</LINE>
                      </RUNNINGCONFIG>
                      <STARTUPCONFIG>
                        <LINE>interface GigabitEthernet1/1</LINE>
                        <LINE> ip address 192.168.1.2 255.255.255.0</LINE>
                      </STARTUPCONFIG>
                      <MODULE><SLOT>
                        <PORT><TYPE>eCopperGigabitEthernet</TYPE><IP>192.168.1.2</IP><SUBNET>255.255.255.0</SUBNET></PORT>
                      </SLOT></MODULE>
                    </ENGINE>
                    <WORKSPACE><LOGICAL><X>200</X><Y>100</Y></LOGICAL></WORKSPACE>
                  </DEVICE>
                  <DEVICE>
                    <ENGINE>
                      <NAME>PC3</NAME>
                      <TYPE model="PC-PT" customModel="">Pc</TYPE>
                      <POWER>true</POWER>
                      <GATEWAY/>
                      <MODULE><SLOT>
                        <PORT><TYPE>eBluetooth</TYPE><IP/><SUBNET/><PORT_GATEWAY/><PORT_DHCP_ENABLE>false</PORT_DHCP_ENABLE></PORT>
                        <PORT><TYPE>eCopperFastEthernet</TYPE><IP/><SUBNET/><PORT_GATEWAY/><PORT_DHCP_ENABLE>false</PORT_DHCP_ENABLE></PORT>
                      </SLOT></MODULE>
                    </ENGINE>
                    <WORKSPACE><LOGICAL><X>100</X><Y>200</Y></LOGICAL></WORKSPACE>
                  </DEVICE>
                </DEVICES>
                <LINKS>
                  <LINK><CABLE><FUNCTIONAL>true</FUNCTIONAL><FROM>R1</FROM><PORT>GigabitEthernet0/1</PORT><TO>PC3</TO><PORT>FastEthernet0</PORT><TYPE>eCrossOver</TYPE></CABLE></LINK>
                  <LINK><CABLE><FUNCTIONAL>true</FUNCTIONAL><FROM>R1</FROM><PORT>GigabitEthernet0/0</PORT><TO>ASA4</TO><PORT>GigabitEthernet1/1</PORT><TYPE>eCrossOver</TYPE></CABLE></LINK>
                </LINKS>
              </NETWORK>
            </PACKETTRACER5>
        """.trimIndent()
        val encrypted = PkaWriter.encrypt(rawXml.toByteArray(Charsets.UTF_8))
        val decoded = PacketTracerCrypto.decodeBytes(encrypted, "lab.pkt")
        assertTrue(
            "Initial decode failed: ${(decoded as? PacketTracerDecodeResult.Failure)?.copyableReport()}",
            decoded is PacketTracerDecodeResult.Success
        )
        decoded as PacketTracerDecodeResult.Success
        val doc = PacketTracerParser.parse("lab.pkt", decoded)
        val cli = PtCli(PingEngine.toNet(doc))
        val beforeNet = cli.original
        assertTrue(PingEngine.diagnose(beforeNet, bestEffort = false).any { it.code == "DUPLICATE_IP" })
        assertTrue(PingEngine.diagnose(beforeNet, bestEffort = false).any { it.code == "NO_IP" })

        val fixed = AutoFix.apply(cli, bestEffort = false)
        assertTrue(fixed.changes.isNotEmpty())

        val patchedBytes = PkaWriter.patch(encrypted, beforeNet, fixed.net)
        val reloaded = PacketTracerCrypto.decodeBytes(patchedBytes, "lab_fixed.pkt")
        assertTrue(
            "Patched decode failed: ${(reloaded as? PacketTracerDecodeResult.Failure)?.copyableReport()}",
            reloaded is PacketTracerDecodeResult.Success
        )
        reloaded as PacketTracerDecodeResult.Success
        val parsedReload = PacketTracerParser.parse("lab_fixed.pkt", reloaded)
        val reloadNet = PingEngine.toNet(parsedReload)
        val reloadIssues = PingEngine.diagnose(reloadNet, bestEffort = false)
        assertTrue("Expected zero issues after reloading patched .pkt, got: $reloadIssues", reloadIssues.isEmpty())

        val r1Reload = parsedReload.devices.first { it.name == "R1" }
        assertTrue(
            "R1 Gi0/0 should remain unaddressed rather than overwritten",
            r1Reload.interfaces.first { it.name == "GigabitEthernet0" || it.name == "GigabitEthernet0/0" }.ipAddress.isNullOrBlank()
        )
        val pc3Reload = parsedReload.devices.first { it.name == "PC3" }
        assertTrue("PC3 Ethernet NIC should now hold a 192.168.1.x IP", pc3Reload.interfaces.any { it.ipAddress?.startsWith("192.168.1.") == true })
    }

    @Test
    fun `instructions resolve embedded data URI and pixmapbank images while replacing offline external URLs`() {
        val samplePngB64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
        val rawActivityXml = """
            <PACKETTRACER5_ACTIVITY>
              <VERSION>8.2.2</VERSION>
              <PACKETTRACER5>
                <VERSION>8.2.2</VERSION>
                <PIXMAPBANK>
                  <IMAGE>
                    <IMAGE_PATH>images/banner.png</IMAGE_PATH>
                    <IMAGE_CONTENT>$samplePngB64</IMAGE_CONTENT>
                  </IMAGE>
                </PIXMAPBANK>
                <NETWORK><DEVICES/><LINKS/></NETWORK>
              </PACKETTRACER5>
              <ACTIVITY ENABLED="1">
                <INSTRUCTIONS>
                  <PAGE><![CDATA[<html><head><title>Mega Lab</title></head><body><img src="data:image/png;base64,$samplePngB64"><img src="banner.png"><img src="https://example.com/logo.png" alt="Logo"><p>Welcome</p></body></html>]]></PAGE>
                </INSTRUCTIONS>
              </ACTIVITY>
            </PACKETTRACER5_ACTIVITY>
        """.trimIndent()

        val decoded = PacketTracerCrypto.decodeBytes(rawActivityXml.toByteArray(Charsets.UTF_8), "mega.pka") as PacketTracerDecodeResult.Success
        assertFalse("PIXMAPBANK should still be stripped from sanitizedXml", decoded.sanitizedXml.contains("<PIXMAPBANK>"))
        val doc = PacketTracerParser.parse("mega.pka", decoded)
        assertEquals(1, doc.instructionPages.size)
        val html = doc.instructionPages.first()
        assertTrue("Expected viewport meta tag for mobile scaling", html.contains("name=\"viewport\""))
        assertTrue("Expected responsive img CSS", html.contains("max-width:100%"))
        assertTrue("Expected inline data URI preserved", html.contains("src=\"data:image/png;base64,$samplePngB64\""))
        assertEquals(
            "Expected both inline and PIXMAPBANK images resolved to data URIs",
            2,
            Regex("src=\"data:image/png;base64,").findAll(html).count()
        )
        assertFalse("Broken empty src=\"\" should not be emitted for external URL", html.contains("src=\"\""))
        assertTrue("Expected offline image fallback note", html.contains("Image unavailable offline: Logo"))
    }

    @Test
    fun `wireless home router default LAN mismatch is diagnosed, repaired by AutoFix, and rewritten into pka`() {
        val rawPkaXml = """
            <PACKETTRACER5_ACTIVITY>
              <VERSION>8.2.2</VERSION>
              <PACKETTRACER5>
                <VERSION>8.2.2</VERSION>
                <NETWORK>
                  <DEVICES>
                    <DEVICE>
                      <ENGINE>
                        <NAME>Wireless Home Router</NAME>
                        <TYPE model="WRT300N" customModel="">WirelessRouter</TYPE>
                        <POWER>true</POWER>
                        <ROUTER_IP>192.168.0.1</ROUTER_IP>
                        <LAN_SUBNET>255.255.255.0</LAN_SUBNET>
                        <START_IP_ADDRESS>192.168.0.100</START_IP_ADDRESS>
                        <SSID>HomeNet</SSID>
                        <MODULE><SLOT>
                          <PORT><TYPE>eCopperFastEthernet</TYPE><IP>64.100.2.2</IP><SUBNET>255.255.255.224</SUBNET><PORT_GATEWAY>64.100.2.1</PORT_GATEWAY></PORT>
                          <PORT><TYPE>eWireless</TYPE></PORT>
                        </SLOT></MODULE>
                      </ENGINE>
                      <WORKSPACE><LOGICAL><X>300</X><Y>100</Y></LOGICAL></WORKSPACE>
                    </DEVICE>
                    <DEVICE>
                      <ENGINE>
                        <NAME>Smartphone0</NAME>
                        <TYPE model="Smartphone-PT" customModel="">Smartphone</TYPE>
                        <POWER>true</POWER>
                        <GATEWAY>192.168.10.1</GATEWAY>
                        <MODULE><SLOT>
                          <PORT><TYPE>eWireless</TYPE><IP>192.168.10.20</IP><SUBNET>255.255.255.128</SUBNET><PORT_GATEWAY>192.168.10.1</PORT_GATEWAY><PORT_DHCP_ENABLE>false</PORT_DHCP_ENABLE></PORT>
                        </SLOT></MODULE>
                      </ENGINE>
                      <WORKSPACE><LOGICAL><X>420</X><Y>140</Y></LOGICAL></WORKSPACE>
                    </DEVICE>
                    <DEVICE>
                      <ENGINE>
                        <NAME>ISP</NAME>
                        <TYPE model="2911" customModel="">Router</TYPE>
                        <POWER>true</POWER>
                        <RUNNINGCONFIG>
                          <LINE>hostname ISP</LINE>
                          <LINE>interface GigabitEthernet0/0</LINE>
                          <LINE> ip address 64.100.2.1 255.255.255.224</LINE>
                          <LINE>interface GigabitEthernet0/1</LINE>
                          <LINE> ip address 10.0.0.1 255.255.255.0</LINE>
                        </RUNNINGCONFIG>
                        <STARTUPCONFIG>
                          <LINE>hostname ISP</LINE>
                        </STARTUPCONFIG>
                        <MODULE><SLOT>
                          <PORT><TYPE>eCopperGigabitEthernet</TYPE><IP>64.100.2.1</IP><SUBNET>255.255.255.224</SUBNET></PORT>
                          <PORT><TYPE>eCopperGigabitEthernet</TYPE><IP>10.0.0.1</IP><SUBNET>255.255.255.0</SUBNET></PORT>
                        </SLOT></MODULE>
                      </ENGINE>
                      <WORKSPACE><LOGICAL><X>150</X><Y>100</Y></LOGICAL></WORKSPACE>
                    </DEVICE>
                    <DEVICE>
                      <ENGINE>
                        <NAME>NTP - Syslog Server</NAME>
                        <TYPE model="Server-PT" customModel="">Server</TYPE>
                        <POWER>true</POWER>
                        <GATEWAY>10.0.0.1</GATEWAY>
                        <MODULE><SLOT>
                          <PORT><TYPE>eCopperFastEthernet</TYPE><IP>10.0.0.10</IP><SUBNET>255.255.255.0</SUBNET><PORT_GATEWAY>10.0.0.1</PORT_GATEWAY></PORT>
                        </SLOT></MODULE>
                      </ENGINE>
                      <WORKSPACE><LOGICAL><X>50</X><Y>100</Y></LOGICAL></WORKSPACE>
                    </DEVICE>
                  </DEVICES>
                  <LINKS>
                    <LINK><CABLE><FUNCTIONAL>true</FUNCTIONAL><FROM>Wireless Home Router</FROM><PORT>Internet</PORT><TO>ISP</TO><PORT>GigabitEthernet0/0</PORT><TYPE>eStraightThrough</TYPE></CABLE></LINK>
                    <LINK><CABLE><FUNCTIONAL>true</FUNCTIONAL><FROM>ISP</FROM><PORT>GigabitEthernet0/1</PORT><TO>NTP - Syslog Server</TO><PORT>FastEthernet0</PORT><TYPE>eCrossOver</TYPE></CABLE></LINK>
                    <LINK><CABLE><FUNCTIONAL>true</FUNCTIONAL><FROM>Wireless Home Router</FROM><PORT>Wireless</PORT><TO>Smartphone0</TO><PORT>Wireless0</PORT><TYPE>eWireless</TYPE></CABLE></LINK>
                  </LINKS>
                </NETWORK>
              </PACKETTRACER5>
              <ACTIVITY ENABLED="1"><INSTRUCTIONS><PAGE><![CDATA[<html><body><p>Test</p></body></html>]]></PAGE></INSTRUCTIONS></ACTIVITY>
            </PACKETTRACER5_ACTIVITY>
        """.trimIndent()

        val encrypted = PkaWriter.encrypt(rawPkaXml.toByteArray(Charsets.UTF_8))
        val decoded = PacketTracerCrypto.decodeBytes(encrypted, "final.pka") as PacketTracerDecodeResult.Success
        val doc = PacketTracerParser.parse("final.pka", decoded)
        val beforeNet = PingEngine.toNet(doc)

        val diagBefore = PingEngine.diagnose(beforeNet, bestEffort = false)
        assertTrue("Expected GATEWAY_UNKNOWN before fix, got: $diagBefore", diagBefore.any { it.code == "GATEWAY_UNKNOWN" })
        assertFalse("Should not ping before fix", PingEngine.ping(beforeNet, "Smartphone0", "NTP - Syslog Server", bestEffort = false).ok == true)

        val fixed = AutoFix.apply(PtCli(beforeNet), bestEffort = false)
        assertTrue("Expected AutoFix changes for GATEWAY_UNKNOWN", fixed.changes.isNotEmpty())
        assertTrue("Expected clean diagnose after AutoFix", PingEngine.diagnose(fixed.net, bestEffort = false).isEmpty())
        val pingFixed = PingEngine.ping(fixed.net, "Smartphone0", "NTP - Syslog Server", bestEffort = false)
        assertEquals("Expected Smartphone0 -> NTP - Syslog Server ping to succeed after AutoFix: ${pingFixed.why}", true, pingFixed.ok)

        val patchedBytes = PkaWriter.patch(encrypted, beforeNet, fixed.net)
        val reloaded = PacketTracerCrypto.decodeBytes(patchedBytes, "final_fixed.pka") as PacketTracerDecodeResult.Success
        val reloadDoc = PacketTracerParser.parse("final_fixed.pka", reloaded)
        val reloadNet = PingEngine.toNet(reloadDoc)
        assertTrue("Expected clean diagnose on reloaded _fixed.pka, got: ${PingEngine.diagnose(reloadNet, false)}", PingEngine.diagnose(reloadNet, false).isEmpty())
        assertEquals(true, PingEngine.ping(reloadNet, "Smartphone0", "NTP - Syslog Server", bestEffort = false).ok)
    }
}
