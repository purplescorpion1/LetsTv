package com.letstv.app.ui.tv

import android.content.Intent
import android.net.Uri
import android.provider.Settings as AndroidSettings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.letstv.app.BuildConfig
import com.letstv.app.data.local.AppStorage
import com.letstv.app.data.local.BackupPayload
import com.letstv.app.data.local.RecordingPreferences
import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.EpgSource
import com.letstv.app.data.model.Playlist
import com.letstv.app.data.model.RecordingStatus
import com.letstv.app.data.model.RecordingTask
import com.letstv.app.data.recording.ExactAlarmAccess
import com.letstv.app.data.recording.RecordingStorage
import com.letstv.app.data.recording.exactAlarmAccess
import com.letstv.app.data.remote.XtreamCodes
import com.letstv.app.di.AppModule
import com.letstv.app.ui.components.AboutAppInfo
import com.letstv.app.ui.components.ChannelLogo
import com.letstv.app.ui.components.playRecording
import com.letstv.app.ui.components.rememberChannelLogoContexts
import com.letstv.app.ui.components.resolveFor
import com.letstv.app.ui.screen.formatBytes
import com.letstv.app.ui.theme.TvBackground
import com.letstv.app.ui.theme.TvGreen
import com.letstv.app.ui.theme.TvOnSurfaceVariant
import com.letstv.app.ui.theme.TvSurface
import com.letstv.app.ui.util.formatAgo
import com.letstv.app.ui.util.formatDay
import com.letstv.app.ui.util.formatRangeCompact
import com.letstv.app.ui.util.formatRefreshTime
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ---------------------------------------------------------------------------------------------
// VOD
// ---------------------------------------------------------------------------------------------

private data class TvVodItem(
    val playlistId: String,
    val playlistName: String,
    val channel: Channel,
)

@Composable
fun TvVodScreen(
    playback: TvPlaybackController,
    activePlaylistId: String?,
    onBack: () -> Unit,
    onPlayChannel: (String, Channel) -> Unit,
) {
    val initialFocus = remember { FocusRequester() }
    var items by remember { mutableStateOf<List<TvVodItem>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var focused by remember { mutableStateOf<TvVodItem?>(null) }
    val logoContexts = rememberChannelLogoContexts(items.map { it.playlistId }.distinct())

    LaunchedEffect(activePlaylistId) {
        loading = true
        items = withContext(Dispatchers.IO) {
            AppModule.playlists.playlists().flatMap { playlist ->
                AppTvGuideCache.loadPlaylist(playlist).orderedAllChannels
                    .filter { TvGuideMath.isVodChannel(it) }
                    .map { channel -> TvVodItem(playlist.id, playlist.name, channel) }
            }
        }
        focused = items.firstOrNull()
        loading = false
    }

    LaunchedEffect(items) {
        if (items.isNotEmpty()) runCatching { initialFocus.requestFocus() }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(TvBackground)
            .padding(horizontal = 26.dp, vertical = 18.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = "VOD",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "${items.size} on-demand title${if (items.size == 1) "" else "s"} · movies and progressive streams across every playlist",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TvOnSurfaceVariant,
                )
            }
            TvButton(text = "Back", onClick = onBack, primary = false)
        }
        Spacer(Modifier.height(12.dp))

        if (loading) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            return@Column
        }
        if (items.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = "No VOD content found. Channels with an .mp4 stream URL or a VOD tag in the playlist appear here.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TvOnSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
            return@Column
        }

        Row(Modifier.fillMaxSize()) {
            LazyColumn(
                modifier = Modifier.width(430.dp).fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(items, key = { "${it.playlistId}:${it.channel.id}" }) { item ->
                    val selected = playback.channel?.id == item.channel.id &&
                        playback.playlistId == item.playlistId
                    TvClickableRow(
                        onClick = { onPlayChannel(item.playlistId, item.channel) },
                        modifier = Modifier.onFocusChanged { state ->
                            if (state.isFocused) focused = item
                        },
                        selected = selected,
                    ) {
                        val logoUrls = logoContexts.resolveFor(
                            playlistId = item.playlistId,
                            playlistLogo = item.channel.logoUrl,
                            guideKey = item.channel.guideKey,
                        )
                        ChannelLogo(
                            url = logoUrls.getOrNull(0),
                            fallbackUrl = logoUrls.getOrNull(1),
                            label = item.channel.name,
                            size = 42.dp,
                            cacheOwner = item.playlistId,
                            transparent = true,
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = item.channel.name,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = buildString {
                                    append(item.playlistName)
                                    item.channel.groupTitle?.takeIf { it.isNotBlank() }?.let { append(" • ").append(it) }
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = TvOnSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.width(18.dp))
            Column(Modifier.weight(1f).fillMaxSize()) {
                val preview = focused ?: items.firstOrNull()
                val previewUrls = preview?.let {
                    logoContexts.resolveFor(
                        playlistId = it.playlistId,
                        playlistLogo = it.channel.logoUrl,
                        guideKey = it.channel.guideKey,
                    )
                }.orEmpty()
                TvMiniPlayer(
                    playback = playback,
                    previewUrl = previewUrls.getOrNull(0),
                    previewLabel = preview?.channel?.name,
                    modifier = Modifier.fillMaxWidth().height(210.dp),
                    previewFallbackUrl = previewUrls.getOrNull(1),
                    previewCacheOwner = preview?.playlistId,
                )
                Spacer(Modifier.height(12.dp))
                preview?.let { item ->
                    Text(
                        text = item.channel.name,
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${item.playlistName} • ${item.channel.groupTitle.orEmpty().ifBlank { "VOD" }}",
                        style = MaterialTheme.typography.labelMedium,
                        color = TvOnSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "OK: play in the mini player · OK again on the playing item: full screen · Back: guide",
                    style = MaterialTheme.typography.labelMedium,
                    color = TvOnSurfaceVariant.copy(alpha = 0.75f),
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Recordings
// ---------------------------------------------------------------------------------------------

@Composable
fun TvRecordingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val recordings by AppModule.recordings.recordings.collectAsState()
    val active = recordings.filter { it.isActive }.sortedBy { it.startAt }
    val finished = recordings.filter { it.isFinished }
        .sortedByDescending { if (it.completedAt > 0L) it.completedAt else it.startAt }
    var pendingDelete by remember { mutableStateOf<RecordingTask?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(TvBackground)
            .padding(horizontal = 26.dp, vertical = 18.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = "Recordings",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "${active.size} active · ${finished.size} finished",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TvOnSurfaceVariant,
                )
            }
            TvButton(text = "Back", onClick = onBack, primary = false)
        }
        Spacer(Modifier.height(12.dp))

        pendingDelete?.let { task ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(TvSurface)
                    .border(1.dp, MaterialTheme.colorScheme.error, RoundedCornerShape(10.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Delete the recording file for ${task.channel.name}? The file is removed from storage.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                TvButton(
                    text = "Delete file",
                    onClick = {
                        pendingDelete = null
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                RecordingStorage.delete(context, task.fileUri)
                            }
                            AppModule.recordings.remove(task.id)
                        }
                    },
                    compact = true,
                )
                Spacer(Modifier.width(8.dp))
                TvButton(
                    text = "Cancel",
                    onClick = { pendingDelete = null },
                    primary = false,
                    compact = true,
                )
            }
            Spacer(Modifier.height(10.dp))
        }

        if (active.isEmpty() && finished.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = "No recordings yet. Hold OK on a programme or channel in the guide to schedule one, or press Record on it by holding OK.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TvOnSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
            return@Column
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (active.isNotEmpty()) {
                item(key = "active-title") {
                    TvSectionLabel("Active")
                }
                items(active, key = { "a:${it.id}" }) { task ->
                    TvRecordingRow(
                        task = task,
                        actionLabel = if (task.status == RecordingStatus.RECORDING) "Stop" else "Cancel",
                        onAction = { AppModule.recordings.stop(task.id) },
                        onPlay = null,
                        onDeleteFile = null,
                    )
                }
            }
            if (finished.isNotEmpty()) {
                item(key = "finished-title") {
                    Spacer(Modifier.height(4.dp))
                    TvSectionLabel("Finished")
                }
                items(finished, key = { "f:${it.id}" }) { task ->
                    TvRecordingRow(
                        task = task,
                        actionLabel = "Remove",
                        onAction = { AppModule.recordings.remove(task.id) },
                        onPlay = if (task.status == RecordingStatus.COMPLETED && !task.fileUri.isNullOrBlank()) {
                            {
                                if (!playRecording(context, task)) {
                                    Toast.makeText(
                                        context,
                                        "No app on this device can play that recording.",
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            }
                        } else null,
                        onDeleteFile = if (!task.fileUri.isNullOrBlank()) {
                            { pendingDelete = task }
                        } else null,
                    )
                }
            }
        }
    }
}

@Composable
private fun TvRecordingRow(
    task: RecordingTask,
    actionLabel: String,
    onAction: () -> Unit,
    onPlay: (() -> Unit)?,
    onDeleteFile: (() -> Unit)?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(TvSurface)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = buildString {
                    append(task.channel.name)
                    val extra = task.programTitle?.takeIf { it.isNotBlank() }
                        ?: task.title.takeIf { it.isNotBlank() && it != task.channel.name }
                    if (extra != null) append(" · ").append(extra)
                },
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${formatDay(task.startAt)} ${formatRangeCompact(task.startAt, task.stopAt)}",
                style = MaterialTheme.typography.labelMedium,
                color = TvOnSurfaceVariant,
            )
            val status = when (task.status) {
                RecordingStatus.SCHEDULED -> "Scheduled"
                RecordingStatus.RECORDING -> "Recording · ${formatBytes(task.bytesWritten)}"
                RecordingStatus.COMPLETED -> buildString {
                    append("Completed")
                    task.fileName?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
                    if (task.bytesWritten > 0L) append(" · ").append(formatBytes(task.bytesWritten))
                }

                RecordingStatus.FAILED -> buildString {
                    append("Failed")
                    task.error?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
                }

                RecordingStatus.CANCELLED -> "Cancelled"
            }
            Text(
                text = status,
                style = MaterialTheme.typography.labelMedium,
                color = when (task.status) {
                    RecordingStatus.FAILED -> MaterialTheme.colorScheme.error
                    RecordingStatus.RECORDING -> MaterialTheme.colorScheme.primary
                    else -> TvOnSurfaceVariant
                },
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(12.dp))
        if (onPlay != null) {
            TvButton(
                text = "Play",
                onClick = onPlay,
                primary = false,
                compact = true,
            )
            Spacer(Modifier.width(6.dp))
        }
        if (onDeleteFile != null) {
            TvButton(
                text = "Delete file",
                onClick = onDeleteFile,
                primary = false,
                compact = true,
            )
            Spacer(Modifier.width(6.dp))
        }
        TvButton(
            text = actionLabel,
            onClick = onAction,
            primary = false,
            compact = true,
        )
    }
}

// ---------------------------------------------------------------------------------------------
// Settings
// ---------------------------------------------------------------------------------------------

@Composable
fun TvSettingsScreen(
    onBack: () -> Unit,
    onRecordingOptions: () -> Unit,
    onEpgSources: () -> Unit,
    onAboutApp: () -> Unit,
    onLibraryChanged: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var confirmClear by remember { mutableStateOf(false) }
    var cleared by remember { mutableStateOf(false) }
    var backupBusy by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var pendingRestore by remember { mutableStateOf<BackupPayload?>(null) }

    val backupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        backupBusy = true
        statusMessage = null
        errorMessage = null
        scope.launch {
            runCatching { AppModule.backup.exportBackup(uri) }
                .onSuccess { exported ->
                    statusMessage = "Backup saved: ${exported.playlists.size} playlist(s), " +
                        "${exported.epgSources.size} EPG source(s), ${exported.totalChannelCount} channel(s)."
                }
                .onFailure { error -> errorMessage = error.message ?: "Could not export backup." }
            backupBusy = false
        }
    }

    val restoreLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        backupBusy = true
        statusMessage = null
        errorMessage = null
        scope.launch {
            runCatching { AppModule.backup.readBackup(uri) }
                .onSuccess { payload -> pendingRestore = payload }
                .onFailure { error -> errorMessage = error.message ?: "Could not read backup file." }
            backupBusy = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(TvBackground)
            .padding(horizontal = 26.dp, vertical = 18.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = "Settings",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "LetsTv ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · Android ${android.os.Build.VERSION.RELEASE} · SDK ${android.os.Build.VERSION.SDK_INT}",
                    style = MaterialTheme.typography.labelMedium,
                    color = TvOnSurfaceVariant,
                )
            }
            TvButton(text = "Back", onClick = onBack, primary = false)
        }
        Spacer(Modifier.height(12.dp))

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvButton("Recording options", onRecordingOptions, Modifier.weight(1f))
                TvButton("EPG sources", onEpgSources, Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvButton(
                    text = "Back up to zip",
                    onClick = { backupLauncher.launch("letstv-backup-${LocalDate.now()}.zip") },
                    enabled = !backupBusy,
                    modifier = Modifier.weight(1f),
                    primary = false,
                )
                TvButton(
                    text = "Restore from zip",
                    onClick = { restoreLauncher.launch(arrayOf("*/*")) },
                    enabled = !backupBusy,
                    modifier = Modifier.weight(1f),
                    primary = false,
                )
            }
            if (backupBusy) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.width(16.dp).height(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("Working on backup…", style = MaterialTheme.typography.bodyMedium, color = TvOnSurfaceVariant)
                }
            }
            statusMessage?.let { message ->
                Text(message, style = MaterialTheme.typography.bodyMedium, color = TvGreen)
            }
            if (cleared) {
                Text(
                    text = "Library cleared.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }

            if (confirmClear) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(TvSurface)
                        .border(1.dp, MaterialTheme.colorScheme.error, RoundedCornerShape(10.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Clear everything? Every playlist, channel, guide and recording entry on this device will be deleted.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    TvButton(
                        text = "Clear",
                        onClick = {
                            if (!backupBusy) {
                                confirmClear = false
                                backupBusy = true
                                scope.launch {
                                    // Library wipe deletes guide.db, caches and recordings.json;
                                    // keep it off the main thread.
                                    withContext(Dispatchers.IO) {
                                        AppModule.epg.cancelActiveRefreshes()
                                        AppModule.recordings.resetAll()
                                        AppStorage.clearAll()
                                        AppModule.epg.notifyLibraryChanged()
                                    }
                                    backupBusy = false
                                    cleared = true
                                    statusMessage = null
                                    onLibraryChanged()
                                }
                            }
                        },
                        enabled = !backupBusy,
                        primary = false,
                        compact = true,
                    )
                    Spacer(Modifier.width(8.dp))
                    TvButton(
                        text = "Cancel",
                        onClick = { confirmClear = false },
                        enabled = !backupBusy,
                        primary = false,
                        compact = true,
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    TvButton(
                        text = "About app",
                        onClick = onAboutApp,
                        enabled = !backupBusy,
                        modifier = Modifier.weight(1f),
                        primary = false,
                        compact = true,
                    )
                    TvButton(
                        text = "Clear all library data",
                        onClick = { confirmClear = true },
                        enabled = !backupBusy,
                        modifier = Modifier.weight(1f),
                        primary = false,
                        compact = true,
                    )
                }
            }

            pendingRestore?.let { payload ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(TvSurface)
                        .border(1.dp, MaterialTheme.colorScheme.secondary, RoundedCornerShape(10.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val createdLabel = if (payload.createdAt > 0L) {
                        "Backup from ${formatRefreshTime(payload.createdAt)}. "
                    } else ""
                    Text(
                        text = "${createdLabel}Restore ${payload.playlists.size} playlist(s), " +
                            "${payload.epgSources.size} EPG source(s), ${payload.totalChannelCount} channel(s)? " +
                            "This replaces current playlists, channels, guides and settings.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    TvButton(
                        text = "Restore",
                        onClick = {
                            backupBusy = true
                            scope.launch {
                                runCatching { AppModule.backup.restoreBackup(payload) }
                                    .onSuccess {
                                        cleared = false
                                        statusMessage = "Restored ${payload.playlists.size} playlist(s), " +
                                            "${payload.epgSources.size} EPG source(s), and app settings."
                                        onLibraryChanged()
                                    }
                                    .onFailure { error -> errorMessage = error.message ?: "Could not restore backup." }
                                pendingRestore = null
                                backupBusy = false
                            }
                        },
                        enabled = !backupBusy,
                        compact = true,
                    )
                    Spacer(Modifier.width(8.dp))
                    TvButton(
                        text = "Cancel",
                        onClick = { pendingRestore = null },
                        enabled = !backupBusy,
                        primary = false,
                        compact = true,
                    )
                }
            }

            errorMessage?.let { message ->
                Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                TvButton(text = "Dismiss", onClick = { errorMessage = null }, primary = false, compact = true)
            }
        }
    }
}

@Composable
private fun TvSettingsInfo(title: String, lines: List<String>) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(TvSurface)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
        lines.forEach { line ->
            Text(line, style = MaterialTheme.typography.bodyMedium, color = TvOnSurfaceVariant)
        }
    }
}

@Composable
fun TvAboutAppScreen(
    onBack: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(TvBackground)
            .padding(horizontal = 26.dp, vertical = 18.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "About app",
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            TvButton(text = "Back", onClick = onBack, primary = false)
        }
        Spacer(Modifier.height(12.dp))

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            TvSettingsInfo(
                title = "Playback",
                lines = AboutAppInfo.playback,
            )
            TvSettingsInfo(
                title = "Open-source licences",
                lines = AboutAppInfo.openSourceLicences,
            )
            TvSettingsInfo(
                title = "Storage",
                lines = AboutAppInfo.storage,
            )
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Recording options
// ---------------------------------------------------------------------------------------------

@Composable
fun TvRecordingSettingsScreen(
    onBack: () -> Unit,
    onShowRecordings: () -> Unit,
) {
    val context = LocalContext.current
    val preferences = AppModule.recordingPreferences
    var locationLabel by remember { mutableStateOf(RecordingStorage.locationLabel(context, preferences)) }
    var padBefore by remember { mutableStateOf(preferences.padBeforeMinutes) }
    var padAfter by remember { mutableStateOf(preferences.padAfterMinutes) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var alarmAccess by remember { mutableStateOf(exactAlarmAccess(context)) }
    val recordings by AppModule.recordings.recordings.collectAsState()
    val activeCount = recordings.count { it.isActive }

    // Refresh the exact-alarm state when returning from system settings.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        alarmAccess = exactAlarmAccess(context)
    }

    val folderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val taken = runCatching {
            context.contentResolver.takePersistableUriPermission(uri, flags)
        }.isSuccess
        if (taken) {
            preferences.locationUri = uri.toString()
            locationLabel = RecordingStorage.locationLabel(context, preferences)
        } else {
            errorMessage = "Android did not grant lasting access to that folder. Pick another folder or keep the app folder."
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(TvBackground)
            .padding(horizontal = 26.dp, vertical = 18.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = "Recording options",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "Recordings are saved straight from the stream without playing it.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TvOnSurfaceVariant,
                )
            }
            TvButton(text = "Back", onClick = onBack, primary = false)
        }
        Spacer(Modifier.height(12.dp))

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            TvSettingsInfo(
                title = "Recording location",
                lines = listOf(locationLabel),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvButton(
                    text = "Choose folder",
                    onClick = { folderLauncher.launch(null) },
                    modifier = Modifier.weight(1f),
                )
                TvButton(
                    text = "Use app folder",
                    onClick = {
                        preferences.locationUri = null
                        locationLabel = RecordingStorage.locationLabel(context, preferences)
                    },
                    enabled = preferences.locationUri != null,
                    modifier = Modifier.weight(1f),
                    primary = false,
                )
            }

            TvPadStepper(
                label = "Record before programme start",
                value = padBefore,
                onChange = {
                    padBefore = it
                    preferences.padBeforeMinutes = it
                },
            )
            TvPadStepper(
                label = "Record after programme end",
                value = padAfter,
                onChange = {
                    padAfter = it
                    preferences.padAfterMinutes = it
                },
            )

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                if (alarmAccess == ExactAlarmAccess.REQUESTABLE) {
                    TvButton(
                        text = "Open exact alarm permission",
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(
                                        AndroidSettings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                        Uri.parse("package:${context.packageName}"),
                                    ),
                                )
                            }.onFailure { errorMessage = "Could not open the exact alarm permission screen." }
                        },
                        primary = false,
                    )
                }
                Text(
                    text = when (alarmAccess) {
                        ExactAlarmAccess.NOT_NEEDED ->
                            "Exact alarms are on by default on this Android version; recordings start on time."
                        ExactAlarmAccess.GRANTED ->
                            "Exact alarms allowed. Recordings start on time while the app is closed."
                        ExactAlarmAccess.REQUESTABLE ->
                            "Allow exact alarms so scheduled recordings start on time while the app is closed."
                        ExactAlarmAccess.UNAVAILABLE ->
                            "This device has no Alarms & reminders setting. Recordings still run, but the system may start them a few minutes late."
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = TvOnSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
            }

            TvButton(
                text = if (activeCount > 0) "Show recordings ($activeCount active)" else "Show recordings",
                onClick = onShowRecordings,
                modifier = Modifier.fillMaxWidth(),
            )

            errorMessage?.let { message ->
                Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun TvPadStepper(
    label: String,
    value: Int,
    onChange: (Int) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(TvSurface)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Text("$value min", style = MaterialTheme.typography.labelMedium, color = TvOnSurfaceVariant)
        }
        TvButton(
            text = "−",
            onClick = { if (value > RecordingPreferences.MIN_PAD_MINUTES) onChange(value - 1) },
            enabled = value > RecordingPreferences.MIN_PAD_MINUTES,
            primary = false,
            compact = true,
        )
        Text(
            text = "$value",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.width(46.dp),
            textAlign = TextAlign.Center,
        )
        TvButton(
            text = "+",
            onClick = { if (value < RecordingPreferences.MAX_PAD_MINUTES) onChange(value + 1) },
            enabled = value < RecordingPreferences.MAX_PAD_MINUTES,
            primary = false,
            compact = true,
        )
    }
}

// ---------------------------------------------------------------------------------------------
// EPG sources
// ---------------------------------------------------------------------------------------------

@Composable
fun TvEpgSourcesScreen(
    playlistId: String?,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val guideRevision by AppModule.epg.guideRevision.collectAsState()
    val sourcesRevision by AppModule.epg.sourcesRevision.collectAsState()
    val refreshingIds by AppModule.epg.refreshingSourceIds.collectAsState()
    // Read from disk on the IO dispatcher: a cold cache parses sources.json/playlists.json, which
    // must never happen inside composition on the main thread.
    var sources by remember { mutableStateOf<List<EpgSource>>(emptyList()) }
    var playlists by remember { mutableStateOf<List<Playlist>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var pendingDelete by remember { mutableStateOf<EpgSource?>(null) }
    var formOpen by remember { mutableStateOf(false) }
    var editTarget by remember { mutableStateOf<EpgSource?>(null) }
    var formName by remember { mutableStateOf("") }
    var formUrl by remember { mutableStateOf("") }
    var formBusy by remember { mutableStateOf(false) }
    var formError by remember { mutableStateOf<String?>(null) }
    var refreshingAll by remember { mutableStateOf(false) }

    LaunchedEffect(guideRevision, sourcesRevision) {
        val loadedState = runCatching {
            withContext(Dispatchers.IO) {
                AppModule.epg.allSources() to AppModule.playlists.playlists()
            }
        }.getOrNull()
        if (loadedState != null) {
            sources = loadedState.first
            playlists = loadedState.second
        }
        loaded = true
    }

    fun reload() {
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    AppModule.epg.allSources() to AppModule.playlists.playlists()
                }
            }.onSuccess { (updatedSources, updatedPlaylists) ->
                sources = updatedSources
                playlists = updatedPlaylists
            }
        }
    }

    fun refreshAllSources() {
        if (refreshingAll || sources.isEmpty()) return
        refreshingAll = true
        message = null
        scope.launch {
            try {
                val result = AppModule.epg.refreshAll()
                if (result.failures > 0) {
                    message = result.lastError
                        ?: "${result.failures} guide source${if (result.failures == 1) "" else "s"} failed to refresh"
                }
            } finally {
                refreshingAll = false
                reload()
            }
        }
    }

    val activePlaylistId = playlistId ?: playlists.firstOrNull()?.id

    fun toggleLink(source: EpgSource, targetPlaylistId: String) {
        message = null
        if (source.isLinkedTo(targetPlaylistId)) {
            if (source.playlistIds.size > 1) {
                scope.launch {
                    withContext(Dispatchers.IO) { AppModule.epg.detach(source.id, targetPlaylistId) }
                    reload()
                }
            } else {
                message = "A guide needs at least one playlist - use Delete to remove it entirely."
            }
        } else {
            scope.launch {
                withContext(Dispatchers.IO) { AppModule.epg.attach(source.id, targetPlaylistId) }
                reload()
            }
        }
    }

    fun openForm(target: EpgSource?) {
        editTarget = target
        formName = target?.name.orEmpty()
        formUrl = target?.url.orEmpty()
        formError = null
        formOpen = true
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            formUrl = uri.toString()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(TvBackground)
            .padding(horizontal = 26.dp, vertical = 18.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = "EPG sources",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "${sources.size} source${if (sources.size == 1) "" else "s"} in the guide library",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TvOnSurfaceVariant,
                )
            }
            TvButton(
                text = "Add EPG source",
                onClick = { openForm(null) },
                enabled = activePlaylistId != null,
                compact = true,
            )
            Spacer(Modifier.width(10.dp))
            TvButton(
                text = if (refreshingAll) "Refreshing all…" else "Refresh all",
                onClick = { refreshAllSources() },
                enabled = !refreshingAll && sources.isNotEmpty(),
                primary = false,
                compact = true,
            )
            Spacer(Modifier.width(10.dp))
            TvButton(text = "Back", onClick = onBack, primary = false)
        }
        Spacer(Modifier.height(10.dp))

        if (formOpen) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(TvSurface)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = if (editTarget == null) "Add EPG source" else "Edit EPG source",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = formName,
                        onValueChange = { formName = it },
                        label = { Text("Name", fontSize = 13.sp) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = formUrl,
                        onValueChange = { formUrl = it },
                        label = { Text("XMLTV URL or file URI", fontSize = 13.sp) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.weight(1.4f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (editTarget?.isStalker != true) {
                        TvButton(
                            text = "Pick .xml / .xml.gz file…",
                            onClick = { filePicker.launch(arrayOf("*/*")) },
                            primary = false,
                            compact = true,
                        )
                    }
                    formError?.let {
                        Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                    }
                    Spacer(Modifier.weight(1f))
                    TvButton(
                        text = if (formBusy) "Saving…" else "Save",
                        onClick = {
                            if (formBusy) return@TvButton
                            formError = null
                            val target = editTarget
                            if (target == null) {
                                val pid = activePlaylistId
                                if (pid == null) {
                                    formError = "Open a playlist first."
                                } else if (formUrl.isBlank()) {
                                    formError = "Add an XMLTV URL or pick a file first."
                                } else {
                                    formBusy = true
                                    scope.launch {
                                        runCatching {
                                            withContext(Dispatchers.IO) {
                                                AppModule.epg.add(
                                                    playlistId = pid,
                                                    name = formName,
                                                    url = formUrl,
                                                    isLocal = formUrl.startsWith("content://", true) ||
                                                        formUrl.startsWith("file://", true),
                                                )
                                            }
                                        }.onSuccess {
                                            formBusy = false
                                            formOpen = false
                                            reload()
                                        }.onFailure {
                                            formBusy = false
                                            formError = it.message ?: "Couldn't load the guide"
                                        }
                                    }
                                }
                            } else {
                                formBusy = true
                                scope.launch {
                                    val failure = runCatching {
                                        withContext(Dispatchers.IO) {
                                            if (formName.isNotBlank()) AppModule.epg.rename(target, formName)
                                            val latest = AppModule.epg.allSources()
                                                .firstOrNull { it.id == target.id } ?: target
                                            if (!target.isStalker && formUrl.isNotBlank() && formUrl != latest.url) {
                                                AppModule.epg.changeUrl(latest, formUrl)
                                            }
                                        }
                                    }.exceptionOrNull()
                                    formBusy = false
                                    if (failure != null) {
                                        formError = failure.message ?: "Couldn't update the guide"
                                    } else {
                                        formOpen = false
                                        editTarget = null
                                        reload()
                                    }
                                }
                            }
                        },
                        enabled = !formBusy,
                        compact = true,
                    )
                    TvButton(
                        text = "Cancel",
                        onClick = { formOpen = false; editTarget = null },
                        enabled = !formBusy,
                        primary = false,
                        compact = true,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
        }

        message?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            Spacer(Modifier.height(6.dp))
        }

        pendingDelete?.let { target ->
            val linkedHere = activePlaylistId != null && target.isLinkedTo(activePlaylistId)
            val otherPlaylists = target.playlistIds.count { it != activePlaylistId }
            val detachOnly = linkedHere && otherPlaylists > 0
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(TvSurface)
                    .border(1.dp, MaterialTheme.colorScheme.error, RoundedCornerShape(10.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val detail = when {
                    detachOnly ->
                        "${target.name} stays in the library for $otherPlaylists other playlist${if (otherPlaylists == 1) "" else "s"}."
                    linkedHere ->
                        "${target.name} and its ${target.programCount} programmes will be deleted."
                    otherPlaylists > 0 ->
                        "${target.name} is also used by $otherPlaylists other playlist${if (otherPlaylists == 1) "" else "s"}; deleting it removes their guide too."
                    else ->
                        "${target.name} and its ${target.programCount} programmes will be deleted from the guide library."
                }
                Text(
                    text = "$detail Continue?",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                TvButton(
                    text = if (detachOnly) "Detach" else "Delete",
                    onClick = {
                        pendingDelete = null
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                if (detachOnly && activePlaylistId != null) {
                                    AppModule.epg.detach(target.id, activePlaylistId)
                                } else {
                                    AppModule.epg.delete(target)
                                }
                            }
                            reload()
                        }
                    },
                    compact = true,
                )
                Spacer(Modifier.width(8.dp))
                TvButton(
                    text = "Cancel",
                    onClick = { pendingDelete = null },
                    primary = false,
                    compact = true,
                )
            }
            Spacer(Modifier.height(10.dp))
        }

        if (!loaded && sources.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            return@Column
        }
        if (sources.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = "No guide data. Add an XMLTV file or URL so the guide can show what's on now.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TvOnSurfaceVariant,
                )
            }
            return@Column
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(sources, key = { it.id }) { source ->
                val linkedHere = activePlaylistId != null && source.isLinkedTo(activePlaylistId)
                val refreshing = source.id in refreshingIds
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(TvSurface)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = source.name,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = buildString {
                                    append("${source.programCount} programmes")
                                    append(if (linkedHere) " - linked to the open playlist" else " - not linked to the open playlist")
                                    if (source.isStalker) append(" - portal guide")
                                    if (source.playlistIds.size > 1) append(" - shared by ${source.playlistIds.size} playlists")
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = if (source.lastError != null) MaterialTheme.colorScheme.error else TvGreen,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = buildString {
                                    append("Last refreshed: ")
                                    if (refreshing) append("Refreshing...") else {
                                        append(formatRefreshTime(source.lastRefresh))
                                        if (source.lastRefresh > 0L) append(" (${formatAgo(source.lastRefresh)})")
                                    }
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = TvOnSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = XtreamCodes.redact(source.url),
                                style = MaterialTheme.typography.labelMedium,
                                color = TvOnSurfaceVariant.copy(alpha = 0.7f),
                                maxLines = 1,
                                overflow = TextOverflow.MiddleEllipsis,
                            )
                            source.lastError?.let {
                                Text(
                                    text = it,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.error,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Spacer(Modifier.width(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            TvButton(
                                text = if (refreshing) "Refreshing..." else "Refresh",
                                onClick = {
                                    if (!refreshing) {
                                        message = null
                                        scope.launch {
                                            runCatching { AppModule.epg.refresh(source) }
                                                .onFailure { message = it.message ?: "EPG refresh failed" }
                                            reload()
                                        }
                                    }
                                },
                                enabled = !refreshing,
                                primary = false,
                                compact = true,
                            )
                            TvButton(
                                text = "Edit",
                                onClick = { openForm(source) },
                                primary = false,
                                compact = true,
                            )
                            TvButton(
                                text = if (linkedHere && source.playlistIds.size > 1) "Detach" else "Delete",
                                onClick = { pendingDelete = source },
                                primary = false,
                                compact = true,
                            )
                        }
                    }

                    if (source.isStalker) {
                        val owner = playlists.firstOrNull { it.id in source.playlistIds }
                        Text(
                            text = "Portal guide - linked to ${owner?.name ?: "its playlist"}",
                            style = MaterialTheme.typography.labelMedium,
                            color = TvOnSurfaceVariant,
                        )
                    } else if (playlists.isNotEmpty()) {
                        Text(
                            text = "Link to playlists (OK toggles)",
                            style = MaterialTheme.typography.labelMedium,
                            color = TvOnSurfaceVariant,
                        )
                        LazyRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(playlists, key = { it.id }) { playlist ->
                                val linked = source.isLinkedTo(playlist.id)
                                TvButton(
                                    text = if (linked) "Linked - ${playlist.name}" else "Link - ${playlist.name}",
                                    onClick = { toggleLink(source, playlist.id) },
                                    primary = linked,
                                    compact = true,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
