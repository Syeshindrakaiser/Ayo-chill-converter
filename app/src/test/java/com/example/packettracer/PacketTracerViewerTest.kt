package com.example.packettracer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PacketTracerViewerTest {

    @Test
    fun `invalid or empty bytes return copyable Failure diagnostics`() {
        val empty = PacketTracerCrypto.decodeBytes(ByteArray(0), "broken.pka")
        assertTrue(empty is PacketTracerDecodeResult.Failure)
        val report = (empty as PacketTracerDecodeResult.Failure).copyableReport()
        assertTrue(report.contains("broken.pka"))
        assertTrue(report.contains("Input Validation"))

        val garbage = PacketTracerCrypto.decodeBytes("not a real pka".toByteArray(), "corrupt.pkt")
        assertTrue(garbage is PacketTracerDecodeResult.Failure)
        val garbageReport = (garbage as PacketTracerDecodeResult.Failure).copyableReport()
        assertTrue(garbageReport.contains("Twofish-EAX"))
    }

    @Test
    fun `real activity11_2_4_5 pka decodes, strips secrets, parses devices, and estimates PCA to RTA reachable`() {
        val file = File("/tmp/ayo_extract/activity11.2.4.5.pka")
        if (!file.exists()) return

        val decoded = PacketTracerCrypto.decodeBytes(file.readBytes(), file.name)
        assertTrue(decoded is PacketTracerDecodeResult.Success)
        val success = decoded as PacketTracerDecodeResult.Success
        assertTrue(success.isActivity)

        // Step 6: answer network, scoring, locking, password hash must be completely stripped
        assertFalse(success.sanitizedXml.contains("COMPARISONS"))
        assertFalse(success.sanitizedXml.contains("LOCKINGTREE"))
        assertFalse(success.sanitizedXml.contains("INITIALSETUP"))
        assertFalse(success.sanitizedXml.contains("468D92E6B15141624011AD1B03B46B63"))
        assertFalse(success.sanitizedXml.contains("[[R1Name]]"))
        assertFalse(success.sanitizedXml.contains("[[PC1Name]]"))

        val doc = PacketTracerParser.parse(file.name, success)
        assertEquals(3, doc.devices.size)
        assertTrue(doc.instructionPages.isNotEmpty())

        val pca = doc.devices.first { it.name == "PCA" }
        val rta = doc.devices.first { it.name == "RTA" }
        val sw0 = doc.devices.first { it.name == "Switch0" }
        assertEquals("10.10.10.1", pca.gateway)
        assertNull(pca.dnsServer) // Not saved -> must not be guessed
        assertNull(sw0.startupConfig) // Empty NVRAM in file -> null

        // Step 4 TXT export must group by device and exclude secrets
        val txt = PacketTracerExport.buildConfigsText(doc)
        assertTrue(txt.contains("DEVICE: PCA"))
        assertTrue(txt.contains("DEVICE: RTA"))
        assertTrue(txt.contains("DEVICE: Switch0"))
        assertTrue(txt.contains("DNS Server : Not saved"))
        assertFalse(txt.contains("468D92E6B15141624011AD1B03B46B63"))

        // Step 7: PCA (10.10.10.2) -> RTA (10.10.10.1) via Switch0 (ignoring Console rollover cable)
        val check = ConnectivityEstimator.estimate(doc, pca.index, rta.index)
        assertEquals(ConnectivityVerdict.LIKELY_REACHABLE, check.verdict)
        assertTrue(check.pathDeviceIndices.contains(sw0.index))
    }

    @Test
    fun `real activity8_2_1_4 pka reports cannot determine across EIGRP routers`() {
        val file = File("/tmp/ayo_extract/activity8.2.1.4.pka")
        if (!file.exists()) return

        val decoded = PacketTracerCrypto.decodeBytes(file.readBytes(), file.name) as PacketTracerDecodeResult.Success
        assertFalse(decoded.sanitizedXml.contains("COMPARISONS"))
        assertFalse(decoded.sanitizedXml.contains("468D92E6B15141624011AD1B03B46B63"))

        val doc = PacketTracerParser.parse(file.name, decoded)
        assertEquals(10, doc.devices.size)

        val user1 = doc.devices.first { it.name == "User-1" }
        val user4 = doc.devices.first { it.name == "User-4" }
        val r1 = doc.devices.first { it.name == "Remote-Site1" }

        // Same subnet: User-1 -> Remote-Site1 is reachable
        val localCheck = ConnectivityEstimator.estimate(doc, user1.index, r1.index)
        assertEquals(ConnectivityVerdict.LIKELY_REACHABLE, localCheck.verdict)

        // Cross-site across EIGRP dynamic routing -> Cannot determine
        val remoteCheck = ConnectivityEstimator.estimate(doc, user1.index, user4.index)
        assertEquals(ConnectivityVerdict.CANNOT_DETERMINE, remoteCheck.verdict)
        assertTrue(remoteCheck.summary.contains("EIGRP", ignoreCase = true))
    }

    @Test
    fun `connectivity estimator detects shutdown interface, VLAN mismatch, trunk filtering, inter-VLAN routing, static route, ACL, NAT, and STP loop`() {
        // 1. Shutdown interface -> Likely unreachable
        val shutDoc = syntheticDoc(
            devices = listOf(
                pc(0, "PC1", "192.168.1.10", "255.255.255.0", "192.168.1.1"),
                pc(1, "PC2", "192.168.1.20", "255.255.255.0", "192.168.1.1", adminUp = false)
            ),
            links = listOf(link(0, 0, "FastEthernet0", 1, "FastEthernet0"))
        )
        assertEquals(ConnectivityVerdict.LIKELY_UNREACHABLE, ConnectivityEstimator.estimate(shutDoc, 0, 1).verdict)

        // 2. Access VLAN mismatch on switch -> Likely unreachable
        val vlanMismatchDoc = syntheticDoc(
            devices = listOf(
                pc(0, "PC1", "192.168.10.2", "255.255.255.0", "192.168.10.1"),
                sw(1, "SW1", listOf(
                    PtInterface("FastEthernet0/1", adminUp = true, switchportMode = PtSwitchportMode.ACCESS, accessVlan = 10),
                    PtInterface("FastEthernet0/2", adminUp = true, switchportMode = PtSwitchportMode.ACCESS, accessVlan = 20)
                )),
                pc(2, "PC2", "192.168.10.3", "255.255.255.0", "192.168.10.1")
            ),
            links = listOf(
                link(0, 0, "FastEthernet0", 1, "FastEthernet0/1"),
                link(1, 1, "FastEthernet0/2", 2, "FastEthernet0")
            )
        )
        val vlanFail = ConnectivityEstimator.estimate(vlanMismatchDoc, 0, 2)
        assertEquals(ConnectivityVerdict.LIKELY_UNREACHABLE, vlanFail.verdict)

        // 3. Router-on-a-Stick inter-VLAN routing -> Likely reachable
        val roasDoc = syntheticDoc(
            devices = listOf(
                pc(0, "PC10", "192.168.10.2", "255.255.255.0", "192.168.10.1"),
                sw(1, "SW1", listOf(
                    PtInterface("FastEthernet0/1", adminUp = true, switchportMode = PtSwitchportMode.ACCESS, accessVlan = 10),
                    PtInterface("FastEthernet0/2", adminUp = true, switchportMode = PtSwitchportMode.ACCESS, accessVlan = 20),
                    PtInterface("GigabitEthernet0/1", adminUp = true, switchportMode = PtSwitchportMode.TRUNK, nativeVlan = 1, allowedVlans = setOf(10, 20))
                )),
                router(2, "R1", interfaces = listOf(
                    PtInterface("GigabitEthernet0/0", adminUp = true),
                    PtInterface("GigabitEthernet0/0.10", "192.168.10.1", "255.255.255.0", adminUp = true, encapsulationDot1Q = 10, isSubinterface = true, parentInterfaceName = "GigabitEthernet0/0"),
                    PtInterface("GigabitEthernet0/0.20", "192.168.20.1", "255.255.255.0", adminUp = true, encapsulationDot1Q = 20, isSubinterface = true, parentInterfaceName = "GigabitEthernet0/0")
                )),
                pc(3, "PC20", "192.168.20.2", "255.255.255.0", "192.168.20.1")
            ),
            links = listOf(
                link(0, 0, "FastEthernet0", 1, "FastEthernet0/1"),
                link(1, 1, "GigabitEthernet0/1", 2, "GigabitEthernet0/0"),
                link(2, 1, "FastEthernet0/2", 3, "FastEthernet0")
            )
        )
        assertEquals(ConnectivityVerdict.LIKELY_REACHABLE, ConnectivityEstimator.estimate(roasDoc, 0, 3).verdict)

        // 4. Static route multi-hop -> Likely reachable
        val staticDoc = syntheticDoc(
            devices = listOf(
                pc(0, "PC1", "10.0.1.10", "255.255.255.0", "10.0.1.1"),
                router(
                    1, "R1",
                    interfaces = listOf(
                        PtInterface("Gi0/0", "10.0.1.1", "255.255.255.0", adminUp = true),
                        PtInterface("Se0/0/0", "10.0.12.1", "255.255.255.252", adminUp = true)
                    ),
                    staticRoutes = listOf(PtStaticRoute("10.0.2.0", "255.255.255.0", "10.0.12.2", null))
                ),
                router(
                    2, "R2",
                    interfaces = listOf(
                        PtInterface("Se0/0/0", "10.0.12.2", "255.255.255.252", adminUp = true),
                        PtInterface("Gi0/0", "10.0.2.1", "255.255.255.0", adminUp = true)
                    ),
                    staticRoutes = listOf(PtStaticRoute("10.0.1.0", "255.255.255.0", "10.0.12.1", null))
                ),
                pc(3, "PC2", "10.0.2.10", "255.255.255.0", "10.0.2.1")
            ),
            links = listOf(
                link(0, 0, "FastEthernet0", 1, "Gi0/0"),
                link(1, 1, "Se0/0/0", 2, "Se0/0/0", PtCableType.SERIAL),
                link(2, 2, "Gi0/0", 3, "FastEthernet0")
            )
        )
        assertEquals(ConnectivityVerdict.LIKELY_REACHABLE, ConnectivityEstimator.estimate(staticDoc, 0, 3).verdict)

        // 5. Applied ACL blocking ICMP -> Likely unreachable (ACL_IN)
        val aclDoc = staticDoc.copy(
            devices = staticDoc.devices.map { d ->
                if (d.name == "R1") {
                    d.copy(
                        runningConfig = listOf(
                            "interface Gi0/0",
                            " ip address 10.0.1.1 255.255.255.0",
                            " ip access-group BLOCK_ICMP in",
                            "interface Se0/0/0",
                            " ip address 10.0.12.1 255.255.255.252",
                            "ip route 10.0.2.0 255.255.255.0 10.0.12.2",
                            "ip access-list extended BLOCK_ICMP",
                            " deny icmp any any",
                            " permit ip any any"
                        ).joinToString("\n")
                    )
                } else d
            }
        )
        val aclRes = ConnectivityEstimator.estimate(aclDoc, 0, 3)
        assertEquals(ConnectivityVerdict.LIKELY_UNREACHABLE, aclRes.verdict)
        assertEquals("ACL_IN", aclRes.code)

        // 6. NAT inside/outside PAT overload -> Likely reachable with source translation
        val natDoc = staticDoc.copy(
            devices = staticDoc.devices.map { d ->
                when (d.name) {
                    "R1" -> d.copy(
                        hasNat = true,
                        runningConfig = listOf(
                            "interface Gi0/0",
                            " ip address 10.0.1.1 255.255.255.0",
                            " ip nat inside",
                            "interface Se0/0/0",
                            " ip address 10.0.12.1 255.255.255.252",
                            " ip nat outside",
                            "ip route 10.0.2.0 255.255.255.0 10.0.12.2",
                            "access-list 1 permit 10.0.1.0 0.0.0.255",
                            "ip nat inside source list 1 interface Se0/0/0 overload"
                        ).joinToString("\n")
                    )
                    else -> d
                }
            }
        )
        assertEquals(ConnectivityVerdict.LIKELY_REACHABLE, ConnectivityEstimator.estimate(natDoc, 0, 3).verdict)

        // 7. Redundant L2 switch triangle -> Converges safely without infinite loop
        val loopDoc = syntheticDoc(
            devices = listOf(
                pc(0, "PC1", "192.168.1.10", "255.255.255.0", "192.168.1.1"),
                sw(1, "SW1", listOf(
                    PtInterface("Fa0/1", adminUp = true, switchportMode = PtSwitchportMode.ACCESS, accessVlan = 1),
                    PtInterface("Gi0/1", adminUp = true, switchportMode = PtSwitchportMode.TRUNK),
                    PtInterface("Gi0/2", adminUp = true, switchportMode = PtSwitchportMode.TRUNK)
                )),
                sw(2, "SW2", listOf(
                    PtInterface("Gi0/1", adminUp = true, switchportMode = PtSwitchportMode.TRUNK),
                    PtInterface("Gi0/2", adminUp = true, switchportMode = PtSwitchportMode.TRUNK)
                )),
                sw(3, "SW3", listOf(
                    PtInterface("Gi0/1", adminUp = true, switchportMode = PtSwitchportMode.TRUNK),
                    PtInterface("Gi0/2", adminUp = true, switchportMode = PtSwitchportMode.TRUNK),
                    PtInterface("Fa0/1", adminUp = true, switchportMode = PtSwitchportMode.ACCESS, accessVlan = 1)
                )),
                pc(4, "PC2", "192.168.1.20", "255.255.255.0", "192.168.1.1")
            ),
            links = listOf(
                link(0, 0, "FastEthernet0", 1, "Fa0/1"),
                link(1, 1, "Gi0/1", 2, "Gi0/1"),
                link(2, 2, "Gi0/2", 3, "Gi0/1"),
                link(3, 3, "Gi0/2", 1, "Gi0/2"),
                link(4, 3, "Fa0/1", 4, "FastEthernet0")
            )
        )
        assertEquals(ConnectivityVerdict.LIKELY_REACHABLE, ConnectivityEstimator.estimate(loopDoc, 0, 4).verdict)
    }

    private fun resolveWorkspaceSample(rel: String): File =
        listOf(File(rel), File("../$rel")).first { it.exists() }

    @Test
    fun `workspace samples decode read-only, preserve instructions, and handle trunks pkt correctly`() {
        val sample8214 = resolveWorkspaceSample("public/assets/aistudio/activity8.2.1.4.pka_74331477.txt")
        val dec8214 = PacketTracerCrypto.decodeBytes(sample8214.readBytes(), sample8214.name) as PacketTracerDecodeResult.Success
        assertTrue(dec8214.isActivity)
        assertFalse(dec8214.sanitizedXml.contains("COMPARISONS"))
        assertFalse(dec8214.sanitizedXml.contains("LOCKINGTREE"))
        assertFalse(dec8214.sanitizedXml.contains("INITIALSETUP"))
        val doc8214 = PacketTracerParser.parse("activity8.2.1.4.pka", dec8214)
        assertEquals(10, doc8214.devices.size)
        assertTrue(doc8214.instructionPages.isNotEmpty())
        val txt8214 = PacketTracerExport.buildConfigsText(doc8214)
        assertTrue(txt8214.contains("DEVICE: User-1"))

        val sample6433 = resolveWorkspaceSample("public/assets/aistudio/activity6.4.3.3.pka_e2a2b5a4.txt")
        val dec6433 = PacketTracerCrypto.decodeBytes(sample6433.readBytes(), sample6433.name) as PacketTracerDecodeResult.Success
        assertTrue(dec6433.isActivity)
        assertFalse(dec6433.sanitizedXml.contains("COMPARISONS"))
        assertFalse(dec6433.sanitizedXml.contains("LOCKINGTREE"))
        val doc6433 = PacketTracerParser.parse("activity6.4.3.3.pka", dec6433)
        assertTrue(doc6433.devices.isNotEmpty())
        assertTrue(doc6433.instructionPages.isNotEmpty())

        val sampleTrunks = resolveWorkspaceSample("public/assets/aistudio/trunks-802-1q-native-vlan-broken_1b28a143.xml")
        val decTrunks = PacketTracerCrypto.decodeBytes(sampleTrunks.readBytes(), "trunks-802-1q-native-vlan-broken.pkt") as PacketTracerDecodeResult.Success
        assertFalse(decTrunks.isActivity)
        val docTrunks = PacketTracerParser.parse("trunks-802-1q-native-vlan-broken.pkt", decTrunks)
        val pcB2 = docTrunks.devices.first { it.name == "PC-B2" }
        val pcA2 = docTrunks.devices.first { it.name == "PC-A2" }
        val pcB1 = docTrunks.devices.first { it.name == "PC-B1" }
        // Cross-subnet PC-B2 -> PC-A2 hits GATEWAY_SUBNET (192.168.1.1 outside 192.168.20.0/24)
        val crossSubnet = ConnectivityEstimator.estimate(docTrunks, pcB2.index, pcA2.index)
        assertEquals(ConnectivityVerdict.LIKELY_UNREACHABLE, crossSubnet.verdict)
        assertEquals("GATEWAY_SUBNET", crossSubnet.code)
        // Same-subnet PC-B2 -> PC-B1 must NOT fail GATEWAY_SUBNET; hits VLAN_NOT_ALLOWED on SW1
        val sameSubnet = ConnectivityEstimator.estimate(docTrunks, pcB2.index, pcB1.index)
        assertEquals(ConnectivityVerdict.LIKELY_UNREACHABLE, sameSubnet.verdict)
        assertEquals("VLAN_NOT_ALLOWED", sameSubnet.code)
    }

    @Test
    fun `sensitive answer networks, lock tags, attributes, and IOS secrets are stripped in XML and exports`() {
        val craftedXml = """
            <PACKETTRACER5_ACTIVITY>
              <PACKETTRACER5>
                <NETWORK>
                  <DEVICES>
                    <DEVICE>
                      <ENGINE password="SENTINEL_ATTR_PW">
                        <NAME>R_CURRENT</NAME>
                        <TYPE>Router</TYPE>
                        <PASSWORD>SENTINEL_TAG_PW</PASSWORD>
                        <LOCK_SETTINGS>SENTINEL_LOCK</LOCK_SETTINGS>
                        <RUNNINGCONFIG>
                          <LINE>hostname R_CURRENT</LINE>
                          <LINE>enable secret 5 SENTINEL_ENABLE_SECRET</LINE>
                          <LINE>username admin secret SENTINEL_USER_SECRET</LINE>
                          <LINE>snmp-server community SENTINEL_SNMP RO</LINE>
                          <LINE>interface GigabitEthernet0/0</LINE>
                          <LINE> ip address 10.0.0.1 255.255.255.0</LINE>
                        </RUNNINGCONFIG>
                      </ENGINE>
                      <WORKSPACE><LOGICAL><X>100</X><Y>100</Y></LOGICAL></WORKSPACE>
                    </DEVICE>
                  </DEVICES>
                  <LINKS/>
                </NETWORK>
              </PACKETTRACER5>
              <PACKETTRACER5>
                <NETWORK><DEVICES><DEVICE><ENGINE><NAME>SENTINEL_ANSWER_DEVICE</NAME><TYPE>Router</TYPE></ENGINE></DEVICE></DEVICES></NETWORK>
              </PACKETTRACER5>
              <COMPARISONS>SENTINEL_SCORING</COMPARISONS>
              <LOCKINGTREE>SENTINEL_LOCKTREE</LOCKINGTREE>
              <ACTIVITY ENABLED="1" PASSWORD="SENTINEL_ACTIVITY_PW">
                <INSTRUCTIONS><PAGE><![CDATA[<html><body><p>Read-only lab</p></body></html>]]></PAGE></INSTRUCTIONS>
              </ACTIVITY>
            </PACKETTRACER5_ACTIVITY>
        """.trimIndent()

        val dec = PacketTracerCrypto.decodeBytes(craftedXml.toByteArray(Charsets.UTF_8), "audit.pka") as PacketTracerDecodeResult.Success
        val doc = PacketTracerParser.parse("audit.pka", dec)
        val txt = PacketTracerExport.buildConfigsText(doc)
        val allOutput = dec.sanitizedXml + "\n" + txt + "\n" + doc.devices.joinToString { it.runningConfig.orEmpty() }

        listOf(
            "SENTINEL_ATTR_PW",
            "SENTINEL_TAG_PW",
            "SENTINEL_LOCK",
            "SENTINEL_ENABLE_SECRET",
            "SENTINEL_USER_SECRET",
            "SENTINEL_SNMP",
            "SENTINEL_ANSWER_DEVICE",
            "SENTINEL_SCORING",
            "SENTINEL_LOCKTREE",
            "SENTINEL_ACTIVITY_PW"
        ).forEach { secret ->
            assertFalse("Secret '$secret' leaked!", allOutput.contains(secret))
        }
        assertEquals(1, doc.devices.size)
        assertEquals("R_CURRENT", doc.devices.first().name)
        assertTrue(doc.instructionPages.isNotEmpty())
    }

    private fun pc(idx: Int, name: String, ip: String, mask: String, gw: String?, adminUp: Boolean = true) = PtDevice(
        index = idx, name = name, rawType = "Pc", model = "PC-PT", category = PtDeviceCategory.PC,
        isPoweredOn = true, x = idx * 100f, y = 100f,
        interfaces = listOf(PtInterface("FastEthernet0", ip, mask, adminUp = adminUp, switchportMode = PtSwitchportMode.ROUTED, gateway = gw)),
        vlans = emptyList(), gateway = gw, dnsServer = null, runningConfig = null, startupConfig = null,
        staticRoutes = emptyList(), hasIpRouting = false, dynamicRoutingProtocols = emptyList(), hasNat = false
    )

    private fun sw(idx: Int, name: String, interfaces: List<PtInterface>) = PtDevice(
        index = idx, name = name, rawType = "Switch", model = "2960-24TT", category = PtDeviceCategory.SWITCH,
        isPoweredOn = true, x = idx * 100f, y = 100f,
        interfaces = interfaces, vlans = listOf(PtVlan(1, "default")), gateway = null, dnsServer = null,
        runningConfig = null, startupConfig = null, staticRoutes = emptyList(),
        hasIpRouting = false, dynamicRoutingProtocols = emptyList(), hasNat = false
    )

    private fun router(
        idx: Int,
        name: String,
        interfaces: List<PtInterface>,
        staticRoutes: List<PtStaticRoute> = emptyList()
    ) = PtDevice(
        index = idx, name = name, rawType = "Router", model = "1941", category = PtDeviceCategory.ROUTER,
        isPoweredOn = true, x = idx * 100f, y = 100f,
        interfaces = interfaces, vlans = emptyList(), gateway = null, dnsServer = null,
        runningConfig = null, startupConfig = null, staticRoutes = staticRoutes,
        hasIpRouting = true, dynamicRoutingProtocols = emptyList(), hasNat = false
    )

    private fun link(idx: Int, from: Int, fromPort: String, to: Int, toPort: String, type: PtCableType = PtCableType.STRAIGHT_THROUGH) =
        PtLink(idx, from, fromPort, to, toPort, type, functional = true)

    private fun syntheticDoc(devices: List<PtDevice>, links: List<PtLink>) = PtDocument(
        fileName = "test.pkt", ptVersion = "8.2", isActivity = false, sanitizedXml = "<PACKETTRACER5/>",
        pipelineUsed = "Test", rawByteCount = 100, rawXmlCharCount = 100, strippedSections = emptyList(),
        devices = devices, links = links, notes = emptyList(), shapes = emptyList(), instructionPages = emptyList()
    )

    @Test
    fun `cli defaults to read-only, allows inspection, blocks writes until writeMode enabled, and syncs live PtDocument`() {
        val doc = syntheticDoc(
            devices = listOf(
                pc(0, "PC1", "10.0.1.10", "255.255.255.0", "10.0.1.1"),
                router(
                    1, "R1",
                    interfaces = listOf(
                        PtInterface("GigabitEthernet0/0", "10.0.1.1", "255.255.255.0", adminUp = false),
                        PtInterface("GigabitEthernet0/1", adminUp = true)
                    )
                ).copy(
                    runningConfig = "hostname R1\ninterface GigabitEthernet0/0\n ip address 10.0.1.1 255.255.255.0\n shutdown\n!\ninterface GigabitEthernet0/1\n no ip address\n!"
                ),
                sw(
                    2, "SW1",
                    interfaces = listOf(
                        PtInterface("FastEthernet0/1", adminUp = true, switchportMode = PtSwitchportMode.ACCESS, accessVlan = 1)
                    )
                )
            ),
            links = listOf(
                link(0, 0, "FastEthernet0", 2, "FastEthernet0/1"),
                link(1, 2, "FastEthernet0/2", 1, "GigabitEthernet0/0")
            )
        )

        val cli = PtCli(PingEngine.toNet(doc))
        // Default must be Read-Only
        assertFalse(cli.writeMode)
        assertFalse(cli.hasEdits())

        // Inspection commands work in Read-Only mode
        assertEquals("", cli.run("R1", "enable"))
        val showBrief = cli.run("R1", "show ip interface brief")
        assertTrue(showBrief.contains("GigabitEthernet0/0"))
        assertTrue(showBrief.contains("10.0.1.1"))
        val pcIp = cli.run("PC1", "ipconfig")
        assertTrue(pcIp.contains("10.0.1.10"))

        // Write commands are blocked in Read-Only mode
        assertTrue(cli.run("R1", "configure terminal").contains("Read-only", ignoreCase = true))
        assertTrue(cli.run("R1", "write memory").contains("Read-only", ignoreCase = true))
        assertTrue(cli.run("PC1", "ipconfig 10.0.1.50 255.255.255.0 10.0.1.1").contains("Read-only", ignoreCase = true))
        assertFalse(cli.hasEdits())

        // Turn on Read / Write toggle
        cli.writeMode = true
        assertEquals("", cli.run("R1", "conf t"))
        assertEquals("", cli.run("R1", "hostname R1-NEW"))
        assertEquals("", cli.run("R1", "int g0/0"))
        assertEquals("", cli.run("R1", "no shut"))
        assertEquals("", cli.run("R1", "int g0/1"))
        assertEquals("", cli.run("R1", "ip address 10.0.2.1 255.255.255.0"))
        assertEquals("", cli.run("R1", "exit"))
        assertEquals("", cli.run("R1", "ip route 192.168.50.0 255.255.255.0 10.0.2.2"))
        assertEquals("", cli.run("R1", "end"))
        assertTrue(cli.run("R1", "write memory").contains("[OK]"))
        assertTrue(cli.run("PC1", "ipconfig 10.0.1.25 255.255.255.0 10.0.1.1").contains("Updated PC1"))

        assertTrue(cli.hasEdits())
        val liveDoc = PacketTracerParser.applyCliToDocument(doc, cli)
        val liveR1 = liveDoc.devices.first { it.name == "R1" }
        val liveG00 = liveR1.interfaces.first { it.name == "GigabitEthernet0/0" }
        val liveG01 = liveR1.interfaces.first { it.name == "GigabitEthernet0/1" }
        assertTrue(liveG00.adminUp == true)
        assertEquals("10.0.2.1", liveG01.ipAddress)
        assertEquals(1, liveR1.staticRoutes.size)
        assertNotNull(liveR1.startupConfig)
        assertTrue(liveR1.runningConfig.orEmpty().contains("hostname R1-NEW"))

        val livePc1 = liveDoc.devices.first { it.name == "PC1" }
        assertEquals("10.0.1.25", livePc1.interfaces.first().ipAddress)

        // Reset reverts everything cleanly
        cli.reset()
        assertFalse(cli.hasEdits())
        val resetDoc = PacketTracerParser.applyCliToDocument(doc, cli)
        assertEquals(doc, resetDoc)
    }

    @Test
    fun `cli detects misspellings, wrong modes, incomplete syntax, and invalid values without mutating config`() {
        val doc = syntheticDoc(
            devices = listOf(
                pc(0, "PC1", "10.0.1.10", "255.255.255.0", "10.0.1.1"),
                router(
                    1, "R1",
                    interfaces = listOf(PtInterface("GigabitEthernet0/0", "10.0.1.1", "255.255.255.0", adminUp = true))
                ).copy(runningConfig = "interface GigabitEthernet0/0\n ip address 10.0.1.1 255.255.255.0")
            ),
            links = listOf(link(0, 0, "FastEthernet0", 1, "GigabitEthernet0/0"))
        )
        val cli = PtCli(PingEngine.toNet(doc)).apply { writeMode = true }

        // Typo in EXEC mode
        val typoExec = cli.run("R1", "enble")
        assertTrue(typoExec.contains("^"))
        assertTrue(typoExec.contains("Did you mean \"enable\""))

        // Privilege error in '>' mode
        val needPriv = cli.run("R1", "configure terminal")
        assertTrue(needPriv.contains("enable", ignoreCase = true))

        cli.run("R1", "enable")

        // Misspelled `show` keyword
        val badShow = cli.run("R1", "show runing-config")
        assertTrue(badShow.contains("^"))
        assertTrue(badShow.contains("Did you mean \"show running-config\""))

        // Ambiguous prefix in EXEC
        val ambig = cli.run("R1", "c")
        assertTrue(ambig.contains("Ambiguous", ignoreCase = true))

        // Incomplete configure
        assertTrue(cli.run("R1", "configure").contains("Incomplete", ignoreCase = true))

        // Enter global config
        assertEquals("", cli.run("R1", "configure terminal"))

        // EXEC command without `do` in config mode
        val execInCfg = cli.run("R1", "show running-config")
        assertTrue(execInCfg.contains("do", ignoreCase = true))

        // Typo in global config
        val typoIf = cli.run("R1", "interfcae g0/0")
        assertTrue(typoIf.contains("^"))
        assertTrue(typoIf.contains("Did you mean \"interface\""))

        // Nonexistent physical interface
        assertTrue(cli.run("R1", "interface g9/9").contains("No such physical interface"))

        // Sub-mode command in global mode
        val wrongMode = cli.run("R1", "no shutdown")
        assertTrue(wrongMode.contains("config-if"))

        // Invalid VLAN ID and OSPF PID
        assertTrue(cli.run("R1", "vlan 5000").contains("1-4094"))
        assertTrue(cli.run("R1", "router ospf 0").contains("1-65535"))

        // Enter valid interface & test IP / mask / switchport typos & bad values
        assertEquals("", cli.run("R1", "interface g0/0"))
        val badIp = cli.run("R1", "ip address 999.0.0.1 255.255.255.0")
        assertTrue(badIp.contains("^"))
        assertTrue(badIp.contains("Invalid IPv4"))

        val badMask = cli.run("R1", "ip address 10.0.1.5 255.0.255.0")
        assertTrue(badMask.contains("^"))
        assertTrue(badMask.contains("Bad subnet mask"))

        val badSwSub = cli.run("R1", "switchport mdde trunk")
        assertTrue(badSwSub.contains("^"))
        assertTrue(badSwSub.contains("Did you mean \"mode\""))

        val badSw = cli.run("R1", "switchport mod trnk")
        assertTrue(badSw.contains("^"))
        assertTrue(badSw.contains("Did you mean \"trunk\""))

        val extraArg = cli.run("R1", "no shutdown please")
        assertTrue(extraArg.contains("^"))
        assertTrue(extraArg.contains("Unexpected argument"))

        // Host errors
        val badHostCmd = cli.run("PC1", "ipconfg")
        assertTrue(badHostCmd.contains("Did you mean \"ipconfig\""))
        val badHostIp = cli.run("PC1", "ipconfig 10.0.1.999 255.255.255.0")
        assertTrue(badHostIp.contains("Invalid IPv4"))

        // None of the invalid commands should have mutated the network
        assertFalse(cli.hasEdits())
    }

    @Test
    fun `pings to L2 switch management SVI and DHCP Access Point succeed across trunks and SVIs`() {
        val dswB1Config = """
            hostname DSW-B1
            ip routing
            ip dhcp pool B-Mgmt
             network 10.0.0.16 255.255.255.240
             default-router 10.0.0.17
            ip dhcp pool B-PC
             network 10.3.0.0 255.255.255.0
             default-router 10.3.0.1
            interface GigabitEthernet1/0/1
             switchport trunk native vlan 1000
             switchport trunk allowed vlan 10,20,30,40,99
             switchport mode trunk
            interface GigabitEthernet1/0/2
             switchport trunk native vlan 1000
             switchport trunk allowed vlan 10,20,30,40,99
             switchport mode trunk
            interface Vlan30
             ip address 10.3.0.2 255.255.255.0
             standby 3 ip 10.3.0.1
            interface Vlan99
             ip address 10.0.0.18 255.255.255.240
             standby 1 ip 10.0.0.17
        """.trimIndent()

        val aswB1Config = """
            hostname ASW-B1
            interface GigabitEthernet0/1
             switchport trunk native vlan 1000
             switchport trunk allowed vlan 10,20,30,40,99
             switchport mode trunk
            interface FastEthernet0/2
             switchport access vlan 99
             switchport mode access
            interface Vlan99
             ip address 10.0.0.20 255.255.255.240
            ip default-gateway 10.0.0.17
        """.trimIndent()

        val aswB2Config = """
            hostname ASW-B2
            interface GigabitEthernet0/1
             switchport trunk native vlan 1000
             switchport trunk allowed vlan 10,20,30,40,99
             switchport mode trunk
            interface FastEthernet0/1
             switchport access vlan 30
             switchport mode access
             switchport voice vlan 20
        """.trimIndent()

        val dswB1 = PtDevice(
            index = 0, name = "DSW-B1", rawType = "MultiLayerSwitch", model = "3650-24PS",
            category = PtDeviceCategory.MULTILAYER_SWITCH, isPoweredOn = true, x = 200f, y = 100f,
            interfaces = listOf(
                PtInterface("GigabitEthernet1/0/1", adminUp = true, switchportMode = PtSwitchportMode.TRUNK, nativeVlan = 1000, allowedVlans = setOf(10, 20, 30, 40, 99)),
                PtInterface("GigabitEthernet1/0/2", adminUp = true, switchportMode = PtSwitchportMode.TRUNK, nativeVlan = 1000, allowedVlans = setOf(10, 20, 30, 40, 99)),
                PtInterface("Vlan30", "10.3.0.2", "255.255.255.0", adminUp = true, switchportMode = PtSwitchportMode.ROUTED, isSvi = true),
                PtInterface("Vlan99", "10.0.0.18", "255.255.255.240", adminUp = true, switchportMode = PtSwitchportMode.ROUTED, isSvi = true)
            ),
            vlans = listOf(PtVlan(30, "B-PC"), PtVlan(99, "Management")),
            gateway = null, dnsServer = null, runningConfig = dswB1Config, startupConfig = null,
            staticRoutes = emptyList(), hasIpRouting = true, dynamicRoutingProtocols = emptyList(), hasNat = false
        )
        val aswB1 = PtDevice(
            index = 1, name = "ASW-B1", rawType = "Switch", model = "2960-24TT",
            category = PtDeviceCategory.SWITCH, isPoweredOn = true, x = 100f, y = 220f,
            interfaces = listOf(
                PtInterface("GigabitEthernet0/1", adminUp = true, switchportMode = PtSwitchportMode.TRUNK, nativeVlan = 1000, allowedVlans = setOf(10, 20, 30, 40, 99)),
                PtInterface("FastEthernet0/2", adminUp = true, switchportMode = PtSwitchportMode.ACCESS, accessVlan = 99),
                PtInterface("Vlan99", "10.0.0.20", "255.255.255.240", adminUp = true, switchportMode = PtSwitchportMode.ROUTED, isSvi = true)
            ),
            vlans = listOf(PtVlan(99, "Management")),
            gateway = "10.0.0.17", dnsServer = null, runningConfig = aswB1Config, startupConfig = null,
            staticRoutes = emptyList(), hasIpRouting = false, dynamicRoutingProtocols = emptyList(), hasNat = false
        )
        val aswB2 = PtDevice(
            index = 2, name = "ASW-B2", rawType = "Switch", model = "2960-24TT",
            category = PtDeviceCategory.SWITCH, isPoweredOn = true, x = 300f, y = 220f,
            interfaces = listOf(
                PtInterface("GigabitEthernet0/1", adminUp = true, switchportMode = PtSwitchportMode.TRUNK, nativeVlan = 1000, allowedVlans = setOf(10, 20, 30, 40, 99)),
                PtInterface("FastEthernet0/1", adminUp = true, switchportMode = PtSwitchportMode.ACCESS, accessVlan = 30, voiceVlan = 20)
            ),
            vlans = listOf(PtVlan(20, "Phones"), PtVlan(30, "PCs"), PtVlan(99, "Management")),
            gateway = null, dnsServer = null, runningConfig = aswB2Config, startupConfig = null,
            staticRoutes = emptyList(), hasIpRouting = false, dynamicRoutingProtocols = emptyList(), hasNat = false
        )
        val phone3 = PtDevice(
            index = 3, name = "Phone3", rawType = "IpPhone", model = "7960",
            category = PtDeviceCategory.IP_PHONE, isPoweredOn = true, x = 300f, y = 320f,
            interfaces = listOf(PtInterface("Switch", adminUp = true, dhcpEnabled = true), PtInterface("PC", adminUp = true)),
            vlans = emptyList(), gateway = null, dnsServer = null, runningConfig = null, startupConfig = null,
            staticRoutes = emptyList(), hasIpRouting = false, dynamicRoutingProtocols = emptyList(), hasNat = false
        )
        val pc3 = PtDevice(
            index = 4, name = "PC3", rawType = "Pc", model = "PC-PT",
            category = PtDeviceCategory.PC, isPoweredOn = true, x = 300f, y = 420f,
            interfaces = listOf(PtInterface("FastEthernet0", adminUp = true, switchportMode = PtSwitchportMode.ROUTED, dhcpEnabled = true)),
            vlans = emptyList(), gateway = null, dnsServer = null, runningConfig = null, startupConfig = null,
            staticRoutes = emptyList(), hasIpRouting = false, dynamicRoutingProtocols = emptyList(), hasNat = false
        )
        val lwap2 = PtDevice(
            index = 5, name = "LWAP2", rawType = "AccessPoint", model = "3702i",
            category = PtDeviceCategory.ACCESS_POINT, isPoweredOn = true, x = 100f, y = 340f,
            interfaces = listOf(PtInterface("GigabitEthernet0", adminUp = true, switchportMode = PtSwitchportMode.ROUTED, dhcpEnabled = true)),
            vlans = emptyList(), gateway = null, dnsServer = null, runningConfig = null, startupConfig = null,
            staticRoutes = emptyList(), hasIpRouting = false, dynamicRoutingProtocols = emptyList(), hasNat = false
        )

        val doc = syntheticDoc(
            devices = listOf(dswB1, aswB1, aswB2, phone3, pc3, lwap2),
            links = listOf(
                link(0, 0, "GigabitEthernet1/0/1", 1, "GigabitEthernet0/1"),
                link(1, 0, "GigabitEthernet1/0/2", 2, "GigabitEthernet0/1"),
                link(2, 2, "FastEthernet0/1", 3, "Switch"),
                link(3, 3, "PC", 4, "FastEthernet0"),
                link(4, 1, "FastEthernet0/2", 5, "GigabitEthernet0")
            )
        )

        // PC3 -> ASW-B1 (L2 Switch management SVI on Vlan99)
        val pcToSw = ConnectivityEstimator.estimate(doc, pc3.index, aswB1.index)
        assertEquals("PC3 -> ASW-B1 failed: ${pcToSw.code} ${pcToSw.whatHappened} / ${pcToSw.whyItHappened}", ConnectivityVerdict.LIKELY_REACHABLE, pcToSw.verdict)

        // ASW-B1 -> PC3 (Switch originating on Vlan99 across trunk with native vlan 1000)
        val swToPc = ConnectivityEstimator.estimate(doc, aswB1.index, pc3.index)
        assertEquals("ASW-B1 -> PC3 failed: ${swToPc.code} ${swToPc.whatHappened} / ${swToPc.whyItHappened}", ConnectivityVerdict.LIKELY_REACHABLE, swToPc.verdict)

        // PC3 -> LWAP2 (Access Point with DHCP lease on Vlan99)
        val pcToAp = ConnectivityEstimator.estimate(doc, pc3.index, lwap2.index)
        assertEquals("PC3 -> LWAP2 failed: ${pcToAp.code} ${pcToAp.whatHappened} / ${pcToAp.whyItHappened}", ConnectivityVerdict.LIKELY_REACHABLE, pcToAp.verdict)

        // LWAP2 -> PC3 (Access Point replying via Vlan99 HSRP gateway)
        val apToPc = ConnectivityEstimator.estimate(doc, lwap2.index, pc3.index)
        assertEquals("LWAP2 -> PC3 failed: ${apToPc.code} ${apToPc.whatHappened} / ${apToPc.whyItHappened}", ConnectivityVerdict.LIKELY_REACHABLE, apToPc.verdict)

        // If ASW-B1 lacks ip default-gateway, reachability still fails accurately on reply (not NEXT_HOP_DOWN at DSW-B1)
        val noGwDoc = doc.copy(
            devices = doc.devices.map { d ->
                if (d.name == "ASW-B1") {
                    d.copy(
                        gateway = null,
                        runningConfig = aswB1Config.replace("ip default-gateway 10.0.0.17\n", "").replace("\nip default-gateway 10.0.0.17", "")
                    )
                } else d
            }
        )
        val noGwRes = ConnectivityEstimator.estimate(noGwDoc, pc3.index, aswB1.index)
        assertEquals(ConnectivityVerdict.LIKELY_UNREACHABLE, noGwRes.verdict)
        assertEquals("NO_GATEWAY", noGwRes.code)
        assertEquals("ASW-B1", noGwRes.device)
    }
}

