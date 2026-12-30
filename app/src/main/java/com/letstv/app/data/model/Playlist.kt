package com.letstv.app.data.model

/** How a playlist presents its groups: sorted, or in the order the playlist mentions them. */
enum class PlaylistOrder {
    ALPHABETICAL,
    AS_PLAYLIST,
}

/** Which logo source a playlist prefers; the other source is the automatic fallback. */
enum class LogoPreference {
    PLAYLIST,
    EPG,
}

/** Global ordering of the playlist library (Android TV Playlist settings → Playlist Order). */
enum class PlaylistLibraryOrder {
    ALPHABETICAL,
    MANUAL,
}

/**
 * Applies the persisted library ordering to the stored playlists:
 *  - [PlaylistLibraryOrder.ALPHABETICAL]: name A→Z (case-insensitive), then creation time and id;
 *  - [PlaylistLibraryOrder.MANUAL]: follow [manualOrder]; playlists missing from that list keep
 *    their creation order and land at the bottom, so new playlists append below existing ones.
 */
fun orderPlaylists(
    stored: List<Playlist>,
    mode: PlaylistLibraryOrder,
    manualOrder: List<String>,
): List<Playlist> = when (mode) {
    PlaylistLibraryOrder.ALPHABETICAL -> stored.sortedWith(
        compareBy<Playlist> { it.name.lowercase() }
            .thenBy { it.createdAt }
            .thenBy { it.id },
    )

    PlaylistLibraryOrder.MANUAL -> {
        val position = HashMap<String, Int>(manualOrder.size)
        manualOrder.forEachIndexed { index, id -> if (id !in position) position[id] = index }
        stored.sortedWith(
            compareBy<Playlist> { position[it.id] ?: Int.MAX_VALUE }
                .thenBy { it.createdAt }
                .thenBy { it.id },
        )
    }
}

/**
 * Where the channel list comes from: a static M3U/M3U8 source, an Xtream Codes account, or a
 * Stalker / Ministra portal authenticated by MAC address.
 */
enum class PlaylistKind {
    M3U,
    XTREAM,
    STALKER,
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
 * For [PlaylistKind.STALKER], [url] is the portal root and [stalkerServer] / [stalkerMac] carry the
 * identity the portal authorises. [stalkerUsername] / [stalkerPassword] are only used by portals
 * that also take an account login; [stalkerDeviceId] / [stalkerDeviceId2] / [stalkerSerial] are
 * optional overrides — when blank they are derived from the MAC address, which is what a MAG box
 * reports. [stalkerEpg] switches the portal's own guide on: Stalker portals publish programmes
 * through `get_epg_info`, not an XMLTV file.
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
    val stalkerServer: String? = null,
    val stalkerMac: String? = null,
    val stalkerUsername: String? = null,
    val stalkerPassword: String? = null,
    val stalkerDeviceId: String? = null,
    val stalkerDeviceId2: String? = null,
    val stalkerSerial: String? = null,
    val stalkerEpg: Boolean = true,
    /**
     * Per-group channel order overrides set from the TV group list. The map key is a real group
     * title, or the synthetic keys [GROUP_ALL] / [GROUP_FAVORITES]; a missing key follows
     * [channelOrder]. Changing [channelOrder] clears every override so each group follows the
     * playlist setting.
     */
    val groupChannelOrder: Map<String, String> = emptyMap(),
    /**
     * Group titles hidden from the mobile channel list (long-press on a group chip, or from
     * Playlist settings → Hide/unhide groups). Stored on the playlist so refreshes keep them.
     */
    val hiddenGroups: Set<String> = emptySet(),
    /**
     * Preferred channel-logo source (Playlist settings → Prefer Logos From). The other source is
     * used automatically when the preferred logo is missing or fails to load.
     */
    val logoPreference: LogoPreference = LogoPreference.PLAYLIST,
) {
    val isPasswordProtected: Boolean get() = !passwordHash.isNullOrBlank()
    val isXtream: Boolean get() = kind == PlaylistKind.XTREAM
    val isStalker: Boolean get() = kind == PlaylistKind.STALKER

    companion object {
        const val GROUP_ALL = "__all__"
        const val GROUP_FAVORITES = "__fav__"
        const val FAVORITES_LABEL = "Favorites"
    }
}
