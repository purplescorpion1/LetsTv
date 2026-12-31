package com.letstv.app.ui.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.SubtitlesOff
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.Format
import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.Program
import com.letstv.app.ui.components.ChannelLogo
import com.letstv.app.ui.components.rememberChannelLogoContext
import com.letstv.app.ui.components.rememberChannelLogoContexts
import com.letstv.app.ui.components.resolveFor
import com.letstv.app.ui.theme.TvBackground
import com.letstv.app.ui.theme.TvBlue
import com.letstv.app.ui.theme.TvOnSurface
import com.letstv.app.ui.theme.TvOnSurfaceVariant
import com.letstv.app.ui.theme.TvOutline
import com.letstv.app.ui.theme.TvSurface
import com.letstv.app.ui.theme.TvSurfaceHigh
import com.letstv.app.ui.theme.TvSurfaceHighest
import com.letstv.app.ui.util.formatClock
import com.letstv.app.ui.util.formatDay
import com.letstv.app.ui.util.formatDuration
import com.letstv.app.ui.util.formatRangeCompact
import com.letstv.app.ui.util.formatRulerHeader
import kotlin.math.abs
import kotlin.math.roundToInt
import java.util.Locale

internal fun tvQualityBadge(width: Int, height: Int): String? {
    val h = if (height > 0) height else 0
    return when {
        h >= 4320 -> "8K"
        h >= 2160 -> "4K"
        h >= 1440 -> "QHD"
        h >= 1080 -> "FHD"
        h >= 720 -> "HD"
        h >= 480 -> "SD"
        h > 0 -> "SD"
        width >= 3840 -> "4K"
        width >= 1920 -> "FHD"
        width >= 1280 -> "HD"
        width > 0 -> "SD"
        else -> null
    }
}

internal fun tvFpsBadge(frameRate: Float): String? {
    if (!frameRate.isFinite() || frameRate <= 0f) return null
    return "${frameRate.roundToInt()} FPS"
}

internal fun tvAudioBadge(format: Format?): String? {
    val channels = format?.channelCount ?: 0
    return when (channels) {
        1 -> "MONO"
        2 -> "STEREO"
        6 -> "5.1"
        7 -> "6.1"
        8 -> "7.1"
        in 3..Int.MAX_VALUE -> "$channels CH"
        else -> null
    }
}

internal fun tvBitrateLabel(bitrate: Int): String? = when {
    bitrate >= 1_000_000 -> String.format(Locale.US, "%.2f Mbps", bitrate / 1_000_000.0)
    bitrate >= 1_000 -> "${bitrate / 1_000} kbps"
    else -> null
}

internal data class TvPlayerOptionChoice(
    val section: String,
    val label: String,
    val detail: String?,
    val selected: Boolean,
    val action: () -> Unit,
)

// ---------------------------------------------------------------------------------------------
// Main player overlay: now / next, quality badges, recent channels, TV guide, delete history
// ---------------------------------------------------------------------------------------------

@Composable
internal fun TvPlayerInfoOverlay(
    playback: TvPlaybackController,
    now: Long,
    currentProgram: Program?,
    nextProgram: Program?,
    recent: List<TvRecentChannel>,
    focusIndex: Int,
    modifier: Modifier = Modifier,
) {
    val channel = playback.channel
    val logoContext = rememberChannelLogoContext(playback.playlistId)
    val channelLogoUrls = channel?.let { logoContext.resolve(it) }.orEmpty()
    val recentLogoContexts = rememberChannelLogoContexts(recent.map { it.playlistId }.distinct())
    val selectedVideoOption = playback.availableTracks.videoOptions.firstOrNull { it.isSelected }
    val width = playback.videoFormat?.width?.takeIf { it > 0 }
        ?: playback.videoSize.width.takeIf { it > 0 }
        ?: selectedVideoOption?.width
        ?: 0
    val height = playback.videoFormat?.height?.takeIf { it > 0 }
        ?: playback.videoSize.height.takeIf { it > 0 }
        ?: selectedVideoOption?.height
        ?: 0
    val frameRate = playback.videoFormat?.frameRate?.takeIf { it > 0f }
        ?: selectedVideoOption?.frameRate
        ?: 0f
    val badges = listOfNotNull(
        tvQualityBadge(width, height),
        tvFpsBadge(frameRate),
        tvAudioBadge(playback.audioFormat),
    )

    Box(modifier.fillMaxSize()) {
        TvOverlayTopBar(
            playback = playback,
            now = now,
            modifier = Modifier.align(Alignment.TopStart),
        )

        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        listOf(
                            Color.Transparent,
                            Color.Black.copy(alpha = 0.72f),
                            Color.Black.copy(alpha = 0.90f),
                        ),
                    ),
                )
                .padding(top = 46.dp)
                .padding(horizontal = 32.dp)
                .padding(bottom = 16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ChannelLogo(
                    url = channelLogoUrls.getOrNull(0),
                    fallbackUrl = channelLogoUrls.getOrNull(1),
                    label = channel?.name.orEmpty(),
                    size = 82.dp,
                    cacheOwner = playback.playlistId,
                    transparent = true,
                )
                Spacer(Modifier.width(18.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = currentProgram?.title ?: channel?.name ?: "No guide data",
                        style = MaterialTheme.typography.titleLarge.copy(fontSize = 24.sp),
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (currentProgram != null) {
                            Text(
                                text = formatRangeCompact(currentProgram.start, currentProgram.stop),
                                style = MaterialTheme.typography.bodyMedium,
                                color = Color.White.copy(alpha = 0.88f),
                                maxLines = 1,
                            )
                            Box(
                                Modifier
                                    .padding(horizontal = 10.dp)
                                    .width(28.dp)
                                    .height(1.dp)
                                    .background(Color.White.copy(alpha = 0.45f)),
                            )
                            val remaining = if (currentProgram.isLiveAt(now)) {
                                val minutes = ((currentProgram.stop - now) / 60_000L).toInt()
                                    .coerceAtLeast(1)
                                "$minutes min"
                            } else {
                                formatDuration(currentProgram.durationMinutes)
                            }
                            Text(
                                text = remaining,
                                style = MaterialTheme.typography.bodyMedium,
                                color = Color.White.copy(alpha = 0.88f),
                                maxLines = 1,
                            )
                            Spacer(Modifier.width(14.dp))
                        }
                        channel?.let { ch ->
                            Text(
                                text = buildString {
                                    if (ch.channelNumber > 0) append("${ch.channelNumber} ")
                                    append(ch.name)
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        badges.forEach { badge ->
                            Spacer(Modifier.width(8.dp))
                            TvInfoBadge(badge)
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    val nextLine = when {
                        nextProgram != null -> buildString {
                            append(formatRangeCompact(nextProgram.start, nextProgram.stop))
                            append("   ")
                            append(nextProgram.title)
                        }
                        currentProgram?.description?.isNotBlank() == true -> currentProgram.description
                        else -> "No programme information"
                    }
                    if (nextLine.isNotBlank()) {
                        Text(
                            text = nextLine,
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color.White.copy(alpha = 0.82f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            Spacer(Modifier.height(8.dp))
            val progress = if (currentProgram != null) {
                val span = (currentProgram.stop - currentProgram.start).coerceAtLeast(1L)
                ((now - currentProgram.start).toFloat() / span.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
            TvInfoProgress(progress)
            Spacer(Modifier.height(12.dp))

            val tileCount = recent.size + 2
            val safeFocus = focusIndex.coerceIn(0, tileCount - 1)
            val tileState = rememberLazyListState()
            LaunchedEffect(safeFocus) {
                if (tileCount > 0) runCatching { tileState.animateScrollToItem(safeFocus) }
            }
            LazyRow(
                state = tileState,
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item(key = "guide") {
                    TvOverlayTile(
                        label = "TV guide",
                        focused = safeFocus == 0,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.List,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(34.dp),
                        )
                    }
                }
                itemsIndexed(
                    recent,
                    key = { _, item -> "recent:${item.playlistId}:${item.channelId}" },
                ) { index, item ->
                    TvOverlayTile(
                        label = item.name,
                        focused = safeFocus == index + 1,
                    ) {
                        val logoUrls = recentLogoContexts.resolveFor(
                            playlistId = item.playlistId,
                            playlistLogo = item.logoUrl,
                            guideKey = item.guideKey,
                        )
                        ChannelLogo(
                            url = logoUrls.getOrNull(0),
                            fallbackUrl = logoUrls.getOrNull(1),
                            label = item.name,
                            size = 42.dp,
                            cacheOwner = item.playlistId,
                            transparent = true,
                        )
                    }
                }
                item(key = "clear") {
                    TvOverlayTile(
                        label = "Delete history",
                        focused = safeFocus == tileCount - 1,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Delete,
                            contentDescription = null,
                            tint = if (recent.isEmpty()) TvOnSurfaceVariant else Color.White,
                            modifier = Modifier.size(34.dp),
                        )
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = "OK: select · Down: actions · Back: close",
                style = MaterialTheme.typography.labelMedium,
                color = Color.White.copy(alpha = 0.62f),
            )
        }
    }
}

@Composable
private fun TvOverlayTopBar(
    playback: TvPlaybackController,
    now: Long,
    modifier: Modifier = Modifier,
) {
    val channel = playback.channel
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(Color.Black.copy(alpha = 0.70f), Color.Transparent),
                ),
            )
            .padding(horizontal = 32.dp, vertical = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val location = buildString {
            channel?.groupTitle?.takeIf { it.isNotBlank() }?.let { append(it) }
            channel?.name?.takeIf { it.isNotBlank() }?.let { name ->
                if (isNotEmpty()) append(" • ")
                append(name)
            }
        }
        Text(
            text = location,
            style = MaterialTheme.typography.titleMedium,
            color = Color.White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "${formatDay(now)}, ${formatClock(now)}",
            style = MaterialTheme.typography.titleMedium,
            color = Color.White.copy(alpha = 0.92f),
            maxLines = 1,
        )
    }
}

// ---------------------------------------------------------------------------------------------
// Action icon row shown when Down is pressed from the info overlay
// ---------------------------------------------------------------------------------------------

@Composable
internal fun TvPlayerActionsOverlay(
    playback: TvPlaybackController,
    now: Long,
    focusIndex: Int,
    modifier: Modifier = Modifier,
) {
    val channel = playback.channel
    val favorite = channel?.favorite == true
    val tracks = playback.availableTracks
    val selectedVideo = playback.selectedVideoQualityKey
        ?.let { key -> tracks.videoOptions.firstOrNull { it.key == key } }
        ?: tracks.videoOptions.firstOrNull { it.isSelected }
    val width = playback.videoFormat?.width?.takeIf { it > 0 }
        ?: playback.videoSize.width.takeIf { it > 0 }
        ?: selectedVideo?.width
        ?: 0
    val height = playback.videoFormat?.height?.takeIf { it > 0 }
        ?: playback.videoSize.height.takeIf { it > 0 }
        ?: selectedVideo?.height
        ?: 0
    val bitrate = playback.videoFormat?.bitrate?.takeIf { it > 0 }
        ?: selectedVideo?.bitrate?.takeIf { it > 0 }
        ?: 0
    val videoLine1 = if (width > 0 && height > 0) {
        "$width × $height"
    } else {
        selectedVideo?.label ?: "Video quality"
    }
    val videoLine2 = listOfNotNull(
        tvQualityBadge(width, height),
        tvBitrateLabel(bitrate),
    ).joinToString(" · ").ifBlank { selectedVideo?.label ?: "Auto" }

    val selectedAudio = tracks.audioOptions.firstOrNull { it.isSelected }
        ?: tracks.audioOptions.firstOrNull()
    val audioLine1 = selectedAudio?.label?.substringBefore(" · ") ?: "Audio"
    val audioLine2 = listOfNotNull(
        selectedAudio?.label?.substringAfter(" · ", "")?.takeIf { it.isNotBlank() },
        tvAudioBadge(playback.audioFormat),
    ).joinToString(" · ").ifBlank { selectedAudio?.detail ?: "Track" }

    val selectedSubtitle = if (playback.subtitlesEnabled) {
        tracks.subtitleOptions.firstOrNull { it.isSelected }
    } else {
        null
    }
    val subtitleLine1 = when {
        !playback.subtitlesEnabled -> "Off"
        selectedSubtitle != null -> selectedSubtitle.label.substringBefore(" · ")
        else -> "On"
    }

    Box(modifier.fillMaxSize()) {
        TvOverlayTopBar(
            playback = playback,
            now = now,
            modifier = Modifier.align(Alignment.TopStart),
        )
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        listOf(
                            Color.Transparent,
                            Color.Black.copy(alpha = 0.62f),
                            Color.Black.copy(alpha = 0.86f),
                        ),
                    ),
                )
                .padding(top = 72.dp)
                .padding(horizontal = 24.dp)
                .padding(bottom = 14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.Top,
            ) {
                TvPlayerActionButton(
                    icon = if (favorite) Icons.Filled.Star else Icons.Outlined.StarBorder,
                    label = if (favorite) "Remove from Favorites" else "Add to Favorites",
                    detail = null,
                    focused = focusIndex == 0,
                )
                TvPlayerActionButton(
                    icon = Icons.Filled.GridView,
                    label = "Multiscreen",
                    detail = "Watch multiple channels",
                    focused = focusIndex == 1,
                )
                TvPlayerActionButton(
                    icon = Icons.Filled.Videocam,
                    label = videoLine1,
                    detail = videoLine2,
                    focused = focusIndex == 2,
                )
                TvPlayerActionButton(
                    icon = Icons.Filled.VolumeUp,
                    label = audioLine1,
                    detail = audioLine2,
                    focused = focusIndex == 3,
                )
                TvPlayerActionButton(
                    icon = if (playback.subtitlesEnabled) Icons.Filled.Subtitles else Icons.Filled.SubtitlesOff,
                    label = subtitleLine1,
                    detail = "Subtitles",
                    focused = focusIndex == 4,
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Left / Right: move · OK: choose · Up: programme info · Back: close",
                style = MaterialTheme.typography.labelMedium,
                color = Color.White.copy(alpha = 0.60f),
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    }
}

@Composable
private fun TvPlayerActionButton(
    icon: ImageVector,
    label: String,
    detail: String?,
    focused: Boolean,
) {
    val circle = CircleShape
    Column(
        modifier = Modifier
            .width(176.dp)
            .padding(horizontal = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(62.dp)
                .clip(circle)
                .background(
                    if (focused) TvBlue else Color(0xFF171C22).copy(alpha = 0.84f),
                )
                .then(
                    if (focused) Modifier.border(2.dp, Color.White, circle)
                    else Modifier.border(1.dp, TvOutline.copy(alpha = 0.65f), circle),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(30.dp),
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 12.sp),
            fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal,
            color = if (focused) Color.White else Color.White.copy(alpha = 0.88f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        if (!detail.isNullOrBlank()) {
            Text(
                text = detail,
                style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.5.sp),
                color = Color.White.copy(alpha = 0.70f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun TvInfoBadge(text: String) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(Color(0xFF8C96A1).copy(alpha = 0.62f))
            .padding(horizontal = 7.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.sp),
            fontWeight = FontWeight.Bold,
            color = Color.White,
            maxLines = 1,
        )
    }
}

@Composable
private fun TvInfoProgress(progress: Float) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .height(10.dp),
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .fillMaxWidth()
                .height(3.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(Color.White.copy(alpha = 0.25f)),
        )
        Box(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .fillMaxWidth(progress.coerceIn(0f, 1f))
                .height(3.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(TvBlue),
        )
        Box(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .offset(x = (maxWidth * progress.coerceIn(0f, 1f)) - 4.dp)
                .size(8.dp)
                .clip(CircleShape)
                .background(TvBlue),
        )
    }
}

@Composable
private fun TvOverlayTile(
    label: String,
    focused: Boolean,
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(10.dp)
    Column(
        modifier = Modifier
            .width(152.dp)
            .height(100.dp)
            .clip(shape)
            .background(TvSurface.copy(alpha = if (focused) 0.96f else 0.78f))
            .then(
                if (focused) Modifier.border(2.dp, Color.White, shape)
                else Modifier.border(1.dp, TvOutline.copy(alpha = 0.65f), shape),
            )
            .padding(horizontal = 8.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier.height(44.dp),
            contentAlignment = Alignment.Center,
        ) { content() }
        Spacer(Modifier.height(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 11.5.sp),
            color = if (focused) Color.White else Color.White.copy(alpha = 0.86f),
            fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// ---------------------------------------------------------------------------------------------
// Stream options: video quality, audio track, subtitles (opened with Down from the info overlay)
// ---------------------------------------------------------------------------------------------

private sealed interface OptionLine {
    data class Header(val title: String) : OptionLine
    data class Choice(val index: Int, val choice: TvPlayerOptionChoice) : OptionLine
}

@Composable
internal fun TvPlayerOptionsOverlay(
    choices: List<TvPlayerOptionChoice>,
    focusIndex: Int,
    title: String = "Stream options",
    modifier: Modifier = Modifier,
) {
    val lines = remember(choices) {
        buildList {
            var lastSection: String? = null
            choices.forEachIndexed { index, choice ->
                if (choice.section != lastSection) {
                    add(OptionLine.Header(choice.section))
                    lastSection = choice.section
                }
                add(OptionLine.Choice(index, choice))
            }
        }
    }
    val listState = rememberLazyListState()
    val focusLine = lines.indexOfFirst { it is OptionLine.Choice && it.index == focusIndex }
    LaunchedEffect(focusLine) {
        if (focusLine >= 0) runCatching { listState.animateScrollToItem(focusLine) }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.38f)),
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(vertical = 20.dp)
                .width(540.dp)
                .heightIn(max = 480.dp)
                .clip(RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp))
                .background(TvSurface.copy(alpha = 0.96f))
                .border(1.dp, TvOutline.copy(alpha = 0.8f), RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp))
                .padding(horizontal = 18.dp, vertical = 16.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp),
                color = Color.White,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = "OK: choose · Left / Back: action icons",
                style = MaterialTheme.typography.labelMedium,
                color = TvOnSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            if (choices.isEmpty()) {
                Text(
                    text = "No alternate stream quality, audio track or subtitle tracks for this channel.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TvOnSurfaceVariant,
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    items(
                        lines,
                        key = { line ->
                            when (line) {
                                is OptionLine.Header -> "h:${line.title}"
                                is OptionLine.Choice -> "c:${line.choice.section}:${line.index}"
                            }
                        },
                    ) { line ->
                        when (line) {
                            is OptionLine.Header -> {
                                Text(
                                    text = line.title.uppercase(),
                                    style = MaterialTheme.typography.labelMedium.copy(fontSize = 11.sp),
                                    fontWeight = FontWeight.Bold,
                                    color = TvOnSurfaceVariant,
                                    modifier = Modifier.padding(start = 4.dp, top = 8.dp, bottom = 2.dp),
                                )
                            }

                            is OptionLine.Choice -> {
                                val choice = line.choice
                                val focused = line.index == focusIndex
                                val shape = RoundedCornerShape(8.dp)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(shape)
                                        .background(if (focused) TvBlue else Color.Transparent)
                                        .then(
                                            if (focused) Modifier.border(1.dp, Color.White.copy(alpha = 0.7f), shape)
                                            else Modifier,
                                        )
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            text = choice.label,
                                            style = MaterialTheme.typography.titleMedium.copy(fontSize = 15.sp),
                                            color = Color.White,
                                            fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        choice.detail?.takeIf { it.isNotBlank() }?.let { detail ->
                                            Text(
                                                text = detail,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = if (focused) Color.White.copy(alpha = 0.86f)
                                                else TvOnSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    if (choice.selected) {
                                        Icon(
                                            imageVector = Icons.Filled.Check,
                                            contentDescription = "Selected",
                                            tint = if (focused) Color.White else TvBlue,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Translucent TV guide drawn over the still-playing fullscreen stream
// ---------------------------------------------------------------------------------------------

private val OV_CHANNEL_COLUMN = 200.dp
private val OV_ROW_HEIGHT = 44.dp
private val OV_PX_PER_MINUTE = 5.dp
private const val OV_LIVE_INSET = 0.11f

@Composable
internal fun TvGuideOverlay(
    controller: TvGuideController,
    playback: TvPlaybackController,
    onSelectChannel: (String, Channel) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val focusRequester = remember { FocusRequester() }
    val leftHold = remember { TvGuideMath.LeftHoldTracker() }
    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }
    LaunchedEffect(playback.channel?.id, controller.loading, controller.playlistId) {
        if (!controller.loading && controller.playlistId == playback.playlistId &&
            controller.channels.isNotEmpty()
        ) {
            val index = controller.channels.indexOfFirst { it.id == playback.channel?.id }
            if (index >= 0) {
                controller.focusChannelAtLive(index)
            } else if (controller.focusTime <= 0L) {
                controller.focusChannelAtLive(0)
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.30f))
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                val repeat = event.nativeKeyEvent.repeatCount
                when (event.key) {
                    Key.DirectionUp -> {
                        controller.stepChannel(-1)
                        true
                    }

                    Key.DirectionDown -> {
                        controller.stepChannel(1)
                        true
                    }

                    Key.DirectionLeft -> {
                        if (repeat == 0) {
                            leftHold.begin(controller.isAtLivePosition())
                            controller.stepProgram(-1)
                            leftHold.recordStep(controller.isAtLivePosition())
                        } else if (leftHold.allowRepeat(controller.isAtLivePosition())) {
                            controller.stepProgram(-1)
                            leftHold.recordStep(controller.isAtLivePosition())
                        }
                        true
                    }

                    Key.DirectionRight -> {
                        controller.stepProgram(1)
                        true
                    }

                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter, Key.ButtonA -> {
                        if (repeat == 0) {
                            val channel = controller.currentChannel()
                            val pid = controller.playlistId
                            if (channel != null && pid != null) onSelectChannel(pid, channel)
                        }
                        true
                    }

                    Key.Back, Key.Escape -> {
                        onClose()
                        true
                    }

                    else -> false
                }
            },
    ) {
        if (controller.channels.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if (controller.loading) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.secondary)
                } else {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "No guide channels",
                            style = MaterialTheme.typography.titleLarge,
                            color = Color.White,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "Back returns to the player.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color.White.copy(alpha = 0.7f),
                        )
                    }
                }
            }
            return@Box
        }

        val hScroll = rememberScrollState()
        val listState = rememberLazyListState()
        val density = LocalDensity.current
        var viewportWidthPx by remember { mutableIntStateOf(0) }
        val totalMinutes = ((controller.timelineEnd - controller.timelineOrigin) / 60_000L)
            .coerceAtLeast(60L).toFloat()
        val gridWidth: Dp = OV_PX_PER_MINUTE * totalMinutes

        LaunchedEffect(controller.focusChannel, controller.channels) {
            if (controller.channels.isNotEmpty()) {
                runCatching {
                    listState.animateScrollToItem((controller.focusChannel - 1).coerceAtLeast(0))
                }
            }
        }

        LaunchedEffect(
            controller.focusTime,
            controller.atLive,
            controller.timelineOrigin,
            viewportWidthPx,
        ) {
            if (viewportWidthPx <= 0) return@LaunchedEffect
            val channel = controller.currentChannel() ?: return@LaunchedEffect
            val list = controller.programsFor(channel)
            val program = list.getOrNull(controller.focusProgram)
            val pxPerMinute = with(density) { OV_PX_PER_MINUTE.toPx() }
            val totalWidthPx = with(density) { gridWidth.toPx() }
            val maxScroll = (totalWidthPx - viewportWidthPx).coerceAtLeast(0f).toInt()
            fun xFor(time: Long): Int =
                ((time - controller.timelineOrigin) / 60_000.0 * pxPerMinute).toInt()
            val target: Int = if (controller.isAtLivePosition()) {
                val nowX = xFor(controller.now)
                (nowX - (viewportWidthPx * OV_LIVE_INSET).toInt()).coerceIn(0, maxScroll)
            } else {
                val focusX = xFor(controller.focusTime)
                (focusX - (viewportWidthPx * 28 / 100)).coerceIn(0, maxScroll)
            }
            val clamped = target.coerceIn(0, maxScroll)
            if (abs(clamped - hScroll.value) > viewportWidthPx * 2) {
                hScroll.scrollTo(clamped)
            } else {
                hScroll.animateScrollTo(clamped)
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp, vertical = 12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "TV guide",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = controller.playlistName,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White.copy(alpha = 0.68f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = formatRulerHeader(
                        TvGuideMath.rulerHeaderTime(
                            atLive = controller.atLive,
                            now = controller.now,
                            focusTime = controller.focusTime,
                        ),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White.copy(alpha = 0.9f),
                )
            }

            Row(Modifier.fillMaxWidth().height(26.dp)) {
                Box(Modifier.width(OV_CHANNEL_COLUMN).fillMaxHeight())
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .onSizeChanged { viewportWidthPx = it.width }
                        .horizontalScroll(hScroll),
                ) {
                    Box(Modifier.width(gridWidth).fillMaxHeight()) {
                        val total = ((controller.timelineEnd - controller.timelineOrigin) / 60_000L).toInt()
                        val tickStep = TvGuideMath.tickStepMinutes(total)
                        var minute = 0
                        while (minute <= total) {
                            Text(
                                text = com.letstv.app.ui.util.formatHourLabel(
                                    controller.timelineOrigin + minute * 60_000L,
                                ),
                                style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.5.sp),
                                color = Color.White.copy(alpha = 0.62f),
                                modifier = Modifier
                                    .offset(x = OV_PX_PER_MINUTE * minute.toFloat() + 6.dp)
                                    .padding(top = 2.dp),
                            )
                            minute += tickStep
                        }
                        OverlayNowMarker(
                            now = controller.now,
                            origin = controller.timelineOrigin,
                        )
                    }
                }
            }
            Spacer(Modifier.height(2.dp))

            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth().weight(1f),
            ) {
                itemsIndexed(controller.channels, key = { _, channel -> channel.id }) { index, channel ->
                    val programs = controller.programsFor(channel)
                    val isFocusedChannel = controller.focusChannel == index
                    Row(Modifier.fillMaxWidth().height(OV_ROW_HEIGHT)) {
                        Row(
                            modifier = Modifier
                                .width(OV_CHANNEL_COLUMN)
                                .fillMaxHeight()
                                .background(
                                    if (isFocusedChannel) TvBlue.copy(alpha = 0.86f)
                                    else Color(0xFF101419).copy(alpha = 0.72f),
                                )
                                .padding(horizontal = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = channel.channelNumber.toString(),
                                style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.5.sp),
                                color = Color.White.copy(alpha = 0.75f),
                                modifier = Modifier.width(22.dp),
                                maxLines = 1,
                            )
                            val logoUrls = controller.logoUrls(channel)
                            ChannelLogo(
                                url = logoUrls.getOrNull(0),
                                fallbackUrl = logoUrls.getOrNull(1),
                                label = channel.name,
                                size = 26.dp,
                                cacheOwner = controller.playlistId,
                                transparent = true,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = channel.name,
                                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 12.sp),
                                color = Color.White,
                                fontWeight = if (isFocusedChannel) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .horizontalScroll(hScroll),
                        ) {
                            Box(Modifier.width(gridWidth).fillMaxHeight()) {
                                if (programs.isEmpty()) {
                                    Box(
                                        modifier = Modifier
                                            .padding(start = 2.dp, top = 3.dp, bottom = 3.dp)
                                            .width(300.dp)
                                            .fillMaxHeight()
                                            .clip(RoundedCornerShape(4.dp))
                                            .background(
                                                if (isFocusedChannel && controller.focusProgram == -1) {
                                                    TvBlue.copy(alpha = 0.84f)
                                                } else {
                                                    TvSurface.copy(alpha = 0.52f)
                                                },
                                            )
                                            .padding(horizontal = 8.dp),
                                        contentAlignment = Alignment.CenterStart,
                                    ) {
                                        Text(
                                            text = "No guide data · press OK to watch",
                                            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 11.sp),
                                            color = Color.White.copy(alpha = 0.8f),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                programs.forEachIndexed { programIndex, program ->
                                    val span = TvGuideMath.clippedProgramMinutes(
                                        origin = controller.timelineOrigin,
                                        timelineEnd = controller.timelineEnd,
                                        programStart = program.start,
                                        programStop = program.stop,
                                    ) ?: return@forEachIndexed
                                    val startMinutes = span.first.toDouble()
                                    val endMinutes = span.second.toDouble()
                                    val left = OV_PX_PER_MINUTE * startMinutes.toFloat() + 2.dp
                                    val width = (OV_PX_PER_MINUTE * (endMinutes - startMinutes).toFloat() - 4.dp)
                                        .coerceAtLeast(22.dp)
                                    val live = program.isLiveAt(controller.now)
                                    val past = program.stop <= controller.now
                                    val focused = isFocusedChannel && controller.focusProgram == programIndex
                                    val background = when {
                                        focused && live -> TvBlue.copy(alpha = 0.90f)
                                        focused -> TvSurfaceHighest.copy(alpha = 0.90f)
                                        live -> TvSurfaceHigh.copy(alpha = 0.72f)
                                        past -> TvSurface.copy(alpha = 0.48f)
                                        else -> TvSurface.copy(alpha = 0.60f)
                                    }
                                    val pxPerMinute = with(density) { OV_PX_PER_MINUTE.toPx() }
                                    val blockLeftPx = startMinutes.toFloat() * pxPerMinute +
                                        with(density) { 2.dp.toPx() }
                                    val blockWidthPx = (endMinutes - startMinutes).toFloat() * pxPerMinute -
                                        with(density) { 4.dp.toPx() }
                                    val actualBlockWidthPx = blockWidthPx.coerceAtLeast(
                                        with(density) { 22.dp.toPx() },
                                    )
                                    val blockRightPx = blockLeftPx + actualBlockWidthPx
                                    val paddingPx = with(density) { 6.dp.toPx() }
                                    val visibleLeft = if (viewportWidthPx > 0) {
                                        hScroll.value.toFloat()
                                    } else {
                                        blockLeftPx
                                    }
                                    val visibleRight = if (viewportWidthPx > 0) {
                                        visibleLeft + viewportWidthPx
                                    } else {
                                        blockRightPx
                                    }
                                    val titleStartPx = maxOf(blockLeftPx + paddingPx, visibleLeft + paddingPx)
                                    val titleEndPx = minOf(blockRightPx - paddingPx, visibleRight - paddingPx)
                                    val titleWidthPx = (titleEndPx - titleStartPx).coerceAtLeast(0f)
                                    val showTitle = titleWidthPx > 1f &&
                                        blockRightPx > visibleLeft && blockLeftPx < visibleRight
                                    val titleOffset = with(density) {
                                        (titleStartPx - blockLeftPx).coerceAtLeast(0f).toDp()
                                    }
                                    val titleWidth = with(density) { titleWidthPx.toDp() }
                                    Box(
                                        modifier = Modifier
                                            .offset(x = left, y = 3.dp)
                                            .width(width)
                                            .height(OV_ROW_HEIGHT - 6.dp)
                                            .clip(RoundedCornerShape(4.dp))
                                            .background(background)
                                            .then(
                                                if (focused) {
                                                    Modifier.border(1.5.dp, Color.White, RoundedCornerShape(4.dp))
                                                } else {
                                                    Modifier
                                                },
                                            ),
                                    ) {
                                        if (showTitle) {
                                            Row(
                                                modifier = Modifier
                                                    .offset(x = titleOffset)
                                                    .width(titleWidth)
                                                    .fillMaxHeight(),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Text(
                                                    text = program.title,
                                                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 11.sp),
                                                    color = Color.White.copy(
                                                        alpha = if (past && !focused) 0.72f else 0.96f,
                                                    ),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                    }
                                }
                                OverlayNowMarker(
                                    now = controller.now,
                                    origin = controller.timelineOrigin,
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = "OK: watch channel · Up / Down: channels · Left / Right: time · Back: player",
                style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.5.sp),
                color = Color.White.copy(alpha = 0.62f),
            )
        }
    }
}

@Composable
private fun OverlayNowMarker(now: Long, origin: Long) {
    val minutes = (now - origin) / 60_000.0
    if (minutes < 0) return
    val x = OV_PX_PER_MINUTE * minutes.toFloat()
    Box(
        Modifier
            .offset(x = x - 3.dp, y = 6.dp)
            .size(6.dp)
            .clip(CircleShape)
            .background(Color(0xFF8FB8FF)),
    )
    Box(
        Modifier
            .offset(x = x)
            .width(1.5.dp)
            .fillMaxHeight()
            .background(Color(0xFF8FB8FF).copy(alpha = 0.8f)),
    )
}
