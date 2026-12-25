package com.letstv.app.data.player

import java.io.ByteArrayOutputStream
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SampleAesSessionTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient

    private val kidHex = "df1633821dddfdd5bec9822c1ec0f052"
    private val key = ClearKeys.hexToBytes("b6324f76d2bb4dfe63e4272f803274f4")!!
    private val kiv = ByteArray(16) { (0x60 + it).toByte() }
    private val skd = "skd://df163382-1ddd-fdd5-bec9-822c1ec0f052"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient.Builder().build()
    }

    @After
    fun tearDown() {
        server.shutdown()
        client.dispatcher.executorService.shutdown()
    }

    @Test
    fun rewritesMasterMediaPlaylistsAndDecryptsSegments() {
        val clearFrame = annexB(
            sampleNal(9, 12, 1),
            sampleNal(7, 24, 2),
            sampleNal(8, 10, 3),
            sampleNal(5, 500, 4),
        )
        val encryptedPes = SampleAesTestTs.pesBytes(
            0xE0,
            SampleAesTestCrypto.encryptAnnexB(clearFrame, key, kiv),
            pts = 90_000L,
            bounded = false,
        )
        val packetSink = ByteArrayOutputStream()
        SampleAesTestTs.packetize(SampleAesTestTs.VIDEO_PID, encryptedPes).forEach(packetSink::write)
        val encryptedTs = SampleAesTestTs.patAndPmt(0xDB, "zavc") + packetSink.toByteArray()
        val expectedTs = SampleAesTsDecryptor.decrypt(encryptedTs, key, kiv)
        assertTrue(SampleAesTestTs.allSyncValid(expectedTs))
        assertEquals(0x1B, SampleAesTestTs.readStreamType(expectedTs, SampleAesTestTs.PMT_PID))

        val clearAudio = SampleAesTestCrypto.id3Tag(24) +
            SampleAesTestCrypto.adtsFrame(payloadSize = 200, seed = 1) +
            SampleAesTestCrypto.adtsFrame(payloadSize = 160, seed = 2, nineByteHeader = true)
        val encryptedAudio = SampleAesTestCrypto.encryptAdts(clearAudio, key, kiv)
        val vtt = "WEBVTT\n\n00:00:00.000 --> 00:00:04.000\nhello\n".toByteArray()

        server.enqueue(textResponse(masterPlaylist()))
        server.enqueue(textResponse(videoMediaPlaylist()))
        server.enqueue(binaryResponse(encryptedTs))
        server.enqueue(textResponse(audioMediaPlaylist()))
        server.enqueue(binaryResponse(encryptedAudio))
        server.enqueue(textResponse(subtitlePlaylist()))
        server.enqueue(binaryResponse(vtt))

        val session = SampleAesSession(
            client = client,
            rootUrl = server.url("/live/master.m3u8").toString(),
            baseHeaders = mapOf("X-Stream" to "1"),
            extraManifestHeaders = mapOf("X-Manifest" to "2"),
            material = SampleAesKeyMaterial(
                keys = listOf(ClearKey(ClearKeys.kidBytes(kidHex)!!, key)),
                kiv = kiv,
            ),
        )

        val rootUri = session.rootUri()
        assertTrue(rootUri.startsWith("letstv-sa://resource/"))
        val master = String(session.loadFromUri(rootUri))
        assertTrue(master.contains("URI=\"letstv-sa://resource/"))
        assertFalse(master.contains("master.m3u8"))
        assertFalse(master.contains("video.m3u8"))
        assertFalse(master.contains("audio.m3u8"))
        assertFalse(master.contains(server.url("/").toString()))
        val masterRequest = server.takeRequest()
        assertEquals("/live/master.m3u8", masterRequest.path)
        assertEquals("2", masterRequest.getHeader("X-Manifest"))
        assertEquals("1", masterRequest.getHeader("X-Stream"))

        val videoPlaylistUri = master.lines().map { it.trim() }.first { it.startsWith("letstv-sa://") }
        val videoPlaylist = String(session.loadFromUri(videoPlaylistUri))
        assertFalse(videoPlaylist.contains("#EXT-X-KEY"))
        assertFalse(videoPlaylist.contains("skd://"))
        assertTrue(videoPlaylist.contains("#EXT-X-MEDIA-SEQUENCE:100"))
        assertTrue(videoPlaylist.contains("#EXTINF:3.840,"))
        val videoSegments = syntheticLines(videoPlaylist)
        assertEquals(2, videoSegments.size)
        val videoRequest = server.takeRequest()
        assertEquals("/live/video.m3u8", videoRequest.path)
        assertEquals("2", videoRequest.getHeader("X-Manifest"))

        val decryptedTs = session.loadFromUri(videoSegments[0])
        assertArrayEquals(expectedTs, decryptedTs)
        assertTrue(SampleAesTestTs.allSyncValid(decryptedTs))
        assertEquals(0x1B, SampleAesTestTs.readStreamType(decryptedTs, SampleAesTestTs.PMT_PID))
        val videoSegmentRequest = server.takeRequest()
        assertEquals("/live/video-100.ts", videoSegmentRequest.path)
        assertEquals("1", videoSegmentRequest.getHeader("X-Stream"))
        assertEquals(null, videoSegmentRequest.getHeader("X-Manifest"))

        val audioPlaylistUri = uriAttributeIn(master, "TYPE=AUDIO")
        assertNotNull(audioPlaylistUri)
        val audioPlaylist = String(session.loadFromUri(audioPlaylistUri!!))
        assertFalse(audioPlaylist.contains("#EXT-X-KEY"))
        val audioSegments = syntheticLines(audioPlaylist)
        assertEquals(2, audioSegments.size)
        assertEquals("/live/audio.m3u8", server.takeRequest().path)

        val decryptedAudio = session.loadFromUri(audioSegments[0])
        assertArrayEquals(clearAudio, decryptedAudio)
        assertEquals("/live/audio-100.aac", server.takeRequest().path)

        val subtitlePlaylistUri = uriAttributeIn(master, "TYPE=SUBTITLES")
        assertNotNull(subtitlePlaylistUri)
        val subtitlePlaylist = String(session.loadFromUri(subtitlePlaylistUri!!))
        val subtitleSegments = syntheticLines(subtitlePlaylist)
        assertEquals(1, subtitleSegments.size)
        assertEquals("/live/subs.m3u8", server.takeRequest().path)
        assertArrayEquals(vtt, session.loadFromUri(subtitleSegments[0]))
        assertEquals("/live/subs.vtt", server.takeRequest().path)
    }

    @Test
    fun livePlaylistReloadDerivesIvFromTheUpdatedMediaSequence() {
        val clear = SampleAesTestCrypto.id3Tag(16) + SampleAesTestCrypto.adtsFrame(payloadSize = 190, seed = 9)
        val encrypted100 = SampleAesTestCrypto.encryptAdts(clear, key, SampleAesKeys.sequenceIv(468268043L))
        val encrypted101 = SampleAesTestCrypto.encryptAdts(clear, key, SampleAesKeys.sequenceIv(468268044L))
        val encrypted102 = SampleAesTestCrypto.encryptAdts(clear, key, SampleAesKeys.sequenceIv(468268045L))

        server.enqueue(textResponse(liveAudioPlaylist(seq = 468268043L, names = listOf("a-468268043.aac", "a-468268044.aac"))))
        server.enqueue(binaryResponse(encrypted100))
        server.enqueue(binaryResponse(encrypted101))
        server.enqueue(textResponse(liveAudioPlaylist(seq = 468268044L, names = listOf("a-468268044.aac", "a-468268045.aac"))))
        server.enqueue(binaryResponse(encrypted102))

        val session = SampleAesSession(
            client = client,
            rootUrl = server.url("/audio.m3u8").toString(),
            baseHeaders = emptyMap(),
            extraManifestHeaders = emptyMap(),
            material = SampleAesKeyMaterial(
                keys = listOf(ClearKey(ClearKeys.kidBytes(kidHex)!!, key)),
                kiv = null,
            ),
        )
        val playlistUri = session.rootUri()

        val first = String(session.loadFromUri(playlistUri))
        val firstSegments = syntheticLines(first)
        assertEquals(2, firstSegments.size)
        assertArrayEquals(clear, session.loadFromUri(firstSegments[0]))
        assertArrayEquals(clear, session.loadFromUri(firstSegments[1]))

        // The live playlist is re-fetched on reload; the new segment decrypts with its own
        // media sequence number as IV.
        val second = String(session.loadFromUri(playlistUri))
        assertTrue(second.contains("#EXT-X-MEDIA-SEQUENCE:468268044"))
        val secondSegments = syntheticLines(second)
        assertEquals(2, secondSegments.size)
        assertEquals(firstSegments[1], secondSegments[0])
        assertArrayEquals(clear, session.loadFromUri(secondSegments[1]))
    }

    @Test
    fun identityKeyUriIsFetchedAndUsedWithExplicitIv() {
        val identityKey = ByteArray(16) { (0x30 + it).toByte() }
        val identityIv = ByteArray(16) { (0x90 + it).toByte() }
        val clear = SampleAesTestCrypto.id3Tag(16) + SampleAesTestCrypto.adtsFrame(payloadSize = 180, seed = 5)
        val encrypted = SampleAesTestCrypto.encryptAdts(clear, identityKey, identityIv)
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:5
            #EXT-X-TARGETDURATION:4
            #EXT-X-MEDIA-SEQUENCE:7
            #EXT-X-KEY:METHOD=SAMPLE-AES,URI="key.bin",KEYFORMAT="identity",IV=0x${hex(identityIv)}
            #EXTINF:4.0,
            seg-7.aac
            #EXT-X-ENDLIST
        """.trimIndent()

        server.enqueue(textResponse(playlist))
        server.enqueue(binaryResponse(identityKey))
        server.enqueue(binaryResponse(encrypted))

        val session = SampleAesSession(
            client = client,
            rootUrl = server.url("/identity.m3u8").toString(),
            baseHeaders = emptyMap(),
            extraManifestHeaders = emptyMap(),
            material = SampleAesKeyMaterial(emptyList(), null),
        )
        val rewritten = String(session.loadFromUri(session.rootUri()))
        assertFalse(rewritten.contains("#EXT-X-KEY"))
        val segments = syntheticLines(rewritten)
        assertEquals(1, segments.size)
        assertArrayEquals(clear, session.loadFromUri(segments[0]))
    }

    @Test
    fun playlistWithoutSampleAesKeysPassesThroughAes128TagsWithSyntheticKeyUri() {
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:5
            #EXT-X-TARGETDURATION:4
            #EXT-X-KEY:METHOD=AES-128,URI="full.key"
            #EXTINF:4.0,
            seg.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        server.enqueue(textResponse(playlist))

        val session = SampleAesSession(
            client = client,
            rootUrl = server.url("/plain.m3u8").toString(),
            baseHeaders = emptyMap(),
            extraManifestHeaders = emptyMap(),
            material = SampleAesKeyMaterial(emptyList(), null),
        )
        val rewritten = String(session.loadFromUri(session.rootUri()))
        assertTrue(rewritten.contains("#EXT-X-KEY:METHOD=AES-128,URI=\"letstv-sa://resource/"))
        assertFalse(rewritten.contains("full.key"))
        assertFalse(rewritten.contains("seg.ts"))
    }

    // ------------------------------------------------------------------ helpers

    private fun sampleNal(type: Int, size: Int, seed: Int): ByteArray {
        val nal = ByteArray(size)
        nal[0] = ((type and 0x1F) or 0x60).toByte()
        for (i in 1 until size) nal[i] = ((seed * 17 + i * 31) and 0xFF).toByte()
        return nal
    }

    private fun annexB(vararg nals: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        nals.forEach { nal ->
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(nal)
        }
        return out.toByteArray()
    }

    private fun masterPlaylist(): String = """
        #EXTM3U
        #EXT-X-VERSION:4
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",LANGUAGE="en",NAME="English",DEFAULT=YES,AUTOSELECT=YES,URI="audio.m3u8"
        #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",LANGUAGE="en",NAME="English",DEFAULT=YES,AUTOSELECT=YES,URI="subs.m3u8"
        #EXT-X-STREAM-INF:BANDWIDTH=128000,CODECS="avc1.4d401e,mp4a.40.2",AUDIO="audio",SUBTITLES="subs"
        video.m3u8
    """.trimIndent()

    private fun videoMediaPlaylist(): String = """
        #EXTM3U
        #EXT-X-VERSION:5
        #EXT-X-TARGETDURATION:6
        #EXT-X-MEDIA-SEQUENCE:100
        #EXT-X-KEY:METHOD=SAMPLE-AES,URI="$skd",KEYFORMAT="com.apple.streamingkeydelivery",KEYFORMATVERSIONS="1"
        #EXTINF:3.840,
        video-100.ts
        #EXTINF:3.840,
        video-101.ts
    """.trimIndent()

    private fun audioMediaPlaylist(): String = """
        #EXTM3U
        #EXT-X-VERSION:5
        #EXT-X-TARGETDURATION:6
        #EXT-X-MEDIA-SEQUENCE:100
        #EXT-X-KEY:METHOD=SAMPLE-AES,URI="$skd",KEYFORMAT="com.apple.streamingkeydelivery",KEYFORMATVERSIONS="1"
        #EXTINF:3.840,
        audio-100.aac
        #EXTINF:3.840,
        audio-101.aac
    """.trimIndent()

    private fun subtitlePlaylist(): String = """
        #EXTM3U
        #EXT-X-VERSION:4
        #EXT-X-TARGETDURATION:6
        #EXT-X-MEDIA-SEQUENCE:100
        #EXTINF:3.840,
        subs.vtt
    """.trimIndent()

    private fun liveAudioPlaylist(seq: Long, names: List<String>): String = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-VERSION:5")
        appendLine("#EXT-X-TARGETDURATION:6")
        appendLine("#EXT-X-MEDIA-SEQUENCE:$seq")
        appendLine("#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"$skd\",KEYFORMAT=\"com.apple.streamingkeydelivery\",KEYFORMATVERSIONS=\"1\"")
        names.forEach { name ->
            appendLine("#EXTINF:3.840,")
            appendLine(name)
        }
    }

    private fun syntheticLines(playlist: String): List<String> =
        playlist.lines().map { it.trim() }.filter { it.startsWith("letstv-sa://") }

    private fun uriAttributeIn(playlist: String, marker: String): String? {
        val line = playlist.lines().firstOrNull { it.startsWith("#EXT-X-MEDIA") && it.contains(marker) }
            ?: return null
        return Regex("""URI="([^"]+)"""").find(line)?.groupValues?.getOrNull(1)
    }

    private fun textResponse(body: String): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/vnd.apple.mpegurl")
        .setBody(body)

    private fun binaryResponse(bytes: ByteArray): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/octet-stream")
        .setBody(okio.Buffer().write(bytes))

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
}
