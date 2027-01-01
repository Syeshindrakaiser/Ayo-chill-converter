package com.example.packettracer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Parses and exercises the 5 complete real <DEVICE> blocks extracted from the user-uploaded
 * (truncated at 200 KB) large-scale-network-topology.pkt XML snippet:
 * Router0, Power Distribution Device0, Switch0 (switchTOrouter_HQ), Switch1 (Core_HQ_Swith), Switch2 (LEA).
 */
class LargeScaleRealSampleTest {

    private fun locateSample(): File {
        val relPath = "public/assets/aistudio/Paste_January_01__2027_-_6_02PM_9bc46d30"
        return listOf(File(relPath), File("../$relPath"), File("../../$relPath"))
            .firstOrNull { it.exists() }
            ?: error("Could not locate $relPath from cwd=${File(".").absolutePath}")
    }

    @Test
    fun realLargeScalePrefix_parsesDiagnosesAndPingsCleanly() {
        val raw = locateSample().readText(Charsets.UTF_8)
        val deviceBlocks = Regex("<DEVICE>.*?</DEVICE>", setOf(RegexOption.DOT_MATCHES_ALL))
            .findAll(raw)
            .map { it.value }
            .toList()
        assertEquals("Expected 5 complete DEVICE blocks in 200KB prefix", 5, deviceBlocks.size)

        // Real PT XML links use save-ref-id values from each device block
        val wrappedXml = buildString {
            appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
            appendLine("<PACKETTRACER5><VERSION>9.0.0.0810</VERSION><NETWORK><DEVICES>")
            deviceBlocks.forEach { appendLine(it) }
            appendLine("</DEVICES><LINKS>")
            fun cable(fromRef: String, fromPort: String, toRef: String, toPort: String) {
                appendLine(
                    """<LINK><TYPE>eCopper</TYPE><CABLE><FUNCTIONAL>true</FUNCTIONAL>""" +
                        """<FROM>$fromRef</FROM><PORT>$fromPort</PORT>""" +
                        """<TO>$toRef</TO><PORT>$toPort</PORT><TYPE>eStraightThrough</TYPE></CABLE></LINK>"""
                )
            }
            // Router0 Gi0/0 <-> Switch0 Fa0/1
            cable("save-ref-id:14568851565207019153", "GigabitEthernet0/0", "save-ref-id:2823517735325567760", "FastEthernet0/1")
            // Switch0 <-> Switch1 Port-channel3 (4 parallel LACP trunks)
            cable("save-ref-id:2823517735325567760", "FastEthernet0/2", "save-ref-id:4853059145923911735", "FastEthernet0/1")
            cable("save-ref-id:2823517735325567760", "FastEthernet0/5", "save-ref-id:4853059145923911735", "FastEthernet0/7")
            cable("save-ref-id:2823517735325567760", "FastEthernet0/6", "save-ref-id:4853059145923911735", "FastEthernet0/8")
            cable("save-ref-id:2823517735325567760", "FastEthernet0/7", "save-ref-id:4853059145923911735", "FastEthernet0/9")
            // Switch0 Fa0/3 <-> Switch2 Fa0/1
            cable("save-ref-id:2823517735325567760", "FastEthernet0/3", "save-ref-id:9080304280750836110", "FastEthernet0/1")
            appendLine("</LINKS></NETWORK></PACKETTRACER5>")
        }

        val decode = PacketTracerDecodeResult.Success(
            sanitizedXml = wrappedXml,
            rawByteCount = wrappedXml.toByteArray().size,
            rawXmlCharCount = wrappedXml.length,
            pipelineUsed = "xml-prefix-test",
            isActivity = false,
            strippedSections = emptyList()
        )
        val doc = PacketTracerParser.parse("large-scale-prefix.pkt", decode)
        assertEquals(5, doc.devices.size)
        assertEquals(6, doc.links.size)

        println("REAL_SAMPLE_DEVICES:")
        doc.devices.forEach { d ->
            val ips = d.interfaces.filter { !it.ipAddress.isNullOrBlank() }.map { "${it.name}=${it.ipAddress}/${it.subnetMask}" }
            println("  [${d.index}] ${d.name} (${d.category}) x=${d.x} y=${d.y} isRack=${d.isPowerRack()} ifaces=${d.interfaces.size} ips=$ips")
        }

        PingEngine.clearCaches()
        ConnectivityEstimator.clearCache()
        val net = PingEngine.toNet(doc)
        val (issues, bypassed) = PingEngine.diagnoseWithCount(net, bestEffort = false)
        println("REAL_SAMPLE_DIAGNOSE count=${issues.size} bypassed=$bypassed")
        issues.forEach { println("  [${it.source}] ${it.code} @ ${it.device}: ${it.what} | ${it.line}") }

        // Test pings across Router0 -> Switch0/1/2 VLAN 2 management SVIs + Switch0 -> Switch1 + Switch1 -> Switch2
        val r0 = doc.devices.indexOfFirst { it.name == "Router0" }
        val sw0 = doc.devices.indexOfFirst { it.name == "Switch0" }
        val sw1 = doc.devices.indexOfFirst { it.name == "Switch1" }
        val sw2 = doc.devices.indexOfFirst { it.name == "Switch2" }
        val pairs = listOf(
            r0 to sw0,
            r0 to sw1,
            r0 to sw2,
            sw0 to sw1,
            sw1 to sw2
        )
        val results = ConnectivityEstimator.estimateBatch(doc, pairs, bestEffort = false)
        println("REAL_SAMPLE_PINGS:")
        results.forEachIndexed { idx, res ->
            val (s, d) = pairs[idx]
            println("  ${doc.devices[s].name} -> ${doc.devices[d].name}: verdict=${res.verdict} code=${res.code} path=${res.pathDeviceIndices.map { doc.devices[it].name }} msg=${res.whatHappened}")
        }

        assertTrue("Expected Switch0 Vlan2 192.168.2.3 to be parsed", doc.devices[sw0].interfaces.any { it.name.equals("Vlan2", true) && it.ipAddress == "192.168.2.3" })
        assertTrue("Expected Switch1 Vlan2 192.168.2.4 to be parsed", doc.devices[sw1].interfaces.any { it.name.equals("Vlan2", true) && it.ipAddress == "192.168.2.4" })
        assertTrue("Expected Switch2 Vlan2 192.168.2.5 to be parsed", doc.devices[sw2].interfaces.any { it.name.equals("Vlan2", true) && it.ipAddress == "192.168.2.5" })
        assertEquals("Expected all 5 real-device management pings to complete without APP_CRASH", 0, results.count { it.code == "APP_CRASH" })
    }
}
