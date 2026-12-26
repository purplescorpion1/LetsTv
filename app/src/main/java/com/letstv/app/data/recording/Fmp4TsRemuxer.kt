package com.letstv.app.data.recording

import java.io.ByteArrayOutputStream

/**
 * Turns decrypted fragmented-MP4 tracks into one MPEG-TS recording.
 *
 * Each track keeps its own timeline origin. The first fragment seen sets the program's zero point,
 * so video and audio timestamps downloaded from the same manifest window stay in sync regardless
 * of how large the stream's media times are (live DASH timelines can start at an arbitrary epoch).
 * Video access units are converted from length-prefixed NALs to Annex B, with the parameter sets
 * prepended on every sync sample; AAC samples get an ADTS header built from the track's config.
 *
 * [startOffsetUs] shifts the opening timestamp, used when appending to an existing file after a
 * service restart so the continuation's timestamps stay monotonic.
 */
internal class Fmp4TsRemuxer(
    output: RecordingOutput,
    private val video: Fmp4TrackConfig?,
    private val audio: Fmp4TrackConfig?,
    private val startOffsetUs: Long = 0L,
) {

    private class TrackState(val config: Fmp4TrackConfig) {
        var originUnits: Long? = null
        var originUs: Long = 0L
        var nextDecodeUnits: Long? = null
        var offsetUs: Long = 0L
        var reorderOffsetUs: Long = 0L
        var lastTimestamp90: Long = -1L
        var lastDts90: Long = -1L
    }

    private class QueuedSample(
        val data: ByteArray,
        val pts90: Long,
        val dts90: Long,
    )

    private class PendingFragment(
        val segment: ByteArray,
        val fragment: Fmp4TrackFragment,
        val state: TrackState,
        val fallbackBaseUnits: Long?,
        val ignoreTfdt: Boolean,
    )

    private val writer = RecordingTsWriter(
        output = output,
        videoStreamType = video?.codec?.streamType,
        audioStreamType = audio?.codec?.streamType,
    )
    private val videoState = video?.let(::TrackState)
    private val audioState = audio?.let(::TrackState)
    private val interleaveBoth = videoState != null && audioState != null
    private val videoQueue = ArrayDeque<QueuedSample>()
    private val audioQueue = ArrayDeque<QueuedSample>()
    private var queuedBytes = 0L
    private val pendingInitial = ArrayList<PendingFragment>()
    private var globalBaseUs: Long? = null

    fun start() {
        writer.start()
    }

    fun flush() {
        if (pendingInitial.isNotEmpty() && globalBaseUs == null) {
            commitInitial()
        }
        drainInterleaved(flushAll = true)
        writer.flush()
    }

    /**
     * Writes one track fragment. [fallbackBaseUnits] is used when the fragment has no `tfdt` and
     * no previous fragment established the decode time (for example a DASH segment whose start
     * time comes from the manifest, or a SmoothStreaming chunk whose time comes from its timeline).
     */
    fun writeFragment(
        segment: ByteArray,
        fragment: Fmp4TrackFragment,
        config: Fmp4TrackConfig,
        fallbackBaseUnits: Long? = null,
        ignoreTfdt: Boolean = false,
    ) {
        val state = when {
            config === video -> videoState
            config === audio -> audioState
            else -> null
        } ?: return
        if (fragment.samples.isEmpty()) return

        if (globalBaseUs == null) {
            if (state.originUnits == null) {
                val timescale = config.timescale.coerceAtLeast(1L)
                val tfdt = if (ignoreTfdt) null else fragment.baseDecodeTime
                val baseUnits = tfdt ?: fallbackBaseUnits ?: 0L
                state.originUnits = baseUnits
                state.originUs = unitsToMicros(baseUnits, timescale)
            }
            val bothConfigured = videoState != null && audioState != null
            val bothSeen = videoState?.originUnits != null && audioState?.originUnits != null
            if (bothConfigured && !bothSeen && pendingInitial.size < MAX_INITIAL_BUFFER) {
                pendingInitial.add(PendingFragment(segment, fragment, state, fallbackBaseUnits, ignoreTfdt))
                return
            }
            pendingInitial.add(PendingFragment(segment, fragment, state, fallbackBaseUnits, ignoreTfdt))
            commitInitial()
            return
        }

        emitFragment(segment, fragment, state, fallbackBaseUnits, ignoreTfdt)
    }

    private fun commitInitial() {
        val origins = listOfNotNull(
            videoState?.takeIf { it.originUnits != null }?.originUs,
            audioState?.takeIf { it.originUnits != null }?.originUs,
        )
        val anchor = origins.minOrNull() ?: 0L
        globalBaseUs = anchor
        listOfNotNull(videoState, audioState).forEach { trackState ->
            if (trackState.originUnits != null) {
                trackState.offsetUs = trackState.originUs - anchor
            }
        }
        val buffered = pendingInitial.toList()
        pendingInitial.clear()
        buffered.forEach { item ->
            emitFragment(item.segment, item.fragment, item.state, item.fallbackBaseUnits, item.ignoreTfdt)
        }
    }

    private fun emitFragment(
        segment: ByteArray,
        fragment: Fmp4TrackFragment,
        state: TrackState,
        fallbackBaseUnits: Long?,
        ignoreTfdt: Boolean,
    ) {
        val config = state.config
        val timescale = config.timescale.coerceAtLeast(1L)
        val tfdt = if (ignoreTfdt) null else fragment.baseDecodeTime
        val baseUnits = tfdt ?: state.nextDecodeUnits ?: fallbackBaseUnits ?: 0L

        if (state.originUnits == null) {
            state.originUnits = baseUnits
            val originUs = unitsToMicros(baseUnits, timescale)
            state.originUs = originUs
            val currentGlobal = globalBaseUs
            if (currentGlobal == null) {
                globalBaseUs = originUs
                state.offsetUs = 0L
            } else {
                state.offsetUs = originUs - currentGlobal
            }
        } else {
            val expected = state.nextDecodeUnits
            if (tfdt != null && expected != null && tfdt < expected) {
                // Discontinuity jumped tfdt backwards; advance offset so timestamps remain monotonic.
                state.offsetUs += unitsToMicros(expected - tfdt, timescale)
            }
        }
        val minNegCts = fragment.samples.minOfOrNull { it.compositionOffset } ?: 0L
        if (minNegCts < 0L) {
            val neededReorderUs = unitsToMicros(-minNegCts, timescale)
            if (neededReorderUs > state.reorderOffsetUs) {
                state.reorderOffsetUs = neededReorderUs
            }
        }
        val originUnits = state.originUnits!!
        var decodeUnits = baseUnits
        val initialPts90 = ((startOffsetUs + ONE_SECOND_US + state.offsetUs).coerceAtLeast(0L) * 90L) / 1000L
        var lastPts90 = maxOf(initialPts90 - 1L, state.lastTimestamp90)

        for (sample in fragment.samples) {
            val duration = effectiveDuration(sample.duration, state)
            val deltaUs = unitsToMicros(decodeUnits - originUnits, timescale)
            val baseUs = startOffsetUs + ONE_SECOND_US + state.offsetUs + deltaUs
            val ctsUs = unitsToMicros(sample.compositionOffset, timescale)
            val dtsUs = (baseUs - state.reorderOffsetUs).coerceAtLeast(0L)
            val ptsUs = (baseUs + ctsUs).coerceAtLeast(0L)
            var pts90 = (ptsUs * 90L) / 1000L
            var dts90 = (dtsUs * 90L) / 1000L
            if (pts90 <= lastPts90 && sample.duration <= 0L) pts90 = lastPts90 + 1L
            if (dts90 < 0L) dts90 = 0L
            if (dts90 <= state.lastDts90) dts90 = state.lastDts90 + 1L
            if (pts90 < dts90) pts90 = dts90
            lastPts90 = maxOf(lastPts90, pts90)

            when (config.kind) {
                MediaKind.VIDEO -> {
                    val annexB = videoAccessUnit(segment, sample, config.codec, sample.isSync)
                    if (annexB != null) {
                        enqueueOrWriteVideo(annexB, pts90, dts90)
                    }
                }
                MediaKind.AUDIO -> {
                    val frame = audioFrame(segment, sample, config.codec)
                    if (frame != null) enqueueOrWriteAudio(frame, pts90)
                }
            }
            state.lastDts90 = dts90
            decodeUnits += duration
        }
        state.nextDecodeUnits = decodeUnits
        state.lastTimestamp90 = lastPts90
        if (interleaveBoth) drainInterleaved(flushAll = false)
    }

    private fun enqueueOrWriteVideo(data: ByteArray, pts90: Long, dts90: Long) {
        if (!interleaveBoth) {
            writer.writeVideo(data, pts90, dts90)
            return
        }
        videoQueue.addLast(QueuedSample(data, pts90, dts90))
        queuedBytes += data.size
    }

    private fun enqueueOrWriteAudio(data: ByteArray, pts90: Long) {
        if (!interleaveBoth) {
            writer.writeAudio(data, pts90)
            return
        }
        audioQueue.addLast(QueuedSample(data, pts90, pts90))
        queuedBytes += data.size
    }

    private fun drainInterleaved(flushAll: Boolean) {
        while (videoQueue.isNotEmpty() && audioQueue.isNotEmpty()) {
            val v = videoQueue.first()
            val a = audioQueue.first()
            if (v.dts90 <= a.dts90) {
                videoQueue.removeFirst()
                queuedBytes -= v.data.size
                writer.writeVideo(v.data, v.pts90, v.dts90)
            } else {
                audioQueue.removeFirst()
                queuedBytes -= a.data.size
                writer.writeAudio(a.data, a.pts90)
            }
        }
        if (flushAll) {
            while (videoQueue.isNotEmpty()) {
                val v = videoQueue.removeFirst()
                queuedBytes -= v.data.size
                writer.writeVideo(v.data, v.pts90, v.dts90)
            }
            while (audioQueue.isNotEmpty()) {
                val a = audioQueue.removeFirst()
                queuedBytes -= a.data.size
                writer.writeAudio(a.data, a.pts90)
            }
            return
        }
        while (videoQueue.isNotEmpty() && (queuedBytes > MAX_INTERLEAVE_BYTES ||
                videoQueue.last().dts90 - videoQueue.first().dts90 > MAX_INTERLEAVE_GAP_90)
        ) {
            val v = videoQueue.removeFirst()
            queuedBytes -= v.data.size
            writer.writeVideo(v.data, v.pts90, v.dts90)
        }
        while (audioQueue.isNotEmpty() && (queuedBytes > MAX_INTERLEAVE_BYTES ||
                audioQueue.last().dts90 - audioQueue.first().dts90 > MAX_INTERLEAVE_GAP_90)
        ) {
            val a = audioQueue.removeFirst()
            queuedBytes -= a.data.size
            writer.writeAudio(a.data, a.pts90)
        }
    }

    private fun effectiveDuration(duration: Long, state: TrackState): Long {
        if (duration > 0L) return duration
        val config = state.config
        if (config.defaultSampleDuration > 0L) return config.defaultSampleDuration
        val timescale = config.timescale.coerceAtLeast(1L)
        val sampleRate = config.sampleRate
        return when (config.codec) {
            is Fmp4Codec.Aac -> if (sampleRate > 0) 1024L * timescale / sampleRate else 0L
            is Fmp4Codec.Ac3 -> if (sampleRate > 0) 1536L * timescale / sampleRate else 0L
            is Fmp4Codec.Mp3 -> if (sampleRate > 0) 1152L * timescale / sampleRate else 0L
            else -> 0L
        }
    }

    private fun videoAccessUnit(
        segment: ByteArray,
        sample: Fmp4Sample,
        codec: Fmp4Codec,
        isSync: Boolean,
    ): ByteArray? {
        val lengthSize: Int
        val parameterSets: List<ByteArray>
        when (codec) {
            is Fmp4Codec.Avc -> {
                lengthSize = codec.lengthSize
                parameterSets = codec.parameterSets
            }
            is Fmp4Codec.Hevc -> {
                lengthSize = codec.lengthSize
                parameterSets = codec.parameterSets
            }
            else -> return null
        }
        val out = ByteArrayOutputStream(sample.size + 96)
        if (isSync) {
            parameterSets.forEach { nal ->
                out.write(START_CODE)
                out.write(nal)
            }
        }
        var pos = sample.offset
        val end = sample.offset + sample.size
        var wrote = false
        while (pos + lengthSize <= end) {
            var length = 0
            for (index in 0 until lengthSize) {
                length = (length shl 8) or (segment[pos + index].toInt() and 0xFF)
            }
            pos += lengthSize
            if (length <= 0 || pos + length > end) break
            out.write(START_CODE)
            out.write(segment, pos, length)
            wrote = true
            pos += length
        }
        if (!wrote) return null
        val bytes = out.toByteArray()
        // Strip emulation-prevention-unfriendly start-code overlaps: only a leading 00000001 matters.
        return bytes
    }

    private fun audioFrame(segment: ByteArray, sample: Fmp4Sample, codec: Fmp4Codec): ByteArray? {
        val raw = segment.copyOfRange(sample.offset, sample.offset + sample.size)
        if (raw.isEmpty()) return null
        return when (codec) {
            is Fmp4Codec.Aac -> wrapAdts(raw, codec)
            is Fmp4Codec.Ac3, is Fmp4Codec.Mp3 -> raw
            else -> null
        }
    }

    private fun wrapAdts(payload: ByteArray, codec: Fmp4Codec.Aac): ByteArray? {
        val frameLength = 7 + payload.size
        if (frameLength > 0x1FFF) return null
        val profile = (codec.audioObjectType - 1).coerceIn(0, 3)
        val frequencyIndex = codec.sampleRateIndex.takeIf { it in 0..12 }
            ?: AscParser.sampleRateIndex(codec.sampleRate)
        val channelConfig = codec.channelConfig.coerceIn(0, 7)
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

    private fun unitsToMicros(units: Long, timescale: Long): Long {
        val whole = units / timescale
        val rem = units % timescale
        return whole * 1_000_000L + (rem * 1_000_000L) / timescale
    }

    private companion object {
        const val ONE_SECOND_US = 1_000_000L
        const val MAX_INITIAL_BUFFER = 64
        const val MAX_INTERLEAVE_GAP_90 = 10L * 90_000L
        const val MAX_INTERLEAVE_BYTES = 16L * 1024L * 1024L
        val START_CODE = byteArrayOf(0, 0, 0, 1)
    }
}
