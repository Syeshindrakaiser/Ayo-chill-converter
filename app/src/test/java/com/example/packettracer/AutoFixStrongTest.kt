package com.example.packettracer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoFixStrongTest {

    private fun dev(
        name: String,
        type: String,
        power: Boolean = true,
        config: List<String> = emptyList(),
        ip: String? = null,
        mask: String? = null,
        gw: String? = null,
        dhcp: Boolean = false,
        isWirelessRouter: Boolean = false,
        isPassiveWiring: Boolean = false
    ) = PtNetDevice(
        name = name,
        type = type,
        power = power,
        config = config,
        ip = ip,
        mask = mask,
        gw = gw,
        dhcp = dhcp,
        isWirelessRouter = isWirelessRouter,
        isPassiveWiring = isPassiveWiring
    )

    private fun makeDoc(
        devices: List<PtDevice> = emptyList(),
        notes: List<PtNote> = emptyList(),
        instructionPages: List<String> = emptyList()
    ): PtDocument = PtDocument(
        fileName = "test.pka",
        ptVersion = "8.2.0",
        isActivity = true,
        sanitizedXml = "",
        pipelineUsed = "test",
        rawByteCount = 0,
        rawXmlCharCount = 0,
        strippedSections = emptyList(),
        devices = devices,
        links = emptyList(),
        notes = notes,
        shapes = emptyList(),
        instructionPages = instructionPages
    )

    @Test
    fun l3SwitchNoSwitchportAndWirelessRouterWanDoNotTriggerFalseSubnetMismatch() {
        val d1 = dev(
            name = "D1", type = "Switch",
            config = listOf(
                "interface GigabitEthernet0/1",
                " no switchport",
                " ip address 10.255.255.246 255.255.255.252",
                "interface Vlan2",
                " ip address 10.2.0.1 255.255.255.0"
            )
        )
        val d2 = dev(
            name = "D2", type = "Switch",
            config = listOf(
                "interface GigabitEthernet0/1",
                " no switchport",
                " ip address 10.255.255.250 255.255.255.252",
                "interface FastEthernet0/24",
                " no switchport",
                " ip address 10.3.0.1 255.255.255.0"
            )
        )
        val wrs = dev(
            name = "WRS", type = "Router", isWirelessRouter = true,
            config = listOf(
                "interface Internet",
                " ip address 10.10.10.2 255.255.255.252",
                "interface Vlan1",
                " ip address 192.168.0.1 255.255.255.0"
            )
        )
        val pc = dev(
            name = "HomePC", type = "Pc",
            ip = "192.168.0.10", mask = "255.255.255.0", gw = "192.168.0.1"
        )
        val isp = dev(
            name = "ISP", type = "Router",
            config = listOf(
                "interface GigabitEthernet0/0",
                " ip address 10.10.10.1 255.255.255.252"
            )
        )
        val net = PtNet(
            devices = listOf(d1, d2, wrs, pc, isp),
            links = listOf(
                PtNetLink("D1", "GigabitEthernet0/1", "D2", "GigabitEthernet0/1"),
                PtNetLink("ISP", "GigabitEthernet0/0", "WRS", "Internet"),
                PtNetLink("WRS", "Ethernet 1", "HomePC", "FastEthernet0")
            )
        )
        val issues = PingEngine.diagnose(net, bestEffort = false)
        assertTrue(
            "Expected no false SUBNET_MISMATCH, got $issues",
            issues.none { it.code == "SUBNET_MISMATCH" }
        )
    }

    @Test
    fun autoFixCablesLostEndDevicesAndSkipsPowerPduAndPersistsLinkXml() {
        val sw = dev(name = "S1", type = "Switch")
        val r1 = dev(
            name = "R1", type = "Router",
            config = listOf("interface GigabitEthernet0/0", " ip address 192.168.1.1 255.255.255.0")
        )
        val pcRogue = dev(name = "PC-Rogue", type = "Pc")
        val pdu = dev(name = "Power Distribution Device0", type = "Pc", isPassiveWiring = true)

        val net = PtNet(
            devices = listOf(sw, r1, pcRogue, pdu),
            links = listOf(PtNetLink("R1", "GigabitEthernet0/0", "S1", "GigabitEthernet0/1"))
        )
        val doc = makeDoc(
            devices = listOf(
                PtDevice(0, "S1", "Switch", "2960-24TT", PtDeviceCategory.SWITCH, true, 100f, 100f, emptyList(), emptyList(), null, null, null, null, emptyList(), false, emptyList(), false),
                PtDevice(1, "R1", "Router", "1941", PtDeviceCategory.ROUTER, true, 100f, 20f, emptyList(), emptyList(), null, null, null, null, emptyList(), true, emptyList(), false),
                PtDevice(2, "PC-Rogue", "Pc", "PC-PT", PtDeviceCategory.PC, true, 150f, 150f, emptyList(), emptyList(), null, null, null, null, emptyList(), false, emptyList(), false),
                PtDevice(3, "Power Distribution Device0", "Power Distribution Device", null, PtDeviceCategory.POWER_PDU, true, 0f, 0f, emptyList(), emptyList(), null, null, null, null, emptyList(), false, emptyList(), false)
            )
        )

        val cli = PtCli(net).apply { writeMode = true }
        val res = AutoFix.apply(cli, bestEffort = false, doc = doc)
        assertTrue(res.changes.any { it.contains("[Auto-Cable]") && it.contains("PC-Rogue") })
        assertTrue(res.net.links.any { (it.a == "PC-Rogue" && it.b == "S1") || (it.b == "PC-Rogue" && it.a == "S1") })
        assertFalse(res.net.links.any { it.a.contains("Power Distribution") || it.b.contains("Power Distribution") })

        val fixedPc = res.net.devices.first { it.name == "PC-Rogue" }
        assertTrue("Newly cabled PC should get an IP from R1's segment", fixedPc.ip?.startsWith("192.168.1.") == true)

        // Verify PkaWriter persists added <LINK> XML and reparses cleanly
        val xml = """
            <PACKETTRACER5>
              <NETWORK>
                <DEVICES>
                  <DEVICE><ENGINE><TYPE>Switch</TYPE><NAME>S1</NAME><SAVE_REF_ID>ref-s1</SAVE_REF_ID><POWER>true</POWER><RUNNINGCONFIG/></ENGINE></DEVICE>
                  <DEVICE><ENGINE><TYPE>Router</TYPE><NAME>R1</NAME><SAVE_REF_ID>ref-r1</SAVE_REF_ID><POWER>true</POWER><RUNNINGCONFIG><LINE>interface GigabitEthernet0/0</LINE><LINE> ip address 192.168.1.1 255.255.255.0</LINE></RUNNINGCONFIG></ENGINE></DEVICE>
                  <DEVICE><ENGINE><TYPE>Pc</TYPE><NAME>PC-Rogue</NAME><SAVE_REF_ID>ref-pc</SAVE_REF_ID><POWER>true</POWER><MODULE><SLOT><PORT><TYPE>eCopperFastEthernet</TYPE><IP></IP><SUBNET></SUBNET><PORT_GATEWAY></PORT_GATEWAY></PORT></SLOT></MODULE></ENGINE></DEVICE>
                  <DEVICE><ENGINE><TYPE>Power Distribution Device</TYPE><NAME>Power Distribution Device0</NAME><SAVE_REF_ID>ref-pdu</SAVE_REF_ID><POWER>true</POWER></ENGINE></DEVICE>
                </DEVICES>
                <LINKS>
                  <LINK><TYPE>eCopper</TYPE><CABLE><FROM>ref-r1</FROM><PORT>GigabitEthernet0/0</PORT><TO>ref-s1</TO><PORT>GigabitEthernet0/1</PORT></CABLE></LINK>
                </LINKS>
              </NETWORK>
            </PACKETTRACER5>
        """.trimIndent()
        val origBytes = PkaWriter.encrypt(xml.toByteArray(Charsets.ISO_8859_1))
        val patchedBytes = PkaWriter.patch(origBytes, net, res.net)
        val patchedXml = String(PkaWriter.decrypt(patchedBytes), Charsets.ISO_8859_1)
        assertTrue(patchedXml.contains("<FROM>ref-pc</FROM>"))
        assertTrue(patchedXml.contains("<TO>ref-s1</TO>"))
    }

    @Test
    fun instructionPlanReadsRowspanAddressingAndVlanTablesAndSkipsPlaceholders() {
        val html = """
            <html><body>
            <table>
              <tr><th>Device</th><th>Interface</th><th>IP Address</th><th>Subnet Mask</th><th>Default Gateway</th></tr>
              <tr><td rowspan="3">R1</td><td>G0/0</td><td>172.17.25.2</td><td>255.255.255.252</td><td>N/A</td></tr>
              <tr><td>G0/1.10</td><td>172.17.10.1</td><td>255.255.255.0</td><td>N/A</td></tr>
              <tr><td>G0/1.88</td><td>172.17.88.1</td><td>255.255.255.0</td><td>N/A</td></tr>
              <tr><td>S1</td><td>VLAN 99</td><td>172.17.99.10</td><td>255.255.255.0</td><td>172.17.99.1</td></tr>
              <tr><td>[[R1Name]]</td><td>G0/0</td><td>[[R1Add]]</td><td>255.255.255.0</td><td>N/A</td></tr>
            </table>
            <table>
              <tr><th>VLAN</th><th>Name</th><th>Interface</th></tr>
              <tr><td>10</td><td>Faculty</td><td>Fa0/11-12</td></tr>
              <tr><td>88</td><td>Native</td><td>G0/1</td></tr>
              <tr><td>99</td><td>Management</td><td>VLAN 99</td></tr>
            </table>
            </body></html>
        """.trimIndent()
        val doc = makeDoc(
            devices = listOf(
                PtDevice(0, "R1", "Router", "1941", PtDeviceCategory.ROUTER, true, 0f, 0f, emptyList(), emptyList(), null, null, null, null, emptyList(), true, emptyList(), false),
                PtDevice(1, "S1", "Switch", "2960", PtDeviceCategory.SWITCH, true, 50f, 50f, emptyList(), emptyList(), null, null, null, null, emptyList(), false, emptyList(), false)
            ),
            instructionPages = listOf(html)
        )
        val parsed = InstructionPlan.parse(doc)
        assertEquals(4, parsed.addressRows.size)
        assertTrue(parsed.addressRows.any { it.device == "R1" && it.iface == "G0/1.10" && it.ip == "172.17.10.1" })
        assertTrue(parsed.addressRows.none { it.device.contains("[[") })

        val r1 = dev("R1", "Router", config = listOf("interface GigabitEthernet0/0", " ip address 172.17.25.2 255.255.255.252"))
        val s1 = dev("S1", "Switch")
        val cli = PtCli(PtNet(listOf(r1, s1), listOf(PtNetLink("R1", "GigabitEthernet0/1", "S1", "GigabitEthernet0/1")))).apply { writeMode = true }
        val res = InstructionPlan.apply(doc, cli)
        assertTrue(res.changes.any { it.contains("GigabitEthernet0/1.10") && it.contains("encapsulation dot1Q 10") })
        assertTrue(res.changes.any { it.contains("GigabitEthernet0/1.88") && it.contains("native") })
        assertTrue(res.changes.any { it.contains("switchport trunk native vlan 88") })
        assertTrue(res.changes.any { it.contains("ip default-gateway 172.17.99.1") })
    }

    @Test
    fun instructionPlanAppliesStaticNatDhcpAndFloatingDefaultRoutes() {
        val html = """
            <html><body>
            <p>Part 1: Configure static NAT for Server1.</p>
            <p>Configure R2 to exclude the first 10 addresses from the R1 LAN.</p>
            <p>Create a DHCP pool on R2 for the R1 LAN.
            a. Create a DHCP pool named R1-LAN (case-sensitive).</p>
            <p>Configure R1 as a DHCP relay agent.</p>
            <p>Set PC1 to receive IP addressing information from DHCP.</p>
            <p>Configure the Gigabit Ethernet 0/1 interface on R2 to receive IP addressing from DHCP.</p>
            <p>Configure a directly connected static default route from R2 to the Internet. The primary default route should be through ISP1.</p>
            <p>Configure a directly connected floating static default route with an administrative distance of 5. The route should point to ISP2.</p>
            </body></html>
        """.trimIndent()
        val r1 = dev(
            "R1", "Router",
            config = listOf(
                "interface GigabitEthernet0/0", " ip address 192.168.10.1 255.255.255.0",
                "interface Serial0/0/0", " ip address 10.1.1.1 255.255.255.252"
            )
        )
        val r2 = dev(
            "R2", "Router",
            config = listOf(
                "interface Serial0/0/0", " ip address 10.1.1.2 255.255.255.252",
                "interface GigabitEthernet0/1", " shutdown"
            )
        )
        val isp1 = dev("ISP1", "Router")
        val isp2 = dev("ISP2", "Router")
        val pc1 = dev("PC1", "Pc")
        val doc = makeDoc(
            notes = listOf(PtNote(0f, 0f, "Inside: 192.168.10.50 | Outside: 64.100.50.1")),
            instructionPages = listOf(html)
        )
        val cli = PtCli(
            PtNet(
                listOf(r1, r2, isp1, isp2, pc1),
                listOf(
                    PtNetLink("R1", "Serial0/0/0", "R2", "Serial0/0/0"),
                    PtNetLink("R2", "Serial0/1/0", "ISP1", "Serial0/0/0"),
                    PtNetLink("R2", "Serial0/1/1", "ISP2", "Serial0/0/0")
                )
            )
        ).apply { writeMode = true }

        val res = InstructionPlan.apply(doc, cli)
        assertTrue(res.changes.any { it.contains("ip nat inside source static 192.168.10.50 64.100.50.1") })
        assertTrue(res.changes.any { it.contains("ip dhcp pool R1-LAN") })
        assertTrue(res.changes.any { it.contains("ip dhcp excluded-address 192.168.10.1 192.168.10.10") })
        assertTrue(res.changes.any { it.contains("ip helper-address 10.1.1.2") })
        assertTrue(res.changes.any { it.contains("ip address dhcp") })
        assertTrue(res.changes.any { it.contains("ip route 0.0.0.0 0.0.0.0 Serial0/1/0") })
        assertTrue(res.changes.any { it.contains("ip route 0.0.0.0 0.0.0.0 Serial0/1/1 5") })
        assertTrue(cli.device("PC1").dhcp)
    }

    @Test
    fun pkaParserFallsBackToStartupConfigWhenRunningConfigIsEmpty() {
        val xml = """
            <PACKETTRACER5>
              <NETWORK>
                <DEVICES>
                  <DEVICE>
                    <ENGINE>
                      <TYPE model="1941">Router</TYPE>
                      <NAME>R1</NAME>
                      <POWER>true</POWER>
                      <RUNNINGCONFIG></RUNNINGCONFIG>
                      <STARTUPCONFIG>
                        <LINE>interface GigabitEthernet0/0</LINE>
                        <LINE> ip address 192.168.10.1 255.255.255.0</LINE>
                      </STARTUPCONFIG>
                    </ENGINE>
                  </DEVICE>
                </DEVICES>
                <LINKS/>
              </NETWORK>
            </PACKETTRACER5>
        """.trimIndent()
        val parsed = PacketTracerParser.parse(
            "sample.pka",
            PacketTracerDecodeResult.Success(
                sanitizedXml = xml,
                rawByteCount = xml.length,
                rawXmlCharCount = xml.length,
                pipelineUsed = "test",
                isActivity = true,
                strippedSections = emptyList()
            )
        )
        val r1 = parsed.devices.first { it.name == "R1" }
        assertEquals("192.168.10.1", r1.interfaces.first { it.name == "GigabitEthernet0/0" }.ipAddress)
    }
}
