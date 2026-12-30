package com.letstv.app.data.model

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaylistLibraryOrderTest {

    private fun playlist(id: String, name: String, createdAt: Long) = Playlist(
        id = id,
        name = name,
        url = "https://example.com/$id.m3u",
        createdAt = createdAt,
    )

    private val stored = listOf(
        playlist("c", "Zulu", 300L),
        playlist("a", "alpha", 100L),
        playlist("b", "Bravo", 200L),
    )

    @Test
    fun alphabeticalSortsCurrentPlaylistsByNameCaseInsensitively() {
        val ordered = orderPlaylists(stored, PlaylistLibraryOrder.ALPHABETICAL, emptyList())

        assertEquals(listOf("a", "b", "c"), ordered.map { it.id })
    }

    @Test
    fun manualOrderPreservesPersistedArrangement() {
        val ordered = orderPlaylists(
            stored,
            PlaylistLibraryOrder.MANUAL,
            listOf("c", "a", "b"),
        )

        assertEquals(listOf("c", "a", "b"), ordered.map { it.id })
    }

    @Test
    fun manualOrderAppendsNewPlaylistsBelowListedOnesInCreationOrder() {
        val withNew = stored + listOf(
            playlist("d", "Delta", 50L),
            playlist("e", "Echo", 400L),
        )
        val ordered = orderPlaylists(
            withNew,
            PlaylistLibraryOrder.MANUAL,
            listOf("b", "a"),
        )

        // Listed ids keep their manual positions; unlisted (including a newly added playlist)
        // follow in creation order at the bottom.
        assertEquals(listOf("b", "a", "d", "c", "e"), ordered.map { it.id })
    }

    @Test
    fun upcomingPlaylistsSortIntoAlphabeticalOrderWithoutManualState() {
        val future = stored + playlist("0", "aaa First", 999L)
        val ordered = orderPlaylists(future, PlaylistLibraryOrder.ALPHABETICAL, emptyList())

        assertEquals("0", ordered.first().id)
    }
}
