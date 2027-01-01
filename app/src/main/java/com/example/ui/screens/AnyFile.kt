package com.example.ui.screens

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.example.ui.components.*
import com.github.junrar.Archive
import org.apache.commons.compress.archivers.ArchiveEntry
import org.apache.commons.compress.archivers.ArchiveInputStream
import org.apache.commons.compress.archivers.ar.ArArchiveInputStream
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.CompressorStreamFactory
import org.apache.commons.compress.compressors.lzma.LZMACompressorInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal fun head(f: File, n: Int): ByteArray = f.inputStream().use { s ->
    val b = ByteArray(n); var got = 0
    while (got < n) { val r = s.read(b, got, n - got); if (r < 0) break; got += r }
    b.copyOf(got)
}
internal fun isText(f: File) = head(f, 4096).none { it == 0.toByte() }
internal fun readPad(f: File) = String(head(f, minOf(f.length(), 1_000_000L).toInt()))
internal fun stripRtf(s: String) = s.replace("\\par ", "\n").replace(Regex("\\\\[a-z]+-?\\d* ?|[{}]"), "")
private fun hex(f: File) = head(f, 16384).toList().chunked(8).joinToString("\n") { row ->
    row.joinToString(" ") { "%02X".format(it) }.padEnd(25) +
        row.map { val c = it.toInt(); if (c in 32..126) c.toChar() else '.' }.joinToString("")
}

/** Turns 7z, RAR, TAR and friends into a ZIP so one archive screen handles them all. */
internal fun repack(c: Context, f: File, name: String): File {
    val out = File(c.cacheDir, "repacked.zip")
    val n = name.lowercase()
    var total = 0L
    ZipOutputStream(out.outputStream().buffered()).use { zip ->
        val seen = HashSet<String>()
        fun add(path: String, data: InputStream) {
            if (!seen.add(path)) return
            zip.putNextEntry(ZipEntry(path))
            val buf = ByteArray(65536)
            while (true) {
                val r = data.read(buf)
                if (r < 0) break
                total += r
                require(total < (1L shl 30)) { "Larger than 1 GB unpacked" }
                zip.write(buf, 0, r)
            }
            zip.closeEntry()
        }
        fun walk(a: ArchiveInputStream<out ArchiveEntry>) {
            while (true) { val e = a.nextEntry ?: break; if (!e.isDirectory) add(e.name, a) }
        }
        fun unpacked(): InputStream = if (n.endsWith(".lzma") || n.endsWith(".tlz"))
            LZMACompressorInputStream(f.inputStream().buffered())
        else CompressorStreamFactory().createCompressorInputStream(f.inputStream().buffered())
        when {
            n.endsWith(".7z") -> SevenZFile.builder().setFile(f).get().use { z ->
                while (true) { val e = z.nextEntry ?: break; if (!e.isDirectory) add(e.name, z.getInputStream(e)) }
            }
            n.endsWith(".rar") -> Archive(f).use { a ->
                a.fileHeaders.filter { !it.isDirectory }.forEach { h ->
                    a.getInputStream(h).use { add(h.fileName.replace('\\', '/'), it) }
                }
            }
            n.endsWith(".tar") -> TarArchiveInputStream(f.inputStream().buffered()).use { walk(it) }
            n.endsWith(".deb") -> ArArchiveInputStream(f.inputStream().buffered()).use { walk(it) }
            ".tar." in n || listOf(".tgz", ".tbz", ".tbz2", ".txz", ".tlz", ".taz").any { n.endsWith(it) } ->
                TarArchiveInputStream(unpacked()).use { walk(it) }
            else -> unpacked().use { add(name.substringBeforeLast('.'), it) }
        }
    }
    return out
}

private val PinColors = listOf(Color(0xFFC62828), Color(0xFF1565C0), Color(0xFF2E7D32),
    Color(0xFF6A1B9A), Color(0xFFD84315), Color(0xFF00838F))

/** Every match of every term gets bold, colored text. */
private fun highlight(line: String, terms: List<String>): AnnotatedString = buildAnnotatedString {
    append(line)
    terms.forEachIndexed { n, term ->
        val color = PinColors[n % PinColors.size]
        var at = line.indexOf(term, ignoreCase = true)
        while (at >= 0) {
            addStyle(SpanStyle(color = color, fontWeight = FontWeight.Bold, background = color.copy(alpha = 0.15f)),
                at, at + term.length)
            at = line.indexOf(term, at + term.length, ignoreCase = true)
        }
    }
}

@Composable
private fun PadChip(label: String, on: Boolean = false, click: () -> Unit) {
    Text(label,
        Modifier.padding(end = 6.dp)
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(8.dp))
            .background(if (on) Color(0xFF5B4BE0) else Color(0xFFEDEAF6))
            .clickable(onClick = click).padding(horizontal = 10.dp, vertical = 6.dp),
        color = if (on) Color.White else Color(0xFF4A3F8F), fontSize = 12.sp, maxLines = 1)
}

@Composable
internal fun TextPad(
    text: String,
    modifier: Modifier,
    copyLabel: String = "Copy",
    onCopyOverride: (() -> Unit)? = null,
    extraActionLabel: String? = null,
    onExtraAction: (() -> Unit)? = null,
    statusMessage: String? = null
) {
    val lines = remember(text) { text.split('\n').flatMap { it.chunked(2000).ifEmpty { listOf("") } } }
    var zoom by remember { mutableStateOf(1f) }
    var panX by remember { mutableStateOf(0f) }
    var wrap by remember { mutableStateOf(true) }
    var only by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf(false) }
    var find by remember { mutableStateOf("") }
    var localStatus by remember(text) { mutableStateOf<String?>(null) }
    var showLargeCopyDialog by remember(text) { mutableStateOf(false) }
    val ctx = LocalContext.current
    // Pins are saved, so they stay until they are removed
    val prefs = ctx.getSharedPreferences("pins", Context.MODE_PRIVATE)
    var pins by remember { mutableStateOf(prefs.getString("list", "").orEmpty().split('\n').filter { it.isNotEmpty() }) }
    fun save(list: List<String>) {
        pins = list
        prefs.edit().putString("list", list.joinToString("\n")).apply()
    }
    val typed = if (search) find.trim() else ""
    val terms = if (typed.isEmpty() || pins.any { it.equals(typed, true) }) pins else pins + typed
    val found = remember(lines, terms, only) {
        lines.withIndex().filter { line -> !only || terms.isEmpty() || terms.any { line.value.contains(it, true) } }
    }
    val activeStatus = statusMessage ?: localStatus
    Column(modifier.background(Color.White)) {
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            PadChip("\uD83D\uDD0D Find", search) { search = !search }
            PadChip("Wrap", wrap) { wrap = !wrap; panX = 0f }
            PadChip("Matches", only) { only = !only }
            PadChip(copyLabel) {
                if (onCopyOverride != null) {
                    onCopyOverride()
                } else if (text.length <= 250_000) {
                    val ok = com.example.packettracer.PacketTracerExport.copyPlainTextToClipboard(ctx, "Text", text)
                    localStatus = if (ok) {
                        val kb = (text.length / 1024).coerceAtLeast(1)
                        "Copied all ($kb KB)"
                    } else {
                        showLargeCopyDialog = true
                        null
                    }
                } else {
                    showLargeCopyDialog = true
                }
            }
            if (extraActionLabel != null && onExtraAction != null) {
                PadChip(extraActionLabel, on = true, click = onExtraAction)
            }
            if (zoom != 1f) PadChip("${(zoom * 100).toInt()}% reset") { zoom = 1f; panX = 0f }
        }
        if (activeStatus != null) {
            Text(
                text = activeStatus,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp),
                fontSize = 11.5.sp,
                color = Color(0xFF0E8A5F),
                fontWeight = FontWeight.Medium
            )
        }
        if (search) Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicTextField(find, { find = it.replace("\n", "") },
                Modifier.weight(1f).padding(end = 6.dp).clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFFF1F1F4)).padding(horizontal = 10.dp, vertical = 7.dp),
                singleLine = true, textStyle = TextStyle(fontSize = 14.sp, color = Color.Black),
                decorationBox = { field ->
                    Box {
                        if (find.isEmpty()) Text("Find in file", color = Color.Gray, fontSize = 14.sp)
                        field()
                    }
                })
            PadChip("\uD83D\uDCCD Pin", typed.isNotEmpty()) {
                if (typed.isNotEmpty()) {
                    if (pins.none { it.equals(typed, true) }) save(pins + typed)
                    find = ""
                }
            }
        }
        if (pins.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 6.dp, vertical = 2.dp)) {
            pins.forEachIndexed { n, pin ->
                Text("\u2715 $pin",
                    Modifier.padding(end = 6.dp).clip(RoundedCornerShape(8.dp))
                        .background(PinColors[n % PinColors.size]).clickable { save(pins - pin) }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    color = Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp)
            }
        }
        val list = rememberLazyListState()
        val side = rememberScrollState()
        val numberWidth = ((lines.size.toString().length * 8 + 8) * LocalDensity.current.fontScale).dp
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            // Zooming in magnifies the page, zooming out fits more text in
            val screen = constraints.maxWidth.toFloat()
            val room = if (wrap) (screen * (zoom - 1f)).coerceAtLeast(0f) else 0f
            val pageWidth = maxWidth * maxOf(zoom, 1f)
            val across = rememberScrollableState { d ->
                val old = panX
                val limit = if (wrap) (screen * (zoom - 1f)).coerceAtLeast(0f) else 0f
                panX = (old - d).coerceIn(0f, limit)
                old - panX
            }
            Box(Modifier.fillMaxSize().pointerInput(wrap) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    do {
                        val e = awaitPointerEvent(PointerEventPass.Initial)
                        if (e.changes.count { it.pressed && it.previousPressed } > 1) {
                            val z = (zoom * e.calculateZoom()).coerceIn(0.4f, 5f)
                            val f = z / zoom
                            val mid = e.calculateCentroid(useCurrent = false)
                            val move = e.calculatePan()
                            zoom = z
                            panX = ((panX + mid.x) * f - mid.x - move.x)
                                .coerceIn(0f, (size.width * (z - 1f)).coerceAtLeast(0f))
                            val y = (list.firstVisibleItemScrollOffset + mid.y) * f - mid.y - move.y
                            list.requestScrollToItem(list.firstVisibleItemIndex, y.toInt())
                            e.changes.forEach { it.consume() }
                        }
                    } while (e.changes.any { it.pressed })
                }
            }.scrollable(across, Orientation.Horizontal, enabled = wrap).clipToBounds()) {
                SelectionContainer {
                    LazyColumn(
                        if (wrap) Modifier.wrapContentWidth(Alignment.Start, unbounded = true).width(pageWidth)
                            .fillMaxHeight().offset { IntOffset(-panX.coerceIn(0f, room).toInt(), 0) }
                        else Modifier.fillMaxSize().horizontalScroll(side),
                        state = list
                    ) {
                        items(found) { (i, line) ->
                            Row(Modifier.padding(horizontal = 4.dp)) {
                                Text("${i + 1}", Modifier.width(numberWidth * zoom), color = Color.Gray,
                                    fontSize = (11 * zoom).sp, lineHeight = (18 * zoom).sp,
                                    fontFamily = FontFamily.Monospace, maxLines = 1, softWrap = false)
                                Text(highlight(line, terms), fontSize = (13 * zoom).sp, lineHeight = (18 * zoom).sp,
                                    fontFamily = FontFamily.Monospace, softWrap = wrap)
                            }
                        }
                    }
                }
            }
        }
    }
    if (showLargeCopyDialog) {
        LargeTextCopyDialog(
            text = text,
            onDismiss = { showLargeCopyDialog = false }
        )
    }
}

@Composable
private fun LargeTextCopyDialog(
    text: String,
    onDismiss: () -> Unit
) {
    val ctx = LocalContext.current
    val chunkSize = 250_000
    val totalParts = remember(text) {
        ((text.length.toLong() + chunkSize - 1L) / chunkSize).toInt().coerceAtLeast(1)
    }
    val copiedParts = remember(text) { mutableStateListOf<Int>() }
    var nextPart by remember(text) { mutableIntStateOf(0) }
    var feedback by remember(text) { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Copy Full Text (${text.length / 1024} KB)") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Android's clipboard holds about 250 KB per paste. Share the full text as a file or copy every part in order.",
                    fontSize = 13.sp,
                    color = Color(0xFF475569)
                )
                Button(
                    onClick = {
                        runCatching {
                            val dir = File(ctx.cacheDir, "converted").apply { mkdirs() }
                            val f = File(dir, "full_text.txt")
                            f.writeText(text, Charsets.UTF_8)
                            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", f)
                            val share = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_STREAM, uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            ctx.startActivity(Intent.createChooser(share, "Share full text").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }.onFailure { feedback = "Share failed: ${it.message}" }
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) {
                    Text("Share Full .txt File")
                }
                Text(
                    "Copy in Parts (${copiedParts.size}/$totalParts copied):",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF0F172A)
                )
                FilledTonalButton(
                    onClick = {
                        val idx = nextPart.coerceIn(0, totalParts - 1)
                        val start = idx * chunkSize
                        val end = minOf(text.length, start + chunkSize)
                        val ok = com.example.packettracer.PacketTracerExport.copyPlainTextToClipboard(
                            ctx, "Part ${idx + 1}/$totalParts", text.substring(start, end)
                        )
                        if (ok) {
                            if (idx !in copiedParts) copiedParts.add(idx)
                            feedback = "Copied part ${idx + 1} of $totalParts (${(end - start) / 1024} KB)."
                            if (idx + 1 < totalParts) nextPart = idx + 1
                        } else {
                            feedback = "Clipboard rejected this part. Try Share Full .txt File."
                        }
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) {
                    Text("Copy Part ${nextPart + 1} of $totalParts")
                }
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    for (idx in 0 until totalParts) {
                        val done = idx in copiedParts
                        PadChip(if (done) "✓ ${idx + 1}" else "${idx + 1}", on = idx == nextPart) {
                            nextPart = idx
                            val start = idx * chunkSize
                            val end = minOf(text.length, start + chunkSize)
                            if (com.example.packettracer.PacketTracerExport.copyPlainTextToClipboard(
                                    ctx, "Part ${idx + 1}/$totalParts", text.substring(start, end)
                                )
                            ) {
                                if (idx !in copiedParts) copiedParts.add(idx)
                                feedback = "Copied part ${idx + 1} of $totalParts (${(end - start) / 1024} KB)."
                            }
                        }
                    }
                }
                feedback?.let {
                    Text(it, fontSize = 12.sp, color = Color(0xFF0E8A5F), fontWeight = FontWeight.Medium)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Done") }
        }
    )
}

@Composable
internal fun FileCard(file: File, name: String, modifier: Modifier) {
    val c = LocalContext.current
    var pad by remember(file) { mutableStateOf<String?>(null) }
    val text = pad
    if (text != null) { TextPad(text, modifier); return }
    val preview = remember(file) { magicPreview(file) }
    Column(modifier.background(Color.White).padding(24.dp), Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
        Alignment.CenterHorizontally) {
        Icon(Icons.Rounded.Description, null, Modifier.size(72.dp), tint = Indigo)
        Text(name, fontSize = 18.sp)
        Text("%.1f KB. No visual preview for this format.".format(file.length() / 1024.0), color = Color.Gray)
        Text("Header: $preview", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = Color.Gray)
        AyoButton({
            runCatching {
                val copy = file.copyTo(File(c.cacheDir, "converted/${name.replace('/', '_')}"), true)
                val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(copy.extension.lowercase()) ?: "*/*"
                val uri = FileProvider.getUriForFile(c, "${c.packageName}.fileprovider", copy)
                c.startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Open with").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }, Modifier.fillMaxWidth()) { Text("Open in another app") }
        AyoTextButton({ pad = readPad(file) }, Modifier.fillMaxWidth()) { Text("View as text") }
        AyoTextButton({ pad = extractPrintableStrings(file) }, Modifier.fillMaxWidth()) { Text("Scan readable strings") }
        AyoTextButton({ pad = hex(file) }, Modifier.fillMaxWidth()) { Text("Hex view") }
    }
}
