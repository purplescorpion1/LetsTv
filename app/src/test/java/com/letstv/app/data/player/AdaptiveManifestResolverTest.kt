@file:Suppress("DEPRECATION")

package com.letstv.app.data.player

import androidx.media3.common.MimeTypes
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AdaptiveManifestResolverTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    @After
    fun tearDown() {
        server.shutdown()
        client.dispatcher.executorService.shutdown()
    }

    @Test
    fun sampleAesKeyIsRecognisedAsUnsupportedFairPlay() {
        val parsed = HlsManifestParser.parse(
            body = """
                #EXTM3U
                #EXT-X-KEY:METHOD=SAMPLE-AES,URI="skd://asset-key",KEYFORMAT="com.apple.streamingkeydelivery"
                #EXTINF:4,
                segment.ts
            """.trimIndent(),
            baseUrl = "https://media.example/live/master.m3u8",
        )

        assertEquals("Apple FairPlay/SAMPLE-AES", parsed.unsupportedProtection)
    }

    @Test
    fun aes128KeyIsNotTreatedAsUnsupported() {
        val parsed = HlsManifestParser.parse(
            body = """
                #EXTM3U
                #EXT-X-KEY:METHOD=AES-128,URI="https://keys.example/key.bin"
                #EXTINF:4,
                segment.ts
            """.trimIndent(),
            baseUrl = "https://media.example/live/master.m3u8",
        )

        assertNull(parsed.unsupportedProtection)
    }

    @Test
    fun relativeVariantAndAudioUrisResolveAgainstFinalManifestUrl() {
        val parsed = HlsManifestParser.parse(
            body = """
                #EXTM3U
                #EXT-X-STREAM-INF:BANDWIDTH=120000,CODECS="avc1.4d401e,mp4a.40.2"
                media/low.m3u8
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",URI="audio/en.m3u8"
            """.trimIndent(),
            baseUrl = "https://media.example/live/master.m3u8",
        )

        assertEquals(listOf("https://media.example/live/media/low.m3u8"), parsed.variantUris)
        assertEquals(listOf("https://media.example/live/audio/en.m3u8"), parsed.audioUris)
    }

    @Test
    fun livePackagePathDerivesGenericCompanionRoute() {
        val candidates = AdaptiveManifestResolver.derivedRouteCandidates(
            "https://live.video.example/live/a/asset42/asset42.isml/asset42.m3u8",
        )

        assertEquals(
            "https://www.video.example/e-live/asset42/stream.isml/.mpd",
            candidates.first(),
        )
        assertTrue(candidates.any { it.endsWith("/stream.isml/.m3u8") })
    }

    @Test
    fun protectedHlsResolvesToClearDashCompanion() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/vnd.apple.mpegurl")
                .setBody(
                    """
                        #EXTM3U
                        #EXT-X-STREAM-INF:BANDWIDTH=120000,CODECS="avc1.4d401e,mp4a.40.2"
                        media/low.m3u8
                    """.trimIndent(),
                ),
        )
        server.enqueue(protectedMediaPlaylist())
        server.enqueue(clearDashManifest())

        val resolved = AdaptiveManifestResolver.resolve(
            client = client,
            originalUrl = server.url("/master.m3u8").toString(),
            headers = emptyMap(),
            manifestHeaders = emptyMap(),
            mimeType = MimeTypes.APPLICATION_M3U8,
            hasDrmConfiguration = false,
        )

        assertEquals(server.url("/master.mpd").toString(), resolved.url)
        assertEquals(MimeTypes.APPLICATION_MPD, resolved.mimeType)
        assertEquals("Apple FairPlay/SAMPLE-AES", resolved.fallbackReason)
    }

    @Test
    fun declaredAlternateDashLinkIsTriedBeforePathDerivation() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/vnd.apple.mpegurl")
                .setHeader(
                    "Link",
                    "<alternate.mpd>; rel=\"alternate\"; type=\"application/dash+xml\"",
                )
                .setBody(
                    """
                        #EXTM3U
                        #EXT-X-STREAM-INF:BANDWIDTH=120000,CODECS="avc1.4d401e,mp4a.40.2"
                        media/low.m3u8
                    """.trimIndent(),
                ),
        )
        server.enqueue(protectedMediaPlaylist())
        server.enqueue(clearDashManifest())

        val resolved = AdaptiveManifestResolver.resolve(
            client = client,
            originalUrl = server.url("/master.m3u8").toString(),
            headers = emptyMap(),
            manifestHeaders = emptyMap(),
            mimeType = MimeTypes.APPLICATION_M3U8,
            hasDrmConfiguration = false,
        )

        assertEquals(server.url("/alternate.mpd").toString(), resolved.url)
        assertEquals(MimeTypes.APPLICATION_MPD, resolved.mimeType)
    }

    @Test
    fun protectedHlsWithNoCompatibleCompanionFailsActionably() = runBlocking {
        server.enqueue(protectedMediaPlaylist())
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(404))

        val failure = runCatching {
            AdaptiveManifestResolver.resolve(
                client = client,
                originalUrl = server.url("/master.m3u8").toString(),
                headers = emptyMap(),
                manifestHeaders = emptyMap(),
                mimeType = MimeTypes.APPLICATION_M3U8,
                hasDrmConfiguration = false,
            )
        }.exceptionOrNull()

        assertTrue(failure is UnsupportedAdaptiveEncryptionException)
        val message = failure?.message.orEmpty()
        assertTrue(message.contains("Apple FairPlay/SAMPLE-AES"))
        assertTrue(message.contains("clear DASH/HLS"))
    }

    @Test
    fun ordinaryClearHlsRemainsOnItsOriginalUrl() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/vnd.apple.mpegurl")
                .setBody(
                    """
                        #EXTM3U
                        #EXTINF:4,
                        segment.ts
                    """.trimIndent(),
                ),
        )

        val originalUrl = server.url("/master.m3u8").toString()
        val resolved = AdaptiveManifestResolver.resolve(
            client = client,
            originalUrl = originalUrl,
            headers = emptyMap(),
            manifestHeaders = emptyMap(),
            mimeType = MimeTypes.APPLICATION_M3U8,
            hasDrmConfiguration = false,
        )

        assertEquals(originalUrl, resolved.url)
        assertEquals(MimeTypes.APPLICATION_M3U8, resolved.mimeType)
        assertNull(resolved.fallbackReason)
        assertEquals(1, server.requestCount)
    }

    private fun protectedMediaPlaylist(): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/vnd.apple.mpegurl")
        .setBody(
            """
                #EXTM3U
                #EXT-X-KEY:METHOD=SAMPLE-AES,URI="skd://asset-key",KEYFORMAT="com.apple.streamingkeydelivery"
                #EXTINF:4,
                segment.ts
            """.trimIndent(),
        )

    private fun clearDashManifest(): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/dash+xml")
        .setBody("<MPD type=\"static\"><Period/></MPD>")
}
