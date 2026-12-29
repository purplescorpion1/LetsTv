package com.letstv.app.data.cast

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DlnaRelayTest {

    private lateinit var upstream: HttpServer
    private lateinit var origin: CastOrigin
    private val client = OkHttpClient()

    private val playlist = """
        #EXTM3U
        #EXT-X-VERSION:3
        #EXT-X-TARGETDURATION:4
        #EXTINF:4.000,
        segment-1.ts
        #EXT-X-ENDLIST
    """.trimIndent()

    @Before
    fun setUp() {
        upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        upstream.createContext("/") { exchange: HttpExchange -> handle(exchange) }
        upstream.start()
        origin = CastOrigin(client, { }, "127.0.0.1")
        assertTrue(origin.start())
    }

    @After
    fun tearDown() {
        origin.stop()
        upstream.stop(0)
    }

    private fun handle(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        when {
            path.endsWith(".m3u8") -> {
                exchange.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
                respond(exchange, playlist.toByteArray())
            }

            path.endsWith(".ts") -> {
                exchange.responseHeaders.add("Content-Type", "video/mp2t")
                respond(exchange, sampleTs())
            }

            path.endsWith(".mp4") -> {
                exchange.responseHeaders.add("Content-Type", "application/octet-stream")
                respond(exchange, byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
            }

            else -> respond(exchange, ByteArray(0))
        }
    }

    private fun respond(exchange: HttpExchange, body: ByteArray) {
        val range = exchange.requestHeaders.getFirst("Range")
        if (range != null && range.startsWith("bytes=")) {
            val spec = range.removePrefix("bytes=").substringBefore(',')
            val start = spec.substringBefore('-').toIntOrNull() ?: 0
            val end = spec.substringAfter('-').toIntOrNull() ?: (body.size - 1)
            val sliced = body.copyOfRange(start.coerceAtMost(body.size), (end + 1).coerceAtMost(body.size))
            exchange.responseHeaders.add("Content-Range", "bytes $start-${start + sliced.size - 1}/${body.size}")
            exchange.sendResponseHeaders(206, sliced.size.toLong())
            exchange.responseBody.use { it.write(sliced) }
            return
        }
        exchange.sendResponseHeaders(200, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    private fun upstreamUrl(path: String): String = "http://127.0.0.1:${upstream.address.port}$path"

    @Test
    fun hlsChannelIsRepublishedAsProgressiveMpegTsForDlna() {
        val hlsUrl = origin.publish(
            kind = CastOriginKind.HLS,
            url = upstreamUrl("/live/index.m3u8"),
            manifestHeaders = emptyMap(),
            segmentHeaders = emptyMap(),
        )
        assertNotNull(hlsUrl)
        val relayUrl = origin.publishDlnaTs(DlnaRelaySource.Hls(hlsUrl!!), "video/vnd.dlna.mpeg-tts")
        assertNotNull(relayUrl)
        assertTrue(relayUrl!!.contains("/dlna/ts/"))

        val relayClient = client.newBuilder().readTimeout(10, TimeUnit.SECONDS).build()
        relayClient.newCall(Request.Builder().url(relayUrl).get().build()).execute().use { response ->
            assertEquals(200, response.code)
            assertEquals("video/vnd.dlna.mpeg-tts", response.header("Content-Type"))
            val body = response.body?.bytes() ?: ByteArray(0)
            assertArrayEquals(sampleTs(), body)
        }
    }

    @Test
    fun progressiveBlobOverrideServesTheChannelsContentTypeAndRanges() {
        val blobUrl = origin.publishBytes(
            url = upstreamUrl("/movie.mp4"),
            segmentHeaders = mapOf("X-Test" to "1"),
            contentType = "video/mp4",
        )
        assertNotNull(blobUrl)

        client.newCall(Request.Builder().url(blobUrl!!).get().build()).execute().use { response ->
            assertEquals(200, response.code)
            assertEquals("video/mp4", response.header("Content-Type"))
            assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), response.body?.bytes())
        }
        client.newCall(
            Request.Builder().url(blobUrl).header("Range", "bytes=2-5").get().build(),
        ).execute().use { response ->
            assertEquals(206, response.code)
            assertEquals("video/mp4", response.header("Content-Type"))
            assertArrayEquals(byteArrayOf(3, 4, 5, 6), response.body?.bytes())
        }
    }

    @Test
    fun directHlsChannelIsPublishedThroughOriginForDlna() = runBlocking {
        val request = CastMediaRequest(
            url = upstreamUrl("/direct/index.m3u8"),
            mimeType = "application/x-mpegURL",
            title = "Test Channel",
            subtitle = null,
            live = true,
        )
        val planned = CastSourceResolver.Planned(request, CastSourcePlan.Direct(request.url))
        val preparation = prepareDlnaDelivery(planned, origin, { })
        assertTrue(preparation is DlnaPreparation.Ready)
        val delivery = (preparation as DlnaPreparation.Ready).delivery
        assertTrue(delivery is DlnaDelivery.Adaptive)
        assertTrue((delivery as DlnaDelivery.Adaptive).hlsUrl.startsWith(origin.baseUrl!!))
        assertTrue(delivery.hlsUrl.contains("/hls/"))
    }

    @Test
    fun directProgressiveChannelIsPublishedAsBlobWithKnownMime() = runBlocking {
        val request = CastMediaRequest(
            url = upstreamUrl("/direct/movie.mp4"),
            mimeType = "video/mp4",
            title = "Movie",
            subtitle = null,
            live = false,
        )
        val planned = CastSourceResolver.Planned(request, CastSourcePlan.Direct(request.url))
        val preparation = prepareDlnaDelivery(planned, origin, { })
        assertTrue(preparation is DlnaPreparation.Ready)
        val delivery = (preparation as DlnaPreparation.Ready).delivery
        assertTrue(delivery is DlnaDelivery.Progressive)
        val progressive = delivery as DlnaDelivery.Progressive
        assertEquals("video/mp4", progressive.mimeType)
        assertTrue(progressive.url.contains("/blob/"))
    }

    @Test
    fun failedRelayMarksRelayAsFailedForEarlyFailover() {
        val relayUrl = origin.publishDlnaTs(
            DlnaRelaySource.Hls(upstreamUrl("/missing/does-not-exist")),
            "video/mp2t",
        )!!
        assertTrue(relayUrl.endsWith(".ts"))
        val relayClient = client.newBuilder().readTimeout(10, TimeUnit.SECONDS).build()
        relayClient.newCall(Request.Builder().url(relayUrl).get().build()).execute().use { response ->
            assertEquals(502, response.code)
        }
        assertTrue(origin.isDlnaRelayFailed(relayUrl))
    }

    @Test
    fun samsungStyleProbeAbortBeforeReconnectDoesNotMarkRelayFailed() {
        val slowUpstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val seq = java.util.concurrent.atomic.AtomicLong(1)
        slowUpstream.createContext("/") { ex ->
            when (ex.requestURI.path) {
                "/live.m3u8" -> {
                    val s = seq.getAndIncrement()
                    val body = """
                        #EXTM3U
                        #EXT-X-VERSION:3
                        #EXT-X-MEDIA-SEQUENCE:$s
                        #EXT-X-TARGETDURATION:1
                        #EXTINF:1.000,
                        segment-$s.ts
                    """.trimIndent().toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                else -> if (ex.requestURI.path.endsWith(".ts")) {
                    val body = sampleTs()
                    ex.responseHeaders.add("Content-Type", "video/mp2t")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                } else {
                    ex.sendResponseHeaders(404, -1)
                }
            }
        }
        slowUpstream.start()
        try {
            val relayUrl = origin.publishDlnaTs(
                DlnaRelaySource.Hls("http://127.0.0.1:${slowUpstream.address.port}/live.m3u8"),
                "video/vnd.dlna.mpeg-tts",
            )!!
            val relayClient = client.newBuilder().readTimeout(10, TimeUnit.SECONDS).build()

            // Connection 1 (TV probe) connects, reads header + initial bytes, then closes early.
            relayClient.newCall(Request.Builder().url(relayUrl).get().build()).execute().use { probe ->
                assertEquals(200, probe.code)
                probe.body.source().readByte()
            }
            // Immediately after probe closes (within grace window), relay must NOT look failed.
            assertTrue(!origin.isDlnaRelayFailed(relayUrl))

            // Connection 2 (actual playback) opens and stays open: relay remains healthy.
            relayClient.newCall(Request.Builder().url(relayUrl).get().build()).execute().use { playback ->
                assertEquals(200, playback.code)
                playback.body.source().readByte()
                assertTrue(!origin.isDlnaRelayFailed(relayUrl))
            }
        } finally {
            slowUpstream.stop(0)
        }
    }

    private fun sampleTs(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(patPacket(pmtPid = 0x1000, cc = 0))
        out.write(pmtPacketVideoOnly(pmtPid = 0x1000, videoPid = 0x0100, cc = 0))
        out.write(videoPesPacket(pid = 0x0100, pts90k = 90_000L, cc = 0))
        return out.toByteArray()
    }

    private fun patPacket(pmtPid: Int, cc: Int): ByteArray {
        val pkt = ByteArray(188) { 0xFF.toByte() }
        pkt[0] = 0x47
        pkt[1] = 0x40
        pkt[2] = 0x00
        pkt[3] = (0x10 or (cc and 0x0F)).toByte()
        pkt[4] = 0x00
        pkt[5] = 0x00
        pkt[6] = 0xB0.toByte()
        pkt[7] = 13
        pkt[8] = 0x00
        pkt[9] = 0x01
        pkt[10] = 0xC1.toByte()
        pkt[11] = 0x00
        pkt[12] = 0x00
        pkt[13] = 0x00
        pkt[14] = 0x01
        pkt[15] = (0xE0 or ((pmtPid ushr 8) and 0x1F)).toByte()
        pkt[16] = (pmtPid and 0xFF).toByte()
        return pkt
    }

    private fun pmtPacketVideoOnly(pmtPid: Int, videoPid: Int, cc: Int): ByteArray {
        val pkt = ByteArray(188) { 0xFF.toByte() }
        pkt[0] = 0x47
        pkt[1] = (0x40 or ((pmtPid ushr 8) and 0x1F)).toByte()
        pkt[2] = (pmtPid and 0xFF).toByte()
        pkt[3] = (0x10 or (cc and 0x0F)).toByte()
        pkt[4] = 0x00
        pkt[5] = 0x02
        pkt[6] = 0xB0.toByte()
        pkt[7] = 18
        pkt[8] = 0x00
        pkt[9] = 0x01
        pkt[10] = 0xC1.toByte()
        pkt[11] = 0x00
        pkt[12] = 0x00
        pkt[13] = (0xE0 or ((videoPid ushr 8) and 0x1F)).toByte()
        pkt[14] = (videoPid and 0xFF).toByte()
        pkt[15] = 0xF0.toByte()
        pkt[16] = 0x00
        pkt[17] = 0x1B
        pkt[18] = (0xE0 or ((videoPid ushr 8) and 0x1F)).toByte()
        pkt[19] = (videoPid and 0xFF).toByte()
        pkt[20] = 0xF0.toByte()
        pkt[21] = 0x00
        return pkt
    }

    private fun videoPesPacket(pid: Int, pts90k: Long, cc: Int): ByteArray {
        val pkt = ByteArray(188)
        pkt[0] = 0x47
        pkt[1] = (0x40 or ((pid ushr 8) and 0x1F)).toByte()
        pkt[2] = (pid and 0xFF).toByte()
        pkt[3] = (0x30 or (cc and 0x0F)).toByte()
        pkt[4] = 0x02
        pkt[5] = 0x40
        pkt[6] = 0x00
        pkt[7] = 0x00
        pkt[8] = 0x00
        pkt[9] = 0x01
        pkt[10] = 0xE0.toByte()
        pkt[11] = 0x00
        pkt[12] = 0x00
        pkt[13] = 0x80.toByte()
        pkt[14] = 0x80.toByte()
        pkt[15] = 0x05
        pkt[16] = (0x21 or (((pts90k ushr 29) and 0x0E).toInt())).toByte()
        pkt[17] = ((pts90k ushr 22) and 0xFF).toByte()
        pkt[18] = (0x01 or (((pts90k ushr 14) and 0xFE).toInt())).toByte()
        pkt[19] = ((pts90k ushr 7) and 0xFF).toByte()
        pkt[20] = (0x01 or (((pts90k and 0x7F) shl 1).toInt())).toByte()
        pkt[21] = 0x00
        pkt[22] = 0x00
        pkt[23] = 0x00
        pkt[24] = 0x01
        pkt[25] = 0x67
        return pkt
    }
}
