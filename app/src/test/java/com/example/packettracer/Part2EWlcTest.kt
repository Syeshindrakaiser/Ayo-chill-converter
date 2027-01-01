package com.example.packettracer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Part2EWlcTest {

    private fun parseXml(xml: String): PtDocument {
        val decoded = PacketTracerDecodeResult.Success(
            sanitizedXml = xml,
            rawByteCount = xml.length,
            rawXmlCharCount = xml.length,
            pipelineUsed = "test",
            isActivity = false,
            strippedSections = emptyList()
        )
        return PacketTracerParser.parse("wlc-test.pkt", decoded)
    }

    private fun buildWlcTopologyXml(wlansXml: String, clientSsid: String = "CorpWifi", clientIpXml: String = "<PORT_DHCP_ENABLE>true</PORT_DHCP_ENABLE>"): String = """
        <PACKETTRACER5>
          <NETWORK>
            <DEVICES>
              <DEVICE>
                <SAVE_REF_ID>wlc1</SAVE_REF_ID>
                <ENGINE>
                  <NAME>WLC1</NAME>
                  <TYPE model="2504">WLC</TYPE>
                  <POWER>true</POWER>
                  <CAPWAP_AC>
                    <WLANS>
                      $wlansXml
                    </WLANS>
                  </CAPWAP_AC>
                </ENGINE>
                <WORKSPACE><LOGICAL><X>400</X><Y>200</Y></LOGICAL></WORKSPACE>
              </DEVICE>
              <DEVICE>
                <SAVE_REF_ID>lap1</SAVE_REF_ID>
                <ENGINE>
                  <NAME>LAP1</NAME>
                  <TYPE model="3702i">AccessPoint</TYPE>
                  <POWER>true</POWER>
                  <MODULE>
                    <PORT><TYPE>eCopperGigabitEthernet</TYPE><NAME>GigabitEthernet0</NAME><POWER>true</POWER></PORT>
                  </MODULE>
                </ENGINE>
                <WORKSPACE><LOGICAL><X>200</X><Y>200</Y></LOGICAL></WORKSPACE>
              </DEVICE>
              <DEVICE>
                <SAVE_REF_ID>laptop1</SAVE_REF_ID>
                <ENGINE>
                  <NAME>Laptop1</NAME>
                  <TYPE model="Laptop-PT">Laptop</TYPE>
                  <POWER>true</POWER>
                  <SSID>$clientSsid</SSID>
                  <MODULE>
                    <PORT>
                      <TYPE>eWireless</TYPE>
                      <NAME>Wireless0</NAME>
                      <POWER>true</POWER>
                      $clientIpXml
                    </PORT>
                  </MODULE>
                </ENGINE>
                <WORKSPACE><LOGICAL><X>180</X><Y>300</Y></LOGICAL></WORKSPACE>
              </DEVICE>
              <DEVICE>
                <SAVE_REF_ID>sw1</SAVE_REF_ID>
                <ENGINE>
                  <NAME>SW1</NAME>
                  <TYPE model="2960-24TT">Switch</TYPE>
                  <POWER>true</POWER>
                  <RUNNINGCONFIG>
                    <LINE>interface GigabitEthernet0/1</LINE>
                    <LINE> switchport mode trunk</LINE>
                    <LINE>interface GigabitEthernet0/2</LINE>
                    <LINE> switchport mode trunk</LINE>
                    <LINE>interface FastEthernet0/1</LINE>
                    <LINE> switchport mode access</LINE>
                    <LINE> switchport access vlan 1</LINE>
                  </RUNNINGCONFIG>
                </ENGINE>
                <WORKSPACE><LOGICAL><X>350</X><Y>100</Y></LOGICAL></WORKSPACE>
              </DEVICE>
              <DEVICE>
                <SAVE_REF_ID>r1</SAVE_REF_ID>
                <ENGINE>
                  <NAME>R1</NAME>
                  <TYPE model="2911">Router</TYPE>
                  <POWER>true</POWER>
                  <RUNNINGCONFIG>
                    <LINE>interface GigabitEthernet0/0</LINE>
                    <LINE> no shutdown</LINE>
                    <LINE>interface GigabitEthernet0/0.1</LINE>
                    <LINE> encapsulation dot1Q 1 native</LINE>
                    <LINE> ip address 192.168.1.1 255.255.255.0</LINE>
                    <LINE>interface GigabitEthernet0/0.20</LINE>
                    <LINE> encapsulation dot1Q 20</LINE>
                    <LINE> ip address 192.168.20.1 255.255.255.0</LINE>
                    <LINE>ip dhcp pool VLAN1</LINE>
                    <LINE> network 192.168.1.0 255.255.255.0</LINE>
                    <LINE> default-router 192.168.1.1</LINE>
                    <LINE>ip dhcp pool VLAN20</LINE>
                    <LINE> network 192.168.20.0 255.255.255.0</LINE>
                    <LINE> default-router 192.168.20.1</LINE>
                  </RUNNINGCONFIG>
                </ENGINE>
                <WORKSPACE><LOGICAL><X>350</X><Y>20</Y></LOGICAL></WORKSPACE>
              </DEVICE>
            </DEVICES>
            <LINKS>
              <LINK>
                <CABLE>
                  <FROM>wlc1</FROM><PORT>GigabitEthernet1</PORT>
                  <TO>sw1</TO><PORT>GigabitEthernet0/1</PORT>
                  <TYPE>eStraightThrough</TYPE><FUNCTIONAL>true</FUNCTIONAL>
                </CABLE>
              </LINK>
              <LINK>
                <CABLE>
                  <FROM>r1</FROM><PORT>GigabitEthernet0/0</PORT>
                  <TO>sw1</TO><PORT>GigabitEthernet0/2</PORT>
                  <TYPE>eStraightThrough</TYPE><FUNCTIONAL>true</FUNCTIONAL>
                </CABLE>
              </LINK>
              <LINK>
                <CABLE>
                  <FROM>lap1</FROM><PORT>GigabitEthernet0</PORT>
                  <TO>sw1</TO><PORT>FastEthernet0/1</PORT>
                  <TYPE>eStraightThrough</TYPE><FUNCTIONAL>true</FUNCTIONAL>
                </CABLE>
              </LINK>
            </LINKS>
          </NETWORK>
        </PACKETTRACER5>
    """.trimIndent()

    @Test
    fun `WLC WLAN VLAN 20 places lightweight AP client in VLAN 20 and pings VLAN 20 gateway`() {
        val doc = parseXml(
            buildWlcTopologyXml(
                wlansXml = "<WLAN_CONFIG><SSID>CorpWifi</SSID><VLAN>20</VLAN></WLAN_CONFIG>"
            )
        )
        val wlc = doc.devices.first { it.name == "WLC1" }
        assertEquals(listOf(PtWlcWlan("CorpWifi", 20)), wlc.wlcWlans)

        val net = PingEngine.toNet(doc)
        val res = PingEngine.ping(net, "Laptop1", "192.168.20.1", bestEffort = false)
        assertEquals("Expected ping success to VLAN 20 gateway, got ${res.code}: ${res.what} / ${res.why}", true, res.ok)
        assertTrue("Expected VLAN 20 DHCP lease, got: ${res.why}", res.why.contains("192.168.20."))
    }

    @Test
    fun `WLC WLAN with VLAN 0 keeps default VLAN 1 behavior`() {
        val doc = parseXml(
            buildWlcTopologyXml(
                wlansXml = "<WLAN_CONFIG><SSID>CorpWifi</SSID><VLAN>0</VLAN></WLAN_CONFIG>"
            )
        )
        val net = PingEngine.toNet(doc)
        val res = PingEngine.ping(net, "Laptop1", "192.168.1.1", bestEffort = false)
        assertEquals("Expected ping success to VLAN 1 gateway, got ${res.code}: ${res.what} / ${res.why}", true, res.ok)
        assertTrue("Expected VLAN 1 DHCP lease, got: ${res.why}", res.why.contains("192.168.1."))
    }

    @Test
    fun `WLC with no WLAN configured gives clients no address even in best-effort mode`() {
        val doc = parseXml(buildWlcTopologyXml(wlansXml = ""))
        val wlc = doc.devices.first { it.name == "WLC1" }
        assertTrue(wlc.wlcWlans.isEmpty())

        val net = PingEngine.toNet(doc)
        val resNormal = PingEngine.ping(net, "Laptop1", "192.168.1.1", bestEffort = false)
        assertEquals(false, resNormal.ok)
        assertEquals("NO_IP", resNormal.code)
        assertTrue("Expected WLC no-WLAN explanation, got: ${resNormal.why}", resNormal.why.contains("no WLAN"))

        val resBest = PingEngine.ping(net, "Laptop1", "192.168.1.1", bestEffort = true)
        assertEquals(false, resBest.ok)
        assertEquals("NO_IP", resBest.code)
        assertTrue("Expected WLC no-WLAN explanation in best-effort, got: ${resBest.why}", resBest.why.contains("no WLAN"))
    }
}
