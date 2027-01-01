package com.example.packettracer

enum class PtDeviceCategory(val displayLabel: String) {
    ROUTER("Router"),
    SWITCH("Switch"),
    MULTILAYER_SWITCH("L3 Switch"),
    PC("PC"),
    LAPTOP("Laptop"),
    SERVER("Server"),
    WIRELESS_ROUTER("Wireless Router"),
    ACCESS_POINT("Access Point"),
    WLC("WLC"),
    CLOUD("Cloud"),
    HUB("Hub"),
    FIREWALL("Firewall"),
    PRINTER("Printer"),
    IP_PHONE("IP Phone"),
    TABLET("Tablet"),
    SMARTPHONE("Smartphone"),
    MODEM("Modem"),
    OTHER("Device")
}

enum class PtSwitchportMode {
    ACCESS,
    TRUNK,
    ROUTED,
    UNKNOWN
}

enum class PtCableType(val label: String) {
    STRAIGHT_THROUGH("Copper Straight-Through"),
    CROSSOVER("Copper Cross-Over"),
    SERIAL("Serial DCE/DTE"),
    FIBER("Fiber"),
    CONSOLE("Console (Rollover)"),
    COAXIAL("Coaxial"),
    PHONE("Phone"),
    WIRELESS("Wireless"),
    OTHER("Cable")
}

data class PtInterface(
    val name: String,
    val ipAddress: String? = null,
    val subnetMask: String? = null,
    val macAddress: String? = null,
    val adminUp: Boolean? = null, // null = not saved / unknown
    val switchportMode: PtSwitchportMode = PtSwitchportMode.UNKNOWN,
    val accessVlan: Int? = null,
    val nativeVlan: Int? = null,
    val allowedVlans: Set<Int>? = null, // null = all / not restricted
    val encapsulationDot1Q: Int? = null,
    val dhcpEnabled: Boolean = false,
    val gateway: String? = null,
    val dnsServer: String? = null,
    val appliedAcls: List<String> = emptyList(),
    val hasNat: Boolean = false,
    val description: String? = null,
    val isSvi: Boolean = false,
    val isSubinterface: Boolean = false,
    val parentInterfaceName: String? = null,
    val voiceVlan: Int? = null
)

data class PtVlan(
    val id: Int,
    val name: String
)

data class PtStaticRoute(
    val destination: String,
    val mask: String,
    val nextHop: String?,
    val exitInterface: String?
)

data class PtDevice(
    val index: Int,
    val name: String,
    val rawType: String,
    val model: String?,
    val category: PtDeviceCategory,
    val isPoweredOn: Boolean,
    val x: Float,
    val y: Float,
    val interfaces: List<PtInterface>,
    val vlans: List<PtVlan>,
    val gateway: String?,
    val dnsServer: String?,
    val runningConfig: String?,
    val startupConfig: String?,
    val staticRoutes: List<PtStaticRoute>,
    val hasIpRouting: Boolean,
    val dynamicRoutingProtocols: List<String>,
    val hasNat: Boolean
)

data class PtLink(
    val index: Int,
    val fromDeviceIndex: Int,
    val fromPort: String,
    val toDeviceIndex: Int,
    val toPort: String,
    val cableType: PtCableType,
    val functional: Boolean,
    val dceDeviceIndex: Int? = null,
    val dcePort: String? = null
)

data class PtNote(
    val x: Float,
    val y: Float,
    val text: String
)

enum class PtShapeKind { LINE, RECTANGLE, ELLIPSE, POLYGON }

data class PtShape(
    val kind: PtShapeKind,
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val points: List<Pair<Float, Float>> = emptyList(),
    val strokeHex: String? = null,
    val fillHex: String? = null
)

data class PtDocument(
    val fileName: String,
    val ptVersion: String?,
    val isActivity: Boolean,
    val sanitizedXml: String,
    val sanitizedXmlTotalChars: Int = sanitizedXml.length,
    val pipelineUsed: String,
    val rawByteCount: Int,
    val rawXmlCharCount: Int,
    val strippedSections: List<String>,
    val devices: List<PtDevice>,
    val links: List<PtLink>,
    val notes: List<PtNote>,
    val shapes: List<PtShape>,
    val instructionPages: List<String>,
    val sourcePath: String? = null
) {
    fun abbreviatedPort(portName: String): String {
        val lower = portName.lowercase()
        return when {
            lower.startsWith("gigabitethernet") -> "Gi" + portName.substring(15)
            lower.startsWith("fastethernet") -> "Fa" + portName.substring(12)
            lower.startsWith("tengigabitethernet") -> "Te" + portName.substring(18)
            lower.startsWith("ethernet") -> "Eth" + portName.substring(8)
            lower.startsWith("serial") -> "Se" + portName.substring(6)
            lower.startsWith("console") -> "Con0"
            lower.startsWith("rs 232") || lower.startsWith("rs232") -> "RS232"
            lower.startsWith("vlan") -> "Vlan" + portName.substring(4)
            else -> portName.take(8)
        }
    }
}
