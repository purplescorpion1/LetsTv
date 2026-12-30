package com.letstv.app.data.remote

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class M3uParserTest {

    private val parser = M3uParser()

    @Test
    fun resolvesRelativeUrlsAgainstTheFinalRedirectUrl() {
        val content = """
            #EXTM3U
            #KODIPROP:inputstream.adaptive.manifest_type=mpd
            #EXTINF:-1 tvg-id="news" tvg-logo="logos/news.png" group-title="News;Local",News One
            streams/news.m3u8|User-Agent=Test%20Agent&Referer=https%3A%2F%2Fexample.com%2F
        """.trimIndent()

        val channel = parser.parse(
            content = content,
            playlistId = "playlist",
            baseUrl = "https://provider.example/live/list.m3u?token=hidden",
        ).single()

        assertEquals("News One", channel.name)
        assertEquals("https://provider.example/live/streams/news.m3u8", channel.url)
        assertEquals("https://provider.example/live/logos/news.png", channel.logoUrl)
        assertEquals("News", channel.groupTitle)
        assertEquals("mpd", channel.manifestType)
        assertEquals("Test Agent", channel.headers["User-Agent"])
        assertEquals("https://example.com/", channel.headers["Referer"])
    }

    @Test
    fun acceptsUrlOnlyPlaylistsAndResolvesProtocolRelativeUrls() {
        val content = """
            #EXTM3U
            //media.example/live/one.m3u8
            https://other.example/two.m3u8
        """.trimIndent()

        val channels = parser.parse(
            content = content,
            playlistId = "playlist",
            baseUrl = "https://provider.example/list.m3u",
        )

        assertEquals(2, channels.size)
        assertEquals("https://media.example/live/one.m3u8", channels[0].url)
        assertEquals("https://other.example/two.m3u8", channels[1].url)
    }

    @Test
    fun keepsKodiPropertiesWhenTheyFollowExtInf() {
        val content = """
            #EXTM3U
            #EXTINF:-1,Movie
            #KODIPROP:inputstream.adaptive.license_type=clearkey
            #KODIPROP:inputstream.adaptive.license_key=abc123
            https://media.example/movie.mpd
        """.trimIndent()

        val channel = parser.parse(content, "playlist").single()

        assertEquals("clearkey", channel.licenseType)
        assertEquals("abc123", channel.licenseKey)
    }

    @Test
    fun splitsPipeAndAmpersandSeparatedKodiStreamHeaders() {
        val content = """
            #EXTM3U
            #EXTINF:-1 tvg-name="Channel 5",5
            #KODIPROP:inputstream.adaptive.license_type=clearkey
            #KODIPROP:inputstream.adaptive.license_key=b46a7a9372b43ecb9fe9fc77ebcb3f2c:ebfa4ce97a6ef6516bbb07056e9d50f0
            #KODIPROP:inputstream.adaptive.manifest_type=mpd
            #KODIPROP:inputstream.adaptive.stream_headers=User-Agent=Mozilla/5.0%20(Windows%20NT%2010.0;%20Win64;%20x64)%20Chrome/123.0|Origin=https://www.channel5.com
            https://dai.google.com/linear/dash/pa/event/test/manifest.mpd
        """.trimIndent()

        val channel = parser.parse(content, "playlist").single()
        assertEquals("Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/123.0", channel.streamHeaders["User-Agent"])
        assertEquals("https://www.channel5.com", channel.streamHeaders["Origin"])
    }

    @Test
    fun rejectsHlsMasterPlaylistWithAChannelSpecificMessage() {
        val content = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1200000
            low/index.m3u8
        """.trimIndent()

        val error = assertThrows(M3uParseException::class.java) {
            parser.parse(content, "playlist")
        }

        assertTrue(error.message.orEmpty().contains("HLS master playlist"))
    }

    @Test
    fun rejectsHlsMediaPlaylistWithAChannelSpecificMessage() {
        val content = """
            #EXTM3U
            #EXT-X-TARGETDURATION:10
            #EXTINF:10.0,
            segment-001.ts
        """.trimIndent()

        val error = assertThrows(M3uParseException::class.java) {
            parser.parse(content, "playlist")
        }

        assertTrue(error.message.orEmpty().contains("HLS media playlist"))
    }

    @Test
    fun rejectsFlaskHtmlResponse() {
        val error = assertThrows(M3uParseException::class.java) {
            parser.parse("<!doctype html><html><body>Login</body></html>", "playlist")
        }

        assertTrue(error.message.orEmpty().contains("HTML page"))
    }

    @Test
    fun boundsAnUnterminatedLineInsteadOfBuildingAnUnboundedString() {
        val payload = "#EXTM3U\n" + "x".repeat(1_048_577)

        val error = assertThrows(M3uParseException::class.java) {
            parser.parse(ByteArrayInputStream(payload.toByteArray()), "playlist")
        }

        assertTrue(error.message.orEmpty().contains("safety limit"))
    }

    @Test
    fun dropsExactDuplicateEntriesSoChannelIdsStayUnique() {
        val content = """
            #EXTM3U
            #EXTINF:-1 tvg-id="news" group-title="News",News One
            https://provider.example/live/news.m3u8
            #EXTINF:-1 tvg-id="news" group-title="News",News One
            https://provider.example/live/news.m3u8
            #EXTINF:-1 group-title="News",News Two
            https://provider.example/live/news2.m3u8
        """.trimIndent()

        val channels = parser.parse(content, "playlist")

        assertEquals(2, channels.size)
        assertEquals(listOf("News One", "News Two"), channels.map { it.name })
        assertEquals(2, channels.map { it.id }.distinct().size)
    }
}
