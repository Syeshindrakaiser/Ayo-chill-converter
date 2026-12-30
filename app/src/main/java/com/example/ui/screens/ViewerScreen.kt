package com.example.ui.screens

import android.app.Activity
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
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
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
import com.example.data.SettingsStore
import com.example.data.ViewerDeleteOriginalResult
import com.example.data.ViewerImportStatus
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
    class Archive(val file: File, val names: List<String>) : View_()
    class Words(val text: String) : View_()
    class Pdf(val file: File, val pages: Int) : View_()
    class Picture(val bitmap: Bitmap) : View_()
    class Html(val text: String) : View_()
    class Web(val page: File) : View_()
    class Media(val file: File) : View_()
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

private fun openLocalFile(c: Context, f: File, displayName: String, declaredExt: String = ""): OpenedDoc {
    val declared = declaredExt.ifBlank {
        displayName.substringAfterLast('.', "").lowercase().filter { it.isLetterOrDigit() }
    }
    var resolvedExt = declared.ifEmpty { "file" }
    fun zip(read: (ZipFile) -> String) = View_.Words(ZipFile(f).use(read))
    fun view(ext: String): View_ = when (ext) {
        "pdf" -> try { pdf(f) } catch (e: SecurityException) { View_.Locked(f) }
        "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "ico", "avif", "dng", "cr2", "nef", "arw" -> {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.path, o)
            o.inSampleSize = 1
            while (maxOf(o.outWidth, o.outHeight) / o.inSampleSize > 3000) o.inSampleSize *= 2
            o.inJustDecodeBounds = false
            BitmapFactory.decodeFile(f.path, o)?.let { View_.Picture(it) } ?: View_.Other(f)
        }
        "docx", "docm", "xlsx", "xlsm", "pptx" -> View_.Web(office(c, f, ext))
        "xls" -> View_.Web(xls(c, f))
        "doc", "ppt" -> View_.Other(f)
        "rtf" -> View_.Words(stripRtf(readPad(f)))
        "7z", "rar", "tar", "gz", "tgz", "bz2", "tbz", "tbz2", "xz", "txz", "lzma", "tlz", "lz4", "z", "taz", "deb" -> {
            val packed = repack(c, f, if (displayName.endsWith(".$ext", true)) displayName else "$displayName.$ext")
            View_.Archive(packed, ZipFile(packed).use { z -> z.entries().toList().map { it.name } })
        }
        "odt", "ods", "odp" -> zip { strip(it.text("content.xml")) }
        "apk" -> View_.Apk(readApk(c, f, displayName))
        "zip", "jar", "epub", "aab", "xapk", "apks", "apkm", "ipa", "war", "ear", "cbz", "3mf", "usdz", "pages" -> View_.Archive(f, ZipFile(f).use { z ->
            z.entries().toList().filterNot { it.isDirectory }.map { it.name }
        })
        "db", "sqlite", "sqlite3" -> View_.Words(database(f))
        "html", "htm", "svg" -> View_.Html(f.readText())
        "mp4", "mkv", "webm", "3gp", "mp3", "wav", "ogg", "m4a", "flac", "aac", "opus", "oga", "mid", "midi", "amr", "mka", "m4v", "mov", "3g2", "mpg", "mpeg", "avi", "flv", "wmv" -> View_.Media(f)
        "csv", "tsv" -> View_.Web(csvPage(c.cacheDir, raw(f), ext))
        // No extension, or one we don't know (e.g. .temp, .tmp): detect by real file content
        else -> {
            val detected = com.example.sniff(f)?.takeIf { it != ext }
            if (detected != null) {
                resolvedExt = detected
                view(detected)
            } else if (isText(f)) {
                View_.Words(readPad(f))
            } else {
                View_.Other(f)
            }
        }
    }
    val viewResult = view(declared)
    return OpenedDoc(displayName, resolvedExt, f, viewResult)
}

private fun open(c: Context, uri: Uri): OpenedDoc {
    val name = c.contentResolver.query(uri, null, null, null, null)?.use {
        if (it.moveToFirst()) it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) else null
    } ?: uri.lastPathSegment ?: "file"
    val declared = name.substringAfterLast('.', "").lowercase().filter { it.isLetterOrDigit() }
    val f = File(c.cacheDir, if (declared.isNotEmpty()) "viewer.$declared" else "viewer.bin")
    val input = c.contentResolver.openInputStream(uri) ?: error("Could not read this file.")
    input.use { i -> f.outputStream().use { i.copyTo(it) } }
    return openLocalFile(c, f, name, declared)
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
    isRefreshing: Boolean = false,
    refreshTick: Long = 0L,
    onRefresh: () -> Unit = {},
    onSendToConvert: (Uri) -> Unit = {},
    onShareUri: (Uri, String, String) -> Unit = { _, _, _ -> }
) {
    val c = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val library = remember(c) { ViewerLibraryStore.getInstance(c) }
    val settingsStore = remember(c) { SettingsStore(c) }
    val savedItems by library.items.collectAsStateWithLifecycle()
    val autoSaveEnabled by settingsStore.autoSaveViewerFiles.collectAsStateWithLifecycle()

    var title by remember { mutableStateOf("Viewer") }
    var badge by remember { mutableStateOf("FILE") }
    var shown by remember { mutableStateOf<View_?>(null) }
    var apk by remember { mutableStateOf<ApkInfo?>(null) }

    var activeSavedId by remember { mutableStateOf<String?>(null) }
    var activeTempFile by remember { mutableStateOf<File?>(null) }
    var activeSourceUri by remember { mutableStateOf<Uri?>(null) }
    var activeExt by remember { mutableStateOf("file") }

    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(ViewerLibraryFilter.ALL) }
    var listNotice by remember { mutableStateOf<String?>(null) }

    var showUpdateDialog by remember { mutableStateOf(false) }
    var updateBusy by remember { mutableStateOf(false) }
    var updateDialogNote by remember { mutableStateOf<String?>(null) }
    var viewerBanner by remember { mutableStateOf<String?>(null) }
    var pendingDeleteId by remember { mutableStateOf<String?>(null) }

    val activeSavedItem = remember(savedItems, activeSavedId) {
        activeSavedId?.let { id -> savedItems.firstOrNull { it.id == id } }
    }

    val consentLauncher = rememberLauncherForActivityResult(StartIntentSenderForResult()) { result ->
        val id = pendingDeleteId
        pendingDeleteId = null
        if (result.resultCode == Activity.RESULT_OK && id != null) {
            scope.launch {
                library.markOriginalDeleted(id)
                val msg = "Original removed — kept offline in Ayo Converter."
                updateDialogNote = msg
                viewerBanner = msg
                listNotice = msg
            }
        }
    }

    LaunchedEffect(viewerBanner) {
        if (viewerBanner != null) {
            delay(3200)
            viewerBanner = null
        }
    }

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
        viewerBanner = null
        updateDialogNote = null
        scope.launch {
            val opened = withContext(Dispatchers.IO) {
                try {
                    openLocalFile(c, localFile, item.displayName, item.extension)
                } catch (e: Throwable) {
                    OpenedDoc(item.displayName, item.extension, localFile, View_.Words("Cannot open: ${e.message}"))
                }
            }
            library.touchOpened(item.id)
            if (opened.view is View_.Apk) {
                apk = opened.view.info
                title = "Viewer"
            } else {
                title = opened.name
                badge = opened.resolvedExt.ifBlank { item.extension }
                activeSavedId = item.id
                activeTempFile = localFile
                activeSourceUri = item.sourceUri?.let(Uri::parse)
                activeExt = opened.resolvedExt
                shown = opened.view
            }
            // Non-blocking metadata check so the floating Update button highlights if original changed
            if (!item.originalDeleted && !item.sourceUri.isNullOrBlank()) {
                library.checkExternalUpdates()
            }
        }
    }

    fun show(uri: Uri) {
        if (com.example.playMedia(c, uri)) return
        // An APK floats over the current screen, so a ZIP stays open behind it
        if (uri.path?.endsWith(".apk", true) != true) {
            shown = null
            title = "Opening…"
            viewerBanner = null
            updateDialogNote = null
        }
        scope.launch {
            val opened = withContext(Dispatchers.IO) {
                try {
                    open(c, uri)
                } catch (e: Throwable) {
                    OpenedDoc("Viewer", "FILE", File(c.cacheDir, "viewer.bin"), View_.Words("Cannot open: ${e.message}"))
                }
            }
            if (opened.view is View_.Apk) {
                apk = opened.view.info
                if (title == "Opening…") title = "Viewer"
            } else {
                val outcome = library.importOpenedFile(
                    sourceUri = uri,
                    sourceFile = opened.rawFile,
                    displayName = opened.name,
                    resolvedExt = opened.resolvedExt,
                    autoSave = autoSaveEnabled
                )
                title = outcome.item?.displayName ?: opened.name
                badge = opened.resolvedExt.ifBlank { opened.name.substringAfterLast('.', "file") }
                activeSavedId = outcome.item?.id
                activeTempFile = outcome.item?.let { library.localFileFor(it) } ?: opened.rawFile
                activeSourceUri = uri
                activeExt = opened.resolvedExt
                viewerBanner = when (outcome.status) {
                    ViewerImportStatus.SAVED_NEW -> "Saved locally in Viewer"
                    ViewerImportStatus.ALREADY_SAVED_DEDUPED -> "Already saved (reused — no duplicate)"
                    ViewerImportStatus.UPDATED_FROM_ORIGINAL -> "Updated saved copy from original"
                    ViewerImportStatus.SKIPPED_TOO_LARGE -> "Opened (>150 MB — tap Save local if needed)"
                    ViewerImportStatus.NOT_SAVED -> null
                }
                shown = opened.view
            }
        }
    }

    fun handleUpdateFromOriginal(target: ViewerSavedFile) {
        updateBusy = true
        updateDialogNote = null
        scope.launch {
            when (val res = library.updateCopyFromOriginal(target.id)) {
                is ViewerUpdateResult.Updated -> {
                    val msg = "Updated local copy from original."
                    updateDialogNote = msg
                    viewerBanner = msg
                    listNotice = msg
                    if (shown != null && activeSavedId == target.id) {
                        showSaved(res.item)
                    }
                }
                is ViewerUpdateResult.AlreadyUpToDate -> {
                    val msg = "Local copy already matches the original."
                    updateDialogNote = msg
                    viewerBanner = msg
                    listNotice = msg
                }
                ViewerUpdateResult.NoSourceLinked -> {
                    val msg = "No linked external original file."
                    updateDialogNote = msg
                    listNotice = msg
                }
                ViewerUpdateResult.SourceUnavailable -> {
                    val msg = "Original file is no longer accessible."
                    updateDialogNote = msg
                    listNotice = msg
                }
                is ViewerUpdateResult.Error -> {
                    updateDialogNote = res.message
                    listNotice = res.message
                }
            }
            updateBusy = false
        }
    }

    fun handleDeleteOriginal(target: ViewerSavedFile) {
        updateBusy = true
        updateDialogNote = null
        scope.launch {
            when (val res = library.deleteOriginalExternalFile(target.id)) {
                is ViewerDeleteOriginalResult.Deleted -> {
                    val msg = "Original deleted — kept offline in Ayo."
                    updateDialogNote = msg
                    viewerBanner = msg
                    listNotice = msg
                }
                is ViewerDeleteOriginalResult.NeedsSystemConsent -> {
                    pendingDeleteId = target.id
                    consentLauncher.launch(IntentSenderRequest.Builder(res.intentSender).build())
                }
                ViewerDeleteOriginalResult.NoSourceLinked -> {
                    val msg = "No external original linked."
                    updateDialogNote = msg
                    listNotice = msg
                }
                is ViewerDeleteOriginalResult.UnsupportedByProvider -> {
                    updateDialogNote = res.reason
                    listNotice = res.reason
                }
            }
            updateBusy = false
        }
    }

    val picker = rememberLauncherForActivityResult(OpenDocument()) { uri -> if (uri != null) show(uri) }
    val request = com.example.viewRequest.value
    LaunchedEffect(request) {
        if (request != null) {
            show(request)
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
            GradientHeader("Viewer", "Open & keep documents ready offline")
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
                    autoSaveEnabled = autoSaveEnabled,
                    refreshTick = refreshTick,
                    onQueryChange = { query = it },
                    onFilterChange = { filter = it },
                    onToggleAutoSave = { settingsStore.setAutoSaveViewerFiles(it) },
                    onOpenSaved = { showSaved(it) },
                    onTogglePin = { item -> scope.launch { library.togglePin(item.id) } },
                    onUpdateFromOriginal = { handleUpdateFromOriginal(it) },
                    onDeleteOriginal = { handleDeleteOriginal(it) },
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
                            listNotice = "Removed ${item.displayName} from Viewer."
                        }
                    },
                    modifier = Modifier.weight(1f).fillMaxWidth()
                )
            }
        }
    }

    var full by remember { mutableStateOf(false) }

    if (shown != null) Dialog(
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
                Box(Modifier.fillMaxSize()) {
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
                            null, is View_.Apk -> Unit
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

                    AnimatedVisibility(
                        visible = viewerBanner != null && !full,
                        enter = fadeIn(),
                        exit = fadeOut(),
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 60.dp, start = 16.dp, end = 16.dp)
                    ) {
                        viewerBanner?.let { msg ->
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = androidx.compose.ui.graphics.Color(0xFF0F172A).copy(alpha = 0.9f),
                                contentColor = androidx.compose.ui.graphics.Color.White,
                                shadowElevation = 4.dp
                            ) {
                                Text(
                                    text = msg,
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                                )
                            }
                        }
                    }

                    if (!full) {
                        FloatingUpdatePill(
                            savedItem = activeSavedItem,
                            busy = updateBusy,
                            onClick = {
                                updateDialogNote = null
                                showUpdateDialog = true
                            },
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .navigationBarsPadding()
                                .padding(14.dp)
                        )
                    }
                }
            }
        }

        if (showUpdateDialog) {
            ViewerCopyOptionsDialog(
                fileName = title,
                savedItem = activeSavedItem,
                busy = updateBusy,
                statusNote = updateDialogNote,
                onSaveNow = {
                    val temp = activeTempFile ?: return@ViewerCopyOptionsDialog
                    updateBusy = true
                    scope.launch {
                        val res = library.importOpenedFile(
                            sourceUri = activeSourceUri,
                            sourceFile = temp,
                            displayName = title,
                            resolvedExt = activeExt,
                            autoSave = true,
                            forceSave = true
                        )
                        activeSavedId = res.item?.id
                        val msg = when (res.status) {
                            ViewerImportStatus.ALREADY_SAVED_DEDUPED -> "Already saved in Viewer (no duplicate created)."
                            ViewerImportStatus.UPDATED_FROM_ORIGINAL -> "Updated existing saved copy."
                            else -> "Saved locally inside Viewer."
                        }
                        updateDialogNote = msg
                        viewerBanner = msg
                        updateBusy = false
                    }
                },
                onUpdateFromOriginal = {
                    activeSavedItem?.let { handleUpdateFromOriginal(it) }
                },
                onDeleteOriginal = {
                    activeSavedItem?.let { handleDeleteOriginal(it) }
                },
                onSendToConvert = {
                    val uriToConvert = activeSavedItem?.let { library.shareUriFor(it) } ?: activeSourceUri
                    if (uriToConvert != null) {
                        showUpdateDialog = false
                        shown = null
                        onSendToConvert(uriToConvert)
                    }
                },
                onRemoveSavedCopy = {
                    val id = activeSavedItem?.id ?: return@ViewerCopyOptionsDialog
                    updateBusy = true
                    scope.launch {
                        library.deleteSavedItem(id)
                        activeSavedId = null
                        updateDialogNote = "Removed local copy from Viewer."
                        viewerBanner = "Removed local copy"
                        updateBusy = false
                    }
                },
                onDismiss = { showUpdateDialog = false }
            )
        }
    }

    apk?.let { ApkCard(it) { apk = null } }
}
