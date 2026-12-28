package com.letstv.app.data.local

import android.content.Context
import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.EpgSource
import com.letstv.app.data.model.Playlist
import com.letstv.app.data.model.Program
import com.letstv.app.data.model.RecordingTask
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
    }

    @Volatile
    var tvCacheListener: TvCacheListener? = null

    private var context: Context? = null

    fun init(context: Context) {
        this.context = context.applicationContext
        rootDir.mkdirs()
        channelsDir.mkdirs()
        epgDir.mkdirs()
        programsDir.mkdirs()
        migrateLegacyEpgLibrary()
    }

    private val ctx: Context
        get() = context ?: error("AppStorage.init() was not called")

    private val rootDir: File get() = File(ctx.filesDir, "letstv")
    private val channelsDir: File get() = File(rootDir, "channels")
    private val epgDir: File get() = File(rootDir, "epg")
    private val programsDir: File get() = File(rootDir, "programs")

    fun tvCacheDirectory(): File = File(rootDir, "tv_cache")
    fun channelsFileLengthAndModified(playlistId: String): Pair<Long, Long> {
        val file = File(channelsDir, "$playlistId.jsonl")
        return if (file.exists()) file.length() to file.lastModified() else 0L to 0L
    }
    fun programsFileLengthAndModified(epgSourceId: String): Pair<Long, Long> {
        val file = programsFile(epgSourceId)
        return if (file.exists()) file.length() to file.lastModified() else 0L to 0L
    }

    // ---------------------------------------------------------------- playlists

    @Synchronized
    fun loadPlaylists(): List<Playlist> {
        val file = File(rootDir, "playlists.json")
        if (!file.exists()) return emptyList()
        return runCatching {
            JsonCodec.playlistsFromJson(JSONArray(file.readText()))
        }.getOrElse { emptyList() }
            .sortedBy { it.createdAt }
    }

    @Synchronized
    fun savePlaylists(list: List<Playlist>) {
        write(File(rootDir, "playlists.json"), JsonCodec.playlistsToJson(list).toString())
    }

    @Synchronized
    fun upsertPlaylist(playlist: Playlist) {
        val all = loadPlaylists().toMutableList()
        val idx = all.indexOfFirst { it.id == playlist.id }
        if (idx >= 0) all[idx] = playlist else all.add(playlist)
        savePlaylists(all)
        tvCacheListener?.onPlaylistChanged(playlist.id)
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
        tvCacheListener?.onPlaylistDeleted(id)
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
        tvCacheListener?.onPlaylistChanged(playlistId)
    }

    @Synchronized
    fun setFavorite(playlistId: String, channelId: String, favorite: Boolean) {
        val all = loadChannels(playlistId)
        val updated = all.map { if (it.id == channelId) it.copy(favorite = favorite) else it }
        saveChannels(playlistId, updated)
    }

    // ---------------------------------------------------------------- epg library

    private val epgSourcesFile: File get() = File(epgDir, "sources.json")

    @Synchronized
    fun loadEpgSources(): List<EpgSource> {
        val file = epgSourcesFile
        if (!file.exists()) return emptyList()
        return runCatching {
            JsonCodec.epgsFromJson(JSONArray(file.readText()))
        }.getOrElse { emptyList() }
    }

    @Synchronized
    fun saveEpgSources(list: List<EpgSource>) {
        write(epgSourcesFile, JsonCodec.epgsToJson(list).toString())
    }

    @Synchronized
    fun sourcesForPlaylist(playlistId: String): List<EpgSource> =
        loadEpgSources().filter { it.isLinkedTo(playlistId) }

    @Synchronized
    fun upsertEpgSource(source: EpgSource) {
        val all = loadEpgSources().toMutableList()
        val idx = all.indexOfFirst { it.id == source.id }
        val previousIds = if (idx >= 0) all[idx].playlistIds else emptyList()
        if (idx >= 0) all[idx] = source else all.add(source)
        saveEpgSources(all)
        tvCacheListener?.onEpgChanged((previousIds + source.playlistIds).distinct())
    }

    /** Attaches an existing guide to another playlist without re-downloading it. */
    @Synchronized
    fun attachEpgSource(sourceId: String, playlistId: String): EpgSource? {
        val all = loadEpgSources()
        val source = all.firstOrNull { it.id == sourceId } ?: return null
        if (source.isLinkedTo(playlistId)) return source
        val updated = source.copy(playlistIds = source.playlistIds + playlistId)
        saveEpgSources(all.map { if (it.id == sourceId) updated else it })
        tvCacheListener?.onEpgChanged(listOf(playlistId))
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
        tvCacheListener?.onEpgChanged(listOf(playlistId))
    }

    @Synchronized
    fun deleteEpgSource(sourceId: String) {
        val all = loadEpgSources()
        val affected = all.firstOrNull { it.id == sourceId }?.playlistIds.orEmpty()
        saveEpgSources(all.filterNot { it.id == sourceId })
        deletePrograms(sourceId)
        if (affected.isNotEmpty()) tvCacheListener?.onEpgChanged(affected)
    }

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

    /** Index builders for refreshes in flight, keyed by source id. */
    private val indexBuilders = HashMap<String, GuideIndex>()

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
        deletePrograms(epgSourceId)
        appendProgramsBatch(epgSourceId, programs)
        finishProgramIndex(epgSourceId)
    }

    /** Appends one parse batch and records its byte ranges in the in-flight guide index. */
    @Synchronized
    fun appendProgramsBatch(epgSourceId: String, programs: List<Program>) {
        if (programs.isEmpty()) return
        val file = programsFile(epgSourceId)
        file.parentFile?.mkdirs()
        val builder = indexBuilders.getOrPut(epgSourceId) { GuideIndex() }
        var position = file.length()
        BufferedOutputStream(FileOutputStream(file, true), 64 * 1024).use { out ->
            programs.forEach { program ->
                val bytes = JsonCodec.programToJson(program).toString().toByteArray(Charsets.UTF_8)
                out.write(bytes)
                out.write('\n'.code)
                builder.add(program.start, program.stop, position, bytes.size)
                position += bytes.size + 1
            }
        }
    }

    /** Writes the index once a refresh has appended its last batch. */
    @Synchronized
    fun finishProgramIndex(epgSourceId: String) {
        val builder = indexBuilders.remove(epgSourceId) ?: return
        builder.write(programsIndexFile(epgSourceId), programsFile(epgSourceId).length())
        val affected = loadEpgSources().firstOrNull { it.id == epgSourceId }?.playlistIds.orEmpty()
        if (affected.isNotEmpty()) tvCacheListener?.onEpgChanged(affected)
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
        indexBuilders.remove(epgSourceId)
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
    ): Map<String, List<Program>> {
        val out = HashMap<String, MutableList<Program>>()
        sourcesForPlaylist(playlistId).forEach { source ->
            val file = programsFile(source.id)
            if (!file.exists()) return@forEach
            val length = file.length()
            if (length == 0L) return@forEach

            val entries = readIndexEntries(source.id, length, from, to)
                ?: run {
                    rebuildIndex(source.id, file)
                    readIndexEntries(source.id, file.length(), from, to)
                }
                ?: return@forEach
            if (entries.isEmpty()) return@forEach

            entries.sort()
            var previous = -1L
            RandomAccessFile(file, "r").use { raf ->
                entries.forEach { packed ->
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
        return out.mapValues { (_, list) -> list.sortedBy { it.start } }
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

    private fun rebuildIndex(sourceId: String, file: File) {
        val builder = GuideIndex()
        file.bufferedReader(Charsets.UTF_8).use { reader ->
            var offset = 0L
            while (true) {
                val line = reader.readLine() ?: break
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
        tvCacheListener?.onLibraryCleared()
    }

    @Synchronized
    fun clearAll() {
        indexBuilders.clear()
        rootDir.deleteRecursively()
        rootDir.mkdirs()
        channelsDir.mkdirs()
        epgDir.mkdirs()
        programsDir.mkdirs()
        tvCacheListener?.onLibraryCleared()
    }

    // ------------------------------------------------------------------- writing

    private fun write(target: File, content: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(target)) {
            target.delete()
            tmp.renameTo(target)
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
