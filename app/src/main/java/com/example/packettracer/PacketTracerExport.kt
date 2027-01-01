package com.example.packettracer

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.example.converter.OutputFileRef
import com.example.converter.OutputStorage
import com.example.data.SettingsStore
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.StringReader

/**
 * Step 4 & Step 6:
 * Exports all saved device configs & interface summaries as a single TXT file
 * grouped by device name, written to the output folder configured in Settings.
 * Never exports answer networks, scoring comparisons, locking data, or activity passwords.
 */
object PacketTracerExport {

    fun buildConfigsText(doc: PtDocument): String = buildString {
        appendLine("=================================================================")
        appendLine("Ayo Converter — Packet Tracer Device Configurations Export")
        appendLine("Source File : ${doc.fileName}")
        doc.ptVersion?.let { appendLine("PT Version  : $it") }
        appendLine("Devices     : ${doc.devices.size}")
        appendLine("Read-Only   : Student/current network only (no answer network or passwords)")
        appendLine("=================================================================")
        appendLine()

        val sortedDevices = doc.devices.sortedBy { it.name.lowercase() }
        for (dev in sortedDevices) {
            appendLine("#################################################################")
            appendLine("DEVICE: ${dev.name}")
            appendLine("Type  : ${dev.category.displayLabel}${dev.model?.let { " ($it)" } ?: ""}")
            appendLine("Power : ${if (dev.isPoweredOn) "On" else "Off"}")

            val isEndHost = dev.category in setOf(
                PtDeviceCategory.PC,
                PtDeviceCategory.LAPTOP,
                PtDeviceCategory.SERVER,
                PtDeviceCategory.PRINTER,
                PtDeviceCategory.IP_PHONE
            )
            if (isEndHost) {
                val primaryIface = dev.interfaces.firstOrNull { !it.ipAddress.isNullOrBlank() } ?: dev.interfaces.firstOrNull()
                appendLine("IP Address : ${primaryIface?.ipAddress ?: "Not saved"}")
                appendLine("Subnet Mask: ${primaryIface?.subnetMask ?: "Not saved"}")
                appendLine("Gateway    : ${dev.gateway ?: primaryIface?.gateway ?: "Not saved"}")
                appendLine("DNS Server : ${dev.dnsServer ?: primaryIface?.dnsServer ?: "Not saved"}")
            }

            if (dev.interfaces.isNotEmpty()) {
                appendLine()
                appendLine("Interfaces:")
                for (iface in dev.interfaces) {
                    val status = when (iface.adminUp) {
                        true -> "up"
                        false -> "shutdown"
                        null -> "not saved"
                    }
                    val ipInfo = if (!iface.ipAddress.isNullOrBlank()) {
                        "${iface.ipAddress} / ${iface.subnetMask ?: "mask not saved"}"
                    } else if (iface.dhcpEnabled) {
                        "DHCP (no IP saved)"
                    } else {
                        "no IP saved"
                    }
                    val vlanInfo = when (iface.switchportMode) {
                        PtSwitchportMode.ACCESS -> " [access VLAN ${iface.accessVlan ?: 1}]"
                        PtSwitchportMode.TRUNK -> {
                            val allowed = iface.allowedVlans?.sorted()?.joinToString(",") ?: "all"
                            " [trunk native ${iface.nativeVlan ?: 1}, allowed $allowed]"
                        }
                        PtSwitchportMode.ROUTED -> iface.encapsulationDot1Q?.let { " [dot1Q VLAN $it]" }.orEmpty()
                        PtSwitchportMode.UNKNOWN -> ""
                    }
                    appendLine("  - ${iface.name}: $status | $ipInfo$vlanInfo")
                }
            }

            if (dev.vlans.isNotEmpty()) {
                appendLine()
                appendLine("VLANs: " + dev.vlans.joinToString(", ") { "${it.id} (${it.name})" })
            }

            appendLine()
            appendLine("--- Running Configuration (${dev.name}) ---")
            if (!dev.runningConfig.isNullOrBlank()) {
                appendLine(dev.runningConfig.trimEnd())
            } else {
                appendLine("[Running configuration not saved for this device]")
            }

            appendLine()
            appendLine("--- Startup Configuration (${dev.name}) ---")
            if (!dev.startupConfig.isNullOrBlank()) {
                appendLine(dev.startupConfig.trimEnd())
            } else {
                appendLine("[Startup configuration not saved / empty NVRAM]")
            }
            appendLine()
        }
    }

    fun exportToSettingsFolder(context: Context, doc: PtDocument): OutputFileRef {
        val settings = SettingsStore(context).options.value
        val storage = OutputStorage(context)
        val stem = doc.fileName.substringBeforeLast('.').ifBlank { "topology" } + "_configs"
        val txt = buildConfigsText(doc)
        return storage.writeUniqueFile(
            stem = stem,
            ext = "txt",
            mimeType = "text/plain",
            customTreeUri = settings.customTreeUri
        ) { out ->
            out.write(txt.toByteArray(Charsets.UTF_8))
        }
    }

    /**
     * Safe per-paste clipboard size in UTF-16 chars (~500 KB in Binder Parcel),
     * comfortably below Android's 1 MB process-wide Binder IPC transaction limit.
     */
    const val XML_CLIPBOARD_SAFE_CHARS = 250_000

    sealed class FullXmlSource {
        data class OnDisk(val file: File) : FullXmlSource()
        data class InMemory(val text: String) : FullXmlSource()
    }

    /**
     * Resolves the full sanitized XML without truncation.
     * Re-decodes from [PtDocument.sourcePath] if Android purged the cached temp file.
     */
    fun resolveFullXmlSource(context: Context, doc: PtDocument): FullXmlSource {
        val cached = doc.sanitizedXmlFilePath?.let { File(it) }
        if (cached != null && cached.exists() && cached.length() > 0L) {
            return FullXmlSource.OnDisk(cached)
        }
        if (doc.sanitizedXmlTotalChars <= doc.sanitizedXml.length) {
            return FullXmlSource.InMemory(doc.sanitizedXml)
        }
        val source = doc.sourcePath?.let { File(it) }
        if (source != null && source.exists()) {
            val res = PacketTracerCrypto.decodeBytes(source.readBytes(), doc.fileName, context.cacheDir)
            if (res is PacketTracerDecodeResult.Success) {
                val spilled = res.sanitizedXmlFile
                return if (spilled != null && spilled.exists() && spilled.length() > 0L) {
                    val stable = File(context.cacheDir, "pt_sanitized_fallback.xml")
                    runCatching {
                        if (stable.exists()) stable.delete()
                        if (!spilled.renameTo(stable)) {
                            spilled.copyTo(stable, overwrite = true)
                            spilled.delete()
                        }
                        stable
                    }.map { FullXmlSource.OnDisk(it) }.getOrElse { FullXmlSource.OnDisk(spilled) }
                } else {
                    FullXmlSource.InMemory(res.sanitizedXml)
                }
            }
        }
        error("Full XML file is no longer cached. Close and reopen ${doc.fileName} to regenerate it.")
    }

    private fun writeFullXml(source: FullXmlSource, out: OutputStream) {
        when (source) {
            is FullXmlSource.OnDisk -> source.file.inputStream().buffered(65536).use { it.copyTo(out, 65536) }
            is FullXmlSource.InMemory -> out.write(source.text.toByteArray(Charsets.UTF_8))
        }
    }

    private fun xmlStem(doc: PtDocument): String =
        doc.fileName.substringBeforeLast('.').ifBlank { "topology" } + "_sanitized"

    fun exportXmlToSettingsFolder(context: Context, doc: PtDocument): OutputFileRef {
        val settings = SettingsStore(context).options.value
        val storage = OutputStorage(context)
        val source = resolveFullXmlSource(context, doc)
        return storage.writeUniqueFile(
            stem = xmlStem(doc),
            ext = "xml",
            mimeType = "application/xml",
            customTreeUri = settings.customTreeUri
        ) { out ->
            writeFullXml(source, out)
        }
    }

    fun prepareShareableXmlFile(context: Context, doc: PtDocument): Pair<Uri, String> {
        val source = resolveFullXmlSource(context, doc)
        val safeName = (xmlStem(doc) + ".xml").replace(Regex("""[/\\:*?"<>|]"""), "_")
        val shareDir = File(context.cacheDir, "converted").apply { mkdirs() }
        val target = File(shareDir, safeName)
        target.outputStream().buffered(65536).use { out ->
            writeFullXml(source, out)
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target)
        return uri to safeName
    }

    /**
     * Streams exact character slice [chunkIndex] of the full sanitized XML
     * with zero overlap and zero missing characters.
     */
    fun readXmlChunk(
        context: Context,
        doc: PtDocument,
        chunkIndex: Int,
        chunkChars: Int = XML_CLIPBOARD_SAFE_CHARS
    ): String {
        val source = resolveFullXmlSource(context, doc)
        val targetSkip = chunkIndex.toLong() * chunkChars.toLong()
        val reader = when (source) {
            is FullXmlSource.OnDisk -> BufferedReader(InputStreamReader(FileInputStream(source.file), Charsets.UTF_8), 65536)
            is FullXmlSource.InMemory -> BufferedReader(StringReader(source.text))
        }
        reader.use { br ->
            var skipped = 0L
            while (skipped < targetSkip) {
                val s = br.skip(targetSkip - skipped)
                if (s <= 0L) {
                    if (br.read() == -1) return ""
                    skipped += 1L
                } else {
                    skipped += s
                }
            }
            val buf = CharArray(minOf(chunkChars, 65536))
            val out = StringBuilder(minOf(chunkChars, 65536))
            var remaining = chunkChars
            while (remaining > 0) {
                val read = br.read(buf, 0, minOf(buf.size, remaining))
                if (read == -1) break
                out.append(buf, 0, read)
                remaining -= read
            }
            return out.toString()
        }
    }

    fun xmlChunkCount(totalChars: Int, chunkChars: Int = XML_CLIPBOARD_SAFE_CHARS): Int {
        if (totalChars <= 0) return 1
        return ((totalChars.toLong() + chunkChars - 1L) / chunkChars).toInt().coerceAtLeast(1)
    }

    fun copyPlainTextToClipboard(context: Context, label: String, text: String): Boolean {
        return try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText(label, text))
            true
        } catch (_: Throwable) {
            false
        }
    }
}
