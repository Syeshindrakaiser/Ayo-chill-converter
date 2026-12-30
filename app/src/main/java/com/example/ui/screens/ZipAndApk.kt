package com.example.ui.screens

import com.example.ui.components.AyoOutlinedButton
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Unarchive
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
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

import java.security.MessageDigest

internal class ApkInfo(
    val file: File,
    val label: String,
    val packageName: String,
    val detail: String,
    val signerSummary: String,
    val icon: Bitmap?,
    val valid: Boolean
)

@Suppress("DEPRECATION")
private fun readSignerSummary(pm: android.content.pm.PackageManager, path: String): String = runCatching {
    val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
    } else {
        android.content.pm.PackageManager.GET_SIGNATURES
    }
    val sigPkg = pm.getPackageArchiveInfo(path, flags) ?: return@runCatching "Signature unavailable"
    val rawSig = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        sigPkg.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
    } else {
        sigPkg.signatures?.firstOrNull()?.toByteArray()
    } ?: return@runCatching "Unsigned or unverifiable"
    val digest = MessageDigest.getInstance("SHA-256").digest(rawSig)
    val shortHex = digest.take(6).joinToString(":") { "%02X".format(it) }
    "SHA-256: $shortHex…"
}.getOrDefault("Signature unavailable")

internal fun readApk(c: Context, f: File, name: String): ApkInfo {
    val pm = c.packageManager
    val pkg = pm.getPackageArchiveInfo(f.path, 0)
    val app = pkg?.applicationInfo?.apply { sourceDir = f.path; publicSourceDir = f.path }
    val size = "%.1f MB".format(f.length() / 1048576.0)
    val pkgName = pkg?.packageName ?: "Unknown package"
    val signer = if (pkg != null) readSignerSummary(pm, f.path) else "Signature unavailable"
    return ApkInfo(
        file = f,
        label = app?.loadLabel(pm)?.toString() ?: name,
        packageName = pkgName,
        detail = pkg?.versionName?.let { "Version $it, $size" } ?: size,
        signerSummary = signer,
        icon = app?.loadIcon(pm)?.toBitmap(192, 192),
        valid = app != null
    )
}

@Composable
internal fun ApkCard(apk: ApkInfo, close: () -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(apk) { mutableStateOf(false) }
    var note by remember(apk) { mutableStateOf(if (apk.valid) "" else "This APK is damaged or incomplete.") }
    var showPermissionPrompt by remember(apk) { mutableStateOf(false) }
    var showInstallConfirm by remember(apk) { mutableStateOf(false) }

    suspend fun copyApkToShareUri(): Uri {
        val safeName = apk.label.replace(Regex("[^A-Za-z0-9._-]+"), "-").trim('-').ifBlank { "app" }
        return withContext(Dispatchers.IO) {
            val dir = File(c.cacheDir, "apk_share").apply { mkdirs() }
            val copy = apk.file.copyTo(File(dir, "$safeName.apk"), true)
            FileProvider.getUriForFile(c, "${c.packageName}.fileprovider", copy)
        }
    }

    fun launchInstaller() {
        busy = true
        note = "Preparing installer…"
        scope.launch {
            try {
                val uri = copyApkToShareUri()
                val intent = Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                c.startActivity(intent)
                note = ""
            } catch (e: Exception) {
                note = "Couldn't open the installer: ${e.message}"
            } finally {
                busy = false
            }
        }
    }

    val unknownSourcesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || c.packageManager.canRequestPackageInstalls()) {
            launchInstaller()
        } else {
            note = "Allow \"Install unknown apps\" for Ayo Converter to install this APK."
        }
    }

    fun onInstallClicked() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !c.packageManager.canRequestPackageInstalls()) {
            showPermissionPrompt = true
        } else {
            showInstallConfirm = true
        }
    }

    fun openUnknownSourcesSettings() {
        note = "Allow \"Install unknown apps\" for Ayo Converter to install this APK."
        runCatching {
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${c.packageName}")
            )
            unknownSourcesLauncher.launch(settingsIntent)
        }.onFailure { e ->
            note = "Couldn't open install permission settings: ${e.message}"
        }
    }

    fun shareApk() {
        busy = true
        note = ""
        scope.launch {
            try {
                val safeName = apk.label.replace(Regex("[^A-Za-z0-9._-]+"), "-").trim('-').ifBlank { "app" }
                val uri = copyApkToShareUri()
                val intent = Intent(Intent.ACTION_SEND)
                    .setType("application/vnd.android.package-archive")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .putExtra(Intent.EXTRA_TITLE, "$safeName.apk")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                c.startActivity(Intent.createChooser(intent, "Share ${apk.label}"))
            } catch (e: Exception) {
                note = "Couldn't share this APK: ${e.message}"
            } finally {
                busy = false
            }
        }
    }

    val float by rememberInfiniteTransition(label = "float").animateFloat(-5f, 5f,
        infiniteRepeatable(tween(1400, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "y")
    val shape = RoundedCornerShape(14.dp)
    Dialog(onDismissRequest = close) {
        MaterialTheme(colorScheme = lightColorScheme()) {
            Surface(shape = RoundedCornerShape(24.dp), color = Color.White, shadowElevation = 12.dp) {
                Box(Modifier.fillMaxWidth()) {
                    if (apk.valid) {
                        IconButton(
                            onClick = { shareApk() },
                            enabled = !busy,
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(8.dp)
                                .testTag("apk_share_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Share,
                                contentDescription = "Share APK",
                                tint = Color(0xFF555555)
                            )
                        }
                    }
                    Column(
                        Modifier.fillMaxWidth().padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        apk.icon?.let {
                            Image(it.asImageBitmap(), null, Modifier.size(80.dp).graphicsLayer { translationY = float.dp.toPx() })
                        }
                        Text(apk.label, fontSize = 20.sp, textAlign = TextAlign.Center)
                        Text(apk.detail, fontSize = 13.sp, color = Color.Gray)
                        if (apk.valid) {
                            Text(
                                text = "${apk.packageName}\n${apk.signerSummary}",
                                fontSize = 11.sp,
                                color = Color(0xFF666666),
                                textAlign = TextAlign.Center
                            )
                        }
                        if (note.isNotEmpty()) Text(note, fontSize = 13.sp, color = Color(0xFF555555), textAlign = TextAlign.Center)
                        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            AyoOutlinedButton(
                                close,
                                Modifier.weight(1f).height(48.dp).testTag("apk_done_button"),
                                shape = shape
                            ) { Text("Done") }
                            if (apk.valid) Button(
                                { onInstallClicked() },
                                Modifier.weight(1f).height(48.dp).clip(shape).background(AyoGradient).testTag("apk_install_button"),
                                enabled = !busy,
                                shape = shape,
                                colors = ButtonDefaults.buttonColors(containerColor = Color.Transparent, contentColor = Color.White)
                            ) { Text(if (busy) "Working…" else "Install") }
                        }
                    }
                }
            }
        }
    }

    if (showPermissionPrompt) {
        AlertDialog(
            onDismissRequest = { showPermissionPrompt = false },
            title = { Text("Permission required to install") },
            text = {
                Text(
                    "Ayo Converter only installs an APK when you explicitly ask. To install ${apk.label} (${apk.packageName}), Android requires enabling \"Install unknown apps\" for Ayo Converter. Next, Android's system installer will ask you to review and confirm.\n\n${apk.signerSummary}"
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showPermissionPrompt = false
                        openUnknownSourcesSettings()
                    },
                    modifier = Modifier.testTag("apk_permission_continue_button")
                ) { Text("Allow & Continue") }
            },
            dismissButton = {
                TextButton(
                    onClick = { showPermissionPrompt = false },
                    modifier = Modifier.testTag("apk_permission_cancel_button")
                ) { Text("Cancel") }
            }
        )
    }

    if (showInstallConfirm) {
        AlertDialog(
            onDismissRequest = { showInstallConfirm = false },
            title = { Text("Install ${apk.label}?") },
            text = {
                Text(
                    "Package: ${apk.packageName}\n${apk.detail}\n${apk.signerSummary}\n\nOpen Android's system installer to review and install this APK? Only install APKs from sources you trust."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showInstallConfirm = false
                        launchInstaller()
                    },
                    modifier = Modifier.testTag("apk_confirm_install_button")
                ) { Text("Open installer") }
            },
            dismissButton = {
                TextButton(
                    onClick = { showInstallConfirm = false },
                    modifier = Modifier.testTag("apk_confirm_cancel_button")
                ) { Text("Cancel") }
            }
        )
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
