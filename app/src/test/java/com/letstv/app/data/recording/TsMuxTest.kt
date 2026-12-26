package com.letstv.app.data.recording

import com.letstv.app.data.player.SampleAesTestTs
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TsMuxTest {

    // ------------------------------------------------------------------ helpers

    private fun id3WithTimestamp(timestamp: Long): ByteArray {
        val owner = "com.apple.streaming.transportStreamTimestamp".toByteArray(Charsets.US_ASCII)
        val privPayload = owner + byteArrayOf(0) + byteArrayOf(
            ((timestamp ushr 56) and 0xFF).toByte(),
            ((timestamp ushr 48) and 0xFF).toByte(),
            ((timestamp ushr 40) and 0xFF).toByte(),
            ((timestamp ushr 32) and 0xFF).toByte(),
            ((timestamp ushr 24) and 0xFF).toByte(),
            ((timestamp ushr 16) and 0xFF).toByte(),
            ((timestamp ushr 8) and 0xFF).toByte(),
            (timestamp and 0xFF).toByte(),
        )
        val frameSize = privPayload.size
        val frame = ByteArray(10 + frameSize)
        "PRIV".toByteArray(Charsets.US_ASCII).copyInto(frame, 0)
        // v2.4 frame size is syncsafe.
        frame[4] = ((frameSize ushr 21) and 0x7F).toByte()
        frame[5] = ((frameSize ushr 14) and 0x7F).toByte()
        frame[6] = ((frameSize ushr 7) and 0x7F).toByte()
        frame[7] = (frameSize and 0x7F).toByte()
        frame[8] = 0
        frame[9] = 0
        privPayload.copyInto(frame, 10)
        val tagSize = frame.size
        val tag = ByteArray(10 + tagSize)
        tag[0] = 'I'.code.toByte()
        tag[1] = 'D'.code.toByte()
        tag[2] = '3'.code.toByte()
        tag[3] = 4
        tag[4] = 0
        tag[5] = 0
        tag[6] = ((tagSize ushr 21) and 0x7F).toByte()
        tag[7] = ((tagSize ushr 14) and 0x7F).toByte()
        tag[8] = ((tagSize ushr 7) and 0x7F).toByte()
        tag[9] = (tagSize and 0x7F).toByte()
        frame.copyInto(tag, 10)
        return tag
    }

    private fun adtsFrame(payloadSize: Int, seed: Int): ByteArray {
        val frameLength = 7 + payloadSize
        val frame = ByteArray(frameLength)
        frame[0] = 0xFF.toByte()
        frame[1] = 0xF1.toByte()
        frame[2] = 0x4C.toByte()
        frame[3] = (0x80 or ((frameLength ushr 11) and 0x03)).toByte()
        frame[4] = ((frameLength ushr 3) and 0xFF).toByte()
        frame[5] = (((frameLength and 0x07) shl 5) or 0x1F).toByte()
        frame[6] = 0xFC.toByte()
        for (i in 7 until frameLength) frame[i] = ((seed * 31 + i * 7) and 0xFF).toByte()
        return frame
    }

    private class ExtractedPes(val header: ByteArray, val es: ByteArray)

    private fun extractPesPackets(ts: ByteArray, pidWanted: Int): List<ExtractedPes> {
        val result = ArrayList<ExtractedPes>()
        var current = ByteArrayOutputStream()
        var started = false
        var offset = 0
        while (offset + 188 <= ts.size) {
            val packet = ts.copyOfRange(offset, offset + 188)
            offset += 188
            val pid = ((packet[1].toInt() and 0x1F) shl 8) or (packet[2].toInt() and 0xFF)
            if (pid != pidWanted) continue
            val pusi = (packet[1].toInt() and 0x40) != 0
            val afc = (packet[3].toInt() ushr 4) and 0x03
            var start = 4
            if ((afc and 0x02) != 0) start += 1 + (packet[4].toInt() and 0xFF)
            if ((afc and 0x01) == 0 || start >= 188) continue
            if (pusi) {
                if (started) result.add(decode(current.toByteArray()))
                current = ByteArrayOutputStream()
                started = true
            }
            if (started) current.write(packet, start, 188 - start)
        }
        if (started) result.add(decode(current.toByteArray()))
        return result
    }

    private fun decode(pes: ByteArray): ExtractedPes {
        val headerDataLength = pes[8].toInt() and 0xFF
        val esStart = 9 + headerDataLength
        val pesLength = ((pes[4].toInt() and 0xFF) shl 8) or (pes[5].toInt() and 0xFF)
        val esEnd = if (pesLength > 0) minOf(pes.size, 6 + pesLength) else pes.size
        return ExtractedPes(pes.copyOfRange(0, esStart), pes.copyOfRange(esStart, esEnd))
    }

    private fun ptsFromPesHeader(header: ByteArray): Long {
        val base = 9
        return (((header[base].toLong() and 0x0E) shl 29) or
            ((header[base + 1].toLong() and 0xFF) shl 22) or
            ((header[base + 2].toLong() and 0xFE) shl 14) or
            ((header[base + 3].toLong() and 0xFF) shl 7) or
            ((header[base + 4].toLong() and 0xFE) ushr 1))
    }

    // ------------------------------------------------------------------ tests

    @Test
    fun id3PrivTimestampIsExtracted() {
        val timestamp = 0x0000000123456789L
        val tag = id3WithTimestamp(timestamp)
        assertEquals(timestamp, Id3Timestamp.extract(tag + adtsFrame(64, 1)))
        assertEquals(0x1FFFFFFFFL, Id3Timestamp.extract(id3WithTimestamp(-1L)))
    }

    @Test
    fun tsProgramParserReadsPatPmtAndNormalisesPrivateTypes() {
        val ts = SampleAesTestTs.patAndPmt(streamType = 0xDB, registration = "zavc")
        val info = TsProgramParser.parse(ts)
        assertNotNull(info)
        assertEquals(SampleAesTestTs.PMT_PID, info!!.pmtPid)
        assertEquals(1, info.streams.size)
        assertEquals(SampleAesTestTs.VIDEO_PID, info.streams[0].pid)
        assertEquals(0x1B, info.streams[0].streamType)
        assertTrue(info.videoStreams.isNotEmpty())
        assertTrue(info.audioStreams.isEmpty())
    }

    private fun buildVideoTs(payloadByte: Int): Pair<ByteArray, ByteArray> {
        val es = ByteArray(300) { payloadByte.toByte() }
        val pes = SampleAesTestTs.pesBytes(0xE0, es, pts = 90_000L, bounded = false)
        val packets = SampleAesTestTs.packetize(0x21, pes)
        val sink = ByteArrayOutputStream()
        sink.write(SampleAesTestTs.patAndPmt(streamType = 0x1B, elementaryPid = 0x21))
        packets.forEach(sink::write)
        return sink.toByteArray() to es
    }

    @Test
    fun combinedWriterRemapsCollidingAudioPidsAndPublishesBothStreams() {
        val (videoTs, videoEs) = buildVideoTs(0x33)
        // Audio TS uses the same elementary PID 0x21 as the video; it must be remapped.
        val audioEs = ByteArray(120) { 0x22.toByte() }
        val audioPes = SampleAesTestTs.pesBytes(0xC0, audioEs, pts = 90_000L, bounded = true)
        val audioSink = ByteArrayOutputStream()
        audioSink.write(SampleAesTestTs.patAndPmt(streamType = 0x0F, elementaryPid = 0x21))
        SampleAesTestTs.packetize(0x21, audioPes).forEach(audioSink::write)
        val audioTs = audioSink.toByteArray()
        val videoInfo = TsProgramParser.parse(videoTs)!!
        val audioInfo = TsProgramParser.parse(audioTs)!!

        val buffer = ByteArrayOutputStream()
        val output = RecordingOutput("rec.ts", "file:///rec.ts", "ts", isAppend = false, stream = buffer)
        val writer = CombinedTsWriter(output, videoInfo, audioInfo, adtsAudio = false)
        writer.start()
        writer.writeVideo(videoTs)
        writer.writeAudioTs(audioTs)
        writer.flush()

        val combined = buffer.toByteArray()
        assertTrue(SampleAesTestTs.allSyncValid(combined))
        val parsed = TsProgramParser.parse(combined)
        assertNotNull(parsed)
        assertEquals(2, parsed!!.streams.size)
        val video = parsed.streams.first { it.streamType == 0x1B }
        val audio = parsed.streams.first { it.streamType == 0x0F }
        assertEquals(0x21, video.pid)
        assertEquals(0x0101, audio.pid)

        val videoPes = extractPesPackets(combined, video.pid)
        assertEquals(1, videoPes.size)
        assertArrayEquals(videoEs, videoPes[0].es)
        val audioPesOut = extractPesPackets(combined, audio.pid)
        assertEquals(1, audioPesOut.size)
        assertArrayEquals(audioEs, audioPesOut[0].es)
    }

    @Test
    fun combinedWriterWrapsAdtsFramesWithIdTimestamp() {
        val (videoTs, _) = buildVideoTs(0x33)
        val videoInfo = TsProgramParser.parse(videoTs)!!
        val timestamp = 0x00000000DEADBEEFL and 0x1FFFFFFFFL
        val frame1 = adtsFrame(90, 1)
        val frame2 = adtsFrame(120, 2)
        val adtsSegment = id3WithTimestamp(timestamp) + frame1 + frame2

        val buffer = ByteArrayOutputStream()
        val output = RecordingOutput("rec.ts", "file:///rec.ts", "ts", isAppend = false, stream = buffer)
        val writer = CombinedTsWriter(output, videoInfo, null, adtsAudio = true)
        writer.start()
        writer.writeVideo(videoTs)
        writer.writeAdts(adtsSegment)
        writer.flush()

        val combined = buffer.toByteArray()
        assertTrue(SampleAesTestTs.allSyncValid(combined))
        val parsed = TsProgramParser.parse(combined)!!
        val audio = parsed.streams.first { it.streamType == 0x0F }
        val pes = extractPesPackets(combined, audio.pid)
        assertEquals(1, pes.size)
        assertEquals(timestamp, ptsFromPesHeader(pes[0].header))
        assertArrayEquals(frame1 + frame2, pes[0].es)
    }

    @Test
    fun patAndPmtCarryValidCrc() {
        val videoInfo = TsProgramInfo(
            pmtPid = 0x20,
            pcrPid = 0x21,
            streams = listOf(TsStreamEntry(0x21, 0x1B)),
        )
        val buffer = ByteArrayOutputStream()
        val output = RecordingOutput("rec.ts", "file:///rec.ts", "ts", isAppend = false, stream = buffer)
        val writer = CombinedTsWriter(output, videoInfo, null, adtsAudio = true)
        writer.start()
        val combined = buffer.toByteArray()
        val patPacket = combined.copyOfRange(0, 188)
        val sectionStart = 5 // pointer_field 0
        val sectionLength = ((patPacket[sectionStart + 1].toInt() and 0x0F) shl 8) or
            (patPacket[sectionStart + 2].toInt() and 0xFF)
        val crcOffset = sectionStart + 3 + sectionLength - 4
        val expected = TsCrc.crc32(patPacket, sectionStart, crcOffset - sectionStart)
        val actual = ((patPacket[crcOffset].toInt() and 0xFF) shl 24) or
            ((patPacket[crcOffset + 1].toInt() and 0xFF) shl 16) or
            ((patPacket[crcOffset + 2].toInt() and 0xFF) shl 8) or
            (patPacket[crcOffset + 3].toInt() and 0xFF)
        assertEquals(expected, actual)
    }

    @Test
    fun combinedWriterKeepsContinuousContinuityCountersAcrossSegments() {
        val (videoTs1, _) = buildVideoTs(0x33)
        val (videoTs2, _) = buildVideoTs(0x44)
        val videoInfo = TsProgramParser.parse(videoTs1)!!
        val buffer = ByteArrayOutputStream()
        val output = RecordingOutput("rec.ts", "file:///rec.ts", "ts", isAppend = false, stream = buffer)
        val writer = CombinedTsWriter(output, videoInfo, null, adtsAudio = true)
        writer.start()
        writer.writeVideo(videoTs1)
        writer.writeVideo(videoTs2)
        writer.flush()

        val combined = buffer.toByteArray()
        var expectedCc: Int? = null
        var offset = 0
        while (offset + 188 <= combined.size) {
            val pid = ((combined[offset + 1].toInt() and 0x1F) shl 8) or (combined[offset + 2].toInt() and 0xFF)
            val afc = (combined[offset + 3].toInt() ushr 4) and 0x03
            if (pid == 0x21 && (afc and 0x01) != 0) {
                val cc = combined[offset + 3].toInt() and 0x0F
                if (expectedCc != null) assertEquals(expectedCc, cc)
                expectedCc = (cc + 1) and 0x0F
            }
            offset += 188
        }
        assertNotNull(expectedCc)
    }
}
