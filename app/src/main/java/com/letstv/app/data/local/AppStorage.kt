package com.letstv.app.data.local

import android.content.Context
import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.EpgSource
import com.letstv.app.data.model.Playlist
import com.letstv.app.data.model.PlaylistLibraryOrder
import com.letstv.app.data.model.Program
import com.letstv.app.data.model.RecordingTask
import com.letstv.app.data.model.orderPlaylists
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * File-backed store. Playlists and guide sources use JSON arrays; channels use JSON Lines.
 * Programmes live in one SQLite database with a rolling 2-day-past / 7-day-ahead retention window;
 * refreshes stage rows in the database and publish them in a single transaction.
 *
 * Layout under filesDir/letstv:
 *   playlists.json
 *   channels/<playlistId>.jsonl — one channel per line, written atomically
 *   epg/sources.json          — one global guide library, each source lists its playlists
 *   programs/guide.db         — SQLite programmes (committed + in-flight generations) and metadata
 */
object AppStorage {

    interface TvCacheListener {
        fun onPlaylistChanged(playlistId: String)
        fun onPlaylistDeleted(playlistId: String)
        fun onEpgChanged(playlistIds: Collection<String>)
        fun onLibraryCleared()

        /**
         * Playlist metadata or channel state changed without changing logo/source URLs (favourite
         * flag, sort/hidden-group settings, rename, password). TV caches must invalidate their
         * summaries; the logo cache can keep its files. Defaults to [onPlaylistChanged].
         */
        fun onPlaylistStateChanged(playlistId: String) = onPlaylistChanged(playlistId)
    }

    /**
     * Fan-out slot for derived caches (TV guide cache, persistent logo cache). Multiple caches
     * can exist at the same time — Android TV registers its guide cache, both layouts register
     * the logo cache — so every change is broadcast to each listener instead of overwriting one.
     */
    private val tvCacheListeners = CopyOnWriteArrayList<TvCacheListener>()

    fun addTvCacheListener(listener: TvCacheListener) {
        if (!tvCacheListeners.contains(listener)) tvCacheListeners.add(listener)
    }

    fun removeTvCacheListener(listener: TvCacheListener) {
        tvCacheListeners.remove(listener)
    }

    fun notifyLibraryCleared() {
        tvCacheListeners.forEach { runCatching { it.onLibraryCleared() } }
    }

    private fun notifyPlaylistChanged(playlistId: String) {
        tvCacheListeners.forEach { runCatching { it.onPlaylistChanged(playlistId) } }
    }

    private fun notifyPlaylistStateChanged(playlistId: String) {
        tvCacheListeners.forEach { runCatching { it.onPlaylistStateChanged(playlistId) } }
    }

    private fun notifyPlaylistDeleted(playlistId: String) {
        tvCacheListeners.forEach { runCatching { it.onPlaylistDeleted(playlistId) } }
    }

    private fun notifyEpgChanged(playlistIds: Collection<String>) {
        tvCacheListeners.forEach { runCatching { it.onEpgChanged(playlistIds) } }
    }

    private var context: Context? = null

    /** Test-only root override so storage/staging behaviour runs on the plain JVM. */
    @Volatile
    private var overrideRootDir: File? = null

    /** Test-only clock override for deterministic retention-window assertions. */
    @Volatile
    private var clockOverride: (() -> Long)? = null

    /** Opens the guide database; tests inject the JVM JDBC driver implementation. */
    private var guideSqlFactory: ((File) -> GuideSql)? = null

    private var guideStore: GuideStore? = null
    private val guideRefLock = Any()
    private val channelsLock = Any()
    private val channelsCache = LinkedHashMap<String, List<Channel>>(8, 0.75f, true)
    private var cachedChannelTotal = 0

    private const val MAX_CACHED_CHANNEL_PLAYLISTS = 6
    private const val MAX_CACHED_TOTAL_CHANNELS = 30_000
    private const val CHANNEL_STREAM_BUFFER_BYTES = 32_768

    /** Incremented on init/clear so a background guide-init thread from an older lifecycle exits. */
    private var storageEpoch = 0L

    // Process-lifetime caches for the small JSON collections. Everything in the app writes through
    // this object, so invalidation is exact: no mtime checks, no repeated JSON parses on every
    // playlist/group switch. Channel/programme/logo payloads keep their own bounded caches.
    @Volatile
    private var playlistsCache: List<Playlist>? = null

    @Volatile
    private var playlistOrderCache: Pair<PlaylistLibraryOrder, List<String>>? = null

    @Volatile
    private var epgSourcesCache: List<EpgSource>? = null
    private val epgChannelLogosCache = HashMap<String, Map<String, String>>()

    @Synchronized
    fun init(context: Context) {
        storageEpoch++
        this.context = context.applicationContext
        overrideRootDir = null
        clockOverride = null
        closeGuideStore()
        guideSqlFactory = { file -> AndroidGuideSql(file) }
        synchronized(this) {
            playlistsCache = null
            playlistOrderCache = null
            epgSourcesCache = null
            epgChannelLogosCache.clear()
        }
        clearChannelCache()
        rootDir.mkdirs()
        channelsDir.mkdirs()
        epgDir.mkdirs()
        programsDir.mkdirs()
        // Legacy JSONL staging files from older builds are always abandoned refresh artifacts.
        File(programsDir, "staging").deleteRecursively()
        // One-time v1 guide-library fold stays ordered before the UI can read sources; the
        // recurring orphan-logo sweep runs on the background guide-init thread below.
        migrateLegacyEpgLibrary()
        // Open/upgrade the guide database off the main thread in two steps: fast schema setup
        // first so cold-start reads never stall, then deferred retention pruning in the
        // background after the initial guide has rendered.
        val epoch = storageEpoch
        Thread({ ensureGuideReadyForEpoch(epoch) }, "letstv-guide-init").apply {
            isDaemon = true
            start()
        }
        Thread({ pruneGuideAfterStartupForEpoch(epoch) }, "letstv-guide-prune").apply {
            isDaemon = true
            start()
        }
    }

    private fun ensureGuideReadyForEpoch(epoch: Long) {
        // Remove logo-cache owner folders left behind by playlists deleted while the app was
        // closed. Done here so listing/deleting cache files never touches the main thread.
        if (synchronized(this) { storageEpoch == epoch }) {
            pruneOrphanLogoCache()
        }
        val store = synchronized(this) {
            if (storageEpoch != epoch) return
            guide()
        }
        try {
            store.ensureReady(pruneRetention = false)
        } catch (_: Exception) {
            // Next guide access retries initialization and surfaces any persistent failure.
        }
    }

    private fun pruneGuideAfterStartupForEpoch(epoch: Long) {
        try {
            Thread.sleep(5_000L)
        } catch (_: InterruptedException) {
            return
        }
        val store = synchronized(this) {
            if (storageEpoch != epoch) return
            guide()
        }
        try {
            store.pruneExpiredIfNeeded()
        } catch (_: Exception) {
            // Next write or startup retries pruning cleanly.
        }
    }

    /**
     * Test-only entry point: points storage at [directory] without an Android Context.
     * [openSql] supplies the JDBC-backed [GuideSql] implementation for the test JVM.
     */
    @Synchronized
    internal fun initForTests(directory: File, openSql: (File) -> GuideSql) {
        storageEpoch++
        closeGuideStore()
        overrideRootDir = directory
        clockOverride = null
        guideSqlFactory = openSql
        playlistsCache = null
        playlistOrderCache = null
        epgSourcesCache = null
        epgChannelLogosCache.clear()
        clearChannelCache()
        rootDir.mkdirs()
        channelsDir.mkdirs()
        epgDir.mkdirs()
        programsDir.mkdirs()
        File(programsDir, "staging").deleteRecursively()
    }

    /** Test-only deterministic clock for the guide retention window. */
    internal fun setClockForTests(provider: () -> Long) {
        clockOverride = provider
    }

    /** Test-only cleanup so the SQLite connection does not outlive the test's temp folder. */
    internal fun closeGuideDatabaseForTests() {
        closeGuideStore()
    }

    private fun nowMs(): Long = clockOverride?.invoke() ?: System.currentTimeMillis()

    /** Retention window `[minStopMs, maxStartMs)` anchored to the same clock as [GuideStore]. */
    fun retentionWindowBounds(): Pair<Long, Long> {
        val now = nowMs()
        return (now - GUIDE_RETENTION_PAST_MS) to (now + GUIDE_RETENTION_FUTURE_MS)
    }

    private fun closeGuideStore() {
        synchronized(guideRefLock) {
            try {
                guideStore?.close()
            } catch (_: Exception) {
                // Closing a broken/partial database must not block re-init or account clearing.
            }
            guideStore = null
        }
    }

    private fun guide(): GuideStore {
        synchronized(guideRefLock) {
            guideStore?.let { return it }
            val factory = guideSqlFactory ?: error("AppStorage.init() was not called")
            programsDir.mkdirs()
            val store = GuideStore(factory(File(programsDir, "guide.db")), programsDir) { nowMs() }
            guideStore = store
            return store
        }
    }

    /** Removes logo-cache owner folders left behind by playlists deleted while the app was closed. */
    private fun pruneOrphanLogoCache() {
        runCatching {
            val cache = logoCacheDirectory()
            if (!cache.exists()) return
            val validNames = loadPlaylists().map { safeFileId(it.id) }.toSet() + safeFileId("__shared__")
            cache.listFiles()?.forEach { entry ->
                if (entry.name !in validNames) entry.deleteRecursively()
            }
        }
    }

    private val ctx: Context
        get() = context ?: error("AppStorage.init() was not called")

    private val rootDir: File get() = overrideRootDir ?: File(ctx.filesDir, "letstv")
    private val channelsDir: File get() = File(rootDir, "channels")
    private val epgDir: File get() = File(rootDir, "epg")
    private val programsDir: File get() = File(rootDir, "programs")

    fun tvCacheDirectory(): File = File(rootDir, "tv_cache")

    /** Persistent channel-logo cache root; owned per playlist in subdirectories. */
    fun logoCacheDirectory(): File = File(rootDir, "logo_cache")
    fun channelsFileLengthAndModified(playlistId: String): Pair<Long, Long> {
        val file = File(channelsDir, "$playlistId.jsonl")
        return if (file.exists()) file.length() to file.lastModified() else 0L to 0L
    }
    fun programsStoreStamp(epgSourceId: String): Pair<Long, Long> =
        guide().sourceStamp(epgSourceId)

    // ---------------------------------------------------------------- playlists

    private val playlistOrderFile: File get() = File(rootDir, "playlist_order.json")

    @Synchronized
    fun loadPlaylistLibraryOrder(): PlaylistLibraryOrder =
        readPlaylistOrderState().first

    @Synchronized
    fun loadManualPlaylistOrder(): List<String> =
        readPlaylistOrderState().second

    private fun readPlaylistOrderState(): Pair<PlaylistLibraryOrder, List<String>> {
        playlistOrderCache?.let { return it }
        val file = playlistOrderFile
        val state = if (!file.exists()) {
            PlaylistLibraryOrder.ALPHABETICAL to emptyList()
        } else {
            runCatching {
                JsonCodec.playlistLibraryOrderFromJson(JSONObject(file.readText()))
            }.getOrElse { PlaylistLibraryOrder.ALPHABETICAL to emptyList() }
        }
        playlistOrderCache = state
        return state
    }

    /**
     * Switches the global playlist library between alphabetical and manual ordering. The manual
     * order list is kept as-is; playlists missing from it fall back to creation order at the end.
     */
    @Synchronized
    fun setPlaylistLibraryOrder(mode: PlaylistLibraryOrder) {
        val (_, manualOrder) = readPlaylistOrderState()
        write(playlistOrderFile, JsonCodec.playlistLibraryOrderToJson(mode, manualOrder).toString())
        playlistOrderCache = mode to manualOrder
        playlistsCache = null
    }

    /** Saves a manual playlist arrangement and switches the library to manual order. */
    @Synchronized
    fun saveManualPlaylistOrder(ids: List<String>) {
        val saved = ids.toList()
        write(
            playlistOrderFile,
            JsonCodec.playlistLibraryOrderToJson(PlaylistLibraryOrder.MANUAL, saved).toString(),
        )
        playlistOrderCache = PlaylistLibraryOrder.MANUAL to saved
        playlistsCache = null
    }

    @Synchronized
    fun loadPlaylists(): List<Playlist> {
        playlistsCache?.let { return it }
        val file = File(rootDir, "playlists.json")
        if (!file.exists()) {
            playlistsCache = emptyList()
            return emptyList()
        }
        val stored = runCatching {
            JsonCodec.playlistsFromJson(JSONArray(file.readText()))
        }.getOrElse { emptyList() }
        val (mode, manualOrder) = readPlaylistOrderState()
        val ordered = orderPlaylists(stored, mode, manualOrder)
        playlistsCache = ordered
        return ordered
    }

    @Synchronized
    fun savePlaylists(list: List<Playlist>) {
        val saved = list.toList()
        write(File(rootDir, "playlists.json"), JsonCodec.playlistsToJson(saved).toString())
        val (mode, manualOrder) = readPlaylistOrderState()
        playlistsCache = orderPlaylists(saved, mode, manualOrder)
    }

    /**
     * Inserts or replaces one playlist. [logoNeutral] marks updates that cannot alter channel
     * logo URLs (rename, sorting, hidden groups, password) so the logo cache is not flushed.
     */
    @Synchronized
    fun upsertPlaylist(playlist: Playlist, logoNeutral: Boolean = false) {
        val all = loadPlaylists().toMutableList()
        val idx = all.indexOfFirst { it.id == playlist.id }
        if (idx >= 0) all[idx] = playlist else all.add(playlist)
        savePlaylists(all)
        if (logoNeutral) notifyPlaylistStateChanged(playlist.id) else notifyPlaylistChanged(playlist.id)
    }

    fun deletePlaylist(id: String) {
        val orphanedSources = synchronized(this) {
            val toDelete = ArrayList<String>()
            val remaining = ArrayList<EpgSource>()
            loadEpgSources().forEach { source ->
                if (!source.isLinkedTo(id)) {
                    remaining.add(source)
                } else {
                    val ids = source.playlistIds.filterNot { it == id }
                    if (ids.isEmpty()) toDelete.add(source.id) else remaining.add(source.copy(playlistIds = ids))
                }
            }
            saveEpgSources(remaining)
            savePlaylists(loadPlaylists().filterNot { it.id == id })
            removeCachedChannels(id)
            File(channelsDir, "$id.jsonl").delete()
            File(channelsDir, "$id.json").delete()
            notifyPlaylistDeleted(id)
            toDelete
        }
        orphanedSources.forEach { sourceId -> deletePrograms(sourceId) }
    }

    // ----------------------------------------------------------------- channels

    private fun clearChannelCache() {
        synchronized(channelsLock) {
            channelsCache.clear()
            cachedChannelTotal = 0
        }
    }

    private fun putCachedChannels(playlistId: String, channels: List<Channel>) {
        synchronized(channelsLock) {
            channelsCache.remove(playlistId)?.let { prev ->
                cachedChannelTotal -= prev.size
            }
            channelsCache[playlistId] = channels
            cachedChannelTotal += channels.size
            val iterator = channelsCache.entries.iterator()
            while (
                iterator.hasNext() &&
                (channelsCache.size > MAX_CACHED_CHANNEL_PLAYLISTS ||
                    (channelsCache.size > 1 && cachedChannelTotal > MAX_CACHED_TOTAL_CHANNELS))
            ) {
                val eldest = iterator.next()
                cachedChannelTotal -= eldest.value.size
                iterator.remove()
            }
        }
    }

    private fun removeCachedChannels(playlistId: String) {
        synchronized(channelsLock) {
            channelsCache.remove(playlistId)?.let { prev ->
                cachedChannelTotal -= prev.size
            }
        }
    }

    fun loadChannels(playlistId: String): List<Channel> {
        synchronized(channelsLock) {
            channelsCache[playlistId]?.let { return it }
        }
        val file = File(channelsDir, "$playlistId.jsonl")
        val loaded: List<Channel> = if (file.exists()) {
            val channels = ArrayList<Channel>()
            val seenIds = HashSet<String>()
            file.bufferedReader(Charsets.UTF_8, CHANNEL_STREAM_BUFFER_BYTES).useLines { lines ->
                lines.forEach { line ->
                    if (line.isNotBlank()) {
                        runCatching { JsonCodec.channelFromJson(JSONObject(line)) }
                            .getOrNull()
                            ?.let { channel -> if (seenIds.add(channel.id)) channels.add(channel) }
                    }
                }
            }
            channels
        } else {
            // Read the v1 single-array format once. The next successful save migrates it to JSONL.
            val legacy = File(channelsDir, "$playlistId.json")
            if (!legacy.exists()) {
                emptyList()
            } else {
                runCatching {
                    JsonCodec.channelsFromJson(JSONArray(legacy.readText()))
                }.getOrElse { emptyList() }.distinctBy { it.id }
            }
        }
        putCachedChannels(playlistId, loaded)
        return loaded
    }

    fun saveChannels(playlistId: String, channels: List<Channel>) {
        val snapshot = channels.toList()
        synchronized(channelsLock) {
            writeChannelsFile(playlistId, snapshot)
            putCachedChannels(playlistId, snapshot)
        }
        notifyPlaylistChanged(playlistId)
    }

    private fun writeChannelsFile(playlistId: String, channels: List<Channel>) {
        val target = File(channelsDir, "$playlistId.jsonl")
        target.parentFile?.mkdirs()
        val temporary = File(target.parentFile, target.name + ".tmp")
        temporary.bufferedWriter(Charsets.UTF_8, CHANNEL_STREAM_BUFFER_BYTES).use { writer ->
            channels.forEach { channel ->
                writer.write(JsonCodec.channelToJson(channel).toString())
                writer.newLine()
            }
        }
        if (!temporary.renameTo(target)) {
            target.delete()
            if (!temporary.renameTo(target)) {
                temporary.delete()
                throw IOException("Could not replace channel cache $target")
            }
        }
        File(channelsDir, "$playlistId.json").delete()
    }

    fun setFavorite(playlistId: String, channelId: String, favorite: Boolean) {
        synchronized(channelsLock) {
            val all = loadChannels(playlistId)
            val updated = all.map { if (it.id == channelId) it.copy(favorite = favorite) else it }
            writeChannelsFile(playlistId, updated)
            putCachedChannels(playlistId, updated)
        }
        // Favourites change guide summaries but never logo URLs.
        notifyPlaylistStateChanged(playlistId)
    }

    // ---------------------------------------------------------------- epg library

    private val epgSourcesFile: File get() = File(epgDir, "sources.json")

    @Synchronized
    fun loadEpgSources(): List<EpgSource> {
        epgSourcesCache?.let { return it }
        val file = epgSourcesFile
        val list = if (!file.exists()) {
            emptyList()
        } else {
            runCatching {
                JsonCodec.epgsFromJson(JSONArray(file.readText()))
            }.getOrElse { emptyList() }
        }
        epgSourcesCache = list
        return list
    }

    @Synchronized
    fun saveEpgSources(list: List<EpgSource>) {
        val saved = list.toList()
        write(epgSourcesFile, JsonCodec.epgsToJson(saved).toString())
        epgSourcesCache = saved
    }

    @Synchronized
    fun sourcesForPlaylist(playlistId: String): List<EpgSource> =
        loadEpgSources().filter { it.isLinkedTo(playlistId) }

    @Synchronized
    fun upsertEpgSource(source: EpgSource) {
        val all = loadEpgSources().toMutableList()
        val idx = all.indexOfFirst { it.id == source.id }
        val previous = if (idx >= 0) all[idx] else null
        if (idx >= 0) all[idx] = source else all.add(source)
        saveEpgSources(all)
        // Renames and refresh-status writes do not change what the guide cache would read. Only a
        // new source, a changed link set, URL or kind invalidates cached EPG windows.
        val invalidatesGuide = previous == null ||
            previous.url != source.url ||
            previous.kind != source.kind ||
            previous.playlistIds.toSet() != source.playlistIds.toSet()
        if (invalidatesGuide) {
            notifyEpgChanged((previous?.playlistIds.orEmpty() + source.playlistIds).distinct())
        }
    }

    /**
     * Records the last refresh error on a source without invalidating any guide cache: the
     * committed programmes and logos on disk are untouched by a failed refresh.
     */
    @Synchronized
    fun updateEpgSourceError(sourceId: String, message: String) {
        val all = loadEpgSources().toMutableList()
        val idx = all.indexOfFirst { it.id == sourceId }
        if (idx < 0) return
        val current = all[idx]
        if (current.lastError == message) return
        all[idx] = current.copy(lastError = message)
        saveEpgSources(all)
    }

    /**
     * Records when a refresh attempt started so automatic refreshes can honour a failure
     * cooldown without invalidating any guide cache. Silent: no listener is notified.
     */
    @Synchronized
    fun updateEpgSourceAttempt(sourceId: String, at: Long) {
        val all = loadEpgSources().toMutableList()
        val idx = all.indexOfFirst { it.id == sourceId }
        if (idx < 0) return
        val current = all[idx]
        if (current.lastAttempt == at) return
        all[idx] = current.copy(lastAttempt = at)
        saveEpgSources(all)
    }

    /** Attaches an existing guide to another playlist without re-downloading it. */
    @Synchronized
    fun attachEpgSource(sourceId: String, playlistId: String): EpgSource? {
        val all = loadEpgSources()
        val source = all.firstOrNull { it.id == sourceId } ?: return null
        if (source.isLinkedTo(playlistId)) return source
        val updated = source.copy(playlistIds = source.playlistIds + playlistId)
        saveEpgSources(all.map { if (it.id == sourceId) updated else it })
        notifyEpgChanged(listOf(playlistId))
        return updated
    }

    /** Removes one playlist from a shared guide; deletes the source when it was the last one. */
    fun detachEpgSource(sourceId: String, playlistId: String) {
        val shouldDelete = synchronized(this) {
            val all = loadEpgSources()
            val source = all.firstOrNull { it.id == sourceId } ?: return
            val ids = source.playlistIds.filterNot { it == playlistId }
            val deleteProgramsNow = ids.isEmpty()
            if (deleteProgramsNow) {
                saveEpgSources(all.filterNot { it.id == sourceId })
            } else {
                saveEpgSources(all.map { if (it.id == sourceId) it.copy(playlistIds = ids) else it })
            }
            deleteProgramsNow
        }
        if (shouldDelete) deletePrograms(sourceId)
        notifyEpgChanged(listOf(playlistId))
    }

    fun deleteEpgSource(sourceId: String) {
        val affected = synchronized(this) {
            val all = loadEpgSources()
            val affectedIds = all.firstOrNull { it.id == sourceId }?.playlistIds.orEmpty()
            saveEpgSources(all.filterNot { it.id == sourceId })
            affectedIds
        }
        deletePrograms(sourceId)
        if (affected.isNotEmpty()) notifyEpgChanged(affected)
    }

    // ------------------------------------------------------- EPG channel logos
    // XMLTV <channel><icon src="…"/> entries, stored per guide source. Kept outside epg/ itself
    // so the one-time legacy EPG migration never mistakes a logo file for an old source file.

    private val epgLogosDir: File get() = File(epgDir, "logos")

    private fun epgLogosFile(epgSourceId: String): File =
        File(epgLogosDir, "${safeFileId(epgSourceId)}.json")

    @Synchronized
    fun loadEpgChannelLogos(epgSourceId: String): Map<String, String> {
        epgChannelLogosCache[epgSourceId]?.let { return it }
        val file = epgLogosFile(epgSourceId)
        if (!file.exists()) {
            epgChannelLogosCache[epgSourceId] = emptyMap()
            return emptyMap()
        }
        val parsed = runCatching {
            val obj = JSONObject(file.readText())
            val out = LinkedHashMap<String, String>()
            obj.keys().forEach { key ->
                val url = obj.optString(key, "")
                if (key.isNotBlank() && url.isNotBlank()) out[key] = url
            }
            out
        }.getOrElse { emptyMap() }
        epgChannelLogosCache[epgSourceId] = parsed
        return parsed
    }

    @Synchronized
    fun saveEpgChannelLogos(epgSourceId: String, logos: Map<String, String>) {
        val file = epgLogosFile(epgSourceId)
        if (logos.isEmpty()) {
            if (file.exists()) file.delete()
            epgChannelLogosCache[epgSourceId] = emptyMap()
            return
        }
        write(file, JSONObject(logos as Map<*, *>).toString())
        epgChannelLogosCache[epgSourceId] = LinkedHashMap(logos)
    }

    @Synchronized
    fun deleteEpgChannelLogos(epgSourceId: String) {
        epgLogosFile(epgSourceId).delete()
        epgChannelLogosCache.remove(epgSourceId)
    }

    private fun safeFileId(id: String): String = safeStorageFileId(id)

    /**
     * v1 stored one `epg/<playlistId>.json` per playlist. Fold every one of those into the global
     * library, unioning the playlist ids when the same source id shows up twice, then drop the
     * legacy file so the migration runs once.
     */
    private fun migrateLegacyEpgLibrary() {
        val legacyFiles = epgDir.listFiles { file ->
            file.isFile && file.name.endsWith(".json") && file.name != "sources.json"
        } ?: return
        if (legacyFiles.isEmpty()) return

        val merged = LinkedHashMap<String, EpgSource>()
        loadEpgSources().forEach { merged[it.id] = it }

        legacyFiles.forEach { file ->
            val owner = file.nameWithoutExtension
            val sources = runCatching {
                JsonCodec.epgsFromJson(JSONArray(file.readText()))
            }.getOrDefault(emptyList())
            sources.forEach { source ->
                val existing = merged[source.id]
                val ids = LinkedHashSet<String>()
                existing?.let { ids.addAll(it.playlistIds) }
                ids.addAll(source.playlistIds)
                if (ids.isEmpty()) ids.add(owner)
                merged[source.id] = (existing ?: source).copy(playlistIds = ids.toList())
            }
            file.delete()
        }
        saveEpgSources(merged.values.toList())
    }

    // ----------------------------------------------------------------- programs
    // Programmes live in SQLite (programs/guide.db) with a rolling retention window of 2 days in
    // the past through 7 days in the future. A refresh writes a private generation that readers
    // ignore; commit flips the committed generation in one small transaction, so failed/cancelled
    // refreshes keep the previous guide untouched and publishing never copies rows.

    fun loadPrograms(epgSourceId: String): List<Program> = guide().loadPrograms(epgSourceId)

    fun savePrograms(epgSourceId: String, programs: List<Program>) {
        beginProgramRefresh(epgSourceId)
        appendProgramsBatch(epgSourceId, programs)
        deleteEpgChannelLogos(epgSourceId)
        commitProgramRefresh(epgSourceId)
    }

    /** Starts a staged programme refresh for [epgSourceId], replacing any abandoned stage. */
    fun beginProgramRefresh(epgSourceId: String) {
        guide().beginStage(epgSourceId)
    }

    /** Appends one parse batch to the in-flight stage for [epgSourceId]. */
    fun appendProgramsBatch(epgSourceId: String, programs: List<Program>) {
        if (programs.isEmpty()) return
        guide().appendStage(epgSourceId, programs)
    }

    /** Abandons a staged refresh and removes its partial rows; committed guide stays as-is. */
    fun abortProgramRefresh(epgSourceId: String) {
        guide().abortStage(epgSourceId)
    }

    /**
     * Atomically publishes the staged programmes for [epgSourceId] in one SQLite transaction,
     * replaced by [channelLogos] (when non-null) and [updatedSource] (when non-null). Listeners get
     * one `onEpgChanged` fan-out after everything is in place.
     *
     * Returns false when [updatedSource] names a source that was deleted while refreshing.
     */
    data class ProgramRefreshCommit(
        val committed: Boolean,
        val guideChanged: Boolean,
    )

    fun commitProgramRefresh(
        epgSourceId: String,
        channelLogos: Map<String, String>? = null,
        updatedSource: EpgSource? = null,
    ): Boolean = commitProgramRefreshResult(epgSourceId, channelLogos, updatedSource).committed

    /**
     * Atomically reconciles the staged programmes for [epgSourceId] in one SQLite transaction,
     * updating [channelLogos] and [updatedSource] only as needed. Returns whether the commit
     * succeeded and whether guide content or logos actually changed.
     */
    fun commitProgramRefreshResult(
        epgSourceId: String,
        channelLogos: Map<String, String>? = null,
        updatedSource: EpgSource? = null,
    ): ProgramRefreshCommit {
        val store = guide()
        if (!store.hasActiveStage(epgSourceId)) return ProgramRefreshCommit(false, false)
        val existingBefore = synchronized(this) {
            loadEpgSources().firstOrNull { it.id == epgSourceId }
        }
        if (updatedSource != null && existingBefore == null) {
            store.abortStage(epgSourceId)
            return ProgramRefreshCommit(false, false)
        }
        val outcome = try {
            store.commitStage(epgSourceId) ?: return ProgramRefreshCommit(false, false)
        } catch (e: Exception) {
            try {
                store.abortStage(epgSourceId)
            } catch (_: Exception) {
                // Preserve the original commit failure.
            }
            throw e
        }
        try {
            var guideChanged = outcome.changed
            val affected = synchronized(this) {
                val allSources = loadEpgSources()
                val existing = allSources.firstOrNull { it.id == epgSourceId }
                if (channelLogos != null && channelLogos != loadEpgChannelLogos(epgSourceId)) {
                    saveEpgChannelLogos(epgSourceId, channelLogos)
                    guideChanged = true
                }
                var list = existing?.playlistIds.orEmpty()
                if (updatedSource != null && existing != null) {
                    val next = allSources.toMutableList()
                    val idx = next.indexOfFirst { it.id == epgSourceId }
                    next[idx] = updatedSource.copy(programCount = outcome.programCount)
                    saveEpgSources(next)
                    list = (list + updatedSource.playlistIds).distinct()
                }
                list
            }
            if (guideChanged && affected.isNotEmpty()) notifyEpgChanged(affected)
            return ProgramRefreshCommit(committed = true, guideChanged = guideChanged)
        } catch (e: Exception) {
            try {
                store.abortStage(epgSourceId)
            } catch (_: Exception) {
                // Preserve the original metadata/listener failure.
            }
            throw e
        }
    }

    fun hasPrograms(epgSourceId: String): Boolean = guide().hasPrograms(epgSourceId)

    fun deletePrograms(epgSourceId: String) {
        guide().deleteSource(epgSourceId)
        deleteEpgChannelLogos(epgSourceId)
    }

    /** All programmes from every source attached to [playlistId], sorted by start time. */
    fun loadProgramsForPlaylist(playlistId: String): List<Program> =
        sourcesForPlaylist(playlistId)
            .flatMap { loadPrograms(it.id) }
            .sortedBy { it.start }

    /** Retained programme count stored for [epgSourceId]. */
    fun storedProgramCount(epgSourceId: String): Int = guide().storedCount(epgSourceId)

    /**
     * Programmes grouped by XMLTV channel id for the [from, to) window. Queries SQLite directly
     * with an optional channel filter, so unrelated channels/hours never leave the database.
     */
    fun loadGuideWindow(
        playlistId: String,
        from: Long,
        to: Long,
        channelIds: Set<String>? = null,
        isActive: () -> Boolean = { true },
    ): Map<String, List<Program>> {
        if (!isActive()) throw CancellationException("Guide load cancelled")
        val channelList = channelIds?.let { ids -> ids.filter { it.isNotBlank() }.distinct() }
        if (channelList != null && channelList.isEmpty()) return emptyMap()
        val store = guide()
        val out = HashMap<String, MutableList<Program>>()
        sourcesForPlaylist(playlistId).forEach { source ->
            if (!isActive()) throw CancellationException("Guide load cancelled")
            store.loadWindow(source.id, from, to, channelList, isActive) { program ->
                out.getOrPut(program.channelId) { ArrayList() }.add(program)
            }
        }
        // Sort in place: the lists are freshly built above, and copying them through mapValues
        // doubles the reference arrays at exactly the moment the guide is largest.
        out.values.forEach { list ->
            if (list.size > 1) list.sortBy { it.start }
        }
        @Suppress("UNCHECKED_CAST")
        return out as Map<String, List<Program>>
    }

    /**
     * Every stored programme from every source attached to [playlistId], grouped by XMLTV channel
     * id and sorted by start time.
     */
    fun loadAllGuide(playlistId: String): Map<String, List<Program>> {
        val store = guide()
        val out = HashMap<String, MutableList<Program>>()
        sourcesForPlaylist(playlistId).forEach { source ->
            store.loadAll(source.id) { program ->
                out.getOrPut(program.channelId) { ArrayList() }.add(program)
            }
        }
        out.values.forEach { list ->
            if (list.size > 1) list.sortBy { it.start }
        }
        @Suppress("UNCHECKED_CAST")
        return out as Map<String, List<Program>>
    }

    // ---------------------------------------------------------------- recordings
    // Scheduled and finished recordings live next to the library so a background alarm or boot
    // receiver can pick them up without any screen having loaded first.

    private val recordingsFile: File get() = File(rootDir, "recordings.json")

    @Synchronized
    fun loadRecordings(): List<RecordingTask> {
        val file = recordingsFile
        if (!file.exists()) return emptyList()
        return runCatching {
            JsonCodec.recordingsFromJson(JSONArray(file.readText()))
        }.getOrElse { emptyList() }
    }

    @Synchronized
    fun saveRecordings(list: List<RecordingTask>) {
        write(recordingsFile, JsonCodec.recordingsToJson(list).toString())
    }

    data class LibrarySnapshot(
        val playlists: List<Playlist>,
        val channelsByPlaylist: Map<String, List<Channel>>,
        val epgSources: List<EpgSource>,
    )

    @Synchronized
    fun exportLibraryData(): LibrarySnapshot {
        val playlists = loadPlaylists()
        val channelsByPlaylist = playlists.associate { it.id to loadChannels(it.id) }
        val epgSources = loadEpgSources()
        return LibrarySnapshot(
            playlists = playlists,
            channelsByPlaylist = channelsByPlaylist,
            epgSources = epgSources,
        )
    }

    @Synchronized
    fun restoreLibraryData(snapshot: LibrarySnapshot) {
        clearAll()
        val validPlaylistIds = snapshot.playlists.map { it.id }.toSet()
        val restoredPlaylists = snapshot.playlists.map { playlist ->
            val channels = snapshot.channelsByPlaylist[playlist.id]
            if (channels != null) {
                saveChannels(playlist.id, channels)
                playlist.copy(channelCount = channels.size)
            } else {
                playlist.copy(channelCount = 0)
            }
        }
        savePlaylists(restoredPlaylists)
        val restoredSources = snapshot.epgSources.mapNotNull { source ->
            val linked = source.playlistIds.filter { it in validPlaylistIds }.distinct()
            if (linked.isEmpty()) {
                null
            } else {
                source.copy(
                    playlistIds = linked,
                    lastRefresh = 0L,
                    programCount = 0,
                    lastError = null,
                )
            }
        }
        saveEpgSources(restoredSources)
        notifyLibraryCleared()
    }

    @Synchronized
    fun clearAll() {
        storageEpoch++
        closeGuideStore()
        playlistsCache = null
        playlistOrderCache = null
        epgSourcesCache = null
        epgChannelLogosCache.clear()
        clearChannelCache()
        rootDir.deleteRecursively()
        rootDir.mkdirs()
        channelsDir.mkdirs()
        epgDir.mkdirs()
        programsDir.mkdirs()
        notifyLibraryCleared()
    }

    // ------------------------------------------------------------------- writing

    private fun write(target: File, content: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(content)
        replaceFile(tmp, target)
    }

    /** Moves [source] over [target], replacing any existing file without leaving a gap. */
    private fun replaceFile(source: File, target: File) {
        target.parentFile?.mkdirs()
        try {
            java.nio.file.Files.move(
                source.toPath(),
                target.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            )
            return
        } catch (_: Exception) {
            // ATOMIC_MOVE is rejected on some file systems; fall through to plain replace.
        }
        try {
            java.nio.file.Files.move(
                source.toPath(),
                target.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
            return
        } catch (_: Exception) {
            // Fall through to the legacy rename path.
        }
        if (target.exists()) target.delete()
        if (!source.renameTo(target)) {
            source.copyTo(target, overwrite = true)
            source.delete()
        }
    }
}

/**
 * Single filename rule for playlist/source ids used as files or zip entries. Shared by the channel
 * store, the logo cache and backup archives so every place rejects path separators consistently.
 */
internal fun safeStorageFileId(id: String): String =
    id.replace('/', '_').replace('\\', '_').replace("..", "_")



