package com.example.packettracer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests modeled on the real Packet Tracer 8.2.2 and 9.0.0 XML
 * snippets provided in chat (which are truncated at ~200 KB in the workspace).
 */
class RealXmlPatternsTest {

    @Test
    fun `parser handles real PT 8_2_2 nested IPV6_ADDRESSES, IPV6_ADDRESS_AUTOCONFIG, and IPV6_DEFAULT_LINK_LOCAL`() {
        val xml = """
            <PACKETTRACER5>
              <VERSION>8.2.2.0400</VERSION>
              <NETWORK>
                <DEVICES>
                  <DEVICE>
                    <ENGINE>
                      <NAME translate="true">Host-V6</NAME>
                      <TYPE model="PC-PT">Pc</TYPE>
                      <POWER>true</POWER>
                      <MODULE>
                        <PORT>
                          <TYPE>eCopperFastEthernet</TYPE>
                          <POWER>true</POWER>
                          <MACADDRESS>00E0.A395.4D4E</MACADDRESS>
                          <IP>10.1.1.10</IP>
                          <SUBNET>255.255.255.0</SUBNET>
                          <PORT_GATEWAY>10.1.1.1</PORT_GATEWAY>
                          <IPV6_ENABLED>true</IPV6_ENABLED>
                          <IPV6_ADDRESS_AUTOCONFIG>true</IPV6_ADDRESS_AUTOCONFIG>
                          <IPV6_PORT_GATEWAY>2001:DB8:A::1</IPV6_PORT_GATEWAY>
                          <IPV6_LINK_LOCAL></IPV6_LINK_LOCAL>
                          <IPV6_DEFAULT_LINK_LOCAL>FE80::2E0:A3FF:FE95:4D4E</IPV6_DEFAULT_LINK_LOCAL>
                          <IPV6_PORT_DHCP_ENABLED>false</IPV6_PORT_DHCP_ENABLED>
                          <IPV6_ADDRESSES>
                            <IPV6_ADDRESS>
                              <ADDRESS>2001:DB8:A::2</ADDRESS>
                              <PREFIX>64</PREFIX>
                              <TYPE>0</TYPE>
                            </IPV6_ADDRESS>
                          </IPV6_ADDRESSES>
                        </PORT>
                      </MODULE>
                    </ENGINE>
                    <WORKSPACE><LOGICAL><X>100</X><Y>100</Y></LOGICAL></WORKSPACE>
                  </DEVICE>
                </DEVICES>
              </NETWORK>
            </PACKETTRACER5>
        """.trimIndent()
        val decoded = PacketTracerDecodeResult.Success(
            sanitizedXml = xml,
            rawByteCount = xml.length,
            rawXmlCharCount = xml.length,
            pipelineUsed = "test",
            isActivity = false,
            strippedSections = emptyList()
        )
        val doc = PacketTracerParser.parse("pt822_v6.pkt", decoded)
        val dev = doc.devices.single()
        val ifc = dev.interfaces.single()

        assertEquals("10.1.1.10", ifc.ipAddress)
        assertEquals("2001:DB8:A::2", ifc.ipv6Address)
        assertEquals(64, ifc.ipv6PrefixLength)
        assertEquals("FE80::2E0:A3FF:FE95:4D4E", ifc.ipv6LinkLocal)
        assertEquals("2001:DB8:A::1", ifc.ipv6Gateway)
        assertTrue(ifc.ipv6AutoConfig)
        assertFalse(PingEngine.isPassiveWiring(dev))
    }

    @Test
    fun `HQ-Edge-Router pattern redistributes ospf-ext-static into eBGP without looping`() {
        val core = PtNetDevice(
            name = "HQ-Core-SW1",
            type = "Switch",
            power = true,
            config = listOf(
                "ip routing",
                "interface GigabitEthernet0/1",
                " no switchport",
                " ip address 10.0.1.2 255.255.255.252",
                " no shutdown",
                "interface GigabitEthernet0/2",
                " switchport mode trunk",
                " no shutdown",
                "interface FastEthernet0/60",
                " switchport mode access",
                " switchport access vlan 60",
                " no shutdown",
                "interface Vlan80",
                " ip address 10.10.80.1 255.255.255.0",
                " standby version 2",
                " standby 80 ip 10.10.80.100",
                " no shutdown",
                "interface Vlan60",
                " ip address 10.10.60.1 255.255.255.0",
                " ip access-group DB-ACCESS out",
                " no shutdown",
                "ip route 10.99.0.0 255.255.255.0 10.10.80.254",
                "router ospf 1",
                " redistribute static subnets",
                " network 10.0.1.0 0.0.0.3 area 0",
                " network 10.10.80.0 0.0.0.255 area 0",
                " network 10.10.60.0 0.0.0.255 area 0",
                "ip access-list extended DB-ACCESS",
                " permit ip 10.10.80.0 0.0.0.255 host 10.10.60.20",
                " deny ip any host 10.10.60.20",
                " permit ip any any"
            ),
            ip = null, mask = null, gw = null
        )
        val edge = PtNetDevice(
            name = "HQ-Edge-Router",
            type = "Router",
            power = true,
            config = listOf(
                "interface GigabitEthernet0/0/0",
                " ip address 10.0.1.1 255.255.255.252",
                " no shutdown",
                "interface GigabitEthernet0/0/1",
                " ip address 10.0.2.2 255.255.255.252",
                " no shutdown",
                "router ospf 1",
                " redistribute bgp 300 subnets",
                " network 10.0.1.0 0.0.0.3 area 0",
                "router bgp 300",
                " neighbor 10.0.2.1 remote-as 200",
                " redistribute ospf 1"
            ),
            ip = null, mask = null, gw = null
        )
        val isp = PtNetDevice(
            name = "ISP",
            type = "Router",
            power = true,
            config = listOf(
                "interface GigabitEthernet0/0/0",
                " ip address 10.0.2.1 255.255.255.252",
                " no shutdown",
                "interface GigabitEthernet0/0/1",
                " ip address 203.0.113.1 255.255.255.0",
                " no shutdown",
                "router bgp 200",
                " neighbor 10.0.2.2 remote-as 300",
                " network 10.0.2.0 mask 255.255.255.252",
                " network 203.0.113.0 mask 255.255.255.0"
            ),
            ip = null, mask = null, gw = null
        )
        val adminPc = PtNetDevice("AdminPC", "Pc", true, emptyList(), "10.10.80.10", "255.255.255.0", "10.10.80.100")
        val remotePc = PtNetDevice("RemoteStub", "Pc", true, emptyList(), "10.99.0.10", "255.255.255.0", "10.99.0.1")
        val dbSrv = PtNetDevice("DB-Server", "Server", true, emptyList(), "10.10.60.20", "255.255.255.0", "10.10.60.1")
        val guestPc = PtNetDevice("GuestPC", "Pc", true, emptyList(), "10.10.90.10", "255.255.255.0", "10.10.90.1")
        val gw = PtNetDevice(
            "StubGW", "Router", true,
            listOf(
                "interface Gi0/0", " ip address 10.10.80.254 255.255.255.0", " no shutdown",
                "interface Gi0/1", " ip address 10.99.0.1 255.255.255.0", " no shutdown",
                "ip route 0.0.0.0 0.0.0.0 10.10.80.1"
            ),
            null, null, null
        )
        val sw80 = PtNetDevice(
            "SW80", "Switch", true,
            listOf(
                "interface Fa0/1", " switchport mode access", " switchport access vlan 80",
                "interface Fa0/2", " switchport mode access", " switchport access vlan 80",
                "interface Fa0/3", " switchport mode access", " switchport access vlan 80",
                "interface Gi0/1", " switchport mode trunk"
            ),
            null, null, null
        )
        val net = PtNet(
            devices = listOf(core, edge, isp, adminPc, remotePc, dbSrv, guestPc, gw, sw80),
            links = listOf(
                PtNetLink("HQ-Core-SW1", "GigabitEthernet0/1", "HQ-Edge-Router", "GigabitEthernet0/0/0"),
                PtNetLink("HQ-Edge-Router", "GigabitEthernet0/0/1", "ISP", "GigabitEthernet0/0/0"),
                PtNetLink("HQ-Core-SW1", "GigabitEthernet0/2", "SW80", "GigabitEthernet0/1"),
                PtNetLink("SW80", "FastEthernet0/1", "AdminPC", "FastEthernet0"),
                PtNetLink("SW80", "FastEthernet0/2", "StubGW", "Gi0/0"),
                PtNetLink("StubGW", "Gi0/1", "RemoteStub", "FastEthernet0"),
                PtNetLink("HQ-Core-SW1", "FastEthernet0/60", "DB-Server", "FastEthernet0")
            )
        )

        // ISP learns 10.99.0.0/24 via eBGP (redistributed from ospf-ext-static)
        val ispToStub = PingEngine.ping(net, "ISP", "10.99.0.10")
        assertEquals("Expected ISP -> RemoteStub OK, got: ${ispToStub.what} / ${ispToStub.why}", true, ispToStub.ok)

        // DB-ACCESS ACL allows 10.10.80.0/24 to DB-Server 10.10.60.20 and denies 10.99.0.10
        val adminToDb = PingEngine.ping(net, "AdminPC", "10.10.60.20")
        assertEquals("Expected AdminPC -> DB-Server OK, got: ${adminToDb.what} / ${adminToDb.why}", true, adminToDb.ok)
        val remoteToDb = PingEngine.ping(net, "RemoteStub", "10.10.60.20")
        assertEquals("Expected RemoteStub -> DB-Server denied by DB-ACCESS", false, remoteToDb.ok)
        assertEquals("ACL_OUT", remoteToDb.code)
    }

    @Test
    fun `passive wiring helper matches wall mount, patch panel, and power distribution devices`() {
        fun makeDev(name: String, rawType: String, model: String? = null) = PtDevice(
            index = 0, name = name, rawType = rawType, model = model,
            category = PtDeviceCategory.OTHER, isPoweredOn = true, x = 0f, y = 0f,
            interfaces = emptyList(), vlans = emptyList(), gateway = null, dnsServer = null,
            runningConfig = null, startupConfig = null, staticRoutes = emptyList(),
            hasIpRouting = false, dynamicRoutingProtocols = emptyList(), hasNat = false
        )
        assertTrue(PingEngine.isPassiveWiring(makeDev("Wall Mount 1(1)", "Copper Wall Mount")))
        assertTrue(PingEngine.isPassiveWiring(makeDev("Patch Panel(2)(Lab A)", "Copper Patch Panel")))
        assertTrue(PingEngine.isPassiveWiring(makeDev("Power Distribution Device0", "Power Distribution Device")))
        assertFalse(PingEngine.isPassiveWiring(makeDev("R1", "Router", "ISR4331")))
        assertFalse(PingEngine.isPassiveWiring(makeDev("PC1", "Pc", "PC-PT")))
    }

    @Test
    fun `ROAS trunk allowed VLAN 1-5 blocks VLAN 6 while VLAN 5 succeeds`() {
        val r0 = PtNetDevice(
            name = "Router0", type = "Router", power = true,
            config = listOf(
                "interface GigabitEthernet0/0", " no ip address", " no shutdown",
                "interface GigabitEthernet0/0.5", " encapsulation dot1Q 5", " ip address 192.168.5.1 255.255.255.0",
                "interface GigabitEthernet0/0.6", " encapsulation dot1Q 6", " ip address 192.168.6.1 255.255.255.0"
            ),
            ip = null, mask = null, gw = null
        )
        val swToR = PtNetDevice(
            name = "switchTOrouter_HQ", type = "Switch", power = true,
            config = listOf(
                "interface GigabitEthernet0/1", " switchport mode trunk", " switchport trunk allowed vlan 1-6",
                "interface GigabitEthernet0/2", " switchport mode trunk", " switchport trunk allowed vlan 1-6"
            ),
            ip = null, mask = null, gw = null
        )
        val coreSw = PtNetDevice(
            name = "Core_HQ_Swith", type = "Switch", power = true,
            config = listOf(
                "interface GigabitEthernet0/1", " switchport mode trunk", " switchport trunk allowed vlan 1-5",
                "interface FastEthernet0/5", " switchport mode access", " switchport access vlan 5",
                "interface FastEthernet0/6", " switchport mode access", " switchport access vlan 6"
            ),
            ip = null, mask = null, gw = null
        )
        val pc5 = PtNetDevice("PC-V5", "Pc", true, emptyList(), "192.168.5.10", "255.255.255.0", "192.168.5.1")
        val pc6 = PtNetDevice("LEA-PC", "Pc", true, emptyList(), "192.168.6.10", "255.255.255.0", "192.168.6.1")
        val net = PtNet(
            devices = listOf(r0, swToR, coreSw, pc5, pc6),
            links = listOf(
                PtNetLink("Router0", "GigabitEthernet0/0", "switchTOrouter_HQ", "GigabitEthernet0/1"),
                PtNetLink("switchTOrouter_HQ", "GigabitEthernet0/2", "Core_HQ_Swith", "GigabitEthernet0/1"),
                PtNetLink("Core_HQ_Swith", "FastEthernet0/5", "PC-V5", "FastEthernet0"),
                PtNetLink("Core_HQ_Swith", "FastEthernet0/6", "LEA-PC", "FastEthernet0")
            )
        )
        val ok5 = PingEngine.ping(net, "PC-V5", "192.168.5.1")
        assertEquals("Expected VLAN 5 OK, got: ${ok5.what} / ${ok5.why}", true, ok5.ok)
        val fail6 = PingEngine.ping(net, "LEA-PC", "192.168.6.1")
        assertEquals("Expected VLAN 6 blocked by trunk allowed 1-5", false, fail6.ok)
        assertEquals("VLAN_NOT_ALLOWED", fail6.code)
    }

    @Test
    fun `multi-site OSPF multi-area, routed Port-channel, HSRP, and named-ACL PAT work`() {
        val core1 = PtNetDevice(
            name = "Core-SW1", type = "Switch", power = true,
            config = listOf(
                "ip routing",
                "interface Port-channel1", " no switchport", " ip address 10.255.0.1 255.255.255.252", " no shutdown",
                "interface GigabitEthernet0/1", " no switchport", " channel-group 1 mode active", " no shutdown",
                "interface GigabitEthernet0/2", " no switchport", " ip address 10.255.1.1 255.255.255.252", " no shutdown",
                "interface GigabitEthernet0/3", " no switchport", " ip address 10.255.2.1 255.255.255.252", " no shutdown",
                "router ospf 1",
                " router-id 1.1.1.1",
                " network 10.255.0.0 0.0.0.3 area 0",
                " network 10.255.1.0 0.0.0.3 area 0",
                " network 10.255.2.0 0.0.0.3 area 0"
            ),
            ip = null, mask = null, gw = null
        )
        val core2 = PtNetDevice(
            name = "Core-SW2", type = "Switch", power = true,
            config = listOf(
                "ip routing",
                "interface Port-channel1", " no switchport", " ip address 10.255.0.2 255.255.255.252", " no shutdown",
                "interface GigabitEthernet0/1", " no switchport", " channel-group 1 mode active", " no shutdown",
                "router ospf 1",
                " router-id 2.2.2.2",
                " network 10.255.0.0 0.0.0.3 area 0"
            ),
            ip = null, mask = null, gw = null
        )
        val hqAbr = PtNetDevice(
            name = "HQ-ABR", type = "Router", power = true,
            config = listOf(
                "interface GigabitEthernet0/0", " ip address 10.255.1.2 255.255.255.252", " no shutdown",
                "interface GigabitEthernet0/1", " ip address 10.2.124.1 255.255.255.252", " no shutdown",
                "interface GigabitEthernet0/2", " ip address 10.2.144.1 255.255.255.252", " no shutdown",
                "router ospf 1",
                " router-id 10.10.10.10",
                " network 10.255.1.0 0.0.0.3 area 0",
                " network 10.2.124.0 0.0.0.3 area 1",
                " network 10.2.144.0 0.0.0.3 area 1"
            ),
            ip = null, mask = null, gw = null
        )
        val hqDist = PtNetDevice(
            name = "HQ-DSW1", type = "Switch", power = true,
            config = listOf(
                "ip routing",
                "interface GigabitEthernet0/1", " no switchport", " ip address 10.2.124.2 255.255.255.252", " no shutdown",
                "interface FastEthernet0/20", " switchport mode access", " switchport access vlan 20", " no shutdown",
                "interface Vlan20",
                " ip address 10.0.1.66 255.255.255.192",
                " standby 1 ip 10.0.1.65",
                " standby 1 priority 110",
                " standby 1 preempt",
                " no shutdown",
                "router ospf 1",
                " router-id 11.11.11.11",
                " network 10.2.124.0 0.0.0.3 area 1",
                " network 10.0.1.64 0.0.0.63 area 1"
            ),
            ip = null, mask = null, gw = null
        )
        val hqEdge = PtNetDevice(
            name = "HQ-Edge", type = "Router", power = true,
            config = listOf(
                "interface GigabitEthernet0/0/0", " ip address 10.2.144.2 255.255.255.252", " ip nat inside", " no shutdown",
                "interface GigabitEthernet0/0/2", " ip address 172.65.80.33 255.255.255.252", " ip nat outside", " no shutdown",
                "ip route 0.0.0.0 0.0.0.0 172.65.80.34",
                "ip access-list standard PAT",
                " permit 10.0.0.0 0.255.255.255",
                "ip nat inside source list PAT interface GigabitEthernet0/0/2 overload",
                "router ospf 1",
                " router-id 23.23.23.23",
                " network 10.2.144.0 0.0.0.3 area 1",
                " default-information originate"
            ),
            ip = null, mask = null, gw = null
        )
        val isp = PtNetDevice(
            name = "ISP", type = "Router", power = true,
            config = listOf(
                "interface GigabitEthernet0/0", " ip address 172.65.80.34 255.255.255.252", " no shutdown",
                "interface GigabitEthernet0/1", " ip address 8.8.8.1 255.255.255.0", " no shutdown"
            ),
            ip = null, mask = null, gw = null
        )
        val b1Abr = PtNetDevice(
            name = "B1-ABR", type = "Router", power = true,
            config = listOf(
                "interface GigabitEthernet0/0", " ip address 10.255.2.2 255.255.255.252", " no shutdown",
                "interface GigabitEthernet0/1", " ip address 10.0.0.33 255.255.255.224", " no shutdown",
                "router ospf 1",
                " router-id 20.20.20.20",
                " network 10.255.2.0 0.0.0.3 area 0",
                " network 10.0.0.32 0.0.0.31 area 2"
            ),
            ip = null, mask = null, gw = null
        )
        val hqSalesPc = PtNetDevice("HQ-Sales", "Pc", true, emptyList(), "10.0.1.70", "255.255.255.192", "10.0.1.65")
        val b1FinPc = PtNetDevice("B1-Finance", "Pc", true, emptyList(), "10.0.0.40", "255.255.255.224", "10.0.0.33")
        val internetSrv = PtNetDevice("Internet-Server", "Server", true, emptyList(), "8.8.8.8", "255.255.255.0", "8.8.8.1")
        val net = PtNet(
            devices = listOf(core1, core2, hqAbr, hqDist, hqEdge, isp, b1Abr, hqSalesPc, b1FinPc, internetSrv),
            links = listOf(
                PtNetLink("Core-SW1", "GigabitEthernet0/1", "Core-SW2", "GigabitEthernet0/1"),
                PtNetLink("Core-SW1", "GigabitEthernet0/2", "HQ-ABR", "GigabitEthernet0/0"),
                PtNetLink("Core-SW1", "GigabitEthernet0/3", "B1-ABR", "GigabitEthernet0/0"),
                PtNetLink("HQ-ABR", "GigabitEthernet0/1", "HQ-DSW1", "GigabitEthernet0/1"),
                PtNetLink("HQ-ABR", "GigabitEthernet0/2", "HQ-Edge", "GigabitEthernet0/0/0"),
                PtNetLink("HQ-Edge", "GigabitEthernet0/0/2", "ISP", "GigabitEthernet0/0"),
                PtNetLink("ISP", "GigabitEthernet0/1", "Internet-Server", "FastEthernet0"),
                PtNetLink("HQ-DSW1", "FastEthernet0/20", "HQ-Sales", "FastEthernet0"),
                PtNetLink("B1-ABR", "GigabitEthernet0/1", "B1-Finance", "FastEthernet0")
            )
        )

        val corePing = PingEngine.ping(net, "Core-SW1", "10.255.0.2")
        assertEquals("Expected routed Port-channel ping OK, got: ${corePing.what} / ${corePing.why}", true, corePing.ok)
        val branchPing = PingEngine.ping(net, "HQ-Sales", "10.0.0.40")
        assertEquals("Expected HQ Sales -> Branch 1 Finance OK, got: ${branchPing.what} / ${branchPing.why}", true, branchPing.ok)
        val inetPing = PingEngine.ping(net, "HQ-Sales", "8.8.8.8")
        assertEquals("Expected HQ Sales -> Internet-Server via PAT OK, got: ${inetPing.what} / ${inetPing.why}", true, inetPing.ok)
        assertTrue(PingEngine.diagnose(net).none { it.code == "OSPF_DUPLICATE_RID" })
    }

    @Test
    fun `diagnose flags duplicate OSPF router-id`() {
        val r1 = PtNetDevice(
            name = "R1", type = "Router", power = true,
            config = listOf(
                "interface GigabitEthernet0/0", " ip address 10.0.0.1 255.255.255.252", " no shutdown",
                "router ospf 1", " router-id 1.1.1.1", " network 10.0.0.0 0.0.0.3 area 0"
            ),
            ip = null, mask = null, gw = null
        )
        val r2 = PtNetDevice(
            name = "R2", type = "Router", power = true,
            config = listOf(
                "interface GigabitEthernet0/0", " ip address 10.0.0.2 255.255.255.252", " no shutdown",
                "router ospf 1", " router-id 1.1.1.1", " network 10.0.0.0 0.0.0.3 area 0"
            ),
            ip = null, mask = null, gw = null
        )
        val net = PtNet(
            devices = listOf(r1, r2),
            links = listOf(PtNetLink("R1", "GigabitEthernet0/0", "R2", "GigabitEthernet0/0"))
        )
        val issues = PingEngine.diagnose(net)
        assertTrue("Expected OSPF_DUPLICATE_RID, got: ${issues.map { it.code }}", issues.any { it.code == "OSPF_DUPLICATE_RID" })
    }
}
