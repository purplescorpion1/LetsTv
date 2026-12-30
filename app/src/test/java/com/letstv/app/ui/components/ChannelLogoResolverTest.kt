package com.letstv.app.ui.components

import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.LogoPreference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChannelLogoResolverTest {

    @Test
    fun preferPlaylistUsesPlaylistFirstThenEpgAsFallback() {
        assertEquals(
            listOf("https://cdn.example/playlist.png", "https://epg.example/logo.png"),
            resolveLogoUrls(
                preference = LogoPreference.PLAYLIST,
                playlistLogo = "https://cdn.example/playlist.png",
                epgLogo = "https://epg.example/logo.png",
            ),
        )
    }

    @Test
    fun preferEpgUsesEpgFirstThenPlaylistAsFallback() {
        assertEquals(
            listOf("https://epg.example/logo.png", "https://cdn.example/playlist.png"),
            resolveLogoUrls(
                preference = LogoPreference.EPG,
                playlistLogo = "https://cdn.example/playlist.png",
                epgLogo = "https://epg.example/logo.png",
            ),
        )
    }

    @Test
    fun missingPreferredSourceFallsBackToTheOtherSource() {
        assertEquals(
            listOf("https://epg.example/logo.png"),
            resolveLogoUrls(LogoPreference.PLAYLIST, null, "https://epg.example/logo.png"),
        )
        assertEquals(
            listOf("https://cdn.example/playlist.png"),
            resolveLogoUrls(LogoPreference.EPG, "https://cdn.example/playlist.png", null),
        )
        assertEquals(
            listOf("https://cdn.example/playlist.png"),
            resolveLogoUrls(LogoPreference.PLAYLIST, "https://cdn.example/playlist.png", "   "),
        )
    }

    @Test
    fun blankAndDuplicateUrlsCollapse() {
        assertEquals(
            listOf("https://cdn.example/same.png"),
            resolveLogoUrls(
                LogoPreference.EPG,
                "https://cdn.example/same.png",
                "https://cdn.example/same.png",
            ),
        )
        assertTrue(
            resolveLogoUrls(LogoPreference.PLAYLIST, "", "   ").isEmpty(),
        )
        assertTrue(
            resolveLogoUrls(LogoPreference.EPG, null, null).isEmpty(),
        )
    }

    @Test
    fun contextResolvesByGuideKeyAndPreference() {
        val channel = Channel(
            id = "c1",
            playlistId = "p1",
            name = "BBC One",
            url = "https://stream.example/bbc1",
            logoUrl = "https://cdn.example/bbc1.png",
            tvgId = "bbc1",
        )
        val context = ChannelLogoContext(
            playlistId = "p1",
            preference = LogoPreference.EPG,
            epgLogos = mapOf("bbc1" to "https://epg.example/bbc1.png"),
        )

        assertEquals(
            listOf("https://epg.example/bbc1.png", "https://cdn.example/bbc1.png"),
            context.resolve(channel),
        )
        assertEquals(
            emptyList<String>(),
            ChannelLogoContext("p1").resolve(channel.copy(logoUrl = null)),
        )
    }
}
