package com.letstv.app.ui.tv

import com.letstv.app.data.local.GUIDE_RETENTION_FUTURE_MS
import com.letstv.app.data.local.GUIDE_RETENTION_PAST_MS
import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.EpgSource
import com.letstv.app.data.model.Playlist
import com.letstv.app.data.model.PlaylistOrder
import com.letstv.app.data.model.Program
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TvGuideCacheTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun playlist(
        id: String = "p1",
        updatedAt: Long = 1_000L,
        channelOrder: PlaylistOrder = PlaylistOrder.AS_PLAYLIST,
        groupChannelOrder: Map<String, String> = emptyMap(),
        hiddenGroups: Set<String> = emptySet(),
    ) = Playlist(
        id = id,
        name = "Test List",
        url = "http://example.com/$id.m3u",
        updatedAt = updatedAt,
        channelOrder = channelOrder,
        groupChannelOrder = groupChannelOrder,
        hiddenGroups = hiddenGroups,
    )

    private fun channel(
        id: String,
        name: String,
        group: String? = null,
        tvgId: String? = id,
        favorite: Boolean = false,
        number: Int = 1,
        epgOverride: String? = null,
    ) = Channel(
        id = id,
        playlistId = "p1",
        name = name,
        url = "http://example.com/$id.m3u8",
        groupTitle = group,
        tvgId = tvgId,
        channelNumber = number,
        favorite = favorite,
        epgOverride = epgOverride,
        headers = mapOf("User-Agent" to "UA"),
    )

    private fun program(channelId: String, start: Long, stop: Long, title: String = "Show", desc: String? = null) =
        Program(
            channelId = channelId,
            epgSourceId = "epg1",
            title = title,
            description = desc,
            start = start,
            stop = stop,
        )

    @Test
    fun playlistCachePersistsChannelsAndServesSummaryWithoutReParsingChannels() {
        val dir = tempFolder.newFolder("tv_cache")
        var now = 1_800_000_000_000L
        val cache1 = TvGuideCache(dir, clock = { now })
        val pl = playlist(groupChannelOrder = mapOf("News" to PlaylistOrder.ALPHABETICAL.name))
        val channels = listOf(
            channel("c1", "Zeta News", group = "News", number = 1, favorite = true),
            channel("c2", "Alpha News", group = "News", number = 2),
            channel("c3", "Sports One", group = "Sports", number = 3),
        )
        var loaderCalls = 0
        val cached1 = cache1.loadPlaylist(pl, 123L, 456L) {
            loaderCalls++
            channels
        }
        assertEquals(1, loaderCalls)
        assertEquals(listOf("Alpha News", "Zeta News"), cached1.channelsForGroup("News").map { it.name })
        assertEquals(listOf("Zeta News"), cached1.channelsForGroup(Playlist.GROUP_FAVORITES).map { it.name })

        // Cold restart: new TvGuideCache over the same directory reads disk cache without calling loader.
        val cache2 = TvGuideCache(dir, clock = { now })
        var coldLoaderCalls = 0
        val summary = cache2.loadPlaylistSummary(pl, 123L, 456L) {
            coldLoaderCalls++
            error("Summary header should not trigger full channel load")
        }
        assertEquals(3, summary.channelCount)
        assertEquals(1, summary.favoriteCount)
        assertEquals(listOf("News", "Sports"), summary.groupNames)
        assertEquals(2, summary.groupCounts["News"])
        assertEquals(0, coldLoaderCalls)

        val cached2 = cache2.loadPlaylist(pl, 123L, 456L) {
            coldLoaderCalls++
            error("Disk playlist cache should satisfy loadPlaylist")
        }
        assertEquals(0, coldLoaderCalls)
        assertEquals(channels, cached2.storedChannels)
        assertEquals(listOf("Alpha News", "Zeta News"), cached2.channelsForGroup("News").map { it.name })

        // Signature mismatch (e.g., channels file modified after refresh) invalidates and reloads.
        val cached3 = cache2.loadPlaylist(pl, 999L, 789L) {
            coldLoaderCalls++
            channels.take(1)
        }
        assertEquals(1, coldLoaderCalls)
        assertEquals(1, cached3.storedChannels.size)
    }

    @Test
    fun logoPreferenceChangeInvalidatesPlaylistSignature() {
        val dir = tempFolder.newFolder("tv_cache_logo_pref")
        val cache = TvGuideCache(dir, clock = { 1_800_000_000_000L })
        val playlist = playlist()
        val epgPreferred = playlist.copy(logoPreference = com.letstv.app.data.model.LogoPreference.EPG)
        val channels = listOf(channel("c1", "BBC One", number = 1))

        val first = cache.loadPlaylist(playlist, 10L, 20L) { channels }
        var loaderCalls = 0
        val second = cache.loadPlaylist(epgPreferred, 10L, 20L) {
            loaderCalls++
            channels
        }

        assertEquals(1, loaderCalls)
        assertEquals(com.letstv.app.data.model.LogoPreference.EPG, second.playlist.logoPreference)
        assertFalse(
            TvGuideCache.buildPlaylistSignature(playlist, 10L, 20L) ==
                TvGuideCache.buildPlaylistSignature(epgPreferred, 10L, 20L),
        )
        assertEquals(1, first.storedChannels.size)
    }

    @Test
    fun hiddenGroupsAreFilteredFromCachedListsAndInvalidateTheSignature() {
        val dir = tempFolder.newFolder("tv_cache_hidden_groups")
        var now = 1_800_000_000_000L
        val cache = TvGuideCache(dir, clock = { now })
        val visiblePlaylist = playlist()
        val channels = listOf(
            channel("c1", "News One", group = "News", number = 1, favorite = true),
            channel("c2", "Sports One", group = "Sports", number = 2, favorite = true),
            channel("c3", "Sports Two", group = "Sports", number = 3),
            channel("c4", "Loose Channel", group = null, number = 4),
        )
        val cachedVisible = cache.loadPlaylist(visiblePlaylist, 10L, 20L) { channels }
        assertEquals(listOf("c1", "c2", "c3", "c4"), cachedVisible.orderedAllChannels.map { it.id })

        val hiddenPlaylist = visiblePlaylist.copy(hiddenGroups = setOf("News"))
        var loaderCalls = 0
        val cachedHidden = TvGuideCache(dir, clock = { now }).loadPlaylist(hiddenPlaylist, 10L, 20L) {
            loaderCalls++
            channels
        }
        assertEquals(1, loaderCalls)
        assertEquals(listOf("c2", "c3", "c4"), cachedHidden.orderedAllChannels.map { it.id })
        assertEquals(listOf("c2", "c3", "c4"), cachedHidden.channelsForGroup(Playlist.GROUP_ALL).map { it.id })
        assertEquals(listOf("c2"), cachedHidden.channelsForGroup(Playlist.GROUP_FAVORITES).map { it.id })
        assertTrue(cachedHidden.channelsForGroup("News").isEmpty())
        assertEquals(listOf("c2", "c3"), cachedHidden.channelsForGroup("Sports").map { it.id })

        // All group titles stay available (the Hide/Unhide window lists hidden ones too).
        val summary = TvGuideCache(dir, clock = { now }).loadPlaylistSummary(hiddenPlaylist, 10L, 20L) {
            error("Summary header should match the hidden-groups signature")
        }
        assertEquals(listOf("News", "Sports"), summary.groupNames)
        assertEquals(1, summary.favoriteCount)
        assertEquals(4, summary.channelCount)

        val visibleSignature = TvGuideCache.buildPlaylistSignature(visiblePlaylist, 10L, 20L)
        val hiddenSignature = TvGuideCache.buildPlaylistSignature(hiddenPlaylist, 10L, 20L)
        assertFalse(visibleSignature == hiddenSignature)
    }

    @Test
    fun epgCacheFiltersUnlinkedChannelsPrunesExpiredAndRebuildsOnUrlOrOverrideChange() {
        val dir = tempFolder.newFolder("tv_cache_epg")
        val hour = 60 * 60_000L
        var now = 1_800_000_000_000L
        val windowStart = Math.floorDiv(now - GUIDE_RETENTION_PAST_MS, hour) * hour
        val windowEnd = -Math.floorDiv(-(now + GUIDE_RETENTION_FUTURE_MS), hour) * hour

        val cache1 = TvGuideCache(dir, clock = { now })
        val pl = playlist()
        val channels = listOf(channel("c1", "BBC One", group = "UK", tvgId = "bbc1"))
        val cachedPl = cache1.loadPlaylist(pl, 10L, 10L) { channels }

        val src = EpgSource(id = "epg1", name = "Guide", url = "http://epg.example/v1.xml", lastRefresh = now, programCount = 100)
        val epgSig1 = TvGuideCache.buildEpgSignature(listOf(src)) { 500L to 1000L }

        val longDesc = "x".repeat(80_000) // > 64 KB to ensure UTF-8 length encoding works past DataOutputStream.writeUTF limit
        var guideLoads = 0
        val guide1 = cache1.loadGuide("p1", cachedPl, epgSig1, windowStart, windowEnd, hasSources = true) { _, _, keys ->
            guideLoads++
            assertEquals(setOf("bbc1"), keys)
            mapOf(
                "bbc1" to listOf(
                    program("bbc1", windowStart - 2 * hour, windowStart - hour, "Old Expired"),
                    program("bbc1", now, now + hour, "Current News", desc = longDesc),
                    program("bbc1", windowStart + 215 * hour, windowStart + 216 * hour, "Horizon Show"),
                ),
                "unrelated_channel" to listOf(
                    program("unrelated_channel", now, now + hour, "Should Not Be Cached"),
                ),
            )
        }
        assertEquals(1, guideLoads)
        assertEquals(setOf("bbc1"), guide1.keys)
        // Both programmes inside the 9-day display window stay; the expired one before it is dropped.
        assertEquals(listOf("Current News", "Horizon Show"), guide1["bbc1"]!!.map { it.title })
        assertEquals(longDesc, guide1["bbc1"]!!.first { it.title == "Current News" }.description)

        // Cold restart reuses disk cache (no re-query) and filters out expired programme.
        val cache2 = TvGuideCache(dir, clock = { now })
        var coldEpgLoads = 0
        val guide2 = cache2.loadGuide("p1", cachedPl, epgSig1, windowStart, windowEnd, hasSources = true) { _, _, _ ->
            coldEpgLoads++
            emptyMap()
        }
        assertEquals(0, coldEpgLoads)
        assertEquals(listOf("Current News", "Horizon Show"), guide2["bbc1"]!!.map { it.title })

        // Advancing time 13 hours triggers automatic pruning of stale past EPG data.
        val laterStart = windowStart + 13 * hour
        val laterEnd = laterStart + GUIDE_RETENTION_PAST_MS + GUIDE_RETENTION_FUTURE_MS
        cache2.loadGuide("p1", cachedPl, epgSig1, laterStart, laterEnd, hasSources = true) { _, _, _ ->
            coldEpgLoads++
            mapOf("bbc1" to listOf(program("bbc1", laterStart + 12 * hour, laterStart + 13 * hour, "Fresh")))
        }
        assertEquals(1, coldEpgLoads)

        // Changing EPG URL changes signature and immediately replaces cached data.
        val epgSig2 = TvGuideCache.buildEpgSignature(listOf(src.copy(url = "http://epg.example/v2.xml"))) { 500L to 1000L }
        val guide3 = cache2.loadGuide("p1", cachedPl, epgSig2, laterStart, laterEnd, hasSources = true) { _, _, _ ->
            coldEpgLoads++
            mapOf("bbc1" to listOf(program("bbc1", laterStart + 12 * hour, laterStart + 13 * hour, "V2 Show")))
        }
        assertEquals(2, coldEpgLoads)
        assertEquals(listOf("V2 Show"), guide3["bbc1"]!!.map { it.title })
    }

    @Test
    fun epgCacheReusesWindowAsClockAdvancesUntilPruneLag() {
        val dir = tempFolder.newFolder("tv_cache_epg_reuse")
        val hour = 60 * 60_000L
        var now = 1_800_000_000_000L
        fun windowFor(anchor: Long): Pair<Long, Long> {
            val start = Math.floorDiv(anchor - GUIDE_RETENTION_PAST_MS, hour) * hour
            val end = -Math.floorDiv(-(anchor + GUIDE_RETENTION_FUTURE_MS), hour) * hour
            return start to end
        }

        val cache = TvGuideCache(dir, clock = { now })
        val pl = playlist()
        val channels = listOf(channel("c1", "BBC One", tvgId = "bbc1"))
        val cachedPl = cache.loadPlaylist(pl, 10L, 10L) { channels }
        var loads = 0
        val (start0, end0) = windowFor(now)
        val initial = cache.loadGuide("p1", cachedPl, "sig", start0, end0, hasSources = true) { _, _, _ ->
            loads++
            mapOf(
                "bbc1" to listOf(
                    program("bbc1", now, now + hour, "Now"),
                    program("bbc1", now + 12 * hour, now + 13 * hour, "Twelve Hours Later"),
                    program("bbc1", now + 167 * hour, now + 168 * hour, "Late"),
                ),
            )
        }
        assertEquals(1, loads)
        assertEquals(listOf("Now", "Twelve Hours Later", "Late"), initial["bbc1"]!!.map { it.title })

        // Eleven hourly shifts stay inside the 12h prune lag and reuse the cached map.
        repeat(11) {
            now += hour
            val (start, end) = windowFor(now)
            val guide = cache.loadGuide("p1", cachedPl, "sig", start, end, hasSources = true) { _, _, _ ->
                loads++
                emptyMap()
            }
            assertEquals(1, loads)
            assertEquals(listOf("Now", "Twelve Hours Later", "Late"), guide["bbc1"]!!.map { it.title })
        }

        // At the 12h prune lag the window rebuilds from the loader.
        now += hour
        val (start12, end12) = windowFor(now)
        val fastStart = Math.floorDiv(now - 6 * hour, hour) * hour
        val fastEnd = -Math.floorDiv(-(now + 18 * hour), hour) * hour
        // Even past prune lag, cold disk cache can still satisfy the immediate display window
        // without waiting on a full 9-day SQLite query.
        val diskOnlyCache = TvGuideCache(dir, clock = { now })
        val warmOverlap = diskOnlyCache.loadWarmGuideIfAvailable(
            playlistId = "p1",
            cachedPlaylist = cachedPl,
            epgSignature = null,
            fastStart = fastStart,
            fastEnd = fastEnd,
            windowStart = start12,
            windowEnd = end12,
            hasSources = true,
            preferFastColdSlice = true,
        )
        assertTrue(warmOverlap != null)
        assertFalse(warmOverlap!!.coversFullWindow)
        assertEquals(listOf("Twelve Hours Later"), warmOverlap.guide["bbc1"]!!.map { it.title })

        var rebuiltFrom = 0L
        cache.loadGuide("p1", cachedPl, "sig", start12, end12, hasSources = true) { from, _, _ ->
            loads++
            rebuiltFrom = from
            mapOf("bbc1" to listOf(program("bbc1", now, now + hour, "Rebuilt")))
        }
        assertEquals(2, loads)
        assertEquals(start12, rebuiltFrom)
    }

    @Test
    fun cacheEnforcesBudgetAndPrunesDeletedOrCorruptedFiles() {
        val dir = tempFolder.newFolder("tv_cache_budget")
        var now = 1_800_000_000_000L
        val hour = 60 * 60_000L
        val windowStart = Math.floorDiv(now - GUIDE_RETENTION_PAST_MS, hour) * hour
        val windowEnd = -Math.floorDiv(-(now + GUIDE_RETENTION_FUTURE_MS), hour) * hour
        // Small total budget so caching a second playlist evicts the older playlist's cache file.
        val cache = TvGuideCache(dir, clock = { now }, maxEpgFileBytes = 500_000L, maxTotalBytes = 700L)

        val p1 = playlist(id = "p1")
        val p2 = playlist(id = "p2")
        val c1 = listOf(channel("c1", "One", tvgId = "one", number = 1))
        val c2 = listOf(channel("c2", "Two", tvgId = "two", number = 2).copy(playlistId = "p2"))
        val cached1 = cache.loadPlaylist(p1, 1L, 1L) { c1 }
        cache.loadGuide("p1", cached1, "sig1", windowStart, windowEnd, true) { _, _, _ ->
            mapOf("one" to List(10) { idx -> program("one", now + idx * hour, now + (idx + 1) * hour, "Show $idx", "Description payload $idx") })
        }
        now += 5_000L
        val cached2 = cache.loadPlaylist(p2, 1L, 1L) { c2 }
        cache.loadGuide("p2", cached2, "sig2", windowStart, windowEnd, true) { _, _, _ ->
            mapOf("two" to List(10) { idx -> program("two", now + idx * hour, now + (idx + 1) * hour, "Other $idx", "Other desc $idx") })
        }

        // Old inactive p1 EPG cache was evicted under budget while active p2 remains.
        assertFalse(File(dir, "epg_p1.bin").exists())
        assertTrue(File(dir, "epg_p2.bin").exists())

        // Corrupting playlist_p2.bin recovers gracefully by rebuilding from loadStoredChannels.
        File(dir, "playlist_p2.bin").writeText("corrupt")
        val cacheReload = TvGuideCache(dir, clock = { now })
        var rebuilt = false
        val recovered = cacheReload.loadPlaylist(p2, 1L, 1L) {
            rebuilt = true
            c2
        }
        assertTrue(rebuilt)
        assertEquals(c2, recovered.storedChannels)

        // Orphan pruning drops p1 leftovers when only p2 remains.
        cacheReload.pruneOrphans(setOf("p2"))
        assertFalse(File(dir, "playlist_p1.bin").exists())
        assertTrue(File(dir, "playlist_p2.bin").exists())
    }

    @Test
    fun coldSliceDecodesOnlyNearTermWindowWithoutRequiringSqliteSignature() {
        val dir = tempFolder.newFolder("tv_cache_cold_slice")
        val hour = 60 * 60_000L
        val now = 1_800_000_000_000L
        val windowStart = Math.floorDiv(now - GUIDE_RETENTION_PAST_MS, hour) * hour
        val windowEnd = -Math.floorDiv(-(now + GUIDE_RETENTION_FUTURE_MS), hour) * hour
        val fastStart = Math.floorDiv(now - 6 * hour, hour) * hour
        val fastEnd = -Math.floorDiv(-(now + 18 * hour), hour) * hour

        val writerCache = TvGuideCache(dir, clock = { now })
        val pl = playlist()
        val cachedPl = writerCache.loadPlaylist(pl, 1L, 1L) { listOf(channel("c1", "BBC One", tvgId = "bbc1")) }
        writerCache.loadGuide("p1", cachedPl, "db-sig", windowStart, windowEnd, true) { _, _, _ ->
            mapOf(
                "bbc1" to listOf(
                    program("bbc1", now - 24 * hour, now - 23 * hour, "Yesterday", "past desc"),
                    program("bbc1", now, now + hour, "Live Show", "live desc"),
                    program("bbc1", now + 4 * hour, now + 5 * hour, "Tonight", "tonight desc"),
                    program("bbc1", now + 72 * hour, now + 73 * hour, "Three Days Later", "future desc"),
                ),
            )
        }

        // Fresh cold-start cache instance reads only [fastStart, fastEnd) cleanly even with null epgSignature.
        val coldCache = TvGuideCache(dir, clock = { now })
        val fastHit = coldCache.loadWarmGuideIfAvailable(
            playlistId = "p1",
            cachedPlaylist = cachedPl,
            epgSignature = null,
            fastStart = fastStart,
            fastEnd = fastEnd,
            windowStart = windowStart,
            windowEnd = windowEnd,
            hasSources = true,
            preferFastColdSlice = true,
        )
        assertTrue(fastHit != null)
        assertFalse(fastHit!!.coversFullWindow)
        assertEquals(listOf("Live Show", "Tonight"), fastHit.guide["bbc1"]!!.map { it.title })

        // Background hydration with matching signature recovers all 4 programmes without re-querying SQLite.
        var sqlCalls = 0
        val full = coldCache.loadGuide("p1", cachedPl, "db-sig", windowStart, windowEnd, true) { _, _, _ ->
            sqlCalls++
            emptyMap()
        }
        assertEquals(0, sqlCalls)
        assertEquals(
            listOf("Yesterday", "Live Show", "Tonight", "Three Days Later"),
            full["bbc1"]!!.map { it.title },
        )
    }
}
