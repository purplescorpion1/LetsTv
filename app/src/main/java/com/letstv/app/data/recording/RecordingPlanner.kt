package com.letstv.app.data.recording

import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.Program
import com.letstv.app.data.model.RecordingStatus
import com.letstv.app.data.model.RecordingTask
import java.util.UUID

/** The concrete capture window a recording will run for. */
internal data class RecordingWindow(
    val startAt: Long,
    val stopAt: Long,
    val startsNow: Boolean,
)

/**
 * Pure recording window arithmetic, kept away from Android so the padding and already-started
 * rules are unit-testable.
 */
internal object RecordingPlanner {

    const val MAX_PAD_MINUTES = 10

    /**
     * Window for an EPG programme: programme start minus [padBeforeMinutes] through programme stop
     * plus [padAfterMinutes]. A programme that already started (or whose padded lead-in already
     * passed) starts immediately; a programme whose padded end already passed yields null.
     */
    fun programWindow(
        program: Program,
        padBeforeMinutes: Int,
        padAfterMinutes: Int,
        now: Long,
    ): RecordingWindow? {
        val padBefore = padBeforeMinutes.coerceIn(0, MAX_PAD_MINUTES) * 60_000L
        val padAfter = padAfterMinutes.coerceIn(0, MAX_PAD_MINUTES) * 60_000L
        val stopAt = program.stop + padAfter
        if (stopAt <= now) return null
        val scheduledStart = program.start - padBefore
        val startAt = maxOf(scheduledStart, now)
        return RecordingWindow(startAt, stopAt, startsNow = scheduledStart <= now)
    }

    /**
     * Window for a manual recording. A start in the past records immediately until [stopAt]; an
     * end in the past or before the start is rejected.
     */
    fun manualWindow(startAt: Long, stopAt: Long, now: Long): RecordingWindow? {
        if (stopAt <= now) return null
        if (stopAt <= startAt) return null
        val start = maxOf(startAt, now)
        return RecordingWindow(start, stopAt, startsNow = startAt <= now)
    }

    fun newTask(
        playlistId: String,
        channel: Channel,
        title: String,
        programTitle: String?,
        window: RecordingWindow,
        now: Long,
        programStartAt: Long? = null,
    ): RecordingTask = RecordingTask(
        id = UUID.randomUUID().toString(),
        playlistId = playlistId,
        channel = channel,
        title = title,
        programTitle = programTitle,
        programStartAt = programStartAt,
        startAt = window.startAt,
        stopAt = window.stopAt,
        createdAt = now,
        status = RecordingStatus.SCHEDULED,
    )
}
