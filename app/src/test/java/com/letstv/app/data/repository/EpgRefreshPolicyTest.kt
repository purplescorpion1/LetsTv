package com.letstv.app.data.repository

import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.EpgSource
import com.letstv.app.data.model.Program
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EpgRefreshPolicyTest {

    private val now = 1_700_000_000_000L

    private fun channel(id: String, tvgId: String? = id) = Channel(
        id = id,
        playlistId = "p1",
        name = "Channel $id",
        url = "https://example.com/$id.m3u8",
        tvgId = tvgId,
    )

    private fun source(
        id: String,
        playlistIds: List<String> = listOf("p1"),
        lastRefresh: Long = now - 60_000L,
        programCount: Int = 10,
    ) = EpgSource(
        id = id,
        name = "Guide $id",
        url = "https://example.com/$id.xml",
        playlistIds = playlistIds,
        lastRefresh = lastRefresh,
        programCount = programCount,
    )

    private fun program(channelId: String, sourceId: String, start: Long, stop: Long) = Program(
        channelId = channelId,
        epgSourceId = sourceId,
        title = "Show",
        start = start,
        stop = stop,
    )

    @Test
    fun staleOrEmptyReflects24HourBoundaryAndStoredPrograms() {
        val fresh = source("s1", lastRefresh = now - EPG_AUTO_REFRESH_INTERVAL_MS + 1L)
        val exactBoundary = source("s2", lastRefresh = now - EPG_AUTO_REFRESH_INTERVAL_MS)
        val neverRefreshed = source("s3", lastRefresh = 0L)
        val zeroCount = source("s4", lastRefresh = now - 60_000L, programCount = 0)

        assertFalse(EpgRefreshPolicy.isStaleOrEmpty(fresh, now, hasStoredPrograms = true))
        assertTrue(EpgRefreshPolicy.isStaleOrEmpty(fresh, now, hasStoredPrograms = false))
        assertTrue(EpgRefreshPolicy.isStaleOrEmpty(exactBoundary, now, hasStoredPrograms = true))
        assertTrue(EpgRefreshPolicy.isStaleOrEmpty(neverRefreshed, now, hasStoredPrograms = true))
        assertTrue(EpgRefreshPolicy.isStaleOrEmpty(zeroCount, now, hasStoredPrograms = true))
    }

    @Test
    fun refreshesAllSourcesIncludingSharedWhenNoChannelHasGuideData() {
        val sharedFresh = source("shared", playlistIds = listOf("p1", "p2"), lastRefresh = now - 60_000L)
        val ownFresh = source("own", playlistIds = listOf("p1"), lastRefresh = now - 60_000L)
        val channels = listOf(channel("c1"), channel("c2"))

        val selected = EpgRefreshPolicy.sourcesToRefresh(
            sources = listOf(sharedFresh, ownFresh),
            channels = channels,
            guideWindow = emptyMap(),
            now = now,
            hasStoredPrograms = { true },
        )

        assertEquals(listOf(sharedFresh, ownFresh), selected)
    }

    @Test
    fun refreshesAllSourcesWhenExistingGuideDataHasAlreadyEnded() {
        val sharedFresh = source("shared", playlistIds = listOf("p1", "p2"), lastRefresh = now - 60_000L)
        val channels = listOf(channel("c1"))
        val expiredGuide = mapOf(
            "c1" to listOf(program("c1", "shared", start = now - 7_200_000L, stop = now - 1_000L)),
        )

        val selected = EpgRefreshPolicy.sourcesToRefresh(
            sources = listOf(sharedFresh),
            channels = channels,
            guideWindow = expiredGuide,
            now = now,
            hasStoredPrograms = { true },
        )

        assertEquals(listOf(sharedFresh), selected)
    }

    @Test
    fun skipsFreshSourcesWhenChannelsHaveEpgDataAndRefreshesStaleSharedSource() {
        val freshOwn = source("own", playlistIds = listOf("p1"), lastRefresh = now - 3_600_000L)
        val staleShared = source(
            id = "shared",
            playlistIds = listOf("p1", "p2"),
            lastRefresh = now - EPG_AUTO_REFRESH_INTERVAL_MS - 1_000L,
        )
        val channels = listOf(channel("c1"), channel("c2"))
        val guide = mapOf(
            "c1" to listOf(program("c1", "own", start = now - 600_000L, stop = now + 1_800_000L)),
        )

        val selected = EpgRefreshPolicy.sourcesToRefresh(
            sources = listOf(freshOwn, staleShared),
            channels = channels,
            guideWindow = guide,
            now = now,
            hasStoredPrograms = { true },
        )

        assertEquals(listOf(staleShared), selected)
    }

    @Test
    fun skipsFreshSharedSourceWhenChannelsAlreadyHaveGuideData() {
        val freshShared = source("shared", playlistIds = listOf("p1", "p2"), lastRefresh = now - 3_600_000L)
        val channels = listOf(channel("c1"))
        val guide = mapOf(
            "c1" to listOf(program("c1", "shared", start = now + 600_000L, stop = now + 2_400_000L)),
        )

        val selected = EpgRefreshPolicy.sourcesToRefresh(
            sources = listOf(freshShared),
            channels = channels,
            guideWindow = guide,
            now = now,
            hasStoredPrograms = { true },
        )

        assertEquals(emptyList<EpgSource>(), selected)
    }

    @Test
    fun skipsFailedSourceDuringAutomaticRetryCooldownAndRetriesAfterIt() {
        val failedRecently = source("recent", lastRefresh = 0L, programCount = 0).copy(
            lastError = "offline",
            lastAttempt = now - 60_000L,
        )
        val failedLongAgo = source("old", lastRefresh = 0L, programCount = 0).copy(
            lastError = "offline",
            lastAttempt = now - EPG_AUTO_REFRESH_RETRY_INTERVAL_MS - 1L,
        )
        val channels = listOf(channel("c1"))

        val selected = EpgRefreshPolicy.sourcesToRefresh(
            sources = listOf(failedRecently, failedLongAgo),
            channels = channels,
            guideWindow = emptyMap(),
            now = now,
            hasStoredPrograms = { false },
        )

        assertEquals(listOf(failedLongAgo), selected)
    }
}
