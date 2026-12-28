package com.example.ui.screens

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
internal fun TextPad(text: String, modifier: Modifier) {
    val lines = remember(text) { text.split('\n').flatMap { it.chunked(2000).ifEmpty { listOf("") } } }
    var size by remember { mutableStateOf(13) }
    var wrap by remember { mutableStateOf(true) }
    var only by remember { mutableStateOf(false) }
    var find by remember { mutableStateOf("") }
    val clip = LocalClipboardManager.current
    // Pins are saved, so they stay until they are removed
    val prefs = LocalContext.current.getSharedPreferences("pins", Context.MODE_PRIVATE)
    var pins by remember { mutableStateOf(prefs.getString("list", "").orEmpty().split('\n').filter { it.isNotEmpty() }) }
    fun save(list: List<String>) {
        pins = list
        prefs.edit().putString("list", list.joinToString("\n")).apply()
    }
    val typed = find.trim()
    val terms = if (typed.isEmpty() || pins.any { it.equals(typed, true) }) pins else pins + typed
    val found = remember(lines, terms, only) {
        lines.withIndex().filter { line -> !only || terms.isEmpty() || terms.any { line.value.contains(it, true) } }
    }
    Column(modifier.background(Color.White)) {
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(4.dp)) {
            AyoTextButton({ wrap = !wrap }) { Text(if (wrap) "No wrap" else "Wrap") }
            AyoTextButton({ size = maxOf(9, size - 2) }) { Text("A-") }
            AyoTextButton({ size = minOf(27, size + 2) }) { Text("A+") }
            AyoTextButton({ only = !only }) { Text(if (only) "All lines" else "Matches only") }
            AyoTextButton({ clip.setText(AnnotatedString(text.take(200_000))) }) { Text("Copy") }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(find, { find = it.replace("\n", "") }, Modifier.weight(1f),
                placeholder = { Text("Find in file") }, singleLine = true, shape = AyoShape)
            AyoButton({
                if (pins.none { it.equals(typed, true) }) save(pins + typed)
                find = ""
            }, Modifier.padding(start = 8.dp), enabled = typed.isNotEmpty()) { Text("\uD83D\uDCCD Pin") }
        }
        if (pins.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 6.dp)) {
            pins.forEachIndexed { n, pin ->
                Text("\u2715  $pin",
                    Modifier.padding(end = 8.dp).clip(RoundedCornerShape(10.dp))
                        .background(PinColors[n % PinColors.size]).clickable { save(pins - pin) }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    color = Color.White, fontWeight = FontWeight.Bold)
            }
        }
        val side = rememberScrollState()
        SelectionContainer {
            LazyColumn(if (wrap) Modifier.fillMaxSize() else Modifier.fillMaxSize().horizontalScroll(side)) {
                items(found) { (i, line) ->
                    Row(Modifier.padding(horizontal = 6.dp)) {
                        Text("${i + 1}", Modifier.width(44.dp), color = Color.Gray, fontSize = size.sp, fontFamily = FontFamily.Monospace)
                        Text(highlight(line, terms), fontSize = size.sp, fontFamily = FontFamily.Monospace, softWrap = wrap)
                    }
                }
            }
        }
    }
}

@Composable
internal fun FileCard(file: File, name: String, modifier: Modifier) {
    val c = LocalContext.current
    var pad by remember(file) { mutableStateOf<String?>(null) }
    val text = pad
    if (text != null) { TextPad(text, modifier); return }
    Column(modifier.background(Color.White).padding(24.dp), Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
        Alignment.CenterHorizontally) {
        Icon(Icons.Rounded.Description, null, Modifier.size(72.dp), tint = Indigo)
        Text(name, fontSize = 18.sp)
        Text("%.1f KB. No visual preview for this format.".format(file.length() / 1024.0), color = Color.Gray)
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
        AyoTextButton({ pad = hex(file) }, Modifier.fillMaxWidth()) { Text("Hex view") }
    }
}
