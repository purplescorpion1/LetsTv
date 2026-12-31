package com.letstv.app.ui.screen

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.Program
import com.letstv.app.data.model.RecordingTask
import com.letstv.app.di.AppModule
import com.letstv.app.ui.components.ChannelLogo
import com.letstv.app.ui.components.ChannelLogoContext
import com.letstv.app.ui.components.EmptyState
import com.letstv.app.ui.components.ManualRecordDialog
import com.letstv.app.ui.components.RecordProgramDialog
import com.letstv.app.ui.components.RecordingStatusBadge
import com.letstv.app.ui.components.findActiveProgramTask
import com.letstv.app.ui.components.rememberChannelLogoContext
import com.letstv.app.ui.components.rememberRemoteBitmap
import com.letstv.app.ui.theme.TvBackground
import com.letstv.app.ui.theme.TvBlue
import com.letstv.app.ui.theme.TvOnSurfaceVariant
import com.letstv.app.ui.theme.TvSurface
import com.letstv.app.ui.theme.TvSurfaceHigh
import com.letstv.app.ui.theme.TvSurfaceHighest
import com.letstv.app.ui.util.formatClock
import com.letstv.app.ui.util.formatDay
import com.letstv.app.ui.util.formatDuration
import com.letstv.app.ui.util.formatHourLabel
import com.letstv.app.ui.util.startOfDay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val CHANNEL_COLUMN = 176.dp
private val ROW_HEIGHT = 68.dp
private val PX_PER_MINUTE = 2.6.dp
private const val SLOT_MINUTES = 30
private val NOW_LINE = Color(0xFFE3E7EE)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GuideScreen(
    playlistId: String,
    onBack: () -> Unit,
    onPlay: (String) -> Unit,
) {
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    var channels by remember { mutableStateOf<List<Channel>>(emptyList()) }
    var guide by remember { mutableStateOf<Map<String, List<Program>>>(emptyMap()) }
    var linkedEpgIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var selectedChannelId by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var guideLoading by remember { mutableStateOf(true) }
    var loadedWindowStart by remember { mutableStateOf<Long?>(null) }
    var selectedDayOffset by remember { mutableStateOf(0) }
    var userPicked by remember { mutableStateOf(false) }
    var recordProgram by remember { mutableStateOf<Pair<Channel, Program>?>(null) }
    var manualRecordChannel by remember { mutableStateOf<Channel?>(null) }
    val scope = rememberCoroutineScope()

    val epgRevision by AppModule.epg.guideRevision.collectAsState()
    val refreshingEpgIds by AppModule.epg.refreshingSourceIds.collectAsState()
    val recordings by AppModule.recordings.recordings.collectAsState()
    val logoContext = rememberChannelLogoContext(playlistId)
    val epgRefreshing = linkedEpgIds.any { it in refreshingEpgIds }

    val todayStart = startOfDay(now)
    val windowStart = remember(todayStart, selectedDayOffset) {
        MobileGuideWindow.dayStart(todayStart, selectedDayOffset)
    }
    val windowEnd = remember(todayStart, selectedDayOffset) {
        MobileGuideWindow.dayStart(todayStart, selectedDayOffset + 1)
    }
    val windowMinutes = remember(windowStart) {
        MobileGuideWindow.dayMinutes(windowStart)
    }
    val dayStarts = remember(todayStart) {
        MobileGuideWindow.DAY_OFFSETS.map { offset ->
            offset to MobileGuideWindow.dayStart(todayStart, offset)
        }
    }
    val hScroll = rememberScrollState()
    val dayScroll = rememberScrollState()
    val density = LocalDensity.current
    var viewportWidthPx by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000)
            now = System.currentTimeMillis()
        }
    }

    // Channels are a small JSON read; the guide is the slow half. Render the grid immediately and
    // let programmes arrive into it, so 700 logos never wait on a 100 MB XMLTV index.
    LaunchedEffect(playlistId) {
        val list = withContext(Dispatchers.IO) { AppModule.playlists.channels(playlistId) }
        channels = list
        if (!userPicked) {
            selectedChannelId = list.firstOrNull { ch ->
                guide[ch.guideKey]?.any { it.isLiveAt(now) } == true
            }?.id ?: selectedChannelId ?: list.firstOrNull()?.id
        } else if (selectedChannelId == null) {
            selectedChannelId = list.firstOrNull()?.id
        }
        loading = false
    }

    LaunchedEffect(playlistId, epgRevision) {
        linkedEpgIds = withContext(Dispatchers.IO) {
            AppModule.epg.sources(playlistId).map { it.id }.toSet()
        }
    }

    LaunchedEffect(playlistId, windowStart, epgRevision) {
        if (loadedWindowStart != null && loadedWindowStart != windowStart) guide = emptyMap()
        guideLoading = true
        val data = withContext(Dispatchers.IO) {
            val playlistChannels = channels.ifEmpty { AppModule.playlists.channels(playlistId) }
            val guideKeys = playlistChannels.mapTo(HashSet(playlistChannels.size)) { it.guideKey }
            val (from, to) = MobileGuideWindow.queryBounds(
                windowStart,
                windowEnd,
                System.currentTimeMillis(),
            )
            if (from >= to) {
                emptyMap()
            } else {
                AppModule.epg.guideForChannels(playlistId, from, to, guideKeys)
            }
        }
        guide = data
        loadedWindowStart = windowStart
        if (!userPicked) {
            selectedChannelId = channels.firstOrNull { ch ->
                data[ch.guideKey]?.any { it.isLiveAt(now) } == true
            }?.id ?: selectedChannelId
        }
        guideLoading = false
    }

    // Today opens scrolled to the live position; past/future days start at their first hour.
    LaunchedEffect(windowStart, viewportWidthPx) {
        if (viewportWidthPx <= 0) return@LaunchedEffect
        val pxPerMinute = with(density) { PX_PER_MINUTE.toPx() }
        val raw = if (now in windowStart until windowEnd) {
            val minute = ((now - windowStart) / 60_000L).toFloat()
            (minute * pxPerMinute - viewportWidthPx * 0.15f).toInt().coerceAtLeast(0)
        } else {
            0
        }
        withFrameNanos { }
        hScroll.scrollTo(raw.coerceIn(0, hScroll.maxValue))
    }

    val selectedChannel = channels.firstOrNull { it.id == selectedChannelId }
    val selectedPrograms = selectedChannel?.let { guide[it.guideKey] }.orEmpty()
    val heroProgram = selectedPrograms.firstOrNull { it.isLiveAt(now) }
        ?: selectedPrograms.firstOrNull { it.start > now }
        ?: selectedPrograms.lastOrNull()

    Scaffold(
        containerColor = TvBackground,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Guide")
                        Text(
                            text = buildString {
                                append("${channels.size} channels")
                                when {
                                    epgRefreshing -> append(" · updating guide…")
                                    guideLoading -> append(" · loading guide…")
                                    else -> append(
                                        " · ${guide.values.sumOf { it.size }} programmes · hold a programme to record",
                                    )
                                }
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
        if (channels.isEmpty()) {
            EmptyState(
                title = "No channels",
                message = "Add a playlist first, then attach an XMLTV source for guide data.",
                modifier = Modifier.fillMaxSize().padding(padding),
            )
            return@Scaffold
        }

        Column(Modifier.fillMaxSize().padding(padding)) {
            HeroPanel(
                channel = selectedChannel,
                program = heroProgram,
                now = now,
                recordingTask = if (selectedChannel != null && heroProgram != null) {
                    findActiveProgramTask(recordings, playlistId, selectedChannel, heroProgram)
                } else null,
                logoUrls = selectedChannel?.let { logoContext.resolve(it) }.orEmpty(),
                cacheOwner = playlistId,
                onPlay = { selectedChannel?.let { onPlay(it.id) } },
                onToggleFavorite = {
                    val target = selectedChannel ?: return@HeroPanel
                    val next = !target.favorite
                    channels = channels.map { if (it.id == target.id) it.copy(favorite = next) else it }
                    scope.launch {
                        val saved = runCatching {
                            withContext(Dispatchers.IO) {
                                AppModule.playlists.setFavorite(playlistId, target.id, next)
                            }
                        }.isSuccess
                        if (!saved) {
                            channels = channels.map {
                                if (it.id == target.id) it.copy(favorite = !next) else it
                            }
                        }
                    }
                },
                onLongPressProgram = {
                    val channel = selectedChannel
                    val program = heroProgram
                    if (channel != null && program != null) recordProgram = channel to program
                },
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp)
                    .horizontalScroll(dayScroll)
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                dayStarts.forEach { (offset, dayStart) ->
                    val selected = offset == selectedDayOffset
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (selected) TvBlue else TvSurface)
                            .clickable { selectedDayOffset = offset }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(
                            text = if (offset == 0) "Today" else formatDay(dayStart),
                            style = MaterialTheme.typography.labelMedium,
                            color = if (selected) Color.White
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                            maxLines = 1,
                        )
                    }
                }
            }

            // Ruler: date/clock pinned to the channel column, half-hour marks scroll with the grid.
            Row(Modifier.fillMaxWidth().height(38.dp)) {
                Box(
                    Modifier.width(CHANNEL_COLUMN).fillMaxHeight().padding(start = 14.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Text(
                        text = "${formatDay(now)} · ${formatClock(now)}",
                        style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.sp),
                        fontWeight = FontWeight.Bold,
                        color = TvBlue,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Box(
                    Modifier
                        .fillMaxHeight()
                        .onSizeChanged { viewportWidthPx = it.width }
                        .horizontalScroll(hScroll)
                        .width(totalGridWidth(windowMinutes)),
                ) {
                    for (minuteOffset in 0 until windowMinutes step SLOT_MINUTES) {
                        Text(
                            text = formatHourLabel(windowStart + minuteOffset * 60_000L),
                            style = MaterialTheme.typography.labelMedium,
                            color = TvOnSurfaceVariant,
                            modifier = Modifier
                                .offset(x = PX_PER_MINUTE * minuteOffset)
                                .padding(start = 8.dp),
                        )
                    }
                    nowMarker(
                        now = now,
                        windowStart = windowStart,
                        windowMinutes = windowMinutes,
                        showDot = true,
                    )
                }
            }

            LazyColumn(Modifier.fillMaxSize()) {
                items(channels, key = { it.id }) { channel ->
                    GuideRow(
                        playlistId = playlistId,
                        channel = channel,
                        programs = guide[channel.guideKey].orEmpty(),
                        recordings = recordings,
                        windowStart = windowStart,
                        windowMinutes = windowMinutes,
                        now = now,
                        selected = channel.id == selectedChannelId,
                        scrollState = hScroll,
                        logoContext = logoContext,
                        onSelect = {
                            userPicked = true
                            selectedChannelId = channel.id
                        },
                        onPlay = { onPlay(channel.id) },
                        onLongPressProgram = { program -> recordProgram = channel to program },
                    )
                }
            }
        }
    }

    recordProgram?.let { (channel, program) ->
        RecordProgramDialog(
            playlistId = playlistId,
            channel = channel,
            program = program,
            onDismiss = { recordProgram = null },
            onManualRecord = {
                recordProgram = null
                manualRecordChannel = channel
            },
        )
    }

    manualRecordChannel?.let { channel ->
        ManualRecordDialog(
            playlistId = playlistId,
            channel = channel,
            onDismiss = { manualRecordChannel = null },
        )
    }
}

private fun totalGridWidth(windowMinutes: Int): Dp = PX_PER_MINUTE * windowMinutes

/** Thin vertical "now" rule; the dot only renders once, under the ruler. */
@Composable
private fun nowMarker(now: Long, windowStart: Long, windowMinutes: Int, showDot: Boolean) {
    val minutes = ((now - windowStart) / 60_000L).toInt()
    if (minutes !in 0..windowMinutes) return
    val x = PX_PER_MINUTE * minutes
    if (showDot) {
        Box(
            Modifier
                .offset(x = x - 3.dp, y = 8.dp)
                .size(6.dp)
                .clip(CircleShape)
                .background(NOW_LINE),
        )
    }
    Box(
        Modifier
            .offset(x = x)
            .width(1.dp)
            .fillMaxHeight()
            .background(NOW_LINE.copy(alpha = 0.55f)),
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HeroPanel(
    channel: Channel?,
    program: Program?,
    now: Long,
    recordingTask: RecordingTask?,
    logoUrls: List<String>,
    cacheOwner: String?,
    onPlay: () -> Unit,
    onToggleFavorite: () -> Unit,
    onLongPressProgram: () -> Unit,
) {
    val artUrl = program?.icon ?: logoUrls.getOrNull(0) ?: channel?.logoUrl
    val artFallback = if (program?.icon != null) null else logoUrls.getOrNull(1)
    val bitmap = rememberRemoteBitmap(artUrl, artFallback, cacheOwner)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onPlay, onLongClick = onLongPressProgram)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            Modifier
                .width(140.dp)
                .height(80.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(TvSurfaceHigh),
        ) {
            val art = bitmap
            if (art != null) {
                val programmeArt = program?.icon != null
                Image(
                    bitmap = art.asImageBitmap(),
                    contentDescription = program?.title ?: channel?.name,
                    contentScale = if (programmeArt) ContentScale.Crop else ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .then(if (programmeArt) Modifier else Modifier.padding(6.dp)),
                )
            } else {
                Box(
                    Modifier.fillMaxSize().background(
                        Brush.linearGradient(listOf(TvSurfaceHighest, TvSurface)),
                    ),
                )
            }
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0f to Color.Black.copy(alpha = 0.55f),
                            0.55f to Color.Transparent,
                        ),
                    ),
            )
            Text(
                text = channel?.name.orEmpty(),
                style = MaterialTheme.typography.labelMedium,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.align(Alignment.TopStart).padding(7.dp),
            )
        }

        Spacer(Modifier.width(12.dp))

        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.Top) {
                Text(
                    text = program?.title ?: "No guide data",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                RecordingStatusBadge(
                    task = recordingTask,
                    modifier = Modifier.padding(top = 6.dp),
                    scheduledTint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                IconButton(
                    onClick = onToggleFavorite,
                    modifier = Modifier.size(28.dp),
                ) {
                    val fav = channel?.favorite == true
                    Icon(
                        imageVector = if (fav) Icons.Filled.Star else Icons.Outlined.StarBorder,
                        contentDescription = if (fav) "Remove favourite" else "Add favourite",
                        tint = if (fav) MaterialTheme.colorScheme.secondary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            if (program != null) {
                Spacer(Modifier.height(3.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "${formatClock(program.start)} – ${formatClock(program.stop)}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Box(
                        Modifier
                            .padding(horizontal = 8.dp)
                            .width(16.dp)
                            .height(1.dp)
                            .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)),
                    )
                    Text(
                        text = formatDuration(program.durationMinutes),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    text = buildString {
                        append(channel?.name.orEmpty())
                        channel?.groupTitle?.takeIf { it.isNotBlank() }?.let { append("  •  ").append(it) }
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                program.description?.takeIf { it.isNotBlank() }?.let { description ->
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = description,
                        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 11.5.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Attach an EPG source to see what's on now.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GuideRow(
    playlistId: String,
    channel: Channel,
    programs: List<Program>,
    recordings: List<RecordingTask>,
    windowStart: Long,
    windowMinutes: Int,
    now: Long,
    selected: Boolean,
    scrollState: androidx.compose.foundation.ScrollState,
    logoContext: ChannelLogoContext,
    onSelect: () -> Unit,
    onPlay: () -> Unit,
    onLongPressProgram: (Program) -> Unit,
) {
    val logoUrls = logoContext.resolve(channel)
    Row(Modifier.fillMaxWidth().height(ROW_HEIGHT)) {
        Row(
            modifier = Modifier
                .width(CHANNEL_COLUMN)
                .fillMaxHeight()
                .background(if (selected) TvSurfaceHigh else Color.Transparent)
                .clickable(onClick = onSelect)
                .padding(start = 8.dp, end = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = channel.channelNumber.toString(),
                style = MaterialTheme.typography.labelMedium,
                color = TvOnSurfaceVariant,
                modifier = Modifier.width(20.dp),
            )
            ChannelLogo(
                url = logoUrls.getOrNull(0),
                fallbackUrl = logoUrls.getOrNull(1),
                label = channel.name,
                size = 44.dp,
                cacheOwner = playlistId,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = channel.name,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 12.5.sp),
                color = if (selected) Color.White else MaterialTheme.colorScheme.onSurface,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (selected) {
                Icon(
                    imageVector = Icons.Filled.PlayArrow,
                    contentDescription = null,
                    tint = TvBlue,
                    modifier = Modifier.size(16.dp),
                )
            }
        }

        Box(
            Modifier
                .fillMaxHeight()
                .horizontalScroll(scrollState)
                .width(totalGridWidth(windowMinutes))
                .clip(RoundedCornerShape(0.dp)),
        ) {
            if (programs.isEmpty()) {
                Text(
                    text = "No guide data",
                    style = MaterialTheme.typography.labelMedium,
                    color = TvOnSurfaceVariant,
                    modifier = Modifier.padding(start = 10.dp, top = 20.dp),
                )
            }

            programs.forEach { program ->
                val startMinutes = ((program.start - windowStart) / 60_000L).toInt()
                val endMinutes = ((program.stop - windowStart) / 60_000L).toInt()
                val visibleStart = startMinutes.coerceAtLeast(0)
                val visibleEnd = endMinutes.coerceAtMost(windowMinutes)
                if (visibleEnd <= visibleStart) return@forEach

                val live = program.isLiveAt(now)
                val left = PX_PER_MINUTE * visibleStart + 2.dp
                val width = (PX_PER_MINUTE * (visibleEnd - visibleStart) - 4.dp).coerceAtLeast(24.dp)

                Box(
                    Modifier
                        .offset(x = left, y = 4.dp)
                        .width(width)
                        .height(ROW_HEIGHT - 8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(
                            when {
                                live && selected -> TvBlue
                                live -> TvSurfaceHigh
                                else -> TvSurface
                            },
                        )
                        .combinedClickable(
                            onClick = onPlay,
                            onLongClick = { onLongPressProgram(program) },
                        )
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    val recordingTask = findActiveProgramTask(recordings, playlistId, channel, program)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = program.title,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (live) Color.White else MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (recordingTask != null) {
                            Spacer(Modifier.width(4.dp))
                            RecordingStatusBadge(
                                task = recordingTask,
                                scheduledTint = if (live) Color.White.copy(alpha = 0.85f)
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            nowMarker(
                now = now,
                windowStart = windowStart,
                windowMinutes = windowMinutes,
                showDot = false,
            )
        }
    }
}