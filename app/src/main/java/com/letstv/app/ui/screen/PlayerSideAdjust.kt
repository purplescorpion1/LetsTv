package com.letstv.app.ui.screen

import android.app.Activity
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import android.view.Window
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.automirrored.filled.VolumeMute
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.BrightnessHigh
import androidx.compose.material.icons.filled.BrightnessLow
import androidx.compose.material.icons.filled.BrightnessMedium
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** Which system level a one-finger vertical drag on the hidden-overlay player is driving. */
internal enum class AdjustZone { VOLUME, BRIGHTNESS }

/** HUD payload shown while a volume or brightness drag is active. */
internal data class AdjustHud(val zone: AdjustZone, val fraction: Float)

/**
 * Pure mapping rules behind the player's one-finger volume / brightness drags. Kept free of
 * Android types so the range and clamping behaviour is unit-tested on the JVM.
 */
internal object PlayerAdjustMath {
    /** A drag across this share of the screen height covers the whole 0..1 range. */
    const val DRAG_RANGE_FRACTION = 0.6f

    /**
     * Window brightness applied at bar 0. `screenBrightness = 0f` drives the panel backlight
     * fully dark on OLED/AMOLED devices, so the empty end of the bar lands on the device's
     * lowest safely visible level (2% backlight) instead of a black screen.
     */
    const val MIN_WINDOW_BRIGHTNESS = 0.02f

    /** Left half of the player drives volume, right half drives brightness. */
    fun zoneFor(x: Float, width: Float): AdjustZone =
        if (x < width / 2f) AdjustZone.VOLUME else AdjustZone.BRIGHTNESS

    /** [dragUpPx] is positive while the finger moves up the screen (increase). */
    fun draggedFraction(start: Float, dragUpPx: Float, rangePx: Float): Float {
        if (rangePx <= 0f) return start.coerceIn(0f, 1f)
        return (start + dragUpPx / rangePx).coerceIn(0f, 1f)
    }

    fun volumeFraction(current: Int, min: Int, max: Int): Float =
        if (max <= min) 0f else ((current - min).toFloat() / (max - min)).coerceIn(0f, 1f)

    fun volumeLevel(fraction: Float, min: Int, max: Int): Int =
        if (max <= min) min
        else (min + (fraction.coerceIn(0f, 1f) * (max - min)).roundToInt()).coerceIn(min, max)

    /** `Settings.System.SCREEN_BRIGHTNESS` stores raw levels; Android's range tops out at 255. */
    const val SYSTEM_BRIGHTNESS_MAX = 255f

    fun systemBrightnessFraction(raw: Int, maxRaw: Int = 255): Float =
        if (maxRaw <= 0) 0f else (raw.toFloat() / maxRaw).coerceIn(0f, 1f)

    /** Bar fraction 0 maps to [MIN_WINDOW_BRIGHTNESS], fraction 1 to full brightness. */
    fun windowBrightnessFor(fraction: Float): Float =
        MIN_WINDOW_BRIGHTNESS + fraction.coerceIn(0f, 1f) * (1f - MIN_WINDOW_BRIGHTNESS)

    fun fractionForWindowBrightness(brightness: Float): Float =
        ((brightness - MIN_WINDOW_BRIGHTNESS) / (1f - MIN_WINDOW_BRIGHTNESS)).coerceIn(0f, 1f)
}

/** Current 0..1 value of the zone when a drag begins. */
internal fun readAdjustFraction(
    context: Context,
    audioManager: AudioManager,
    zone: AdjustZone,
): Float = when (zone) {
    AdjustZone.VOLUME -> {
        val min = audioManager.minMusicVolume()
        PlayerAdjustMath.volumeFraction(
            current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC),
            min = min,
            max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC),
        )
    }

    AdjustZone.BRIGHTNESS -> readBrightnessFraction(context)
}

/**
 * Applies [fraction] to the zone and returns the value the device actually accepted (the volume
 * stream quantises to integer steps; a blocked volume change leaves the fraction untouched).
 */
internal fun applyAdjustFraction(
    context: Context,
    audioManager: AudioManager,
    zone: AdjustZone,
    fraction: Float,
): Float = when (zone) {
    AdjustZone.VOLUME -> applyVolumeFraction(audioManager, fraction)
    AdjustZone.BRIGHTNESS -> applyBrightnessFraction(context, fraction)
}

private fun AudioManager.minMusicVolume(): Int =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        getStreamMinVolume(AudioManager.STREAM_MUSIC)
    } else {
        0
    }

private fun applyVolumeFraction(audioManager: AudioManager, fraction: Float): Float {
    val min = audioManager.minMusicVolume()
    val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
    val level = PlayerAdjustMath.volumeLevel(fraction, min, max)
    // setStreamVolume throws SecurityException while Do Not Disturb suppresses stream changes;
    // the read-back below then reports the untouched level so the bar does not lie.
    try {
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0)
    } catch (_: SecurityException) {
        // Blocked by policy: the read-back reports the real level.
    }
    return PlayerAdjustMath.volumeFraction(
        current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC),
        min = min,
        max = max,
    )
}

/**
 * Brightness is applied as a per-window override (`WindowManager.LayoutParams.screenBrightness`)
 * rather than written to the system setting, so no WRITE_SETTINGS grant is needed and the rest of
 * the app returns to the system brightness as soon as the player clears the override on exit.
 */
private fun readBrightnessFraction(context: Context): Float {
    val window = (context as? Activity)?.window
    val override = window?.attributes?.screenBrightness
        ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    if (override >= 0f) return PlayerAdjustMath.fractionForWindowBrightness(override)
    val raw = runCatching {
        Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
    }.getOrNull() ?: return 0.5f
    return PlayerAdjustMath.systemBrightnessFraction(raw)
}

private fun applyBrightnessFraction(context: Context, fraction: Float): Float {
    val window = (context as? Activity)?.window ?: return fraction.coerceIn(0f, 1f)
    val attrs = window.attributes
    attrs.screenBrightness = PlayerAdjustMath.windowBrightnessFor(fraction)
    window.attributes = attrs
    return PlayerAdjustMath.fractionForWindowBrightness(window.attributes.screenBrightness)
}

/** Drops the player's window brightness override so the device sensor / system level returns. */
internal fun clearBrightnessOverride(window: Window?) {
    val w = window ?: return
    val attrs = w.attributes
    if (attrs.screenBrightness >= 0f) {
        attrs.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        w.attributes = attrs
    }
}

/**
 * Bar HUD for the active drag: volume on the left edge, brightness on the right edge, filling
 * bottom-up from empty (muted / device minimum brightness) to full (max volume / full brightness).
 */
@Composable
internal fun PlayerAdjustHudOverlay(hud: AdjustHud) {
    val fraction = hud.fraction.coerceIn(0f, 1f)
    val onLeft = hud.zone == AdjustZone.VOLUME
    Box(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .align(if (onLeft) Alignment.CenterStart else Alignment.CenterEnd)
                .padding(horizontal = 24.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(Color.Black.copy(alpha = 0.62f))
                .padding(horizontal = 12.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = adjustHudIcon(hud.zone, fraction),
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(22.dp),
            )
            Box(
                modifier = Modifier
                    .width(8.dp)
                    .height(168.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(Color.White.copy(alpha = 0.24f)),
            ) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .fillMaxHeight(fraction)
                        .clip(RoundedCornerShape(4.dp))
                        .background(MaterialTheme.colorScheme.secondary),
                )
            }
            Text(
                text = "${(fraction * 100).roundToInt()}%",
                color = Color.White,
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}

private fun adjustHudIcon(zone: AdjustZone, fraction: Float): ImageVector = when (zone) {
    AdjustZone.VOLUME -> when {
        fraction <= 0f -> Icons.AutoMirrored.Filled.VolumeMute
        fraction < 0.5f -> Icons.AutoMirrored.Filled.VolumeDown
        else -> Icons.AutoMirrored.Filled.VolumeUp
    }

    AdjustZone.BRIGHTNESS -> when {
        fraction < 0.34f -> Icons.Filled.BrightnessLow
        fraction < 0.67f -> Icons.Filled.BrightnessMedium
        else -> Icons.Filled.BrightnessHigh
    }
}
