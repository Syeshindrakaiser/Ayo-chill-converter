package com.example.packettracer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Part2ATests {

    private fun parseXml(xml: String): PtDocument {
        val full = """
            <PACKETTRACER5>
              <VERSION>9.0.0.0810</VERSION>
              <NETWORK>
                $xml
              </NETWORK>
            </PACKETTRACER5>
        """.trimIndent()
        val decoded = PacketTracerDecodeResult.Success(
            sanitizedXml = full,
            rawByteCount = full.length,
            rawXmlCharCount = full.length,
            pipelineUsed = "test",
            isActivity = false,
            strippedSections = emptyList()
        )
        return PacketTracerParser.parse("part2a.pkt", decoded)
    }

    @Test
    fun `ping succeeds through wall mount and patch panel via Jack-PunchDown`() {
        val doc = parseXml(
            """
            <DEVICES>
              <DEVICE>
                <ENGINE>
                  <NAME>PC1</NAME>
                  <TYPE model="PC-PT">Pc</TYPE>
                  <POWER>true</POWER>
                  <GATEWAY>192.168.10.1</GATEWAY>
                  <MODULE><SLOT><PORT>
                    <TYPE>eCopperFastEthernet</TYPE>
                    <IP>192.168.10.10</IP>
                    <SUBNET>255.255.255.0</SUBNET>
                  </PORT></SLOT></MODULE>
                </ENGINE>
                <WORKSPACE><LOGICAL><X>50</X><Y>100</Y></LOGICAL></WORKSPACE>
              </DEVICE>
              <DEVICE>
                <ENGINE>
                  <NAME>Wall Mount 1</NAME>
                  <TYPE model="Copper Wall Mount">Wall Mount</TYPE>
                  <POWER>true</POWER>
                </ENGINE>
                <WORKSPACE><LOGICAL><X>150</X><Y>100</Y></LOGICAL></WORKSPACE>
              </DEVICE>
              <DEVICE>
                <ENGINE>
                  <NAME>Patch Panel 1</NAME>
                  <TYPE model="Copper Patch Panel">Copper Patch Panel</TYPE>
                  <POWER>true</POWER>
                </ENGINE>
                <WORKSPACE><LOGICAL><X>250</X><Y>100</Y></LOGICAL></WORKSPACE>
              </DEVICE>
              <DEVICE>
                <ENGINE>
                  <NAME>SW1</NAME>
                  <TYPE model="2960-24TT">Switch</TYPE>
                  <POWER>true</POWER>
                  <RUNNINGCONFIG>
                    <LINE>hostname SW1</LINE>
                    <LINE>interface FastEthernet0/1</LINE>
                    <LINE> switchport mode access</LINE>
                    <LINE>interface FastEthernet0/2</LINE>
                    <LINE> switchport mode access</LINE>
                  </RUNNINGCONFIG>
                </ENGINE>
                <WORKSPACE><LOGICAL><X>350</X><Y>100</Y></LOGICAL></WORKSPACE>
              </DEVICE>
              <DEVICE>
                <ENGINE>
                  <NAME>PC2</NAME>
                  <TYPE model="PC-PT">Pc</TYPE>
                  <POWER>true</POWER>
                  <GATEWAY>192.168.10.1</GATEWAY>
                  <MODULE><SLOT><PORT>
                    <TYPE>eCopperFastEthernet</TYPE>
                    <IP>192.168.10.20</IP>
                    <SUBNET>255.255.255.0</SUBNET>
                  </PORT></SLOT></MODULE>
                </ENGINE>
                <WORKSPACE><LOGICAL><X>450</X><Y>100</Y></LOGICAL></WORKSPACE>
              </DEVICE>
            </DEVICES>
            <LINKS>
              <LINK><CABLE><TYPE>eStraightThrough</TYPE><FROM>PC1</FROM><PORT>FastEthernet0</PORT><TO>Wall Mount 1</TO><PORT>Jack 0</PORT></CABLE></LINK>
              <LINK><CABLE><TYPE>eStraightThrough</TYPE><FROM>Wall Mount 1</FROM><PORT>PunchDown 0</PORT><TO>Patch Panel 1</TO><PORT>PunchDown 1</PORT></CABLE></LINK>
              <LINK><CABLE><TYPE>eStraightThrough</TYPE><FROM>Patch Panel 1</FROM><PORT>Jack 1</PORT><TO>SW1</TO><PORT>FastEthernet0/1</PORT></CABLE></LINK>
              <LINK><CABLE><TYPE>eStraightThrough</TYPE><FROM>SW1</FROM><PORT>FastEthernet0/2</PORT><TO>PC2</TO><PORT>FastEthernet0</PORT></CABLE></LINK>
            </LINKS>
            """.trimIndent()
        )

        val pc1 = doc.devices.first { it.name == "PC1" }
        val pc2 = doc.devices.first { it.name == "PC2" }
        assertTrue(PingEngine.isPassiveWiring(doc.devices.first { it.name == "Wall Mount 1" }))
        assertTrue(PingEngine.isPassiveWiring(doc.devices.first { it.name == "Patch Panel 1" }))

        val est = ConnectivityEstimator.estimate(doc, pc1.index, pc2.index)
        assertEquals(ConnectivityVerdict.LIKELY_REACHABLE, est.verdict)

        val result = PingEngine.ping(PingEngine.toNet(doc), "PC1", "PC2")
        assertEquals("Expected ping through passive wiring to succeed: ${result.what} / ${result.why}", true, result.ok)

        val directToWall = PingEngine.ping(PingEngine.toNet(doc), "PC1", "Wall Mount 1")
        assertEquals(false, directToWall.ok)
        assertTrue(directToWall.what.contains("passive cabling", ignoreCase = true))
    }

    @Test
    fun `ping succeeds across eBGP peers`() {
        val net = PtNet(
            devices = listOf(
                PtNetDevice("PC1", "Pc", true, emptyList(), "10.1.1.10", "255.255.255.0", "10.1.1.1"),
                PtNetDevice(
                    name = "R1",
                    type = "Router",
                    power = true,
                    config = listOf(
                        "hostname R1",
                        "interface GigabitEthernet0/0",
                        " ip address 10.1.1.1 255.255.255.0",
                        "interface GigabitEthernet0/1",
                        " ip address 203.0.113.1 255.255.255.252",
                        "router bgp 65001",
                        " neighbor 203.0.113.2 remote-as 65002",
                        " network 10.1.1.0 mask 255.255.255.0"
                    ),
                    ip = "10.1.1.1",
                    mask = "255.255.255.0",
                    gw = null
                ),
                PtNetDevice(
                    name = "R2",
                    type = "Router",
                    power = true,
                    config = listOf(
                        "hostname R2",
                        "interface GigabitEthernet0/1",
                        " ip address 203.0.113.2 255.255.255.252",
                        "interface GigabitEthernet0/0",
                        " ip address 10.2.2.1 255.255.255.0",
                        "router bgp 65002",
                        " neighbor 203.0.113.1 remote-as 65001",
                        " network 10.2.2.0 mask 255.255.255.0"
                    ),
                    ip = "10.2.2.1",
                    mask = "255.255.255.0",
                    gw = null
                ),
                PtNetDevice("PC2", "Pc", true, emptyList(), "10.2.2.10", "255.255.255.0", "10.2.2.1")
            ),
            links = listOf(
                PtNetLink("PC1", "FastEthernet0", "R1", "GigabitEthernet0/0"),
                PtNetLink("R1", "GigabitEthernet0/1", "R2", "GigabitEthernet0/1"),
                PtNetLink("R2", "GigabitEthernet0/0", "PC2", "FastEthernet0")
            )
        )

        val result = PingEngine.ping(net, "PC1", "PC2")
        assertEquals("Expected eBGP ping to succeed: ${result.what} / ${result.why}", true, result.ok)
        assertEquals(listOf("PC1", "R1", "R2", "PC2"), result.path)
    }

    @Test
    fun `router port with ip address dhcp leases from pool and reaches server`() {
        val net = PtNet(
            devices = listOf(
                PtNetDevice(
                    name = "ISP",
                    type = "Router",
                    power = true,
                    config = listOf(
                        "hostname ISP",
                        "ip dhcp excluded-address 192.0.2.1 192.0.2.9",
                        "ip dhcp pool WAN",
                        " network 192.0.2.0 255.255.255.0",
                        " default-router 192.0.2.1",
                        "interface GigabitEthernet0/0",
                        " ip address 192.0.2.1 255.255.255.0",
                        "interface GigabitEthernet0/1",
                        " ip address 198.51.100.1 255.255.255.0"
                    ),
                    ip = "192.0.2.1",
                    mask = "255.255.255.0",
                    gw = null
                ),
                PtNetDevice(
                    name = "Edge",
                    type = "Router",
                    power = true,
                    config = listOf(
                        "hostname Edge",
                        "interface GigabitEthernet0/0",
                        " ip address dhcp",
                        "interface GigabitEthernet0/1",
                        " ip address 10.10.0.1 255.255.255.0"
                    ),
                    ip = "10.10.0.1",
                    mask = "255.255.255.0",
                    gw = null
                ),
                PtNetDevice("Web", "Server", true, emptyList(), "198.51.100.50", "255.255.255.0", "198.51.100.1")
            ),
            links = listOf(
                PtNetLink("Edge", "GigabitEthernet0/0", "ISP", "GigabitEthernet0/0"),
                PtNetLink("ISP", "GigabitEthernet0/1", "Web", "FastEthernet0")
            )
        )

        val result = PingEngine.ping(net, "Edge", "Web")
        assertEquals("Expected DHCP router port ping to succeed: ${result.what} / ${result.why}", true, result.ok)
        assertEquals(listOf("Edge", "ISP", "Web"), result.path)
    }

    @Test
    fun `wireless client joins the nearest AP matching its SSID`() {
        val doc = parseXml(
            """
            <DEVICES>
              <DEVICE>
                <ENGINE>
                  <NAME>AP_FAR</NAME>
                  <TYPE model="AP-PT">AccessPoint</TYPE>
                  <POWER>true</POWER>
                  <SSID>CampusWiFi</SSID>
                </ENGINE>
                <WORKSPACE><LOGICAL><X>900</X><Y>100</Y></LOGICAL></WORKSPACE>
              </DEVICE>
              <DEVICE>
                <ENGINE>
                  <NAME>AP_OTHER_SSID</NAME>
                  <TYPE model="AP-PT">AccessPoint</TYPE>
                  <POWER>true</POWER>
                  <SSID>GuestOnly</SSID>
                </ENGINE>
                <WORKSPACE><LOGICAL><X>110</X><Y>100</Y></LOGICAL></WORKSPACE>
              </DEVICE>
              <DEVICE>
                <ENGINE>
                  <NAME>AP_NEAR</NAME>
                  <TYPE model="AP-PT">AccessPoint</TYPE>
                  <POWER>true</POWER>
                  <SSID>CampusWiFi</SSID>
                </ENGINE>
                <WORKSPACE><LOGICAL><X>200</X><Y>100</Y></LOGICAL></WORKSPACE>
              </DEVICE>
              <DEVICE>
                <ENGINE>
                  <NAME>Laptop1</NAME>
                  <TYPE model="Laptop-PT">Laptop</TYPE>
                  <POWER>true</POWER>
                  <SSID>CampusWiFi</SSID>
                  <MODULE><SLOT><PORT>
                    <TYPE>eWireless</TYPE>
                  </PORT></SLOT></MODULE>
                </ENGINE>
                <WORKSPACE><LOGICAL><X>120</X><Y>100</Y></LOGICAL></WORKSPACE>
              </DEVICE>
            </DEVICES>
            <LINKS/>
            """.trimIndent()
        )

        val laptop = doc.devices.first { it.name == "Laptop1" }
        val apNear = doc.devices.first { it.name == "AP_NEAR" }
        val wirelessLink = doc.links.firstOrNull {
            it.cableType == PtCableType.WIRELESS &&
                (it.fromDeviceIndex == laptop.index || it.toDeviceIndex == laptop.index)
        }
        assertTrue("Expected wireless link for Laptop1", wirelessLink != null)
        val joinedIdx = if (wirelessLink!!.fromDeviceIndex == laptop.index) wirelessLink.toDeviceIndex else wirelessLink.fromDeviceIndex
        assertEquals("Laptop1 should join nearest AP with matching SSID (AP_NEAR)", apNear.index, joinedIdx)
    }
}
