package com.letstv.app.data.local

import com.letstv.app.data.model.Playlist
import com.letstv.app.data.model.PlaylistOrder
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaylistJsonTest {

    @Test
    fun roundTripKeepsDisplayOrdersAndPasswordFields() {
        val original = Playlist(
            id = "p1",
            name = "News",
            url = "https://example.com/news.m3u",
            groupOrder = PlaylistOrder.AS_PLAYLIST,
            channelOrder = PlaylistOrder.ALPHABETICAL,
            passwordSalt = "c2FsdA==",
            passwordHash = "aGFzaA==",
        )

        val decoded = JsonCodec.playlistFromJson(JsonCodec.playlistToJson(original))

        assertEquals(PlaylistOrder.AS_PLAYLIST, decoded.groupOrder)
        assertEquals(PlaylistOrder.ALPHABETICAL, decoded.channelOrder)
        assertEquals("c2FsdA==", decoded.passwordSalt)
        assertEquals("aGFzaA==", decoded.passwordHash)
    }

    @Test
    fun legacyRecordWithoutNewFieldsFallsBackToDefaults() {
        val legacy = JSONObject()
            .put("id", "p2")
            .put("name", "Old")
            .put("url", "https://example.com/old.m3u")
            .put("channelCount", 12)

        val decoded = JsonCodec.playlistFromJson(legacy)

        assertEquals(PlaylistOrder.ALPHABETICAL, decoded.groupOrder)
        assertEquals(PlaylistOrder.AS_PLAYLIST, decoded.channelOrder)
        assertNull(decoded.passwordSalt)
        assertNull(decoded.passwordHash)
        assertEquals(12, decoded.channelCount)
    }

    @Test
    fun unknownOrderValueFallsBackInsteadOfFailingTheWholeLibrary() {
        val stored = JsonCodec.playlistToJson(
            Playlist(id = "p3", name = "Future", url = "https://example.com/f.m3u"),
        )
        stored.put("groupOrder", "NEW_MODE_FROM_A_LATER_BUILD")

        val decoded = JsonCodec.playlistFromJson(stored)

        assertEquals(PlaylistOrder.ALPHABETICAL, decoded.groupOrder)
    }

    @Test
    fun playlistArrayRoundTripPreservesOrderAndManyPlaylists() {
        val playlists = listOf(
            Playlist(
                id = "a",
                name = "A",
                url = "https://example.com/a.m3u",
                groupOrder = PlaylistOrder.AS_PLAYLIST,
            ),
            Playlist(
                id = "b",
                name = "B",
                url = "https://example.com/b.m3u",
                channelOrder = PlaylistOrder.ALPHABETICAL,
            ),
        )

        val decoded = JsonCodec.playlistsFromJson(
            JSONArray(JsonCodec.playlistsToJson(playlists).toString()),
        )

        assertEquals(listOf("a", "b"), decoded.map { it.id })
        assertEquals(PlaylistOrder.AS_PLAYLIST, decoded[0].groupOrder)
        assertEquals(PlaylistOrder.ALPHABETICAL, decoded[1].channelOrder)
    }
}
