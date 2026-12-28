package com.example.ui.screens

import com.example.ui.components.AyoOutlinedButton
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Unarchive
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.core.content.FileProvider
import androidx.core.graphics.drawable.toBitmap
import com.example.ui.components.AyoGradient
import java.io.File
import kotlin.math.sin
import kotlinx.coroutines.*

internal class ApkInfo(val file: File, val label: String, val detail: String, val icon: Bitmap?, val valid: Boolean)

internal fun readApk(c: Context, f: File, name: String): ApkInfo {
    val pm = c.packageManager
    val pkg = pm.getPackageArchiveInfo(f.path, 0)
    val app = pkg?.applicationInfo?.apply { sourceDir = f.path; publicSourceDir = f.path }
    val size = "%.1f MB".format(f.length() / 1048576.0)
    return ApkInfo(f, app?.loadLabel(pm)?.toString() ?: name,
        pkg?.versionName?.let { "Version $it, $size" } ?: size,
        app?.loadIcon(pm)?.toBitmap(192, 192), app != null)
}

@Composable
internal fun ApkCard(apk: ApkInfo, close: () -> Unit) {
    val c = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var busy by remember(apk) { mutableStateOf(false) }
    var installed by remember(apk) { mutableStateOf(false) }
    var note by remember(apk) { mutableStateOf(if (apk.valid) "" else "This APK is damaged or incomplete, so it can't be installed.") }
    val installer = rememberLauncherForActivityResult(StartActivityForResult()) { r ->
        busy = false
        installed = r.resultCode == Activity.RESULT_OK
        note = when (r.resultCode) {
            Activity.RESULT_OK -> "Installed"
            Activity.RESULT_CANCELED -> "Installation cancelled"
            else -> "Android couldn't install this APK"
        }
    }
    fun install() {
        busy = true
        note = ""
        scope.launch {
            try {
                val uri = withContext(Dispatchers.IO) {
                    val copy = apk.file.copyTo(File(c.cacheDir, "converted/install.apk"), true)
                    FileProvider.getUriForFile(c, "${c.packageName}.fileprovider", copy)
                }
                @Suppress("DEPRECATION")
                val intent = Intent(Intent.ACTION_INSTALL_PACKAGE)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .putExtra(Intent.EXTRA_RETURN_RESULT, true)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                installer.launch(intent)
            } catch (e: Exception) {
                busy = false
                note = "Couldn't open the installer: ${e.message}"
            }
        }
    }
    val float by rememberInfiniteTransition(label = "float").animateFloat(-5f, 5f,
        infiniteRepeatable(tween(1400, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "y")
    val shape = RoundedCornerShape(14.dp)
    Dialog(onDismissRequest = close) {
        MaterialTheme(colorScheme = lightColorScheme()) {
            Surface(shape = RoundedCornerShape(24.dp), color = Color.White, shadowElevation = 12.dp) {
                Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    apk.icon?.let {
                        Image(it.asImageBitmap(), null, Modifier.size(80.dp).graphicsLayer { translationY = float.dp.toPx() })
                    }
                    Text(apk.label, fontSize = 20.sp, textAlign = TextAlign.Center)
                    Text(apk.detail, fontSize = 13.sp, color = Color.Gray)
                    if (note.isNotEmpty()) Text(note, textAlign = TextAlign.Center)
                    Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        AyoOutlinedButton(close, Modifier.weight(1f).height(48.dp), shape = shape) { Text("Done") }
                        if (apk.valid && !installed) Button({ install() },
                            Modifier.weight(1f).height(48.dp).clip(shape).background(AyoGradient), enabled = !busy, shape = shape,
                            colors = ButtonDefaults.buttonColors(containerColor = Color.Transparent, contentColor = Color.White)
                        ) { Text("Install") }
                    }
                }
            }
        }
    }
}

/** A zipper opens as you enter and files rise out of it. A ring fills while extracting. */
@Composable
internal fun ZipHeader(archive: Any, count: Int, progress: Float?) {
    val open = remember(archive) { Animatable(0f) }
    LaunchedEffect(archive) { open.animateTo(1f, tween(1400, easing = FastOutSlowInEasing)) }
    val phase by rememberInfiniteTransition(label = "bob").animateFloat(0f, 6.2832f,
        infiniteRepeatable(tween(3000, easing = LinearEasing)), label = "phase")
    val ring by animateFloatAsState(progress ?: 0f, label = "ring")
    Box(Modifier.fillMaxWidth().padding(vertical = 8.dp).height(150.dp).clip(RoundedCornerShape(16.dp)).background(AyoGradient)) {
        Canvas(Modifier.fillMaxSize()) {
            val y = size.height * 0.72f
            val left = 16.dp.toPx()
            val width = size.width - left * 2
            val pull = left + width * open.value
            fun spread(x: Float) = 10.dp.toPx() *
                minOf(1f, (pull - x) / 70.dp.toPx(), (x - left) / 30.dp.toPx()).coerceAtLeast(0f)

            val step = 4.dp.toPx()
            val mouth = Path().apply {
                moveTo(left, y)
                var x = left
                while (x < pull) { lineTo(x, y - spread(x)); x += step }
                lineTo(pull, y)
                while (x > left) { x -= step; lineTo(x, y + spread(x)) }
                close()
            }
            drawPath(mouth, Color.Black.copy(alpha = 0.35f))

            val tints = listOf(Color(0xFFE5484D), Color(0xFFF5A300), Color(0xFF12A366), Color(0xFF2F80ED), Color(0xFF9B51E0))
            val sheet = Size(28.dp.toPx(), 36.dp.toPx())
            clipRect(bottom = y) {
                repeat(minOf(count, 5)) { i ->
                    val x = left + width * (i + 0.7f) / 6f
                    val p = ((pull - x) / 60.dp.toPx()).coerceIn(0f, 1f)
                    val centre = Offset(x, y + 20.dp.toPx() - 60.dp.toPx() * p * (2f - p) + sin(phase + i) * 3.dp.toPx() * p)
                    rotate((i - 2) * 7f * p, centre) {
                        drawRoundRect(Color.White, centre - Offset(sheet.width / 2, sheet.height / 2), sheet, CornerRadius(5.dp.toPx()))
                        repeat(3) { line ->
                            drawRoundRect(tints[i], centre + Offset(-8.dp.toPx(), (line * 8 - 10).dp.toPx()),
                                Size((if (line == 2) 10 else 16).dp.toPx(), 3.dp.toPx()), CornerRadius(2.dp.toPx()))
                        }
                    }
                }
            }

            val tooth = Size(4.5.dp.toPx(), 7.dp.toPx())
            var x = left
            while (x < left + width) {
                drawRoundRect(Color.White, Offset(x, y - spread(x) - 6.dp.toPx()), tooth, CornerRadius(2.dp.toPx()))
                val next = x + tooth.width
                drawRoundRect(Color.White, Offset(next, y + spread(next) - 1.dp.toPx()), tooth, CornerRadius(2.dp.toPx()))
                x += tooth.width * 2
            }
            drawRoundRect(Color.White, Offset(pull - 8.dp.toPx(), y - 14.dp.toPx()), Size(16.dp.toPx(), 28.dp.toPx()), CornerRadius(6.dp.toPx()))
            drawRoundRect(Color.White, Offset(pull - 4.dp.toPx(), y + 12.dp.toPx()), Size(8.dp.toPx(), 20.dp.toPx()),
                CornerRadius(4.dp.toPx()), style = Stroke(2.5.dp.toPx()))

            if (progress != null) {
                val r = 18.dp.toPx()
                val centre = Offset(size.width - 36.dp.toPx(), 34.dp.toPx())
                drawCircle(Color.White.copy(alpha = 0.3f), r, centre, style = Stroke(5.dp.toPx()))
                drawArc(Color.White, -90f, 360f * ring, false, centre - Offset(r, r), Size(r * 2, r * 2),
                    style = Stroke(5.dp.toPx(), cap = StrokeCap.Round))
            }
        }
        Text(when {
            progress == null -> if (count == 1) "1 file" else "$count files"
            progress < 1f -> "Extracting ${(progress * 100).toInt()}%"
            else -> "All extracted"
        }, Modifier.padding(16.dp), color = Color.White, fontSize = 20.sp)
    }
}

/** Squared icon button for the viewer bar and the ZIP path row. */
@Composable
internal fun TileButton(icon: ImageVector, label: String, tint: Color, onClick: () -> Unit) {
    IconButton(onClick, Modifier.padding(horizontal = 3.dp).size(34.dp).clip(RoundedCornerShape(12.dp))
        .background(tint.copy(alpha = 0.12f))) {
        Icon(icon, label, tint = tint)
    }
}

internal val Indigo = Color(0xFF5B4BE0)
internal val CloseRed = Color(0xFFD92D20)

@Composable
internal fun ExtractButton(progress: Float?, onClick: () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    Button(onClick, Modifier.fillMaxWidth().height(52.dp).clip(shape).background(AyoGradient),
        enabled = progress == null || progress == 1f, shape = shape,
        colors = ButtonDefaults.buttonColors(containerColor = Color.Transparent, contentColor = Color.White,
            disabledContainerColor = Color.Black.copy(alpha = 0.3f), disabledContentColor = Color.White)) {
        Icon(Icons.Rounded.Unarchive, null, Modifier.padding(end = 8.dp))
        Text(when {
            progress == null -> "Extract all"
            progress < 1f -> "Extracting\u2026"
            else -> "Extract again"
        }, fontSize = 16.sp)
    }
}

@Composable
internal fun ZipRow(name: String, onClick: () -> Unit) {
    val folder = name.endsWith("/")
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(14.dp))
        .background(Color(0xFFF4F2FB)).clickable(onClick = onClick).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(if (folder) Icons.Rounded.Folder else Icons.Rounded.Description, null,
            tint = if (folder) Color(0xFFF5A300) else Indigo)
        Text(name.removeSuffix("/"), Modifier.weight(1f).padding(horizontal = 12.dp), maxLines = 1,
            overflow = TextOverflow.Ellipsis)
        if (folder) Text("\u203A", fontSize = 20.sp, color = Color.Gray)
    }
}
