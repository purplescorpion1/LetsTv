package com.letstv.app.data.model

/**
 * How a guide source produces programmes.
 *
 * [XMLTV] is a file or URL streamed through the XMLTV parser. [STALKER] is the guide a Stalker /
 * Ministra portal serves over its own API (`get_epg_info`), so it has no file to download: it is
 * refreshed through the portal session of the playlist it is linked to.
 */
enum class EpgKind {
    XMLTV,
    STALKER,
}

/**
 * One guide. Sources live in a single global library: [playlistIds] is the set of playlists
 * currently showing this guide, so the same source can be attached to several playlists without a
 * second download. A source with no playlist left is deleted together with its programmes.
 *
 * A [EpgKind.STALKER] source is always linked to exactly one playlist — the portal identity it
 * reads through lives on that playlist — and [url] only names the portal for display.
 */
data class EpgSource(
    val id: String,
    val name: String,
    val url: String,
    val playlistIds: List<String> = emptyList(),
    val isLocal: Boolean = false,
    val lastRefresh: Long = 0L,
    /**
     * When the last refresh attempt started (successful or not). Used to throttle automatic
     * refreshes after a failure; `0` means no attempt was recorded yet.
     */
    val lastAttempt: Long = 0L,
    val programCount: Int = 0,
    val lastError: String? = null,
    val kind: EpgKind = EpgKind.XMLTV,
) {
    fun isLinkedTo(playlistId: String): Boolean = playlistId in playlistIds
    val isStalker: Boolean get() = kind == EpgKind.STALKER
}
