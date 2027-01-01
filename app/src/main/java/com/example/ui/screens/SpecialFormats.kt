package com.example.ui.screens

import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.example.ui.components.AyoButton
import com.example.ui.components.AyoTextButton
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.X509Certificate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory

internal data class GgufSummary(
    val fileName: String,
    val sizeBytes: Long,
    val version: Int,
    val tensorCount: Long,
    val kvCount: Long,
    val metadata: List<Pair<String, String>>,
    val note: String? = null
)

internal data class KeystoreHeader(
    val fileName: String,
    val formatLabel: String,
    val version: Int?,
    val entryCount: Int?,
    val sizeBytes: Long
)

private fun readLeBytes(input: InputStream, count: Int): ByteArray {
    val buf = ByteArray(count)
    var off = 0
    while (off < count) {
        val n = input.read(buf, off, count - off)
        if (n < 0) throw EOFException("Unexpected end of stream")
        off += n
    }
    return buf
}

private fun skipFully(input: InputStream, count: Long) {
    var left = count
    val scratch = ByteArray(8192)
    while (left > 0) {
        val chunk = minOf(left, scratch.size.toLong()).toInt()
        val n = input.read(scratch, 0, chunk)
        if (n < 0) throw EOFException("Unexpected end of stream")
        left -= n
    }
}

private fun readUInt32Le(input: InputStream): Int =
    ByteBuffer.wrap(readLeBytes(input, 4)).order(ByteOrder.LITTLE_ENDIAN).int

private fun readUInt64Le(input: InputStream): Long =
    ByteBuffer.wrap(readLeBytes(input, 8)).order(ByteOrder.LITTLE_ENDIAN).long

private fun readGgufString(input: InputStream, maxKeep: Int = 512): String {
    val len = readUInt64Le(input)
    if (len < 0 || len > 50_000_000L) error("Invalid GGUF string length")
    val keep = minOf(len, maxKeep.toLong()).toInt()
    val kept = readLeBytes(input, keep)
    if (len > keep) skipFully(input, len - keep)
    val suffix = if (len > keep) "…" else ""
    return String(kept, Charsets.UTF_8) + suffix
}

private fun ggufScalarSize(type: Int): Int? = when (type) {
    0, 1, 7 -> 1   // UINT8, INT8, BOOL
    2, 3 -> 2      // UINT16, INT16
    4, 5, 6 -> 4   // UINT32, INT32, FLOAT32
    10, 11, 12 -> 8 // UINT64, INT64, FLOAT64
    else -> null
}

private fun readGgufValue(input: InputStream, type: Int): String = when (type) {
    0 -> (readLeBytes(input, 1)[0].toInt() and 0xFF).toString()
    1 -> readLeBytes(input, 1)[0].toInt().toString()
    2 -> (ByteBuffer.wrap(readLeBytes(input, 2)).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF).toString()
    3 -> ByteBuffer.wrap(readLeBytes(input, 2)).order(ByteOrder.LITTLE_ENDIAN).short.toInt().toString()
    4 -> (readUInt32Le(input).toLong() and 0xFFFF_FFFFL).toString()
    5 -> readUInt32Le(input).toString()
    6 -> "%.4f".format(ByteBuffer.wrap(readLeBytes(input, 4)).order(ByteOrder.LITTLE_ENDIAN).float)
    7 -> (readLeBytes(input, 1)[0].toInt() != 0).toString()
    8 -> readGgufString(input, maxKeep = 256)
    10 -> java.lang.Long.toUnsignedString(readUInt64Le(input))
    11 -> readUInt64Le(input).toString()
    12 -> "%.6f".format(ByteBuffer.wrap(readLeBytes(input, 8)).order(ByteOrder.LITTLE_ENDIAN).double)
    9 -> {
        val elemType = readUInt32Le(input)
        val count = readUInt64Le(input)
        if (count < 0 || count > 20_000_000L) error("Invalid GGUF array count")
        val scalar = ggufScalarSize(elemType)
        if (scalar != null) {
            if (count <= 6) {
                (0 until count.toInt()).joinToString(", ") { readGgufValue(input, elemType) }
            } else {
                skipFully(input, count * scalar)
                "[array of $count items]"
            }
        } else if (elemType == 8) {
            if (count <= 4) {
                (0 until count.toInt()).joinToString(", ") { readGgufString(input, 64) }
            } else {
                repeat(count.toInt()) {
                    val sLen = readUInt64Le(input)
                    if (sLen < 0 || sLen > 50_000_000L) error("Invalid array string length")
                    skipFully(input, sLen)
                }
                "[array of $count strings]"
            }
        } else {
            error("Nested GGUF array unsupported")
        }
    }
    else -> error("Unknown GGUF value type $type")
}

/** Reads GGUF metadata directly from a stream so multi-GB LLM files open instantly without caching. */
internal fun parseGgufHeader(rawInput: InputStream, fileName: String, sizeBytes: Long): GgufSummary {
    val input = BufferedInputStream(rawInput, 64 * 1024)
    val magic = String(readLeBytes(input, 4), Charsets.ISO_8859_1)
    require(magic == "GGUF") { "Not a valid GGUF model header" }
    val version = readUInt32Le(input)
    val tensorCount = readUInt64Le(input)
    val kvCount = readUInt64Le(input)
    val entries = mutableListOf<Pair<String, String>>()
    var note: String? = null
    val limit = minOf(kvCount.coerceAtLeast(0L), 120L).toInt()
    try {
        for (i in 0 until limit) {
            val key = readGgufString(input, 160)
            val valType = readUInt32Le(input)
            val value = readGgufValue(input, valType)
            entries += key to value
        }
        if (kvCount > limit) note = "Showing first $limit of $kvCount metadata entries."
    } catch (e: Throwable) {
        note = "Stopped reading metadata after ${entries.size} entries: ${e.message ?: "limit reached"}"
    }
    return GgufSummary(fileName, sizeBytes, version, tensorCount, kvCount, entries, note)
}

internal fun inspectKeystoreHeader(file: File, fileName: String): KeystoreHeader {
    val h = head(file, 16)
    val magic = if (h.size >= 4) {
        ((h[0].toInt() and 0xFF) shl 24) or
            ((h[1].toInt() and 0xFF) shl 16) or
            ((h[2].toInt() and 0xFF) shl 8) or
            (h[3].toInt() and 0xFF)
    } else 0
    return when {
        magic == 0xFEEDFEED.toInt() -> {
            val (ver, count) = runCatching {
                DataInputStream(file.inputStream()).use { d ->
                    d.readInt()
                    d.readInt() to d.readInt()
                }
            }.getOrDefault(null to null)
            KeystoreHeader(fileName, "JKS (Java KeyStore)", ver, count, file.length())
        }
        magic == 0xCECECECE.toInt() -> {
            val (ver, count) = runCatching {
                DataInputStream(file.inputStream()).use { d ->
                    d.readInt()
                    d.readInt() to d.readInt()
                }
            }.getOrDefault(null to null)
            KeystoreHeader(fileName, "JCEKS (Java Crypto KeyStore)", ver, count, file.length())
        }
        h.size >= 2 && (h[0].toInt() and 0xFF) == 0x30 && (h[1].toInt() and 0xFF) in 0x80..0x84 ->
            KeystoreHeader(fileName, "PKCS12 / PFX KeyStore", null, null, file.length())
        else -> KeystoreHeader(fileName, "KeyStore (unrecognized header)", null, null, file.length())
    }
}

internal suspend fun unlockAndListKeystore(
    file: File,
    formatLabel: String,
    password: CharArray
): Result<List<String>> = withContext(Dispatchers.IO) {
    runCatching {
        val candidates = when {
            formatLabel.startsWith("PKCS12") -> listOf("PKCS12", "JKS")
            formatLabel.startsWith("JCEKS") -> listOf("JCEKS", "JKS", "PKCS12")
            else -> listOf("JKS", "PKCS12", "BKS")
        }
        var lastError: Throwable? = null
        var loaded: KeyStore? = null
        for (type in candidates) {
            try {
                val ks = KeyStore.getInstance(type)
                file.inputStream().use { ks.load(it, password) }
                loaded = ks
                break
            } catch (t: Throwable) {
                lastError = t
            }
        }
        val ks = loaded ?: throw (lastError ?: IllegalStateException("Unsupported keystore format on this Android version"))
        val aliases = ks.aliases().toList()
        if (aliases.isEmpty()) return@runCatching listOf("No entries found in this keystore.")
        aliases.map { alias ->
            val kind = when {
                ks.isKeyEntry(alias) -> "Private key"
                ks.isCertificateEntry(alias) -> "Certificate"
                else -> "Entry"
            }
            val cert = ks.getCertificate(alias)
            val details = if (cert is X509Certificate) {
                val fp = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
                    .joinToString(":") { "%02X".format(it) }
                "\nSubject: ${cert.subjectX500Principal.name}\nValid until: ${cert.notAfter}\nSHA-256: $fp"
            } else ""
            "• $alias ($kind)$details"
        }
    }
}

internal fun parseRelsSummary(xml: String): String {
    val rows = mutableListOf<String>()
    runCatching {
        val parser = XmlPullParserFactory.newInstance().newPullParser()
        parser.setInput(xml.reader())
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name.equals("Relationship", ignoreCase = true)) {
                val id = parser.getAttributeValue(null, "Id").orEmpty()
                val type = parser.getAttributeValue(null, "Type").orEmpty().substringAfterLast('/')
                val target = parser.getAttributeValue(null, "Target").orEmpty()
                val mode = parser.getAttributeValue(null, "TargetMode").orEmpty()
                rows += buildString {
                    append("[$id] $type → $target")
                    if (mode.isNotEmpty()) append(" ($mode)")
                }
            }
            event = parser.next()
        }
    }
    return buildString {
        appendLine("OOXML Relationships (.rels)")
        if (rows.isNotEmpty()) {
            appendLine("${rows.size} relationship(s):")
            appendLine()
            rows.forEach { appendLine(it) }
            appendLine()
            appendLine("── Raw XML ──")
        }
        append(xml)
    }
}

internal fun parseDbJournalSummary(file: File): String {
    val h = head(file, 32)
    if (h.size >= 8 && (h[0].toInt() and 0xFF) == 0xD9 && (h[1].toInt() and 0xFF) == 0xD5) {
        val buf = ByteBuffer.wrap(h).order(ByteOrder.BIG_ENDIAN)
        val pageCount = if (h.size >= 12) buf.getInt(8) else 0
        val nonce = if (h.size >= 16) "%08X".format(buf.getInt(12)) else "-"
        val initialPages = if (h.size >= 20) buf.getInt(16) else 0
        val sectorSize = if (h.size >= 24) buf.getInt(20) else 0
        val pageSize = if (h.size >= 28) buf.getInt(24) else 0
        return buildString {
            appendLine("SQLite Rollback Journal (.db-journal)")
            appendLine("File size: ${"%.1f KB".format(file.length() / 1024.0)}")
            appendLine("Journaled pages: $pageCount")
            appendLine("Initial DB pages: $initialPages")
            appendLine("Sector size: $sectorSize bytes")
            appendLine("Page size: $pageSize bytes")
            appendLine("Nonce: 0x$nonce")
            appendLine()
            appendLine("This file protects an SQLite database during active writes/transactions. Open the matching .db file to browse tables and rows.")
        }
    }
    if (h.size >= 4 && (h[0].toInt() and 0xFF) == 0x37 && (h[1].toInt() and 0xFF) == 0x7F) {
        val buf = ByteBuffer.wrap(h).order(ByteOrder.BIG_ENDIAN)
        val version = if (h.size >= 8) buf.getInt(4) else 0
        val pageSize = if (h.size >= 12) buf.getInt(8) else 0
        val checkpoint = if (h.size >= 16) buf.getInt(12) else 0
        return buildString {
            appendLine("SQLite Write-Ahead Log (-wal)")
            appendLine("File size: ${"%.1f KB".format(file.length() / 1024.0)}")
            appendLine("Format version: $version")
            appendLine("Page size: $pageSize bytes")
            appendLine("Checkpoint sequence: $checkpoint")
            appendLine()
            appendLine("Contains pending committed pages for an SQLite database.")
        }
    }
    return "SQLite journal / database helper file (${"%.1f KB".format(file.length() / 1024.0)})\n\nHeader: ${magicPreview(file)}"
}

internal fun magicPreview(file: File): String {
    val h = head(file, 8)
    if (h.isEmpty()) return "Empty (0 bytes)"
    val hex = h.joinToString(" ") { "%02X".format(it) }
    val ascii = h.map { val v = it.toInt() and 0xFF; if (v in 32..126) v.toChar() else '.' }.joinToString("")
    return "$hex  ($ascii)"
}

internal fun extractPrintableStrings(file: File, minLen: Int = 4, maxBytes: Int = 262_144): String {
    val data = head(file, minOf(file.length(), maxBytes.toLong()).toInt())
    val out = StringBuilder()
    val run = StringBuilder()
    var count = 0
    fun flush() {
        if (run.length >= minLen) {
            out.appendLine(run.toString())
            count++
        }
        run.setLength(0)
    }
    for (b in data) {
        val v = b.toInt() and 0xFF
        if (v in 32..126 || v == 9) {
            run.append(v.toChar())
        } else {
            flush()
            if (count >= 4000) break
        }
    }
    flush()
    return if (count == 0) "No readable ASCII strings found in the first ${data.size} bytes."
    else "Found $count readable string(s) (scanned first ${data.size} bytes):\n\n$out"
}

private fun formatFileSizeHuman(bytes: Long): String = when {
    bytes >= 1_073_741_824L -> "%.2f GB".format(bytes / 1_073_741_824.0)
    bytes >= 1_048_576L -> "%.1f MB".format(bytes / 1_048_576.0)
    bytes >= 1024L -> "%.1f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}

@Composable
internal fun GgufCard(summary: GgufSummary, modifier: Modifier) {
    Column(modifier.background(Color.White)) {
        Row(
            Modifier.fillMaxWidth().background(Color(0xFFF4F2FB)).padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(Icons.Rounded.Memory, null, tint = Indigo, modifier = Modifier.size(32.dp))
            Column(Modifier.weight(1f)) {
                Text(summary.fileName, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1)
                Text(
                    "GGUF v${summary.version} · ${formatFileSizeHuman(summary.sizeBytes)} · ${summary.tensorCount} tensors · ${summary.kvCount} keys",
                    fontSize = 12.sp,
                    color = Color(0xFF555555)
                )
            }
        }
        summary.note?.let {
            Text(it, Modifier.padding(horizontal = 16.dp, vertical = 6.dp), fontSize = 12.sp, color = Color.Gray)
        }
        HorizontalDivider()
        SelectionContainer {
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (summary.metadata.isEmpty()) {
                    item { Text("Header parsed successfully. No readable metadata entries found.", color = Color.Gray) }
                } else {
                    items(summary.metadata) { (k, v) ->
                        Column(Modifier.fillMaxWidth()) {
                            Text(k, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Indigo, fontFamily = FontFamily.Monospace)
                            Text(v, fontSize = 13.sp, color = Color(0xFF222222), fontFamily = FontFamily.Monospace)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun KeystoreCard(file: File, header: KeystoreHeader, modifier: Modifier) {
    val scope = rememberCoroutineScope()
    var password by remember(file) { mutableStateOf("") }
    var busy by remember(file) { mutableStateOf(false) }
    var error by remember(file) { mutableStateOf<String?>(null) }
    var entries by remember(file) { mutableStateOf<List<String>?>(null) }
    var showRawHex by remember(file) { mutableStateOf(false) }

    if (showRawHex) {
        val hexText = remember(file) {
            head(file, 16384).toList().chunked(8).joinToString("\n") { row ->
                row.joinToString(" ") { "%02X".format(it) }.padEnd(25) +
                    row.map { val v = it.toInt() and 0xFF; if (v in 32..126) v.toChar() else '.' }.joinToString("")
            }
        }
        TextPad(hexText, modifier)
        return
    }

    LazyColumn(
        modifier.background(Color.White).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(Icons.Rounded.Security, null, tint = Color(0xFF1B8A5A), modifier = Modifier.size(36.dp))
                Column(Modifier.weight(1f)) {
                    Text(header.fileName, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    Text(header.formatLabel, fontSize = 13.sp, color = Color(0xFF1B8A5A))
                }
            }
        }
        item {
            Surface(shape = RoundedCornerShape(12.dp), color = Color(0xFFF4F6F5), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Size: ${formatFileSizeHuman(header.sizeBytes)}", fontSize = 13.sp)
                    header.version?.let { Text("Format version: $it", fontSize = 13.sp) }
                    header.entryCount?.let { Text("Entries reported in header: $it", fontSize = 13.sp) }
                    Text("Header: ${magicPreview(file)}", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = Color.Gray)
                }
            }
        }
        item {
            Text(
                "Optional: enter the keystore password locally to list aliases and SHA-256 fingerprints. Nothing is saved or sent anywhere.",
                fontSize = 12.sp,
                color = Color.Gray
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = password,
                onValueChange = { password = it; error = null },
                label = { Text("Keystore password (optional)") },
                singleLine = true,
                isError = error != null,
                supportingText = { error?.let { Text(it) } },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth().testTag("keystore_password_input")
            )
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AyoButton(
                    onClick = {
                        busy = true
                        error = null
                        val chars = password.toCharArray()
                        scope.launch {
                            val res = unlockAndListKeystore(file, header.formatLabel, chars)
                            chars.fill('\u0000')
                            busy = false
                            res.onSuccess { entries = it }
                                .onFailure { error = it.message ?: "Could not open keystore (wrong password or unsupported format)." }
                        }
                    },
                    enabled = !busy && password.isNotEmpty(),
                    modifier = Modifier.weight(1f).testTag("keystore_inspect_button")
                ) {
                    Text(if (busy) "Reading…" else "Inspect entries")
                }
                AyoTextButton(
                    onClick = { showRawHex = true },
                    modifier = Modifier.testTag("keystore_hex_button")
                ) { Text("Hex view") }
            }
        }
        entries?.let { list ->
            item {
                HorizontalDivider()
                Text("Entries (${list.size})", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            }
            items(list) { row ->
                SelectionContainer {
                    Surface(shape = RoundedCornerShape(10.dp), color = Color(0xFFF4F2FB), modifier = Modifier.fillMaxWidth()) {
                        Text(row, Modifier.padding(12.dp), fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    }
                }
            }
        }
    }
}

@Composable
internal fun NomediaCard(file: File, name: String, modifier: Modifier) {
    val c = LocalContext.current
    Column(
        modifier.background(Color.White).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(Icons.Rounded.VisibilityOff, null, Modifier.size(64.dp), tint = Indigo)
        Text(name, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        Text(
            if (file.length() == 0L) "Valid empty marker file (0 bytes)" else "Marker file (${formatFileSizeHuman(file.length())})",
            color = Color(0xFF1B8A5A),
            fontSize = 14.sp
        )
        Text(
            "Android uses .nomedia files to tell Gallery and media apps not to scan this folder for photos, videos, or audio.",
            color = Color.Gray,
            fontSize = 14.sp,
            textAlign = TextAlign.Center
        )
        AyoTextButton(
            onClick = {
                runCatching {
                    val copy = file.copyTo(File(c.cacheDir, "converted/${name.replace('/', '_')}"), true)
                    val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension("txt") ?: "*/*"
                    val uri = FileProvider.getUriForFile(c, "${c.packageName}.fileprovider", copy)
                    c.startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Open with").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text("Open in another app") }
    }
}
