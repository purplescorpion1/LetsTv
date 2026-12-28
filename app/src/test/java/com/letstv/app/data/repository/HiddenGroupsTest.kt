package com.letstv.app.data.repository

import com.letstv.app.data.model.Channel
import org.junit.Assert.assertEquals
import org.junit.Test

class HiddenGroupsTest {

    private fun channel(id: String, group: String?): Channel =
        Channel(id = id, playlistId = "p", name = id, url = "http://example.com/$id", groupTitle = group)

    @Test
    fun hiddenGroupsAreRemovedAndNullGroupsStay() {
        val channels = listOf(
            channel("1", "News"),
            channel("2", "Sports"),
            channel("3", null),
            channel("4", "News"),
        )

        val visible = channels.filterOutHiddenGroups(setOf("News"))

        assertEquals(listOf("2", "3"), visible.map { it.id })
    }

    @Test
    fun emptyHiddenSetKeepsEverything() {
        val channels = listOf(channel("1", "News"), channel("2", null))

        assertEquals(listOf("1", "2"), channels.filterOutHiddenGroups(emptySet()).map { it.id })
    }
}
