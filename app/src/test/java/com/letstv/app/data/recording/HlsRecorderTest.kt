package com.letstv.app.data.recording

import com.letstv.app.data.model.Channel
import com.letstv.app.data.player.ClearKeys
import com.letstv.app.data.player.SampleAesKeys
import com.letstv.app.data.player.SampleAesTestCrypto
import com.letstv.app.data.player.SampleAesTestTs
import com.letstv.app.data.player.SampleAesTsDecryptor
import java.io.ByteArrayOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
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

class HlsRecorderTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient

    private val kidHex = "df1633821dddfdd5bec9822c1ec0f052"
    private val key = ClearKeys.hexToBytes("b6324f76d2bb4dfe63e4272f803274f4")!!
    private val kiv = ClearKeys.hexToBytes("0f1e2d3c4b5a69788796a5b4c3d2e1f0")!!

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

    // ------------------------------------------------------------------ test data builders

    private fun sampleNal(type: Int, size: Int, seed: Int): ByteArray {
        val nal = ByteArray(size)
        nal[0] = ((type and 0x1F) or 0x60).toByte()
        for (i in 1 until size) nal[i] = ((seed * 13 + i * 29) and 0xFF).toByte()
        if (size > 100) {
            nal[60] = 0
            nal[61] = 0
            nal[62] = 0
            nal[63] = 3
            nal[64] = 0x55
        }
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

    private fun clearVideoEs(): ByteArray = annexB(
        sampleNal(9, 12, 1),
        sampleNal(7, 24, 2),
        sampleNal(8, 10, 3),
        sampleNal(5, 420, 4),
    )

    private fun tsFromEs(es: ByteArray): ByteArray {
        val sink = ByteArrayOutputStream()
        sink.write(SampleAesTestTs.patAndPmt(streamType = 0x1B, elementaryPid = SampleAesTestTs.VIDEO_PID))
        SampleAesTestTs.packetize(
            SampleAesTestTs.VIDEO_PID,
            SampleAesTestTs.pesBytes(0xE0, es, pts = 90_000L, bounded = false),
        ).forEach(sink::write)
        return sink.toByteArray()
    }

    private fun id3WithTimestamp(timestamp: Long): ByteArray {
        val owner = "com.apple.streaming.transportStreamTimestamp".toByteArray(Charsets.US_ASCII)
        val privPayload = owner + byteArrayOf(0) + ByteArray(8) { index ->
            ((timestamp ushr ((7 - index) * 8)) and 0xFF).toByte()
        }
        val frameSize = privPayload.size
        val frame = ByteArray(10 + frameSize)
        "PRIV".toByteArray(Charsets.US_ASCII).copyInto(frame, 0)
        frame[4] = ((frameSize ushr 21) and 0x7F).toByte()
        frame[5] = ((frameSize ushr 14) and 0x7F).toByte()
        frame[6] = ((frameSize ushr 7) and 0x7F).toByte()
        frame[7] = (frameSize and 0x7F).toByte()
        privPayload.copyInto(frame, 10)
        val tag = ByteArray(10 + frame.size)
        tag[0] = 'I'.code.toByte()
        tag[1] = 'D'.code.toByte()
        tag[2] = '3'.code.toByte()
        tag[3] = 4
        tag[6] = ((frame.size ushr 21) and 0x7F).toByte()
        tag[7] = ((frame.size ushr 14) and 0x7F).toByte()
        tag[8] = ((frame.size ushr 7) and 0x7F).toByte()
        tag[9] = (frame.size and 0x7F).toByte()
        frame.copyInto(tag, 10)
        return tag
    }

    private fun adtsFrame(payloadSize: Int, seed: Int): ByteArray {
        val frameLength = 7 + payloadSize
        val frame = ByteArray(frameLength)
        frame[0] = 0xFF.toByte()
        frame[1] = 0xF1.toByte()
        frame[2] = 0x4C.toByte()
        frame[3] = (0x80 or ((frameLength ushr 11) and 0x03)).toByte()
        frame[4] = ((frameLength ushr 3) and 0xFF).toByte()
        frame[5] = (((frameLength and 0x07) shl 5) or 0x1F).toByte()
        frame[6] = 0xFC.toByte()
        for (i in 7 until frameLength) frame[i] = ((seed * 31 + i * 7) and 0xFF).toByte()
        return frame
    }

    private fun channel(url: String, licenseKey: String? = null): Channel = Channel(
        id = "ch1",
        playlistId = "pl1",
        name = "Test Channel",
        url = url,
        manifestType = "hls",
        licenseType = if (licenseKey != null) "clearkey" else null,
        licenseKey = licenseKey,
    )

    private fun textResponse(body: String): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/vnd.apple.mpegurl")
        .setBody(body)

    private fun binaryResponse(bytes: ByteArray): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/octet-stream")
        .setBody(okio.Buffer().write(bytes))

    private suspend fun recordToBuffer(
        channel: Channel,
        shouldStop: () -> Boolean = { false },
        onProgress: (Long) -> Unit = {},
    ): Pair<ByteArray, String> {
        val sink = ByteArrayOutputStream()
        var extensionUsed = ""
        val recorder = ChannelRecorder(
            client = client,
            channel = channel,
            openOutput = { extension ->
                extensionUsed = extension
                RecordingOutput("rec.$extension", "file:///rec.$extension", extension, isAppend = false, stream = sink)
            },
        )
        recorder.record(shouldStop = shouldStop, onProgress = onProgress)
        return sink.toByteArray() to extensionUsed
    }

    // ------------------------------------------------------------------ tests

    @Test
    fun recordsSampleAesFairPlayTransportStream() = runBlocking {
        val clearEs = clearVideoEs()
        val clearTs = tsFromEs(clearEs)
        val encryptedEs = SampleAesTestCrypto.encryptAnnexB(clearEs, key, kiv)
        assertFalse(encryptedEs.contentEquals(clearEs))
        val encryptedTs = tsFromEs(encryptedEs)
        val expected = SampleAesTsDecryptor.decrypt(encryptedTs, key, kiv)
        assertFalse(encryptedTs.contentEquals(expected))
        assertArrayEquals(
            clearEs,
            SampleAesTestTs.extractPes(expected, SampleAesTestTs.VIDEO_PID).single().es,
        )

        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:5
            #EXT-X-TARGETDURATION:4
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-KEY:METHOD=SAMPLE-AES,URI="skd://df163382-1ddd-fdd5-bec9-822c1ec0f052",KEYFORMAT="com.apple.streamingkeydelivery",KEYFORMATVERSIONS="1"
            #EXTINF:4.000,
            seg-100.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        server.enqueue(textResponse(playlist))
        server.enqueue(binaryResponse(encryptedTs))

        val channel = channel(
            url = server.url("/live/stream.m3u8").toString(),
            licenseKey = "$kidHex:${hex(key)}:${hex(kiv)}",
        )
        val (recorded, extension) = recordToBuffer(channel)

        assertEquals("ts", extension)
        assertArrayEquals(expected, recorded)
        assertTrue(SampleAesTestTs.allSyncValid(recorded))
        assertEquals("/live/stream.m3u8", server.takeRequest().path)
        assertEquals("/live/seg-100.ts", server.takeRequest().path)
    }

    @Test
    fun recordsFullSegmentAes128WithMediaSequenceIv() = runBlocking {
        val clearTs = tsFromEs(clearVideoEs())
        val aesKey = ByteArray(16) { (0x30 + it).toByte() }
        val seq = 500L
        val iv = SampleAesKeys.sequenceIv(seq)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(iv))
        val encrypted = cipher.doFinal(clearTs)

        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:5
            #EXT-X-TARGETDURATION:4
            #EXT-X-MEDIA-SEQUENCE:$seq
            #EXT-X-KEY:METHOD=AES-128,URI="aes.key"
            #EXTINF:4.000,
            seg-500.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        server.enqueue(textResponse(playlist))
        server.enqueue(binaryResponse(encrypted))
        server.enqueue(binaryResponse(aesKey))

        val (recorded, extension) = recordToBuffer(channel(server.url("/live/stream.m3u8").toString()))

        assertEquals("ts", extension)
        assertArrayEquals(clearTs, recorded)
        assertEquals("/live/stream.m3u8", server.takeRequest().path)
        assertEquals("/live/seg-500.ts", server.takeRequest().path)
        assertEquals("/live/aes.key", server.takeRequest().path)
    }

    @Test
    fun livePlaylistPollsForNewSegmentsAndStopsOnRequest() = runBlocking {
        val seg100 = tsFromEs(clearVideoEs())
        val seg101 = tsFromEs(clearVideoEs())
        val playlist1 = """
            #EXTM3U
            #EXT-X-VERSION:5
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:100
            #EXTINF:1.0,
            seg-100.ts
        """.trimIndent()
        val playlist2 = """
            #EXTM3U
            #EXT-X-VERSION:5
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:100
            #EXTINF:1.0,
            seg-100.ts
            #EXTINF:1.0,
            seg-101.ts
        """.trimIndent()
        server.enqueue(textResponse(playlist1))
        server.enqueue(binaryResponse(seg100))
        server.enqueue(textResponse(playlist2))
        server.enqueue(binaryResponse(seg101))

        var segmentsSeen = 0
        var stopped = false
        val (recorded, _) = recordToBuffer(
            channel = channel(server.url("/live/stream.m3u8").toString()),
            shouldStop = { stopped },
            onProgress = {
                segmentsSeen++
                if (segmentsSeen >= 2) stopped = true
            },
        )

        assertEquals(2, segmentsSeen)
        assertArrayEquals(seg100 + seg101, recorded)
        assertEquals("/live/stream.m3u8", server.takeRequest().path)
        assertEquals("/live/seg-100.ts", server.takeRequest().path)
        assertEquals("/live/stream.m3u8", server.takeRequest().path)
        assertEquals("/live/seg-101.ts", server.takeRequest().path)
    }

    @Test
    fun masterPlaylistChoosesHighestBandwidthVariant() = runBlocking {
        val clearTs = tsFromEs(clearVideoEs())
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=300000
            low.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2500000
            high.m3u8
        """.trimIndent()
        val media = """
            #EXTM3U
            #EXT-X-VERSION:5
            #EXT-X-TARGETDURATION:4
            #EXT-X-MEDIA-SEQUENCE:1
            #EXTINF:4.0,
            seg-1.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        server.enqueue(textResponse(master))
        server.enqueue(textResponse(media))
        server.enqueue(binaryResponse(clearTs))

        val (recorded, _) = recordToBuffer(channel(server.url("/live/master.m3u8").toString()))
        assertArrayEquals(clearTs, recorded)
        assertEquals("/live/master.m3u8", server.takeRequest().path)
        assertEquals("/live/high.m3u8", server.takeRequest().path)
        assertEquals("/live/seg-1.ts", server.takeRequest().path)
    }

    @Test
    fun recordsSeparateAdtsAudioRenditionIntoCombinedTransportStream() = runBlocking {
        val videoEs = clearVideoEs()
        val videoTs = tsFromEs(videoEs)
        val timestamp = 0x0000000000ABCDEFL
        val frame1 = adtsFrame(90, 1)
        val frame2 = adtsFrame(120, 2)
        val audioSegment = id3WithTimestamp(timestamp) + frame1 + frame2

        val master = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",LANGUAGE="en",NAME="English",DEFAULT=YES,AUTOSELECT=YES,URI="audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=400000,CODECS="avc1.4d401e,mp4a.40.2",AUDIO="aud"
            video.m3u8
        """.trimIndent()
        val videoPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:5
            #EXT-X-TARGETDURATION:4
            #EXT-X-MEDIA-SEQUENCE:10
            #EXTINF:4.0,
            seg-v.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val audioPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:5
            #EXT-X-TARGETDURATION:4
            #EXT-X-MEDIA-SEQUENCE:10
            #EXTINF:4.0,
            seg-a.aac
            #EXT-X-ENDLIST
        """.trimIndent()

        server.enqueue(textResponse(master))
        server.enqueue(textResponse(videoPlaylist))
        server.enqueue(binaryResponse(videoTs))
        server.enqueue(textResponse(audioPlaylist))
        server.enqueue(binaryResponse(audioSegment))

        val (recorded, extension) = recordToBuffer(channel(server.url("/live/master.m3u8").toString()))
        assertEquals("ts", extension)
        assertTrue(SampleAesTestTs.allSyncValid(recorded))

        val program = TsProgramParser.parse(recorded)
        assertNotNull(program)
        val videoEntry = program!!.streams.firstOrNull { it.streamType == 0x1B }
        val audioEntry = program.streams.firstOrNull { it.streamType == 0x0F }
        assertNotNull(videoEntry)
        assertNotNull(audioEntry)
        assertEquals(0x21, videoEntry!!.pid)
        assertEquals(2, program.streams.size)

        // Video packets survive under the original video PID.
        val videoPes = SampleAesTestTs.extractPes(recorded, 0x21)
        assertEquals(1, videoPes.size)
        assertArrayEquals(videoEs, videoPes[0].es)

        // The ADTS frames were wrapped into a PES packet carrying the ID3 timestamp.
        val audioPackets = extractPesBytes(recorded, audioEntry!!.pid)
        assertEquals(1, audioPackets.size)
        val audioPes = audioPackets[0]
        val pts = (((audioPes.header[9].toLong() and 0x0E) shl 29) or
            ((audioPes.header[10].toLong() and 0xFF) shl 22) or
            ((audioPes.header[11].toLong() and 0xFE) shl 14) or
            ((audioPes.header[12].toLong() and 0xFF) shl 7) or
            ((audioPes.header[13].toLong() and 0xFE) ushr 1))
        assertEquals(timestamp, pts)
        assertArrayEquals(frame1 + frame2, audioPes.es)
        assertEquals("/live/master.m3u8", server.takeRequest().path)
        assertEquals("/live/video.m3u8", server.takeRequest().path)
        assertEquals("/live/seg-v.ts", server.takeRequest().path)
        assertEquals("/live/audio.m3u8", server.takeRequest().path)
        assertEquals("/live/seg-a.aac", server.takeRequest().path)
    }

    @Test
    fun alignsLiveSeparateAudioRenditionBySequenceAndWrites183BytePesWithoutPaddingGarbage() = runBlocking {
        val videoEs = clearVideoEs()
        val videoTs = tsFromEs(videoEs)
        // 353-byte ADTS payload -> 14-byte PES header + 353 = 367 bytes = 184 + 183 remaining (exact 1-byte adaptation edge).
        val edgeFrame = adtsFrame(346, 7)
        assertEquals(353, edgeFrame.size)
        val tsEpoch = 300_000L
        val audioMatchSeg = id3WithTimestamp(tsEpoch) + edgeFrame
        val audioOldSeg = id3WithTimestamp(10_000L) + adtsFrame(90, 1)

        val master = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",LANGUAGE="en",NAME="English",DEFAULT=YES,AUTOSELECT=YES,URI="audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=400000,CODECS="avc1.4d401e,mp4a.40.2",AUDIO="aud"
            video.m3u8
        """.trimIndent()
        val videoPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:5
            #EXT-X-TARGETDURATION:4
            #EXT-X-MEDIA-SEQUENCE:200
            #EXTINF:4.0,
            seg-200.ts
            #EXTINF:4.0,
            seg-201.ts
        """.trimIndent()
        val audioPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:5
            #EXT-X-TARGETDURATION:4
            #EXT-X-MEDIA-SEQUENCE:200
            #EXTINF:4.0,
            aud-200.aac
            #EXTINF:4.0,
            aud-201.aac
            #EXTINF:4.0,
            aud-202.aac
        """.trimIndent()

        val requested = ArrayList<String>()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requested.add(path)
                return when (path) {
                    "/sync/master.m3u8" -> textResponse(master)
                    "/sync/video.m3u8" -> textResponse(videoPlaylist)
                    "/sync/seg-201.ts" -> binaryResponse(videoTs)
                    "/sync/audio.m3u8" -> textResponse(audioPlaylist)
                    "/sync/aud-201.aac" -> binaryResponse(audioMatchSeg)
                    "/sync/aud-202.aac" -> binaryResponse(audioMatchSeg)
                    "/sync/aud-200.aac" -> binaryResponse(audioOldSeg)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        var stopped = false
        val (recorded, extension) = recordToBuffer(
            channel = channel(server.url("/sync/master.m3u8").toString()),
            shouldStop = { stopped },
            onProgress = { stopped = true },
        )
        assertEquals("ts", extension)
        assertFalse(requested.contains("/sync/aud-200.aac"))
        assertTrue(requested.contains("/sync/aud-201.aac"))
        assertTrue(SampleAesTestTs.allSyncValid(recorded))

        // Check RecordingTsWriter exact 183-byte remaining packet handling with no trailing 0xFF stuffing leakage.
        val out = ByteArrayOutputStream()
        val writer = RecordingTsWriter(
            RecordingOutput("edge.ts", "file:///edge.ts", "ts", isAppend = false, stream = out),
            videoStreamType = null,
            audioStreamType = 0x0F,
        )
        writer.start()
        writer.writeAudio(edgeFrame, 90_000L)
        writer.flush()
        val edgeBytes = out.toByteArray()
        assertTrue(SampleAesTestTs.allSyncValid(edgeBytes))
        val extracted = extractPesBytes(edgeBytes, 0x0101).single()
        assertArrayEquals(edgeFrame, extracted.es)
    }

    // ------------------------------------------------------------------ helpers

    private class ExtractedPes(val header: ByteArray, val es: ByteArray)

    private fun extractPesBytes(ts: ByteArray, pidWanted: Int): List<ExtractedPes> {
        val result = ArrayList<ExtractedPes>()
        var current = ByteArrayOutputStream()
        var started = false
        var offset = 0
        while (offset + 188 <= ts.size) {
            val packet = ts.copyOfRange(offset, offset + 188)
            offset += 188
            val pid = ((packet[1].toInt() and 0x1F) shl 8) or (packet[2].toInt() and 0xFF)
            if (pid != pidWanted) continue
            val pusi = (packet[1].toInt() and 0x40) != 0
            val afc = (packet[3].toInt() ushr 4) and 0x03
            var start = 4
            if ((afc and 0x02) != 0) start += 1 + (packet[4].toInt() and 0xFF)
            if ((afc and 0x01) == 0 || start >= 188) continue
            if (pusi) {
                if (started) result.add(decodePes(current.toByteArray()))
                current = ByteArrayOutputStream()
                started = true
            }
            if (started) current.write(packet, start, 188 - start)
        }
        if (started) result.add(decodePes(current.toByteArray()))
        return result
    }

    private fun decodePes(pes: ByteArray): ExtractedPes {
        val headerDataLength = pes[8].toInt() and 0xFF
        val esStart = 9 + headerDataLength
        val pesLength = ((pes[4].toInt() and 0xFF) shl 8) or (pes[5].toInt() and 0xFF)
        val esEnd = if (pesLength > 0) minOf(pes.size, 6 + pesLength) else pes.size
        return ExtractedPes(pes.copyOfRange(0, esStart), pes.copyOfRange(esStart, esEnd))
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
}
