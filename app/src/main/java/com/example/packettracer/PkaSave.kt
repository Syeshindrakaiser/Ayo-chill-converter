package com.example.packettracer

import android.content.Context
import com.example.converter.OutputStorage
import com.example.data.SettingsStore
import java.io.File

object PkaSave {
    /** Writes a new copy, then reloads it from bytes and checks it again. The original is kept. */
    fun save(context: Context, doc: PtDocument, before: PtNet, after: PtNet, bestEffort: Boolean): String = try {
        val source = File(requireNotNull(doc.sourcePath) { "Reopen the file first" })
        val bytes = PkaWriter.patch(source.readBytes(), before, after)
        val reloaded = PacketTracerCrypto.decodeBytes(bytes, doc.fileName, context.cacheDir)
        check(reloaded is PacketTracerDecodeResult.Success) { "Reload check failed, nothing saved" }
        val parsedReload = PacketTracerParser.parse(doc.fileName, reloaded)
        parsedReload.sanitizedXmlFilePath?.let { path -> runCatching { File(path).delete() } }
        val net = PingEngine.toNet(parsedReload)
        val left = PingEngine.diagnose(net, bestEffort).size
        val ref = OutputStorage(context).writeUniqueFile(
            stem = doc.fileName.substringBeforeLast('.') + "_fixed",
            ext = doc.fileName.substringAfterLast('.', "pka"),
            mimeType = "application/octet-stream",
            customTreeUri = SettingsStore(context).options.value.customTreeUri
        ) { it.write(bytes) }
        "Saved ${ref.fileName}. Reloaded: $left issue(s) left."
    } catch (e: Throwable) {
        "Save failed: ${e.message}"
    }
}
