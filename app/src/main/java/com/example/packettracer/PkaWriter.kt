package com.example.packettracer

import org.bouncycastle.crypto.engines.TwofishEngine
import org.bouncycastle.crypto.modes.EAXBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

/** Rewrites only the user's network (first PACKETTRACER5). Scoring and answer data stay as they are. */
object PkaWriter {
    private fun cipher(encrypt: Boolean, data: ByteArray): ByteArray {
        val c = EAXBlockCipher(TwofishEngine())
        c.init(encrypt, AEADParameters(KeyParameter(ByteArray(16) { 137.toByte() }), 128, ByteArray(16) { 16 }))
        val out = ByteArray(c.getOutputSize(data.size))
        val n = c.processBytes(data, 0, data.size, out, 0)
        c.doFinal(out, n)
        return out
    }

    fun decrypt(raw: ByteArray): ByteArray {
        val n = raw.size
        val p = cipher(false, ByteArray(n) { (raw[n - 1 - it].toInt() xor (n - it * n)).toByte() })
        for (i in p.indices) p[i] = (p[i].toInt() xor (p.size - i)).toByte()
        return InflaterInputStream(ByteArrayInputStream(p, 4, p.size - 4)).use { it.readBytes() }
    }

    fun encrypt(xml: ByteArray): ByteArray {
        val bos = ByteArrayOutputStream()
        for (s in intArrayOf(24, 16, 8, 0)) bos.write(xml.size ushr s)
        DeflaterOutputStream(bos).use { it.write(xml) }
        val p = bos.toByteArray()
        for (i in p.indices) p[i] = (p[i].toInt() xor (p.size - i)).toByte()
        val s = cipher(true, p)
        val n = s.size
        val raw = ByteArray(n)
        for (i in 0 until n) raw[n - 1 - i] = (s[i].toInt() xor (n - i * n)).toByte()
        return raw
    }

    // Latin-1 keeps every byte unchanged.
    private fun latin(s: String) = String(s.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1)
    private fun esc(s: String) = latin(s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"))

    private fun setTag(block: String, tag: String, value: String?): String {
        if (value == null) return block
        val m = Regex("<$tag\\s*/>|<$tag>[^<]*</$tag>").find(block) ?: return block
        return block.replaceRange(m.range, "<$tag>${esc(value)}</$tag>")
    }

    private fun setConfig(block: String, tag: String, old: List<String>, new: List<String>): String {
        val openTag = "<$tag>"
        val closeTag = "</$tag>"
        val selfCloseMatch = Regex("<$tag\\s*/>").find(block)
        val out = StringBuilder()
        val startIdx = block.indexOf(openTag)
        val endIdx = if (startIdx >= 0) block.indexOf(closeTag, startIdx) else -1
        if (startIdx >= 0 && endIdx >= 0) {
            val from = startIdx + openTag.length
            val raw = Regex("<LINE\\s*/>|<LINE>[\\s\\S]*?</LINE>").findAll(block.substring(from, endIdx)).map { it.value }.toList()
            val t = Array(old.size + 1) { IntArray(new.size + 1) }
            for (i in old.indices.reversed()) for (j in new.indices.reversed()) {
                t[i][j] = if (old[i] == new[j]) t[i + 1][j + 1] + 1 else maxOf(t[i + 1][j], t[i][j + 1])
            }
            var i = 0
            var j = 0
            while (j < new.size) {
                if (i < old.size && old[i] == new[j]) {
                    out.append(raw.getOrNull(i) ?: "<LINE>${esc(new[j])}</LINE>").append('\n'); i++; j++
                } else if (i < old.size && t[i + 1][j] >= t[i][j + 1]) i++
                else { out.append("<LINE>${esc(new[j])}</LINE>\n"); j++ }
            }
            return block.substring(0, from) + "\n" + out + block.substring(endIdx)
        } else if (selfCloseMatch != null) {
            for (line in new) out.append("<LINE>${esc(line)}</LINE>\n")
            return block.replaceRange(selfCloseMatch.range, "$openTag\n$out$closeTag")
        }
        return block
    }

    private fun syncChangedInterfaceIps(block: String, oldCfg: List<String>, newCfg: List<String>): String {
        fun ifIpMap(cfg: List<String>): Map<String, Pair<String, String>> {
            val out = LinkedHashMap<String, Pair<String, String>>()
            var curIf = ""
            for (raw in cfg) {
                val t = raw.trim()
                if (!raw.startsWith(' ') && !raw.startsWith('\t')) {
                    curIf = if (t.startsWith("interface ", ignoreCase = true)) t.substringAfter(" ").trim() else ""
                } else if (curIf.isNotEmpty() && t.startsWith("ip address ", ignoreCase = true)) {
                    val parts = t.split(Regex("\\s+"))
                    if (parts.size >= 4 && parts[2].contains('.')) {
                        out[curIf.lowercase()] = parts[2] to parts[3]
                    }
                }
            }
            return out
        }
        val oldIps = ifIpMap(oldCfg)
        val newIps = ifIpMap(newCfg)
        var updated = block
        for ((iface, newPair) in newIps) {
            val oldPair = oldIps[iface] ?: continue
            if (oldPair == newPair) continue
            val escOldIp = Regex.escape(esc(oldPair.first))
            val escOldMask = Regex.escape(esc(oldPair.second))
            val portIpRe = Regex("<IP>$escOldIp</IP>(\\s*<SUBNET>$escOldMask</SUBNET>)?")
            val match = portIpRe.find(updated) ?: continue
            val replacement = "<IP>${esc(newPair.first)}</IP>" +
                if (match.groupValues[1].isNotEmpty()) {
                    val ws = match.groupValues[1].substringBefore("<SUBNET>")
                    "$ws<SUBNET>${esc(newPair.second)}</SUBNET>"
                } else ""
            updated = updated.replaceRange(match.range, replacement)
        }
        return updated
    }

    private fun patchEndHostPort(block: String, old: PtNetDevice, new: PtNetDevice): String {
        val portMatches = Regex("<PORT>[\\s\\S]*?</PORT>").findAll(block).toList()
        if (portMatches.isEmpty()) {
            var updated = block
            if (old.ip != new.ip) updated = setTag(updated, "IP", new.ip)
            if (old.mask != new.mask) updated = setTag(updated, "SUBNET", new.mask)
            if (old.gw != new.gw) updated = setTag(updated, "PORT_GATEWAY", new.gw)
            if (old.dhcp != new.dhcp) updated = setTag(updated, "PORT_DHCP_ENABLE", new.dhcp.toString())
            return updated
        }
        val oldIpEsc = old.ip?.takeIf { it.isNotBlank() }?.let { Regex.escape(esc(it)) }
        val targetMatch = (if (oldIpEsc != null) {
            portMatches.firstOrNull { Regex("<IP>$oldIpEsc</IP>").containsMatchIn(it.value) }
        } else null)
            ?: (if (old.dhcp) {
                portMatches.firstOrNull {
                    Regex("<PORT_DHCP_ENABLE>\\s*true\\s*</PORT_DHCP_ENABLE>", RegexOption.IGNORE_CASE)
                        .containsMatchIn(it.value)
                }
            } else null)
            ?: portMatches.firstOrNull { m ->
                val t = Regex("<TYPE[^>]*>([^<]*)</TYPE>").find(m.value)?.groupValues?.getOrNull(1).orEmpty().lowercase()
                t.isNotEmpty() && !t.contains("bluetooth") && !t.contains("usb") &&
                    !t.contains("rs232") && !t.contains("console") && !t.contains("modem")
            }
            ?: portMatches.first()

        var portXml = targetMatch.value
        if (old.ip != new.ip) portXml = setTag(portXml, "IP", new.ip)
        if (old.mask != new.mask) portXml = setTag(portXml, "SUBNET", new.mask)
        if (old.gw != new.gw) portXml = setTag(portXml, "PORT_GATEWAY", new.gw)
        if (old.dhcp != new.dhcp) portXml = setTag(portXml, "PORT_DHCP_ENABLE", new.dhcp.toString())
        return block.replaceRange(targetMatch.range, portXml)
    }

    private fun patchWirelessRouterLan(block: String, oldCfg: List<String>, newCfg: List<String>): String {
        fun extractLanIpMask(cfg: List<String>): Pair<String, String>? {
            var curIf = ""
            for (raw in cfg) {
                val t = raw.trim()
                if (!raw.startsWith(' ') && !raw.startsWith('\t')) {
                    curIf = if (t.startsWith("interface ", ignoreCase = true)) t.substringAfter(" ").trim() else ""
                } else if (curIf.startsWith("Vlan", ignoreCase = true) && t.startsWith("ip address ", ignoreCase = true)) {
                    val parts = t.split(Regex("\\s+"))
                    if (parts.size >= 4 && parts[2].contains('.')) {
                        return parts[2] to parts[3]
                    }
                }
            }
            return null
        }
        val oldLan = extractLanIpMask(oldCfg)
        val newLan = extractLanIpMask(newCfg) ?: return block
        if (oldLan == newLan) return block

        var updated = block
        for (tag in listOf(
            "LAN_IP", "LAN_IP_ADDRESS", "LAN_ADDRESS", "WIFI_LAN_IP",
            "ROUTER_IP", "ROUTER_IP_ADDRESS", "LOCAL_IP", "LOCAL_IP_ADDRESS", "DEFAULT_ROUTER"
        )) {
            updated = setTag(updated, tag, newLan.first)
        }
        for (tag in listOf("LAN_SUBNET", "LAN_MASK", "LAN_SUBNET_MASK", "SUBNET_MASK")) {
            updated = setTag(updated, tag, newLan.second)
        }

        // Keep any existing DHCP start IP aligned inside the new LAN subnet
        val ipParts = newLan.first.split('.').mapNotNull { it.toLongOrNull() }
        val maskParts = newLan.second.split('.').mapNotNull { it.toLongOrNull() }
        if (ipParts.size == 4 && maskParts.size == 4) {
            val ipNum = ipParts.fold(0L) { acc, v -> (acc shl 8) or (v and 0xFFL) }
            val maskNum = maskParts.fold(0L) { acc, v -> (acc shl 8) or (v and 0xFFL) }
            val base = ipNum and maskNum
            val broadcast = base or (maskNum xor 0xFFFFFFFFL)
            val startCandidate = when {
                base + 100L < broadcast && base + 100L != ipNum -> base + 100L
                base + 10L < broadcast && base + 10L != ipNum -> base + 10L
                base + 2L < broadcast && base + 2L != ipNum -> base + 2L
                else -> null
            }
            if (startCandidate != null) {
                val startStr = listOf(24, 16, 8, 0).joinToString(".") { ((startCandidate shr it) and 0xFFL).toString() }
                for (tag in listOf("START_IP_ADDRESS", "START_IP", "DHCP_START_IP")) {
                    updated = setTag(updated, tag, startStr)
                }
            }
        }

        // Also update any Vlan <PORT> inside <MODULE> if present
        val portRe = Regex("<PORT>[\\s\\S]*?</PORT>")
        for (m in portRe.findAll(updated).toList()) {
            val pXml = m.value
            val portType = Regex("<TYPE[^>]*>([^<]*)</TYPE>").find(pXml)?.groupValues?.getOrNull(1).orEmpty()
            if (portType.contains("vlan", ignoreCase = true)) {
                var newPortXml = setTag(pXml, "IP", newLan.first)
                newPortXml = setTag(newPortXml, "SUBNET", newLan.second)
                updated = updated.replaceRange(m.range, newPortXml)
                break
            }
        }
        return updated
    }

    fun patch(original: ByteArray, before: PtNet, after: PtNet): ByteArray {
        var xml = String(decrypt(original), Charsets.ISO_8859_1)
        for ((old, new) in before.devices.zip(after.devices)) {
            if (old == new) continue
            val netStart = xml.indexOf("<PACKETTRACER5>")
            val netEnd = xml.indexOf("</PACKETTRACER5>", netStart)
            require(netStart >= 0 && netEnd > netStart) { "Network block not found" }
            val name = Regex("<NAME[^>]*>${Regex.escape(esc(old.name))}</NAME>")
            var a = xml.indexOf("<DEVICE>", netStart)
            var b = -1
            while (a in 0 until netEnd) {
                b = xml.indexOf("</DEVICE>", a)
                if (b < 0 || b > netEnd) break
                if (name.containsMatchIn(xml.substring(a, b))) break
                a = xml.indexOf("<DEVICE>", b)
            }
            require(a in 0 until netEnd && b > a) { "Device ${old.name} not found in file" }
            var block = xml.substring(a, b)
            if (old.power != new.power) block = setTag(block, "POWER", new.power.toString())
            if (old.config != new.config) {
                block = setConfig(block, "RUNNINGCONFIG", old.config, new.config)
                // Same as "write memory": startup takes the exact running-config bytes
                val running = Regex("<RUNNINGCONFIG>([\\s\\S]*?)</RUNNINGCONFIG>").find(block)?.groupValues?.get(1)
                if (running != null) {
                    val startup = Regex("<STARTUPCONFIG>([\\s\\S]*?)</STARTUPCONFIG>").find(block)?.groups?.get(1)
                    val startupSelf = Regex("<STARTUPCONFIG\\s*/>").find(block)
                    if (startup != null) block = block.replaceRange(startup.range, running)
                    else if (startupSelf != null) block = block.replaceRange(startupSelf.range, "<STARTUPCONFIG>$running</STARTUPCONFIG>")
                }
                block = syncChangedInterfaceIps(block, old.config, new.config)
                if (old.isWirelessRouter) {
                    block = patchWirelessRouterLan(block, old.config, new.config)
                }
            }
            if (old.type == "Pc" || old.type == "Server") {
                block = patchEndHostPort(block, old, new)
                if (old.gw != new.gw) block = setTag(block, "GATEWAY", new.gw)
            }
            xml = xml.substring(0, a) + block + xml.substring(b)
        }
        xml = patchAddedLinks(xml, before, after)
        return encrypt(xml.toByteArray(Charsets.ISO_8859_1))
    }

    private fun patchAddedLinks(xml: String, before: PtNet, after: PtNet): String {
        val beforeKeys = before.links.flatMap { l ->
            listOf(
                "${l.a}|${l.aPort.lowercase()}|${l.b}|${l.bPort.lowercase()}",
                "${l.b}|${l.bPort.lowercase()}|${l.a}|${l.aPort.lowercase()}"
            )
        }.toSet()
        val added = after.links.filter { l ->
            "${l.a}|${l.aPort.lowercase()}|${l.b}|${l.bPort.lowercase()}" !in beforeKeys
        }
        if (added.isEmpty()) return xml

        val netStart = xml.indexOf("<PACKETTRACER5>")
        val netEnd = xml.indexOf("</PACKETTRACER5>", netStart)
        if (netStart < 0 || netEnd <= netStart) return xml

        // Map each device name to its SAVE_REF_ID (preferred) or MEM_ADDR
        val refByName = mutableMapOf<String, String>()
        var a = xml.indexOf("<DEVICE>", netStart)
        while (a in 0 until netEnd) {
            val b = xml.indexOf("</DEVICE>", a)
            if (b < 0 || b > netEnd) break
            val block = xml.substring(a, b)
            val name = Regex("<NAME[^>]*>([^<]+)</NAME>").find(block)?.groupValues?.getOrNull(1)
            val saveRef = Regex("<SAVE_REF_ID>([^<]+)</SAVE_REF_ID>").find(block)?.groupValues?.getOrNull(1)
                ?: Regex("<MEM_ADDR>([^<]+)</MEM_ADDR>").find(block)?.groupValues?.getOrNull(1)
            if (name != null && saveRef != null) refByName[name] = saveRef
            a = xml.indexOf("<DEVICE>", b)
        }

        val typeByName = after.devices.associate { it.name to it.type }
        val newLinksXml = buildString {
            for (l in added) {
                if (l.aPort.contains("wireless", true) || l.bPort.contains("wireless", true)) continue
                val fromRef = refByName[esc(l.a)] ?: continue
                val toRef = refByName[esc(l.b)] ?: continue
                val isSerial = l.aPort.startsWith("Serial", true) || l.bPort.startsWith("Serial", true)
                val linkType = if (isSerial) "eSerial" else "eCopper"
                val cableType = when {
                    isSerial -> null
                    typeByName[l.a] == typeByName[l.b] -> "eCrossOver"
                    (typeByName[l.a] == "Router" && typeByName[l.b] in setOf("Pc", "Server")) ||
                        (typeByName[l.b] == "Router" && typeByName[l.a] in setOf("Pc", "Server")) -> "eCrossOver"
                    else -> "eStraightThrough"
                }
                append("<LINK>\n")
                append(" <TYPE>$linkType</TYPE>\n")
                append(" <CABLE>\n")
                append("  <FROM>${esc(fromRef)}</FROM>\n")
                append("  <PORT>${esc(l.aPort)}</PORT>\n")
                append("  <TO>${esc(toRef)}</TO>\n")
                append("  <PORT>${esc(l.bPort)}</PORT>\n")
                if (cableType != null) append("  <TYPE>$cableType</TYPE>\n")
                append(" </CABLE>\n")
                append("</LINK>\n")
            }
        }
        if (newLinksXml.isEmpty()) return xml

        val linksClose = xml.indexOf("</LINKS>", netStart)
        if (linksClose in 0 until netEnd) {
            return xml.substring(0, linksClose) + newLinksXml + xml.substring(linksClose)
        }
        val linksSelf = Regex("<LINKS\\s*/>").find(xml, netStart)
        if (linksSelf != null && linksSelf.range.last < netEnd) {
            return xml.replaceRange(linksSelf.range, "<LINKS>\n$newLinksXml</LINKS>")
        }
        return xml
    }
}
