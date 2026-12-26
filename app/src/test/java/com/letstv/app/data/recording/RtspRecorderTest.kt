package com.letstv.app.data.recording

import com.letstv.app.data.model.Channel
import com.letstv.app.data.player.SampleAesTestTs
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Base64
import java.util.Collections
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** End-to-end recording of RTSP streams through a fake RTSP server over TCP-interleaved RTP. */
class RtspRecorderTest {

    private lateinit var serverSocket: ServerSocket
    private lateinit var serverThread: Thread
    private lateinit var client: OkHttpClient

    @Volatile
    private var sdp: String = ""

    @Volatile
    private var afterPlay: (OutputStream) -> Unit = {}

    @Volatile
    private var serverFailure: Throwable? = null

    private val requests = Collections.synchronizedList(ArrayList<Pair<String, String>>())

    private val sps = byteArrayOf(0x67, 0x64, 0x00, 0x1F, 0xAC.toByte(), 0xD9.toByte(), 0x40, 0x50, 0x05, 0xBB.toByte(), 0x01, 0x10, 0x00, 0x00, 0x03, 0x00)
    private val pps = byteArrayOf(0x68, 0xEB.toByte(), 0xE3.toByte(), 0xCB.toByte(), 0x22, 0xC0.toByte())
    private val videoPayload1 = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88.toByte(), 0x99.toByte())
    private val videoPayload2 = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06)
    private val videoPayload3 = byteArrayOf(0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0x27, 0x28)
    private val audioPayload1 = byteArrayOf(0x21, 0x10, 0x04)
    private val audioPayload2 = byteArrayOf(0x22, 0x11, 0x05)

    @Before
    fun setUp() {
        client = OkHttpClient.Builder().build()
        serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        serverThread = Thread { serve() }.apply {
            isDaemon = true
            start()
        }
    }

    @After
    fun tearDown() {
        runCatching { serverSocket.close() }
        serverThread.interrupt()
        client.dispatcher.executorService.shutdown()
        serverFailure?.let { throw AssertionError("RTSP fake server failed", it) }
    }

    private fun serve() {
        try {
            serverSocket.accept().use { socket ->
                val input = BufferedInputStream(socket.getInputStream())
                val out = socket.getOutputStream()
                while (true) {
                    val requestLine = readLine(input) ?: break
                    if (requestLine.isEmpty()) continue
                    val headers = LinkedHashMap<String, String>()
                    while (true) {
                        val line = readLine(input) ?: return@use
                        if (line.isEmpty()) break
                        val colon = line.indexOf(':')
                        if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] =
                            line.substring(colon + 1).trim()
                    }
                    val parts = requestLine.split(' ', limit = 3)
                    val method = parts.getOrNull(0).orEmpty()
                    val url = parts.getOrNull(1).orEmpty()
                    requests.add(method to url)
                    val cseq = headers["cseq"] ?: "0"
                    when (method) {
                        "DESCRIBE" -> {
                            val body = sdp.toByteArray(Charsets.UTF_8)
                            respond(
                                out, 200, "OK",
                                mapOf(
                                    "CSeq" to cseq,
                                    "Content-Base" to "rtsp://127.0.0.1:${serverSocket.localPort}/live/",
                                    "Content-Type" to "application/sdp",
                                    "Content-Length" to body.size.toString(),
                                ),
                                body,
                            )
                        }
                        "SETUP" -> {
                            val transport = headers["transport"].orEmpty()
                            val interleaved = Regex("interleaved=(\\d+-\\d+)").find(transport)
                                ?.groupValues?.get(1) ?: "0-1"
                            respond(
                                out, 200, "OK",
                                mapOf(
                                    "CSeq" to cseq,
                                    "Session" to "12345678;timeout=60",
                                    "Transport" to "RTP/AVP/TCP;unicast;interleaved=$interleaved",
                                ),
                                ByteArray(0),
                            )
                        }
                        "PLAY" -> {
                            respond(
                                out, 200, "OK",
                                mapOf("CSeq" to cseq, "Session" to "12345678"),
                                ByteArray(0),
                            )
                            afterPlay(out)
                        }
                        "OPTIONS", "GET_PARAMETER", "TEARDOWN" -> respond(
                            out, 200, "OK",
                            mapOf("CSeq" to cseq, "Session" to "12345678"),
                            ByteArray(0),
                        )
                        else -> respond(out, 405, "Method Not Allowed", mapOf("CSeq" to cseq), ByteArray(0))
                    }
                }
            }
        } catch (failure: Throwable) {
            if (failure !is java.io.IOException && failure !is InterruptedException) serverFailure = failure
        }
    }

    private fun readLine(input: InputStream): String? {
        val builder = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (builder.isEmpty()) null else builder.toString()
            if (b == '\n'.code) {
                val text = builder.toString()
                return if (text.endsWith("\r")) text.dropLast(1) else text
            }
            builder.append(b.toChar())
        }
    }

    private fun respond(
        out: OutputStream,
        code: Int,
        reason: String,
        headers: Map<String, String>,
        body: ByteArray,
    ) {
        val builder = StringBuilder("RTSP/1.0 $code $reason\r\n")
        headers.forEach { (name, value) -> builder.append(name).append(": ").append(value).append("\r\n") }
        builder.append("\r\n")
        out.write(builder.toString().toByteArray(Charsets.UTF_8))
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    // ------------------------------------------------------------------ tests

    @Test
    fun recordsRtspH264AndAacIntoTransportStream() = runBlocking {
        val spsB64 = Base64.getEncoder().encodeToString(sps)
        val ppsB64 = Base64.getEncoder().encodeToString(pps)
        sdp = """
            v=0
            o=- 1 1 IN IP4 127.0.0.1
            s=LetsTv
            c=IN IP4 127.0.0.1
            t=0 0
            a=control:*
            a=range:npt=0-
            m=video 0 RTP/AVP 96
            a=rtpmap:96 H264/90000
            a=fmtp:96 packetization-mode=1; sprop-parameter-sets=$spsB64,$ppsB64
            a=control:trackID=0
            m=audio 0 RTP/AVP 97
            a=rtpmap:97 mpeg4-generic/48000/2
            a=fmtp:97 streamtype=5;profile-level-id=1;mode=AAC-hbr;sizelength=13;indexlength=3;indexdeltalength=3;config=1190
            a=control:trackID=1
        """.trimIndent()

        val idr = byteArrayOf(0x65) + videoPayload1
        val nalA = byteArrayOf(0x41) + videoPayload2
        val nalB = byteArrayOf(0x41) + videoPayload3
        val stapA = ByteArrayOutputStream().apply {
            write(0x78)
            write((nalA.size ushr 8) and 0xFF)
            write(nalA.size and 0xFF)
            write(nalA)
            write((nalB.size ushr 8) and 0xFF)
            write(nalB.size and 0xFF)
            write(nalB)
        }.toByteArray()
        // FU-A fragmented NAL: original header 0x41 (NRI 2, type 1) split into two fragments.
        val fuaOriginal = byteArrayOf(0x41) + videoPayload2 + videoPayload3
        val fuaFirst = byteArrayOf(0x5C, 0x81.toByte()) + videoPayload2
        val fuaSecond = byteArrayOf(0x5C, 0x41) + videoPayload3 // end bit + type 1
        // AU-headers-length = 16 bits; one AU header = 13-bit size (3) + 3-bit index (0).
        val audioAuHeader = byteArrayOf(0x00, 0x10, 0x00, 0x18)

        afterPlay = { out ->
            val frames = ByteArrayOutputStream()
            // Video: IDR single NAL, STAP-A with two NALs, then a two-packet FU-A access unit.
            frames.write(interleaved(0, rtp(marker = true, pt = 96, seq = 1, timestamp = 0L, payload = idr)))
            frames.write(interleaved(0, rtp(marker = true, pt = 96, seq = 2, timestamp = 3000L, payload = stapA)))
            frames.write(interleaved(0, rtp(marker = false, pt = 96, seq = 3, timestamp = 6000L, payload = fuaFirst)))
            frames.write(interleaved(0, rtp(marker = true, pt = 96, seq = 4, timestamp = 6000L, payload = fuaSecond)))
            // Audio: two AAC-hbr RTP packets, 1024 samples apart.
            frames.write(interleaved(2, rtp(marker = true, pt = 97, seq = 1, timestamp = 0L, payload = audioAuHeader + audioPayload1)))
            frames.write(interleaved(2, rtp(marker = true, pt = 97, seq = 2, timestamp = 1024L, payload = audioAuHeader + audioPayload2)))
            out.write(frames.toByteArray())
            out.flush()
        }

        var progressCalls = 0
        var stopped = false
        val sink = ByteArrayOutputStream()
        var extensionUsed = ""
        val channel = Channel(
            id = "rtsp1",
            playlistId = "pl1",
            name = "RTSP Camera",
            url = "rtsp://127.0.0.1:${serverSocket.localPort}/live/stream",
        )
        val recorder = ChannelRecorder(
            client = client,
            channel = channel,
            openOutput = { extension ->
                extensionUsed = extension
                RecordingOutput("rec.$extension", "file:///rec.$extension", extension, isAppend = false, stream = sink)
            },
        )
        recorder.record(
            shouldStop = { stopped },
            onProgress = {
                progressCalls++
                if (progressCalls >= 6) stopped = true
            },
        )

        assertEquals("ts", extensionUsed)
        val recorded = sink.toByteArray()
        assertTrue(SampleAesTestTs.allSyncValid(recorded))
        val program = TsProgramParser.parse(recorded)
        assertNotNull(program)
        assertEquals(0x1B, program!!.streams.firstOrNull { it.streamType == 0x1B }?.streamType)
        assertEquals(0x0F, program.streams.firstOrNull { it.streamType == 0x0F }?.streamType)

        val videoPes = SampleAesTestTs.extractPes(recorded, 0x0100)
        assertEquals(3, videoPes.size)
        assertArrayEquals(annexB(sps, pps, idr), videoPes[0].es)
        assertArrayEquals(annexB(nalA, nalB), videoPes[1].es)
        assertArrayEquals(annexB(fuaOriginal), videoPes[2].es)
        assertEquals(90_000L, readPts(videoPes[0].header))
        assertEquals(93_000L, readPts(videoPes[1].header))
        assertEquals(96_000L, readPts(videoPes[2].header))

        val audioPes = SampleAesTestTs.extractPes(recorded, 0x0101)
        assertEquals(2, audioPes.size)
        assertArrayEquals(adts(audioPayload1), audioPes[0].es)
        assertArrayEquals(adts(audioPayload2), audioPes[1].es)
        assertEquals(90_000L, readPts(audioPes[0].header))
        assertEquals(90_000L + 1920L, readPts(audioPes[1].header)) // 1024 samples at 48 kHz

        val methods = requests.map { it.first }
        assertTrue(methods.contains("DESCRIBE"))
        assertEquals(2, methods.count { it == "SETUP" })
        assertTrue(methods.contains("PLAY"))
        val setupUrls = requests.filter { it.first == "SETUP" }.map { it.second }
        assertEquals(
            listOf(
                "rtsp://127.0.0.1:${serverSocket.localPort}/live/trackID=0",
                "rtsp://127.0.0.1:${serverSocket.localPort}/live/trackID=1",
            ),
            setupUrls,
        )
    }

    @Test
    fun recordsRtspMpegTsOverRtp() = runBlocking {
        sdp = """
            v=0
            o=- 1 1 IN IP4 127.0.0.1
            s=LetsTv
            t=0 0
            a=control:*
            m=video 0 RTP/AVP 33
            a=rtpmap:33 MP2T/90000
            a=control:trackID=0
        """.trimIndent()
        val tsPayload = SampleAesTestTs.patAndPmt(streamType = 0x1B, elementaryPid = SampleAesTestTs.VIDEO_PID)
        assertEquals(376, tsPayload.size)
        afterPlay = { out ->
            out.write(interleaved(0, rtp(marker = true, pt = 33, seq = 1, timestamp = 0L, payload = tsPayload)))
            out.flush()
        }
        var stopped = false
        val sink = ByteArrayOutputStream()
        val channel = Channel(
            id = "rtsp2",
            playlistId = "pl1",
            name = "RTSP MP2T",
            url = "rtsp://127.0.0.1:${serverSocket.localPort}/live/ts",
        )
        val recorder = ChannelRecorder(
            client = client,
            channel = channel,
            openOutput = { extension ->
                RecordingOutput("rec.$extension", "file:///rec.$extension", extension, isAppend = false, stream = sink)
            },
        )
        recorder.record(
            shouldStop = { stopped },
            onProgress = { stopped = true },
        )
        val recorded = sink.toByteArray()
        assertArrayEquals(tsPayload, recorded)
        assertTrue(SampleAesTestTs.allSyncValid(recorded))
    }

    // ------------------------------------------------------------------ helpers

    private fun rtp(marker: Boolean, pt: Int, seq: Int, timestamp: Long, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x80)
        out.write((if (marker) 0x80 else 0) or (pt and 0x7F))
        out.write((seq ushr 8) and 0xFF)
        out.write(seq and 0xFF)
        out.write(((timestamp ushr 24) and 0xFF).toInt())
        out.write(((timestamp ushr 16) and 0xFF).toInt())
        out.write(((timestamp ushr 8) and 0xFF).toInt())
        out.write((timestamp and 0xFF).toInt())
        out.write(byteArrayOf(0x11, 0x22, 0x33, 0x44))
        out.write(payload)
        return out.toByteArray()
    }

    private fun interleaved(channel: Int, packet: ByteArray): ByteArray {
        val header = byteArrayOf(
            0x24,
            channel.toByte(),
            ((packet.size ushr 8) and 0xFF).toByte(),
            (packet.size and 0xFF).toByte(),
        )
        return header + packet
    }

    private fun annexB(vararg nals: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        nals.forEach { nal ->
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(nal)
        }
        return out.toByteArray()
    }

    private fun adts(payload: ByteArray): ByteArray {
        val frameLength = 7 + payload.size
        val frame = ByteArray(frameLength)
        frame[0] = 0xFF.toByte()
        frame[1] = 0xF1.toByte()
        frame[2] = 0x4C
        frame[3] = (0x80 or ((frameLength ushr 11) and 0x03)).toByte()
        frame[4] = ((frameLength ushr 3) and 0xFF).toByte()
        frame[5] = (((frameLength and 0x07) shl 5) or 0x1F).toByte()
        frame[6] = 0xFC.toByte()
        System.arraycopy(payload, 0, frame, 7, payload.size)
        return frame
    }

    private fun readPts(header: ByteArray): Long =
        ((header[9].toLong() and 0x0E) shl 29) or
            ((header[10].toLong() and 0xFF) shl 22) or
            ((header[11].toLong() and 0xFE) shl 14) or
            ((header[12].toLong() and 0xFF) shl 7) or
            ((header[13].toLong() and 0xFE) ushr 1)
}
