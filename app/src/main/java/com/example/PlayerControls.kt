package com.example

import android.content.ContentValues
import android.content.Context
import android.media.AudioManager
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Brightness6
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private const val PLAYER_PREFS = "player_prefs"
private const val KEY_FAVORITES = "favorite_tracks"

internal fun isTrackFavorite(context: Context, uri: Uri): Boolean {
    val prefs = context.getSharedPreferences(PLAYER_PREFS, Context.MODE_PRIVATE)
    return prefs.getStringSet(KEY_FAVORITES, emptySet()).orEmpty().contains(uri.toString())
}

internal fun toggleTrackFavorite(context: Context, uri: Uri): Boolean {
    val prefs = context.getSharedPreferences(PLAYER_PREFS, Context.MODE_PRIVATE)
    val updated = prefs.getStringSet(KEY_FAVORITES, emptySet()).orEmpty().toMutableSet()
    val key = uri.toString()
    val nowFavorite = if (updated.contains(key)) {
        updated.remove(key)
        false
    } else {
        updated.add(key)
        true
    }
    prefs.edit().putStringSet(KEY_FAVORITES, updated).apply()
    return nowFavorite
}

internal fun canModifySystemSettings(context: Context): Boolean =
    Settings.System.canWrite(context)

internal fun applySystemBrightness(context: Context, fraction: Float): Boolean {
    if (!Settings.System.canWrite(context)) return false
    val value = (fraction.coerceIn(0.05f, 1f) * 255f).roundToInt().coerceIn(1, 255)
    return runCatching {
        Settings.System.putInt(
            context.contentResolver,
            Settings.System.SCREEN_BRIGHTNESS_MODE,
            Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
        )
        Settings.System.putInt(
            context.contentResolver,
            Settings.System.SCREEN_BRIGHTNESS,
            value
        )
    }.isSuccess
}

internal suspend fun setAudioAsRingtone(context: Context, track: Track): Result<String> =
    withContext(Dispatchers.IO) {
        runCatching {
            if (!Settings.System.canWrite(context)) {
                throw SecurityException("Grant Modify system settings first.")
            }
            val resolver = context.contentResolver
            val title = track.name.substringBeforeLast('.').ifBlank { "Ayo Ringtone" }
            val ringtoneUri: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, track.name)
                    put(MediaStore.MediaColumns.TITLE, title)
                    put(MediaStore.MediaColumns.MIME_TYPE, track.mime.ifBlank { "audio/mpeg" })
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_RINGTONES)
                    put(MediaStore.Audio.Media.IS_RINGTONE, true)
                    put(MediaStore.Audio.Media.IS_MUSIC, false)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val inserted = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                    ?: error("Could not create ringtone entry.")
                try {
                    resolver.openInputStream(track.uri)?.use { input ->
                        resolver.openOutputStream(inserted)?.use { output ->
                            input.copyTo(output)
                        } ?: error("Could not open ringtone output.")
                    } ?: error("Could not read audio file.")
                    val ready = ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }
                    resolver.update(inserted, ready, null, null)
                } catch (t: Throwable) {
                    resolver.delete(inserted, null, null)
                    throw t
                }
                inserted
            } else {
                track.uri
            }
            RingtoneManager.setActualDefaultRingtoneUri(
                context,
                RingtoneManager.TYPE_RINGTONE,
                ringtoneUri
            )
            title
        }
    }

internal fun readSystemBrightnessFraction(context: Context): Float = runCatching {
    val raw = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
    (raw / 255f).coerceIn(0.05f, 1f)
}.getOrDefault(0.5f)

internal fun readMediaVolume(audioManager: AudioManager): Int =
    audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)

internal fun readMaxMediaVolume(audioManager: AudioManager): Int =
    audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

@Composable
internal fun PlayerAdjustmentPanel(
    title: String,
    valueLabel: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    leadingIcon: @Composable () -> Unit,
    secondaryActionLabel: String,
    onSecondaryAction: () -> Unit,
    onDismiss: () -> Unit,
    sliderTestTag: String,
    secondaryActionTestTag: String,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .widthIn(max = 360.dp)
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(Color.Black.copy(alpha = 0.78f))
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            leadingIcon()
            Spacer(Modifier.width(8.dp))
            Text(title, color = Color.White, fontSize = 14.sp, modifier = Modifier.weight(1f))
            Text(valueLabel, color = Color.White.copy(alpha = 0.85f), fontSize = 13.sp)
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("player_panel_close_button")
            ) {
                Icon(Icons.Filled.Close, contentDescription = "Close $title panel", tint = Color.White)
            }
        }
        Slider(
            value = value.coerceIn(valueRange.start, valueRange.endInclusive),
            onValueChange = onValueChange,
            valueRange = valueRange,
            colors = SliderDefaults.colors(
                thumbColor = Color.White,
                activeTrackColor = Color.White,
                inactiveTrackColor = Color.White.copy(alpha = 0.3f)
            ),
            modifier = Modifier.testTag(sliderTestTag)
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End
        ) {
            TextButton(
                onClick = onSecondaryAction,
                modifier = Modifier.testTag(secondaryActionTestTag)
            ) {
                Text(secondaryActionLabel, color = Color.White)
            }
        }
    }
}

@Composable
internal fun BrightnessPanel(
    brightness: Float,
    onBrightnessChange: (Float) -> Unit,
    onApplySystem: () -> Unit,
    onResetAuto: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .widthIn(max = 360.dp)
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(Color.Black.copy(alpha = 0.78f))
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Filled.Brightness6, contentDescription = null, tint = Color.White)
            Spacer(Modifier.width(8.dp))
            Text("Brightness", color = Color.White, fontSize = 14.sp, modifier = Modifier.weight(1f))
            Text("${(brightness * 100f).roundToInt()}%", color = Color.White.copy(alpha = 0.85f), fontSize = 13.sp)
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("player_brightness_close_button")
            ) {
                Icon(Icons.Filled.Close, contentDescription = "Close brightness panel", tint = Color.White)
            }
        }
        Slider(
            value = brightness.coerceIn(0.05f, 1f),
            onValueChange = onBrightnessChange,
            valueRange = 0.05f..1f,
            colors = SliderDefaults.colors(
                thumbColor = Color.White,
                activeTrackColor = Color.White,
                inactiveTrackColor = Color.White.copy(alpha = 0.3f)
            ),
            modifier = Modifier.testTag("player_brightness_slider")
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            TextButton(
                onClick = onResetAuto,
                modifier = Modifier.testTag("player_brightness_auto_button")
            ) {
                Text("Auto", color = Color.White.copy(alpha = 0.9f))
            }
            TextButton(
                onClick = onApplySystem,
                modifier = Modifier.testTag("player_brightness_system_button")
            ) {
                Text("Save to system", color = Color.White)
            }
        }
    }
}

@Composable
internal fun VolumePanel(
    volume: Int,
    maxVolume: Int,
    muted: Boolean,
    onVolumeChange: (Int) -> Unit,
    onToggleMute: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val pct = if (muted || maxVolume <= 0) 0 else ((volume.toFloat() / maxVolume.toFloat()) * 100f).roundToInt()
    PlayerAdjustmentPanel(
        title = "Volume",
        valueLabel = "$pct%",
        value = if (muted) 0f else volume.toFloat(),
        valueRange = 0f..maxVolume.toFloat().coerceAtLeast(1f),
        onValueChange = { onVolumeChange(it.roundToInt()) },
        leadingIcon = {
            Icon(
                imageVector = if (muted || volume == 0) Icons.Filled.VolumeOff else Icons.Filled.VolumeUp,
                contentDescription = null,
                tint = Color.White
            )
        },
        secondaryActionLabel = if (muted) "Unmute" else "Mute",
        onSecondaryAction = onToggleMute,
        onDismiss = onDismiss,
        sliderTestTag = "player_volume_slider",
        secondaryActionTestTag = "player_mute_button",
        modifier = modifier
    )
}
