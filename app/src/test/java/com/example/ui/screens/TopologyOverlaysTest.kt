package com.example.ui.screens

import com.example.packettracer.PtCableType
import com.example.packettracer.PtDevice
import com.example.packettracer.PtDeviceCategory
import com.example.packettracer.PtDocument
import com.example.packettracer.PtLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TopologyOverlaysTest {

    private fun dev(
        index: Int,
        name: String,
        category: PtDeviceCategory,
        x: Float,
        y: Float,
        rawType: String = category.displayLabel
    ) = PtDevice(
        index = index,
        name = name,
        rawType = rawType,
        model = null,
        category = category,
        isPoweredOn = true,
        x = x,
        y = y,
        interfaces = emptyList(),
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

    private fun docOf(devices: List<PtDevice>, links: List<PtLink>) = PtDocument(
        fileName = "campus.pkt",
        ptVersion = "9.0.0.0810",
        isActivity = false,
        sanitizedXml = "",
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

    @Test
    fun `computeDisplayLinks collapses passive cabling chain and propagates fiber and down status`() {
        val doc = docOf(
            devices = listOf(
                dev(0, "SW1", PtDeviceCategory.SWITCH, 0f, 0f),
                dev(1, "Patch Panel 1", PtDeviceCategory.PATCH_PANEL, 100f, 0f),
                dev(2, "Wall Mount 1", PtDeviceCategory.WALL_MOUNT, 200f, 0f),
                dev(3, "PC1", PtDeviceCategory.PC, 300f, 0f),
                dev(4, "PDU1", PtDeviceCategory.POWER_PDU, 900f, 900f)
            ),
            links = listOf(
                PtLink(0, 0, "Fa0/1", 1, "Jack0", PtCableType.STRAIGHT_THROUGH, functional = true),
                PtLink(1, 1, "Punch0", 2, "Jack0", PtCableType.FIBER, functional = false),
                PtLink(2, 2, "Jack1", 3, "Fa0", PtCableType.STRAIGHT_THROUGH, functional = true),
                PtLink(3, 0, "Power", 4, "Power", PtCableType.OTHER, functional = true)
            )
        )

        val display = computeDisplayLinks(doc, hiddenDeviceIndices = setOf(1, 2, 4))
        assertEquals(1, display.size)
        val collapsed = display.single()
        assertTrue(collapsed.isPassThrough)
        assertEquals(setOf(0, 3), setOf(collapsed.fromDeviceIndex, collapsed.toDeviceIndex))
        assertEquals(PtCableType.FIBER, collapsed.cableType)
        assertFalse(collapsed.functional)
        assertEquals(listOf(0, 1, 2), collapsed.sourceLinkIndices)
    }

    @Test
    fun `computeDeclutteredPositions separates overlapping devices while keeping layout bounded`() {
        val devices = listOf(
            dev(0, "PC1", PtDeviceCategory.PC, 100f, 100f),
            dev(1, "PC2", PtDeviceCategory.PC, 100f, 100f),
            dev(2, "Wall Mount 1", PtDeviceCategory.WALL_MOUNT, 105f, 102f),
            dev(3, "Router0", PtDeviceCategory.ROUTER, 600f, 100f)
        )

        assertTrue(countOverlappingPairs(devices) >= 3)
        val spread = computeDeclutteredPositions(devices)
        assertEquals(4, spread.size)

        val p0 = spread.getValue(0)
        val p1 = spread.getValue(1)
        val dist = kotlin.math.hypot((p0.x - p1.x).toDouble(), (p0.y - p1.y).toDouble())
        assertTrue("Expected overlapping PCs to be separated, got distance=$dist", dist > 30.0)

        // Isolated router stays anchored at its original coordinates
        val r = spread.getValue(3)
        assertEquals(600f, r.x, 0.01f)
        assertEquals(100f, r.y, 0.01f)
    }

    @Test
    fun `deviceLabelPriority favors core infrastructure over hosts and passive cabling`() {
        val routerP = deviceLabelPriority(dev(0, "R1", PtDeviceCategory.ROUTER, 0f, 0f))
        val switchP = deviceLabelPriority(dev(1, "SW1", PtDeviceCategory.SWITCH, 0f, 0f))
        val pcP = deviceLabelPriority(dev(2, "PC1", PtDeviceCategory.PC, 0f, 0f))
        val wallP = deviceLabelPriority(dev(3, "WM1", PtDeviceCategory.WALL_MOUNT, 0f, 0f))

        assertTrue(routerP < switchP)
        assertTrue(switchP < pcP)
        assertTrue(pcP < wallP)
    }

    @Test
    fun `spatial rect index matches heavy and light overlap penalties without double counting`() {
        val grid = SpatialRectIndex(cellSize = 64f)
        // Large rect spanning multiple cells
        grid.add(androidx.compose.ui.geometry.Rect(50f, 50f, 150f, 100f), heavy = true)
        grid.add(androidx.compose.ui.geometry.Rect(180f, 50f, 220f, 80f), heavy = false)

        val hitHeavy = androidx.compose.ui.geometry.Rect(60f, 60f, 70f, 70f) // area 100 * 6 = 600
        assertTrue(grid.hasOverlap(hitHeavy))
        assertEquals(600f, grid.overlapPenalty(hitHeavy), 0.01f)

        val hitLight = androidx.compose.ui.geometry.Rect(190f, 60f, 200f, 70f) // area 100 * 1 = 100
        assertTrue(grid.hasOverlap(hitLight))
        assertEquals(100f, grid.overlapPenalty(hitLight), 0.01f)

        val miss = androidx.compose.ui.geometry.Rect(300f, 300f, 320f, 320f)
        assertFalse(grid.hasOverlap(miss))
        assertEquals(0f, grid.overlapPenalty(miss), 0.01f)
    }

    @Test
    fun `spatial declutter handles 250 dense devices quickly and accurately`() {
        val dense = List(250) { idx ->
            val col = idx % 16
            val row = idx / 16
            dev(idx, "PC$idx", PtDeviceCategory.PC, col * 40f, row * 40f)
        }
        val overlapCount = countOverlappingPairs(dense, minSpacing = 84f)
        assertTrue("Expected significant overlaps, got $overlapCount", overlapCount > 200)

        val t0 = System.nanoTime()
        val result = computeDeclutteredPositions(dense, minSpacing = 108f, iterations = 16)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000
        assertEquals(250, result.size)
        assertTrue("Expected spatial declutter under 500ms, took ${elapsedMs}ms", elapsedMs < 500)
    }
}
