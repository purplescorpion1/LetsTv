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
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * File-backed store. Playlists and guide sources use JSON arrays; channels and programmes use
 * JSON Lines. Writes go through a temporary file and rename, so an interrupted refresh cannot
 * leave a half-written collection on disk.
 *
 * Layout under filesDir/letstv:
 *   playlists.json
 *   channels/<playlistId>.jsonl — one channel per line, written atomically
 *   epg/sources.json          — one global guide library, each source lists its playlists
 *   programs/<epgSourceId>.jsonl — one programme per line, append-only during refresh
 *   programs/<epgSourceId>.idx   — hour-bucket byte index into the .jsonl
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

    fun init(context: Context) {
        this.context = context.applicationContext
        overrideRootDir = null
        synchronized(this) {
            playlistsCache = null
            playlistOrderCache = null
            epgSourcesCache = null
            epgChannelLogosCache.clear()
            programStages.clear()
        }
        rootDir.mkdirs()
        channelsDir.mkdirs()
        epgDir.mkdirs()
        programsDir.mkdirs()
        // Any staging folder left over from a killed process is an incomplete refresh; the last
        // committed guide is still the one in programs/<id>.jsonl and stays untouched.
        stagingDir.deleteRecursively()
        migrateLegacyEpgLibrary()
        pruneOrphanLogoCache()
    }

    /** Test-only entry point: points storage at [directory] without an Android Context. */
    internal fun initForTests(directory: File) {
        overrideRootDir = directory
        synchronized(this) {
            playlistsCache = null
            playlistOrderCache = null
            epgSourcesCache = null
            epgChannelLogosCache.clear()
            programStages.clear()
        }
        rootDir.mkdirs()
        channelsDir.mkdirs()
        epgDir.mkdirs()
        programsDir.mkdirs()
        stagingDir.deleteRecursively()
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
    @Synchronized
    fun programsFileLengthAndModified(epgSourceId: String): Pair<Long, Long> {
        val file = programsFile(epgSourceId)
        return if (file.exists()) file.length() to file.lastModified() else 0L to 0L
    }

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

    @Synchronized
    fun deletePlaylist(id: String) {
        // Detach the playlist from the guide library first; a source left with no playlist is
        // deleted together with its programmes, a shared one keeps its data for the others.
        val remaining = ArrayList<EpgSource>()
        loadEpgSources().forEach { source ->
            if (!source.isLinkedTo(id)) {
                remaining.add(source)
            } else {
                val ids = source.playlistIds.filterNot { it == id }
                if (ids.isEmpty()) deletePrograms(source.id) else remaining.add(source.copy(playlistIds = ids))
            }
        }
        saveEpgSources(remaining)
        savePlaylists(loadPlaylists().filterNot { it.id == id })
        File(channelsDir, "$id.jsonl").delete()
        File(channelsDir, "$id.json").delete()
        notifyPlaylistDeleted(id)
    }

    // ----------------------------------------------------------------- channels

    @Synchronized
    fun loadChannels(playlistId: String): List<Channel> {
        val file = File(channelsDir, "$playlistId.jsonl")
        if (file.exists()) {
            val channels = ArrayList<Channel>()
            file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.forEach { line ->
                    if (line.isNotBlank()) {
                        runCatching { JsonCodec.channelFromJson(JSONObject(line)) }
                            .getOrNull()
                            ?.let(channels::add)
                    }
                }
            }
            return channels
        }

        // Read the v1 single-array format once. The next successful save migrates it to JSONL.
        val legacy = File(channelsDir, "$playlistId.json")
        if (!legacy.exists()) return emptyList()
        return runCatching {
            JsonCodec.channelsFromJson(JSONArray(legacy.readText()))
        }.getOrElse { emptyList() }
    }

    @Synchronized
    fun saveChannels(playlistId: String, channels: List<Channel>) {
        writeChannelsFile(playlistId, channels)
        notifyPlaylistChanged(playlistId)
    }

    private fun writeChannelsFile(playlistId: String, channels: List<Channel>) {
        val target = File(channelsDir, "$playlistId.jsonl")
        target.parentFile?.mkdirs()
        val temporary = File(target.parentFile, target.name + ".tmp")
        temporary.bufferedWriter(Charsets.UTF_8).use { writer ->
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

    @Synchronized
    fun setFavorite(playlistId: String, channelId: String, favorite: Boolean) {
        val all = loadChannels(playlistId)
        val updated = all.map { if (it.id == channelId) it.copy(favorite = favorite) else it }
        writeChannelsFile(playlistId, updated)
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
    @Synchronized
    fun detachEpgSource(sourceId: String, playlistId: String) {
        val all = loadEpgSources()
        val source = all.firstOrNull { it.id == sourceId } ?: return
        val ids = source.playlistIds.filterNot { it == playlistId }
        if (ids.isEmpty()) {
            saveEpgSources(all.filterNot { it.id == sourceId })
            deletePrograms(sourceId)
        } else {
            saveEpgSources(all.map { if (it.id == sourceId) it.copy(playlistIds = ids) else it })
        }
        notifyEpgChanged(listOf(playlistId))
    }

    @Synchronized
    fun deleteEpgSource(sourceId: String) {
        val all = loadEpgSources()
        val affected = all.firstOrNull { it.id == sourceId }?.playlistIds.orEmpty()
        saveEpgSources(all.filterNot { it.id == sourceId })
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

    private fun safeFileId(id: String): String =
        id.replace('/', '_').replace('\\', '_').replace("..", "_")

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
    // Programmes are stored as JSON Lines (one object per line). A refresh appends batches and
    // never rewrites the file, so a 500k-programme guide stays linear instead of quadratic.

    private fun programsFile(epgSourceId: String) = File(programsDir, "$epgSourceId.jsonl")
    private fun programsIndexFile(epgSourceId: String) = File(programsDir, "$epgSourceId.idx")

    /**
     * Refreshes write into `programs/staging/` and only replace the committed `.jsonl`/`.idx` pair
     * on success. A failed, cancelled or killed refresh therefore leaves the previously committed
     * guide (and its XMLTV channel logos) fully browseable instead of half-replaced.
     */
    private val stagingDir: File get() = File(programsDir, "staging")
    private fun stagingProgramsFile(epgSourceId: String) = File(stagingDir, "$epgSourceId.jsonl")
    private fun stagingIndexFile(epgSourceId: String) = File(stagingDir, "$epgSourceId.idx")

    private class ProgramStage(
        val programsFile: File,
        val index: GuideIndex,
    )

    private val programStages = HashMap<String, ProgramStage>()

    @Synchronized
    fun loadPrograms(epgSourceId: String): List<Program> {
        val file = programsFile(epgSourceId)
        if (!file.exists()) return emptyList()
        val out = ArrayList<Program>(4096)
        runCatching {
            file.forEachLine { line ->
                if (line.isNotBlank()) {
                    runCatching { JsonCodec.programFromJson(JSONObject(line)) }
                        .getOrNull()?.let(out::add)
                }
            }
        }
        return out
    }

    @Synchronized
    fun savePrograms(epgSourceId: String, programs: List<Program>) {
        beginProgramRefresh(epgSourceId)
        appendProgramsBatch(epgSourceId, programs)
        deleteEpgChannelLogos(epgSourceId)
        commitProgramRefresh(epgSourceId)
    }

    /** Starts a staged programme refresh for [epgSourceId], replacing any abandoned stage. */
    @Synchronized
    fun beginProgramRefresh(epgSourceId: String) {
        programStages.remove(epgSourceId)
        discardStageFiles(epgSourceId)
        stagingDir.mkdirs()
        programStages[epgSourceId] = ProgramStage(stagingProgramsFile(epgSourceId), GuideIndex())
    }

    /**
     * Appends one parse batch to the in-flight stage for [epgSourceId] and records its byte ranges
     * in the stage's hour index. Committed files are never touched until [commitProgramRefresh].
     */
    @Synchronized
    fun appendProgramsBatch(epgSourceId: String, programs: List<Program>) {
        if (programs.isEmpty()) return
        val stage = programStages.getOrPut(epgSourceId) {
            stagingDir.mkdirs()
            ProgramStage(stagingProgramsFile(epgSourceId), GuideIndex())
        }
        val file = stage.programsFile
        file.parentFile?.mkdirs()
        var position = file.length()
        BufferedOutputStream(FileOutputStream(file, true), 64 * 1024).use { out ->
            programs.forEach { program ->
                val bytes = JsonCodec.programToJson(program).toString().toByteArray(Charsets.UTF_8)
                out.write(bytes)
                out.write('\n'.code)
                stage.index.add(program.start, program.stop, position, bytes.size)
                position += bytes.size + 1
            }
        }
    }

    /** Abandons a staged refresh and removes its partial files; committed guide stays as-is. */
    @Synchronized
    fun abortProgramRefresh(epgSourceId: String) {
        programStages.remove(epgSourceId)
        discardStageFiles(epgSourceId)
    }

    /**
     * Atomically publishes the staged programmes for [epgSourceId]. The staged `.jsonl` and `.idx`
     * are moved over the committed pair, [channelLogos] (when non-null) replaces the XMLTV channel
     * logos, and [updatedSource] (when non-null) replaces the source metadata. Listeners get one
     * `onEpgChanged` fan-out after everything is in place.
     *
     * Returns false when [updatedSource] names a source that was deleted while refreshing.
     */
    @Synchronized
    fun commitProgramRefresh(
        epgSourceId: String,
        channelLogos: Map<String, String>? = null,
        updatedSource: EpgSource? = null,
    ): Boolean {
        val stage = programStages.remove(epgSourceId) ?: return false
        val allSources = loadEpgSources()
        val existing = allSources.firstOrNull { it.id == epgSourceId }
        if (updatedSource != null && existing == null) {
            discardStageFiles(epgSourceId)
            return false
        }
        try {
            if (!stage.programsFile.exists()) {
                stage.programsFile.parentFile?.mkdirs()
                stage.programsFile.createNewFile()
            }
            val dataLength = stage.programsFile.length()
            val stagingIndex = stagingIndexFile(epgSourceId)
            stage.index.write(stagingIndex, dataLength)
            replaceFile(stage.programsFile, programsFile(epgSourceId))
            replaceFile(stagingIndex, programsIndexFile(epgSourceId))
            if (channelLogos != null) saveEpgChannelLogos(epgSourceId, channelLogos)
            var affected = existing?.playlistIds.orEmpty()
            if (updatedSource != null && existing != null) {
                val next = allSources.toMutableList()
                val idx = next.indexOfFirst { it.id == epgSourceId }
                next[idx] = updatedSource
                saveEpgSources(next)
                affected = (affected + updatedSource.playlistIds).distinct()
            }
            if (affected.isNotEmpty()) notifyEpgChanged(affected)
            return true
        } catch (e: Exception) {
            discardStageFiles(epgSourceId)
            throw e
        }
    }

    private fun discardStageFiles(epgSourceId: String) {
        stagingProgramsFile(epgSourceId).delete()
        stagingIndexFile(epgSourceId).delete()
    }

    @Synchronized
    fun hasPrograms(epgSourceId: String): Boolean {
        val file = programsFile(epgSourceId)
        return file.exists() && file.length() > 0L
    }

    @Synchronized
    fun deletePrograms(epgSourceId: String) {
        programsFile(epgSourceId).delete()
        programsIndexFile(epgSourceId).delete()
        programStages.remove(epgSourceId)
        discardStageFiles(epgSourceId)
        deleteEpgChannelLogos(epgSourceId)
    }

    /** All programmes from every source attached to [playlistId], sorted by start time. */
    @Synchronized
    fun loadProgramsForPlaylist(playlistId: String): List<Program> =
        sourcesForPlaylist(playlistId)
            .flatMap { loadPrograms(it.id) }
            .sortedBy { it.start }

    /**
     * Programmes grouped by XMLTV channel id for the [from, to) window.
     *
     * Reads the hour-bucket index first and touches only the lines that can overlap the window.
     * A guide without an index (first run after an upgrade, or an interrupted refresh) gets one
     * rebuilt in a single sequential pass, then is read normally.
     */
    @Synchronized
    fun loadGuideWindow(
        playlistId: String,
        from: Long,
        to: Long,
        channelIds: Set<String>? = null,
        isActive: () -> Boolean = { true },
    ): Map<String, List<Program>> {
        val out = HashMap<String, MutableList<Program>>()
        sourcesForPlaylist(playlistId).forEach { source ->
            if (!isActive()) throw CancellationException("Guide load cancelled")
            val file = programsFile(source.id)
            if (!file.exists()) return@forEach
            val length = file.length()
            if (length == 0L) return@forEach

            val entries = readIndexEntries(source.id, length, from, to)
                ?: run {
                    rebuildIndex(source.id, file, isActive)
                    readIndexEntries(source.id, file.length(), from, to)
                }
                ?: return@forEach
            if (entries.isEmpty()) return@forEach

            entries.sort()
            var previous = -1L
            var scanned = 0
            RandomAccessFile(file, "r").use { raf ->
                entries.forEach { packed ->
                    if ((scanned++ and 0xFF) == 0 && !isActive()) {
                        throw CancellationException("Guide load cancelled")
                    }
                    val offset = packed ushr LENGTH_BITS
                    if (offset == previous) return@forEach
                    previous = offset
                    val size = (packed and LENGTH_MASK).toInt()
                    if (size <= 0) return@forEach
                    raf.seek(offset)
                    val bytes = ByteArray(size)
                    raf.readFully(bytes)
                    val text = String(bytes, Charsets.UTF_8)
                    if (channelIds != null) {
                        // Every programme line we write starts with "channelId"; skip the JSON
                        // parse for channels the caller does not care about (huge XMLTV guides).
                        val marker = CHANNEL_ID_MARKER
                        val markerIndex = text.indexOf(marker)
                        if (markerIndex >= 0) {
                            val valueStart = markerIndex + marker.length
                            val valueEnd = text.indexOf('"', valueStart)
                            if (valueEnd > valueStart && text[valueEnd - 1] != '\\') {
                                if (text.substring(valueStart, valueEnd) !in channelIds) return@forEach
                            }
                        }
                    }
                    val program = runCatching {
                        JsonCodec.programFromJson(JSONObject(text))
                    }.getOrNull() ?: return@forEach
                    if (channelIds != null && program.channelId !in channelIds) return@forEach
                    if (program.stop > from && program.start < to) {
                        out.getOrPut(program.channelId) { ArrayList() }.add(program)
                    }
                }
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

    private const val CHANNEL_ID_MARKER = "\"channelId\":\""

    /**
     * Every stored programme from every source attached to [playlistId], grouped by XMLTV channel
     * id and sorted by start time. One sequential pass per source file; the TV guide browses the
     * whole stored guide instead of a fixed time window.
     */
    @Synchronized
    fun loadAllGuide(playlistId: String): Map<String, List<Program>> {
        val out = HashMap<String, MutableList<Program>>()
        sourcesForPlaylist(playlistId).forEach { source ->
            val file = programsFile(source.id)
            if (!file.exists()) return@forEach
            runCatching {
                file.forEachLine { line ->
                    if (line.isNotBlank()) {
                        runCatching { JsonCodec.programFromJson(JSONObject(line)) }
                            .getOrNull()?.let { program ->
                                out.getOrPut(program.channelId) { ArrayList() }.add(program)
                            }
                    }
                }
            }
        }
        return out.mapValues { (_, list) -> list.sortedBy { it.start } }
    }

    private fun readIndexEntries(sourceId: String, dataLength: Long, from: Long, to: Long): LongArray? {
        val file = programsIndexFile(sourceId)
        if (!file.exists()) return null
        return runCatching {
            DataInputStream(BufferedInputStream(file.inputStream(), 64 * 1024)).use { input ->
                if (input.readInt() != INDEX_MAGIC) return null
                if (input.readInt() != INDEX_VERSION) return null
                if (input.readLong() != dataLength) return null
                val bucketCount = input.readInt()
                if (bucketCount < 0 || bucketCount > MAX_BUCKETS) return null

                val firstBucket = Math.floorDiv(from, BUCKET_MS)
                val lastBucket = Math.floorDiv(maxOf(from, to - 1), BUCKET_MS)
                val selected = LongList(1024)
                repeat(bucketCount) {
                    val bucket = input.readLong()
                    val count = input.readInt()
                    if (count < 0 || count > MAX_ENTRIES_PER_BUCKET) return null
                    val keep = bucket in firstBucket..lastBucket
                    repeat(count) {
                        val entry = input.readLong()
                        if (keep) selected.add(entry)
                    }
                }
                selected.toArray()
            }
        }.getOrNull()
    }

    private fun rebuildIndex(sourceId: String, file: File, isActive: () -> Boolean = { true }) {
        val builder = GuideIndex()
        var scanned = 0
        file.bufferedReader(Charsets.UTF_8).use { reader ->
            var offset = 0L
            while (true) {
                val line = reader.readLine() ?: break
                if ((scanned++ and 0xFF) == 0 && !isActive()) {
                    throw CancellationException("Index rebuild cancelled")
                }
                val size = line.toByteArray(Charsets.UTF_8).size
                if (line.isNotBlank() && size.toLong() <= LENGTH_MASK) {
                    val program = runCatching { JsonCodec.programFromJson(JSONObject(line)) }.getOrNull()
                    if (program != null) builder.add(program.start, program.stop, offset, size)
                }
                offset += size + 1
            }
        }
        builder.write(programsIndexFile(sourceId), file.length())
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
        programStages.clear()
        playlistsCache = null
        playlistOrderCache = null
        epgSourcesCache = null
        epgChannelLogosCache.clear()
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

// Guide index layout: magic, version, byte length of the JSONL it describes, bucket count, then
// per bucket a start timestamp and the (offset, length) pairs of every line overlapping that hour.
private const val INDEX_MAGIC = 0x4C545647
private const val INDEX_VERSION = 1
private const val BUCKET_MS = 3_600_000L
private const val LENGTH_BITS = 24
private const val LENGTH_MASK = 0xFFFFFFL
private const val MAX_BUCKETS = 1_000_000
private const val MAX_ENTRIES_PER_BUCKET = 5_000_000

private class LongList(initialCapacity: Int = 16) {
    private var data = LongArray(initialCapacity)
    var size = 0
        private set

    fun add(value: Long) {
        if (size == data.size) data = data.copyOf(data.size * 2)
        data[size++] = value
    }

    operator fun get(index: Int): Long = data[index]

    fun toArray(): LongArray = data.copyOf(size)
}

/** In-memory bucket map for one guide file; entries pack the line offset and byte length. */
private class GuideIndex {
    private val buckets = HashMap<Long, LongList>()

    fun add(start: Long, stop: Long, offset: Long, length: Int) {
        if (length <= 0 || length.toLong() > LENGTH_MASK) return
        val first = Math.floorDiv(start, BUCKET_MS)
        val last = Math.floorDiv(maxOf(stop - 1, start), BUCKET_MS)
        val entry = (offset shl LENGTH_BITS) or length.toLong()
        var bucket = first
        while (bucket <= last) {
            buckets.getOrPut(bucket) { LongList(8) }.add(entry)
            bucket++
        }
    }

    fun write(target: File, dataLength: Long) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        DataOutputStream(BufferedOutputStream(tmp.outputStream(), 64 * 1024)).use { out ->
            out.writeInt(INDEX_MAGIC)
            out.writeInt(INDEX_VERSION)
            out.writeLong(dataLength)
            out.writeInt(buckets.size)
            buckets.keys.sorted().forEach { bucket ->
                out.writeLong(bucket)
                val entries = buckets.getValue(bucket)
                out.writeInt(entries.size)
                for (i in 0 until entries.size) out.writeLong(entries[i])
            }
        }
        if (!tmp.renameTo(target)) {
            target.delete()
            tmp.renameTo(target)
        }
    }
}
