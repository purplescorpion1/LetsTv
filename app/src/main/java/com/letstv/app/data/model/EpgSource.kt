package com.letstv.app.data.model

/**
 * One XMLTV file. Sources live in a single global library: [playlistIds] is the set of playlists
 * currently showing this guide, so the same source can be attached to several playlists without a
 * second download. A source with no playlist left is deleted together with its programmes.
 */
data class EpgSource(
    val id: String,
    val name: String,
    val url: String,
    val playlistIds: List<String> = emptyList(),
    val isLocal: Boolean = false,
    val lastRefresh: Long = 0L,
    val programCount: Int = 0,
    val lastError: String? = null,
) {
    fun isLinkedTo(playlistId: String): Boolean = playlistId in playlistIds
}
