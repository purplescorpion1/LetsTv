package com.letstv.app.data.recording

import com.letstv.app.data.model.Program
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingPlannerTest {

    private val minute = 60_000L
    private val base = 1_700_000_000_000L

    private fun program(startOffsetMinutes: Long, durationMinutes: Long): Program = Program(
        channelId = "ch1",
        epgSourceId = "epg",
        title = "The News",
        start = base + startOffsetMinutes * minute,
        stop = base + (startOffsetMinutes + durationMinutes) * minute,
    )

    @Test
    fun futureProgrammeGetsPaddingOnBothSides() {
        val window = RecordingPlanner.programWindow(program(30, 60), 2, 2, base)!!
        assertEquals(base + 28 * minute, window.startAt)
        assertEquals(base + 92 * minute, window.stopAt)
        assertFalse(window.startsNow)
    }

    @Test
    fun alreadyStartedProgrammeStartsImmediatelyAndKeepsTheTail() {
        val window = RecordingPlanner.programWindow(program(-10, 60), 2, 2, base)!!
        assertEquals(base, window.startAt)
        assertEquals(base + 52 * minute, window.stopAt)
        assertTrue(window.startsNow)
    }

    @Test
    fun programmeInsideItsLeadInStartsImmediately() {
        val window = RecordingPlanner.programWindow(program(1, 30), 2, 2, base)!!
        assertEquals(base, window.startAt)
        assertEquals(base + 33 * minute, window.stopAt)
        assertTrue(window.startsNow)
    }

    @Test
    fun finishedProgrammeIsRejected() {
        assertNull(RecordingPlanner.programWindow(program(-90, 60), 2, 2, base))
        // Ends inside the overrun window: still recordable until stopAt.
        val edge = RecordingPlanner.programWindow(program(-61, 60), 2, 2, base)
        assertEquals(base + 1 * minute, edge?.stopAt)
    }

    @Test
    fun paddingIsClampedToTenMinutes() {
        val window = RecordingPlanner.programWindow(program(50, 30), 50, 50, base)!!
        assertEquals(base + 40 * minute, window.startAt)
        assertEquals(base + 90 * minute, window.stopAt)
    }

    @Test
    fun manualWindowHandlesFuturePastStartAndInvalidRanges() {
        val future = RecordingPlanner.manualWindow(base + 10 * minute, base + 70 * minute, base)!!
        assertEquals(base + 10 * minute, future.startAt)
        assertFalse(future.startsNow)

        val started = RecordingPlanner.manualWindow(base - 5 * minute, base + 30 * minute, base)!!
        assertEquals(base, started.startAt)
        assertTrue(started.startsNow)

        assertNull(RecordingPlanner.manualWindow(base + 10 * minute, base + 5 * minute, base))
        assertNull(RecordingPlanner.manualWindow(base - 20 * minute, base - 1 * minute, base))
    }
}
