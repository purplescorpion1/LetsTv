package com.letstv.app.ui.tv

import android.app.Activity
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.Playlist
import com.letstv.app.di.AppModule
import com.letstv.app.ui.theme.TvBackground
import com.letstv.app.ui.theme.TvOnSurfaceVariant
import com.letstv.app.ui.theme.TvOutline
import com.letstv.app.ui.theme.TvSurface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Root of the Android TV layout. The mobile layout in [com.letstv.app.ui.MainActivity] is selected
 * only on non-TV devices; everything here shares the same repositories, playback factory and
 * recording manager, with a remote-first interface:
 *
 *  - no playlist yet -> Add playlist screen (M3U / Xtream / Stalker)
 *  - a playlist exists -> guide view with the full stored EPG
 *  - Left on the live programme -> playlists + groups side panel
 *  - Left / Back on that panel -> playlist settings / VOD / Recordings / Settings menu
 */
@Composable
fun TvApp() {
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val playback = remember { TvPlaybackController(context) }
    val multiscreen = remember { TvMultiscreenController(context) }
    val guide = remember { TvGuideController() }
    val guideFocus = remember { FocusRequester() }
    val fullscreenFocus = remember { FocusRequester() }

    val initialPlaylists = remember { AppModule.playlists.playlists() }
    var playlists by remember { mutableStateOf(initialPlaylists) }
    var screen by remember {
        mutableStateOf(if (initialPlaylists.isEmpty()) TvScreen.ADD_PLAYLIST else TvScreen.GUIDE)
    }
    var editorPlaylist by remember { mutableStateOf<Playlist?>(null) }
    var epgSourcesPlaylistId by remember { mutableStateOf<String?>(null) }
    var epgSourcesReturnPanel by remember { mutableStateOf(TvPanel.MENU) }
    var unlockedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var lockTarget by remember { mutableStateOf<Playlist?>(null) }
    var pendingAfterUnlock by remember { mutableStateOf<(() -> Unit)?>(null) }
    var exitArmedAt by remember { mutableLongStateOf(0L) }
    var multiscreenExitArmedAt by remember { mutableLongStateOf(0L) }

    LaunchedEffect(guide.panel) {
        if (guide.panel != TvPanel.MENU) exitArmedAt = 0L
    }
    LaunchedEffect(screen) {
        if (screen != TvScreen.GUIDE) exitArmedAt = 0L
    }
    LaunchedEffect(multiscreen.active, multiscreen.menuOpen, multiscreen.guideOpen) {
        if (!multiscreen.active || multiscreen.menuOpen || multiscreen.guideOpen) {
            multiscreenExitArmedAt = 0L
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            multiscreen.dispose()
            playback.dispose()
            guide.dispose()
        }
    }

    fun reloadPlaylists() {
        playlists = AppModule.playlists.playlists()
    }

    fun openPlaylist(
        id: String,
        groupKey: String = Playlist.GROUP_ALL,
        keepFocus: Boolean = false,
        focusChannelId: String? = null,
    ) {
        val playlist = AppModule.playlists.playlist(id) ?: return
        if (playlist.isPasswordProtected && id !in unlockedIds) {
            lockTarget = playlist
            pendingAfterUnlock = {
                guide.requestLoad(id, groupKey, keepFocus = keepFocus, focusChannelId = focusChannelId)
            }
        } else {
            guide.requestLoad(id, groupKey, keepFocus = keepFocus, focusChannelId = focusChannelId)
        }
    }

    fun selectGroup(playlistId: String, groupKey: String) {
        val playlist = AppModule.playlists.playlist(playlistId)
        if (playlist != null && playlist.isPasswordProtected && playlistId !in unlockedIds) {
            lockTarget = playlist
            pendingAfterUnlock = { guide.selectGroup(playlistId, groupKey) }
        } else {
            guide.selectGroup(playlistId, groupKey)
        }
    }

    LaunchedEffect(Unit) {
        launch(Dispatchers.IO) {
            runCatching { AppTvGuideCache.pruneOrphans(initialPlaylists) }
        }
        // Prefer the last channel that was actually played: open its playlist in the channel's
        // own group (or All channels when ungrouped) with the cursor sitting on that channel.
        val lastPlayed = withContext(Dispatchers.IO) {
            val entry = playback.recentChannels.firstOrNull() ?: return@withContext null
            runCatching {
                val playlist = AppModule.playlists.playlist(entry.playlistId) ?: return@runCatching null
                AppTvGuideCache.loadPlaylist(playlist).orderedAllChannels.firstOrNull { it.id == entry.channelId }
            }.getOrNull()?.let { channel ->
                Triple(
                    entry.playlistId,
                    channel.groupTitle?.takeIf { it.isNotBlank() } ?: Playlist.GROUP_ALL,
                    channel.id,
                )
            }
        }
        if (lastPlayed != null) {
            openPlaylist(lastPlayed.first, lastPlayed.second, focusChannelId = lastPlayed.third)
        } else {
            val lastView = withContext(Dispatchers.IO) { guide.lastView() }
            if (lastView != null) {
                openPlaylist(lastView.first, lastView.second)
            } else {
                initialPlaylists.firstOrNull()?.let { first -> openPlaylist(first.id) }
            }
        }
    }

    // TV is always full screen; hide the status/navigation bars while the TV layout is live.
    DisposableEffect(Unit) {
        val activity = context as? Activity
        val window = activity?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        controller?.hide(WindowInsetsCompat.Type.systemBars())
        controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        onDispose {
            controller?.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    DisposableEffect(playback.isActive) {
        val previous = view.keepScreenOn
        view.keepScreenOn = playback.isActive
        onDispose { view.keepScreenOn = previous }
    }

    val playOrExpand: (String, Channel) -> Unit = { pid, channel ->
        if (playback.channel?.id == channel.id && playback.playlistId == pid && playback.isActive) {
            playback.overlay = TvPlayerOverlay.NONE
            playback.fullscreen = true
        } else {
            playback.fullscreen = false
            playback.start(pid, channel)
        }
    }

    fun returnToGuidePanel(panel: TvPanel) {
        screen = TvScreen.GUIDE
        guide.panel = panel
        guide.panelFocus = 0
    }

    fun returnToGuideFromMultiscreen() {
        multiscreenExitArmedAt = 0L
        multiscreen.stopAll()
        playback.stop()
        screen = TvScreen.GUIDE
        scope.launch {
            delay(80)
            runCatching { guideFocus.requestFocus() }
        }
    }

    fun handleBack(longPress: Boolean): Boolean {
        if (playback.fullscreen) {
            if (multiscreen.active) {
                if (longPress) {
                    returnToGuideFromMultiscreen()
                    return true
                }
                when {
                    multiscreen.guideOpen -> {
                        if (multiscreen.guideGroupPanel) {
                            multiscreen.closeGroupPanel()
                        } else {
                            multiscreen.closeGuide()
                        }
                        multiscreenExitArmedAt = 0L
                        return true
                    }

                    multiscreen.menuOpen -> {
                        multiscreen.closeMenu()
                        multiscreenExitArmedAt = 0L
                        return true
                    }

                    else -> {
                        val elapsed = SystemClock.uptimeMillis() - multiscreenExitArmedAt
                        if (multiscreenExitArmedAt > 0L && elapsed <= 2_000L) {
                            multiscreenExitArmedAt = 0L
                            val kept = multiscreen.takeFocusedForFullscreen()
                            if (kept != null) {
                                playback.adoptSession(kept.playlistId, kept.channel, kept.session)
                                playback.fullscreen = true
                                playback.overlay = TvPlayerOverlay.NONE
                            } else {
                                playback.stop()
                                screen = TvScreen.GUIDE
                            }
                        } else {
                            multiscreenExitArmedAt = SystemClock.uptimeMillis()
                            Toast.makeText(
                                context,
                                "push back twice to exit multiscreen",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                        return true
                    }
                }
            }
            if (longPress) {
                playback.stop()
                screen = TvScreen.GUIDE
                scope.launch {
                    delay(80)
                    runCatching { guideFocus.requestFocus() }
                }
                return true
            }
            when (playback.overlay) {
                TvPlayerOverlay.GUIDE -> {
                    playback.overlay = TvPlayerOverlay.INFO
                    return true
                }

                TvPlayerOverlay.OPTIONS -> {
                    playback.overlay = TvPlayerOverlay.ACTIONS
                    return true
                }

                TvPlayerOverlay.ACTIONS -> {
                    playback.overlay = TvPlayerOverlay.INFO
                    return true
                }

                TvPlayerOverlay.INFO -> {
                    playback.overlay = TvPlayerOverlay.NONE
                    return true
                }

                TvPlayerOverlay.NONE -> {
                    playback.fullscreen = false
                    playback.overlay = TvPlayerOverlay.NONE
                    screen = TvScreen.GUIDE
                    scope.launch {
                        delay(80)
                        runCatching { guideFocus.requestFocus() }
                    }
                    return true
                }
            }
        }
        if (lockTarget != null) {
            lockTarget = null
            pendingAfterUnlock = null
            return true
        }
        when (screen) {
            TvScreen.ADD_PLAYLIST -> {
                if (playlists.isEmpty()) {
                    context.goToHomeScreen()
                } else {
                    editorPlaylist = null
                    screen = TvScreen.GUIDE
                    guide.invalidatePanelEntries()
                    guide.panel = TvPanel.PLAYLIST_SETTINGS
                    guide.panelFocus = 0
                    val pid = guide.playlistId ?: playlists.firstOrNull()?.id
                    if (pid != null) {
                        if (guide.playlistId == null) {
                            openPlaylist(pid)
                        } else {
                            // A preference edited in Modify playlist persists immediately
                            // (logo source), so reload the guide even when leaving via Back.
                            guide.requestLoad(pid, guide.groupKey, keepFocus = true)
                        }
                    }
                }
                return true
            }

            TvScreen.VOD, TvScreen.RECORDINGS, TvScreen.SETTINGS -> {
                returnToGuidePanel(TvPanel.MENU)
                return true
            }

            TvScreen.RECORDING_SETTINGS, TvScreen.ABOUT_APP -> {
                screen = TvScreen.SETTINGS
                return true
            }

            TvScreen.EPG_SOURCES -> {
                returnToGuidePanel(epgSourcesReturnPanel)
                if (epgSourcesReturnPanel == TvPanel.MENU) guide.panelFocus = 1
                return true
            }

            TvScreen.GUIDE -> {
                if (guide.assignEpgChannel != null) {
                    guide.assignEpgChannel = null
                    return true
                }
                if (guide.actionTarget != null) {
                    guide.actionTarget = null
                    return true
                }
                if (guide.hideGroupsTarget != null) {
                    guide.hideGroupsTarget = null
                    return true
                }
                if (guide.sortTarget != null) {
                    guide.sortTarget = null
                    return true
                }
                if (guide.recordProgram != null) {
                    guide.recordProgram = null
                    return true
                }
                if (guide.manualRecordChannel != null) {
                    guide.manualRecordChannel = null
                    return true
                }
                if (guide.playlistOrderDialog) {
                    guide.playlistOrderDialog = false
                    return true
                }
                if (guide.reorderPlaylistId != null) {
                    guide.cancelPlaylistReorder()
                    return true
                }
                when (guide.panel) {
                    TvPanel.GROUPS, TvPanel.PLAYLIST_SETTINGS -> {
                        guide.panel = TvPanel.MENU
                        guide.panelFocus = 0
                        return true
                    }

                    TvPanel.MENU -> {
                        val elapsed = SystemClock.uptimeMillis() - exitArmedAt
                        if (exitArmedAt > 0L && elapsed <= 2_000L) {
                            exitArmedAt = 0L
                            (context as? Activity)?.finish()
                        } else {
                            exitArmedAt = SystemClock.uptimeMillis()
                            Toast.makeText(
                                context,
                                "Press back twice to exit",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                        return true
                    }

                    TvPanel.NONE -> Unit
                }
                if (longPress) {
                    if (playback.isActive) {
                        playback.overlay = TvPlayerOverlay.NONE
                        playback.fullscreen = true
                    } else {
                        context.goToHomeScreen()
                    }
                    return true
                }
                if (!guide.isAtLivePosition()) {
                    guide.moveToLive()
                } else {
                    guide.openGroupsPanel()
                }
                return true
            }
        }
    }

    SideEffect {
        TvBackBus.handler = { longPress -> handleBack(longPress) }
    }
    DisposableEffect(Unit) {
        onDispose { TvBackBus.handler = null }
    }

    fun libraryChanged() {
        guide.invalidatePanelEntries()
        playlists = AppModule.playlists.playlists()
        if (playlists.isEmpty()) {
            playback.stop()
            editorPlaylist = null
            screen = TvScreen.ADD_PLAYLIST
        } else {
            screen = TvScreen.GUIDE
            val current = guide.playlistId
            if (current == null || playlists.none { it.id == current }) {
                val first = playlists.first()
                openPlaylist(first.id)
            } else {
                guide.requestLoad(current, guide.groupKey, keepFocus = true)
            }
        }
    }

    Box(Modifier.fillMaxSize().background(TvBackground)) {
        when (screen) {
            TvScreen.ADD_PLAYLIST -> TvAddPlaylistScreen(
                existing = editorPlaylist,
                onBack = { handleBack(false) },
                onSaved = { id ->
                    val wasCurrent = guide.playlistId == id
                    editorPlaylist = null
                    guide.invalidatePanelEntries()
                    reloadPlaylists()
                    screen = TvScreen.GUIDE
                    openPlaylist(
                        id = id,
                        groupKey = if (wasCurrent) guide.groupKey else Playlist.GROUP_ALL,
                        keepFocus = wasCurrent,
                    )
                },
                onDeleted = { id ->
                    val wasCurrent = guide.playlistId == id
                    editorPlaylist = null
                    guide.invalidatePanelEntries()
                    reloadPlaylists()
                    if (playlists.isEmpty()) {
                        playback.stop()
                        screen = TvScreen.ADD_PLAYLIST
                    } else {
                        screen = TvScreen.GUIDE
                        if (wasCurrent) {
                            openPlaylist(playlists.first().id)
                        } else {
                            guide.playlistId?.let { pid ->
                                guide.requestLoad(pid, guide.groupKey, keepFocus = true)
                            }
                        }
                    }
                },
                onManageEpg = { pid ->
                    epgSourcesPlaylistId = pid
                    epgSourcesReturnPanel = TvPanel.PLAYLIST_SETTINGS
                    screen = TvScreen.EPG_SOURCES
                },
                onRestored = {
                    editorPlaylist = null
                    libraryChanged()
                },
            )

            TvScreen.GUIDE -> {
                if (lockTarget == null) {
                    TvGuideScreen(
                        controller = guide,
                        playback = playback,
                        guideFocus = guideFocus,
                        onPlayChannel = playOrExpand,
                        onOpenScreen = { target ->
                            guide.panel = TvPanel.NONE
                            if (target == TvScreen.EPG_SOURCES) {
                                epgSourcesPlaylistId = guide.playlistId ?: playlists.firstOrNull()?.id
                                epgSourcesReturnPanel = TvPanel.MENU
                            }
                            screen = target
                        },
                        onEditPlaylist = { id ->
                            editorPlaylist = id?.let { AppModule.playlists.playlist(it) }
                            guide.panel = TvPanel.NONE
                            screen = TvScreen.ADD_PLAYLIST
                        },
                        onSelectGroup = ::selectGroup,
                    )
                } else {
                    // Locked playlist chooser: keep the guide out of the focus tree until unlocked.
                    Box(Modifier.fillMaxSize().background(TvBackground))
                }
            }

            TvScreen.VOD -> TvVodScreen(
                playback = playback,
                activePlaylistId = guide.playlistId,
                onBack = { handleBack(false) },
                onPlayChannel = playOrExpand,
            )

            TvScreen.RECORDINGS -> TvRecordingsScreen(onBack = { handleBack(false) })

            TvScreen.SETTINGS -> TvSettingsScreen(
                onBack = { handleBack(false) },
                onRecordingOptions = { screen = TvScreen.RECORDING_SETTINGS },
                onEpgSources = {
                    epgSourcesPlaylistId = guide.playlistId ?: playlists.firstOrNull()?.id
                    epgSourcesReturnPanel = TvPanel.MENU
                    screen = TvScreen.EPG_SOURCES
                },
                onAboutApp = { screen = TvScreen.ABOUT_APP },
                onLibraryChanged = ::libraryChanged,
            )

            TvScreen.ABOUT_APP -> TvAboutAppScreen(
                onBack = { screen = TvScreen.SETTINGS },
            )

            TvScreen.RECORDING_SETTINGS -> TvRecordingSettingsScreen(
                onBack = { screen = TvScreen.SETTINGS },
                onShowRecordings = { screen = TvScreen.RECORDINGS },
            )

            TvScreen.EPG_SOURCES -> TvEpgSourcesScreen(
                playlistId = epgSourcesPlaylistId,
                onBack = { handleBack(false) },
            )
        }

        if (playback.fullscreen) {
            if (multiscreen.active) {
                TvMultiscreenHost(
                    multi = multiscreen,
                    onExitToGuide = { returnToGuideFromMultiscreen() },
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                TvFullscreenPlayer(
                    playback = playback,
                    guide = guide,
                    focusRequester = fullscreenFocus,
                    onSelectChannel = { pid, channel ->
                        if (playback.playlistId == pid && playback.channel?.id == channel.id &&
                            playback.isActive
                        ) {
                            playback.overlay = TvPlayerOverlay.NONE
                        } else {
                            playback.fullscreen = true
                            playback.overlay = TvPlayerOverlay.NONE
                            playback.start(pid, channel)
                            if (screen == TvScreen.GUIDE && guide.playlistId != pid) {
                                guide.requestLoad(pid, Playlist.GROUP_ALL, keepFocus = false)
                            }
                        }
                    },
                    onPrepareGuide = { pid ->
                        if (screen != TvScreen.GUIDE) screen = TvScreen.GUIDE
                        guide.panel = TvPanel.NONE
                        if (pid != null && pid != guide.playlistId) {
                            guide.requestLoad(pid, Playlist.GROUP_ALL, keepFocus = false)
                        }
                    },
                    onEnterMultiscreen = {
                        if (multiscreen.enter(playback)) {
                            multiscreenExitArmedAt = 0L
                            playback.overlay = TvPlayerOverlay.NONE
                            true
                        } else {
                            false
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        lockTarget?.let { playlist ->
            TvUnlockOverlay(
                playlist = playlist,
                onCancel = {
                    lockTarget = null
                    pendingAfterUnlock = null
                    if (screen == TvScreen.GUIDE && guide.playlistId == null) {
                        guide.openGroupsPanel()
                        guide.loading = false
                        scope.launch { guide.loadPanelEntries() }
                    }
                },
                onUnlocked = {
                    unlockedIds = unlockedIds + playlist.id
                    lockTarget = null
                    val action = pendingAfterUnlock
                    pendingAfterUnlock = null
                    action?.invoke()
                },
            )
        }
    }
}

@Composable
private fun TvUnlockOverlay(
    playlist: Playlist,
    onCancel: () -> Unit,
    onUnlocked: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var password by remember(playlist.id) { mutableStateOf("") }
    var error by remember(playlist.id) { mutableStateOf<String?>(null) }
    var checking by remember(playlist.id) { mutableStateOf(false) }
    val fieldFocus = remember { FocusRequester() }

    LaunchedEffect(playlist.id) {
        runCatching { fieldFocus.requestFocus() }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.72f)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .width(480.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(TvSurface)
                .border(1.dp, TvOutline, RoundedCornerShape(14.dp))
                .padding(horizontal = 20.dp, vertical = 16.dp),
        ) {
            Text(
                text = "Enter password",
                style = MaterialTheme.typography.titleLarge,
                color = Color.White,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "\"${playlist.name}\" is password protected.",
                style = MaterialTheme.typography.bodyMedium,
                color = TvOnSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = password,
                onValueChange = {
                    password = it
                    error = null
                },
                singleLine = true,
                label = { Text("Password") },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Go,
                ),
                isError = error != null,
                supportingText = error?.let { message -> { Text(message) } },
                modifier = Modifier.fillMaxWidth().focusRequester(fieldFocus),
            )
            Spacer(Modifier.height(12.dp))
            Row {
                TvButton(
                    text = if (checking) "Checking…" else "Unlock",
                    onClick = {
                        if (checking || password.isEmpty()) return@TvButton
                        checking = true
                        error = null
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) {
                                AppModule.playlists.verifyPassword(playlist.id, password)
                            }
                            checking = false
                            if (ok) onUnlocked() else error = "Incorrect password"
                        }
                    },
                    enabled = password.isNotEmpty() && !checking,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(10.dp))
                TvButton(
                    text = "Cancel",
                    onClick = onCancel,
                    primary = false,
                )
            }
        }
    }
}
