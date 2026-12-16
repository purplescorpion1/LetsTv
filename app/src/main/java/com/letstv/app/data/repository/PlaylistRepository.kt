package com.letstv.app.data.repository

import com.letstv.app.data.local.AppStorage
import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.EpgSource
import com.letstv.app.data.model.Playlist
import com.letstv.app.data.model.PlaylistKind
import com.letstv.app.data.model.PlaylistOrder
import com.letstv.app.data.model.Program
import com.letstv.app.data.remote.M3uParser
import com.letstv.app.data.remote.PlaylistLoader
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

/**
 * Playlist lifecycle: add → fetch → parse → store; refresh replaces the channel set wholesale.
 * Everything is main-safe: network and parsing hop to Dispatchers.IO inside the loader.
 */
class PlaylistRepository(
    private val loader: PlaylistLoader,
    private val m3uParser: M3uParser,
    private val xtreamClient: XtreamClient? = null,
    private val epgRepository: EpgRepository? = null,
) {

    fun playlists(): List<Playlist> = AppStorage.loadPlaylists()

    fun playlist(id: String): Playlist? = AppStorage.loadPlaylists().firstOrNull { it.id == id }

    /**
     * Channels in the order this playlist asks for. `AS_PLAYLIST` keeps the parser's own order
     * (the order the entries first appear in the file); `ALPHABETICAL` sorts by display name.
     */
    fun channels(playlistId: String): List<Channel> {
        val stored = AppStorage.loadChannels(playlistId)
        return when (playlist(playlistId)?.channelOrder ?: PlaylistOrder.AS_PLAYLIST) {
            PlaylistOrder.ALPHABETICAL -> stored.sortedWith(
                compareBy<Channel> { it.name.lowercase() }.thenBy { it.channelNumber },
            )

            PlaylistOrder.AS_PLAYLIST -> stored
        }
    }

    /**
     * Group names for the filter chips. `AS_PLAYLIST` follows the order the first channel of each
     * group appears in the playlist file, independent of the current channel sort.
     */
    fun groups(playlistId: String): List<String> {
        val firstAppearance = AppStorage.loadChannels(playlistId)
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

    suspend fun refresh(playlistId: String): Int {
        val playlist = playlist(playlistId) ?: error("Playlist $playlistId not found")
        val channels = loadChannelsFor(playlist)
        val favourites = AppStorage.loadChannels(playlistId).filter { it.favorite }.map { it.id }.toSet()
        val merged = channels.map { if (it.id in favourites) it.copy(favorite = true) else it }
        AppStorage.saveChannels(playlistId, merged)
        AppStorage.upsertPlaylist(
            playlist.copy(channelCount = merged.size, updatedAt = System.currentTimeMillis()),
        )
        return merged.size
    }

    private suspend fun loadChannelsFor(playlist: Playlist): List<Channel> =
        if (playlist.isXtream) {
            (xtreamClient ?: error("Xtream support is not configured")).loadChannels(playlist)
        } else {
            loader.loadChannels(playlist, m3uParser)
        }

    private suspend fun attachXtreamEpg(playlist: Playlist) {
        val repository = epgRepository ?: return
        val server = playlist.xtreamServer ?: return
        val guideUrl = XtreamCodes.xmltvUrl(
            server,
            playlist.xtreamUsername.orEmpty(),
            playlist.xtreamPassword.orEmpty(),
        )
        try {
            repository.add(
                playlistId = playlist.id,
                name = "${playlist.name} EPG",
                url = guideUrl,
                isLocal = false,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // EpgRepository.add stores the source before downloading, so the guide stays linked
            // with lastError set and autoRefreshIfNeeded retries it when the playlist is opened.
        }
    }

    fun rename(playlist: Playlist, newName: String) {
        AppStorage.upsertPlaylist(playlist.copy(name = newName.trim().ifBlank { playlist.name }))
    }

    fun changeUrl(playlist: Playlist, newUrl: String) {
        require(!playlist.isXtream) { "Xtream playlists use the Xtream account editor" }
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
        AppStorage.upsertPlaylist(playlist.copy(groupOrder = order))
    }

    fun setChannelOrder(playlistId: String, order: PlaylistOrder) {
        val playlist = playlist(playlistId) ?: return
        AppStorage.upsertPlaylist(playlist.copy(channelOrder = order))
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
        AppStorage.upsertPlaylist(playlist.copy(passwordSalt = null, passwordHash = null))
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
        val segment = trimmed.trimEnd('/').substringAfterLast('/').substringBeforeLast('.')
        val cleaned = segment.replace('_', ' ').replace('-', ' ').replace('+', ' ').trim()
        if (cleaned.isEmpty() || cleaned.contains("://", ignoreCase = false)) return "Playlist"
        return cleaned.replaceFirstChar { it.uppercase() }
    }
}

internal const val EPG_AUTO_REFRESH_INTERVAL_MS = 24L * 60L * 60L * 1_000L
internal const val EPG_AUTO_REFRESH_WINDOW_MS = 6L * 60L * 60L * 1_000L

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

    fun sourcesToRefresh(
        sources: List<EpgSource>,
        channels: List<Channel>,
        guideWindow: Map<String, List<Program>>,
        now: Long,
        hasStoredPrograms: (String) -> Boolean,
    ): List<EpgSource> {
        if (sources.isEmpty()) return emptyList()
        if (channels.isNotEmpty() && !hasAnyChannelEpgData(channels, guideWindow, now)) {
            return sources
        }
        return sources.filter { isStaleOrEmpty(it, now, hasStoredPrograms(it.id)) }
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
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshLock = Any()
    private val inFlightRefreshes = HashMap<String, Deferred<EpgSource>>()

    private val _guideRevision = MutableStateFlow(0L)
    val guideRevision: StateFlow<Long> = _guideRevision.asStateFlow()

    private val _refreshingSourceIds = MutableStateFlow<Set<String>>(emptySet())
    val refreshingSourceIds: StateFlow<Set<String>> = _refreshingSourceIds.asStateFlow()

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
        _guideRevision.update { it + 1 }
        return refresh(source)
    }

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

    private suspend fun runRefresh(source: EpgSource): EpgSource {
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
            val latest = AppStorage.loadEpgSources().firstOrNull { it.id == source.id }
            if (latest == null) {
                AppStorage.deletePrograms(source.id)
                return source
            }
            val updated = latest.copy(
                lastRefresh = clock(),
                programCount = count,
                lastError = null,
            )
            AppStorage.upsertEpgSource(updated)
            updated
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            AppStorage.finishProgramIndex(source.id)
            val latest = AppStorage.loadEpgSources().firstOrNull { it.id == source.id }
            if (latest != null) {
                val failed = latest.copy(lastError = e.message ?: "EPG refresh failed")
                AppStorage.upsertEpgSource(failed)
            }
            throw e
        } finally {
            synchronized(refreshLock) {
                inFlightRefreshes.remove(source.id)
            }
            _refreshingSourceIds.update { it - source.id }
            _guideRevision.update { it + 1 }
        }
    }

    /**
     * Automatically refreshes any EPG linked to [playlistId] (including shared guides) if no
     * channel currently has EPG data or if the source has not been refreshed within 24 hours.
     */
    fun autoRefreshIfNeeded(playlistId: String): Job = scope.launch {
        val sources = sources(playlistId)
        if (sources.isEmpty()) return@launch
        val now = clock()
        val channels = AppStorage.loadChannels(playlistId)
        val currentGuide = AppStorage.loadGuideWindow(
            playlistId,
            now,
            now + EPG_AUTO_REFRESH_WINDOW_MS,
        )
        val toRefresh = EpgRefreshPolicy.sourcesToRefresh(
            sources = sources,
            channels = channels,
            guideWindow = currentGuide,
            now = now,
            hasStoredPrograms = AppStorage::hasPrograms,
        )
        toRefresh.forEach { source ->
            runCatching { refresh(source) }
        }
    }

    /** Shows an existing guide in another playlist; nothing is downloaded again. */
    fun attach(sourceId: String, playlistId: String) {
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
        _guideRevision.update { it + 1 }
    }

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
