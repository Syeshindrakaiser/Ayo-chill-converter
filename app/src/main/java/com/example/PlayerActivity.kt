package com.example

import android.app.Activity
import android.content.ContentValues
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import java.io.File
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.media.RingtoneManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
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
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay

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

/** Opens audio and video in the player. Returns false for any other file. */
fun playMedia(c: Context, uri: Uri): Boolean {
    val mime = track(c, uri).mime
    if (!mime.startsWith("audio/") && !mime.startsWith("video/")) return false
    c.startActivity(Intent(c, PlayerActivity::class.java).setData(uri)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
    return true
}

class PlayerActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent.data ?: return finish()
        val first = track(this, uri)
        setContent { MaterialTheme { PlayerScreen(listOf(first)) { finish() } } }
    }
}

private fun time(ms: Long) = "%02d:%02d".format(ms / 60000, ms / 1000 % 60)

@androidx.annotation.OptIn(UnstableApi::class)
@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun PlayerScreen(tracks: List<Track>, close: () -> Unit) {
    val context = LocalContext.current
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
    var menu by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var controls by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var art by remember { mutableStateOf<ByteArray?>(null) }
    var title by remember { mutableStateOf<String?>(null) }
    var artist by remember { mutableStateOf("") }

    val current = items.getOrNull(index) ?: return
    val video = current.mime.startsWith("video/")
    var info by remember { mutableStateOf(false) }
    BackHandler { close() }

    val owner = LocalLifecycleOwner.current
    val view = LocalView.current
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
            delay(250)
        }
    }

    val bitmap = remember(art) { art?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() } }
    val background = if (video || bitmap != null) Color.Black else Color(0xFFC58AF9)

    Box(Modifier.fillMaxSize().background(background)) {
        if (video) {
            AndroidView(
                factory = { PlayerView(it).apply { useController = false; this.player = player } },
                modifier = Modifier.fillMaxSize()
            )
        }
        Box(Modifier.fillMaxSize().pointerInput(video) { detectTapGestures { if (video) controls = !controls } })
        if (!video && bitmap != null) {
            val wide = LocalConfiguration.current.let { it.screenWidthDp > it.screenHeightDp }
            Image(bitmap, null, if (wide) Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 8.dp).fillMaxHeight(0.38f).fillMaxWidth(0.5f)
                else Modifier.align(Alignment.Center).padding(24.dp).fillMaxWidth().aspectRatio(1f))
        }
        if (failed) {
            Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("This file can't be played here", color = Color.White)
            }
        }
        if (controls) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                Row(verticalAlignment = Alignment.Top) {
                    Box(
                        Modifier.padding(12.dp).size(42.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.18f))
                            .clickable { close() },
                        contentAlignment = Alignment.Center
                    ) { Icon(Icons.Filled.ArrowBackIosNew, "Back", Modifier.size(20.dp), tint = Color.White) }
                    Spacer(Modifier.weight(1f))
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box {
                        PlayerButton(Icons.Filled.MoreVert, "More") { menu = true }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem({ Text("Delete permanently") }, { menu = false; confirmDelete = true })
                            DropdownMenuItem({ Text("File info") }, { menu = false; info = true })
                            if (!video) {
                                DropdownMenuItem({ Text("Set as ringtone") }, { menu = false; setRingtone(context, current) })
                            }
                            DropdownMenuItem({ Text("Playback speed • ${speed}x") }, {
                                speed = when (speed) { 1f -> 1.25f; 1.25f -> 1.5f; 1.5f -> 2f; 2f -> 0.5f; else -> 1f }
                                player.setPlaybackSpeed(speed)
                            })
                        }
                    }
                    PlayerButton(Icons.Filled.Share, "Share") {
                        runCatching {
                            context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(current.mime)
                                .putExtra(Intent.EXTRA_STREAM, current.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
                        }
                    }
                    }
                }
                Spacer(Modifier.weight(1f))
                Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                    Text(title ?: current.name, color = Color.White, fontSize = 18.sp, maxLines = 1,
                        overflow = TextOverflow.Clip, modifier = Modifier.basicMarquee())
                    if (artist.isNotEmpty()) Text(artist, color = Color.White, fontSize = 12.sp)
                    SeekBar(player, duration)
                    Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
                        PlayerButton(Icons.Filled.SkipPrevious, "Previous") { player.seekToPrevious() }
                        FilledIconButton(
                            onClick = { if (player.isPlaying) player.pause() else player.play() },
                            modifier = Modifier.size(64.dp),
                            colors = IconButtonDefaults.filledIconButtonColors(containerColor = Color(0xFFE8EAED), contentColor = Color.Black)
                        ) { Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, "Play or pause") }
                        PlayerButton(Icons.Filled.SkipNext, "Next") { player.seekToNext() }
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
private fun PlayerButton(icon: ImageVector, label: String, tint: Color = Color.White, onClick: () -> Unit) {
    IconButton(onClick = onClick) { Icon(icon, label, tint = tint) }
}

private fun deleteTrack(c: Context, t: Track): Boolean = runCatching {
    if (t.uri.scheme == "file") t.uri.path?.let { File(it).delete() } ?: false
    else DocumentsContract.deleteDocument(c.contentResolver, t.uri)
}.getOrDefault(false)

private fun setRingtone(context: Context, t: Track) {
    fun toast(message: String) = Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    if (Build.VERSION.SDK_INT < 29) return toast("Setting a ringtone needs Android 10 or newer")
    if (!Settings.System.canWrite(context)) {
        context.startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${context.packageName}")))
        return toast("Allow this, then tap Set as ringtone again")
    }
    val set = runCatching {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, t.name)
            put(MediaStore.MediaColumns.MIME_TYPE, t.mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Ringtones/")
        }
        val copy = context.contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            ?: return@runCatching false
        val out = context.contentResolver.openOutputStream(copy) ?: return@runCatching false
        val input = context.contentResolver.openInputStream(t.uri) ?: return@runCatching false
        out.use { o -> input.use { it.copyTo(o) } }
        RingtoneManager.setActualDefaultRingtoneUri(context, RingtoneManager.TYPE_RINGTONE, copy)
        true
    }.getOrDefault(false)
    toast(if (set) "Ringtone set" else "Android can't use this file as a ringtone")
}
