package com.letstv.app.data.recording

import com.letstv.app.data.player.SampleAesAdtsDecryptor
import java.io.ByteArrayOutputStream

/** A stream declared by a program map table. */
internal data class TsStreamEntry(val pid: Int, val streamType: Int)

internal data class TsProgramInfo(
    val pmtPid: Int,
    val pcrPid: Int?,
    val streams: List<TsStreamEntry>,
) {
    val videoStreams: List<TsStreamEntry> get() = streams.filter { TsPrograms.isVideo(it.streamType) }
    val audioStreams: List<TsStreamEntry> get() = streams.filter { TsPrograms.isAudio(it.streamType) }
    val hasAudio: Boolean get() = audioStreams.isNotEmpty()
    val hasVideo: Boolean get() = videoStreams.isNotEmpty()
}

internal object TsPrograms {
    private val VIDEO_TYPES = setOf(0x01, 0x02, 0x1B, 0x24)
    private val AUDIO_TYPES = setOf(0x03, 0x04, 0x0F, 0x11, 0x81, 0x87)

    fun isVideo(streamType: Int): Boolean = streamType in VIDEO_TYPES
    fun isAudio(streamType: Int): Boolean = streamType in AUDIO_TYPES
}

/** MPEG-2 section CRC-32 (ISO/IEC 13818-1 Annex A). */
internal object TsCrc {
    fun crc32(data: ByteArray, offset: Int, length: Int): Int {
        var crc = -1
        for (index in 0 until length) {
            crc = crc xor ((data[offset + index].toInt() and 0xFF) shl 24)
            repeat(8) {
                crc = if ((crc and 0x80000000.toInt()) != 0) {
                    (crc shl 1) xor 0x04C11DB7
                } else {
                    crc shl 1
                }
            }
        }
        return crc
    }
}

/** Minimal PAT/PMT reader for MPEG-TS segments: identifies the elementary PIDs and their kinds. */
internal object TsProgramParser {

    fun parse(ts: ByteArray): TsProgramInfo? {
        if (ts.size < 188) return null
        var pmtPid = -1
        var offset = 0
        while (offset + 188 <= ts.size && pmtPid < 0) {
            val packet = offset
            offset += 188
            if ((ts[packet].toInt() and 0xFF) != 0x47) continue
            val pusi = (ts[packet + 1].toInt() and 0x40) != 0
            val pid = ((ts[packet + 1].toInt() and 0x1F) shl 8) or (ts[packet + 2].toInt() and 0xFF)
            if (pid != 0 || !pusi) continue
            val payload = payloadStart(ts, packet) ?: continue
            val section = payload + 1 + (ts[payload].toInt() and 0xFF)
            if (section + 12 > packet + 188) continue
            if ((ts[section].toInt() and 0xFF) != 0x00) continue
            val sectionLength = ((ts[section + 1].toInt() and 0x0F) shl 8) or (ts[section + 2].toInt() and 0xFF)
            val end = minOf(packet + 188, section + 3 + sectionLength - 4)
            var entry = section + 8
            while (entry + 4 <= end) {
                val program = ((ts[entry].toInt() and 0xFF) shl 8) or (ts[entry + 1].toInt() and 0xFF)
                val mapped = ((ts[entry + 2].toInt() and 0x1F) shl 8) or (ts[entry + 3].toInt() and 0xFF)
                if (program != 0) {
                    pmtPid = mapped
                    break
                }
                entry += 4
            }
        }
        if (pmtPid <= 0) return null

        offset = 0
        while (offset + 188 <= ts.size) {
            val packet = offset
            offset += 188
            if ((ts[packet].toInt() and 0xFF) != 0x47) continue
            val pusi = (ts[packet + 1].toInt() and 0x40) != 0
            val pid = ((ts[packet + 1].toInt() and 0x1F) shl 8) or (ts[packet + 2].toInt() and 0xFF)
            if (pid != pmtPid || !pusi) continue
            val payload = payloadStart(ts, packet) ?: continue
            val section = payload + 1 + (ts[payload].toInt() and 0xFF)
            if (section + 12 > packet + 188) continue
            if ((ts[section].toInt() and 0xFF) != 0x02) continue
            val sectionLength = ((ts[section + 1].toInt() and 0x0F) shl 8) or (ts[section + 2].toInt() and 0xFF)
            val end = minOf(packet + 188, section + 3 + sectionLength - 4)
            val pcrPid = ((ts[section + 8].toInt() and 0x1F) shl 8) or (ts[section + 9].toInt() and 0xFF)
            val programInfoLength = ((ts[section + 10].toInt() and 0x0F) shl 8) or
                (ts[section + 11].toInt() and 0xFF)
            val streams = ArrayList<TsStreamEntry>()
            var cursor = section + 12 + programInfoLength
            while (cursor + 5 <= end) {
                val rawType = ts[cursor].toInt() and 0xFF
                val elementaryPid = ((ts[cursor + 1].toInt() and 0x1F) shl 8) or
                    (ts[cursor + 2].toInt() and 0xFF)
                val esInfoLength = ((ts[cursor + 3].toInt() and 0x0F) shl 8) or
                    (ts[cursor + 4].toInt() and 0xFF)
                val descriptorStart = cursor + 5
                val descriptorEnd = minOf(end, descriptorStart + esInfoLength)
                streams.add(
                    TsStreamEntry(
                        pid = elementaryPid,
                        streamType = normalizeStreamType(rawType, ts, descriptorStart, descriptorEnd),
                    ),
                )
                cursor += 5 + esInfoLength
            }
            return TsProgramInfo(
                pmtPid = pmtPid,
                pcrPid = pcrPid.takeIf { it in 1..0x1FFE },
                streams = streams,
            )
        }
        return null
    }

    private fun payloadStart(ts: ByteArray, packet: Int): Int? {
        val afc = (ts[packet + 3].toInt() ushr 4) and 0x03
        if ((afc and 0x01) == 0) return null
        var start = packet + 4
        if ((afc and 0x02) != 0) start += 1 + (ts[packet + 4].toInt() and 0xFF)
        return start.takeIf { it < packet + 188 }
    }

    /** Unified Streaming's private FairPlay kinds are normalised to standard H.264/AAC types. */
    private fun normalizeStreamType(
        streamType: Int,
        data: ByteArray,
        descriptorStart: Int,
        descriptorEnd: Int,
    ): Int {
        if (streamType != 0xDB && streamType != 0x06) return streamType
        var cursor = descriptorStart
        while (cursor + 2 <= descriptorEnd) {
            val tag = data[cursor].toInt() and 0xFF
            val length = data[cursor + 1].toInt() and 0xFF
            if (tag == 0x0F && length >= 4 && cursor + 6 <= descriptorEnd) {
                val format = String(data, cursor + 2, 4, Charsets.US_ASCII).lowercase()
                when (format) {
                    "zavc", "zav1" -> return 0x1B
                    "zaac", "zach", "zacp" -> return 0x0F
                }
            }
            cursor += 2 + length
        }
        return streamType
    }
}

/** Reads the Apple HLS packed-audio ID3 `PRIV` transport-stream timestamp (33-bit 90 kHz). */
internal object Id3Timestamp {

    private const val OWNER = "com.apple.streaming.transportStreamTimestamp"

    fun extract(data: ByteArray): Long? {
        var tagStart = 0
        while (tagStart + 10 <= data.size && isId3(data, tagStart)) {
            val version = data[tagStart + 3].toInt() and 0xFF
            val flags = data[tagStart + 5].toInt() and 0xFF
            val size = syncSafe(data, tagStart + 6)
            val tagEnd = minOf(data.size, tagStart + 10 + size + if ((flags and 0x10) != 0) 10 else 0)
            var pos = tagStart + 10
            while (pos + 10 <= tagEnd) {
                val id = String(data, pos, 4, Charsets.US_ASCII)
                val frameSize = if (version == 4) syncSafe(data, pos + 4) else int32(data, pos + 4)
                val frameStart = pos + 10
                val frameEnd = frameStart + frameSize
                if (frameSize < 0 || frameEnd > tagEnd) break
                if (id == "PRIV") {
                    val ownerEnd = findNul(data, frameStart, frameEnd)
                    if (ownerEnd > frameStart) {
                        val owner = String(data, frameStart, ownerEnd - frameStart, Charsets.US_ASCII)
                        if (owner == OWNER && frameEnd - (ownerEnd + 1) >= 8) {
                            return int64(data, frameEnd - 8) and 0x1FFFFFFFFL
                        }
                    }
                }
                pos = frameEnd
            }
            tagStart = tagEnd
            while (tagStart < data.size && data[tagStart].toInt() == 0) tagStart++
        }
        return null
    }

    private fun isId3(data: ByteArray, offset: Int): Boolean =
        data[offset] == 'I'.code.toByte() &&
            data[offset + 1] == 'D'.code.toByte() &&
            data[offset + 2] == '3'.code.toByte()

    private fun syncSafe(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0x7F) shl 21) or
            ((data[offset + 1].toInt() and 0x7F) shl 14) or
            ((data[offset + 2].toInt() and 0x7F) shl 7) or
            (data[offset + 3].toInt() and 0x7F)

    private fun int32(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)

    private fun int64(data: ByteArray, offset: Int): Long {
        var value = 0L
        for (index in 0 until 8) {
            value = (value shl 8) or (data[offset + index].toLong() and 0xFF)
        }
        return value
    }

    private fun findNul(data: ByteArray, start: Int, end: Int): Int {
        var index = start
        while (index < end) {
            if (data[index].toInt() == 0) return index
            index++
        }
        return -1
    }
}

/**
 * Writes video and a separate audio rendition into one transport stream.
 *
 * The source playlists each have their own single-stream PAT/PMT; the writer discards those,
 * publishes a combined PAT/PMT listing every video and audio PID, and copies the media packets
 * (renumbering colliding audio PIDs). ADTS audio frames from a packed-audio rendition are wrapped
 * into PES packets carrying the ID3 timestamp from each segment before being packetised.
 */
internal class CombinedTsWriter(
    private val output: RecordingOutput,
    video: TsProgramInfo,
    audio: TsProgramInfo?,
    private val adtsAudio: Boolean,
) {

    private class TimedChunk(val timestamp90: Long, val packets: List<ByteArray>)

    private val lock = Any()
    private val programNumber = 1
    private val videoStreams: List<TsStreamEntry> = video.streams
    private val videoPids: Set<Int> = video.streams.map { it.pid }.toSet()
    private val usedPids = HashSet<Int>()
    private val pmtPid: Int
    private val pcrPid: Int
    private val audioStreams: List<TsStreamEntry>
    private val audioPidRemap: Map<Int, Int>
    private val adtsPid: Int
    private val pidCc = HashMap<Int, Int>()
    private var patCc = 0
    private var pmtCc = 0
    private var adtsLastPts: Long? = null
    private var sinceTables = 0
    private val dualTrack: Boolean
    private val videoChunks = ArrayDeque<TimedChunk>()
    private val audioChunks = ArrayDeque<TimedChunk>()
    private var lastVideoTimestamp90 = 0L
    private var lastAudioTimestamp90 = 0L

    init {
        usedPids.addAll(videoPids)
        var candidate = 0x0100
        while (candidate in usedPids) candidate++
        pmtPid = candidate
        usedPids.add(pmtPid)
        pcrPid = video.pcrPid?.takeIf { it in videoPids }
            ?: videoPids.firstOrNull()
            ?: 0x0101
        if (adtsAudio) {
            var audioPid = 0x0101
            while (audioPid in usedPids) audioPid++
            adtsPid = audioPid
            usedPids.add(adtsPid)
            audioStreams = listOf(TsStreamEntry(adtsPid, 0x0F))
            audioPidRemap = emptyMap()
        } else {
            adtsPid = -1
            val remap = HashMap<Int, Int>()
            val entries = ArrayList<TsStreamEntry>()
            audio?.streams?.forEach { entry ->
                var mapped = entry.pid
                if (mapped in usedPids) {
                    var next = 0x0100
                    while (next in usedPids) next++
                    mapped = next
                }
                usedPids.add(mapped)
                remap[entry.pid] = mapped
                entries.add(TsStreamEntry(mapped, entry.streamType))
            }
            audioPidRemap = remap
            audioStreams = entries
        }
        dualTrack = videoStreams.isNotEmpty() && audioStreams.isNotEmpty()
    }

    /** Writes the combined PAT/PMT pair before any media packets. */
    fun start() {
        synchronized(lock) { writeTables() }
    }

    fun flush() {
        synchronized(lock) {
            drainChunks(flushAll = true)
            output.flush()
        }
    }

    fun writeVideo(segmentTs: ByteArray) {
        synchronized(lock) {
            val packets = filterPackets(segmentTs, videoPids, null)
            if (!dualTrack) {
                emitPackets(packets)
                output.flush()
                return
            }
            splitIntoChunks(packets, videoChunks, isVideo = true)
            drainChunks(flushAll = false)
            output.flush()
        }
    }

    fun writeAudioTs(segmentTs: ByteArray) {
        synchronized(lock) {
            val packets = filterPackets(segmentTs, audioPidRemap.keys, audioPidRemap)
            if (!dualTrack) {
                emitPackets(packets)
                output.flush()
                return
            }
            splitIntoChunks(packets, audioChunks, isVideo = false)
            drainChunks(flushAll = false)
            output.flush()
        }
    }

    /**
     * Parses an ADTS segment (ID3 prefix + frames), wraps it in PES packets with the segment's
     * transport-stream timestamp and emits the resulting TS packets.
     */
    fun writeAdts(segment: ByteArray) {
        synchronized(lock) {
            val timestamp = Id3Timestamp.extract(segment)
            val frames = ArrayList<Pair<Int, Int>>()
            var cursor = SampleAesAdtsDecryptor.skipId3(segment, 0)
            var sampleRate = 48_000
            var firstFrame = true
            while (cursor + 7 <= segment.size) {
                if (!SampleAesAdtsDecryptor.isAdtsSync(segment, cursor)) {
                    cursor++
                    continue
                }
                val headerLength = if ((segment[cursor + 1].toInt() and 0x01) == 1) 7 else 9
                val frameLength = ((segment[cursor + 3].toInt() and 0x03) shl 11) or
                    ((segment[cursor + 4].toInt() and 0xFF) shl 3) or
                    ((segment[cursor + 5].toInt() and 0xE0) ushr 5)
                if (frameLength < headerLength || cursor + frameLength > segment.size) break
                if (firstFrame) {
                    val index = (segment[cursor + 2].toInt() ushr 2) and 0x0F
                    if (index in SAMPLE_RATES.indices) sampleRate = SAMPLE_RATES[index]
                    firstFrame = false
                }
                frames.add(cursor to frameLength)
                cursor += frameLength
            }
            if (frames.isEmpty()) return

            val basePts = (timestamp ?: adtsLastPts ?: 0L) and 0x1FFFFFFFFL
            var framesBefore = 0L
            var chunk = ByteArrayOutputStream()
            var chunkFrames = 0

            fun flushChunk() {
                if (chunkFrames == 0) return
                val pts = (basePts + framesBefore * 1024L * 90_000L / sampleRate) and 0x1FFFFFFFFL
                val packets = packetizePes(adtsPid, buildPes(0xC0, pts, chunk.toByteArray()))
                if (dualTrack) {
                    lastAudioTimestamp90 = pts
                    audioChunks.addLast(TimedChunk(pts, packets))
                } else {
                    emitPackets(packets)
                }
                framesBefore += chunkFrames
                chunk = ByteArrayOutputStream()
                chunkFrames = 0
            }

            frames.forEach { (offset, length) ->
                if (chunkFrames >= MAX_ADTS_FRAMES_PER_PES || chunk.size() + length > MAX_PES_PAYLOAD) flushChunk()
                chunk.write(segment, offset, length)
                chunkFrames++
            }
            flushChunk()
            adtsLastPts = (basePts + framesBefore * 1024L * 90_000L / sampleRate) and 0x1FFFFFFFFL
            if (dualTrack) drainChunks(flushAll = false)
            output.flush()
        }
    }

    private fun filterPackets(
        segmentTs: ByteArray,
        keepPids: Set<Int>,
        remap: Map<Int, Int>?,
    ): List<ByteArray> {
        val packets = ArrayList<ByteArray>(segmentTs.size / 188 + 1)
        var offset = 0
        while (offset + 188 <= segmentTs.size) {
            if ((segmentTs[offset].toInt() and 0xFF) != 0x47) {
                offset++
                continue
            }
            val pid = ((segmentTs[offset + 1].toInt() and 0x1F) shl 8) or
                (segmentTs[offset + 2].toInt() and 0xFF)
            if (pid in keepPids) {
                val mapped = remap?.get(pid)
                val packet = segmentTs.copyOfRange(offset, offset + 188)
                if (mapped != null && mapped != pid) {
                    packet[1] = (((packet[1].toInt() and 0xE0) or ((mapped ushr 8) and 0x1F))).toByte()
                    packet[2] = (mapped and 0xFF).toByte()
                }
                packets.add(packet)
            }
            offset += 188
        }
        return packets
    }

    private fun splitIntoChunks(
        packets: List<ByteArray>,
        target: ArrayDeque<TimedChunk>,
        isVideo: Boolean,
    ) {
        if (packets.isEmpty()) return
        var current = ArrayList<ByteArray>()
        var currentTs = if (isVideo) lastVideoTimestamp90 else lastAudioTimestamp90
        for (pkt in packets) {
            val pusi = (pkt[1].toInt() and 0x40) != 0
            val ts = if (pusi) extractPesDtsOrPts(pkt) else null
            if (pusi && current.isNotEmpty()) {
                target.addLast(TimedChunk(currentTs, current))
                current = ArrayList()
            }
            if (ts != null) currentTs = ts
            current.add(pkt)
        }
        if (current.isNotEmpty()) {
            target.addLast(TimedChunk(currentTs, current))
        }
        if (isVideo) lastVideoTimestamp90 = currentTs else lastAudioTimestamp90 = currentTs
    }

    private fun extractPesDtsOrPts(packet: ByteArray): Long? {
        val afc = (packet[3].toInt() ushr 4) and 0x03
        if ((afc and 0x01) == 0) return null
        val start = 4 + if ((afc and 0x02) != 0) 1 + (packet[4].toInt() and 0xFF) else 0
        if (start + 14 > 188) return null
        if (packet[start] != 0.toByte() || packet[start + 1] != 0.toByte() || packet[start + 2] != 1.toByte()) {
            return null
        }
        val flags = packet[start + 7].toInt() and 0xC0
        if (flags == 0xC0 && start + 19 <= 188) return read33Timestamp(packet, start + 14)
        if ((flags and 0x80) != 0) return read33Timestamp(packet, start + 9)
        return null
    }

    private fun read33Timestamp(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0x0E) shl 29) or
            ((data[offset + 1].toLong() and 0xFF) shl 22) or
            ((data[offset + 2].toLong() and 0xFE) shl 14) or
            ((data[offset + 3].toLong() and 0xFF) shl 7) or
            ((data[offset + 4].toLong() and 0xFE) ushr 1)

    private fun drainChunks(flushAll: Boolean) {
        while (videoChunks.isNotEmpty() && audioChunks.isNotEmpty()) {
            val v = videoChunks.first()
            val a = audioChunks.first()
            if (tsDiff90(v.timestamp90, a.timestamp90) <= 0L) {
                emitPackets(videoChunks.removeFirst().packets)
            } else {
                emitPackets(audioChunks.removeFirst().packets)
            }
        }
        if (flushAll) {
            while (videoChunks.isNotEmpty()) emitPackets(videoChunks.removeFirst().packets)
            while (audioChunks.isNotEmpty()) emitPackets(audioChunks.removeFirst().packets)
            return
        }
        while (videoChunks.size > MAX_INTERLEAVE_CHUNKS) emitPackets(videoChunks.removeFirst().packets)
        while (audioChunks.size > MAX_INTERLEAVE_CHUNKS) emitPackets(audioChunks.removeFirst().packets)
    }

    private fun tsDiff90(a: Long, b: Long): Long = (((a - b) shl 31) shr 31)

    private fun emitPackets(packets: List<ByteArray>) {
        for (pkt in packets) {
            val pid = ((pkt[1].toInt() and 0x1F) shl 8) or (pkt[2].toInt() and 0xFF)
            val afc = (pkt[3].toInt() ushr 4) and 0x03
            if ((afc and 0x01) != 0) {
                val cc = pidCc[pid] ?: 0
                pkt[3] = ((pkt[3].toInt() and 0xF0) or cc).toByte()
                pidCc[pid] = (cc + 1) and 0x0F
            }
            output.write(pkt)
            sinceTables++
            if (sinceTables >= TABLES_EVERY_PACKETS) writeTables()
        }
    }

    private fun writeTables() {
        writeSectionPacket(0, patSection(), patCc)
        patCc = (patCc + 1) and 0x0F
        writeSectionPacket(pmtPid, pmtSection(), pmtCc)
        pmtCc = (pmtCc + 1) and 0x0F
        sinceTables = 0
    }

    private fun writeSectionPacket(pid: Int, section: ByteArray, cc: Int) {
        val packet = ByteArray(188) { 0xFF.toByte() }
        packet[0] = 0x47
        packet[1] = (0x40 or ((pid ushr 8) and 0x1F)).toByte()
        packet[2] = (pid and 0xFF).toByte()
        packet[3] = (0x10 or (cc and 0x0F)).toByte()
        packet[4] = 0x00 // pointer_field
        System.arraycopy(section, 0, packet, 5, section.size)
        output.write(packet)
    }

    private fun patSection(): ByteArray {
        val section = ByteArray(16)
        val sectionLength = 13
        section[0] = 0x00
        section[1] = (0xB0 or ((sectionLength ushr 8) and 0x0F)).toByte()
        section[2] = (sectionLength and 0xFF).toByte()
        section[3] = 0x00
        section[4] = 0x01
        section[5] = 0xC1.toByte()
        section[6] = 0x00
        section[7] = 0x00
        section[8] = 0x00
        section[9] = programNumber.toByte()
        section[10] = (0xE0 or ((pmtPid ushr 8) and 0x1F)).toByte()
        section[11] = (pmtPid and 0xFF).toByte()
        writeCrc(section, 12)
        return section
    }

    private fun pmtSection(): ByteArray {
        val entries = videoStreams + audioStreams
        val sectionLength = 9 + entries.size * 5 + 4
        val section = ByteArray(3 + sectionLength)
        section[0] = 0x02
        section[1] = (0xB0 or ((sectionLength ushr 8) and 0x0F)).toByte()
        section[2] = (sectionLength and 0xFF).toByte()
        section[3] = 0x00
        section[4] = programNumber.toByte()
        section[5] = 0xC1.toByte()
        section[6] = 0x00
        section[7] = 0x00
        section[8] = (0xE0 or ((pcrPid ushr 8) and 0x1F)).toByte()
        section[9] = (pcrPid and 0xFF).toByte()
        section[10] = 0xF0.toByte()
        section[11] = 0x00
        var pos = 12
        entries.forEach { entry ->
            section[pos] = entry.streamType.toByte()
            section[pos + 1] = (0xE0 or ((entry.pid ushr 8) and 0x1F)).toByte()
            section[pos + 2] = (entry.pid and 0xFF).toByte()
            section[pos + 3] = 0xF0.toByte()
            section[pos + 4] = 0x00
            pos += 5
        }
        writeCrc(section, pos)
        return section
    }

    private fun writeCrc(section: ByteArray, crcOffset: Int) {
        val crc = TsCrc.crc32(section, 0, crcOffset)
        section[crcOffset] = ((crc ushr 24) and 0xFF).toByte()
        section[crcOffset + 1] = ((crc ushr 16) and 0xFF).toByte()
        section[crcOffset + 2] = ((crc ushr 8) and 0xFF).toByte()
        section[crcOffset + 3] = (crc and 0xFF).toByte()
    }

    private fun packetizePes(pid: Int, pes: ByteArray): List<ByteArray> {
        val packets = ArrayList<ByteArray>(pes.size / 184 + 2)
        var offset = 0
        var first = true
        while (offset < pes.size) {
            val remaining = pes.size - offset
            val packet = ByteArray(188) { 0xFF.toByte() }
            packet[0] = 0x47
            packet[1] = ((if (first) 0x40 else 0x00) or ((pid ushr 8) and 0x1F)).toByte()
            packet[2] = (pid and 0xFF).toByte()
            val payloadSize: Int
            if (remaining < 184) {
                val adaptationLength = 183 - remaining
                packet[3] = 0x30.toByte()
                packet[4] = adaptationLength.toByte()
                if (adaptationLength > 0) packet[5] = 0x00
                payloadSize = remaining
                System.arraycopy(pes, offset, packet, 5 + adaptationLength, payloadSize)
            } else {
                packet[3] = 0x10.toByte()
                payloadSize = 184
                System.arraycopy(pes, offset, packet, 4, payloadSize)
            }
            packets.add(packet)
            offset += payloadSize
            first = false
        }
        return packets
    }

    private fun buildPes(streamId: Int, pts: Long, es: ByteArray): ByteArray {
        val headerLength = 5
        val pesLength = 3 + headerLength + es.size
        val out = ByteArray(9 + headerLength + es.size)
        out[0] = 0
        out[1] = 0
        out[2] = 1
        out[3] = streamId.toByte()
        out[4] = ((pesLength ushr 8) and 0xFF).toByte()
        out[5] = (pesLength and 0xFF).toByte()
        out[6] = 0x80.toByte()
        out[7] = 0x80.toByte()
        out[8] = headerLength.toByte()
        out[9] = (0x21L or ((pts ushr 29) and 0x0EL) or 1L).toInt().toByte()
        out[10] = ((pts ushr 22) and 0xFF).toByte()
        out[11] = (((pts ushr 14) and 0xFE) or 1L).toByte()
        out[12] = ((pts ushr 7) and 0xFF).toByte()
        out[13] = (((pts shl 1) and 0xFE) or 1L).toByte()
        System.arraycopy(es, 0, out, 14, es.size)
        return out
    }

    private companion object {
        const val TABLES_EVERY_PACKETS = 40
        const val MAX_PES_PAYLOAD = 60_000
        const val MAX_ADTS_FRAMES_PER_PES = 8
        const val MAX_INTERLEAVE_CHUNKS = 300
        val SAMPLE_RATES = intArrayOf(
            96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350,
        )
    }
}
