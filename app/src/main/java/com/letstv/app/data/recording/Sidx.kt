package com.letstv.app.data.recording

import com.letstv.app.data.cast.Mp4Boxes

/** One media reference of a `sidx` box, positioned relative to the start of the index slice. */
internal data class SidxReference(
    val offset: Long,
    val length: Long,
    val startTimeMs: Long,
    val durationMs: Long,
)

internal data class SidxInfo(
    val timescale: Long,
    /** Offset of the first subsegment from the start of the index slice. */
    val mediaOffset: Long,
    val references: List<SidxReference>,
)

/** Reads the segment index (`sidx`) of a single-file DASH SegmentBase representation. */
internal object SidxParser {

    fun parse(bytes: ByteArray): SidxInfo? {
        val box = Fmp4Boxes.topLevel(bytes).firstOrNull { it.type == "sidx" } ?: return null
        val p = box.payloadStart
        if (p + 20 > box.end) return null
        val version = bytes[p].toInt() and 0xFF
        var pos = p + 4
        pos += 4 // reference_ID
        val timescale = Fmp4Boxes.readUInt(bytes, pos)
        pos += 4
        if (timescale <= 0L) return null
        val earliest: Long
        val firstOffset: Long
        if (version == 0) {
            if (pos + 8 > box.end) return null
            earliest = Fmp4Boxes.readUInt(bytes, pos)
            pos += 4
            firstOffset = Fmp4Boxes.readUInt(bytes, pos)
            pos += 4
        } else {
            if (pos + 16 > box.end) return null
            earliest = Mp4Boxes.readLong(bytes, pos)
            pos += 8
            firstOffset = Mp4Boxes.readLong(bytes, pos)
            pos += 8
        }
        if (pos + 4 > box.end) return null
        pos += 2 // reserved
        val count = Fmp4Boxes.readShort(bytes, pos)
        pos += 2
        var cursor = box.end.toLong() + firstOffset
        var durationCursor = earliest
        val references = ArrayList<SidxReference>()
        repeat(count) {
            if (pos + 12 > box.end) return@repeat
            val word = Mp4Boxes.readInt(bytes, pos)
            val type = (word ushr 31) and 1
            val size = word.toLong() and 0x7FFFFFFFL
            val duration = Fmp4Boxes.readUInt(bytes, pos + 4)
            pos += 12
            if (type == 0 && size > 0L) {
                references.add(
                    SidxReference(
                        offset = cursor,
                        length = size,
                        startTimeMs = durationCursor * 1000L / timescale,
                        durationMs = duration * 1000L / timescale,
                    ),
                )
            }
            cursor += size
            durationCursor += duration
        }
        if (references.isEmpty()) return null
        return SidxInfo(timescale, box.end.toLong() + firstOffset, references)
    }
}
