package com.example.packettracer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NewDevicesAndPortsTest {

    private fun parseDevicesXml(devicesXml: String): PtDocument {
        val xml = """
            <PACKETTRACER5>
              <VERSION>9.0.0.0810</VERSION>
              <NETWORK>
                <DEVICES>
                  $devicesXml
                </DEVICES>
                <LINKS/>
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
        return PacketTracerParser.parse("new_devices.pkt", decoded)
    }

    private fun deviceXml(
        name: String,
        rawType: String,
        model: String,
        portsXml: String = ""
    ): String = """
        <DEVICE>
          <ENGINE>
            <NAME>$name</NAME>
            <TYPE model="$model" customModel="">$rawType</TYPE>
            <POWER>true</POWER>
            <MODULE>
              <SLOT>
                $portsXml
              </SLOT>
            </MODULE>
          </ENGINE>
          <WORKSPACE>
            <LOGICAL><X>100</X><Y>100</Y></LOGICAL>
          </WORKSPACE>
        </DEVICE>
    """.trimIndent()

    @Test
    fun `classifies PT 8_2 and 9_0 devices accurately`() {
        val doc = parseDevicesXml(
            listOf(
                deviceXml("ASA4 (Server 1)", "ASA", "5506-X"),
                deviceXml("FTD1", "Firewall", "FTD-2110"),
                deviceXml("Patch Panel (Lab A)", "Copper Patch Panel", "Copper Patch Panel"),
                deviceXml("Wall Mount 1", "Wall Mount", "Copper Wall Mount"),
                deviceXml("Power Distribution Device0", "Power Distribution Device", "Power Distribution Device"),
                deviceXml("NC1", "Network Controller", "NetworkController"),
                deviceXml("HG1", "Home Gateway", "DLC100"),
                deviceXml("CT1", "Cell Tower", "Cell-Tower"),
                deviceXml("COS1", "Central Office Server", "Central-Office-Server"),
                deviceXml("MC1", "Media Converter", "Media-Converter"),
                deviceXml("SmartTV1", "TV", "TV-PT"),
                deviceXml("Cam1", "Webcam", "Webcam"),
                deviceXml("MCU1", "IoT", "MCU-PT"),
                deviceXml("Sensor1", "Temperature Sensor", "TempSensor")
            ).joinToString("\n")
        )

        val byName = doc.devices.associateBy { it.name }
        assertEquals(PtDeviceCategory.FIREWALL, byName.getValue("ASA4 (Server 1)").category)
        assertEquals(PtDeviceCategory.FIREWALL, byName.getValue("FTD1").category)
        assertEquals(PtDeviceCategory.PATCH_PANEL, byName.getValue("Patch Panel (Lab A)").category)
        assertEquals(PtDeviceCategory.WALL_MOUNT, byName.getValue("Wall Mount 1").category)
        assertEquals(PtDeviceCategory.POWER_PDU, byName.getValue("Power Distribution Device0").category)
        assertEquals(PtDeviceCategory.CONTROLLER, byName.getValue("NC1").category)
        assertEquals(PtDeviceCategory.CONTROLLER, byName.getValue("HG1").category)
        assertEquals(PtDeviceCategory.CELL_TOWER, byName.getValue("CT1").category)
        assertEquals(PtDeviceCategory.CELL_TOWER, byName.getValue("COS1").category)
        assertEquals(PtDeviceCategory.MEDIA_CONVERTER, byName.getValue("MC1").category)
        assertEquals(PtDeviceCategory.TV, byName.getValue("SmartTV1").category)
        assertEquals(PtDeviceCategory.CAMERA, byName.getValue("Cam1").category)
        assertEquals(PtDeviceCategory.IOT, byName.getValue("MCU1").category)
        assertEquals(PtDeviceCategory.IOT, byName.getValue("Sensor1").category)

        assertTrue(byName.getValue("Power Distribution Device0").isPowerRack())
        assertFalse(byName.getValue("ASA4 (Server 1)").isPowerRack())
        assertTrue(byName.getValue("Patch Panel (Lab A)").isPassiveCabling())
        assertTrue(byName.getValue("Wall Mount 1").isPassiveCabling())
        assertFalse(byName.getValue("NC1").isPassiveCabling())
    }

    @Test
    fun `parses and abbreviates new port types`() {
        val doc = parseDevicesXml(
            deviceXml(
                name = "ASA4",
                rawType = "ASA",
                model = "5506-X",
                portsXml = """
                    <PORT><TYPE>eCopperGigabitManagement</TYPE></PORT>
                    <PORT><TYPE>eFiberTenGigabitEthernet</TYPE></PORT>
                    <PORT><TYPE>eCopperGigabitEthernet</TYPE></PORT>
                    <PORT><TYPE>eBluetooth</TYPE></PORT>
                    <PORT><TYPE>eCellularLTE</TYPE></PORT>
                    <PORT><TYPE>eCoaxial</TYPE></PORT>
                    <PORT><TYPE>eUsb</TYPE></PORT>
                """.trimIndent()
            )
        )

        val names = doc.devices.single().interfaces.map { it.name }
        assertTrue("Expected Management0 in $names", names.contains("Management0"))
        assertTrue("Expected TenGigabitEthernet0 in $names", names.contains("TenGigabitEthernet0"))
        assertTrue("Expected GigabitEthernet0 in $names", names.contains("GigabitEthernet0"))
        assertTrue("Expected Bluetooth0 in $names", names.contains("Bluetooth0"))
        assertTrue("Expected Cellular0 in $names", names.contains("Cellular0"))
        assertTrue("Expected Coaxial0 in $names", names.contains("Coaxial0"))
        assertTrue("Expected USB0 in $names", names.contains("USB0"))

        assertEquals("Mgmt0", doc.abbreviatedPort("Management0"))
        assertEquals("Te0/1", doc.abbreviatedPort("TenGigabitEthernet0/1"))
        assertEquals("BT0", doc.abbreviatedPort("Bluetooth0"))
        assertEquals("Cell0", doc.abbreviatedPort("Cellular0"))
        assertEquals("Coax0", doc.abbreviatedPort("Coaxial0"))
    }

    @Test
    fun `avoids false positives and handles camelCase device types`() {
        val doc = parseDevicesXml(
            listOf(
                deviceXml("HomeVoIP0", "IpPhone", "Home-VoIP-PT"),
                deviceXml("Appliance0", "Appliance", "Appliance-PT"),
                deviceXml("COServer0", "CentralOfficeServer", "CentralOfficeServer"),
                deviceXml("PP0", "PatchPanel", "CopperPatchPanel"),
                deviceXml("WM0", "WallMount", "CopperWallMount"),
                deviceXml("PDU0", "PowerDistribution", "PowerDistributionDevice")
            ).joinToString("\n")
        )
        val byName = doc.devices.associateBy { it.name }
        assertEquals(PtDeviceCategory.IP_PHONE, byName.getValue("HomeVoIP0").category)
        assertFalse(byName.getValue("Appliance0").category == PtDeviceCategory.ACCESS_POINT)
        assertEquals(PtDeviceCategory.CELL_TOWER, byName.getValue("COServer0").category)
        assertEquals(PtDeviceCategory.PATCH_PANEL, byName.getValue("PP0").category)
        assertTrue(byName.getValue("PP0").isPassiveCabling())
        assertEquals(PtDeviceCategory.WALL_MOUNT, byName.getValue("WM0").category)
        assertTrue(byName.getValue("WM0").isPassiveCabling())
        assertEquals(PtDeviceCategory.POWER_PDU, byName.getValue("PDU0").category)
        assertTrue(byName.getValue("PDU0").isPowerRack())
    }
}
