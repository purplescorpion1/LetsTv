package com.letstv.app.data.recording

import com.letstv.app.data.model.Channel
import com.letstv.app.data.player.ClearKeys
import com.letstv.app.data.player.SampleAesTestTs
import java.io.ByteArrayOutputStream
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * End-to-end recorder tests for adaptive fragmented-MP4 streams: DASH (clear, ClearKey static key,
 * ClearKey licence server, VOD + live polling, Widevine rejection) and SmoothStreaming, all
 * remuxed into a single MPEG-TS file by Fmp4TsRemuxer.
 */
class AdaptiveRecorderTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient

    private val sps = byteArrayOf(0x67, 0x64, 0x00, 0x1F, 0xAC.toByte(), 0xD9.toByte(), 0x40, 0x50, 0x05, 0xBB.toByte(), 0x01, 0x10, 0x00, 0x00, 0x03, 0x00)
    private val pps = byteArrayOf(0x68, 0xEB.toByte(), 0xE3.toByte(), 0xCB.toByte(), 0x22, 0xC0.toByte())
    private val aacConfig = byteArrayOf(0x11, 0x90.toByte()) // AAC-LC, 48000 Hz, stereo

    private val videoPayload1 = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88.toByte(), 0x99.toByte())
    private val videoPayload2 = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06)
    private val videoPayload3 = byteArrayOf(0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0x27, 0x28)

    private val audioPayload1 = byteArrayOf(0x21, 0x10, 0x04)
    private val audioPayload2 = byteArrayOf(0x22, 0x11, 0x05)
    private val audioPayload3 = byteArrayOf(0x23, 0x12, 0x06)
    private val audioPayload4 = byteArrayOf(0x24, 0x13, 0x07)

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

    // ------------------------------------------------------------------ DASH VOD (clear, AVC + AAC)

    @Test
    fun recordsVodDashWithAvcAndAacIntoCombinedTransportStream() = runBlocking {
        val initVideo = videoInit(timescale = 1000)
        val initAudio = audioInit(timescale = 48000)

        // Chunk 1: IDR (with composition offset on the second sample), chunk 2: one IDR sample.
        val videoSeg1 = fmp4Fragment(
            trackId = 1,
            baseDecodeTime = 0,
            samples = listOf(
                Sample(lenPrefixed(videoPayload1), duration = 2000, cts = 0, sync = true),
                Sample(lenPrefixed(videoPayload2), duration = 2000, cts = 500, sync = false),
            ),
        )
        val videoSeg2 = fmp4Fragment(
            trackId = 1,
            baseDecodeTime = 4000,
            samples = listOf(Sample(lenPrefixed(videoPayload3), duration = 4000, cts = 0, sync = true)),
        )
        val audioSeg1 = fmp4Fragment(
            trackId = 1,
            baseDecodeTime = 0,
            samples = listOf(
                Sample(audioPayload1, duration = 96000, cts = 0, sync = true),
                Sample(audioPayload2, duration = 96000, cts = 0, sync = true),
            ),
        )
        val audioSeg2 = fmp4Fragment(
            trackId = 1,
            baseDecodeTime = 192000,
            samples = listOf(
                Sample(audioPayload3, duration = 96000, cts = 0, sync = true),
                Sample(audioPayload4, duration = 96000, cts = 0, sync = true),
            ),
        )

        enqueueText(dashVodManifest())
        enqueueBytes(initVideo)
        enqueueBytes(initAudio)
        enqueueBytes(videoSeg1)
        enqueueBytes(audioSeg1)
        enqueueBytes(videoSeg2)
        enqueueBytes(audioSeg2)

        val channel = adaptiveChannel(server.url("/vod/stream.mpd").toString(), "mpd")
        val (recorded, extension) = recordChannel(channel)

        assertEquals("ts", extension)
        assertTrue(recorded.isNotEmpty())
        assertTrue(SampleAesTestTs.allSyncValid(recorded))

        val program = TsProgramParser.parse(recorded)
        assertNotNull(program)
        val videoEntry = program!!.streams.firstOrNull { it.streamType == 0x1B }
        val audioEntry = program.streams.firstOrNull { it.streamType == 0x0F }
        assertNotNull(videoEntry)
        assertNotNull(audioEntry)
        assertEquals(2, program.streams.size)
        // Documented PIDs of RecordingTsWriter.
        assertEquals(0x0100, videoEntry!!.pid)
        assertEquals(0x0101, audioEntry!!.pid)

        // Video access units: sync samples carry SPS/PPS, non-sync samples do not.
        val videoPes = SampleAesTestTs.extractPes(recorded, 0x0100)
        assertEquals(3, videoPes.size)
        assertArrayEquals(
            annexB(sps, pps, videoPayload1),
            videoPes[0].es,
        )
        assertArrayEquals(annexB(videoPayload2), videoPes[1].es)
        assertArrayEquals(annexB(sps, pps, videoPayload3), videoPes[2].es)

        // Timestamps: base is 1 s (90 kHz), cts offsets and durations are converted from the track timescale.
        assertEquals(90_000L, readPts(videoPes[0].header))
        val header1 = videoPes[1].header
        assertEquals(0xC0, header1[7].toInt() and 0xC0) // PTS + DTS present when cts != 0
        val (pts1, dts1) = readPtsDts(header1)
        assertEquals(270_000L, dts1) // +2 s sample duration
        assertEquals(270_000L + 45_000L, pts1) // +500 ms composition offset at 90 kHz
        assertEquals(450_000L, readPts(videoPes[2].header)) // tfdt 4000 / 1000 = 4 s

        // First video packet carries a PCR (adaptation field with PCR flag).
        val adaptation = videoPes[0].firstAdaptation
        assertNotNull(adaptation)
        assertTrue((adaptation!![0].toInt() and 0x10) != 0)
        val pcrBase = ((adaptation[1].toLong() and 0xFF) shl 25) or
            ((adaptation[2].toLong() and 0xFF) shl 17) or
            ((adaptation[3].toLong() and 0xFF) shl 9) or
            ((adaptation[4].toLong() and 0xFF) shl 1) or
            ((adaptation[5].toLong() and 0x80) ushr 7)
        assertEquals(90_000L, pcrBase)

        // Audio PES: one ADTS frame per sample (7 byte header + raw AAC payload), 48 kHz stereo config.
        val audioPes = SampleAesTestTs.extractPes(recorded, 0x0101)
        assertEquals(4, audioPes.size)
        assertArrayEquals(adts(audioPayload1), audioPes[0].es)
        assertArrayEquals(adts(audioPayload2), audioPes[1].es)
        assertArrayEquals(adts(audioPayload3), audioPes[2].es)
        assertArrayEquals(adts(audioPayload4), audioPes[3].es)
        assertEquals(90_000L, readPts(audioPes[0].header))
        assertEquals(270_000L, readPts(audioPes[1].header)) // +2 s
        assertEquals(450_000L, readPts(audioPes[2].header)) // tfdt 192000 / 48000 = 4 s
        assertEquals(630_000L, readPts(audioPes[3].header))

        val paths = List(7) { server.takeRequest().path }
        assertEquals(
            listOf(
                "/vod/stream.mpd",
                "/vod/v/init.mp4",
                "/vod/a/init.mp4",
                "/vod/v/1.m4s",
                "/vod/a/1.m4s",
                "/vod/v/2.m4s",
                "/vod/a/2.m4s",
            ),
            paths,
        )
    }

    // ------------------------------------------------------------------ DASH live polling

    @Test
    fun recordsLiveDashPollingForNewSegments() = runBlocking {
        val initVideo = videoInit(timescale = 1000)
        val initAudio = audioInit(timescale = 1000)
        val sampleDurations = 2000L
        val videoSeg1 = fmp4Fragment(1, 0, listOf(Sample(lenPrefixed(videoPayload1), sampleDurations, 0, true)))
        val videoSeg2 = fmp4Fragment(1, 2000, listOf(Sample(lenPrefixed(videoPayload2), sampleDurations, 0, false)))
        val videoSeg3 = fmp4Fragment(1, 4000, listOf(Sample(lenPrefixed(videoPayload3), sampleDurations, 0, true)))
        val audioSeg1 = fmp4Fragment(1, 0, listOf(Sample(audioPayload1, sampleDurations, 0, true)))
        val audioSeg2 = fmp4Fragment(1, 2000, listOf(Sample(audioPayload2, sampleDurations, 0, true)))
        val audioSeg3 = fmp4Fragment(1, 4000, listOf(Sample(audioPayload3, sampleDurations, 0, true)))

        val now = System.currentTimeMillis()
        val firstManifest = dashLiveManifest(availabilityStartTimeMs = now - 2_500L)
        val secondManifest = dashLiveManifest(availabilityStartTimeMs = now - 6_500L)

        val dispatcher = object : Dispatcher() {
            private var manifestCalls = 0
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path
                return when (path) {
                    "/live/stream.mpd" -> {
                        manifestCalls++
                        val body = if (manifestCalls == 1) firstManifest else secondManifest
                        MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "application/dash+xml")
                            .setBody(body)
                    }
                    "/live/v/init.mp4" -> binary(initVideo)
                    "/live/a/init.mp4" -> binary(initAudio)
                    "/live/v/1.m4s" -> binary(videoSeg1)
                    "/live/a/1.m4s" -> binary(audioSeg1)
                    "/live/v/2.m4s" -> binary(videoSeg2)
                    "/live/a/2.m4s" -> binary(audioSeg2)
                    "/live/v/3.m4s" -> binary(videoSeg3)
                    "/live/a/3.m4s" -> binary(audioSeg3)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.dispatcher = dispatcher

        var progressCalls = 0
        var stopped = false
        val sink = ByteArrayOutputStream()
        var extensionUsed = ""
        val recorder = ChannelRecorder(
            client = client,
            channel = adaptiveChannel(server.url("/live/stream.mpd").toString(), "mpd"),
            openOutput = { extension ->
                extensionUsed = extension
                RecordingOutput("rec.$extension", "file:///rec.$extension", extension, isAppend = false, stream = sink)
            },
        )
        recorder.record(
            shouldStop = { stopped },
            onProgress = {
                progressCalls++
                if (progressCalls >= 3) stopped = true
            },
        )

        assertEquals("ts", extensionUsed)
        val recorded = sink.toByteArray()
        assertTrue(SampleAesTestTs.allSyncValid(recorded))

        val program = TsProgramParser.parse(recorded)
        assertNotNull(program)
        assertEquals(0x1B, program!!.streams.firstOrNull { it.streamType == 0x1B }?.streamType)
        assertEquals(0x0F, program.streams.firstOrNull { it.streamType == 0x0F }?.streamType)

        // Live start: newest complete segment (2 in first manifest), then newer segments after refresh.
        val videoPes = SampleAesTestTs.extractPes(recorded, 0x0100)
        assertEquals(2, videoPes.size)
        assertArrayEquals(annexB(sps, pps, videoPayload1), videoPes[0].es)
        assertArrayEquals(annexB(videoPayload2), videoPes[1].es)
        val audioPes = SampleAesTestTs.extractPes(recorded, 0x0101)
        assertEquals(1, audioPes.size)
        assertArrayEquals(adts(audioPayload1), audioPes[0].es)

        val manifestRequests = server.requestCount
        assertTrue("manifest should be refreshed", manifestRequests >= 2)
    }

    // ------------------------------------------------------------------ DASH SegmentTimeline ($Time$)

    @Test
    fun recordsDashSegmentTimelineTimeTemplate() = runBlocking {
        val initVideo = videoInit(timescale = 1000)
        val seg0 = fmp4Fragment(1, 0, listOf(Sample(lenPrefixed(videoPayload1), 4000, 0, true)))
        val seg1 = fmp4Fragment(1, 4000, listOf(Sample(lenPrefixed(videoPayload2), 4000, 0, false)))
        val manifest = """
            <?xml version="1.0" encoding="UTF-8"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT8S">
              <Period id="1" start="PT0S">
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <Representation id="v1" bandwidth="900000" width="640" height="360">
                    <SegmentTemplate initialization="v/init.mp4" media="v/${'$'}Time${'$'}.m4s" timescale="1000">
                      <SegmentTimeline>
                        <S t="0" d="4000" r="1"/>
                      </SegmentTimeline>
                    </SegmentTemplate>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        enqueueText(manifest)
        enqueueBytes(initVideo)
        enqueueBytes(seg0)
        enqueueBytes(seg1)

        val channel = adaptiveChannel(server.url("/timeline/stream.mpd").toString(), "mpd")
        val (recorded, _) = recordChannel(channel)

        val videoPes = SampleAesTestTs.extractPes(recorded, 0x0100)
        assertEquals(2, videoPes.size)
        assertArrayEquals(annexB(sps, pps, videoPayload1), videoPes[0].es)
        assertArrayEquals(annexB(videoPayload2), videoPes[1].es)
        assertEquals(90_000L, readPts(videoPes[0].header))
        assertEquals(450_000L, readPts(videoPes[1].header)) // tfdt 4000 / 1000 = 4 s

        val paths = List(4) { server.takeRequest().path }
        assertEquals(
            listOf("/timeline/stream.mpd", "/timeline/v/init.mp4", "/timeline/v/0.m4s", "/timeline/v/4000.m4s"),
            paths,
        )
    }

    // ------------------------------------------------------------------ DASH SegmentBase (single file)

    @Test
    fun recordsDashSegmentBaseSingleFileVod() = runBlocking {
        val moov = videoInit(timescale = 1000)
        val seg1 = fmp4Fragment(1, 0, listOf(Sample(lenPrefixed(videoPayload1), 4000, 0, true)))
        val seg2 = fmp4Fragment(1, 4000, listOf(Sample(lenPrefixed(videoPayload2), 4000, 0, false)))
        val sidxPayload = intBytes(1) + intBytes(1000) + intBytes(0) + intBytes(0) +
            shortBytes(0) + shortBytes(2) +
            intBytes(seg1.size) + intBytes(4000) + intBytes(0x90000000.toInt()) +
            intBytes(seg2.size) + intBytes(4000) + intBytes(0x90000000.toInt())
        val sidx = fullBox("sidx", 0, 0, sidxPayload)
        val file = moov + sidx + seg1 + seg2
        val initRange = "0-${moov.size - 1}"
        val indexStart = moov.size
        val indexRange = "$indexStart-${indexStart + sidx.size - 1}"

        val manifest = """
            <?xml version="1.0" encoding="UTF-8"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT8S">
              <Period id="1" start="PT0S">
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <Representation id="v1" bandwidth="1000000" width="640" height="360">
                    <BaseURL>video.mp4</BaseURL>
                    <SegmentBase indexRange="$indexRange" timescale="1000">
                      <Initialization range="$initRange"/>
                    </SegmentBase>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()

        val rangeHeaders = ArrayList<String>()
        val dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when (path) {
                    "/segbase/stream.mpd" -> MockResponse().setResponseCode(200).setBody(manifest)
                    "/segbase/video.mp4" -> {
                        val header = request.getHeader("Range").orEmpty()
                        rangeHeaders.add(header)
                        val spec = header.removePrefix("bytes=")
                        val start = spec.substringBefore('-').toInt()
                        val end = spec.substringAfter('-').toInt().coerceAtMost(file.size - 1)
                        val slice = file.copyOfRange(start, end + 1)
                        MockResponse()
                            .setResponseCode(206)
                            .setHeader("Content-Range", "bytes $start-$end/${file.size}")
                            .setHeader("Content-Type", "video/mp4")
                            .setBody(Buffer().write(slice))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.dispatcher = dispatcher

        val channel = adaptiveChannel(server.url("/segbase/stream.mpd").toString(), "mpd")
        val (recorded, extension) = recordChannel(channel)

        assertEquals("ts", extension)
        assertTrue(SampleAesTestTs.allSyncValid(recorded))
        val videoPes = SampleAesTestTs.extractPes(recorded, 0x0100)
        assertEquals(2, videoPes.size)
        assertArrayEquals(annexB(sps, pps, videoPayload1), videoPes[0].es)
        assertArrayEquals(annexB(videoPayload2), videoPes[1].es)
        assertEquals(90_000L, readPts(videoPes[0].header))
        assertEquals(450_000L, readPts(videoPes[1].header))

        // Init range, index range, then the two media subsegments.
        assertEquals(4, rangeHeaders.size)
        assertEquals("bytes=$initRange", rangeHeaders[0])
        assertEquals("bytes=$indexRange", rangeHeaders[1])
        val seg1Start = indexStart + sidx.size
        assertEquals("bytes=$seg1Start-${seg1Start + seg1.size - 1}", rangeHeaders[2])
        val seg2Start = seg1Start + seg1.size
        assertEquals("bytes=$seg2Start-${file.size - 1}", rangeHeaders[3])
    }

    // ------------------------------------------------------------------ DASH ClearKey (static key)

    @Test
    fun recordsClearKeyEncryptedDashIntoClearTransportStream() = runBlocking {
        val key = ByteArray(16) { (0x31 + it).toByte() }
        val kid = ByteArray(16) { (0xA1 + it).toByte() }
        val iv = ByteArray(8) { (0x11 + it).toByte() }

        val clearVideo = lenPrefixed(videoPayload1)
        val encryptedVideo = encryptCtr(clearVideo, key, iv)
        val initEncrypted = videoInit(timescale = 1000, encrypted = true, kid = kid)
        val segmentEncrypted = fmp4Fragment(
            trackId = 1,
            baseDecodeTime = 0,
            samples = listOf(Sample(encryptedVideo, duration = 4000, cts = 0, sync = true)),
            senc = SencInfo(iv = iv),
        )

        val manifest = """
            <?xml version="1.0" encoding="UTF-8"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT4S">
              <Period id="1" start="PT0S">
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011" value="cenc"/>
                  <ContentProtection schemeIdUri="urn:uuid:e2719d58-a985-b3c9-781a-b030af78d30e" value="ClearKey1.0"/>
                  <Representation id="v1" bandwidth="800000" width="640" height="360">
                    <SegmentTemplate initialization="v/init.mp4" media="v/${'$'}Number${'$'}.m4s"
                      timescale="1000" duration="4000" startNumber="1"/>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()

        enqueueText(manifest)
        enqueueBytes(initEncrypted)
        enqueueBytes(segmentEncrypted)

        val channel = adaptiveChannel(
            url = server.url("/drm/stream.mpd").toString(),
            manifestType = "mpd",
            licenseType = "clearkey",
            licenseKey = hex(kid) + ":" + hex(key),
        )
        val (recorded, extension) = recordChannel(channel)

        assertEquals("ts", extension)
        assertTrue(SampleAesTestTs.allSyncValid(recorded))
        val program = TsProgramParser.parse(recorded)
        assertNotNull(program)
        assertEquals(0x1B, program!!.streams.firstOrNull()?.streamType)
        val videoPes = SampleAesTestTs.extractPes(recorded, 0x0100)
        assertEquals(1, videoPes.size)
        assertArrayEquals(annexB(sps, pps, videoPayload1), videoPes[0].es)
        // No encryption boxes leaked into the output transport stream.
        val text = String(recorded, Charsets.ISO_8859_1)
        assertFalse(text.contains("senc"))
        assertFalse(text.contains("tenc"))
    }

    // ------------------------------------------------------------------ DASH ClearKey (licence server)

    @Test
    fun resolvesClearKeyFromLicenseServerAndRecords() = runBlocking {
        val key = ByteArray(16) { (0x51 + it).toByte() }
        val kid = ByteArray(16) { (0xB2 + it).toByte() }
        val iv = ByteArray(8) { (0x21 + it).toByte() }
        val clearVideo = lenPrefixed(videoPayload2)
        val initEncrypted = videoInit(timescale = 1000, encrypted = true, kid = kid)
        val segmentEncrypted = fmp4Fragment(
            trackId = 1,
            baseDecodeTime = 0,
            samples = listOf(Sample(encryptCtr(clearVideo, key, iv), duration = 4000, cts = 0, sync = true)),
            senc = SencInfo(iv = iv),
        )

        val challengeB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(kid)
        val keyB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(key)
        val kidB64 = challengeB64
        val manifest = """
            <?xml version="1.0" encoding="UTF-8"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT4S">
              <Period id="1" start="PT0S">
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011" value="cenc"/>
                  <Representation id="v1" bandwidth="800000" width="640" height="360">
                    <SegmentTemplate initialization="v/init.mp4" media="v/${'$'}Number${'$'}.m4s"
                      timescale="1000" duration="4000" startNumber="1"/>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()

        val licenseBodies = ArrayList<String>()
        val dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (val path = request.path) {
                    "/drm/stream.mpd" -> MockResponse().setResponseCode(200).setBody(manifest)
                    "/drm/v/init.mp4" -> binary(initEncrypted)
                    "/drm/v/1.m4s" -> binary(segmentEncrypted)
                    "/clearkey" -> {
                        licenseBodies.add(request.body.clone().readUtf8())
                        MockResponse().setResponseCode(200)
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"keys":[{"kty":"oct","kid":"$kidB64","k":"$keyB64"}]}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.dispatcher = dispatcher

        val channel = adaptiveChannel(
            url = server.url("/drm/stream.mpd").toString(),
            manifestType = "mpd",
            licenseType = "clearkey",
            licenseUrl = server.url("/clearkey").toString(),
        )
        val (recorded, _) = recordChannel(channel)

        assertEquals(1, licenseBodies.size)
        assertTrue("licence request carries the key id", licenseBodies[0].contains(challengeB64))
        val videoPes = SampleAesTestTs.extractPes(recorded, 0x0100)
        assertEquals(1, videoPes.size)
        assertArrayEquals(annexB(sps, pps, videoPayload2), videoPes[0].es)
    }

    // ------------------------------------------------------------------ DASH DRM rejection

    @Test
    fun widevineOnlyDashIsRejectedWithClearMessage() = runBlocking {
        val initEncrypted = videoInit(timescale = 1000, encrypted = true, kid = ByteArray(16) { 7 })
        val manifest = """
            <?xml version="1.0" encoding="UTF-8"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT4S">
              <Period id="1" start="PT0S">
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011" value="cenc"/>
                  <ContentProtection schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed" value="Widevine"/>
                  <Representation id="v1" bandwidth="800000">
                    <SegmentTemplate initialization="v/init.mp4" media="v/${'$'}Number${'$'}.m4s"
                      timescale="1000" duration="4000" startNumber="1"/>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        enqueueText(manifest)
        enqueueBytes(initEncrypted)

        val channel = adaptiveChannel(server.url("/drm/stream.mpd").toString(), "mpd")
        val failure = runCatching { recordChannel(channel) }.exceptionOrNull()
        assertNotNull(failure)
        val message = failure!!.message.orEmpty()
        assertTrue("unexpected message: $message", message.contains("Widevine"))
    }

    // ------------------------------------------------------------------ SmoothStreaming

    @Test
    fun recordsSmoothStreamingIntoTransportStream() = runBlocking {
        val manifest = """
            <?xml version="1.0" encoding="utf-8"?>
            <SmoothStreamingMedia MajorVersion="2" MinorVersion="2" TimeScale="10000000" Duration="20000000" IsLive="FALSE">
              <StreamIndex Type="video" Name="video" Chunks="2" TimeScale="10000000"
                  Url="QualityLevels({bitrate})/Fragments(video={start time})">
                <QualityLevel Index="0" Bitrate="1000000" FourCC="H264" MaxWidth="640" MaxHeight="360"
                    CodecPrivateData="${hex(annexBRaw(sps, pps))}"/>
                <c t="0" d="10000000" r="2"/>
              </StreamIndex>
              <StreamIndex Type="audio" Name="audio" Chunks="2" TimeScale="10000000"
                  Url="QualityLevels({bitrate})/Fragments(audio={start time})">
                <QualityLevel Index="1" Bitrate="64000" FourCC="AACL" SamplingRate="48000" Channels="2"
                    CodecPrivateData="1190"/>
                <c t="0" d="10000000" r="2"/>
              </StreamIndex>
            </SmoothStreamingMedia>
        """.trimIndent()

        val videoChunk0 = fmp4Fragment(
            trackId = 1,
            baseDecodeTime = null,
            samples = listOf(Sample(lenPrefixed(videoPayload1), duration = 10_000_000, cts = 0, sync = true)),
        )
        val videoChunk1 = fmp4Fragment(
            trackId = 1,
            baseDecodeTime = null,
            samples = listOf(Sample(lenPrefixed(videoPayload2), duration = 10_000_000, cts = 0, sync = false)),
        )
        val audioChunk0 = fmp4Fragment(
            trackId = 1,
            baseDecodeTime = null,
            samples = listOf(Sample(audioPayload1, duration = 10_000_000, cts = 0, sync = true)),
        )
        val audioChunk1 = fmp4Fragment(
            trackId = 1,
            baseDecodeTime = null,
            samples = listOf(Sample(audioPayload2, duration = 10_000_000, cts = 0, sync = true)),
        )

        enqueueText(manifest)
        enqueueBytes(videoChunk0)
        enqueueBytes(audioChunk0)
        enqueueBytes(videoChunk1)
        enqueueBytes(audioChunk1)

        val channel = adaptiveChannel(server.url("/smooth/Manifest").toString(), "isml")
        val (recorded, extension) = recordChannel(channel)

        assertEquals("ts", extension)
        assertTrue(SampleAesTestTs.allSyncValid(recorded))
        val program = TsProgramParser.parse(recorded)
        assertNotNull(program)
        assertEquals(0x1B, program!!.streams.firstOrNull { it.streamType == 0x1B }?.streamType)
        assertEquals(0x0F, program.streams.firstOrNull { it.streamType == 0x0F }?.streamType)

        val videoPes = SampleAesTestTs.extractPes(recorded, 0x0100)
        assertEquals(2, videoPes.size)
        assertArrayEquals(annexB(sps, pps, videoPayload1), videoPes[0].es)
        assertArrayEquals(annexB(videoPayload2), videoPes[1].es)
        assertEquals(90_000L, readPts(videoPes[0].header))
        assertEquals(180_000L, readPts(videoPes[1].header))

        val audioPes = SampleAesTestTs.extractPes(recorded, 0x0101)
        assertEquals(2, audioPes.size)
        assertArrayEquals(adts(audioPayload1), audioPes[0].es)
        assertArrayEquals(adts(audioPayload2), audioPes[1].es)
        assertEquals(90_000L, readPts(audioPes[0].header))
        assertEquals(180_000L, readPts(audioPes[1].header))

        val paths = List(5) { server.takeRequest().path }
        assertEquals(
            listOf(
                "/smooth/Manifest",
                "/smooth/QualityLevels(1000000)/Fragments(video=0)",
                "/smooth/QualityLevels(64000)/Fragments(audio=0)",
                "/smooth/QualityLevels(1000000)/Fragments(video=10000000)",
                "/smooth/QualityLevels(64000)/Fragments(audio=10000000)",
            ),
            paths,
        )
    }

    @Test
    fun recordsLiveSmoothStreamingPollingForNewChunks() = runBlocking {
        val videoSpsPpsHex = hex(annexBRaw(sps, pps))
        fun manifest(chunkCount: Int): String = """
            <?xml version="1.0" encoding="utf-8"?>
            <SmoothStreamingMedia MajorVersion="2" MinorVersion="2" TimeScale="10000000" Duration="0" IsLive="TRUE">
              <StreamIndex Type="video" Name="video" TimeScale="10000000"
                  Url="QualityLevels({bitrate})/Fragments(video={start time})">
                <QualityLevel Index="0" Bitrate="1000000" FourCC="H264" MaxWidth="640" MaxHeight="360"
                    CodecPrivateData="$videoSpsPpsHex"/>
                <c t="0" d="2000000" r="$chunkCount"/>
              </StreamIndex>
              <StreamIndex Type="audio" Name="audio" TimeScale="10000000"
                  Url="QualityLevels({bitrate})/Fragments(audio={start time})">
                <QualityLevel Index="1" Bitrate="64000" FourCC="AACL" SamplingRate="48000" Channels="2"
                    CodecPrivateData="1190"/>
                <c t="0" d="2000000" r="$chunkCount"/>
              </StreamIndex>
            </SmoothStreamingMedia>
        """.trimIndent()

        val v0 = fmp4Fragment(1, null, listOf(Sample(lenPrefixed(videoPayload1), 2_000_000, 0, true)))
        val v1 = fmp4Fragment(1, null, listOf(Sample(lenPrefixed(videoPayload2), 2_000_000, 0, false)))
        val a0 = fmp4Fragment(1, null, listOf(Sample(audioPayload1, 2_000_000, 0, true)))
        val a1 = fmp4Fragment(1, null, listOf(Sample(audioPayload2, 2_000_000, 0, true)))

        val dispatcher = object : Dispatcher() {
            private var manifestCalls = 0
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/smooth-live/Manifest" -> {
                        manifestCalls++
                        MockResponse().setResponseCode(200).setBody(manifest(if (manifestCalls == 1) 1 else 2))
                    }
                    path.endsWith("Fragments(video=0)") -> binary(v0)
                    path.endsWith("Fragments(video=2000000)") -> binary(v1)
                    path.endsWith("Fragments(audio=0)") -> binary(a0)
                    path.endsWith("Fragments(audio=2000000)") -> binary(a1)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.dispatcher = dispatcher

        var progressCalls = 0
        var stopped = false
        val sink = ByteArrayOutputStream()
        val recorder = ChannelRecorder(
            client = client,
            channel = adaptiveChannel(server.url("/smooth-live/Manifest").toString(), "isml"),
            openOutput = { extension ->
                RecordingOutput("rec.$extension", "file:///rec.$extension", extension, isAppend = false, stream = sink)
            },
        )
        recorder.record(
            shouldStop = { stopped },
            onProgress = {
                progressCalls++
                if (progressCalls >= 3) stopped = true
            },
        )

        val recorded = sink.toByteArray()
        assertTrue(SampleAesTestTs.allSyncValid(recorded))
        val videoPes = SampleAesTestTs.extractPes(recorded, 0x0100)
        assertEquals(2, videoPes.size)
        assertArrayEquals(annexB(sps, pps, videoPayload1), videoPes[0].es)
        assertArrayEquals(annexB(videoPayload2), videoPes[1].es)
        assertEquals(90_000L, readPts(videoPes[0].header))
        assertEquals(90_000L + 18_000L, readPts(videoPes[1].header))
        val audioPes = SampleAesTestTs.extractPes(recorded, 0x0101)
        assertEquals(1, audioPes.size)
        assertArrayEquals(adts(audioPayload1), audioPes[0].es)
    }

    @Test
    fun smoothStreamTimelineKeepsLargeRepeatsCompact() {
        val stream = SmoothStream(
            type = "video",
            timeScale = 10_000_000,
            urlTemplate = null,
            qualities = emptyList(),
            repeats = listOf(SmoothRepeat(startTime = 0, duration = 10_000_000, count = 50_000)),
            totalChunks = 50_000,
        )
        assertEquals(49_999L, stream.chunkAt(49_999)?.index)
        assertEquals(499_990_000_000L, stream.chunkAt(49_999)?.startTime)
        val after = stream.chunksAfter(499_970_000_000L, 5)
        assertEquals(listOf(499_980_000_000L, 499_990_000_000L), after.map { it.startTime })
        assertEquals(listOf(0L, 10_000_000L), stream.chunksFrom(0, 2).map { it.startTime })
    }

    // ------------------------------------------------------------------ HLS fMP4 + separate audio

    @Test
    fun recordsHlsFmp4WithSeparateAudioRenditionIntoCombinedTransportStream() = runBlocking {
        val videoInit = videoInit(timescale = 1000)
        val audioInit = audioInit(timescale = 48000)
        val videoSeg = fmp4Fragment(1, 0, listOf(Sample(lenPrefixed(videoPayload1), 4000, 0, true)))
        val audioSeg = fmp4Fragment(1, 0, listOf(Sample(audioPayload1, 192000, 0, true)))

        val master = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",LANGUAGE="en",NAME="English",DEFAULT=YES,AUTOSELECT=YES,URI="audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,CODECS="avc1.4d401e,mp4a.40.2",AUDIO="aud"
            video.m3u8
        """.trimIndent()
        val videoPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:4
            #EXT-X-MEDIA-SEQUENCE:1
            #EXT-X-MAP:URI="v-init.mp4"
            #EXTINF:4.0,
            v.m4s
            #EXT-X-ENDLIST
        """.trimIndent()
        val audioPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:4
            #EXT-X-MEDIA-SEQUENCE:1
            #EXT-X-MAP:URI="a-init.mp4"
            #EXTINF:4.0,
            a.m4s
            #EXT-X-ENDLIST
        """.trimIndent()

        enqueueText(master)
        enqueueText(videoPlaylist)
        // The decoder downloads the media segment first, then its EXT-X-MAP init segment.
        enqueueBytes(videoSeg)
        enqueueBytes(videoInit)
        enqueueText(audioPlaylist)
        enqueueBytes(audioSeg)
        enqueueBytes(audioInit)

        val channel = adaptiveChannel(server.url("/fmp4hls/master.m3u8").toString(), "hls")
        val (recorded, extension) = recordChannel(channel)

        assertEquals("ts", extension)
        assertTrue(SampleAesTestTs.allSyncValid(recorded))
        val program = TsProgramParser.parse(recorded)
        assertNotNull(program)
        assertEquals(0x1B, program!!.streams.firstOrNull { it.streamType == 0x1B }?.streamType)
        assertEquals(0x0F, program.streams.firstOrNull { it.streamType == 0x0F }?.streamType)
        val videoPes = SampleAesTestTs.extractPes(recorded, 0x0100)
        assertEquals(1, videoPes.size)
        assertArrayEquals(annexB(sps, pps, videoPayload1), videoPes[0].es)
        assertEquals(90_000L, readPts(videoPes[0].header))
        val audioPes = SampleAesTestTs.extractPes(recorded, 0x0101)
        assertEquals(1, audioPes.size)
        assertArrayEquals(adts(audioPayload1), audioPes[0].es)
        assertEquals(90_000L, readPts(audioPes[0].header))
    }

    @Test
    fun recordsSingleTrackFmp4HlsIntoTransportStream() = runBlocking {
        val videoInit = videoInit(timescale = 1000)
        val seg1 = fmp4Fragment(1, 0, listOf(Sample(lenPrefixed(videoPayload1), 2000, 0, true)))
        val seg2 = fmp4Fragment(1, 2000, listOf(Sample(lenPrefixed(videoPayload2), 2000, 0, false)))
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:1
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:2.0,
            seg1.m4s
            #EXTINF:2.0,
            seg2.m4s
            #EXT-X-ENDLIST
        """.trimIndent()

        enqueueText(playlist)
        enqueueBytes(seg1)
        enqueueBytes(videoInit)
        enqueueBytes(seg2)

        val channel = adaptiveChannel(server.url("/singlefmp4/stream.m3u8").toString(), "hls")
        val (recorded, extension) = recordChannel(channel)

        assertEquals("ts", extension)
        assertTrue(SampleAesTestTs.allSyncValid(recorded))
        val videoPes = SampleAesTestTs.extractPes(recorded, 0x0100)
        assertEquals(2, videoPes.size)
        assertArrayEquals(annexB(sps, pps, videoPayload1), videoPes[0].es)
        assertArrayEquals(annexB(videoPayload2), videoPes[1].es)
        assertEquals(90_000L, readPts(videoPes[0].header))
        assertEquals(270_000L, readPts(videoPes[1].header))
    }

    @Test
    fun liveDashDoesNotRequeueOlderSegmentsAcrossPolls() = runBlocking {
        val initVideo = videoInit(timescale = 1000)
        val requestedPaths = java.util.Collections.synchronizedList(ArrayList<String>())
        val now = System.currentTimeMillis()
        // At poll 1, segments 1..4 are complete (duration 2000 ms, edge = 8500 ms -> seg 4 ends at 8000).
        val firstManifest = """
            <?xml version="1.0" encoding="UTF-8"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic"
                 availabilityStartTime="${java.time.Instant.ofEpochMilli(now - 8_500L)}" minimumUpdatePeriod="PT1S">
              <Period id="1" start="PT0S">
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <Representation id="v1" bandwidth="1500000">
                    <SegmentTemplate initialization="v/init.mp4" media="v/${'$'}Number${'$'}.m4s"
                      timescale="1000" duration="2000" startNumber="1"/>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        val secondManifest = """
            <?xml version="1.0" encoding="UTF-8"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic"
                 availabilityStartTime="${java.time.Instant.ofEpochMilli(now - 10_500L)}" minimumUpdatePeriod="PT1S">
              <Period id="1" start="PT0S">
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <Representation id="v1" bandwidth="1500000">
                    <SegmentTemplate initialization="v/init.mp4" media="v/${'$'}Number${'$'}.m4s"
                      timescale="1000" duration="2000" startNumber="1"/>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        val seg4 = fmp4Fragment(1, 6000, listOf(Sample(lenPrefixed(videoPayload1), 2000, 0, true)))
        val seg5 = fmp4Fragment(1, 8000, listOf(Sample(lenPrefixed(videoPayload2), 2000, 0, true)))
        server.dispatcher = object : Dispatcher() {
            private var manifestCalls = 0
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requestedPaths.add(path)
                return when (path) {
                    "/nodup/stream.mpd" -> {
                        manifestCalls++
                        MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "application/dash+xml")
                            .setBody(if (manifestCalls == 1) firstManifest else secondManifest)
                    }
                    "/nodup/v/init.mp4" -> binary(initVideo)
                    "/nodup/v/4.m4s" -> binary(seg4)
                    "/nodup/v/5.m4s" -> binary(seg5)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        var progressCalls = 0
        var stopped = false
        val sink = ByteArrayOutputStream()
        ChannelRecorder(
            client = client,
            channel = adaptiveChannel(server.url("/nodup/stream.mpd").toString(), "mpd"),
            openOutput = { ext ->
                RecordingOutput("rec.$ext", "file:///rec.$ext", ext, isAppend = false, stream = sink)
            },
        ).record(
            shouldStop = { stopped },
            onProgress = {
                progressCalls++
                if (progressCalls >= 2) stopped = true
            },
        )
        assertFalse(requestedPaths.any { it.endsWith("/1.m4s") || it.endsWith("/2.m4s") || it.endsWith("/3.m4s") })
        val videoPes = SampleAesTestTs.extractPes(sink.toByteArray(), 0x0100)
        assertEquals(2, videoPes.size)
        assertEquals(90_000L, readPts(videoPes[0].header))
        assertEquals(270_000L, readPts(videoPes[1].header))
    }

    @Test
    fun parsesAvc3InitAndPreservesNegativeCtsWithShiftedDts() {
        val avcC = box("avcC", byteArrayOf(0x01, 0x64, 0x00, 0x20, 0xFF.toByte(), 0xE0.toByte(), 0x00))
        val entry = box("avc3", ByteArray(78) + avcC)
        val stsd = fullBox("stsd", 0, 0, intBytes(1) + entry)
        val mdhd = fullBox("mdhd", 0, 0, intBytes(0) + intBytes(0) + intBytes(1000) + intBytes(0))
        val hdlr = fullBox("hdlr", 0, 0, intBytes(0) + "vide".toByteArray(Charsets.US_ASCII) + ByteArray(12))
        val tkhd = fullBox("tkhd", 0, 0, intBytes(0) + intBytes(0) + intBytes(1) + ByteArray(8))
        val trak = box("trak", tkhd + box("mdia", mdhd + hdlr + box("minf", box("stbl", stsd))))
        val trex = fullBox("trex", 0, 0, intBytes(1) + intBytes(1) + intBytes(20) + intBytes(0) + intBytes(0x00010000))
        val moov = box("moov", trak + box("mvex", trex))

        val configs = Fmp4InitParser.parse(moov)
        assertEquals(1, configs.size)
        val video = configs[0]
        assertTrue((video.codec as Fmp4Codec.Avc).parameterSets.isEmpty())

        // Construct trun version 1 fragment with negative cts (-20 ms on B frames).
        val samplePayloads = ByteArrayOutputStream()
        val s0 = lenPrefixed(videoPayload1) // IDR: decode=0, cts=0 -> pts=0
        val s1 = lenPrefixed(videoPayload2) // P: decode=20, cts=+40 -> pts=60
        val s2 = lenPrefixed(videoPayload3) // B: decode=40, cts=-20 -> pts=20
        val s3 = lenPrefixed(videoPayload1) // B: decode=60, cts=-20 -> pts=40
        samplePayloads.write(s0); samplePayloads.write(s1); samplePayloads.write(s2); samplePayloads.write(s3)
        val mdat = box("mdat", samplePayloads.toByteArray())
        val sizes = listOf(s0.size, s1.size, s2.size, s3.size)
        val ctsVals = listOf(0, 40, -20, -20)
        fun makeMoof(offset: Int): ByteArray {
            val tfhd = fullBox("tfhd", 0, 0x020000, intBytes(1))
            val tfdt = fullBox("tfdt", 1, 0, longBytes(0L))
            val trunFlags = 0x000001 or 0x000200 or 0x000800
            val tp = ByteArrayOutputStream()
            tp.write(intBytes(4))
            tp.write(intBytes(offset))
            for (i in 0 until 4) {
                tp.write(intBytes(sizes[i]))
                tp.write(intBytes(ctsVals[i]))
            }
            val trun = fullBox("trun", 1, trunFlags, tp.toByteArray())
            return box("moof", fullBox("mfhd", 0, 0, intBytes(1)) + box("traf", tfhd + tfdt + trun))
        }
        val probe = makeMoof(0)
        val seg = makeMoof(probe.size + 8) + mdat
        val parsed = Fmp4FragmentParser.parse(seg, video)
        assertEquals(1, parsed.size)
        assertFalse(parsed[0].samples[0].isSync) // Inherits defaultSampleFlags=0x00010000 from trex!

        val out = ByteArrayOutputStream()
        val muxer = Fmp4TsRemuxer(
            RecordingOutput("test.ts", "file:///test.ts", "ts", isAppend = false, stream = out),
            video = video,
            audio = null,
        )
        muxer.start()
        muxer.writeFragment(seg, parsed[0], video, ignoreTfdt = false)
        muxer.flush()

        val videoPes = SampleAesTestTs.extractPes(out.toByteArray(), 0x0100)
        assertEquals(4, videoPes.size)
        val pts0 = readPts(videoPes[0].header)
        val (pts1, dts1) = readPtsDts(videoPes[1].header)
        val pts2 = readPts(videoPes[2].header)
        val pts3 = readPts(videoPes[3].header)
        // Display timestamps stay distinct in ascending POC order (+20 ms = +1800 ticks each),
        // while DTS is shifted back by 20 ms so PTS >= DTS everywhere.
        assertEquals(90_000L, pts0)
        assertEquals(0x30, videoPes[0].header[9].toInt() and 0xF0)
        assertEquals(0x10, videoPes[0].header[14].toInt() and 0xF0)
        assertEquals(95_400L, pts1)
        assertEquals(90_000L, dts1)
        assertEquals(0x30, videoPes[1].header[9].toInt() and 0xF0)
        assertEquals(0x10, videoPes[1].header[14].toInt() and 0xF0)
        assertEquals(91_800L, pts2)
        assertEquals(0x20, videoPes[2].header[9].toInt() and 0xF0)
        assertEquals(93_600L, pts3)
    }

    @Test
    fun remuxerInterleavesVideoAndAudioPacketsByTimestamp() {
        val video = Fmp4InitParser.parse(videoInit(timescale = 1000)).single()
        val audio = Fmp4InitParser.parse(audioInit(timescale = 1000)).single()
        val out = ByteArrayOutputStream()
        val muxer = Fmp4TsRemuxer(
            RecordingOutput("interleave.ts", "file:///interleave.ts", "ts", isAppend = false, stream = out),
            video = video,
            audio = audio,
        )
        muxer.start()
        val vSeg = fmp4Fragment(
            1,
            0L,
            listOf(
                Sample(lenPrefixed(videoPayload1), 1000L, 0L, true),
                Sample(lenPrefixed(videoPayload2), 1000L, 0L, false),
            ),
        )
        val aSeg = fmp4Fragment(
            2,
            0L,
            listOf(
                Sample(audioPayload1, 1000L, 0L, true),
                Sample(audioPayload2, 1000L, 0L, true),
            ),
        )
        muxer.writeFragment(vSeg, Fmp4FragmentParser.parse(vSeg, video).single(), video)
        muxer.writeFragment(aSeg, Fmp4FragmentParser.parse(aSeg, audio).single(), audio)
        muxer.flush()

        val recorded = out.toByteArray()
        val pidOrder = ArrayList<Int>()
        var offset = 0
        while (offset + 188 <= recorded.size) {
            val pusi = (recorded[offset + 1].toInt() and 0x40) != 0
            val pid = ((recorded[offset + 1].toInt() and 0x1F) shl 8) or (recorded[offset + 2].toInt() and 0xFF)
            if (pusi && (pid == 0x0100 || pid == 0x0101)) pidOrder.add(pid)
            offset += 188
        }
        assertEquals(listOf(0x0100, 0x0101, 0x0100, 0x0101), pidOrder)
    }

    @Test
    fun remuxerAlignsWhenAudioStartsEarlierThanVideo() {
        val video = Fmp4InitParser.parse(videoInit(timescale = 1000)).single()
        val audio = Fmp4InitParser.parse(audioInit(timescale = 1000)).single()
        val out = ByteArrayOutputStream()
        val muxer = Fmp4TsRemuxer(
            RecordingOutput("sync.ts", "file:///sync.ts", "ts", isAppend = false, stream = out),
            video = video,
            audio = audio,
        )
        muxer.start()
        val vSeg = fmp4Fragment(1, 10_000L, listOf(Sample(lenPrefixed(videoPayload1), 2000L, 0L, true)))
        val aSeg = fmp4Fragment(2, 7_000L, listOf(Sample(audioPayload1, 2000L, 0L, true)))
        // Video arrives first at t=10s, audio arrives second at t=7s (3s earlier than video).
        muxer.writeFragment(vSeg, Fmp4FragmentParser.parse(vSeg, video).single(), video)
        muxer.writeFragment(aSeg, Fmp4FragmentParser.parse(aSeg, audio).single(), audio)
        muxer.flush()

        val recorded = out.toByteArray()
        val vPts = readPts(SampleAesTestTs.extractPes(recorded, 0x0100).single().header)
        val aPts = readPts(SampleAesTestTs.extractPes(recorded, 0x0101).single().header)
        // Audio anchors at 1.000s (90_000) and video shifts +3.000s ahead to 4.000s (360_000).
        assertEquals(90_000L, aPts)
        assertEquals(360_000L, vPts)
    }

    // ------------------------------------------------------------------ fixtures

    private data class Sample(val data: ByteArray, val duration: Long, val cts: Long, val sync: Boolean)

    private class SencInfo(val iv: ByteArray)

    private fun adaptiveChannel(
        url: String,
        manifestType: String,
        licenseType: String? = null,
        licenseKey: String? = null,
        licenseUrl: String? = null,
    ): Channel = Channel(
        id = "ch1",
        playlistId = "pl1",
        name = "Adaptive Channel",
        url = url,
        manifestType = manifestType,
        licenseType = licenseType,
        licenseKey = licenseKey,
        licenseUrl = licenseUrl,
    )

    private suspend fun recordChannel(channel: Channel): Pair<ByteArray, String> {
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
        recorder.record(shouldStop = { false }, onProgress = {})
        return sink.toByteArray() to extensionUsed
    }

    private fun dashVodManifest(): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT8S">
          <Period id="1" start="PT0S">
            <AdaptationSet contentType="video" mimeType="video/mp4">
              <Representation id="v1" bandwidth="1500000" width="1280" height="720">
                <SegmentTemplate initialization="v/init.mp4" media="v/${'$'}Number${'$'}.m4s"
                  timescale="1000" duration="4000" startNumber="1"/>
              </Representation>
            </AdaptationSet>
            <AdaptationSet contentType="audio" mimeType="audio/mp4">
              <Representation id="a1" bandwidth="128000">
                <SegmentTemplate initialization="a/init.mp4" media="a/${'$'}Number${'$'}.m4s"
                  timescale="48000" duration="192000" startNumber="1"/>
              </Representation>
            </AdaptationSet>
          </Period>
        </MPD>
    """.trimIndent()

    private fun dashLiveManifest(availabilityStartTimeMs: Long): String {
        val stamp = java.time.Instant.ofEpochMilli(availabilityStartTimeMs).toString()
        return """
            <?xml version="1.0" encoding="UTF-8"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic"
                 availabilityStartTime="$stamp" minimumUpdatePeriod="PT1S">
              <Period id="1" start="PT0S">
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <Representation id="v1" bandwidth="1500000">
                    <SegmentTemplate initialization="v/init.mp4" media="v/${'$'}Number${'$'}.m4s"
                      timescale="1000" duration="2000" startNumber="1"/>
                  </Representation>
                </AdaptationSet>
                <AdaptationSet contentType="audio" mimeType="audio/mp4">
                  <Representation id="a1" bandwidth="128000">
                    <SegmentTemplate initialization="a/init.mp4" media="a/${'$'}Number${'$'}.m4s"
                      timescale="1000" duration="2000" startNumber="1"/>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
    }

    // ------------------------------------------------------------------ fMP4 fixture builders

    private fun videoInit(timescale: Long, encrypted: Boolean = false, kid: ByteArray? = null): ByteArray {
        val avcC = box(
            "avcC",
            byteArrayOf(0x01, 0x64, 0x00, 0x1F, 0xFF.toByte(), 0xE1.toByte()) +
                shortBytes(sps.size) + sps +
                byteArrayOf(0x01) + shortBytes(pps.size) + pps,
        )
        val entryPayload = if (!encrypted) {
            ByteArray(78) + avcC
        } else {
            val k = kid ?: ByteArray(16)
            val tenc = fullBox("tenc", 0, 0, byteArrayOf(0, 0, 1, 8) + k)
            val schm = fullBox("schm", 0, 0, "cenc".toByteArray(Charsets.US_ASCII) + intBytes(0x00010000))
            val sinf = box("sinf", box("frma", "avc1".toByteArray(Charsets.US_ASCII)) + schm + box("schi", tenc))
            ByteArray(78) + avcC + sinf
        }
        val entry = box(if (encrypted) "encv" else "avc1", entryPayload)
        val stsd = fullBox("stsd", 0, 0, intBytes(1) + entry)
        val stbl = box("stbl", stsd)
        val minf = box("minf", stbl)
        val tkhd = fullBox("tkhd", 0, 0, intBytes(0) + intBytes(0) + intBytes(1) + ByteArray(8))
        val mdhd = fullBox("mdhd", 0, 0, intBytes(0) + intBytes(0) + intBytes(timescale.toInt()) + intBytes(0))
        val hdlr = fullBox("hdlr", 0, 0, intBytes(0) + "vide".toByteArray(Charsets.US_ASCII) + ByteArray(12))
        val trak = box("trak", tkhd + box("mdia", mdhd + hdlr + minf))
        val moov = box("moov", trak)
        return if (encrypted) box("pssh", ByteArray(24)) + moov else moov
    }

    private fun audioInit(timescale: Long): ByteArray {
        val sampleEntry = ByteArray(28)
        sampleEntry[17] = 2 // channelcount = 2
        val sampleRate = 48000 shl 16
        sampleEntry[24] = ((sampleRate ushr 24) and 0xFF).toByte()
        sampleEntry[25] = ((sampleRate ushr 16) and 0xFF).toByte()
        sampleEntry[26] = ((sampleRate ushr 8) and 0xFF).toByte()
        sampleEntry[27] = (sampleRate and 0xFF).toByte()

        val dsi = byteArrayOf(0x05, aacConfig.size.toByte()) + aacConfig
        val decoderConfig = byteArrayOf(0x40, 0x15, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0)
        val dcd = byteArrayOf(0x04, (decoderConfig.size + dsi.size).toByte()) + decoderConfig + dsi
        val esBody = byteArrayOf(0, 0, 0) + dcd
        val es = byteArrayOf(0x03, esBody.size.toByte()) + esBody
        val esds = fullBox("esds", 0, 0, ByteArray(4) + es)

        val entry = box("mp4a", sampleEntry + esds)
        val stsd = fullBox("stsd", 0, 0, intBytes(1) + entry)
        val stbl = box("stbl", stsd)
        val minf = box("minf", stbl)
        val tkhd = fullBox("tkhd", 0, 0, intBytes(0) + intBytes(0) + intBytes(2) + ByteArray(8))
        val mdhd = fullBox("mdhd", 0, 0, intBytes(0) + intBytes(0) + intBytes(timescale.toInt()) + intBytes(0))
        val hdlr = fullBox("hdlr", 0, 0, intBytes(0) + "soun".toByteArray(Charsets.US_ASCII) + ByteArray(12))
        val trak = box("trak", tkhd + box("mdia", mdhd + hdlr + minf))
        return box("moov", trak)
    }

    private fun lenPrefixed(vararg payloads: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        payloads.forEach { payload ->
            out.write(intBytes(payload.size))
            out.write(payload)
        }
        return out.toByteArray()
    }

    private fun annexB(vararg nals: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        nals.forEach { nal ->
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(nal)
        }
        return out.toByteArray()
    }

    private fun annexBRaw(vararg nals: ByteArray): ByteArray = annexB(*nals)

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun fmp4Fragment(
        trackId: Int,
        baseDecodeTime: Long?,
        samples: List<Sample>,
        senc: SencInfo? = null,
    ): ByteArray {
        val samplePayloads = ByteArrayOutputStream()
        samples.forEach { samplePayloads.write(it.data) }
        val mdat = box("mdat", samplePayloads.toByteArray())

        fun moofWithOffset(dataOffset: Int): ByteArray {
            val tfhd = fullBox("tfhd", 0, 0x020000, intBytes(trackId))
            val tfdt = if (baseDecodeTime != null) {
                fullBox("tfdt", 1, 0, longBytes(baseDecodeTime))
            } else {
                ByteArray(0)
            }
            var trunFlags = 0x000001 or 0x000100 or 0x000200 or 0x000400
            val includeCts = senc != null || samples.any { it.cts != 0L }
            if (includeCts) trunFlags = trunFlags or 0x000800
            val trunPayload = ByteArrayOutputStream()
            trunPayload.write(intBytes(samples.size))
            trunPayload.write(intBytes(dataOffset))
            samples.forEach { sample ->
                trunPayload.write(intBytes(sample.duration.toInt()))
                trunPayload.write(intBytes(sample.data.size))
                trunPayload.write(intBytes(if (sample.sync) 0 else 0x00010000))
                if (includeCts) trunPayload.write(intBytes(sample.cts.toInt()))
            }
            val trun = fullBox("trun", 0, trunFlags, trunPayload.toByteArray())
            val sencBox = if (senc != null) {
                val first = samples.first()
                fullBox(
                    "senc",
                    0,
                    0x000002,
                    intBytes(samples.size) + senc.iv + shortBytes(1) + shortBytes(0) + intBytes(first.data.size),
                )
            } else {
                ByteArray(0)
            }
            val mfhd = fullBox("mfhd", 0, 0, intBytes(1))
            val traf = box("traf", tfhd + tfdt + trun + sencBox)
            return box("moof", mfhd + traf)
        }

        val zero = moofWithOffset(0)
        return moofWithOffset(zero.size + 8) + mdat
    }

    private fun encryptCtr(clear: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv.copyOf(8) + ByteArray(8)))
        return cipher.doFinal(clear)
    }

    private fun adts(payload: ByteArray): ByteArray {
        val frameLength = 7 + payload.size
        val frame = ByteArray(frameLength)
        frame[0] = 0xFF.toByte()
        frame[1] = 0xF1.toByte()
        frame[2] = 0x4C // AAC-LC, 48 kHz index 3, channel config high bit 0
        frame[3] = (0x80 or ((frameLength ushr 11) and 0x03)).toByte()
        frame[4] = ((frameLength ushr 3) and 0xFF).toByte()
        frame[5] = (((frameLength and 0x07) shl 5) or 0x1F).toByte()
        frame[6] = 0xFC.toByte()
        System.arraycopy(payload, 0, frame, 7, payload.size)
        return frame
    }

    // ------------------------------------------------------------------ PES timestamp helpers

    private fun readPts(header: ByteArray): Long =
        ((header[9].toLong() and 0x0E) shl 29) or
            ((header[10].toLong() and 0xFF) shl 22) or
            ((header[11].toLong() and 0xFE) shl 14) or
            ((header[12].toLong() and 0xFF) shl 7) or
            ((header[13].toLong() and 0xFE) ushr 1)

    private fun readPtsDts(header: ByteArray): Pair<Long, Long> {
        val pts = readPts(header)
        val dts = ((header[14].toLong() and 0x0E) shl 29) or
            ((header[15].toLong() and 0xFF) shl 22) or
            ((header[16].toLong() and 0xFE) shl 14) or
            ((header[17].toLong() and 0xFF) shl 7) or
            ((header[18].toLong() and 0xFE) ushr 1)
        return pts to dts
    }

    // ------------------------------------------------------------------ box / HTTP helpers

    private fun box(type: String, payload: ByteArray): ByteArray =
        intBytes(8 + payload.size) + type.toByteArray(Charsets.US_ASCII) + payload

    private fun fullBox(type: String, version: Int, flags: Int, payload: ByteArray): ByteArray =
        box(type, byteArrayOf(version.toByte()) + shortFlags(flags) + payload)

    private fun shortFlags(value: Int): ByteArray = byteArrayOf(
        ((value shr 16) and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte(),
    )

    private fun intBytes(value: Int): ByteArray = byteArrayOf(
        ((value shr 24) and 0xFF).toByte(),
        ((value shr 16) and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte(),
    )

    private fun shortBytes(value: Int): ByteArray = byteArrayOf(
        ((value shr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte(),
    )

    private fun longBytes(value: Long): ByteArray {
        val bytes = ByteArray(8)
        for (index in 0 until 8) {
            bytes[index] = ((value shr ((7 - index) * 8)) and 0xFF).toByte()
        }
        return bytes
    }

    private fun enqueueText(body: String) {
        server.enqueue(MockResponse().setResponseCode(200).setBody(body))
    }

    private fun enqueueBytes(bytes: ByteArray) {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/octet-stream")
                .setBody(Buffer().write(bytes)),
        )
    }

    private fun binary(bytes: ByteArray): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/octet-stream")
            .setBody(Buffer().write(bytes))
}
