package com.letstv.app.ui.tv

import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.Program
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvGuideMathTest {

    private val now = 1_800_000_000_000L

    private fun program(start: Long, stop: Long, title: String = "P") = Program(
        channelId = "c1",
        epgSourceId = "s1",
        title = title,
        start = start,
        stop = stop,
    )

    @Test
    fun nearestProgramIndexFindsLongProgramCoveringNow() {
        val programs = listOf(
            program(now - 4 * 60 * 60_000L, now - 2 * 60 * 60_000L, "Earlier"),
            program(now - 2 * 60 * 60_000L, now + 2 * 60 * 60_000L, "Long movie"),
            program(now + 2 * 60 * 60_000L, now + 3 * 60 * 60_000L, "Next"),
        )

        assertEquals(1, TvGuideMath.nearestProgramIndex(programs, now))
        assertEquals(1, TvGuideMath.liveProgramIndex(programs, now))
        assertTrue(programs[1].isLiveAt(now))
        assertFalse(programs[0].isLiveAt(now))
    }

    @Test
    fun nearestProgramIndexPicksClosestProgramAcrossBounds() {
        val programs = listOf(
            program(now - 120_000L, now - 60_000L, "Ended"),
            program(now + 1_800_000L, now + 3_600_000L, "Upcoming"),
        )

        // At the stop boundary itself the ended block still wins on closeness; approaching the
        // upcoming block switches the choice to it.
        val atEnd = TvGuideMath.nearestProgramIndex(programs, now - 60_000L)
        assertEquals(0, atEnd)
        assertEquals(1, TvGuideMath.nearestProgramIndex(programs, now + 25 * 60_000L))
    }

    @Test
    fun timelineBoundsAlwaysCoversNowWithSnappedHalfHours() {
        val channel = Channel(
            id = "c1",
            playlistId = "p1",
            name = "One",
            url = "http://example.com/stream",
            tvgId = "c1",
        )
        val guide = mapOf(
            "c1" to listOf(program(now - 30 * 60_000L, now + 30 * 60_000L)),
        )

        val (origin, end) = TvGuideMath.timelineBounds(listOf(channel), guide, now)

        assertTrue(origin <= now - 60 * 60_000L)
        assertTrue(end >= now + 6 * 60 * 60_000L)
        assertEquals(0L, Math.floorMod(origin, 30 * 60_000L))
        assertEquals(0L, Math.floorMod(end, 30 * 60_000L))
    }

    @Test
    fun qualityBadgesMapResolutionsToTvLabels() {
        assertEquals("SD", tvQualityBadge(720, 576))
        assertEquals("HD", tvQualityBadge(1280, 720))
        assertEquals("FHD", tvQualityBadge(1920, 1080))
        assertEquals("QHD", tvQualityBadge(2560, 1440))
        assertEquals("4K", tvQualityBadge(3840, 2160))
        assertEquals("8K", tvQualityBadge(7680, 4320))
    }

    @Test
    fun horizontalStepMovesOneHourInsideLongProgramme() {
        val start = now - 2 * 60 * 60_000L
        val programs = listOf(
            program(start, start + 60 * 60_000L, "Before"),
            program(start + 60 * 60_000L, start + 4 * 60 * 60_000L, "Long"),
            program(start + 4 * 60 * 60_000L, start + 5 * 60 * 60_000L, "Next"),
        )
        val insideLong = start + 2 * 60 * 60_000L // 1 hour into the 3-hour block
        val right = TvGuideMath.horizontalStepTarget(
            programs = programs,
            currentTime = insideLong,
            delta = 1,
            minTime = start - 60 * 60_000L,
            maxTime = start + 8 * 60 * 60_000L,
        )
        assertEquals(insideLong + 60 * 60_000L, right)

        val rightAgain = TvGuideMath.horizontalStepTarget(
            programs = programs,
            currentTime = right,
            delta = 1,
            minTime = start - 60 * 60_000L,
            maxTime = start + 8 * 60 * 60_000L,
        )
        assertEquals(start + 4 * 60 * 60_000L, rightAgain)

        val left = TvGuideMath.horizontalStepTarget(
            programs = programs,
            currentTime = insideLong,
            delta = -1,
            minTime = start - 60 * 60_000L,
            maxTime = start + 8 * 60 * 60_000L,
        )
        assertEquals(insideLong - 60 * 60_000L, left)
    }

    @Test
    fun horizontalStepJumpsToAdjacentProgrammeWhenWithinHour() {
        val programs = listOf(
            program(now - 70 * 60_000L, now - 60 * 60_000L, "A"),
            program(now - 60 * 60_000L, now, "B"),
            program(now, now + 60 * 60_000L, "C"),
        )
        val nearBoundary = now - 50 * 60_000L
        assertEquals(
            now,
            TvGuideMath.horizontalStepTarget(programs, nearBoundary, 1, now - 4 * 60 * 60_000L, now + 4 * 60 * 60_000L),
        )
        assertEquals(
            now - 70 * 60_000L,
            TvGuideMath.horizontalStepTarget(programs, nearBoundary, -1, now - 4 * 60 * 60_000L, now + 4 * 60 * 60_000L),
        )
    }

    @Test
    fun dummyProgramsAreHourlyNoInformationBlocks() {
        val origin = now - 90 * 60_000L
        val end = now + 90 * 60_000L
        val dummy = TvGuideMath.dummyPrograms("ch1", origin, end)
        assertTrue(dummy.isNotEmpty())
        dummy.forEach { item ->
            assertEquals("No information", item.title)
            assertEquals(60 * 60_000L, item.stop - item.start)
            assertEquals(0L, Math.floorMod(item.start, 60 * 60_000L))
            assertEquals(TvGuideMath.DUMMY_EPG_SOURCE, item.epgSourceId)
        }
    }

    @Test
    fun timelineBoundsClampsWildEpgTimestamps() {
        val channel = Channel(
            id = "c1",
            playlistId = "p1",
            name = "One",
            url = "http://example.com/stream",
            tvgId = "c1",
        )
        val guide = mapOf(
            "c1" to listOf(
                program(now - 4 * 60 * 60_000L, now + 2 * 60 * 60_000L, "Valid"),
                program(70_000L, 4_000_000_000_000L, "Junk span"),
            ),
        )

        val (origin, end) = TvGuideMath.timelineBounds(listOf(channel), guide, now)

        assertTrue(origin <= now - 60 * 60_000L)
        assertTrue(end >= now + 6 * 60 * 60_000L)
        assertTrue((end - origin) <= 12 * 24 * 60 * 60_000L)
    }

    @Test
    fun clippedProgramMinutesDropsProgrammesOutsideTimeline() {
        val origin = now - 6 * 60 * 60_000L
        val end = now + 6 * 60 * 60_000L
        assertEquals(null, TvGuideMath.clippedProgramMinutes(origin, end, origin - 60_000L, origin))
        assertEquals(null, TvGuideMath.clippedProgramMinutes(origin, end, end, end + 60_000L))
        val clipped = TvGuideMath.clippedProgramMinutes(origin, end, origin - 60 * 60_000L, origin + 60 * 60_000L)
        assertEquals(0f, clipped!!.first)
        assertEquals(60f, clipped.second)
    }

    @Test
    fun tickStepMinutesLabelsEveryHalfHourEvenOnMultiDayTimelines() {
        assertEquals(30, TvGuideMath.tickStepMinutes(24 * 60))
        assertEquals(30, TvGuideMath.tickStepMinutes(48 * 60))
        assertEquals(30, TvGuideMath.tickStepMinutes(72 * 60))
        assertEquals(30, TvGuideMath.tickStepMinutes(10 * 24 * 60))
    }

    @Test
    fun isVodChannelOnlyMatchesMp4UrlsOrVodTags() {        fun channel(url: String, group: String? = null, manifestType: String? = null) = Channel(
            id = url,
            playlistId = "p1",
            name = "x",
            url = url,
            groupTitle = group,
            manifestType = manifestType,
        )

        assertTrue(TvGuideMath.isVodChannel(channel("http://host/movie/123.mp4")))
        assertTrue(TvGuideMath.isVodChannel(channel("http://host/movie/123.MP4?token=1")))
        assertTrue(TvGuideMath.isVodChannel(channel("http://host/live.m3u8", group = "VOD")))
        assertTrue(TvGuideMath.isVodChannel(channel("http://host/live.m3u8", group = "VOD | Movies")))
        assertTrue(TvGuideMath.isVodChannel(channel("http://host/live.m3u8", manifestType = "vod")))

        assertFalse(TvGuideMath.isVodChannel(channel("http://host/live.m3u8", group = "Movies")))
        assertFalse(TvGuideMath.isVodChannel(channel("http://host/live.m3u8", group = "Sports")))
        assertFalse(TvGuideMath.isVodChannel(channel("http://host/movie.mkv", group = "Films")))
        assertFalse(TvGuideMath.isVodChannel(channel("http://host/live.m3u8", group = "Vodafone")))
    }
}
