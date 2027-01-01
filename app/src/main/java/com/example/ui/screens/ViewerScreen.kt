package com.example.ui.screens

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.graphics.*
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.WebView
import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.ViewerLibraryStore
import com.example.data.ViewerSavedFile
import com.example.data.ViewerUpdateResult
import com.example.ui.components.AyoButton
import com.example.ui.components.AyoGradient
import com.example.ui.components.AyoPullToRefreshBox
import com.example.ui.components.GradientHeader
import kotlinx.coroutines.*
import java.io.File
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

private sealed class View_ {
    class Other(val file: File) : View_()
    class Apk(val info: ApkInfo) : View_()
    class Locked(val file: File) : View_()
    class Rescue(val file: File, val uri: Uri, val displayName: String, val reason: String) : View_()
    class Archive(val file: File, val names: List<String>) : View_()
    class Words(val text: String) : View_()
    class Pdf(val file: File, val pages: Int) : View_()
    class Picture(val bitmap: Bitmap) : View_()
    class Html(val text: String) : View_()
    class Web(val page: File) : View_()
    class Media(val file: File) : View_()
    class Gguf(val summary: GgufSummary) : View_()
    class Keystore(val file: File, val header: KeystoreHeader) : View_()
    class Nomedia(val file: File, val name: String) : View_()
    class PacketTracer(val doc: com.example.packettracer.PtDocument) : View_()
    class PacketTracerError(val failure: com.example.packettracer.PacketTracerDecodeResult.Failure) : View_()
}

private const val MAX = 400_000

private fun ZipFile.text(name: String) =
    getEntry(name)?.let { getInputStream(it).readBytes().toString(Charsets.UTF_8) } ?: ""

private fun strip(xml: String) = xml
    .replace(Regex("</(w:p|a:p|text:p|text:h|table:table-row|p|div)>"), "\n")
    .replace(Regex("<[^>]*>"), "")
    .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
    .replace("&apos;", "'").replace("&amp;", "&")

private fun tags(xml: String, tag: String): List<Element> {
    if (xml.isEmpty()) return emptyList()
    val n = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(xml.byteInputStream()).getElementsByTagName(tag)
    return (0 until n.length).map { n.item(it) as Element }
}

private fun numbered(z: ZipFile, prefix: String) = z.entries().toList().map { it.name }
    .filter { it.startsWith(prefix) && it.endsWith(".xml") }
    .sortedBy { it.removePrefix(prefix).removeSuffix(".xml").toIntOrNull() ?: 0 }

private fun xlsx(z: ZipFile): String {
    val shared = tags(z.text("xl/sharedStrings.xml"), "si").map { it.textContent }
    val out = StringBuilder()
    for (sheet in numbered(z, "xl/worksheets/sheet")) {
        out.append("\n== ${sheet.substringAfterLast('/')} ==\n")
        for (row in tags(z.text(sheet), "row")) {
            val cells = row.getElementsByTagName("c")
            for (i in 0 until cells.length) {
                val cell = cells.item(i) as Element
                val v = cell.textContent
                val value = if (cell.getAttribute("t") == "s") shared.getOrElse(v.toIntOrNull() ?: -1) { v } else v
                out.append(cell.getAttribute("r")).append(": ").append(value).append("   ")
            }
            out.append('\n')
            if (out.length > MAX) return out.toString()
        }
    }
    return out.toString()
}

private fun database(f: File): String {
    val out = StringBuilder()
    SQLiteDatabase.openDatabase(f.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
        val names = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
        for (t in names) {
            out.append("\n== $t (first 100 rows) ==\n")
            db.rawQuery("SELECT * FROM \"${t.replace("\"", "\"\"")}\" LIMIT 100", null).use { c ->
                out.append(c.columnNames.joinToString(" | ")).append('\n')
                while (c.moveToNext() && out.length < MAX) {
                    out.append((0 until c.columnCount).joinToString(" | ") {
                        if (c.getType(it) == Cursor.FIELD_TYPE_BLOB) "[blob]" else c.getString(it) ?: "null"
                    }).append('\n')
                }
            }
        }
    }
    return out.toString()
}

private fun raw(f: File): String {
    val bytes = f.inputStream().use { s ->
        val b = ByteArray(MAX)
        var n = 0
        while (n < MAX) { val r = s.read(b, n, MAX - n); if (r < 0) break; n += r }
        b.copyOf(n)
    }
    if (bytes.size > 1 && bytes[0] == (-1).toByte() && bytes[1] == (-2).toByte()) return String(bytes, Charsets.UTF_16)
    if (bytes.take(4096).none { it == 0.toByte() }) return String(bytes, Charsets.UTF_8)
    return "Binary file, first 4 KB shown as hex\n\n" + bytes.take(4096).chunked(8).joinToString("\n") { row ->
        row.joinToString(" ") { "%02X".format(it) }.padEnd(25) +
            row.map { val ch = it.toInt().toChar(); if (ch in ' '..'~') ch else '.' }.joinToString("")
    }
}

private fun pdf(f: File): View_ = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
    PdfRenderer(fd).use { View_.Pdf(f, it.pageCount) }
}

private fun unlock(c: Context, f: File, pass: String): View_ {
    com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(c)
    val out = File(c.cacheDir, "unlocked.pdf")
    com.tom_roush.pdfbox.pdmodel.PDDocument.load(f, pass).use { it.isAllSecurityToBeRemoved = true; it.save(out) }
    return pdf(out)
}

private data class OpenedDoc(
    val name: String,
    val resolvedExt: String,
    val rawFile: File,
    val view: View_
)

private fun packetTracerExtFromName(name: String): String? {
    val lower = name.lowercase().trim()
    val direct = lower.substringAfterLast('.', "")
    if (direct == "pka" || direct == "pkt") return direct
    val hasWrapper = lower.endsWith(".txt") || lower.endsWith(".bin") ||
        lower.endsWith(".dat") || lower.endsWith(".tmp") || lower.endsWith(".download")
    if (!hasWrapper) return null
    val inner = lower.substringBeforeLast('.').substringAfterLast('.', "")
    return inner.takeIf { it == "pka" || it == "pkt" }
}

private fun openLocalFile(
    c: Context,
    f: File,
    sourceUri: Uri,
    displayName: String,
    declaredExt: String = "",
    allowAutoRescue: Boolean = true,
    forcePacketTracer: Boolean = false
): OpenedDoc {
    val ptExt = packetTracerExtFromName(displayName)
    val declared = ptExt ?: declaredExt.ifBlank {
        displayName.substringAfterLast('.', "").lowercase().filter { it.isLetterOrDigit() }
    }
    var resolvedExt = if (forcePacketTracer) {
        ptExt ?: declared.takeUnless { it.isBlank() || it == "txt" || it == "bin" || it == "dat" } ?: "pka"
    } else {
        declared.ifEmpty { "file" }
    }
    fun broken(reason: String, fallback: (() -> View_)? = null): View_ =
        if (allowAutoRescue) View_.Rescue(f, sourceUri, displayName, reason)
        else fallback?.invoke() ?: View_.Other(f)

    fun zip(read: (ZipFile) -> String): View_ = try {
        View_.Words(ZipFile(f).use(read))
    } catch (_: Throwable) {
        broken("Damaged document archive")
    }

    fun isValidOleOrTabularXls(): Boolean {
        val h = head(f, 16)
        if (h.size < 4) return false
        val isOle = h[0] == 0xD0.toByte() && h[1] == 0xCF.toByte() && h[2] == 0x11.toByte() && h[3] == 0xE0.toByte()
        val isZip = h[0] == 0x50.toByte() && h[1] == 0x4B.toByte()
        return isOle || isZip || isText(f)
    }

    fun view(ext: String): View_ = when (ext) {
        "pdf" -> try {
            pdf(f)
        } catch (_: SecurityException) {
            View_.Locked(f)
        } catch (_: Throwable) {
            broken("Damaged PDF file")
        }
        "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "ico", "avif", "dng", "cr2", "nef", "arw" -> {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.path, o)
            o.inSampleSize = 1
            if (o.outWidth > 0 && o.outHeight > 0) {
                while (maxOf(o.outWidth, o.outHeight) / o.inSampleSize > 3000) o.inSampleSize *= 2
            }
            o.inJustDecodeBounds = false
            val bmp = runCatching { BitmapFactory.decodeFile(f.path, o) }.getOrNull()
            bmp?.let { View_.Picture(it) } ?: broken("Corrupted or truncated image")
        }
        "docx", "docm", "xlsx", "xlsm", "pptx" -> try {
            ZipFile(f).use { z -> require(z.entries().hasMoreElements()) { "Empty archive" } }
            View_.Web(office(c, f, ext))
        } catch (_: Throwable) {
            broken("Damaged Office document")
        }
        "xls" -> try {
            require(isValidOleOrTabularXls()) { "Invalid XLS header" }
            View_.Web(xls(c, f))
        } catch (_: Throwable) {
            broken("Damaged Excel spreadsheet")
        }
        "doc", "ppt" -> {
            val h = head(f, 8)
            val isOle = h.size >= 4 && h[0] == 0xD0.toByte() && h[1] == 0xCF.toByte() && h[2] == 0x11.toByte() && h[3] == 0xE0.toByte()
            if (!isOle && allowAutoRescue) broken("Damaged legacy Office document") else View_.Other(f)
        }
        "rtf" -> View_.Words(stripRtf(readPad(f)))
        "7z", "rar", "tar", "gz", "tgz", "bz2", "tbz", "tbz2", "xz", "txz", "lzma", "tlz", "lz4", "z", "taz", "deb" -> try {
            val packed = repack(c, f, if (displayName.endsWith(".$ext", true)) displayName else "$displayName.$ext")
            View_.Archive(packed, ZipFile(packed).use { z -> z.entries().toList().map { it.name } })
        } catch (_: Throwable) {
            broken("Corrupted archive")
        }
        "odt", "ods", "odp" -> zip { strip(it.text("content.xml")) }
        "apk" -> {
            val info = readApk(c, f, displayName)
            if (!info.valid && allowAutoRescue) broken("Damaged APK package") else View_.Apk(info)
        }
        "zip", "jar", "epub", "aab", "xapk", "apks", "apkm", "ipa", "war", "ear", "cbz", "3mf", "usdz", "pages" -> try {
            val names = ZipFile(f).use { z -> z.entries().toList().filterNot { it.isDirectory }.map { it.name } }
            View_.Archive(f, names)
        } catch (_: Throwable) {
            broken("Corrupted ZIP archive")
        }
        "db", "sqlite", "sqlite3" -> try {
            View_.Words(database(f))
        } catch (_: Throwable) {
            broken("Damaged SQLite database")
        }
        "dbjournal", "dbwal", "wal", "journal" -> View_.Words(parseDbJournalSummary(f))
        "gguf" -> try {
            f.inputStream().use { View_.Gguf(parseGgufHeader(it, displayName, f.length())) }
        } catch (_: Throwable) {
            broken("Damaged GGUF model header")
        }
        "jks", "jceks", "keystore", "bks", "p12", "pfx" -> View_.Keystore(f, inspectKeystoreHeader(f, displayName))
        "rels" -> View_.Words(parseRelsSummary(readPad(f)))
        "xml" -> if (com.example.sniff(f) == "pkt") view("pkt") else View_.Words(readPad(f))
        "nomedia" -> View_.Nomedia(f, displayName)
        "pka", "pkt" -> {
            val bytes = f.readBytes()
            when (val res = com.example.packettracer.PacketTracerCrypto.decodeBytes(bytes, displayName, c.cacheDir)) {
                is com.example.packettracer.PacketTracerDecodeResult.Success -> {
                    val parsed = com.example.packettracer.PacketTracerParser.parse(displayName, res)
                    View_.PacketTracer(parsed.copy(sourcePath = f.absolutePath))
                }
                is com.example.packettracer.PacketTracerDecodeResult.Failure -> View_.PacketTracerError(res)
            }
        }
        "dot" -> {
            val h = head(f, 8)
            val isOle = h.size >= 4 && h[0] == 0xD0.toByte() && h[1] == 0xCF.toByte() && h[2] == 0x11.toByte() && h[3] == 0xE0.toByte()
            if (isOle) View_.Other(f) else if (isText(f)) View_.Words(readPad(f)) else View_.Other(f)
        }
        "html", "htm", "xhtml", "svg" -> View_.Html(f.readText())
        "mp4", "mkv", "webm", "3gp", "mp3", "wav", "ogg", "m4a", "flac", "aac", "opus", "oga", "mid", "midi", "amr", "mka", "m4v", "mov", "3g2", "mpg", "mpeg", "avi", "flv", "wmv" -> View_.Media(f)
        "csv", "tsv" -> View_.Web(csvPage(c.cacheDir, raw(f), ext))
        // No extension, or one we don't know (e.g. .temp, .tmp, .dat, .data, .tnote, .database): detect by real file content
        else -> {
            val detected = com.example.sniff(f)?.takeIf { it != ext }
            if (detected != null) {
                resolvedExt = detected
                view(detected)
            } else if (displayName.equals(".nomedia", ignoreCase = true) || displayName.endsWith(".nomedia", ignoreCase = true)) {
                resolvedExt = "nomedia"
                View_.Nomedia(f, displayName)
            } else if (f.length() == 0L) {
                broken("Empty or broken file")
            } else if (isText(f)) {
                View_.Words(readPad(f))
            } else {
                View_.Other(f)
            }
        }
    }
    val viewResult = try {
        view(if (forcePacketTracer && declared != "pkt") "pka" else declared)
    } catch (e: Throwable) {
        if (forcePacketTracer) {
            View_.PacketTracerError(
                com.example.packettracer.PacketTracerDecodeResult.Failure(
                    fileName = displayName,
                    fileSizeBytes = f.length(),
                    stage = "Viewer Open",
                    message = e.message ?: "Could not inspect Packet Tracer file.",
                    technicalDetail = e.stackTraceToString().take(800)
                )
            )
        } else {
            broken(e.message ?: "Unreadable file")
        }
    }
    return OpenedDoc(displayName, resolvedExt, f, viewResult)
}

private fun querySizeBytes(c: Context, uri: Uri): Long = runCatching {
    c.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
        if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else -1L
    } ?: -1L
}.getOrDefault(-1L)

private fun open(c: Context, uri: Uri, allowAutoRescue: Boolean = true, forcePacketTracer: Boolean = false): OpenedDoc {
    val name = runCatching {
        c.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment ?: "file"
    val declared = packetTracerExtFromName(name)
        ?: name.substringAfterLast('.', "").lowercase().filter { it.isLetterOrDigit() }
    val sizeBytes = querySizeBytes(c, uri)
    // Stream GGUF headers directly so multi-GB LLM models open instantly without filling cache.
    if (!forcePacketTracer) {
        val peek = runCatching {
            c.contentResolver.openInputStream(uri)?.use { s ->
                val b = ByteArray(4)
                var got = 0
                while (got < 4) { val n = s.read(b, got, 4 - got); if (n < 0) break; got += n }
                b.copyOf(got)
            }
        }.getOrNull() ?: ByteArray(0)
        val isGguf = declared == "gguf" || String(peek, Charsets.ISO_8859_1) == "GGUF"
        if (isGguf) {
            val summary = c.contentResolver.openInputStream(uri)?.use {
                parseGgufHeader(it, name, sizeBytes.coerceAtLeast(0L))
            } ?: error("Could not read GGUF model header.")
            return OpenedDoc(name, "gguf", File(c.cacheDir, "viewer.gguf"), View_.Gguf(summary))
        }
    }
    val f = File(c.cacheDir, if (declared.isNotEmpty()) "viewer.$declared" else "viewer.bin")
    val input = c.contentResolver.openInputStream(uri) ?: error("Could not read this file.")
    input.use { i -> f.outputStream().use { i.copyTo(it) } }
    return openLocalFile(c, f, uri, name, declared, allowAutoRescue, forcePacketTracer)
}

private fun extractAll(c: Context, a: View_.Archive, done: (Float) -> Unit): String {
    if (android.os.Build.VERSION.SDK_INT < 29) return "Extract all needs Android 10 or newer"
    val root = "Download/Ayo Converter/Extracted ${System.currentTimeMillis()}/"
    if (a.names.size > 10_000) return "Not extracted: more than 10,000 files"
    var total = 0L
    val buffer = ByteArray(65536)
    ZipFile(a.file).use { z ->
        val files = a.names.filterNot { ".." in it.split('/') }
        for ((index, name) in files.withIndex()) {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name.substringAfterLast('/'))
                put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, root + name.substringBeforeLast('/', ""))
            }
            val entry = z.getEntry(name) ?: continue
            val uri = c.contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return "Could not create extracted file in Downloads"
            val out = c.contentResolver.openOutputStream(uri)
                ?: return "Could not write extracted file to Downloads"
            out.use { o ->
                z.getInputStream(entry).use { input ->
                    while (total <= 1L shl 30) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        o.write(buffer, 0, n)
                    }
                }
            }
            if (total > 1L shl 30) {
                c.contentResolver.delete(uri, null, null)
                return "Stopped at 1 GB. Not all files were extracted"
            }
            done((index + 1f) / files.size)
        }
    }
    return "Saved to $root"
}

@Composable
private fun ArchiveList(a: View_.Archive, modifier: Modifier, openFile: (Uri) -> Unit) {
    val c = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var dir by remember(a) { mutableStateOf("") }
    var status by remember(a) { mutableStateOf("") }
    var progress by remember(a) { mutableStateOf<Float?>(null) }
    val rows = a.names.filter { it.startsWith(dir) }
        .map { val r = it.removePrefix(dir); if ('/' in r) r.substringBefore('/') + "/" else r }
        .distinct().sortedBy { !it.endsWith("/") }
    Column(modifier.padding(horizontal = 12.dp)) {
        ZipHeader(a, a.names.size, progress)
        ExtractButton(progress) {
            progress = 0f
            status = ""
            scope.launch {
                try {
                    status = withContext(Dispatchers.IO) { extractAll(c, a) { progress = it } }
                    progress = if (status.startsWith("Saved")) 1f else null
                } catch (e: Exception) {
                    progress = null
                    status = "Failed: ${e.message}"
                }
            }
        }
        Row(Modifier.padding(vertical = 8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            if (dir.isNotEmpty()) TileButton(Icons.AutoMirrored.Rounded.ArrowBack, "Back", Indigo) {
                val up = dir.dropLast(1).substringBeforeLast('/', "")
                dir = if (up.isEmpty()) "" else "$up/"
            }
            Text(if (dir.isEmpty()) "All files" else dir.removeSuffix("/"), Modifier.weight(1f).padding(horizontal = 4.dp), maxLines = 1)
        }
        if (status.isNotEmpty()) Text(status, fontSize = 12.sp)
        LazyColumn {
            items(rows) { name ->
                ZipRow(name) {
                    if (name.endsWith("/")) dir += name else scope.launch {
                        try {
                            val out = withContext(Dispatchers.IO) {
                                val out = File(c.cacheDir, "entry/" + File(name).name)
                                out.parentFile?.mkdirs()
                                ZipFile(a.file).use { z ->
                                    val entry = z.getEntry(dir + name) ?: error("Entry not found in archive.")
                                    z.getInputStream(entry).use { i -> out.outputStream().use { i.copyTo(it) } }
                                }
                                out
                            }
                            openFile(Uri.fromFile(out))
                        } catch (e: Exception) { status = "Cannot open: ${e.message}" }
                    }
                }
            }
        }
    }
}

@Composable
private fun PdfPage(file: File, index: Int) {
    // About 2400 px wide, rendered off the main thread
    val bitmap by androidx.compose.runtime.produceState<Bitmap?>(null, file, index) {
        value = withContext(Dispatchers.IO) {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                PdfRenderer(fd).use { r ->
                    r.openPage(index).use { p ->
                        val scale = minOf(2400f / p.width, 4000f / p.height)
                        Bitmap.createBitmap((p.width * scale).toInt(), (p.height * scale).toInt(), Bitmap.Config.ARGB_8888).also {
                            it.eraseColor(Color.WHITE)
                            p.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        }
                    }
                }
            }
        }
    }
    bitmap?.let {
        Image(it.asImageBitmap(), "Page ${index + 1}", Modifier.fillMaxWidth(), contentScale = ContentScale.FillWidth)
    } ?: androidx.compose.foundation.layout.Box(Modifier.fillMaxWidth().aspectRatio(0.707f))
}

@Composable
private fun ViewerBar(title: String, badge: String, actions: @Composable RowScope.() -> Unit) {
    Surface(color = androidx.compose.ui.graphics.Color.White, shadowElevation = 3.dp) {
        Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 2.dp, top = 2.dp, bottom = 2.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text(badge.take(4).uppercase(),
                Modifier.clip(RoundedCornerShape(10.dp)).background(AyoGradient).padding(horizontal = 6.dp, vertical = 4.dp),
                color = androidx.compose.ui.graphics.Color.White, fontSize = 11.sp)
            Text(title, Modifier.weight(1f).padding(horizontal = 10.dp), maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            actions()
        }
    }
}

// Pinch to zoom at the fingers, drag to move around
@Composable
private fun ZoomImage(bitmap: Bitmap, name: String, modifier: Modifier) {
    var zoom by remember(bitmap) { mutableStateOf(1f) }
    var at by remember(bitmap) { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    Box(modifier.clipToBounds().pointerInput(bitmap) {
        detectTransformGestures { mid, pan, change, _ ->
            val z = (zoom * change).coerceIn(1f, 8f)
            val to = mid - (mid - at) * (z / zoom) + pan
            at = androidx.compose.ui.geometry.Offset(to.x.coerceIn(size.width * (1f - z), 0f), to.y.coerceIn(size.height * (1f - z), 0f))
            zoom = z
        }
    }) {
        Image(bitmap.asImageBitmap(), name, Modifier.fillMaxSize().graphicsLayer {
            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 0f)
            scaleX = zoom
            scaleY = zoom
            translationX = at.x
            translationY = at.y
        })
        if (zoom > 1f) AyoButton({ zoom = 1f; at = androidx.compose.ui.geometry.Offset.Zero },
            Modifier.align(androidx.compose.ui.Alignment.BottomEnd).padding(12.dp)) { Text("Reset zoom") }
    }
}

@Composable
fun ViewerScreen(
    customTreeUri: String? = null,
    isRefreshing: Boolean = false,
    refreshTick: Long = 0L,
    onRefresh: () -> Unit = {},
    onSendToConvert: (Uri) -> Unit = {},
    onShareUri: (Uri, String, String) -> Unit = { _, _, _ -> }
) {
    val c = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val library = remember(c) { ViewerLibraryStore.getInstance(c) }
    val savedItems by library.items.collectAsStateWithLifecycle()

    var title by remember { mutableStateOf("Viewer") }
    var badge by remember { mutableStateOf("FILE") }
    var shown by remember { mutableStateOf<View_?>(null) }
    var apk by remember { mutableStateOf<ApkInfo?>(null) }
    var ptError by remember { mutableStateOf<com.example.packettracer.PacketTracerDecodeResult.Failure?>(null) }

    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(ViewerLibraryFilter.ALL) }
    var listNotice by remember { mutableStateOf<String?>(null) }

    fun showSaved(item: ViewerSavedFile) {
        val localFile = library.localFileFor(item)
        if (!localFile.exists()) {
            listNotice = "Saved file missing from storage."
            return
        }
        val fileUri = Uri.fromFile(localFile)
        if (com.example.playMedia(c, fileUri)) {
            scope.launch { library.touchOpened(item.id) }
            return
        }
        shown = null
        title = "Opening…"
        scope.launch {
            val opened = withContext(Dispatchers.IO) {
                try {
                    openLocalFile(c, localFile, fileUri, item.displayName, item.extension, allowAutoRescue = true)
                } catch (e: Throwable) {
                    OpenedDoc(
                        item.displayName,
                        item.extension,
                        localFile,
                        View_.Rescue(localFile, fileUri, item.displayName, e.message ?: "Unreadable file")
                    )
                }
            }
            library.touchOpened(item.id)
            if (opened.view is View_.Apk) {
                apk = opened.view.info
                title = "Viewer"
            } else if (opened.view is View_.PacketTracerError) {
                ptError = opened.view.failure
                title = "Viewer"
            } else {
                title = opened.name
                badge = if (opened.view is View_.Rescue) "RESCUE" else opened.resolvedExt.ifBlank { item.extension }
                shown = opened.view
            }
        }
    }

    fun show(uri: Uri, allowAutoRescue: Boolean = true, forcePacketTracer: Boolean = false) {
        if (!forcePacketTracer && com.example.playMedia(c, uri, allowAutoRescue = allowAutoRescue)) return
        // An APK floats over the current screen, so a ZIP stays open behind it
        if (uri.path?.endsWith(".apk", true) != true) {
            shown = null
            title = "Opening…"
        }
        scope.launch {
            val opened = withContext(Dispatchers.IO) {
                try {
                    open(c, uri, allowAutoRescue, forcePacketTracer)
                } catch (e: Throwable) {
                    val fallback = File(c.cacheDir, "viewer.bin")
                    val view = if (forcePacketTracer) {
                        View_.PacketTracerError(
                            com.example.packettracer.PacketTracerDecodeResult.Failure(
                                fileName = uri.lastPathSegment ?: "file.pka",
                                fileSizeBytes = 0L,
                                stage = "File Read",
                                message = e.message ?: "Could not read Packet Tracer file.",
                                technicalDetail = e.stackTraceToString().take(800)
                            )
                        )
                    } else if (allowAutoRescue) {
                        View_.Rescue(fallback, uri, uri.lastPathSegment ?: "Broken file", e.message ?: "Unreadable file")
                    } else {
                        View_.Words("Cannot open: ${e.message}")
                    }
                    OpenedDoc(uri.lastPathSegment ?: "Viewer", "FILE", fallback, view)
                }
            }
            when (opened.view) {
                is View_.Apk -> {
                    apk = opened.view.info
                    if (title == "Opening…") title = "Viewer"
                }
                is View_.PacketTracerError -> {
                    ptError = opened.view.failure
                    title = "Viewer"
                }
                is View_.Rescue -> {
                    title = opened.name
                    badge = "RESCUE"
                    shown = opened.view
                }
                is View_.Gguf -> {
                    title = opened.name
                    badge = "GGUF"
                    shown = opened.view
                }
                else -> {
                    val outcome = library.importOpenedFile(
                        sourceUri = uri,
                        sourceFile = opened.rawFile,
                        displayName = opened.name,
                        resolvedExt = opened.resolvedExt,
                        autoSave = true
                    )
                    title = outcome.item?.displayName ?: opened.name
                    badge = opened.resolvedExt.ifBlank { opened.name.substringAfterLast('.', "file") }
                    shown = opened.view
                }
            }
        }
    }

    fun refreshSavedItem(target: ViewerSavedFile) {
        scope.launch {
            listNotice = when (val res = library.updateCopyFromOriginal(target.id)) {
                is ViewerUpdateResult.Updated -> "Updated ${res.item.displayName}."
                is ViewerUpdateResult.AlreadyUpToDate -> "${res.item.displayName} is already up to date."
                ViewerUpdateResult.NoSourceLinked -> "No external original linked."
                ViewerUpdateResult.SourceUnavailable -> "Original file is no longer accessible."
                is ViewerUpdateResult.Error -> res.message
            }
        }
    }

    val picker = rememberLauncherForActivityResult(OpenDocument()) { uri -> if (uri != null) show(uri) }
    val pkaPicker = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if (uri != null) show(uri, allowAutoRescue = false, forcePacketTracer = true)
    }
    val request = com.example.viewRequest.value
    LaunchedEffect(request) {
        if (request != null) {
            val saved = library.findByLocalUri(request)
            if (saved != null) showSaved(saved) else show(request)
            com.example.viewRequest.value = null
        }
    }

    LaunchedEffect(shown) { if (shown == null) File(c.cacheDir, "unlocked.pdf").delete() }

    AyoPullToRefreshBox(
        isRefreshing = isRefreshing,
        onRefresh = {
            onRefresh()
            scope.launch {
                val updatedCount = library.checkExternalUpdates()
                if (updatedCount > 0) {
                    listNotice = "$updatedCount saved file(s) have updates from original."
                }
            }
        },
        modifier = Modifier.fillMaxSize()
    ) {
        Column(
            Modifier.fillMaxSize().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            GradientHeader("Viewer", "Recently viewed files stay ready offline")
            Button(
                onClick = { picker.launch(arrayOf("*/*")) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(AyoGradient)
                    .testTag("viewer_open_file_button"),
                colors = ButtonDefaults.buttonColors(containerColor = androidx.compose.ui.graphics.Color.Transparent)
            ) { Text("Open any file") }

            OutlinedButton(
                onClick = { pkaPicker.launch(arrayOf("*/*")) },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("viewer_open_pka_button"),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.Rounded.Lan, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Packet Tracer Viewer (.pka / .pkt)")
            }

            if (title == "Opening…") LinearProgressIndicator(Modifier.fillMaxWidth())

            listNotice?.let { notice ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primaryContainer
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = notice,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { listNotice = null }) {
                            Text("OK")
                        }
                    }
                }
            }

            if (savedItems.isEmpty()) {
                ViewerArt(Modifier.weight(1f).fillMaxWidth()) { picker.launch(arrayOf("*/*")) }
            } else {
                ViewerLibraryList(
                    items = savedItems,
                    query = query,
                    filter = filter,
                    refreshTick = refreshTick,
                    onQueryChange = { query = it },
                    onFilterChange = { filter = it },
                    onOpenSaved = { showSaved(it) },
                    onTogglePin = { item -> scope.launch { library.togglePin(item.id) } },
                    onRefreshFromOriginal = { refreshSavedItem(it) },
                    onSendToConvert = { item ->
                        library.shareUriFor(item)?.let(onSendToConvert)
                    },
                    onShareSaved = { item ->
                        library.shareUriFor(item)?.let { shareUri ->
                            onShareUri(shareUri, "*/*", item.displayName)
                        }
                    },
                    onRemoveSaved = { item ->
                        scope.launch {
                            library.deleteSavedItem(item.id)
                            listNotice = "Removed ${item.displayName} from Recently Viewed."
                        }
                    },
                    modifier = Modifier.weight(1f).fillMaxWidth()
                )
            }
        }
    }

    var full by remember { mutableStateOf(false) }

    val activePtView = shown as? View_.PacketTracer
    if (activePtView != null) {
        PacketTracerViewerDialog(
            doc = activePtView.doc,
            onDismiss = {
                activePtView.doc.sanitizedXmlFilePath?.let { path -> runCatching { java.io.File(path).delete() } }
                shown = null
            },
            onOpenExportedFile = { uri, _ -> show(uri, allowAutoRescue = false) },
            onShareExportedFile = { uri, mime, name -> onShareUri(uri, mime, name) }
        )
    }

    ptError?.let { failure ->
        PacketTracerErrorDialog(
            failure = failure,
            onDismiss = { ptError = null }
        )
    }

    if (shown != null && activePtView == null) Dialog(
        onDismissRequest = { if (full) full = false else shown = null },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        val view = androidx.compose.ui.platform.LocalView.current
        LaunchedEffect(full) {
            val window = (view.parent as? DialogWindowProvider)?.window ?: return@LaunchedEffect
            val bars = androidx.core.view.WindowCompat.getInsetsController(window, view)
            val all = androidx.core.view.WindowInsetsCompat.Type.systemBars()
            if (full) bars.hide(all) else bars.show(all)
        }
        MaterialTheme(colorScheme = lightColorScheme()) {
            Surface(Modifier.fillMaxSize(), color = androidx.compose.ui.graphics.Color(0xFFE8E8E8)) {
                Column(Modifier.fillMaxSize()) {
                        if (!full) ViewerBar(title, badge) {
                            TileButton(Icons.Rounded.Fullscreen, "Full screen", Indigo) { full = true }
                            TileButton(Icons.Rounded.Close, "Close", CloseRed) { shown = null }
                        }
                        val enter = remember { Animatable(0f) }
                        LaunchedEffect(shown) { enter.snapTo(0f); enter.animateTo(1f, tween(350)) }
                        val box = Modifier.fillMaxWidth().weight(1f)
                            .graphicsLayer { alpha = enter.value; translationY = (1f - enter.value) * 48.dp.toPx() }
                            .padding(if (full) 0.dp else 8.dp)
                            .clip(RoundedCornerShape(if (full) 0.dp else 14.dp))
                            .background(androidx.compose.ui.graphics.Color.White)
                        when (val v = shown) {
                            null, is View_.Apk, is View_.PacketTracer, is View_.PacketTracerError -> Unit
                            is View_.Rescue -> AutoRescueView(
                                uri = v.uri,
                                fileName = v.displayName,
                                reason = v.reason,
                                customTreeUri = customTreeUri,
                                onOpenOutput = { out ->
                                    if (out.mimeType.startsWith("audio/") || out.mimeType.startsWith("video/")) {
                                        if (!com.example.playMedia(c, out.uri, allowAutoRescue = false)) {
                                            show(out.uri, allowAutoRescue = false)
                                        }
                                    } else {
                                        show(out.uri, allowAutoRescue = false)
                                    }
                                },
                                onShareOutput = { out ->
                                    onShareUri(out.uri, out.mimeType, out.fileName)
                                },
                                modifier = box
                            )
                            is View_.Archive -> ArchiveList(v, box) { show(it) }
                            is View_.Locked -> Column(box.padding(32.dp), Arrangement.Center) {
                                var pass by remember(v) { mutableStateOf("") }
                                var error by remember(v) { mutableStateOf<String?>(null) }
                                Text("🔒 This PDF is locked", fontSize = 20.sp)
                                OutlinedTextField(pass, { pass = it; error = null }, Modifier.fillMaxWidth().padding(vertical = 16.dp),
                                    label = { Text("Password") }, singleLine = true, isError = error != null,
                                    supportingText = { error?.let { Text(it) } },
                                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                                AyoButton({
                                    scope.launch {
                                        try { shown = withContext(Dispatchers.IO) { unlock(c, v.file, pass) } }
                                        catch (e: com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException) { error = "Wrong password" }
                                        catch (e: Exception) { error = "Cannot open: ${e.message}" }
                                    }
                                }, Modifier.fillMaxWidth(), enabled = pass.isNotEmpty()) { Text("Unlock") }
                            }
                            is View_.Words -> TextPad(v.text, box)
                            is View_.Gguf -> GgufCard(v.summary, box)
                            is View_.Keystore -> KeystoreCard(v.file, v.header, box)
                            is View_.Nomedia -> NomediaCard(v.file, v.name, box)
                            is View_.Other -> FileCard(v.file, title, box)
                            is View_.Pdf -> BoxWithConstraints(box.background(androidx.compose.ui.graphics.Color(0xFFE8E8E8))) {
                                var zoom by remember(v) { mutableStateOf(1f) }
                                var panX by remember(v) { mutableStateOf(0f) }
                                val down = remember(v) { androidx.compose.foundation.lazy.LazyListState() }
                                val screen = constraints.maxWidth.toFloat()
                                val pageWidth = maxWidth * zoom
                                val across = androidx.compose.foundation.gestures.rememberScrollableState { d ->
                                    val old = panX
                                    panX = (old - d).coerceIn(0f, screen * (zoom - 1f))
                                    old - panX
                                }
                                Box(Modifier.pointerInput(v) {
                                    awaitEachGesture {
                                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                        do {
                                            val e = awaitPointerEvent(PointerEventPass.Initial)
                                            if (e.changes.count { it.pressed && it.previousPressed } > 1) {
                                                val z = (zoom * e.calculateZoom()).coerceIn(1f, 5f)
                                                val f = z / zoom
                                                // Keep the spot under the fingers where it is, sideways and down
                                                val mid = e.calculateCentroid(useCurrent = false)
                                                val move = e.calculatePan()
                                                zoom = z
                                                panX = ((panX + mid.x) * f - mid.x - move.x).coerceIn(0f, (size.width * (zoom - 1f)).coerceAtLeast(0f))
                                                val y = (down.firstVisibleItemScrollOffset + mid.y) * f - mid.y - move.y
                                                down.requestScrollToItem(down.firstVisibleItemIndex, y.toInt())
                                                e.changes.forEach { it.consume() }
                                            }
                                        } while (e.changes.any { it.pressed })
                                    }
                                }.scrollable(across, androidx.compose.foundation.gestures.Orientation.Horizontal).clipToBounds()) {
                                    LazyColumn(Modifier.wrapContentWidth(Alignment.Start, unbounded = true).width(pageWidth).fillMaxHeight()
                                        .offset { androidx.compose.ui.unit.IntOffset(-panX.coerceIn(0f, (screen * (zoom - 1f)).coerceAtLeast(0f)).toInt(), 0) },
                                        state = down, contentPadding = PaddingValues(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        items((0 until v.pages).toList()) { PdfPage(v.file, it) }
                                    }
                                }
                                if (zoom > 1f) AyoButton({ zoom = 1f; panX = 0f }, Modifier.align(Alignment.BottomEnd).padding(12.dp)) { Text("Reset zoom") }
                            }
                            is View_.Picture -> ZoomImage(v.bitmap, title, box)
                            is View_.Html -> HtmlChoice(v.text, box)
                            is View_.Web -> key(v) {
                                WebBox(box, true) {
                                    settings.allowFileAccess = true
                                    loadUrl("file://" + v.page.path)
                                }
                            }
                            is View_.Media -> AndroidView(
                                factory = { VideoView(it).apply {
                                    setVideoPath(v.file.path)
                                    setMediaController(MediaController(it))
                                    setOnPreparedListener { start() }
                                } },
                                modifier = box
                            )
                        }
                    }
                }
            }
        }

    apk?.let { ApkCard(it) { apk = null } }
}
