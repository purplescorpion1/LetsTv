package com.letstv.app.ui.screen

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.media.AudioManager
import android.view.View
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.SubtitlesOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.unit.IntOffset
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.letstv.app.data.cast.CastDeviceOption
import com.letstv.app.data.cast.CastMediaRequest
import com.letstv.app.data.cast.CastUiState
import com.letstv.app.data.cast.LocalNetworkAccess
import com.letstv.app.data.cast.detectProgressiveCastContentType
import com.letstv.app.data.cast.isLiveCastStream
import com.letstv.app.data.cast.manifestContentType
import com.letstv.app.data.model.Channel
import com.letstv.app.data.player.AudioTrackOption
import com.letstv.app.data.player.ChannelPlayback
import com.letstv.app.data.player.ClearKey
import com.letstv.app.data.player.ClearKeys
import com.letstv.app.data.player.PLAYBACK_SPEEDS
import com.letstv.app.data.player.PlaybackStreamInfo
import com.letstv.app.data.player.PlaybackTrackController
import com.letstv.app.data.player.PlaybackTrackReader
import com.letstv.app.data.player.PlaybackTracks
import com.letstv.app.data.player.PlayerFactory
import com.letstv.app.data.player.SampleAesKeys
import com.letstv.app.data.player.StreamTypeDetector
import com.letstv.app.data.player.SubtitleOption
import com.letstv.app.data.player.VideoQualityOption
import com.letstv.app.data.player.buildPlaybackStreamInfo
import com.letstv.app.data.player.playbackSpeedLabel
import com.letstv.app.data.repository.filterOutHiddenGroups
import com.letstv.app.di.AppModule
import com.letstv.app.ui.components.LiveBadge
import com.letstv.app.ui.components.SubtitleSafePlayerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

@Composable
fun PlayerScreen(
    playlistId: String,
    channelId: String,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val playerPreferences = AppModule.playerPreferences
    val castController = remember { AppModule.cast() }
    val castState by castController.state.collectAsState()

    // The route supplies the opening channel; two-finger zapping advances this id in place so the
    // back stack stays one player entry instead of pushing a new one per channel change.
    var activeChannelId by rememberSaveable(channelId) { mutableStateOf(channelId) }
    var zapChannelIds by remember(playlistId) { mutableStateOf<List<String>>(emptyList()) }
    var channel by remember { mutableStateOf<Channel?>(null) }
    // Portal channels resolve to a real URL only at play time (the middleware command needs a live
    // token). The resolved copy keeps the cast handoff on the same URL the local player opened.
    var playableChannel by remember { mutableStateOf<Channel?>(null) }
    var playback by remember { mutableStateOf<ChannelPlayback?>(null) }
    var buffering by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var retryToken by remember { mutableStateOf(0) }
    var liveNow by remember { mutableStateOf(false) }
    var resizeMode by remember { mutableStateOf(AspectRatioFrameLayout.RESIZE_MODE_FIT) }
    var subtitlesEnabled by remember { mutableStateOf(playerPreferences.subtitlesEnabled) }
    var availableTracks by remember { mutableStateOf(PlaybackTracks()) }
    var selectedVideoQualityKey by remember { mutableStateOf<String?>(null) }
    var playbackSpeed by remember { mutableStateOf(1f) }
    var activeDialog by remember { mutableStateOf(PlayerDialog.NONE) }
    // Android 17 gates SSDP and LAN HTTP behind a runtime permission. The dialog opens either way
    // so the Chromecast list stays usable; DLNA discovery starts as soon as access is granted.
    val localNetworkLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        castController.onLocalNetworkPermissionResult(granted)
        activeDialog = PlayerDialog.CAST
    }
    var streamInfo by remember { mutableStateOf(PlaybackStreamInfo()) }
    // The PlayerView controller is the single source of truth for chrome visibility: its built-in
    // 5 s timeout hides the transport bar, the visibility listener mirrors that into the Compose
    // overlay, and a tap on the video toggles both back on. Two separate timers would drift apart.
    var controlsVisible by remember { mutableStateOf(true) }
    val playerView = remember { mutableStateOf<PlayerView?>(null) }

    // One-finger vertical drag on the hidden-overlay player: left half drives media volume,
    // right half drives window brightness. The HUD stays up while the finger is down and fades
    // shortly after it lifts.
    val audioManager = remember(context) {
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }
    var adjustHud by remember { mutableStateOf<AdjustHud?>(null) }
    var adjustHudHideSerial by remember { mutableIntStateOf(0) }
    var adjustHudActive by remember { mutableStateOf(false) }
    LaunchedEffect(adjustHudHideSerial) {
        if (adjustHudHideSerial > 0) {
            delay(750)
            if (!adjustHudActive) adjustHud = null
        }
    }

    fun beginAdjust() {
        adjustHudActive = true
    }

    fun updateAdjust(zone: AdjustZone, fraction: Float) {
        val applied = applyAdjustFraction(context, audioManager, zone, fraction)
        adjustHud = AdjustHud(zone, applied)
    }

    fun endAdjust() {
        adjustHudActive = false
        adjustHudHideSerial++
    }

    val selectedSubtitle = availableTracks.subtitleOptions.firstOrNull { it.isSelected }
    val subtitleButtonLabel = when {
        !subtitlesEnabled -> "Off"
        selectedSubtitle != null -> selectedSubtitle.label.substringBefore(" · ")
        else -> "On"
    }
    val qualityButtonLabel = selectedVideoQualityKey
        ?.let { key -> availableTracks.videoOptions.firstOrNull { it.key == key }?.label }
        ?: "Max"
    val selectedAudio = availableTracks.audioOptions.firstOrNull { it.isSelected }
    val audioButtonLabel = selectedAudio?.let { selected ->
        // Two renditions often share a language (both "English"); when they do, append the
        // ordinal so the button actually changes when the viewer switches between them.
        val base = selected.label.substringBefore(" · ")
        val sameBase = availableTracks.audioOptions.filter {
            it.label.substringBefore(" · ") == base
        }
        if (sameBase.size > 1) {
            val ordinal = sameBase.indexOfFirst { it.key == selected.key } + 1
            "$base $ordinal"
        } else {
            base
        }
    } ?: availableTracks.audioOptions.firstOrNull()
        ?.label?.substringBefore(" · ")
        ?: "Audio"
    val speedButtonLabel = playbackSpeedLabel(playbackSpeed)

    fun revealControls() {
        playerView.value?.showController()
        controlsVisible = true
    }

    fun switchChannel(step: Int) {
        val nextId = channelAtStep(zapChannelIds, activeChannelId, step) ?: return
        if (nextId != activeChannelId) activeChannelId = nextId
    }

    fun chooseSubtitle(option: SubtitleOption?) {
        val currentPlayback = playback ?: return
        val controller = PlaybackTrackController(currentPlayback.player)
        if (option == null) {
            playerPreferences.disableSubtitles()
            subtitlesEnabled = false
            controller.setSubtitlesEnabled(false)
        } else {
            playerPreferences.rememberSubtitle(option.language, option.rawLabel)
            subtitlesEnabled = true
            controller.selectSubtitle(option)
        }
        activeDialog = PlayerDialog.NONE
        revealControls()
    }

    fun chooseVideoQuality(option: VideoQualityOption?) {
        val currentPlayback = playback ?: return
        val controller = PlaybackTrackController(currentPlayback.player)
        if (option == null) {
            selectedVideoQualityKey = null
            controller.selectMaxVideoQuality()
        } else {
            selectedVideoQualityKey = option.key
            controller.selectVideoQuality(option)
        }
        activeDialog = PlayerDialog.NONE
        revealControls()
    }

    fun chooseAudioTrack(option: AudioTrackOption) {
        val currentPlayback = playback ?: return
        PlaybackTrackController(currentPlayback.player).selectAudioTrack(option)
        activeDialog = PlayerDialog.NONE
        revealControls()
    }

    fun chooseSpeed(speed: Float) {
        playbackSpeed = speed
        playback?.player?.setPlaybackSpeed(speed)
        activeDialog = PlayerDialog.NONE
        revealControls()
    }

    val castScope = rememberCoroutineScope()

    fun castToDevice(deviceId: String) {
        val baseChannel = channel ?: playableChannel ?: return
        castScope.launch {
            // Re-prepare portal channels right before casting so short-lived or single-use
            // Stalker create_link / Bearer tokens are fresh even after watching on the phone.
            val freshChannel = withContext(Dispatchers.IO) {
                runCatching { AppModule.playlists.prepareChannel(playlistId, baseChannel) }.getOrNull()
            } ?: playableChannel ?: baseChannel
            val matchingPlayback = playback?.takeIf { it.sourceUrl == freshChannel.url }
            val request = castRequestFor(freshChannel, matchingPlayback, liveNow)
            castController.castTo(deviceId, request)
        }
    }

    DisposableEffect(castController) {
        castController.startDiscovery()
        onDispose { castController.stopDiscovery() }
    }

    var castHoldsPlayback by remember { mutableStateOf(false) }
    // The phone keeps playing until the receiver confirms the channel is running on the TV, so a
    // load the receiver turns down never leaves the viewer with a black screen. It comes back at
    // the live edge once the cast session ends - whether the receiver or our Stop button ended
    // it, or the connection failed.
    LaunchedEffect(castState.playing, playback) {
        val currentPlayer = playback?.player ?: return@LaunchedEffect
        if (castState.playing) {
            castHoldsPlayback = true
            currentPlayer.playWhenReady = false
            currentPlayer.stop()
            buffering = false
        }
    }

    // Release the phone player early if a single-connection portal rejects the concurrent cast pull.
    var lastHandledReleaseToken by remember {
        mutableStateOf(castController.state.value.releaseLocalStreamToken)
    }
    LaunchedEffect(castState.releaseLocalStreamToken) {
        if (castState.releaseLocalStreamToken > lastHandledReleaseToken) {
            lastHandledReleaseToken = castState.releaseLocalStreamToken
            val currentPlayer = playback?.player ?: return@LaunchedEffect
            castHoldsPlayback = true
            currentPlayer.playWhenReady = false
            currentPlayer.stop()
            buffering = false
        }
    }

    LaunchedEffect(castState.castActive, castState.busy, playback) {
        val currentPlayer = playback?.player ?: return@LaunchedEffect
        if (!castState.castActive && !castState.busy && castHoldsPlayback) {
            castHoldsPlayback = false
            currentPlayer.seekToDefaultPosition()
            currentPlayer.prepare()
            currentPlayer.playWhenReady = true
            buffering = true
        }
    }

    // Selecting a device closes the chooser once its session is live rather than still connecting.
    LaunchedEffect(castState.castActive, castState.busy) {
        if (castState.castActive && !castState.busy && activeDialog == PlayerDialog.CAST) {
            activeDialog = PlayerDialog.NONE
        }
    }

    val epgRevision by AppModule.epg.guideRevision.collectAsState()

    // Zapping order matches the mobile channel list: the playlist's channel order with hidden
    // groups removed, so a two-finger swipe never lands on a channel hidden from the list.
    LaunchedEffect(playlistId) {
        zapChannelIds = withContext(Dispatchers.IO) {
            val hidden = AppModule.playlists.hiddenGroups(playlistId)
            AppModule.playlists.channels(playlistId)
                .filterOutHiddenGroups(hidden)
                .map { it.id }
        }
    }

    LaunchedEffect(activeChannelId) {
        val targetId = activeChannelId
        channel = withContext(Dispatchers.IO) {
            AppModule.playlists.channels(playlistId).firstOrNull { it.id == targetId }
        }
        if (channel == null) {
            error = "Channel not found in this playlist"
        }
    }

    LaunchedEffect(channel?.id, epgRevision) {
        val resolved = channel ?: return@LaunchedEffect
        liveNow = withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            AppModule.epg.guideForChannels(
                playlistId,
                now - 60_000L,
                now + 60_000L,
                setOf(resolved.guideKey),
            )[resolved.guideKey]?.any { it.isLiveAt(now) } == true
        }
    }

    // Immersive playback and the requested orientation are restored on the way out, so the rest of
    // the app follows the device sensor again after a fullscreen session.
    DisposableEffect(Unit) {
        val activity = context as? Activity
        val window = activity?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        controller?.let {
            it.hide(WindowInsetsCompat.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        val previousKeepScreenOn = view.keepScreenOn
        view.keepScreenOn = true
        onDispose {
            view.keepScreenOn = previousKeepScreenOn
            controller?.show(WindowInsetsCompat.Type.systemBars())
            clearBrightnessOverride(window)
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    LaunchedEffect(channel?.id, retryToken) {
        playback = null
        playableChannel = null
        buffering = true
        error = null
        availableTracks = PlaybackTracks()
        selectedVideoQualityKey = null
        playbackSpeed = 1f
        activeDialog = PlayerDialog.NONE
        val current = channel ?: return@LaunchedEffect
        streamInfo = PlaybackStreamInfo(streamUrl = current.url)
        var session: ChannelPlayback? = null
        try {
            // A portal channel stores the middleware command, not a URL. Resolving it here — not
            // when the channel list was cached — keeps the session token fresh for every play.
            val playable = withContext(Dispatchers.IO) {
                AppModule.playlists.prepareChannel(playlistId, current)
            }
            playableChannel = playable
            streamInfo = PlaybackStreamInfo(streamUrl = playable.url)
            val subtitlesAtCreate = playerPreferences.subtitlesEnabled
            subtitlesEnabled = subtitlesAtCreate
            val created = PlayerFactory.create(
                context = context,
                channel = playable,
                httpClient = AppModule.httpClient(),
                subtitlesEnabled = subtitlesAtCreate,
                preferredSubtitleLanguage = playerPreferences.preferredSubtitleLanguage,
            )
            session = created
            playback = created
            val trackController = PlaybackTrackController(created.player)
            var subtitlePreferenceApplied = false

            fun refreshStreamInfo() {
                streamInfo = buildPlaybackStreamInfo(
                    videoFormat = created.player.videoFormat,
                    audioFormat = created.player.audioFormat,
                    videoSize = created.player.videoSize,
                    playbackUrl = created.playbackUrl,
                    sourceUrl = created.sourceUrl,
                    mimeType = created.mimeType,
                )
            }

            refreshStreamInfo()
            created.player.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    buffering = playbackState == Player.STATE_BUFFERING
                    if (playbackState == Player.STATE_READY) refreshStreamInfo()
                }

                override fun onTracksChanged(tracks: Tracks) {
                    availableTracks = PlaybackTrackReader.read(tracks)
                    refreshStreamInfo()
                    val chosenQuality = selectedVideoQualityKey
                    if (chosenQuality != null &&
                        availableTracks.videoOptions.none { it.key == chosenQuality }
                    ) {
                        // The rendition the viewer picked is gone after a track refresh; fall back
                        // to the default (highest supported) instead of showing a dead label.
                        selectedVideoQualityKey = null
                        trackController.selectMaxVideoQuality()
                    }
                    if (subtitlesEnabled && !subtitlePreferenceApplied) {
                        val preferred = availableTracks.preferredSubtitle(
                            language = playerPreferences.preferredSubtitleLanguage,
                            label = playerPreferences.preferredSubtitleLabel,
                        )
                        if (preferred != null) {
                            subtitlePreferenceApplied = true
                            trackController.selectSubtitle(preferred)
                        }
                    }
                }

                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    refreshStreamInfo()
                }

                override fun onPlayerError(e: PlaybackException) {
                    buffering = false
                    error = PlaybackErrorFormatter.describe(e)
                }
            })
            created.player.prepare()
            val castNow = castController.state.value
            if (castNow.castActive || castNow.busy) {
                // The phone opened this channel while a receiver was already casting or a route
                // was connecting: send the new channel to the TV and let the receiver confirm
                // playback before the local player yields.
                castController.loadCurrentChannelIfCasting(
                    castRequestFor(playable, created, liveNow),
                )
                if (castNow.playing) {
                    castHoldsPlayback = true
                    created.player.playWhenReady = false
                    created.player.stop()
                    buffering = false
                }
            } else {
                created.player.playWhenReady = true
            }
            awaitCancellation()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            buffering = false
            error = failure.message ?: "Couldn't prepare the stream"
        } finally {
            playback = null
            session?.release()
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { ctx ->
                SubtitleSafePlayerView(ctx).apply {
                    useController = true
                    // Five seconds of playback without a touch and every control leaves the screen,
                    // including the Compose chrome mirrored from this listener.
                    controllerShowTimeoutMs = 5_000
                    // Disable media3's "show forever while paused/ended" behavior: every reveal,
                    // including a tap while paused, must still expire after the same five seconds.
                    setControllerAutoShow(false)
                    setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                    // Subtitles, audio tracks, and speed live in the Compose overlay row; the
                    // native CC button would duplicate them and the settings cog's popup renders
                    // underneath that overlay window, so both leave the controller bar.
                    setShowSubtitleButton(false)
                    val settingsId = resources.getIdentifier("exo_settings", "id", ctx.packageName)
                    if (settingsId != 0) {
                        findViewById<View>(settingsId)?.visibility = View.GONE
                    }
                    setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
                        controlsVisible = visibility == View.VISIBLE
                    })
                    this.resizeMode = resizeMode
                    setBackgroundColor(android.graphics.Color.BLACK)
                    playerView.value = this
                }
            },
            update = { view ->
                val next = playback?.player
                if (view.player !== next) {
                    view.player = next
                    // Autoplay flips playWhenReady before the view is attached, so media3's own
                    // auto-show would skip the controller and leave the chrome pending forever.
                    // When the overlay is hidden and zapping swaps players, keep it hidden so the
                    // next two-finger swipe still lands on the gesture layer.
                    if (next != null) {
                        if (controlsVisible) view.showController() else view.hideController()
                    }
                }
                view.resizeMode = resizeMode
            },
            modifier = Modifier.fillMaxSize(),
        )

        // PlayerView's native click target can be swallowed by the SurfaceView/Compose interop
        // bridge, so the hidden state gets an explicit, transparent gesture surface. It is removed
        // while the controller is visible so the native play, seek, and fullscreen controls stay
        // usable. While hidden, a single-finger tap brings the overlay back; a slow one-finger
        // vertical drag adjusts volume on the left half and brightness on the right half, with the
        // bar HUD drawn over the video; a two-finger vertical swipe zaps: down = next channel,
        // up = previous channel (wrapping at both ends of the playlist).
        if (!controlsVisible) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(activeChannelId, zapChannelIds) {
                        val swipeThreshold = 72.dp.toPx()
                        val touchSlop = viewConfiguration.touchSlop
                        awaitEachGesture {
                            val widthPx = size.width.toFloat()
                            val rangePx = maxOf(1f, size.height * PlayerAdjustMath.DRAG_RANGE_FRACTION)
                            val down = awaitFirstDown(requireUnconsumed = false)
                            down.consume()
                            val zone = PlayerAdjustMath.zoneFor(down.position.x, widthPx)
                            val startFraction = readAdjustFraction(context, audioManager, zone)
                            var maxPointers = 1
                            var singleMoved = false
                            var twoFingerStartY: Float? = null
                            var swipeFired = false
                            var adjusting = false
                            while (true) {
                                val event = awaitPointerEvent()
                                val pressed = event.changes.filter { it.pressed }
                                if (pressed.isEmpty()) {
                                    if (adjusting) {
                                        endAdjust()
                                    } else if (!swipeFired && maxPointers == 1 && !singleMoved) {
                                        revealControls()
                                    }
                                    event.changes.forEach { it.consume() }
                                    break
                                }
                                val count = pressed.size
                                if (count > maxPointers) maxPointers = count
                                if (count >= 2) {
                                    singleMoved = true
                                    if (adjusting) {
                                        // A second finger hands the gesture to channel zapping;
                                        // leave the level where the finger left it and drop the HUD.
                                        adjusting = false
                                        endAdjust()
                                    }
                                    var ySum = 0f
                                    pressed.forEach { ySum += it.position.y }
                                    val centroidY = ySum / count
                                    val startY = twoFingerStartY
                                    if (startY == null) {
                                        twoFingerStartY = centroidY
                                    } else if (!swipeFired) {
                                        val dy = centroidY - startY
                                        if (abs(dy) >= swipeThreshold) {
                                            swipeFired = true
                                            event.changes.forEach { it.consume() }
                                            switchChannel(if (dy > 0f) 1 else -1)
                                        }
                                    }
                                } else {
                                    // Back to one finger: restart any later two-finger baseline.
                                    twoFingerStartY = null
                                    if (maxPointers == 1 && !swipeFired) {
                                        val change = pressed.first()
                                        val dx = change.position.x - down.position.x
                                        val dy = change.position.y - down.position.y
                                        if (!adjusting && !singleMoved &&
                                            dx * dx + dy * dy > touchSlop * touchSlop
                                        ) {
                                            singleMoved = true
                                            // Only a vertical drag adjusts; horizontal swipes stay inert.
                                            if (abs(dy) > abs(dx)) {
                                                adjusting = true
                                                beginAdjust()
                                            }
                                        }
                                        if (adjusting) {
                                            val fraction = PlayerAdjustMath.draggedFraction(
                                                start = startFraction,
                                                dragUpPx = -dy,
                                                rangePx = rangePx,
                                            )
                                            updateAdjust(zone, fraction)
                                        }
                                    }
                                }
                            }
                        }
                    },
            )
        }

        adjustHud?.let { hud ->
            PlayerAdjustHudOverlay(hud)
        }

        // A stall must stay visible even after the control overlay has auto-hidden, otherwise a
        // buffering stream looks like a frozen picture with no indication anything is happening.
        if (buffering && error == null) {
            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.Center),
                color = MaterialTheme.colorScheme.secondary,
            )
        }

        AnimatedVisibility(
            visible = controlsVisible,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(top = 8.dp)
                    .background(
                        androidx.compose.ui.graphics.Brush.verticalGradient(
                            listOf(Color.Black.copy(alpha = 0.65f), Color.Transparent),
                        ),
                    )
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Color.White)
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        text = channel?.name ?: "Loading…",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = channel?.groupTitle.orEmpty(),
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White.copy(alpha = 0.7f),
                        maxLines = 1,
                    )
                }
                IconButton(
                    onClick = {
                        castController.clearError()
                        if (LocalNetworkAccess.required() && !LocalNetworkAccess.granted(context)) {
                            localNetworkLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                        } else {
                            activeDialog = PlayerDialog.CAST
                        }
                    },
                ) {
                    Icon(
                        imageVector = if (castState.castActive || castState.busy) {
                            Icons.Filled.CastConnected
                        } else {
                            Icons.Filled.Cast
                        },
                        contentDescription = when {
                            castState.connectedDeviceName != null ->
                                "Cast: connected to ${castState.connectedDeviceName}"
                            else -> "Cast"
                        },
                        tint = if (castState.castActive) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            Color.White
                        },
                    )
                }
                if (liveNow) {
                    LiveBadge()
                }
            }
        }

        error?.let { message ->
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .background(Color.Black.copy(alpha = 0.82f))
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Playback error",
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White,
                )
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White.copy(alpha = 0.8f),
                    modifier = Modifier.width(280.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = {
                        error = null
                        buffering = true
                        retryToken++
                    }) { Text("Retry") }
                    Button(onClick = onBack) { Text("Back") }
                }
            }
        }

        if (castState.castActive || castState.busy) {
            Popup(
                alignment = Alignment.Center,
                properties = PopupProperties(
                    focusable = false,
                    dismissOnBackPress = false,
                    dismissOnClickOutside = false,
                ),
            ) {
                Column(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.Black.copy(alpha = 0.72f))
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = if (castState.busy) {
                            "Connecting to ${castState.connectingDeviceName}…"
                        } else {
                            "Casting to ${castState.connectedDeviceName}"
                        },
                        color = Color.White,
                        style = MaterialTheme.typography.titleSmall,
                    )
                    if (castState.castActive) {
                        TextButton(onClick = { castController.stopCasting() }) {
                            Text("Stop casting")
                        }
                    }
                }
            }
        }

        // The native PlayerView is an embedded Android view and consumes every touch inside its
        // bounds, so Compose content drawn over it never receives the tap. These controls live in
        // their own popup window instead, which sits above the video and takes its own touches;
        // outside the row, touches still reach the transport controls underneath.
        if (controlsVisible) {
            // Media3's seek bar slot (exo_styled_progress_layout_height 48dp) sits 52dp above the
            // window bottom and the bottom bar owns the 60dp below it. Anchoring the row's bottom
            // 8dp above that slot clears the seek bar and the time text underneath it.
            val controlOffset = with(LocalDensity.current) {
                IntOffset(x = -10.dp.roundToPx(), y = -108.dp.roundToPx())
            }
            Popup(
                alignment = Alignment.BottomEnd,
                offset = controlOffset,
                properties = PopupProperties(
                    focusable = false,
                    dismissOnBackPress = false,
                    dismissOnClickOutside = false,
                ),
            ) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.Black.copy(alpha = 0.5f))
                        .padding(horizontal = 2.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OverlayControl(
                        icon = if (subtitlesEnabled) Icons.Filled.Subtitles else Icons.Filled.SubtitlesOff,
                        label = subtitleButtonLabel,
                        contentDescription = "Subtitles: $subtitleButtonLabel",
                        onClick = {
                            revealControls()
                            activeDialog = PlayerDialog.SUBTITLES
                        },
                    )
                    OverlayControl(
                        icon = Icons.Filled.HighQuality,
                        label = qualityButtonLabel,
                        contentDescription = "Video quality: $qualityButtonLabel",
                        enabled = availableTracks.videoOptions.isNotEmpty(),
                        onClick = {
                            revealControls()
                            activeDialog = PlayerDialog.QUALITY
                        },
                    )
                    OverlayControl(
                        icon = Icons.Filled.Audiotrack,
                        label = audioButtonLabel,
                        contentDescription = "Audio track: $audioButtonLabel",
                        enabled = availableTracks.audioOptions.isNotEmpty(),
                        onClick = {
                            revealControls()
                            activeDialog = PlayerDialog.AUDIO
                        },
                    )
                    OverlayControl(
                        icon = Icons.Filled.Info,
                        label = "Info",
                        contentDescription = "Stream information",
                        onClick = {
                            revealControls()
                            activeDialog = PlayerDialog.INFO
                        },
                    )
                    OverlayControl(
                        icon = Icons.Filled.Speed,
                        label = speedButtonLabel,
                        contentDescription = "Playback speed: $speedButtonLabel",
                        enabled = playback != null,
                        onClick = {
                            revealControls()
                            activeDialog = PlayerDialog.SPEED
                        },
                    )
                    OverlayControl(
                        icon = Icons.Filled.AspectRatio,
                        label = resizeLabel(resizeMode),
                        contentDescription = "Video size: ${resizeLabel(resizeMode)}",
                        onClick = {
                            revealControls()
                            resizeMode = nextResizeMode(resizeMode)
                        },
                    )
                    OverlayControl(
                        icon = Icons.Filled.ScreenRotation,
                        label = if (landscape) "Portrait" else "Landscape",
                        contentDescription = if (landscape) "Rotate to portrait" else "Rotate to landscape",
                        onClick = {
                            revealControls()
                            val activity = context as? Activity ?: return@OverlayControl
                            activity.requestedOrientation = if (landscape) {
                                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                            } else {
                                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                            }
                        },
                    )
                }
            }
        }

        when (activeDialog) {
            PlayerDialog.SUBTITLES -> SubtitlesDialog(
                options = availableTracks.subtitleOptions,
                selectedKey = if (subtitlesEnabled) selectedSubtitle?.key else null,
                onChoose = ::chooseSubtitle,
                onDismiss = {
                    activeDialog = PlayerDialog.NONE
                    revealControls()
                },
            )

            PlayerDialog.QUALITY -> VideoQualityDialog(
                options = availableTracks.videoOptions,
                selectedKey = selectedVideoQualityKey,
                onChoose = ::chooseVideoQuality,
                onDismiss = {
                    activeDialog = PlayerDialog.NONE
                    revealControls()
                },
            )

            PlayerDialog.AUDIO -> AudioTrackDialog(
                options = availableTracks.audioOptions,
                selectedKey = selectedAudio?.key,
                onChoose = ::chooseAudioTrack,
                onDismiss = {
                    activeDialog = PlayerDialog.NONE
                    revealControls()
                },
            )

            PlayerDialog.INFO -> StreamInfoDialog(
                info = streamInfo,
                fallbackUrl = channel?.url.orEmpty(),
                onDismiss = {
                    activeDialog = PlayerDialog.NONE
                    revealControls()
                },
            )

            PlayerDialog.SPEED -> SpeedDialog(
                currentSpeed = playbackSpeed,
                onChoose = ::chooseSpeed,
                onDismiss = {
                    activeDialog = PlayerDialog.NONE
                    revealControls()
                },
            )

            PlayerDialog.CAST -> CastDialog(
                state = castState,
                onSelect = ::castToDevice,
                onStop = { castController.stopCasting() },
                onSearch = { castController.searchForDevices() },
                onDismiss = {
                    activeDialog = PlayerDialog.NONE
                    revealControls()
                },
            )

            PlayerDialog.NONE -> Unit
        }
    }
}

/**
 * One zapping step through [channelIds] with wrap-around: +1 is the next channel, -1 the
 * previous one. A current id missing from the list (for example a channel hidden after playback
 * started) resolves to the first channel when stepping forward and the last when stepping back.
 */
internal fun channelAtStep(channelIds: List<String>, currentId: String, step: Int): String? {
    if (channelIds.isEmpty()) return null
    val index = channelIds.indexOf(currentId)
    if (index < 0) return if (step >= 0) channelIds.first() else channelIds.last()
    val next = Math.floorMod(index + step, channelIds.size)
    return channelIds[next]
}

@Composable
private fun OverlayControl(
    icon: ImageVector,
    label: String,
    contentDescription: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.padding(horizontal = 4.dp),
    ) {
        IconButton(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier.size(44.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = Color.White.copy(alpha = if (enabled) 1f else 0.35f),
                modifier = Modifier.size(22.dp),
            )
        }
        Text(
            text = label,
            color = Color.White.copy(alpha = if (enabled) 0.8f else 0.35f),
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 9.sp),
            maxLines = 1,
            modifier = Modifier.padding(bottom = 4.dp),
        )
    }
}

private enum class PlayerDialog { NONE, SUBTITLES, QUALITY, AUDIO, INFO, SPEED, CAST }

/**
 * The receiver pulls the stream itself, so it needs a URL it can fetch and a content type it
 * knows. The player already resolved both; when the cast happens before playback resolved, the
 * playlist's `manifest_type` answers first and the endpoint is asked last.
 */
private suspend fun castRequestFor(
    channel: Channel,
    playback: ChannelPlayback?,
    liveNow: Boolean,
): CastMediaRequest {
    val url = playback?.playbackUrl?.takeIf { it.isNotBlank() } ?: channel.url
    val mime = playback?.castMimeType
        ?: playback?.mimeType
        ?: manifestContentType(channel.manifestType)
        ?: probeCastMime(url, channel)
    return CastMediaRequest(
        url = url,
        mimeType = mime,
        title = channel.name,
        subtitle = channel.groupTitle?.takeIf { it.isNotBlank() },
        live = isLiveCastStream(liveNow, mime, url),
        manifestHeaders = castManifestHeaders(channel),
        segmentHeaders = castSegmentHeaders(channel),
        clearKeys = castClearKeys(channel),
        sampleAesKiv = castSampleAesKiv(channel),
        clearKeyLicenseUrl = castClearKeyLicenseUrl(channel),
        licenseHeaders = channel.licenseHeaders,
    )
}

/**
 * The ClearKey pairs the channel declares. The receiver cannot use them; the phone opens the
 * stream with them and republishes it in the clear.
 */
private fun castClearKeys(channel: Channel): List<ClearKey> {
    val declared = channel.licenseType?.lowercase().orEmpty()
    val raw = channel.licenseKey?.trim().orEmpty()
    if (raw.isEmpty()) return emptyList()
    ClearKeys.parse(raw)?.takeIf {
        declared.isEmpty() || declared.contains("clearkey") || raw.contains(':')
    }?.let { return it }
    return SampleAesKeys.materialFor(channel.licenseType, channel.licenseKey)?.keys.orEmpty()
}

private fun castSampleAesKiv(channel: Channel): ByteArray? =
    SampleAesKeys.materialFor(channel.licenseType, channel.licenseKey)?.kiv

/** ClearKey HTTP licence endpoint when `license_type=clearkey` points to a server URL. */
private fun castClearKeyLicenseUrl(channel: Channel): String? {
    val declared = channel.licenseType?.lowercase().orEmpty()
    if (!declared.contains("clearkey")) return null
    val explicit = channel.licenseUrl?.trim().orEmpty()
    if (explicit.startsWith("http://", true) || explicit.startsWith("https://", true)) return explicit
    val rawKey = channel.licenseKey?.trim().orEmpty()
    return rawKey.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
}

/**
 * The request headers the local player sends for the manifest itself: generic channel headers,
 * `stream_headers` (which apply to every request), and `manifest_headers`.
 */
private fun castManifestHeaders(channel: Channel): Map<String, String> {
    val headers = LinkedHashMap<String, String>()
    channel.headers.forEach { (key, value) -> if (value.isNotBlank()) headers[key] = value }
    channel.streamHeaders.forEach { (key, value) -> if (value.isNotBlank()) headers[key] = value }
    channel.manifestHeaders.forEach { (key, value) -> if (value.isNotBlank()) headers[key] = value }
    return headers
}

/** The request headers every media request carries. */
private fun castSegmentHeaders(channel: Channel): Map<String, String> {
    val headers = LinkedHashMap<String, String>()
    channel.headers.forEach { (key, value) -> if (value.isNotBlank()) headers[key] = value }
    channel.streamHeaders.forEach { (key, value) -> if (value.isNotBlank()) headers[key] = value }
    return headers
}

/**
 * Asks the endpoint what it serves when neither the player nor the playlist says. The probe
 * reads the same resource the player would and never decodes it.
 */
private suspend fun probeCastMime(url: String, channel: Channel): String? {
    val headers = castManifestHeaders(channel)
    return withContext(Dispatchers.IO) {
        val client = AppModule.httpClient()
        runCatching { StreamTypeDetector.detect(client, url, headers) }.getOrNull()
            ?: probeProgressiveCastMime(client, url, headers)
    }
}

private fun probeProgressiveCastMime(
    client: okhttp3.OkHttpClient,
    url: String,
    headers: Map<String, String>,
): String? {
    if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return null
    val request = okhttp3.Request.Builder()
        .url(url)
        .get()
        .apply {
            headers.forEach { (name, value) ->
                if (name.isNotBlank() && value.isNotBlank()) runCatching { header(name, value) }
            }
        }
        .build()
    val probeClient = client.newBuilder()
        .callTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
        .build()
    return runCatching {
        probeClient.newCall(request).execute().use { response ->
            val ct = response.header("Content-Type")
            val source = response.body?.source()
            val prefix = if (source == null) {
                ByteArray(0)
            } else {
                val buf = ByteArray(1024)
                var count = 0
                while (count < buf.size) {
                    val read = source.read(buf, count, buf.size - count)
                    if (read <= 0) break
                    count += read
                }
                buf.copyOf(count)
            }
            detectProgressiveCastContentType(ct, prefix)
        }
    }.getOrNull()
}

@Composable
private fun CastDialog(
    state: CastUiState,
    onSelect: (String) -> Unit,
    onStop: () -> Unit,
    onSearch: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Cast to device") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                if (!state.available) {
                    Text(
                        text = "Casting isn't available on this device. Google Play services or a DLNA renderer on your Wi-Fi network are required.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                } else {
                    if (state.connectedDeviceName != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = "Connected to ${state.connectedDeviceName}",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Text(
                                    text = if (state.playing) {
                                        "Playing on the cast device. Stop casting to resume here."
                                    } else {
                                        "Waiting for the cast device to start this channel."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            TextButton(onClick = onStop) { Text("Stop") }
                        }
                        HorizontalDivider(color = Color.White.copy(alpha = 0.08f))
                    }
                    if (state.connectingDeviceName != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                            )
                            Text(
                                text = "Connecting to ${state.connectingDeviceName}…",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    if (state.devices.isEmpty()) {
                        Text(
                            text = "No cast devices found yet. Make sure your phone is on the same Wi-Fi network as your Chromecast, Android TV or DLNA TV.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    } else {
                        state.devices.forEach { device ->
                            CastDeviceRow(
                                device = device,
                                onSelect = { onSelect(device.id) },
                            )
                        }
                    }
                    state.error?.let { message ->
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            Row {
                if (state.available) {
                    TextButton(onClick = onSearch) { Text("Search") }
                }
                TextButton(onClick = onDismiss) { Text("Close") }
            }
        },
    )
}

@Composable
private fun CastDeviceRow(
    device: CastDeviceOption,
    onSelect: () -> Unit,
) {
    val selectable = device.enabled && !device.selected && !device.connecting
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = selectable, onClick = onSelect)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = if (device.selected) Icons.Filled.CastConnected else Icons.Filled.Cast,
            contentDescription = null,
            tint = when {
                device.selected -> MaterialTheme.colorScheme.primary
                device.enabled -> MaterialTheme.colorScheme.onSurface
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        Column(Modifier.weight(1f)) {
            Text(
                text = device.name,
                style = MaterialTheme.typography.bodyLarge,
                color = if (device.enabled) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            if (device.description.isNotBlank() && device.description != device.name) {
                Text(
                    text = device.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        when {
            device.selected -> Text(
                text = "Connected",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            device.connecting -> CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
            )
        }
    }
}

@Composable
private fun SubtitlesDialog(
    options: List<SubtitleOption>,
    selectedKey: String?,
    onChoose: (SubtitleOption?) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Subtitles") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                TrackChoiceRow(
                    label = "Off",
                    detail = "Turn subtitles off for this and every other stream",
                    selected = selectedKey == null,
                    onClick = { onChoose(null) },
                )
                HorizontalDivider(color = Color.White.copy(alpha = 0.08f))
                if (options.isEmpty()) {
                    Text(
                        text = "This stream has no subtitle tracks.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                } else {
                    options.forEach { option ->
                        TrackChoiceRow(
                            label = option.label,
                            detail = option.detail.orEmpty(),
                            selected = option.key == selectedKey,
                            onClick = { onChoose(option) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Done") }
        },
    )
}

@Composable
private fun VideoQualityDialog(
    options: List<VideoQualityOption>,
    selectedKey: String?,
    onChoose: (VideoQualityOption?) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Video quality") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                TrackChoiceRow(
                    label = "Max",
                    detail = "Highest quality this device can decode",
                    selected = selectedKey == null,
                    onClick = { onChoose(null) },
                )
                HorizontalDivider(color = Color.White.copy(alpha = 0.08f))
                if (options.isEmpty()) {
                    Text(
                        text = "This stream advertises a single quality.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                } else {
                    options.forEach { option ->
                        TrackChoiceRow(
                            label = option.label,
                            detail = option.detail,
                            selected = option.key == selectedKey,
                            onClick = { onChoose(option) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Done") }
        },
    )
}

@Composable
private fun AudioTrackDialog(
    options: List<AudioTrackOption>,
    selectedKey: String?,
    onChoose: (AudioTrackOption) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Audio track") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                if (options.isEmpty()) {
                    Text(
                        text = "This stream has no selectable audio tracks.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                } else {
                    options.forEach { option ->
                        TrackChoiceRow(
                            label = option.label,
                            detail = option.detail.orEmpty(),
                            selected = option.key == selectedKey,
                            onClick = { onChoose(option) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Done") }
        },
    )
}

@Composable
private fun SpeedDialog(
    currentSpeed: Float,
    onChoose: (Float) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Playback speed") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                PLAYBACK_SPEEDS.forEach { speed ->
                    TrackChoiceRow(
                        label = playbackSpeedLabel(speed),
                        detail = if (speed == 1f) "Normal speed" else "",
                        selected = speed == currentSpeed,
                        onClick = { onChoose(speed) },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Done") }
        },
    )
}

@Composable
private fun StreamInfoDialog(
    info: PlaybackStreamInfo,
    fallbackUrl: String,
    onDismiss: () -> Unit,
) {
    val url = info.streamUrl.ifBlank { fallbackUrl }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Stream information") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                InfoRow(label = "Resolution", value = info.resolution)
                InfoRow(label = "Frame rate", value = info.frameRate)
                InfoRow(label = "Video", value = info.videoDetail)
                InfoRow(label = "Audio", value = info.audioDetail)
                InfoRow(label = "Format", value = info.streamType)
                HorizontalDivider(color = Color.White.copy(alpha = 0.08f))
                InfoUrl(label = "Stream URL", value = url)
                info.sourceUrl?.let { source -> InfoUrl(label = "Playlist URL", value = source) }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}

@Composable
private fun InfoRow(label: String, value: String) {
    Column {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(text = value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun InfoUrl(label: String, value: String) {
    Column {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SelectionContainer {
            Text(
                text = value.ifBlank { "Not provided" },
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

@Composable
private fun TrackChoiceRow(
    label: String,
    detail: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(modifier = Modifier.padding(start = 8.dp)) {
            Text(text = label, style = MaterialTheme.typography.bodyLarge)
            if (detail.isNotBlank()) {
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private fun resizeLabel(mode: Int): String = when (mode) {
    AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> "Zoom"
    AspectRatioFrameLayout.RESIZE_MODE_FILL -> "Stretch"
    else -> "Fit"
}

private fun nextResizeMode(mode: Int): Int = when (mode) {
    AspectRatioFrameLayout.RESIZE_MODE_FIT -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
    AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_FILL
    else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
}


