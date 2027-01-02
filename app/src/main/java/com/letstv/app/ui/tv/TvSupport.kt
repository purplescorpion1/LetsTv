package com.letstv.app.ui.tv

import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.letstv.app.ui.theme.TvBlue
import com.letstv.app.ui.theme.TvBlueDim
import com.letstv.app.ui.theme.TvOnSurface
import com.letstv.app.ui.theme.TvOnSurfaceVariant
import com.letstv.app.ui.theme.TvOutline
import com.letstv.app.ui.theme.TvSurface
import com.letstv.app.ui.theme.TvSurfaceHigh
import com.letstv.app.ui.theme.TvSurfaceHighest

/** Root destinations of the Android TV layout. */
enum class TvScreen {
    ADD_PLAYLIST,
    GUIDE,
    VOD,
    RECORDINGS,
    SETTINGS,
    ABOUT_APP,
    RECORDING_SETTINGS,
    EPG_SOURCES,
}

/** True on Android TV / leanback devices and on anything running in television UI mode. */
fun Context.isTelevision(): Boolean {
    val pm = packageManager
    if (pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK)) return true
    if (pm.hasSystemFeature(PackageManager.FEATURE_TELEVISION)) return true
    val ui = getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
    return ui?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
}

/** Leaves the app for the device home screen. Used by long-press Back with nothing playing. */
fun Context.goToHomeScreen() {
    val intent = Intent(Intent.ACTION_MAIN).apply {
        addCategory(Intent.CATEGORY_HOME)
        flags = Intent.FLAG_ACTIVITY_NEW_TASK
    }
    runCatching { startActivity(intent) }
}

/**
 * Bridge between the Activity's Back key interceptor and the TV composable tree. The TV app owns
 * one handler for the lifetime of the composition; the handler returns true when it consumed the
 * key. [longPress] is true when the Back key was held past the long-press threshold.
 */
object TvBackBus {
    @Volatile
    var handler: ((longPress: Boolean) -> Boolean)? = null
}

/** A large remote-friendly button: white focus ring, blue fill when focused. */
@Composable
fun TvButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    primary: Boolean = true,
    compact: Boolean = false,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    val background = when {
        !enabled -> TvSurface
        primary -> if (focused) TvBlue else TvBlueDim
        focused -> TvSurfaceHighest
        else -> TvSurfaceHigh
    }
    Box(
        modifier = modifier
            .clip(shape)
            .background(background)
            .border(
                width = if (focused) 2.dp else 1.dp,
                color = if (focused) Color.White else TvOutline,
                shape = shape,
            )
            .onFocusChanged { focused = enabled && it.isFocused }
            .clickable(enabled = enabled, onClick = onClick)
            .padding(
                horizontal = if (compact) 14.dp else 20.dp,
                vertical = if (compact) 8.dp else 11.dp,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge.copy(
                fontSize = if (compact) 12.5.sp else 14.sp,
            ),
            fontWeight = FontWeight.SemiBold,
            color = if (enabled) Color.White else TvOnSurfaceVariant.copy(alpha = 0.5f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** A focusable list row using standard Compose focus traversal (VOD, EPG picker, lists). */
@Composable
fun TvClickableRow(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    contentPadding: PaddingValues = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
    background: Color = if (selected) TvBlueDim.copy(alpha = 0.35f) else TvSurface,
    content: @Composable RowScope.() -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (focused) TvSurfaceHighest else background)
            .border(
                width = if (focused) 2.dp else 1.dp,
                color = if (focused) TvBlue else TvOutline.copy(alpha = 0.6f),
                shape = shape,
            )
            .onFocusChanged { focused = it.isFocused }
            .clickable(onClick = onClick)
            .padding(contentPadding),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

/** Small uppercase section label shared by the TV screens. */
@Composable
fun TvSectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text.uppercase(),
        modifier = modifier,
        style = MaterialTheme.typography.labelMedium,
        color = TvOnSurfaceVariant,
        fontWeight = FontWeight.SemiBold,
    )
}

/** Primary text colour constant for TV surfaces. */
val TvTextPrimary: Color = TvOnSurface
