package com.letstv.app.ui.screen

import com.letstv.app.data.local.GUIDE_RETENTION_FUTURE_MS
import com.letstv.app.data.local.GUIDE_RETENTION_PAST_MS
import com.letstv.app.data.model.Program
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Window policy for the mobile guide: one calendar day is visible at a time and the day strip
 * spans the stored guide retention range (2 days back through 7 days ahead).
 */
internal object MobileGuideWindow {
    private const val DAY_MS = 24L * 60L * 60_000L
    private val PAST_DAYS = (GUIDE_RETENTION_PAST_MS / DAY_MS).toInt()
    private val FUTURE_DAYS = (GUIDE_RETENTION_FUTURE_MS / DAY_MS).toInt()

    /** Calendar-day offsets relative to today that fall inside the retention range. */
    val DAY_OFFSETS: IntRange = -PAST_DAYS..FUTURE_DAYS

    /** Local midnight for the calendar day [dayOffset] days from the one containing [now]. */
    fun dayStart(now: Long, dayOffset: Int, zone: ZoneId = ZoneId.systemDefault()): Long {
        val date = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().plusDays(dayOffset.toLong())
        return date.atStartOfDay(zone).toInstant().toEpochMilli()
    }

    /** Length of the local day starting at [dayStart], which is 23h/25h on DST transitions. */
    fun dayMinutes(dayStart: Long, zone: ZoneId = ZoneId.systemDefault()): Int {
        val nextStart = dayStart(dayStart, 1, zone)
        return ((nextStart - dayStart) / 60_000L).toInt()
    }

    /**
     * Clips the visible day window to the retention bounds so the grid never shows stored rows
     * older than 2 days or newer than 7 days from [now]. Returns an empty range as `from to from`.
     */
    fun queryBounds(windowStart: Long, windowEnd: Long, now: Long): Pair<Long, Long> {
        val from = maxOf(windowStart, now - GUIDE_RETENTION_PAST_MS)
        val to = minOf(windowEnd, now + GUIDE_RETENTION_FUTURE_MS)
        return if (from < to) from to to else from to from
    }

    /**
     * Query bounds for the long-press channel popup: from today's local midnight through 7 days
     * ahead of [now]. Earlier days are deliberately left out; the popup only shows programmes
     * that aired today before live time, then the live block and the next 7 days.
     */
    fun popupBounds(now: Long, zone: ZoneId = ZoneId.systemDefault()): Pair<Long, Long> =
        dayStart(now, 0, zone) to (now + GUIDE_RETENTION_FUTURE_MS)

    /**
     * Filters popup programmes to today's already-aired rows, the live block, and future rows up
     * to the 7-day horizon. A programme carried over from yesterday stays only while it is still
     * live or upcoming; yesterday's finished programmes are dropped.
     */
    fun popupPrograms(
        programs: List<Program>,
        now: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<Program> {
        val todayStart = dayStart(now, 0, zone)
        val horizon = now + GUIDE_RETENTION_FUTURE_MS
        return programs
            .filter { program ->
                program.start < horizon &&
                    (program.start >= todayStart || program.stop > now)
            }
            .sortedBy { it.start }
    }

    /** Local calendar day a programme starts on, used for the popup's day dividers. */
    fun dayKey(epochMillis: Long, zone: ZoneId = ZoneId.systemDefault()): LocalDate =
        Instant.ofEpochMilli(epochMillis).atZone(zone).toLocalDate()
}
