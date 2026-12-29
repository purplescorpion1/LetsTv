package com.letstv.app.data.cast

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The origin is the piece that has to work on a television the bench cannot see: it receives a
 * DASH manifest, resolves the live window itself, and hands the receiver plain HLS with
 * explicit segment URLs.
 */
class CastOriginServerTest {

    private lateinit var upstream: HttpServer
    private lateinit var origin: CastOriginServer
    private val client = OkHttpClient()
    private val upstreamRequests = ArrayList<String>()
    private val upstreamHeaders = ArrayList<Map<String, String>>()

    @Before
    fun setUp() {
        upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        upstream.createContext("/") { exchange: HttpExchange -> handle(exchange) }
        upstream.start()

        origin = CastOriginServer(client) { }
        assertTrue(origin.start(InetAddress.getByName("127.0.0.1")))
    }

    @After
    fun tearDown() {
        origin.stop()
        upstream.stop(0)
    }

    private fun handle(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        upstreamRequests.add(path)
        upstreamHeaders.add(exchange.requestHeaders.mapValues { it.value.firstOrNull().orEmpty() })
        val body: ByteArray = when {
            path.endsWith(".mpd") && path.contains("offset") -> offsetManifest().toByteArray()
            path.endsWith(".mpd") && path.contains("repinit") -> repIdInitManifest().toByteArray()
            path.endsWith(".mpd") -> manifest().toByteArray()
            path.contains("rep-01_init.m4i") -> initSegment(timescale = 25L)
            path.contains("v=pv5") && path.endsWith("segment.init") -> initSegment(timescale = 200L)
            path.contains("a=pa3") && path.endsWith("segment.init") -> initSegment(timescale = 48_000L)
            path.endsWith(".m4s") || path.endsWith(".m4v") -> mediaSegment(path)
            path.endsWith("/redirect.m3u8") -> {
                exchange.responseHeaders.add("Location", "/cdn/sub/master.m3u8")
                exchange.sendResponseHeaders(302, -1)
                exchange.close()
                return
            }
            path.endsWith("/cdn/sub/master.m3u8") -> redirectedMasterPlaylist().toByteArray()
            path.endsWith("/cdn/sub/variant") -> variantPlaylist().toByteArray()
            path.endsWith(".m3u8") -> playlist().toByteArray()
            else -> ByteArray(0)
        }
        exchange.responseHeaders.add("Content-Type", contentType(path))
        exchange.sendResponseHeaders(200, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    private fun contentType(path: String): String = when {
        path.endsWith(".mpd") -> "application/dash+xml"
        path.endsWith(".m3u8") -> "application/vnd.apple.mpegurl"
        else -> "video/mp4"
    }

    /**
     * A media segment that carries the same decode time the broadcaster's own feed carries, so
     * the origin has to move it onto the playlist's timeline.
     */
    private fun mediaSegment(path: String): ByteArray {
        val number = path.substringAfterLast('/').substringBefore('.').toLongOrNull() ?: 0L
        val decodeTime = if (path.contains("v=pv5")) number * 768L else (number - 1L) * 184_320L
        return segment(decodeTime)
    }

    private fun manifest(): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic"
             availabilityStartTime="1970-01-01T00:00:12Z" minimumUpdatePeriod="PT4S">
          <Period id="1" start="PT0S">
            <AdaptationSet contentType="video" mimeType="video/mp4">
              <Representation id="pv5" bandwidth="437056" width="512" height="288">
                <SegmentTemplate initialization="v=pv5/segment.init"
                  media="t=3840/v=pv5/${'$'}Number${'$'}.m4s" timescale="25" duration="96"/>
              </Representation>
            </AdaptationSet>
            <AdaptationSet contentType="audio" mimeType="audio/mp4">
              <Representation id="pa3" bandwidth="96000">
                <SegmentTemplate initialization="a=pa3/segment.init"
                  media="t=3840/a=pa3/${'$'}Number${'$'}.m4s" timescale="48000" duration="184320"/>
              </Representation>
            </AdaptationSet>
          </Period>
        </MPD>
    """.trimIndent()

    /**
     * A manifest whose audio grid runs a second ahead of the video grid, the way a packager that
     * starts the audio track earlier lays it out.
     */
    private fun offsetManifest(): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic"
             availabilityStartTime="1970-01-01T00:00:12Z" minimumUpdatePeriod="PT4S">
          <Period id="1" start="PT0S">
            <AdaptationSet contentType="video" mimeType="video/mp4">
              <Representation id="pv5" bandwidth="437056" width="512" height="288">
                <SegmentTemplate initialization="v=pv5/segment.init"
                  media="t=3840/v=pv5/${'$'}Number${'$'}.m4s" timescale="25" duration="96"/>
              </Representation>
            </AdaptationSet>
            <AdaptationSet contentType="audio" mimeType="audio/mp4">
              <Representation id="pa3" bandwidth="96000">
                <SegmentTemplate initialization="a=pa3/segment.init"
                  media="t=3840/a=pa3/${'$'}Number${'$'}.m4s" timescale="48000" duration="184320"
                  presentationTimeOffset="48000"/>
              </Representation>
            </AdaptationSet>
          </Period>
        </MPD>
    """.trimIndent()

    private fun playlist(): String = """        #EXTM3U
        #EXT-X-VERSION:3
        #EXT-X-TARGETDURATION:4
        #EXTINF:4.000,
        https://feed.example/live/segment-1.m4s
        #EXTINF:4.000,
        https://feed.example/live/segment-2.m4s
    """.trimIndent()

    private fun get(url: String): Pair<Int, String> {
        val response = client.newCall(Request.Builder().url(url).get().build()).execute()
        response.use {
            return it.code to (it.body?.string() ?: "")
        }
    }

    private fun getBytes(url: String): Pair<Int, ByteArray> {
        val response = client.newCall(Request.Builder().url(url).get().build()).execute()
        response.use {
            return it.code to (it.body?.bytes() ?: ByteArray(0))
        }
    }

    @Test
    fun dashIsRepublishedAsHlsWithExplicitSegmentUrls() {
        val source = CastOriginServer.Source(
            "http://127.0.0.1:${upstream.address.port}/live.mpd",
            mapOf("User-Agent" to "LetsTv/1.0 (Android)"),
            mapOf("Referer" to "https://feed.example/"),
        )
        val id = origin.registerDash(source)
        val base = "http://127.0.0.1:${origin.port}"

        val (masterStatus, master) = get("$base/dash/$id")
        assertEquals(200, masterStatus)
        assertTrue(master.startsWith("#EXTM3U"))
        assertTrue(master.contains("BANDWIDTH="))
        assertTrue(master.contains("RESOLUTION=512x288"))
        assertTrue(master.contains("/dash/$id/v"))
        assertTrue(master.contains("/dash/$id/a"))

        val (videoStatus, video) = get("$base/dash/$id/v")
        assertEquals(200, videoStatus)
        assertTrue(video.contains("#EXT-X-MAP:URI=\"/blob/"))
        assertTrue(video.contains("#EXT-X-TARGETDURATION:4"))
        assertTrue(video.contains("#EXTINF:3.840,"))
        val segmentPaths = video.lineSequence()
            .filter { it.trim().startsWith("/blob/") }
            .map { it.trim() }
            .toList()
        assertEquals(3, segmentPaths.size)
        assertNotNull(segmentPaths.firstOrNull())

        // The broadcaster never sees the receiver's request headers: the phone sends them.
        val manifestRequest = upstreamHeaders.firstOrNull { upstreamRequests.contains("/live.mpd") }
        assertNotNull(manifestRequest)
        assertEquals("LetsTv/1.0 (Android)", manifestRequest!!["User-agent"])
        val segmentRequest = upstreamHeaders.last()
        assertEquals("https://feed.example/", segmentRequest["Referer"])
    }

    @Test
    fun republishedSegmentsCarryThePlaylistTimeline() {
        val source = CastOriginServer.Source(
            "http://127.0.0.1:${upstream.address.port}/live.mpd",
            emptyMap(),
            emptyMap(),
        )
        val id = origin.registerDash(source)
        val base = "http://127.0.0.1:${origin.port}"

        val (_, video) = get("$base/dash/$id/v")
        val mediaSegments = video.lineSequence()
            .filter { it.trim().startsWith("/blob/") }
            .map { it.trim() }
            .toList()
        assertEquals(3, mediaSegments.size)

        // The first segment of the playlist starts the timeline, the next one a segment later.
        val decodeTimes = mediaSegments.map { path ->
            val (status, bytes) = getBytes("$base$path")
            assertEquals(200, status)
            Mp4MediaTime.decodeTime(bytes)
        }
        assertEquals(listOf(0L, 768L, 1_536L), decodeTimes)
    }

    /**
     * The two renditions are published on one timeline.
     *
     * The audio grid of this manifest runs a second ahead of the video grid, so the audio's first
     * segment starts before the window does. The origin is the earliest content the window
     * covers, which keeps the distance between the two: the audio starts at zero and the video
     * starts one second later, and the receiver hears and sees the same moment.
     */
    @Test
    fun bothRenditionsShareOneTimeline() {
        val source = CastOriginServer.Source(
            "http://127.0.0.1:${upstream.address.port}/offset.mpd",
            emptyMap(),
            emptyMap(),
        )
        val id = origin.registerDash(source)
        val base = "http://127.0.0.1:${origin.port}"

        val (_, video) = get("$base/dash/$id/v")
        val (_, audio) = get("$base/dash/$id/a")

        val videoTimes = decodeTimes(video, base)
        val audioTimes = decodeTimes(audio, base)
        assertTrue(videoTimes.isNotEmpty())
        assertTrue(audioTimes.isNotEmpty())

        // The video track runs at 200 ticks a second, the audio at 48000.
        assertEquals(200L, videoTimes.first())
        assertEquals(0L, audioTimes.first())
    }

    /** The decode times the playlist's media segments carry, in the order the playlist lists them. */
    private fun decodeTimes(playlist: String, base: String): List<Long> =
        playlist.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("/blob/") }
            .map { path ->
                val (_, bytes) = getBytes("$base$path")
                Mp4MediaTime.decodeTime(bytes) ?: -1L
            }
            .toList()

    @Test
    fun hlsPlaylistsAreRelayedWithRewrittenChildren() {        val source = CastOriginServer.Source(
            "http://127.0.0.1:${upstream.address.port}/live.m3u8",
            emptyMap(),
            emptyMap(),
        )
        val id = origin.registerHls(source)
        val base = "http://127.0.0.1:${origin.port}"

        val (status, body) = get("$base/hls/$id")
        assertEquals(200, status)
        assertTrue(body.contains("#EXTM3U"))
        assertTrue(body.contains("/blob/"))
        assertTrue(!body.contains("https://feed.example/live/segment-1.m4s"))
    }

    @Test
    fun unknownResourcesAreRefused() {
        val base = "http://127.0.0.1:${origin.port}"
        assertEquals(404, get("$base/blob/not-a-real-id").first)
        assertEquals(404, get("$base/dash/not-a-real-id").first)
        assertEquals(404, get("$base/nothing").first)
    }

    @Test
    fun corsAndPreflightHeadersAreReturnedForCastReceiver() {
        val source = CastOriginServer.Source(
            "http://127.0.0.1:${upstream.address.port}/live.m3u8",
            emptyMap(),
            emptyMap(),
        )
        val id = origin.registerHls(source)
        val base = "http://127.0.0.1:${origin.port}"

        val preflight = client.newCall(
            Request.Builder()
                .url("$base/hls/$id")
                .method("OPTIONS", null)
                .header("Origin", "https://www.gstatic.com")
                .header("Access-Control-Request-Private-Network", "true")
                .header("Access-Control-Request-Headers", "Range")
                .build(),
        ).execute()
        preflight.use {
            assertEquals(204, it.code)
            assertEquals("*", it.header("Access-Control-Allow-Origin"))
            assertEquals("true", it.header("Access-Control-Allow-Private-Network"))
            assertTrue(it.header("Access-Control-Allow-Methods").orEmpty().contains("GET"))
            assertTrue(it.header("Access-Control-Allow-Headers").orEmpty().contains("Range"))
        }

        val getResp = client.newCall(Request.Builder().url("$base/hls/$id").get().build()).execute()
        getResp.use {
            assertEquals(200, it.code)
            assertEquals("*", it.header("Access-Control-Allow-Origin"))
            assertEquals("true", it.header("Access-Control-Allow-Private-Network"))
            assertTrue(it.header("Access-Control-Expose-Headers").orEmpty().contains("Content-Length"))
        }

        val headResp = client.newCall(Request.Builder().url("$base/hls/$id").head().build()).execute()
        headResp.use {
            assertEquals(200, it.code)
            assertEquals("*", it.header("Access-Control-Allow-Origin"))
            assertTrue((it.header("Content-Length")?.toIntOrNull() ?: 0) > 0)
            assertEquals(0, it.body?.bytes()?.size ?: 0)
        }
    }

    @Test
    fun redirectedAndExtensionlessHlsPlaylistsResolveAgainstFinalUrl() {
        val source = CastOriginServer.Source(
            "http://127.0.0.1:${upstream.address.port}/redirect.m3u8",
            emptyMap(),
            emptyMap(),
        )
        val id = origin.registerHls(source)
        val base = "http://127.0.0.1:${origin.port}"

        val (masterStatus, master) = get("$base/hls/$id")
        assertEquals(200, masterStatus)
        val variantPath = master.lineSequence()
            .map { it.trim() }
            .first { it.startsWith("/hls/") }
        val (variantStatus, variant) = get("$base$variantPath")
        assertEquals(200, variantStatus)
        assertTrue(variant.contains("/blob/"))
        assertTrue(!variant.contains("seg1.ts"))
    }

    @Test
    fun dashInitializationTemplatesWithRepresentationIdExpandCorrectly() {
        val source = CastOriginServer.Source(
            "http://127.0.0.1:${upstream.address.port}/repinit.mpd",
            emptyMap(),
            emptyMap(),
        )
        val id = origin.registerDash(source)
        val base = "http://127.0.0.1:${origin.port}"

        val (status, playlist) = get("$base/dash/$id/v")
        assertEquals(200, status)
        val mapPath = playlist.lineSequence()
            .first { it.startsWith("#EXT-X-MAP:URI=\"") }
            .substringAfter("URI=\"")
            .substringBefore("\"")
        val (initStatus, initBytes) = getBytes("$base$mapPath")
        assertEquals(200, initStatus)
        assertEquals(25L, Mp4MediaTime.mediaTimescale(initBytes))

        val segPath = playlist.lineSequence().map { it.trim() }.first { it.startsWith("/blob/") }
        val fullSeg = getBytes("$base$segPath").second
        val rangeResp = client.newCall(
            Request.Builder().url("$base$segPath").header("Range", "bytes=0-15").get().build(),
        ).execute()
        rangeResp.use {
            assertEquals(206, it.code)
            assertEquals("bytes 0-15/${fullSeg.size}", it.header("Content-Range"))
            assertTrue(it.body!!.bytes().contentEquals(fullSeg.copyOfRange(0, 16)))
        }
    }

    private fun redirectedMasterPlaylist(): String = """
        #EXTM3U
        #EXT-X-VERSION:3
        #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
        variant
    """.trimIndent()

    private fun variantPlaylist(): String = """
        #EXTM3U
        #EXT-X-VERSION:3
        #EXT-X-TARGETDURATION:4
        #EXTINF:4.000,
        seg1.ts
    """.trimIndent()

    private fun repIdInitManifest(): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT12S">
          <Period id="1" start="PT0S">
            <AdaptationSet contentType="video" mimeType="video/mp4">
              <Representation id="rep-01" bandwidth="500000" width="512" height="288">
                <SegmentTemplate initialization="${'$'}RepresentationID${'$'}_init.m4i"
                  media="${'$'}RepresentationID${'$'}_seg-${'$'}Time${'$'}.m4v" timescale="25">
                  <SegmentTimeline>
                    <S t="0" d="100" r="2"/>
                  </SegmentTimeline>
                </SegmentTemplate>
              </Representation>
            </AdaptationSet>
          </Period>
        </MPD>
    """.trimIndent()

    // ------------------------------------------------------------------ media builders

    private fun initSegment(timescale: Long): ByteArray {
        val mdhd = box(
            "mdhd",
            byteArrayOf(0, 0, 0, 0) + intBytes(0) + intBytes(0) + intBytes(timescale.toInt()) + intBytes(0),
        )
        return box("ftyp", byteArrayOf(0, 0, 0, 0)) + box("moov", box("trak", box("mdia", mdhd)))
    }

    private fun segment(decodeTime: Long): ByteArray {
        val tfdt = box("tfdt", byteArrayOf(1, 0, 0, 0) + longBytes(decodeTime))
        val traf = box("traf", tfdt)
        return box("moof", box("mfhd", ByteArray(4)) + traf) + box("mdat", ByteArray(16))
    }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val size = 8 + payload.size
        return intBytes(size) + type.toByteArray(Charsets.US_ASCII) + payload
    }

    private fun intBytes(value: Int): ByteArray = byteArrayOf(
        ((value shr 24) and 0xFF).toByte(),
        ((value shr 16) and 0xFF).toByte(),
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

    @Test
    fun extensionlessHlsAndGenericOctetStreamSegmentsResolveExtensionsAndTsContentType() {
        val tsServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val tsPacket = ByteArray(188 * 2) { 0xFF.toByte() }.also {
            it[0] = 0x47
            it[188] = 0x47
        }
        tsServer.createContext("/") { ex ->
            when (ex.requestURI.path) {
                "/master" -> {
                    val m = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000\n/child\n".toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
                    ex.sendResponseHeaders(200, m.size.toLong())
                    ex.responseBody.use { it.write(m) }
                }
                "/child" -> {
                    val p = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4.0,\n/seg/chunk\n#EXT-X-ENDLIST\n".toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
                    ex.sendResponseHeaders(200, p.size.toLong())
                    ex.responseBody.use { it.write(p) }
                }
                "/seg/chunk" -> {
                    ex.responseHeaders.add("Content-Type", "application/octet-stream")
                    // Chunked response (unknown Content-Length) exercises streamRawResponse sniffing.
                    ex.sendResponseHeaders(200, 0)
                    ex.responseBody.use { it.write(tsPacket) }
                }
                else -> ex.sendResponseHeaders(404, -1)
            }
        }
        tsServer.start()
        try {
            val hlsId = origin.registerHls(
                CastOriginServer.Source("http://127.0.0.1:${tsServer.address.port}/master", emptyMap(), emptyMap()),
            )
            val base = "http://127.0.0.1:${origin.port}"
            val (masterCode, masterBody) = get("$base/hls/$hlsId.m3u8")
            assertEquals(200, masterCode)
            val childPath = masterBody.lineSequence().map { it.trim() }.first { it.startsWith("/hls/") }
            assertTrue(childPath.endsWith(".m3u8"))

            val (childCode, childBody) = get("$base$childPath")
            assertEquals(200, childCode)
            val segPath = childBody.lineSequence().map { it.trim() }.first { it.startsWith("/blob/") }
            assertTrue(segPath.endsWith(".ts"))

            client.newCall(Request.Builder().url("$base$segPath").get().build()).execute().use { segResp ->
                assertEquals(200, segResp.code)
                assertEquals("video/mp2t", segResp.header("Content-Type"))
                val bytes = segResp.body.bytes()
                assertTrue(bytes.size == tsPacket.size)
            }
        } finally {
            tsServer.stop(0)
        }
    }

    @Test
    fun crossOriginRedirectedHlsWithoutWildcardCorsUsesOriginOnFirstPlan() = kotlinx.coroutines.runBlocking {
        val targetHost = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        targetHost.createContext("/") { ex ->
            val pl = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4.0,\nseg.ts\n".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
            ex.sendResponseHeaders(200, pl.size.toLong())
            ex.responseBody.use { it.write(pl) }
        }
        targetHost.start()

        val redirector = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        redirector.createContext("/") { ex ->
            // Redirect to a different host header ("localhost" vs "127.0.0.1") with no ACAO header.
            ex.responseHeaders.add("Location", "http://localhost:${targetHost.address.port}/master.m3u8")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        redirector.start()

        val castOrigin = CastOrigin(client, { }, "127.0.0.1")
        assertTrue(castOrigin.start())
        try {
            val resolver = CastSourceResolver(castOrigin) { }
            val request = CastMediaRequest(
                url = "http://127.0.0.1:${redirector.address.port}/channel.m3u8",
                mimeType = "application/x-mpegURL",
                title = "Cross Origin Channel",
                subtitle = null,
                live = true,
            )
            val planned = resolver.plan(request)
            assertTrue(planned.plan is CastSourcePlan.Relayed)
            assertTrue(planned.request.url.startsWith(castOrigin.baseUrl!!))
            assertTrue(planned.request.url.endsWith(".m3u8"))
            assertEquals(request.url, planned.sourceRequest.url)
        } finally {
            castOrigin.stop()
            redirector.stop(0)
            targetHost.stop(0)
        }
    }

    @Test
    fun muxedHlsSessionRemuxesHlsIntoCleanMpegTsSegments() {
        val tsData = buildSampleVideoTs()
        val mediaServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        mediaServer.createContext("/") { ex ->
            when (ex.requestURI.path) {
                "/master.m3u8" -> {
                    val m = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000\n/video.m3u8\n".toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
                    ex.sendResponseHeaders(200, m.size.toLong())
                    ex.responseBody.use { it.write(m) }
                }
                "/video.m3u8" -> {
                    val v = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2.0,\n/seg0.ts\n#EXT-X-ENDLIST\n".toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
                    ex.sendResponseHeaders(200, v.size.toLong())
                    ex.responseBody.use { it.write(v) }
                }
                "/seg0.ts" -> {
                    ex.responseHeaders.add("Content-Type", "video/mp2t")
                    ex.sendResponseHeaders(200, tsData.size.toLong())
                    ex.responseBody.use { it.write(tsData) }
                }
                else -> ex.sendResponseHeaders(404, -1)
            }
        }
        mediaServer.start()
        try {
            val muxId = origin.registerMuxed(
                CastOriginKind.HLS,
                CastOriginServer.Source(
                    url = "http://127.0.0.1:${mediaServer.address.port}/master.m3u8",
                    manifestHeaders = emptyMap(),
                    segmentHeaders = emptyMap(),
                ),
            )
            val base = "http://127.0.0.1:${origin.port}"
            val (plStatus, plBody) = get("$base/mux/$muxId.m3u8")
            assertEquals(200, plStatus)
            assertTrue(plBody.startsWith("#EXTM3U"))
            val segLine = plBody.lineSequence().map { it.trim() }.first { it.startsWith("/mux/$muxId/seg/") }
            assertTrue(segLine.endsWith(".ts"))

            client.newCall(Request.Builder().url("$base$segLine").get().build()).execute().use { segResp ->
                assertEquals(200, segResp.code)
                assertEquals("video/mp2t", segResp.header("Content-Type"))
                val bytes = segResp.body.bytes()
                assertTrue(bytes.isNotEmpty())
                assertEquals(0x47.toByte(), bytes[0])
            }
        } finally {
            mediaServer.stop(0)
        }
    }

    @Test
    fun muxedHlsSessionWorksOnRelayedDynamicDashUrl() {
        val logs = java.util.concurrent.CopyOnWriteArrayList<String>()
        val loggedOrigin = CastOriginServer(client) { logs.add(it) }
        assertTrue(loggedOrigin.start(InetAddress.getByName("127.0.0.1")))

        val sps = byteArrayOf(0x67, 0x64, 0x00, 0x1F)
        val pps = byteArrayOf(0x68, 0xEE.toByte(), 0x3C, 0x80.toByte())
        val aacConfig = byteArrayOf(0x11, 0x90.toByte())
        fun fullBox(type: String, version: Int, flags: Int, payload: ByteArray): ByteArray =
            box(
                type,
                byteArrayOf(
                    version.toByte(),
                    ((flags ushr 16) and 0xFF).toByte(),
                    ((flags ushr 8) and 0xFF).toByte(),
                    (flags and 0xFF).toByte(),
                ) + payload,
            )
        fun shortBytes(v: Int): ByteArray = byteArrayOf(((v ushr 8) and 0xFF).toByte(), (v and 0xFF).toByte())
        fun fmp4VideoInit(): ByteArray {
            val avcC = box(
                "avcC",
                byteArrayOf(0x01, 0x64, 0x00, 0x1F, 0xFF.toByte(), 0xE1.toByte()) +
                    shortBytes(sps.size) + sps + byteArrayOf(0x01) + shortBytes(pps.size) + pps,
            )
            val entry = box("avc1", ByteArray(78) + avcC)
            val stbl = box("stbl", fullBox("stsd", 0, 0, intBytes(1) + entry))
            val minf = box("minf", stbl)
            val tkhd = fullBox("tkhd", 0, 0, intBytes(0) + intBytes(0) + intBytes(1) + ByteArray(8))
            val mdhd = fullBox("mdhd", 0, 0, intBytes(0) + intBytes(0) + intBytes(1000) + intBytes(0))
            val hdlr = fullBox("hdlr", 0, 0, intBytes(0) + "vide".toByteArray(Charsets.US_ASCII) + ByteArray(12))
            return box("moov", box("trak", tkhd + box("mdia", mdhd + hdlr + minf)))
        }
        fun fmp4AudioInit(): ByteArray {
            val sampleEntry = ByteArray(28).apply {
                this[17] = 2
                val sr = 48000 shl 16
                this[24] = ((sr ushr 24) and 0xFF).toByte()
                this[25] = ((sr ushr 16) and 0xFF).toByte()
                this[26] = ((sr ushr 8) and 0xFF).toByte()
                this[27] = (sr and 0xFF).toByte()
            }
            val dsi = byteArrayOf(0x05, aacConfig.size.toByte()) + aacConfig
            val dec = byteArrayOf(0x40, 0x15, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0)
            val dcd = byteArrayOf(0x04, (dec.size + dsi.size).toByte()) + dec + dsi
            val esBody = byteArrayOf(0, 0, 0) + dcd
            val es = byteArrayOf(0x03, esBody.size.toByte()) + esBody
            val esds = fullBox("esds", 0, 0, ByteArray(4) + es)
            val entry = box("mp4a", sampleEntry + esds)
            val stbl = box("stbl", fullBox("stsd", 0, 0, intBytes(1) + entry))
            val minf = box("minf", stbl)
            val tkhd = fullBox("tkhd", 0, 0, intBytes(0) + intBytes(0) + intBytes(2) + ByteArray(8))
            val mdhd = fullBox("mdhd", 0, 0, intBytes(0) + intBytes(0) + intBytes(1000) + intBytes(0))
            val hdlr = fullBox("hdlr", 0, 0, intBytes(0) + "soun".toByteArray(Charsets.US_ASCII) + ByteArray(12))
            return box("moov", box("trak", tkhd + box("mdia", mdhd + hdlr + minf)))
        }
        fun fmp4SampleSeg(trackId: Int, decodeMs: Long, payload: ByteArray): ByteArray {
            val mdat = box("mdat", payload)
            fun moofWith(dataOffset: Int): ByteArray {
                val tfhd = fullBox("tfhd", 0, 0x020000, intBytes(trackId))
                val tfdt = fullBox("tfdt", 1, 0, longBytes(decodeMs))
                val flags = 0x000001 or 0x000100 or 0x000200 or 0x000400
                val trunPayload = intBytes(1) + intBytes(dataOffset) + intBytes(2000) + intBytes(payload.size) + intBytes(0)
                val trun = fullBox("trun", 0, flags, trunPayload)
                return box("moof", fullBox("mfhd", 0, 0, intBytes(1)) + box("traf", tfhd + tfdt + trun))
            }
            val zero = moofWith(0)
            return moofWith(zero.size + 8) + mdat
        }
        val avcNal = intBytes(4) + byteArrayOf(0x65, 0x88.toByte(), 0x84.toByte(), 0x21)
        val aacPayload = byteArrayOf(0x21, 0x10, 0x04, 0x60)

        val dashServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        dashServer.createContext("/") { ex ->
            val path = ex.requestURI.path
            val bytes = when {
                path.endsWith(".mpd") -> manifest().toByteArray()
                path.contains("v=pv5") && path.endsWith("segment.init") -> fmp4VideoInit()
                path.contains("a=pa3") && path.endsWith("segment.init") -> fmp4AudioInit()
                path.contains("v=pv5") && path.endsWith(".m4s") -> {
                    val num = path.substringAfterLast('/').substringBefore('.').toLongOrNull() ?: 1L
                    fmp4SampleSeg(1, num * 2000L, avcNal)
                }
                path.contains("a=pa3") && path.endsWith(".m4s") -> {
                    val num = path.substringAfterLast('/').substringBefore('.').toLongOrNull() ?: 1L
                    fmp4SampleSeg(2, num * 2000L, aacPayload)
                }
                else -> ByteArray(0)
            }
            ex.responseHeaders.add("Content-Type", if (path.endsWith(".mpd")) "application/dash+xml" else "video/mp4")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        dashServer.start()
        try {
            val dashSource = CastOriginServer.Source(
                "http://127.0.0.1:${dashServer.address.port}/live.mpd",
                emptyMap(),
                emptyMap(),
            )
            val dashId = loggedOrigin.registerDash(dashSource)
            val base = "http://127.0.0.1:${loggedOrigin.port}"
            val muxId = loggedOrigin.registerMuxed(
                CastOriginKind.HLS,
                CastOriginServer.Source("$base/dash/$dashId.m3u8", emptyMap(), emptyMap()),
            )
            val (plStatus, plBody) = get("$base/mux/$muxId.m3u8")
            assertEquals("Unexpected status body=$plBody\nlogs:\n${logs.joinToString("\n")}", 200, plStatus)
            assertTrue(plBody.contains("/mux/$muxId/seg/"))
        } finally {
            loggedOrigin.stop()
            dashServer.stop(0)
        }
    }

    private fun buildSampleVideoTs(): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val pat = ByteArray(188) { 0xFF.toByte() }.apply {
            this[0] = 0x47; this[1] = 0x40; this[2] = 0x00; this[3] = 0x10
            this[4] = 0x00; this[5] = 0x00; this[6] = 0xB0.toByte(); this[7] = 13
            this[8] = 0x00; this[9] = 0x01; this[10] = 0xC1.toByte(); this[11] = 0x00; this[12] = 0x00
            this[13] = 0x00; this[14] = 0x01; this[15] = 0xF0.toByte(); this[16] = 0x00
        }
        val pmt = ByteArray(188) { 0xFF.toByte() }.apply {
            this[0] = 0x47; this[1] = 0x50; this[2] = 0x00; this[3] = 0x10
            this[4] = 0x00; this[5] = 0x02; this[6] = 0xB0.toByte(); this[7] = 18
            this[8] = 0x00; this[9] = 0x01; this[10] = 0xC1.toByte(); this[11] = 0x00; this[12] = 0x00
            this[13] = 0xE1.toByte(); this[14] = 0x00; this[15] = 0xF0.toByte(); this[16] = 0x00
            this[17] = 0x1B; this[18] = 0xE1.toByte(); this[19] = 0x00; this[20] = 0xF0.toByte(); this[21] = 0x00
        }
        val pes = ByteArray(188) { 0x00 }.apply {
            this[0] = 0x47; this[1] = 0x41; this[2] = 0x00; this[3] = 0x10
            this[4] = 0x00; this[5] = 0x00; this[6] = 0x01; this[7] = 0xE0.toByte()
            this[8] = 0x00; this[9] = 0x00; this[10] = 0x80.toByte(); this[11] = 0x80.toByte(); this[12] = 0x05
            this[13] = 0x21; this[14] = 0x00; this[15] = 0x01; this[16] = 0x00; this[17] = 0x01
            this[18] = 0x00; this[19] = 0x00; this[20] = 0x00; this[21] = 0x01; this[22] = 0x67
        }
        out.write(pat)
        out.write(pmt)
        out.write(pes)
        return out.toByteArray()
    }
}
