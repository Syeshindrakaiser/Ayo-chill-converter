package com.example.ui.screens

import com.example.ui.components.AyoButton
import com.example.ui.components.AyoTextButton
import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import android.graphics.*
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.example.converter.OutputStorage
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream

private const val LIMIT = 10_000_000

private fun load(c: Context, u: Uri): Bitmap =
    if (Build.VERSION.SDK_INT >= 28)
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(c.contentResolver, u)) { d, _, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    else c.contentResolver.openInputStream(u)!!.use { BitmapFactory.decodeStream(it) }
        ?: error("Cannot read image")

private fun save(c: Context, tree: String?, stem: String, ext: String, write: (java.io.OutputStream) -> Unit): String {
    val type = if (ext == "png") "image/png" else "image/jpeg"
    if (Build.VERSION.SDK_INT < 29)
        return OutputStorage(c).writeUniqueFile(stem = stem, ext = ext, mimeType = type, customTreeUri = tree) { write(it) }.fileName
    val name = "${stem}_${System.currentTimeMillis()}.$ext"
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, name)
        put(MediaStore.Images.Media.MIME_TYPE, type)
        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Ayo Converter")
        put(MediaStore.Images.Media.IS_PENDING, 1)
    }
    val resolver = c.contentResolver
    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("Cannot save to Gallery")
    try {
        resolver.openOutputStream(uri)!!.use { write(it) }
    } catch (e: Throwable) {
        resolver.delete(uri, null, null)
        throw e
    }
    resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
    return "$name to Gallery (Pictures/Ayo Converter)"
}

/** Grid with no cropping. Photos are only ever enlarged to fit, never shrunk. */
private fun collage(c: Context, uris: List<Uri>, tree: String?): String {
    require(uris.size >= 2) { "Pick 2 or more images" }
    val sizes = uris.map { u -> load(c, u).let { b -> (b.width to b.height).also { b.recycle() } } }
    val columns = kotlin.math.ceil(kotlin.math.sqrt(uris.size.toDouble())).toInt()
    val rows = uris.indices.chunked(columns)
    // Width of each row when its photos share the tallest photo's height
    val heights = rows.map { row -> row.maxOf { sizes[it].second }.toFloat() }
    val widths = rows.mapIndexed { r, row -> row.map { sizes[it].first * heights[r] / sizes[it].second }.sum() }
    val inner = widths.maxOf { it }
    val gap = (inner / 150).toInt().coerceAtLeast(4)
    val width = inner.toInt() + gap * (columns + 1)
    val rowHeights = rows.mapIndexed { r, row -> heights[r] * (width - gap * (row.size + 1)) / widths[r] }
    val height = rowHeights.sum().toInt() + gap * (rows.size + 1)
    val info = ActivityManager.MemoryInfo()
    (c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
    require(width.toLong() * height * 4 < info.availMem / 2) { "${width}x$height is too big for this phone. Use fewer images." }
    val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(out)
    canvas.drawColor(Color.WHITE)
    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    var y = gap.toFloat()
    rows.forEachIndexed { r, row ->
        var x = gap.toFloat()
        for (i in row) {
            val b = load(c, uris[i])
            val w = b.width * rowHeights[r] / b.height
            canvas.drawBitmap(b, null, RectF(x, y, x + w, y + rowHeights[r]), paint)
            x += w + gap
            b.recycle()
        }
        y += rowHeights[r] + gap
    }
    val name = save(c, tree, "collage", "png") { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
    out.recycle()
    return "Saved $name (${width}x$height collage)"
}

private fun combine(c: Context, uris: List<Uri>, side: Boolean, tree: String?): String {
    require(uris.size >= 2) { "Pick 2 or more images" }
    val sizes = uris.map { u -> load(c, u).let { b -> (b.width to b.height).also { b.recycle() } } }
    val w = if (side) sizes.sumOf { it.first } else sizes.maxOf { it.first }
    val h = if (side) sizes.maxOf { it.second } else sizes.sumOf { it.second }
    val info = ActivityManager.MemoryInfo()
    (c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
    require(w.toLong() * h * 4 < info.availMem / 2) { "${w}x$h is too big for this phone. Use fewer images." }
    val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(out)
    canvas.drawColor(Color.WHITE)
    var at = 0
    for (u in uris) {
        val b = load(c, u)
        val x = if (side) at else (w - b.width) / 2
        val y = if (side) (h - b.height) / 2 else at
        // Explicit rectangle keeps every pixel 1:1
        canvas.drawBitmap(b, null, Rect(x, y, x + b.width, y + b.height), null)
        at += if (side) b.width else b.height
        b.recycle()
    }
    val name = save(c, tree, "combined", "png") { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
    out.recycle()
    return "Saved $name (${w}x$h, lossless PNG)"
}

private fun compress(c: Context, u: Uri, tree: String?): String {
    val original = c.contentResolver.openInputStream(u)!!.use { it.readBytes() }
    if (original.size < LIMIT) return "Already under 10 MB, left unchanged"
    var b = load(c, u)
    if (b.hasAlpha()) {
        val flat = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888)
        Canvas(flat).apply { drawColor(Color.WHITE); drawBitmap(b, 0f, 0f, null) }
        b = flat
    }
    var quality = 95
    while (true) {
        val bytes = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.JPEG, quality, bytes)
        if (bytes.size() < LIMIT) {
            val name = save(c, tree, "compressed", "jpg") { bytes.writeTo(it) }
            return "Saved $name (${bytes.size() / 1000} KB, ${b.width}x${b.height}, quality $quality)"
        }
        // Lower quality first, shrink only if that is not enough
        if (quality > 80) quality -= 5
        else b = Bitmap.createScaledBitmap(b, (b.width * 0.9f).toInt(), (b.height * 0.9f).toInt(), true)
    }
}

@Composable
fun ImagesScreen(customTreeUri: String?) {
    val c = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("Combine images in the order picked, or compress to under 10 MB.") }
    var busy by remember { mutableStateOf(false) }
    var side by remember { mutableStateOf(false) }
    var grid by remember { mutableStateOf(true) }

    fun work(job: () -> String) {
        busy = true
        status = "Working…"
        scope.launch {
            status = withContext(Dispatchers.IO) {
                try { job() } catch (e: Throwable) { "Error: ${e.message}" }
            }
            busy = false
        }
    }

    val picked = remember { mutableStateListOf<Uri>() }
    fun gallery() = android.content.Intent(
        android.content.Intent.ACTION_PICK,
        android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    ).putExtra(android.content.Intent.EXTRA_ALLOW_MULTIPLE, true)
    fun uris(d: android.content.Intent?): List<Uri> =
        d?.clipData?.let { clip -> (0 until clip.itemCount).map { clip.getItemAt(it).uri } } ?: listOfNotNull(d?.data)
    val add = rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) {
        picked.addAll(uris(it.data))
        status = "${picked.size} photo(s) selected"
    }
    val shrink = rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) {
        val list = uris(it.data)
        if (list.isNotEmpty()) work { list.joinToString("\n") { u -> compress(c, u, customTreeUri) } }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Images", style = MaterialTheme.typography.headlineMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = grid, onClick = { grid = true }, label = { Text("Collage") })
            FilterChip(selected = !grid && !side, onClick = { grid = false; side = false }, label = { Text("Vertical") })
            FilterChip(selected = !grid && side, onClick = { grid = false; side = true }, label = { Text("Side by side") })
        }
        AyoButton({ add.launch(gallery()) }, Modifier.fillMaxWidth().height(52.dp), shape = MaterialTheme.shapes.medium, enabled = !busy) { Text("Add photos from Gallery") }
        AyoButton({ val list = picked.toList(); work { if (grid) collage(c, list, customTreeUri) else combine(c, list, side, customTreeUri) } }, Modifier.fillMaxWidth().height(52.dp), shape = MaterialTheme.shapes.medium, enabled = !busy && picked.size >= 2) { Text(if (grid) "Make collage (${picked.size})" else "Combine ${picked.size} photos") }
        AyoTextButton({ picked.clear(); status = "Selection cleared" }, enabled = !busy && picked.isNotEmpty()) { Text("Clear selection") }
        AyoButton({ shrink.launch(gallery()) }, Modifier.fillMaxWidth().height(52.dp), shape = MaterialTheme.shapes.medium, enabled = !busy) { Text("Compress under 10 MB") }
        Text(status)
    }
}
