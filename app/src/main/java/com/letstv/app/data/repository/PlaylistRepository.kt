package com.letstv.app.data.repository

import com.letstv.app.data.local.AppStorage
import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.EpgSource
import com.letstv.app.data.model.Playlist
import com.letstv.app.data.model.Program
import com.letstv.app.data.remote.M3uParser
import com.letstv.app.data.remote.PlaylistLoader
import com.letstv.app.data.remote.XmltvParser
import java.util.UUID

/**
 * Playlist lifecycle: add → fetch → parse → store; refresh replaces the channel set wholesale.
 * Everything is main-safe: network and parsing hop to Dispatchers.IO inside the loader.
 */
class PlaylistRepository(
    private val loader: PlaylistLoader,
    private val m3uParser: M3uParser,
) {

    fun playlists(): List<Playlist> = AppStorage.loadPlaylists()

    fun playlist(id: String): Playlist? = AppStorage.loadPlaylists().firstOrNull { it.id == id }

    fun channels(playlistId: String): List<Channel> =
        AppStorage.loadChannels(playlistId).sortedWith(
            compareBy<Channel> { it.channelNumber }.thenBy { it.name.lowercase() },
        )

    fun groups(playlistId: String): List<String> =
        channels(playlistId).mapNotNull { it.groupTitle?.takeIf(String::isNotBlank) }.distinct().sorted()

    suspend fun add(
        name: String,
        url: String,
        isLocal: Boolean,
        epgUrl: String? = null,
    ): Playlist {
        val playlist = Playlist(
            id = UUID.randomUUID().toString(),
            name = name.ifBlank { derivedName(url) },
            url = url.trim(),
            isLocal = isLocal,
            epgUrl = epgUrl?.trim()?.takeIf(String::isNotEmpty),
        )
        val channels = loader.loadChannels(playlist, m3uParser)
        AppStorage.saveChannels(playlist.id, channels)
        val saved = playlist.copy(channelCount = channels.size, updatedAt = System.currentTimeMillis())
        AppStorage.upsertPlaylist(saved)
        return saved
    }

    suspend fun refresh(playlistId: String): Int {
        val playlist = playlist(playlistId) ?: error("Playlist $playlistId not found")
        val channels = loader.loadChannels(playlist, m3uParser)
        val favourites = AppStorage.loadChannels(playlistId).filter { it.favorite }.map { it.id }.toSet()
        val merged = channels.map { if (it.id in favourites) it.copy(favorite = true) else it }
        AppStorage.saveChannels(playlistId, merged)
        AppStorage.upsertPlaylist(
            playlist.copy(channelCount = merged.size, updatedAt = System.currentTimeMillis()),
        )
        return merged.size
    }

    fun rename(playlist: Playlist, newName: String) {
        AppStorage.upsertPlaylist(playlist.copy(name = newName.trim().ifBlank { playlist.name }))
    }

    fun changeUrl(playlist: Playlist, newUrl: String) {
        val trimmed = newUrl.trim()
        require(trimmed.isNotEmpty()) { "Playlist URL cannot be empty" }
        AppStorage.upsertPlaylist(
            playlist.copy(
                url = trimmed,
                isLocal = trimmed.isLocalSourceUri(),
            ),
        )
    }

    fun delete(playlistId: String) = AppStorage.deletePlaylist(playlistId)

    fun setFavorite(playlistId: String, channelId: String, favorite: Boolean) =
        AppStorage.setFavorite(playlistId, channelId, favorite)

    /**
     * A blank name field is the common case when someone pastes a link and hits Add. Derive a
     * readable label from the URL's last path segment instead of storing the literal "Playlist".
     */
    private fun derivedName(url: String): String {
        val trimmed = url.trim().substringBefore('?').substringBefore('#')
        val segment = trimmed.trimEnd('/').substringAfterLast('/').substringBeforeLast('.')
        val cleaned = segment.replace('_', ' ').replace('-', ' ').replace('+', ' ').trim()
        if (cleaned.isEmpty() || cleaned.contains("://", ignoreCase = false)) return "Playlist"
        return cleaned.replaceFirstChar { it.uppercase() }
    }
}

/**
 * EPG lifecycle over one global guide library. A source can serve several playlists; refreshing it
 * replaces only its own programmes, so one dead provider cannot wipe anybody's guide and a shared
 * guide is downloaded once.
 */
class EpgRepository(
    private val loader: PlaylistLoader,
    private val xmltvParser: XmltvParser,
) {

    fun sources(playlistId: String): List<EpgSource> = AppStorage.sourcesForPlaylist(playlistId)

    fun allSources(): List<EpgSource> = AppStorage.loadEpgSources().sortedBy { it.name.lowercase() }

    /** Sources in the library that this playlist is not showing yet. */
    fun attachableSources(playlistId: String): List<EpgSource> =
        allSources().filterNot { it.isLinkedTo(playlistId) }

    suspend fun add(playlistId: String, name: String, url: String, isLocal: Boolean): EpgSource {
        val source = EpgSource(
            id = UUID.randomUUID().toString(),
            name = name.ifBlank { derivedGuideName(url) },
            url = url.trim(),
            playlistIds = listOf(playlistId),
            isLocal = isLocal,
        )
        AppStorage.upsertEpgSource(source)
        return refresh(source)
    }

    suspend fun refresh(source: EpgSource): EpgSource {
        return try {
            var first = true
            var count = 0
            loader.loadPrograms(source, xmltvParser) { batch ->
                if (first) {
                    AppStorage.deletePrograms(source.id)
                    first = false
                }
                AppStorage.appendProgramsBatch(source.id, batch)
                count += batch.size
            }
            // A provider that returned an empty guide must not leave yesterday's programmes behind.
            if (first) AppStorage.deletePrograms(source.id)
            AppStorage.finishProgramIndex(source.id)
            val updated = source.copy(
                lastRefresh = System.currentTimeMillis(),
                programCount = count,
                lastError = null,
            )
            AppStorage.upsertEpgSource(updated)
            updated
        } catch (e: Exception) {
            AppStorage.finishProgramIndex(source.id)
            val failed = source.copy(lastError = e.message ?: "EPG refresh failed")
            AppStorage.upsertEpgSource(failed)
            throw e
        }
    }

    /** Shows an existing guide in another playlist; nothing is downloaded again. */
    fun attach(sourceId: String, playlistId: String) {
        AppStorage.attachEpgSource(sourceId, playlistId)
    }

    /** Removes the guide from one playlist, deleting it only when no playlist is left. */
    fun detach(sourceId: String, playlistId: String) {
        AppStorage.detachEpgSource(sourceId, playlistId)
    }

    /**
     * Updates the single global source record. Every playlist linked to this EPG reads that same
     * record, so the new name is immediately visible everywhere the guide is attached.
     */
    fun rename(source: EpgSource, newName: String) =
        AppStorage.upsertEpgSource(source.copy(name = newName.trim().ifBlank { source.name }))

    /**
     * Updates the single global source record. Every playlist linked to this EPG uses this URL for
     * its next refresh, so a shared guide never keeps a different source URL per playlist.
     */
    fun changeUrl(source: EpgSource, newUrl: String) {
        val trimmed = newUrl.trim()
        require(trimmed.isNotEmpty()) { "EPG source URL cannot be empty" }
        AppStorage.upsertEpgSource(
            source.copy(
                url = trimmed,
                isLocal = trimmed.isLocalSourceUri(),
            ),
        )
    }

    fun delete(source: EpgSource) = AppStorage.deleteEpgSource(source.id)

    fun guide(playlistId: String, from: Long, to: Long): Map<String, List<Program>> =
        AppStorage.loadGuideWindow(playlistId, from, to)

    private fun derivedGuideName(url: String): String {
        val segment = url.trim().substringBefore('?').trimEnd('/').substringAfterLast('/')
        val cleaned = segment.substringBeforeLast('.').replace('_', ' ').replace('-', ' ').trim()
        return if (cleaned.isEmpty() || cleaned.contains("://")) "Guide" else cleaned
    }
}

private fun String.isLocalSourceUri(): Boolean =
    startsWith("content://", ignoreCase = true) || startsWith("file://", ignoreCase = true)
