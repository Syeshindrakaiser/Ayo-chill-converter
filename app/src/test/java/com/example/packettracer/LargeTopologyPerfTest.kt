package com.example.packettracer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Synthetic 250-device, 260-link enterprise stress test verifying PingEngine indexing,
 * LRU caching, ConnectivityEstimator.estimateBatch, cooperative cancellation, and thread safety.
 */
class LargeTopologyPerfTest {

    private fun buildLargeEnterpriseDoc(): PtDocument {
        val devices = mutableListOf<PtDevice>()
        val links = mutableListOf<PtLink>()
        var nextLink = 0

        fun addDev(
            name: String,
            rawType: String,
            category: PtDeviceCategory,
            interfaces: List<PtInterface>,
            gateway: String? = null,
            runningConfig: String? = null,
            hasIpRouting: Boolean = false
        ): PtDevice {
            val d = PtDevice(
                index = devices.size,
                name = name,
                rawType = rawType,
                model = rawType,
                category = category,
                isPoweredOn = true,
                x = (devices.size % 25) * 80f,
                y = (devices.size / 25) * 80f,
                interfaces = interfaces,
                vlans = emptyList(),
                gateway = gateway,
                dnsServer = null,
                runningConfig = runningConfig,
                startupConfig = null,
                staticRoutes = emptyList(),
                hasIpRouting = hasIpRouting,
                dynamicRoutingProtocols = if (hasIpRouting) listOf("OSPF") else emptyList(),
                hasNat = false
            )
            devices.add(d)
            return d
        }

        fun link(a: PtDevice, aPort: String, b: PtDevice, bPort: String) {
            links.add(
                PtLink(
                    index = nextLink++,
                    fromDeviceIndex = a.index,
                    fromPort = aPort,
                    toDeviceIndex = b.index,
                    toPort = bPort,
                    cableType = PtCableType.STRAIGHT_THROUGH,
                    functional = true
                )
            )
        }

        // 4 core routers in a ring running OSPF area 0
        val routers = (0 until 4).map { r ->
            val next = (r + 1) % 4
            val prev = (r + 3) % 4
            val lanNet = "10.${r + 1}.0"
            val cfg = buildString {
                appendLine("hostname R$r")
                appendLine("interface GigabitEthernet0/0")
                appendLine(" ip address $lanNet.1 255.255.0.0")
                appendLine(" no shutdown")
                appendLine("interface GigabitEthernet0/1")
                appendLine(" ip address 172.16.$r.1 255.255.255.252")
                appendLine(" no shutdown")
                appendLine("interface GigabitEthernet0/2")
                appendLine(" ip address 172.16.$prev.2 255.255.255.252")
                appendLine(" no shutdown")
                appendLine("router ospf 1")
                appendLine(" router-id ${r + 1}.${r + 1}.${r + 1}.${r + 1}")
                appendLine(" network $lanNet.0 0.0.255.255 area 0")
                appendLine(" network 172.16.$r.0 0.0.0.3 area 0")
                appendLine(" network 172.16.$prev.0 0.0.0.3 area 0")
            }
            addDev(
                name = "R$r",
                rawType = "Router",
                category = PtDeviceCategory.ROUTER,
                interfaces = listOf(
                    PtInterface("GigabitEthernet0/0", "$lanNet.1", "255.255.0.0", adminUp = true),
                    PtInterface("GigabitEthernet0/1", "172.16.$r.1", "255.255.255.252", adminUp = true),
                    PtInterface("GigabitEthernet0/2", "172.16.$prev.2", "255.255.255.252", adminUp = true)
                ),
                runningConfig = cfg,
                hasIpRouting = true
            ).also { check(next in 0..3 && prev in 0..3) }
        }
        for (r in 0 until 4) {
            link(routers[r], "GigabitEthernet0/1", routers[(r + 1) % 4], "GigabitEthernet0/2")
        }

        // 12 switches (3 per router) + 8 wireless APs + 226 end hosts = 250 devices total
        val switches = mutableListOf<PtDevice>()
        val pcs = mutableListOf<PtDevice>()
        for (r in 0 until 4) {
            val aggSw = addDev(
                name = "SW_AGG_$r",
                rawType = "Switch",
                category = PtDeviceCategory.SWITCH,
                interfaces = listOf(
                    PtInterface("GigabitEthernet0/1", adminUp = true, switchportMode = PtSwitchportMode.ACCESS, accessVlan = 1),
                    PtInterface("GigabitEthernet0/2", adminUp = true, switchportMode = PtSwitchportMode.ACCESS, accessVlan = 1),
                    PtInterface("GigabitEthernet0/3", adminUp = true, switchportMode = PtSwitchportMode.ACCESS, accessVlan = 1)
                )
            )
            link(routers[r], "GigabitEthernet0/0", aggSw, "GigabitEthernet0/1")
            switches.add(aggSw)

            for (s in 0 until 2) {
                val accSw = addDev(
                    name = "SW_${r}_$s",
                    rawType = "Switch",
                    category = PtDeviceCategory.SWITCH,
                    interfaces = (1..24).map { p ->
                        PtInterface("FastEthernet0/$p", adminUp = true, switchportMode = PtSwitchportMode.ACCESS, accessVlan = 1)
                    } + PtInterface("GigabitEthernet0/1", adminUp = true, switchportMode = PtSwitchportMode.ACCESS, accessVlan = 1)
                )
                link(aggSw, "GigabitEthernet0/${s + 2}", accSw, "GigabitEthernet0/1")
                switches.add(accSw)

                val ap = addDev(
                    name = "AP_${r}_$s",
                    rawType = "AccessPoint-PT",
                    category = PtDeviceCategory.ACCESS_POINT,
                    interfaces = listOf(
                        PtInterface("Port 0", adminUp = true),
                        PtInterface("Port 1", adminUp = true)
                    )
                )
                link(accSw, "FastEthernet0/24", ap, "Port 0")

                // Attach 18 wired PCs to the switch and 10 laptops to the AP (total per router = 2*(18+10)=56)
                for (h in 1..18) {
                    val pc = addDev(
                        name = "PC_${r}_${s}_$h",
                        rawType = "Pc",
                        category = PtDeviceCategory.PC,
                        interfaces = listOf(
                            PtInterface(
                                name = "FastEthernet0",
                                ipAddress = "10.${r + 1}.${s * 2 + 1}.$h",
                                subnetMask = "255.255.0.0",
                                adminUp = true,
                                gateway = "10.${r + 1}.0.1"
                            )
                        ),
                        gateway = "10.${r + 1}.0.1"
                    )
                    link(accSw, "FastEthernet0/$h", pc, "FastEthernet0")
                    pcs.add(pc)
                }
                for (w in 1..10) {
                    val lap = addDev(
                        name = "Laptop_${r}_${s}_$w",
                        rawType = "Laptop-PT",
                        category = PtDeviceCategory.LAPTOP,
                        interfaces = listOf(
                            PtInterface(
                                name = "Wireless0",
                                ipAddress = "10.${r + 1}.${s * 2 + 2}.$w",
                                subnetMask = "255.255.0.0",
                                adminUp = true,
                                gateway = "10.${r + 1}.0.1"
                            )
                        ),
                        gateway = "10.${r + 1}.0.1"
                    )
                    link(ap, "Port 1", lap, "Wireless0")
                    pcs.add(lap)
                }
            }
        }
        // Add 2 extra hosts wired to R0/R1 aggregation switches to reach exactly 250 devices
        for (extra in 0 until 2) {
            val srv = addDev(
                name = "SRV_$extra",
                rawType = "Server-PT",
                category = PtDeviceCategory.SERVER,
                interfaces = listOf(
                    PtInterface(
                        name = "FastEthernet0",
                        ipAddress = "10.${extra + 1}.250.10",
                        subnetMask = "255.255.0.0",
                        adminUp = true,
                        gateway = "10.${extra + 1}.0.1"
                    )
                ),
                gateway = "10.${extra + 1}.0.1"
            )
            link(switches[extra * 3], "GigabitEthernet0/4", srv, "FastEthernet0")
            pcs.add(srv)
        }

        // Verify exact large-scale counts (4 routers + 12 switches + 8 APs + 226 hosts = 250 devices)
        assertEquals(250, devices.size)
        assertTrue("Expected >= 250 links, got ${links.size}", links.size >= 250)

        return PtDocument(
            fileName = "synthetic-large-250.pkt",
            ptVersion = "9.0.0",
            isActivity = false,
            sanitizedXml = "<PACKETTRACER5/>",
            pipelineUsed = "test",
            rawByteCount = 0,
            rawXmlCharCount = 0,
            strippedSections = emptyList(),
            devices = devices,
            links = links,
            notes = emptyList(),
            shapes = emptyList(),
            instructionPages = emptyList()
        )
    }

    @Test
    fun large250DeviceTopology_batchPingDiagnoseAndCacheWorkFast() {
        PingEngine.clearCaches()
        ConnectivityEstimator.clearCache()

        val doc = buildLargeEnterpriseDoc()
        val net = PingEngine.toNet(doc)

        // 1. Diagnose cold + warm cache hit
        val tDiagColdStart = System.nanoTime()
        val (issuesCold, bypassedCold) = PingEngine.diagnoseWithCount(net, bestEffort = false)
        val diagColdMs = (System.nanoTime() - tDiagColdStart) / 1_000_000.0

        assertNotNull(PingEngine.getCachedDiagnose(net, bestEffort = false))
        val tDiagWarmStart = System.nanoTime()
        val (issuesWarm, bypassedWarm) = PingEngine.diagnoseWithCount(net, bestEffort = false)
        val diagWarmMs = (System.nanoTime() - tDiagWarmStart) / 1_000_000.0

        assertEquals(issuesCold.size, issuesWarm.size)
        assertEquals(bypassedCold, bypassedWarm)
        assertTrue("Expected warm diagnose cache hit < 50ms, was ${diagWarmMs}ms", diagWarmMs < 50.0)

        // 2. Cooperative cancellation skips caching
        val (cancelledIssues, _) = PingEngine.diagnoseWithCount(net, bestEffort = true, shouldCancel = { true })
        assertTrue(cancelledIssues.isEmpty())
        assertNull(PingEngine.getCachedDiagnose(net, bestEffort = true))

        // 3. Batch Multi Ping: 3 senders x 5 receivers = 15 pairs (including wireless AP star & cross-router OSPF)
        val senders = listOf("PC_0_0_1", "Laptop_0_0_1", "SRV_0").map { name ->
            doc.devices.indexOfFirst { it.name == name }
        }
        val receivers = listOf("PC_1_0_1", "Laptop_1_1_5", "PC_2_0_2", "Laptop_3_1_3", "SRV_1").map { name ->
            doc.devices.indexOfFirst { it.name == name }
        }
        val pairs = senders.flatMap { s -> receivers.map { r -> s to r } }
        assertEquals(15, pairs.size)

        val tBatchColdStart = System.nanoTime()
        val batchCold = ConnectivityEstimator.estimateBatch(doc, pairs, bestEffort = false)
        val batchColdMs = (System.nanoTime() - tBatchColdStart) / 1_000_000.0
        assertEquals(15, batchCold.size)
        val okCount = batchCold.count { it.verdict == ConnectivityVerdict.LIKELY_REACHABLE }
        assertEquals("Expected all 15 cross-site OSPF/wireless pings to succeed, failures=${batchCold.filter { it.verdict != ConnectivityVerdict.LIKELY_REACHABLE }.map { it.code + ":" + it.headline }}", 15, okCount)

        val tBatchWarmStart = System.nanoTime()
        val batchWarm = ConnectivityEstimator.estimateBatch(doc, pairs, bestEffort = false)
        val batchWarmMs = (System.nanoTime() - tBatchWarmStart) / 1_000_000.0
        assertEquals(15, batchWarm.count { it.verdict == ConnectivityVerdict.LIKELY_REACHABLE })

        // 4. Thread safety: 4 threads concurrently querying shared cached PingSession
        val session = PingEngine.prepareSession(net, bestEffort = false)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = (0 until 4).map { t ->
                pool.submit(Callable {
                    var ok = 0
                    for (i in 0 until 8) {
                        val src = doc.devices[senders[(t + i) % senders.size]].name
                        val dst = doc.devices[receivers[(t + i) % receivers.size]].name
                        if (session.ping(src, dst).ok == true) ok++
                    }
                    ok
                })
            }
            val totalConcurrentOk = futures.sumOf { it.get(15, TimeUnit.SECONDS) }
            assertEquals(32, totalConcurrentOk)
        } finally {
            pool.shutdownNow()
        }

        // 5. Clear caches works cleanly
        PingEngine.clearCaches()
        ConnectivityEstimator.clearCache()
        assertNull(PingEngine.getCachedDiagnose(net, bestEffort = false))

        println(
            "LARGE_TOPOLOGY_PERF devices=${doc.devices.size} links=${doc.links.size} " +
                "diagColdMs=%.2f diagWarmMs=%.2f batch15ColdMs=%.2f batch15WarmMs=%.2f"
                    .format(diagColdMs, diagWarmMs, batchColdMs, batchWarmMs)
        )
    }
}
