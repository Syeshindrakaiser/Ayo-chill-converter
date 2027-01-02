package com.example.packettracer

import android.content.Context
import com.example.converter.OutputFileRef
import com.example.converter.OutputStorage
import com.example.data.SettingsStore
import java.io.File

object PkaSave {
    data class SaveResult(
        val success: Boolean,
        val message: String,
        val fileRef: OutputFileRef? = null,
        val remainingIssues: Int = -1
    )

    /** Writes a new copy, then reloads it from bytes and checks it again. The original is kept. */
    fun saveWithResult(
        context: Context,
        doc: PtDocument,
        before: PtNet,
        after: PtNet,
        bestEffort: Boolean
    ): SaveResult = try {
        val source = File(requireNotNull(doc.sourcePath) { "Reopen the file first" })
        val bytes = PkaWriter.patch(source.readBytes(), before, after)
        val reloaded = PacketTracerCrypto.decodeBytes(bytes, doc.fileName, context.cacheDir)
        check(reloaded is PacketTracerDecodeResult.Success) { "Reload check failed, nothing saved" }
        val parsedReload = PacketTracerParser.parse(doc.fileName, reloaded)
        parsedReload.sanitizedXmlFilePath?.let { path -> runCatching { File(path).delete() } }
        val net = PingEngine.toNet(parsedReload)
        val left = PingEngine.diagnose(net, bestEffort).size
        val ext = doc.fileName.substringAfterLast('.', if (doc.isActivity) "pka" else "pkt")
            .ifBlank { if (doc.isActivity) "pka" else "pkt" }
        val stem = doc.fileName.substringBeforeLast('.')
            // Saving a fixed copy again must not stack "_fixed_fixed"
            .replace(Regex("(_fixed)+( ?\\(\\d+\\))?$"), "")
            .ifBlank { "topology" } + "_fixed"
        val ref = OutputStorage(context).writeUniqueFile(
            stem = stem,
            ext = ext,
            mimeType = "application/octet-stream",
            customTreeUri = SettingsStore(context).options.value.customTreeUri
        ) { it.write(bytes) }
        SaveResult(
            success = true,
            message = "Saved ${ref.fileName}. Reloaded: $left issue(s) left.",
            fileRef = ref,
            remainingIssues = left
        )
    } catch (e: Throwable) {
        SaveResult(
            success = false,
            message = "Save failed: ${e.message}"
        )
    }

    /** Writes a new copy, then reloads it from bytes and checks it again. The original is kept. */
    fun save(context: Context, doc: PtDocument, before: PtNet, after: PtNet, bestEffort: Boolean): String =
        saveWithResult(context, doc, before, after, bestEffort).message
}
