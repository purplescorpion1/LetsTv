package com.letstv.app.data.cast

import com.letstv.app.data.player.ClearKey
import com.letstv.app.data.player.SampleAesKeys
import com.letstv.app.data.player.SampleAesTestCrypto
import com.letstv.app.data.player.SampleAesTestTs
import com.letstv.app.data.player.SampleAesTsDecryptor
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The whole loop of a protected channel: the phone holds the key, the receiver holds none, and
 * the bytes the receiver pulls have to arrive in the clear.
 */
class CastOriginProtectionTest {

    private val key = ByteArray(16) { index -> (index * 7 + 1).toByte() }
    private val kid = ByteArray(16) { index -> (0xA0 + index).toByte() }
    private val iv = ByteArray(8) { index -> (index + 1).toByte() }
    private val kiv = ByteArray(16) { index -> (0x60 + index).toByte() }
    private val sample = ByteArray(32) { index -> (index * 3 + 5).toByte() }
    private var sampleAesTsBytes: ByteArray = ByteArray(0)
    private var sampleAesAdtsBytes: ByteArray = ByteArray(0)
    private var identitySampleAesAdtsBytes: ByteArray = ByteArray(0)

    private lateinit var upstream: HttpServer
    private lateinit var origin: CastOriginServer
    private val client = OkHttpClient()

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
        if (path.endsWith("/clearkey-license")) {
            val kidB64 = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(kid)
            val keyB64 = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(key)
            val json = """{"keys":[{"kty":"oct","kid":"$kidB64","k":"$keyB64"}]}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, json.size.toLong())
            exchange.responseBody.use { it.write(json) }
            return
        }
        val body: ByteArray = when {
            path.endsWith(".mpd") -> manifest().toByteArray()
            path.endsWith("protected.m3u8") -> protectedHls().toByteArray()
            path.endsWith("widevine.m3u8") -> widevineHls().toByteArray()
            path.endsWith("sampleaes-master.m3u8") -> sampleAesMasterHls().toByteArray()
            path.endsWith("sampleaes-video.m3u8") -> sampleAesVideoHls().toByteArray()
            path.endsWith("sampleaes-audio.m3u8") -> sampleAesAudioHls().toByteArray()
            path.endsWith("sampleaes-identity.m3u8") -> identitySampleAesHls().toByteArray()
            path.endsWith("sampleaes.key") -> key
            path.endsWith("sampleaes-v.ts") -> sampleAesTsBytes
            path.endsWith("sampleaes-a.aac") -> sampleAesAdtsBytes
            path.endsWith("identity-a-50.aac") -> identitySampleAesAdtsBytes
            path.endsWith("segment.init") -> protectedInit()
            path.endsWith(".m4s") -> encryptedSegment()
            else -> ByteArray(0)
        }
        val ct = when {
            path.endsWith(".m3u8") -> "application/vnd.apple.mpegurl"
            path.endsWith(".mpd") -> "application/dash+xml"
            path.endsWith(".ts") -> "video/MP2T"
            path.endsWith(".aac") -> "audio/aac"
            else -> "video/mp4"
        }
        exchange.responseHeaders.add("Content-Type", ct)
        exchange.sendResponseHeaders(200, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    @Test
    fun aProtectedChannelReachesTheReceiverInTheClear() {
        val source = CastOriginServer.Source(
            "http://127.0.0.1:${upstream.address.port}/protected.mpd",
            emptyMap(),
            emptyMap(),
            listOf(ClearKey(kid, key)),
        )
        val id = origin.registerDash(source)
        val base = "http://127.0.0.1:${origin.port}"

        val (masterStatus, master) = get("$base/dash/$id")
        assertEquals(200, masterStatus)
        assertTrue(master.contains("/dash/$id/v"))

        val (playlistStatus, playlist) = get("$base/dash/$id/v")
        assertEquals(200, playlistStatus)
        assertTrue(playlist.contains("#EXT-X-MAP:URI=\"/blob/"))

        val initId = playlist.lineSequence()
            .map { it.trim() }
            .first { it.startsWith("#EXT-X-MAP") }
            .substringAfter("URI=\"/blob/")
            .substringBefore("\"")
        val mediaIds = playlist.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("/blob/") }
            .toList()
        assertTrue(mediaIds.isNotEmpty())

        // The init segment loses its protection and keeps its format.
        val init = getBytes("$base/blob/$initId").second
        val initText = String(init, Charsets.ISO_8859_1)
        assertFalse(initText.contains("pssh"))
        assertFalse(initText.contains("sinf"))
        assertTrue(initText.contains("avc1"))
        // The track's timescale is still readable, so the segment timeline can be rewritten.
        assertEquals(200L, Mp4MediaTime.mediaTimescale(init))

        // The media segment comes out decrypted and without its encryption box.
        val media = getBytes("$base${mediaIds.last()}").second
        assertFalse(String(media, Charsets.ISO_8859_1).contains("senc"))
        assertArrayEquals(sample, mediaData(media))
    }

    @Test
    fun protectedHlsFmp4IsDecryptedAndSampleAesKeyStripped() {
        val source = CastOriginServer.Source(
            "http://127.0.0.1:${upstream.address.port}/protected.m3u8",
            emptyMap(),
            emptyMap(),
            listOf(ClearKey(kid, key)),
        )
        val id = origin.registerHls(source)
        val base = "http://127.0.0.1:${origin.port}"

        val (status, playlist) = get("$base/hls/$id")
        assertEquals(200, status)
        assertFalse(playlist.contains("SAMPLE-AES"))
        assertTrue(playlist.contains("#EXT-X-MAP:URI=\"/blob/"))
        val initId = playlist.lineSequence()
            .first { it.startsWith("#EXT-X-MAP") }
            .substringAfter("URI=\"/blob/")
            .substringBefore("\"")
        val mediaPath = playlist.lineSequence()
            .map { it.trim() }
            .first { it.startsWith("/blob/") }

        val init = getBytes("$base/blob/$initId").second
        assertFalse(String(init, Charsets.ISO_8859_1).contains("sinf"))
        assertTrue(String(init, Charsets.ISO_8859_1).contains("avc1"))

        val media = getBytes("$base$mediaPath").second
        assertFalse(String(media, Charsets.ISO_8859_1).contains("senc"))
        assertArrayEquals(sample, mediaData(media))
    }

    @Test
    fun clearKeyHttpLicenseEndpointResolvesAndWidevineHlsIsFlagged() {
        val castOrigin = CastOrigin(client, { }, "127.0.0.1")
        val resolved = kotlinx.coroutines.runBlocking {
            castOrigin.resolveClearKeys(
                kind = CastOriginKind.DASH,
                url = "http://127.0.0.1:${upstream.address.port}/protected.mpd",
                manifestHeaders = emptyMap(),
                segmentHeaders = emptyMap(),
                clearKeyLicenseUrl = "http://127.0.0.1:${upstream.address.port}/clearkey-license",
                licenseHeaders = emptyMap(),
            )
        }
        assertEquals(1, resolved.size)
        assertArrayEquals(kid, resolved[0].kid)
        assertArrayEquals(key, resolved[0].key)

        val hlsInspection = kotlinx.coroutines.runBlocking {
            castOrigin.inspect(
                kind = CastOriginKind.HLS,
                url = "http://127.0.0.1:${upstream.address.port}/widevine.m3u8",
                manifestHeaders = emptyMap(),
                segmentHeaders = emptyMap(),
                clearKeys = emptyList(),
            )
        }
        assertTrue(hlsInspection.drmProtected)
        assertEquals("Widevine", hlsInspection.drmLabel)
    }

    @Test
    fun fairPlaySampleAesTsAndAdtsHlsDecryptsForCastWhenKivIsSupplied() {
        val clearFrame = byteArrayOf(0, 0, 0, 1, 9, 12, 1) +
            byteArrayOf(0, 0, 0, 1, 5) + ByteArray(400) { (it * 5 + 3).toByte() }
        val encryptedPes = SampleAesTestTs.pesBytes(
            0xE0,
            SampleAesTestCrypto.encryptAnnexB(clearFrame, key, kiv),
            pts = 90_000L,
            bounded = false,
        )
        val packetSink = java.io.ByteArrayOutputStream()
        SampleAesTestTs.packetize(SampleAesTestTs.VIDEO_PID, encryptedPes).forEach(packetSink::write)
        sampleAesTsBytes = SampleAesTestTs.patAndPmt(0xDB, "zavc") + packetSink.toByteArray()
        val expectedTs = SampleAesTsDecryptor.decrypt(sampleAesTsBytes, key, kiv)

        val clearAudio = SampleAesTestCrypto.id3Tag(24) +
            SampleAesTestCrypto.adtsFrame(payloadSize = 200, seed = 7)
        sampleAesAdtsBytes = SampleAesTestCrypto.encryptAdts(clearAudio, key, kiv)

        val castOrigin = CastOrigin(client, { }, "127.0.0.1")
        val masterUrl = "http://127.0.0.1:${upstream.address.port}/sampleaes-master.m3u8"
        val missingKivInspection = kotlinx.coroutines.runBlocking {
            castOrigin.inspect(
                kind = CastOriginKind.HLS,
                url = masterUrl,
                manifestHeaders = emptyMap(),
                segmentHeaders = emptyMap(),
                clearKeys = listOf(ClearKey(kid, key)),
                sampleAesKiv = null,
            )
        }
        assertTrue(missingKivInspection.drmProtected)
        assertEquals("FairPlay", missingKivInspection.drmLabel)

        val validInspection = kotlinx.coroutines.runBlocking {
            castOrigin.inspect(
                kind = CastOriginKind.HLS,
                url = masterUrl,
                manifestHeaders = emptyMap(),
                segmentHeaders = emptyMap(),
                clearKeys = listOf(ClearKey(kid, key)),
                sampleAesKiv = kiv,
            )
        }
        assertFalse(validInspection.drmProtected)
        assertTrue(validInspection.reachable)

        val id = origin.registerHls(
            CastOriginServer.Source(
                masterUrl,
                emptyMap(),
                emptyMap(),
                clearKeys = listOf(ClearKey(kid, key)),
                sampleAesKiv = kiv,
            ),
        )
        val base = "http://127.0.0.1:${origin.port}"
        val (masterStatus, master) = get("$base/hls/$id")
        assertEquals(200, masterStatus)
        assertFalse(master.contains("EXT-X-SESSION-KEY"))

        val videoPlaylistPath = master.lineSequence().map { it.trim() }.first { it.startsWith("/hls/") }
        val (videoStatus, videoPl) = get("$base$videoPlaylistPath")
        assertEquals(200, videoStatus)
        assertFalse(videoPl.contains("SAMPLE-AES"))
        val videoSegPath = videoPl.lineSequence().map { it.trim() }.first { it.startsWith("/blob/") }
        val decryptedTs = getBytes("$base$videoSegPath").second
        assertArrayEquals(expectedTs, decryptedTs)
        assertEquals(0x1B, SampleAesTestTs.readStreamType(decryptedTs, SampleAesTestTs.PMT_PID))

        val audioPlaylistPath = master.substringAfter("URI=\"").substringBefore("\"")
        val (audioStatus, audioPl) = get("$base$audioPlaylistPath")
        assertEquals(200, audioStatus)
        assertFalse(audioPl.contains("SAMPLE-AES"))
        val audioSegPath = audioPl.lineSequence().map { it.trim() }.first { it.startsWith("/blob/") }
        val decryptedAudio = getBytes("$base$audioSegPath").second
        assertArrayEquals(clearAudio, decryptedAudio)
    }

    @Test
    fun identitySampleAesHlsFetchesKeyAndDecryptsWithMediaSequenceIv() {
        val clearAudio = SampleAesTestCrypto.id3Tag(16) +
            SampleAesTestCrypto.adtsFrame(payloadSize = 190, seed = 11)
        identitySampleAesAdtsBytes = SampleAesTestCrypto.encryptAdts(
            clearAudio,
            key,
            SampleAesKeys.sequenceIv(50L),
        )

        val castOrigin = CastOrigin(client, { }, "127.0.0.1")
        val url = "http://127.0.0.1:${upstream.address.port}/sampleaes-identity.m3u8"
        val inspection = kotlinx.coroutines.runBlocking {
            castOrigin.inspect(
                kind = CastOriginKind.HLS,
                url = url,
                manifestHeaders = emptyMap(),
                segmentHeaders = emptyMap(),
            )
        }
        assertFalse(inspection.drmProtected)
        assertTrue(inspection.reachable)

        val id = origin.registerHls(CastOriginServer.Source(url, emptyMap(), emptyMap()))
        val base = "http://127.0.0.1:${origin.port}"
        val (status, playlist) = get("$base/hls/$id")
        assertEquals(200, status)
        assertFalse(playlist.contains("SAMPLE-AES"))
        val segPath = playlist.lineSequence().map { it.trim() }.first { it.startsWith("/blob/") }
        assertArrayEquals(clearAudio, getBytes("$base$segPath").second)
    }

    private fun sampleAesMasterHls(): String = """
        #EXTM3U
        #EXT-X-VERSION:5
        #EXT-X-SESSION-KEY:METHOD=SAMPLE-AES,URI="skd://a0a1a2a3a4a5a6a7a8a9aaabacadaeaf",KEYFORMAT="com.apple.streamingkeydelivery"
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a1",NAME="English",DEFAULT=YES,URI="sampleaes-audio.m3u8"
        #EXT-X-STREAM-INF:BANDWIDTH=1200000,AUDIO="a1"
        sampleaes-video.m3u8
    """.trimIndent()

    private fun sampleAesVideoHls(): String = """
        #EXTM3U
        #EXT-X-VERSION:5
        #EXT-X-TARGETDURATION:4
        #EXT-X-MEDIA-SEQUENCE:100
        #EXT-X-KEY:METHOD=SAMPLE-AES,URI="skd://a0a1a2a3a4a5a6a7a8a9aaabacadaeaf",KEYFORMAT="com.apple.streamingkeydelivery"
        #EXTINF:3.840,
        sampleaes-v.ts
    """.trimIndent()

    private fun sampleAesAudioHls(): String = """
        #EXTM3U
        #EXT-X-VERSION:5
        #EXT-X-TARGETDURATION:4
        #EXT-X-MEDIA-SEQUENCE:100
        #EXT-X-KEY:METHOD=SAMPLE-AES,URI="skd://a0a1a2a3a4a5a6a7a8a9aaabacadaeaf",KEYFORMAT="com.apple.streamingkeydelivery"
        #EXTINF:3.840,
        sampleaes-a.aac
    """.trimIndent()

    private fun identitySampleAesHls(): String = """
        #EXTM3U
        #EXT-X-VERSION:5
        #EXT-X-TARGETDURATION:4
        #EXT-X-MEDIA-SEQUENCE:50
        #EXT-X-KEY:METHOD=SAMPLE-AES,URI="sampleaes.key"
        #EXTINF:4.000,
        identity-a-50.aac
    """.trimIndent()

    private fun protectedHls(): String = """
        #EXTM3U
        #EXT-X-VERSION:7
        #EXT-X-TARGETDURATION:4
        #EXT-X-KEY:METHOD=SAMPLE-AES-CTR,URI="data:text/plain;base64,AAAA",KEYFORMAT="urn:uuid:e2719d58-a985-b3c9-781a-b030af78d30e"
        #EXT-X-MAP:URI="v=protected/segment.init"
        #EXTINF:4.000,
        v=protected/1.m4s
    """.trimIndent()

    private fun widevineHls(): String = """
        #EXTM3U
        #EXT-X-VERSION:7
        #EXT-X-TARGETDURATION:4
        #EXT-X-KEY:METHOD=SAMPLE-AES-CTR,URI="data:text/plain;base64,AAAA",KEYFORMAT="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"
        #EXT-X-MAP:URI="v=protected/segment.init"
        #EXTINF:4.000,
        v=protected/1.m4s
    """.trimIndent()

    // ------------------------------------------------------------------ fixtures

    private fun manifest(): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic"
             availabilityStartTime="1970-01-01T00:00:12Z" minimumUpdatePeriod="PT4S">
          <Period id="1" start="PT0S">
            <AdaptationSet contentType="video" mimeType="video/mp4">
              <ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011" value="cenc"/>
              <Representation id="pv5" bandwidth="437056" width="512" height="288">
                <SegmentTemplate initialization="v=protected/segment.init"
                  media="v=protected/${'$'}Number${'$'}.m4s" timescale="25" duration="96"/>
              </Representation>
            </AdaptationSet>
          </Period>
        </MPD>
    """.trimIndent()

    private fun protectedInit(): ByteArray {
        val pssh = box("pssh", ByteArray(24) { index -> index.toByte() })
        val tenc = fullBox(
            "tenc",
            version = 0,
            flags = 0,
            payload = byteArrayOf(0, 0, 1, 8) + kid,
        )
        val schi = box("schi", tenc)
        val frma = box("frma", "avc1".toByteArray(Charsets.US_ASCII))
        val sinf = box("sinf", frma + schi)
        val encv = box("encv", ByteArray(16) + sinf)
        val stsd = box("stsd", byteArrayOf(0, 0, 0, 0) + intBytes(1) + encv)
        val stbl = box("stbl", stsd)
        val minf = box("minf", stbl)
        val mdhd = fullBox(
            "mdhd",
            version = 0,
            flags = 0,
            payload = intBytes(0) + intBytes(0) + intBytes(200) + intBytes(0),
        )
        val mdia = box("mdia", mdhd + minf)
        val trak = box("trak", mdia)
        val moov = box("moov", trak)
        return pssh + moov
    }

    private fun encryptedSegment(): ByteArray {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key, "AES"),
            IvParameterSpec(iv.copyOf(8) + ByteArray(8)),
        )
        val cipherText = cipher.doFinal(sample)

        val senc = fullBox(
            "senc",
            version = 0,
            flags = 0x2,
            payload = intBytes(1) + iv + shortBytes(1) + shortBytes(0) + intBytes(sample.size),
        )
        val tfhd = fullBox("tfhd", version = 0, flags = 0, payload = intBytes(1))
        val tfdt = fullBox("tfdt", version = 1, flags = 0, payload = longBytes(1_000_000L))

        fun moofWithOffset(dataOffset: Int): ByteArray {
            val trun = fullBox(
                "trun",
                version = 0,
                flags = 0x1 or 0x200,
                payload = intBytes(1) + intBytes(dataOffset) + intBytes(sample.size),
            )
            val traf = box("traf", tfhd + tfdt + trun + senc)
            return box("moof", box("mfhd", intBytes(1)) + traf)
        }

        val moof = moofWithOffset(0)
        return moofWithOffset(moof.size + 8) + box("mdat", cipherText)
    }

    private fun mediaData(segment: ByteArray): ByteArray {
        val mdat = Mp4Boxes.topLevel(segment).first { it.type == "mdat" }
        return segment.copyOfRange(mdat.payloadStart, mdat.end)
    }

    // ------------------------------------------------------------------ helpers

    private fun get(url: String): Pair<Int, String> {
        val response = client.newCall(Request.Builder().url(url).get().build()).execute()
        response.use { return it.code to (it.body?.string() ?: "") }
    }

    private fun getBytes(url: String): Pair<Int, ByteArray> {
        val response = client.newCall(Request.Builder().url(url).get().build()).execute()
        response.use { return it.code to (it.body?.bytes() ?: ByteArray(0)) }
    }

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
}
