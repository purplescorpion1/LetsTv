package com.letstv.app.data.remote

import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.Playlist
import com.letstv.app.data.model.Program
import java.io.InputStream
import java.io.InputStreamReader
import java.io.StringReader
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Network side of a Stalker / Ministra portal. The transport stays [PlaylistLoader] (same timeouts,
 * redirects and gzip decoding as the rest of the app) while URL building and parsing live in
 * [StalkerPortal], so the whole orchestration stays testable over MockWebServer.
 *
 * One session per identity is kept in memory: a handshake plus `get_profile` is two round trips and
 * a portal starts refusing a client that re-handshakes for every channel, so the token is reused
 * until it is [SESSION_TTL_MS] old. A changed MAC, device id or serial starts a new session.
 */
class StalkerClient(
    private val fetch: suspend (url: String, headers: Map<String, String>) -> String,
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * Optional streaming transport for the bulk guide. Production uses [PlaylistLoader]'s
     * bounded stream so a multi-megabyte `get_epg_info` body is parsed on the fly instead of
     * being copied into a String; tests that only supply [fetch] exercise the same parser over
     * the fetched text.
     */
    private val openStream: (suspend (url: String, headers: Map<String, String>) -> InputStream)? = null,
) {

    constructor(loader: PlaylistLoader) : this(
        { url, headers -> loader.fetchText(url, headers) },
        System::currentTimeMillis,
        { url, headers ->
            withContext(Dispatchers.IO) {
                loader.openBoundedStream(url, headers, MAX_BULK_EPG_BYTES)
            }
        },
    )

    private class Session(
        val endpoint: String,
        val root: String,
        val identity: StalkerIdentity,
        val token: String,
        val random: String,
        val createdAt: Long,
    ) {
        fun headers(): Map<String, String> =
            StalkerPortal.baseHeaders(root, identity.mac, token)
    }

    private val sessions = HashMap<String, Session>()
    private val mutex = Mutex()

    // ---------------------------------------------------------------- channels

    suspend fun loadChannels(playlist: Playlist): List<Channel> {
        val session = sessionFor(playlist)
        val genres = loadGenres(session)
        val raw = loadPortalChannels(session)
        if (raw.isEmpty()) {
            throw StalkerParseException(
                "The portal returned no live channels for this MAC address. Check that the " +
                    "subscription is active and that the portal address points at the portal root.",
            )
        }
        return raw.mapIndexed { index, item ->
            Channel(
                id = StalkerPortal.stableId(playlist.id, item.id),
                playlistId = playlist.id,
                name = item.name.ifBlank { "Channel ${index + 1}" },
                url = StalkerPortal.channelUrl(item.cmd),
                logoUrl = StalkerPortal.logoUrl(session.root, item.logo),
                groupTitle = item.genreId?.let { genres[it] },
                tvgId = item.guideKey,
                tvgName = item.name,
                channelNumber = item.number?.takeIf { it > 0 } ?: (index + 1),
                // The live Bearer token is attached at play time by [prepareChannel]; storing it
                // here would only freeze an expiring value into the channel cache.
                headers = StalkerPortal.baseHeaders(session.root, session.identity.mac),
            )
        }
    }

    /**
     * Turns a stored channel into something the player can open: resolves a `localhost` command
     * through `create_link` and refreshes the portal headers with the current token.
     */
    suspend fun prepareChannel(playlist: Playlist, channel: Channel): Channel {
        val session = sessionFor(playlist)
        val url = if (StalkerPortal.isPlaceholder(channel.url)) {
            val cmd = StalkerPortal.cmdFromPlaceholder(channel.url)
            createLink(session, cmd)
        } else {
            channel.url
        }
        return channel.copy(url = url, headers = session.headers())
    }

    // ------------------------------------------------------------------- guide

    /**
     * Streams the portal guide into [onBatch]. The bulk `get_epg_info` route is asked first because
     * it covers every channel in one request; portals that do not implement it fall back to
     * `get_short_epg` per channel, bounded by [MAX_SHORT_EPG_CHANNELS] and [SHORT_EPG_CONCURRENCY]
     * so a 4000-channel portal cannot turn a guide refresh into a 4000-request crawl.
     */
    suspend fun loadPrograms(
        playlist: Playlist,
        epgSourceId: String,
        hours: Int = DEFAULT_EPG_HOURS,
        onBatch: (List<Program>) -> Unit,
    ): Int {
        val session = sessionFor(playlist)
        val portalChannels = loadPortalChannels(session)
        if (portalChannels.isEmpty()) {
            throw StalkerParseException("The portal returned no channels to load a guide for.")
        }
        val guideKeys = portalChannels.associate { it.id to it.guideKey }
        // Per-channel start-time dedupe with primitive storage: portals repeat slots across pages,
        // and a boxed Set<String> for hundreds of thousands of rows is tens of megabytes of churn.
        val seenByChannel = HashMap<String, LongHashSet>()
        var total = 0
        var batch = ArrayList<Program>(BATCH_SIZE)

        fun flush() {
            if (batch.isEmpty()) return
            onBatch(batch)
            batch = ArrayList(BATCH_SIZE)
        }

        fun accept(portalChannelId: String, item: StalkerProgramme): Boolean {
            val key = guideKeys[portalChannelId] ?: return false
            if (total >= MAX_TOTAL_PROGRAMMES) return false
            val seen = seenByChannel.getOrPut(key) { LongHashSet() }
            if (seen.size >= MAX_SLOTS_PER_CHANNEL) return false
            if (!seen.add(item.start)) return false
            batch.add(
                Program(
                    channelId = key,
                    epgSourceId = epgSourceId,
                    title = item.title,
                    description = item.description,
                    category = item.category,
                    start = item.start,
                    stop = item.stop,
                    icon = item.icon,
                ),
            )
            total++
            if (batch.size >= BATCH_SIZE) flush()
            return true
        }

        val url = StalkerPortal.epgInfoUrl(session.endpoint, hours)
        val headers = session.headers()
        var bulkProduced = 0
        var bulkError: Exception? = null
        try {
            val job = coroutineContext[Job]
            val checkCancelled: () -> Unit = { job?.ensureActive() }
            val onProgramme: (String, StalkerProgramme) -> Unit = { portalChannelId, item ->
                if (accept(portalChannelId, item)) bulkProduced++
            }
            if (openStream != null) {
                withContext(Dispatchers.IO) {
                    openStream(url, headers).use { stream ->
                        StalkerPortal.parseEpgStream(
                            InputStreamReader(stream, Charsets.UTF_8),
                            checkCancelled,
                            onProgramme,
                        )
                    }
                }
            } else {
                val body = fetch(url, headers)
                StalkerPortal.parseEpgStream(StringReader(body), checkCancelled, onProgramme)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A partial bulk body is not a guide: fail the refresh so the previous guide stays.
            if (bulkProduced > 0) throw e
            bulkError = e
        }

        if (bulkProduced == 0) {
            val outcome = loadShortEpg(session, portalChannels, hours) { portalChannelId, items ->
                items.forEach { accept(portalChannelId, it) }
            }
            if (total == 0 && !outcome.anySuccess) {
                throw outcome.error ?: bulkError
                    ?: StalkerException("The portal returned no guide data.")
            }
        }
        flush()
        return total
    }

    // ---------------------------------------------------------------- internals

    private fun sessionKey(playlist: Playlist): String = listOf(
        playlist.id,
        playlist.stalkerServer.orEmpty(),
        playlist.stalkerMac.orEmpty(),
        playlist.stalkerUsername.orEmpty(),
        playlist.stalkerPassword.orEmpty(),
        playlist.stalkerDeviceId.orEmpty(),
        playlist.stalkerDeviceId2.orEmpty(),
        playlist.stalkerSerial.orEmpty(),
    ).joinToString("|")

    private suspend fun sessionFor(playlist: Playlist): Session = mutex.withLock {
        val key = sessionKey(playlist)
        val cached = sessions[key]
        if (cached != null && clock() - cached.createdAt < SESSION_TTL_MS) return@withLock cached
        sessions.remove(key)
        handshake(playlist).also { sessions[key] = it }
    }

    /**
     * Handshake then `get_profile`. Both `server/load.php` and the older root `portal.php` are
     * tried; a transport failure on one endpoint does not poison the other. An authentication
     * answer is kept and preferred in the final error, because "wrong MAC" is the useful message
     * when the portal itself is reachable.
     */
    private suspend fun handshake(playlist: Playlist): Session {
        val root = StalkerPortal.normalizePortal(playlist.stalkerServer ?: playlist.url)
        val mac = StalkerPortal.normalizeMac(playlist.stalkerMac.orEmpty())
        val identity = identityFor(playlist, mac)
        var authError: StalkerException? = null
        var transportError: Exception? = null

        for (endpoint in StalkerPortal.endpointCandidates(root)) {
            try {
                val handshake = StalkerPortal.parseHandshake(
                    fetch(
                        StalkerPortal.handshakeUrl(endpoint, identity),
                        StalkerPortal.baseHeaders(root, mac),
                    ),
                )
                val profile = StalkerPortal.parseProfile(
                    fetch(
                        StalkerPortal.profileUrl(endpoint, identity, handshake.random),
                        StalkerPortal.baseHeaders(root, mac, handshake.token),
                    ),
                )
                if (profile.status != null && profile.status.equals("Blocked", true)) {
                    throw StalkerAuthException("This MAC address is blocked on the portal.")
                }
                return Session(
                    endpoint = endpoint,
                    root = root,
                    identity = identity,
                    token = handshake.token,
                    random = handshake.random,
                    createdAt = clock(),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: StalkerAuthException) {
                authError = e
            } catch (e: Exception) {
                transportError = e
            }
        }
        throw authError ?: transportError
        ?: StalkerException("Could not reach the portal at $root.")
    }

    private suspend fun loadGenres(session: Session): Map<String, String> = try {
        StalkerPortal.parseGenres(fetch(StalkerPortal.genresUrl(session.endpoint), session.headers()))
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Genre labels only decorate the group chips; a portal without the route still works.
        emptyMap()
    }

    private suspend fun loadPortalChannels(session: Session): List<StalkerChannel> {
        val all = try {
            StalkerPortal.parseChannelList(
                fetch(StalkerPortal.allChannelsUrl(session.endpoint), session.headers()),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        if (all.isNotEmpty()) return all
        return loadOrderedChannels(session)
    }

    /** Paged fallback for portals that answer `get_all_channels` with nothing usable. */
    private suspend fun loadOrderedChannels(session: Session): List<StalkerChannel> {
        val out = ArrayList<StalkerChannel>()
        var page = 1
        while (page <= MAX_PAGES) {
            val parsed = try {
                StalkerPortal.parseOrderedList(
                    fetch(StalkerPortal.orderedListUrl(session.endpoint, page), session.headers()),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                break
            }
            if (parsed.items.isEmpty()) break
            out.addAll(parsed.items)
            if (parsed.totalItems > 0 && out.size >= parsed.totalItems) break
            if (parsed.maxPageItems <= 0 && parsed.items.size < PAGE_FALLBACK_SIZE) break
            page++
        }
        return out
    }

    private suspend fun loadShortEpg(
        session: Session,
        channels: List<StalkerChannel>,
        hours: Int,
        onResult: (String, List<StalkerProgramme>) -> Unit,
    ): ShortEpgOutcome {
        val size = (hours * 2).coerceIn(24, MAX_SHORT_EPG_SLOTS)
        var emptyChunks = 0
        var attempts = 0
        var anySuccess = false
        var lastError: Exception? = null
        for (chunk in channels.take(MAX_SHORT_EPG_CHANNELS).chunked(SHORT_EPG_CONCURRENCY)) {
            val results = coroutineScope {
                chunk.map { channel ->
                    async {
                        try {
                            val items = StalkerPortal.parseShortEpg(
                                fetch(
                                    StalkerPortal.shortEpgUrl(session.endpoint, channel.id, size),
                                    session.headers(),
                                ),
                            )
                            ShortEpgResult(channel.id, items, null)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            ShortEpgResult(channel.id, emptyList(), e)
                        }
                    }
                }.map { it.await() }
            }
            var produced = 0
            results.forEach { result ->
                attempts++
                if (result.error != null) lastError = result.error else anySuccess = true
                if (result.items.isNotEmpty()) {
                    onResult(result.channelId, result.items)
                    produced += result.items.size
                }
            }
            // A portal that answered the bulk route with nothing and then reports nothing for two
            // full batches of channels is not publishing a guide at all; stop there instead of
            // walking the whole channel list with one request per channel.
            emptyChunks = if (produced == 0) emptyChunks + 1 else 0
            if (emptyChunks >= EMPTY_SHORT_EPG_CHUNKS) break
        }
        return ShortEpgOutcome(attempts, anySuccess, lastError)
    }

    private class ShortEpgResult(
        val channelId: String,
        val items: List<StalkerProgramme>,
        val error: Exception?,
    )

    private class ShortEpgOutcome(
        val attempts: Int,
        val anySuccess: Boolean,
        val error: Exception?,
    )

    private suspend fun createLink(session: Session, cmd: String): String {
        val text = fetch(StalkerPortal.createLinkUrl(session.endpoint, cmd), session.headers())
        return StalkerPortal.parseCreateLink(text)
            ?: throw StalkerException(
                "The portal did not return a playable link for this channel. The command may have " +
                    "expired — refresh the playlist and try again.",
            )
    }

    private fun identityFor(playlist: Playlist, mac: String): StalkerIdentity = StalkerIdentity(
        mac = mac,
        serial = playlist.stalkerSerial?.trim().orEmpty().ifBlank {
            StalkerPortal.derivedSerial(mac)
        },
        deviceId = playlist.stalkerDeviceId?.trim().orEmpty().ifBlank {
            StalkerPortal.derivedDeviceId(mac)
        },
        deviceId2 = playlist.stalkerDeviceId2?.trim().orEmpty().ifBlank {
            StalkerPortal.derivedDeviceId2(mac)
        },
        model = StalkerPortal.DEFAULT_MODEL,
        username = playlist.stalkerUsername?.trim().orEmpty(),
        password = playlist.stalkerPassword?.trim().orEmpty(),
    )

    companion object {
        /** Portal tokens are good for hours, but a short reuse window avoids stale-token 401s. */
        private const val SESSION_TTL_MS = 25L * 60L * 1_000L

        /** Hours of guide requested from `get_epg_info` / `get_short_epg` (7 days ahead). */
        const val DEFAULT_EPG_HOURS = 168

        /** `get_short_epg` size is slot count; 168h at 30-minute slots is 336. */
        internal const val MAX_SHORT_EPG_SLOTS = 336
        private const val MAX_PAGES = 200
        private const val PAGE_FALLBACK_SIZE = 1000
        private const val BATCH_SIZE = 512
        private const val MAX_SHORT_EPG_CHANNELS = 400
        private const val SHORT_EPG_CONCURRENCY = 6
        private const val EMPTY_SHORT_EPG_CHUNKS = 2

        /** Hard ceiling for a streamed bulk guide body; parsed incrementally, never buffered whole. */
        const val MAX_BULK_EPG_BYTES = 128L * 1024L * 1024L

        /** Safety cap on stored rows per channel (about 42 days at 30-minute slots). */
        private const val MAX_SLOTS_PER_CHANNEL = 2048

        /** Safety cap for one refresh across all channels. */
        private const val MAX_TOTAL_PROGRAMMES = 1_500_000
    }
}

/**
 * Minimal open-addressing set of primitive longs; avoids boxing a start timestamp per row.
 * [EMPTY] is a sentinel; programme starts are epoch milliseconds and never equal it.
 */
private class LongHashSet(initialCapacity: Int = 16) {
    private var capacity = Integer.highestOneBit((initialCapacity * 2).coerceAtLeast(16) - 1) shl 1
    private var keys = LongArray(capacity) { EMPTY }
    var size = 0
        private set

    fun add(value: Long): Boolean {
        if (value == EMPTY) return false
        if ((size + 1) * 2 > capacity) rehash(capacity * 2)
        var index = (value xor (value ushr 32)).toInt() and (capacity - 1)
        while (true) {
            val key = keys[index]
            if (key == EMPTY) {
                keys[index] = value
                size++
                return true
            }
            if (key == value) return false
            index = (index + 1) and (capacity - 1)
        }
    }

    private fun rehash(newCapacity: Int) {
        val old = keys
        capacity = newCapacity
        keys = LongArray(newCapacity) { EMPTY }
        for (value in old) {
            if (value == EMPTY) continue
            var index = (value xor (value ushr 32)).toInt() and (newCapacity - 1)
            while (keys[index] != EMPTY) index = (index + 1) and (newCapacity - 1)
            keys[index] = value
        }
    }

    private companion object {
        const val EMPTY = Long.MIN_VALUE
    }
}
