package com.letstv.app.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.LogoPreference
import com.letstv.app.di.AppModule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Orders the candidate logo URLs for a channel according to a playlist's "Prefer Logos From"
 * setting. The preferred source comes first; the other source stays as fallback. Blank values
 * are dropped and duplicate URLs collapse to one entry.
 */
fun resolveLogoUrls(
    preference: LogoPreference,
    playlistLogo: String?,
    epgLogo: String?,
): List<String> {
    val playlist = playlistLogo?.trim()?.takeIf { it.isNotEmpty() }
    val epg = epgLogo?.trim()?.takeIf { it.isNotEmpty() }
    val ordered = when (preference) {
        LogoPreference.PLAYLIST -> listOf(playlist, epg)
        LogoPreference.EPG -> listOf(epg, playlist)
    }
    return ordered.filterNotNull().distinct()
}

/** Per-playlist logo resolution: preference plus the linked EPG channel logo map (guideKey → URL). */
data class ChannelLogoContext(
    val playlistId: String?,
    val preference: LogoPreference = LogoPreference.PLAYLIST,
    val epgLogos: Map<String, String> = emptyMap(),
) {
    fun resolve(channel: Channel): List<String> =
        resolveLogoUrls(preference, channel.logoUrl, epgLogos[channel.guideKey])

    fun resolve(playlistLogo: String?, guideKey: String?): List<String> =
        resolveLogoUrls(preference, playlistLogo, guideKey?.let { epgLogos[it] })
}

@Composable
fun rememberChannelLogoContext(playlistId: String?): ChannelLogoContext {
    val epgRevision by AppModule.epg.guideRevision.collectAsState()
    val playlistRevision by AppModule.playlists.preferencesRevision.collectAsState()
    var context by remember(playlistId) { mutableStateOf(ChannelLogoContext(playlistId)) }
    LaunchedEffect(playlistId, epgRevision, playlistRevision) {
        context = loadChannelLogoContext(playlistId)
    }
    return context
}

private suspend fun loadChannelLogoContext(playlistId: String?): ChannelLogoContext =
    withContext(Dispatchers.IO) {
        if (playlistId == null) return@withContext ChannelLogoContext(null)
        val preference = runCatching {
            AppModule.playlists.playlist(playlistId)?.logoPreference
        }.getOrNull() ?: LogoPreference.PLAYLIST
        val epgLogos = runCatching { AppModule.epg.channelLogos(playlistId) }
            .getOrDefault(emptyMap())
        ChannelLogoContext(playlistId, preference, epgLogos)
    }

/** Loads contexts for several playlists at once (VOD list, recent-channel tiles). */
@Composable
fun rememberChannelLogoContexts(playlistIds: Collection<String>): Map<String, ChannelLogoContext> {
    val epgRevision by AppModule.epg.guideRevision.collectAsState()
    val playlistRevision by AppModule.playlists.preferencesRevision.collectAsState()
    val ids = remember(playlistIds) {
        playlistIds.filter { it.isNotBlank() }.distinct().sorted()
    }
    var contexts by remember(ids) { mutableStateOf<Map<String, ChannelLogoContext>>(emptyMap()) }
    LaunchedEffect(ids, epgRevision, playlistRevision) {
        contexts = withContext(Dispatchers.IO) {
            ids.associateWith { id ->
                val preference = runCatching {
                    AppModule.playlists.playlist(id)?.logoPreference
                }.getOrNull() ?: LogoPreference.PLAYLIST
                val epgLogos = runCatching { AppModule.epg.channelLogos(id) }
                    .getOrDefault(emptyMap())
                ChannelLogoContext(id, preference, epgLogos)
            }
        }
    }
    return contexts
}

/** Resolves logo candidates for a playlist that may not be in a loaded context map. */
fun Map<String, ChannelLogoContext>.resolveFor(
    playlistId: String?,
    playlistLogo: String?,
    guideKey: String?,
): List<String> {
    val context = playlistId?.let { this[it] } ?: ChannelLogoContext(playlistId)
    return context.resolve(playlistLogo, guideKey)
}
