package com.letstv.app.data.local

import android.content.Context
import android.net.Uri
import com.letstv.app.BuildConfig
import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.EpgSource
import com.letstv.app.data.model.Playlist
import com.letstv.app.data.model.PlaylistLibraryOrder
import com.letstv.app.data.model.RecordingTask
import com.letstv.app.data.recording.RecordingManager
import com.letstv.app.data.repository.EpgRepository
import com.letstv.app.ui.tv.TvRecentChannel
import com.letstv.app.ui.tv.TvRecentChannels
import com.letstv.app.ui.tv.TvUiPreferences
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class BackupPayload(
    val formatVersion: Int = BackupArchive.CURRENT_FORMAT_VERSION,
    val createdAt: Long = System.currentTimeMillis(),
    val appVersionName: String = "",
    val appVersionCode: Int = 0,
    val preferences: PlayerSettingsSnapshot = PlayerSettingsSnapshot(),
    val playlists: List<Playlist> = emptyList(),
    val channelsByPlaylist: Map<String, List<Channel>> = emptyMap(),
    val epgSources: List<EpgSource> = emptyList(),
    val libraryOrder: PlaylistLibraryOrder = PlaylistLibraryOrder.ALPHABETICAL,
    val manualPlaylistOrder: List<String> = emptyList(),
    val tvCollapsedPlaylists: List<String> = emptyList(),
    val tvLastPlaylistId: String? = null,
    val tvLastGroupKey: String? = null,
    val recentChannels: List<TvRecentChannel> = emptyList(),
    val recordings: List<RecordingTask> = emptyList(),
) {
    val totalChannelCount: Int get() = channelsByPlaylist.values.sumOf { it.size }
}

/**
 * Pure ZIP backup codec for LetsTv settings, playlists, channels, and EPG source definitions.
 * Streaming-bounded on read so corrupted or non-backup archives fail safely before exhausting heap.
 */
object BackupArchive {

    const val CURRENT_FORMAT_VERSION = 2

    private const val ENTRY_MANIFEST = "manifest.json"
    private const val ENTRY_PREFERENCES = "preferences.json"
    private const val ENTRY_PLAYLISTS = "playlists.json"
    private const val ENTRY_EPG_SOURCES = "epg/sources.json"
    private const val ENTRY_APP_STATE = "app_state.json"
    private const val ENTRY_RECORDINGS = "recordings.json"
    private const val CHANNELS_DIR = "channels/"
    private const val MAX_BACKUP_BYTES = 128L * 1_048_576L

    fun writeZip(payload: BackupPayload, output: OutputStream) {
        ZipOutputStream(BufferedOutputStream(output)).use { zos ->
            writeJsonEntry(zos, ENTRY_MANIFEST, manifestToJson(payload).toString())
            writeJsonEntry(zos, ENTRY_PREFERENCES, preferencesToJson(payload.preferences).toString())
            writeJsonEntry(zos, ENTRY_PLAYLISTS, JsonCodec.playlistsToJson(payload.playlists).toString())
            writeJsonEntry(zos, ENTRY_EPG_SOURCES, JsonCodec.epgsToJson(payload.epgSources).toString())
            writeJsonEntry(zos, ENTRY_APP_STATE, appStateToJson(payload).toString())
            writeJsonEntry(zos, ENTRY_RECORDINGS, JsonCodec.recordingsToJson(payload.recordings).toString())

            payload.channelsByPlaylist.forEach { (playlistId, channels) ->
                val safeId = safeStorageFileId(playlistId)
                if (safeId.isNotBlank()) {
                    zos.putNextEntry(ZipEntry("$CHANNELS_DIR$safeId.jsonl"))
                    channels.forEach { channel ->
                        val line = JsonCodec.channelToJson(channel).toString()
                        zos.write(line.toByteArray(Charsets.UTF_8))
                        zos.write('\n'.code)
                    }
                    zos.closeEntry()
                }
            }
        }
    }

    fun readZip(input: InputStream): BackupPayload {
        var formatVersion = CURRENT_FORMAT_VERSION
        var createdAt = 0L
        var appVersionName = ""
        var appVersionCode = 0
        var preferences = PlayerSettingsSnapshot()
        var playlists = emptyList<Playlist>()
        var epgSources = emptyList<EpgSource>()
        val channelsByPlaylist = LinkedHashMap<String, List<Channel>>()
        var libraryOrder = PlaylistLibraryOrder.ALPHABETICAL
        var manualPlaylistOrder = emptyList<String>()
        var tvCollapsedPlaylists = emptyList<String>()
        var tvLastPlaylistId: String? = null
        var tvLastGroupKey: String? = null
        var recentChannels = emptyList<TvRecentChannel>()
        var recordings = emptyList<RecordingTask>()

        var sawManifest = false
        var sawPreferences = false
        var sawPlaylists = false
        var sawEpgSources = false
        var totalBytesRead = 0L

        ZipInputStream(BufferedInputStream(input)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                try {
                    if (entry.isDirectory) continue
                    val name = normalizeEntryName(entry.name) ?: continue
                    val bytes = readBoundedEntry(zis, MAX_BACKUP_BYTES - totalBytesRead)
                    totalBytesRead += bytes.size
                    val text = bytes.toString(Charsets.UTF_8)

                    when {
                        name == ENTRY_MANIFEST -> {
                            sawManifest = true
                            val json = JSONObject(text)
                            val version = json.optInt("formatVersion", CURRENT_FORMAT_VERSION)
                            if (version < 1 || version > CURRENT_FORMAT_VERSION) {
                                throw IOException("Backup format version $version is not supported by this version of LetsTv.")
                            }
                            formatVersion = version
                            createdAt = json.optLong("createdAt", 0L)
                            appVersionName = json.optString("appVersionName", "")
                            appVersionCode = json.optInt("appVersionCode", 0)
                        }

                        name == ENTRY_PREFERENCES -> {
                            sawPreferences = true
                            preferences = preferencesFromJson(JSONObject(text))
                        }

                        name == ENTRY_PLAYLISTS -> {
                            sawPlaylists = true
                            playlists = JsonCodec.playlistsFromJson(JSONArray(text))
                        }

                        name == ENTRY_EPG_SOURCES -> {
                            sawEpgSources = true
                            epgSources = JsonCodec.epgsFromJson(JSONArray(text))
                        }

                        name == ENTRY_APP_STATE -> {
                            // Optional since format v2: older backups simply keep the defaults.
                            val json = JSONObject(text)
                            libraryOrder = PlaylistLibraryOrder.entries
                                .firstOrNull { it.name == json.optString("libraryOrder") }
                                ?: PlaylistLibraryOrder.ALPHABETICAL
                            manualPlaylistOrder = json.optJSONArray("manualPlaylistOrder").toStringList()
                            tvCollapsedPlaylists = json.optJSONArray("tvCollapsedPlaylists").toStringList()
                            tvLastPlaylistId = json.optString("tvLastPlaylistId", "")
                                .takeIf { it.isNotBlank() }
                            tvLastGroupKey = json.optString("tvLastGroupKey", "")
                                .takeIf { it.isNotBlank() }
                            recentChannels = parseRecentChannels(json.optJSONArray("recentChannels"))
                        }

                        name == ENTRY_RECORDINGS -> {
                            recordings = JsonCodec.recordingsFromJson(JSONArray(text))
                        }

                        name.startsWith(CHANNELS_DIR) && name.endsWith(".jsonl") -> {
                            val fileId = name.removePrefix(CHANNELS_DIR).removeSuffix(".jsonl")
                            if (fileId.isNotBlank() && !fileId.contains('/')) {
                                val parsed = ArrayList<Channel>()
                                text.lineSequence().forEach { line ->
                                    if (line.isNotBlank()) {
                                        runCatching { JsonCodec.channelFromJson(JSONObject(line)) }
                                            .getOrNull()
                                            ?.let(parsed::add)
                                    }
                                }
                                val key = parsed.firstOrNull()?.playlistId?.takeIf { it.isNotBlank() } ?: fileId
                                channelsByPlaylist[key] = parsed
                            }
                        }
                    }
                } finally {
                    zis.closeEntry()
                }
            }
        }

        // Require a real backup marker: a zip with only stray preference JSON or recordings must
        // not be accepted, because restoring an empty playlist list wipes the current library.
        if (!sawManifest && !sawPlaylists) {
            throw IOException("This zip file is not a valid LetsTv backup.")
        }

        return BackupPayload(
            formatVersion = formatVersion,
            createdAt = createdAt,
            appVersionName = appVersionName,
            appVersionCode = appVersionCode,
            preferences = preferences,
            playlists = playlists,
            channelsByPlaylist = channelsByPlaylist,
            epgSources = epgSources,
            libraryOrder = libraryOrder,
            manualPlaylistOrder = manualPlaylistOrder,
            tvCollapsedPlaylists = tvCollapsedPlaylists,
            tvLastPlaylistId = tvLastPlaylistId,
            tvLastGroupKey = tvLastGroupKey,
            recentChannels = recentChannels,
            recordings = recordings,
        )
    }

    private fun writeJsonEntry(zos: ZipOutputStream, name: String, content: String) {
        zos.putNextEntry(ZipEntry(name))
        zos.write(content.toByteArray(Charsets.UTF_8))
        zos.closeEntry()
    }

    private fun normalizeEntryName(rawName: String): String? {
        val normalized = rawName.replace('\\', '/').trimStart('/')
        if (normalized.isEmpty()) return null
        val segments = normalized.split('/')
        if (segments.any { it == ".." || it == "." || it.isEmpty() }) return null
        return normalized
    }

    private fun readBoundedEntry(input: InputStream, remainingBudget: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8_192)
        var entryBytes = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            entryBytes += count
            if (entryBytes > remainingBudget) {
                throw IOException("Backup archive exceeds the 128 MiB uncompressed size limit.")
            }
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }

    private fun manifestToJson(payload: BackupPayload): JSONObject = JSONObject().apply {
        put("formatVersion", payload.formatVersion)
        put("app", "LetsTv")
        put("appVersionName", payload.appVersionName)
        put("appVersionCode", payload.appVersionCode)
        put("createdAt", payload.createdAt)
        put("playlistCount", payload.playlists.size)
        put("epgSourceCount", payload.epgSources.size)
        put("channelCount", payload.totalChannelCount)
    }

    fun preferencesToJson(prefs: PlayerSettingsSnapshot): JSONObject = JSONObject().apply {
        put("subtitlesEnabled", prefs.subtitlesEnabled)
        put("preferredSubtitleLanguage", prefs.preferredSubtitleLanguage ?: JSONObject.NULL)
        put("preferredSubtitleLabel", prefs.preferredSubtitleLabel ?: JSONObject.NULL)
        put("recordingPadBeforeMinutes", prefs.recordingPadBeforeMinutes)
        put("recordingPadAfterMinutes", prefs.recordingPadAfterMinutes)
        put("recordingLocationUri", prefs.recordingLocationUri ?: JSONObject.NULL)
    }

    private fun preferencesFromJson(json: JSONObject): PlayerSettingsSnapshot = PlayerSettingsSnapshot(
        subtitlesEnabled = json.optBoolean("subtitlesEnabled", false),
        preferredSubtitleLanguage = json.optString("preferredSubtitleLanguage", "")
            .takeIf { !json.isNull("preferredSubtitleLanguage") && it.isNotBlank() },
        preferredSubtitleLabel = json.optString("preferredSubtitleLabel", "")
            .takeIf { !json.isNull("preferredSubtitleLabel") && it.isNotBlank() },
        recordingPadBeforeMinutes = json.optInt("recordingPadBeforeMinutes", RecordingPreferences.DEFAULT_PAD_MINUTES)
            .coerceIn(RecordingPreferences.MIN_PAD_MINUTES, RecordingPreferences.MAX_PAD_MINUTES),
        recordingPadAfterMinutes = json.optInt("recordingPadAfterMinutes", RecordingPreferences.DEFAULT_PAD_MINUTES)
            .coerceIn(RecordingPreferences.MIN_PAD_MINUTES, RecordingPreferences.MAX_PAD_MINUTES),
        recordingLocationUri = json.optString("recordingLocationUri", "")
            .takeIf { !json.isNull("recordingLocationUri") && it.isNotBlank() },
    )

    /** Library order, TV layout state and recent channels (the non-media app state added in v2). */
    private fun appStateToJson(payload: BackupPayload): JSONObject = JSONObject().apply {
        put("libraryOrder", payload.libraryOrder.name)
        put("manualPlaylistOrder", JSONArray(payload.manualPlaylistOrder))
        put("tvCollapsedPlaylists", JSONArray(payload.tvCollapsedPlaylists))
        put("tvLastPlaylistId", payload.tvLastPlaylistId ?: JSONObject.NULL)
        put("tvLastGroupKey", payload.tvLastGroupKey ?: JSONObject.NULL)
        put(
            "recentChannels",
            JSONArray().apply {
                payload.recentChannels.forEach { entry ->
                    put(
                        JSONObject().apply {
                            put("playlistId", entry.playlistId)
                            put("channelId", entry.channelId)
                            put("name", entry.name)
                            put("logoUrl", entry.logoUrl ?: "")
                            put("groupTitle", entry.groupTitle ?: "")
                            put("guideKey", entry.guideKey ?: "")
                        },
                    )
                }
            },
        )
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        val out = ArrayList<String>(length())
        for (i in 0 until length()) {
            val value = optString(i, "")
            if (value.isNotBlank()) out.add(value)
        }
        return out
    }

    private fun parseRecentChannels(array: JSONArray?): List<TvRecentChannel> {
        if (array == null) return emptyList()
        val out = ArrayList<TvRecentChannel>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val playlistId = item.optString("playlistId").takeIf { it.isNotBlank() } ?: continue
            val channelId = item.optString("channelId").takeIf { it.isNotBlank() } ?: continue
            out.add(
                TvRecentChannel(
                    playlistId = playlistId,
                    channelId = channelId,
                    name = item.optString("name"),
                    logoUrl = item.optString("logoUrl").takeIf { it.isNotBlank() },
                    groupTitle = item.optString("groupTitle").takeIf { it.isNotBlank() },
                    guideKey = item.optString("guideKey").takeIf { it.isNotBlank() },
                ),
            )
        }
        return out
    }
}

class BackupManager(
    private val context: Context,
    private val epg: EpgRepository,
    private val playerPreferences: PlayerPreferences,
    private val recordingPreferences: RecordingPreferences,
    private val recordings: RecordingManager,
) {

    suspend fun exportBackup(uri: Uri): BackupPayload = withContext(Dispatchers.IO) {
        val library = AppStorage.exportLibraryData()
        val tvPrefs = TvUiPreferences(context)
        val payload = BackupPayload(
            createdAt = System.currentTimeMillis(),
            appVersionName = BuildConfig.VERSION_NAME,
            appVersionCode = BuildConfig.VERSION_CODE,
            preferences = playerPreferences.snapshot().copy(
                recordingPadBeforeMinutes = recordingPreferences.padBeforeMinutes,
                recordingPadAfterMinutes = recordingPreferences.padAfterMinutes,
                recordingLocationUri = recordingPreferences.locationUri,
            ),
            playlists = library.playlists,
            channelsByPlaylist = library.channelsByPlaylist,
            epgSources = library.epgSources,
            libraryOrder = AppStorage.loadPlaylistLibraryOrder(),
            manualPlaylistOrder = AppStorage.loadManualPlaylistOrder(),
            tvCollapsedPlaylists = tvPrefs.collapsedPlaylists().toList(),
            tvLastPlaylistId = tvPrefs.lastViewPlaylistId(),
            tvLastGroupKey = tvPrefs.lastViewGroupKey(),
            recentChannels = TvRecentChannels(context).list(),
            recordings = recordings.snapshot(),
        )
        val output = context.contentResolver.openOutputStream(uri)
            ?: throw IOException("Could not open backup destination.")
        output.use { stream ->
            BackupArchive.writeZip(payload, stream)
        }
        payload
    }

    suspend fun readBackup(uri: Uri): BackupPayload = withContext(Dispatchers.IO) {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Could not open selected backup file.")
        input.use { stream ->
            BackupArchive.readZip(stream)
        }
    }

    suspend fun restoreBackup(payload: BackupPayload) = withContext(Dispatchers.IO) {
        epg.cancelActiveRefreshes()
        AppStorage.restoreLibraryData(
            AppStorage.LibrarySnapshot(
                playlists = payload.playlists,
                channelsByPlaylist = payload.channelsByPlaylist,
                epgSources = payload.epgSources,
            ),
        )
        // clearAll() above wiped playlist_order.json along with the library; re-apply the order
        // captured in the backup.
        if (payload.manualPlaylistOrder.isNotEmpty()) {
            AppStorage.saveManualPlaylistOrder(payload.manualPlaylistOrder)
        }
        AppStorage.setPlaylistLibraryOrder(payload.libraryOrder)
        playerPreferences.restore(payload.preferences)
        recordingPreferences.padBeforeMinutes = payload.preferences.recordingPadBeforeMinutes
        recordingPreferences.padAfterMinutes = payload.preferences.recordingPadAfterMinutes
        recordingPreferences.locationUri = payload.preferences.recordingLocationUri
        // clearAll() also removed recordings.json. Replace the recording list with the backup's
        // copy so disk, memory and alarms stay consistent (tasks whose window passed are settled,
        // pending ones get their alarms re-armed).
        recordings.replaceAll(payload.recordings)
        val tvPrefs = TvUiPreferences(context)
        tvPrefs.saveCollapsedPlaylists(payload.tvCollapsedPlaylists.toSet())
        val lastPlaylist = payload.tvLastPlaylistId
        val lastGroup = payload.tvLastGroupKey
        if (!lastPlaylist.isNullOrBlank() && !lastGroup.isNullOrBlank()) {
            tvPrefs.saveLastView(lastPlaylist, lastGroup)
        } else {
            tvPrefs.clearLastView()
        }
        TvRecentChannels(context).replaceAll(payload.recentChannels)
        epg.notifyLibraryChanged()
    }
}
