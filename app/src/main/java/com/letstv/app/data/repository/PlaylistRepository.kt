package com.letstv.app.data.repository

import com.letstv.app.data.local.AppStorage
import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.EpgKind
import com.letstv.app.data.model.EpgSource
import com.letstv.app.data.model.LogoPreference
import com.letstv.app.data.model.Playlist
import com.letstv.app.data.model.PlaylistKind
import com.letstv.app.data.model.PlaylistLibraryOrder
import com.letstv.app.data.model.PlaylistOrder
import com.letstv.app.data.model.Program
import com.letstv.app.data.remote.M3uParser
import com.letstv.app.data.remote.PlaylistLoader
import com.letstv.app.data.remote.StalkerClient
import com.letstv.app.data.remote.StalkerException
import com.letstv.app.data.remote.StalkerPortal
import com.letstv.app.data.remote.XmltvParser
import com.letstv.app.data.remote.XtreamClient
import com.letstv.app.data.remote.XtreamCodes
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Playlist lifecycle: add → fetch → parse → store; refresh replaces the channel set wholesale.
 * Everything is main-safe: network and parsing hop to Dispatchers.IO inside the loader.
 */
class PlaylistRepository(
    private val loader: PlaylistLoader,
    private val m3uParser: M3uParser,
    private val xtreamClient: XtreamClient? = null,
    private val stalkerClient: StalkerClient? = null,
    private val epgRepository: EpgRepository? = null,
) {

    private val _preferencesRevision = MutableStateFlow(0L)

    /** Bumps whenever a display preference (logo source, library order) changes. */
    val preferencesRevision: StateFlow<Long> = _preferencesRevision.asStateFlow()

    fun playlists(): List<Playlist> = AppStorage.loadPlaylists()

    fun playlist(id: String): Playlist? = AppStorage.loadPlaylists().firstOrNull { it.id == id }

    /** Raw stored channels for [playlistId] in the order the playlist lists them. */
    fun storedChannels(playlistId: String): List<Channel> = AppStorage.loadChannels(playlistId)

    /**
     * Channels in the order this playlist asks for. `AS_PLAYLIST` keeps the parser's own order
     * (the order the entries first appear in the file); `ALPHABETICAL` sorts by display name.
     */
    fun channels(playlistId: String): List<Channel> =
        orderedChannels(playlistId, AppStorage.loadChannels(playlistId))

    /** Orders an already-loaded channel list by the playlist's own channel sort. */
    fun orderedChannels(playlistId: String, stored: List<Channel>): List<Channel> =
        when (playlist(playlistId)?.channelOrder ?: PlaylistOrder.AS_PLAYLIST) {
            PlaylistOrder.ALPHABETICAL -> stored.sortedWith(
                compareBy<Channel> { it.name.lowercase() }.thenBy { it.channelNumber },
            )

            PlaylistOrder.AS_PLAYLIST -> stored
        }

    /**
     * Channels for one TV group: null / [Playlist.GROUP_ALL] is every channel, [Playlist.GROUP_FAVORITES]
     * is the favourites group, anything else matches [Channel.groupTitle]. The channel order is
     * the group's own override when one exists, otherwise the playlist's [Playlist.channelOrder].
     */
    fun channelsInGroup(playlistId: String, groupKey: String?): List<Channel> =
        filterGroupChannels(playlistId, AppStorage.loadChannels(playlistId), groupKey)

    /** Filters an already-loaded channel list to [groupKey] and applies that group's sort. */
    fun filterGroupChannels(
        playlistId: String,
        stored: List<Channel>,
        groupKey: String?,
    ): List<Channel> {
        val filtered = when (groupKey) {
            null, Playlist.GROUP_ALL -> stored
            Playlist.GROUP_FAVORITES -> stored.filter { it.favorite }
            else -> stored.filter { it.groupTitle == groupKey }
        }
        val playlist = playlist(playlistId)
        val order = effectiveChannelOrder(playlist, groupKey ?: Playlist.GROUP_ALL)
        return when (order) {
            PlaylistOrder.ALPHABETICAL -> filtered.sortedWith(
                compareBy<Channel> { it.name.lowercase() }.thenBy { it.channelNumber },
            )

            PlaylistOrder.AS_PLAYLIST -> filtered
        }
    }

    /** The order a group currently follows, or null when it inherits the playlist default. */
    fun groupOrderOverride(playlistId: String, groupKey: String): PlaylistOrder? {
        val raw = playlist(playlistId)?.groupChannelOrder?.get(groupKey) ?: return null
        return PlaylistOrder.entries.firstOrNull { it.name == raw }
    }

    private fun effectiveChannelOrder(playlist: Playlist?, groupKey: String): PlaylistOrder {
        val override = playlist?.groupChannelOrder?.get(groupKey)
        val parsed = PlaylistOrder.entries.firstOrNull { it.name == override }
        return parsed ?: playlist?.channelOrder ?: PlaylistOrder.AS_PLAYLIST
    }

    /**
     * Group names for the filter chips. `AS_PLAYLIST` follows the order the first channel of each
     * group appears in the playlist file, independent of the current channel sort.
     */
    fun groups(playlistId: String): List<String> =
        groupsFromChannels(playlistId, AppStorage.loadChannels(playlistId))

    /** Group names from an already-loaded channel list. */
    fun groupsFromChannels(playlistId: String, stored: List<Channel>): List<String> {
        val firstAppearance = stored
            .mapNotNull { it.groupTitle?.takeIf(String::isNotBlank) }
            .distinct()
        return when (playlist(playlistId)?.groupOrder ?: PlaylistOrder.ALPHABETICAL) {
            PlaylistOrder.ALPHABETICAL -> firstAppearance.sorted()
            PlaylistOrder.AS_PLAYLIST -> firstAppearance
        }
    }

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
        val channels = loadChannelsFor(playlist)
        AppStorage.saveChannels(playlist.id, channels)
        val saved = playlist.copy(channelCount = channels.size, updatedAt = System.currentTimeMillis())
        AppStorage.upsertPlaylist(saved)
        return saved
    }

    /**
     * Adds an Xtream Codes account as a playlist: authenticates, fetches live categories and live
     * streams, stores the channels, then creates and refreshes an XMLTV guide locked to this
     * playlist. If the guide download fails, the source stays attached with its error recorded so
     * the next auto-refresh can retry; the channels themselves are already saved.
     */
    suspend fun addXtream(
        name: String,
        serverAddress: String,
        username: String,
        password: String,
    ): Playlist {
        val server = XtreamCodes.normalizeServer(serverAddress)
        val user = username.trim()
        val pass = password.trim()
        require(user.isNotEmpty()) { "Enter the Xtream username" }
        require(pass.isNotEmpty()) { "Enter the Xtream password" }
        val client = xtreamClient ?: error("Xtream support is not configured")
        val playlist = Playlist(
            id = UUID.randomUUID().toString(),
            name = name.trim().ifBlank { XtreamCodes.derivedName(server) },
            url = server,
            kind = PlaylistKind.XTREAM,
            xtreamServer = server,
            xtreamUsername = user,
            xtreamPassword = pass,
        )
        val channels = client.loadChannels(playlist)
        AppStorage.saveChannels(playlist.id, channels)
        val saved = playlist.copy(channelCount = channels.size, updatedAt = System.currentTimeMillis())
        AppStorage.upsertPlaylist(saved)
        attachXtreamEpg(saved)
        return saved
    }

    /** Updates the Xtream login and keeps the linked Xtream guide URL in step with it. */
    fun changeXtream(playlist: Playlist, serverAddress: String, username: String, password: String) {
        require(playlist.isXtream) { "Not an Xtream playlist" }
        val server = XtreamCodes.normalizeServer(serverAddress)
        val user = username.trim()
        val pass = password.trim()
        require(user.isNotEmpty()) { "Enter the Xtream username" }
        require(pass.isNotEmpty()) { "Enter the Xtream password" }
        val oldServer = playlist.xtreamServer ?: playlist.url
        val oldEpgUrl = XtreamCodes.xmltvUrl(
            oldServer,
            playlist.xtreamUsername.orEmpty(),
            playlist.xtreamPassword.orEmpty(),
        )
        val updated = playlist.copy(
            url = server,
            xtreamServer = server,
            xtreamUsername = user,
            xtreamPassword = pass,
        )
        AppStorage.upsertPlaylist(updated)
        val repository = epgRepository ?: return
        val newEpgUrl = XtreamCodes.xmltvUrl(server, user, pass)
        repository.allSources()
            .filter { it.isLinkedTo(playlist.id) && it.url == oldEpgUrl }
            .forEach { source ->
                runCatching { repository.changeUrl(source, newEpgUrl) }
            }
    }

    /**
     * Adds a Stalker / Ministra portal as a playlist. Only the portal address and the MAC address
     * are required; the serial and device ids are what a MAG box was provisioned with, so blank
     * fields fall back to the values derived from the MAC. When [includeEpg] is set the portal's own
     * guide is created and refreshed, because Stalker publishes programmes over `get_epg_info`
     * instead of an XMLTV file.
     */
    suspend fun addStalker(
        name: String,
        portal: String,
        mac: String,
        username: String = "",
        password: String = "",
        deviceId: String = "",
        deviceId2: String = "",
        serial: String = "",
        includeEpg: Boolean = true,
    ): Playlist {
        val root = StalkerPortal.normalizePortal(portal)
        val normalizedMac = StalkerPortal.normalizeMac(mac)
        val client = stalkerClient ?: error("Stalker support is not configured")
        val playlist = Playlist(
            id = UUID.randomUUID().toString(),
            name = name.trim().ifBlank { StalkerPortal.derivedName(root) },
            url = root,
            kind = PlaylistKind.STALKER,
            stalkerServer = root,
            stalkerMac = normalizedMac,
            stalkerUsername = username.trim().takeIf { it.isNotEmpty() },
            stalkerPassword = password.trim().takeIf { it.isNotEmpty() },
            stalkerDeviceId = deviceId.trim().takeIf { it.isNotEmpty() },
            stalkerDeviceId2 = deviceId2.trim().takeIf { it.isNotEmpty() },
            stalkerSerial = serial.trim().takeIf { it.isNotEmpty() },
            stalkerEpg = includeEpg,
        )
        val channels = client.loadChannels(playlist)
        AppStorage.saveChannels(playlist.id, channels)
        val saved = playlist.copy(channelCount = channels.size, updatedAt = System.currentTimeMillis())
        AppStorage.upsertPlaylist(saved)
        if (includeEpg) attachStalkerEpg(saved)
        return saved
    }

    /**
     * Updates the portal identity. A portal guide is read through that identity, so when the guide
     * is switched on the old source is replaced and rebuilt; when it is switched off the source and
     * its programmes are removed. Channels are reloaded by the normal refresh action.
     */
    suspend fun changeStalker(
        playlist: Playlist,
        portal: String,
        mac: String,
        username: String = "",
        password: String = "",
        deviceId: String = "",
        deviceId2: String = "",
        serial: String = "",
        includeEpg: Boolean = true,
    ): Playlist {
        require(playlist.isStalker) { "Not a Stalker playlist" }
        val root = StalkerPortal.normalizePortal(portal)
        val normalizedMac = StalkerPortal.normalizeMac(mac)
        val updated = playlist.copy(
            url = root,
            stalkerServer = root,
            stalkerMac = normalizedMac,
            stalkerUsername = username.trim().takeIf { it.isNotEmpty() },
            stalkerPassword = password.trim().takeIf { it.isNotEmpty() },
            stalkerDeviceId = deviceId.trim().takeIf { it.isNotEmpty() },
            stalkerDeviceId2 = deviceId2.trim().takeIf { it.isNotEmpty() },
            stalkerSerial = serial.trim().takeIf { it.isNotEmpty() },
            stalkerEpg = includeEpg,
        )
        AppStorage.upsertPlaylist(updated)
        val repository = epgRepository ?: return updated
        val existing = repository.sources(playlist.id).filter { it.isStalker }
        if (!includeEpg) {
            existing.forEach { repository.delete(it) }
            return updated
        }
        val identityChanged = updated.stalkerServer != playlist.stalkerServer ||
            updated.stalkerMac != playlist.stalkerMac ||
            updated.stalkerUsername != playlist.stalkerUsername ||
            updated.stalkerPassword != playlist.stalkerPassword ||
            updated.stalkerDeviceId != playlist.stalkerDeviceId ||
            updated.stalkerDeviceId2 != playlist.stalkerDeviceId2 ||
            updated.stalkerSerial != playlist.stalkerSerial
        // Only a changed identity makes the stored guide wrong; re-saving the same portal keeps
        // the programmes already downloaded.
        if (!identityChanged && existing.isNotEmpty()) return updated
        existing.forEach { repository.delete(it) }
        attachStalkerEpg(updated)
        return updated
    }

    /**
     * Turns a stored channel into something the player can open. Portal channels carry a middleware
     * command instead of a URL, so they are resolved through `create_link` with a fresh session
     * token; every other playlist kind already stores a playable URL.
     */
    suspend fun prepareChannel(playlistId: String, channel: Channel): Channel {
        val playlist = playlist(playlistId) ?: return channel
        if (!playlist.isStalker) return channel
        return (stalkerClient ?: error("Stalker support is not configured"))
            .prepareChannel(playlist, channel)
    }

    suspend fun refresh(playlistId: String): Int {
        val playlist = playlist(playlistId) ?: error("Playlist $playlistId not found")
        val channels = loadChannelsFor(playlist)
        val previous = AppStorage.loadChannels(playlistId)
        val favourites = previous.filter { it.favorite }.map { it.id }.toSet()
        val epgOverrides = previous.mapNotNull { channel ->
            channel.epgOverride?.takeIf { it.isNotBlank() }?.let { channel.id to it }
        }.toMap()
        val merged = channels.map { channel ->
            channel.copy(
                favorite = channel.id in favourites,
                epgOverride = epgOverrides[channel.id] ?: channel.epgOverride,
            )
        }
        AppStorage.saveChannels(playlistId, merged)
        AppStorage.upsertPlaylist(
            playlist.copy(channelCount = merged.size, updatedAt = System.currentTimeMillis()),
            logoNeutral = true,
        )
        return merged.size
    }

    private suspend fun loadChannelsFor(playlist: Playlist): List<Channel> =
        when (playlist.kind) {
            PlaylistKind.XTREAM ->
                (xtreamClient ?: error("Xtream support is not configured")).loadChannels(playlist)

            PlaylistKind.STALKER ->
                (stalkerClient ?: error("Stalker support is not configured")).loadChannels(playlist)

            PlaylistKind.M3U -> loader.loadChannels(playlist, m3uParser)
        }

    private fun attachXtreamEpg(playlist: Playlist) {
        val repository = epgRepository ?: return
        val server = playlist.xtreamServer ?: return
        val guideUrl = XtreamCodes.xmltvUrl(
            server,
            playlist.xtreamUsername.orEmpty(),
            playlist.xtreamPassword.orEmpty(),
        )
        // Registers the guide source and downloads it in the background: adding an account must
        // not wait on a full XMLTV download. A failure is stored on the source as lastError.
        runCatching {
            repository.addDeferred(
                playlistId = playlist.id,
                name = "${playlist.name} EPG",
                url = guideUrl,
                isLocal = false,
            )
        }
    }

    private fun attachStalkerEpg(playlist: Playlist) {
        val repository = epgRepository ?: return
        val root = playlist.stalkerServer ?: return
        // The portal guide is fetched asynchronously; a portal that serves no guide keeps a
        // visible source with lastError set instead of delaying the playlist add.
        runCatching {
            repository.addStalkerDeferred(
                playlistId = playlist.id,
                name = "${playlist.name} EPG",
                portalLabel = root,
            )
        }
    }

    fun rename(playlist: Playlist, newName: String) {
        AppStorage.upsertPlaylist(
            playlist.copy(name = newName.trim().ifBlank { playlist.name }),
            logoNeutral = true,
        )
    }

    fun changeUrl(playlist: Playlist, newUrl: String) {
        require(!playlist.isXtream) { "Xtream playlists use the Xtream account editor" }
        require(!playlist.isStalker) { "Stalker playlists use the portal account editor" }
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

    // ------------------------------------------------------- display preferences

    fun setGroupOrder(playlistId: String, order: PlaylistOrder) {
        val playlist = playlist(playlistId) ?: return
        AppStorage.upsertPlaylist(playlist.copy(groupOrder = order), logoNeutral = true)
    }

    fun setChannelOrder(playlistId: String, order: PlaylistOrder) {
        val playlist = playlist(playlistId) ?: return
        // Choosing the playlist-wide order makes every group follow it; group overrides are
        // stashed only when the user picks a different order on an individual group later.
        AppStorage.upsertPlaylist(
            playlist.copy(channelOrder = order, groupChannelOrder = emptyMap()),
            logoNeutral = true,
        )
    }

    /** Sets or clears a per-group channel order override (null clears it). */
    fun setGroupChannelOrder(playlistId: String, groupKey: String, order: PlaylistOrder?) {
        val playlist = playlist(playlistId) ?: return
        val next = playlist.groupChannelOrder.toMutableMap()
        if (order == null) next.remove(groupKey) else next[groupKey] = order.name
        AppStorage.upsertPlaylist(playlist.copy(groupChannelOrder = next), logoNeutral = true)
    }

    /** Group titles currently hidden from the channel lists (mobile and Android TV). */
    fun hiddenGroups(playlistId: String): Set<String> =
        playlist(playlistId)?.hiddenGroups.orEmpty()

    /** Hides or restores one group. Stored on the playlist so restarts and refreshes keep it. */
    fun setGroupHidden(playlistId: String, group: String, hidden: Boolean) {
        val playlist = playlist(playlistId) ?: return
        val next = if (hidden) playlist.hiddenGroups + group else playlist.hiddenGroups - group
        if (next == playlist.hiddenGroups) return
        AppStorage.upsertPlaylist(playlist.copy(hiddenGroups = next), logoNeutral = true)
    }

    /** Preferred channel-logo source for this playlist (Playlist vs EPG, with fallback). */
    fun setLogoPreference(playlistId: String, preference: LogoPreference) {
        val playlist = playlist(playlistId) ?: return
        if (playlist.logoPreference == preference) return
        AppStorage.upsertPlaylist(playlist.copy(logoPreference = preference))
        _preferencesRevision.update { it + 1 }
    }

    // ------------------------------------------------------------ library order

    /** Global playlist ordering chosen in the Android TV Playlist settings panel. */
    fun playlistLibraryOrder(): PlaylistLibraryOrder = AppStorage.loadPlaylistLibraryOrder()

    fun setPlaylistLibraryOrder(mode: PlaylistLibraryOrder) {
        AppStorage.setPlaylistLibraryOrder(mode)
        _preferencesRevision.update { it + 1 }
    }

    /** Commits a manual playlist arrangement and switches the library to manual order. */
    fun saveManualPlaylistOrder(ids: List<String>) {
        AppStorage.saveManualPlaylistOrder(ids)
        _preferencesRevision.update { it + 1 }
    }

    /**
     * Assigns (or clears, with null) the EPG channel id this playlist channel reads its guide from.
     * The override is stored on the channel and survives a playlist refresh.
     */
    fun setEpgOverride(playlistId: String, channelId: String, epgChannelId: String?): Channel? {
        val all = AppStorage.loadChannels(playlistId)
        val value = epgChannelId?.trim()?.takeIf { it.isNotEmpty() }
        var updated: Channel? = null
        val next = all.map { channel ->
            if (channel.id == channelId) channel.copy(epgOverride = value).also { updated = it }
            else channel
        }
        if (updated != null) AppStorage.saveChannels(playlistId, next)
        return updated
    }

    // --------------------------------------------------------------- password

    fun hasPassword(playlistId: String): Boolean =
        playlist(playlistId)?.isPasswordProtected == true

    /** Verifies a typed password against the stored salted hash. Never exposes the password. */
    fun verifyPassword(playlistId: String, password: String): Boolean {
        val playlist = playlist(playlistId) ?: return false
        return verifyPassword(playlist, password)
    }

    /** Sets or replaces the password. Only the salt and hash are stored. */
    fun setPassword(playlistId: String, password: String): Boolean {
        if (password.isEmpty()) return false
        val playlist = playlist(playlistId) ?: return false
        val stored = PlaylistPassword.hash(password)
        AppStorage.upsertPlaylist(
            playlist.copy(passwordSalt = stored.salt, passwordHash = stored.hash),
            logoNeutral = true,
        )
        return true
    }

    /** Require the current password before accepting a new one. */
    fun changePassword(playlistId: String, currentPassword: String, newPassword: String): Boolean {
        val playlist = playlist(playlistId) ?: return false
        if (!verifyPassword(playlist, currentPassword)) return false
        return setPassword(playlistId, newPassword)
    }

    /** Removes password protection; the current password must match first. */
    fun removePassword(playlistId: String, currentPassword: String): Boolean {
        val playlist = playlist(playlistId) ?: return false
        if (!verifyPassword(playlist, currentPassword)) return false
        AppStorage.upsertPlaylist(
            playlist.copy(passwordSalt = null, passwordHash = null),
            logoNeutral = true,
        )
        return true
    }

    private fun verifyPassword(playlist: Playlist, password: String): Boolean {
        val salt = playlist.passwordSalt ?: return false
        val hash = playlist.passwordHash ?: return false
        return PlaylistPassword.verify(password, salt, hash)
    }

    fun setFavorite(playlistId: String, channelId: String, favorite: Boolean) =
        AppStorage.setFavorite(playlistId, channelId, favorite)

    /**
     * A blank name field is the common case when someone pastes a link and hits Add. Derive a
     * readable label from the URL's last path segment instead of storing the literal "Playlist".
     */
    private fun derivedName(url: String): String {
        val trimmed = url.trim().substringBefore('?').substringBefore('#')
        val rawSegment = trimmed.trimEnd('/').substringAfterLast('/')
        val segment = rawSegment.substringBeforeLast('.')
        val cleaned = segment.replace('_', ' ').replace('-', ' ').replace('+', ' ').trim()
        // Provider links end in endpoints (get.php, player_api.php, xmltv.php) or portal paths
        // like /c/, whose last segment makes a useless name ("Get", "c"). Use the host instead.
        if (cleaned.isEmpty() || cleaned.contains("://") || cleaned.lowercase() in ENDPOINT_LIKE_SEGMENTS) {
            val host = runCatching { java.net.URI(trimmed) }.getOrNull()
                ?.host
                ?.takeIf { it.isNotBlank() }
                ?: return "Playlist"
            return host.removePrefix("www.").replaceFirstChar { it.uppercase() }
        }
        return cleaned.replaceFirstChar { it.uppercase() }
    }

    private companion object {
        val ENDPOINT_LIKE_SEGMENTS = setOf(
            "get", "get php", "player api", "player", "xmltv", "c", "portal", "stalker", "index",
        )
    }
}

internal const val EPG_AUTO_REFRESH_INTERVAL_MS = 24L * 60L * 60L * 1_000L
internal const val EPG_AUTO_REFRESH_WINDOW_MS = 6L * 60L * 60L * 1_000L
/** Automatic refreshes skip a source that failed less than this long ago; manual refresh ignores it. */
internal const val EPG_AUTO_REFRESH_RETRY_INTERVAL_MS = 15L * 60L * 1_000L

/**
 * Password hashing for per-playlist locks. A fresh 16-byte salt is drawn for every password and
 * PBKDF2-HMAC-SHA256 stretches it into a 256-bit hash; only `salt` and `hash` (Base64) reach disk,
 * so the original password can never be read back out of the playlist file.
 */
internal object PlaylistPassword {

    private const val ITERATIONS = 120_000
    private const val KEY_LENGTH_BITS = 256
    private const val SALT_BYTES = 16

    private val random = SecureRandom()

    data class Stored(val salt: String, val hash: String)

    fun hash(password: String): Stored {
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        return Stored(
            salt = Base64.getEncoder().encodeToString(salt),
            hash = Base64.getEncoder().encodeToString(derive(password, salt)),
        )
    }

    fun verify(password: String, salt: String, hash: String): Boolean {
        val saltBytes = runCatching { Base64.getDecoder().decode(salt) }.getOrNull() ?: return false
        val expected = runCatching { Base64.getDecoder().decode(hash) }.getOrNull() ?: return false
        if (saltBytes.isEmpty() || expected.isEmpty()) return false
        val actual = derive(password, saltBytes)
        return MessageDigest.isEqual(actual, expected)
    }

    private fun derive(password: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, ITERATIONS, KEY_LENGTH_BITS)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec)
            .encoded
    }
}

/**
 * Decides which linked EPG sources should refresh automatically when a playlist is opened:
 *  - if no channel in the playlist currently has guide data, every linked source (including shared
 *    guides) is refreshed;
 *  - otherwise, any source whose [EpgSource.lastRefresh] is missing or at least 24 hours old, or
 *    which has no stored programmes yet, is refreshed.
 */
internal object EpgRefreshPolicy {

    fun isStaleOrEmpty(
        source: EpgSource,
        now: Long,
        hasStoredPrograms: Boolean,
    ): Boolean {
        if (source.lastRefresh <= 0L) return true
        if (now - source.lastRefresh >= EPG_AUTO_REFRESH_INTERVAL_MS) return true
        if (source.programCount <= 0 || !hasStoredPrograms) return true
        return false
    }

    fun hasAnyChannelEpgData(
        channels: List<Channel>,
        guideWindow: Map<String, List<Program>>,
        now: Long,
    ): Boolean = channels.any { channel ->
        guideWindow[channel.guideKey]?.any { it.stop > now } == true
    }

    /**
     * True when the source's last refresh attempt failed recently, so automatic refreshes stay
     * quiet for [EPG_AUTO_REFRESH_RETRY_INTERVAL_MS] instead of hammering a dead or hung server
     * on every playlist open. A source that was never attempted (`lastAttempt == 0`) is not held.
     */
    fun isCoolingDownAfterFailure(source: EpgSource, now: Long): Boolean {
        if (source.lastError.isNullOrBlank()) return false
        if (source.lastAttempt <= 0L) return false
        return now - source.lastAttempt < EPG_AUTO_REFRESH_RETRY_INTERVAL_MS
    }

    fun sourcesToRefresh(
        sources: List<EpgSource>,
        channels: List<Channel>,
        guideWindow: Map<String, List<Program>>,
        now: Long,
        hasStoredPrograms: (String) -> Boolean,
    ): List<EpgSource> {
        if (sources.isEmpty()) return emptyList()
        val eligible = sources.filterNot { isCoolingDownAfterFailure(it, now) }
        if (eligible.isEmpty()) return emptyList()
        if (channels.isNotEmpty() && !hasAnyChannelEpgData(channels, guideWindow, now)) {
            return eligible
        }
        return eligible.filter { isStaleOrEmpty(it, now, hasStoredPrograms(it.id)) }
    }
}

/**
 * EPG lifecycle over one global guide library. A source can serve several playlists; refreshing it
 * replaces only its own programmes, so one dead provider cannot wipe anybody's guide and a shared
 * guide is downloaded once.
 */
class EpgRepository(
    private val loader: PlaylistLoader?,
    private val xmltvParser: XmltvParser,
    private val stalkerClient: StalkerClient? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshLock = Any()
    private val inFlightRefreshes = HashMap<String, Deferred<EpgSource>>()

    private val _guideRevision = MutableStateFlow(0L)
    val guideRevision: StateFlow<Long> = _guideRevision.asStateFlow()

    /**
     * Bumped whenever source records change without the guide content changing (a failed refresh
     * only writes `lastError`). Management screens re-read the source list on this signal so the
     * new error shows up while every guide cache/listener stays untouched.
     */
    private val _sourcesRevision = MutableStateFlow(0L)
    val sourcesRevision: StateFlow<Long> = _sourcesRevision.asStateFlow()

    private val _refreshingSourceIds = MutableStateFlow<Set<String>>(emptySet())
    val refreshingSourceIds: StateFlow<Set<String>> = _refreshingSourceIds.asStateFlow()

    fun sources(playlistId: String): List<EpgSource> = AppStorage.sourcesForPlaylist(playlistId)

    fun allSources(): List<EpgSource> = AppStorage.loadEpgSources().sortedBy { it.name.lowercase() }

    /** Sources in the library that this playlist is not showing yet. A portal guide belongs to the
     *  one playlist whose portal identity it reads through, so it is never offered for reuse. */
    fun attachableSources(playlistId: String): List<EpgSource> =
        allSources().filterNot { it.isLinkedTo(playlistId) || it.isStalker }

    suspend fun add(playlistId: String, name: String, url: String, isLocal: Boolean): EpgSource {
        val source = EpgSource(
            id = UUID.randomUUID().toString(),
            name = name.ifBlank { derivedGuideName(url) },
            url = url.trim(),
            playlistIds = listOf(playlistId),
            isLocal = isLocal,
        )
        AppStorage.upsertEpgSource(source)
        _guideRevision.update { it + 1 }
        return refresh(source)
    }

    /**
     * Registers a guide source and downloads it in the background, so callers that are adding a
     * playlist return as soon as the source is linked. Progress is visible through
     * [refreshingSourceIds]; a failure is recorded on the source as `lastError`.
     */
    fun addDeferred(playlistId: String, name: String, url: String, isLocal: Boolean): EpgSource {
        val source = EpgSource(
            id = UUID.randomUUID().toString(),
            name = name.ifBlank { derivedGuideName(url) },
            url = url.trim(),
            playlistIds = listOf(playlistId),
            isLocal = isLocal,
        )
        AppStorage.upsertEpgSource(source)
        _guideRevision.update { it + 1 }
        scope.launch { runCatching { refresh(source) } }
        return source
    }

    /**
     * Creates the guide a Stalker portal publishes over its own API. There is no XMLTV file to
     * fetch: [EpgSource.url] only names the portal for display, and every refresh reads programmes
     * through the portal session of [playlistId], so the source is bound to that one playlist.
     */
    suspend fun addStalker(playlistId: String, name: String, portalLabel: String): EpgSource {
        val source = EpgSource(
            id = UUID.randomUUID().toString(),
            name = name.ifBlank { "Portal guide" },
            url = portalLabel.trim(),
            playlistIds = listOf(playlistId),
            kind = EpgKind.STALKER,
        )
        AppStorage.upsertEpgSource(source)
        _guideRevision.update { it + 1 }
        return refresh(source)
    }

    /** Non-blocking variant of [addStalker]: links the portal guide and refreshes it in the background. */
    fun addStalkerDeferred(playlistId: String, name: String, portalLabel: String): EpgSource {
        val source = EpgSource(
            id = UUID.randomUUID().toString(),
            name = name.ifBlank { "Portal guide" },
            url = portalLabel.trim(),
            playlistIds = listOf(playlistId),
            kind = EpgKind.STALKER,
        )
        AppStorage.upsertEpgSource(source)
        _guideRevision.update { it + 1 }
        scope.launch { runCatching { refresh(source) } }
        return source
    }

    data class RefreshAllResult(
        val refreshed: Int,
        val failures: Int,
        val lastError: String?,
    )

    suspend fun refresh(source: EpgSource): EpgSource {
        val deferred = synchronized(refreshLock) {
            inFlightRefreshes[source.id] ?: scope.async {
                runRefresh(source)
            }.also { created ->
                inFlightRefreshes[source.id] = created
                _refreshingSourceIds.update { it + source.id }
            }
        }
        return deferred.await()
    }

    /** Refreshes every source in the guide library sequentially so huge XMLTV feeds do not contend. */
    suspend fun refreshAll(): RefreshAllResult {
        val all = withContext(Dispatchers.IO) { allSources() }
        var refreshed = 0
        var failures = 0
        var lastError: String? = null
        for (source in all) {
            try {
                refresh(source)
                refreshed++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures++
                lastError = e.message ?: "EPG refresh failed"
            }
        }
        return RefreshAllResult(
            refreshed = refreshed,
            failures = failures,
            lastError = lastError,
        )
    }

    private suspend fun runRefresh(source: EpgSource): EpgSource {
        var committed = false
        var guideChanged = false
        return try {
            var count = 0
            // Record when this attempt started before any network work, so automatic refreshes
            // can honour the post-failure cooldown even if the process dies mid-download.
            runCatching { AppStorage.updateEpgSourceAttempt(source.id, clock()) }
            // Every refresh stages rows in invisible generations and only replaces the committed
            // guide on success, so a failed/cancelled refresh never leaves a partial guide or
            // strips the previous one from browse.
            AppStorage.beginProgramRefresh(source.id)
            val onBatch: (List<Program>) -> Unit = { batch ->
                AppStorage.appendProgramsBatch(source.id, batch)
                count += batch.size
            }
            val channelLogos: Map<String, String>
            if (source.isStalker) {
                // The portal guide is read through the playlist's own portal session: same MAC,
                // same token, same headers as the channel list. No file, no XMLTV parser.
                val playlist = stalkerPlaylistFor(source)
                    ?: throw StalkerException(
                        "The playlist this portal guide belongs to was deleted.",
                    )
                val client = stalkerClient
                    ?: throw StalkerException("Stalker support is not configured")
                client.loadPrograms(playlist, source.id, StalkerClient.DEFAULT_EPG_HOURS, onBatch)
                channelLogos = emptyMap()
            } else {
                val activeLoader = loader
                    ?: throw StalkerException("Guide loader is not configured")
                val logos = LinkedHashMap<String, String>()
                val (minStopMs, maxStartMs) = AppStorage.retentionWindowBounds()
                activeLoader.loadPrograms(
                    source = source,
                    parser = xmltvParser,
                    onBatch = onBatch,
                    onChannelLogo = { channelId, logoUrl ->
                        if (channelId.isNotBlank() && logoUrl.isNotBlank()) {
                            logos[channelId] = logoUrl
                        }
                    },
                    minStopMs = minStopMs,
                    maxStartMs = maxStartMs,
                )
                channelLogos = logos
            }
            val latest = AppStorage.loadEpgSources().firstOrNull { it.id == source.id }
            if (latest == null) {
                AppStorage.abortProgramRefresh(source.id)
                return source
            }
            val updated = latest.copy(
                lastRefresh = clock(),
                lastAttempt = clock(),
                programCount = count,
                lastError = null,
            )
            val result = AppStorage.commitProgramRefreshResult(source.id, channelLogos, updated)
            committed = result.committed
            guideChanged = result.guideChanged
            if (committed) {
                updated.copy(programCount = AppStorage.storedProgramCount(source.id))
            } else {
                latest
            }
        } catch (e: Exception) {
            // Drop the partial stage; committed programmes and logos stay untouched.
            runCatching { AppStorage.abortProgramRefresh(source.id) }
            if (e is CancellationException) throw e
            // Source metadata records the error, but caches/guideRevision stay calm because the
            // guide data itself did not change.
            runCatching {
                AppStorage.updateEpgSourceError(source.id, e.message ?: "EPG refresh failed")
                _sourcesRevision.update { it + 1 }
            }
            throw e
        } finally {
            synchronized(refreshLock) {
                inFlightRefreshes.remove(source.id)
            }
            _refreshingSourceIds.update { it - source.id }
            if (guideChanged) {
                _guideRevision.update { it + 1 }
            }
            if (committed) {
                _sourcesRevision.update { it + 1 }
            }
        }
    }

    /**
     * Automatically refreshes any EPG linked to [playlistId] (including shared guides) if no
     * channel currently has EPG data or if the source has not been refreshed within 24 hours.
     */
    fun autoRefreshIfNeeded(
        playlistId: String,
        preloadedChannels: List<Channel>? = null,
        preloadedGuideWindow: Map<String, List<Program>>? = null,
    ): Job = scope.launch {
        val sources = sources(playlistId)
        if (sources.isEmpty()) return@launch
        val now = clock()
        val channels = preloadedChannels ?: AppStorage.loadChannels(playlistId)
        val currentGuide = preloadedGuideWindow ?: AppStorage.loadGuideWindow(
            playlistId = playlistId,
            from = now,
            to = now + EPG_AUTO_REFRESH_WINDOW_MS,
            channelIds = channels.mapTo(HashSet(channels.size)) { it.guideKey },
        )
        val toRefresh = EpgRefreshPolicy.sourcesToRefresh(
            sources = sources,
            channels = channels,
            guideWindow = currentGuide,
            now = now,
            hasStoredPrograms = AppStorage::hasPrograms,
        )
        toRefresh.forEach { source ->
            try {
                refresh(source)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Recorded on the source as lastError; the remaining sources still get their turn.
            }
        }
    }

    /** Shows an existing guide in another playlist; nothing is downloaded again. */
    fun attach(sourceId: String, playlistId: String) {
        val source = allSources().firstOrNull { it.id == sourceId } ?: return
        if (source.isStalker) return
        AppStorage.attachEpgSource(sourceId, playlistId)
        _guideRevision.update { it + 1 }
    }

    /** Removes the guide from one playlist, deleting it only when no playlist is left. */
    fun detach(sourceId: String, playlistId: String) {
        AppStorage.detachEpgSource(sourceId, playlistId)
        _guideRevision.update { it + 1 }
    }

    /**
     * Updates the single global source record. Every playlist linked to this EPG reads that same
     * record, so the new name is immediately visible everywhere the guide is attached.
     */
    fun rename(source: EpgSource, newName: String) {
        AppStorage.upsertEpgSource(source.copy(name = newName.trim().ifBlank { source.name }))
        _guideRevision.update { it + 1 }
    }

    /**
     * Updates the single global source record. Every playlist linked to this EPG uses this URL for
     * its next refresh, so a shared guide never keeps a different source URL per playlist.
     */
    fun changeUrl(source: EpgSource, newUrl: String) {
        require(!source.isStalker) {
            "A portal guide follows the portal address of its playlist; edit the playlist instead"
        }
        val trimmed = newUrl.trim()
        require(trimmed.isNotEmpty()) { "EPG source URL cannot be empty" }
        AppStorage.upsertEpgSource(
            source.copy(
                url = trimmed,
                isLocal = trimmed.isLocalSourceUri(),
            ),
        )
        _guideRevision.update { it + 1 }
    }

    fun delete(source: EpgSource) {
        AppStorage.deleteEpgSource(source.id)
        _guideRevision.update { it + 1 }
    }

    fun cancelActiveRefreshes() {
        scope.coroutineContext.cancelChildren()
        synchronized(refreshLock) {
            inFlightRefreshes.clear()
        }
        _refreshingSourceIds.value = emptySet()
    }

    fun notifyLibraryChanged() {
        AppStorage.notifyLibraryCleared()
        _guideRevision.update { it + 1 }
    }

    /**
     * EPG channel logos for [playlistId] (XMLTV `<channel><icon>`), keyed by guide channel id.
     * When several linked sources define the same channel the first linked source wins.
     */
    fun channelLogos(playlistId: String): Map<String, String> {
        val sources = AppStorage.sourcesForPlaylist(playlistId)
        if (sources.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        sources.forEach { source ->
            AppStorage.loadEpgChannelLogos(source.id).forEach { (channelId, logoUrl) ->
                if (channelId.isNotBlank() && logoUrl.isNotBlank()) out.putIfAbsent(channelId, logoUrl)
            }
        }
        return out
    }

    fun guide(playlistId: String, from: Long, to: Long): Map<String, List<Program>> =
        AppStorage.loadGuideWindow(playlistId, from, to)

    /**
     * Stored guide for [playlistId] inside [from, to), kept only for the given guide channel ids.
     * Lets the TV guide load a bounded window for the playlist's own channels even when the
     * linked EPG sources hold hundreds of thousands of programmes for other channels.
     */
    fun guideForChannels(
        playlistId: String,
        from: Long,
        to: Long,
        channelIds: Set<String>,
        isActive: () -> Boolean = { true },
    ): Map<String, List<Program>> =
        if (channelIds.isEmpty()) {
            emptyMap()
        } else {
            AppStorage.loadGuideWindow(playlistId, from, to, channelIds, isActive)
        }

    /** Whole stored guide for [playlistId], grouped by XMLTV channel id. */
    fun guideAll(playlistId: String): Map<String, List<Program>> =
        AppStorage.loadAllGuide(playlistId)

    private fun stalkerPlaylistFor(source: EpgSource): Playlist? =
        AppStorage.loadPlaylists().firstOrNull { it.id in source.playlistIds }

    private fun derivedGuideName(url: String): String {
        val segment = url.trim().substringBefore('?').trimEnd('/').substringAfterLast('/')
        val cleaned = segment.substringBeforeLast('.').replace('_', ' ').replace('-', ' ').trim()
        return if (cleaned.isEmpty() || cleaned.contains("://")) "Guide" else cleaned
    }
}

/** Drops channels whose group title is in [hiddenGroups]; ungrouped channels always stay. */
fun List<Channel>.filterOutHiddenGroups(hiddenGroups: Set<String>): List<Channel> =
    filter { channel -> channel.groupTitle?.let { it in hiddenGroups } != true }

private fun String.isLocalSourceUri(): Boolean =
    startsWith("content://", ignoreCase = true) || startsWith("file://", ignoreCase = true)
