package com.letstv.app.ui.tv

import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.Program

/** Pure TV guide maths kept away from Compose so the navigation rules are unit-testable. */
internal object TvGuideMath {

    private const val DEFAULT_PAST_MINUTES = 6 * 60
    private const val DEFAULT_FUTURE_MINUTES = 24 * 60
    private const val STEP_MS = 30 * 60_000L

    private val VOD_EXTENSIONS = listOf(".mp4", ".m4v", ".mkv", ".webm", ".mov", ".avi")
    private val VOD_GROUP_HINTS = listOf("vod", "movie", "movies", "film", "films")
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
     * Timeline bounds for the guide: every programme of the visible channels, always keeping a
     * margin around [now], snapped to half-hour boundaries so the ruler marks line up with blocks.
     */
    fun timelineBounds(
        channels: List<Channel>,
        guide: Map<String, List<Program>>,
        now: Long,
    ): Pair<Long, Long> {
        var earliest = Long.MAX_VALUE
        var latest = Long.MIN_VALUE
        channels.forEach { channel ->
            guide[channel.guideKey].orEmpty().forEach { program ->
                if (program.start < earliest) earliest = program.start
                if (program.stop > latest) latest = program.stop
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
        while (start < end) {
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

    /** A channel counts as VOD when it points at a movie file or its group names a VOD section. */
    fun isVodChannel(channel: Channel): Boolean {
        if (channel.manifestType?.lowercase() in setOf("mp4", "vod")) return true
        val path = channel.url.substringBefore('?').substringBefore('#').lowercase()
        if (VOD_EXTENSIONS.any { path.endsWith(it) }) return true
        val group = channel.groupTitle.orEmpty().lowercase()
        return VOD_GROUP_HINTS.any { group.contains(it) }
    }

    private fun ceilDiv(value: Long, step: Long): Long = -Math.floorDiv(-value, step)
}
