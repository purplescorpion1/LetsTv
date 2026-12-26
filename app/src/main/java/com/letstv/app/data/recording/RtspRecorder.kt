package com.letstv.app.data.recording

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import javax.net.ssl.SSLSocketFactory

/**
 * Records an RTSP stream without a player.
 *
 * A small RTSP/1.0 client talks to the source directly over TCP (or TLS for `rtsps://`):
 * DESCRIBE reads the SDP, SETUP requests TCP-interleaved RTP for each media track, PLAY starts
 * the stream, and the interleaved `$ <channel> <length>` frames are depacketised into the same
 * MPEG-TS writer the DASH/SmoothStreaming recorders use:
 *
 *  - H.264 (RFC 6184: single NAL, STAP-A, FU-A) and H.265 (RFC 7798: single NAL, AP, FU) video
 *    with parameter sets taken from the SDP `fmtp` line (or learned in-band);
 *  - AAC (`MPEG4-GENERIC`, AAC-hbr AU headers) wrapped into ADTS using the `config` ASC;
 *  - MPEG-TS over RTP (`MP2T`, payload type 33 or rtpmap) copied as TS packets;
 *  - Basic and Digest authentication (URL credentials), keepalive while recording, clean TEARDOWN.
 */
internal class RtspRecorder(
    private val url: String,
    headers: Map<String, String>,
    private val openOutput: (extension: String) -> RecordingOutput,
    private val initialBytes: Long = 0L,
) {

    private val requestHeaders: Map<String, String> = headers
    private var socket: Socket? = null
    private var input: BufferedInputStream? = null
    private var outputStream: OutputStream? = null
    private var cseq = 0
    private var sessionId: String? = null
    private var authChallenge: AuthChallenge? = null
    private var digestNc = 0
    private var baseUrl = url
    private var aggregateUrl = url
    private var username: String? = null
    private var password: String = ""
    private var progressListener: ((Long) -> Unit)? = null
    private var outputFile: RecordingOutput? = null
    private var writer: RecordingTsWriter? = null
    private var lastKeepAliveAt = 0L

    suspend fun record(shouldStop: () -> Boolean, onProgress: (Long) -> Unit): Long {
        progressListener = onProgress
        val target = try {
            URI(url)
        } catch (failure: Exception) {
            throw IOException("RTSP URL is invalid.", failure)
        }
        if (!target.scheme.equals("rtsp", true) && !target.scheme.equals("rtsps", true)) {
            throw IOException("Not an RTSP URL.")
        }
        val host = target.host ?: throw IOException("RTSP URL has no host.")
        val port = if (target.port > 0) target.port else 554
        target.rawUserInfo?.let { info ->
            val decoded = runCatching { URLDecoder.decode(info, "UTF-8") }.getOrDefault(info)
            val split = decoded.split(':', limit = 2)
            username = split.getOrNull(0)
            password = split.getOrNull(1).orEmpty()
        }
        val authority = target.rawAuthority?.substringAfterLast('@') ?: "$host:$port"
        val path = target.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
        val query = target.rawQuery?.let { "?$it" }.orEmpty()
        baseUrl = "${target.scheme}://$authority$path$query"
        aggregateUrl = baseUrl

        connect(host, port, rtsps = target.scheme.equals("rtsps", true))
        try {
            handshakeAndStream(shouldStop)
            return initialBytes + (outputFile?.bytesWritten ?: 0L)
        } finally {
            close()
        }
    }

    private fun connect(host: String, port: Int, rtsps: Boolean) {
        val raw = Socket()
        raw.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        raw.soTimeout = READ_TIMEOUT_MS
        val active = if (rtsps) {
            (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(raw, host, port, true) as Socket
        } else {
            raw
        }
        active.soTimeout = READ_TIMEOUT_MS
        socket = active
        input = BufferedInputStream(active.getInputStream())
        outputStream = active.getOutputStream()
    }

    private fun handshakeAndStream(shouldStop: () -> Boolean) {
        // DESCRIBE
        var describe = requestWithAuth("DESCRIBE", baseUrl, listOf("Accept" to "application/sdp"))
        if (describe.code in setOf(301, 302, 303, 307)) {
            val location = describe.headers["location"]
            if (!location.isNullOrBlank()) {
                baseUrl = resolveUrl(baseUrl, location)
                aggregateUrl = baseUrl
                describe = requestWithAuth("DESCRIBE", baseUrl, listOf("Accept" to "application/sdp"))
            }
        }
        if (describe.code != 200) {
            throw IOException("RTSP DESCRIBE failed with HTTP-style status ${describe.code}.")
        }
        describe.headers["content-base"]?.takeIf { it.startsWith("rtsp://", true) || it.startsWith("rtsps://", true) }
            ?.let { baseUrl = it }
        val sdpText = String(describe.body, Charsets.UTF_8)
        val sdp = SdpParser.parse(sdpText)
        if (sdp.tracks.isEmpty()) throw IOException("RTSP stream description contains no media tracks.")
        aggregateUrl = resolveControl(baseUrl, sdp.sessionControl)

        val mp2t = sdp.tracks.firstOrNull { it.encoding.equals("MP2T", true) }
        val videoTrack = if (mp2t == null) {
            sdp.tracks.firstOrNull {
                it.media == "video" && (it.encoding.equals("H264", true) || it.encoding.equals("H265", true) || it.encoding.equals("HEVC", true))
            }
        } else null
        val audioTrack = if (mp2t == null) {
            sdp.tracks.firstOrNull { it.media == "audio" && it.encoding.equals("MPEG4-GENERIC", true) }
        } else null
        if (mp2t == null && videoTrack == null && audioTrack == null) {
            throw IOException("This RTSP stream uses a codec that can't be recorded (supports H.264, H.265, AAC and MPEG-TS).")
        }

        val selected = ArrayList<RtspTrack>()
        if (mp2t != null) {
            selected.add(RtspTrack(mp2t, MediaKind.VIDEO, tsRaw = true))
        } else {
            videoTrack?.let { video ->
                val codec = if (video.encoding.equals("H264", true)) {
                    RtspVideoCodec.H264(video.fmtp["sprop-parameter-sets"]?.let(::parseH264Sprop).orEmpty())
                } else {
                    RtspVideoCodec.H265(parseH265Sprop(video.fmtp))
                }
                selected.add(RtspTrack(video, MediaKind.VIDEO, videoCodec = codec))
            }
            audioTrack?.let { audio ->
                val config = parseAacConfig(audio.fmtp)
                if (config != null) {
                    selected.add(RtspTrack(audio, MediaKind.AUDIO, aacConfig = config))
                }
            }
        }
        if (selected.isEmpty()) throw IOException("This RTSP stream has no recordable media track.")

        // SETUP each track on its own pair of interleaved channels.
        selected.forEachIndexed { index, track ->
            val rtpChannel = index * 2
            val rtcpChannel = rtpChannel + 1
            val setupUrl = resolveControl(aggregateUrl, track.description.control)
            val transport = "RTP/AVP/TCP;unicast;interleaved=$rtpChannel-$rtcpChannel"
            val response = requestWithAuth("SETUP", setupUrl, listOf("Transport" to transport))
            if (response.code != 200) {
                throw IOException("RTSP SETUP for ${track.description.media} failed with status ${response.code}.")
            }
            response.headers["session"]?.let { header ->
                sessionId = header.substringBefore(';').trim()
            }
            val accepted = response.headers["transport"]
            val interleaved = Regex("""interleaved=(\d+)-(\d+)""", RegexOption.IGNORE_CASE).find(accepted.orEmpty())
            track.rtpChannel = interleaved?.groupValues?.getOrNull(1)?.toIntOrNull() ?: rtpChannel
            track.rtcpChannel = interleaved?.groupValues?.getOrNull(2)?.toIntOrNull() ?: rtcpChannel
        }

        // PLAY
        val rangeHeader = sdp.range?.takeIf { it.startsWith("npt=", ignoreCase = true) } ?: "npt=0.000-"
        val play = requestWithAuth("PLAY", aggregateUrl, listOf("Range" to rangeHeader))
        if (play.code != 200) {
            throw IOException("RTSP PLAY failed with status ${play.code}.")
        }
        play.headers["session"]?.let { sessionId = it.substringBefore(';').trim() }

        // Open the output and media sinks now that playback is running.
        lastKeepAliveAt = System.currentTimeMillis()
        if (mp2t != null) {
            outputFile = openOutput("ts")
            streamInterleaved(selected, shouldStop, onRawTs = { bytes ->
                outputFile?.write(bytes)
                reportProgress()
            })
        } else {
            val videoType = selected.firstOrNull { it.videoCodec != null }?.let { track ->
                if (track.videoCodec is RtspVideoCodec.H264) 0x1B else 0x24
            }
            val audioType = if (selected.any { it.aacConfig != null }) 0x0F else null
            if (videoType == null && audioType == null) {
                throw IOException("This RTSP stream has no recordable media track.")
            }
            val out = openOutput("ts")
            outputFile = out
            val tsWriter = RecordingTsWriter(out, videoType, audioType)
            writer = tsWriter
            tsWriter.start()
            val sink = MediaSink(tsWriter, selected, ::reportProgress)
            streamInterleaved(selected, shouldStop, onMedia = sink)
            sink.flush()
        }
        writer?.flush()
        writer = null
        outputFile?.flush()
    }

    private class RtspTrack(
        val description: SdpTrack,
        val kind: MediaKind,
        val tsRaw: Boolean = false,
        val videoCodec: RtspVideoCodec? = null,
        val aacConfig: AacRtpConfig? = null,
    ) {
        var rtpChannel: Int = -1
        var rtcpChannel: Int = -1
    }

    private sealed class RtspVideoCodec {
        data class H264(val parameterSets: List<ByteArray>) : RtspVideoCodec()
        data class H265(val parameterSets: List<ByteArray>) : RtspVideoCodec()
    }

    private class AacRtpConfig(
        val asc: AudioSpecificConfig,
        val sizeLength: Int,
        val indexLength: Int,
        val indexDeltaLength: Int,
    )

    /** Wires RTP packets to the video/audio depacketisers for one recording session. */
    private inner class MediaSink(
        writer: RecordingTsWriter,
        tracks: List<RtspTrack>,
        private val onFrame: () -> Unit,
    ) {
        private val video: VideoDepacketizer?
        private val audio: AacDepacketizer?

        init {
            val videoTrack = tracks.firstOrNull { it.videoCodec != null }
            val audioTrack = tracks.firstOrNull { it.aacConfig != null }
            video = videoTrack?.videoCodec?.let { codec ->
                VideoDepacketizer(
                    hevc = codec is RtspVideoCodec.H265,
                    initialSets = when (codec) {
                        is RtspVideoCodec.H264 -> codec.parameterSets
                        is RtspVideoCodec.H265 -> codec.parameterSets
                    },
                    clockRate = videoTrack.description.clockRate.coerceAtLeast(1),
                    emit = { annexB, pts -> writer.writeVideo(annexB, pts, pts) },
                )
            }
            audio = audioTrack?.aacConfig?.let { config ->
                AacDepacketizer(
                    config = config,
                    clockRate = audioTrack.description.clockRate.coerceAtLeast(1),
                    emit = { adts, pts -> writer.writeAudio(adts, pts) },
                )
            }
        }

        fun onPacket(track: RtspTrack, marker: Boolean, timestamp: Long, payload: ByteArray) {
            val before = if (track.kind == MediaKind.VIDEO) video else audio
            if (track.kind == MediaKind.VIDEO) {
                video?.onPacket(marker, timestamp, payload)
            } else {
                audio?.onPacket(timestamp, payload)
            }
            if (before != null) onFrame()
        }

        fun flush() {
            video?.flushPending()
        }
    }

    private fun streamInterleaved(
        tracks: List<RtspTrack>,
        shouldStop: () -> Boolean,
        onMedia: MediaSink? = null,
        onRawTs: ((ByteArray) -> Unit)? = null,
    ) {
        val stream = input ?: throw IOException("RTSP connection is not open.")
        val byChannel = HashMap<Int, RtspTrack>()
        tracks.forEach { byChannel[it.rtpChannel] = it }
        val rtcpChannels = tracks.map { it.rtcpChannel }.toSet()
        while (!shouldStop()) {
            val first = readStartByte(shouldStop)
            if (first == -1) throw IOException("RTSP stream ended.")
            if (first == -2) break
            if (first == '$'.code) {
                val channel = readByteStrict(stream)
                val length = (readByteStrict(stream) shl 8) or readByteStrict(stream)
                if (length <= 0) continue
                val payload = readFully(stream, length)
                if (channel in rtcpChannels) continue
                val track = byChannel[channel] ?: continue
                val packet = parseRtp(payload) ?: continue
                if (track.tsRaw) {
                    val tsBytes = extractTsPayload(packet.payload)
                    if (tsBytes != null) {
                        if (onRawTs != null) onRawTs(tsBytes) else {
                            outputFile?.write(tsBytes)
                            reportProgress()
                        }
                    }
                } else if (onMedia != null) {
                    if (track.description.payloadType == packet.payloadType || track.description.payloadType == 0) {
                        onMedia.onPacket(track, packet.marker, packet.timestamp, packet.payload)
                    }
                }
            } else {
                skipRtspMessage(first, stream)
            }
        }
    }

    private fun readStartByte(shouldStop: () -> Boolean): Int {
        val stream = input ?: throw IOException("RTSP connection is not open.")
        while (true) {
            try {
                return stream.read()
            } catch (_: SocketTimeoutException) {
                if (shouldStop()) return -2
                val now = System.currentTimeMillis()
                if (now - lastKeepAliveAt >= KEEPALIVE_INTERVAL_MS) {
                    lastKeepAliveAt = now
                    sendKeepAlive()
                }
            }
        }
    }

    private fun readByteStrict(stream: InputStream): Int {
        val value = try {
            stream.read()
        } catch (timeout: SocketTimeoutException) {
            throw IOException("RTSP stream stalled mid-packet.", timeout)
        }
        if (value < 0) throw IOException("RTSP stream ended mid-packet.")
        return value
    }

    private fun readFully(stream: InputStream, length: Int): ByteArray {
        val bytes = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = try {
                stream.read(bytes, offset, length - offset)
            } catch (timeout: SocketTimeoutException) {
                throw IOException("RTSP stream stalled mid-packet.", timeout)
            }
            if (read < 0) throw IOException("RTSP stream ended mid-packet.")
            offset += read
        }
        return bytes
    }

    /** Skips an in-band RTSP response/request text message arriving between RTP frames. */
    private fun skipRtspMessage(firstByte: Int, stream: InputStream) {
        readLine(stream) // rest of the status/request line
        var contentLength = 0
        while (true) {
            val header = readLine(stream) ?: break
            if (header.isEmpty()) break
            val colon = header.indexOf(':')
            if (colon > 0 && header.substring(0, colon).trim().equals("Content-Length", true)) {
                contentLength = header.substring(colon + 1).trim().toIntOrNull() ?: 0
            }
        }
        if (contentLength > 0) runCatching { readFully(stream, contentLength) }
    }

    private fun extractTsPayload(payload: ByteArray): ByteArray? {
        if (payload.isEmpty()) return null
        var start = -1
        if ((payload[0].toInt() and 0xFF) == 0x47) {
            start = 0
        } else {
            var index = 1
            while (index + 188 <= payload.size) {
                if ((payload[index].toInt() and 0xFF) == 0x47 &&
                    (index + 188 >= payload.size || (payload[index + 188].toInt() and 0xFF) == 0x47)
                ) {
                    start = index
                    break
                }
                index++
            }
        }
        if (start < 0) return null
        val usable = ((payload.size - start) / 188) * 188
        if (usable <= 0) return null
        return payload.copyOfRange(start, start + usable)
    }

    private fun reportProgress() {
        val file = outputFile ?: return
        progressListener?.invoke(initialBytes + file.bytesWritten)
    }

    // ------------------------------------------------------------------ RTSP request/response

    private class RtspResponse(
        val code: Int,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private fun requestWithAuth(
        method: String,
        url: String,
        extra: List<Pair<String, String>>,
        body: ByteArray? = null,
    ): RtspResponse {
        var response = sendRequest(method, url, extra, body)
        if (response.code == 401) {
            val challenge = response.headers["www-authenticate"]?.let { parseChallenge(it) }
                ?: throw IOException("RTSP server requires authentication with an unsupported scheme.")
            authChallenge = challenge
            digestNc = 0
            response = sendRequest(method, url, extra, body)
        }
        return response
    }

    private fun sendRequest(
        method: String,
        url: String,
        extra: List<Pair<String, String>>,
        body: ByteArray?,
    ): RtspResponse {
        val out = outputStream ?: throw IOException("RTSP connection is not open.")
        val builder = StringBuilder()
        builder.append(method).append(' ').append(url).append(" RTSP/1.0\r\n")
        builder.append("CSeq: ").append(++cseq).append("\r\n")
        builder.append("User-Agent: LetsTv/1.0 (Android)\r\n")
        requestHeaders.forEach { (name, value) ->
            if (name.isBlank() || value.isBlank()) return@forEach
            if (isReservedRequestHeader(name)) return@forEach
            builder.append(name).append(": ").append(value).append("\r\n")
        }
        sessionId?.let { builder.append("Session: ").append(it).append("\r\n") }
        extra.forEach { (name, value) ->
            builder.append(name).append(": ").append(value).append("\r\n")
        }
        authorizationHeader(method, url)?.let { builder.append("Authorization: ").append(it).append("\r\n") }
        if (body != null) {
            builder.append("Content-Length: ").append(body.size).append("\r\n")
        }
        builder.append("\r\n")
        out.write(builder.toString().toByteArray(Charsets.UTF_8))
        if (body != null) out.write(body)
        out.flush()
        return readResponse(method)
    }

    private fun sendKeepAlive() {
        val out = outputStream ?: return
        val session = sessionId ?: return
        val builder = StringBuilder()
        builder.append("OPTIONS ").append(aggregateUrl).append(" RTSP/1.0\r\n")
        builder.append("CSeq: ").append(++cseq).append("\r\n")
        builder.append("Session: ").append(session).append("\r\n\r\n")
        runCatching {
            out.write(builder.toString().toByteArray(Charsets.UTF_8))
            out.flush()
        }
    }

    private fun isReservedRequestHeader(name: String): Boolean = when (name.lowercase(Locale.US)) {
        "host", "cseq", "session", "transport", "content-length", "content-type", "authorization" -> true
        else -> false
    }

    private fun readResponse(method: String): RtspResponse {
        val stream = input ?: throw IOException("RTSP connection is not open.")
        while (true) {
            val statusLine = readLine(stream)
                ?: throw IOException("RTSP connection closed while waiting for the $method response.")
            if (!statusLine.startsWith("RTSP/", ignoreCase = true)) {
                if (statusLine.isBlank()) continue
                continue
            }
            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readLine(stream)
                    ?: throw IOException("RTSP response ended unexpectedly.")
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) headers[line.substring(0, colon).trim().lowercase(Locale.US)] =
                    line.substring(colon + 1).trim()
            }
            val parts = statusLine.split(' ', limit = 3)
            val code = parts.getOrNull(1)?.toIntOrNull()
                ?: throw IOException("Malformed RTSP response: $statusLine")
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            val body = if (length > 0) readFully(stream, length) else ByteArray(0)
            return RtspResponse(code, headers, body)
        }
    }

    private fun readLine(stream: InputStream): String? {
        val builder = StringBuilder()
        while (true) {
            val b = try {
                stream.read()
            } catch (timeout: SocketTimeoutException) {
                throw IOException("RTSP response timed out.", timeout)
            }
            if (b < 0) return if (builder.isEmpty()) null else builder.toString()
            if (b == '\n'.code) {
                val text = builder.toString()
                return if (text.endsWith("\r")) text.dropLast(1) else text
            }
            builder.append(b.toChar())
        }
    }

    private fun close() {
        sessionId?.let { session ->
            runCatching {
                socket?.soTimeout = 1500
                val out = outputStream ?: return@runCatching
                val builder = StringBuilder()
                    .append("TEARDOWN ").append(aggregateUrl).append(" RTSP/1.0\r\n")
                    .append("CSeq: ").append(++cseq).append("\r\n")
                    .append("Session: ").append(session).append("\r\n\r\n")
                out.write(builder.toString().toByteArray(Charsets.UTF_8))
                out.flush()
            }
        }
        runCatching { writer?.flush() }
        runCatching { outputFile?.flush() }
        runCatching { outputFile?.close() }
        runCatching { socket?.close() }
        socket = null
        input = null
        outputStream = null
    }

    // ------------------------------------------------------------------ authentication

    private class AuthChallenge(
        val scheme: String,
        val realm: String?,
        val nonce: String?,
        val qop: String?,
        val opaque: String?,
        val algorithm: String?,
    )

    private fun parseChallenge(header: String): AuthChallenge? {
        val scheme = header.substringBefore(' ').trim().lowercase(Locale.US)
        if (scheme == "basic") {
            return AuthChallenge("basic", null, null, null, null, null)
        }
        if (scheme != "digest") return null
        val params = HashMap<String, String>()
        val pattern = Regex("""([A-Za-z0-9_-]+)\s*=\s*(?:"([^"]*)"|([^,\s]+))""")
        pattern.findAll(header.substringAfter(' ')).forEach { match ->
            val key = match.groupValues[1].lowercase(Locale.US)
            val value = match.groupValues[2].ifEmpty { match.groupValues[3] }
            params[key] = value
        }
        return AuthChallenge(
            scheme = "digest",
            realm = params["realm"],
            nonce = params["nonce"],
            qop = params["qop"],
            opaque = params["opaque"],
            algorithm = params["algorithm"],
        )
    }

    private fun authorizationHeader(method: String, requestUrl: String): String? {
        val challenge = authChallenge
        if (challenge == null) {
            val user = username ?: return null
            val token = Base64.getEncoder().encodeToString("$user:$password".toByteArray(Charsets.UTF_8))
            return "Basic $token"
        }
        if (challenge.scheme == "basic") {
            val user = username ?: return null
            val token = Base64.getEncoder().encodeToString("$user:$password".toByteArray(Charsets.UTF_8))
            return "Basic $token"
        }
        val user = username ?: return null
        val realm = challenge.realm.orEmpty()
        val nonce = challenge.nonce.orEmpty()
        val ha1 = md5Hex("$user:$realm:$password")
        val ha2 = md5Hex("$method:$requestUrl")
        val qopOptions = challenge.qop.orEmpty().split(',').map { it.trim().lowercase(Locale.US) }
        val builder = StringBuilder("Digest ")
        builder.append("""username="$user", """)
        builder.append("""realm="$realm", """)
        builder.append("""nonce="$nonce", """)
        builder.append("""uri="$requestUrl", """)
        if ("auth" in qopOptions) {
            digestNc++
            val nc = String.format(Locale.US, "%08x", digestNc)
            val cnonce = md5Hex("${System.nanoTime()}:${cseq}")
            val response = md5Hex("$ha1:$nonce:$nc:$cnonce:auth:$ha2")
            builder.append("""response="$response", """)
            builder.append("qop=auth, nc=$nc, cnonce=\"$cnonce\", ")
        } else {
            val response = md5Hex("$ha1:$nonce:$ha2")
            builder.append("""response="$response", """)
        }
        challenge.opaque?.let { builder.append("""opaque="$it", """) }
        challenge.algorithm?.let { builder.append("algorithm=$it, ") }
        return builder.toString().trimEnd(',', ' ')
    }

    private fun md5Hex(value: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    // ------------------------------------------------------------------ SDP / fmtp helpers

    private fun resolveUrl(base: String, reference: String): String {
        return runCatching {
            URI(base).resolve(reference).toString()
        }.getOrElse { reference }
    }

    private fun resolveControl(base: String, control: String?): String {
        val value = control?.trim().orEmpty()
        if (value.isEmpty() || value == "*") return base
        if (value.startsWith("rtsp://", true) || value.startsWith("rtsps://", true)) return value
        if (value.startsWith("/")) {
            val parsed = runCatching { URI(base) }.getOrNull() ?: return base
            val authority = parsed.rawAuthority?.substringAfterLast('@') ?: return base
            return "${parsed.scheme}://$authority$value"
        }
        return base.trimEnd('/') + "/" + value
    }

    private fun decodeBase64(raw: String): ByteArray? {
        val clean = raw.trim()
        if (clean.isEmpty()) return null
        val padded = clean + "=".repeat((4 - clean.length % 4) % 4)
        return runCatching { Base64.getDecoder().decode(padded) }.getOrNull()
            ?: runCatching { Base64.getUrlDecoder().decode(padded) }.getOrNull()
    }

    private fun parseH264Sprop(value: String?): List<ByteArray> {
        if (value.isNullOrBlank()) return emptyList()
        return value.split(',').mapNotNull { decodeBase64(it) }.filter { it.isNotEmpty() }
    }

    private fun parseH265Sprop(fmtp: Map<String, String>): List<ByteArray> {
        val result = ArrayList<ByteArray>()
        listOf("sprop-vps", "sprop-sps", "sprop-pps").forEach { key ->
            fmtp[key]?.split(',')?.forEach { item ->
                decodeBase64(item)?.takeIf { it.isNotEmpty() }?.let(result::add)
            }
        }
        return result
    }

    private fun parseAacConfig(fmtp: Map<String, String>): AacRtpConfig? {
        val configHex = fmtp["config"] ?: return null
        val ascBytes = hexToBytes(configHex) ?: return null
        val asc = AscParser.parse(ascBytes) ?: return null
        return AacRtpConfig(
            asc = asc,
            sizeLength = fmtp["sizelength"]?.toIntOrNull()?.coerceIn(1, 32) ?: 13,
            indexLength = fmtp["indexlength"]?.toIntOrNull()?.coerceIn(0, 16) ?: 3,
            indexDeltaLength = fmtp["indexdeltalength"]?.toIntOrNull()?.coerceIn(0, 16) ?: 3,
        )
    }

    private fun hexToBytes(hex: String): ByteArray? {
        val clean = hex.trim()
        if (clean.isEmpty() || clean.length % 2 != 0) return null
        return runCatching {
            ByteArray(clean.length / 2) { index ->
                clean.substring(index * 2, index * 2 + 2).toInt(16).toByte()
            }
        }.getOrNull()
    }

    // ------------------------------------------------------------------ RTP packet + depacketisers

    private class RtpPacket(
        val marker: Boolean,
        val payloadType: Int,
        val timestamp: Long,
        val payload: ByteArray,
    )

    private fun parseRtp(packet: ByteArray): RtpPacket? {
        if (packet.size < 12) return null
        val b0 = packet[0].toInt() and 0xFF
        if ((b0 ushr 6) != 2) return null
        val padding = (b0 and 0x20) != 0
        val extension = (b0 and 0x10) != 0
        val csrcCount = b0 and 0x0F
        val b1 = packet[1].toInt() and 0xFF
        val marker = (b1 and 0x80) != 0
        val payloadType = b1 and 0x7F
        var offset = 12 + csrcCount * 4
        if (extension) {
            if (offset + 4 > packet.size) return null
            val words = ((packet[offset + 2].toInt() and 0xFF) shl 8) or (packet[offset + 3].toInt() and 0xFF)
            offset += 4 + words * 4
        }
        if (offset >= packet.size) return null
        var end = packet.size
        if (padding) {
            val pad = packet[end - 1].toInt() and 0xFF
            end = (end - pad).coerceAtLeast(offset)
        }
        if (end <= offset) return null
        val timestamp = ((packet[4].toLong() and 0xFF) shl 24) or
            ((packet[5].toLong() and 0xFF) shl 16) or
            ((packet[6].toLong() and 0xFF) shl 8) or
            (packet[7].toLong() and 0xFF)
        return RtpPacket(marker, payloadType, timestamp, packet.copyOfRange(offset, end))
    }

    private fun timestamp90(raw: Long, first: Long, clockRate: Int, extraSamples: Long = 0L): Long {
        val delta = ((raw - first) and 0xFFFFFFFFL) + extraSamples.coerceAtLeast(0L)
        return (90_000L + delta * 90_000L / clockRate.coerceAtLeast(1)) and 0x1FFFFFFFFL
    }

    private inner class VideoDepacketizer(
        private val hevc: Boolean,
        initialSets: List<ByteArray>,
        private val clockRate: Int,
        private val emit: (ByteArray, Long) -> Unit,
    ) {
        private val parameterSets = LinkedHashMap<Int, ByteArray>()
        private val au = ByteArrayOutputStream()
        private var auTimestamp: Long? = null
        private var firstTimestamp: Long? = null
        private var auHasIdr = false
        private var fuBuffer: ByteArrayOutputStream? = null

        init {
            initialSets.forEach { nal ->
                if (nal.isNotEmpty()) parameterSets[nalType(nal)] = nal
            }
        }

        private fun nalType(nal: ByteArray): Int =
            if (hevc) ((nal[0].toInt() ushr 1) and 0x3F) else (nal[0].toInt() and 0x1F)

        private fun isParameterSet(type: Int) = if (hevc) type in 32..34 else type == 7 || type == 8
        private fun isIdr(type: Int) = if (hevc) type in 16..21 else type == 5

        private fun appendNal(nal: ByteArray) {
            if (nal.isEmpty()) return
            val type = nalType(nal)
            if (isParameterSet(type)) parameterSets[type] = nal
            if (isIdr(type)) auHasIdr = true
            au.write(0)
            au.write(0)
            au.write(0)
            au.write(1)
            au.write(nal)
        }

        fun onPacket(marker: Boolean, timestamp: Long, payload: ByteArray) {
            if (payload.isEmpty()) return
            val current = auTimestamp
            if (current == null) {
                auTimestamp = timestamp
            } else if (timestamp != current) {
                flush()
                auTimestamp = timestamp
            }
            if (hevc) parseHevc(payload) else parseAvc(payload)
            if (marker) flush()
        }

        private fun parseAvc(payload: ByteArray) {
            val type = payload[0].toInt() and 0x1F
            when (type) {
                in 1..23 -> appendNal(payload)
                24 -> {
                    var pos = 1
                    while (pos + 2 <= payload.size) {
                        val len = ((payload[pos].toInt() and 0xFF) shl 8) or (payload[pos + 1].toInt() and 0xFF)
                        pos += 2
                        if (len <= 0 || pos + len > payload.size) break
                        appendNal(payload.copyOfRange(pos, pos + len))
                        pos += len
                    }
                }
                28 -> {
                    if (payload.size < 3) return
                    val indicator = payload[0].toInt() and 0xFF
                    val header = payload[1].toInt() and 0xFF
                    val start = (header and 0x80) != 0
                    val end = (header and 0x40) != 0
                    if (start) {
                        fuBuffer = ByteArrayOutputStream().apply {
                            write((indicator and 0xE0) or (header and 0x1F))
                            write(payload, 2, payload.size - 2)
                        }
                    } else {
                        val buffer = fuBuffer ?: return
                        buffer.write(payload, 2, payload.size - 2)
                    }
                    if (end) {
                        fuBuffer?.let { appendNal(it.toByteArray()) }
                        fuBuffer = null
                    }
                }
                else -> Unit
            }
        }

        private fun parseHevc(payload: ByteArray) {
            if (payload.size < 2) return
            val type = (payload[0].toInt() ushr 1) and 0x3F
            when (type) {
                in 0..47 -> appendNal(payload)
                48 -> {
                    var pos = 2
                    while (pos + 2 <= payload.size) {
                        val len = ((payload[pos].toInt() and 0xFF) shl 8) or (payload[pos + 1].toInt() and 0xFF)
                        pos += 2
                        if (len <= 0 || pos + len > payload.size) break
                        appendNal(payload.copyOfRange(pos, pos + len))
                        pos += len
                    }
                }
                49 -> {
                    if (payload.size < 4) return
                    val header = payload[2].toInt() and 0xFF
                    val start = (header and 0x80) != 0
                    val end = (header and 0x40) != 0
                    val fuType = header and 0x3F
                    if (start) {
                        val first = ((payload[0].toInt() and 0x81) or (fuType shl 1)).toByte()
                        fuBuffer = ByteArrayOutputStream().apply {
                            write(first.toInt())
                            write(payload[1].toInt())
                            write(payload, 3, payload.size - 3)
                        }
                    } else {
                        val buffer = fuBuffer ?: return
                        buffer.write(payload, 3, payload.size - 3)
                    }
                    if (end) {
                        fuBuffer?.let { appendNal(it.toByteArray()) }
                        fuBuffer = null
                    }
                }
                else -> Unit
            }
        }

        fun flushPending() = flush()

        private fun flush() {
            val timestamp = auTimestamp ?: return
            if (au.size() == 0) return
            val head = ByteArrayOutputStream()
            if (auHasIdr) {
                parameterSets.values.forEach { set ->
                    head.write(0)
                    head.write(0)
                    head.write(0)
                    head.write(1)
                    head.write(set)
                }
            }
            head.write(au.toByteArray())
            val first = firstTimestamp ?: timestamp.also { firstTimestamp = it }
            emit(head.toByteArray(), timestamp90(timestamp, first, clockRate))
            au.reset()
            auHasIdr = false
        }
    }

    private inner class AacDepacketizer(
        private val config: AacRtpConfig,
        private val clockRate: Int,
        private val emit: (ByteArray, Long) -> Unit,
    ) {
        private var firstTimestamp: Long? = null

        fun onPacket(timestamp: Long, payload: ByteArray) {
            if (payload.size < 3) return
            val headerBits = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
            if (headerBits <= 0) return
            val headerBytes = (headerBits + 7) / 8
            if (2 + headerBytes > payload.size) return
            val reader = BitReader(payload, 2, headerBits)
            var pos = 2 + headerBytes
            var consumed = 0
            var auIndex = 0L
            val first = firstTimestamp ?: timestamp.also { firstTimestamp = it }
            while (consumed < headerBits) {
                if (consumed + config.sizeLength > headerBits) break
                val size = reader.read(config.sizeLength) ?: break
                consumed += config.sizeLength
                val skipIndex = minOf(config.indexLength, headerBits - consumed)
                if (skipIndex > 0) {
                    reader.skip(skipIndex)
                    consumed += skipIndex
                }
                val skipDelta = minOf(config.indexDeltaLength, headerBits - consumed)
                if (skipDelta > 0) {
                    reader.skip(skipDelta)
                    consumed += skipDelta
                }
                if (size <= 0) continue
                if (pos + size > payload.size) break
                val au = payload.copyOfRange(pos, pos + size)
                pos += size
                val pts = timestamp90(timestamp, first, clockRate, auIndex * 1024L)
                val frame = adtsFrame(au, config.asc) ?: continue
                emit(frame, pts)
                auIndex++
            }
        }
    }

    private class BitReader(
        private val data: ByteArray,
        private val startOffset: Int,
        private val bitLimit: Int,
    ) {
        private var bit = 0

        fun read(count: Int): Int? {
            if (count <= 0) return 0
            if (bit + count > bitLimit) return null
            var value = 0
            repeat(count) {
                val byteIndex = startOffset + (bit ushr 3)
                val bitIndex = 7 - (bit and 7)
                if (byteIndex >= data.size) return null
                value = (value shl 1) or ((data[byteIndex].toInt() ushr bitIndex) and 1)
                bit++
            }
            return value
        }

        fun skip(count: Int) {
            if (count > 0) bit = minOf(bit + count, bitLimit)
        }
    }

    private fun adtsFrame(payload: ByteArray, config: AudioSpecificConfig): ByteArray? {
        val frameLength = 7 + payload.size
        if (frameLength > 0x1FFF) return null
        val profile = (config.audioObjectType - 1).coerceIn(0, 3)
        val frequencyIndex = config.sampleRateIndex.takeIf { it in 0..12 }
            ?: AscParser.sampleRateIndex(config.sampleRate)
        val channelConfig = config.channelConfig.coerceIn(0, 7)
        val frame = ByteArray(frameLength)
        frame[0] = 0xFF.toByte()
        frame[1] = 0xF1.toByte()
        frame[2] = (((profile and 0x03) shl 6) or ((frequencyIndex and 0x0F) shl 2) or ((channelConfig ushr 2) and 0x01)).toByte()
        frame[3] = (((channelConfig and 0x03) shl 6) or ((frameLength ushr 11) and 0x03)).toByte()
        frame[4] = ((frameLength ushr 3) and 0xFF).toByte()
        frame[5] = (((frameLength and 0x07) shl 5) or 0x1F).toByte()
        frame[6] = 0xFC.toByte()
        System.arraycopy(payload, 0, frame, 7, payload.size)
        return frame
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 10_000
        const val READ_TIMEOUT_MS = 3_000
        const val KEEPALIVE_INTERVAL_MS = 20_000L
    }
}
