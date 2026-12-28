package com.letstv.app.ui.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlayerChannelStepTest {

    private val channels = listOf("a", "b", "c")

    @Test
    fun nextMovesDownThePlaylist() {
        assertEquals("b", channelAtStep(channels, "a", 1))
        assertEquals("c", channelAtStep(channels, "b", 1))
    }

    @Test
    fun previousMovesUpThePlaylist() {
        assertEquals("b", channelAtStep(channels, "c", -1))
        assertEquals("a", channelAtStep(channels, "b", -1))
    }

    @Test
    fun nextFromBottomWrapsToTop() {
        assertEquals("a", channelAtStep(channels, "c", 1))
    }

    @Test
    fun previousFromTopWrapsToBottom() {
        assertEquals("c", channelAtStep(channels, "a", -1))
    }

    @Test
    fun singleChannelStaysOnItself() {
        assertEquals("only", channelAtStep(listOf("only"), "only", 1))
        assertEquals("only", channelAtStep(listOf("only"), "only", -1))
    }

    @Test
    fun emptyListHasNoTarget() {
        assertNull(channelAtStep(emptyList(), "a", 1))
        assertNull(channelAtStep(emptyList(), "a", -1))
    }

    @Test
    fun missingCurrentForwardStartsAtTopAndBackwardAtBottom() {
        assertEquals("a", channelAtStep(channels, "hidden", 1))
        assertEquals("c", channelAtStep(channels, "hidden", -1))
    }
}
