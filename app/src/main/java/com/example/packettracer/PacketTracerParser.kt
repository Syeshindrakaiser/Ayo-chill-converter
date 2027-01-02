package com.example.packettracer

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import java.util.Locale

object PacketTracerParser {

    fun parse(
        fileName: String,
        decodeResult: PacketTracerDecodeResult.Success
    ): PtDocument {
        val handler = PtSaxHandler(
            collectInstructions = decodeResult.isActivity,
            instructionPixmaps = decodeResult.instructionPixmaps
        )
        val tempFile = decodeResult.sanitizedXmlFile
        try {
            val parser = PacketTracerCrypto.newSafeSaxParser()
            if (tempFile != null && tempFile.exists()) {
                tempFile.inputStream().buffered(65536).use { stream ->
                    parser.parse(InputSource(stream.bufferedReader(Charsets.UTF_8)), handler)
                }
            } else {
                parser.parse(InputSource(StringReader(decodeResult.sanitizedXml)), handler)
            }
        } catch (t: Throwable) {
            tempFile?.let { runCatching { it.delete() } }
            throw t
        }

        if (!handler.sawPt5) error("Missing PACKETTRACER5 network block.")
        if (!handler.sawNetwork) error("Missing NETWORK section in Packet Tracer file.")

        val ptVersion = handler.rootVersion?.takeIf { it.isNotEmpty() }
            ?: handler.pt5Version?.takeIf { it.isNotEmpty() }

        val refMap = buildDeviceRefMap(handler.rawDevices)
        val rawLinks = handler.rawLinks.mapIndexedNotNull { idx, rl ->
            buildLink(idx, rl, refMap)
        }.toMutableList()

        val linkPortsByDevice = mutableMapOf<Int, MutableSet<String>>()
        for (l in rawLinks) {
            linkPortsByDevice.getOrPut(l.fromDeviceIndex) { linkedSetOf() }.add(l.fromPort)
            linkPortsByDevice.getOrPut(l.toDeviceIndex) { linkedSetOf() }.add(l.toPort)
        }

        val wirelessHints = handler.rawDevices.map {
            WirelessHint(hasWirelessPort = it.hasWirelessPort, ssids = it.ssids)
        }
        val parsedDevices = handler.rawDevices.mapIndexed { idx, rawDev ->
            buildDevice(idx, rawDev, linkPortsByDevice[idx].orEmpty())
        }
        val devices = separateOverlappingDevices(parsedDevices)
        val wirelessLinks = synthesizeWirelessLinks(devices, rawLinks, wirelessHints)
        if (wirelessLinks.isNotEmpty()) {
            rawLinks.addAll(wirelessLinks)
        }

        return PtDocument(
            fileName = fileName,
            ptVersion = ptVersion,
            isActivity = decodeResult.isActivity,
            sanitizedXml = decodeResult.sanitizedXml,
            sanitizedXmlTotalChars = decodeResult.sanitizedXmlTotalChars,
            sanitizedXmlFilePath = tempFile?.takeIf { it.exists() }?.absolutePath,
            pipelineUsed = decodeResult.pipelineUsed,
            rawByteCount = decodeResult.rawByteCount,
            rawXmlCharCount = decodeResult.rawXmlCharCount,
            strippedSections = decodeResult.strippedSections,
            devices = devices,
            links = rawLinks,
            notes = handler.notes,
            shapes = handler.shapes,
            instructionPages = handler.instructionPages
        )
    }

    private class RawPortBuilder {
        var type: String = ""
        var power: Boolean? = null
        var mac: String? = null
        val ipCandidates = mutableMapOf<String, String>()
        val subnetCandidates = mutableMapOf<String, String>()
        var portGateway: String? = null
        var portDns: String? = null
        var dhcpEnabled: Boolean = false
        var description: String? = null
        val ipv6Tags = mutableMapOf<String, String>()
        var nestedIpv6Address: String? = null
        var nestedIpv6Prefix: Int? = null
        var nestedIpv6LinkLocal: String? = null

        fun addNestedIpv6(addrRaw: String, prefixRaw: Int?) {
            val cleaned = addrRaw.substringBefore('/').trim()
            if (cleaned.isEmpty() || cleaned == "::") return
            val parsedPrefix = prefixRaw ?: addrRaw.takeIf { it.contains('/') }?.substringAfter('/')?.trim()?.toIntOrNull()
            if (cleaned.startsWith("fe80:", ignoreCase = true)) {
                if (nestedIpv6LinkLocal == null) nestedIpv6LinkLocal = cleaned
            } else if (nestedIpv6Address == null) {
                nestedIpv6Address = cleaned
                nestedIpv6Prefix = parsedPrefix
            }
        }

        fun build(): XmlPortInfo {
            val ip = IP_TAGS.firstNotNullOfOrNull { tag ->
                ipCandidates[tag]?.takeIf { it.isNotEmpty() && it != "0.0.0.0" }
            }
            val subnet = SUBNET_TAGS.firstNotNullOfOrNull { tag ->
                subnetCandidates[tag]?.takeIf { it.isNotEmpty() && it != "0.0.0.0" }
            }
            val rawV6 = (ipv6Tags["IPV6_ADDRESS"] ?: ipv6Tags["IPV6_ADDR"] ?: ipv6Tags["IPV6_PORT_ADDRESS"])
                ?.takeIf { it.isNotBlank() && it != "::" }
            val v6Addr = rawV6?.substringBefore('/')?.trim()?.takeIf { it.isNotEmpty() && it != "::" }
                ?: nestedIpv6Address
            val v6Prefix = rawV6?.takeIf { it.contains('/') }?.substringAfter('/')?.trim()?.toIntOrNull()
                ?: ipv6Tags["IPV6_PREFIX_LEN"]?.toIntOrNull()
                ?: ipv6Tags["IPV6_PREFIX_LENGTH"]?.toIntOrNull()
                ?: ipv6Tags["IPV6_PREFIX"]?.toIntOrNull()
                ?: ipv6Tags["IPV6_SUBNET"]?.toIntOrNull()
                ?: ipv6Tags["IPV6_MASK"]?.toIntOrNull()
                ?: nestedIpv6Prefix
            val v6LinkLocal = (ipv6Tags["IPV6_LINK_LOCAL"]
                ?: ipv6Tags["IPV6_LINK_LOCAL_ADDRESS"]
                ?: nestedIpv6LinkLocal
                ?: ipv6Tags["IPV6_DEFAULT_LINK_LOCAL"])
                ?.takeIf { it.isNotBlank() && it != "::" }
            val v6Gateway = (ipv6Tags["IPV6_DEFAULT_GATEWAY"] ?: ipv6Tags["IPV6_GATEWAY"] ?: ipv6Tags["IPV6_PORT_GATEWAY"])
                ?.takeIf { it.isNotBlank() && it != "::" }
            val v6Auto = (ipv6Tags["IPV6_AUTO_CONFIG"]
                ?: ipv6Tags["IPV6_AUTOCONFIG"]
                ?: ipv6Tags["IPV6_ADDRESS_AUTOCONFIG"]
                ?: ipv6Tags["IPV6_SLAAC"])
                ?.equals("true", ignoreCase = true) == true
            return XmlPortInfo(
                type, power, mac, ip, subnet, portGateway, portDns, dhcpEnabled, description,
                v6Addr, v6Prefix, v6LinkLocal, v6Gateway, v6Auto
            )
        }

        companion object {
            val IP_TAGS = listOf("IP", "LEASE_IP", "DHCP_IP", "IP_ADDRESS", "ADDRESS")
            val SUBNET_TAGS = listOf("SUBNET", "LEASE_SUBNET", "LEASE_MASK", "MASK")
        }
    }

    private class RawVlanBuilder {
        var id: Int? = null
        var name: String? = null
    }

    private class RawDevice {
        val saveRefIds = mutableListOf<String>()
        val memAddrs = mutableListOf<String>()
        var name: String? = null
        var rawType: String? = null
        var typeModelAttr: String? = null
        var engineModel: String? = null
        var power: Boolean? = null
        var logicalX: Float? = null
        var logicalY: Float? = null
        var wsX: Float? = null
        var wsY: Float? = null
        val runCfgLines = mutableListOf<String>()
        var runCfgFallback: String? = null
        val startCfgLines = mutableListOf<String>()
        var startCfgFallback: String? = null
        val xmlPorts = mutableListOf<XmlPortInfo>()
        var engineGateway: String? = null
        var engineDns: String? = null
        val vlans = mutableListOf<Pair<Int, String>>()
        var hasWirelessPort: Boolean = false
        val ssids = linkedSetOf<String>()
        val wlcWlans = mutableListOf<PtWlcWlan>()
        var wrLanIp: String? = null
        var wrDhcpStartIp: String? = null
        var wrLanMask: String? = null
        var wrLanMaskSpecific: String? = null
        var wrWanIp: String? = null
        var wrWanMask: String? = null
        var wrWanGateway: String? = null
    }

    private class RawLink {
        var hasCable = false
        var cFrom: String? = null
        var cFromSaveRef: String? = null
        var cFromMemLoc: String? = null
        var cTo: String? = null
        var cToSaveRef: String? = null
        var cToMemLoc: String? = null
        val cPorts = mutableListOf<String>()
        var cFromPort: String? = null
        var cToPort: String? = null
        var cType: String? = null
        var cFunctional: String? = null
        var cDceDev: String? = null
        var cDceDevAlt: String? = null
        var cDcePort: String? = null

        var lFrom: String? = null
        var lFromSaveRef: String? = null
        var lFromMemLoc: String? = null
        var lTo: String? = null
        var lToSaveRef: String? = null
        var lToMemLoc: String? = null
        var lFromPort: String? = null
        var lToPort: String? = null
        var lType: String? = null
    }

    private class RawNote {
        var x: Float? = null
        var y: Float? = null
        var text: String? = null
    }

    private class RawShape {
        var kind: PtShapeKind = PtShapeKind.LINE
        var x: Float? = null
        var y: Float? = null
        var w: Float? = null
        var h: Float? = null
        var startX: Float? = null
        var startY: Float? = null
        var endX: Float? = null
        var endY: Float? = null
        var color: String? = null
        var outlineColor: String? = null
        var fillColor: String? = null
    }

    private class PtSaxHandler(
        private val collectInstructions: Boolean,
        private val instructionPixmaps: Map<String, String> = emptyMap()
    ) : DefaultHandler() {
        var rootVersion: String? = null
        var pt5Version: String? = null
        var sawPt5 = false
        var sawNetwork = false
        val rawDevices = mutableListOf<RawDevice>()
        val rawLinks = mutableListOf<RawLink>()
        val notes = mutableListOf<PtNote>()
        val shapes = mutableListOf<PtShape>()
        val instructionPages = mutableListOf<String>()

        private val stack = ArrayList<String>(24) // uppercase tag names
        private val textBuf = StringBuilder(256)
        private var captureDepth = -1 // stack index of element whose text is being buffered

        private var isActivity = false
        private var pt5Depth = -1
        private var foundFirstPt5 = false
        private var networkDepth = -1
        private var devicesDepth = -1
        private var linksDepth = -1
        private var curDevice: RawDevice? = null
        private var curDeviceDepth = -1
        private var curEngineDepth = -1
        private var curWsDepth = -1
        private var curWsLogicalDepth = -1
        private var curModuleDepth = -1
        private var curPort: RawPortBuilder? = null
        private var curPortDepth = -1
        private var curIpv6AddressesDepth = -1
        private var curIpv6AddrDepth = -1
        private var curIpv6AddrStr: String? = null
        private var curIpv6AddrPrefix: Int? = null
        private var curRunCfgDepth = -1
        private var curStartCfgDepth = -1
        private var curDnsClientDepth = -1
        private var curVlansDepth = -1
        private var curVlan: RawVlanBuilder? = null
        private var curVlanDepth = -1
        private var curCapwapAcDepth = -1
        private var curWlansDepth = -1
        private var curWlanConfigDepth = -1
        private var curWlanSsid: String? = null
        private var curWlanVlan: Int? = null

        private var curLink: RawLink? = null
        private var curLinkDepth = -1
        private var curCableDepth = -1

        private var notesContainerDepth = -1
        private var curNote: RawNote? = null
        private var curNoteDepth = -1

        private var shapesContainerDepth = -1
        private var shapesKind: PtShapeKind? = null
        private var curShape: RawShape? = null
        private var curShapeDepth = -1

        private var curActivityDepth = -1
        private var curInstructionsDepth = -1
        private var curPageDepth = -1

        // Separate buffer for config <LINE> or fallback text so nested tags don't collide
        private val cfgLineBuf = StringBuilder(128)
        private val cfgRawBuf = StringBuilder(256)
        private var readingCfgLine = false
        private val pageBuf = StringBuilder(512)

        override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
            InputSource(StringReader(""))

        override fun startElement(
            uri: String?,
            localName: String?,
            qName: String?,
            attributes: Attributes?
        ) {
            val rawName = (qName?.takeIf { it.isNotEmpty() } ?: localName.orEmpty())
            if (rawName.isEmpty()) return
            val upper = rawName.uppercase(Locale.ROOT)
            val depth = stack.size

            if (depth == 0) {
                isActivity = upper == "PACKETTRACER5_ACTIVITY"
                if (!isActivity && upper == "PACKETTRACER5") {
                    sawPt5 = true
                    foundFirstPt5 = true
                    pt5Depth = 0
                }
                stack.add(upper)
                return
            }

            // Root-level VERSION / first PACKETTRACER5 / ACTIVITY
            if (depth == 1 && isActivity) {
                when (upper) {
                    "VERSION" -> startCapture(depth)
                    "PACKETTRACER5" -> if (!foundFirstPt5) {
                        sawPt5 = true
                        foundFirstPt5 = true
                        pt5Depth = 1
                    }
                    "ACTIVITY" -> if (collectInstructions) {
                        curActivityDepth = 1
                    }
                }
                stack.add(upper)
                return
            }

            // Instructions: <ACTIVITY><INSTRUCTIONS><PAGE>
            if (curActivityDepth >= 0 && depth > curActivityDepth) {
                when {
                    depth == curActivityDepth + 1 && upper == "INSTRUCTIONS" -> {
                        curInstructionsDepth = depth
                    }
                    curInstructionsDepth >= 0 && depth == curInstructionsDepth + 1 && upper == "PAGE" -> {
                        curPageDepth = depth
                        pageBuf.setLength(0)
                    }
                }
                stack.add(upper)
                return
            }

            // Inside the first PACKETTRACER5
            if (pt5Depth >= 0 && depth > pt5Depth) {
                val relPt5 = depth - pt5Depth

                if (relPt5 == 1) {
                    when (upper) {
                        "VERSION" -> startCapture(depth)
                        "NETWORK" -> {
                            sawNetwork = true
                            networkDepth = depth
                        }
                        "LINES" -> {
                            shapesContainerDepth = depth
                            shapesKind = PtShapeKind.LINE
                        }
                        "RECTANGLES" -> {
                            shapesContainerDepth = depth
                            shapesKind = PtShapeKind.RECTANGLE
                        }
                        "ELLIPSES" -> {
                            shapesContainerDepth = depth
                            shapesKind = PtShapeKind.ELLIPSE
                        }
                    }
                    stack.add(upper)
                    return
                }

                // Shapes children
                if (shapesContainerDepth >= 0 && depth == shapesContainerDepth + 1) {
                    curShape = RawShape().also { it.kind = shapesKind ?: PtShapeKind.LINE }
                    curShapeDepth = depth
                    stack.add(upper)
                    return
                }
                if (curShape != null && depth == curShapeDepth + 1) {
                    if (upper in SHAPE_CHILD_TAGS) startCapture(depth)
                    stack.add(upper)
                    return
                }

                // Notes containers: pt5/PHYSICALWORKSPACE/NOTES or pt5/WORKSPACE/LOGICAL/NOTES
                if (notesContainerDepth < 0 && upper == "NOTES") {
                    val isPhysicalNotes = relPt5 == 2 && stack[pt5Depth + 1] == "PHYSICALWORKSPACE"
                    val isLogicalNotes = relPt5 == 3 &&
                        stack[pt5Depth + 1] == "WORKSPACE" &&
                        stack[pt5Depth + 2] == "LOGICAL"
                    if (isPhysicalNotes || isLogicalNotes) {
                        notesContainerDepth = depth
                        stack.add(upper)
                        return
                    }
                }
                if (notesContainerDepth >= 0) {
                    if (depth == notesContainerDepth + 1) {
                        curNote = RawNote()
                        curNoteDepth = depth
                    } else if (curNote != null && depth == curNoteDepth + 1 && upper in NOTE_CHILD_TAGS) {
                        startCapture(depth)
                    }
                    stack.add(upper)
                    return
                }

                // NETWORK section
                if (networkDepth >= 0 && depth > networkDepth) {
                    if (depth == networkDepth + 1) {
                        when (upper) {
                            "DEVICES" -> devicesDepth = depth
                            "LINKS" -> linksDepth = depth
                        }
                        stack.add(upper)
                        return
                    }

                    // DEVICES
                    if (devicesDepth >= 0 && depth > devicesDepth) {
                        handleDeviceStart(depth, upper, attributes)
                        stack.add(upper)
                        return
                    }

                    // LINKS
                    if (linksDepth >= 0 && depth > linksDepth) {
                        handleLinkStart(depth, upper)
                        stack.add(upper)
                        return
                    }
                }
            }

            stack.add(upper)
        }

        private fun handleDeviceStart(depth: Int, upper: String, attributes: Attributes?) {
            if (depth == devicesDepth + 1 && upper == "DEVICE") {
                val dev = RawDevice()
                attributes?.getValue("save-ref-id")?.trim()?.takeIf { it.isNotEmpty() }?.let { dev.saveRefIds.add(it) }
                attributes?.getValue("id")?.trim()?.takeIf { it.isNotEmpty() }?.let { dev.saveRefIds.add(it) }
                curDevice = dev
                curDeviceDepth = depth
                return
            }

            val dev = curDevice ?: return

            if (depth == curDeviceDepth + 1) {
                when (upper) {
                    "ENGINE" -> curEngineDepth = depth
                    "WORKSPACE" -> curWsDepth = depth
                    "SAVE_REF_ID", "DEV_REF_ID", "MEM_ADDR" -> startCapture(depth)
                }
                return
            }

            // Inside <DEVICE><WORKSPACE>
            if (curWsDepth >= 0 && depth > curWsDepth) {
                if (depth == curWsDepth + 1) {
                    when (upper) {
                        "LOGICAL" -> curWsLogicalDepth = depth
                        "X", "Y" -> startCapture(depth)
                    }
                } else if (curWsLogicalDepth >= 0 && depth == curWsLogicalDepth + 1) {
                    if (upper == "X" || upper == "Y" || upper == "MEM_ADDR") startCapture(depth)
                }
                return
            }

            // Inside <DEVICE><ENGINE>
            if (curEngineDepth >= 0 && depth > curEngineDepth) {
                // Direct children of ENGINE
                if (depth == curEngineDepth + 1) {
                    when (upper) {
                        "RUNNINGCONFIG" -> {
                            curRunCfgDepth = depth
                            cfgRawBuf.setLength(0)
                        }
                        "STARTUPCONFIG" -> {
                            curStartCfgDepth = depth
                            cfgRawBuf.setLength(0)
                        }
                        "MODULE" -> curModuleDepth = depth
                        "DNS_CLIENT" -> curDnsClientDepth = depth
                        "VLANS" -> curVlansDepth = depth
                        "CAPWAP_AC" -> curCapwapAcDepth = depth
                        "TYPE" -> {
                            attributes?.getValue("model")?.trim()?.takeIf { it.isNotEmpty() }?.let {
                                dev.typeModelAttr = it
                            }
                            startCapture(depth)
                        }
                        "NAME", "MODEL", "POWER", "GATEWAY", "SAVE_REF_ID", "MEM_ADDR", "SSID" -> startCapture(depth)
                        else -> if (upper in WR_LAN_IP_TAGS || upper in WR_LAN_MASK_TAGS) startCapture(depth)
                    }
                    return
                }

                // RUNNINGCONFIG / STARTUPCONFIG
                if (curRunCfgDepth >= 0 && depth == curRunCfgDepth + 1 && upper == "LINE") {
                    readingCfgLine = true
                    cfgLineBuf.setLength(0)
                    return
                }
                if (curStartCfgDepth >= 0 && depth == curStartCfgDepth + 1 && upper == "LINE") {
                    readingCfgLine = true
                    cfgLineBuf.setLength(0)
                    return
                }

                // DNS_CLIENT/SERVER_IP
                if (curDnsClientDepth >= 0 && depth == curDnsClientDepth + 1 && upper == "SERVER_IP") {
                    startCapture(depth)
                    return
                }

                // VLANS
                if (curVlansDepth >= 0 && depth > curVlansDepth) {
                    if (depth == curVlansDepth + 1) {
                        curVlan = RawVlanBuilder().apply {
                            id = attributes?.getValue("number")?.trim()?.toIntOrNull()
                            name = attributes?.getValue("name")?.trim()?.takeIf { it.isNotBlank() }
                        }
                        curVlanDepth = depth
                    } else if (curVlan != null && depth == curVlanDepth + 1 && (upper == "NUMBER" || upper == "NAME")) {
                        startCapture(depth)
                    }
                    return
                }

                // CAPWAP_AC -> WLANS -> WLAN_CONFIG
                if (curCapwapAcDepth >= 0 && depth > curCapwapAcDepth) {
                    if (depth == curCapwapAcDepth + 1 && upper == "WLANS") {
                        curWlansDepth = depth
                    } else if (curWlansDepth >= 0 && depth == curWlansDepth + 1 && upper == "WLAN_CONFIG") {
                        curWlanConfigDepth = depth
                        curWlanSsid = null
                        curWlanVlan = null
                    } else if (curWlanConfigDepth >= 0 && depth == curWlanConfigDepth + 1 &&
                        (upper == "SSID" || upper == "VLAN" || upper == "VLAN_ID" || upper == "VLANID")
                    ) {
                        startCapture(depth)
                    }
                    return
                }

                // MODULE -> PORT (recursive)
                if (curModuleDepth >= 0 && depth > curModuleDepth) {
                    if (curPort == null && upper == "PORT") {
                        curPort = RawPortBuilder()
                        curPortDepth = depth
                        curIpv6AddressesDepth = -1
                        curIpv6AddrDepth = -1
                        return
                    }
                    if (curPort != null) {
                        if (depth == curPortDepth + 1 && upper == "IPV6_ADDRESSES") {
                            curIpv6AddressesDepth = depth
                            return
                        }
                        if (curIpv6AddressesDepth >= 0 && depth > curIpv6AddressesDepth) {
                            if (depth == curIpv6AddressesDepth + 1 && upper == "IPV6_ADDRESS") {
                                curIpv6AddrDepth = depth
                                curIpv6AddrStr = null
                                curIpv6AddrPrefix = null
                            } else if (curIpv6AddrDepth >= 0 && depth == curIpv6AddrDepth + 1 &&
                                (upper == "ADDRESS" || upper == "PREFIX" || upper == "PREFIX_LEN" || upper == "PREFIX_LENGTH")
                            ) {
                                startCapture(depth)
                            }
                            return
                        }
                        if (depth == curPortDepth + 1 && (upper in PORT_CHILD_TAGS || upper.startsWith("IPV6_"))) {
                            startCapture(depth)
                            return
                        }
                    }
                }

                // Anywhere inside ENGINE: TYPE (wireless hint), SSID, WR LAN/WAN IP/mask/gateway tags
                if (upper == "TYPE" || upper == "SSID" ||
                    upper in WR_LAN_IP_TAGS || upper in WR_DHCP_START_IP_TAGS ||
                    upper in WR_LAN_MASK_TAGS || upper in WR_LAN_MASK_SPECIFIC_TAGS ||
                    upper in WR_WAN_IP_TAGS || upper in WR_WAN_MASK_TAGS || upper in WR_WAN_GW_TAGS
                ) {
                    startCapture(depth)
                }
            }
        }

        private fun handleLinkStart(depth: Int, upper: String) {
            if (depth == linksDepth + 1) {
                curLink = RawLink().apply {
                    if (upper == "CABLE") {
                        hasCable = true
                        curCableDepth = depth
                    }
                }
                curLinkDepth = depth
                return
            }

            val link = curLink ?: return
            if (depth == curLinkDepth + 1) {
                if (upper == "CABLE") {
                    link.hasCable = true
                    curCableDepth = depth
                } else if (upper in LINK_CHILD_TAGS) {
                    startCapture(depth)
                }
                return
            }

            if (curCableDepth >= 0 && depth == curCableDepth + 1 && upper in CABLE_CHILD_TAGS) {
                startCapture(depth)
            }
        }

        private fun startCapture(depth: Int) {
            captureDepth = depth
            textBuf.setLength(0)
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (length <= 0) return
            if (curPageDepth >= 0) {
                pageBuf.append(ch, start, length)
                return
            }
            if (readingCfgLine) {
                cfgLineBuf.append(ch, start, length)
                return
            }
            if ((curRunCfgDepth >= 0 && stack.size == curRunCfgDepth + 1) ||
                (curStartCfgDepth >= 0 && stack.size == curStartCfgDepth + 1)
            ) {
                cfgRawBuf.append(ch, start, length)
            }
            if (captureDepth >= 0 && stack.size == captureDepth + 1) {
                textBuf.append(ch, start, length)
            }
        }

        override fun endElement(uri: String?, localName: String?, qName: String?) {
            if (stack.isEmpty()) return
            val depth = stack.size - 1
            val upper = stack.removeAt(depth)

            val captured = if (captureDepth == depth) {
                captureDepth = -1
                textBuf.toString().also { textBuf.setLength(0) }
            } else null

            // Root/PT5 version
            if (depth == 1 && isActivity && upper == "VERSION") {
                if (captured != null) rootVersion = captured.trim()
                return
            }
            if (pt5Depth >= 0 && depth == pt5Depth + 1 && upper == "VERSION") {
                if (captured != null) pt5Version = captured.trim()
                return
            }

            // Instructions
            if (curPageDepth == depth) {
                val html = sanitizeInstructionHtml(pageBuf.toString(), instructionPixmaps)
                if (html.isNotBlank()) instructionPages.add(html)
                pageBuf.setLength(0)
                curPageDepth = -1
                return
            }
            if (curInstructionsDepth == depth) { curInstructionsDepth = -1; return }
            if (curActivityDepth == depth) { curActivityDepth = -1; return }

            // Shapes
            if (curShape != null && depth == curShapeDepth + 1 && captured != null) {
                val s = curShape!!
                val trimmed = captured.trim()
                when (upper) {
                    "X" -> s.x = trimmed.toFloatOrNull()
                    "Y" -> s.y = trimmed.toFloatOrNull()
                    "WIDTH" -> s.w = trimmed.toFloatOrNull()
                    "HEIGHT" -> s.h = trimmed.toFloatOrNull()
                    "STARTX" -> s.startX = trimmed.toFloatOrNull()
                    "STARTY" -> s.startY = trimmed.toFloatOrNull()
                    "ENDX" -> s.endX = trimmed.toFloatOrNull()
                    "ENDY" -> s.endY = trimmed.toFloatOrNull()
                    "COLOR" -> s.color = trimmed.takeIf { it.isNotEmpty() }
                    "OUTLINECOLOR" -> s.outlineColor = trimmed.takeIf { it.isNotEmpty() }
                    "FILLCOLOR" -> s.fillColor = trimmed.takeIf { it.isNotEmpty() }
                }
                return
            }
            if (curShapeDepth == depth) {
                curShape?.let(::emitShape)
                curShape = null
                curShapeDepth = -1
                return
            }
            if (shapesContainerDepth == depth) {
                shapesContainerDepth = -1
                shapesKind = null
                return
            }

            // Notes
            if (curNote != null && depth == curNoteDepth + 1 && captured != null) {
                val n = curNote!!
                val trimmed = captured.trim()
                when (upper) {
                    "X" -> n.x = trimmed.toFloatOrNull()
                    "Y" -> n.y = trimmed.toFloatOrNull()
                    "TEXT" -> n.text = trimmed
                }
                return
            }
            if (curNoteDepth == depth) {
                curNote?.let { n ->
                    val x = n.x
                    val y = n.y
                    if (x != null && y != null) {
                        val clean = stripNoteHtml(n.text.orEmpty())
                        if (clean.isNotEmpty()) notes.add(PtNote(x, y, clean))
                    }
                }
                curNote = null
                curNoteDepth = -1
                return
            }
            if (notesContainerDepth == depth) {
                notesContainerDepth = -1
                return
            }

            // Links
            if (curLink != null) {
                if (curCableDepth >= 0 && depth == curCableDepth + 1 && captured != null) {
                    val l = curLink!!
                    val t = captured.trim()
                    when (upper) {
                        "FROM" -> l.cFrom = t
                        "FROM_SAVE_REF_ID" -> l.cFromSaveRef = t
                        "FROM_DEVICE_MEM_LOC" -> l.cFromMemLoc = t
                        "TO" -> l.cTo = t
                        "TO_SAVE_REF_ID" -> l.cToSaveRef = t
                        "TO_DEVICE_MEM_LOC" -> l.cToMemLoc = t
                        "PORT" -> l.cPorts.add(t)
                        "FROM_PORT" -> l.cFromPort = t
                        "TO_PORT" -> l.cToPort = t
                        "TYPE" -> l.cType = t
                        "FUNCTIONAL" -> l.cFunctional = t
                        "DCEDEV" -> l.cDceDev = t
                        "DCE_DEV" -> l.cDceDevAlt = t
                        "DCEPORT" -> l.cDcePort = t
                    }
                    return
                }
                if (depth == curLinkDepth + 1 && depth != curCableDepth && captured != null) {
                    val l = curLink!!
                    val t = captured.trim()
                    when (upper) {
                        "FROM" -> l.lFrom = t
                        "FROM_SAVE_REF_ID" -> l.lFromSaveRef = t
                        "FROM_DEVICE_MEM_LOC" -> l.lFromMemLoc = t
                        "TO" -> l.lTo = t
                        "TO_SAVE_REF_ID" -> l.lToSaveRef = t
                        "TO_DEVICE_MEM_LOC" -> l.lToMemLoc = t
                        "FROM_PORT" -> l.lFromPort = t
                        "TO_PORT" -> l.lToPort = t
                        "TYPE" -> l.lType = t
                    }
                    return
                }
                if (curCableDepth == depth) curCableDepth = -1
                if (curLinkDepth == depth) {
                    curLink?.let { if (it.hasCable) rawLinks.add(it) }
                    curLink = null
                    curLinkDepth = -1
                    return
                }
            }

            // Devices
            val dev = curDevice
            if (dev != null) {
                if (readingCfgLine && upper == "LINE") {
                    readingCfgLine = false
                    val line = cfgLineBuf.toString().trimEnd('\r', '\n')
                    cfgLineBuf.setLength(0)
                    when {
                        curRunCfgDepth >= 0 && depth == curRunCfgDepth + 1 -> dev.runCfgLines.add(line)
                        curStartCfgDepth >= 0 && depth == curStartCfgDepth + 1 -> dev.startCfgLines.add(line)
                    }
                    return
                }

                if (curRunCfgDepth == depth) {
                    if (dev.runCfgLines.isEmpty()) {
                        dev.runCfgFallback = cfgRawBuf.toString()
                    }
                    cfgRawBuf.setLength(0)
                    curRunCfgDepth = -1
                    return
                }
                if (curStartCfgDepth == depth) {
                    if (dev.startCfgLines.isEmpty()) {
                        dev.startCfgFallback = cfgRawBuf.toString()
                    }
                    cfgRawBuf.setLength(0)
                    curStartCfgDepth = -1
                    return
                }

                if (curPort != null) {
                    if (curIpv6AddrDepth >= 0) {
                        if (depth == curIpv6AddrDepth + 1 && captured != null) {
                            val t = captured.trim()
                            when (upper) {
                                "ADDRESS" -> if (t.isNotEmpty() && t != "::") curIpv6AddrStr = t
                                "PREFIX", "PREFIX_LEN", "PREFIX_LENGTH" -> curIpv6AddrPrefix = t.toIntOrNull()
                            }
                            return
                        }
                        if (depth == curIpv6AddrDepth) {
                            curIpv6AddrStr?.let { curPort!!.addNestedIpv6(it, curIpv6AddrPrefix) }
                            curIpv6AddrDepth = -1
                            curIpv6AddrStr = null
                            curIpv6AddrPrefix = null
                            return
                        }
                    }
                    if (curIpv6AddressesDepth == depth) {
                        curIpv6AddressesDepth = -1
                        return
                    }
                    if (depth == curPortDepth + 1 && captured != null) {
                        val p = curPort!!
                        val t = captured.trim()
                        when (upper) {
                            "TYPE" -> {
                                p.type = t
                                if (isWirelessTypeToken(t)) dev.hasWirelessPort = true
                            }
                            "POWER" -> p.power = t.equals("true", true)
                            "MACADDRESS" -> p.mac = t.takeIf { it.isNotEmpty() }
                            "IP", "LEASE_IP", "DHCP_IP", "IP_ADDRESS", "ADDRESS" -> p.ipCandidates[upper] = t
                            "SUBNET", "LEASE_SUBNET", "LEASE_MASK", "MASK" -> p.subnetCandidates[upper] = t
                            "PORT_GATEWAY" -> p.portGateway = t.takeIf { it.isNotEmpty() }
                            "PORT_DNS" -> p.portDns = t.takeIf { it.isNotEmpty() }
                            "PORT_DHCP_ENABLE" -> p.dhcpEnabled = t.equals("true", true)
                            "DESCRIPTION" -> p.description = t.takeIf { it.isNotEmpty() }
                            else -> if (upper.startsWith("IPV6_") && t.isNotEmpty()) p.ipv6Tags[upper] = t
                        }
                        if (upper in WR_LAN_MASK_TAGS && dev.wrLanMask == null && isValidIpv4NonZero(t)) {
                            dev.wrLanMask = t
                        }
                        return
                    }
                    if (curPortDepth == depth) {
                        dev.xmlPorts.add(curPort!!.build())
                        curPort = null
                        curPortDepth = -1
                        curIpv6AddressesDepth = -1
                        curIpv6AddrDepth = -1
                        curIpv6AddrStr = null
                        curIpv6AddrPrefix = null
                        return
                    }
                }

                if (curVlan != null) {
                    if (depth == curVlanDepth + 1 && captured != null) {
                        val t = captured.trim()
                        when (upper) {
                            "NUMBER" -> if (curVlan!!.id == null) curVlan!!.id = t.toIntOrNull()
                            "NAME" -> if (curVlan!!.name == null) curVlan!!.name = t.takeIf { it.isNotBlank() }
                        }
                        return
                    }
                    if (curVlanDepth == depth) {
                        val id = curVlan!!.id
                        val name = curVlan!!.name
                        if (id != null && !name.isNullOrBlank()) dev.vlans.add(id to name)
                        curVlan = null
                        curVlanDepth = -1
                        return
                    }
                }

                if (curVlansDepth == depth) { curVlansDepth = -1; return }
                if (curWlanConfigDepth >= 0 && depth == curWlanConfigDepth + 1 && captured != null) {
                    val t = captured.trim()
                    when (upper) {
                        "SSID" -> if (t.isNotEmpty()) {
                            curWlanSsid = t
                            dev.ssids.add(t)
                        }
                        "VLAN", "VLAN_ID", "VLANID" -> curWlanVlan = t.toIntOrNull()
                    }
                    return
                }
                if (curWlanConfigDepth == depth) {
                    val ssid = curWlanSsid
                    if (!ssid.isNullOrBlank()) {
                        dev.wlcWlans.add(PtWlcWlan(ssid = ssid, vlanId = (curWlanVlan ?: 0).coerceAtLeast(0)))
                    }
                    curWlanConfigDepth = -1
                    curWlanSsid = null
                    curWlanVlan = null
                    return
                }
                if (curWlansDepth == depth) { curWlansDepth = -1; return }
                if (curCapwapAcDepth == depth) { curCapwapAcDepth = -1; return }
                if (curDnsClientDepth >= 0 && depth == curDnsClientDepth + 1 && upper == "SERVER_IP" && captured != null) {
                    dev.engineDns = captured.trim().takeIf { it.isNotEmpty() }
                    return
                }
                if (curDnsClientDepth == depth) { curDnsClientDepth = -1; return }
                if (curModuleDepth == depth) { curModuleDepth = -1; return }

                if (curWsLogicalDepth >= 0 && depth == curWsLogicalDepth + 1 && captured != null) {
                    val t = captured.trim()
                    when (upper) {
                        "X" -> dev.logicalX = t.toFloatOrNull()
                        "Y" -> dev.logicalY = t.toFloatOrNull()
                        "MEM_ADDR" -> if (t.isNotEmpty()) dev.memAddrs.add(t)
                    }
                    return
                }
                if (curWsLogicalDepth == depth) { curWsLogicalDepth = -1; return }
                if (curWsDepth >= 0 && depth == curWsDepth + 1 && captured != null) {
                    val t = captured.trim()
                    when (upper) {
                        "X" -> dev.wsX = t.toFloatOrNull()
                        "Y" -> dev.wsY = t.toFloatOrNull()
                    }
                    return
                }
                if (curWsDepth == depth) { curWsDepth = -1; return }

                if (curEngineDepth >= 0 && depth > curEngineDepth && captured != null) {
                    val t = captured.trim()
                    if (depth == curEngineDepth + 1) {
                        when (upper) {
                            "NAME" -> if (dev.name == null) dev.name = t
                            "TYPE" -> if (dev.rawType == null) dev.rawType = t
                            "MODEL" -> if (dev.engineModel == null) dev.engineModel = t.takeIf { it.isNotEmpty() }
                            "POWER" -> dev.power = !t.equals("false", true)
                            "GATEWAY" -> dev.engineGateway = t.takeIf { it.isNotEmpty() }
                            "SAVE_REF_ID" -> if (t.isNotEmpty()) dev.saveRefIds.add(t)
                            "MEM_ADDR" -> if (t.isNotEmpty()) dev.memAddrs.add(t)
                        }
                    }
                    if (upper == "TYPE" && isWirelessTypeToken(t)) {
                        dev.hasWirelessPort = true
                    }
                    if (upper == "SSID" && t.isNotEmpty()) {
                        dev.ssids.add(t)
                    }
                    if (dev.wrLanIp == null && upper in WR_LAN_IP_TAGS && isValidIpv4NonZero(t)) {
                        dev.wrLanIp = t
                    }
                    if (dev.wrDhcpStartIp == null && upper in WR_DHCP_START_IP_TAGS && isValidIpv4NonZero(t)) {
                        dev.wrDhcpStartIp = t
                    }
                    if (dev.wrLanMaskSpecific == null && upper in WR_LAN_MASK_SPECIFIC_TAGS && isValidIpv4NonZero(t)) {
                        dev.wrLanMaskSpecific = t
                    } else if (dev.wrLanMask == null && upper in WR_LAN_MASK_TAGS && isValidIpv4NonZero(t)) {
                        dev.wrLanMask = t
                    }
                    if (dev.wrWanIp == null && upper in WR_WAN_IP_TAGS && isValidIpv4NonZero(t)) {
                        dev.wrWanIp = t
                    }
                    if (dev.wrWanMask == null && upper in WR_WAN_MASK_TAGS && isValidIpv4NonZero(t)) {
                        dev.wrWanMask = t
                    }
                    if (dev.wrWanGateway == null && upper in WR_WAN_GW_TAGS && isValidIpv4NonZero(t)) {
                        dev.wrWanGateway = t
                    }
                }
                if (curEngineDepth == depth) { curEngineDepth = -1; return }

                if (depth == curDeviceDepth + 1 && captured != null) {
                    val t = captured.trim()
                    when (upper) {
                        "SAVE_REF_ID", "DEV_REF_ID" -> if (t.isNotEmpty()) dev.saveRefIds.add(t)
                        "MEM_ADDR" -> if (t.isNotEmpty()) dev.memAddrs.add(t)
                    }
                    return
                }
                if (curDeviceDepth == depth) {
                    rawDevices.add(dev)
                    curDevice = null
                    curDeviceDepth = -1
                    curCapwapAcDepth = -1
                    curWlansDepth = -1
                    curWlanConfigDepth = -1
                    curWlanSsid = null
                    curWlanVlan = null
                    return
                }
            }

            if (devicesDepth == depth) { devicesDepth = -1; return }
            if (linksDepth == depth) { linksDepth = -1; return }
            if (networkDepth == depth) { networkDepth = -1; return }
            if (pt5Depth == depth) { pt5Depth = -1; return }
        }

        private fun emitShape(s: RawShape) {
            when (s.kind) {
                PtShapeKind.LINE -> {
                    val x1 = s.startX ?: return
                    val y1 = s.startY ?: return
                    val x2 = s.endX ?: return
                    val y2 = s.endY ?: return
                    if (x1 == x2 && y1 == y2) return
                    shapes.add(PtShape(PtShapeKind.LINE, x1, y1, x2, y2, strokeHex = s.color))
                }
                PtShapeKind.RECTANGLE -> {
                    val x = s.x ?: s.startX ?: return
                    val y = s.y ?: s.startY ?: return
                    val w = s.w ?: s.endX?.let { it - x } ?: return
                    val h = s.h ?: s.endY?.let { it - y } ?: return
                    shapes.add(PtShape(PtShapeKind.RECTANGLE, x, y, x + w, y + h, strokeHex = s.outlineColor, fillHex = s.fillColor))
                }
                PtShapeKind.ELLIPSE -> {
                    val x = s.x ?: return
                    val y = s.y ?: return
                    val w = s.w ?: return
                    val h = s.h ?: return
                    shapes.add(PtShape(PtShapeKind.ELLIPSE, x, y, x + w, y + h, strokeHex = s.outlineColor, fillHex = s.fillColor))
                }
                PtShapeKind.POLYGON -> Unit
            }
        }

        companion object {
            val NOTE_CHILD_TAGS = setOf("X", "Y", "TEXT")
            val SHAPE_CHILD_TAGS = setOf(
                "X", "Y", "WIDTH", "HEIGHT", "STARTX", "STARTY", "ENDX", "ENDY",
                "COLOR", "OUTLINECOLOR", "FILLCOLOR"
            )
            val PORT_CHILD_TAGS = setOf(
                "TYPE", "POWER", "MACADDRESS",
                "IP", "LEASE_IP", "DHCP_IP", "IP_ADDRESS", "ADDRESS",
                "SUBNET", "LEASE_SUBNET", "LEASE_MASK", "MASK",
                "PORT_GATEWAY", "PORT_DNS", "PORT_DHCP_ENABLE", "DESCRIPTION"
            )
            val LINK_CHILD_TAGS = setOf(
                "FROM", "FROM_SAVE_REF_ID", "FROM_DEVICE_MEM_LOC",
                "TO", "TO_SAVE_REF_ID", "TO_DEVICE_MEM_LOC",
                "FROM_PORT", "TO_PORT", "TYPE"
            )
            val CABLE_CHILD_TAGS = LINK_CHILD_TAGS + setOf("PORT", "FUNCTIONAL", "DCEDEV", "DCE_DEV", "DCEPORT")
            val WR_LAN_IP_TAGS = setOf(
                "LAN_IP", "LAN_IP_ADDRESS", "LAN_ADDRESS", "WIFI_LAN_IP",
                "ROUTER_IP", "ROUTER_IP_ADDRESS", "LOCAL_IP", "LOCAL_IP_ADDRESS", "DEFAULT_ROUTER"
            )
            val WR_DHCP_START_IP_TAGS = setOf("START_IP_ADDRESS", "START_IP", "DHCP_START_IP")
            val WR_LAN_MASK_SPECIFIC_TAGS = setOf("LAN_SUBNET", "LAN_MASK", "LAN_SUBNET_MASK")
            val WR_LAN_MASK_TAGS = setOf("SUBNET_MASK", "MASK")
            val WR_WAN_IP_TAGS = setOf("WAN_IP", "INTERNET_IP", "STATIC_IP", "EXTERNAL_IP")
            val WR_WAN_MASK_TAGS = setOf("WAN_SUBNET", "WAN_MASK", "INTERNET_SUBNET", "INTERNET_MASK", "STATIC_SUBNET", "STATIC_MASK")
            val WR_WAN_GW_TAGS = setOf("WAN_GATEWAY", "INTERNET_GATEWAY", "STATIC_GATEWAY", "DEFAULT_GATEWAY")
            private val IPV4_REGEX = Regex("^(\\d{1,3}\\.){3}\\d{1,3}$")

            private fun isValidIpv4NonZero(text: String): Boolean =
                text.count { it == '.' } == 3 && text != "0.0.0.0" && text.matches(IPV4_REGEX)

            private fun isWirelessTypeToken(raw: String): Boolean {
                val lower = raw.lowercase(Locale.ROOT)
                return lower.contains("wireless") ||
                    lower.contains("wifi") ||
                    lower.contains("wlan") ||
                    lower.contains("802.11") ||
                    lower.contains("wpc300") ||
                    lower.contains("wmp300") ||
                    lower.contains("linksys") ||
                    lower.contains("-1w") ||
                    lower.endsWith("1w")
            }
        }
    }

    private fun buildDevice(index: Int, raw: RawDevice, linkedPortNames: Set<String>): PtDevice {
        val name = raw.name?.takeIf { it.isNotEmpty() } ?: "Device-${index + 1}"
        val rawType = raw.rawType.orEmpty().ifEmpty { "Device" }
        val model = raw.typeModelAttr ?: raw.engineModel
        val category = classifyDevice(rawType, model)
        val power = raw.power ?: true

        val x = raw.logicalX ?: raw.wsX ?: ((index % 5) * 180f + 120f)
        val y = raw.logicalY ?: raw.wsY ?: ((index / 5) * 150f + 120f)

        val runCfg = (if (raw.runCfgLines.isNotEmpty()) raw.runCfgLines.joinToString("\n") else raw.runCfgFallback.orEmpty())
            .takeIf { it.isNotBlank() }
        val startCfg = (if (raw.startCfgLines.isNotEmpty()) raw.startCfgLines.joinToString("\n") else raw.startCfgFallback.orEmpty())
            .takeIf { it.isNotBlank() }

        val xmlPorts = raw.xmlPorts
        val engineGateway = raw.engineGateway
        val engineDns = raw.engineDns

        val effectiveCfg = runCfg ?: startCfg
        val parsedCfg = if (effectiveCfg != null) parseIosConfig(effectiveCfg) else null
        val baseInterfaces = buildInterfaces(category, parsedCfg, xmlPorts, linkedPortNames, engineGateway, engineDns)
        val resolvedWrMask = raw.wrLanMaskSpecific ?: raw.wrLanMask ?: "255.255.255.0"
        val resolvedWrLanIp = raw.wrLanIp ?: raw.wrDhcpStartIp?.let { inferGatewayFromDhcpStart(it, resolvedWrMask) }
        var interfaces = if (category == PtDeviceCategory.WIRELESS_ROUTER && resolvedWrLanIp != null) {
            val ip = resolvedWrLanIp
            if (baseInterfaces.any { it.ipAddress == ip }) {
                baseInterfaces
            } else {
                baseInterfaces + PtInterface(
                    name = "Vlan1",
                    ipAddress = ip,
                    subnetMask = resolvedWrMask,
                    adminUp = true,
                    switchportMode = PtSwitchportMode.ROUTED,
                    isSvi = true
                )
            }
        } else {
            baseInterfaces
        }

        val portGateway = xmlPorts.firstNotNullOfOrNull { it.portGateway }
        val portDns = xmlPorts.firstNotNullOfOrNull { it.portDns }
        val resolvedGateway = engineGateway ?: portGateway ?: parsedCfg?.defaultGateway
        val resolvedDns = engineDns ?: portDns

        var staticRoutes = parsedCfg?.staticRoutes.orEmpty()
        var hasNat = parsedCfg?.hasNat ?: false
        if (category == PtDeviceCategory.WIRELESS_ROUTER) {
            val wanPortName = linkedPortNames.firstOrNull {
                it.startsWith("Internet", ignoreCase = true) || it.startsWith("Wan", ignoreCase = true)
            } ?: "Internet"
            val wanIp = raw.wrWanIp
            if (wanIp != null && interfaces.none { it.ipAddress == wanIp }) {
                val existingWanIdx = interfaces.indexOfFirst { it.name.equals(wanPortName, ignoreCase = true) }
                interfaces = if (existingWanIdx >= 0) {
                    interfaces.mapIndexed { i, ifc ->
                        if (i == existingWanIdx && ifc.ipAddress.isNullOrBlank()) {
                            ifc.copy(ipAddress = wanIp, subnetMask = raw.wrWanMask ?: "255.255.255.0", switchportMode = PtSwitchportMode.ROUTED)
                        } else ifc
                    }
                } else {
                    interfaces + PtInterface(
                        name = wanPortName,
                        ipAddress = wanIp,
                        subnetMask = raw.wrWanMask ?: "255.255.255.0",
                        adminUp = true,
                        switchportMode = PtSwitchportMode.ROUTED
                    )
                }
            }
            val wanGw = raw.wrWanGateway ?: portGateway ?: engineGateway
            if (!wanGw.isNullOrBlank() && staticRoutes.none { it.destination == "0.0.0.0" && it.mask == "0.0.0.0" }) {
                staticRoutes = staticRoutes + PtStaticRoute("0.0.0.0", "0.0.0.0", wanGw, wanPortName)
            }
            if (wanIp != null || interfaces.any { it.name.startsWith("Internet", true) || it.name.startsWith("Wan", true) }) {
                hasNat = true
            }
        }

        val vlans = buildVlans(raw.vlans, parsedCfg)

        return PtDevice(
            index = index,
            name = name,
            rawType = rawType,
            model = model,
            category = category,
            isPoweredOn = power,
            x = x,
            y = y,
            interfaces = interfaces,
            vlans = vlans,
            gateway = if (category == PtDeviceCategory.WIRELESS_ROUTER) null else resolvedGateway,
            dnsServer = resolvedDns,
            runningConfig = runCfg?.trim('\n', '\r'),
            startupConfig = startCfg?.trim('\n', '\r'),
            staticRoutes = staticRoutes,
            hasIpRouting = parsedCfg?.hasIpRouting ?: (
                category == PtDeviceCategory.ROUTER || category == PtDeviceCategory.WIRELESS_ROUTER
            ),
            dynamicRoutingProtocols = parsedCfg?.dynamicRoutingProtocols.orEmpty(),
            hasNat = hasNat,
            wlcWlans = raw.wlcWlans.toList(),
            ssids = raw.ssids.toList()
        )
    }

    private data class XmlPortInfo(
        val type: String,
        val power: Boolean?,
        val mac: String?,
        val ip: String?,
        val subnet: String?,
        val portGateway: String?,
        val portDns: String?,
        val dhcpEnabled: Boolean,
        val description: String?,
        val ipv6Address: String? = null,
        val ipv6PrefixLength: Int? = null,
        val ipv6LinkLocal: String? = null,
        val ipv6Gateway: String? = null,
        val ipv6AutoConfig: Boolean = false
    )

    private data class ParsedIosConfig(
        val interfaces: List<PtInterface>,
        val staticRoutes: List<PtStaticRoute>,
        val hasIpRouting: Boolean,
        val dynamicRoutingProtocols: List<String>,
        val hasNat: Boolean,
        val defaultGateway: String?
    )

    /**
     * Produces an updated in-memory [PtDocument] reflecting all live CLI / AutoFix edits in [cli]
     * without touching the original `.pka`/`.pkt` file on disk.
     */
    fun applyCliToDocument(baseDoc: PtDocument, cli: PtCli): PtDocument {
        if (!cli.hasEdits()) return baseDoc
        val endHostCats = setOf(
            PtDeviceCategory.PC,
            PtDeviceCategory.LAPTOP,
            PtDeviceCategory.SERVER,
            PtDeviceCategory.PRINTER,
            PtDeviceCategory.IP_PHONE,
            PtDeviceCategory.TABLET,
            PtDeviceCategory.SMARTPHONE
        )
        val updatedDevices = baseDoc.devices.map { dev ->
            val edited = cli.net.devices.firstOrNull { it.name == dev.name } ?: return@map dev
            if (dev.category in endHostCats) {
                val updatedIfaces = if (dev.interfaces.isEmpty() && (!edited.ip.isNullOrBlank() || !edited.gw.isNullOrBlank())) {
                    listOf(
                        PtInterface(
                            name = "FastEthernet0",
                            ipAddress = edited.ip,
                            subnetMask = edited.mask,
                            adminUp = edited.power,
                            switchportMode = PtSwitchportMode.ROUTED,
                            dhcpEnabled = edited.dhcp,
                            gateway = edited.gw,
                            dnsServer = dev.dnsServer
                        )
                    )
                } else {
                    val targetIdx = dev.interfaces.indexOfFirst { !it.ipAddress.isNullOrBlank() }
                        .takeIf { it >= 0 } ?: 0
                    dev.interfaces.mapIndexed { idx, iface ->
                        if (idx == targetIdx) {
                            iface.copy(
                                ipAddress = edited.ip,
                                subnetMask = edited.mask,
                                gateway = edited.gw,
                                dhcpEnabled = edited.dhcp,
                                adminUp = edited.power
                            )
                        } else iface
                    }
                }
                dev.copy(
                    isPoweredOn = edited.power,
                    gateway = edited.gw,
                    interfaces = updatedIfaces,
                    startupConfig = cli.savedStartupFor(dev.name) ?: dev.startupConfig
                )
            } else {
                val cfgText = edited.config.joinToString("\n")
                val parsedCfg = parseIosConfig(cfgText)
                val existingByName = dev.interfaces.associateBy { it.name.lowercase() }
                val mergedIfaces = parsedCfg.interfaces.map { pIf ->
                    val existing = existingByName[pIf.name.lowercase()]
                    val defaultSwitchMode = if (
                        (dev.category == PtDeviceCategory.SWITCH || dev.category == PtDeviceCategory.MULTILAYER_SWITCH) &&
                        !pIf.isSvi && !pIf.isSubinterface && pIf.switchportMode == PtSwitchportMode.UNKNOWN && pIf.ipAddress == null
                    ) PtSwitchportMode.ACCESS else pIf.switchportMode
                    val defaultAccessVlan = if (defaultSwitchMode == PtSwitchportMode.ACCESS && pIf.accessVlan == null) 1 else pIf.accessVlan
                    val defaultNativeVlan = if (defaultSwitchMode == PtSwitchportMode.TRUNK && pIf.nativeVlan == null) 1 else pIf.nativeVlan
                    pIf.copy(
                        macAddress = pIf.macAddress ?: existing?.macAddress,
                        switchportMode = defaultSwitchMode,
                        accessVlan = defaultAccessVlan,
                        nativeVlan = defaultNativeVlan
                    )
                }
                val parsedNames = parsedCfg.interfaces.mapTo(mutableSetOf()) { it.name.lowercase() }
                val untouchedIfaces = dev.interfaces.filter {
                    val lower = it.name.lowercase()
                    lower !in parsedNames &&
                        !it.isSvi &&
                        !it.isSubinterface &&
                        !lower.startsWith("loopback") &&
                        !lower.startsWith("tunnel")
                }
                val finalIfaces = mergedIfaces + untouchedIfaces
                val combinedVlans = buildVlans(
                    xmlVlans = dev.vlans.map { it.id to it.name } + extractVlansFromConfig(edited.config),
                    parsedCfg = parsedCfg
                )
                dev.copy(
                    isPoweredOn = edited.power,
                    interfaces = finalIfaces,
                    vlans = combinedVlans,
                    gateway = parsedCfg.defaultGateway ?: dev.gateway,
                    runningConfig = cfgText.ifBlank { dev.runningConfig },
                    startupConfig = cli.savedStartupFor(dev.name) ?: dev.startupConfig,
                    staticRoutes = parsedCfg.staticRoutes,
                    hasIpRouting = parsedCfg.hasIpRouting || dev.category == PtDeviceCategory.ROUTER,
                    dynamicRoutingProtocols = parsedCfg.dynamicRoutingProtocols,
                    hasNat = parsedCfg.hasNat
                )
            }
        }
        val devIndexByName = updatedDevices.associate { it.name to it.index }
        val existingLinkKeys = baseDoc.links.flatMap { l ->
            val aName = updatedDevices.getOrNull(l.fromDeviceIndex)?.name ?: return@flatMap emptyList()
            val bName = updatedDevices.getOrNull(l.toDeviceIndex)?.name ?: return@flatMap emptyList()
            listOf(
                "$aName|${l.fromPort.lowercase()}|$bName|${l.toPort.lowercase()}",
                "$bName|${l.toPort.lowercase()}|$aName|${l.fromPort.lowercase()}"
            )
        }.toMutableSet()
        val extraLinks = mutableListOf<PtLink>()
        for (nl in cli.net.links) {
            val k = "${nl.a}|${nl.aPort.lowercase()}|${nl.b}|${nl.bPort.lowercase()}"
            if (k in existingLinkKeys) continue
            val fromIdx = devIndexByName[nl.a] ?: continue
            val toIdx = devIndexByName[nl.b] ?: continue
            val fromCat = updatedDevices[fromIdx].category
            val toCat = updatedDevices[toIdx].category
            val isWireless = nl.aPort.contains("wireless", true) || nl.bPort.contains("wireless", true) ||
                nl.aPort.contains("wifi", true) || nl.bPort.contains("wifi", true)
            val isSerial = nl.aPort.startsWith("Serial", true) || nl.bPort.startsWith("Serial", true)
            val cableType = when {
                isWireless -> PtCableType.WIRELESS
                isSerial -> PtCableType.SERIAL
                fromCat == toCat -> PtCableType.CROSSOVER
                (fromCat == PtDeviceCategory.ROUTER && toCat in endHostCats) ||
                    (toCat == PtDeviceCategory.ROUTER && fromCat in endHostCats) -> PtCableType.CROSSOVER
                else -> PtCableType.STRAIGHT_THROUGH
            }
            extraLinks.add(
                PtLink(
                    index = baseDoc.links.size + extraLinks.size,
                    fromDeviceIndex = fromIdx,
                    fromPort = nl.aPort,
                    toDeviceIndex = toIdx,
                    toPort = nl.bPort,
                    cableType = cableType,
                    functional = true
                )
            )
            existingLinkKeys.add(k)
            existingLinkKeys.add("${nl.b}|${nl.bPort.lowercase()}|${nl.a}|${nl.aPort.lowercase()}")
        }
        return baseDoc.copy(
            devices = updatedDevices,
            links = if (extraLinks.isEmpty()) baseDoc.links else baseDoc.links + extraLinks
        )
    }

    private fun extractVlansFromConfig(lines: List<String>): List<Pair<Int, String>> {
        val out = mutableListOf<Pair<Int, String>>()
        var curVlan: Int? = null
        var curName: String? = null
        fun flush() {
            val id = curVlan ?: return
            out.add(id to (curName ?: "VLAN%04d".format(id)))
            curVlan = null
            curName = null
        }
        for (raw in lines) {
            val t = raw.trim()
            if (t.startsWith("vlan ", ignoreCase = true) && !raw.startsWith(" ")) {
                flush()
                curVlan = t.substringAfter(" ").trim().toIntOrNull()
            } else if (curVlan != null && raw.startsWith(" ")) {
                if (t.startsWith("name ", ignoreCase = true)) {
                    curName = t.substringAfter(" ").trim().ifEmpty { null }
                }
            } else if (t == "!" || !raw.startsWith(" ")) {
                flush()
            }
        }
        flush()
        return out
    }

    private fun parseIosConfig(cfg: String): ParsedIosConfig {
        val interfaces = mutableListOf<PtInterface>()
        val staticRoutes = mutableListOf<PtStaticRoute>()
        val dynamicProtocols = linkedSetOf<String>()
        var hasIpRouting = false
        var hasNat = false
        var defaultGateway: String? = null

        var curName: String? = null
        var curIp: String? = null
        var curMask: String? = null
        var curShutdown = false
        var curMode = PtSwitchportMode.UNKNOWN
        var curAccessVlan: Int? = null
        var curNativeVlan: Int? = null
        var curVoiceVlan: Int? = null
        var curAllowedVlans: MutableSet<Int>? = null
        var curDot1Q: Int? = null
        var curDhcp = false
        var curDesc: String? = null
        var curNat = false
        val curAcls = mutableListOf<String>()

        fun flushInterface() {
            val name = curName ?: return
            val isSvi = name.startsWith("Vlan", ignoreCase = true)
            val isSub = name.contains('.')
            val parent = if (isSub) name.substringBefore('.') else null
            val resolvedMode = when {
                curMode != PtSwitchportMode.UNKNOWN -> curMode
                isSub || isSvi -> PtSwitchportMode.ROUTED
                curIp != null -> PtSwitchportMode.ROUTED
                else -> PtSwitchportMode.UNKNOWN
            }
            interfaces.add(
                PtInterface(
                    name = name,
                    ipAddress = curIp,
                    subnetMask = curMask,
                    adminUp = !curShutdown,
                    switchportMode = resolvedMode,
                    accessVlan = curAccessVlan,
                    nativeVlan = curNativeVlan,
                    allowedVlans = curAllowedVlans?.toSet(),
                    encapsulationDot1Q = curDot1Q,
                    dhcpEnabled = curDhcp,
                    appliedAcls = curAcls.toList(),
                    hasNat = curNat,
                    description = curDesc,
                    isSvi = isSvi,
                    isSubinterface = isSub,
                    parentInterfaceName = parent,
                    voiceVlan = curVoiceVlan
                )
            )
            curName = null
            curIp = null
            curMask = null
            curShutdown = false
            curMode = PtSwitchportMode.UNKNOWN
            curAccessVlan = null
            curNativeVlan = null
            curVoiceVlan = null
            curAllowedVlans = null
            curDot1Q = null
            curDhcp = false
            curDesc = null
            curNat = false
            curAcls.clear()
        }

        for (rawLine in cfg.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line == "!") {
                if (line == "!") flushInterface()
                continue
            }
            if (line.startsWith("interface ", ignoreCase = true)) {
                flushInterface()
                curName = line.substringAfter("interface ").trim()
                continue
            }
            if (curName != null && rawLine.startsWith(" ")) {
                when {
                    line.equals("shutdown", ignoreCase = true) -> curShutdown = true
                    line.equals("no shutdown", ignoreCase = true) -> curShutdown = false
                    line.startsWith("ip address dhcp", ignoreCase = true) -> curDhcp = true
                    line.startsWith("ip address ", ignoreCase = true) -> {
                        val parts = line.split(Regex("\\s+"))
                        if (parts.size >= 4) {
                            curIp = parts[2]
                            curMask = parts[3]
                        }
                    }
                    line.equals("no switchport", ignoreCase = true) -> curMode = PtSwitchportMode.ROUTED
                    line.equals("switchport mode access", ignoreCase = true) -> curMode = PtSwitchportMode.ACCESS
                    line.equals("switchport mode trunk", ignoreCase = true) -> curMode = PtSwitchportMode.TRUNK
                    line.startsWith("switchport access vlan ", ignoreCase = true) -> {
                        curAccessVlan = line.substringAfter("vlan ").trim().toIntOrNull()
                        if (curMode == PtSwitchportMode.UNKNOWN) curMode = PtSwitchportMode.ACCESS
                    }
                    line.startsWith("switchport voice vlan ", ignoreCase = true) -> {
                        curVoiceVlan = line.substringAfter("vlan ").trim().toIntOrNull()
                    }
                    line.startsWith("switchport trunk native vlan ", ignoreCase = true) -> {
                        curNativeVlan = line.substringAfter("vlan ").trim().toIntOrNull()
                    }
                    line.startsWith("switchport trunk allowed vlan ", ignoreCase = true) -> {
                        val spec = line.substringAfter("vlan ").trim()
                        if (spec.startsWith("add ", ignoreCase = true)) {
                            val added = parseVlanList(spec.removePrefix("add ").trim())
                            if (curAllowedVlans == null) curAllowedVlans = linkedSetOf()
                            curAllowedVlans?.addAll(added)
                        } else if (spec.equals("all", ignoreCase = true)) {
                            curAllowedVlans = null
                        } else if (spec.equals("none", ignoreCase = true)) {
                            curAllowedVlans = linkedSetOf()
                        } else {
                            curAllowedVlans = parseVlanList(spec).toMutableSet()
                        }
                    }
                    line.startsWith("encapsulation dot1Q ", ignoreCase = true) -> {
                        val parts = line.split(Regex("\\s+"))
                        curDot1Q = parts.getOrNull(2)?.toIntOrNull()
                    }
                    line.startsWith("ip access-group ", ignoreCase = true) -> {
                        curAcls.add(line.removePrefix("ip access-group ").trim())
                    }
                    line.equals("ip nat inside", ignoreCase = true) ||
                        line.equals("ip nat outside", ignoreCase = true) -> {
                        curNat = true
                        hasNat = true
                    }
                    line.startsWith("description ", ignoreCase = true) -> {
                        curDesc = line.substringAfter("description ").trim()
                    }
                }
            } else {
                flushInterface()
                when {
                    line.equals("ip routing", ignoreCase = true) -> hasIpRouting = true
                    line.startsWith("ip default-gateway ", ignoreCase = true) -> {
                        defaultGateway = line.substringAfter("ip default-gateway ").trim().takeIf { it.isNotEmpty() }
                    }
                    line.startsWith("ip route ", ignoreCase = true) -> {
                        val parts = line.split(Regex("\\s+"))
                        if (parts.size >= 5) {
                            val target = parts[4]
                            val isIp = target.count { it == '.' } == 3 && target.firstOrNull()?.isDigit() == true
                            staticRoutes.add(
                                PtStaticRoute(
                                    destination = parts[2],
                                    mask = parts[3],
                                    nextHop = if (isIp) target else parts.getOrNull(5)?.takeIf { it.count { c -> c == '.' } == 3 },
                                    exitInterface = if (!isIp) target else null
                                )
                            )
                        }
                    }
                    line.startsWith("router ospf", ignoreCase = true) -> dynamicProtocols.add("OSPF")
                    line.startsWith("router eigrp", ignoreCase = true) -> dynamicProtocols.add("EIGRP")
                    line.startsWith("router rip", ignoreCase = true) -> dynamicProtocols.add("RIP")
                    line.startsWith("router bgp", ignoreCase = true) -> dynamicProtocols.add("BGP")
                    line.startsWith("router isis", ignoreCase = true) -> dynamicProtocols.add("IS-IS")
                    line.startsWith("ip nat ", ignoreCase = true) -> hasNat = true
                }
            }
        }
        flushInterface()

        return ParsedIosConfig(
            interfaces = interfaces,
            staticRoutes = staticRoutes,
            hasIpRouting = hasIpRouting,
            dynamicRoutingProtocols = dynamicProtocols.toList(),
            hasNat = hasNat,
            defaultGateway = defaultGateway
        )
    }

    private fun parseVlanList(spec: String): Set<Int> {
        val result = linkedSetOf<Int>()
        for (token in spec.split(',')) {
            val part = token.trim()
            if ('-' in part) {
                val bounds = part.split('-')
                val start = bounds.getOrNull(0)?.trim()?.toIntOrNull()
                val end = bounds.getOrNull(1)?.trim()?.toIntOrNull()
                if (start != null && end != null && start <= end && end - start <= 4096) {
                    for (v in start..end) result.add(v)
                }
            } else {
                part.toIntOrNull()?.let { result.add(it) }
            }
        }
        return result
    }

    private fun buildInterfaces(
        category: PtDeviceCategory,
        parsedCfg: ParsedIosConfig?,
        xmlPorts: List<XmlPortInfo>,
        linkedPortNames: Set<String>,
        engineGateway: String?,
        engineDns: String?
    ): List<PtInterface> {
        if (parsedCfg != null && parsedCfg.interfaces.isNotEmpty()) {
            val byIp = xmlPorts.filter { !it.ip.isNullOrBlank() }.associateBy { it.ip!! }
            var xmlIdx = 0
            return parsedCfg.interfaces.map { iface ->
                val matchedXml = iface.ipAddress?.let { byIp[it] }
                    ?: if (!iface.isSvi && !iface.isSubinterface && xmlIdx < xmlPorts.size) {
                        xmlPorts[xmlIdx++]
                    } else null
                val defaultSwitchMode = if (
                    (category == PtDeviceCategory.SWITCH || category == PtDeviceCategory.MULTILAYER_SWITCH) &&
                    !iface.isSvi && !iface.isSubinterface && iface.switchportMode == PtSwitchportMode.UNKNOWN && iface.ipAddress == null
                ) PtSwitchportMode.ACCESS else iface.switchportMode

                val defaultAccessVlan = if (defaultSwitchMode == PtSwitchportMode.ACCESS && iface.accessVlan == null) 1 else iface.accessVlan
                val defaultNativeVlan = if (defaultSwitchMode == PtSwitchportMode.TRUNK && iface.nativeVlan == null) 1 else iface.nativeVlan

                iface.copy(
                    macAddress = iface.macAddress ?: matchedXml?.mac,
                    switchportMode = defaultSwitchMode,
                    accessVlan = defaultAccessVlan,
                    nativeVlan = defaultNativeVlan,
                    ipv6Address = iface.ipv6Address ?: matchedXml?.ipv6Address,
                    ipv6PrefixLength = iface.ipv6PrefixLength ?: matchedXml?.ipv6PrefixLength,
                    ipv6LinkLocal = iface.ipv6LinkLocal ?: matchedXml?.ipv6LinkLocal,
                    ipv6Gateway = iface.ipv6Gateway ?: matchedXml?.ipv6Gateway,
                    ipv6AutoConfig = iface.ipv6AutoConfig || (matchedXml?.ipv6AutoConfig == true)
                )
            }
        }

        val remainingLinkNames = linkedPortNames.filterNot {
            it.equals("Console", true) || it.equals("RS 232", true)
        }.toMutableList()
        val counters = mutableMapOf<String, Int>()
        return xmlPorts.mapIndexed { idx, p ->
            val fallbackName = derivePortName(p.type, counters)
            val isVlanPort = fallbackName.startsWith("Vlan", ignoreCase = true)
            val isWirelessPort = p.type.contains("Wireless", true) || p.type.contains("Wifi", true) || p.type.contains("802.11", true)
            val isSerialPort = p.type.contains("Serial", true)
            val matchedLinkName = when {
                isVlanPort -> null
                isWirelessPort -> remainingLinkNames.firstOrNull {
                    it.contains("Wireless", true) || it.contains("Wlan", true) || it.contains("Wifi", true)
                }?.also { remainingLinkNames.remove(it) }
                isSerialPort -> remainingLinkNames.firstOrNull { it.contains("Serial", true) }
                    ?.also { remainingLinkNames.remove(it) }
                category == PtDeviceCategory.WIRELESS_ROUTER -> {
                    val hasIpAndMask = !p.ip.isNullOrBlank()
                    val wanCandidate = if (hasIpAndMask) {
                        remainingLinkNames.firstOrNull {
                            it.startsWith("Internet", true) || it.startsWith("Wan", true)
                        }
                    } else null
                    (wanCandidate ?: remainingLinkNames.firstOrNull {
                        !it.contains("Wireless", true) && !it.contains("Wlan", true) &&
                            !it.contains("Wifi", true) && !it.contains("Serial", true)
                    })?.also { remainingLinkNames.remove(it) }
                }
                else -> {
                    val candidate = remainingLinkNames.getOrNull(0)
                    if (candidate != null &&
                        !candidate.contains("Wireless", true) &&
                        !candidate.contains("Serial", true)
                    ) {
                        remainingLinkNames.removeAt(0)
                        candidate
                    } else {
                        remainingLinkNames.firstOrNull {
                            !it.contains("Wireless", true) && !it.contains("Serial", true)
                        }?.also { remainingLinkNames.remove(it) }
                    }
                }
            }
            val resolvedName = matchedLinkName ?: fallbackName
            val inferredDhcp = p.dhcpEnabled || (category == PtDeviceCategory.IP_PHONE && p.ip.isNullOrBlank())
            PtInterface(
                name = resolvedName,
                ipAddress = p.ip,
                subnetMask = p.subnet,
                macAddress = p.mac,
                adminUp = p.power,
                switchportMode = if (category == PtDeviceCategory.SWITCH) PtSwitchportMode.ACCESS else PtSwitchportMode.ROUTED,
                accessVlan = if (category == PtDeviceCategory.SWITCH) 1 else null,
                dhcpEnabled = inferredDhcp,
                gateway = p.portGateway ?: engineGateway,
                dnsServer = p.portDns ?: engineDns,
                description = p.description,
                isSvi = resolvedName.startsWith("Vlan", ignoreCase = true),
                ipv6Address = p.ipv6Address,
                ipv6PrefixLength = p.ipv6PrefixLength,
                ipv6LinkLocal = p.ipv6LinkLocal,
                ipv6Gateway = p.ipv6Gateway,
                ipv6AutoConfig = p.ipv6AutoConfig
            )
        }
    }

    private fun inferGatewayFromDhcpStart(startIp: String, maskStr: String): String {
        val ipParts = startIp.split('.').mapNotNull { it.toLongOrNull() }
        val maskParts = maskStr.split('.').mapNotNull { it.toLongOrNull() }
        if (ipParts.size == 4 && maskParts.size == 4) {
            val ipNum = ipParts.fold(0L) { acc, v -> (acc shl 8) or (v and 0xFFL) }
            val maskNum = maskParts.fold(0L) { acc, v -> (acc shl 8) or (v and 0xFFL) }
            if (maskNum != 0L && maskNum != 0xFFFFFFFFL) {
                val gwNum = ((ipNum and maskNum) + 1L) and 0xFFFFFFFFL
                return listOf(24, 16, 8, 0).joinToString(".") { ((gwNum shr it) and 0xFFL).toString() }
            }
        }
        return startIp.substringBeforeLast('.') + ".1"
    }

    private fun derivePortName(xmlType: String, counters: MutableMap<String, Int>): String {
        val prefix = when {
            xmlType.contains("Vlan", true) -> "Vlan"
            xmlType.contains("Management", true) -> "Management"
            xmlType.contains("TenGigabit", true) -> "TenGigabitEthernet"
            xmlType.contains("Gigabit", true) -> "GigabitEthernet"
            xmlType.contains("FastEthernet", true) -> "FastEthernet"
            xmlType.contains("Serial", true) -> "Serial"
            xmlType.contains("Fiber", true) -> "Fiber"
            xmlType.contains("Wireless", true) -> "Wireless"
            xmlType.contains("Bluetooth", true) -> "Bluetooth"
            xmlType.contains("Cellular", true) || xmlType.contains("LTE", true) || xmlType.contains("3G4G", true) || xmlType.contains("5G", true) -> "Cellular"
            xmlType.contains("Coaxial", true) -> "Coaxial"
            xmlType.contains("Usb", true) -> "USB"
            else -> "Ethernet"
        }
        val defaultStart = if (prefix == "Vlan") 1 else 0
        val num = counters.getOrDefault(prefix, defaultStart)
        counters[prefix] = num + 1
        return "$prefix$num"
    }

    private fun buildVlans(xmlVlans: List<Pair<Int, String>>, parsedCfg: ParsedIosConfig?): List<PtVlan> {
        val map = linkedMapOf<Int, String>()
        for ((id, name) in xmlVlans) {
            map[id] = name
        }
        parsedCfg?.interfaces?.forEach { iface ->
            iface.accessVlan?.let { map.putIfAbsent(it, "VLAN%04d".format(it)) }
            iface.encapsulationDot1Q?.let { map.putIfAbsent(it, "VLAN%04d".format(it)) }
            if (iface.isSvi) {
                iface.name.removePrefix("Vlan").toIntOrNull()?.let { map.putIfAbsent(it, "VLAN%04d".format(it)) }
            }
        }
        return map.entries.sortedBy { it.key }.map { PtVlan(it.key, it.value) }
    }

    private class DeviceRefMap(
        val deviceCount: Int,
        private val bySaveRefId: Map<String, Int>,
        private val byMemAddr: Map<String, Int>,
        private val byName: Map<String, Int>
    ) {
        fun resolve(raw: String?): Int? {
            val token = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val asInt = token.toIntOrNull()
            if (asInt != null && asInt in 0 until deviceCount) return asInt
            val lower = token.lowercase()
            return bySaveRefId[lower]
                ?: byMemAddr[lower]
                ?: byName[lower]
        }
    }

    private fun buildDeviceRefMap(rawDevices: List<RawDevice>): DeviceRefMap {
        val bySaveRefId = mutableMapOf<String, Int>()
        val byMemAddr = mutableMapOf<String, Int>()
        val byName = mutableMapOf<String, Int>()

        for ((idx, dev) in rawDevices.withIndex()) {
            for (ref in dev.saveRefIds) {
                val key = ref.trim().lowercase()
                if (key.isNotEmpty()) bySaveRefId.putIfAbsent(key, idx)
            }
            for (mem in dev.memAddrs) {
                val key = mem.trim().lowercase()
                if (key.isNotEmpty()) byMemAddr.putIfAbsent(key, idx)
            }
            dev.name?.trim()?.takeIf { it.isNotEmpty() }?.let {
                byName.putIfAbsent(it.lowercase(), idx)
            }
        }
        return DeviceRefMap(
            deviceCount = rawDevices.size,
            bySaveRefId = bySaveRefId,
            byMemAddr = byMemAddr,
            byName = byName
        )
    }

    private fun buildLink(index: Int, rl: RawLink, refMap: DeviceRefMap): PtLink? {
        val fromIdx = firstNonNullRef(
            refMap,
            rl.cFrom, rl.cFromSaveRef, rl.cFromMemLoc,
            rl.lFrom, rl.lFromSaveRef, rl.lFromMemLoc
        ) ?: return null

        val toIdx = firstNonNullRef(
            refMap,
            rl.cTo, rl.cToSaveRef, rl.cToMemLoc,
            rl.lTo, rl.lToSaveRef, rl.lToMemLoc
        ) ?: return null

        val fromPort = rl.cPorts.getOrNull(0)?.takeIf { it.isNotEmpty() }
            ?: rl.cFromPort?.takeIf { it.isNotEmpty() }
            ?: rl.lFromPort?.takeIf { it.isNotEmpty() }
            ?: "Port0"
        val toPort = rl.cPorts.getOrNull(1)?.takeIf { it.isNotEmpty() }
            ?: rl.cToPort?.takeIf { it.isNotEmpty() }
            ?: rl.lToPort?.takeIf { it.isNotEmpty() }
            ?: "Port0"
        val rawType = rl.cType ?: rl.lType.orEmpty()
        val functional = rl.cFunctional?.let { !it.equals("false", true) } ?: true
        val dceDev = firstNonNullRef(refMap, rl.cDceDev, rl.cDceDevAlt)
        val dcePort = rl.cDcePort?.takeIf { it.isNotEmpty() }

        val cableType = when {
            rawType.contains("RollOver", true) || fromPort.equals("Console", true) || toPort.equals("Console", true) ||
                fromPort.equals("RS 232", true) || toPort.equals("RS 232", true) -> PtCableType.CONSOLE
            rawType.contains("CrossOver", true) -> PtCableType.CROSSOVER
            rawType.contains("StraightThrough", true) -> PtCableType.STRAIGHT_THROUGH
            rawType.contains("Serial", true) || dceDev != null || fromPort.startsWith("Serial", true) -> PtCableType.SERIAL
            rawType.contains("Fiber", true) -> PtCableType.FIBER
            rawType.contains("Coaxial", true) -> PtCableType.COAXIAL
            rawType.contains("Phone", true) -> PtCableType.PHONE
            rawType.contains("Wireless", true) -> PtCableType.WIRELESS
            else -> PtCableType.OTHER
        }

        return PtLink(
            index = index,
            fromDeviceIndex = fromIdx,
            fromPort = fromPort,
            toDeviceIndex = toIdx,
            toPort = toPort,
            cableType = cableType,
            functional = functional,
            dceDeviceIndex = dceDev,
            dcePort = dcePort
        )
    }

    private fun firstNonNullRef(refMap: DeviceRefMap, vararg candidates: String?): Int? {
        for (c in candidates) {
            val resolved = refMap.resolve(c)
            if (resolved != null) return resolved
        }
        return null
    }

    private fun stripNoteHtml(raw: String): String {
        if (!raw.contains('<')) return raw.trim()
        return raw
            .replace(Regex("<style[^>]*>.*?</style>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)), "")
            .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("</(p|div|li|tr)>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("<[^>]+>"), "")
            .replace("&nbsp;", " ")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    internal fun sanitizeInstructionHtml(
        rawHtml: String,
        pixmaps: Map<String, String> = emptyMap()
    ): String {
        val trimmed = rawHtml.trim()
        if (trimmed.isEmpty()) return ""
        val noScripts = trimmed
            .replace(Regex("<script[^>]*>.*?</script>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)), "")
        val resolvedImages = Regex("<img\\b[^>]*>", RegexOption.IGNORE_CASE).replace(noScripts) { match ->
            val tag = match.value
            val srcMatch = Regex("""\bsrc\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE).find(tag)
            val rawSrc = srcMatch?.let { m ->
                m.groupValues[1].ifEmpty { m.groupValues[2].ifEmpty { m.groupValues[3] } }
            }?.trim().orEmpty()
            val altMatch = Regex("""\balt\s*=\s*(?:"([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE).find(tag)
            val altText = altMatch?.let { m -> m.groupValues[1].ifEmpty { m.groupValues[2] } }?.trim().orEmpty()

            if (rawSrc.startsWith("data:image/", ignoreCase = true)) {
                tag
            } else {
                val cleanedKey = rawSrc
                    .removePrefix("qrc:")
                    .removePrefix("file://")
                    .replace('\\', '/')
                    .trimStart('/')
                    .lowercase()
                val baseKey = cleanedKey.substringAfterLast('/')
                val mappedDataUri = pixmaps[rawSrc.lowercase()]
                    ?: pixmaps[cleanedKey]
                    ?: pixmaps[baseKey]
                when {
                    mappedDataUri != null && srcMatch != null -> {
                        tag.replaceRange(srcMatch.range, "src=\"$mappedDataUri\"")
                    }
                    rawSrc.startsWith("http://", ignoreCase = true) ||
                        rawSrc.startsWith("https://", ignoreCase = true) ||
                        rawSrc.isEmpty() -> {
                        val safeAlt = altText
                            .replace("&", "&amp;")
                            .replace("<", "&lt;")
                            .replace(">", "&gt;")
                        val label = if (safeAlt.isNotEmpty()) {
                            "Image unavailable offline: $safeAlt"
                        } else {
                            "External image unavailable in offline mode"
                        }
                        "<div style=\"display:inline-flex;align-items:center;gap:6px;padding:6px 10px;margin:4px 0;border:1px dashed #cbd5e1;border-radius:8px;background:#f8fafc;color:#64748b;font-size:12px;\">&#128247; $label</div>"
                    }
                    else -> tag
                }
            }
        }

        val responsiveHeadTags = "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">" +
            "<style>img{max-width:100% !important;height:auto !important;}table{max-width:100%;border-collapse:collapse;}body{word-wrap:break-word;overflow-wrap:anywhere;}</style>"

        return if (resolvedImages.contains("<html", ignoreCase = true)) {
            val headMatch = Regex("<head\\b[^>]*>", RegexOption.IGNORE_CASE).find(resolvedImages)
            if (headMatch != null) {
                resolvedImages.replaceRange(headMatch.range.last + 1, headMatch.range.last + 1, responsiveHeadTags)
            } else {
                val htmlMatch = Regex("<html\\b[^>]*>", RegexOption.IGNORE_CASE).find(resolvedImages)
                if (htmlMatch != null) {
                    resolvedImages.replaceRange(htmlMatch.range.last + 1, htmlMatch.range.last + 1, "<head>$responsiveHeadTags</head>")
                } else {
                    resolvedImages
                }
            }
        } else {
            "<html><head><meta charset=\"utf-8\">$responsiveHeadTags<style>body{font-family:sans-serif;font-size:15px;line-height:1.5;color:#14202B;padding:12px;}th,td{border:1px solid #cbd5e1;padding:6px;text-align:left;}</style></head><body>$resolvedImages</body></html>"
        }
    }

    private data class WirelessHint(
        val hasWirelessPort: Boolean,
        val ssids: Set<String>
    )

    private fun separateOverlappingDevices(devices: List<PtDevice>): List<PtDevice> {
        if (devices.size < 2) return devices
        val result = devices.toMutableList()
        val seenPositions = mutableListOf<Pair<Float, Float>>()
        for (i in result.indices) {
            val d = result[i]
            val clashes = seenPositions.count { (ox, oy) ->
                kotlin.math.abs(ox - d.x) < 10f && kotlin.math.abs(oy - d.y) < 10f
            }
            if (clashes > 0) {
                val angle = (clashes * 1.15)
                val radius = 58f + (clashes / 6) * 42f
                val nx = d.x + (kotlin.math.cos(angle) * radius).toFloat()
                val ny = d.y + (kotlin.math.sin(angle) * radius).toFloat()
                result[i] = d.copy(x = nx, y = ny)
                seenPositions.add(nx to ny)
            } else {
                seenPositions.add(d.x to d.y)
            }
        }
        return result
    }

    private fun synthesizeWirelessLinks(
        devices: List<PtDevice>,
        existingLinks: List<PtLink>,
        hints: List<WirelessHint>
    ): List<PtLink> {
        val hubs = devices.filter {
            it.category == PtDeviceCategory.WIRELESS_ROUTER || it.category == PtDeviceCategory.ACCESS_POINT
        }
        if (hubs.isEmpty()) return emptyList()

        val wiredDeviceIndices = mutableSetOf<Int>()
        for (l in existingLinks) {
            if (l.cableType != PtCableType.CONSOLE) {
                wiredDeviceIndices.add(l.fromDeviceIndex)
                wiredDeviceIndices.add(l.toDeviceIndex)
            }
        }

        val synthetic = mutableListOf<PtLink>()
        var nextIdx = (existingLinks.maxOfOrNull { it.index } ?: -1) + 1
        for (d in devices) {
            if (d.index in wiredDeviceIndices) continue
            if (d.category == PtDeviceCategory.WIRELESS_ROUTER || d.category == PtDeviceCategory.ACCESS_POINT || d.category == PtDeviceCategory.WLC) continue
            val hint = hints.getOrNull(d.index)
            val hasOnlyWirelessIfaces = d.interfaces.isNotEmpty() && d.interfaces.all {
                it.name.contains("wireless", ignoreCase = true) ||
                    it.name.contains("wlan", ignoreCase = true) ||
                    it.name.contains("wifi", ignoreCase = true)
            }
            val isUnlinkedLaptopWithRadio = d.category == PtDeviceCategory.LAPTOP &&
                (hint?.hasWirelessPort == true || hasOnlyWirelessIfaces || d.interfaces.isEmpty())
            val isWirelessClient = (hint?.hasWirelessPort == true) ||
                hasOnlyWirelessIfaces ||
                isUnlinkedLaptopWithRadio ||
                d.category == PtDeviceCategory.TABLET ||
                d.category == PtDeviceCategory.SMARTPHONE ||
                d.rawType.contains("wireless", ignoreCase = true)
            if (!isWirelessClient) continue

            val targetHub = if (hint != null && hint.ssids.isNotEmpty()) {
                // Several access points can share one SSID: join the nearest of them
                hubs.filter { hub ->
                    val hubSsids = hints.getOrNull(hub.index)?.ssids.orEmpty()
                    hubSsids.any { hs -> hint.ssids.any { cs -> cs.equals(hs, ignoreCase = true) } }
                }.minByOrNull { hub ->
                    val dx = hub.x - d.x
                    val dy = hub.y - d.y
                    dx * dx + dy * dy
                }
            } else {
                null
            } ?: hubs.minByOrNull { hub ->
                val dx = hub.x - d.x
                val dy = hub.y - d.y
                dx * dx + dy * dy
            } ?: continue

            synthetic.add(
                PtLink(
                    index = nextIdx++,
                    fromDeviceIndex = d.index,
                    fromPort = "Wireless0",
                    toDeviceIndex = targetHub.index,
                    toPort = "Wireless",
                    cableType = PtCableType.WIRELESS,
                    functional = d.isPoweredOn && targetHub.isPoweredOn
                )
            )
        }
        return synthetic
    }

    private fun classifyDevice(rawType: String, model: String?): PtDeviceCategory {
        val t = rawType.lowercase()
        val m = model.orEmpty().lowercase()
        return when {
            t.contains("power distribution") || t.contains("powerdistribution") ||
                m.contains("power distribution") || m.contains("powerdistribution") || t == "pdu" -> PtDeviceCategory.POWER_PDU
            t.contains("patch panel") || t.contains("patchpanel") ||
                m.contains("patch panel") || m.contains("patchpanel") -> PtDeviceCategory.PATCH_PANEL
            t.contains("wall mount") || t.contains("wallmount") ||
                m.contains("wall mount") || m.contains("wallmount") -> PtDeviceCategory.WALL_MOUNT
            m.contains("3560") || m.contains("3650") || t.contains("multilayer") -> PtDeviceCategory.MULTILAYER_SWITCH
            t.contains("firewall") || t.contains("asa") || m.contains("asa") || t.contains("firepower") ||
                t.contains("ftd") || m.contains("ftd") || m.contains("pix") ||
                m.contains("5506") || m.contains("5505") || m.contains("5510") || m.contains("5525") ||
                m.contains("5540") || m.contains("5555") -> PtDeviceCategory.FIREWALL
            t.contains("tablet") || m.contains("tablet") -> PtDeviceCategory.TABLET
            t.contains("smartphone") || t.contains("pda") || m.contains("smartphone") || m.contains("pda") -> PtDeviceCategory.SMARTPHONE
            t.contains("home gateway") || t.contains("homegateway") || m.contains("dlc100") ||
                t.contains("network controller") || t.contains("networkcontroller") ||
                t.contains("sdn controller") || t.contains("sdncontroller") ||
                m.contains("dnac") || t.contains("meraki server") -> PtDeviceCategory.CONTROLLER
            (t.contains("wireless") && t.contains("router")) || t.contains("home router") ||
                t.contains("homerouter") || m.contains("wrt") ||
                m.contains("homerouter") || m.contains("home router") || m.contains("home-router") -> PtDeviceCategory.WIRELESS_ROUTER
            m.contains("wlc") || t.contains("wlc") || (t.contains("wireless") && t.contains("controller")) ||
                m.contains("3504") || m.contains("2504") || m.contains("5508") || m.contains("5520") || m.contains("9800") -> PtDeviceCategory.WLC
            t.contains("laptop") || m.contains("laptop") -> PtDeviceCategory.LAPTOP
            t.contains("accesspoint") || t.contains("access point") || m == "ap-pt" || m.startsWith("ap-") ||
                m.contains("3702") || m == "lap" || m.startsWith("lap-") || m.contains("air-lap") ||
                m.contains("lwap") || t == "ap" || t.startsWith("ap-") || t.startsWith("ap ") || t.startsWith("ap_") -> PtDeviceCategory.ACCESS_POINT
            t.contains("cell tower") || t.contains("celltower") ||
                t.contains("central office") || t.contains("centralofficeserver") -> PtDeviceCategory.CELL_TOWER
            t.contains("media converter") || t.contains("mediaconverter") ||
                t.contains("coaxial splitter") || t.contains("coaxialsplitter") ||
                t.contains("splitter") || m.contains("media converter") -> PtDeviceCategory.MEDIA_CONVERTER
            t.contains("modem") || m.contains("modem") -> PtDeviceCategory.MODEM
            t.contains("phone") || m.contains("phone") || t.contains("voip") || m.contains("voip") ||
                m.contains("7960") || m.contains("8861") || m.contains("ipcommunicator") -> PtDeviceCategory.IP_PHONE
            t.contains("router") -> PtDeviceCategory.ROUTER
            t.contains("switch") || t.contains("bridge") -> PtDeviceCategory.SWITCH
            t.contains("server") -> PtDeviceCategory.SERVER
            t == "pc" || m.startsWith("pc") || t.contains("wireless end device") || t.contains("wirelessenddevice") -> PtDeviceCategory.PC
            t.contains("cloud") || t.contains("wan") -> PtDeviceCategory.CLOUD
            t.contains("hub") || t.contains("repeater") -> PtDeviceCategory.HUB
            t.contains("printer") -> PtDeviceCategory.PRINTER
            t == "tv" || t.contains("smart tv") || t.contains("smarttv") || m.startsWith("tv") -> PtDeviceCategory.TV
            t.contains("webcam") || t.contains("camera") || m.contains("webcam") || m.contains("camera") -> PtDeviceCategory.CAMERA
            t.contains("iot") || m.contains("mcu-pt") || m.contains("sbc-pt") || m.contains("iot") ||
                t.contains("sensor") || t.contains("thermostat") || t.contains("actuator") ||
                t.contains("smart lamp") || t.contains("solar panel") || t.contains("wind turbine") ||
                t.contains("power meter") || t.contains("motion detector") || t.contains("smoke detector") ||
                t.contains("siren") || t.contains("water drain") || t.contains("rfid") || t.contains("plc") -> PtDeviceCategory.IOT
            else -> PtDeviceCategory.OTHER
        }
    }
}
