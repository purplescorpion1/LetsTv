package com.letstv.app.data.cast

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MpegTsSegmenterTest {

    @Test
    fun signedPtsDeltaTreatsBackwardsBFrameReorderAsZero() {
        val idrPts = 900_000L
        val bFramePts = idrPts - 7_200L // -80 ms in 90 kHz
        assertEquals(0L, MpegTsSegmenter.signedPtsDeltaMs(idrPts, bFramePts))
        assertEquals(2_000L, MpegTsSegmenter.signedPtsDeltaMs(idrPts, idrPts + 180_000L))
    }

    @Test
    fun segmenterHandlesLeadingJunkSyncsAndPrependsPatPmtWithMonotonicCc() {
        val pat = patPacket(pmtPid = 0x1000, cc = 3)
        val pmt = pmtPacket(pmtPid = 0x1000, videoPid = 0x0100, audioPid = 0x0101, cc = 7)

        val stream = ByteArrayOutputStream()
        // Leading unaligned garbage bytes before TS packets start.
        stream.write(byteArrayOf(0x12, 0x34, 0x56, 0x78))
        stream.write(pat)
        stream.write(pmt)
        // Frame 0: IDR at t=0s
        stream.write(videoPesPacket(0x0100, pts90k = 90_000L, cc = 0, keyframe = true))
        // Frame 1: B-frame reordered slightly earlier (-80 ms) -> must not cut early
        stream.write(videoPesPacket(0x0100, pts90k = 90_000L - 7_200L, cc = 1, keyframe = false))
        // Frame 2: non-IDR at t=1.0s
        stream.write(videoPesPacket(0x0100, pts90k = 180_000L, cc = 2, keyframe = false))
        // Frame 3: IDR at t=2.0s -> cuts segment 0
        stream.write(videoPesPacket(0x0100, pts90k = 270_000L, cc = 3, keyframe = true))
        // Frame 4: IDR at t=4.0s -> cuts segment 1
        stream.write(videoPesPacket(0x0100, pts90k = 450_000L, cc = 4, keyframe = true))

        val segmenter = MpegTsSegmenter()
        val segments = ArrayList<TsSegment>()
        val raw = stream.toByteArray()
        // Feed in uneven chunks to test partial-packet buffering across reads.
        segmenter.feed(raw, 250) { segments.add(it) }
        segmenter.feed(raw.copyOfRange(250, raw.size), raw.size - 250) { segments.add(it) }
        segmenter.finish { segments.add(it) }

        assertEquals(3, segments.size)
        assertEquals(2.0, segments[0].durationSec, 0.001)
        assertEquals(2.0, segments[1].durationSec, 0.001)

        segments.forEach { seg ->
            assertEquals(0, seg.bytes.size % MpegTsSegmenter.TS_PACKET_SIZE)
            // First packet of every segment must be PAT (PID 0), second must be PMT (PID 0x1000).
            assertEquals(0, pidAt(seg.bytes, 0))
            assertEquals(0x1000, pidAt(seg.bytes, MpegTsSegmenter.TS_PACKET_SIZE))
        }

        // PAT continuity counters advance monotonically (0, 1, 2) across segments.
        assertEquals(0, ccAt(segments[0].bytes, 0))
        assertEquals(1, ccAt(segments[1].bytes, 0))
        assertEquals(2, ccAt(segments[2].bytes, 0))
    }

    @Test
    fun originServesSegmentedTsAsLiveHlsAndResolvesSingleConnectionConflict() {
        val sampleTs = buildSampleTsStream()
        val attempts = AtomicInteger(0)
        val released = AtomicInteger(0)
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        upstream.createContext("/live/channel") { exchange: HttpExchange ->
            val attempt = attempts.incrementAndGet()
            if (attempt == 1) {
                exchange.sendResponseHeaders(403, -1)
                exchange.close()
                return@createContext
            }
            exchange.responseHeaders.add("Content-Type", "video/mp2t")
            exchange.sendResponseHeaders(200, sampleTs.size.toLong())
            exchange.responseBody.use { it.write(sampleTs) }
        }
        upstream.start()

        val client = OkHttpClient()
        val origin = CastOrigin(
            client = client,
            log = { },
            bindAddress = "127.0.0.1",
            onReleaseLocalStream = { released.incrementAndGet() },
        )
        assertTrue(origin.start())
        try {
            val streamUrl = "http://127.0.0.1:${upstream.address.port}/live/channel"
            val relayedUrl = origin.publish(
                kind = CastOriginKind.MPEGTS,
                url = streamUrl,
                manifestHeaders = mapOf("X-Test" to "1"),
                segmentHeaders = mapOf("X-Test" to "1"),
            )!!
            assertTrue(relayedUrl.contains("/ts/"))

            val inspection = runBlocking {
                origin.inspect(
                    kind = CastOriginKind.MPEGTS,
                    url = streamUrl,
                    manifestHeaders = emptyMap(),
                    segmentHeaders = emptyMap(),
                    relayedUrl = relayedUrl,
                )
            }
            assertTrue(inspection.reachable)
            assertEquals(1, released.get())
            assertEquals(2, attempts.get())

            val playlistResp = client.newCall(Request.Builder().url(relayedUrl).get().build()).execute()
            val playlist = playlistResp.use {
                assertEquals(200, it.code)
                it.body!!.string()
            }
            assertTrue(playlist.startsWith("#EXTM3U"))
            assertTrue(playlist.contains("#EXT-X-TARGETDURATION:"))
            assertTrue(playlist.contains("/ts/"))
            assertTrue(playlist.contains("#EXT-X-ENDLIST"))

            val segPath = playlist.lineSequence().map { it.trim() }.first { it.contains("/seg/") }
            val originBase = origin.baseUrl!!
            val segResp = client.newCall(Request.Builder().url("$originBase$segPath").get().build()).execute()
            segResp.use {
                assertEquals(200, it.code)
                assertEquals("video/mp2t", it.header("Content-Type"))
                val bytes = it.body!!.bytes()
                assertTrue(bytes.isNotEmpty())
                assertEquals(0x47.toByte(), bytes[0])
            }
        } finally {
            origin.stop()
            upstream.stop(0)
        }
    }

    @Test
    fun inspectHlsAutoSwitchesUnknownExtensionlessTsStreamToMpegTs() {
        val sampleTs = buildSampleTsStream()
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        upstream.createContext("/play/123") { exchange: HttpExchange ->
            exchange.responseHeaders.add("Content-Type", "application/octet-stream")
            exchange.sendResponseHeaders(200, sampleTs.size.toLong())
            exchange.responseBody.use { it.write(sampleTs) }
        }
        upstream.start()

        val origin = CastOrigin(OkHttpClient(), { }, "127.0.0.1")
        assertTrue(origin.start())
        try {
            val url = "http://127.0.0.1:${upstream.address.port}/play/123"
            val inspection = runBlocking {
                origin.inspect(
                    kind = CastOriginKind.HLS,
                    url = url,
                    manifestHeaders = mapOf("User-Agent" to "MAG"),
                    segmentHeaders = mapOf("User-Agent" to "MAG"),
                )
            }
            assertTrue(inspection.reachable)
            assertFalse(inspection.drmProtected)
            assertEquals(CastOriginKind.MPEGTS, inspection.resolvedKind)
        } finally {
            origin.stop()
            upstream.stop(0)
        }
    }

    private fun buildSampleTsStream(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(patPacket(0x1000, cc = 0))
        out.write(pmtPacket(0x1000, videoPid = 0x0100, audioPid = 0x0101, cc = 0))
        out.write(videoPesPacket(0x0100, pts90k = 90_000L, cc = 0, keyframe = true))
        out.write(videoPesPacket(0x0100, pts90k = 270_000L, cc = 1, keyframe = true))
        return out.toByteArray()
    }

    private fun pidAt(buf: ByteArray, offset: Int): Int =
        ((buf[offset + 1].toInt() and 0x1F) shl 8) or (buf[offset + 2].toInt() and 0xFF)

    private fun ccAt(buf: ByteArray, offset: Int): Int = buf[offset + 3].toInt() and 0x0F

    private fun patPacket(pmtPid: Int, cc: Int): ByteArray {
        val pkt = ByteArray(188) { 0xFF.toByte() }
        pkt[0] = 0x47
        pkt[1] = 0x40
        pkt[2] = 0x00
        pkt[3] = (0x10 or (cc and 0x0F)).toByte()
        pkt[4] = 0x00 // pointer_field
        pkt[5] = 0x00 // table_id = PAT
        pkt[6] = 0xB0.toByte()
        pkt[7] = 13 // section_length (5 + 4 + 4)
        pkt[8] = 0x00; pkt[9] = 0x01
        pkt[10] = 0xC1.toByte()
        pkt[11] = 0x00; pkt[12] = 0x00
        // program 1 -> pmtPid
        pkt[13] = 0x00; pkt[14] = 0x01
        pkt[15] = (0xE0 or ((pmtPid ushr 8) and 0x1F)).toByte()
        pkt[16] = (pmtPid and 0xFF).toByte()
        return pkt
    }

    private fun pmtPacket(pmtPid: Int, videoPid: Int, audioPid: Int, cc: Int): ByteArray {
        val pkt = ByteArray(188) { 0xFF.toByte() }
        pkt[0] = 0x47
        pkt[1] = (0x40 or ((pmtPid ushr 8) and 0x1F)).toByte()
        pkt[2] = (pmtPid and 0xFF).toByte()
        pkt[3] = (0x10 or (cc and 0x0F)).toByte()
        pkt[4] = 0x00 // pointer_field
        pkt[5] = 0x02 // table_id = PMT
        pkt[6] = 0xB0.toByte()
        pkt[7] = 23 // section_length (9 + 5 + 5 + 4)
        pkt[8] = 0x00; pkt[9] = 0x01
        pkt[10] = 0xC1.toByte()
        pkt[11] = 0x00; pkt[12] = 0x00
        pkt[13] = (0xE0 or ((videoPid ushr 8) and 0x1F)).toByte()
        pkt[14] = (videoPid and 0xFF).toByte()
        pkt[15] = 0xF0.toByte(); pkt[16] = 0x00
        // Video H.264 (0x1B)
        pkt[17] = 0x1B
        pkt[18] = (0xE0 or ((videoPid ushr 8) and 0x1F)).toByte()
        pkt[19] = (videoPid and 0xFF).toByte()
        pkt[20] = 0xF0.toByte(); pkt[21] = 0x00
        // Audio AAC (0x0F)
        pkt[22] = 0x0F
        pkt[23] = (0xE0 or ((audioPid ushr 8) and 0x1F)).toByte()
        pkt[24] = (audioPid and 0xFF).toByte()
        pkt[25] = 0xF0.toByte(); pkt[26] = 0x00
        return pkt
    }

    private fun videoPesPacket(pid: Int, pts90k: Long, cc: Int, keyframe: Boolean): ByteArray {
        val pkt = ByteArray(188)
        pkt[0] = 0x47
        pkt[1] = (0x40 or ((pid ushr 8) and 0x1F)).toByte()
        pkt[2] = (pid and 0xFF).toByte()
        pkt[3] = (0x30 or (cc and 0x0F)).toByte()
        pkt[4] = 0x02 // adaptation field length
        pkt[5] = if (keyframe) 0x40 else 0x00 // RAI
        pkt[6] = 0x00
        // PES header at offset 7
        pkt[7] = 0x00; pkt[8] = 0x00; pkt[9] = 0x01; pkt[10] = 0xE0.toByte()
        pkt[11] = 0x00; pkt[12] = 0x00
        pkt[13] = 0x80.toByte()
        pkt[14] = 0x80.toByte() // PTS present
        pkt[15] = 0x05 // PES header data length
        // Encode 33-bit PTS
        pkt[16] = (0x21 or (((pts90k ushr 29) and 0x0E).toInt())).toByte()
        pkt[17] = ((pts90k ushr 22) and 0xFF).toByte()
        pkt[18] = (0x01 or (((pts90k ushr 14) and 0xFE).toInt())).toByte()
        pkt[19] = ((pts90k ushr 7) and 0xFF).toByte()
        pkt[20] = (0x01 or (((pts90k and 0x7F) shl 1).toInt())).toByte()
        // Annex-B AUD + SPS/IDR or non-IDR slice
        pkt[21] = 0x00; pkt[22] = 0x00; pkt[23] = 0x00; pkt[24] = 0x01
        pkt[25] = if (keyframe) 0x67 else 0x41
        return pkt
    }
}
