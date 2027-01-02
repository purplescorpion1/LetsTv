package com.letstv.app.ui.tv

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.Program
import com.letstv.app.data.local.PlayerPreferences
import com.letstv.app.data.player.AudioTrackOption
import com.letstv.app.data.player.ChannelPlayback
import com.letstv.app.data.player.PlaybackTrackController
import com.letstv.app.data.player.PlaybackTrackReader
import com.letstv.app.data.player.PlaybackTracks
import com.letstv.app.data.player.PlayerFactory
import com.letstv.app.data.player.SubtitleOption
import com.letstv.app.data.player.VideoQualityOption
import com.letstv.app.di.AppModule
import com.letstv.app.ui.components.LiveBadge
import com.letstv.app.ui.components.SubtitleSafePlayerView
import com.letstv.app.ui.components.rememberRemoteBitmap
import com.letstv.app.ui.screen.PlaybackErrorFormatter
import com.letstv.app.ui.theme.TvBackground
import com.letstv.app.ui.theme.TvOnSurface
import com.letstv.app.ui.theme.TvOnSurfaceVariant
import com.letstv.app.ui.theme.TvSurfaceHigh
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Layers drawn above the full screen stream on Android TV. */
enum class TvPlayerOverlay {
    NONE,
    INFO,
    ACTIONS,
    OPTIONS,
    GUIDE,
}

/**
 * Holds the one stream the Android TV layout is playing. The guide's mini player and the full
 * screen overlay both attach this same ExoPlayer, so switching between them never restarts the
 * stream. Playback creation goes through [PlayerFactory], which keeps every decryption, DRM, header
 * and adaptive-manifest rule identical to the mobile player.
 */
@Stable
class TvPlaybackController(private val context: Context) {

    var session by mutableStateOf<ChannelPlayback?>(null)
        private set
    var channel by mutableStateOf<Channel?>(null)
        private set
    var playlistId by mutableStateOf<String?>(null)
        private set
    var loading by mutableStateOf(false)
        private set
    var buffering by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var fullscreen by mutableStateOf(false)
    var overlay by mutableStateOf(TvPlayerOverlay.NONE)

    internal var availableTracks by mutableStateOf(PlaybackTracks())
        private set
    var videoFormat by mutableStateOf<Format?>(null)
        private set
    var audioFormat by mutableStateOf<Format?>(null)
        private set
    var videoSize by mutableStateOf(VideoSize.UNKNOWN)
        private set
    var selectedVideoQualityKey by mutableStateOf<String?>(null)
        private set
    var subtitlesEnabled by mutableStateOf(AppModule.playerPreferences.subtitlesEnabled)
        private set
    private var subtitlePreferenceApplied = false

    private val recentStore = TvRecentChannels(context)
    var recentChannels by mutableStateOf(recentStore.list())
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null

    val isActive: Boolean get() = loading || session != null

    fun start(playlistId: String, channel: Channel) {
        job?.cancel()
        releaseSession()
        this.playlistId = playlistId
        this.channel = channel
        loading = true
        buffering = true
        error = null
        overlay = TvPlayerOverlay.NONE
        availableTracks = PlaybackTracks()
        videoFormat = null
        audioFormat = null
        videoSize = VideoSize.UNKNOWN
        selectedVideoQualityKey = null
        subtitlePreferenceApplied = false
        recordRecent(playlistId, channel)
        val preferences = AppModule.playerPreferences
        subtitlesEnabled = preferences.subtitlesEnabled
        job = scope.launch {
            var created: ChannelPlayback? = null
            try {
                val playable = withContext(Dispatchers.IO) {
                    AppModule.playlists.prepareChannel(playlistId, channel)
                }
                ensureActive()
                created = PlayerFactory.create(
                    context = context,
                    channel = playable,
                    httpClient = AppModule.httpClient(),
                    subtitlesEnabled = preferences.subtitlesEnabled,
                    preferredSubtitleLanguage = preferences.preferredSubtitleLanguage,
                )
                ensureActive()
                val playback = created
                installListener(playback, preferences)
                session = playback
                loading = false
                buffering = true
                refreshFormats(playback)
                playback.player.prepare()
                playback.player.playWhenReady = true
            } catch (cancelled: CancellationException) {
                created?.release()
                throw cancelled
            } catch (failure: Exception) {
                loading = false
                buffering = false
                error = failure.message ?: "Couldn't prepare the stream"
            }
        }
    }

    private fun refreshFormats(playback: ChannelPlayback) {
        val player = playback.player
        videoFormat = player.videoFormat
        audioFormat = player.audioFormat
        if (player.videoSize != VideoSize.UNKNOWN) videoSize = player.videoSize
    }

    /** Attaches the state-sync listener; every callback ignores players this controller no longer owns. */
    private fun installListener(playback: ChannelPlayback, preferences: PlayerPreferences) {
        playback.player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (session === playback) {
                    buffering = playbackState == Player.STATE_BUFFERING
                    if (playbackState == Player.STATE_READY) refreshFormats(playback)
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (session !== playback) return
                val parsed = PlaybackTrackReader.read(tracks)
                availableTracks = parsed
                refreshFormats(playback)
                val chosenQuality = selectedVideoQualityKey
                if (chosenQuality != null &&
                    parsed.videoOptions.none { it.key == chosenQuality }
                ) {
                    selectedVideoQualityKey = null
                    PlaybackTrackController(playback.player).selectMaxVideoQuality()
                }
                if (subtitlesEnabled && !subtitlePreferenceApplied) {
                    val preferred = parsed.preferredSubtitle(
                        language = preferences.preferredSubtitleLanguage,
                        label = preferences.preferredSubtitleLabel,
                    )
                    if (preferred != null) {
                        subtitlePreferenceApplied = true
                        PlaybackTrackController(playback.player).selectSubtitle(preferred)
                    }
                }
            }

            override fun onVideoSizeChanged(size: VideoSize) {
                if (session !== playback) return
                videoSize = size
                refreshFormats(playback)
            }

            override fun onPlayerError(e: PlaybackException) {
                if (session === playback) {
                    buffering = false
                    error = PlaybackErrorFormatter.describe(e)
                }
            }
        })
    }

    /**
     * Hands the running player to the multiscreen controller without releasing it. The player's
     * existing listener stays attached but every callback is gated on [session], so it is inert
     * while multiscreen owns the stream.
     */
    internal fun detachSessionForMultiscreen(): MultiDetachedStream? {
        if (!fullscreen) return null
        val current = session ?: return null
        val pid = playlistId ?: return null
        val ch = channel ?: return null
        job?.cancel()
        job = null
        session = null
        loading = false
        buffering = false
        error = null
        overlay = TvPlayerOverlay.NONE
        availableTracks = PlaybackTracks()
        videoFormat = null
        audioFormat = null
        videoSize = VideoSize.UNKNOWN
        selectedVideoQualityKey = null
        subtitlePreferenceApplied = false
        return MultiDetachedStream(pid, ch, current)
    }

    /** Takes a multiscreen stream back as the single fullscreen player (leaving multiscreen). */
    internal fun adoptSession(playlistId: String, channel: Channel, playback: ChannelPlayback) {
        job?.cancel()
        job = null
        releaseSession()
        this.playlistId = playlistId
        this.channel = channel
        loading = false
        buffering = playback.player.playbackState == Player.STATE_BUFFERING
        error = null
        overlay = TvPlayerOverlay.NONE
        availableTracks = PlaybackTracks()
        videoFormat = null
        audioFormat = null
        videoSize = VideoSize.UNKNOWN
        selectedVideoQualityKey = null
        subtitlePreferenceApplied = false
        val preferences = AppModule.playerPreferences
        subtitlesEnabled = preferences.subtitlesEnabled
        installListener(playback, preferences)
        session = playback
        refreshFormats(playback)
        val player = playback.player
        player.volume = 1f
        player.playWhenReady = true
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        recordRecent(playlistId, channel)
    }

    internal fun selectVideoQuality(option: VideoQualityOption?) {
        val playback = session ?: return
        val controller = PlaybackTrackController(playback.player)
        if (option == null) {
            selectedVideoQualityKey = null
            controller.selectMaxVideoQuality()
        } else {
            selectedVideoQualityKey = option.key
            controller.selectVideoQuality(option)
        }
    }

    internal fun selectAudioTrack(option: AudioTrackOption) {
        val playback = session ?: return
        PlaybackTrackController(playback.player).selectAudioTrack(option)
    }

    internal fun turnSubtitlesOff() {
        val playback = session ?: return
        AppModule.playerPreferences.disableSubtitles()
        subtitlesEnabled = false
        subtitlePreferenceApplied = true
        PlaybackTrackController(playback.player).setSubtitlesEnabled(false)
    }

    internal fun selectSubtitle(option: SubtitleOption) {
        val playback = session ?: return
        AppModule.playerPreferences.rememberSubtitle(option.language, option.rawLabel)
        subtitlesEnabled = true
        subtitlePreferenceApplied = true
        PlaybackTrackController(playback.player).selectSubtitle(option)
    }

    fun updateChannelFavorite(favorite: Boolean) {
        channel = channel?.copy(favorite = favorite)
    }

    fun recordRecent(playlistId: String, channel: Channel) {
        recentStore.record(playlistId, channel)
        recentChannels = recentStore.list()
    }

    fun removeRecent(playlistId: String, channelId: String) {
        recentStore.remove(playlistId, channelId)
        recentChannels = recentStore.list()
    }

    fun clearRecent() {
        recentStore.clear()
        recentChannels = emptyList()
    }

    fun retry() {
        val pid = playlistId ?: return
        val ch = channel ?: return
        start(pid, ch)
    }

    fun stop() {
        job?.cancel()
        job = null
        releaseSession()
        loading = false
        buffering = false
        error = null
        channel = null
        playlistId = null
        fullscreen = false
        overlay = TvPlayerOverlay.NONE
        availableTracks = PlaybackTracks()
        videoFormat = null
        audioFormat = null
        videoSize = VideoSize.UNKNOWN
        selectedVideoQualityKey = null
    }

    private fun releaseSession() {
        session?.release()
        session = null
    }

    fun dispose() {
        job?.cancel()
        releaseSession()
        scope.cancel()
    }
}

/** Single AndroidView surface: no native controller chrome, used by mini, full screen and multiscreen players. */
@Composable
internal fun TvPlayerSurface(
    player: ExoPlayer?,
    modifier: Modifier = Modifier,
) {
    AndroidView(
        factory = { context ->
            SubtitleSafePlayerView(context).apply {
                useController = false
                setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                setBackgroundColor(android.graphics.Color.BLACK)
                keepScreenOn = true
                this.player = player
            }
        },
        update = { view ->
            if (view.player !== player) view.player = player
        },
        onRelease = { view -> view.player = null },
        modifier = modifier,
    )
}

/**
 * The top-left mini player on the guide/VOD screens. Shows the running stream when there is one
 * and the focused programme's artwork otherwise.
 */
@Composable
fun TvMiniPlayer(
    playback: TvPlaybackController,
    previewUrl: String?,
    previewLabel: String?,
    modifier: Modifier = Modifier,
    previewFallbackUrl: String? = null,
    previewCacheOwner: String? = null,
) {
    val session = playback.session
    val loading = playback.loading
    val error = playback.error
    val buffering = playback.buffering
    val preview = rememberRemoteBitmap(previewUrl, previewFallbackUrl, previewCacheOwner)

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(TvSurfaceHigh),
    ) {
        when {
            session != null -> {
                if (!playback.fullscreen) {
                    TvPlayerSurface(player = session.player, modifier = Modifier.fillMaxSize())
                } else {
                    // The fullscreen host owns the only PlayerView while it is visible. Keeping a
                    // second surface attached to the same ExoPlayer left the mini player black
                    // after returning from fullscreen (audio kept playing).
                    Box(Modifier.fillMaxSize().background(Color.Black))
                }
                if (buffering && error == null) {
                    CircularProgressIndicator(
                        modifier = Modifier.align(Alignment.Center).size(30.dp),
                        strokeWidth = 3.dp,
                        color = Color.White,
                    )
                }
                if (error != null) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = 0.72f))
                            .padding(12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = error,
                            color = Color.White,
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Black.copy(alpha = 0.55f), Color.Transparent),
                            ),
                        )
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = playback.channel?.name.orEmpty(),
                        color = Color.White,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            loading -> {
                CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center).size(30.dp),
                    strokeWidth = 3.dp,
                    color = Color.White,
                )
            }

            preview != null -> {
                Image(
                    bitmap = preview.asImageBitmap(),
                    contentDescription = previewLabel,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                if (!previewLabel.isNullOrBlank()) {
                    Text(
                        text = previewLabel,
                        color = Color.White,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .background(
                                Brush.verticalGradient(
                                    listOf(Color.Transparent, Color.Black.copy(alpha = 0.65f)),
                                ),
                            )
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }

            else -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Brush.linearGradient(listOf(TvSurfaceHigh, TvBackground))),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = previewLabel ?: "LetsTv",
                        color = TvOnSurfaceVariant,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
        }
    }
}

/**
 * Full screen TV player. Select opens the info/quick overlay (now + next programme, stream quality,
 * recent channels, TV guide entry); Down from that overlay opens the stream options panel for
 * quality, audio and subtitles. Back is handled by the Activity bridge (short: close the current
 * overlay layer, then leave fullscreen with the mini player still running; long: stop the stream).
 */
@Composable
fun TvFullscreenPlayer(
    playback: TvPlaybackController,
    guide: TvGuideController,
    focusRequester: FocusRequester,
    onSelectChannel: (String, Channel) -> Unit,
    onPrepareGuide: (String?) -> Unit,
    onEnterMultiscreen: () -> Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val epgRevision by AppModule.epg.guideRevision.collectAsState()
    val session = playback.session
    val player = session?.player

    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    var programs by remember { mutableStateOf<List<Program>>(emptyList()) }
    var playlistChannels by remember { mutableStateOf<List<Channel>>(emptyList()) }
    var infoFocus by remember { mutableIntStateOf(0) }
    var actionsFocus by remember { mutableIntStateOf(0) }
    var optionFocus by remember { mutableIntStateOf(0) }
    var optionSection by remember { mutableStateOf<String?>(null) }
    var lastOverlay by remember { mutableStateOf(TvPlayerOverlay.NONE) }

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    LaunchedEffect(Unit) {
        while (true) {
            delay(15_000)
            now = System.currentTimeMillis()
        }
    }

    LaunchedEffect(playback.playlistId) {
        val pid = playback.playlistId
        playlistChannels = if (pid != null) {
            if (guide.playlistId == pid && guide.allChannels.isNotEmpty()) {
                guide.allChannels
            } else {
                withContext(Dispatchers.IO) {
                    runCatching {
                        AppModule.playlists.playlist(pid)?.let(AppTvGuideCache::loadPlaylist)?.orderedAllChannels
                            ?: AppModule.playlists.channels(pid)
                    }.getOrDefault(emptyList())
                }
            }
        } else {
            emptyList()
        }
    }

    LaunchedEffect(playback.playlistId, playback.channel?.id, epgRevision) {
        val anchor = System.currentTimeMillis()
        now = anchor
        val pid = playback.playlistId
        val channel = playback.channel
        programs = if (pid != null && channel != null) {
            val loaded = runCatching {
                withContext(Dispatchers.IO) {
                    val jobContext = coroutineContext
                    // Only this channel's programmes are needed here. Reading them straight from
                    // the guide index avoids materialising the whole playlist's 9-day guide map (and
                    // clipping a full copy of it) inside the fullscreen player.
                    AppModule.epg.guideForChannels(
                        playlistId = pid,
                        from = anchor - 6 * 60 * 60_000L,
                        to = anchor + 24 * 60 * 60_000L,
                        channelIds = setOf(channel.guideKey),
                        isActive = { jobContext.isActive },
                    )[channel.guideKey].orEmpty()
                }
            }.getOrDefault(emptyList())
            if (loaded.isEmpty()) {
                TvGuideMath.dummyPrograms(
                    guideKey = channel.guideKey,
                    origin = anchor - 6 * 60 * 60_000L,
                    end = anchor + 24 * 60 * 60_000L,
                )
            } else {
                loaded
            }
        } else {
            emptyList()
        }
    }

    val currentProgram = remember(programs, now) {
        programs.firstOrNull { it.isLiveAt(now) }
    }
    val nextProgram = remember(programs, now, currentProgram) {
        val after = currentProgram?.stop ?: now
        programs.firstOrNull { it.start >= after } ?: programs.firstOrNull { it.start > now }
    }

    val recentTiles = playback.recentChannels.filterNot { item ->
        item.playlistId == playback.playlistId && item.channelId == playback.channel?.id
    }
    val tileCount = recentTiles.size + 2

    LaunchedEffect(tileCount) {
        if (infoFocus > tileCount - 1) infoFocus = (tileCount - 1).coerceAtLeast(0)
    }

    LaunchedEffect(playback.overlay) {
        val overlay = playback.overlay
        if (overlay == TvPlayerOverlay.INFO && lastOverlay == TvPlayerOverlay.NONE) {
            infoFocus = 0
        }
        if (overlay == TvPlayerOverlay.ACTIONS) actionsFocus = 0
        if (overlay == TvPlayerOverlay.OPTIONS) optionFocus = 0
        lastOverlay = overlay
        if (overlay != TvPlayerOverlay.GUIDE) {
            runCatching { focusRequester.requestFocus() }
        }
    }

    val tracks = playback.availableTracks
    val allChoices = buildList {
        if (tracks.videoOptions.size > 1) {
            add(
                TvPlayerOptionChoice(
                    section = "Stream quality",
                    label = "Auto",
                    detail = "Highest supported quality",
                    selected = playback.selectedVideoQualityKey == null,
                    action = { playback.selectVideoQuality(null) },
                ),
            )
            tracks.videoOptions.forEach { option ->
                add(
                    TvPlayerOptionChoice(
                        section = "Stream quality",
                        label = option.label,
                        detail = option.detail,
                        selected = playback.selectedVideoQualityKey == option.key,
                        action = { playback.selectVideoQuality(option) },
                    ),
                )
            }
        }
        if (tracks.audioOptions.size > 1) {
            tracks.audioOptions.forEach { option ->
                add(
                    TvPlayerOptionChoice(
                        section = "Audio track",
                        label = option.label,
                        detail = option.detail,
                        selected = option.isSelected,
                        action = { playback.selectAudioTrack(option) },
                    ),
                )
            }
        }
        if (tracks.subtitleOptions.isNotEmpty()) {
            add(
                TvPlayerOptionChoice(
                    section = "Subtitles",
                    label = "Off",
                    detail = null,
                    selected = !playback.subtitlesEnabled,
                    action = { playback.turnSubtitlesOff() },
                ),
            )
            tracks.subtitleOptions.forEach { option ->
                add(
                    TvPlayerOptionChoice(
                        section = "Subtitles",
                        label = option.label,
                        detail = option.detail,
                        selected = playback.subtitlesEnabled && option.isSelected,
                        action = { playback.selectSubtitle(option) },
                    ),
                )
            }
        }
    }
    val choices = when (optionSection) {
        "video" -> allChoices.filter { it.section == "Stream quality" }
        "audio" -> allChoices.filter { it.section == "Audio track" }
        "subtitle" -> allChoices.filter { it.section == "Subtitles" }
        else -> allChoices
    }
    val optionTitle = when (optionSection) {
        "video" -> "Stream quality"
        "audio" -> "Audio track"
        "subtitle" -> "Subtitles"
        else -> "Stream options"
    }
    val safeOptionFocus = optionFocus.coerceIn(0, (choices.size - 1).coerceAtLeast(0))

    fun selectInfoTile() {
        val maxTile = (tileCount - 1).coerceAtLeast(0)
        val focus = infoFocus.coerceIn(0, maxTile)
        when {
            focus == 0 -> {
                playback.overlay = TvPlayerOverlay.GUIDE
                onPrepareGuide(playback.playlistId)
            }

            focus == tileCount - 1 -> {
                playback.clearRecent()
                infoFocus = 0
                Toast.makeText(context, "Recent channels cleared", Toast.LENGTH_SHORT).show()
            }

            else -> {
                val item = recentTiles.getOrNull(focus - 1) ?: return
                scope.launch {
                    val resolved = withContext(Dispatchers.IO) {
                        runCatching {
                            AppModule.playlists.channels(item.playlistId)
                                .firstOrNull { it.id == item.channelId }
                        }.getOrNull()
                    }
                    if (resolved != null) {
                        onSelectChannel(item.playlistId, resolved)
                    } else {
                        playback.removeRecent(item.playlistId, item.channelId)
                        Toast.makeText(
                            context,
                            "That channel is no longer in the playlist",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            }
        }
    }

    fun zapChannel(delta: Int) {
        val pid = playback.playlistId ?: return
        val list = playlistChannels
        if (list.isEmpty()) return
        val currentIndex = list.indexOfFirst { it.id == playback.channel?.id }
        val nextIndex = if (currentIndex < 0) {
            0
        } else {
            ((currentIndex + delta) % list.size + list.size) % list.size
        }
        val target = list[nextIndex]
        if (target.id != playback.channel?.id) onSelectChannel(pid, target)
    }

    fun toggleFavorite() {
        val current = playback.channel ?: return
        val pid = playback.playlistId ?: return
        val next = !current.favorite
        playback.updateChannelFavorite(next)
        scope.launch {
            val saved = runCatching {
                withContext(Dispatchers.IO) {
                    AppModule.playlists.setFavorite(pid, current.id, next)
                }
            }.isSuccess
            if (!saved) {
                playback.updateChannelFavorite(!next)
                Toast.makeText(context, "Couldn't update favorites", Toast.LENGTH_SHORT).show()
            } else if (guide.playlistId == pid) {
                guide.requestLoad(pid, guide.groupKey, keepFocus = true)
            }
        }
    }

    fun activateAction(index: Int) {
        val currentTracks = playback.availableTracks
        when (index) {
            0 -> toggleFavorite()
            1 -> {
                if (!onEnterMultiscreen()) {
                    Toast.makeText(
                        context,
                        "Wait for the channel to start",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }

            2 -> {
                if (currentTracks.videoOptions.size > 1) {
                    optionSection = "video"
                    optionFocus = 0
                    playback.overlay = TvPlayerOverlay.OPTIONS
                } else {
                    Toast.makeText(context, "No alternate video quality", Toast.LENGTH_SHORT).show()
                }
            }

            3 -> {
                if (currentTracks.audioOptions.size > 1) {
                    optionSection = "audio"
                    optionFocus = 0
                    playback.overlay = TvPlayerOverlay.OPTIONS
                } else {
                    Toast.makeText(context, "No alternate audio tracks", Toast.LENGTH_SHORT).show()
                }
            }

            4 -> {
                if (currentTracks.subtitleOptions.isNotEmpty()) {
                    optionSection = "subtitle"
                    optionFocus = 0
                    playback.overlay = TvPlayerOverlay.OPTIONS
                } else {
                    Toast.makeText(context, "No subtitle tracks for this channel", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                val repeat = event.nativeKeyEvent.repeatCount
                val center = event.key == Key.DirectionCenter ||
                    event.key == Key.Enter ||
                    event.key == Key.NumPadEnter ||
                    event.key == Key.ButtonA
                when (playback.overlay) {
                    TvPlayerOverlay.GUIDE -> return@onPreviewKeyEvent false

                    TvPlayerOverlay.INFO -> when {
                        event.key == Key.DirectionLeft -> {
                            infoFocus = (infoFocus - 1).coerceAtLeast(0)
                            true
                        }

                        event.key == Key.DirectionRight -> {
                            infoFocus = (infoFocus + 1).coerceAtMost((tileCount - 1).coerceAtLeast(0))
                            true
                        }

                        event.key == Key.DirectionDown -> {
                            actionsFocus = 0
                            playback.overlay = TvPlayerOverlay.ACTIONS
                            true
                        }

                        event.key == Key.DirectionUp -> {
                            playback.overlay = TvPlayerOverlay.NONE
                            true
                        }

                        center -> {
                            if (repeat == 0) selectInfoTile()
                            true
                        }

                        event.key == Key.Escape -> {
                            playback.overlay = TvPlayerOverlay.NONE
                            true
                        }

                        else -> false
                    }

                    TvPlayerOverlay.ACTIONS -> when {
                        event.key == Key.DirectionLeft -> {
                            actionsFocus = (actionsFocus - 1).coerceAtLeast(0)
                            true
                        }

                        event.key == Key.DirectionRight -> {
                            actionsFocus = (actionsFocus + 1).coerceAtMost(4)
                            true
                        }

                        event.key == Key.DirectionUp -> {
                            playback.overlay = TvPlayerOverlay.INFO
                            true
                        }

                        event.key == Key.DirectionDown -> true

                        center -> {
                            if (repeat == 0) activateAction(actionsFocus.coerceIn(0, 4))
                            true
                        }

                        event.key == Key.Escape -> {
                            playback.overlay = TvPlayerOverlay.INFO
                            true
                        }

                        else -> false
                    }

                    TvPlayerOverlay.OPTIONS -> when {
                        event.key == Key.DirectionUp -> {
                            optionFocus = (safeOptionFocus - 1).coerceAtLeast(0)
                            true
                        }

                        event.key == Key.DirectionDown -> {
                            optionFocus = (safeOptionFocus + 1)
                                .coerceAtMost((choices.size - 1).coerceAtLeast(0))
                            true
                        }

                        center -> {
                            if (repeat == 0) {
                                choices.getOrNull(safeOptionFocus)?.action?.invoke()
                            }
                            true
                        }

                        event.key == Key.DirectionLeft || event.key == Key.Escape -> {
                            optionSection = null
                            playback.overlay = TvPlayerOverlay.ACTIONS
                            true
                        }

                        event.key == Key.DirectionRight -> true

                        else -> false
                    }

                    TvPlayerOverlay.NONE -> when {
                        center -> {
                            if (repeat == 0) {
                                if (playback.error != null) {
                                    playback.retry()
                                } else {
                                    infoFocus = 0
                                    playback.overlay = TvPlayerOverlay.INFO
                                }
                            }
                            true
                        }

                        event.key == Key.DirectionLeft -> {
                            val current = playback.session?.player
                            if (current != null && current.isCurrentMediaItemSeekable) {
                                current.seekTo((current.currentPosition - 10_000L).coerceAtLeast(0L))
                            }
                            true
                        }

                        event.key == Key.DirectionRight -> {
                            val current = playback.session?.player
                            if (current != null && current.isCurrentMediaItemSeekable) {
                                current.seekTo(current.currentPosition + 10_000L)
                            }
                            true
                        }

                        event.key == Key.DirectionUp -> {
                            if (repeat == 0) zapChannel(-1)
                            true
                        }

                        event.key == Key.DirectionDown -> {
                            if (repeat == 0) zapChannel(1)
                            true
                        }

                        else -> false
                    }
                }
            },
    ) {
        if (player != null) {
            TvPlayerSurface(player = player, modifier = Modifier.fillMaxSize())
        } else {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.secondary)
            }
        }

        val error = playback.error
        if (error != null) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.Black.copy(alpha = 0.82f))
                    .padding(horizontal = 28.dp, vertical = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = "Playback error",
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White,
                )
                Spacer(Modifier.size(8.dp))
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White.copy(alpha = 0.82f),
                    modifier = Modifier.width(520.dp),
                    maxLines = 5,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.size(10.dp))
                Text(
                    text = "Press OK to retry · Back returns to the guide",
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White.copy(alpha = 0.65f),
                )
            }
        } else if (playback.loading || playback.buffering) {
            if (playback.overlay != TvPlayerOverlay.GUIDE) {
                CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center),
                    color = MaterialTheme.colorScheme.secondary,
                )
            }
        }

        when (playback.overlay) {
            TvPlayerOverlay.INFO -> TvPlayerInfoOverlay(
                playback = playback,
                now = now,
                currentProgram = currentProgram,
                nextProgram = nextProgram,
                recent = recentTiles,
                focusIndex = infoFocus.coerceIn(0, (tileCount - 1).coerceAtLeast(0)),
            )

            TvPlayerOverlay.ACTIONS -> TvPlayerActionsOverlay(
                playback = playback,
                now = now,
                focusIndex = actionsFocus.coerceIn(0, 4),
            )

            TvPlayerOverlay.OPTIONS -> TvPlayerOptionsOverlay(
                choices = choices,
                focusIndex = safeOptionFocus,
                title = optionTitle,
            )

            TvPlayerOverlay.GUIDE -> TvGuideOverlay(
                controller = guide,
                playback = playback,
                onSelectChannel = onSelectChannel,
                onClose = { playback.overlay = TvPlayerOverlay.INFO },
            )

            TvPlayerOverlay.NONE -> Unit
        }
    }
}
