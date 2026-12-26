package com.letstv.app.data.local

import android.content.Context
import android.net.Uri
import com.letstv.app.BuildConfig
import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.EpgSource
import com.letstv.app.data.model.Playlist
import com.letstv.app.data.repository.EpgRepository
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
) {
    val totalChannelCount: Int get() = channelsByPlaylist.values.sumOf { it.size }
}

/**
 * Pure ZIP backup codec for LetsTv settings, playlists, channels, and EPG source definitions.
 * Streaming-bounded on read so corrupted or non-backup archives fail safely before exhausting heap.
 */
object BackupArchive {

    const val CURRENT_FORMAT_VERSION = 1

    private const val ENTRY_MANIFEST = "manifest.json"
    private const val ENTRY_PREFERENCES = "preferences.json"
    private const val ENTRY_PLAYLISTS = "playlists.json"
    private const val ENTRY_EPG_SOURCES = "epg/sources.json"
    private const val CHANNELS_DIR = "channels/"
    private const val MAX_BACKUP_BYTES = 128L * 1_048_576L

    fun writeZip(payload: BackupPayload, output: OutputStream) {
        ZipOutputStream(BufferedOutputStream(output)).use { zos ->
            writeJsonEntry(zos, ENTRY_MANIFEST, manifestToJson(payload).toString())
            writeJsonEntry(zos, ENTRY_PREFERENCES, preferencesToJson(payload.preferences).toString())
            writeJsonEntry(zos, ENTRY_PLAYLISTS, JsonCodec.playlistsToJson(payload.playlists).toString())
            writeJsonEntry(zos, ENTRY_EPG_SOURCES, JsonCodec.epgsToJson(payload.epgSources).toString())

            payload.channelsByPlaylist.forEach { (playlistId, channels) ->
                val safeId = playlistId.replace('/', '_').replace('\\', '_').replace("..", "_")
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

        if (!sawManifest && !sawPreferences && !sawPlaylists && !sawEpgSources) {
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
}

class BackupManager(
    private val context: Context,
    private val epg: EpgRepository,
    private val playerPreferences: PlayerPreferences,
    private val recordingPreferences: RecordingPreferences,
) {

    suspend fun exportBackup(uri: Uri): BackupPayload = withContext(Dispatchers.IO) {
        val library = AppStorage.exportLibraryData()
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
        playerPreferences.restore(payload.preferences)
        recordingPreferences.padBeforeMinutes = payload.preferences.recordingPadBeforeMinutes
        recordingPreferences.padAfterMinutes = payload.preferences.recordingPadAfterMinutes
        recordingPreferences.locationUri = payload.preferences.recordingLocationUri
        epg.notifyLibraryChanged()
    }
}
