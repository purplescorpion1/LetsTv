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

    @Test
    fun parsesSampleAesDescriptorFromKeyTag() {
        val parsed = HlsManifestParser.parse(
            body = """
                #EXTM3U
                #EXT-X-VERSION:5
                #EXT-X-KEY:METHOD=SAMPLE-AES,URI="skd://df163382-1ddd-fdd5-bec9-822c1ec0f052",KEYFORMAT="com.apple.streamingkeydelivery",KEYFORMATVERSIONS="1"
                #EXT-X-MAP:URI="init.mp4"
                #EXTINF:4,
                segment.m4s
            """.trimIndent(),
            baseUrl = "https://media.example/live/channel.m3u8",
        )

        val tag = parsed.sampleAes
        assertEquals("SAMPLE-AES", tag?.method)
        assertEquals("skd://df163382-1ddd-fdd5-bec9-822c1ec0f052", tag?.uri)
        assertEquals("com.apple.streamingkeydelivery", tag?.keyFormat)
        assertNull(tag?.iv)
        assertTrue(tag?.hasMap == true)
    }

    @Test
    fun fairPlaySampleAesWithStaticKivStaysOnOriginalUrlForDecryption() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/vnd.apple.mpegurl")
                .setBody(fairPlayMediaPlaylist(extraTags = emptyList(), segment = "segment.ts")),
        )

        val originalUrl = server.url("/live/channel.m3u8").toString()
        val material = SampleAesKeys.materialFor(
            "clearkey",
            "df1633821dddfdd5bec9822c1ec0f052:b6324f76d2bb4dfe63e4272f803274f4:00112233445566778899aabbccddeeff",
        )
        val resolved = AdaptiveManifestResolver.resolve(
            client = client,
            originalUrl = originalUrl,
            headers = emptyMap(),
            manifestHeaders = emptyMap(),
            mimeType = MimeTypes.APPLICATION_M3U8,
            hasDrmConfiguration = true,
            sampleAesKeys = material,
        )

        assertEquals(originalUrl, resolved.url)
        assertEquals(MimeTypes.APPLICATION_M3U8, resolved.mimeType)
        assertTrue(resolved.sampleAes)
        assertNull(resolved.fallbackReason)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun fairPlayFmp4WithMapIsDecryptableFromTheKeyAlone() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/vnd.apple.mpegurl")
                .setBody(
                    fairPlayMediaPlaylist(
                        extraTags = listOf("#EXT-X-MAP:URI=\"init.mp4\""),
                        segment = "segment.m4s",
                    ),
                ),
        )

        val originalUrl = server.url("/live/channel.m3u8").toString()
        val material = SampleAesKeys.materialFor(
            "clearkey",
            "df1633821dddfdd5bec9822c1ec0f052:b6324f76d2bb4dfe63e4272f803274f4",
        )
        val resolved = AdaptiveManifestResolver.resolve(
            client = client,
            originalUrl = originalUrl,
            headers = emptyMap(),
            manifestHeaders = emptyMap(),
            mimeType = MimeTypes.APPLICATION_M3U8,
            hasDrmConfiguration = true,
            sampleAesKeys = material,
        )

        assertEquals(originalUrl, resolved.url)
        assertTrue(resolved.sampleAes)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun identitySampleAesWithIvIsDecryptableWithoutStaticKeys() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/vnd.apple.mpegurl")
                .setBody(
                    """
                        #EXTM3U
                        #EXT-X-VERSION:5
                        #EXT-X-TARGETDURATION:6
                        #EXT-X-MEDIA-SEQUENCE:1
                        #EXT-X-KEY:METHOD=SAMPLE-AES,URI="https://keys.example/key.bin",KEYFORMAT="identity",IV=0x000102030405060708090a0b0c0d0e0f
                        #EXTINF:4,
                        segment.ts
                    """.trimIndent(),
                ),
        )

        val originalUrl = server.url("/live/channel.m3u8").toString()
        val resolved = AdaptiveManifestResolver.resolve(
            client = client,
            originalUrl = originalUrl,
            headers = emptyMap(),
            manifestHeaders = emptyMap(),
            mimeType = MimeTypes.APPLICATION_M3U8,
            hasDrmConfiguration = false,
            sampleAesKeys = null,
        )

        assertEquals(originalUrl, resolved.url)
        assertTrue(resolved.sampleAes)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun fairPlaySampleAesWithoutKivFallsBackAndReportsMissingKiv() = runBlocking {
        server.enqueue(protectedMediaPlaylist())
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(404))

        val material = SampleAesKeys.materialFor(
            "clearkey",
            "575e49ee6270de247bb5f814a98a6b2b:ac3d5c349891dba83977f967402e117c",
        )
        val failure = runCatching {
            AdaptiveManifestResolver.resolve(
                client = client,
                originalUrl = server.url("/master.m3u8").toString(),
                headers = emptyMap(),
                manifestHeaders = emptyMap(),
                mimeType = MimeTypes.APPLICATION_M3U8,
                hasDrmConfiguration = true,
                sampleAesKeys = material,
            )
        }.exceptionOrNull()

        assertTrue(failure is UnsupportedAdaptiveEncryptionException)
        val message = failure?.message.orEmpty()
        assertTrue(message.contains("Apple FairPlay/SAMPLE-AES"))
        assertTrue(message.contains("KIV"))
        assertTrue(message.contains("presentation key"))
    }

    private fun fairPlayMediaPlaylist(extraTags: List<String>, segment: String): String = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-VERSION:5")
        appendLine("#EXT-X-TARGETDURATION:6")
        appendLine("#EXT-X-MEDIA-SEQUENCE:100")
        appendLine("#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://df163382-1ddd-fdd5-bec9-822c1ec0f052\",KEYFORMAT=\"com.apple.streamingkeydelivery\",KEYFORMATVERSIONS=\"1\"")
        extraTags.forEach(::appendLine)
        appendLine("#EXTINF:4,")
        appendLine(segment)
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
