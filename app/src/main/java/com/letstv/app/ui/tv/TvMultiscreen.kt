package com.letstv.app.ui.tv

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import com.letstv.app.data.model.Channel
import com.letstv.app.data.player.ChannelPlayback
import com.letstv.app.data.player.PlayerFactory
import com.letstv.app.di.AppModule
import com.letstv.app.ui.screen.PlaybackErrorFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sqrt

// ---------------------------------------------------------------------------------------------
// Layout maths (pure, unit-tested in TvMultiscreenLayoutTest)
// ---------------------------------------------------------------------------------------------

/** Corner rotation order for the 2-screen corner mode: bottom-right -> bottom-left -> top-left -> top-right. */
internal enum class MultiCorner {
    BOTTOM_RIGHT,
    BOTTOM_LEFT,
    TOP_LEFT,
    TOP_RIGHT;

    fun nextClockwise(): MultiCorner = when (this) {
        BOTTOM_RIGHT -> BOTTOM_LEFT
        BOTTOM_LEFT -> TOP_LEFT
        TOP_LEFT -> TOP_RIGHT
        TOP_RIGHT -> BOTTOM_RIGHT
    }
}

internal enum class MultiDirection { LEFT, RIGHT, UP, DOWN }

/** Normalised rectangle (0..1 of the screen) for one multiview stream. */
internal data class MultiCell(
    val id: Int,
    val x: Float,
    val y: Float,
    val w: Float,
    val h: Float,
) {
    val centerX: Float get() = x + w / 2f
    val centerY: Float get() = y + h / 2f
}

/**
 * Multiscreen layouts on a virtual 1920x1080 canvas. Every cell keeps the 16:9 stream aspect so
 * PlayerView never adds unexpected letterboxing, and on a 16:9 screen a 16:9 cell has the same
 * normalised width and height.
 *
 *  - equal: centred grid, columns = ceil(sqrt(n)) (n == 2 -> two side-by-side screens), last row
 *    centred horizontally. n == 1 is the shrunken "press OK to show menu" view.
 *  - enlarged: one stream is bigger and the others sit under it (2-3 streams) or surround it on
 *    the right and bottom (4+ streams).
 *  - corner (2 streams only): one stream fills the screen, the selected stream floats in a
 *    rotating corner on top.
 */
internal object TvMultiLayout {

    private const val CANVAS_W = 1920f
    private const val CANVAS_H = 1080f
    private const val ASPECT = 16f / 9f
    private const val GAP = 14f

    fun layout(
        ids: List<Int>,
        enlargedId: Int?,
        cornerMode: Boolean,
        corner: MultiCorner,
        cornerStreamId: Int?,
    ): List<MultiCell> {
        if (ids.isEmpty()) return emptyList()
        if (cornerMode && ids.size == 2 && cornerStreamId != null && cornerStreamId in ids) {
            return cornerLayout(ids, cornerStreamId, corner)
        }
        if (enlargedId != null && ids.size > 1 && enlargedId in ids) {
            return enlargedLayout(ids, enlargedId)
        }
        return equalLayout(ids)
    }

    fun equalLayout(ids: List<Int>): List<MultiCell> {
        val n = ids.size
        if (n == 0) return emptyList()
        if (n == 1) {
            // Shrunk single stream, slightly above centre so the instruction lines fit underneath.
            return listOf(normalized(ids[0], 480f, 200f, 960f, 540f))
        }
        val cols = if (n == 2) 2 else ceil(sqrt(n.toDouble())).toInt()
        val rows = (n + cols - 1) / cols
        val slotW = CANVAS_W / cols
        val slotH = CANVAS_H / rows
        val cellW = minOf(slotW, slotH * ASPECT)
        val cellH = cellW / ASPECT
        val out = ArrayList<MultiCell>(n)
        var index = 0
        for (row in 0 until rows) {
            val rowCount = minOf(cols, n - index)
            val rowWidth = rowCount * slotW
            val startX = (CANVAS_W - rowWidth) / 2f
            for (col in 0 until rowCount) {
                val x = startX + col * slotW + (slotW - cellW) / 2f
                val y = row * slotH + (slotH - cellH) / 2f
                out.add(normalized(ids[index], x, y, cellW, cellH))
                index++
            }
        }
        return out
    }

    fun enlargedLayout(ids: List<Int>, enlargedId: Int): List<MultiCell> {
        val n = ids.size
        if (n <= 1 || enlargedId !in ids) return equalLayout(ids)
        val others = ids.filter { it != enlargedId }
        val out = LinkedHashMap<Int, MultiCell>()
        when (n) {
            2 -> {
                out[enlargedId] = normalized(enlargedId, 24f, 176f, 1232f, 693f)
                val smallW = 600f
                val smallH = smallW / ASPECT
                out[others[0]] = normalized(others[0], 1276f, (CANVAS_H - smallH) / 2f, smallW, smallH)
            }

            3 -> {
                out[enlargedId] = normalized(enlargedId, 336f, 20f, 1248f, 702f)
                val smallW = 560f
                val smallH = smallW / ASPECT
                out[others[0]] = normalized(others[0], 378f, 744f, smallW, smallH)
                out[others[1]] = normalized(others[1], 982f, 744f, smallW, smallH)
            }

            4 -> {
                out[enlargedId] = normalized(enlargedId, 20f, 188f, 1250f, 703f)
                val colX = 1294f
                val colW = 604f
                val colH = colW / ASPECT
                others.forEachIndexed { index, id ->
                    out[id] = normalized(id, colX, 14f + index * (colH + 14f), colW, colH)
                }
            }

            else -> {
                val bigW = 1296f
                val bigH = bigW / ASPECT
                out[enlargedId] = normalized(enlargedId, 16f, 16f, bigW, bigH)
                val topBand = 16f + bigH
                val rightCount = minOf(if (others.size >= 7) 3 else 2, others.size)
                val bottomCount = others.size - rightCount
                val rightW = if (rightCount >= 3) 420f else 540f
                val rightH = rightW / ASPECT
                val rightTotalH = rightCount * rightH + (rightCount - 1) * GAP
                var rightY = 16f + ((topBand - 16f - rightTotalH) / 2f).coerceAtLeast(0f)
                val rightX = CANVAS_W - 16f - rightW
                for (index in 0 until rightCount) {
                    out[others[index]] = normalized(others[index], rightX, rightY, rightW, rightH)
                    rightY += rightH + GAP
                }
                if (bottomCount > 0) {
                    val bandY = topBand + 16f
                    val bandH = CANVAS_H - bandY - 12f
                    val availableW = CANVAS_W - 32f - (bottomCount - 1) * GAP
                    val bottomW = minOf(availableW / bottomCount, bandH * ASPECT)
                    val bottomH = bottomW / ASPECT
                    val totalW = bottomCount * bottomW + (bottomCount - 1) * GAP
                    var x = (CANVAS_W - totalW) / 2f
                    val y = bandY + (bandH - bottomH) / 2f
                    for (index in rightCount until others.size) {
                        out[others[index]] = normalized(others[index], x, y, bottomW, bottomH)
                        x += bottomW + GAP
                    }
                }
            }
        }
        return ids.mapNotNull { out[it] }
    }

    private fun cornerLayout(ids: List<Int>, cornerStreamId: Int, corner: MultiCorner): List<MultiCell> {
        val other = ids.first { it != cornerStreamId }
        val w = 576f
        val h = w / ASPECT
        val margin = 20f
        val x: Float
        val y: Float
        when (corner) {
            MultiCorner.BOTTOM_RIGHT -> {
                x = CANVAS_W - margin - w
                y = CANVAS_H - margin - h
            }

            MultiCorner.BOTTOM_LEFT -> {
                x = margin
                y = CANVAS_H - margin - h
            }

            MultiCorner.TOP_LEFT -> {
                x = margin
                y = margin
            }

            MultiCorner.TOP_RIGHT -> {
                x = CANVAS_W - margin - w
                y = margin
            }
        }
        // Maximised stream first so the corner stream draws on top of it.
        return listOf(
            MultiCell(other, 0f, 0f, 1f, 1f),
            normalized(cornerStreamId, x, y, w, h),
        )
    }

    /** Spatial focus move: nearest cell whose centre lies in [direction], preferring alignment. */
    fun moveFocus(cells: List<MultiCell>, currentId: Int, direction: MultiDirection): Int? {
        val current = cells.firstOrNull { it.id == currentId } ?: return null
        val eps = 0.0005f
        var bestId: Int? = null
        var bestScore = Float.MAX_VALUE
        cells.forEach { cell ->
            if (cell.id == currentId) return@forEach
            val dx = cell.centerX - current.centerX
            val dy = cell.centerY - current.centerY
            val primary: Float
            val secondary: Float
            when (direction) {
                MultiDirection.LEFT -> {
                    if (dx >= -eps) return@forEach
                    primary = -dx
                    secondary = abs(dy)
                }

                MultiDirection.RIGHT -> {
                    if (dx <= eps) return@forEach
                    primary = dx
                    secondary = abs(dy)
                }

                MultiDirection.UP -> {
                    if (dy >= -eps) return@forEach
                    primary = -dy
                    secondary = abs(dx)
                }

                MultiDirection.DOWN -> {
                    if (dy <= eps) return@forEach
                    primary = dy
                    secondary = abs(dx)
                }
            }
            val score = primary + secondary * 2.5f
            if (score < bestScore) {
                bestScore = score
                bestId = cell.id
            }
        }
        return bestId
    }

    private fun normalized(id: Int, x: Float, y: Float, w: Float, h: Float): MultiCell = MultiCell(
        id = id,
        x = x / CANVAS_W,
        y = y / CANVAS_H,
        w = w / CANVAS_W,
        h = h / CANVAS_H,
    )
}

// ---------------------------------------------------------------------------------------------
// State model
// ---------------------------------------------------------------------------------------------

/** A player detached from [TvPlaybackController] and dropped into multiscreen without restarting. */
internal data class MultiDetachedStream(
    val playlistId: String,
    val channel: Channel,
    val session: ChannelPlayback,
)

internal enum class MultiGuideMode { ADD, CHANGE }

internal data class MultiSavedScreen(val playlistId: String, val channel: Channel)

internal data class MultiMenuItem(
    val id: String,
    val label: String,
)

/** One live screen inside multiscreen, with its own ExoPlayer session and playback state. */
@Stable
internal class TvMultiStream internal constructor(
    val id: Int,
    playlistId: String,
    channel: Channel,
    session: ChannelPlayback?,
) {
    var playlistId by mutableStateOf(playlistId)
        internal set
    var channel by mutableStateOf(channel)
        internal set
    var session by mutableStateOf(session)
        internal set
    var loading by mutableStateOf(session == null)
        internal set
    var buffering by mutableStateOf(false)
        internal set
    var error by mutableStateOf<String?>(null)
        internal set
    var paused by mutableStateOf(false)
        internal set
    internal var job: Job? = null
}

/**
 * Owns every stream playing in the TV multiscreen view. Exactly one screen is highlighted; only
 * the highlighted screen (or the sound-locked screen) is audible, the rest are muted by volume.
 * The controller also owns the context menu state, the transparent guide/group-picker state and
 * the snapshot used by "Restore last screens".
 */
@Stable
internal class TvMultiscreenController(private val context: Context) {

    var active by mutableStateOf(false)
        private set
    val streams = mutableStateListOf<TvMultiStream>()

    var focusedId by mutableIntStateOf(-1)
        private set
    var enlargedId by mutableIntStateOf(-1)
        private set
    var cornerMode by mutableStateOf(false)
        private set
    var corner by mutableStateOf(MultiCorner.BOTTOM_RIGHT)
        private set
    var cornerStreamId by mutableIntStateOf(-1)
        private set
    var soundLockedId by mutableIntStateOf(-1)
        private set

    /** Bumped whenever the locked-speaker badge should (re)appear for 5 seconds. */
    var soundIconTick by mutableIntStateOf(0)
        private set

    var menuOpen by mutableStateOf(false)
        private set
    var menuFocus by mutableIntStateOf(0)

    var guideOpen by mutableStateOf(false)
        private set
    var guideMode by mutableStateOf(MultiGuideMode.ADD)
        private set
    var guideTargetStreamId by mutableIntStateOf(-1)
        private set
    var guidePlaylistId by mutableStateOf<String?>(null)
        private set
    var guideStartChannelId by mutableStateOf<String?>(null)
        private set
    var guideGroupPanel by mutableStateOf(false)
    var guideGroupFocus by mutableIntStateOf(0)
    var guideChannelFocus by mutableIntStateOf(0)
    internal var guideFocusPending = false

    var lastScreens by mutableStateOf<List<MultiSavedScreen>?>(null)
        private set

    private var nextId = 1
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun focusedStream(): TvMultiStream? =
        streams.firstOrNull { it.id == focusedId } ?: streams.firstOrNull()

    fun cells(): List<MultiCell> = TvMultiLayout.layout(
        ids = streams.map { it.id },
        enlargedId = enlargedId.takeIf { id -> streams.any { it.id == id } },
        cornerMode = cornerMode && streams.size == 2 && streams.any { it.id == cornerStreamId },
        corner = corner,
        cornerStreamId = cornerStreamId.takeIf { id -> streams.any { it.id == id } },
    )

    // ------------------------------------------------------------------ lifecycle

    /** Enters multiscreen by moving the current fullscreen stream into the first screen. */
    fun enter(playback: TvPlaybackController): Boolean {
        if (active) return true
        val detached = playback.detachSessionForMultiscreen() ?: return false
        streams.clear()
        val stream = TvMultiStream(nextId++, detached.playlistId, detached.channel, detached.session)
        stream.loading = false
        stream.buffering = detached.session.player.playbackState == Player.STATE_BUFFERING
        streams.add(stream)
        focusedId = stream.id
        resetModes()
        lastScreens = null
        menuOpen = false
        guideOpen = false
        guideGroupPanel = false
        active = true
        applyAudioRouting()
        return true
    }

    /** Adds a new screen playing [channel] and highlights it so audio follows the new stream. */
    fun addStream(playlistId: String, channel: Channel) {
        if (!active) return
        captureSnapshot()
        if (cornerMode) exitCorner()
        val stream = TvMultiStream(nextId++, playlistId, channel, null)
        streams.add(stream)
        focusedId = stream.id
        startStream(stream)
        applyAudioRouting()
        soundIconPingIfLocked()
    }

    /** Replaces the channel of one screen in place (Change channel in the multiscreen menu). */
    fun replaceStreamChannel(streamId: Int, playlistId: String, channel: Channel) {
        val stream = streams.firstOrNull { it.id == streamId } ?: return
        captureSnapshot()
        stream.job?.cancel()
        stream.job = null
        stream.session?.release()
        stream.session = null
        stream.playlistId = playlistId
        stream.channel = channel
        stream.paused = false
        stream.error = null
        startStream(stream)
        applyAudioRouting()
    }

    /** Removes one screen; when the last one goes [active] turns false and the caller exits multiscreen. */
    fun removeStream(streamId: Int) {
        val index = streams.indexOfFirst { it.id == streamId }
        if (index < 0) return
        captureSnapshot()
        val stream = streams.removeAt(index)
        stream.job?.cancel()
        stream.job = null
        stream.session?.release()
        stream.session = null
        if (enlargedId == streamId) enlargedId = -1
        if (soundLockedId == streamId) soundLockedId = -1
        if (cornerMode && (cornerStreamId == streamId || streams.size != 2)) exitCorner()
        if (streams.isEmpty()) {
            focusedId = -1
            menuOpen = false
            guideOpen = false
            guideGroupPanel = false
            resetModes()
            lastScreens = null
            active = false
            return
        }
        if (focusedId == streamId) {
            val nextIndex = index.coerceAtMost(streams.lastIndex)
            focusedId = streams[nextIndex].id
        }
        applyAudioRouting()
        soundIconPingIfLocked()
    }

    /** Releases every screen (long-press Back / leaving fullscreen) and exits multiscreen. */
    fun stopAll() {
        streams.forEach { stream ->
            stream.job?.cancel()
            stream.job = null
            stream.session?.release()
            stream.session = null
        }
        streams.clear()
        focusedId = -1
        resetModes()
        menuOpen = false
        guideOpen = false
        guideGroupPanel = false
        guideFocusPending = false
        lastScreens = null
        active = false
    }

    /**
     * Exits keeping the highlighted screen: detaches its session for [TvPlaybackController.adoptSession]
     * and releases every other stream.
     */
    fun takeFocusedForFullscreen(): MultiDetachedStream? {
        if (!active) return null
        val chosen = focusedStream()
        val kept = chosen?.let { stream ->
            stream.session?.let { MultiDetachedStream(stream.playlistId, stream.channel, it) }
        }
        streams.forEach { stream ->
            stream.job?.cancel()
            stream.job = null
            if (stream !== chosen || kept == null) {
                stream.session?.release()
            }
            stream.session = null
        }
        streams.clear()
        focusedId = -1
        resetModes()
        menuOpen = false
        guideOpen = false
        guideGroupPanel = false
        guideFocusPending = false
        lastScreens = null
        active = false
        return kept
    }

    fun dispose() {
        stopAll()
        scope.cancel()
    }

    private fun resetModes() {
        enlargedId = -1
        cornerMode = false
        corner = MultiCorner.BOTTOM_RIGHT
        cornerStreamId = -1
        soundLockedId = -1
    }

    // ------------------------------------------------------------------ focus + audio

    fun moveFocus(direction: MultiDirection): Boolean {
        if (cornerMode) return false
        val target = TvMultiLayout.moveFocus(cells(), focusedId, direction) ?: return false
        if (target == focusedId) return false
        focusedId = target
        applyAudioRouting()
        soundIconPingIfLocked()
        return true
    }

    /** Mutes every non-highlighted screen; the sound-locked screen keeps audio regardless of focus. */
    fun applyAudioRouting() {
        val lock = soundLockedId
        streams.forEach { stream ->
            val audible = !stream.paused && if (lock >= 0) stream.id == lock else stream.id == focusedId
            stream.session?.player?.volume = if (audible) 1f else 0f
        }
    }

    private fun soundIconPingIfLocked() {
        if (soundLockedId >= 0) soundIconTick++
    }

    // ------------------------------------------------------------------ stream actions

    fun pauseFocused() {
        val stream = focusedStream() ?: return
        stream.paused = true
        stream.session?.player?.playWhenReady = false
        applyAudioRouting()
    }

    fun resumeFocused() {
        val stream = focusedStream() ?: return
        stream.paused = false
        stream.session?.player?.playWhenReady = true
        applyAudioRouting()
    }

    fun togglePauseFocused() {
        val stream = focusedStream() ?: return
        if (stream.paused) resumeFocused() else pauseFocused()
    }

    fun toggleEnlargeFocused() {
        if (streams.size < 2) return
        if (cornerMode) {
            // Holding OK in corner mode returns the two screens to side-by-side, not enlarged.
            exitCorner()
            return
        }
        val stream = focusedStream() ?: return
        enlargedId = if (enlargedId == stream.id) -1 else stream.id
    }

    /** First select puts the stream in the bottom-right corner; later selects rotate clockwise. */
    fun toggleCorner() {
        if (streams.size != 2) return
        val stream = focusedStream() ?: return
        if (!cornerMode) {
            cornerMode = true
            corner = MultiCorner.BOTTOM_RIGHT
            cornerStreamId = stream.id
            enlargedId = -1
        } else {
            corner = corner.nextClockwise()
        }
    }

    fun exitCorner() {
        if (!cornerMode) return
        cornerMode = false
        corner = MultiCorner.BOTTOM_RIGHT
        cornerStreamId = -1
    }

    fun toggleSoundLockFocused() {
        val stream = focusedStream() ?: return
        if (soundLockedId == stream.id) {
            soundLockedId = -1
        } else {
            soundLockedId = stream.id
            soundIconTick++
        }
        applyAudioRouting()
    }

    // ------------------------------------------------------------------ menu

    fun menuItems(): List<MultiMenuItem> {
        val stream = focusedStream() ?: return emptyList()
        val items = ArrayList<MultiMenuItem>()
        items += MultiMenuItem("add", "Add screen")
        if (streams.size > 1) {
            items += MultiMenuItem("change", "Change channel")
            items += if (stream.paused) MultiMenuItem("pause", "Resume") else MultiMenuItem("pause", "Pause")
            items += if (cornerMode || enlargedId == stream.id) {
                MultiMenuItem("enlarge", "Reduce screen")
            } else {
                MultiMenuItem("enlarge", "Enlarge screen")
            }
            if (streams.size == 2) items += MultiMenuItem("corner", "Move to corner")
            items += if (soundLockedId == stream.id) {
                MultiMenuItem("sound", "Let sound follow selection")
            } else {
                MultiMenuItem("sound", "Keep sound on this screen")
            }
        }
        items += MultiMenuItem("restore", "Restore last screens")
        items += MultiMenuItem("remove", "Remove screen")
        return items
    }

    fun openMenu() {
        if (!active) return
        menuFocus = 0
        menuOpen = true
    }

    fun closeMenu() {
        menuOpen = false
    }

    // ------------------------------------------------------------------ previous screens

    private fun captureSnapshot() {
        val current = streams.map { MultiSavedScreen(it.playlistId, it.channel) }
        if (current.isNotEmpty()) lastScreens = current
    }

    /** Restores the set of screens from before the last add/change/remove; swaps with the current set. */
    fun restoreLastScreens(): Boolean {
        val saved = lastScreens ?: return false
        if (saved.isEmpty()) return false
        val current = streams.map { MultiSavedScreen(it.playlistId, it.channel) }
        streams.forEach { stream ->
            stream.job?.cancel()
            stream.job = null
            stream.session?.release()
            stream.session = null
        }
        streams.clear()
        resetModes()
        menuOpen = false
        lastScreens = current.takeIf { it.isNotEmpty() }
        saved.forEach { screen ->
            val stream = TvMultiStream(nextId++, screen.playlistId, screen.channel, null)
            streams.add(stream)
            startStream(stream)
        }
        focusedId = streams.firstOrNull()?.id ?: -1
        applyAudioRouting()
        return streams.isNotEmpty()
    }

    // ------------------------------------------------------------------ guide (Add screen / Change channel)

    fun openGuide(mode: MultiGuideMode) {
        val stream = focusedStream() ?: return
        guideMode = mode
        guideTargetStreamId = if (mode == MultiGuideMode.CHANGE) stream.id else -1
        guidePlaylistId = stream.playlistId
        guideStartChannelId = stream.channel.id
        guideChannelFocus = 0
        guideFocusPending = true
        guideGroupPanel = false
        guideGroupFocus = 0
        menuOpen = false
        guideOpen = true
    }

    fun closeGuide() {
        guideOpen = false
        guideGroupPanel = false
        guideFocusPending = false
    }

    fun openGroupPanel() {
        guideGroupPanel = true
        guideGroupFocus = 0
    }

    fun closeGroupPanel() {
        guideGroupPanel = false
    }

    /** Keeps the guide overlay's state in sync after a playlist/group row was picked from the panel. */
    fun noteGuideGroupSelected(playlistId: String) {
        guidePlaylistId = playlistId
        guideStartChannelId = null
        guideChannelFocus = 0
        guideFocusPending = true
        guideGroupPanel = false
    }

    fun selectGuideChannel(playlistId: String, channel: Channel) {
        if (!guideOpen) return
        val mode = guideMode
        val target = guideTargetStreamId
        guideOpen = false
        guideGroupPanel = false
        guideFocusPending = false
        if (mode == MultiGuideMode.CHANGE && streams.any { it.id == target }) {
            focusedId = target
            replaceStreamChannel(target, playlistId, channel)
        } else {
            addStream(playlistId, channel)
        }
        applyAudioRouting()
    }

    // ------------------------------------------------------------------ player creation

    private fun startStream(stream: TvMultiStream) {
        stream.job?.cancel()
        stream.loading = true
        stream.buffering = true
        stream.error = null
        val preferences = AppModule.playerPreferences
        stream.job = scope.launch {
            var created: ChannelPlayback? = null
            try {
                val playable = withContext(Dispatchers.IO) {
                    AppModule.playlists.prepareChannel(stream.playlistId, stream.channel)
                }
                ensureActive()
                created = PlayerFactory.create(
                    context = context,
                    channel = playable,
                    httpClient = AppModule.httpClient(),
                    subtitlesEnabled = preferences.subtitlesEnabled,
                    preferredSubtitleLanguage = preferences.preferredSubtitleLanguage,
                    // One highlighted stream owns audio; the rest are muted via volume so extra
                    // players never steal audio focus from the focused one.
                    requestAudioFocus = false,
                )
                ensureActive()
                if (streams.none { it === stream }) {
                    created.release()
                    return@launch
                }
                val playback = created
                playback.player.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (stream.session !== playback) return
                        stream.buffering = playbackState == Player.STATE_BUFFERING
                        if (playbackState == Player.STATE_READY) stream.loading = false
                    }

                    override fun onPlayerError(e: PlaybackException) {
                        if (stream.session !== playback) return
                        stream.loading = false
                        stream.buffering = false
                        stream.error = PlaybackErrorFormatter.describe(e)
                    }
                })
                stream.session = playback
                stream.loading = false
                stream.buffering = true
                playback.player.volume = 0f
                playback.player.prepare()
                playback.player.playWhenReady = !stream.paused
                applyAudioRouting()
            } catch (cancelled: CancellationException) {
                created?.release()
                throw cancelled
            } catch (failure: Exception) {
                stream.loading = false
                stream.buffering = false
                stream.error = failure.message ?: "Couldn't prepare the stream"
            }
        }
    }
}
