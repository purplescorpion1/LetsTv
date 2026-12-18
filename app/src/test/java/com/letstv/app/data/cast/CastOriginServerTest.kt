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
}
