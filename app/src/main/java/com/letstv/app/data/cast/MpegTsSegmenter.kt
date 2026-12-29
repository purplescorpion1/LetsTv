package com.letstv.app.data.cast

import com.letstv.app.data.model.Channel
import com.letstv.app.data.player.ClearKey
import com.letstv.app.data.player.SampleAesKeyMaterial
import com.letstv.app.data.recording.DashRecorder
import com.letstv.app.data.recording.HlsRecorder
import com.letstv.app.data.recording.RecordingOutput
import com.letstv.app.data.recording.SmoothStreamingRecorder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

/** One packetized MPEG-TS segment ready for an HLS playlist. */
internal data class TsSegment(
    val sequence: Long,
    val durationSec: Double,
    val bytes: ByteArray,
    val discontinuity: Boolean = false,
)

/**
 * Splits a continuous 188-byte MPEG-TS byte stream into self-contained HLS `.ts` segments.
 *
 * Chromecast's Default Media Receiver cannot play a raw progressive `video/mp2t` HTTP stream, but
 * it plays the exact same MPEG-TS packets natively once they are sliced on PAT/PMT + video
 * keyframe boundaries and exposed through a live HLS playlist.
 */
internal class MpegTsSegmenter(
    private val minSegmentMs: Long = DEFAULT_MIN_SEGMENT_MS,
    private val maxSegmentMs: Long = DEFAULT_MAX_SEGMENT_MS,
    private val noKeyframeFallbackMs: Long = DEFAULT_NO_KEYFRAME_FALLBACK_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    private var residual = ByteArray(0)
    private var synced = false

    private var pmtPid: Int? = null
    private var videoPid: Int? = null
    private var videoStreamType: Int = 0
    private var primaryAudioPid: Int? = null

    private var latestPat: List<ByteArray>? = null
    private var latestPmt: List<ByteArray>? = null
    private val pmtAssembler = SectionAssembler(expectedTableId = 0x02)

    private var patCc = 0
    private var pmtCc = 0
    private var nextSequence = 0L

    private var started = false
    private var startPts90k: Long? = null
    private var maxPts90k: Long? = null
    private var segmentStartWallMs = 0L
    private var firstPatPmtSeenWallMs = 0L
    private var pendingDiscontinuity = false
    private val currentSegment = ByteArrayOutputStream(512 * 1024)

    /** Feeds an arbitrary chunk of upstream bytes and invokes [onSegment] for each completed slice. */
    fun feed(chunk: ByteArray, length: Int = chunk.size, onSegment: (TsSegment) -> Unit) {
        if (length <= 0) return
        val combined = if (residual.isEmpty()) {
            chunk.copyOf(length)
        } else {
            ByteArray(residual.size + length).also {
                System.arraycopy(residual, 0, it, 0, residual.size)
                System.arraycopy(chunk, 0, it, residual.size, length)
            }
        }
        var pos = 0
        while (pos < combined.size) {
            if (!synced) {
                val sync = findSyncOffset(combined, pos)
                if (sync < 0) break
                pos = sync
                synced = true
            }
            if (pos + TS_PACKET_SIZE > combined.size) break
            if (combined[pos] != TS_SYNC_BYTE) {
                synced = false
                continue
            }
            processPacket(combined, pos, onSegment)
            pos += TS_PACKET_SIZE
        }
        residual = if (pos < combined.size) combined.copyOfRange(pos, combined.size) else ByteArray(0)
    }

    /** Marks a discontinuity for the next emitted segment (e.g. after an upstream reconnect). */
    fun markDiscontinuity(onSegment: (TsSegment) -> Unit) {
        flushCurrentIfNonEmpty(onSegment)
        residual = ByteArray(0)
        synced = false
        started = false
        startPts90k = null
        maxPts90k = null
        pendingDiscontinuity = true
    }

    /** Emits any remaining buffered packets as the final segment when the upstream reaches EOF. */
    fun finish(onSegment: (TsSegment) -> Unit) {
        // If a single-packet tail arrived without 3x188 lookahead, emit it if packet-aligned.
        if (!synced && residual.size == TS_PACKET_SIZE && residual[0] == TS_SYNC_BYTE) {
            processPacket(residual, 0, onSegment)
            residual = ByteArray(0)
        }
        flushCurrentIfNonEmpty(onSegment)
    }

    private fun flushCurrentIfNonEmpty(onSegment: (TsSegment) -> Unit) {
        if (!started || currentSegment.size() == 0) return
        val durationMs = computeDurationMs(currentPts = null).coerceAtLeast(250L)
        emitSegment(durationMs, onSegment)
        currentSegment.reset()
        started = false
        startPts90k = null
        maxPts90k = null
    }

    private fun processPacket(buf: ByteArray, off: Int, onSegment: (TsSegment) -> Unit) {
        val b1 = buf[off + 1].toInt() and 0xFF
        val b2 = buf[off + 2].toInt() and 0xFF
        val b3 = buf[off + 3].toInt() and 0xFF
        val pusi = (b1 and 0x40) != 0
        val pid = ((b1 and 0x1F) shl 8) or b2
        val afc = (b3 ushr 4) and 0x03

        var payloadOffset = 4
        var randomAccess = false
        if (afc == 2 || afc == 3) {
            val afLen = buf[off + 4].toInt() and 0xFF
            if (afLen >= 1 && 5 < TS_PACKET_SIZE) {
                val flags = buf[off + 5].toInt() and 0xFF
                randomAccess = (flags and 0x40) != 0
            }
            payloadOffset = 5 + afLen
        }
        val hasPayload = (afc == 1 || afc == 3) && payloadOffset < TS_PACKET_SIZE

        if (pid == 0 && pusi && hasPayload) {
            parsePat(buf, off + payloadOffset)?.let { parsedPmtPid ->
                pmtPid = parsedPmtPid
                latestPat = listOf(buf.copyOfRange(off, off + TS_PACKET_SIZE))
                if (firstPatPmtSeenWallMs == 0L && latestPmt != null) {
                    firstPatPmtSeenWallMs = clock()
                }
            }
        } else if (pmtPid != null && pid == pmtPid && hasPayload) {
            val section = pmtAssembler.feed(buf, off, pusi, off + payloadOffset)
            if (section != null) {
                parsePmt(section.data)
                latestPmt = section.packets
                if (firstPatPmtSeenWallMs == 0L && latestPat != null) {
                    firstPatPmtSeenWallMs = clock()
                }
            }
        }

        var isKeyframe = false
        var packetPts: Long? = null
        if (hasPayload && pusi && payloadOffset + 9 <= TS_PACKET_SIZE) {
            val pesStart = off + payloadOffset
            if (buf[pesStart] == 0.toByte() &&
                buf[pesStart + 1] == 0.toByte() &&
                buf[pesStart + 2] == 1.toByte()
            ) {
                val streamId = buf[pesStart + 3].toInt() and 0xFF
                if (streamId in 0xE0..0xEF && videoPid == null) {
                    videoPid = pid
                } else if ((streamId in 0xC0..0xDF || streamId == 0xBD) && primaryAudioPid == null) {
                    primaryAudioPid = pid
                }
                packetPts = parsePts(buf, pesStart, off + TS_PACKET_SIZE)
                if (pid == videoPid) {
                    val pesHeaderLen = buf[pesStart + 8].toInt() and 0xFF
                    val esStart = pesStart + 9 + pesHeaderLen
                    isKeyframe = randomAccess || (esStart < off + TS_PACKET_SIZE &&
                        isKeyframeEs(buf, esStart, off + TS_PACKET_SIZE, videoStreamType))
                }
            }
        } else if (pid == videoPid && randomAccess) {
            isKeyframe = true
        }

        if (!started) {
            val pat = latestPat ?: return
            val pmt = latestPmt ?: return
            val nowMs = clock()
            val waitedTooLong = firstPatPmtSeenWallMs != 0L &&
                nowMs - firstPatPmtSeenWallMs >= noKeyframeFallbackMs
            val canStart = when {
                videoPid != null && pid == videoPid -> isKeyframe || (pusi && waitedTooLong)
                videoPid == null && primaryAudioPid != null && pid == primaryAudioPid -> pusi
                else -> false
            }
            if (!canStart) return
            started = true
            startPts90k = packetPts
            maxPts90k = packetPts
            segmentStartWallMs = nowMs
            appendTables(pat, pmt)
            appendPacket(buf, off, pid)
            return
        }

        val elapsedMs = computeDurationMs(if (pid == videoPid || videoPid == null) packetPts else null)
        if (packetPts != null) {
            val curMax = maxPts90k
            if (curMax == null || isPtsForward(curMax, packetPts)) {
                maxPts90k = packetPts
            }
        }

        val shouldCut = when {
            videoPid != null && pid == videoPid ->
                (isKeyframe && elapsedMs >= minSegmentMs) || (pusi && elapsedMs >= maxSegmentMs)
            videoPid == null && pid == primaryAudioPid ->
                pusi && elapsedMs >= minSegmentMs
            else -> false
        }

        if (shouldCut) {
            emitSegment(elapsedMs.coerceAtLeast(250L), onSegment)
            currentSegment.reset()
            val pat = latestPat
            val pmt = latestPmt
            if (pat != null && pmt != null) {
                appendTables(pat, pmt)
            }
            startPts90k = packetPts ?: maxPts90k
            maxPts90k = startPts90k
            segmentStartWallMs = clock()
        }
        appendPacket(buf, off, pid)
    }

    private fun emitSegment(durationMs: Long, onSegment: (TsSegment) -> Unit) {
        val seg = TsSegment(
            sequence = nextSequence++,
            durationSec = durationMs / 1000.0,
            bytes = currentSegment.toByteArray(),
            discontinuity = pendingDiscontinuity,
        )
        pendingDiscontinuity = false
        onSegment(seg)
    }

    private fun appendTables(patPackets: List<ByteArray>, pmtPackets: List<ByteArray>) {
        patPackets.forEach { pkt ->
            writeWithCc(pkt, 0, patCc)
            patCc = (patCc + 1) and 0x0F
        }
        pmtPackets.forEach { pkt ->
            writeWithCc(pkt, 0, pmtCc)
            pmtCc = (pmtCc + 1) and 0x0F
        }
    }

    private fun appendPacket(buf: ByteArray, off: Int, pid: Int) {
        when {
            pid == 0 -> {
                writeWithCc(buf, off, patCc)
                patCc = (patCc + 1) and 0x0F
            }
            pmtPid != null && pid == pmtPid -> {
                writeWithCc(buf, off, pmtCc)
                pmtCc = (pmtCc + 1) and 0x0F
            }
            else -> currentSegment.write(buf, off, TS_PACKET_SIZE)
        }
    }

    private fun writeWithCc(buf: ByteArray, off: Int, cc: Int) {
        val copy = buf.copyOfRange(off, off + TS_PACKET_SIZE)
        copy[3] = ((copy[3].toInt() and 0xF0) or (cc and 0x0F)).toByte()
        currentSegment.write(copy)
    }

    private fun computeDurationMs(currentPts: Long?): Long {
        val start = startPts90k
        val end = currentPts ?: maxPts90k
        if (start != null && end != null) {
            val diffMs = signedPtsDeltaMs(start, end)
            if (diffMs > 0L) return diffMs
        }
        return (clock() - segmentStartWallMs).coerceAtLeast(0L)
    }

    private fun parsePat(buf: ByteArray, start: Int): Int? {
        if (start >= buf.size) return null
        val pointer = buf[start].toInt() and 0xFF
        val table = start + 1 + pointer
        if (table + 12 > buf.size) return null
        if ((buf[table].toInt() and 0xFF) != 0x00) return null
        val sectionLen = ((buf[table + 1].toInt() and 0x0F) shl 8) or (buf[table + 2].toInt() and 0xFF)
        val end = minOf(buf.size, table + 3 + sectionLen - 4)
        var pos = table + 8
        while (pos + 4 <= end) {
            val program = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
            val pid = ((buf[pos + 2].toInt() and 0x1F) shl 8) or (buf[pos + 3].toInt() and 0xFF)
            if (program != 0) return pid
            pos += 4
        }
        return null
    }

    private fun parsePmt(section: ByteArray) {
        if (section.size < 12 || (section[0].toInt() and 0xFF) != 0x02) return
        val sectionLen = ((section[1].toInt() and 0x0F) shl 8) or (section[2].toInt() and 0xFF)
        val progInfoLen = ((section[10].toInt() and 0x0F) shl 8) or (section[11].toInt() and 0xFF)
        val end = minOf(section.size, 3 + sectionLen - 4)
        var pos = 12 + progInfoLen
        var foundVideoPid: Int? = null
        var foundVideoType = 0
        var foundAudioPid: Int? = null
        while (pos + 5 <= end) {
            val streamType = section[pos].toInt() and 0xFF
            val esPid = ((section[pos + 1].toInt() and 0x1F) shl 8) or (section[pos + 2].toInt() and 0xFF)
            val esInfoLen = ((section[pos + 3].toInt() and 0x0F) shl 8) or (section[pos + 4].toInt() and 0xFF)
            if (foundVideoPid == null && streamType in VIDEO_STREAM_TYPES) {
                foundVideoPid = esPid
                foundVideoType = streamType
            } else if (foundAudioPid == null && streamType in AUDIO_STREAM_TYPES) {
                foundAudioPid = esPid
            }
            pos += 5 + esInfoLen
        }
        if (foundVideoPid != null) {
            videoPid = foundVideoPid
            videoStreamType = foundVideoType
        }
        if (foundAudioPid != null) {
            primaryAudioPid = foundAudioPid
        }
    }

    private fun parsePts(buf: ByteArray, pesStart: Int, pktEnd: Int): Long? {
        if (pesStart + 14 > pktEnd) return null
        val flags = buf[pesStart + 7].toInt() and 0xFF
        if ((flags and 0x80) == 0) return null
        val p0 = buf[pesStart + 9].toLong() and 0xFFL
        val p1 = buf[pesStart + 10].toLong() and 0xFFL
        val p2 = buf[pesStart + 11].toLong() and 0xFFL
        val p3 = buf[pesStart + 12].toLong() and 0xFFL
        val p4 = buf[pesStart + 13].toLong() and 0xFFL
        return ((p0 and 0x0EL) shl 29) or
            (p1 shl 22) or
            ((p2 and 0xFEL) shl 14) or
            (p3 shl 7) or
            (p4 ushr 1)
    }

    private fun isKeyframeEs(buf: ByteArray, start: Int, end: Int, streamType: Int): Boolean {
        var i = start
        val limit = end - 3
        while (i < limit) {
            if (buf[i] == 0.toByte() && buf[i + 1] == 0.toByte() && buf[i + 2] == 1.toByte()) {
                val nal = buf[i + 3].toInt() and 0xFF
                when (streamType) {
                    0x24 -> {
                        val nalType = (nal ushr 1) and 0x3F
                        if (nalType in 19..21 || nalType == 32) return true
                        if (nalType in 0..9 || nalType in 16..18) return false
                    }
                    0x01, 0x02 -> {
                        if (nal == 0xB3 || nal == 0xB8) return true
                    }
                    else -> {
                        val nalType = nal and 0x1F
                        if (nalType == 5 || nalType == 7) return true
                        if (nalType in 1..4) return false
                    }
                }
                i += 4
            } else {
                i += 1
            }
        }
        return false
    }

    private class SectionAssembler(private val expectedTableId: Int) {
        data class Completed(val data: ByteArray, val packets: List<ByteArray>)

        private val packets = ArrayList<ByteArray>(2)
        private val bytes = ByteArrayOutputStream(256)
        private var targetLen = 0

        fun feed(buf: ByteArray, pktStart: Int, pusi: Boolean, payloadStart: Int): Completed? {
            val pktEnd = pktStart + TS_PACKET_SIZE
            if (pusi) {
                packets.clear()
                bytes.reset()
                targetLen = 0
                if (payloadStart >= pktEnd) return null
                val ptr = buf[payloadStart].toInt() and 0xFF
                val tableStart = payloadStart + 1 + ptr
                if (tableStart + 3 > pktEnd) return null
                if ((buf[tableStart].toInt() and 0xFF) != expectedTableId) return null
                val sectionLen = ((buf[tableStart + 1].toInt() and 0x0F) shl 8) or
                    (buf[tableStart + 2].toInt() and 0xFF)
                targetLen = 3 + sectionLen
                packets.add(buf.copyOfRange(pktStart, pktEnd))
                bytes.write(buf, tableStart, pktEnd - tableStart)
            } else if (packets.isNotEmpty() && targetLen > 0) {
                packets.add(buf.copyOfRange(pktStart, pktEnd))
                bytes.write(buf, payloadStart, pktEnd - payloadStart)
            } else {
                return null
            }

            if (targetLen > 0 && bytes.size() >= targetLen) {
                val completed = Completed(bytes.toByteArray().copyOf(targetLen), packets.toList())
                packets.clear()
                bytes.reset()
                targetLen = 0
                return completed
            }
            return null
        }
    }

    companion object {
        const val TS_PACKET_SIZE = 188
        const val TS_SYNC_BYTE: Byte = 0x47
        const val DEFAULT_MIN_SEGMENT_MS = 1_800L
        const val DEFAULT_MAX_SEGMENT_MS = 6_000L
        const val DEFAULT_NO_KEYFRAME_FALLBACK_MS = 3_000L

        private val VIDEO_STREAM_TYPES = setOf(0x01, 0x02, 0x10, 0x1B, 0x24)
        private val AUDIO_STREAM_TYPES = setOf(0x03, 0x04, 0x0F, 0x11, 0x81, 0x87)

        /** Locates the first byte offset that shows 3 MPEG-TS sync bytes spaced 188 bytes apart. */
        fun findSyncOffset(buf: ByteArray, from: Int = 0): Int {
            val max = buf.size - TS_PACKET_SIZE * 2 - 1
            for (i in from..max) {
                if (buf[i] == TS_SYNC_BYTE &&
                    buf[i + TS_PACKET_SIZE] == TS_SYNC_BYTE &&
                    buf[i + TS_PACKET_SIZE * 2] == TS_SYNC_BYTE
                ) {
                    return i
                }
            }
            return -1
        }

        /**
         * Signed 33-bit 90 kHz PTS delta in milliseconds. Backwards PTS jumps (from B-frame
         * reordering) yield 0 instead of wrapping to ~95,443 seconds.
         */
        fun signedPtsDeltaMs(fromPts: Long, toPts: Long): Long {
            val diff = (toPts - fromPts) and 0x1FFFFFFFFL
            return if (diff >= 0x100000000L) 0L else (diff * 1000L) / 90_000L
        }

        private fun isPtsForward(fromPts: Long, toPts: Long): Boolean =
            ((toPts - fromPts) and 0x1FFFFFFFFL) < 0x100000000L
    }
}

/**
 * Thread-safe sliding live HLS window backed by packetized [TsSegment] slices.
 * Shared by [TsStreamSession] (raw HTTP TS streams) and [MuxedHlsSession] (remuxed
 * HLS/DASH/SmoothStreaming fallback streams).
 */
internal class LiveHlsSegmentWindow(
    private val segmentPathPrefix: String,
    private val maxBufferedSegments: Int = DEFAULT_MAX_BUFFERED_SEGMENTS,
    private val windowSegments: Int = DEFAULT_PLAYLIST_WINDOW_SEGMENTS,
    private val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
) {
    private val lock = Object()
    private val segments = ArrayDeque<TsSegment>(maxBufferedSegments)
    private val segmentMap = HashMap<Long, TsSegment>()

    @Volatile
    var closed: Boolean = false
        private set

    @Volatile
    var ended: Boolean = false
        private set

    @Volatile
    var producedAnySegment: Boolean = false
        private set

    @Volatile
    private var initialStatus: TsStreamSession.InitialStatus? = null

    @Volatile
    var lastAccessMs: Long = System.currentTimeMillis()
        private set

    fun touch() {
        lastAccessMs = System.currentTimeMillis()
    }

    fun isIdleExpired(nowMs: Long = System.currentTimeMillis()): Boolean =
        nowMs - lastAccessMs > idleTimeoutMs

    fun resetForRestart() {
        synchronized(lock) {
            closed = false
            ended = false
            producedAnySegment = false
            initialStatus = null
            segments.clear()
            segmentMap.clear()
        }
        touch()
    }

    fun markInitialStatus(status: TsStreamSession.InitialStatus) {
        synchronized(lock) {
            if (initialStatus == null) {
                initialStatus = status
                lock.notifyAll()
            }
        }
    }

    fun publish(seg: TsSegment) {
        producedAnySegment = true
        synchronized(lock) {
            if (initialStatus == null) initialStatus = TsStreamSession.InitialStatus.READY
            segments.addLast(seg)
            segmentMap[seg.sequence] = seg
            while (segments.size > maxBufferedSegments) {
                val dropped = segments.removeFirst()
                segmentMap.remove(dropped.sequence)
            }
            lock.notifyAll()
        }
    }

    fun markEnded() {
        synchronized(lock) {
            ended = true
            if (initialStatus == null) initialStatus = TsStreamSession.InitialStatus.UNREACHABLE
            lock.notifyAll()
        }
    }

    fun markClosed() {
        closed = true
        synchronized(lock) {
            lock.notifyAll()
        }
    }

    fun awaitInitialStatus(timeoutMs: Long = 5_000L): TsStreamSession.InitialStatus {
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(lock) {
            while (initialStatus == null && !closed) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) break
                runCatching { lock.wait(remaining) }
            }
            return initialStatus ?: TsStreamSession.InitialStatus.READY
        }
    }

    /** Renders the current HLS playlist, blocking briefly on first load until a segment is ready. */
    fun playlist(timeoutMs: Long = 12_000L): String? {
        touch()
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(lock) {
            while (segments.isEmpty() && !ended && !closed) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) break
                runCatching { lock.wait(remaining) }
            }
            if (segments.isEmpty()) return null
            val window = if (segments.size > windowSegments) {
                segments.toList().takeLast(windowSegments)
            } else {
                segments.toList()
            }
            val targetDuration = window.maxOf { kotlin.math.ceil(it.durationSec).toInt() }.coerceAtLeast(1)
            return buildString {
                append("#EXTM3U\n")
                append("#EXT-X-VERSION:3\n")
                append("#EXT-X-TARGETDURATION:").append(targetDuration).append('\n')
                append("#EXT-X-MEDIA-SEQUENCE:").append(window.first().sequence).append('\n')
                window.forEach { seg ->
                    if (seg.discontinuity) append("#EXT-X-DISCONTINUITY\n")
                    append("#EXTINF:")
                        .append(String.format(Locale.US, "%.3f", seg.durationSec))
                        .append(",\n")
                    append(segmentPathPrefix).append('/').append(seg.sequence).append(".ts\n")
                }
                if (ended) append("#EXT-X-ENDLIST\n")
            }
        }
    }

    fun segment(sequence: Long): TsSegment? {
        touch()
        synchronized(lock) {
            return segmentMap[sequence]
        }
    }

    companion object {
        const val DEFAULT_PLAYLIST_WINDOW_SEGMENTS = 6
        const val DEFAULT_MAX_BUFFERED_SEGMENTS = 12
        const val DEFAULT_IDLE_TIMEOUT_MS = 30_000L
    }
}

/**
 * Owns one active upstream `video/mp2t` connection and exposes a sliding live HLS window of
 * segmented `.ts` slices to [CastOriginServer].
 */
internal class TsStreamSession(
    val id: String,
    private val source: CastOriginServer.Source,
    private val client: OkHttpClient,
    private val log: (String) -> Unit,
) {

    enum class InitialStatus {
        READY,
        CONFLICT,
        UNREACHABLE,
    }

    private val lock = Object()
    private val window = LiveHlsSegmentWindow("/ts/$id/seg")

    @Volatile
    private var startedReader = false

    @Volatile
    private var upstreamHttpCode: Int = 0

    @Volatile
    private var activeCall: Call? = null

    private var workerThread: Thread? = null

    fun touch() = window.touch()

    fun startIfNeeded() {
        synchronized(lock) {
            if (startedReader || window.closed) return
            startedReader = true
            upstreamHttpCode = 0
        }
        window.resetForRestart()
        val streamClient = client.newBuilder()
            .callTimeout(0L, TimeUnit.SECONDS)
            .readTimeout(20L, TimeUnit.SECONDS)
            .build()
        val thread = Thread({ runReader(streamClient) }, "lets-tv-ts-$id").apply {
            isDaemon = true
        }
        workerThread = thread
        thread.start()
    }

    /** Waits until the upstream connection reports its initial status (or times out). */
    fun awaitInitialStatus(timeoutMs: Long = 5_000L): InitialStatus {
        startIfNeeded()
        return window.awaitInitialStatus(timeoutMs)
    }

    /** Resets state and retries after releasing a single-connection local stream. */
    fun restart() {
        activeCall?.cancel()
        runCatching { workerThread?.join(500L) }
        synchronized(lock) {
            startedReader = false
            upstreamHttpCode = 0
        }
        window.resetForRestart()
        startIfNeeded()
    }

    /** Renders the current HLS playlist, blocking briefly on first load until a segment is ready. */
    fun playlist(timeoutMs: Long = 12_000L): String? {
        startIfNeeded()
        return window.playlist(timeoutMs)
    }

    fun segment(sequence: Long): TsSegment? = window.segment(sequence)

    fun close() {
        window.markClosed()
        activeCall?.cancel()
    }

    private fun runReader(streamClient: OkHttpClient) {
        val segmenter = MpegTsSegmenter()
        var reconnects = 0

        fun publish(seg: TsSegment) = window.publish(seg)

        try {
            while (!window.closed) {
                if (window.isIdleExpired()) {
                    log("origin: ts $id idle timeout; closing upstream")
                    break
                }
                val request = Request.Builder().url(source.url).apply {
                    source.segmentHeaders.forEach { (name, value) ->
                        if (name.isNotBlank() && value.isNotBlank()) runCatching { header(name, value) }
                    }
                }.get().build()

                val call = streamClient.newCall(request)
                activeCall = call
                var cleanEof = false
                try {
                    call.execute().use { response ->
                        val code = response.code
                        upstreamHttpCode = code
                        if (!response.isSuccessful) {
                            log("origin: ts $id upstream HTTP $code for ${source.url}")
                            window.markInitialStatus(
                                if (code in CONFLICT_HTTP_CODES) InitialStatus.CONFLICT else InitialStatus.UNREACHABLE,
                            )
                            return
                        }
                        val stream = response.body?.byteStream() ?: break
                        val buffer = ByteArray(32 * 1024)
                        var receivedAnyBytes = false
                        while (!window.closed) {
                            if (window.isIdleExpired()) {
                                log("origin: ts $id idle timeout; closing upstream")
                                return
                            }
                            val read = stream.read(buffer)
                            if (read < 0) {
                                if (!receivedAnyBytes && !window.producedAnySegment) {
                                    window.markInitialStatus(InitialStatus.CONFLICT)
                                    return
                                }
                                cleanEof = receivedAnyBytes
                                break
                            }
                            if (read > 0) {
                                if (!receivedAnyBytes) {
                                    receivedAnyBytes = true
                                    window.markInitialStatus(InitialStatus.READY)
                                }
                                segmenter.feed(buffer, read, ::publish)
                            }
                        }
                    }
                } catch (io: IOException) {
                    if (window.closed) break
                    log("origin: ts $id read interrupted (${io.message})")
                    if (!window.producedAnySegment) {
                        window.markInitialStatus(InitialStatus.CONFLICT)
                        return
                    }
                }

                if (cleanEof) {
                    segmenter.finish(::publish)
                    break
                }
                if (window.closed || !window.producedAnySegment || reconnects >= MAX_RECONNECTS) break
                reconnects++
                segmenter.markDiscontinuity(::publish)
                runCatching { Thread.sleep(300L) }
            }
        } finally {
            window.markEnded()
            activeCall = null
        }
    }

    private companion object {
        const val MAX_RECONNECTS = 3
        val CONFLICT_HTTP_CODES = setOf(401, 403, 429, 458, 503)
    }
}

/**
 * Pulls an adaptive stream (HLS, DASH, or SmoothStreaming) through the app's own decrypting
 * remuxers ([HlsRecorder] / [DashRecorder] / [SmoothStreamingRecorder]) and exposes the resulting
 * unified single-program MPEG-TS stream as a live HLS v3 playlist of keyframe-aligned `.ts` slices.
 *
 * This acts as the compatibility fallback for receivers (such as budget Android TV WebViews running
 * the Default Media Receiver or DLNA renderers rejecting split-audio/fMP4 HLS) that stall when fed
 * fragmented MP4, multi-rendition HLS, or SSAI discontinuities directly.
 */
internal class MuxedHlsSession(
    val id: String,
    private val kind: CastOriginKind,
    private val source: CastOriginServer.Source,
    private val client: OkHttpClient,
    private val log: (String) -> Unit,
) {

    private val lock = Object()
    private val window = LiveHlsSegmentWindow("/mux/$id/seg", idleTimeoutMs = IDLE_TIMEOUT_MS)

    @Volatile
    private var startedWorker = false

    private var workerThread: Thread? = null

    fun touch() = window.touch()

    fun startIfNeeded() {
        synchronized(lock) {
            if (startedWorker || window.closed) return
            startedWorker = true
        }
        window.touch()
        val thread = Thread({ runRemuxer() }, "lets-tv-mux-$id").apply {
            isDaemon = true
        }
        workerThread = thread
        thread.start()
    }

    fun playlist(timeoutMs: Long = 15_000L): String? {
        startIfNeeded()
        return window.playlist(timeoutMs)
    }

    fun segment(sequence: Long): TsSegment? = window.segment(sequence)

    fun close() {
        window.markClosed()
        workerThread?.interrupt()
    }

    private fun runRemuxer() {
        val segmenter = MpegTsSegmenter()
        val shouldStop: () -> Boolean = {
            window.closed || window.isIdleExpired() || Thread.currentThread().isInterrupted
        }
        var nonTsStream = false
        val sink = object : OutputStream() {
            override fun write(b: Int) {
                write(byteArrayOf(b.toByte()), 0, 1)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (len <= 0) return
                if (shouldStop()) throw IOException("mux session closed")
                if (nonTsStream) throw IOException("source is not MPEG-TS")
                val slice = if (off == 0 && len == b.size) b else b.copyOfRange(off, off + len)
                segmenter.feed(slice, slice.size) { seg -> window.publish(seg) }
            }
        }
        fun openOutput(extension: String): RecordingOutput {
            if (!extension.equals("ts", ignoreCase = true)) {
                nonTsStream = true
                throw IOException("muxed fallback requires video/audio TS remux (got .$extension)")
            }
            return RecordingOutput(
                fileName = "mux.$extension",
                uri = "mux:$id",
                extension = extension,
                isAppend = false,
                stream = sink,
            )
        }

        val material = if (source.clearKeys.isNotEmpty() || source.sampleAesKiv != null) {
            SampleAesKeyMaterial(source.clearKeys, source.sampleAesKiv)
        } else {
            null
        }
        val licenseKeyText = formatClearKeyProperty(source.clearKeys)
        try {
            val streamClient = client.newBuilder()
                .callTimeout(0L, TimeUnit.SECONDS)
                .readTimeout(20L, TimeUnit.SECONDS)
                .build()
            runBlocking {
                when (kind) {
                    CastOriginKind.DASH -> {
                        val channel = Channel(
                            id = "cast-$id",
                            playlistId = "cast",
                            name = "Cast",
                            url = source.url,
                            manifestHeaders = source.manifestHeaders,
                            streamHeaders = source.segmentHeaders,
                            manifestType = "mpd",
                            licenseType = if (source.clearKeys.isNotEmpty()) "clearkey" else null,
                            licenseKey = licenseKeyText,
                        )
                        DashRecorder(
                            client = streamClient,
                            rootUrl = source.url,
                            manifestHeaders = source.manifestHeaders,
                            segmentHeaders = source.segmentHeaders,
                            channel = channel,
                            openOutput = ::openOutput,
                        ).record(shouldStop = shouldStop, onProgress = {})
                    }

                    CastOriginKind.HLS, CastOriginKind.BYTES, CastOriginKind.MPEGTS -> {
                        HlsRecorder(
                            client = streamClient,
                            rootUrl = source.url,
                            manifestHeaders = source.manifestHeaders,
                            segmentHeaders = source.segmentHeaders,
                            material = material,
                            openOutput = ::openOutput,
                            licenseKey = licenseKeyText,
                            initialLiveSegments = 2,
                        ).record(shouldStop = shouldStop, onProgress = {})
                    }
                }
            }
            if (!window.closed && !nonTsStream) {
                segmenter.finish { seg -> window.publish(seg) }
            }
            if (!window.closed && !window.producedAnySegment) {
                log("origin: mux $id finished with 0 segments (ended=${window.ended})")
            }
        } catch (failure: Exception) {
            if (!window.closed) {
                log("origin: mux $id ended (${failure.message})")
            }
        } finally {
            window.markEnded()
        }
    }

    private companion object {
        const val IDLE_TIMEOUT_MS = 45_000L

        fun formatClearKeyProperty(keys: List<ClearKey>): String? {
            if (keys.isEmpty()) return null
            return keys.joinToString(",") { pair ->
                "${pair.kid.toHex()}:${pair.key.toHex()}"
            }
        }

        fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
    }
}
