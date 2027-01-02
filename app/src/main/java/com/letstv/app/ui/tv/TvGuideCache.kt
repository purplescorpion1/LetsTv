package com.letstv.app.ui.tv

import com.letstv.app.data.local.AppStorage
import com.letstv.app.data.local.GUIDE_RETENTION_FUTURE_MS
import com.letstv.app.data.local.GUIDE_RETENTION_PAST_MS
import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.EpgSource
import com.letstv.app.data.model.Playlist
import com.letstv.app.data.model.PlaylistOrder
import com.letstv.app.data.model.Program
import com.letstv.app.data.repository.filterOutHiddenGroups
import com.letstv.app.di.AppModule
import com.letstv.app.ui.components.LogoCache
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException

/**
 * Compact disk + in-memory cache exclusively for the Android TV layout (`filesDir/letstv/tv_cache`).
 *
 * Keeps mobile storage, recorders, and backups untouched while eliminating per-switch JSONL parses
 * and random-access XMLTV index scans on Android TV:
 *  - `playlist_<id>.bin` stores a binary summary header (group names, counts, favourites) followed
 *    by the playlist's channels, so "My list" panel loads only read ~200 bytes per playlist.
 *  - `epg_<id>.bin` stores only programmes for `guideKey`s present in that playlist within a
 *    bounded rolling window, pre-grouped and sorted by start time with string-table deduplication.
 *  - Signatures and `AppStorage.TvCacheListener` hooks ensure URL changes, refreshes, edits,
 *    deletions, and expired programmes are pruned cleanly without unbounded growth.
 */
internal class TvGuideCache(
    private val cacheDir: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxEpgFileBytes: Long = MAX_EPG_CACHE_BYTES,
    private val maxTotalBytes: Long = MAX_TOTAL_CACHE_BYTES,
) : AppStorage.TvCacheListener {

    data class TvPlaylistSummary(
        val playlist: Playlist,
        val channelCount: Int,
        val favoriteCount: Int,
        val groupNames: List<String>,
        val groupCounts: Map<String, Int>,
    )

    class TvCachedPlaylist(
        val playlist: Playlist,
        val storedChannels: List<Channel>,
        val orderedAllChannels: List<Channel>,
        val groupNames: List<String>,
        val groupCounts: Map<String, Int>,
        val favoriteCount: Int,
        val guideKeys: Set<String>,
        val playlistSignature: String,
        val guideKeysSignature: String,
    ) {
        private val groupCache = HashMap<String, List<Channel>>()

        fun summary(): TvPlaylistSummary = TvPlaylistSummary(
            playlist = playlist,
            channelCount = storedChannels.size,
            favoriteCount = favoriteCount,
            groupNames = groupNames,
            groupCounts = groupCounts,
        )

        @Synchronized
        fun channelsForGroup(groupKey: String): List<Channel> {
            groupCache[groupKey]?.let { return it }
            val hidden = playlist.hiddenGroups
            val filtered = when (groupKey) {
                Playlist.GROUP_ALL -> {
                    val override = playlist.groupChannelOrder[Playlist.GROUP_ALL]
                    if (override == null || override == playlist.channelOrder.name) {
                        orderedAllChannels
                    } else {
                        sortChannels(
                            storedChannels.filterOutHiddenGroups(hidden),
                            PlaylistOrder.entries.firstOrNull { it.name == override }
                                ?: playlist.channelOrder,
                        )
                    }
                }
                Playlist.GROUP_FAVORITES -> {
                    val favs = storedChannels.filter { channel ->
                        channel.favorite && channel.groupTitle?.let { it in hidden } != true
                    }
                    sortChannels(favs, effectiveOrder(playlist, Playlist.GROUP_FAVORITES))
                }
                else -> {
                    if (groupKey in hidden) {
                        emptyList()
                    } else {
                        val matching = storedChannels.filter { it.groupTitle == groupKey }
                        sortChannels(matching, effectiveOrder(playlist, groupKey))
                    }
                }
            }
            groupCache[groupKey] = filtered
            return filtered
        }
    }

    private class CachedEpg(
        val epgSignature: String,
        val guideKeysSignature: String,
        val cacheFrom: Long,
        val cacheTo: Long,
        val guideByChannel: Map<String, List<Program>>,
    ) {
        /**
         * Returns the programmes overlapping `[windowStart, windowEnd)`. When the requested window
         * covers the whole cached range the cached map is handed back directly: clipping would only
         * duplicate every list shell and, on a low-memory TV box, double the guide footprint.
         */
        fun slice(windowStart: Long, windowEnd: Long): Map<String, List<Program>> {
            if (windowStart <= cacheFrom && windowEnd >= cacheTo) return guideByChannel
            val out = HashMap<String, List<Program>>(minOf(guideByChannel.size, 64))
            guideByChannel.forEach { (channelId, programs) ->
                if (programs.isEmpty()) return@forEach
                // At the cache head (windowStart == cacheFrom) every entry already has stop > start
                // of the cache; a sorted list whose last start is before windowEnd needs no copy.
                if (windowStart <= cacheFrom && programs.last().start < windowEnd) {
                    out[channelId] = programs
                    return@forEach
                }
                val clipped = programs.filter { it.stop > windowStart && it.start < windowEnd }
                if (clipped.isNotEmpty()) out[channelId] = clipped
            }
            return out
        }
    }

    private val lock = Any()
    private val playlistMemory = object : LinkedHashMap<String, TvCachedPlaylist>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TvCachedPlaylist>?): Boolean =
            size > MAX_MEMORY_PLAYLISTS
    }
    private val epgMemory = object : LinkedHashMap<String, CachedEpg>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedEpg>?): Boolean =
            size > MAX_MEMORY_EPG
    }

    // ------------------------------------------------------------------ playlist loading

    fun loadPlaylist(
        playlist: Playlist,
        channelsLength: Long = 0L,
        channelsModified: Long = 0L,
        loadStoredChannels: () -> List<Channel>,
    ): TvCachedPlaylist {
        val signature = buildPlaylistSignature(playlist, channelsLength, channelsModified)
        synchronized(lock) {
            playlistMemory[playlist.id]?.takeIf { it.playlistSignature == signature }?.let { return it }
        }
        val diskFile = playlistFile(playlist.id)
        if (diskFile.exists()) {
            readPlaylistFile(diskFile, playlist, signature)?.let { fromDisk ->
                touchFile(diskFile)
                synchronized(lock) { playlistMemory[playlist.id] = fromDisk }
                return fromDisk
            }
        }
        val stored = loadStoredChannels()
        val built = buildCachedPlaylist(playlist, stored, signature)
        writePlaylistFile(diskFile, built)
        synchronized(lock) {
            playlistMemory[playlist.id] = built
            enforceBudget(playlist.id)
        }
        return built
    }

    fun loadPlaylistSummary(
        playlist: Playlist,
        channelsLength: Long = 0L,
        channelsModified: Long = 0L,
        loadStoredChannels: () -> List<Channel>,
    ): TvPlaylistSummary {
        val signature = buildPlaylistSignature(playlist, channelsLength, channelsModified)
        synchronized(lock) {
            playlistMemory[playlist.id]?.takeIf { it.playlistSignature == signature }?.let {
                return it.summary()
            }
        }
        val diskFile = playlistFile(playlist.id)
        if (diskFile.exists()) {
            readPlaylistSummaryHeader(diskFile, playlist, signature)?.let { return it }
        }
        return loadPlaylist(playlist, channelsLength, channelsModified, loadStoredChannels).summary()
    }

    // ------------------------------------------------------------------ EPG window loading

    data class WarmGuideHit(
        val guide: Map<String, List<Program>>,
        val coversFullWindow: Boolean,
    )

    /**
     * Reads already-cached TV guide data without hitting SQLite. Tries the full rolling window
     * first; if only the clock moved ahead of `PRUNE_LAG_MS`, returns an overlap covering
     * `[fastStart, fastEnd)` so cold startup paints immediately while hydrating in the background.
     */
    fun loadWarmGuideIfAvailable(
        playlistId: String,
        cachedPlaylist: TvCachedPlaylist,
        epgSignature: String?,
        fastStart: Long,
        fastEnd: Long,
        windowStart: Long,
        windowEnd: Long,
        hasSources: Boolean,
        preferFastColdSlice: Boolean = false,
        isActive: () -> Boolean = { true },
    ): WarmGuideHit? {
        val diskFile = epgFile(playlistId)
        if (!hasSources || cachedPlaylist.guideKeys.isEmpty()) {
            synchronized(lock) {
                epgMemory.remove(playlistId)
                if (diskFile.exists()) diskFile.delete()
            }
            return WarmGuideHit(emptyMap(), coversFullWindow = true)
        }
        val guideKeysSig = cachedPlaylist.guideKeysSignature
        synchronized(lock) {
            epgMemory[playlistId]?.let { cached ->
                if (epgSignature != null && isUsableEpg(cached, epgSignature, guideKeysSig, windowStart, windowEnd)) {
                    return WarmGuideHit(cached.slice(windowStart, windowEnd), coversFullWindow = true)
                }
                if ((epgSignature == null || cached.epgSignature == epgSignature) &&
                    cached.guideKeysSignature == guideKeysSig &&
                    cached.cacheFrom <= fastStart &&
                    cached.cacheTo >= fastEnd
                ) {
                    return WarmGuideHit(cached.slice(fastStart, fastEnd), coversFullWindow = false)
                }
            }
        }
        if (!isActive()) throw CancellationException()
        if (diskFile.exists()) {
            if (!preferFastColdSlice && epgSignature != null) {
                readEpgFile(diskFile, epgSignature, guideKeysSig, windowStart, windowEnd)?.let { fromDisk ->
                    touchFile(diskFile)
                    synchronized(lock) { epgMemory[playlistId] = fromDisk }
                    return WarmGuideHit(fromDisk.slice(windowStart, windowEnd), coversFullWindow = true)
                }
            }
            // On cold launch (`preferFastColdSlice = true`), decode only `[fastStart, fastEnd)`
            // using skipBytes for all other days and without blocking on SQLite's sourceStamp.
            readEpgFile(
                file = diskFile,
                expectedEpgSig = epgSignature,
                expectedKeysSig = guideKeysSig,
                windowStart = fastStart,
                windowEnd = fastEnd,
                enforcePruneLag = false,
                filterEnd = fastEnd,
            )?.let { fastSlice ->
                touchFile(diskFile)
                return WarmGuideHit(fastSlice.slice(fastStart, fastEnd), coversFullWindow = false)
            }
        }
        return null
    }

    fun loadGuide(
        playlistId: String,
        cachedPlaylist: TvCachedPlaylist,
        epgSignature: String,
        windowStart: Long,
        windowEnd: Long,
        hasSources: Boolean,
        isActive: () -> Boolean = { true },
        loadGuideWindow: (from: Long, to: Long, channelIds: Set<String>) -> Map<String, List<Program>>,
    ): Map<String, List<Program>> {
        val diskFile = epgFile(playlistId)
        if (!hasSources || cachedPlaylist.guideKeys.isEmpty()) {
            synchronized(lock) {
                epgMemory.remove(playlistId)
                if (diskFile.exists()) diskFile.delete()
            }
            return emptyMap()
        }

        val guideKeysSig = cachedPlaylist.guideKeysSignature
        synchronized(lock) {
            epgMemory[playlistId]?.let { cached ->
                if (isUsableEpg(cached, epgSignature, guideKeysSig, windowStart, windowEnd)) {
                    return cached.slice(windowStart, windowEnd)
                }
            }
        }
        if (!isActive()) throw CancellationException()

        if (diskFile.exists()) {
            readEpgFile(diskFile, epgSignature, guideKeysSig, windowStart, windowEnd)?.let { fromDisk ->
                touchFile(diskFile)
                synchronized(lock) { epgMemory[playlistId] = fromDisk }
                return fromDisk.slice(windowStart, windowEnd)
            }
        }
        if (!isActive()) throw CancellationException()
        // A stale entry for this playlist (expired window or superseded signature) must not stay
        // resident while its replacement is being built or both guide maps sit in the heap at once.
        synchronized(lock) { epgMemory.remove(playlistId) }

        // Build the rolling cache across the display window plus a forward prune-lag tail so the
        // 2-day-past / 7-day-ahead map is reused as the window slides forward instead of rebuilding
        // on every hourly shift. Hour-aligned starts make same-hour group switches hit it.
        val cacheFrom = windowStart
        val wideTo = windowStart + CACHE_FORWARD_MS
        var cleaned = pruneAndSortGuide(
            loadGuideWindow(cacheFrom, wideTo, cachedPlaylist.guideKeys),
            cachedPlaylist.guideKeys,
            cacheFrom,
            wideTo,
        )
        if (!isActive()) throw CancellationException()
        var cacheTo = wideTo
        writeEpgFile(diskFile, epgSignature, guideKeysSig, cacheFrom, cacheTo, cleaned)

        if (diskFile.exists() && diskFile.length() > maxEpgFileBytes) {
            // Extreme guides stay bounded by falling back to the narrower display window.
            cacheTo = windowEnd
            cleaned = pruneAndSortGuide(cleaned, cachedPlaylist.guideKeys, cacheFrom, cacheTo)
            writeEpgFile(diskFile, epgSignature, guideKeysSig, cacheFrom, cacheTo, cleaned)
        }

        val entry = CachedEpg(epgSignature, guideKeysSig, cacheFrom, cacheTo, cleaned)
        synchronized(lock) {
            epgMemory[playlistId] = entry
            enforceBudget(playlistId)
        }
        return entry.slice(windowStart, windowEnd)
    }

    // ------------------------------------------------------------------ invalidation & cleanup

    override fun onPlaylistChanged(playlistId: String) {
        synchronized(lock) {
            playlistMemory.remove(playlistId)
            val file = playlistFile(playlistId)
            if (file.exists()) file.delete()
        }
    }

    override fun onPlaylistDeleted(playlistId: String) {
        synchronized(lock) {
            playlistMemory.remove(playlistId)
            epgMemory.remove(playlistId)
            playlistFile(playlistId).takeIf { it.exists() }?.delete()
            epgFile(playlistId).takeIf { it.exists() }?.delete()
        }
    }

    override fun onEpgChanged(playlistIds: Collection<String>) {
        synchronized(lock) {
            playlistIds.forEach { id ->
                epgMemory.remove(id)
                val file = epgFile(id)
                if (file.exists()) file.delete()
            }
        }
    }

    override fun onLibraryCleared() {
        clearAll()
    }

    fun clearAll() {
        synchronized(lock) {
            playlistMemory.clear()
            epgMemory.clear()
            if (cacheDir.exists()) {
                cacheDir.listFiles()?.forEach { it.delete() }
            }
        }
    }

    fun pruneOrphans(validPlaylistIds: Set<String>) {
        synchronized(lock) {
            if (!cacheDir.exists()) return
            cacheDir.listFiles()?.forEach { file ->
                val name = file.name
                val ownerId = when {
                    name.startsWith(PLAYLIST_PREFIX) && name.endsWith(BIN_EXT) ->
                        name.removePrefix(PLAYLIST_PREFIX).removeSuffix(BIN_EXT)
                    name.startsWith(EPG_PREFIX) && name.endsWith(BIN_EXT) ->
                        name.removePrefix(EPG_PREFIX).removeSuffix(BIN_EXT)
                    else -> null
                }
                if (ownerId == null || ownerId !in validPlaylistIds) {
                    file.delete()
                    if (ownerId != null) {
                        playlistMemory.remove(ownerId)
                        epgMemory.remove(ownerId)
                    }
                }
            }
        }
    }

    private fun enforceBudget(protectedPlaylistId: String) {
        if (!cacheDir.exists()) return
        val files = cacheDir.listFiles()?.filter { it.isFile } ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxTotalBytes) return
        val protectedPlaylist = playlistFile(protectedPlaylistId).name
        val protectedEpg = epgFile(protectedPlaylistId).name
        val candidates = files
            .filter { it.name != protectedPlaylist && it.name != protectedEpg }
            .sortedWith(
                compareBy<File> { !it.name.startsWith(EPG_PREFIX) }
                    .thenBy { it.lastModified() },
            )
        for (file in candidates) {
            if (total <= maxTotalBytes) break
            val len = file.length()
            if (file.delete()) {
                total -= len
                val name = file.name
                if (name.startsWith(EPG_PREFIX)) {
                    epgMemory.remove(name.removePrefix(EPG_PREFIX).removeSuffix(BIN_EXT))
                } else if (name.startsWith(PLAYLIST_PREFIX)) {
                    playlistMemory.remove(name.removePrefix(PLAYLIST_PREFIX).removeSuffix(BIN_EXT))
                }
            }
        }
    }

    // ------------------------------------------------------------------ binary playlist codec

    private fun buildCachedPlaylist(
        playlist: Playlist,
        stored: List<Channel>,
        signature: String,
    ): TvCachedPlaylist {
        val visibleStored = stored.filterOutHiddenGroups(playlist.hiddenGroups)
        val orderedAll = sortChannels(visibleStored, playlist.channelOrder)
        val firstAppearance = stored.mapNotNull { it.groupTitle?.takeIf(String::isNotBlank) }.distinct()
        val groupNames = when (playlist.groupOrder) {
            PlaylistOrder.ALPHABETICAL -> firstAppearance.sorted()
            PlaylistOrder.AS_PLAYLIST -> firstAppearance
        }
        val groupCounts = HashMap<String, Int>()
        val favoriteCount = visibleStored.count { it.favorite }
        val guideKeys = HashSet<String>(stored.size)
        stored.forEach { channel ->
            val group = channel.groupTitle?.takeIf { it.isNotBlank() } ?: "Ungrouped"
            groupCounts[group] = (groupCounts[group] ?: 0) + 1
            guideKeys.add(channel.guideKey)
        }
        val guideKeysSig = buildGuideKeysSignature(guideKeys)
        return TvCachedPlaylist(
            playlist = playlist,
            storedChannels = stored,
            orderedAllChannels = orderedAll,
            groupNames = groupNames,
            groupCounts = groupCounts,
            favoriteCount = favoriteCount,
            guideKeys = guideKeys,
            playlistSignature = signature,
            guideKeysSignature = guideKeysSig,
        )
    }

    private fun readPlaylistSummaryHeader(
        file: File,
        playlist: Playlist,
        expectedSignature: String,
    ): TvPlaylistSummary? = runCatching {
        DataInputStream(BufferedInputStream(FileInputStream(file), 8 * 1024)).use { input ->
            if (input.readInt() != PLAYLIST_MAGIC || input.readInt() != CACHE_VERSION) return null
            val sig = readString(input) ?: return null
            if (sig != expectedSignature) return null
            readString(input) ?: return null // guideKeysSignature
            val channelCount = input.readInt()
            val favoriteCount = input.readInt()
            val groupCount = input.readInt()
            if (groupCount < 0 || groupCount > MAX_COLLECTIONS) return null
            val groupNames = ArrayList<String>(groupCount)
            val groupCounts = HashMap<String, Int>(groupCount)
            repeat(groupCount) {
                val name = readString(input) ?: return null
                val count = input.readInt()
                groupNames.add(name)
                groupCounts[name] = count
            }
            val ungroupedCount = input.readInt()
            if (ungroupedCount > 0) groupCounts["Ungrouped"] = ungroupedCount
            TvPlaylistSummary(playlist, channelCount, favoriteCount, groupNames, groupCounts)
        }
    }.getOrNull()

    private fun readPlaylistFile(
        file: File,
        playlist: Playlist,
        expectedSignature: String,
    ): TvCachedPlaylist? = runCatching {
        DataInputStream(BufferedInputStream(FileInputStream(file), 32 * 1024)).use { input ->
            if (input.readInt() != PLAYLIST_MAGIC || input.readInt() != CACHE_VERSION) return null
            val sig = readString(input) ?: return null
            if (sig != expectedSignature) return null
            val guideKeysSig = readString(input) ?: return null
            val channelCount = input.readInt()
            if (channelCount < 0 || channelCount > MAX_COLLECTIONS) return null
            val favoriteCount = input.readInt()
            val groupCount = input.readInt()
            if (groupCount < 0 || groupCount > MAX_COLLECTIONS) return null
            val groupNames = ArrayList<String>(groupCount)
            val groupCounts = HashMap<String, Int>(groupCount + 1)
            repeat(groupCount) {
                val name = readString(input) ?: return null
                val count = input.readInt()
                groupNames.add(name)
                groupCounts[name] = count
            }
            val ungroupedCount = input.readInt()
            if (ungroupedCount > 0) groupCounts["Ungrouped"] = ungroupedCount

            val channels = ArrayList<Channel>(channelCount)
            val guideKeys = HashSet<String>(channelCount)
            repeat(channelCount) {
                val ch = readChannel(input, playlist.id) ?: return null
                channels.add(ch)
                guideKeys.add(ch.guideKey)
            }
            val orderedAll = sortChannels(
                channels.filterOutHiddenGroups(playlist.hiddenGroups),
                playlist.channelOrder,
            )
            TvCachedPlaylist(
                playlist = playlist,
                storedChannels = channels,
                orderedAllChannels = orderedAll,
                groupNames = groupNames,
                groupCounts = groupCounts,
                favoriteCount = favoriteCount,
                guideKeys = guideKeys,
                playlistSignature = sig,
                guideKeysSignature = guideKeysSig,
            )
        }
    }.getOrNull()

    private fun writePlaylistFile(target: File, cached: TvCachedPlaylist) {
        writeAtomically(target) { out ->
            out.writeInt(PLAYLIST_MAGIC)
            out.writeInt(CACHE_VERSION)
            writeString(out, cached.playlistSignature)
            writeString(out, cached.guideKeysSignature)
            out.writeInt(cached.storedChannels.size)
            out.writeInt(cached.favoriteCount)
            out.writeInt(cached.groupNames.size)
            cached.groupNames.forEach { name ->
                writeString(out, name)
                out.writeInt(cached.groupCounts[name] ?: 0)
            }
            out.writeInt(cached.groupCounts["Ungrouped"] ?: 0)
            cached.storedChannels.forEach { writeChannel(out, it) }
        }
    }

    // ------------------------------------------------------------------ binary EPG codec

    private fun isUsableEpg(
        cached: CachedEpg,
        epgSignature: String,
        guideKeysSignature: String,
        windowStart: Long,
        windowEnd: Long,
    ): Boolean {
        if (cached.epgSignature != epgSignature) return false
        if (cached.guideKeysSignature != guideKeysSignature) return false
        if (cached.cacheFrom > windowStart || cached.cacheTo < windowEnd) return false
        if (windowStart - cached.cacheFrom >= PRUNE_LAG_MS) return false
        return true
    }

    private fun readEpgFile(
        file: File,
        expectedEpgSig: String?,
        expectedKeysSig: String,
        windowStart: Long,
        windowEnd: Long,
        enforcePruneLag: Boolean = true,
        filterEnd: Long = Long.MAX_VALUE,
    ): CachedEpg? = runCatching {
        DataInputStream(BufferedInputStream(FileInputStream(file), 32 * 1024)).use { input ->
            val magic = input.readInt()
            val version = input.readInt()
            if (magic != EPG_MAGIC || (version != CACHE_VERSION && version != CACHE_VERSION_V1)) {
                return null
            }
            val epgSig = readString(input) ?: return null
            if (expectedEpgSig != null && epgSig != expectedEpgSig) return null
            val keysSig = readString(input) ?: return null
            if (keysSig != expectedKeysSig) return null
            val cacheFrom = input.readLong()
            val cacheTo = input.readLong()
            if (cacheFrom > windowStart || cacheTo < windowEnd) return null
            if (enforcePruneLag && windowStart - cacheFrom >= PRUNE_LAG_MS) return null

            val sourceCount = input.readInt()
            if (sourceCount < 0 || sourceCount > MAX_COLLECTIONS) return null
            val sourceIds = ArrayList<String>(sourceCount)
            repeat(sourceCount) {
                sourceIds.add(readString(input) ?: return null)
            }
            val channelCount = input.readInt()
            if (channelCount < 0 || channelCount > MAX_COLLECTIONS) return null
            val map = HashMap<String, List<Program>>(channelCount)
            repeat(channelCount) {
                val channelId = readString(input) ?: return null
                val programCount = input.readInt()
                if (programCount < 0 || programCount > MAX_COLLECTIONS) return null
                val list = ArrayList<Program>(if (filterEnd == Long.MAX_VALUE) programCount else 16)
                repeat(programCount) {
                    val srcIdx = input.readUnsignedShort()
                    if (srcIdx >= sourceIds.size) return null
                    val flags = input.readUnsignedByte()
                    val title: String?
                    val start: Long
                    val stop: Long
                    if (version >= CACHE_VERSION) {
                        // v2 stores timestamps before strings so cold-start slicing skips out-of-window
                        // days without allocating ByteArray/String/Program objects.
                        start = input.readLong()
                        stop = input.readLong()
                        if (stop <= windowStart || start >= filterEnd) {
                            if (!skipString(input)) return null
                            if ((flags and 1) != 0 && !skipString(input)) return null
                            if ((flags and 2) != 0 && !skipString(input)) return null
                            if ((flags and 4) != 0 && !skipString(input)) return null
                            return@repeat
                        }
                        title = readString(input) ?: return null
                    } else {
                        title = readString(input) ?: return null
                        start = input.readLong()
                        stop = input.readLong()
                        if (stop <= windowStart || start >= filterEnd) {
                            if ((flags and 1) != 0 && !skipString(input)) return null
                            if ((flags and 2) != 0 && !skipString(input)) return null
                            if ((flags and 4) != 0 && !skipString(input)) return null
                            return@repeat
                        }
                    }
                    val description = if ((flags and 1) != 0) readString(input) else null
                    val category = if ((flags and 2) != 0) readString(input) else null
                    val icon = if ((flags and 4) != 0) readString(input) else null
                    list.add(
                        Program(
                            channelId = channelId,
                            epgSourceId = sourceIds[srcIdx],
                            title = title,
                            description = description,
                            category = category,
                            start = start,
                            stop = stop,
                            icon = icon,
                        ),
                    )
                }
                if (list.isNotEmpty()) map[channelId] = list
            }
            CachedEpg(epgSig, keysSig, cacheFrom, cacheTo, map)
        }
    }.getOrNull()

    private fun writeEpgFile(
        target: File,
        epgSig: String,
        keysSig: String,
        cacheFrom: Long,
        cacheTo: Long,
        guide: Map<String, List<Program>>,
    ) {
        val sourceIndices = LinkedHashMap<String, Int>()
        val sourceIds = ArrayList<String>()
        guide.values.forEach { list ->
            list.forEach { p ->
                if (p.epgSourceId !in sourceIndices) {
                    sourceIndices[p.epgSourceId] = sourceIds.size
                    sourceIds.add(p.epgSourceId)
                }
            }
        }
        writeAtomically(target) { out ->
            out.writeInt(EPG_MAGIC)
            out.writeInt(CACHE_VERSION)
            writeString(out, epgSig)
            writeString(out, keysSig)
            out.writeLong(cacheFrom)
            out.writeLong(cacheTo)
            out.writeInt(sourceIds.size)
            sourceIds.forEach { writeString(out, it) }
            out.writeInt(guide.size)
            guide.forEach { (channelId, programs) ->
                writeString(out, channelId)
                out.writeInt(programs.size)
                programs.forEach { p ->
                    out.writeShort(sourceIndices.getValue(p.epgSourceId))
                    var flags = 0
                    if (p.description != null) flags = flags or 1
                    if (p.category != null) flags = flags or 2
                    if (p.icon != null) flags = flags or 4
                    out.writeByte(flags)
                    out.writeLong(p.start)
                    out.writeLong(p.stop)
                    writeString(out, p.title)
                    p.description?.let { writeString(out, it) }
                    p.category?.let { writeString(out, it) }
                    p.icon?.let { writeString(out, it) }
                }
            }
        }
    }

    private fun pruneAndSortGuide(
        raw: Map<String, List<Program>>,
        guideKeys: Set<String>,
        from: Long,
        to: Long,
    ): Map<String, List<Program>> {
        val out = HashMap<String, List<Program>>(minOf(guideKeys.size, raw.size).coerceAtLeast(0))
        raw.forEach { (channelId, programs) ->
            if (channelId !in guideKeys) return@forEach
            var keptCount = 0
            var dropped = false
            for (program in programs) {
                if (program.stop > from && program.start < to && program.stop > program.start) {
                    keptCount++
                } else {
                    dropped = true
                }
            }
            if (keptCount == 0) return@forEach
            if (!dropped) {
                // The source list already fits the window: sort it in place instead of copying
                // every reference into a second list while the first one is still live.
                val mutable = programs as? MutableList<Program>
                if (mutable != null) {
                    if (mutable.size > 1) mutable.sortBy { it.start }
                    out[channelId] = mutable
                    return@forEach
                }
            }
            val kept = ArrayList<Program>(keptCount)
            for (program in programs) {
                if (program.stop > from && program.start < to && program.stop > program.start) {
                    kept.add(program)
                }
            }
            if (kept.size > 1) kept.sortBy { it.start }
            out[channelId] = kept
        }
        return out
    }

    // ------------------------------------------------------------------ low-level serialization

    private fun writeChannel(out: DataOutputStream, c: Channel) {
        var flags = 0
        if (c.logoUrl != null) flags = flags or 1
        if (c.groupTitle != null) flags = flags or (1 shl 1)
        if (c.tvgId != null) flags = flags or (1 shl 2)
        if (c.tvgName != null) flags = flags or (1 shl 3)
        if (c.favorite) flags = flags or (1 shl 4)
        if (c.manifestType != null) flags = flags or (1 shl 5)
        if (c.licenseType != null) flags = flags or (1 shl 6)
        if (c.licenseKey != null) flags = flags or (1 shl 7)
        if (c.licenseUrl != null) flags = flags or (1 shl 8)
        if (c.epgOverride != null) flags = flags or (1 shl 9)
        if (c.headers.isNotEmpty()) flags = flags or (1 shl 10)
        if (c.manifestHeaders.isNotEmpty()) flags = flags or (1 shl 11)
        if (c.streamHeaders.isNotEmpty()) flags = flags or (1 shl 12)
        if (c.licenseHeaders.isNotEmpty()) flags = flags or (1 shl 13)
        out.writeInt(flags)
        writeString(out, c.id)
        writeString(out, c.name)
        writeString(out, c.url)
        out.writeInt(c.channelNumber)
        c.logoUrl?.let { writeString(out, it) }
        c.groupTitle?.let { writeString(out, it) }
        c.tvgId?.let { writeString(out, it) }
        c.tvgName?.let { writeString(out, it) }
        c.manifestType?.let { writeString(out, it) }
        c.licenseType?.let { writeString(out, it) }
        c.licenseKey?.let { writeString(out, it) }
        c.licenseUrl?.let { writeString(out, it) }
        c.epgOverride?.let { writeString(out, it) }
        if (c.headers.isNotEmpty()) writeStringMap(out, c.headers)
        if (c.manifestHeaders.isNotEmpty()) writeStringMap(out, c.manifestHeaders)
        if (c.streamHeaders.isNotEmpty()) writeStringMap(out, c.streamHeaders)
        if (c.licenseHeaders.isNotEmpty()) writeStringMap(out, c.licenseHeaders)
    }

    private fun readChannel(input: DataInputStream, playlistId: String): Channel? {
        val flags = input.readInt()
        val id = readString(input) ?: return null
        val name = readString(input) ?: return null
        val url = readString(input) ?: return null
        val channelNumber = input.readInt()
        val logoUrl = if ((flags and 1) != 0) readString(input) else null
        val groupTitle = if ((flags and (1 shl 1)) != 0) readString(input) else null
        val tvgId = if ((flags and (1 shl 2)) != 0) readString(input) else null
        val tvgName = if ((flags and (1 shl 3)) != 0) readString(input) else null
        val favorite = (flags and (1 shl 4)) != 0
        val manifestType = if ((flags and (1 shl 5)) != 0) readString(input) else null
        val licenseType = if ((flags and (1 shl 6)) != 0) readString(input) else null
        val licenseKey = if ((flags and (1 shl 7)) != 0) readString(input) else null
        val licenseUrl = if ((flags and (1 shl 8)) != 0) readString(input) else null
        val epgOverride = if ((flags and (1 shl 9)) != 0) readString(input) else null
        val headers = if ((flags and (1 shl 10)) != 0) readStringMap(input) ?: return null else emptyMap()
        val manifestHeaders = if ((flags and (1 shl 11)) != 0) readStringMap(input) ?: return null else emptyMap()
        val streamHeaders = if ((flags and (1 shl 12)) != 0) readStringMap(input) ?: return null else emptyMap()
        val licenseHeaders = if ((flags and (1 shl 13)) != 0) readStringMap(input) ?: return null else emptyMap()
        return Channel(
            id = id,
            playlistId = playlistId,
            name = name,
            url = url,
            logoUrl = logoUrl,
            groupTitle = groupTitle,
            tvgId = tvgId,
            tvgName = tvgName,
            channelNumber = channelNumber,
            favorite = favorite,
            headers = headers,
            manifestHeaders = manifestHeaders,
            streamHeaders = streamHeaders,
            licenseHeaders = licenseHeaders,
            manifestType = manifestType,
            licenseType = licenseType,
            licenseKey = licenseKey,
            licenseUrl = licenseUrl,
            epgOverride = epgOverride,
        )
    }

    private fun writeStringMap(out: DataOutputStream, map: Map<String, String>) {
        out.writeInt(map.size)
        map.forEach { (k, v) ->
            writeString(out, k)
            writeString(out, v)
        }
    }

    private fun readStringMap(input: DataInputStream): Map<String, String>? {
        val count = input.readInt()
        if (count < 0 || count > 4096) return null
        val map = LinkedHashMap<String, String>(count)
        repeat(count) {
            val k = readString(input) ?: return null
            val v = readString(input) ?: return null
            map[k] = v
        }
        return map
    }

    private fun writeString(out: DataOutputStream, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        out.writeInt(bytes.size)
        out.write(bytes)
    }

    private fun readString(input: DataInputStream): String? {
        val len = input.readInt()
        if (len < 0 || len > MAX_STRING_BYTES) return null
        val bytes = ByteArray(len)
        input.readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun skipString(input: DataInputStream): Boolean {
        val len = input.readInt()
        if (len < 0 || len > MAX_STRING_BYTES) return false
        var remaining = len
        while (remaining > 0) {
            val skipped = input.skipBytes(remaining)
            if (skipped <= 0) return false
            remaining -= skipped
        }
        return true
    }

    private fun writeAtomically(target: File, block: (DataOutputStream) -> Unit) {
        synchronized(lock) {
            cacheDir.mkdirs()
            val tmp = File(cacheDir, target.name + ".tmp")
            DataOutputStream(BufferedOutputStream(FileOutputStream(tmp), 64 * 1024)).use(block)
            if (!tmp.renameTo(target)) {
                target.delete()
                if (!tmp.renameTo(target)) {
                    tmp.delete()
                }
            }
        }
    }

    private fun touchFile(file: File) {
        runCatching { file.setLastModified(clock()) }
    }

    private fun playlistFile(playlistId: String): File = File(cacheDir, "$PLAYLIST_PREFIX${safeId(playlistId)}$BIN_EXT")
    private fun epgFile(playlistId: String): File = File(cacheDir, "$EPG_PREFIX${safeId(playlistId)}$BIN_EXT")

    private fun safeId(id: String): String =
        id.replace('/', '_').replace('\\', '_').replace("..", "_")

    companion object {
        private const val PLAYLIST_MAGIC = 0x4C545650
        private const val EPG_MAGIC = 0x4C545645
        private const val CACHE_VERSION_V1 = 1
        private const val CACHE_VERSION = 2
        private const val PLAYLIST_PREFIX = "playlist_"
        private const val EPG_PREFIX = "epg_"
        private const val BIN_EXT = ".bin"
        private const val MAX_MEMORY_PLAYLISTS = 3

        /** Only the playlist currently on screen keeps a guide map in memory; others use disk. */
        private const val MAX_MEMORY_EPG = 1
        private const val MAX_COLLECTIONS = 1_000_000
        private const val MAX_STRING_BYTES = 4 * 1024 * 1024
        private const val PRUNE_LAG_MS = 12L * 60L * 60_000L

        /**
         * Two hour-aligned edges (floor past, ceil future) can add up to 2h to the 2d + 7d
         * retention span; the prune lag tail keeps the hourly cache usable for its full reuse
         * window before rebuilding.
         */
        private const val WINDOW_ALIGN_SLACK_MS = 2L * 60L * 60_000L
        internal const val CACHE_FORWARD_MS =
            GUIDE_RETENTION_PAST_MS + GUIDE_RETENTION_FUTURE_MS +
                WINDOW_ALIGN_SLACK_MS + PRUNE_LAG_MS
        private const val MAX_EPG_CACHE_BYTES = 24L * 1024L * 1024L
        private const val MAX_TOTAL_CACHE_BYTES = 48L * 1024L * 1024L

        fun buildPlaylistSignature(
            playlist: Playlist,
            channelsLength: Long,
            channelsModified: Long,
        ): String {
            val groupOrders = playlist.groupChannelOrder.entries
                .sortedBy { it.key }
                .joinToString(",") { "${it.key}=${it.value}" }
            val hiddenGroups = playlist.hiddenGroups.sorted().joinToString(",")
            return buildString {
                append(playlist.id).append('|')
                append(playlist.name).append('|')
                append(playlist.url).append('|')
                append(playlist.kind.name).append('|')
                append(playlist.epgUrl.orEmpty()).append('|')
                append(playlist.updatedAt).append('|')
                append(playlist.channelCount).append('|')
                append(playlist.groupOrder.name).append('|')
                append(playlist.channelOrder.name).append('|')
                append(playlist.logoPreference.name).append('|')
                append(groupOrders).append('|')
                append(hiddenGroups).append('|')
                append(channelsLength).append('|')
                append(channelsModified)
            }
        }

        fun buildGuideKeysSignature(guideKeys: Set<String>): String {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(guideKeys.size.toString().toByteArray(Charsets.UTF_8))
            guideKeys.sorted().forEach { key ->
                digest.update(0)
                digest.update(key.toByteArray(Charsets.UTF_8))
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        fun buildEpgSignature(
            sources: List<EpgSource>,
            fileStats: (String) -> Pair<Long, Long>,
        ): String {
            if (sources.isEmpty()) return "none"
            return sources.sortedBy { it.id }.joinToString(";") { s ->
                val (len, mtime) = fileStats(s.id)
                "${s.id}|${s.url}|${s.programCount}|${s.kind.name}|$len|$mtime"
            }
        }

        private fun effectiveOrder(playlist: Playlist, groupKey: String): PlaylistOrder {
            val override = playlist.groupChannelOrder[groupKey]
            return PlaylistOrder.entries.firstOrNull { it.name == override } ?: playlist.channelOrder
        }

        private fun sortChannels(channels: List<Channel>, order: PlaylistOrder): List<Channel> =
            when (order) {
                PlaylistOrder.ALPHABETICAL -> channels.sortedWith(
                    compareBy<Channel> { it.name.lowercase() }.thenBy { it.channelNumber },
                )
                PlaylistOrder.AS_PLAYLIST -> channels
            }
    }
}

/**
 * Process-wide singleton holding the Android TV cache. Created lazily only when the TV UI runs, so
 * the mobile layout never creates or touches `tv_cache/`.
 */
internal object AppTvGuideCache {
    @Volatile
    private var instance: TvGuideCache? = null

    fun get(): TvGuideCache {
        instance?.let { return it }
        return synchronized(this) {
            instance ?: TvGuideCache(AppStorage.tvCacheDirectory()).also { created ->
                AppStorage.addTvCacheListener(created)
                instance = created
            }
        }
    }

    fun buildEpgSignature(playlistId: String, sources: List<EpgSource>): String =
        TvGuideCache.buildEpgSignature(sources) { sourceId ->
            AppStorage.programsStoreStamp(sourceId)
        }

    fun loadPlaylist(playlist: Playlist): TvGuideCache.TvCachedPlaylist {
        val (len, mtime) = AppStorage.channelsFileLengthAndModified(playlist.id)
        return get().loadPlaylist(playlist, len, mtime) {
            AppModule.playlists.storedChannels(playlist.id)
        }
    }

    fun loadSummary(playlist: Playlist): TvGuideCache.TvPlaylistSummary {
        val (len, mtime) = AppStorage.channelsFileLengthAndModified(playlist.id)
        return get().loadPlaylistSummary(playlist, len, mtime) {
            AppModule.playlists.storedChannels(playlist.id)
        }
    }

    fun loadWarmGuideIfAvailable(
        playlistId: String,
        cachedPlaylist: TvGuideCache.TvCachedPlaylist,
        fastStart: Long,
        fastEnd: Long,
        windowStart: Long,
        windowEnd: Long,
        preferFastColdSlice: Boolean = false,
        isActive: () -> Boolean = { true },
    ): TvGuideCache.WarmGuideHit? {
        val sources = AppModule.epg.sources(playlistId)
        val epgSig = if (preferFastColdSlice) null else buildEpgSignature(playlistId, sources)
        return get().loadWarmGuideIfAvailable(
            playlistId = playlistId,
            cachedPlaylist = cachedPlaylist,
            epgSignature = epgSig,
            fastStart = fastStart,
            fastEnd = fastEnd,
            windowStart = windowStart,
            windowEnd = windowEnd,
            hasSources = sources.isNotEmpty(),
            preferFastColdSlice = preferFastColdSlice,
            isActive = isActive,
        )
    }

    fun loadGuide(
        playlistId: String,
        cachedPlaylist: TvGuideCache.TvCachedPlaylist,
        windowStart: Long,
        windowEnd: Long,
        isActive: () -> Boolean = { true },
    ): Map<String, List<Program>> {
        val sources = AppModule.epg.sources(playlistId)
        val epgSig = buildEpgSignature(playlistId, sources)
        return get().loadGuide(
            playlistId = playlistId,
            cachedPlaylist = cachedPlaylist,
            epgSignature = epgSig,
            windowStart = windowStart,
            windowEnd = windowEnd,
            hasSources = sources.isNotEmpty(),
            isActive = isActive,
        ) { from, to, channelIds ->
            AppModule.epg.guideForChannels(playlistId, from, to, channelIds, isActive)
        }
    }

    fun pruneOrphans(playlists: List<Playlist>) {
        val ids = playlists.map { it.id }.toSet()
        get().pruneOrphans(ids)
        LogoCache.pruneOrphans(ids)
    }
}
