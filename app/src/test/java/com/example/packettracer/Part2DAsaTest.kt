package com.example.packettracer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Part2DAsaTest {

    private fun baseTopology(asaConfig: List<String>): PtNet {
        val insidePc = PtNetDevice(
            name = "PC-IN",
            type = "Pc",
            power = true,
            config = emptyList(),
            ip = "192.168.1.10",
            mask = "255.255.255.0",
            gw = "192.168.1.1"
        )
        val asa = PtNetDevice(
            name = "ASA1",
            type = "Router",
            power = true,
            config = asaConfig,
            ip = null,
            mask = null,
            gw = null
        )
        val rOut = PtNetDevice(
            name = "ISP",
            type = "Router",
            power = true,
            config = listOf(
                "interface GigabitEthernet0/0",
                " ip address 203.0.113.2 255.255.255.0",
                " no shutdown",
                "interface GigabitEthernet0/1",
                " ip address 10.20.30.1 255.255.255.0",
                " no shutdown",
                "ip route 192.168.1.0 255.255.255.0 203.0.113.1"
            ),
            ip = null,
            mask = null,
            gw = null
        )
        val outServer = PtNetDevice(
            name = "SRV-OUT",
            type = "Server",
            power = true,
            config = emptyList(),
            ip = "10.20.30.10",
            mask = "255.255.255.0",
            gw = "10.20.30.1"
        )
        return PtNet(
            devices = listOf(insidePc, asa, rOut, outServer),
            links = listOf(
                PtNetLink("PC-IN", "FastEthernet0", "ASA1", "GigabitEthernet1/1"),
                PtNetLink("ASA1", "GigabitEthernet1/2", "ISP", "GigabitEthernet0/0"),
                PtNetLink("ISP", "GigabitEthernet0/1", "SRV-OUT", "FastEthernet0")
            )
        )
    }

    private fun baseAsaLines(): List<String> = listOf(
        "interface GigabitEthernet1/1",
        " nameif inside",
        " security-level 100",
        " ip address 192.168.1.1 255.255.255.0",
        " no shutdown",
        "interface GigabitEthernet1/2",
        " nameif outside",
        " security-level 0",
        " ip address 203.0.113.1 255.255.255.0",
        " no shutdown",
        "route outside 0.0.0.0 0.0.0.0 203.0.113.2"
    )

    @Test
    fun `ASA blocks lower to higher security traffic without ACL`() {
        val net = baseTopology(baseAsaLines())
        val res = PingEngine.ping(net, "SRV-OUT", "PC-IN")
        assertEquals(false, res.ok)
        assertEquals("ASA_SEC_LEVEL", res.code)
        assertEquals("ASA1", res.device)
    }

    @Test
    fun `ASA allows lower to higher traffic with extended ACL using subnet mask`() {
        val cfg = baseAsaLines() + listOf(
            "access-list OUT_IN extended permit icmp 10.20.30.0 255.255.255.0 192.168.1.0 255.255.255.0",
            "access-group OUT_IN in interface outside"
        )
        val net = baseTopology(cfg)
        val res = PingEngine.ping(net, "SRV-OUT", "PC-IN")
        assertEquals("Expected ping success, got ${res.code}: ${res.what} / ${res.why}", true, res.ok)
    }

    @Test
    fun `ASA blocks echo reply without inspect icmp or ACL`() {
        val net = baseTopology(baseAsaLines())
        val res = PingEngine.ping(net, "PC-IN", "SRV-OUT")
        assertEquals(false, res.ok)
        assertEquals("ASA_SEC_LEVEL", res.code)
        assertTrue("Expected inspect icmp explanation, got: ${res.why}", res.why.contains("inspect icmp"))
    }

    @Test
    fun `ASA allows echo reply when policy-map inspect icmp and service-policy are configured`() {
        val cfg = baseAsaLines() + listOf(
            "policy-map global_policy",
            " class inspection_default",
            "  inspect icmp",
            "service-policy global_policy global"
        )
        val net = baseTopology(cfg)
        val issues = PingEngine.diagnose(net)
        assertFalse(
            "service-policy must not be reported as UNSUPPORTED: $issues",
            issues.any { it.code == "UNSUPPORTED" && it.line.contains("service-policy") }
        )
        val res = PingEngine.ping(net, "PC-IN", "SRV-OUT")
        assertEquals("Expected ping success with inspect icmp, got ${res.code}: ${res.what} / ${res.why}", true, res.ok)
    }

    @Test
    fun `ASA allows echo reply with explicit echo-reply ACL without inspect icmp`() {
        val cfg = baseAsaLines() + listOf(
            "access-list OUT_IN extended permit icmp any any echo-reply",
            "access-group OUT_IN in interface outside"
        )
        val net = baseTopology(cfg)
        val res = PingEngine.ping(net, "PC-IN", "SRV-OUT")
        assertEquals("Expected ping success with echo-reply ACL, got ${res.code}: ${res.what} / ${res.why}", true, res.ok)
    }
}
