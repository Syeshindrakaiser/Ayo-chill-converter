package com.example.packettracer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Part2BTest {

    @Test
    fun `failed ping names both devices when gateway IP is duplicated`() {
        val pc = PtNetDevice(
            name = "PC1",
            type = "Pc",
            power = true,
            config = emptyList(),
            ip = "192.168.10.10",
            mask = "255.255.255.0",
            gw = "192.168.10.1"
        )
        val sw = PtNetDevice(
            name = "SW1",
            type = "Switch",
            power = true,
            config = emptyList(),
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
                " ip address 192.168.10.1 255.255.255.0",
                " no shutdown"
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
                "interface GigabitEthernet0/0",
                " ip address 192.168.10.1 255.255.255.0",
                " no shutdown"
            ),
            ip = null,
            mask = null,
            gw = null
        )
        val net = PtNet(
            devices = listOf(pc, sw, r1, r2),
            links = listOf(
                PtNetLink("PC1", "FastEthernet0", "SW1", "FastEthernet0/1"),
                PtNetLink("SW1", "GigabitEthernet0/1", "R1", "GigabitEthernet0/0"),
                PtNetLink("SW1", "GigabitEthernet0/2", "R2", "GigabitEthernet0/0")
            )
        )

        val result = PingEngine.ping(net, "PC1", "8.8.8.8")
        assertEquals(false, result.ok)
        assertTrue("Expected duplicate gateway note, got: ${result.why}", result.why.contains("Duplicate gateway"))
        assertTrue("Expected R1 in result why, got: ${result.why}", result.why.contains("R1"))
        assertTrue("Expected R2 in result why, got: ${result.why}", result.why.contains("R2"))
        assertTrue("Expected gateway IP in result why, got: ${result.why}", result.why.contains("192.168.10.1"))
    }

    @Test
    fun `failed ping does not falsely flag HSRP standby VIP as duplicate gateway`() {
        val pc = PtNetDevice(
            name = "PC1",
            type = "Pc",
            power = true,
            config = emptyList(),
            ip = "192.168.10.10",
            mask = "255.255.255.0",
            gw = "192.168.10.1"
        )
        val sw = PtNetDevice(
            name = "SW1",
            type = "Switch",
            power = true,
            config = emptyList(),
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
                " ip address 192.168.10.2 255.255.255.0",
                " standby 1 ip 192.168.10.1",
                " no shutdown"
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
                "interface GigabitEthernet0/0",
                " ip address 192.168.10.3 255.255.255.0",
                " standby 1 ip 192.168.10.1",
                " no shutdown"
            ),
            ip = null,
            mask = null,
            gw = null
        )
        val net = PtNet(
            devices = listOf(pc, sw, r1, r2),
            links = listOf(
                PtNetLink("PC1", "FastEthernet0", "SW1", "FastEthernet0/1"),
                PtNetLink("SW1", "GigabitEthernet0/1", "R1", "GigabitEthernet0/0"),
                PtNetLink("SW1", "GigabitEthernet0/2", "R2", "GigabitEthernet0/0")
            )
        )

        val result = PingEngine.ping(net, "PC1", "8.8.8.8")
        assertEquals(false, result.ok)
        assertFalse("HSRP VIP must not be flagged as duplicate gateway: ${result.why}", result.why.contains("Duplicate gateway"))
    }
}
