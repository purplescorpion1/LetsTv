package com.letstv.app.data.model

/** How a playlist presents its groups: sorted, or in the order the playlist mentions them. */
enum class PlaylistOrder {
    ALPHABETICAL,
    AS_PLAYLIST,
}

/** Where the channel list comes from: a static M3U/M3U8 source, or an Xtream Codes account. */
enum class PlaylistKind {
    M3U,
    XTREAM,
}

/**
 * A single playlist the operator has added.
 *
 * For [PlaylistKind.M3U], [url] is either an http(s) URL or a content:// / file:// URI picked
 * through SAF. For [PlaylistKind.XTREAM], [url] is the normalized server root (never the
 * credentials) and [xtreamServer] / [xtreamUsername] / [xtreamPassword] hold the line login the
 * `player_api.php` calls need. Xtream passwords must be replayable to sign each request, so—unlike
 * the playlist access lock—they cannot be stored as a one-way hash.
 *
 * [epgUrl] is a convenience default; named EPG sources live in [EpgSource].
 *
 * [groupOrder] and [channelOrder] are per-playlist display preferences. The access password is
 * stored only as a salted PBKDF2 hash ([passwordSalt] + [passwordHash]), never as readable text.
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
    val kind: PlaylistKind = PlaylistKind.M3U,
    val xtreamServer: String? = null,
    val xtreamUsername: String? = null,
    val xtreamPassword: String? = null,
) {
    val isPasswordProtected: Boolean get() = !passwordHash.isNullOrBlank()
    val isXtream: Boolean get() = kind == PlaylistKind.XTREAM
}
