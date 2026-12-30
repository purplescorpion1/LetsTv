package com.letstv.app.ui.tv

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
        val windowStart = Math.floorDiv(now - 12 * hour, hour) * hour
        val windowEnd = windowStart + 48 * hour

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
                    program("bbc1", windowStart + 40 * hour, windowStart + 41 * hour, "Horizon Show"),
                ),
                "unrelated_channel" to listOf(
                    program("unrelated_channel", now, now + hour, "Should Not Be Cached"),
                ),
            )
        }
        assertEquals(1, guideLoads)
        assertEquals(setOf("bbc1"), guide1.keys)
        // Both programmes inside the 48h display window stay; the expired one before it is dropped.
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
        val laterEnd = laterStart + 48 * hour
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
    fun cacheEnforcesBudgetAndPrunesDeletedOrCorruptedFiles() {
        val dir = tempFolder.newFolder("tv_cache_budget")
        var now = 1_800_000_000_000L
        val hour = 60 * 60_000L
        val windowStart = Math.floorDiv(now - 12 * hour, hour) * hour
        val windowEnd = windowStart + 48 * hour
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
}
