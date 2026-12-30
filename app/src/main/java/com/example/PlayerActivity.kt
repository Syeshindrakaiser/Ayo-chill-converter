package com.example

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.Surface
import android.view.WindowManager
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

data class Track(val uri: Uri, val name: String, val mime: String)

private fun track(c: Context, uri: Uri): Track {
    val name = runCatching {
        c.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull() ?: uri.lastPathSegment ?: "file"
    val declared = c.contentResolver.getType(uri)
        ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.').lowercase()) ?: ""
    // No extension means no type, so read the first bytes instead
    val mime = if (declared.isEmpty() || declared == "application/octet-stream") sniffMedia(c, uri) ?: declared else declared
    return Track(uri, name, mime)
}

private const val EXTRA_ALLOW_AUTO_RESCUE = "allow_auto_rescue"

/** Opens audio and video in the player. Returns false for any other file. */
fun playMedia(c: Context, uri: Uri, allowAutoRescue: Boolean = true): Boolean {
    val mime = track(c, uri).mime
    if (!mime.startsWith("audio/") && !mime.startsWith("video/")) return false
    c.startActivity(Intent(c, PlayerActivity::class.java).setData(uri)
        .putExtra(EXTRA_ALLOW_AUTO_RESCUE, allowAutoRescue)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
    return true
}

class PlayerActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent.data ?: return finish()
        val first = track(this, uri)
        val allowAutoRescue = intent.getBooleanExtra(EXTRA_ALLOW_AUTO_RESCUE, true)
        val customTreeUri = com.example.data.SettingsStore(this).options.value.customTreeUri
        setContent {
            MaterialTheme {
                PlayerScreen(
                    tracks = listOf(first),
                    allowAutoRescue = allowAutoRescue,
                    customTreeUri = customTreeUri
                ) { finish() }
            }
        }
    }
}

private fun time(ms: Long) = "%02d:%02d".format(ms / 60000, ms / 1000 % 60)

@androidx.annotation.OptIn(UnstableApi::class)
@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun PlayerScreen(
    tracks: List<Track>,
    allowAutoRescue: Boolean,
    customTreeUri: String?,
    close: () -> Unit
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val audioManager = remember(context) { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val scope = rememberCoroutineScope()
    val items = remember { tracks.toMutableStateList() }
    val player = remember {
        val renderers = DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)
            .forceEnableMediaCodecAsynchronousQueueing()
        ExoPlayer.Builder(context, renderers).build().apply {
            setAudioAttributes(AudioAttributes.DEFAULT, true)
            setHandleAudioBecomingNoisy(true)
            setSeekParameters(SeekParameters.CLOSEST_SYNC)
            setMediaItems(tracks.map { MediaItem.fromUri(it.uri) })
            prepare()
            play()
        }
    }
    var index by remember { mutableIntStateOf(0) }
    var duration by remember { mutableLongStateOf(0L) }
    var playing by remember { mutableStateOf(true) }
    var speed by remember { mutableFloatStateOf(1f) }
    var repeatMode by remember { mutableIntStateOf(Player.REPEAT_MODE_OFF) }
    var menu by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var controls by remember { mutableStateOf(true) }
    var locked by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var art by remember { mutableStateOf<ByteArray?>(null) }
    var title by remember { mutableStateOf<String?>(null) }
    var artist by remember { mutableStateOf("") }
    var showBrightness by remember { mutableStateOf(false) }
    var showVolume by remember { mutableStateOf(false) }
    var brightness by remember { mutableFloatStateOf(readSystemBrightnessFraction(context)) }
    val maxVolume = remember(audioManager) { readMaxMediaVolume(audioManager) }
    var volume by remember { mutableIntStateOf(readMediaVolume(audioManager)) }
    var muted by remember { mutableStateOf(volume == 0) }
    var resizeMode by remember { mutableIntStateOf(AspectRatioFrameLayout.RESIZE_MODE_FIT) }
    var pendingWriteAction by remember { mutableStateOf<String?>(null) }

    val current = items.getOrNull(index) ?: return
    val video = current.mime.startsWith("video/")
    var favorite by remember(current.uri) { mutableStateOf(isTrackFavorite(context, current.uri)) }
    var info by remember { mutableStateOf(false) }
    BackHandler { close() }

    val owner = LocalLifecycleOwner.current
    val view = LocalView.current

    fun setWindowBrightness(value: Float) {
        val clamped = value.coerceIn(0.05f, 1f)
        brightness = clamped
        activity?.window?.let { win ->
            win.attributes = win.attributes.apply { screenBrightness = clamped }
        }
    }

    fun resetWindowBrightness() {
        activity?.window?.let { win ->
            win.attributes = win.attributes.apply {
                screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }
        }
        brightness = readSystemBrightnessFraction(context)
        Toast.makeText(context, "Brightness set to auto", Toast.LENGTH_SHORT).show()
    }

    fun runRingtoneApply() {
        scope.launch {
            setAudioAsRingtone(context, current)
                .onSuccess { label ->
                    Toast.makeText(context, "Set \"$label\" as ringtone", Toast.LENGTH_SHORT).show()
                }
                .onFailure { err ->
                    Toast.makeText(context, err.message ?: "Couldn't set ringtone", Toast.LENGTH_LONG).show()
                }
        }
    }

    fun runSystemBrightnessApply() {
        val ok = applySystemBrightness(context, brightness)
        Toast.makeText(
            context,
            if (ok) "System brightness updated" else "Couldn't update system brightness",
            Toast.LENGTH_SHORT
        ).show()
    }

    val writeSettingsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        val action = pendingWriteAction
        pendingWriteAction = null
        if (!canModifySystemSettings(context)) {
            Toast.makeText(context, "Allow \"Modify system settings\" to use this control", Toast.LENGTH_LONG).show()
            return@rememberLauncherForActivityResult
        }
        when (action) {
            "ringtone" -> runRingtoneApply()
            "brightness" -> runSystemBrightnessApply()
        }
    }

    var writeSettingsPromptAction by remember { mutableStateOf<String?>(null) }

    fun launchWriteSettings(action: String) {
        pendingWriteAction = action
        runCatching {
            writeSettingsLauncher.launch(
                Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${context.packageName}"))
            )
        }.onFailure {
            pendingWriteAction = null
            Toast.makeText(context, "Couldn't open Modify system settings", Toast.LENGTH_LONG).show()
        }
    }

    fun requestWriteSettingsThen(action: String, run: () -> Unit) {
        if (canModifySystemSettings(context)) {
            run()
        } else {
            writeSettingsPromptAction = action
        }
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) { failed = true }
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) { failed = false }
        }
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) player.pause() }
        player.addListener(listener)
        owner.lifecycle.addObserver(observer)
        view.keepScreenOn = true
        onDispose {
            view.keepScreenOn = false
            owner.lifecycle.removeObserver(observer)
            player.release()
        }
    }
    LaunchedEffect(player) {
        while (true) {
            index = player.currentMediaItemIndex
            duration = player.duration.coerceAtLeast(0L)
            playing = player.isPlaying
            art = player.mediaMetadata.artworkData
            title = player.mediaMetadata.title?.toString()
            artist = player.mediaMetadata.artist?.toString().orEmpty()
            volume = readMediaVolume(audioManager)
            delay(250)
        }
    }

    val bitmap = remember(art) { art?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() } }
    val background = if (video || bitmap != null) Color.Black else Color(0xFFC58AF9)

    Box(Modifier.fillMaxSize().background(background)) {
        if (video) {
            AndroidView(
                factory = { PlayerView(it).apply { useController = false; this.player = player; this.resizeMode = resizeMode } },
                update = { it.resizeMode = resizeMode },
                modifier = Modifier.fillMaxSize()
            )
        }
        Box(
            Modifier.fillMaxSize().pointerInput(video, locked) {
                detectTapGestures {
                    if (locked) return@detectTapGestures
                    showBrightness = false
                    showVolume = false
                    if (video) controls = !controls
                }
            }
        )
        if (!video && bitmap != null) {
            val wide = LocalConfiguration.current.let { it.screenWidthDp > it.screenHeightDp }
            Image(bitmap, null, if (wide) Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 8.dp).fillMaxHeight(0.38f).fillMaxWidth(0.5f)
                else Modifier.align(Alignment.Center).padding(24.dp).fillMaxWidth().aspectRatio(1f))
        }
        if (failed && allowAutoRescue) {
            Surface(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding(),
                color = MaterialTheme.colorScheme.background
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = close) {
                            Icon(Icons.Filled.ArrowBackIosNew, contentDescription = "Back")
                        }
                        Text(
                            text = current.name,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    com.example.ui.screens.AutoRescueView(
                        uri = current.uri,
                        fileName = current.name,
                        reason = "Media playback failed or container damaged",
                        customTreeUri = customTreeUri,
                        onOpenOutput = { out ->
                            if (!playMedia(context, out.uri, allowAutoRescue = false)) {
                                val intent = Intent(Intent.ACTION_VIEW)
                                    .setDataAndType(out.uri, out.mimeType.ifBlank { "*/*" })
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                                runCatching { context.startActivity(intent) }
                            }
                        },
                        onShareOutput = { out ->
                            val send = Intent(Intent.ACTION_SEND)
                                .setType(out.mimeType.ifBlank { "*/*" })
                                .putExtra(Intent.EXTRA_STREAM, out.uri)
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                            runCatching { context.startActivity(Intent.createChooser(send, "Share ${out.fileName}")) }
                        },
                        modifier = Modifier.weight(1f).fillMaxWidth()
                    )
                }
            }
        } else if (failed) {
            Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("This file can't be played here", color = Color.White)
            }
        }
        if (locked) {
            Box(
                Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding(),
                contentAlignment = Alignment.TopEnd
            ) {
                IconButton(
                    onClick = { locked = false; controls = true },
                    modifier = Modifier.padding(12.dp).testTag("player_unlock_button")
                ) {
                    Box(
                        Modifier.size(40.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.55f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Filled.Lock, contentDescription = "Unlock controls", tint = Color.White)
                    }
                }
            }
        } else if (controls && !failed) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                Row(verticalAlignment = Alignment.Top) {
                    IconButton(
                        onClick = close,
                        modifier = Modifier.padding(8.dp).testTag("player_back_button")
                    ) {
                        Box(
                            Modifier.size(40.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.18f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Filled.ArrowBackIosNew, "Back", Modifier.size(20.dp), tint = Color.White)
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .horizontalScroll(rememberScrollState())
                            .padding(end = 4.dp, top = 8.dp),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        PlayerButton(
                            icon = if (favorite) Icons.Filled.Star else Icons.Outlined.StarBorder,
                            label = if (favorite) "Remove from favorites" else "Add to favorites",
                            tint = if (favorite) Color(0xFFFFD54F) else Color.White,
                            testTag = "player_favorite_button"
                        ) {
                            favorite = toggleTrackFavorite(context, current.uri)
                        }
                        PlayerButton(
                            icon = Icons.Filled.Brightness6,
                            label = "Brightness",
                            tint = if (showBrightness) Color(0xFFFFD54F) else Color.White,
                            testTag = "player_brightness_button"
                        ) {
                            showBrightness = !showBrightness
                            if (showBrightness) showVolume = false
                        }
                        PlayerButton(
                            icon = if (muted || volume == 0) Icons.Filled.VolumeOff else Icons.Filled.VolumeUp,
                            label = "Volume",
                            tint = if (showVolume) Color(0xFFFFD54F) else Color.White,
                            testTag = "player_volume_button"
                        ) {
                            showVolume = !showVolume
                            if (showVolume) showBrightness = false
                        }
                        PlayerButton(
                            icon = Icons.Filled.ScreenRotation,
                            label = "Rotate screen",
                            testTag = "player_rotate_button"
                        ) {
                            val rotation = view.display?.rotation ?: Surface.ROTATION_0
                            val isLandscape = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
                            activity?.requestedOrientation = if (isLandscape) {
                                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                            } else {
                                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                            }
                        }
                        if (video) {
                            PlayerButton(
                                icon = Icons.Filled.AspectRatio,
                                label = "Aspect ratio",
                                testTag = "player_aspect_button"
                            ) {
                                resizeMode = when (resizeMode) {
                                    AspectRatioFrameLayout.RESIZE_MODE_FIT -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                                    AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                                    else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                                }
                                val label = when (resizeMode) {
                                    AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> "Zoom / crop"
                                    AspectRatioFrameLayout.RESIZE_MODE_FILL -> "Stretch"
                                    else -> "Fit screen"
                                }
                                Toast.makeText(context, label, Toast.LENGTH_SHORT).show()
                            }
                        }
                        PlayerButton(
                            icon = Icons.Filled.LockOpen,
                            label = "Lock controls",
                            testTag = "player_lock_button"
                        ) {
                            showBrightness = false
                            showVolume = false
                            locked = true
                        }
                        PlayerButton(
                            icon = Icons.Filled.Share,
                            label = "Share",
                            testTag = "player_share_button"
                        ) {
                            runCatching {
                                context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(current.mime)
                                    .putExtra(Intent.EXTRA_STREAM, current.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
                            }
                        }
                        Box {
                            PlayerButton(Icons.Filled.MoreVert, "More", testTag = "player_more_button") { menu = true }
                            DropdownMenu(menu, { menu = false }) {
                                DropdownMenuItem(
                                    text = { Text("Delete permanently") },
                                    onClick = { menu = false; confirmDelete = true }
                                )
                                DropdownMenuItem(
                                    text = { Text("File info") },
                                    onClick = { menu = false; info = true }
                                )
                                DropdownMenuItem(
                                    text = { Text("Playback speed • ${speed}x") },
                                    onClick = {
                                        speed = when (speed) { 1f -> 1.25f; 1.25f -> 1.5f; 1.5f -> 2f; 2f -> 0.5f; else -> 1f }
                                        player.setPlaybackSpeed(speed)
                                    }
                                )
                                if (!video) {
                                    DropdownMenuItem(
                                        text = { Text("Set as ringtone") },
                                        onClick = {
                                            menu = false
                                            requestWriteSettingsThen("ringtone") { runRingtoneApply() }
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
                if (showBrightness) {
                    BrightnessPanel(
                        brightness = brightness,
                        onBrightnessChange = ::setWindowBrightness,
                        onApplySystem = { requestWriteSettingsThen("brightness") { runSystemBrightnessApply() } },
                        onResetAuto = ::resetWindowBrightness,
                        onDismiss = { showBrightness = false },
                        modifier = Modifier.align(Alignment.CenterHorizontally).padding(bottom = 12.dp)
                    )
                }
                if (showVolume) {
                    VolumePanel(
                        volume = volume,
                        maxVolume = maxVolume,
                        muted = muted,
                        onVolumeChange = { newVol ->
                            volume = newVol.coerceIn(0, maxVolume)
                            muted = volume == 0
                            player.volume = if (muted) 0f else 1f
                            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0)
                        },
                        onToggleMute = {
                            muted = !muted
                            player.volume = if (muted) 0f else 1f
                        },
                        onDismiss = { showVolume = false },
                        modifier = Modifier.align(Alignment.CenterHorizontally).padding(bottom = 12.dp)
                    )
                }
                Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                    Text(title ?: current.name, color = Color.White, fontSize = 18.sp, maxLines = 1,
                        overflow = TextOverflow.Clip, modifier = Modifier.basicMarquee())
                    if (artist.isNotEmpty()) Text(artist, color = Color.White, fontSize = 12.sp)
                    SeekBar(player, duration)
                    Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
                        PlayerButton(
                            icon = when (repeatMode) {
                                Player.REPEAT_MODE_ONE -> Icons.Filled.RepeatOne
                                else -> Icons.Filled.Repeat
                            },
                            label = when (repeatMode) {
                                Player.REPEAT_MODE_ONE -> "Repeat one"
                                Player.REPEAT_MODE_ALL -> "Repeat all"
                                else -> "Repeat off"
                            },
                            tint = if (repeatMode == Player.REPEAT_MODE_OFF) Color.White.copy(alpha = 0.6f) else Color(0xFFFFD54F),
                            testTag = "player_repeat_button"
                        ) {
                            repeatMode = when (repeatMode) {
                                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ONE
                                Player.REPEAT_MODE_ONE -> Player.REPEAT_MODE_ALL
                                else -> Player.REPEAT_MODE_OFF
                            }
                            player.repeatMode = repeatMode
                        }
                        PlayerButton(Icons.Filled.Replay10, "Rewind 10 seconds", testTag = "player_rewind_button") {
                            player.seekTo((player.currentPosition - 10_000L).coerceAtLeast(0L))
                        }
                        PlayerButton(Icons.Filled.SkipPrevious, "Previous", testTag = "player_prev_button") {
                            player.seekToPrevious()
                        }
                        FilledIconButton(
                            onClick = { if (player.isPlaying) player.pause() else player.play() },
                            modifier = Modifier.size(64.dp).testTag("player_play_pause_button"),
                            colors = IconButtonDefaults.filledIconButtonColors(containerColor = Color(0xFFE8EAED), contentColor = Color.Black)
                        ) { Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, "Play or pause") }
                        PlayerButton(Icons.Filled.SkipNext, "Next", testTag = "player_next_button") {
                            player.seekToNext()
                        }
                        PlayerButton(Icons.Filled.Forward10, "Forward 10 seconds", testTag = "player_forward_button") {
                            val target = player.currentPosition + 10_000L
                            player.seekTo(if (duration > 0L) target.coerceAtMost(duration) else target)
                        }
                    }
                }
            }
        }
    }

    if (info) {
        val size = remember(current) { runCatching { context.contentResolver.openAssetFileDescriptor(current.uri, "r")?.use { it.length } }.getOrNull() ?: -1L }
        AlertDialog(onDismissRequest = { info = false }, title = { Text("File info") },
            text = { Text("${current.name}\n${current.mime}\n" + if (size >= 0) android.text.format.Formatter.formatFileSize(context, size) else "Size unknown") },
            confirmButton = { TextButton(onClick = { info = false }) { Text("OK") } })
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete permanently?") },
            text = { Text(current.name) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    val doomed = current
                    if (!deleteTrack(context, doomed)) {
                        Toast.makeText(context, "Android won't let Ayo delete this file", Toast.LENGTH_LONG).show()
                    } else if (items.size == 1) close() else {
                        player.removeMediaItem(index)
                        items.removeAt(index)
                        index = player.currentMediaItemIndex
                    }
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } }
        )
    }
    writeSettingsPromptAction?.let { action ->
        val explanation = if (action == "ringtone") {
            "To set \"${current.name}\" as your ringtone, Android requires enabling \"Modify system settings\" for Ayo Converter. Only your ringtone will be changed."
        } else {
            "To save this brightness level as your device brightness, Android requires enabling \"Modify system settings\" for Ayo Converter. Only system brightness will be changed."
        }
        AlertDialog(
            onDismissRequest = { writeSettingsPromptAction = null },
            title = { Text("Allow modifying system settings?") },
            text = { Text(explanation) },
            confirmButton = {
                TextButton(
                    onClick = {
                        writeSettingsPromptAction = null
                        launchWriteSettings(action)
                    },
                    modifier = Modifier.testTag("player_write_settings_continue_button")
                ) { Text("Open Settings") }
            },
            dismissButton = {
                TextButton(
                    onClick = { writeSettingsPromptAction = null },
                    modifier = Modifier.testTag("player_write_settings_cancel_button")
                ) { Text("Cancel") }
            }
        )
    }
}

/** Only this part redraws while audio or video plays. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SeekBar(player: ExoPlayer, duration: Long) {
    var position by remember { mutableLongStateOf(player.currentPosition) }
    var seek by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(player) {
        while (true) {
            position = player.currentPosition
            delay(if (player.isPlaying) 50L else 200L)
        }
    }
    val length = duration.coerceAtLeast(1L).toFloat()
    Slider(
        value = (seek ?: position.toFloat()).coerceIn(0f, length),
        valueRange = 0f..length,
        onValueChange = { seek = it },
        onValueChangeFinished = {
            seek?.let { player.seekTo(it.toLong()); position = it.toLong() }
            seek = null
        },
        thumb = { Box(Modifier.size(12.dp).background(Color.White, CircleShape)) },
        track = {
            val done = ((seek ?: position.toFloat()) / length).coerceIn(0f, 1f)
            Box(Modifier.fillMaxWidth().height(3.dp).background(Color.White.copy(alpha = 0.35f), CircleShape)) {
                Box(Modifier.fillMaxWidth(done).height(3.dp).background(Color.White, CircleShape))
            }
        }
    )
    Row {
        Text(time(seek?.toLong() ?: position), color = Color.White, fontSize = 12.sp)
        Spacer(Modifier.weight(1f))
        Text(time(duration), color = Color.White, fontSize = 12.sp)
    }
}

@Composable
private fun PlayerButton(
    icon: ImageVector,
    label: String,
    tint: Color = Color.White,
    testTag: String? = null,
    onClick: () -> Unit
) {
    IconButton(
        onClick = onClick,
        modifier = if (testTag != null) Modifier.testTag(testTag) else Modifier
    ) {
        Icon(icon, label, tint = tint)
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private fun deleteTrack(c: Context, t: Track): Boolean = runCatching {
    if (t.uri.scheme == "file") t.uri.path?.let { File(it).delete() } ?: false
    else DocumentsContract.deleteDocument(c.contentResolver, t.uri)
}.getOrDefault(false)
