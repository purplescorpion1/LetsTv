package com.letstv.app.data.local

import com.letstv.app.data.model.EpgKind
import com.letstv.app.data.model.EpgSource
import com.letstv.app.data.model.LogoPreference
import com.letstv.app.data.model.Playlist
import com.letstv.app.data.model.PlaylistKind
import com.letstv.app.data.model.PlaylistOrder
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    fun roundTripKeepsHiddenGroups() {
        val original = Playlist(
            id = "p5",
            name = "Groups",
            url = "https://example.com/groups.m3u",
            hiddenGroups = setOf("News", "Sports"),
        )

        val decoded = JsonCodec.playlistFromJson(JsonCodec.playlistToJson(original))

        assertEquals(setOf("News", "Sports"), decoded.hiddenGroups)
    }

    @Test
    fun roundTripKeepsLogoPreferenceAndDefaultsToPlaylist() {
        val original = Playlist(
            id = "p6",
            name = "Logos",
            url = "https://example.com/logos.m3u",
            logoPreference = LogoPreference.EPG,
        )

        val decoded = JsonCodec.playlistFromJson(JsonCodec.playlistToJson(original))

        assertEquals(LogoPreference.EPG, decoded.logoPreference)
        assertEquals(LogoPreference.PLAYLIST, Playlist(
            id = "p7",
            name = "Default",
            url = "https://example.com/default.m3u",
        ).logoPreference)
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
        assertEquals(PlaylistKind.M3U, decoded.kind)
        assertNull(decoded.xtreamServer)
        assertNull(decoded.xtreamUsername)
        assertNull(decoded.xtreamPassword)
        assertNull(decoded.stalkerServer)
        assertNull(decoded.stalkerMac)
        assertTrue(decoded.stalkerEpg)
        assertEquals(12, decoded.channelCount)
        assertTrue(decoded.hiddenGroups.isEmpty())
        assertEquals(LogoPreference.PLAYLIST, decoded.logoPreference)
    }

    @Test
    fun roundTripKeepsXtreamKindAndCredentials() {
        val original = Playlist(
            id = "x1",
            name = "Panel",
            url = "http://panel.example.com:8080",
            kind = PlaylistKind.XTREAM,
            xtreamServer = "http://panel.example.com:8080",
            xtreamUsername = "alice",
            xtreamPassword = "s3cret",
        )

        val decoded = JsonCodec.playlistFromJson(JsonCodec.playlistToJson(original))

        assertEquals(PlaylistKind.XTREAM, decoded.kind)
        assertTrue(decoded.isXtream)
        assertEquals("http://panel.example.com:8080", decoded.xtreamServer)
        assertEquals("alice", decoded.xtreamUsername)
        assertEquals("s3cret", decoded.xtreamPassword)
        assertEquals("http://panel.example.com:8080", decoded.url)
    }

    @Test
    fun roundTripKeepsStalkerIdentityAndPortalGuideFlag() {
        val original = Playlist(
            id = "s1",
            name = "Portal",
            url = "http://portal.example.com:8080",
            kind = PlaylistKind.STALKER,
            stalkerServer = "http://portal.example.com:8080",
            stalkerMac = "00:1A:79:12:34:56",
            stalkerUsername = "alice",
            stalkerPassword = "s3cret",
            stalkerDeviceId = "DEV1",
            stalkerDeviceId2 = "DEV2",
            stalkerSerial = "SER1234567890",
            stalkerEpg = false,
        )

        val decoded = JsonCodec.playlistFromJson(JsonCodec.playlistToJson(original))

        assertEquals(PlaylistKind.STALKER, decoded.kind)
        assertTrue(decoded.isStalker)
        assertEquals("http://portal.example.com:8080", decoded.stalkerServer)
        assertEquals("00:1A:79:12:34:56", decoded.stalkerMac)
        assertEquals("alice", decoded.stalkerUsername)
        assertEquals("s3cret", decoded.stalkerPassword)
        assertEquals("DEV1", decoded.stalkerDeviceId)
        assertEquals("DEV2", decoded.stalkerDeviceId2)
        assertEquals("SER1234567890", decoded.stalkerSerial)
        assertFalse(decoded.stalkerEpg)
        assertEquals("http://portal.example.com:8080", decoded.url)
    }

    @Test
    fun roundTripKeepsThePortalGuideKind() {
        val source = EpgSource(
            id = "e1",
            name = "Portal EPG",
            url = "http://portal.example.com:8080",
            playlistIds = listOf("s1"),
            kind = EpgKind.STALKER,
        )

        val decoded = JsonCodec.epgFromJson(JsonCodec.epgToJson(source))

        assertEquals(EpgKind.STALKER, decoded.kind)
        assertTrue(decoded.isStalker)
        assertEquals(listOf("s1"), decoded.playlistIds)
    }

    @Test
    fun unknownKindFallsBackToM3u() {
        val stored = JsonCodec.playlistToJson(
            Playlist(id = "p4", name = "Future", url = "https://example.com/f.m3u"),
        )
        stored.put("kind", "SOMETHING_NEW")

        assertEquals(PlaylistKind.M3U, JsonCodec.playlistFromJson(stored).kind)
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
    fun unknownLogoPreferenceFallsBackToPlaylist() {
        val stored = JsonCodec.playlistToJson(
            Playlist(id = "p8", name = "Future", url = "https://example.com/f.m3u"),
        )
        stored.put("logoPreference", "SOMETHING_NEW")

        assertEquals(LogoPreference.PLAYLIST, JsonCodec.playlistFromJson(stored).logoPreference)
    }

    @Test
    fun libraryOrderJsonRoundTripKeepsModeAndManualOrder() {
        val stored = JsonCodec.playlistLibraryOrderToJson(
            mode = com.letstv.app.data.model.PlaylistLibraryOrder.MANUAL,
            manualOrder = listOf("b", "a"),
        )

        val (mode, order) = JsonCodec.playlistLibraryOrderFromJson(stored)

        assertEquals(com.letstv.app.data.model.PlaylistLibraryOrder.MANUAL, mode)
        assertEquals(listOf("b", "a"), order)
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
