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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.letstv.app.data.model.Channel
import com.letstv.app.data.player.ChannelPlayback
import com.letstv.app.data.player.PlayerFactory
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

    var channel by remember { mutableStateOf<Channel?>(null) }
    var playback by remember { mutableStateOf<ChannelPlayback?>(null) }
    var buffering by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var retryToken by remember { mutableStateOf(0) }
    var liveNow by remember { mutableStateOf(false) }
    var resizeMode by remember { mutableStateOf(AspectRatioFrameLayout.RESIZE_MODE_FIT) }
    // The PlayerView controller is the single source of truth for chrome visibility: its built-in
    // 5 s timeout hides the transport bar, the visibility listener mirrors that into the Compose
    // overlay, and a tap on the video toggles both back on. Two separate timers would drift apart.
    var controlsVisible by remember { mutableStateOf(true) }
    val playerView = remember { mutableStateOf<PlayerView?>(null) }

    fun revealControls() {
        playerView.value?.showController()
        controlsVisible = true
    }

    LaunchedEffect(channelId) {
        channel = withContext(Dispatchers.IO) {
            AppModule.playlists.channels(playlistId).firstOrNull { it.id == channelId }
        }
        val resolved = channel
        if (resolved == null) {
            error = "Channel not found in this playlist"
        } else {
            liveNow = withContext(Dispatchers.IO) {
                val now = System.currentTimeMillis()
                AppModule.epg.guide(playlistId, now - 60_000L, now + 60_000L)[resolved.guideKey]
                    ?.any { it.isLiveAt(now) } == true
            }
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
        val current = channel ?: return@LaunchedEffect
        var session: ChannelPlayback? = null
        try {
            val created = PlayerFactory.create(context, current, AppModule.httpClient())
            session = created
            playback = created
            created.player.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    buffering = playbackState == Player.STATE_BUFFERING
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

        // A dedicated column clear of the transport bar: both controls are reachable without
        // opening the settings sheet, and neither steals the timeline scrub area.
        AnimatedVisibility(
            visible = controlsVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomEnd),
        ) {
            Column(
                modifier = Modifier
                    .padding(end = 10.dp, bottom = 74.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.Black.copy(alpha = 0.5f)),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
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
}

@Composable
private fun OverlayControl(
    icon: ImageVector,
    label: String,
    contentDescription: String,
    onClick: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.padding(horizontal = 4.dp),
    ) {
        IconButton(onClick = onClick, modifier = Modifier.size(44.dp)) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = Color.White,
                modifier = Modifier.size(22.dp),
            )
        }
        Text(
            text = label,
            color = Color.White.copy(alpha = 0.8f),
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 9.sp),
            maxLines = 1,
            modifier = Modifier.padding(bottom = 4.dp),
        )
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


