package com.example.packettracer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VlsmPlannerTest {

    private fun dev(
        name: String,
        type: String,
        power: Boolean = true,
        config: List<String> = emptyList(),
        ip: String? = null,
        mask: String? = null,
        gw: String? = null
    ) = PtNetDevice(
        name = name,
        type = type,
        power = power,
        config = config,
        ip = ip,
        mask = mask,
        gw = gw
    )

    private fun makeDoc(
        devices: List<PtDevice> = emptyList(),
        notes: List<PtNote> = emptyList(),
        instructionPages: List<String> = emptyList()
    ) = PtDocument(
        fileName = "vlsm.pka",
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
    fun textbookVlsmAllocatesNonOverlappingLargestFirstSubnets() {
        val base = VlsmPlanner.SubnetRange(VlsmPlanner.ipToLong("192.168.10.0"), 24)
        val reqs = listOf(
            VlsmPlanner.HostRequirement("WAN R1-R2", 2, isPointToPoint = true),
            VlsmPlanner.HostRequirement("LAN C", 25),
            VlsmPlanner.HostRequirement("LAN A", 100),
            VlsmPlanner.HostRequirement("LAN D", 12),
            VlsmPlanner.HostRequirement("LAN B", 50),
            VlsmPlanner.HostRequirement("WAN R2-R3", 2, isPointToPoint = true)
        )
        val res = VlsmPlanner.allocate(base, reqs)
        assertTrue(res.unallocated.isEmpty())
        assertEquals(6, res.allocated.size)

        val byLabel = res.allocated.associateBy { it.requirement.label }
        assertEquals("192.168.10.0/25", byLabel["LAN A"]!!.range.cidr)
        assertEquals("255.255.255.128", byLabel["LAN A"]!!.range.maskStr)
        assertEquals("0.0.0.127", byLabel["LAN A"]!!.range.wildcardStr)
        assertEquals("192.168.10.128/26", byLabel["LAN B"]!!.range.cidr)
        assertEquals("192.168.10.192/27", byLabel["LAN C"]!!.range.cidr)
        assertEquals("192.168.10.224/28", byLabel["LAN D"]!!.range.cidr)
        assertEquals("192.168.10.240/30", byLabel["WAN R1-R2"]!!.range.cidr)
        assertEquals("192.168.10.244/30", byLabel["WAN R2-R3"]!!.range.cidr)

        // Verify zero overlaps across all allocated blocks
        val ranges = res.allocated.map { it.range }
        for (i in ranges.indices) {
            for (j in i + 1 until ranges.size) {
                assertTrue("${ranges[i].cidr} overlaps ${ranges[j].cidr}", !ranges[i].overlaps(ranges[j]))
            }
        }
    }

    @Test
    fun vlsmCarvesAroundReservedSubnetsWithoutOverlap() {
        val base = VlsmPlanner.SubnetRange(VlsmPlanner.ipToLong("10.0.0.0"), 24)
        val reserved = listOf(VlsmPlanner.SubnetRange(VlsmPlanner.ipToLong("10.0.0.0"), 26, "Existing"))
        val reqs = listOf(
            VlsmPlanner.HostRequirement("New LAN", 50),
            VlsmPlanner.HostRequirement("WAN", 2, isPointToPoint = true)
        )
        val res = VlsmPlanner.allocate(base, reqs, reserved = reserved)
        assertTrue(res.unallocated.isEmpty())
        val byLabel = res.allocated.associateBy { it.requirement.label }
        assertEquals("10.0.0.64/26", byLabel["New LAN"]!!.range.cidr)
        assertEquals("10.0.0.128/30", byLabel["WAN"]!!.range.cidr)
        assertTrue(res.allocated.none { it.range.overlaps(reserved[0]) })
    }

    @Test
    fun vlsmReportsOverflowExplicitlyWhenBaseBlockIsTooSmall() {
        val base = VlsmPlanner.SubnetRange(VlsmPlanner.ipToLong("192.168.1.0"), 26) // 64 total
        val reqs = listOf(
            VlsmPlanner.HostRequirement("LAN 1", 30), // /27 (32)
            VlsmPlanner.HostRequirement("LAN 2", 30), // /27 (32)
            VlsmPlanner.HostRequirement("LAN 3", 10)  // does not fit
        )
        val res = VlsmPlanner.allocate(base, reqs)
        assertEquals(2, res.allocated.size)
        assertEquals(1, res.unallocated.size)
        assertEquals("LAN 3", res.unallocated[0].label)
    }

    @Test
    fun equalSizedFlsmSplitsBlockCorrectly() {
        val base = VlsmPlanner.SubnetRange(VlsmPlanner.ipToLong("192.168.50.0"), 24)
        val res = VlsmPlanner.allocateEqualSubnets(base, count = 4)
        assertTrue(res.unallocated.isEmpty())
        assertEquals(
            listOf("192.168.50.0/26", "192.168.50.64/26", "192.168.50.128/26", "192.168.50.192/26"),
            res.allocated.map { it.range.cidr }
        )
    }

    @Test
    fun autoFixReadsVlsmTableAddressesWholeTopologyAndPassesPing() {
        val html = """
            <html><body>
            <h2>VLSM Addressing Design</h2>
            <p>You have been assigned the address space 172.16.10.0/24 to subnet using VLSM.</p>
            <table>
              <tr><th>Subnet Name</th><th>Hosts Needed</th></tr>
              <tr><td>R1 LAN</td><td>100</td></tr>
              <tr><td>R2 LAN</td><td>50</td></tr>
              <tr><td>WAN R1 to R2</td><td>2</td></tr>
              <tr><td>[[FutureVLAN]]</td><td>[[Count]]</td></tr>
            </table>
            </body></html>
        """.trimIndent()
        val r1 = dev("R1", "Router", config = listOf("interface GigabitEthernet0/0", " shutdown", "interface Serial0/0/0", " shutdown"))
        val r2 = dev("R2", "Router", config = listOf("interface GigabitEthernet0/0", " shutdown", "interface Serial0/0/0", " shutdown"))
        val s1 = dev("S1", "Switch")
        val s2 = dev("S2", "Switch")
        val pc1 = dev("PC1", "Pc")
        val pc2 = dev("PC2", "Pc")
        val doc = makeDoc(
            devices = listOf(
                PtDevice(0, "R1", "Router", "1941", PtDeviceCategory.ROUTER, true, 0f, 0f, emptyList(), emptyList(), null, null, null, null, emptyList(), true, emptyList(), false),
                PtDevice(1, "R2", "Router", "1941", PtDeviceCategory.ROUTER, true, 100f, 0f, emptyList(), emptyList(), null, null, null, null, emptyList(), true, emptyList(), false),
                PtDevice(2, "S1", "Switch", "2960", PtDeviceCategory.SWITCH, true, 0f, 100f, emptyList(), emptyList(), null, null, null, null, emptyList(), false, emptyList(), false),
                PtDevice(3, "S2", "Switch", "2960", PtDeviceCategory.SWITCH, true, 100f, 100f, emptyList(), emptyList(), null, null, null, null, emptyList(), false, emptyList(), false),
                PtDevice(4, "PC1", "Pc", "PC-PT", PtDeviceCategory.PC, true, 0f, 200f, emptyList(), emptyList(), null, null, null, null, emptyList(), false, emptyList(), false),
                PtDevice(5, "PC2", "Pc", "PC-PT", PtDeviceCategory.PC, true, 100f, 200f, emptyList(), emptyList(), null, null, null, null, emptyList(), false, emptyList(), false)
            ),
            instructionPages = listOf(html)
        )
        val net = PtNet(
            listOf(r1, r2, s1, s2, pc1, pc2),
            listOf(
                PtNetLink("R1", "Serial0/0/0", "R2", "Serial0/0/0"),
                PtNetLink("R1", "GigabitEthernet0/0", "S1", "GigabitEthernet0/1"),
                PtNetLink("S1", "FastEthernet0/1", "PC1", "FastEthernet0"),
                PtNetLink("R2", "GigabitEthernet0/0", "S2", "GigabitEthernet0/1"),
                PtNetLink("S2", "FastEthernet0/1", "PC2", "FastEthernet0")
            )
        )

        val cli = PtCli(net).apply { writeMode = true }
        val res = AutoFix.apply(cli, bestEffort = false, doc = doc)
        assertTrue("Expected VLSM changes, got ${res.changes}", res.changes.any { it.startsWith("[VLSM]") })
        assertTrue("Expected zero overlaps", VlsmPlanner.findOverlaps(res.net).isEmpty())

        val fixedPc1 = res.net.devices.first { it.name == "PC1" }
        val fixedPc2 = res.net.devices.first { it.name == "PC2" }
        assertEquals("172.16.10.2", fixedPc1.ip)
        assertEquals("255.255.255.128", fixedPc1.mask)
        assertEquals("172.16.10.1", fixedPc1.gw)
        assertEquals("172.16.10.130", fixedPc2.ip)
        assertEquals("255.255.255.192", fixedPc2.mask)
        assertEquals("172.16.10.129", fixedPc2.gw)

        val ping = PingEngine.ping(res.net, "PC1", "PC2", bestEffort = false)
        assertEquals("Expected PC1 -> PC2 ping to succeed after VLSM + Auto Fix routing: ${ping.why}", true, ping.ok)
    }

    @Test
    fun vlsmLastUsableGatewayConventionWorks() {
        val html = """
            <p>Use VLSM on 192.168.20.0/24 and assign the last usable IP address as the default gateway.</p>
            <p>R1 LAN requires 25 hosts.</p>
        """.trimIndent()
        val r1 = dev("R1", "Router")
        val pc1 = dev("PC1", "Pc")
        val doc = makeDoc(
            devices = listOf(
                PtDevice(0, "R1", "Router", "1941", PtDeviceCategory.ROUTER, true, 0f, 0f, emptyList(), emptyList(), null, null, null, null, emptyList(), true, emptyList(), false),
                PtDevice(1, "PC1", "Pc", "PC-PT", PtDeviceCategory.PC, true, 0f, 50f, emptyList(), emptyList(), null, null, null, null, emptyList(), false, emptyList(), false)
            ),
            instructionPages = listOf(html)
        )
        val cli = PtCli(PtNet(listOf(r1, pc1), listOf(PtNetLink("R1", "GigabitEthernet0/0", "PC1", "FastEthernet0")))).apply { writeMode = true }
        val res = VlsmPlanner.apply(doc, cli)
        assertTrue(res.changes.any { it.contains("192.168.20.30 255.255.255.224") })
        assertEquals("192.168.20.1", cli.device("PC1").ip)
        assertEquals("192.168.20.30", cli.device("PC1").gw)
    }

    @Test
    fun findOverlapsDetectsCollidingRoutedSubnets() {
        val r1 = dev(
            "R1", "Router",
            config = listOf(
                "interface GigabitEthernet0/0",
                " ip address 192.168.1.1 255.255.255.0",
                "interface GigabitEthernet0/1",
                " ip address 192.168.1.130 255.255.255.128"
            )
        )
        val overlaps = VlsmPlanner.findOverlaps(PtNet(listOf(r1), emptyList()))
        assertEquals(1, overlaps.size)
        assertEquals("192.168.1.0/24", overlaps[0].first.cidr)
        assertEquals("192.168.1.128/25", overlaps[0].second.cidr)
    }
}
