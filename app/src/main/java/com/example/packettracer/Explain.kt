package com.example.packettracer

/** Says what kind of problem a failure is, and quotes the activity instructions that relate to it. */
object Explain {
    private val topics = mapOf(
        "ACL" to listOf("access list", "access-list", "acl"),
        "DHCP" to listOf("dhcp"), "NO_IP" to listOf("dhcp", "ip address"), "NO_DEST_IP" to listOf("dhcp", "ip address"),
        "GATEWAY" to listOf("default gateway", "inter-vlan"), "NO_ROUTE" to listOf("static route", "default route", "ospf", "eigrp", "nat"),
        "NEXT_HOP" to listOf("static route", "vpn", "ipsec"), "NOT_ADVERTISED" to listOf("ospf", "eigrp", "rip"),
        "PASSIVE" to listOf("passive"), "POWER" to listOf("power"), "CABLE" to listOf("cable", "connect")
    )

    private fun sentences(doc: PtDocument): List<String> = doc.instructionPages.joinToString(" ")
        .replace(Regex("(?is)<(style|script)[^>]*>.*?</\\1>|<!--.*?-->"), " ")
        .replace(Regex("(?i)</(p|li|tr|div|h\\d)>|<br\\s*/?>"), "\n")
        .replace(Regex("<[^>]+>"), " ")
        .replace("&nbsp;", " ").replace("&amp;", "&")
        .split(Regex("\n|(?<=[.!?])\\s+"))
        .map { it.replace(Regex("\\s+"), " ").trim() }
        .filter { it.length in 12..300 }

    fun note(doc: PtDocument, appSource: Boolean, code: String, device: String): String = runCatching {
        val lease = (code == "NO_IP" || code == "NO_DEST_IP") &&
            doc.devices.firstOrNull { it.name == device }?.interfaces?.any { it.dhcpEnabled } == true
        val kind = when {
            appSource -> "APP LIMITATION: the app cannot simulate this. It does not prove your file is wrong."
            lease -> "APP LIMITATION: .pka files do not save DHCP leases. Check with ipconfig in Packet Tracer."
            else -> "NEEDS CONFIGURATION (according to the app's simulation)."
        }
        val all = sentences(doc)
        if (all.isEmpty()) return@runCatching "$kind\nNo instructions in this file, so the app cannot tell whether this is required."
        val words = topics.entries.filter { code.contains(it.key) }.flatMap { it.value }
        val found = all.map { s ->
            val low = s.lowercase()
            val score = words.count { Regex("\\b" + Regex.escape(it)).containsMatchIn(low) } * 2 +
                if (device.isNotBlank() && low.contains(device.lowercase())) 1 else 0
            score to s
        }.filter { it.first >= 2 }.sortedByDescending { it.first }.map { it.second }.distinct().take(2)
        if (found.isEmpty()) "$kind\nThe instructions do not mention this, so it may not be graded."
        else "$kind\nRelated instructions: " + found.joinToString(" | ")
    }.getOrDefault("")
}
