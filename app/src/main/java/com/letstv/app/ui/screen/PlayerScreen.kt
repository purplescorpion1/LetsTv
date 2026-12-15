package com.letstv.app.ui.screen

import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.view.View
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.ScreenRotation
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import com.letstv.app.data.model.Channel
import com.letstv.app.data.player.ChannelPlayback
import com.letstv.app.data.player.PlaybackStreamInfo
import com.letstv.app.data.player.PlaybackTrackController
import com.letstv.app.data.player.PlaybackTrackReader
import com.letstv.app.data.player.PlaybackTracks
import com.letstv.app.data.player.PlayerFactory
import com.letstv.app.data.player.SubtitleOption
import com.letstv.app.data.player.VideoQualityOption
import com.letstv.app.data.player.buildPlaybackStreamInfo
import com.letstv.app.di.AppModule
import com.letstv.app.ui.components.LiveBadge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext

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

    var channel by remember { mutableStateOf<Channel?>(null) }
    var playback by remember { mutableStateOf<ChannelPlayback?>(null) }
    var buffering by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var retryToken by remember { mutableStateOf(0) }
    var liveNow by remember { mutableStateOf(false) }
    var resizeMode by remember { mutableStateOf(AspectRatioFrameLayout.RESIZE_MODE_FIT) }
    var subtitlesEnabled by remember { mutableStateOf(playerPreferences.subtitlesEnabled) }
    var availableTracks by remember { mutableStateOf(PlaybackTracks()) }
    var selectedVideoQualityKey by remember { mutableStateOf<String?>(null) }
    var activeDialog by remember { mutableStateOf(PlayerDialog.NONE) }
    var streamInfo by remember { mutableStateOf(PlaybackStreamInfo()) }
    // The PlayerView controller is the single source of truth for chrome visibility: its built-in
    // 5 s timeout hides the transport bar, the visibility listener mirrors that into the Compose
    // overlay, and a tap on the video toggles both back on. Two separate timers would drift apart.
    var controlsVisible by remember { mutableStateOf(true) }
    val playerView = remember { mutableStateOf<PlayerView?>(null) }

    val selectedSubtitle = availableTracks.subtitleOptions.firstOrNull { it.isSelected }
    val subtitleButtonLabel = when {
        !subtitlesEnabled -> "Off"
        selectedSubtitle != null -> selectedSubtitle.label.substringBefore(" · ")
        else -> "On"
    }
    val qualityButtonLabel = selectedVideoQualityKey
        ?.let { key -> availableTracks.videoOptions.firstOrNull { it.key == key }?.label }
        ?: "Max"

    fun revealControls() {
        playerView.value?.showController()
        controlsVisible = true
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

    val epgRevision by AppModule.epg.guideRevision.collectAsState()

    LaunchedEffect(channelId) {
        channel = withContext(Dispatchers.IO) {
            AppModule.playlists.channels(playlistId).firstOrNull { it.id == channelId }
        }
        if (channel == null) {
            error = "Channel not found in this playlist"
        }
    }

    LaunchedEffect(channel?.id, epgRevision) {
        val resolved = channel ?: return@LaunchedEffect
        liveNow = withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            AppModule.epg.guide(playlistId, now - 60_000L, now + 60_000L)[resolved.guideKey]
                ?.any { it.isLiveAt(now) } == true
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
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    LaunchedEffect(channel?.id, retryToken) {
        playback = null
        buffering = true
        error = null
        availableTracks = PlaybackTracks()
        selectedVideoQualityKey = null
        activeDialog = PlayerDialog.NONE
        val current = channel ?: return@LaunchedEffect
        streamInfo = PlaybackStreamInfo(streamUrl = current.url)
        var session: ChannelPlayback? = null
        try {
            val subtitlesAtCreate = playerPreferences.subtitlesEnabled
            subtitlesEnabled = subtitlesAtCreate
            val created = PlayerFactory.create(
                context = context,
                channel = current,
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
            created.player.playWhenReady = true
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
                PlayerView(ctx).apply {
                    useController = true
                    // Five seconds of playback without a touch and every control leaves the screen,
                    // including the Compose chrome mirrored from this listener.
                    controllerShowTimeoutMs = 5_000
                    // Disable media3's "show forever while paused/ended" behavior: every reveal,
                    // including a tap while paused, must still expire after the same five seconds.
                    setControllerAutoShow(false)
                    setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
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
                    if (next != null) view.showController()
                }
                view.resizeMode = resizeMode
            },
            modifier = Modifier.fillMaxSize(),
        )

        // PlayerView's native click target can be swallowed by the SurfaceView/Compose interop
        // bridge, so the hidden state gets an explicit, transparent tap target. It is removed while
        // the controller is visible so the native play, seek, and fullscreen controls stay usable.
        if (!controlsVisible) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures { revealControls() }
                    },
            )
        }

        if (buffering && error == null && controlsVisible) {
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

        // The native PlayerView is an embedded Android view and consumes every touch inside its
        // bounds, so Compose content drawn over it never receives the tap. These controls live in
        // their own popup window instead, which sits above the video and takes its own touches;
        // outside the row, touches still reach the transport controls underneath.
        if (controlsVisible) {
            val controlOffset = with(LocalDensity.current) {
                IntOffset(x = -10.dp.roundToPx(), y = -74.dp.roundToPx())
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
                        icon = Icons.Filled.Info,
                        label = "Info",
                        contentDescription = "Stream information",
                        onClick = {
                            revealControls()
                            activeDialog = PlayerDialog.INFO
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

            PlayerDialog.INFO -> StreamInfoDialog(
                info = streamInfo,
                fallbackUrl = channel?.url.orEmpty(),
                onDismiss = {
                    activeDialog = PlayerDialog.NONE
                    revealControls()
                },
            )

            PlayerDialog.NONE -> Unit
        }
    }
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

private enum class PlayerDialog { NONE, SUBTITLES, QUALITY, INFO }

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


