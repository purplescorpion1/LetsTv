package com.letstv.app.ui.tv

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.letstv.app.data.model.Playlist
import com.letstv.app.ui.components.ChannelLogo
import com.letstv.app.ui.theme.TvBlue
import com.letstv.app.ui.theme.TvOnSurfaceVariant
import com.letstv.app.ui.theme.TvOutline
import com.letstv.app.ui.util.formatRangeCompact
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Multiscreen host: renders every live stream cell at its layout rectangle, the OK menu next to
 * the highlighted screen, the transparent EPG guide and its playlist/group side panel. All remote
 * keys are handled on the single root focus target so cells never need Compose focus themselves.
 */
@Composable
internal fun TvMultiscreenHost(
    multi: TvMultiscreenController,
    onExitToGuide: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val rootFocus = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        runCatching { rootFocus.requestFocus() }
    }

    var centerDown by remember { mutableStateOf(false) }
    var centerLongFired by remember { mutableStateOf(false) }
    var centerHoldJob by remember { mutableStateOf<Job?>(null) }
    DisposableEffect(Unit) {
        onDispose { centerHoldJob?.cancel() }
    }

    // The locked-speaker badge appears for 5 seconds whenever the lock is set or focus moves
    // while the lock is active (soundIconTick is bumped by the controller on both events).
    var soundBadgeVisible by remember { mutableStateOf(false) }
    LaunchedEffect(multi.soundIconTick, multi.soundLockedId) {
        if (multi.soundLockedId >= 0) {
            soundBadgeVisible = true
            delay(5_000)
            soundBadgeVisible = false
        } else {
            soundBadgeVisible = false
        }
    }

    // Fresh guide controller per multiscreen guide session so switching playlists never shows the
    // previous guide's channels while the new playlist loads.
    val guideState = remember(multi.guideOpen) { TvGuideController() }

    LaunchedEffect(guideState.loadRequest) {
        val playlistId = guideState.requestedPlaylistId ?: return@LaunchedEffect
        guideState.load(
            playlistId = playlistId,
            groupKey = guideState.requestedGroupKey,
            keepFocus = guideState.requestedKeepFocus,
            focusChannelId = guideState.requestedFocusChannelId,
            reuseCache = guideState.requestedReuseCache,
        )
    }

    LaunchedEffect(multi.guideOpen) {
        if (!multi.guideOpen) return@LaunchedEffect
        guideState.panel = TvPanel.NONE
        val playlistId = multi.guidePlaylistId ?: return@LaunchedEffect
        guideState.requestLoad(
            playlistId = playlistId,
            groupKey = Playlist.GROUP_ALL,
            keepFocus = false,
            focusChannelId = multi.guideStartChannelId,
            reuseCache = false,
        )
    }

    LaunchedEffect(multi.guideOpen, guideState) {
        if (!multi.guideOpen) return@LaunchedEffect
        while (true) {
            delay(30_000)
            guideState.tickNow()
        }
    }

    fun activateMenuItem(item: MultiMenuItem) {
        when (item.id) {
            "add" -> multi.openGuide(MultiGuideMode.ADD)
            "change" -> multi.openGuide(MultiGuideMode.CHANGE)
            "pause" -> {
                multi.togglePauseFocused()
                multi.closeMenu()
            }

            "enlarge" -> {
                multi.toggleEnlargeFocused()
                multi.closeMenu()
            }

            "corner" -> {
                multi.toggleCorner()
                multi.closeMenu()
            }

            "sound" -> {
                multi.toggleSoundLockFocused()
                multi.closeMenu()
            }

            "restore" -> {
                if (!multi.restoreLastScreens()) {
                    Toast.makeText(
                        context,
                        "No previous screens to restore",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }

            "remove" -> {
                val target = multi.focusedStream() ?: return
                multi.closeMenu()
                multi.removeStream(target.id)
                if (!multi.active) onExitToGuide()
            }
        }
    }

    fun openGuideGroups() {
        multi.openGroupPanel()
        scope.launch {
            runCatching { guideState.loadPanelEntries(force = false) }
            val rows = guideState.groupRows()
            if (rows.isEmpty()) return@launch
            val playlistId = multi.guidePlaylistId ?: guideState.playlistId
            val groupKey = guideState.groupKey
            val current = rows.indexOfFirst { row ->
                row is TvGroupPanelRow.GroupRow &&
                    row.entry.playlist.id == playlistId &&
                    row.group.key == groupKey
            }
            val all = rows.indexOfFirst { row ->
                row is TvGroupPanelRow.GroupRow &&
                    row.entry.playlist.id == playlistId &&
                    row.group.key == Playlist.GROUP_ALL
            }
            val header = rows.indexOfFirst { row ->
                row is TvGroupPanelRow.PlaylistHeader && row.entry.playlist.id == playlistId
            }
            val target = listOf(current, all, header).firstOrNull { it >= 0 } ?: 0
            if (multi.guideGroupPanel) multi.guideGroupFocus = target
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(rootFocus)
            .focusable()
            .onPreviewKeyEvent { event ->
                val down = event.type == KeyEventType.KeyDown
                val up = event.type == KeyEventType.KeyUp
                val repeat = event.nativeKeyEvent.repeatCount
                val center = event.key == Key.DirectionCenter ||
                    event.key == Key.Enter ||
                    event.key == Key.NumPadEnter ||
                    event.key == Key.ButtonA

                // ------------------------------------------------------- stream menu
                if (multi.menuOpen) {
                    val items = multi.menuItems()
                    val maxIndex = (items.size - 1).coerceAtLeast(0)
                    if (down && event.key == Key.DirectionUp) {
                        multi.menuFocus = (multi.menuFocus - 1).coerceIn(0, maxIndex)
                        return@onPreviewKeyEvent true
                    }
                    if (down && event.key == Key.DirectionDown) {
                        multi.menuFocus = (multi.menuFocus + 1).coerceIn(0, maxIndex)
                        return@onPreviewKeyEvent true
                    }
                    if (center && down) {
                        if (repeat == 0) {
                            items.getOrNull(multi.menuFocus.coerceIn(0, maxIndex))
                                ?.let(::activateMenuItem)
                        }
                        return@onPreviewKeyEvent true
                    }
                    if (center && up) return@onPreviewKeyEvent true
                    if (down && (event.key == Key.DirectionLeft || event.key == Key.Escape)) {
                        multi.closeMenu()
                        return@onPreviewKeyEvent true
                    }
                    if (down && event.key == Key.DirectionRight) return@onPreviewKeyEvent true
                    return@onPreviewKeyEvent false
                }

                // ------------------------------------------------ guide + group picker
                if (multi.guideOpen) {
                    if (multi.guideGroupPanel) {
                        val rows = guideState.groupRows()
                        val maxIndex = (rows.size - 1).coerceAtLeast(0)
                        val focus = multi.guideGroupFocus.coerceIn(0, maxIndex)
                        if (down && event.key == Key.DirectionUp) {
                            multi.guideGroupFocus = if (rows.isEmpty()) {
                                0
                            } else {
                                ((focus - 1) % rows.size + rows.size) % rows.size
                            }
                            return@onPreviewKeyEvent true
                        }
                        if (down && event.key == Key.DirectionDown) {
                            multi.guideGroupFocus = if (rows.isEmpty()) 0 else (focus + 1) % rows.size
                            return@onPreviewKeyEvent true
                        }
                        if (down && event.key == Key.DirectionLeft) return@onPreviewKeyEvent true
                        if (down && (event.key == Key.DirectionRight || event.key == Key.Escape)) {
                            multi.closeGroupPanel()
                            return@onPreviewKeyEvent true
                        }
                        if (center && down) {
                            if (repeat == 0) {
                                when (val row = rows.getOrNull(focus)) {
                                    is TvGroupPanelRow.PlaylistHeader -> {
                                        guideState.togglePlaylistExpanded(row.entry.playlist.id)
                                        multi.guideGroupFocus = focus.coerceIn(
                                            0,
                                            (guideState.groupRows().size - 1).coerceAtLeast(0),
                                        )
                                    }

                                    is TvGroupPanelRow.GroupRow -> {
                                        val playlistId = row.entry.playlist.id
                                        guideState.requestLoad(
                                            playlistId = playlistId,
                                            groupKey = row.group.key,
                                            keepFocus = false,
                                            reuseCache = true,
                                        )
                                        multi.noteGuideGroupSelected(playlistId)
                                    }

                                    null -> Unit
                                }
                            }
                            return@onPreviewKeyEvent true
                        }
                        if (center && up) return@onPreviewKeyEvent true
                        return@onPreviewKeyEvent false
                    }

                    val channels = guideState.channels
                    val maxIndex = (channels.size - 1).coerceAtLeast(0)
                    if (down && event.key == Key.DirectionUp) {
                        guideState.stepChannel(-1)
                        multi.guideChannelFocus = guideState.focusChannel
                        return@onPreviewKeyEvent true
                    }
                    if (down && event.key == Key.DirectionDown) {
                        guideState.stepChannel(1)
                        multi.guideChannelFocus = guideState.focusChannel
                        return@onPreviewKeyEvent true
                    }
                    if (down && event.key == Key.DirectionLeft) {
                        openGuideGroups()
                        return@onPreviewKeyEvent true
                    }
                    if (down && (event.key == Key.DirectionRight || event.key == Key.Escape)) {
                        multi.closeGuide()
                        return@onPreviewKeyEvent true
                    }
                    if (center && down) {
                        if (repeat == 0) {
                            val channel = channels.getOrNull(
                                guideState.focusChannel.coerceIn(0, maxIndex),
                            )
                            val playlistId = guideState.playlistId ?: multi.guidePlaylistId
                            if (channel != null && playlistId != null) {
                                multi.selectGuideChannel(playlistId, channel)
                            }
                        }
                        return@onPreviewKeyEvent true
                    }
                    if (center && up) return@onPreviewKeyEvent true
                    return@onPreviewKeyEvent false
                }

                // ------------------------------------------------------- multigrid
                if (center && down) {
                    if (repeat == 0) {
                        centerDown = true
                        centerLongFired = false
                        centerHoldJob?.cancel()
                        centerHoldJob = scope.launch {
                            delay(550)
                            if (centerDown && !centerLongFired) {
                                centerLongFired = true
                                multi.toggleEnlargeFocused()
                            }
                        }
                    } else if (centerDown && !centerLongFired) {
                        centerHoldJob?.cancel()
                        centerLongFired = true
                        multi.toggleEnlargeFocused()
                    }
                    return@onPreviewKeyEvent true
                }
                if (center && up) {
                    centerHoldJob?.cancel()
                    if (centerDown && !centerLongFired) multi.openMenu()
                    centerDown = false
                    centerLongFired = false
                    return@onPreviewKeyEvent true
                }
                if (down) {
                    when (event.key) {
                        Key.DirectionLeft -> {
                            multi.moveFocus(MultiDirection.LEFT)
                            return@onPreviewKeyEvent true
                        }

                        Key.DirectionRight -> {
                            multi.moveFocus(MultiDirection.RIGHT)
                            return@onPreviewKeyEvent true
                        }

                        Key.DirectionUp -> {
                            multi.moveFocus(MultiDirection.UP)
                            return@onPreviewKeyEvent true
                        }

                        Key.DirectionDown -> {
                            multi.moveFocus(MultiDirection.DOWN)
                            return@onPreviewKeyEvent true
                        }

                        Key.Escape -> return@onPreviewKeyEvent true
                    }
                }
                false
            },
    ) {
        val cellList = multi.cells()
        val streamsById = multi.streams.associateBy { it.id }
        val focusedId = multi.focusedStream()?.id ?: -1

        // Maximised stream draws first in corner layout; later cells (the floating corner screen)
        // draw on top of it. key(stream.id) keeps each AndroidView PlayerView stable across moves.
        cellList.forEach { cell ->
            val stream = streamsById[cell.id] ?: return@forEach
            key(stream.id) {
                MultiStreamCell(
                    stream = stream,
                    focused = stream.id == focusedId,
                    soundLocked = multi.soundLockedId == stream.id,
                    showSoundBadge = soundBadgeVisible,
                    modifier = Modifier
                        .offset(x = maxWidth * cell.x, y = maxHeight * cell.y)
                        .width(maxWidth * cell.w)
                        .height(maxHeight * cell.h),
                )
            }
        }

        if (multi.streams.size == 1 && !multi.guideOpen && !multi.menuOpen) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .offset(y = maxHeight * 0.76f)
                    .padding(horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = "Press OK to show menu",
                    style = MaterialTheme.typography.titleLarge.copy(fontSize = 22.sp),
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Your provider may limit the number of concurrent connections",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White.copy(alpha = 0.72f),
                )
            }
        }

        if (multi.menuOpen) {
            val items = multi.menuItems()
            val focusedCell = cellList.firstOrNull { it.id == focusedId }
            if (focusedCell != null && items.isNotEmpty()) {
                val menuWidth = 300.dp
                val menuHeight = 44.dp * items.size.toFloat() + 16.dp
                val cellLeft = maxWidth * focusedCell.x
                val cellRight = maxWidth * (focusedCell.x + focusedCell.w)
                val cellTop = maxHeight * focusedCell.y
                val menuX = if (cellRight + 14.dp + menuWidth <= maxWidth - 8.dp) {
                    cellRight + 14.dp
                } else {
                    (cellLeft - 14.dp - menuWidth).coerceAtLeast(8.dp)
                }
                val maxY = (maxHeight - menuHeight - 8.dp).coerceAtLeast(8.dp)
                val menuY = cellTop.coerceIn(8.dp, maxY)
                MultiStreamMenu(
                    items = items,
                    focusIndex = multi.menuFocus.coerceIn(0, items.lastIndex),
                    modifier = Modifier
                        .offset(x = menuX, y = menuY)
                        .width(menuWidth),
                )
            }
        }

        if (multi.guideOpen) {
            val guideWidth = (maxWidth * 0.58f).coerceIn(520.dp, 820.dp)
            MultiGuidePanel(
                guide = guideState,
                mode = multi.guideMode,
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .width(guideWidth),
            )
            if (multi.guideGroupPanel) {
                val panelWidth = (maxWidth * 0.36f).coerceIn(320.dp, 430.dp)
                MultiGroupPanel(
                    guide = guideState,
                    focusIndex = multi.guideGroupFocus,
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .width(panelWidth),
                )
            }
        }
    }
}

@Composable
private fun MultiStreamCell(
    stream: TvMultiStream,
    focused: Boolean,
    soundLocked: Boolean,
    showSoundBadge: Boolean,
    modifier: Modifier = Modifier,
) {
    val session = stream.session
    val shape = RoundedCornerShape(3.dp)
    Box(
        modifier = modifier
            .background(Color.Black)
            .then(
                if (focused) Modifier.border(3.dp, Color.White, shape)
                else Modifier.border(1.dp, Color.Black, shape),
            ),
    ) {
        if (session != null) {
            TvPlayerSurface(player = session.player, modifier = Modifier.fillMaxSize())
        }
        if (stream.error == null && (session == null || stream.buffering)) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(
                    modifier = Modifier.size(34.dp),
                    strokeWidth = 3.dp,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }
        }
        if (stream.paused && stream.error == null) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(54.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.66f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.Pause,
                    contentDescription = "Paused",
                    tint = Color.White,
                    modifier = Modifier.size(30.dp),
                )
            }
        }
        val error = stream.error
        if (error != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.78f))
                    .padding(10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "Playback error",
                        style = MaterialTheme.typography.labelLarge,
                        color = Color.White,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = error,
                        style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.sp),
                        color = Color.White.copy(alpha = 0.82f),
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Black.copy(alpha = 0.62f), Color.Transparent),
                    ),
                )
                .padding(horizontal = 8.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = buildString {
                    if (stream.channel.channelNumber > 0) append("${stream.channel.channelNumber} ")
                    append(stream.channel.name)
                },
                style = MaterialTheme.typography.labelMedium.copy(fontSize = 11.5.sp),
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (stream.paused) {
                Text(
                    text = "Paused",
                    style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.5.sp),
                    color = Color.White.copy(alpha = 0.9f),
                )
            }
        }
        if (soundLocked && showSoundBadge) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp)
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.74f))
                    .border(1.dp, Color.White.copy(alpha = 0.6f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.VolumeUp,
                    contentDescription = "Sound locked on this screen",
                    tint = Color.White,
                    modifier = Modifier.size(17.dp),
                )
            }
        }
    }
}

@Composable
private fun MultiStreamMenu(
    items: List<MultiMenuItem>,
    focusIndex: Int,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(10.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(Color(0xFF141A21).copy(alpha = 0.97f))
            .border(1.dp, TvOutline, shape)
            .padding(vertical = 8.dp),
    ) {
        items.forEachIndexed { index, item ->
            val focused = index == focusIndex
            val rowShape = RoundedCornerShape(6.dp)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .padding(horizontal = 8.dp, vertical = 2.dp)
                    .clip(rowShape)
                    .background(if (focused) TvBlue else Color.Transparent)
                    .then(
                        if (focused) {
                            Modifier.border(1.dp, Color.White.copy(alpha = 0.65f), rowShape)
                        } else {
                            Modifier
                        },
                    )
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = item.label,
                    style = MaterialTheme.typography.titleMedium.copy(fontSize = 15.sp),
                    fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun MultiGuidePanel(
    guide: TvGuideController,
    mode: MultiGuideMode,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(guide.focusChannel, guide.channels) {
        if (guide.channels.isNotEmpty()) {
            runCatching {
                listState.animateScrollToItem(
                    guide.focusChannel.coerceIn(0, guide.channels.lastIndex),
                )
            }
        }
    }
    Column(
        modifier = modifier
            .fillMaxHeight()
            .background(Color(0xFF0C1014).copy(alpha = 0.84f))
            .border(1.dp, TvOutline.copy(alpha = 0.6f))
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = if (mode == MultiGuideMode.ADD) "Add screen" else "Change channel",
                style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp),
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
            )
            Spacer(Modifier.width(12.dp))
            val groupLabel = when (guide.groupKey) {
                Playlist.GROUP_ALL -> "All channels"
                Playlist.GROUP_FAVORITES -> Playlist.FAVORITES_LABEL
                else -> guide.groupKey
            }
            Text(
                text = buildString {
                    guide.playlistName.takeIf { it.isNotBlank() }?.let { append(it) }
                    if (groupLabel.isNotBlank()) {
                        if (isNotEmpty()) append(" · ")
                        append(groupLabel)
                    }
                },
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White.copy(alpha = 0.7f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(8.dp))
        if (guide.channels.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                if (guide.loading) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.secondary)
                } else {
                    Text(
                        text = "No channels in this playlist",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White.copy(alpha = 0.75f),
                    )
                }
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth().weight(1f),
            ) {
                itemsIndexed(guide.channels, key = { _, channel -> channel.id }) { index, channel ->
                    val focused = guide.focusChannel == index
                    val programs = guide.programsFor(channel)
                    val programIndex = if (programs.isEmpty()) {
                        -1
                    } else {
                        TvGuideMath.nearestProgramIndex(programs, guide.now)
                    }
                    val program = programs.getOrNull(programIndex)
                    val shape = RoundedCornerShape(6.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp)
                            .clip(shape)
                            .background(
                                if (focused) {
                                    TvBlue.copy(alpha = 0.92f)
                                } else {
                                    Color(0xFF12171D).copy(alpha = 0.62f)
                                },
                            )
                            .border(
                                width = 1.dp,
                                color = if (focused) {
                                    Color.White.copy(alpha = 0.8f)
                                } else {
                                    TvOutline.copy(alpha = 0.35f)
                                },
                                shape = shape,
                            )
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (channel.channelNumber > 0) channel.channelNumber.toString() else "",
                            style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.5.sp),
                            color = Color.White.copy(alpha = 0.72f),
                            modifier = Modifier.width(30.dp),
                            maxLines = 1,
                        )
                        val logoUrls = guide.logoUrls(channel)
                        ChannelLogo(
                            url = logoUrls.getOrNull(0),
                            fallbackUrl = logoUrls.getOrNull(1),
                            label = channel.name,
                            size = 28.dp,
                            cacheOwner = guide.playlistId,
                            transparent = true,
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = channel.name,
                                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp),
                                fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (program != null) {
                                Text(
                                    text = "${formatRangeCompact(program.start, program.stop)}  ${program.title}",
                                    style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.5.sp),
                                    color = if (focused) {
                                        Color.White.copy(alpha = 0.88f)
                                    } else {
                                        TvOnSurfaceVariant
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = if (mode == MultiGuideMode.ADD) {
                    "OK: add this channel · Up / Down: channels · Left: groups · Back: close"
                } else {
                    "OK: change this screen · Up / Down: channels · Left: groups · Back: close"
                },
                style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.5.sp),
                color = Color.White.copy(alpha = 0.62f),
            )
        }
    }
}

@Composable
private fun MultiGroupPanel(
    guide: TvGuideController,
    focusIndex: Int,
    modifier: Modifier = Modifier,
) {
    val rows = guide.groupRows()
    val listState = rememberLazyListState()
    LaunchedEffect(guide.panelRevision, focusIndex, rows.size) {
        if (rows.isNotEmpty()) {
            runCatching {
                listState.animateScrollToItem(focusIndex.coerceIn(0, rows.lastIndex))
            }
        }
    }
    Column(
        modifier = modifier
            .fillMaxHeight()
            .background(Color(0xFF11151A).copy(alpha = 0.98f))
            .border(1.dp, TvOutline.copy(alpha = 0.6f))
            .padding(horizontal = 10.dp, vertical = 12.dp),
    ) {
        Text(
            text = "Groups & playlists",
            style = MaterialTheme.typography.titleLarge.copy(fontSize = 18.sp),
            color = Color.White,
            modifier = Modifier.padding(start = 8.dp, bottom = 6.dp),
        )
        if (rows.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.secondary)
            }
        } else {
            LazyColumn(state = listState, modifier = Modifier.weight(1f)) {
                itemsIndexed(rows, key = { _, row -> row.key }) { index, row ->
                    val focused = focusIndex.coerceIn(0, rows.lastIndex) == index
                    when (row) {
                        is TvGroupPanelRow.PlaylistHeader -> {
                            MultiPanelRow(
                                focused = focused,
                                height = 42.dp,
                                background = if (focused) TvBlue else Color.Transparent,
                            ) {
                                Icon(
                                    imageVector = if (row.expanded) {
                                        Icons.Filled.KeyboardArrowDown
                                    } else {
                                        Icons.Filled.KeyboardArrowRight
                                    },
                                    contentDescription = null,
                                    tint = if (focused) Color.White else TvOnSurfaceVariant,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = row.entry.playlist.name,
                                    style = MaterialTheme.typography.titleMedium.copy(fontSize = 15.sp),
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = row.entry.channelCount.toString(),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (focused) Color.White else TvOnSurfaceVariant,
                                )
                            }
                        }

                        is TvGroupPanelRow.GroupRow -> {
                            MultiPanelRow(
                                focused = focused,
                                height = 36.dp,
                                background = when {
                                    focused -> TvBlue
                                    row.isCurrent -> Color(0xFF1A2129)
                                    else -> Color.Transparent
                                },
                                startPadding = 26.dp,
                            ) {
                                if (row.isCurrent) {
                                    Box(
                                        Modifier
                                            .size(6.dp)
                                            .clip(CircleShape)
                                            .background(if (focused) Color.White else TvBlue),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                }
                                Text(
                                    text = row.group.label,
                                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.5.sp),
                                    color = if (focused || row.isCurrent) {
                                        Color.White
                                    } else {
                                        TvOnSurfaceVariant
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = row.group.count.toString(),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (focused || row.isCurrent) {
                                        Color.White.copy(alpha = 0.85f)
                                    } else {
                                        TvOnSurfaceVariant.copy(alpha = 0.8f)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = "OK: choose · Up / Down: move · Right / Back: guide",
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.5.sp),
            color = Color.White.copy(alpha = 0.62f),
            modifier = Modifier.padding(start = 6.dp),
        )
    }
}

@Composable
private fun MultiPanelRow(
    focused: Boolean,
    height: Dp,
    background: Color,
    startPadding: Dp = 8.dp,
    content: @Composable RowScope.() -> Unit,
) {
    val shape = RoundedCornerShape(7.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(height)
            .padding(vertical = 1.dp)
            .clip(shape)
            .background(background)
            .then(
                if (focused) {
                    Modifier.border(1.dp, Color.White.copy(alpha = 0.65f), shape)
                } else {
                    Modifier
                },
            )
            .padding(start = startPadding, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}
