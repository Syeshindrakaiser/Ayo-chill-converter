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
        val start = block.indexOf("<$tag>")
        val end = block.indexOf("</$tag>")
        if (start < 0 || end < 0) return block
        val from = start + tag.length + 2
        val raw = Regex("<LINE\\s*/>|<LINE>[\\s\\S]*?</LINE>").findAll(block.substring(from, end)).map { it.value }.toList()
        // Longest common subsequence: unchanged lines keep their exact original bytes.
        val t = Array(old.size + 1) { IntArray(new.size + 1) }
        for (i in old.indices.reversed()) for (j in new.indices.reversed()) {
            t[i][j] = if (old[i] == new[j]) t[i + 1][j + 1] + 1 else maxOf(t[i + 1][j], t[i][j + 1])
        }
        val out = StringBuilder()
        var i = 0
        var j = 0
        while (j < new.size) {
            if (i < old.size && old[i] == new[j]) {
                out.append(raw.getOrNull(i) ?: "<LINE>${esc(new[j])}</LINE>").append('\n'); i++; j++
            } else if (i < old.size && t[i + 1][j] >= t[i][j + 1]) i++
            else { out.append("<LINE>${esc(new[j])}</LINE>\n"); j++ }
        }
        return block.substring(0, from) + "\n" + out + block.substring(end)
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
                if (name.containsMatchIn(xml.substring(a, b))) break
                a = xml.indexOf("<DEVICE>", b)
            }
            require(a in 0 until netEnd) { "Device ${old.name} not found in file" }
            var block = xml.substring(a, b)
            if (old.power != new.power) block = setTag(block, "POWER", new.power.toString())
            if (old.config != new.config) {
                block = setConfig(block, "RUNNINGCONFIG", old.config, new.config)
                // Same as "write memory": startup takes the exact running-config bytes
                val running = Regex("<RUNNINGCONFIG>([\\s\\S]*?)</RUNNINGCONFIG>").find(block)?.groupValues?.get(1)
                val startup = Regex("<STARTUPCONFIG>([\\s\\S]*?)</STARTUPCONFIG>").find(block)?.groups?.get(1)
                if (running != null && startup != null) block = block.replaceRange(startup.range, running)
            }
            if (old.ip != new.ip) block = setTag(block, "IP", new.ip)
            if (old.mask != new.mask) block = setTag(block, "SUBNET", new.mask)
            if (old.gw != new.gw) block = setTag(setTag(block, "PORT_GATEWAY", new.gw), "GATEWAY", new.gw)
            xml = xml.substring(0, a) + block + xml.substring(b)
        }
        return encrypt(xml.toByteArray(Charsets.ISO_8859_1))
    }
}
