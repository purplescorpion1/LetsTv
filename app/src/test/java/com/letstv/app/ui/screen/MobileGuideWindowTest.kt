package com.letstv.app.ui.screen

import com.letstv.app.data.local.GUIDE_RETENTION_FUTURE_MS
import com.letstv.app.data.local.GUIDE_RETENTION_PAST_MS
import com.letstv.app.data.model.Program
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class MobileGuideWindowTest {

    private val utc = ZoneId.of("UTC")
    private val day = 24 * 60 * 60_000L

    @Test
    fun dayOffsetsCoverTwoDaysPastThroughSevenDaysAhead() {
        assertEquals(-2..7, MobileGuideWindow.DAY_OFFSETS)
    }

    @Test
    fun dayStartMovesByCalendarDaysAtLocalMidnight() {
        val now = Instant.parse("2026-12-31T15:30:00Z").toEpochMilli()

        assertEquals(
            Instant.parse("2026-12-31T00:00:00Z").toEpochMilli(),
            MobileGuideWindow.dayStart(now, 0, utc),
        )
        assertEquals(
            Instant.parse("2026-12-29T00:00:00Z").toEpochMilli(),
            MobileGuideWindow.dayStart(now, -2, utc),
        )
        assertEquals(
            Instant.parse("2027-01-07T00:00:00Z").toEpochMilli(),
            MobileGuideWindow.dayStart(now, 7, utc),
        )
        assertEquals(24 * 60, MobileGuideWindow.dayMinutes(Instant.parse("2026-12-31T00:00:00Z").toEpochMilli(), utc))
    }

    @Test
    fun queryBoundsClipsDaysToTwoDaysBackAndSevenDaysAhead() {
        val now = Instant.parse("2026-12-31T15:30:00Z").toEpochMilli()
        val pastDayStart = MobileGuideWindow.dayStart(now, -2, utc)
        val pastDayEnd = MobileGuideWindow.dayStart(now, -1, utc)
        val (pastFrom, pastTo) = MobileGuideWindow.queryBounds(pastDayStart, pastDayEnd, now)
        assertEquals(now - GUIDE_RETENTION_PAST_MS, pastFrom)
        assertEquals(pastDayEnd, pastTo)

        val futureDayStart = MobileGuideWindow.dayStart(now, 7, utc)
        val futureDayEnd = MobileGuideWindow.dayStart(now, 8, utc)
        val (futureFrom, futureTo) = MobileGuideWindow.queryBounds(futureDayStart, futureDayEnd, now)
        assertEquals(futureDayStart, futureFrom)
        assertEquals(now + GUIDE_RETENTION_FUTURE_MS, futureTo)

        // Days outside the retention range collapse to an empty query.
        val olderStart = MobileGuideWindow.dayStart(now, -3, utc)
        val (emptyFrom, emptyTo) = MobileGuideWindow.queryBounds(olderStart, pastDayStart, now)
        assertEquals(emptyFrom, emptyTo)
        val laterStart = MobileGuideWindow.dayStart(now, 8, utc)
        val (laterFrom, laterTo) = MobileGuideWindow.queryBounds(laterStart, laterStart + day, now)
        assertEquals(laterFrom, laterTo)
    }

    @Test
    fun todayQueryKeepsTheWholeDayBecauseRetentionBracketsIt() {
        val now = Instant.parse("2026-12-31T15:30:00Z").toEpochMilli()
        val start = MobileGuideWindow.dayStart(now, 0, utc)
        val end = MobileGuideWindow.dayStart(now, 1, utc)

        val (from, to) = MobileGuideWindow.queryBounds(start, end, now)

        assertEquals(start, from)
        assertEquals(end, to)
    }

    @Test
    fun dstDayUsesTheTrueLocalDayLength() {
        val ny = ZoneId.of("America/New_York")
        val springStart = MobileGuideWindow.dayStart(
            Instant.parse("2026-03-08T12:00:00Z").toEpochMilli(),
            0,
            ny,
        )

        assertEquals(23 * 60, MobileGuideWindow.dayMinutes(springStart, ny))
    }

    @Test
    fun popupBoundsStartAtTodayMidnightAndEndSevenDaysAheadOfNow() {
        val now = Instant.parse("2026-12-31T15:30:00Z").toEpochMilli()

        val (from, to) = MobileGuideWindow.popupBounds(now, utc)

        assertEquals(Instant.parse("2026-12-31T00:00:00Z").toEpochMilli(), from)
        assertEquals(now + GUIDE_RETENTION_FUTURE_MS, to)
        assertEquals(Instant.parse("2027-01-07T15:30:00Z").toEpochMilli(), to)
    }

    @Test
    fun popupProgramsKeepTodaysAiredAndNextSevenDaysOnly() {
        val now = Instant.parse("2026-12-31T15:30:00Z").toEpochMilli()
        fun at(iso: String) = Instant.parse(iso).toEpochMilli()
        fun program(title: String, start: String, stop: String) = Program(
            channelId = "ch",
            epgSourceId = "epg",
            title = title,
            start = at(start),
            stop = at(stop),
        )

        val yesterdayFinished = program("yesterday", "2026-12-30T20:00:00Z", "2026-12-30T21:00:00Z")
        val lateYesterday = program("late", "2026-12-30T23:30:00Z", "2026-12-31T00:30:00Z")
        val todayAired = program("aired", "2026-12-31T08:00:00Z", "2026-12-31T09:00:00Z")
        val live = program("live", "2026-12-31T15:00:00Z", "2026-12-31T16:00:00Z")
        val future = program("future", "2027-01-03T12:00:00Z", "2027-01-03T13:00:00Z")
        val beyond = program("beyond", "2027-01-08T12:00:00Z", "2027-01-08T13:00:00Z")

        val kept = MobileGuideWindow.popupPrograms(
            // Deliberately unsorted input: yesterday-late omitted, straddling live kept only if live.
            listOf(beyond, future, yesterdayFinished, live, lateYesterday, todayAired),
            now,
            utc,
        )

        assertEquals(listOf("aired", "live", "future"), kept.map { it.title })
    }

    @Test
    fun popupProgramsKeepCarryoverProgrammeOnlyWhileStillLive() {
        val now = Instant.parse("2026-12-31T00:15:00Z").toEpochMilli()
        fun at(iso: String) = Instant.parse(iso).toEpochMilli()
        val carryover = Program(
            channelId = "ch",
            epgSourceId = "epg",
            title = "overnight",
            start = at("2026-12-30T23:30:00Z"),
            stop = at("2026-12-31T01:00:00Z"),
        )
        val finishedBeforeToday = Program(
            channelId = "ch",
            epgSourceId = "epg",
            title = "carryover-done",
            start = at("2026-12-30T23:00:00Z"),
            stop = at("2026-12-31T00:05:00Z"),
        )

        val kept = MobileGuideWindow.popupPrograms(listOf(carryover, finishedBeforeToday), now, utc)

        assertEquals(listOf("overnight"), kept.map { it.title })
    }

    @Test
    fun dayKeyChangesAtLocalMidnight() {
        val before = Instant.parse("2026-12-31T23:59:00Z").toEpochMilli()
        val after = Instant.parse("2027-01-01T00:00:00Z").toEpochMilli()

        assertEquals("2026-12-31", MobileGuideWindow.dayKey(before, utc).toString())
        assertEquals("2027-01-01", MobileGuideWindow.dayKey(after, utc).toString())
    }
}
