package com.letstv.app.data.recording

/**
 * Writes elementary video/audio access units into a single MPEG-TS program.
 *
 * The recorder remuxes fragmented MP4 tracks (DASH, SmoothStreaming) into one transport stream:
 * H.264/HEVC access units arrive as Annex-B byte streams, AAC as complete ADTS frames, AC-3/E-AC-3
 * and MP3 as raw frames. Every PES carries 90 kHz PTS/DTS; the video PID also carries a PCR in
 * its first packet (an audio-only program places PCR on the audio PID every 40 ms). PAT/PMT are
 * repeated every 40 media packets so a player joining the file mid-way still finds the program.
 */
internal class RecordingTsWriter(
    private val output: RecordingOutput,
    videoStreamType: Int?,
    audioStreamType: Int?,
) {

    private class PidState(val pid: Int) {
        var cc: Int = 0
    }

    private val videoPidState = if (videoStreamType != null) PidState(VIDEO_PID) else null
    private val audioPidState = if (audioStreamType != null) PidState(AUDIO_PID) else null
    private val pmtPidState = PidState(PMT_PID)
    private val patPidState = PidState(0)
    private val pcrPid = if (videoStreamType != null) VIDEO_PID else AUDIO_PID
    private val streams: List<TsStreamEntry> = buildList {
        if (videoStreamType != null) add(TsStreamEntry(VIDEO_PID, videoStreamType))
        if (audioStreamType != null) add(TsStreamEntry(AUDIO_PID, audioStreamType))
    }
    private var sinceTables = 0
    private var lastAudioPcr: Long = -1L

    init {
        require(streams.isNotEmpty()) { "A transport stream needs at least one elementary stream." }
    }

    /** Writes the opening PAT/PMT pair. */
    fun start() {
        writeTables()
    }

    /** Writes one Annex-B video access unit (parameter sets included on sync samples). */
    fun writeVideo(data: ByteArray, pts: Long, dts: Long) {
        val pid = videoPidState ?: return
        if (data.isEmpty()) return
        writePes(pid, 0xE0, pts, dts, data, pcrValue = dts, unboundedLength = true)
    }

    /** Writes one complete audio frame (ADTS, AC-3 sync frame or MP3 frame) with its PTS. */
    fun writeAudio(data: ByteArray, pts: Long) {
        val pid = audioPidState ?: return
        if (data.isEmpty()) return
        val pcr = if (videoPidState == null && (lastAudioPcr < 0 || pts - lastAudioPcr >= PCR_INTERVAL_TICKS)) {
            lastAudioPcr = pts
            pts
        } else {
            null
        }
        writePes(pid, audioStreamId, pts, dts = null, data = data, pcrValue = pcr, unboundedLength = false)
    }

    fun flush() {
        output.flush()
    }

    private val audioStreamId: Int
        get() = when (streams.firstOrNull { it.pid == AUDIO_PID }?.streamType) {
            0x81, 0x87 -> 0xBD
            else -> 0xC0
        }

    private fun writePes(
        pid: PidState,
        streamId: Int,
        pts: Long,
        dts: Long?,
        data: ByteArray,
        pcrValue: Long?,
        unboundedLength: Boolean,
    ) {
        val pes = buildPes(streamId, pts, dts, data, unboundedLength)
        var offset = 0
        var first = true
        while (offset < pes.size) {
            val remaining = pes.size - offset
            val pcrHere = first && pcrValue != null
            val payloadNow: Int
            val hasAdaptation: Boolean
            val adaptationLength: Int
            if (pcrHere) {
                hasAdaptation = true
                payloadNow = minOf(remaining, 176)
                adaptationLength = 183 - payloadNow
            } else if (remaining >= 184) {
                hasAdaptation = false
                payloadNow = 184
                adaptationLength = 0
            } else {
                hasAdaptation = true
                payloadNow = remaining
                adaptationLength = 183 - payloadNow
            }
            val packet = ByteArray(188) { 0xFF.toByte() }
            packet[0] = 0x47
            packet[1] = ((if (first) 0x40 else 0x00) or ((pid.pid ushr 8) and 0x1F)).toByte()
            packet[2] = (pid.pid and 0xFF).toByte()
            if (!hasAdaptation) {
                packet[3] = (0x10 or (pid.cc and 0x0F)).toByte()
                System.arraycopy(pes, offset, packet, 4, payloadNow)
            } else {
                packet[3] = (0x30 or (pid.cc and 0x0F)).toByte()
                packet[4] = adaptationLength.toByte()
                if (adaptationLength >= 1) {
                    packet[5] = (if (pcrHere) 0x10 else 0x00).toByte()
                    if (pcrHere) writePcr(packet, 6, pcrValue)
                }
                System.arraycopy(pes, offset, packet, 5 + adaptationLength, payloadNow)
            }
            output.write(packet)
            pid.cc = (pid.cc + 1) and 0x0F
            sinceTables++
            if (sinceTables >= TABLES_EVERY_PACKETS) writeTables()
            offset += payloadNow
            first = false
        }
    }

    private fun buildPes(
        streamId: Int,
        pts: Long,
        dts: Long?,
        payload: ByteArray,
        unboundedLength: Boolean,
    ): ByteArray {
        val hasDts = dts != null && wrap33(dts) != wrap33(pts)
        val headerDataLength = if (hasDts) 10 else 5
        val pesLength = 3 + headerDataLength + payload.size
        val bounded = !unboundedLength && pesLength <= 0xFFFF
        val out = ByteArray(9 + headerDataLength + payload.size)
        out[0] = 0
        out[1] = 0
        out[2] = 1
        out[3] = streamId.toByte()
        val length = if (bounded) pesLength else 0
        out[4] = ((length ushr 8) and 0xFF).toByte()
        out[5] = (length and 0xFF).toByte()
        out[6] = 0x80.toByte()
        out[7] = (if (hasDts) 0xC0 else 0x80).toByte()
        out[8] = headerDataLength.toByte()
        writeTimestamp(out, 9, if (hasDts) 0x30 else 0x20, pts)
        if (hasDts) writeTimestamp(out, 14, 0x10, dts)
        System.arraycopy(payload, 0, out, 9 + headerDataLength, payload.size)
        return out
    }

    private fun writeTimestamp(out: ByteArray, offset: Int, prefix: Int, value: Long) {
        val v = wrap33(value)
        out[offset] = (((prefix and 0xF0) or (((v ushr 30) and 0x07).toInt() shl 1) or 1) and 0xFF).toByte()
        out[offset + 1] = ((v ushr 22) and 0xFF).toByte()
        out[offset + 2] = ((((v ushr 15) and 0x7F) shl 1) or 1).toByte()
        out[offset + 3] = ((v ushr 7) and 0xFF).toByte()
        out[offset + 4] = (((v and 0x7F) shl 1) or 1).toByte()
    }

    private fun wrap33(value: Long): Long = value and 0x1FFFFFFFFL

    private fun writePcr(packet: ByteArray, offset: Int, value: Long) {
        val base = wrap33(value)
        packet[offset] = ((base ushr 25) and 0xFF).toByte()
        packet[offset + 1] = ((base ushr 17) and 0xFF).toByte()
        packet[offset + 2] = ((base ushr 9) and 0xFF).toByte()
        packet[offset + 3] = ((base ushr 1) and 0xFF).toByte()
        packet[offset + 4] = (((base and 1L) shl 7) or 0x7EL).toByte()
        packet[offset + 5] = 0
    }

    private fun writeTables() {
        writeSectionPacket(patPidState, patSection())
        writeSectionPacket(pmtPidState, pmtSection())
        sinceTables = 0
    }

    private fun writeSectionPacket(pid: PidState, section: ByteArray) {
        val packet = ByteArray(188) { 0xFF.toByte() }
        packet[0] = 0x47
        packet[1] = (0x40 or ((pid.pid ushr 8) and 0x1F)).toByte()
        packet[2] = (pid.pid and 0xFF).toByte()
        packet[3] = (0x10 or (pid.cc and 0x0F)).toByte()
        packet[4] = 0x00
        System.arraycopy(section, 0, packet, 5, section.size)
        output.write(packet)
        pid.cc = (pid.cc + 1) and 0x0F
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
        section[9] = 0x01
        section[10] = (0xE0 or ((PMT_PID ushr 8) and 0x1F)).toByte()
        section[11] = (PMT_PID and 0xFF).toByte()
        writeCrc(section, 12)
        return section
    }

    private fun pmtSection(): ByteArray {
        val sectionLength = 9 + streams.size * 5 + 4
        val section = ByteArray(3 + sectionLength)
        section[0] = 0x02
        section[1] = (0xB0 or ((sectionLength ushr 8) and 0x0F)).toByte()
        section[2] = (sectionLength and 0xFF).toByte()
        section[3] = 0x00
        section[4] = 0x01
        section[5] = 0xC1.toByte()
        section[6] = 0x00
        section[7] = 0x00
        section[8] = (0xE0 or ((pcrPid ushr 8) and 0x1F)).toByte()
        section[9] = (pcrPid and 0xFF).toByte()
        section[10] = 0xF0.toByte()
        section[11] = 0x00
        var pos = 12
        streams.forEach { entry ->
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

    private companion object {
        const val VIDEO_PID = 0x0100
        const val AUDIO_PID = 0x0101
        const val PMT_PID = 0x1000
        const val TABLES_EVERY_PACKETS = 40
        const val PCR_INTERVAL_TICKS = 3_600L // 40 ms at 90 kHz
    }
}
