package com.letstv.app.ui.tv

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.letstv.app.data.local.GUIDE_RETENTION_FUTURE_MS
import com.letstv.app.data.local.GUIDE_RETENTION_PAST_MS
import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.LogoPreference
import com.letstv.app.data.model.Playlist
import com.letstv.app.data.model.PlaylistLibraryOrder
import com.letstv.app.data.model.PlaylistOrder
import com.letstv.app.data.model.Program
import com.letstv.app.di.AppModule
import com.letstv.app.ui.components.LogoCache
import com.letstv.app.ui.components.resolveLogoUrls
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class TvPanel { NONE, GROUPS, MENU, PLAYLIST_SETTINGS }

data class TvGroupEntry(
    val key: String,
    val label: String,
    val count: Int,
)

data class TvPlaylistEntry(
    val playlist: Playlist,
    val channelCount: Int,
    val favoriteCount: Int,
    val groups: List<TvGroupEntry>,
    /** Every real group title in the playlist, including hidden ones (for the visibility window). */
    val allGroupNames: List<String> = emptyList(),
)

/** Side-window target for the "Hide/Unhide groups" picker. */
data class TvGroupVisibilityTarget(
    val playlistId: String,
    val playlistName: String,
    val groups: List<String>,
)

sealed interface TvGroupPanelRow {
    val key: String

    data class PlaylistHeader(
        val entry: TvPlaylistEntry,
        val expanded: Boolean,
    ) : TvGroupPanelRow {
        override val key: String get() = "p:${entry.playlist.id}"
    }

    data class GroupRow(
        val entry: TvPlaylistEntry,
        val group: TvGroupEntry,
        val isCurrent: Boolean,
    ) : TvGroupPanelRow {
        override val key: String get() = "g:${entry.playlist.id}:${group.key}"
    }
}

/** Sort menu target: [groupKey] null means the playlist name (applies to every group). */
data class TvSortTarget(
    val playlistId: String,
    val playlistName: String,
    val groupKey: String?,
    val label: String,
)

/** Long-press programme menu target. [program] is null for a channel with no EPG data. */
data class TvActionTarget(
    val channel: Channel,
    val program: Program?,
)

/**
 * State holder for the Android TV guide: the full stored EPG, per-group channel filtering, the
 * 2D focus cursor, the side panels and the long-press overlays. All mutations run through the same
 * repositories the mobile screens use; nothing here changes playback or recording behaviour.
 */
@Stable
class TvGuideController(
    private val uiPreferences: TvUiPreferences = TvUiPreferences(AppModule.context()),
) {

    var playlistId by mutableStateOf<String?>(null)
        private set
    var requestedPlaylistId by mutableStateOf<String?>(null)
        private set
    var requestedGroupKey by mutableStateOf(Playlist.GROUP_ALL)
        private set
    var requestedKeepFocus = false
        private set
    var requestedFocusChannelId by mutableStateOf<String?>(null)
        private set
    var requestedReuseCache = false
        private set
    var loadRequest by mutableIntStateOf(0)
        private set

    /** Asks the guide composable to (re)load from disk. EPG revision changes reuse the last request. */
    fun requestLoad(
        playlistId: String,
        groupKey: String = Playlist.GROUP_ALL,
        keepFocus: Boolean = false,
        focusChannelId: String? = null,
        reuseCache: Boolean = false,
    ) {
        requestedPlaylistId = playlistId
        requestedGroupKey = groupKey
        requestedKeepFocus = keepFocus
        requestedFocusChannelId = focusChannelId
        requestedReuseCache = reuseCache
        loadRequest++
    }

    /** Last playlist/group the guide showed, when that playlist still exists. */
    fun lastView(): Pair<String, String>? {
        val pid = uiPreferences.lastViewPlaylistId() ?: return null
        if (AppModule.playlists.playlist(pid) == null) return null
        val group = uiPreferences.lastViewGroupKey() ?: Playlist.GROUP_ALL
        return pid to group
    }

    /** Initialized eagerly for the Android TV layout; never touched by mobile screens. */
    private val tvCache = AppTvGuideCache.get()

    var playlistName by mutableStateOf("")
        private set
    var allChannels by mutableStateOf<List<Channel>>(emptyList())
        private set
    var channels by mutableStateOf<List<Channel>>(emptyList())
        private set
    var groups by mutableStateOf<List<String>>(emptyList())
        private set
    var guide by mutableStateOf<Map<String, List<Program>>>(emptyMap())
        private set
    /** Shared hourly "No information" blocks reused by all channels without EPG data. */
    var emptyChannelPrograms by mutableStateOf<List<Program>>(emptyList())
        private set
    var groupKey by mutableStateOf(Playlist.GROUP_ALL)
        private set
    var loading by mutableStateOf(true)
    var now by mutableStateOf(System.currentTimeMillis())
        private set
    var timelineOrigin by mutableStateOf(0L)
        private set
    var timelineEnd by mutableStateOf(0L)
        private set

    var focusChannel by mutableIntStateOf(0)
    var focusProgram by mutableIntStateOf(-1)
    /** Timeline time the cursor sits on. At live this tracks [now]; browsing keeps it fixed. */
    var focusTime by mutableStateOf(0L)
        private set
    /** True while the cursor tracks the clock, so vertical steps stay on current time. */
    var atLive by mutableStateOf(true)
        private set
    var pastBrowse by mutableStateOf(false)
    var scrollToLiveTick by mutableIntStateOf(0)

    var panel by mutableStateOf(TvPanel.NONE)
    var panelFocus by mutableIntStateOf(0)
    var collapsedPlaylists by mutableStateOf(uiPreferences.collapsedPlaylists())
    private var pendingGroupFocus = false
    var panelEntries by mutableStateOf<List<TvPlaylistEntry>>(emptyList())
    var panelRevision by mutableIntStateOf(0)
    var refreshingAllPlaylists by mutableStateOf(false)
        private set

    /** Preferred channel-logo source and linked EPG logos for the loaded playlist. */
    var logoPreference by mutableStateOf(LogoPreference.PLAYLIST)
        private set
    var epgLogos by mutableStateOf<Map<String, String>>(emptyMap())
        private set

    /** Global playlist ordering shown in Playlist settings → Playlist Order. */
    var playlistOrderMode by mutableStateOf(PlaylistLibraryOrder.ALPHABETICAL)
        private set
    var playlistOrderDialog by mutableStateOf(false)
    var playlistOrderFocus by mutableIntStateOf(0)

    /** Non-null while a playlist row is picked up for manual move; OK commits, Back cancels. */
    var reorderPlaylistId by mutableStateOf<String?>(null)
        private set
    private var reorderOriginalEntries: List<TvPlaylistEntry> = emptyList()
    private var reorderOriginalFocus = 0

    var actionTarget by mutableStateOf<TvActionTarget?>(null)
    var actionFocus by mutableIntStateOf(0)
    var sortTarget by mutableStateOf<TvSortTarget?>(null)
    var sortFocus by mutableIntStateOf(0)
    var hideGroupsTarget by mutableStateOf<TvGroupVisibilityTarget?>(null)
    var hideGroupsHidden by mutableStateOf<Set<String>>(emptySet())
    var hideGroupsFocus by mutableIntStateOf(0)
    var assignEpgChannel by mutableStateOf<Channel?>(null)
    var recordProgram by mutableStateOf<Pair<Channel, Program>?>(null)
    var manualRecordChannel by mutableStateOf<Channel?>(null)

    private data class Loaded(
        val playlist: Playlist?,
        val allChannels: List<Channel>,
        val filtered: List<Channel>,
        val groupNames: List<String>,
        val guide: Map<String, List<Program>>,
        val origin: Long,
        val end: Long,
        val dummyPrograms: List<Program>,
        val groupKey: String,
        val epgLogos: Map<String, String>,
        val cachedPlaylist: TvGuideCache.TvCachedPlaylist? = null,
        val needsFullHydration: Boolean = false,
    )

    fun currentChannel(): Channel? = channels.getOrNull(focusChannel)

    /** Candidate logo URLs for [channel], preferred source first, fallback second. */
    fun logoUrls(channel: Channel): List<String> =
        resolveLogoUrls(logoPreference, channel.logoUrl, epgLogos[channel.guideKey])

    fun programsFor(channel: Channel): List<Program> =
        guide[channel.guideKey]?.takeIf { it.isNotEmpty() } ?: emptyChannelPrograms

    fun focusedPrograms(): List<Program> = currentChannel()?.let(::programsFor).orEmpty()

    fun focusedProgram(): Program? = focusedPrograms().getOrNull(focusProgram)

    fun isAtLivePosition(): Boolean = atLive

    private val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var hydrationJob: Job? = null
    private val loadMutex = Mutex()
    private val loadStateLock = Any()
    private var loadGeneration = 0L
    private var loadedEpgRevision = -1L
    private var loadedPreferencesRevision = -1L
    private var loadedPlaylistStamp: String? = null
    private var loadedWindowStart = Long.MIN_VALUE
    private var loadedHasSources = false
    private var fullWindowHydrated = false

    fun dispose() {
        hydrationJob?.cancel()
        hydrationJob = null
        controllerScope.cancel()
    }

    private fun currentLoadGeneration(): Long = synchronized(loadStateLock) { loadGeneration }

    private fun playlistSignature(playlist: Playlist, playlistId: String): String {
        val (len, mtime) = com.letstv.app.data.local.AppStorage.channelsFileLengthAndModified(playlistId)
        return "${playlist.updatedAt}|${playlist.channelOrder}|${playlist.groupOrder}|" +
            "${playlist.groupChannelOrder.hashCode()}|${playlist.hiddenGroups.hashCode()}|" +
            "${playlist.logoPreference}|${playlist.channelCount}|$len|$mtime"
    }

    private fun timelineFor(
        filtered: List<Channel>,
        windowGuide: Map<String, List<Program>>,
        anchorNow: Long,
    ): Triple<Long, Long, List<Program>> {
        val (rawOrigin, rawEnd) = TvGuideMath.timelineBounds(filtered, windowGuide, anchorNow)
        val hasMissing = filtered.any { windowGuide[it.guideKey].isNullOrEmpty() }
        if (!hasMissing) return Triple(rawOrigin, rawEnd, emptyList())
        val hour = 60 * 60_000L
        val origin = minOf(rawOrigin, Math.floorDiv(rawOrigin, hour) * hour)
        val end = maxOf(rawEnd, -Math.floorDiv(-rawEnd, hour) * hour)
        return Triple(origin, end, TvGuideMath.dummyPrograms(TvGuideMath.DUMMY_EPG_SOURCE, origin, end))
    }

    suspend fun load(
        playlistId: String,
        groupKey: String,
        keepFocus: Boolean = false,
        focusChannelId: String? = null,
        reuseCache: Boolean = false,
    ) {
        val generation = synchronized(loadStateLock) { ++loadGeneration }
        val initial = this.playlistId != playlistId
        if (initial && channels.isEmpty()) loading = true
        val previousChannelId = if (keepFocus) currentChannel()?.id else null
        val previousFocusTime = focusTime
        val previousAtLive = atLive
        val previousPastBrowse = pastBrowse
        val anchorNow = System.currentTimeMillis()
        val windowStart = Math.floorDiv(anchorNow - GUIDE_WINDOW_PAST_MS, GUIDE_WINDOW_STEP_MS) *
            GUIDE_WINDOW_STEP_MS
        // Ceil the future edge so the full 7-day horizon stays visible past the hour boundary.
        val windowEnd = -Math.floorDiv(-(anchorNow + GUIDE_WINDOW_FUTURE_MS), GUIDE_WINDOW_STEP_MS) *
            GUIDE_WINDOW_STEP_MS
        val fastStart = Math.floorDiv(anchorNow - FAST_WINDOW_PAST_MS, GUIDE_WINDOW_STEP_MS) *
            GUIDE_WINDOW_STEP_MS
        val fastEnd = -Math.floorDiv(-(anchorNow + FAST_WINDOW_FUTURE_MS), GUIDE_WINDOW_STEP_MS) *
            GUIDE_WINDOW_STEP_MS
        val epgRev = AppModule.epg.guideRevision.value
        val prefRev = AppModule.playlists.preferencesRevision.value
        val canFastSwitchGroup = reuseCache &&
            !initial &&
            allChannels.isNotEmpty() &&
            loadedWindowStart == windowStart &&
            loadedEpgRevision == epgRev &&
            loadedPreferencesRevision == prefRev &&
            (guide.isNotEmpty() || !loadedHasSources)
        if (!canFastSwitchGroup) {
            hydrationJob?.cancel()
            hydrationJob = null
        }
        // Only clear the previous playlist's map when switching playlists so two large guides do
        // not coexist in heap; same-playlist updates keep the visible guide intact until swap.
        if (initial && guide.isNotEmpty()) guide = emptyMap()
        val loaded = withContext(Dispatchers.IO) {
            val jobContext = coroutineContext
            loadMutex.withLock {
                // A newer load superseded this one before it got the lock: skip the heavy read.
                if (generation != currentLoadGeneration()) return@withLock null
                jobContext.ensureActive()
                val playlist = AppModule.playlists.playlist(playlistId)
                val resolvedGroupKey = if (
                    groupKey != Playlist.GROUP_ALL &&
                    groupKey != Playlist.GROUP_FAVORITES &&
                    playlist?.hiddenGroups?.contains(groupKey) == true
                ) {
                    Playlist.GROUP_ALL
                } else {
                    groupKey
                }
                val stamp = playlist?.let { playlistSignature(it, playlistId) }
                if (canFastSwitchGroup && playlist != null && stamp == loadedPlaylistStamp) {
                    val filtered = AppTvGuideCache.loadPlaylist(playlist).channelsForGroup(resolvedGroupKey)
                    val windowGuide = this@TvGuideController.guide
                    val (origin, end, dummy) = timelineFor(filtered, windowGuide, anchorNow)
                    return@withLock Loaded(
                        playlist = playlist,
                        allChannels = this@TvGuideController.allChannels,
                        filtered = filtered,
                        groupNames = this@TvGuideController.groups,
                        guide = windowGuide,
                        origin = origin,
                        end = end,
                        dummyPrograms = dummy,
                        groupKey = resolvedGroupKey,
                        epgLogos = this@TvGuideController.epgLogos,
                        cachedPlaylist = null,
                        needsFullHydration = false,
                    )
                }
                val cachedPlaylist = playlist?.let { AppTvGuideCache.loadPlaylist(it) }
                val all = cachedPlaylist?.orderedAllChannels ?: emptyList()
                val names = cachedPlaylist?.groupNames ?: emptyList()
                val filtered = cachedPlaylist?.channelsForGroup(resolvedGroupKey) ?: emptyList()
                jobContext.ensureActive()
                val sources = AppModule.epg.sources(playlistId)
                val hasSources = sources.isNotEmpty()
                val coldStart = initial && guide.isEmpty()
                val windowGuide: Map<String, List<Program>>
                val needsHydration: Boolean
                if (cachedPlaylist == null || !hasSources || cachedPlaylist.guideKeys.isEmpty()) {
                    windowGuide = AppTvGuideCache.loadGuide(playlistId, cachedPlaylist ?: return@withLock Loaded(
                        playlist, all, filtered, names, emptyMap(), anchorNow, anchorNow, emptyList(), resolvedGroupKey, emptyMap(),
                    ), windowStart, windowEnd) {
                        jobContext.isActive && generation == currentLoadGeneration()
                    }
                    needsHydration = false
                } else {
                    val warm = AppTvGuideCache.loadWarmGuideIfAvailable(
                        playlistId = playlistId,
                        cachedPlaylist = cachedPlaylist,
                        fastStart = fastStart,
                        fastEnd = fastEnd,
                        windowStart = windowStart,
                        windowEnd = windowEnd,
                        preferFastColdSlice = coldStart,
                    ) {
                        jobContext.isActive && generation == currentLoadGeneration()
                    }
                    if (warm != null) {
                        windowGuide = warm.guide
                        needsHydration = coldStart || !warm.coversFullWindow
                    } else if (coldStart) {
                        // Do not hold the initial spinner behind SQLite: render channels right away
                        // and stream the fast + full EPG windows cleanly in the background.
                        windowGuide = emptyMap()
                        needsHydration = true
                    } else {
                        // Cold SQLite query: load only the near-term 24h slice first so the TV
                        // guide renders immediately, then hydrate the full 9-day rolling cache.
                        windowGuide = AppModule.epg.guideForChannels(
                            playlistId = playlistId,
                            from = fastStart,
                            to = fastEnd,
                            channelIds = cachedPlaylist.guideKeys,
                        ) {
                            jobContext.isActive && generation == currentLoadGeneration()
                        }
                        needsHydration = true
                    }
                }
                jobContext.ensureActive()
                val (origin, end, dummy) = timelineFor(filtered, windowGuide, anchorNow)
                val epgLogos = if (coldStart && needsHydration) {
                    emptyMap()
                } else {
                    runCatching { AppModule.epg.channelLogos(playlistId) }.getOrDefault(emptyMap())
                }
                loadedEpgRevision = epgRev
                loadedPreferencesRevision = prefRev
                loadedPlaylistStamp = stamp
                loadedWindowStart = windowStart
                loadedHasSources = hasSources
                fullWindowHydrated = !needsHydration
                Loaded(
                    playlist = playlist,
                    allChannels = all,
                    filtered = filtered,
                    groupNames = names,
                    guide = windowGuide,
                    origin = origin,
                    end = end,
                    dummyPrograms = dummy,
                    groupKey = resolvedGroupKey,
                    epgLogos = epgLogos,
                    cachedPlaylist = cachedPlaylist,
                    needsFullHydration = needsHydration,
                )
            }
        } ?: return
        // Never let a superseded or cancelled load overwrite a newer one's state.
        if (generation != currentLoadGeneration()) return
        this.playlistId = playlistId
        this.groupKey = loaded.groupKey
        playlistName = loaded.playlist?.name ?: "Playlist"
        allChannels = loaded.allChannels
        channels = loaded.filtered
        groups = loaded.groupNames
        now = anchorNow
        timelineOrigin = loaded.origin
        timelineEnd = loaded.end
        emptyChannelPrograms = loaded.dummyPrograms
        guide = loaded.guide
        logoPreference = loaded.playlist?.logoPreference ?: LogoPreference.PLAYLIST
        epgLogos = loaded.epgLogos

        var restored = false
        if (keepFocus && previousChannelId != null) {
            val index = channels.indexOfFirst { it.id == previousChannelId }
            if (index >= 0) {
                focusChannel = index
                val programs = programsFor(channels[index])
                if (previousAtLive) {
                    atLive = true
                    pastBrowse = false
                    focusTime = anchorNow
                    focusProgram = if (programs.isEmpty()) -1 else TvGuideMath.nearestProgramIndex(programs, anchorNow)
                } else {
                    atLive = false
                    pastBrowse = previousPastBrowse
                    focusTime = previousFocusTime
                    focusProgram = if (programs.isEmpty()) -1
                    else TvGuideMath.nearestProgramIndex(programs, previousFocusTime)
                }
                restored = true
            }
        }
        if (!restored && focusChannelId != null) {
            val index = channels.indexOfFirst { it.id == focusChannelId }
            if (index >= 0) {
                focusChannel = index
                atLive = true
                pastBrowse = false
                focusTime = anchorNow
                val programs = programsFor(channels[index])
                focusProgram = if (programs.isEmpty()) -1 else TvGuideMath.nearestProgramIndex(programs, anchorNow)
                restored = true
            }
        }
        if (!restored) focusFirstLive(anchorNow)
        if (!keepFocus) {
            pastBrowse = false
            scrollToLiveTick++
        }
        uiPreferences.saveLastView(playlistId, loaded.groupKey)
        // Any later reload (EPG refresh finishing, favourite/EPG edit) keeps the cursor where it is.
        requestedKeepFocus = true
        requestedFocusChannelId = null
        loading = false
        if (loaded.needsFullHydration && loaded.cachedPlaylist != null) {
            scheduleFullWindowHydration(
                targetPlaylistId = playlistId,
                cachedPlaylist = loaded.cachedPlaylist,
                fastStart = fastStart,
                fastEnd = fastEnd,
                windowStart = windowStart,
                windowEnd = windowEnd,
                expectedEpgRev = epgRev,
                runAutoRefreshAfter = initial,
                needsInitialFastSlice = loaded.guide.isEmpty(),
            )
        } else if (initial) {
            // Pass the already-loaded channels and guide window so autoRefreshIfNeeded skips a redundant disk scan.
            AppModule.epg.autoRefreshIfNeeded(playlistId, loaded.allChannels, loaded.guide)
        }
    }

    private fun scheduleFullWindowHydration(
        targetPlaylistId: String,
        cachedPlaylist: TvGuideCache.TvCachedPlaylist,
        fastStart: Long,
        fastEnd: Long,
        windowStart: Long,
        windowEnd: Long,
        expectedEpgRev: Long,
        runAutoRefreshAfter: Boolean,
        needsInitialFastSlice: Boolean,
    ) {
        hydrationJob?.cancel()
        hydrationJob = controllerScope.launch {
            suspend fun publish(newGuide: Map<String, List<Program>>, newLogos: Map<String, String>?, fullDone: Boolean) {
                withContext(Dispatchers.Main) {
                    if (this@TvGuideController.playlistId != targetPlaylistId ||
                        loadedEpgRevision != expectedEpgRev
                    ) {
                        return@withContext
                    }
                    val currentAnchor = System.currentTimeMillis()
                    val (origin, end, dummy) = timelineFor(channels, newGuide, currentAnchor)
                    timelineOrigin = origin
                    timelineEnd = end
                    emptyChannelPrograms = dummy
                    guide = newGuide
                    if (newLogos != null && epgLogos != newLogos) {
                        epgLogos = newLogos
                    }
                    if (fullDone) fullWindowHydrated = true
                    val focused = currentChannel()
                    if (focused != null) {
                        val targetAt = if (atLive) now else focusTime
                        val programs = programsFor(focused)
                        focusProgram = if (programs.isEmpty()) -1
                        else TvGuideMath.nearestProgramIndex(programs, targetAt)
                    }
                }
            }

            if (needsInitialFastSlice) {
                val fastPair = loadMutex.withLock {
                    if (this@TvGuideController.playlistId != targetPlaylistId ||
                        loadedEpgRevision != expectedEpgRev
                    ) {
                        return@withLock null
                    }
                    val fastGuide = runCatching {
                        AppModule.epg.guideForChannels(
                            playlistId = targetPlaylistId,
                            from = fastStart,
                            to = fastEnd,
                            channelIds = cachedPlaylist.guideKeys,
                        ) {
                            coroutineContext.isActive &&
                                this@TvGuideController.playlistId == targetPlaylistId &&
                                loadedEpgRevision == expectedEpgRev
                        }
                    }.getOrNull() ?: return@withLock null
                    val logos = runCatching { AppModule.epg.channelLogos(targetPlaylistId) }.getOrDefault(emptyMap())
                    fastGuide to logos
                }
                if (fastPair != null && fastPair.first.isNotEmpty()) {
                    publish(fastPair.first, fastPair.second, fullDone = false)
                }
            }

            val fullResult = loadMutex.withLock {
                if (this@TvGuideController.playlistId != targetPlaylistId ||
                    loadedEpgRevision != expectedEpgRev ||
                    fullWindowHydrated
                ) {
                    return@withLock null
                }
                val fullGuide = runCatching {
                    AppTvGuideCache.loadGuide(targetPlaylistId, cachedPlaylist, windowStart, windowEnd) {
                        coroutineContext.isActive &&
                            this@TvGuideController.playlistId == targetPlaylistId &&
                            loadedEpgRevision == expectedEpgRev
                    }
                }.getOrNull() ?: return@withLock null
                val logos = runCatching { AppModule.epg.channelLogos(targetPlaylistId) }.getOrDefault(emptyMap())
                fullGuide to logos
            } ?: return@launch

            publish(fullResult.first, fullResult.second, fullDone = true)
            if (runAutoRefreshAfter) {
                AppModule.epg.autoRefreshIfNeeded(targetPlaylistId, cachedPlaylist.orderedAllChannels, fullResult.first)
            }
        }
    }

    private fun focusFirstLive(at: Long = now) {
        focusChannel = 0
        atLive = true
        pastBrowse = false
        focusTime = at
        val channel = channels.firstOrNull() ?: run {
            focusProgram = -1
            return
        }
        focusProgram = TvGuideMath.nearestProgramIndex(programsFor(channel), at)
    }

    /** Moves the cursor back to the current live programme of the focused channel. */
    fun moveToLive() {
        now = System.currentTimeMillis()
        atLive = true
        pastBrowse = false
        focusTime = now
        val channel = currentChannel() ?: return
        focusProgram = TvGuideMath.nearestProgramIndex(programsFor(channel), now)
        scrollToLiveTick++
    }

    /** Focuses one channel at the current clock time (used when the player overlay opens the guide). */
    fun focusChannelAtLive(index: Int) {
        if (channels.isEmpty()) return
        focusChannel = index.coerceIn(0, channels.lastIndex)
        now = System.currentTimeMillis()
        atLive = true
        pastBrowse = false
        focusTime = now
        val channel = channels[focusChannel]
        focusProgram = TvGuideMath.nearestProgramIndex(programsFor(channel), now)
    }

    /** Long-press Left at the live position: one hour/previous-programme step into the past. */
    fun enterPastBrowseLeft() {
        if (focusedPrograms().isEmpty()) return
        horizontalStep(-1)
    }

    /**
     * Left/Right cursor step: either the adjacent programme when it is within one hour, or one
     * hour along the timeline inside a long programme. Crossing the live programme's wall-clock
     * position snaps back to live so the current time is always reachable.
     */
    fun stepProgram(delta: Int) {
        horizontalStep(delta)
    }

    private fun horizontalStep(delta: Int) {
        val programs = focusedPrograms()
        if (programs.isEmpty()) return
        val currentTime = if (atLive) now else focusTime
        val currentIndex = TvGuideMath.nearestProgramIndex(programs, currentTime)
        val targetRaw = TvGuideMath.horizontalStepTarget(
            programs = programs,
            currentTime = currentTime,
            delta = delta,
            minTime = timelineOrigin,
            maxTime = timelineEnd,
        )
        if (targetRaw == currentTime) return
        var targetIndex = TvGuideMath.nearestProgramIndex(programs, targetRaw)
        val liveIndex = programs.indexOfFirst { it.isLiveAt(now) }
        var targetTime = targetRaw
        var targetAtLive = false
        val crossedBackFromFuture = delta < 0 && !atLive && currentTime > now && targetRaw <= now
        if (liveIndex >= 0) {
            val targetIsLiveProgram = targetIndex == liveIndex
            val enteringLiveProgram = targetIsLiveProgram && currentIndex != liveIndex &&
                targetTime <= now
            val crossingNow = targetIsLiveProgram && currentIndex == liveIndex && (
                (currentTime < now && targetTime >= now) ||
                    (currentTime > now && targetTime <= now) ||
                    targetTime == now
                )
            if (enteringLiveProgram || crossingNow) {
                targetTime = now
                targetAtLive = true
            }
        }
        // Leftward movement from the future always stops at the current time, even when the
        // programme step skips over the live block or the channel has a gap around now.
        if (crossedBackFromFuture && !targetAtLive) {
            targetTime = now
            targetAtLive = true
            targetIndex = TvGuideMath.nearestProgramIndex(programs, now)
        }
        focusTime = if (targetAtLive) now else targetTime
        focusProgram = if (targetAtLive) liveIndex.takeIf { it >= 0 } ?: targetIndex else targetIndex
        atLive = targetAtLive
        pastBrowse = !targetAtLive && focusTime < now
    }

    fun stepChannel(delta: Int) {
        val count = channels.size
        if (count == 0) return
        val next = ((focusChannel + delta) % count + count) % count
        if (next == focusChannel) return
        focusChannel = next
        val programs = programsFor(channels[next])
        if (programs.isEmpty()) {
            focusProgram = -1
        } else if (atLive) {
            focusTime = now
            focusProgram = TvGuideMath.nearestProgramIndex(programs, now)
        } else {
            // Keep the same timeline cursor on every channel; programme boundaries never drag
            // the view sideways while stepping up/down.
            focusProgram = TvGuideMath.nearestProgramIndex(programs, focusTime)
        }
    }

    /** Re-downloads every playlist, then reloads the panel and active guide. */
    suspend fun refreshAllPlaylists(): Int {
        if (refreshingAllPlaylists) return 0
        refreshingAllPlaylists = true
        var failures = 0
        try {
            val playlists = withContext(Dispatchers.IO) { AppModule.playlists.playlists() }
            playlists.forEach { playlist ->
                runCatching {
                    withContext(Dispatchers.IO) { AppModule.playlists.refresh(playlist.id) }
                }.onFailure { failures++ }
            }
            loadPanelEntries()
            val pid = playlistId
            if (pid != null) requestLoad(pid, groupKey, keepFocus = true)
        } finally {
            refreshingAllPlaylists = false
        }
        return failures
    }

    /** Moves the clock forward on the 30 s ticker; keeps a live cursor on the current programme. */
    fun tickNow() {
        val channel = currentChannel()
        val programs = channel?.let(::programsFor).orEmpty()
        now = System.currentTimeMillis()
        if (atLive) {
            focusTime = now
            focusProgram = if (programs.isEmpty()) -1 else TvGuideMath.nearestProgramIndex(programs, now)
        }
    }

    // ------------------------------------------------------------------ panels

    private var panelEntriesLoaded = false
    private val panelLoadMutex = Mutex()

    /**
     * Loads the playlist/group rows for the side panel. The first call reads every playlist's
     * channel list once; later calls reuse the cached rows until [invalidatePanelEntries] (or an
     * explicit [force] reload after a sort/favorite/refresh change).
     */
    /** Builds one panel row from the playlist's cached summary (reads disk; call on IO). */
    private fun buildPanelEntry(playlist: Playlist): TvPlaylistEntry {
        val summary = AppTvGuideCache.loadSummary(playlist)
        val hidden = playlist.hiddenGroups
        val hiddenChannels = summary.groupNames
            .filter { it in hidden }
            .sumOf { summary.groupCounts[it] ?: 0 }
        val visibleChannels = (summary.channelCount - hiddenChannels).coerceAtLeast(0)
        val groupEntries = buildList {
            add(
                TvGroupEntry(
                    key = Playlist.GROUP_FAVORITES,
                    label = Playlist.FAVORITES_LABEL,
                    count = summary.favoriteCount,
                ),
            )
            add(
                TvGroupEntry(
                    key = Playlist.GROUP_ALL,
                    label = "All channels",
                    count = visibleChannels,
                ),
            )
            summary.groupNames.forEach { name ->
                if (name !in hidden) {
                    add(TvGroupEntry(key = name, label = name, count = summary.groupCounts[name] ?: 0))
                }
            }
        }
        return TvPlaylistEntry(
            playlist = playlist,
            channelCount = summary.channelCount,
            favoriteCount = summary.favoriteCount,
            groups = groupEntries,
            allGroupNames = summary.groupNames,
        )
    }

    /**
     * Re-reads the summary for one playlist after a change that touches only that playlist (for
     * example a favourite toggle) instead of rebuilding every playlist's panel row.
     */
    private suspend fun refreshPanelEntry(playlistId: String) {
        val playlist = AppModule.playlists.playlist(playlistId) ?: return
        val entry = withContext(Dispatchers.IO) { buildPanelEntry(playlist) }
        if (panelEntries.none { it.playlist.id == playlistId }) return
        panelEntries = panelEntries.map { if (it.playlist.id == playlistId) entry else it }
        panelRevision++
    }

    suspend fun loadPanelEntries(force: Boolean = true) {
        if (!force && panelEntriesLoaded) return
        panelLoadMutex.withLock {
            if (!force && panelEntriesLoaded) return
            val loaded = withContext(Dispatchers.IO) {
                val playlists = AppModule.playlists.playlists()
                val entries = playlists.map(::buildPanelEntry)
                entries to AppModule.playlists.playlistLibraryOrder()
            }
            panelEntries = loaded.first
            playlistOrderMode = loaded.second
            panelEntriesLoaded = true
            panelRevision++
        }
    }

    /** Drops the cached panel rows after the library changed (playlist saved, deleted, restored). */
    fun invalidatePanelEntries() {
        panelEntriesLoaded = false
    }

    /** Background warm-up so the first open of the "My list" panel is instant. */
    suspend fun warmPanelEntries() = loadPanelEntries(force = false)

    private var groupRowsCache: List<TvGroupPanelRow>? = null
    private var groupRowsCacheEntries: List<TvPlaylistEntry>? = null
    private var groupRowsCacheCollapsed: Set<String>? = null
    private var groupRowsCachePlaylistId: String? = null
    private var groupRowsCacheGroupKey: String? = null

    fun groupRows(): List<TvGroupPanelRow> {
        val entries = panelEntries
        val collapsed = collapsedPlaylists
        val pid = playlistId
        val gk = groupKey
        val cache = groupRowsCache
        if (cache != null &&
            groupRowsCacheEntries === entries &&
            groupRowsCacheCollapsed == collapsed &&
            groupRowsCachePlaylistId == pid &&
            groupRowsCacheGroupKey == gk
        ) {
            return cache
        }
        val rows = buildList {
            entries.forEach { entry ->
                val expanded = entry.playlist.id !in collapsed
                add(TvGroupPanelRow.PlaylistHeader(entry, expanded))
                if (expanded) {
                    entry.groups.forEach { group ->
                        add(
                            TvGroupPanelRow.GroupRow(
                                entry = entry,
                                group = group,
                                isCurrent = entry.playlist.id == pid && group.key == gk,
                            ),
                        )
                    }
                }
            }
        }
        groupRowsCache = rows
        groupRowsCacheEntries = entries
        groupRowsCacheCollapsed = collapsed
        groupRowsCachePlaylistId = pid
        groupRowsCacheGroupKey = gk
        return rows
    }

    /**
     * Opens the groups panel with the focus already on the focused channel's own group row for the
     * current playlist. Ungrouped channels (or a missing group row) land on that playlist's
     * All channels row instead.
     */
    fun openGroupsPanel() {
        pendingGroupFocus = panelEntries.isEmpty()
        if (pendingGroupFocus) {
            panelFocus = 0
        } else {
            focusChannelGroupInPanel()
        }
        panel = TvPanel.GROUPS
    }

    /**
     * Applies the channel-group focus once the panel entries have loaded for the first time. Once
     * the user navigates the panel themselves the pending focus is dropped, so an async entries
     * reload never yanks the selector back up the list.
     */
    fun applyPendingGroupFocus() {
        if (!pendingGroupFocus) return
        pendingGroupFocus = false
        if (panel == TvPanel.GROUPS) focusChannelGroupInPanel()
    }

    fun cancelPendingGroupFocus() {
        pendingGroupFocus = false
    }

    /** Focuses the panel row for the focused channel's group; falls back to All channels. */
    fun focusChannelGroupInPanel() {
        val pid = playlistId
        if (pid != null && pid in collapsedPlaylists) {
            collapsedPlaylists = collapsedPlaylists - pid
            uiPreferences.saveCollapsedPlaylists(collapsedPlaylists)
        }
        val rows = groupRows()
        val channelGroup = currentChannel()?.groupTitle?.takeIf { it.isNotBlank() }
        fun groupRowIndex(groupKey: String): Int = rows.indexOfFirst { row ->
            row is TvGroupPanelRow.GroupRow &&
                row.entry.playlist.id == pid &&
                row.group.key == groupKey
        }
        var index = if (channelGroup != null) groupRowIndex(channelGroup) else -1
        if (index < 0) index = groupRowIndex(Playlist.GROUP_ALL)
        if (index < 0) {
            index = rows.indexOfFirst { row ->
                row is TvGroupPanelRow.PlaylistHeader && row.entry.playlist.id == pid
            }
        }
        panelFocus = if (index >= 0) index else 0
    }

    fun togglePlaylistExpanded(id: String) {
        collapsedPlaylists = if (id in collapsedPlaylists) collapsedPlaylists - id else collapsedPlaylists + id
        uiPreferences.saveCollapsedPlaylists(collapsedPlaylists)
    }

    /** Switches the guide to a playlist/group from the side panel and closes the panel. */
    fun selectGroup(playlistId: String, groupKey: String) {
        panel = TvPanel.NONE
        pastBrowse = false
        // Same playlist group switches reuse the in-memory channels and parsed guide.
        requestLoad(playlistId, groupKey, keepFocus = false, reuseCache = true)
    }

    suspend fun applySort(target: TvSortTarget, order: PlaylistOrder) {
        withContext(Dispatchers.IO) {
            if (target.groupKey == null) {
                AppModule.playlists.setChannelOrder(target.playlistId, order)
            } else {
                AppModule.playlists.setGroupChannelOrder(target.playlistId, target.groupKey, order)
            }
        }
        sortTarget = null
        loadPanelEntries()
        val pid = playlistId
        if (pid == target.playlistId) requestLoad(pid, groupKey, keepFocus = true)
        panelFocus = panelFocus.coerceIn(0, (groupRows().size - 1).coerceAtLeast(0))
    }

    /** Opens the Hide/Unhide groups side window for the playlist behind [target]. */
    fun openGroupVisibility(target: TvSortTarget) {
        val entry = panelEntries.firstOrNull { it.playlist.id == target.playlistId }
        val playlist = AppModule.playlists.playlist(target.playlistId) ?: entry?.playlist
        val allGroups = entry?.allGroupNames?.takeIf { it.isNotEmpty() }
            ?: AppModule.playlists.groups(target.playlistId)
        hideGroupsTarget = TvGroupVisibilityTarget(
            playlistId = target.playlistId,
            playlistName = playlist?.name ?: target.playlistName,
            groups = allGroups,
        )
        hideGroupsHidden = playlist?.hiddenGroups.orEmpty()
        hideGroupsFocus = 0
    }

    // ------------------------------------------------------- playlist library order

    fun openPlaylistOrderDialog() {
        playlistOrderDialog = true
        playlistOrderFocus = if (playlistOrderMode == PlaylistLibraryOrder.MANUAL) 1 else 0
    }

    suspend fun applyPlaylistOrderMode(mode: PlaylistLibraryOrder) {
        withContext(Dispatchers.IO) { AppModule.playlists.setPlaylistLibraryOrder(mode) }
        playlistOrderDialog = false
        playlistOrderMode = mode
        if (reorderPlaylistId != null) cancelPlaylistReorder()
        loadPanelEntries()
        val count = PLAYLIST_SETTINGS_FIXED_ROWS + panelEntries.size
        panelFocus = panelFocus.coerceIn(0, (count - 1).coerceAtLeast(0))
    }

    /** Picks up a playlist row for manual reordering (long-press OK in manual mode). */
    fun beginPlaylistReorder(entryIndex: Int) {
        if (reorderPlaylistId != null) return
        val entry = panelEntries.getOrNull(entryIndex) ?: return
        reorderOriginalEntries = panelEntries
        reorderOriginalFocus = panelFocus
        reorderPlaylistId = entry.playlist.id
        panelFocus = PLAYLIST_SETTINGS_FIXED_ROWS + entryIndex
    }

    /** Moves the picked-up playlist one row up/down; never above the settings rows. */
    fun moveReorderedPlaylist(delta: Int) {
        val id = reorderPlaylistId ?: return
        val current = panelEntries.indexOfFirst { it.playlist.id == id }
        if (current < 0 || panelEntries.isEmpty()) return
        val target = (current + delta).coerceIn(0, panelEntries.lastIndex)
        if (target == current) return
        val updated = panelEntries.toMutableList()
        val moved = updated.removeAt(current)
        updated.add(target, moved)
        panelEntries = updated
        panelRevision++
        panelFocus = PLAYLIST_SETTINGS_FIXED_ROWS + target
    }

    /** Drops the in-flight reorder and restores the order shown before it started. */
    fun cancelPlaylistReorder() {
        if (reorderPlaylistId == null) return
        panelEntries = reorderOriginalEntries
        reorderPlaylistId = null
        panelFocus = reorderOriginalFocus
        panelRevision++
    }

    /** OK during a reorder: persists the new manual order and leaves reorder mode. */
    suspend fun commitPlaylistReorder() {
        val movedId = reorderPlaylistId ?: return
        val movedIndex = panelEntries.indexOfFirst { it.playlist.id == movedId }.coerceAtLeast(0)
        val ids = panelEntries.map { it.playlist.id }
        withContext(Dispatchers.IO) { AppModule.playlists.saveManualPlaylistOrder(ids) }
        reorderPlaylistId = null
        playlistOrderMode = PlaylistLibraryOrder.MANUAL
        loadPanelEntries()
        panelFocus = if (panelEntries.isEmpty()) {
            0
        } else {
            val maxRow = PLAYLIST_SETTINGS_FIXED_ROWS + panelEntries.lastIndex
            (PLAYLIST_SETTINGS_FIXED_ROWS + movedIndex)
                .coerceIn(PLAYLIST_SETTINGS_FIXED_ROWS, maxRow)
        }
    }

    /** Hides one real group, e.g. from the group long-press menu. */
    suspend fun hideGroup(playlistId: String, group: String) {
        setGroupVisible(playlistId, group, visible = false)
    }

    /**
     * Persists whether [group] is visible on the playlist (survives restarts and refreshes),
     * refreshes the side panel and reloads the guide when the active playlist is affected.
     */
    suspend fun setGroupVisible(playlistId: String, group: String, visible: Boolean) {
        withContext(Dispatchers.IO) {
            AppModule.playlists.setGroupHidden(playlistId, group, hidden = !visible)
        }
        val hidden = withContext(Dispatchers.IO) { AppModule.playlists.hiddenGroups(playlistId) }
        if (hideGroupsTarget?.playlistId == playlistId) hideGroupsHidden = hidden
        loadPanelEntries()
        if (this.playlistId == playlistId) {
            val nextGroup = if (!visible && groupKey == group) Playlist.GROUP_ALL else groupKey
            requestLoad(playlistId, nextGroup, keepFocus = true)
        }
        panelFocus = panelFocus.coerceIn(0, (groupRows().size - 1).coerceAtLeast(0))
    }

    suspend fun setFavorite(channelId: String, favorite: Boolean) {
        val pid = playlistId ?: return
        withContext(Dispatchers.IO) { AppModule.playlists.setFavorite(pid, channelId, favorite) }
        // Only the favourite counts in that one playlist changed; refresh its panel row in place
        // instead of re-reading every playlist's summary.
        if (panel == TvPanel.GROUPS || panel == TvPanel.PLAYLIST_SETTINGS) refreshPanelEntry(pid)
        requestLoad(pid, groupKey, keepFocus = true)
    }

    suspend fun assignEpg(channelId: String, epgChannelId: String?) {
        val pid = playlistId ?: return
        withContext(Dispatchers.IO) { AppModule.playlists.setEpgOverride(pid, channelId, epgChannelId) }
        assignEpgChannel = null
        requestLoad(pid, groupKey, keepFocus = true)
    }
}

/** Guide window loaded around now: 2 days back, 7 days ahead, hour-aligned edges. */
private const val GUIDE_WINDOW_PAST_MS = GUIDE_RETENTION_PAST_MS
private const val GUIDE_WINDOW_FUTURE_MS = GUIDE_RETENTION_FUTURE_MS
private const val FAST_WINDOW_PAST_MS = 6L * 60L * 60_000L
private const val FAST_WINDOW_FUTURE_MS = 18L * 60L * 60_000L
private const val GUIDE_WINDOW_STEP_MS = 60 * 60_000L

/** PLAYLIST_SETTINGS fixed rows before playlist entries: Add, Refresh all, Playlist Order. */
internal const val PLAYLIST_SETTINGS_FIXED_ROWS = 3
