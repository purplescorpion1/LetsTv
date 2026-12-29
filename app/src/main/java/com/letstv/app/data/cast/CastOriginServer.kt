package com.letstv.app.data.cast

import com.letstv.app.data.player.ClearKey
import com.letstv.app.data.player.HlsAttributes
import com.letstv.app.data.player.SampleAesKeyMaterial
import com.letstv.app.data.player.SampleAesKeys
import com.letstv.app.data.player.SampleAesSession
import com.letstv.app.data.recording.HlsRecorder
import com.letstv.app.data.recording.RecordingOutput
import com.letstv.app.data.recording.SmoothStreamingRecorder
import java.io.BufferedOutputStream
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * The phone's own media origin for a cast session.
 *
 * The receiver pulls every playlist and every segment from this server instead of from the
 * broadcaster. That buys three things the receiver cannot do for itself:
 *
 *  - the request headers the channel declares (referer, origin, user agent, cookies) travel with
 *    every fetch, because the phone makes the fetch;
 *  - a DASH stream is republished as HLS with explicit segment URLs, so the receiver never has to
 *    resolve a live segment window itself - the failure that killed BBC One and Channel 4;
 *  - segment bytes are cached, so a segment the broadcaster has already dropped is still served
 *    to a receiver that asks for it a second late.
 *
 * The server binds a LAN address so the receiver can reach it, and every resource is addressed by
 * an opaque id: the receiver never learns a broadcaster URL, and the server never proxies an
 * address it did not issue itself.
 */
class CastOriginServer(
    private val client: OkHttpClient,
    private val log: (String) -> Unit,
) {

    /**
     * A source the origin may fetch on the receiver's behalf. Manifest requests and media
     * requests carry different header bags, exactly as the local player sends them: a playlist
     * may need a referer that its segments must not repeat.
     */
    data class Source(
        val url: String,
        val manifestHeaders: Map<String, String>,
        val segmentHeaders: Map<String, String>,
        /** The ClearKey pairs the channel declares. The receiver cannot use them; the phone can. */
        val clearKeys: List<ClearKey> = emptyList(),
        /** Fixed key IV for MPEG-TS/ADTS HLS `SAMPLE-AES` streams (`kid:key:iv` or `key||iv`). */
        val sampleAesKiv: ByteArray? = null,
    ) {
        override fun equals(other: Any?): Boolean =
            other is Source && url == other.url &&
                manifestHeaders == other.manifestHeaders &&
                segmentHeaders == other.segmentHeaders &&
                clearKeys == other.clearKeys &&
                (sampleAesKiv?.contentEquals(other.sampleAesKiv) ?: (other.sampleAesKiv == null))

        override fun hashCode(): Int {
            var result = url.hashCode()
            result = 31 * result + manifestHeaders.hashCode()
            result = 31 * result + segmentHeaders.hashCode()
            result = 31 * result + clearKeys.hashCode()
            result = 31 * result + (sampleAesKiv?.contentHashCode() ?: 0)
            return result
        }
    }

    data class SampleAesSegment(val key: ByteArray, val iv: ByteArray) {
        override fun equals(other: Any?): Boolean =
            other is SampleAesSegment && key.contentEquals(other.key) && iv.contentEquals(other.iv)

        override fun hashCode(): Int = 31 * key.contentHashCode() + iv.contentHashCode()
    }

    /** What a registered byte resource holds. */
    enum class BlobKind {
        /** A media segment: its samples may have to be decrypted. */
        MEDIA,

        /** An init segment: its protection boxes have to be taken out. */
        INIT,
    }

    private data class BlobTarget(
        val source: Source,
        /** The decode time the segment must carry, in the media timescale of its track. */
        val decodeTime: Long?,
        val kind: BlobKind,
        /** The protection the samples carry, when they carry any. */
        val protection: CencDecryptor.Protection?,
        /** Per-segment key/IV when decrypting HLS `SAMPLE-AES` TS or ADTS media. */
        val sampleAes: SampleAesSegment? = null,
        /** Overrides the upstream Content-Type for DLNA progressive relays. */
        val contentTypeOverride: String? = null,
    )

    private val dashSources = IdRegistry<Source>(64)
    private val hlsSources = IdRegistry<Source>(256)
    private val tsSessions = ConcurrentHashMap<String, TsStreamSession>()
    private val muxedSessions = ConcurrentHashMap<String, MuxedHlsSession>()
    private val dlnaRelays = IdRegistry<DlnaRelaySpec>(32)
    private val dlnaRelayStates = ConcurrentHashMap<String, DlnaRelayState>()
    private val blobs = IdRegistry<BlobTarget>(32_768)
    private val blobCache = ByteCache<CastOriginCachedResponse>(maxBytes = 96L * 1024 * 1024)
    private val manifestCache = TimedCache<String, FetchedManifest>(ttlMs = 1_500L)
    private val timescaleCache = ConcurrentHashMap<String, Long>()
    private val protectionCache = ConcurrentHashMap<String, CencDecryptor.Protection>()
    private val sampleAesKeyCache = ByteCache<ByteArray>(maxBytes = 512L * 1024L)
    private val dashOrigins = ConcurrentHashMap<String, Long>()
    private val dashSequences = ConcurrentHashMap<String, SequenceTracker>()
    private val running = AtomicBoolean(false)
    private val workers = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "lets-tv-cast-origin").apply { isDaemon = true }
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    var port: Int = 0
        private set

    /** Starts the server on the given bind address. Returns false when the port cannot be taken. */
    fun start(bindAddress: InetAddress): Boolean {
        if (running.get()) return true
        val socket = try {
            ServerSocket(0, 64, bindAddress)
        } catch (failure: Exception) {
            log("origin: bind failed (${failure.message})")
            return false
        }
        serverSocket = socket
        port = socket.localPort
        running.set(true)
        workers.execute {
            while (running.get()) {
                val clientSocket = try {
                    socket.accept()
                } catch (_: Exception) {
                    if (running.get()) continue else break
                }
                workers.execute { serve(clientSocket) }
            }
        }
        log("origin: listening on ${bindAddress.hostAddress}:$port")
        return true
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        workers.shutdownNow()
        blobCache.clear()
        manifestCache.clear()
        timescaleCache.clear()
        protectionCache.clear()
        sampleAesKeyCache.clear()
        dashOrigins.clear()
        dashSequences.clear()
        dlnaRelays.clear()
        dlnaRelayStates.clear()
        tsSessions.values.forEach { it.close() }
        tsSessions.clear()
        muxedSessions.values.forEach { it.close() }
        muxedSessions.clear()
    }

    /** Registers a DLNA progressive-TS relay and returns the id the renderer addresses it by. */
    internal fun registerDlnaRelay(spec: DlnaRelaySpec): String = newId().also {
        dlnaRelays[it] = spec
        dlnaRelayStates[it] = DlnaRelayState()
    }

    /**
     * Whether a DLNA relay aborted with no active replacement connection remaining. Renderers
     * such as Samsung TVs open a short probe GET (`Broken pipe`) right before opening their
     * actual playback GET, so an active connection or recent close within the grace window is
     * never reported as a relay failure.
     */
    internal fun isDlnaRelayFailed(id: String): Boolean =
        dlnaRelayStates[id]?.isFailed() == true

    /** Registers a DASH manifest and returns the id the receiver addresses it by. */
    fun registerDash(source: Source): String = newId().also { dashSources[it] = source }

    /** Registers an HLS playlist and returns the id the receiver addresses it by. */
    fun registerHls(source: Source): String = newId().also { hlsSources[it] = source }

    /**
     * Registers a continuous MPEG-TS source and returns the id the receiver addresses it by.
     * Any older active TS/muxed reader is closed immediately so single-connection portals never collide.
     */
    fun registerTs(source: Source): String {
        closeAllTsSessions()
        val id = newId()
        tsSessions[id] = TsStreamSession(id, source, client, log)
        return id
    }

    /**
     * Registers a unified muxed MPEG-TS HLS session backed by the app's remuxers and returns its id.
     */
    fun registerMuxed(kind: CastOriginKind, source: Source): String {
        closeAllTsSessions()
        val id = newId()
        muxedSessions[id] = MuxedHlsSession(id, kind, source, client, log)
        return id
    }

    internal fun tsSession(id: String): TsStreamSession? = tsSessions[id]

    fun closeAllTsSessions() {
        tsSessions.values.forEach { it.close() }
        tsSessions.clear()
        muxedSessions.values.forEach { it.close() }
        muxedSessions.clear()
    }

    /**
     * Registers a byte resource. [decodeTime] is the base media decode time the segment has to
     * carry once it is republished, which is what keeps a segment in step with the playlist that
     * points at it.
     */
    fun registerBlob(
        url: String,
        headers: Map<String, String>,
        decodeTime: Long? = null,
        kind: BlobKind = BlobKind.MEDIA,
        protection: CencDecryptor.Protection? = null,
        clearKeys: List<ClearKey> = emptyList(),
        sampleAes: SampleAesSegment? = null,
        contentTypeOverride: String? = null,
    ): String = newId().also {
        blobs[it] = BlobTarget(
            Source(url, emptyMap(), headers, clearKeys),
            decodeTime,
            kind,
            protection,
            sampleAes,
            contentTypeOverride,
        )
    }

    private fun newId(): String = java.util.UUID.randomUUID().toString().replace("-", "")

    // ------------------------------------------------------------------ routing

    private fun serve(socket: Socket) {
        try {
            socket.soTimeout = 30_000
            val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) {
                respond(socket, 400, "text/plain", "bad request".toByteArray())
                return
            }
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore('?')
            val headers = HashMap<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val separator = line.indexOf(':')
                if (separator > 0) {
                    headers[line.substring(0, separator).trim().lowercase()] =
                        line.substring(separator + 1).trim()
                }
            }
            if (method == "OPTIONS") {
                respondPreflight(socket, headers)
                return
            }
            if (method != "GET" && method != "HEAD") {
                respond(socket, 405, "text/plain", "method not allowed".toByteArray(), headers)
                return
            }
            route(socket, method, path, headers)
        } catch (_: SocketTimeoutException) {
            // A receiver that walked away mid-request leaves nothing to report.
        } catch (_: Exception) {
            // Connection-level failures are the receiver's business, not the origin's.
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun route(
        socket: Socket,
        method: String,
        path: String,
        headers: Map<String, String>,
    ) {
        val segments = path.trim('/').split('/').filter { it.isNotEmpty() }
        val headOnly = method == "HEAD"
        when {
            segments.size >= 2 && segments[0] == "blob" ->
                serveBlob(socket, segments[1].substringBefore('.'), headers, headOnly)
            segments.size >= 2 && segments[0] == "dash" ->
                serveDash(socket, segments, headers, headOnly)
            segments.size >= 2 && segments[0] == "hls" ->
                serveHls(socket, segments[1].substringBefore('.'), headers, headOnly)
            segments.size >= 2 && segments[0] == "ts" ->
                serveTs(socket, segments, headers, headOnly)
            segments.size >= 2 && segments[0] == "mux" ->
                serveMux(socket, segments, headers, headOnly)
            segments.size >= 3 && segments[0] == "dlna" && segments[1] == "ts" ->
                serveDlnaRelay(socket, segments[2].substringBefore('.'), headers, headOnly)
            else -> {
                log("origin: $method $path -> 404")
                respond(socket, 404, "text/plain", "unknown resource".toByteArray(), headers, headOnly = headOnly)
            }
        }
    }

    private fun serveBlob(
        socket: Socket,
        id: String,
        headers: Map<String, String>,
        headOnly: Boolean,
    ) {
        val target = blobs[id] ?: run {
            log("origin: blob $id -> 404 (expired or unknown)")
            return respond(
                socket,
                404,
                "text/plain",
                "unknown resource".toByteArray(),
                headers,
                headOnly = headOnly,
            )
        }
        val range = headers["range"]
        val transformsBytes = (target.kind == BlobKind.INIT && target.source.clearKeys.isNotEmpty()) ||
            target.protection != null ||
            target.sampleAes != null ||
            target.decodeTime != null
        val upstreamRange = if (transformsBytes) null else range
        val cacheKey = target.source.url + "|" + (upstreamRange ?: "") + "|" +
            (target.contentTypeOverride ?: "")
        val cached = blobCache.get(cacheKey)
        if (cached != null) {
            val transformed = applyDecodeTime(cached.body, target)
            respondPossiblyRanged(
                socket = socket,
                status = cached.status,
                contentType = cached.contentType,
                body = transformed,
                requestHeaders = headers,
                upstreamContentRange = cached.contentRange,
                requestedRange = if (transformsBytes) range else null,
                headOnly = headOnly,
            )
            return
        }
        val request = Request.Builder().url(target.source.url).apply {
            target.source.segmentHeaders.forEach { (name, value) ->
                if (name.isNotBlank() && value.isNotBlank()) runCatching { header(name, value) }
            }
            if (!upstreamRange.isNullOrBlank()) header("Range", upstreamRange)
        }.get().build()
        try {
            executeWithSingleRetry(request).use { response ->
                val rawContentType = target.contentTypeOverride ?: response.header("Content-Type")
                val contentRange = response.header("Content-Range")
                val upstreamLength = response.body?.contentLength() ?: -1L
                if (headOnly && !transformsBytes) {
                    val headType = rawContentType ?: "application/octet-stream"
                    respondStreamHeaders(
                        socket = socket,
                        status = response.code,
                        contentType = headType,
                        contentLength = upstreamLength.takeIf { it >= 0L },
                        contentRange = contentRange,
                        requestHeaders = headers,
                    )
                    return
                }
                val canStreamRaw = !transformsBytes && !headOnly &&
                    response.isSuccessful &&
                    (upstreamLength < 0L || upstreamLength > MAX_CACHED_BLOB)
                if (canStreamRaw) {
                    streamRawResponse(
                        socket = socket,
                        id = id,
                        status = response.code,
                        rawContentType = rawContentType,
                        contentLength = upstreamLength.takeIf { it >= 0L },
                        contentRange = contentRange,
                        requestHeaders = headers,
                        body = response.body,
                    )
                    return
                }
                val body = response.body?.bytes() ?: ByteArray(0)
                val contentType = resolveBlobContentType(rawContentType, body, response.isSuccessful)
                if (response.isSuccessful && body.size <= MAX_CACHED_BLOB) {
                    blobCache.put(
                        cacheKey,
                        CastOriginCachedResponse(response.code, contentType, contentRange, body),
                    )
                }
                if (!response.isSuccessful) {
                    log("origin: blob $id -> ${response.code} upstream for ${target.source.url}")
                }
                val transformed = if (response.isSuccessful) applyDecodeTime(body, target) else body
                respondPossiblyRanged(
                    socket = socket,
                    status = response.code,
                    contentType = contentType,
                    body = transformed,
                    requestHeaders = headers,
                    upstreamContentRange = contentRange,
                    requestedRange = if (transformsBytes && response.isSuccessful) range else null,
                    headOnly = headOnly,
                )
            }
        } catch (failure: Exception) {
            log("origin: blob fetch failed (${failure.message})")
            respond(socket, 502, "text/plain", "upstream failed".toByteArray(), headers, headOnly = headOnly)
        }
    }

    private fun executeWithSingleRetry(request: Request): okhttp3.Response {
        return try {
            client.newCall(request).execute()
        } catch (first: java.io.IOException) {
            log("origin: retrying transient upstream error (${first.message})")
            client.newCall(request).execute()
        }
    }

    private fun streamRawResponse(
        socket: Socket,
        id: String,
        status: Int,
        rawContentType: String?,
        contentLength: Long?,
        contentRange: String?,
        requestHeaders: Map<String, String>,
        body: okhttp3.ResponseBody?,
    ) {
        val input = body?.byteStream()
        var prefix = ByteArray(0)
        var prefixLen = 0
        if (input != null && isGenericContentType(rawContentType)) {
            val probe = ByteArray(1024)
            while (prefixLen < probe.size) {
                val read = input.read(probe, prefixLen, probe.size - prefixLen)
                if (read <= 0) break
                prefixLen += read
            }
            if (prefixLen > 0) prefix = probe.copyOf(prefixLen)
        }
        val contentType = resolveBlobContentType(rawContentType, prefix, isSuccess = true)
        log("origin: blob $id -> $status $contentType (streamed)")
        val allowHeaders = requestHeaders["access-control-request-headers"]
            ?.takeIf { it.isNotBlank() }
            ?: DEFAULT_CORS_ALLOW_HEADERS
        val head = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            if (contentLength != null) append("Content-Length: ").append(contentLength).append("\r\n")
            append("Accept-Ranges: bytes\r\n")
            if (contentRange != null) append("Content-Range: ").append(contentRange).append("\r\n")
            appendCorsHeaders(this, allowHeaders)
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        BufferedOutputStream(socket.getOutputStream()).use { out ->
            out.write(head.toByteArray(Charsets.ISO_8859_1))
            if (prefixLen > 0) out.write(prefix, 0, prefixLen)
            out.flush()
            if (input == null) return
            val buffer = ByteArray(16_384)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                out.write(buffer, 0, read)
            }
            out.flush()
        }
    }

    private fun isGenericContentType(raw: String?): Boolean {
        val mime = raw?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        return mime.isEmpty() ||
            mime == "application/octet-stream" ||
            mime == "binary/octet-stream" ||
            mime == "application/binary" ||
            mime == "text/plain"
    }

    private fun resolveBlobContentType(raw: String?, bytes: ByteArray, isSuccess: Boolean): String {
        if (!isSuccess) return raw ?: "application/octet-stream"
        if (!isGenericContentType(raw)) return raw!!
        return detectProgressiveCastContentType(raw, bytes) ?: raw ?: "application/octet-stream"
    }

    private fun respondStreamHeaders(
        socket: Socket,
        status: Int,
        contentType: String,
        contentLength: Long?,
        contentRange: String?,
        requestHeaders: Map<String, String>,
    ) {
        val allowHeaders = requestHeaders["access-control-request-headers"]
            ?.takeIf { it.isNotBlank() }
            ?: DEFAULT_CORS_ALLOW_HEADERS
        val head = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            if (contentLength != null) append("Content-Length: ").append(contentLength).append("\r\n")
            append("Accept-Ranges: bytes\r\n")
            if (contentRange != null) append("Content-Range: ").append(contentRange).append("\r\n")
            appendCorsHeaders(this, allowHeaders)
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        BufferedOutputStream(socket.getOutputStream()).use { out ->
            out.write(head.toByteArray(Charsets.ISO_8859_1))
            out.flush()
        }
    }

    private fun respondPossiblyRanged(
        socket: Socket,
        status: Int,
        contentType: String,
        body: ByteArray,
        requestHeaders: Map<String, String>,
        upstreamContentRange: String?,
        requestedRange: String?,
        headOnly: Boolean,
    ) {
        if (requestedRange != null && status == 200) {
            val slice = parseByteRange(requestedRange, body.size)
            if (slice != null) {
                val (start, endInclusive) = slice
                val sliced = body.copyOfRange(start, endInclusive + 1)
                respond(
                    socket = socket,
                    status = 206,
                    contentType = contentType,
                    body = sliced,
                    requestHeaders = requestHeaders,
                    contentRange = "bytes $start-$endInclusive/${body.size}",
                    headOnly = headOnly,
                )
                return
            }
        }
        respond(socket, status, contentType, body, requestHeaders, upstreamContentRange, headOnly)
    }

    private fun parseByteRange(header: String, totalLength: Int): Pair<Int, Int>? {
        if (totalLength <= 0) return null
        val spec = header.trim().lowercase().removePrefix("bytes=").substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val startStr = spec.substring(0, dash).trim()
        val endStr = spec.substring(dash + 1).trim()
        val start: Int
        val end: Int
        if (startStr.isEmpty()) {
            val suffix = endStr.toIntOrNull() ?: return null
            if (suffix <= 0) return null
            start = (totalLength - suffix).coerceAtLeast(0)
            end = totalLength - 1
        } else {
            start = startStr.toIntOrNull() ?: return null
            end = (endStr.toIntOrNull() ?: (totalLength - 1)).coerceAtMost(totalLength - 1)
        }
        if (start < 0 || start > end || start >= totalLength) return null
        return start to end
    }

    /**
     * Puts the segment on the playlist's own timeline, and takes the protection off it when the
     * channel's key is available.
     *
     * The broadcaster's segments carry the broadcaster's absolute media time; the republished
     * playlist starts at zero. The receiver's player reads the timestamp out of the segment and
     * checks it against the playlist, so the two have to agree.
     */
    private fun applyDecodeTime(body: ByteArray, target: BlobTarget): ByteArray {
        val cleared = when {
            target.kind == BlobKind.INIT && target.source.clearKeys.isNotEmpty() ->
                CencDecryptor.decryptInit(body) ?: body
            target.kind == BlobKind.MEDIA && target.protection != null ->
                CencDecryptor.decryptSegment(body, target.protection) ?: body
            target.kind == BlobKind.MEDIA && target.sampleAes != null ->
                SampleAesSession.decryptSegment(body, target.sampleAes.key, target.sampleAes.iv)
            else -> body
        }
        val decodeTime = target.decodeTime
        val reTimed = if (decodeTime != null) {
            Mp4MediaTime.setDecodeTime(cleared, decodeTime) ?: cleared
        } else {
            cleared
        }
        return if (target.kind == BlobKind.MEDIA && (target.protection != null || decodeTime != null)) {
            Mp4MediaTime.stripDashIndexBoxes(reTimed)
        } else {
            reTimed
        }
    }

    private fun serveDash(
        socket: Socket,
        segments: List<String>,
        requestHeaders: Map<String, String>,
        headOnly: Boolean,
    ) {
        val id = segments[1].substringBefore('.')
        val source = dashSources[id] ?: return respond(
            socket,
            404,
            "text/plain",
            "unknown resource".toByteArray(),
            requestHeaders,
            headOnly = headOnly,
        )
        val fetched = fetchManifest(source) ?: return respond(
            socket,
            502,
            "text/plain",
            "manifest fetch failed".toByteArray(),
            requestHeaders,
            headOnly = headOnly,
        )
        val manifest = DashManifestParser.parse(fetched.body, fetched.finalUrl) ?: return respond(
            socket,
            502,
            "text/plain",
            "manifest parse failed".toByteArray(),
            requestHeaders,
            headOnly = headOnly,
        )
        val videos = DashPlanner.selectCastVideos(manifest)
        val defaultVideo = videos.firstOrNull()
        val audio = DashPlanner.selectAudio(manifest)
        val rawRendition = segments.getOrNull(2)?.substringBefore('.')
        val rendition = if (segments.size == 3 && rawRendition == "master") null else rawRendition
        val requestedVideo = if (rendition == "v") {
            val requestedId = segments.getOrNull(3)
                ?.removeSuffix(".m3u8")
                ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
            if (requestedId != null) {
                manifest.videoRepresentations.firstOrNull { it.id == requestedId } ?: defaultVideo
            } else {
                defaultVideo
            }
        } else {
            defaultVideo
        }
        val window = DashPlanner.commonWindow(
            manifest,
            listOfNotNull(requestedVideo, audio),
            System.currentTimeMillis(),
        )
        // Both renditions are published on one timeline: the origin is anchored once on the first
        // poll (including periodStartMs so multi-period transitions keep monotonic decode times).
        val videoSegments = window?.let { value ->
            requestedVideo?.let { DashPlanner.covering(manifest, it, value) }.orEmpty()
        }.orEmpty()
        val audioSegments = window?.let { value ->
            audio?.let { DashPlanner.covering(manifest, it, value) }.orEmpty()
        }.orEmpty()
        val candidateOrigin = manifest.periodStartMs + (listOfNotNull(
            videoSegments.firstOrNull()?.startTimeMs,
            audioSegments.firstOrNull()?.startTimeMs,
        ).minOrNull() ?: window?.startMs ?: 0L)
        val origin = dashOrigins.putIfAbsent(id, candidateOrigin) ?: candidateOrigin
        val body = when (rendition) {
            null -> buildMaster(
                id = id,
                videos = if (videoSegments.isNotEmpty()) videos else emptyList(),
                audio = if (audioSegments.isNotEmpty()) audio else null,
            )
            "v" -> buildMediaPlaylist(id, "v", manifest, source, requestedVideo, videoSegments, origin)
            "a" -> buildMediaPlaylist(id, "a", manifest, source, audio, audioSegments, origin)
            else -> null
        }
        if (body == null) {
            log("origin: dash $id/${rendition ?: "master"} -> 404 (no playable rendition)")
            respond(socket, 404, "text/plain", "no playable rendition".toByteArray(), requestHeaders, headOnly = headOnly)
            return
        }
        log("origin: dash $id/${rendition ?: "master"} -> 200")
        respond(socket, 200, "application/vnd.apple.mpegurl", body.toByteArray(), requestHeaders, headOnly = headOnly)
    }

    private fun buildMaster(
        id: String,
        videos: List<DashRepresentation>,
        audio: DashRepresentation?,
    ): String? {
        if (videos.isEmpty() && audio == null) return null
        val builder = StringBuilder()
        builder.append("#EXTM3U\n")
        builder.append("#EXT-X-VERSION:7\n")
        if (audio != null) {
            builder.append(
                "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a1\"," +
                    "NAME=\"${audio.language ?: "Audio"}\"," +
                    (audio.language?.let { "LANGUAGE=\"$it\"," } ?: "") +
                    "DEFAULT=YES,AUTOSELECT=YES," +
                    "URI=\"/dash/$id/a.m3u8\"\n",
            )
        }
        if (videos.isEmpty()) {
            val bandwidth = audio?.bandwidth ?: 0L
            val codecs = audio?.codecs.orEmpty()
            builder.append("#EXT-X-STREAM-INF:BANDWIDTH=$bandwidth,AUDIO=\"a1\"")
            if (codecs.isNotBlank()) builder.append(",CODECS=\"$codecs\"")
            builder.append('\n').append("/dash/$id/a.m3u8\n")
            return builder.toString()
        }
        videos.forEachIndexed { index, video ->
            val bandwidth = video.bandwidth + (audio?.bandwidth ?: 0L)
            val resolution = "${video.width ?: 0}x${video.height ?: 0}"
            val codecs = listOfNotNull(video.codecs, audio?.codecs).joinToString(",")
            builder.append("#EXT-X-STREAM-INF:BANDWIDTH=$bandwidth")
            if (audio != null) builder.append(",AUDIO=\"a1\"")
            if (!resolution.startsWith("0x")) builder.append(",RESOLUTION=$resolution")
            if (codecs.isNotBlank()) builder.append(",CODECS=\"$codecs\"")
            builder.append('\n')
            if (index == 0) {
                builder.append("/dash/$id/v.m3u8\n")
            } else {
                val encodedId = URLEncoder.encode(video.id, "UTF-8")
                builder.append("/dash/$id/v/$encodedId.m3u8\n")
            }
        }
        return builder.toString()
    }

    /**
     * The media playlist of one rendition: the segments that cover the shared window, with the
     * decode time each segment has to carry so the receiver's timeline and the playlist agree.
     */
    private fun buildMediaPlaylist(
        dashId: String,
        rendition: String,
        manifest: DashManifest,
        source: Source,
        representation: DashRepresentation?,
        segments: List<PlannedSegment>,
        originMs: Long,
    ): String? {
        if (representation == null) return null
        val template = representation.template ?: return null
        if (segments.isEmpty()) return null

        val effectiveBase = representation.baseUrl.ifBlank { manifest.baseUrl }
        val initUrl = DashPlanner.expandInitializationUrl(effectiveBase, representation, template)
        val timescale = initUrl?.let { mediaTimescale(it, source.segmentHeaders) }
        val scheme = CencDecryptor.Scheme.from(manifest.drm.mp4Scheme)
        val protection = initUrl?.let { mediaProtection(it, source, scheme) }

        val sequences = if (representation.timeline.isNotEmpty()) {
            val tracker = dashSequences.computeIfAbsent("$dashId:$rendition") { SequenceTracker() }
            tracker.assign(segments, manifest.periodStartMs)
        } else {
            segments.map { it.sequence }
        }

        val builder = StringBuilder()
        builder.append("#EXTM3U\n")
        builder.append("#EXT-X-VERSION:7\n")
        if (!manifest.dynamic) {
            builder.append("#EXT-X-PLAYLIST-TYPE:VOD\n")
        }
        val target = segments.maxOf { it.durationMs }.coerceAtLeast(1L)
        builder.append("#EXT-X-TARGETDURATION:").append((target + 999) / 1000).append('\n')
        builder.append("#EXT-X-MEDIA-SEQUENCE:").append(sequences.first()).append('\n')
        if (initUrl != null) {
            val initId = registerBlob(
                url = initUrl,
                headers = source.segmentHeaders,
                kind = BlobKind.INIT,
                clearKeys = source.clearKeys,
            )
            builder.append("#EXT-X-MAP:URI=\"/blob/$initId.mp4\"\n")
        }
        segments.forEach { segment ->
            val offsetMs = ((manifest.periodStartMs + segment.startTimeMs) - originMs).coerceAtLeast(0L)
            val decodeTime = timescale?.let { offsetMs * it / 1000L }
            val segmentId = registerBlob(
                url = segment.url,
                headers = source.segmentHeaders,
                decodeTime = decodeTime,
                protection = protection,
            )
            val seconds = segment.durationMs / 1000.0
            builder.append("#EXTINF:").append(String.format(java.util.Locale.US, "%.3f", seconds)).append(",\n")
            builder.append("/blob/").append(segmentId).append(".m4s\n")
        }
        if (!manifest.dynamic) {
            builder.append("#EXT-X-ENDLIST\n")
        }
        return builder.toString()
    }

    /**
     * The media timescale of a track, read from its init segment.
     *
     * The manifest's own timescale counts segment boundaries; the samples inside the fragments
     * run on the track's timescale, and the two differ on live feeds. A timestamp only means
     * anything in the timescale the samples use, so the init segment is the authority.
     */
    private fun mediaTimescale(initUrl: String, headers: Map<String, String>): Long? {
        timescaleCache[initUrl]?.let { return it }
        val bytes = fetchBytes(initUrl, headers) ?: return null
        val timescale = Mp4MediaTime.mediaTimescale(bytes) ?: return null
        timescaleCache[initUrl] = timescale
        return timescale
    }

    /** The protection the track's samples carry, when the channel declares a key for them. */
    private fun mediaProtection(
        initUrl: String,
        source: Source,
        scheme: CencDecryptor.Scheme,
    ): CencDecryptor.Protection? {
        if (source.clearKeys.isEmpty()) return null
        val cacheKey = "$initUrl|${scheme.name}"
        protectionCache[cacheKey]?.let { return it }
        val bytes = fetchBytes(initUrl, source.segmentHeaders) ?: return null
        return CencDecryptor.protection(bytes, source.clearKeys, scheme)?.also {
            protectionCache[cacheKey] = it
        }
    }

    private fun serveHls(
        socket: Socket,
        id: String,
        requestHeaders: Map<String, String>,
        headOnly: Boolean,
    ) {
        val source = hlsSources[id] ?: run {
            log("origin: hls $id -> 404")
            return respond(
                socket,
                404,
                "text/plain",
                "unknown resource".toByteArray(),
                requestHeaders,
                headOnly = headOnly,
            )
        }
        val fetched = fetchManifest(source) ?: run {
            log("origin: hls $id -> 502 (fetch failed)")
            return respond(
                socket,
                502,
                "text/plain",
                "playlist fetch failed".toByteArray(),
                requestHeaders,
                headOnly = headOnly,
            )
        }
        val mapUrl = HlsPlaylistRewriter.firstMapUri(fetched.body, fetched.finalUrl)
        val protection = if (source.clearKeys.isNotEmpty() && mapUrl != null) {
            mediaProtection(mapUrl, source, CencDecryptor.Scheme.CENC)
        } else {
            null
        }
        val hasMap = mapUrl != null
        val sampleAesMaterial = if (source.clearKeys.isNotEmpty() || source.sampleAesKiv != null) {
            SampleAesKeyMaterial(source.clearKeys, source.sampleAesKiv)
        } else {
            null
        }
        val rewritten = HlsPlaylistRewriter.rewrite(
            playlist = fetched.body,
            baseUrl = fetched.finalUrl,
            stripSampleAesKeys = protection != null,
            stripSessionSampleAes = sampleAesMaterial != null,
            resolveSampleAesKey = { attrs, baseUrl ->
                resolveHlsSampleAesKey(attrs, baseUrl, source.manifestHeaders, sampleAesMaterial)
            },
        ) { uri, isInit, isPlaylist, isSegment, sampleAes ->
            if (isPlaylist || isPlaylistUri(uri)) {
                "/hls/" + registerHls(
                    CastOriginServer.Source(
                        uri,
                        source.manifestHeaders,
                        source.segmentHeaders,
                        source.clearKeys,
                        source.sampleAesKiv,
                    ),
                ) + ".m3u8"
            } else {
                val blobId = registerBlob(
                    url = uri,
                    headers = source.segmentHeaders,
                    kind = if (isInit) BlobKind.INIT else BlobKind.MEDIA,
                    protection = if (isInit) null else protection,
                    clearKeys = source.clearKeys,
                    sampleAes = if (isInit || protection != null) null else sampleAes,
                )
                val suffix = when {
                    isInit -> ".mp4"
                    isSegment -> hlsSegmentSuffix(uri, preferMp4 = hasMap || protection != null)
                    else -> ""
                }
                "/blob/$blobId$suffix"
            }
        }
        log("origin: hls $id -> 200")
        respond(socket, 200, "application/vnd.apple.mpegurl", rewritten.toByteArray(), requestHeaders, headOnly = headOnly)
    }

    private fun hlsSegmentSuffix(uri: String, preferMp4: Boolean): String {
        val path = uri.substringBefore('?').substringBefore('#').lowercase()
        for (ext in SEGMENT_SUFFIXES) {
            if (path.endsWith(ext)) return ext
        }
        return if (preferMp4) ".m4s" else ".ts"
    }

    private fun resolveHlsSampleAesKey(
        attrs: Map<String, String>,
        baseUrl: String,
        manifestHeaders: Map<String, String>,
        material: SampleAesKeyMaterial?,
    ): CastOriginServer.SampleAesSegment? {
        val method = attrs["METHOD"]?.trim()?.uppercase().orEmpty()
        if (!method.equals("SAMPLE-AES", ignoreCase = true)) return null
        val keyFormat = attrs["KEYFORMAT"]
        val uri = attrs["URI"]?.trim().orEmpty()
        val ivText = attrs["IV"]?.trim()?.takeIf { it.isNotBlank() }
        val explicitIv = if (ivText != null) {
            SampleAesKeys.parseIv(ivText) ?: return null
        } else {
            null
        }
        val fairPlay = SampleAesKeys.isFairPlayKeyFormat(keyFormat, uri)
        val key: ByteArray = if (!fairPlay && uri.isNotEmpty() && !uri.startsWith("skd:", ignoreCase = true)) {
            if (uri.startsWith("data:", ignoreCase = true)) {
                SampleAesKeys.decodeDataUri(uri)?.let(SampleAesSession::normalizeKeyBytes) ?: return null
            } else {
                val resolved = DashPlanner.resolveUrl(baseUrl, uri) ?: return null
                sampleAesKeyCache.get(resolved) ?: run {
                    val raw = fetchBytes(resolved, manifestHeaders) ?: return null
                    val normalized = SampleAesSession.normalizeKeyBytes(raw) ?: return null
                    sampleAesKeyCache.put(resolved, normalized)
                    normalized
                }
            }
        } else {
            material?.resolveKey(uri)?.key ?: return null
        }
        if (key.size != 16) return null
        val iv = explicitIv ?: material?.kiv ?: ByteArray(0)
        return SampleAesSegment(key, iv)
    }

    private fun serveTs(
        socket: Socket,
        segments: List<String>,
        requestHeaders: Map<String, String>,
        headOnly: Boolean,
    ) {
        val id = segments[1].substringBefore('.')
        val session = tsSessions[id]
        serveWindowedHls(
            kindLabel = "ts",
            id = id,
            segments = segments,
            requestHeaders = requestHeaders,
            headOnly = headOnly,
            socket = socket,
            playlistProvider = { session?.playlist() },
            segmentProvider = { seq -> session?.segment(seq) },
            knownSession = session != null,
        )
    }

    private fun serveMux(
        socket: Socket,
        segments: List<String>,
        requestHeaders: Map<String, String>,
        headOnly: Boolean,
    ) {
        val id = segments[1].substringBefore('.')
        val session = muxedSessions[id]
        serveWindowedHls(
            kindLabel = "mux",
            id = id,
            segments = segments,
            requestHeaders = requestHeaders,
            headOnly = headOnly,
            socket = socket,
            playlistProvider = { session?.playlist() },
            segmentProvider = { seq -> session?.segment(seq) },
            knownSession = session != null,
        )
    }

    private fun serveWindowedHls(
        kindLabel: String,
        id: String,
        segments: List<String>,
        requestHeaders: Map<String, String>,
        headOnly: Boolean,
        socket: Socket,
        playlistProvider: () -> String?,
        segmentProvider: (Long) -> TsSegment?,
        knownSession: Boolean,
    ) {
        if (!knownSession) {
            log("origin: $kindLabel $id -> 404 (unknown session)")
            return respond(
                socket,
                404,
                "text/plain",
                "unknown resource".toByteArray(),
                requestHeaders,
                headOnly = headOnly,
            )
        }
        if (segments.size == 2) {
            val playlist = playlistProvider() ?: run {
                log("origin: $kindLabel $id -> 502 (no playable TS segments)")
                return respond(
                    socket,
                    502,
                    "text/plain",
                    "stream unavailable".toByteArray(),
                    requestHeaders,
                    headOnly = headOnly,
                )
            }
            log("origin: $kindLabel $id -> 200")
            respond(
                socket,
                200,
                "application/vnd.apple.mpegurl",
                playlist.toByteArray(),
                requestHeaders,
                headOnly = headOnly,
            )
            return
        }
        if (segments.size == 4 && segments[2] == "seg") {
            val seq = segments[3].substringBefore('.').toLongOrNull()
            val seg = seq?.let(segmentProvider)
            if (seg == null) {
                return respond(
                    socket,
                    404,
                    "text/plain",
                    "segment expired".toByteArray(),
                    requestHeaders,
                    headOnly = headOnly,
                )
            }
            respondPossiblyRanged(
                socket = socket,
                status = 200,
                contentType = "video/mp2t",
                body = seg.bytes,
                requestHeaders = requestHeaders,
                upstreamContentRange = null,
                requestedRange = requestHeaders["range"],
                headOnly = headOnly,
            )
            return
        }
        respond(socket, 404, "text/plain", "unknown resource".toByteArray(), requestHeaders, headOnly = headOnly)
    }

    /**
     * Streams a DLNA progressive MPEG-TS relay: the source is pulled through the same recorder
     * pipeline the recording service uses (HLS decode/decrypt/remux, or SmoothStreaming remux) and
     * written straight to the renderer's socket. The renderer sees one plain `video/mp2t` HTTP
     * stream it can play without understanding HLS, fMP4, or the channel's request headers.
     */
    private fun serveDlnaRelay(
        socket: Socket,
        id: String,
        requestHeaders: Map<String, String>,
        headOnly: Boolean,
    ) {
        val spec = dlnaRelays[id] ?: run {
            log("origin: dlna relay $id -> 404")
            respond(socket, 404, "text/plain", "unknown resource".toByteArray(), requestHeaders, headOnly = headOnly)
            return
        }
        if (headOnly) {
            val head = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: ").append(spec.contentType).append("\r\n")
                append("Cache-Control: no-store\r\n")
                append("Connection: close\r\n\r\n")
            }
            runCatching {
                val out = socket.getOutputStream()
                out.write(head.toByteArray(Charsets.ISO_8859_1))
                out.flush()
            }
            return
        }
        val state = dlnaRelayStates.computeIfAbsent(id) { DlnaRelayState() }
        state.onConnectionOpened()
        val rawOut = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)
        val writeFailed = AtomicBoolean(false)
        val headerSent = AtomicBoolean(false)
        val countingBody = AtomicBoolean(false)
        val monitoredOut = object : java.io.OutputStream() {
            override fun write(b: Int) {
                try {
                    rawOut.write(b)
                    if (countingBody.get()) state.totalBytesSent.incrementAndGet()
                } catch (io: java.io.IOException) {
                    writeFailed.set(true)
                    throw io
                }
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                try {
                    rawOut.write(b, off, len)
                    if (countingBody.get() && len > 0) state.totalBytesSent.addAndGet(len.toLong())
                } catch (io: java.io.IOException) {
                    writeFailed.set(true)
                    throw io
                }
            }

            override fun flush() {
                try {
                    rawOut.flush()
                } catch (io: java.io.IOException) {
                    writeFailed.set(true)
                    throw io
                }
            }

            override fun close() {
                runCatching { rawOut.close() }
            }
        }
        fun sendStreamHeaders() {
            if (!headerSent.compareAndSet(false, true)) return
            val head = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: ").append(spec.contentType).append("\r\n")
                append("Cache-Control: no-store\r\n")
                append("Connection: close\r\n")
                append("Access-Control-Allow-Origin: *\r\n\r\n")
            }
            monitoredOut.write(head.toByteArray(Charsets.ISO_8859_1))
            monitoredOut.flush()
            countingBody.set(true)
        }
        fun openOutput(extension: String): RecordingOutput {
            sendStreamHeaders()
            return RecordingOutput(
                fileName = "dlna.$extension",
                uri = "dlna:$id",
                extension = extension,
                isAppend = false,
                stream = monitoredOut,
            )
        }
        val shouldStop: () -> Boolean = {
            !running.get() || writeFailed.get() || socket.isClosed || Thread.currentThread().isInterrupted
        }
        var connectionFailed = false
        try {
            val written = runBlocking {
                when (val source = spec.source) {
                    is DlnaRelaySource.Hls -> HlsRecorder(
                        client = client,
                        rootUrl = source.url,
                        manifestHeaders = emptyMap(),
                        segmentHeaders = emptyMap(),
                        material = null,
                        openOutput = ::openOutput,
                    ).record(shouldStop = shouldStop, onProgress = {})
                    is DlnaRelaySource.Smooth -> SmoothStreamingRecorder(
                        client = client,
                        rootUrl = source.url,
                        manifestHeaders = source.manifestHeaders,
                        segmentHeaders = source.segmentHeaders,
                        openOutput = ::openOutput,
                    ).record(shouldStop = shouldStop, onProgress = {})
                }
            }
            if (running.get() && (writeFailed.get() || written == 0L)) {
                connectionFailed = true
            }
        } catch (failure: Exception) {
            if (running.get()) connectionFailed = true
            log("origin: dlna relay $id ended (${failure.message})")
        } finally {
            val upstreamRejected = !headerSent.get() && !writeFailed.get()
            state.onConnectionClosed(
                failed = connectionFailed || !headerSent.get(),
                upstreamRejected = upstreamRejected,
            )
            if (!headerSent.get()) {
                runCatching {
                    respond(socket, 502, "text/plain", "stream unavailable".toByteArray(), requestHeaders)
                }
            } else {
                runCatching { monitoredOut.flush() }
            }
        }
    }

    private fun isPlaylistUri(uri: String): Boolean {
        val path = uri.substringBefore('?').substringBefore('#').lowercase()
        return path.endsWith(".m3u8") || path.endsWith(".m3u")
    }

    private fun fetchManifest(source: Source): FetchedManifest? {
        manifestCache.get(source.url)?.let { return it }
        val request = Request.Builder().url(source.url).apply {
            source.manifestHeaders.forEach { (name, value) ->
                if (name.isNotBlank() && value.isNotBlank()) runCatching { header(name, value) }
            }
        }.get().build()
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    log("origin: manifest ${response.code} for ${source.url}")
                    return null
                }
                val bytes = readBoundedManifest(response) ?: run {
                    log("origin: manifest rejected binary or oversized body for ${source.url}")
                    return null
                }
                val fetched = FetchedManifest(
                    finalUrl = response.request.url.toString(),
                    body = String(bytes, Charsets.UTF_8),
                )
                manifestCache.put(source.url, fetched)
                fetched
            }
        } catch (failure: Exception) {
            log("origin: fetch failed for ${source.url} (${failure.message})")
            null
        }
    }

    private fun readBoundedManifest(response: okhttp3.Response): ByteArray? {
        val contentType = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
        val source = response.body?.source() ?: return null
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16_384)
        var checkedMagic = false
        while (true) {
            val read = source.read(buf)
            if (read < 0) break
            if (read == 0) continue
            out.write(buf, 0, read)
            if (!checkedMagic && out.size() >= 512) {
                checkedMagic = true
                if (detectProgressiveCastContentType(contentType, out.toByteArray()) != null) {
                    return null
                }
            }
            if (out.size() > MAX_MANIFEST_BYTES) {
                return null
            }
        }
        val bytes = out.toByteArray()
        if (!checkedMagic && detectProgressiveCastContentType(contentType, bytes) != null) {
            return null
        }
        return bytes
    }

    private fun fetchBytes(url: String, headers: Map<String, String>): ByteArray? {
        val request = Request.Builder().url(url).apply {
            headers.forEach { (name, value) ->
                if (name.isNotBlank() && value.isNotBlank()) runCatching { header(name, value) }
            }
        }.get().build()
        return try {
            executeWithSingleRetry(request).use { response ->
                if (!response.isSuccessful) null else response.body?.bytes()
            }
        } catch (failure: Exception) {
            log("origin: fetch failed for $url (${failure.message})")
            null
        }
    }

    private fun respondPreflight(socket: Socket, requestHeaders: Map<String, String>) {
        val allowHeaders = requestHeaders["access-control-request-headers"]
            ?.takeIf { it.isNotBlank() }
            ?: DEFAULT_CORS_ALLOW_HEADERS
        val head = buildString {
            append("HTTP/1.1 204 No Content\r\n")
            appendCorsHeaders(this, allowHeaders)
            append("Access-Control-Max-Age: 86400\r\n")
            append("Content-Length: 0\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        BufferedOutputStream(socket.getOutputStream()).use { out ->
            out.write(head.toByteArray(Charsets.ISO_8859_1))
            out.flush()
        }
    }

    private fun respond(
        socket: Socket,
        status: Int,
        contentType: String,
        body: ByteArray,
        requestHeaders: Map<String, String> = emptyMap(),
        contentRange: String? = null,
        headOnly: Boolean = false,
    ) {
        val allowHeaders = requestHeaders["access-control-request-headers"]
            ?.takeIf { it.isNotBlank() }
            ?: DEFAULT_CORS_ALLOW_HEADERS
        val head = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Accept-Ranges: bytes\r\n")
            if (contentRange != null) append("Content-Range: ").append(contentRange).append("\r\n")
            appendCorsHeaders(this, allowHeaders)
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        BufferedOutputStream(socket.getOutputStream()).use { out ->
            out.write(head.toByteArray(Charsets.ISO_8859_1))
            if (!headOnly && body.isNotEmpty()) {
                out.write(body)
            }
            out.flush()
        }
    }

    private fun appendCorsHeaders(builder: StringBuilder, allowHeaders: String) {
        builder.append("Access-Control-Allow-Origin: *\r\n")
        builder.append("Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n")
        builder.append("Access-Control-Allow-Headers: ").append(allowHeaders).append("\r\n")
        builder.append("Access-Control-Expose-Headers: Content-Length, Content-Range, Content-Type, Accept-Ranges\r\n")
        builder.append("Access-Control-Allow-Private-Network: true\r\n")
    }

    private fun reason(status: Int): String = when (status) {
        200 -> "OK"
        204 -> "No Content"
        206 -> "Partial Content"
        400 -> "Bad Request"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        502 -> "Bad Gateway"
        else -> "Error"
    }

    private data class FetchedManifest(
        val finalUrl: String,
        val body: String,
    )

    private class SequenceTracker {
        private val assigned = HashMap<Long, Long>()
        private var nextSequence = 1L

        @Synchronized
        fun assign(segments: List<PlannedSegment>, periodStartMs: Long = 0L): List<Long> = segments.map { segment ->
            val key = periodStartMs + segment.startTimeMs
            assigned[key] ?: nextSequence++.also { seq ->
                assigned[key] = seq
            }
        }.also {
            if (assigned.size > 128) {
                val oldest = assigned.keys.sorted().take(assigned.size - 64)
                oldest.forEach(assigned::remove)
            }
        }
    }

    private class DlnaRelayState {
        val activeConnections = AtomicInteger(0)
        val totalConnections = AtomicInteger(0)
        val totalBytesSent = AtomicLong(0L)
        val lastFailureEndedAtMs = AtomicLong(0L)

        @Volatile
        var lastUpstreamRejected = false

        fun onConnectionOpened() {
            activeConnections.incrementAndGet()
            totalConnections.incrementAndGet()
            lastFailureEndedAtMs.set(0L)
            lastUpstreamRejected = false
        }

        fun onConnectionClosed(failed: Boolean, upstreamRejected: Boolean) {
            val remaining = activeConnections.decrementAndGet().coerceAtLeast(0)
            if (remaining == 0) {
                if (upstreamRejected) lastUpstreamRejected = true
                if (failed) lastFailureEndedAtMs.set(System.currentTimeMillis())
            }
        }

        fun isFailed(nowMs: Long = System.currentTimeMillis()): Boolean {
            if (activeConnections.get() > 0) return false
            if (lastUpstreamRejected) return true
            val failedAt = lastFailureEndedAtMs.get()
            if (failedAt == 0L) return false
            return nowMs - failedAt >= DLNA_PROBE_RECONNECT_GRACE_MS
        }
    }

    private companion object {
        const val MAX_CACHED_BLOB = 32 * 1024 * 1024
        const val MAX_MANIFEST_BYTES = 8 * 1024 * 1024
        const val DLNA_PROBE_RECONNECT_GRACE_MS = 3_000L
        const val DEFAULT_CORS_ALLOW_HEADERS =
            "Range, Origin, Accept, Content-Type, Access-Control-Request-Private-Network"
        val SEGMENT_SUFFIXES = listOf(".ts", ".m4s", ".mp4", ".m4a", ".m4v", ".aac", ".mp3", ".webm")
    }
}

/** Rewrites the child references of an HLS playlist so they point at the origin. */
object HlsPlaylistRewriter {

    private val uriAttribute = Regex("""URI="([^"]*)"""", RegexOption.IGNORE_CASE)
    private val methodAttribute = Regex("""METHOD=([^,\s]+)""", RegexOption.IGNORE_CASE)

    /** Returns the resolved URI of the first `#EXT-X-MAP` tag in [playlist], if any. */
    fun firstMapUri(playlist: String, baseUrl: String): String? {
        playlist.lineSequence().forEach { rawLine ->
            val trimmed = rawLine.trim()
            if (trimmed.startsWith("#EXT-X-MAP", ignoreCase = true)) {
                val rawUri = uriAttribute.find(trimmed)?.groupValues?.getOrNull(1) ?: return@forEach
                return DashPlanner.resolveUrl(baseUrl, rawUri)
            }
        }
        return null
    }

    /**
     * [resolve] maps an absolute child URI to the path the receiver should request. The second
     * argument marks an init segment (`#EXT-X-MAP`), and the third marks a child HLS playlist
     * (`#EXT-X-STREAM-INF`, `#EXT-X-MEDIA`, `#EXT-X-I-FRAME-STREAM-INF`).
     */
    fun rewrite(
        playlist: String,
        baseUrl: String,
        stripSampleAesKeys: Boolean = false,
        resolve: (uri: String, isInit: Boolean, isPlaylist: Boolean) -> String,
    ): String = rewrite(
        playlist = playlist,
        baseUrl = baseUrl,
        stripSampleAesKeys = stripSampleAesKeys,
        stripSessionSampleAes = false,
        resolveSampleAesKey = { _, _ -> null },
    ) { uri, isInit, isPlaylist, _, _ -> resolve(uri, isInit, isPlaylist) }

    internal fun rewrite(
        playlist: String,
        baseUrl: String,
        stripSampleAesKeys: Boolean = false,
        stripSessionSampleAes: Boolean = false,
        resolveSampleAesKey: (attrs: Map<String, String>, baseUrl: String) -> CastOriginServer.SampleAesSegment? = { _, _ -> null },
        resolve: (uri: String, isInit: Boolean, isPlaylist: Boolean, isSegment: Boolean, sampleAes: CastOriginServer.SampleAesSegment?) -> String,
    ): String {
        val output = StringBuilder()
        val lines = playlist.lineSequence().map { it.trimEnd('\r') }.toList()
        var mediaSequence = 0L
        lines.forEach { line ->
            val trimmed = line.trim()
            if (trimmed.startsWith("#EXT-X-MEDIA-SEQUENCE:", ignoreCase = true)) {
                trimmed.substringAfter(':').substringBefore(',').trim().toLongOrNull()?.let { mediaSequence = it }
            }
        }
        var nextLineIsPlaylist = false
        var activeSampleAes: CastOriginServer.SampleAesSegment? = null
        var segmentIndex = 0L
        lines.forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                output.append('\n')
                return@forEach
            }
            if (trimmed.startsWith("#")) {
                if (trimmed.startsWith("#EXT-X-SESSION-KEY", ignoreCase = true)) {
                    val method = methodAttribute.find(trimmed)?.groupValues?.getOrNull(1)?.uppercase()
                    if ((stripSampleAesKeys || (stripSessionSampleAes && SampleAesKeys.isSampleAesMethod(method))) &&
                        method != null && method != "NONE" && method != "AES-128"
                    ) {
                        return@forEach
                    }
                }
                if (trimmed.startsWith("#EXT-X-KEY", ignoreCase = true)) {
                    val method = methodAttribute.find(trimmed)?.groupValues?.getOrNull(1)?.uppercase()
                    if (stripSampleAesKeys && method != null && method != "NONE" && method != "AES-128") {
                        return@forEach
                    }
                    if (!stripSampleAesKeys) {
                        when {
                            method == "NONE" || method == "AES-128" -> activeSampleAes = null
                            method == "SAMPLE-AES" -> {
                                val resolved = resolveSampleAesKey(HlsAttributes.of(trimmed), baseUrl)
                                activeSampleAes = resolved
                                if (resolved != null) return@forEach
                            }
                        }
                    }
                }
                if (trimmed.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                    nextLineIsPlaylist = true
                }
                val isInit = trimmed.startsWith("#EXT-X-MAP", ignoreCase = true)
                val isPlaylistTag = trimmed.startsWith("#EXT-X-MEDIA", ignoreCase = true) ||
                    trimmed.startsWith("#EXT-X-I-FRAME-STREAM-INF", ignoreCase = true)
                output.append(rewriteTags(line, baseUrl, resolve, isInit, isPlaylistTag)).append('\n')
                return@forEach
            }
            val isPlaylist = nextLineIsPlaylist
            nextLineIsPlaylist = false
            val absolute = DashPlanner.resolveUrl(baseUrl, trimmed)
            if (absolute == null) {
                output.append(line).append('\n')
            } else if (isPlaylist) {
                output.append(resolve(absolute, false, true, false, null)).append('\n')
            } else {
                val active = activeSampleAes
                val perSegment = if (active != null) {
                    val iv = if (active.iv.size == 16) active.iv else SampleAesKeys.sequenceIv(mediaSequence + segmentIndex)
                    CastOriginServer.SampleAesSegment(active.key, iv)
                } else {
                    null
                }
                output.append(resolve(absolute, false, false, true, perSegment)).append('\n')
                segmentIndex++
            }
        }
        return output.toString()
    }

    private fun rewriteTags(
        line: String,
        baseUrl: String,
        resolve: (String, Boolean, Boolean, Boolean, CastOriginServer.SampleAesSegment?) -> String,
        isInit: Boolean,
        isPlaylist: Boolean,
    ): String =
        uriAttribute.replace(line) { match ->
            val raw = match.groupValues[1]
            if (raw.startsWith("data:", ignoreCase = true)) {
                match.value
            } else {
                val absolute = DashPlanner.resolveUrl(baseUrl, raw)
                if (absolute == null) {
                    match.value
                } else {
                    "URI=\"${resolve(absolute, isInit, isPlaylist, false, null)}\""
                }
            }
        }
}

/** A cached upstream response, kept so a late segment request still succeeds. */
internal data class CastOriginCachedResponse(
    val status: Int,
    val contentType: String,
    val contentRange: String?,
    val body: ByteArray,
)

/**
 * A bounded map of the ids the origin hands out.
 *
 * Every playlist the origin publishes registers fresh ids, so a cast that runs for hours would
 * otherwise leave the registry behind the stream. The oldest ids are dropped first; the receiver
 * only ever asks for the ids of the playlist it is playing.
 */
private class IdRegistry<V>(private val maxEntries: Int) {

    private val entries = object : LinkedHashMap<String, V>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V>?): Boolean =
            size > maxEntries
    }

    @Synchronized
    operator fun get(id: String): V? = entries[id]

    @Synchronized
    operator fun set(id: String, value: V) {
        entries[id] = value
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }
}

/** A byte cache with a size budget, evicting the least recently used entry first. */
private class ByteCache<V : Any>(private val maxBytes: Long) {

    private val entries = object : LinkedHashMap<String, V>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V>?): Boolean {
            var total = 0L
            values.forEach { value -> total += sizeOf(value) }
            return total > maxBytes || size > 512
        }
    }

    private fun sizeOf(value: V): Long = when (value) {
        is ByteArray -> value.size.toLong()
        is CastOriginCachedResponse -> value.body.size.toLong()
        else -> 0L
    }

    @Synchronized
    fun get(key: String): V? = entries[key]

    @Synchronized
    fun put(key: String, value: V) {
        entries[key] = value
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }
}

/** A short-lived cache for manifests that are refreshed while the stream runs. */
private class TimedCache<K, V>(private val ttlMs: Long) {

    private data class Entry<V>(val value: V, val storedAtMs: Long)

    private val entries = HashMap<K, Entry<V>>()

    @Synchronized
    fun get(key: K): V? {
        val entry = entries[key] ?: return null
        if (System.currentTimeMillis() - entry.storedAtMs > ttlMs) {
            entries.remove(key)
            return null
        }
        return entry.value
    }

    @Synchronized
    fun put(key: K, value: V) {
        entries[key] = Entry(value, System.currentTimeMillis())
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }
}
