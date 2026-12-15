package com.letstv.app.data.model

/** How a playlist presents its groups: sorted, or in the order the playlist mentions them. */
enum class PlaylistOrder {
    ALPHABETICAL,
    AS_PLAYLIST,
}

/**
 * A single M3U/M3U8 playlist the operator has added.
 *
 * [url] is either an http(s) URL or a content:// / file:// URI picked through SAF.
 * [epgUrl] is a convenience default; named EPG sources live in [EpgSource].
 *
 * [groupOrder] and [channelOrder] are per-playlist display preferences. The password is stored
 * only as a salted PBKDF2 hash ([passwordSalt] + [passwordHash]), never as readable text.
 */
data class Playlist(
    val id: String,
    val name: String,
    val url: String,
    val isLocal: Boolean = false,
    val epgUrl: String? = null,
    val userAgent: String? = null,
    val referrer: String? = null,
    val channelCount: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = 0L,
    val groupOrder: PlaylistOrder = PlaylistOrder.ALPHABETICAL,
    val channelOrder: PlaylistOrder = PlaylistOrder.AS_PLAYLIST,
    val passwordSalt: String? = null,
    val passwordHash: String? = null,
) {
    val isPasswordProtected: Boolean get() = !passwordHash.isNullOrBlank()
}
