package com.letstv.app.data.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** The media-time surgery that keeps a republished segment in step with its playlist. */
class Mp4MediaTimeTest {

    @Test
    fun decodeTimeIsShiftedToThePlaylistOrigin() {
        val segment = buildSegment(baseMediaDecodeTime = 8_000_000_000L, version = 1)
        val shifted = Mp4MediaTime.shiftDecodeTime(segment, 8_000_000_000L)
        assertNotNull(shifted)
        assertEquals(0L, readDecodeTime(shifted!!))
    }

    @Test
    fun versionZeroDecodeTimeIsShiftedToo() {
        val segment = buildSegment(baseMediaDecodeTime = 4_000L, version = 0)
        val shifted = Mp4MediaTime.shiftDecodeTime(segment, 4_000L)
        assertNotNull(shifted)
        assertEquals(0L, readDecodeTime(shifted!!))
    }

    @Test
    fun decodeTimeIsWrittenOntoThePlaylistTimeline() {
        val segment = buildSegment(baseMediaDecodeTime = 468_090_231L * 768L, version = 1)
        val rewritten = Mp4MediaTime.setDecodeTime(segment, 1_536L)
        assertNotNull(rewritten)
        assertEquals(1_536L, readDecodeTime(rewritten!!))
        // The rest of the segment is untouched.
        assertEquals(segment.size, rewritten.size)
    }

    @Test
    fun segmentsWithoutATimelineAreLeftAlone() {
        val payload = ByteArray(32)
        assertNull(Mp4MediaTime.shiftDecodeTime(payload, 1_000L))
        assertNull(Mp4MediaTime.setDecodeTime(payload, 1_000L))
    }

    @Test
    fun theTrackTimescaleComesFromTheInitSegment() {
        val init = buildInit(timescale = 200L)
        assertEquals(200L, Mp4MediaTime.mediaTimescale(init))
        val versionOne = buildInit(timescale = 90_000L, version = 1)
        assertEquals(90_000L, Mp4MediaTime.mediaTimescale(versionOne))
    }

    @Test
    fun dashIndexBoxesAreStrippedWhenNoExplicitBaseDataOffsetIsUsed() {
        val sidx = box("sidx", ByteArray(24))
        val prft = box("prft", ByteArray(16))
        val tfhd = box("tfhd", byteArrayOf(0, 2, 0, 0) + intBytes(1))
        val moof = box("moof", box("mfhd", ByteArray(4)) + box("traf", tfhd))
        val mdat = box("mdat", ByteArray(16))
        val stripped = Mp4MediaTime.stripDashIndexBoxes(sidx + prft + moof + mdat)
        val types = Mp4Boxes.topLevel(stripped).map { it.type }
        assertEquals(listOf("moof", "mdat"), types)
    }

    /** Builds a minimal `moof`/`traf`/`tfdt` chain. */
    private fun buildSegment(baseMediaDecodeTime: Long, version: Int): ByteArray {
        val tfdt = if (version == 1) {
            box("tfdt", byteArrayOf(1, 0, 0, 0) + longBytes(baseMediaDecodeTime))
        } else {
            box("tfdt", byteArrayOf(0, 0, 0, 0) + intBytes(baseMediaDecodeTime.toInt()))
        }
        val traf = box("traf", tfdt)
        val moof = box("moof", box("mfhd", ByteArray(4)) + traf)
        return moof
    }

    /** Builds a minimal init segment carrying a track header with a timescale. */
    private fun buildInit(timescale: Long, version: Int = 0): ByteArray {
        val mdhd = if (version == 1) {
            box(
                "mdhd",
                byteArrayOf(1, 0, 0, 0) + longBytes(0L) + longBytes(0L) +
                    intBytes(timescale.toInt()) + longBytes(0L),
            )
        } else {
            box(
                "mdhd",
                byteArrayOf(0, 0, 0, 0) + intBytes(0) + intBytes(0) +
                    intBytes(timescale.toInt()) + intBytes(0),
            )
        }
        val mdia = box("mdia", mdhd)
        val trak = box("trak", mdia)
        val moov = box("moov", trak)
        return box("ftyp", byteArrayOf(0, 0, 0, 0)) + moov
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

    private fun readDecodeTime(data: ByteArray): Long? {
        val box = findBox(data, 0, data.size, "tfdt") ?: return null
        val payload = box.first
        return when (data[payload].toInt() and 0xFF) {
            1 -> {
                var value = 0L
                for (index in 0 until 8) {
                    value = (value shl 8) or (data[payload + 4 + index].toLong() and 0xFF)
                }
                value
            }
            else -> {
                var value = 0L
                for (index in 0 until 4) {
                    value = (value shl 8) or (data[payload + 4 + index].toLong() and 0xFF)
                }
                value
            }
        }
    }

    /** Finds a box by type, descending into the boxes that hold other boxes. */
    private fun findBox(data: ByteArray, start: Int, end: Int, type: String): Pair<Int, Int>? {
        val containers = setOf("moov", "trak", "mdia", "minf", "stbl", "moof", "traf")
        var offset = start
        while (offset + 8 <= end) {
            var size = 0L
            for (index in 0 until 4) {
                size = (size shl 8) or (data[offset + index].toLong() and 0xFF)
            }
            var headerSize = 8
            if (size == 1L) {
                size = 0L
                for (index in 0 until 8) {
                    size = (size shl 8) or (data[offset + 8 + index].toLong() and 0xFF)
                }
                headerSize = 16
            }
            if (size < headerSize || offset + size > end) return null
            val boxType = String(data, offset + 4, 4, Charsets.US_ASCII)
            val payloadStart = offset + headerSize
            val boxEnd = (offset + size).toInt()
            if (boxType == type) return payloadStart to boxEnd
            if (boxType in containers) {
                findBox(data, payloadStart, boxEnd, type)?.let { return it }
            }
            offset = boxEnd
        }
        return null
    }
}
