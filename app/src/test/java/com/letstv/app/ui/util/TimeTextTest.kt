package com.letstv.app.ui.util

import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimeTextTest {

    @Test
    fun formatRefreshTimeReturnsNeverWhenUnrefreshed() {
        assertEquals("Never", formatRefreshTime(0L, nowMillis = 1_700_000_000_000L))
    }

    @Test
    fun formatRefreshTimeFormatsSameDayWithTodayPrefix() {
        val zone = ZoneId.systemDefault()
        val now = LocalDateTime.of(2026, 12, 15, 18, 30).atZone(zone).toInstant().toEpochMilli()
        val refreshed = LocalDateTime.of(2026, 12, 15, 9, 15).atZone(zone).toInstant().toEpochMilli()

        val formatted = formatRefreshTime(refreshed, nowMillis = now)

        assertTrue(formatted.startsWith("Today, "))
        assertTrue(formatted.contains("9:15"))
    }

    @Test
    fun formatClockAndRangesHonour24HourSetting() {
        val zone = ZoneId.systemDefault()
        val start = LocalDateTime.of(2026, 12, 15, 19, 5).atZone(zone).toInstant().toEpochMilli()
        val stop = LocalDateTime.of(2026, 12, 15, 20, 0).atZone(zone).toInstant().toEpochMilli()

        assertEquals("19:05", formatClock(start, hour24 = true))
        assertEquals("19:05 – 20:00", formatRange(start, stop, hour24 = true))
        assertEquals("19:05 – 20:00", formatRangeCompact(start, stop, hour24 = true))
        assertEquals("19:05–20:00", formatRangeTerse(start, stop, hour24 = true))
    }

    @Test
    fun formatRulerHeaderPutsTimeFirstAndDateAfter() {
        val zone = ZoneId.systemDefault()
        val beforeMidnight = LocalDateTime.of(2026, 12, 31, 23, 30)
            .atZone(zone).toInstant().toEpochMilli()
        val afterMidnight = LocalDateTime.of(2027, 1, 1, 0, 30)
            .atZone(zone).toInstant().toEpochMilli()

        val before = formatRulerHeader(beforeMidnight, hour24 = true)
        val after = formatRulerHeader(afterMidnight, hour24 = true)

        assertEquals("23:30 · ${formatDay(beforeMidnight)}", before)
        assertEquals("00:30 · ${formatDay(afterMidnight)}", after)
        assertFalse(before == after)
        assertTrue(after.endsWith(formatDay(afterMidnight)))
    }

    @Test
    fun formatRefreshTimeIncludesDateForPreviousDays() {
        val zone = ZoneId.systemDefault()
        val now = LocalDateTime.of(2026, 12, 15, 18, 30).atZone(zone).toInstant().toEpochMilli()
        val refreshed = LocalDateTime.of(2026, 12, 13, 21, 5).atZone(zone).toInstant().toEpochMilli()

        val formatted = formatRefreshTime(refreshed, nowMillis = now)

        assertFalse(formatted.startsWith("Today"))
        assertTrue(formatted.contains("2026"))
        assertTrue(formatted.contains("9:05"))
    }
}
