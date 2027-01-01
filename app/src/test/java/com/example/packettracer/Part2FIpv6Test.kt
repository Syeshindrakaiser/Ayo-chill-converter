package com.example.packettracer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Part2FIpv6Test {

    @Test
    fun `eui-64 flips UL bit and inserts FFFE`() {
        val prefix = Ipv6Address.parse("2001:db8:1::")!!
        val result = Ipv6Address.applyEui64(prefix, "0001.42AB.CD12")!!
        assertEquals("2001:db8:1:0:201:42ff:feab:cd12", result.toCompressedString())
    }

    @Test
    fun `parser reads host IPV6_ tags under PORT without breaking IPv4`() {
        val xml = """
            <PACKETTRACER5>
              <NETWORK>
                <DEVICES>
                  <DEVICE>
                    <ENGINE>
                      <NAME>PC-V6</NAME>
                      <TYPE model="PC-PT">Pc</TYPE>
                      <POWER>true</POWER>
                      <MODULE>
                        <PORT>
                          <TYPE>eCopperFastEthernet</TYPE>
                          <POWER>true</POWER>
                          <MACADDRESS>0011.2233.4455</MACADDRESS>
                          <IP>192.168.1.10</IP>
                          <SUBNET>255.255.255.0</SUBNET>
                          <PORT_GATEWAY>192.168.1.1</PORT_GATEWAY>
                          <IPV6_ADDRESS>2001:db8:1::10</IPV6_ADDRESS>
                          <IPV6_PREFIX_LEN>64</IPV6_PREFIX_LEN>
                          <IPV6_LINK_LOCAL>fe80::10</IPV6_LINK_LOCAL>
                          <IPV6_DEFAULT_GATEWAY>2001:db8:1::1</IPV6_DEFAULT_GATEWAY>
                          <IPV6_AUTO_CONFIG>true</IPV6_AUTO_CONFIG>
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
        val doc = PacketTracerParser.parse("ipv6.pkt", decoded)
        val ifc = doc.devices.single().interfaces.single()
        assertEquals("192.168.1.10", ifc.ipAddress)
        assertEquals("255.255.255.0", ifc.subnetMask)
        assertEquals("192.168.1.1", ifc.gateway)
        assertEquals("2001:db8:1::10", ifc.ipv6Address)
        assertEquals(64, ifc.ipv6PrefixLength)
        assertEquals("fe80::10", ifc.ipv6LinkLocal)
        assertEquals("2001:db8:1::1", ifc.ipv6Gateway)
        assertTrue(ifc.ipv6AutoConfig)
    }

    @Test
    fun `routed IPv6 ping requires ipv6 unicast-routing and succeeds when enabled`() {
        val pc1 = PtNetDevice(
            name = "PC1", type = "Pc", power = true, config = emptyList(),
            ip = null, mask = null, gw = null,
            ipv6 = "2001:db8:1::10", ipv6PrefixLen = 64, ipv6Gw = "2001:db8:1::1"
        )
        val pc2 = PtNetDevice(
            name = "PC2", type = "Pc", power = true, config = emptyList(),
            ip = null, mask = null, gw = null,
            ipv6 = "2001:db8:2::20", ipv6PrefixLen = 64, ipv6Gw = "2001:db8:2::1"
        )
        fun router(withUnicast: Boolean) = PtNetDevice(
            name = "R1", type = "Router", power = true,
            config = buildList {
                if (withUnicast) add("ipv6 unicast-routing")
                add("interface GigabitEthernet0/0")
                add(" ipv6 address 2001:db8:1::1/64")
                add(" no shutdown")
                add("interface GigabitEthernet0/1")
                add(" ipv6 address 2001:db8:2::1/64")
                add(" no shutdown")
            },
            ip = null, mask = null, gw = null
        )
        val links = listOf(
            PtNetLink("PC1", "FastEthernet0", "R1", "GigabitEthernet0/0"),
            PtNetLink("R1", "GigabitEthernet0/1", "PC2", "FastEthernet0")
        )

        val failRes = PingEngine.ping(PtNet(listOf(pc1, router(false), pc2), links), "PC1", "2001:db8:2::20")
        assertEquals(false, failRes.ok)
        assertEquals("IPV6_ROUTING_OFF", failRes.code)

        val okRes = PingEngine.ping(PtNet(listOf(pc1, router(true), pc2), links), "PC1", "PC2")
        assertEquals("Expected IPv6 ping success, got ${okRes.code}: ${okRes.what} / ${okRes.why}", true, okRes.ok)
        assertEquals(listOf("PC1", "R1", "PC2"), okRes.path)
    }

    @Test
    fun `floating ipv6 static route fails over when primary link is shut down`() {
        val pc1 = PtNetDevice(
            name = "PC1", type = "Pc", power = true, config = emptyList(),
            ip = null, mask = null, gw = null,
            ipv6 = "2001:db8:1::10", ipv6PrefixLen = 64, ipv6Gw = "2001:db8:1::1"
        )
        val r1 = PtNetDevice(
            name = "R1", type = "Router", power = true,
            config = listOf(
                "ipv6 unicast-routing",
                "interface GigabitEthernet0/0",
                " ipv6 address 2001:db8:1::1/64",
                " no shutdown",
                "interface Serial0/0/0",
                " ipv6 address 2001:db8:10::1/64",
                " shutdown",
                "interface Serial0/0/1",
                " ipv6 address 2001:db8:20::1/64",
                " no shutdown",
                "ipv6 route 2001:db8:99::/64 2001:db8:10::2 1",
                "ipv6 route 2001:db8:99::/64 2001:db8:20::2 10"
            ),
            ip = null, mask = null, gw = null
        )
        val r2 = PtNetDevice(
            name = "R2", type = "Router", power = true,
            config = listOf(
                "ipv6 unicast-routing",
                "interface Serial0/0/0",
                " ipv6 address 2001:db8:10::2/64",
                " no shutdown",
                "interface Serial0/0/1",
                " ipv6 address 2001:db8:20::2/64",
                " no shutdown",
                "interface GigabitEthernet0/0",
                " ipv6 address 2001:db8:99::1/64",
                " no shutdown",
                "ipv6 route 2001:db8:1::/64 2001:db8:20::1"
            ),
            ip = null, mask = null, gw = null
        )
        val srv = PtNetDevice(
            name = "SRV", type = "Server", power = true, config = emptyList(),
            ip = null, mask = null, gw = null,
            ipv6 = "2001:db8:99::10", ipv6PrefixLen = 64, ipv6Gw = "2001:db8:99::1"
        )
        val net = PtNet(
            devices = listOf(pc1, r1, r2, srv),
            links = listOf(
                PtNetLink("PC1", "FastEthernet0", "R1", "GigabitEthernet0/0"),
                PtNetLink("R1", "Serial0/0/0", "R2", "Serial0/0/0"),
                PtNetLink("R1", "Serial0/0/1", "R2", "Serial0/0/1"),
                PtNetLink("R2", "GigabitEthernet0/0", "SRV", "FastEthernet0")
            )
        )
        val res = PingEngine.ping(net, "PC1", "2001:db8:99::10")
        assertEquals("Expected floating route failover success, got ${res.code}: ${res.what} / ${res.why}", true, res.ok)
        assertEquals(listOf("PC1", "R1", "R2", "SRV"), res.path)
    }

    @Test
    fun `ipv6 address eui-64 resolves from device MAC and responds to ping`() {
        val pc = PtNetDevice(
            name = "PC1", type = "Pc", power = true, config = emptyList(),
            ip = null, mask = null, gw = null,
            ipv6 = "2001:db8:1::10", ipv6PrefixLen = 64, ipv6Gw = "2001:db8:1:0:201:42ff:feab:cd12"
        )
        val r1 = PtNetDevice(
            name = "R1", type = "Router", power = true,
            config = listOf(
                "ipv6 unicast-routing",
                "interface GigabitEthernet0/0",
                " ipv6 address 2001:db8:1::/64 eui-64",
                " no shutdown"
            ),
            ip = null, mask = null, gw = null,
            ifMacs = mapOf("GigabitEthernet0/0" to "0001.42AB.CD12")
        )
        val net = PtNet(listOf(pc, r1), listOf(PtNetLink("PC1", "FastEthernet0", "R1", "GigabitEthernet0/0")))
        val res = PingEngine.ping(net, "PC1", "2001:db8:1:0:201:42ff:feab:cd12")
        assertEquals("Expected EUI-64 ping success, got ${res.code}: ${res.what} / ${res.why}", true, res.ok)
    }
}
