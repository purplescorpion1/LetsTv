package com.letstv.app.ui.tv

import com.letstv.app.data.local.GUIDE_RETENTION_FUTURE_MS
import com.letstv.app.data.local.GUIDE_RETENTION_PAST_MS
import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.Program

/** Pure TV guide maths kept away from Compose so the navigation rules are unit-testable. */
internal object TvGuideMath {

    private const val DEFAULT_PAST_MINUTES = 6 * 60
    private const val DEFAULT_FUTURE_MINUTES = 24 * 60
    private const val STEP_MS = 30 * 60_000L
    private const val MAX_TIMELINE_PAST_MS = GUIDE_RETENTION_PAST_MS
    private const val MAX_TIMELINE_FUTURE_MS = GUIDE_RETENTION_FUTURE_MS
    private const val MAX_DUMMY_PROGRAMMES = 240

    private const val HOUR_MS = 60 * 60_000L
    const val DUMMY_EPG_SOURCE = "__no_epg__"

    /** Index of the programme airing at [now]; nearest upcoming, else the last past one. */
    fun liveProgramIndex(programs: List<Program>, now: Long): Int {
        if (programs.isEmpty()) return -1
        val live = programs.indexOfFirst { it.isLiveAt(now) }
        if (live >= 0) return live
        val upcoming = programs.indexOfFirst { it.start > now }
        return if (upcoming >= 0) upcoming else programs.lastIndex
    }

    /** Index of the programme covering [at], else the programme whose start/stop is closest. */
    fun nearestProgramIndex(programs: List<Program>, at: Long): Int {
        if (programs.isEmpty()) return -1
        val live = programs.indexOfFirst { at >= it.start && at < it.stop }
        if (live >= 0) return live
        var best = 0
        var bestDistance = Long.MAX_VALUE
        programs.forEachIndexed { index, program ->
            val distance = when {
                at < program.start -> program.start - at
                else -> at - program.stop + 1
            }
            if (distance < bestDistance) {
                bestDistance = distance
                best = index
            }
        }
        return best
    }

    /**
     * Timeline bounds for the guide: programmes of the visible channels clipped to a sane window
     * around [now], always keeping a margin around it, snapped to half-hour boundaries so the
     * ruler marks line up with blocks. Bogus far-past/far-future EPG timestamps (common in IPTV
     * XMLTV dumps) are ignored so the grid can never grow unbounded.
     */
    fun timelineBounds(
        channels: List<Channel>,
        guide: Map<String, List<Program>>,
        now: Long,
    ): Pair<Long, Long> {
        val allowedStart = now - MAX_TIMELINE_PAST_MS
        val allowedEnd = now + MAX_TIMELINE_FUTURE_MS
        var earliest = Long.MAX_VALUE
        var latest = Long.MIN_VALUE
        channels.forEach { channel ->
            guide[channel.guideKey].orEmpty().forEach { program ->
                if (program.stop <= program.start) return@forEach
                val start = maxOf(program.start, allowedStart)
                val stop = minOf(program.stop, allowedEnd)
                if (stop <= start) return@forEach
                if (start < earliest) earliest = start
                if (stop > latest) latest = stop
            }
        }
        if (earliest == Long.MAX_VALUE || latest == Long.MIN_VALUE) {
            earliest = now - DEFAULT_PAST_MINUTES * 60_000L
            latest = now + DEFAULT_FUTURE_MINUTES * 60_000L
        }
        earliest = minOf(earliest, now - 60 * 60_000L)
        latest = maxOf(latest, now + 6 * 60 * 60_000L)
        val origin = Math.floorDiv(earliest, STEP_MS) * STEP_MS
        val end = ceilDiv(latest, STEP_MS) * STEP_MS
        return origin to maxOf(end, origin + STEP_MS * 2)
    }

    /**
     * Clips a programme to the visible timeline and returns its start/end in minutes from
     * [origin], or null when it lies entirely outside the timeline.
     */
    fun clippedProgramMinutes(
        origin: Long,
        timelineEnd: Long,
        programStart: Long,
        programStop: Long,
    ): Pair<Float, Float>? {
        if (programStop <= programStart || programStop <= origin || programStart >= timelineEnd) {
            return null
        }
        val start = maxOf(programStart, origin)
        val stop = minOf(programStop, timelineEnd)
        return ((start - origin) / 60_000.0).toFloat() to ((stop - origin) / 60_000.0).toFloat()
    }

    /** Ruler label spacing: always half-hour ticks, including on multi-day timelines. */
    @Suppress("UNUSED_PARAMETER")
    fun tickStepMinutes(totalMinutes: Int): Int = 30

    /**
     * Timestamp shown in the TV guide ruler header: the wall clock at live, otherwise the
     * timeline cursor so the date label rolls over when browsing crosses midnight.
     */
    fun rulerHeaderTime(atLive: Boolean, now: Long, focusTime: Long): Long =
        if (atLive) now else focusTime

    /**
     * Tracks one D-pad Left hold. A hold that starts in the future keeps stepping backward until
     * it reaches live (now), then stops; a fresh press is required before the hold can enter the
     * past. A hold that starts at live may still enter and scroll through the past.
     */
    internal class LeftHoldTracker {
        var active: Boolean = false
            private set
        var startedAtLive: Boolean = false
            private set
        var stoppedAtLive: Boolean = false
            private set

        fun begin(atLive: Boolean) {
            active = true
            startedAtLive = atLive
            stoppedAtLive = false
        }

        /** True when a repeat event should perform another backward step. */
        fun allowRepeat(atLive: Boolean): Boolean {
            if (!active) return false
            if (!startedAtLive && atLive) {
                stoppedAtLive = true
                return false
            }
            return !stoppedAtLive
        }

        /** Record the cursor state after a step; reaching live ends a future-started hold. */
        fun recordStep(atLive: Boolean) {
            if (active && !startedAtLive && atLive) stoppedAtLive = true
        }

        fun end() {
            active = false
            stoppedAtLive = false
        }
    }

    /**
     * Left/Right EPG cursor movement: jump to the next/previous programme when that boundary is
     * within one hour, otherwise advance the timeline cursor by exactly one hour.
     */
    fun horizontalStepTarget(
        programs: List<Program>,
        currentTime: Long,
        delta: Int,
        minTime: Long,
        maxTime: Long,
    ): Long {
        if (delta == 0) return currentTime
        if (programs.isEmpty()) {
            return (currentTime + delta * HOUR_MS).coerceIn(minTime, maxTime)
        }
        val raw = if (delta > 0) {
            val nextStart = programs.firstOrNull { it.start > currentTime }?.start
            if (nextStart != null && nextStart - currentTime <= HOUR_MS) {
                nextStart
            } else {
                currentTime + HOUR_MS
            }
        } else {
            val containing = programs.indexOfFirst { currentTime >= it.start && currentTime < it.stop }
            val previousStart = when {
                containing > 0 -> programs[containing - 1].start
                containing == 0 -> null
                else -> {
                    val lastBefore = programs.indexOfLast { it.start < currentTime }
                    if (lastBefore >= 0) programs[lastBefore].start else null
                }
            }
            if (previousStart != null && previousStart < currentTime &&
                currentTime - previousStart <= HOUR_MS
            ) {
                previousStart
            } else {
                currentTime - HOUR_MS
            }
        }
        return raw.coerceIn(minTime, maxTime)
    }

    /**
     * Synthetic hourly "No information" programmes aligned to the top of each hour for a channel
     * that has no EPG rows at all.
     */
    fun dummyPrograms(guideKey: String, origin: Long, end: Long): List<Program> {
        if (end <= origin) return emptyList()
        val firstHour = Math.floorDiv(origin, HOUR_MS) * HOUR_MS
        val out = ArrayList<Program>()
        var start = firstHour
        while (start < end && out.size < MAX_DUMMY_PROGRAMMES) {
            out.add(
                Program(
                    channelId = guideKey,
                    epgSourceId = DUMMY_EPG_SOURCE,
                    title = "No information",
                    start = start,
                    stop = start + HOUR_MS,
                ),
            )
            start += HOUR_MS
        }
        return out
    }

    /**
     * A channel counts as VOD only when its stream URL points at an `.mp4` file, or the playlist
     * explicitly tags it as VOD: a `VOD` group-title token or an mp4/vod manifest type. No other
     * group-title heuristics (Movies, Films and the like) are treated as VOD.
     */
    fun isVodChannel(channel: Channel): Boolean {
        if (channel.manifestType?.lowercase() in setOf("mp4", "vod")) return true
        val path = channel.url.substringBefore('?').substringBefore('#').lowercase()
        if (path.endsWith(".mp4")) return true
        val group = channel.groupTitle.orEmpty().lowercase()
        return group.split(NON_ALPHANUMERIC).any { it == "vod" }
    }

    private val NON_ALPHANUMERIC = Regex("[^a-z0-9]+")

    private fun ceilDiv(value: Long, step: Long): Long = -Math.floorDiv(-value, step)
}
