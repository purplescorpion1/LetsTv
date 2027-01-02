package com.letstv.app.ui.tv

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.focusable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.Playlist
import com.letstv.app.data.model.PlaylistLibraryOrder
import com.letstv.app.data.model.PlaylistOrder
import com.letstv.app.data.model.Program
import com.letstv.app.data.model.RecordingStatus
import com.letstv.app.data.model.RecordingTask
import com.letstv.app.di.AppModule
import com.letstv.app.ui.components.ChannelLogo
import com.letstv.app.ui.components.ManualRecordDialog
import com.letstv.app.ui.components.RecordProgramDialog
import com.letstv.app.ui.components.RecordingStatusBadge
import com.letstv.app.ui.components.findActiveManualTask
import com.letstv.app.ui.components.findActiveProgramTask
import com.letstv.app.ui.components.rememberNotificationPermissionRequest
import com.letstv.app.ui.components.showRecordingOutcome
import com.letstv.app.ui.theme.TvBackground
import com.letstv.app.ui.theme.TvBlue
import com.letstv.app.ui.theme.TvBlueDim
import com.letstv.app.ui.theme.TvOnSurface
import com.letstv.app.ui.theme.TvOnSurfaceVariant
import com.letstv.app.ui.theme.TvOutline
import com.letstv.app.ui.theme.TvSurface
import com.letstv.app.ui.theme.TvSurfaceHigh
import com.letstv.app.ui.theme.TvSurfaceHighest
import com.letstv.app.ui.util.formatClock
import com.letstv.app.ui.util.formatDuration
import com.letstv.app.ui.util.formatHourLabel
import com.letstv.app.ui.util.formatRulerHeader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val CHANNEL_COLUMN = 220.dp
private val ROW_HEIGHT = 52.dp
private val PX_PER_MINUTE = 5.dp
private val RULER_HEIGHT = 32.dp
private val HERO_HEIGHT = 148.dp
private val MINI_WIDTH = 262.dp
private val PANEL_WIDTH = 312.dp
private val NOW_LINE = Color(0xFF8FB8FF)
private const val LIVE_VIEWPORT_INSET = 0.11f

private val MENU_ENTRIES = listOf(
    Triple("playlists", "Playlist settings", "Add or modify playlists"),
    Triple("epg", "EPG settings", "Add, edit, link or refresh EPG sources"),
    Triple("vod", "VOD", "Movies and on-demand streams"),
    Triple("recordings", "Recordings", "Scheduled and past recordings"),
    Triple("settings", "Settings", "App, recording and backup settings"),
)

private data class EpgChoice(
    val id: String,
    val sampleTitle: String?,
    val sampleRange: String?,
)

private enum class TvSortAction {
    REFRESH,
    BY_NAME,
    AS_PLAYLIST,
    HIDE_GROUP,
    HIDE_UNHIDE_GROUPS,
}

private data class TvSortMenuItem(
    val label: String,
    val detail: String,
    val action: TvSortAction,
)

/** Rows of the long-press menu: playlist header menu or group menu, in display order. */
private fun sortMenuItems(target: TvSortTarget): List<TvSortMenuItem> = buildList {
    if (target.groupKey == null) {
        add(TvSortMenuItem("Refresh playlist", "Reload channels from the playlist source", TvSortAction.REFRESH))
        add(TvSortMenuItem("By name", "Alphabetical channel order", TvSortAction.BY_NAME))
        add(TvSortMenuItem("As playlist", "Order the playlist lists them in", TvSortAction.AS_PLAYLIST))
        add(
            TvSortMenuItem(
                label = "Hide/Unhide groups",
                detail = "Tick the groups to keep visible for this playlist",
                action = TvSortAction.HIDE_UNHIDE_GROUPS,
            ),
        )
    } else {
        add(TvSortMenuItem("By name", "Alphabetical channel order", TvSortAction.BY_NAME))
        add(TvSortMenuItem("As playlist", "Order the playlist lists them in", TvSortAction.AS_PLAYLIST))
        if (target.groupKey != Playlist.GROUP_ALL && target.groupKey != Playlist.GROUP_FAVORITES) {
            add(TvSortMenuItem("Hide group", "Remove this group from the list", TvSortAction.HIDE_GROUP))
        }
    }
}

@Composable
fun TvGuideScreen(
    controller: TvGuideController,
    playback: TvPlaybackController,
    guideFocus: FocusRequester,
    onPlayChannel: (String, Channel) -> Unit,
    onOpenScreen: (TvScreen) -> Unit,
    onEditPlaylist: (String?) -> Unit,
    onSelectGroup: (playlistId: String, groupKey: String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val epgRevision by AppModule.epg.guideRevision.collectAsState()
    val recordings by AppModule.recordings.recordings.collectAsState()
    val requestNotifications = rememberNotificationPermissionRequest()

    // Load requests from the controller: side panel actions, EPG/favourite edits and the 30 s
    // EPG revision broadcast all funnel through this single loader.
    var lastHandledLoadRequest by remember { mutableStateOf(-1) }
    LaunchedEffect(controller.loadRequest, epgRevision) {
        val playlistId = controller.requestedPlaylistId ?: return@LaunchedEffect
        val isNewLoadRequest = controller.loadRequest != lastHandledLoadRequest
        lastHandledLoadRequest = controller.loadRequest
        controller.load(
            playlistId = playlistId,
            groupKey = controller.requestedGroupKey,
            keepFocus = if (isNewLoadRequest) controller.requestedKeepFocus else true,
            focusChannelId = if (isNewLoadRequest) controller.requestedFocusChannelId else null,
            reuseCache = if (isNewLoadRequest) controller.requestedReuseCache else false,
        )
    }

    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000)
            controller.tickNow()
        }
    }

    LaunchedEffect(Unit) {
        runCatching { guideFocus.requestFocus() }
    }

    // Warm the side-panel rows in the background after the initial guide has rendered so panel
    // disk reads never contend with cold-start guide loading.
    LaunchedEffect(controller.loading) {
        if (!controller.loading) {
            delay(800)
            runCatching { controller.warmPanelEntries() }
        }
    }

    LaunchedEffect(controller.panel) {
        val panel = controller.panel
        if (panel == TvPanel.GROUPS || panel == TvPanel.PLAYLIST_SETTINGS) {
            controller.loadPanelEntries(force = false)
            if (panel == TvPanel.GROUPS) controller.applyPendingGroupFocus() else controller.panelFocus = 0
        }
        if (panel != TvPanel.NONE) runCatching { guideFocus.requestFocus() }
    }

    LaunchedEffect(
        controller.assignEpgChannel,
        controller.actionTarget,
        controller.sortTarget,
        controller.hideGroupsTarget,
        controller.panel,
        controller.recordProgram,
        controller.manualRecordChannel,
    ) {
        if (controller.assignEpgChannel == null &&
            controller.recordProgram == null &&
            controller.manualRecordChannel == null &&
            controller.actionTarget == null &&
            controller.sortTarget == null &&
            controller.hideGroupsTarget == null
        ) {
            runCatching { guideFocus.requestFocus() }
        }
    }

    fun activeTaskFor(target: TvActionTarget): RecordingTask? {
        val pid = controller.playlistId.orEmpty()
        val program = target.program
        return if (program != null) {
            findActiveProgramTask(recordings, pid, target.channel, program)
        } else {
            findActiveManualTask(recordings, pid, target.channel)
        }
    }

    fun actionItems(target: TvActionTarget): List<String> {
        val active = activeTaskFor(target)
        val recordLabel = when (active?.status) {
            RecordingStatus.RECORDING -> "Stop recording"
            RecordingStatus.SCHEDULED -> "Cancel recording"
            else -> "Record"
        }
        val favoriteLabel = if (target.channel.favorite) "Unfavorite channel" else "Favorite channel"
        return listOf(recordLabel, favoriteLabel, "Assign EPG")
    }

    fun invokeAction(target: TvActionTarget, index: Int) {
        val pid = controller.playlistId ?: return
        val channel = target.channel
        val program = target.program
        when (index) {
            0 -> {
                val active = activeTaskFor(target)
                if (active != null) {
                    AppModule.recordings.stop(active.id)
                    Toast.makeText(
                        context,
                        if (active.status == RecordingStatus.RECORDING) {
                            "Recording stopped — the file is kept."
                        } else {
                            "Scheduled recording cancelled."
                        },
                        Toast.LENGTH_SHORT,
                    ).show()
                    controller.actionTarget = null
                } else if (program != null) {
                    requestNotifications()
                    showRecordingOutcome(
                        context,
                        AppModule.recordings.scheduleProgram(pid, channel, program),
                    )
                    controller.actionTarget = null
                } else {
                    controller.actionTarget = null
                    controller.manualRecordChannel = channel
                }
            }

            1 -> {
                val next = !channel.favorite
                controller.actionTarget = null
                Toast.makeText(
                    context,
                    if (next) "${channel.name} added to Favorites" else "${channel.name} removed from Favorites",
                    Toast.LENGTH_SHORT,
                ).show()
                scope.launch { controller.setFavorite(channel.id, next) }
            }

            2 -> {
                controller.actionTarget = null
                controller.assignEpgChannel = channel
            }
        }
    }

    var actionCenterDown by remember { mutableStateOf(false) }
    var sortCenterDown by remember { mutableStateOf(false) }
    var hideGroupsCenterDown by remember { mutableStateOf(false) }
    var orderDialogCenterDown by remember { mutableStateOf(false) }

    fun openActionMenu() {
        val channel = controller.currentChannel() ?: return
        val program = controller.focusedProgram()
        controller.actionFocus = 0
        actionCenterDown = false
        controller.actionTarget = TvActionTarget(channel, program)
    }

    fun openSortForRow(row: TvGroupPanelRow) {
        sortCenterDown = false
        when (row) {
            is TvGroupPanelRow.PlaylistHeader -> {
                val playlist = row.entry.playlist
                controller.sortTarget = TvSortTarget(
                    playlistId = playlist.id,
                    playlistName = playlist.name,
                    groupKey = null,
                    label = playlist.name,
                )
                // Row 0 is Refresh playlist; sort rows follow it for playlist headers.
                controller.sortFocus = if (playlist.channelOrder == PlaylistOrder.ALPHABETICAL) 1 else 2
            }

            is TvGroupPanelRow.GroupRow -> {
                val playlist = row.entry.playlist
                val override = AppModule.playlists.groupOrderOverride(playlist.id, row.group.key)
                val effective = override ?: playlist.channelOrder
                controller.sortTarget = TvSortTarget(
                    playlistId = playlist.id,
                    playlistName = playlist.name,
                    groupKey = row.group.key,
                    label = row.group.label,
                )
                controller.sortFocus = if (effective == PlaylistOrder.ALPHABETICAL) 0 else 1
            }
        }
    }

    // Long-press state for the root focus target. D-pad repeats carry the hold; the short Left on
    // the live block is deferred to key-up so a hold can become "past browsing" instead.
    var leftDown by remember { mutableStateOf(false) }
    var leftLongFired by remember { mutableStateOf(false) }
    var centerDown by remember { mutableStateOf(false) }
    var centerLongFired by remember { mutableStateOf(false) }
    var panelCenterDown by remember { mutableStateOf(false) }
    var panelCenterLongFired by remember { mutableStateOf(false) }
    var leftHoldJob by remember { mutableStateOf<Job?>(null) }
    var centerHoldJob by remember { mutableStateOf<Job?>(null) }
    var panelHoldJob by remember { mutableStateOf<Job?>(null) }
    val leftHold = remember { TvGuideMath.LeftHoldTracker() }

    fun startPlaylistReorderFromFocus() {
        val entryIndex = controller.panelFocus - PLAYLIST_SETTINGS_FIXED_ROWS
        if (controller.panelEntries.getOrNull(entryIndex) == null) return
        if (controller.playlistOrderMode == PlaylistLibraryOrder.MANUAL) {
            // The press that started the long-press must not commit on its key-up.
            panelCenterDown = false
            controller.beginPlaylistReorder(entryIndex)
        } else {
            Toast.makeText(
                context,
                "Switch Playlist Order to Manual order to move playlists",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(TvBackground)
            .focusRequester(guideFocus)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (controller.assignEpgChannel != null ||
                    controller.recordProgram != null ||
                    controller.manualRecordChannel != null
                ) {
                    return@onPreviewKeyEvent false
                }
                val down = event.type == KeyEventType.KeyDown
                val up = event.type == KeyEventType.KeyUp
                val repeat = event.nativeKeyEvent.repeatCount

                // ------------------------------------------ hide/unhide groups side window
                val hideGroupsTarget = controller.hideGroupsTarget
                if (hideGroupsTarget != null) {
                    val count = hideGroupsTarget.groups.size
                    val maxIndex = (count - 1).coerceAtLeast(0)
                    val isCenter = event.key == Key.DirectionCenter || event.key == Key.Enter ||
                        event.key == Key.NumPadEnter || event.key == Key.ButtonA
                    if (isCenter) {
                        if (down && repeat == 0) {
                            hideGroupsCenterDown = true
                            return@onPreviewKeyEvent true
                        }
                        if (up) {
                            if (hideGroupsCenterDown && count > 0) {
                                val focus = controller.hideGroupsFocus.coerceIn(0, maxIndex)
                                val group = hideGroupsTarget.groups[focus]
                                val currentlyHidden = group in controller.hideGroupsHidden
                                scope.launch {
                                    controller.setGroupVisible(
                                        hideGroupsTarget.playlistId,
                                        group,
                                        visible = currentlyHidden,
                                    )
                                }
                            }
                            hideGroupsCenterDown = false
                            return@onPreviewKeyEvent true
                        }
                        return@onPreviewKeyEvent true
                    }
                    when {
                        down && event.key == Key.DirectionUp -> {
                            if (count > 0) {
                                controller.hideGroupsFocus =
                                    (controller.hideGroupsFocus - 1).coerceAtLeast(0)
                            }
                            return@onPreviewKeyEvent true
                        }
                        down && event.key == Key.DirectionDown -> {
                            if (count > 0) {
                                controller.hideGroupsFocus =
                                    (controller.hideGroupsFocus + 1).coerceAtMost(maxIndex)
                            }
                            return@onPreviewKeyEvent true
                        }
                        down && event.key == Key.DirectionLeft -> {
                            controller.hideGroupsTarget = null
                            return@onPreviewKeyEvent true
                        }
                    }
                    return@onPreviewKeyEvent false
                }

                // ------------------------------------------------ long-press overlays
                val actionTarget = controller.actionTarget
                if (actionTarget != null) {
                    val count = actionItems(actionTarget).size
                    val isCenter = event.key == Key.DirectionCenter || event.key == Key.Enter ||
                        event.key == Key.NumPadEnter || event.key == Key.ButtonA
                    if (isCenter) {
                        if (down && repeat == 0) {
                            actionCenterDown = true
                            return@onPreviewKeyEvent true
                        }
                        if (up) {
                            if (actionCenterDown) {
                                invokeAction(actionTarget, controller.actionFocus.coerceIn(0, count - 1))
                            }
                            actionCenterDown = false
                            return@onPreviewKeyEvent true
                        }
                        return@onPreviewKeyEvent true
                    }
                    when {
                        down && event.key == Key.DirectionUp -> {
                            controller.actionFocus = (controller.actionFocus - 1).coerceAtLeast(0)
                            return@onPreviewKeyEvent true
                        }
                        down && event.key == Key.DirectionDown -> {
                            controller.actionFocus = (controller.actionFocus + 1).coerceIn(0, count - 1)
                            return@onPreviewKeyEvent true
                        }
                        down && (event.key == Key.Back || event.key == Key.Escape) -> return@onPreviewKeyEvent true
                    }
                    return@onPreviewKeyEvent false
                }

                val sortTarget = controller.sortTarget
                if (sortTarget != null) {
                    val items = sortMenuItems(sortTarget)
                    val sortMax = items.lastIndex
                    val isCenter = event.key == Key.DirectionCenter || event.key == Key.Enter ||
                        event.key == Key.NumPadEnter || event.key == Key.ButtonA
                    if (isCenter) {
                        if (down && repeat == 0) {
                            sortCenterDown = true
                            return@onPreviewKeyEvent true
                        }
                        if (up) {
                            if (sortCenterDown) {
                                val focus = controller.sortFocus.coerceIn(0, sortMax)
                                when (items[focus].action) {
                                    TvSortAction.REFRESH -> {
                                        controller.sortTarget = null
                                        scope.launch {
                                            Toast.makeText(
                                                context,
                                                "Refreshing ${sortTarget.playlistName}…",
                                                Toast.LENGTH_SHORT,
                                            ).show()
                                            val result = runCatching {
                                                withContext(Dispatchers.IO) {
                                                    AppModule.playlists.refresh(sortTarget.playlistId)
                                                }
                                            }
                                            result.onSuccess {
                                                Toast.makeText(
                                                    context,
                                                    "Playlist refreshed",
                                                    Toast.LENGTH_SHORT,
                                                ).show()
                                            }.onFailure { failure ->
                                                Toast.makeText(
                                                    context,
                                                    failure.message ?: "Refresh failed",
                                                    Toast.LENGTH_SHORT,
                                                ).show()
                                            }
                                            controller.loadPanelEntries()
                                            if (controller.playlistId == sortTarget.playlistId) {
                                                controller.requestLoad(
                                                    sortTarget.playlistId,
                                                    controller.groupKey,
                                                    keepFocus = true,
                                                )
                                            }
                                        }
                                    }

                                    TvSortAction.BY_NAME -> {
                                        scope.launch {
                                            controller.applySort(sortTarget, PlaylistOrder.ALPHABETICAL)
                                        }
                                    }

                                    TvSortAction.AS_PLAYLIST -> {
                                        scope.launch {
                                            controller.applySort(sortTarget, PlaylistOrder.AS_PLAYLIST)
                                        }
                                    }

                                    TvSortAction.HIDE_GROUP -> {
                                        controller.sortTarget = null
                                        val group = sortTarget.groupKey
                                        if (group != null) {
                                            val label = sortTarget.label
                                            scope.launch {
                                                controller.hideGroup(sortTarget.playlistId, group)
                                                Toast.makeText(
                                                    context,
                                                    "$label hidden — hold OK on the playlist to pick Hide/Unhide groups",
                                                    Toast.LENGTH_SHORT,
                                                ).show()
                                            }
                                        }
                                    }

                                    TvSortAction.HIDE_UNHIDE_GROUPS -> {
                                        controller.sortTarget = null
                                        controller.openGroupVisibility(sortTarget)
                                    }
                                }
                            }
                            sortCenterDown = false
                            return@onPreviewKeyEvent true
                        }
                        return@onPreviewKeyEvent true
                    }
                    when {
                        down && event.key == Key.DirectionUp -> {
                            controller.sortFocus = (controller.sortFocus - 1).coerceIn(0, sortMax)
                            return@onPreviewKeyEvent true
                        }
                        down && event.key == Key.DirectionDown -> {
                            controller.sortFocus = (controller.sortFocus + 1).coerceIn(0, sortMax)
                            return@onPreviewKeyEvent true
                        }
                    }
                    return@onPreviewKeyEvent false
                }

                // ------------------------------------------------------ playlist order dialog
                if (controller.playlistOrderDialog) {
                    val isCenter = event.key == Key.DirectionCenter || event.key == Key.Enter ||
                        event.key == Key.NumPadEnter || event.key == Key.ButtonA
                    when {
                        down && event.key == Key.DirectionUp -> {
                            controller.playlistOrderFocus = (controller.playlistOrderFocus - 1).coerceIn(0, 1)
                            return@onPreviewKeyEvent true
                        }
                        down && event.key == Key.DirectionDown -> {
                            controller.playlistOrderFocus = (controller.playlistOrderFocus + 1).coerceIn(0, 1)
                            return@onPreviewKeyEvent true
                        }
                        isCenter && down -> {
                            if (repeat == 0) orderDialogCenterDown = true
                            return@onPreviewKeyEvent true
                        }
                        isCenter && up -> {
                            if (orderDialogCenterDown) {
                                orderDialogCenterDown = false
                                val chosen = if (controller.playlistOrderFocus == 0) {
                                    PlaylistLibraryOrder.ALPHABETICAL
                                } else {
                                    PlaylistLibraryOrder.MANUAL
                                }
                                controller.playlistOrderDialog = false
                                scope.launch { controller.applyPlaylistOrderMode(chosen) }
                            }
                            return@onPreviewKeyEvent true
                        }
                        down && (event.key == Key.Back || event.key == Key.Escape ||
                            event.key == Key.DirectionLeft) -> {
                            orderDialogCenterDown = false
                            controller.playlistOrderDialog = false
                            return@onPreviewKeyEvent true
                        }
                        down -> return@onPreviewKeyEvent true
                    }
                    return@onPreviewKeyEvent false
                }

                // ------------------------------------------------------- side panels
                val panel = controller.panel
                if (panel != TvPanel.NONE) {
                    val rows = if (panel == TvPanel.GROUPS) controller.groupRows() else emptyList()
                    val count = when (panel) {
                        TvPanel.GROUPS -> rows.size
                        TvPanel.MENU -> MENU_ENTRIES.size
                        TvPanel.PLAYLIST_SETTINGS -> PLAYLIST_SETTINGS_FIXED_ROWS + controller.panelEntries.size
                        else -> 0
                    }
                    val maxIndex = (count - 1).coerceAtLeast(0)
                    val isCenter = event.key == Key.DirectionCenter || event.key == Key.Enter ||
                        event.key == Key.NumPadEnter || event.key == Key.ButtonA

                    // Manual reorder: the picked-up playlist moves only among playlist rows,
                    // never above the fixed settings rows; OK saves and Back restores.
                    if (panel == TvPanel.PLAYLIST_SETTINGS && controller.reorderPlaylistId != null) {
                        when {
                            down && event.key == Key.DirectionUp -> {
                                controller.moveReorderedPlaylist(-1)
                                return@onPreviewKeyEvent true
                            }

                            down && event.key == Key.DirectionDown -> {
                                controller.moveReorderedPlaylist(1)
                                return@onPreviewKeyEvent true
                            }

                            isCenter && down -> {
                                if (repeat == 0) panelCenterDown = true
                                return@onPreviewKeyEvent true
                            }

                            isCenter && up -> {
                                val commit = panelCenterDown
                                panelCenterDown = false
                                panelCenterLongFired = false
                                if (commit) {
                                    scope.launch {
                                        controller.commitPlaylistReorder()
                                        Toast.makeText(
                                            context,
                                            "Playlist order saved",
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                }
                                return@onPreviewKeyEvent true
                            }

                            down && (event.key == Key.DirectionLeft || event.key == Key.Back ||
                                event.key == Key.Escape) -> {
                                panelCenterDown = false
                                panelCenterLongFired = false
                                controller.cancelPlaylistReorder()
                                return@onPreviewKeyEvent true
                            }

                            down -> return@onPreviewKeyEvent true
                        }
                        return@onPreviewKeyEvent false
                    }

                    when {
                        down && event.key == Key.DirectionUp -> {
                            controller.cancelPendingGroupFocus()
                            controller.panelFocus = if (panel == TvPanel.GROUPS && count > 0) {
                                ((controller.panelFocus - 1) % count + count) % count
                            } else {
                                (controller.panelFocus - 1).coerceIn(0, maxIndex)
                            }
                            return@onPreviewKeyEvent true
                        }

                        down && event.key == Key.DirectionDown -> {
                            controller.cancelPendingGroupFocus()
                            controller.panelFocus = if (panel == TvPanel.GROUPS && count > 0) {
                                (controller.panelFocus + 1) % count
                            } else {
                                (controller.panelFocus + 1).coerceIn(0, maxIndex)
                            }
                            return@onPreviewKeyEvent true
                        }

                        down && event.key == Key.DirectionLeft -> {
                            controller.panel = when (panel) {
                                TvPanel.GROUPS, TvPanel.PLAYLIST_SETTINGS -> TvPanel.MENU
                                else -> TvPanel.NONE
                            }
                            controller.panelFocus = 0
                            return@onPreviewKeyEvent true
                        }

                        down && event.key == Key.DirectionRight -> {
                            controller.panel = TvPanel.NONE
                            runCatching { guideFocus.requestFocus() }
                            return@onPreviewKeyEvent true
                        }

                        isCenter && down -> {
                            if (repeat == 0) {
                                controller.cancelPendingGroupFocus()
                                panelCenterDown = true
                                panelCenterLongFired = false
                                panelHoldJob?.cancel()
                                if (panel == TvPanel.GROUPS) {
                                    panelHoldJob = scope.launch {
                                        delay(550)
                                        if (panelCenterDown && !panelCenterLongFired &&
                                            controller.panel == TvPanel.GROUPS && controller.sortTarget == null
                                        ) {
                                            panelCenterLongFired = true
                                            val target = controller.groupRows()
                                                .getOrNull(controller.panelFocus.coerceIn(0, (controller.groupRows().size - 1).coerceAtLeast(0)))
                                            if (target != null) openSortForRow(target)
                                        }
                                    }
                                } else if (panel == TvPanel.PLAYLIST_SETTINGS &&
                                    controller.panelFocus >= PLAYLIST_SETTINGS_FIXED_ROWS
                                ) {
                                    panelHoldJob = scope.launch {
                                        delay(550)
                                        if (panelCenterDown && !panelCenterLongFired &&
                                            controller.panel == TvPanel.PLAYLIST_SETTINGS &&
                                            controller.reorderPlaylistId == null
                                        ) {
                                            panelCenterLongFired = true
                                            startPlaylistReorderFromFocus()
                                        }
                                    }
                                }
                            } else if (panelCenterDown && !panelCenterLongFired && panel == TvPanel.GROUPS) {
                                panelHoldJob?.cancel()
                                panelCenterLongFired = true
                                rows.getOrNull(controller.panelFocus)?.let(::openSortForRow)
                            } else if (panelCenterDown && !panelCenterLongFired &&
                                panel == TvPanel.PLAYLIST_SETTINGS &&
                                controller.panelFocus >= PLAYLIST_SETTINGS_FIXED_ROWS
                            ) {
                                panelHoldJob?.cancel()
                                panelCenterLongFired = true
                                startPlaylistReorderFromFocus()
                            }
                            return@onPreviewKeyEvent true
                        }

                        isCenter && up -> {
                            panelHoldJob?.cancel()
                            if (panelCenterDown && !panelCenterLongFired) {
                                val focus = controller.panelFocus.coerceIn(0, maxIndex)
                                when (panel) {
                                    TvPanel.GROUPS -> {
                                        when (val row = rows.getOrNull(focus)) {
                                            is TvGroupPanelRow.PlaylistHeader -> {
                                                controller.togglePlaylistExpanded(row.entry.playlist.id)
                                                controller.panelFocus =
                                                    controller.panelFocus.coerceIn(0, (controller.groupRows().size - 1).coerceAtLeast(0))
                                            }

                                            is TvGroupPanelRow.GroupRow -> {
                                                onSelectGroup(row.entry.playlist.id, row.group.key)
                                            }

                                            null -> Unit
                                        }
                                    }

                                    TvPanel.MENU -> {
                                        when (MENU_ENTRIES[focus].first) {
                                            "playlists" -> {
                                                controller.panel = TvPanel.PLAYLIST_SETTINGS
                                                controller.panelFocus = 0
                                            }

                                            "epg" -> {
                                                controller.panel = TvPanel.NONE
                                                onOpenScreen(TvScreen.EPG_SOURCES)
                                            }

                                            "vod" -> {
                                                controller.panel = TvPanel.NONE
                                                onOpenScreen(TvScreen.VOD)
                                            }

                                            "recordings" -> {
                                                controller.panel = TvPanel.NONE
                                                onOpenScreen(TvScreen.RECORDINGS)
                                            }

                                            "settings" -> {
                                                controller.panel = TvPanel.NONE
                                                onOpenScreen(TvScreen.SETTINGS)
                                            }
                                        }
                                    }

                                    TvPanel.PLAYLIST_SETTINGS -> {
                                        when {
                                            focus == 0 -> onEditPlaylist(null)
                                            focus == 1 -> {
                                                if (!controller.refreshingAllPlaylists) {
                                                    scope.launch {
                                                        Toast.makeText(
                                                            context,
                                                            "Refreshing all playlists…",
                                                            Toast.LENGTH_SHORT,
                                                        ).show()
                                                        val failures = controller.refreshAllPlaylists()
                                                        Toast.makeText(
                                                            context,
                                                            if (failures == 0) {
                                                                "All playlists refreshed"
                                                            } else {
                                                                "Refreshed with $failures failure" +
                                                                    if (failures == 1) "" else "s"
                                                            },
                                                            Toast.LENGTH_SHORT,
                                                        ).show()
                                                    }
                                                }
                                            }
                                            focus == 2 -> controller.openPlaylistOrderDialog()
                                            else -> controller.panelEntries
                                                .getOrNull(focus - PLAYLIST_SETTINGS_FIXED_ROWS)
                                                ?.let { entry -> onEditPlaylist(entry.playlist.id) }
                                        }
                                    }

                                    else -> Unit
                                }
                            }
                            panelCenterDown = false
                            panelCenterLongFired = false
                            return@onPreviewKeyEvent true
                        }
                    }
                    return@onPreviewKeyEvent false
                }

                // ----------------------------------------------------------- grid
                val isCenter = event.key == Key.DirectionCenter || event.key == Key.Enter ||
                    event.key == Key.NumPadEnter || event.key == Key.ButtonA
                when {
                    event.key == Key.DirectionLeft && down -> {
                        if (repeat == 0) {
                            leftDown = true
                            leftLongFired = false
                            leftHoldJob?.cancel()
                            leftHold.begin(controller.isAtLivePosition())
                            if (!leftHold.startedAtLive) {
                                controller.stepProgram(-1)
                                leftHold.recordStep(controller.isAtLivePosition())
                            } else {
                                // Some remotes stop repeating while held; the timer backs up the
                                // repeat-count long press so holding Left at live enters past browsing.
                                leftHoldJob = scope.launch {
                                    delay(550)
                                    if (leftDown && !leftLongFired && leftHold.startedAtLive &&
                                        controller.isAtLivePosition() &&
                                        controller.panel == TvPanel.NONE && controller.actionTarget == null
                                    ) {
                                        leftLongFired = true
                                        controller.enterPastBrowseLeft()
                                    }
                                }
                            }
                        } else if (leftDown && leftHold.allowRepeat(controller.isAtLivePosition())) {
                            if (controller.isAtLivePosition()) {
                                // Holding Left from live enters past browsing, then keeps stepping.
                                leftHoldJob?.cancel()
                                leftLongFired = true
                            }
                            controller.stepProgram(-1)
                            leftHold.recordStep(controller.isAtLivePosition())
                        }
                        true
                    }

                    event.key == Key.DirectionLeft && up -> {
                        leftHoldJob?.cancel()
                        if (leftDown && !leftLongFired && leftHold.startedAtLive &&
                            controller.isAtLivePosition()
                        ) {
                            controller.openGroupsPanel()
                        }
                        leftDown = false
                        leftLongFired = false
                        leftHold.end()
                        true
                    }

                    event.key == Key.DirectionRight && down -> {
                        controller.stepProgram(1)
                        true
                    }

                    event.key == Key.DirectionRight && up -> true

                    event.key == Key.DirectionUp && down -> {
                        controller.stepChannel(-1)
                        true
                    }

                    event.key == Key.DirectionDown && down -> {
                        controller.stepChannel(1)
                        true
                    }

                    isCenter && down -> {
                        if (repeat == 0) {
                            centerDown = true
                            centerLongFired = false
                            centerHoldJob?.cancel()
                            centerHoldJob = scope.launch {
                                delay(550)
                                if (centerDown && !centerLongFired && controller.panel == TvPanel.NONE &&
                                    controller.actionTarget == null && controller.sortTarget == null
                                ) {
                                    centerLongFired = true
                                    openActionMenu()
                                }
                            }
                        } else if (centerDown && !centerLongFired) {
                            centerHoldJob?.cancel()
                            centerLongFired = true
                            openActionMenu()
                        }
                        true
                    }

                    isCenter && up -> {
                        centerHoldJob?.cancel()
                        if (centerDown && !centerLongFired) {
                            val channel = controller.currentChannel()
                            val pid = controller.playlistId
                            if (channel != null && pid != null) {
                                if (playback.channel?.id == channel.id && playback.session != null) {
                                    playback.overlay = TvPlayerOverlay.NONE
                                    playback.fullscreen = true
                                } else {
                                    playback.fullscreen = false
                                    onPlayChannel(pid, channel)
                                }
                            }
                        }
                        centerDown = false
                        centerLongFired = false
                        true
                    }

                    else -> false
                }
            },
    ) {
        Row(Modifier.fillMaxSize()) {
            if (controller.panel != TvPanel.NONE) {
                TvSidePanel(
                    controller = controller,
                    modifier = Modifier.width(PANEL_WIDTH).fillMaxHeight(),
                )
            }
            GuideContent(
                controller = controller,
                playback = playback,
                recordings = recordings,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
        }

        // Long-press programme menu.
        controller.actionTarget?.let { target ->
            val items = actionItems(target)
            TvOverlayScrim {
                TvOverlayCard(width = 440.dp) {
                    Text(
                        text = target.program?.title ?: target.channel.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (target.program != null) {
                            "${target.channel.name} · ${formatClock(target.program.start)} – ${formatClock(target.program.stop)}"
                        } else {
                            "${target.channel.name} · no EPG data · manual recording"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = TvOnSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(10.dp))
                    items.forEachIndexed { index, label ->
                        TvOverlayRow(
                            label = label,
                            detail = when (index) {
                                0 -> if (target.program != null) "Record this programme" else "Open manual recording options"
                                1 -> if (target.channel.favorite) "Remove from Favorites" else "Add channel to Favorites"
                                else -> "Map this channel to another guide channel"
                            },
                            focused = controller.actionFocus == index,
                        )
                    }
                }
            }
        }

        // Playlist header menu (refresh + sort + group visibility) or group sort/hide menu.
        controller.sortTarget?.let { target ->
            val items = sortMenuItems(target)
            TvOverlayScrim {
                TvOverlayCard(width = 440.dp) {
                    Text(
                        text = if (target.groupKey == null) "Playlist options" else "Sort channels · group",
                        style = MaterialTheme.typography.labelMedium,
                        color = TvOnSurfaceVariant,
                    )
                    Text(
                        text = target.label,
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (target.groupKey == null) {
                            "Refresh re-downloads this playlist's channels; sorting applies to every group until overridden."
                        } else {
                            "Overrides the playlist setting for this group only."
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = TvOnSurfaceVariant,
                    )
                    Spacer(Modifier.height(10.dp))
                    items.forEachIndexed { index, item ->
                        TvOverlayRow(
                            label = item.label,
                            detail = item.detail,
                            focused = controller.sortFocus == index,
                        )
                    }
                }
            }
        }

        // Playlist Order dialog opened from Playlist settings → Playlist Order.
        if (controller.playlistOrderDialog) {
            TvOverlayScrim {
                TvOverlayCard(width = 460.dp) {
                    Text(
                        text = "Playlist Order",
                        style = MaterialTheme.typography.labelMedium,
                        color = TvOnSurfaceVariant,
                    )
                    Text(
                        text = when (controller.playlistOrderMode) {
                            PlaylistLibraryOrder.ALPHABETICAL -> "Currently alphabetical"
                            PlaylistLibraryOrder.MANUAL -> "Currently manual order"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                    )
                    Text(
                        text = "Applies to Playlist settings and My list. Per-playlist channel and group sorting is unaffected.",
                        style = MaterialTheme.typography.labelMedium,
                        color = TvOnSurfaceVariant,
                    )
                    Spacer(Modifier.height(10.dp))
                    TvOverlayRow(
                        label = if (controller.playlistOrderMode == PlaylistLibraryOrder.ALPHABETICAL) {
                            "Alphabetically · current"
                        } else {
                            "Alphabetically"
                        },
                        detail = "All current and future playlists sorted A to Z",
                        focused = controller.playlistOrderFocus == 0,
                    )
                    TvOverlayRow(
                        label = if (controller.playlistOrderMode == PlaylistLibraryOrder.MANUAL) {
                            "Manual order · current"
                        } else {
                            "Manual order"
                        },
                        detail = "Order added, new playlists at the bottom; hold OK on a playlist to move it",
                        focused = controller.playlistOrderFocus == 1,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "OK: choose · Back: close",
                        style = MaterialTheme.typography.labelMedium,
                        color = TvOnSurfaceVariant.copy(alpha = 0.75f),
                    )
                }
            }
        }

        // Hide/Unhide groups side window opened from the playlist long-press menu.
        controller.hideGroupsTarget?.let { target ->
            TvGroupVisibilityWindow(controller = controller, target = target)
        }

        // Long-press Assign EPG picker: every channel id present in the guide linked to this playlist.
        controller.assignEpgChannel?.let { channel ->
            TvAssignEpgOverlay(
                controller = controller,
                channel = channel,
                onDismiss = {
                    controller.assignEpgChannel = null
                    runCatching { guideFocus.requestFocus() }
                },
            )
        }
    }

    controller.recordProgram?.let { (channel, program) ->
        RecordProgramDialog(
            playlistId = controller.playlistId.orEmpty(),
            channel = channel,
            program = program,
            onDismiss = { controller.recordProgram = null },
            onManualRecord = {
                controller.recordProgram = null
                controller.manualRecordChannel = channel
            },
        )
    }

    controller.manualRecordChannel?.let { channel ->
        ManualRecordDialog(
            playlistId = controller.playlistId.orEmpty(),
            channel = channel,
            onDismiss = { controller.manualRecordChannel = null },
        )
    }
}

@Composable
private fun GuideContent(
    controller: TvGuideController,
    playback: TvPlaybackController,
    recordings: List<RecordingTask>,
    modifier: Modifier = Modifier,
) {
    if (controller.loading && controller.channels.isEmpty()) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }
    if (controller.channels.isEmpty() && !controller.loading) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("No channels", style = MaterialTheme.typography.titleLarge, color = Color.White)
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "This playlist has no channels or the group is empty. Left opens the group list.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TvOnSurfaceVariant,
                )
            }
        }
        return
    }

    val hScroll = rememberScrollState()
    val listState = rememberLazyListState()
    val density = LocalDensity.current
    var viewportWidthPx by remember { mutableIntStateOf(0) }

    val totalMinutes = ((controller.timelineEnd - controller.timelineOrigin) / 60_000L)
        .coerceAtLeast(60L).toFloat()
    val gridWidth: Dp = PX_PER_MINUTE * totalMinutes

    val focusedChannel = controller.currentChannel()
    val focusedProgram = controller.focusedProgram()
    val activeTasksByChannel = remember(recordings, controller.playlistId) {
        val pid = controller.playlistId.orEmpty()
        if (recordings.isEmpty() || pid.isEmpty()) emptyMap()
        else recordings.filter { it.isActive && it.playlistId == pid }.groupBy { it.channel.id }
    }
    val heroProgram = focusedProgram ?: focusedChannel?.let { channel ->
        val list = controller.programsFor(channel)
        list.getOrNull(TvGuideMath.liveProgramIndex(list, controller.now))
    }
    val heroTask = if (focusedChannel != null && heroProgram != null) {
        findActiveProgramTask(
            activeTasksByChannel[focusedChannel.id].orEmpty(),
            controller.playlistId.orEmpty(),
            focusedChannel,
            heroProgram,
        )
    } else null
    val focusedLogoUrls = focusedChannel?.let { controller.logoUrls(it) }.orEmpty()

    LaunchedEffect(controller.focusChannel, controller.channels) {
        if (controller.channels.isNotEmpty()) {
            listState.animateScrollToItem((controller.focusChannel - 1).coerceAtLeast(0))
        }
    }

    LaunchedEffect(
        controller.focusTime,
        controller.atLive,
        controller.scrollToLiveTick,
        controller.timelineOrigin,
        viewportWidthPx,
    ) {
        if (viewportWidthPx <= 0) return@LaunchedEffect
        val channel = controller.currentChannel() ?: return@LaunchedEffect
        val list = controller.programsFor(channel)
        val program = list.getOrNull(controller.focusProgram)
        val pxPerMinute = with(density) { PX_PER_MINUTE.toPx() }
        val totalWidthPx = with(density) { gridWidth.toPx() }
        val maxScroll = (totalWidthPx - viewportWidthPx).coerceAtLeast(0f).toInt()
        fun xFor(time: Long): Int =
            ((time - controller.timelineOrigin) / 60_000.0 * pxPerMinute).toInt()
        val target: Int = if (controller.isAtLivePosition()) {
            // Current time sits near the left edge of the grid, matching the TV reference layout;
            // long programmes that started hours ago stay highlighted under the now cursor.
            val nowX = xFor(controller.now)
            (nowX - (viewportWidthPx * LIVE_VIEWPORT_INSET).toInt()).coerceIn(0, maxScroll)
        } else {
            // Browsing moves the time cursor itself (programme boundary or one hour), so keep that
            // cursor anchored at a steady inset instead of following programme block edges.
            val focusX = xFor(controller.focusTime)
            (focusX - (viewportWidthPx * 28 / 100)).coerceIn(0, maxScroll)
        }
        val clamped = target.coerceIn(0, maxScroll)
        val distance = kotlin.math.abs(clamped - hScroll.value)
        if (distance > viewportWidthPx * 2) {
            hScroll.scrollTo(clamped)
        } else {
            hScroll.animateScrollTo(clamped)
        }
    }

    Column(modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
        // Hero: mini player at the top-left, focused programme card to its right.
        Row(Modifier.fillMaxWidth().height(HERO_HEIGHT)) {
            TvMiniPlayer(
                playback = playback,
                previewUrl = heroProgram?.icon ?: focusedLogoUrls.getOrNull(0),
                previewLabel = focusedChannel?.name,
                modifier = Modifier.width(MINI_WIDTH).fillMaxHeight(),
                previewFallbackUrl = if (heroProgram?.icon != null) null else focusedLogoUrls.getOrNull(1),
                previewCacheOwner = controller.playlistId,
            )
            Spacer(Modifier.width(14.dp))
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(12.dp))
                    .background(TvSurface)
                    .padding(horizontal = 18.dp, vertical = 14.dp),
            ) {
                Row(verticalAlignment = Alignment.Top) {
                    Text(
                        text = heroProgram?.title ?: "No guide data",
                        style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp),
                        color = Color.White,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (heroTask != null) {
                        Spacer(Modifier.width(8.dp))
                        RecordingStatusBadge(
                            task = heroTask,
                            modifier = Modifier.padding(top = 6.dp),
                            scheduledTint = TvOnSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Icon(
                        imageVector = if (focusedChannel?.favorite == true) Icons.Filled.Star else Icons.Outlined.StarBorder,
                        contentDescription = if (focusedChannel?.favorite == true) "Favorite channel" else "Not favorite",
                        tint = if (focusedChannel?.favorite == true) MaterialTheme.colorScheme.secondary else TvOnSurfaceVariant,
                        modifier = Modifier.size(24.dp),
                    )
                }
                if (heroProgram != null) {
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "${formatClock(heroProgram.start)} – ${formatClock(heroProgram.stop)}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = TvOnSurfaceVariant,
                        )
                        Box(
                            Modifier
                                .padding(horizontal = 10.dp)
                                .width(24.dp)
                                .height(1.dp)
                                .background(TvOnSurfaceVariant.copy(alpha = 0.5f)),
                        )
                        val remaining = if (heroProgram.isLiveAt(controller.now)) {
                            val minutes = ((heroProgram.stop - controller.now) / 60_000L).toInt().coerceAtLeast(1)
                            "$minutes min left"
                        } else {
                            formatDuration(heroProgram.durationMinutes)
                        }
                        Text(
                            text = remaining,
                            style = MaterialTheme.typography.bodyMedium,
                            color = TvOnSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = buildString {
                            append(focusedChannel?.name.orEmpty())
                            focusedChannel?.groupTitle?.takeIf { it.isNotBlank() }?.let { append(" • ").append(it) }
                            if (isNotEmpty()) append(" • ")
                            append(controller.playlistName)
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = TvOnSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    heroProgram.description?.takeIf { it.isNotBlank() }?.let { description ->
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = description,
                            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 12.5.sp),
                            color = TvOnSurfaceVariant.copy(alpha = 0.8f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "Attach an EPG source or assign guide data to see what's on now.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = TvOnSurfaceVariant,
                    )
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        // Ruler: time + date header pinned to the channel column, half-hour labels scroll with
        // the grid. The pinned date follows the timeline cursor so it rolls over at midnight.
        val rulerHeaderTime = TvGuideMath.rulerHeaderTime(
            atLive = controller.atLive,
            now = controller.now,
            focusTime = controller.focusTime,
        )
        Row(Modifier.fillMaxWidth().height(RULER_HEIGHT)) {
            Box(
                modifier = Modifier.width(CHANNEL_COLUMN).fillMaxHeight().padding(start = 4.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = formatRulerHeader(rulerHeaderTime),
                    style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp),
                    fontWeight = FontWeight.Bold,
                    color = TvBlue,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .onSizeChanged { viewportWidthPx = it.width }
                    .horizontalScroll(hScroll),
            ) {
                Box(Modifier.width(gridWidth).fillMaxHeight()) {
                    val gridMinutes = ((controller.timelineEnd - controller.timelineOrigin) / 60_000L).toInt()
                    val tickStep = TvGuideMath.tickStepMinutes(gridMinutes)
                    val pxPerMinute = with(density) { PX_PER_MINUTE.toPx() }
                    // A 9-day ruler has ~432 half-hour labels; only compose the ones inside the
                    // viewport (with one tick of overscan) so scrolling never carries the full set.
                    val tickBounds by remember(
                        controller.timelineOrigin,
                        controller.timelineEnd,
                        tickStep,
                        viewportWidthPx,
                        pxPerMinute,
                        hScroll,
                    ) {
                        derivedStateOf {
                            if (viewportWidthPx <= 0) {
                                0 to minOf(gridMinutes, tickStep * 4)
                            } else {
                                val leftMinutes = (hScroll.value / pxPerMinute).toInt()
                                val rightMinutes = ((hScroll.value + viewportWidthPx) / pxPerMinute).toInt()
                                val first = ((leftMinutes / tickStep) - 1).coerceAtLeast(0) * tickStep
                                val last = minOf(
                                    gridMinutes,
                                    ((rightMinutes / tickStep) + 1) * tickStep,
                                )
                                first to last
                            }
                        }
                    }
                    var minute = tickBounds.first
                    while (minute <= tickBounds.second) {
                        Text(
                            text = formatHourLabel(controller.timelineOrigin + minute * 60_000L),
                            style = MaterialTheme.typography.labelMedium,
                            color = TvOnSurfaceVariant,
                            modifier = Modifier
                                .offset(x = PX_PER_MINUTE * minute.toFloat() + 8.dp)
                                .padding(top = 4.dp),
                        )
                        minute += tickStep
                    }
                    // The live marker's top end (dot) sits in the free band under the time
                    // labels so it never covers the "02:30 am" text; the line continues down
                    // through the channel rows.
                    NowMarker(
                        now = controller.now,
                        origin = controller.timelineOrigin,
                        showDot = true,
                        dotTop = RULER_HEIGHT - 10.dp,
                    )
                }
            }
        }

        Spacer(Modifier.height(2.dp))

        // Channel column + scrollable programme grid.
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().weight(1f),
        ) {
            itemsIndexed(controller.channels, key = { _, channel -> channel.id }) { index, channel ->
                val programs = controller.programsFor(channel)
                val channelTasks = activeTasksByChannel[channel.id].orEmpty()
                GuideGridRow(
                    index = index,
                    channel = channel,
                    programs = programs,
                    controller = controller,
                    playback = playback,
                    channelTasks = channelTasks,
                    hScroll = hScroll,
                    gridWidth = gridWidth,
                    viewportWidthPx = viewportWidthPx,
                )
            }
        }
    }
}

@Composable
private fun GuideGridRow(
    index: Int,
    channel: Channel,
    programs: List<Program>,
    controller: TvGuideController,
    playback: TvPlaybackController,
    channelTasks: List<RecordingTask>,
    hScroll: androidx.compose.foundation.ScrollState,
    gridWidth: Dp,
    viewportWidthPx: Int,
) {
    val density = LocalDensity.current
    val isFocusedChannel = controller.focusChannel == index
    val playingThisChannel = playback.channel?.id == channel.id && (playback.session != null || playback.loading)
    val pxPerMinute = with(density) { PX_PER_MINUTE.toPx() }
    val timelineOrigin = controller.timelineOrigin
    // Only compose programme blocks intersecting the viewport (plus half an hour of overscan).
    // A 9-day guide carries hundreds of blocks per row and the grid is only ~5 dvp wide per minute.
    val visibleProgramRange by remember(
        programs,
        timelineOrigin,
        viewportWidthPx,
        pxPerMinute,
        hScroll,
    ) {
        derivedStateOf {
            if (programs.isEmpty()) {
                0 to 0
            } else {
                val leftPx = hScroll.value.toFloat()
                val rightPx = if (viewportWidthPx > 0) {
                    leftPx + viewportWidthPx
                } else {
                    leftPx + pxPerMinute * 120f
                }
                val marginMs = 30 * 60_000L
                val visibleStartMs = timelineOrigin +
                    (leftPx / pxPerMinute * 60_000f).toLong() - marginMs
                val visibleEndMs = timelineOrigin +
                    (rightPx / pxPerMinute * 60_000f).toLong() + marginMs
                var first = 0
                while (first < programs.size && programs[first].stop <= visibleStartMs) first++
                var last = first
                while (last < programs.size && programs[last].start < visibleEndMs) last++
                first to last
            }
        }
    }
    Row(Modifier.fillMaxWidth().height(ROW_HEIGHT)) {
        Row(
            modifier = Modifier
                .width(CHANNEL_COLUMN)
                .fillMaxHeight()
                .background(if (isFocusedChannel) TvSurfaceHigh else Color.Transparent)
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = channel.channelNumber.toString(),
                style = MaterialTheme.typography.labelMedium,
                color = TvOnSurfaceVariant,
                modifier = Modifier.width(24.dp),
                maxLines = 1,
            )
            val logoUrls = controller.logoUrls(channel)
            ChannelLogo(
                url = logoUrls.getOrNull(0),
                fallbackUrl = logoUrls.getOrNull(1),
                label = channel.name,
                size = 36.dp,
                cacheOwner = controller.playlistId,
                transparent = true,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = channel.name,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp),
                color = if (isFocusedChannel) Color.White else TvOnSurface,
                fontWeight = if (isFocusedChannel) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (playingThisChannel) {
                Icon(
                    imageVector = Icons.Filled.PlayArrow,
                    contentDescription = "Playing",
                    tint = TvBlue,
                    modifier = Modifier.size(18.dp),
                )
            }
            if (channel.favorite) {
                Icon(
                    imageVector = Icons.Filled.Star,
                    contentDescription = "Favorite channel",
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .horizontalScroll(hScroll),
        ) {
            Box(Modifier.width(gridWidth).fillMaxHeight()) {
                if (programs.isEmpty()) {
                    val focused = isFocusedChannel && controller.focusProgram == -1
                    Box(
                        modifier = Modifier
                            .padding(start = 2.dp, top = 4.dp, bottom = 4.dp)
                            .width(340.dp)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(5.dp))
                            .background(if (focused) TvBlueDim else TvSurface.copy(alpha = 0.55f))
                            .then(
                                if (focused) Modifier.border(2.dp, Color.White, RoundedCornerShape(5.dp))
                                else Modifier,
                            )
                            .padding(horizontal = 10.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Text(
                            text = "No guide data · press OK to watch · hold OK for options",
                            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 12.sp),
                            color = if (focused) Color.White else TvOnSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                for (programIndex in visibleProgramRange.first until visibleProgramRange.second) {
                    val program = programs[programIndex]
                    val span = TvGuideMath.clippedProgramMinutes(
                        origin = controller.timelineOrigin,
                        timelineEnd = controller.timelineEnd,
                        programStart = program.start,
                        programStop = program.stop,
                    ) ?: continue
                    val startMinutes = span.first.toDouble()
                    val endMinutes = span.second.toDouble()
                    val left = PX_PER_MINUTE * startMinutes.toFloat() + 2.dp
                    val width = (PX_PER_MINUTE * (endMinutes - startMinutes).toFloat() - 4.dp)
                        .coerceAtLeast(26.dp)
                    val live = program.isLiveAt(controller.now)
                    val past = program.stop <= controller.now
                    val focused = isFocusedChannel && controller.focusProgram == programIndex
                    val background = when {
                        focused && live -> TvBlue
                        focused -> TvSurfaceHighest
                        live -> TvSurfaceHigh
                        past -> TvSurface.copy(alpha = 0.72f)
                        else -> TvSurface
                    }
                    val task = if (channelTasks.isEmpty()) {
                        null
                    } else {
                        findActiveProgramTask(
                            channelTasks,
                            controller.playlistId.orEmpty(),
                            channel,
                            program,
                        )
                    }
                    val blockLeftPx = startMinutes.toFloat() * pxPerMinute + with(density) { 2.dp.toPx() }
                    val blockWidthPx = (endMinutes - startMinutes).toFloat() * pxPerMinute -
                        with(density) { 4.dp.toPx() }
                    val actualBlockWidthPx = blockWidthPx.coerceAtLeast(with(density) { 26.dp.toPx() })
                    val blockRightPx = blockLeftPx + actualBlockWidthPx
                    val paddingPx = with(density) { 8.dp.toPx() }
                    val visibleLeft = if (viewportWidthPx > 0) hScroll.value.toFloat() else blockLeftPx
                    val visibleRight = if (viewportWidthPx > 0) {
                        visibleLeft + viewportWidthPx
                    } else {
                        blockRightPx
                    }
                    // Keep the title pinned inside the visible part of long programme blocks so a
                    // multi-hour live programme never loses its title as the timeline scrolls.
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
                            .offset(x = left, y = 4.dp)
                            .width(width)
                            .height(ROW_HEIGHT - 8.dp)
                            .clip(RoundedCornerShape(5.dp))
                            .background(background)
                            .then(
                                if (focused) Modifier.border(2.dp, Color.White, RoundedCornerShape(5.dp))
                                else Modifier,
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
                                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 12.sp),
                                    color = if (live || focused) Color.White else TvOnSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (task != null) {
                                    Spacer(Modifier.width(4.dp))
                                    RecordingStatusBadge(
                                        task = task,
                                        scheduledTint = if (live || focused) Color.White.copy(alpha = 0.85f)
                                        else TvOnSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }

                NowMarker(
                    now = controller.now,
                    origin = controller.timelineOrigin,
                    showDot = false,
                )
            }
        }
    }
}

@Composable
private fun NowMarker(now: Long, origin: Long, showDot: Boolean, dotTop: Dp = 7.dp) {
    val minutes = (now - origin) / 60_000.0
    if (minutes < 0) return
    val x = PX_PER_MINUTE * minutes.toFloat()
    if (showDot) {
        Box(
            Modifier
                .offset(x = x - 4.dp, y = dotTop)
                .size(8.dp)
                .clip(CircleShape)
                .background(NOW_LINE),
        )
    }
    // In the ruler (showDot) the line starts at the dot instead of the very top of the row, so
    // nothing is drawn across the clock label.
    val lineStart = if (showDot) dotTop + 4.dp else 0.dp
    Box(
        Modifier
            .offset(x = x, y = lineStart)
            .width(1.5.dp)
            .then(
                if (showDot) Modifier.height((RULER_HEIGHT - lineStart).coerceAtLeast(0.dp))
                else Modifier.fillMaxHeight(),
            )
            .background(NOW_LINE.copy(alpha = 0.75f)),
    )
}

@Composable
private fun TvSidePanel(
    controller: TvGuideController,
    modifier: Modifier = Modifier,
) {
    val panel = controller.panel
    val groupRows = if (panel == TvPanel.GROUPS) controller.groupRows() else emptyList()

    Column(
        modifier = modifier
            .background(Color(0xFF11151A))
            .border(1.dp, TvOutline.copy(alpha = 0.6f))
            .padding(horizontal = 10.dp, vertical = 12.dp),
    ) {
        when (panel) {
            TvPanel.GROUPS -> {
                // A fresh list state per entries revision starts on the focus row, so opening the
                // panel or reloading the entries never scrolls down from the top.
                val listState = remember(controller.panelRevision) {
                    LazyListState(
                        firstVisibleItemIndex = if (groupRows.isEmpty()) {
                            0
                        } else {
                            controller.panelFocus.coerceIn(0, groupRows.lastIndex)
                        },
                    )
                }
                LaunchedEffect(listState, controller.panelFocus) {
                    if (groupRows.isNotEmpty()) {
                        listState.animateScrollToItem(controller.panelFocus.coerceIn(0, groupRows.lastIndex))
                    }
                }
                Text(
                    text = "My list",
                    style = MaterialTheme.typography.titleLarge.copy(fontSize = 18.sp),
                    color = Color.White,
                    modifier = Modifier.padding(start = 8.dp, bottom = 6.dp),
                )
                LazyColumn(state = listState, modifier = Modifier.weight(1f)) {
                    itemsIndexed(groupRows, key = { _, row -> row.key }) { index, row ->
                        val focused = controller.panelFocus == index
                        when (row) {
                            is TvGroupPanelRow.PlaylistHeader -> {
                                PanelRow(
                                    focused = focused,
                                    height = 42.dp,
                                    background = if (focused) TvBlue else Color.Transparent,
                                ) {
                                    Icon(
                                        imageVector = if (row.expanded) Icons.Filled.KeyboardArrowDown
                                        else Icons.Filled.KeyboardArrowRight,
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
                                PanelRow(
                                    focused = focused,
                                    height = 36.dp,
                                    background = when {
                                        focused -> TvBlue
                                        row.isCurrent -> TvSurfaceHigh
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
                                        color = when {
                                            focused -> Color.White
                                            row.isCurrent -> Color.White
                                            else -> TvOnSurfaceVariant
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        text = row.group.count.toString(),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (focused || row.isCurrent) Color.White.copy(alpha = 0.85f)
                                        else TvOnSurfaceVariant.copy(alpha = 0.8f),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            TvPanel.MENU -> {
                val listState = rememberLazyListState()
                LaunchedEffect(controller.panelFocus) {
                    listState.animateScrollToItem(controller.panelFocus.coerceIn(0, MENU_ENTRIES.lastIndex))
                }
                Text(
                    text = "LetsTv",
                    style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp),
                    color = Color.White,
                    modifier = Modifier.padding(start = 8.dp, top = 4.dp, bottom = 10.dp),
                )
                LazyColumn(state = listState, modifier = Modifier.weight(1f)) {
                    itemsIndexed(MENU_ENTRIES) { index, entry ->
                        val focused = controller.panelFocus == index
                        PanelRow(
                            focused = focused,
                            height = 58.dp,
                            background = if (focused) TvBlue else Color.Transparent,
                            contentAlignment = Alignment.CenterVertically,
                        ) {
                            Column {
                                Text(
                                    text = entry.second,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color.White,
                                )
                                Text(
                                    text = entry.third,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (focused) Color.White.copy(alpha = 0.85f) else TvOnSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            TvPanel.PLAYLIST_SETTINGS -> {
                val listState = rememberLazyListState()
                LaunchedEffect(controller.panelFocus, controller.panelRevision) {
                    val count = PLAYLIST_SETTINGS_FIXED_ROWS + controller.panelEntries.size
                    listState.animateScrollToItem(controller.panelFocus.coerceIn(0, count - 1))
                }
                Text(
                    text = "Playlist settings",
                    style = MaterialTheme.typography.titleLarge.copy(fontSize = 18.sp),
                    color = Color.White,
                    modifier = Modifier.padding(start = 8.dp, bottom = 6.dp),
                )
                LazyColumn(state = listState, modifier = Modifier.weight(1f)) {
                    item(key = "add") {
                        val focused = controller.panelFocus == 0
                        PanelRow(
                            focused = focused,
                            height = 48.dp,
                            background = if (focused) TvBlue else Color.Transparent,
                            contentAlignment = Alignment.CenterVertically,
                        ) {
                            Column {
                                Text(
                                    text = "+ Add playlist",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color.White,
                                )
                                Text(
                                    text = "M3U · Xtream · Stalker",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (focused) Color.White.copy(alpha = 0.85f) else TvOnSurfaceVariant,
                                )
                            }
                        }
                    }
                    item(key = "refresh_all") {
                        val focused = controller.panelFocus == 1
                        PanelRow(
                            focused = focused,
                            height = 48.dp,
                            background = if (focused) TvBlue else Color.Transparent,
                            contentAlignment = Alignment.CenterVertically,
                        ) {
                            Column {
                                Text(
                                    text = if (controller.refreshingAllPlaylists) {
                                        "Refreshing all playlists…"
                                    } else {
                                        "Refresh all playlists"
                                    },
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color.White,
                                )
                                Text(
                                    text = "Re-download channels for every playlist",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (focused) Color.White.copy(alpha = 0.85f) else TvOnSurfaceVariant,
                                )
                            }
                        }
                    }
                    item(key = "playlist_order") {
                        val focused = controller.panelFocus == 2
                        PanelRow(
                            focused = focused,
                            height = 48.dp,
                            background = if (focused) TvBlue else Color.Transparent,
                            contentAlignment = Alignment.CenterVertically,
                        ) {
                            Column {
                                Text(
                                    text = "Playlist Order",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color.White,
                                )
                                Text(
                                    text = when {
                                        controller.reorderPlaylistId != null ->
                                            "Up / Down: move · OK: save · Back: cancel"
                                        controller.playlistOrderMode == PlaylistLibraryOrder.MANUAL ->
                                            "Manual order · hold OK on a playlist to move it"
                                        else -> "Alphabetically (A to Z)"
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (focused) Color.White.copy(alpha = 0.85f) else TvOnSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    itemsIndexed(controller.panelEntries, key = { _, entry -> entry.playlist.id }) { index, entry ->
                        val focused = controller.panelFocus == index + PLAYLIST_SETTINGS_FIXED_ROWS
                        val moving = controller.reorderPlaylistId == entry.playlist.id
                        val kind = when {
                            entry.playlist.isXtream -> "Xtream"
                            entry.playlist.isStalker -> "Stalker"
                            entry.playlist.isLocal -> "Local file"
                            else -> "M3U"
                        }
                        PanelRow(
                            focused = focused,
                            height = 48.dp,
                            background = when {
                                focused -> TvBlue
                                moving -> TvBlueDim
                                else -> Color.Transparent
                            },
                            contentAlignment = Alignment.CenterVertically,
                        ) {
                            Column {
                                Text(
                                    text = if (moving) "↕ ${entry.playlist.name}" else entry.playlist.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = if (entry.playlist.id == controller.playlistId) FontWeight.SemiBold else FontWeight.Normal,
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = if (moving) {
                                        "Moving · Up / Down to move · OK to save"
                                    } else {
                                        "${entry.channelCount} channels · $kind · select to modify"
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (focused || moving) Color.White.copy(alpha = 0.85f) else TvOnSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }

            else -> Unit
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = when (panel) {
                TvPanel.GROUPS -> "OK: open / expand · Hold OK: options · Left / Back: menu"
                TvPanel.MENU -> "OK: open · Left: close · Back: exit"
                TvPanel.PLAYLIST_SETTINGS -> if (controller.reorderPlaylistId != null) {
                    "Up / Down: move · OK: save order · Back: cancel"
                } else {
                    "OK: open · Hold OK: reorder (Manual) · Left / Back: menu"
                }
                else -> ""
            },
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.5.sp),
            color = TvOnSurfaceVariant.copy(alpha = 0.75f),
            modifier = Modifier.padding(horizontal = 6.dp),
        )
    }
}

@Composable
private fun PanelRow(
    focused: Boolean,
    height: Dp,
    background: Color,
    startPadding: Dp = 8.dp,
    contentAlignment: Alignment.Vertical = Alignment.CenterVertically,
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
) {
    val shape = RoundedCornerShape(7.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(height)
            .padding(vertical = 1.dp)
            .clip(shape)
            .background(background)
            .then(if (focused) Modifier.border(1.dp, Color.White.copy(alpha = 0.65f), shape) else Modifier)
            .padding(start = startPadding, end = 8.dp),
        verticalAlignment = contentAlignment,
        content = content,
    )
}

@Composable
private fun TvOverlayScrim(content: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.58f)),
        contentAlignment = Alignment.Center,
        content = { content() },
    )
}

@Composable
private fun TvOverlayCard(
    width: Dp,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    Column(
        modifier = Modifier
            .width(width)
            .clip(RoundedCornerShape(14.dp))
            .background(TvSurface)
            .border(1.dp, TvOutline, RoundedCornerShape(14.dp))
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
        content = content,
    )
}

@Composable
private fun TvOverlayRow(label: String, detail: String, focused: Boolean) {
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (focused) TvBlue else Color.Transparent)
            .then(if (focused) Modifier.border(1.dp, Color.White.copy(alpha = 0.65f), shape) else Modifier)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column {
            Text(
                text = label,
                style = MaterialTheme.typography.titleMedium,
                color = Color.White,
                fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal,
            )
            Text(
                text = detail,
                style = MaterialTheme.typography.labelMedium,
                color = if (focused) Color.White.copy(alpha = 0.85f) else TvOnSurfaceVariant,
            )
        }
    }
}

@Composable
private fun TvGroupVisibilityWindow(
    controller: TvGuideController,
    target: TvGroupVisibilityTarget,
) {
    val hidden = controller.hideGroupsHidden
    val groups = target.groups
    val visibleCount = groups.count { it !in hidden }
    val hiddenCount = groups.size - visibleCount
    val listState = rememberLazyListState()
    LaunchedEffect(controller.hideGroupsFocus, groups.size) {
        if (groups.isNotEmpty()) {
            listState.animateScrollToItem(controller.hideGroupsFocus.coerceIn(0, groups.lastIndex))
        }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.58f)),
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .width(480.dp)
                .background(Color(0xFF11151A))
                .border(1.dp, TvOutline.copy(alpha = 0.6f))
                .padding(horizontal = 18.dp, vertical = 18.dp),
        ) {
            Text(
                text = "Hide/Unhide groups",
                style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp),
                color = Color.White,
            )
            Text(
                text = target.playlistName,
                style = MaterialTheme.typography.titleMedium,
                color = TvBlue,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "$visibleCount visible · $hiddenCount hidden · tick to show, untick to hide. Saved with the playlist.",
                style = MaterialTheme.typography.labelMedium,
                color = TvOnSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            if (groups.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "This playlist has no groups.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = TvOnSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    itemsIndexed(groups, key = { _, group -> group }) { index, group ->
                        GroupVisibilityRow(
                            label = group,
                            visible = group !in hidden,
                            focused = controller.hideGroupsFocus == index,
                        )
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = "OK: tick / untick · Up / Down: move · Left / Back: close",
                style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.5.sp),
                color = TvOnSurfaceVariant.copy(alpha = 0.75f),
            )
        }
    }
}

@Composable
private fun GroupVisibilityRow(label: String, visible: Boolean, focused: Boolean) {
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(
                if (focused) TvBlue
                else if (visible) TvSurface
                else TvSurface.copy(alpha = 0.55f),
            )
            .then(if (focused) Modifier.border(2.dp, Color.White, shape) else Modifier)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val boxShape = RoundedCornerShape(5.dp)
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(boxShape)
                .background(if (visible) Color.White else Color.Transparent)
                .border(1.5.dp, if (focused || visible) Color.White else TvOnSurfaceVariant, boxShape),
            contentAlignment = Alignment.Center,
        ) {
            if (visible) {
                Text(
                    text = "✓",
                    color = TvBlue,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp),
            color = if (visible || focused) Color.White else TvOnSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = if (visible) "Visible" else "Hidden",
            style = MaterialTheme.typography.labelMedium,
            color = if (focused) Color.White.copy(alpha = 0.85f) else TvOnSurfaceVariant,
        )
    }
}

@Composable
private fun TvAssignEpgOverlay(
    controller: TvGuideController,
    channel: Channel,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val firstFocus = remember { FocusRequester() }
    val choices = remember(controller.guide) {
        controller.guide.entries
            .mapNotNull { (id, allPrograms) ->
                val programs = allPrograms.filter { it.epgSourceId != TvGuideMath.DUMMY_EPG_SOURCE }
                if (programs.isEmpty()) return@mapNotNull null
                val now = System.currentTimeMillis()
                val sample = programs.firstOrNull { it.isLiveAt(now) } ?: programs.firstOrNull()
                EpgChoice(
                    id = id,
                    sampleTitle = sample?.title,
                    sampleRange = sample?.let { "${formatClock(it.start)} – ${formatClock(it.stop)}" },
                )
            }
            .sortedBy { it.id.lowercase() }
    }
    LaunchedEffect(channel.id, choices.size) {
        runCatching { firstFocus.requestFocus() }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.86f))
            .padding(horizontal = 60.dp, vertical = 28.dp),
    ) {
        Column(Modifier.fillMaxSize()) {
            Text(
                text = "Assign EPG",
                style = MaterialTheme.typography.headlineMedium,
                color = Color.White,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Channel: ${channel.name} · current guide id: ${channel.guideKey}",
                style = MaterialTheme.typography.bodyMedium,
                color = TvOnSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "Choose any channel present in the guide linked to this playlist. The choice overrides the tvg-id and survives playlist refreshes.",
                style = MaterialTheme.typography.labelMedium,
                color = TvOnSurfaceVariant.copy(alpha = 0.8f),
            )
            Spacer(Modifier.height(12.dp))

            if (choices.isEmpty()) {
                Text(
                    text = "No EPG channels are available for this playlist. Attach an EPG source first.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TvOnSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                TvButton(text = "Close", onClick = onDismiss)
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (channel.epgOverride != null) {
                        item(key = "__clear__") {
                            TvClickableRow(
                                onClick = { scope.launch { controller.assignEpg(channel.id, null) } },
                                modifier = if (choices.isNotEmpty()) Modifier.focusRequester(firstFocus) else Modifier,
                                background = TvSurfaceHigh,
                            ) {
                                Text(
                                    text = "Clear manual assignment (use tvg-id / channel name)",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = Color.White,
                                )
                            }
                        }
                    }
                    items(choices, key = { it.id }) { choice ->
                        val isFirst = choice.id == choices.first().id && channel.epgOverride == null
                        val assigned = channel.epgOverride == choice.id ||
                            (channel.epgOverride == null && channel.tvgId == choice.id)
                        TvClickableRow(
                            onClick = { scope.launch { controller.assignEpg(channel.id, choice.id) } },
                            modifier = if (isFirst) Modifier.focusRequester(firstFocus) else Modifier,
                            selected = assigned,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = choice.id,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                choice.sampleTitle?.let { title ->
                                    Text(
                                        text = buildString {
                                            append(title)
                                            choice.sampleRange?.let { append("  ·  ").append(it) }
                                        },
                                        style = MaterialTheme.typography.labelMedium,
                                        color = TvOnSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            if (assigned) {
                                Text(
                                    text = "ASSIGNED",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = TvBlue,
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "OK: assign · Back: cancel",
                    style = MaterialTheme.typography.labelMedium,
                    color = TvOnSurfaceVariant.copy(alpha = 0.75f),
                )
            }
        }
    }
}
