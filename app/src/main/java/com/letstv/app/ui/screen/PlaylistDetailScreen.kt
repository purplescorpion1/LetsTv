package com.letstv.app.ui.screen

import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.Playlist
import com.letstv.app.data.model.Program
import com.letstv.app.data.model.RecordingStatus
import com.letstv.app.data.model.RecordingTask
import com.letstv.app.di.AppModule
import com.letstv.app.ui.components.ChannelLogo
import com.letstv.app.ui.components.EmptyState
import com.letstv.app.ui.components.GroupChips
import com.letstv.app.ui.components.LiveBadge
import com.letstv.app.ui.components.ManualRecordDialog
import com.letstv.app.ui.components.RecordProgramDialog
import com.letstv.app.ui.components.RecordingStatusBadge
import com.letstv.app.ui.components.findActiveManualTask
import com.letstv.app.ui.components.findActiveProgramTask
import com.letstv.app.ui.components.rememberChannelLogoContext
import com.letstv.app.ui.theme.TvBackground
import com.letstv.app.ui.theme.TvBlue
import com.letstv.app.ui.theme.TvGreen
import com.letstv.app.ui.theme.TvLive
import com.letstv.app.ui.theme.TvSurface
import com.letstv.app.ui.util.formatDay
import com.letstv.app.ui.util.formatRange
import com.letstv.app.ui.util.formatRangeTerse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun PlaylistDetailScreen(
    playlistId: String,
    onBack: () -> Unit,
    onPlay: (String) -> Unit,
    onGuide: () -> Unit,
    onEpgSources: () -> Unit,
) {
    val scope = rememberCoroutineScope()

    var playlistName by remember { mutableStateOf("") }
    var playlistUrl by remember { mutableStateOf("") }
    var channels by remember { mutableStateOf<List<Channel>>(emptyList()) }
    var allGroups by remember { mutableStateOf<List<String>>(emptyList()) }
    var hiddenGroups by remember { mutableStateOf<Set<String>>(emptySet()) }
    var guideWindow by remember { mutableStateOf<Map<String, List<Program>>>(emptyMap()) }
    var epgCount by remember { mutableStateOf(0) }
    var linkedEpgIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var loading by remember { mutableStateOf(true) }
    var refreshing by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var selectedGroup by remember { mutableStateOf<String?>(null) }
    var menuOpen by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var settingsPlaylist by remember { mutableStateOf<Playlist?>(null) }
    var groupToHide by remember { mutableStateOf<String?>(null) }
    var settingsRevision by remember { mutableStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var reloadToken by remember { mutableStateOf(0) }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    var dayChannel by remember { mutableStateOf<Channel?>(null) }
    var recordProgram by remember { mutableStateOf<Pair<Channel, Program>?>(null) }
    var manualRecordChannel by remember { mutableStateOf<Channel?>(null) }
    var autoRefreshRequested by rememberSaveable(playlistId) { mutableStateOf(false) }

    val epgRevision by AppModule.epg.guideRevision.collectAsState()
    val refreshingEpgIds by AppModule.epg.refreshingSourceIds.collectAsState()
    val logoContext = rememberChannelLogoContext(playlistId)
    val epgRefreshing = linkedEpgIds.any { it in refreshingEpgIds }
    var loadedEpgRevision by remember { mutableStateOf(epgRevision) }

    // Now/next labels must roll over while the screen is open; the guide data itself reloads
    // whenever an EPG refresh finishes or the user changes linked EPG sources.
    LaunchedEffect(Unit) {
        while (true) {
            delay(60_000)
            now = System.currentTimeMillis()
        }
    }

    LaunchedEffect(playlistId, reloadToken) {
        loading = true
        val requestAutoRefresh = !autoRefreshRequested
        withContext(Dispatchers.IO) {
            val playlist = AppModule.playlists.playlist(playlistId)
            val storedChannels = AppModule.playlists.storedChannels(playlistId)
            val list = AppModule.playlists.orderedChannels(playlistId, storedChannels)
            val groupNames = AppModule.playlists.groupsFromChannels(playlistId, storedChannels)
            val anchor = System.currentTimeMillis()
            val guideKeys = list.mapTo(HashSet(list.size)) { it.guideKey }
            val window = AppModule.epg.guideForChannels(
                playlistId,
                anchor - 3 * 60 * 60_000L,
                anchor + 6 * 60 * 60_000L,
                guideKeys,
            )
            val sources = AppModule.epg.sources(playlistId)
            if (requestAutoRefresh) {
                // Reuse the channels/window just loaded instead of scanning both files again.
                AppModule.epg.autoRefreshIfNeeded(
                    playlistId = playlistId,
                    preloadedChannels = list,
                    preloadedGuideWindow = window,
                )
            }

            withContext(Dispatchers.Main) {
                playlistName = playlist?.name ?: "Playlist"
                playlistUrl = playlist?.url.orEmpty()
                channels = list
                allGroups = groupNames
                hiddenGroups = playlist?.hiddenGroups.orEmpty()
                guideWindow = window
                now = anchor
                epgCount = sources.size
                linkedEpgIds = sources.map { it.id }.toSet()
                loadedEpgRevision = epgRevision
                if (requestAutoRefresh) autoRefreshRequested = true
                loading = false
            }
        }
    }

    // Playlist settings (display order, hidden groups) changed; reload the list without the
    // full-screen spinner so the dialog stays smooth while toggles apply.
    LaunchedEffect(settingsRevision) {
        if (settingsRevision == 0) return@LaunchedEffect
        val (hidden, list, groupNames) = withContext(Dispatchers.IO) {
            val playlist = AppModule.playlists.playlist(playlistId)
            val storedChannels = AppModule.playlists.storedChannels(playlistId)
            val channelList = AppModule.playlists.orderedChannels(playlistId, storedChannels)
            val groups = AppModule.playlists.groupsFromChannels(playlistId, storedChannels)
            Triple(playlist?.hiddenGroups.orEmpty(), channelList, groups)
        }
        hiddenGroups = hidden
        channels = list
        allGroups = groupNames
        val selected = selectedGroup
        if (selected != null && selected in hidden) selectedGroup = null
    }

    LaunchedEffect(playlistId, epgRevision) {
        if (epgRevision == loadedEpgRevision) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            val anchor = System.currentTimeMillis()
            val guideKeys = channels.ifEmpty { AppModule.playlists.storedChannels(playlistId) }
                .mapTo(HashSet()) { it.guideKey }
            val window = AppModule.epg.guideForChannels(
                playlistId,
                anchor - 3 * 60 * 60_000L,
                anchor + 6 * 60 * 60_000L,
                guideKeys,
            )
            val sources = AppModule.epg.sources(playlistId)

            withContext(Dispatchers.Main) {
                guideWindow = window
                now = anchor
                epgCount = sources.size
                linkedEpgIds = sources.map { it.id }.toSet()
                loadedEpgRevision = epgRevision
            }
        }
    }

    val visibleGroups = remember(allGroups, hiddenGroups) {
        allGroups.filterNot { it in hiddenGroups }
    }

    val visible = remember(channels, query, selectedGroup, hiddenGroups) {
        channels.asSequence()
            .filter { channel ->
                val group = channel.groupTitle
                if (group != null && group in hiddenGroups) {
                    false
                } else {
                    val groupOk = when (selectedGroup) {
                        null -> true
                        "__fav__" -> channel.favorite
                        else -> channel.groupTitle == selectedGroup
                    }
                    val queryOk = query.isBlank() ||
                        channel.name.contains(query, ignoreCase = true) ||
                        channel.groupTitle?.contains(query, ignoreCase = true) == true
                    groupOk && queryOk
                }
            }
            .toList()
    }

    Scaffold(
        containerColor = TvBackground,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(playlistName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            text = buildString {
                                append("${channels.size} channels · $epgCount EPG")
                                if (epgRefreshing) append(" · updating EPG…")
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    if (refreshing) {
                        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        }
                    } else {
                        IconButton(onClick = {
                            refreshing = true
                            scope.launch {
                                runCatching { AppModule.playlists.refresh(playlistId) }
                                    .onFailure { error = it.message ?: "Refresh failed" }
                                refreshing = false
                                reloadToken++
                            }
                        }) {
                            Icon(Icons.Filled.Refresh, contentDescription = "Refresh channels")
                        }
                    }
                    Box {
                        IconButton(onClick = { menuOpen = true }) {
                            Icon(Icons.Filled.MoreVert, contentDescription = "More")
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text("EPG sources") },
                                onClick = { menuOpen = false; onEpgSources() },
                            )
                            DropdownMenuItem(
                                text = { Text("Playlist settings") },
                                leadingIcon = { Icon(Icons.Filled.Settings, contentDescription = null) },
                                onClick = {
                                    menuOpen = false
                                    settingsPlaylist = AppModule.playlists.playlist(playlistId)
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Delete playlist", color = MaterialTheme.colorScheme.error) },
                                onClick = { menuOpen = false; confirmDelete = true },
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = TvBackground),
            )
        },
    ) { padding ->
        if (loading) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            return@Scaffold
        }

        Column(Modifier.fillMaxSize().padding(padding)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(onClick = onGuide, modifier = Modifier.weight(1f)) {
                    Text("Guide")
                }
                OutlinedButton(onClick = onEpgSources, modifier = Modifier.weight(1f)) {
                    Text("EPG · $epgCount")
                }
            }

            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Search channels") },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            )

            Spacer(Modifier.height(6.dp))
            GroupChips(
                groups = visibleGroups,
                selected = selectedGroup,
                onSelected = { selectedGroup = it },
                onGroupLongPress = { group -> groupToHide = group },
            )
            Spacer(Modifier.height(6.dp))

            if (visible.isEmpty()) {
                EmptyState(
                    title = "No channels",
                    message = when {
                        channels.isEmpty() ->
                            "This playlist returned no channels. Use the refresh button in the top bar or check the subscription."
                        hiddenGroups.isNotEmpty() && query.isBlank() && selectedGroup == null ->
                            "All channels are in hidden groups. Show them again from Playlist settings → Hide/unhide groups."
                        else -> "Nothing matches that filter."
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(
                        start = 8.dp, end = 8.dp, top = 4.dp, bottom = 24.dp,
                    ),
                ) {
                    items(visible, key = { it.id }) { channel ->
                        val programs = guideWindow[channel.guideKey].orEmpty()
                        val nowPlaying = programs.firstOrNull { it.isLiveAt(now) }
                        val nextPlaying = programs.firstOrNull {
                            it.start >= (nowPlaying?.stop ?: now) && it.start > now
                        } ?: programs.firstOrNull { it.start > now }
                        ChannelRow(
                            channel = channel,
                            nowPlaying = nowPlaying,
                            nextPlaying = nextPlaying,
                            logoUrls = logoContext.resolve(channel),
                            cacheOwner = playlistId,
                            onClick = { onPlay(channel.id) },
                            onLongClick = { dayChannel = channel },
                            onToggleFavorite = {
                                val next = !channel.favorite
                                channels = channels.map {
                                    if (it.id == channel.id) it.copy(favorite = next) else it
                                }
                                scope.launch {
                                    val saved = runCatching {
                                        withContext(Dispatchers.IO) {
                                            AppModule.playlists.setFavorite(playlistId, channel.id, next)
                                        }
                                    }.isSuccess
                                    if (!saved) {
                                        // Restore the previous star when the write failed.
                                        channels = channels.map {
                                            if (it.id == channel.id) it.copy(favorite = !next) else it
                                        }
                                        error = "Couldn't update favourites"
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete playlist?") },
            text = { Text("$playlistName and its channels will be removed. Guides shared with other playlists stay in the library.") },
            confirmButton = {
                TextButton(onClick = {
                    AppModule.playlists.delete(playlistId)
                    confirmDelete = false
                    onBack()
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }

    dayChannel?.let { target ->
        ModalBottomSheet(
            onDismissRequest = { dayChannel = null },
            containerColor = TvSurface,
        ) {
            DayGuideSheet(
                playlistId = playlistId,
                channel = target,
                onLongPressProgram = { program ->
                    recordProgram = target to program
                    dayChannel = null
                },
                onManualRecord = { manualRecordChannel = target },
            )
        }
    }

    recordProgram?.let { (channel, program) ->
        RecordProgramDialog(
            playlistId = playlistId,
            channel = channel,
            program = program,
            onDismiss = { recordProgram = null },
        )
    }

    manualRecordChannel?.let { channel ->
        ManualRecordDialog(
            playlistId = playlistId,
            channel = channel,
            onDismiss = { manualRecordChannel = null },
        )
    }

    settingsPlaylist?.let { target ->
        PlaylistSettingsDialog(
            playlist = target,
            onDismiss = { settingsPlaylist = null },
            onChanged = { settingsRevision++ },
        )
    }

    groupToHide?.let { group ->
        AlertDialog(
            onDismissRequest = { groupToHide = null },
            title = { Text("Hide group") },
            text = {
                Text(
                    "\"$group\" will be hidden from the channel list. You can show it again in " +
                        "Playlist settings → Hide/unhide groups.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    AppModule.playlists.setGroupHidden(playlistId, group, hidden = true)
                    hiddenGroups = hiddenGroups + group
                    if (selectedGroup == group) selectedGroup = null
                    groupToHide = null
                }) { Text("Hide") }
            },
            dismissButton = {
                TextButton(onClick = { groupToHide = null }) { Text("Cancel") }
            },
        )
    }

    error?.let {
        AlertDialog(
            onDismissRequest = { error = null },
            title = { Text("Something went wrong") },
            text = { Text(it) },
            confirmButton = { TextButton(onClick = { error = null }) { Text("OK") } },
        )
    }
}

/**
 * Channel guide sheet: today's already-aired programmes plus the next 7 days. Loaded only when
 * the sheet opens, with the window fixed for that open so the list does not shift under a tap.
 */
@Composable
private fun DayGuideSheet(
    playlistId: String,
    channel: Channel,
    onLongPressProgram: (Program) -> Unit,
    onManualRecord: () -> Unit,
) {
    val context = LocalContext.current
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    val (windowStart, windowEnd) = remember { MobileGuideWindow.popupBounds(now) }
    val epgRevision by AppModule.epg.guideRevision.collectAsState()
    val recordings by AppModule.recordings.recordings.collectAsState()
    val activeManual = remember(recordings, playlistId, channel.id) {
        findActiveManualTask(recordings, playlistId, channel)
    }
    var programs by remember(channel.id) { mutableStateOf<List<Program>?>(null) }

    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000)
            now = System.currentTimeMillis()
        }
    }

    LaunchedEffect(channel.id, epgRevision) {
        programs = withContext(Dispatchers.IO) {
            AppModule.epg.guideForChannels(
                playlistId,
                windowStart,
                windowEnd,
                setOf(channel.guideKey),
            )[channel.guideKey].orEmpty()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .padding(bottom = 24.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = channel.name,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "Today through ${formatDay(windowEnd)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(
                onClick = {
                    if (activeManual != null) {
                        val wasRecording = activeManual.status == RecordingStatus.RECORDING
                        AppModule.recordings.stop(activeManual.id)
                        Toast.makeText(
                            context,
                            if (wasRecording) "Recording stopped — the file is kept." else "Scheduled recording cancelled.",
                            Toast.LENGTH_SHORT,
                        ).show()
                    } else {
                        onManualRecord()
                    }
                },
            ) {
                Text(
                    text = if (activeManual != null) "Stop recording" else "Manual record",
                    color = if (activeManual != null) MaterialTheme.colorScheme.error else TvBlue,
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = "Tap a programme to record it or stop its recording.",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))

        val loaded = programs
        val shown = loaded?.let { MobileGuideWindow.popupPrograms(it, now) }.orEmpty()
        val todayKey = MobileGuideWindow.dayKey(now)
        when {
            loaded == null -> Box(
                Modifier.fillMaxWidth().height(120.dp),
                contentAlignment = Alignment.Center,
            ) { CircularProgressIndicator() }

            shown.isEmpty() -> Text(
                text = "No guide data for this channel in the next 7 days.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    itemsIndexed(shown) { index, program ->
                        val day = MobileGuideWindow.dayKey(program.start)
                        val previousDay = if (index == 0) {
                            null
                        } else {
                            MobileGuideWindow.dayKey(shown[index - 1].start)
                        }
                        Column {
                            if (day != previousDay) {
                                // Day boundary: a divider, then the date header for the new day.
                                if (previousDay != null) {
                                    HorizontalDivider(
                                        modifier = Modifier.padding(top = 10.dp, bottom = 2.dp),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.25f),
                                    )
                                }
                                Text(
                                    text = if (day == todayKey) {
                                        "Today · ${formatDay(program.start)}"
                                    } else {
                                        formatDay(program.start)
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = TvBlue,
                                    modifier = Modifier.padding(
                                        start = 10.dp,
                                        end = 10.dp,
                                        top = if (previousDay == null) 4.dp else 8.dp,
                                        bottom = 4.dp,
                                    ),
                                )
                            }
                            DayProgramRow(
                                program = program,
                                live = program.isLiveAt(now),
                                recordingTask = findActiveProgramTask(recordings, playlistId, channel, program),
                                onClick = { onLongPressProgram(program) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DayProgramRow(
    program: Program,
    live: Boolean,
    recordingTask: RecordingTask?,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            // Tap and long-press both open the record dialog so the row never looks inert.
            .combinedClickable(onClick = onClick, onLongClick = onClick)
            .background(if (live) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f) else Color.Transparent)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = formatRange(program.start, program.stop),
            style = MaterialTheme.typography.labelMedium,
            color = if (live) TvGreen else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(116.dp),
            maxLines = 1,
        )
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = program.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (live) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (live) Color.White else MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (recordingTask != null) {
                    Spacer(Modifier.width(5.dp))
                    RecordingStatusBadge(
                        task = recordingTask,
                        scheduledTint = if (live) Color.White.copy(alpha = 0.85f)
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            program.description?.takeIf { it.isNotBlank() }?.let { description ->
                Spacer(Modifier.height(2.dp))
                Text(
                    text = description,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (live) {
            Spacer(Modifier.width(8.dp))
            LiveBadge()
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChannelRow(
    channel: Channel,
    nowPlaying: Program?,
    nextPlaying: Program?,
    logoUrls: List<String>,
    cacheOwner: String?,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onToggleFavorite: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 8.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = channel.channelNumber.toString(),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(22.dp),
        )

        ChannelLogo(
            url = logoUrls.getOrNull(0),
            fallbackUrl = logoUrls.getOrNull(1),
            label = channel.name,
            size = 56.dp,
            cacheOwner = cacheOwner,
        )

        Spacer(Modifier.width(8.dp))

        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = channel.name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (nowPlaying != null) {
                    Spacer(Modifier.width(6.dp))
                    LiveBadge()
                }
                IconButton(onClick = onToggleFavorite, modifier = Modifier.size(30.dp)) {
                    Icon(
                        imageVector = if (channel.favorite) Icons.Filled.Star else Icons.Outlined.StarBorder,
                        contentDescription = if (channel.favorite) "Remove favourite" else "Add favourite",
                        tint = if (channel.favorite) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            if (nowPlaying != null) {
                EpgLine(label = "Now", program = nowPlaying, highlight = true)
                nextPlaying?.let { EpgLine(label = "Next", program = it, highlight = false) }
            } else {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = channel.groupTitle.orEmpty().ifBlank { "No guide data" },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun EpgLine(label: String, program: Program, highlight: Boolean) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(top = 2.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (highlight) TvLive else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
            modifier = Modifier.width(26.dp),
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text = program.title,
            style = MaterialTheme.typography.bodyMedium,
            color = if (highlight) TvGreen else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text = formatRangeTerse(program.start, program.stop),
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
            maxLines = 1,
            modifier = Modifier.width(64.dp),
        )
    }
}
