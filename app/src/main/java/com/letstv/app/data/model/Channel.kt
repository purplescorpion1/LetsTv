package com.letstv.app.data.model

/**
 * One playable channel parsed out of an M3U entry.
 *
 * [headers] carries the VLC/Kodi request properties verbatim (`http-referrer`,
 * `http-origin`, `http-user-agent`, plus any `inputstream.adaptive.*` extra that is a header).
 * [manifestHeaders] and [streamHeaders] hold the two Kodi header bags separately so the player can
 * attach them to the manifest fetch and the segment requests respectively.
 * [manifestType] / [licenseType] / [licenseKey] / [licenseUrl] hold the adaptive-streaming
 * properties (from `#KODIPROP` lines or `#EXTINF` attributes) so
 * [com.letstv.app.data.player.PlayerFactory] can route them.
 */
data class Channel(
    val id: String,
    val playlistId: String,
    val name: String,
    val url: String,
    val logoUrl: String? = null,
    val groupTitle: String? = null,
    val tvgId: String? = null,
    val tvgName: String? = null,
    val channelNumber: Int = 0,
    val favorite: Boolean = false,
    val headers: Map<String, String> = emptyMap(),
    val manifestHeaders: Map<String, String> = emptyMap(),
    val streamHeaders: Map<String, String> = emptyMap(),
    val licenseHeaders: Map<String, String> = emptyMap(),
    val manifestType: String? = null,
    val licenseType: String? = null,
    val licenseKey: String? = null,
    val licenseUrl: String? = null,
    /**
     * Manually assigned EPG channel id (Android TV "Assign EPG"). When set it overrides [tvgId]
     * for guide lookups and survives playlist refreshes.
     */
    val epgOverride: String? = null,
) {
    /** Stable key for guide matching: a manual assignment wins, then tvg-id, then the display name. */
    val guideKey: String
        get() = epgOverride?.takeIf { it.isNotBlank() }
            ?: tvgId?.takeIf { it.isNotBlank() }
            ?: name.lowercase()
}
