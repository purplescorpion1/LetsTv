package com.letstv.app.data.cast

/**
 * Media-time surgery on an ISO base media file.
 *
 * A republished DASH stream is played as HLS, where the playlist timeline starts at zero while
 * the segments still carry the broadcaster's absolute media time. The receiver's player reads the
 * timestamp out of the segment and checks it against the playlist, so the two have to agree: the
 * segment's base media decode time is rewritten onto the playlist's own timeline.
 *
 * The timescale used here is the one from the track header in the init segment, not the one the
 * manifest declares: the two differ on live feeds (the BBC video track runs at 200 while the
 * manifest counts its segments at 25), and a segment timestamp only means anything in the
 * timescale the samples themselves use.
 */
object Mp4MediaTime {

    /** The boxes that hold other boxes. */
    private val containers = setOf(
        "moov", "trak", "mdia", "minf", "stbl", "moof", "traf", "mvex", "edts", "sinf", "schi",
    )

    /** The media timescale of the track described by an init segment. */
    fun mediaTimescale(init: ByteArray): Long? {
        val box = findBox(init, 0, init.size, "mdhd") ?: return null
        val payload = box.payloadStart
        if (payload + 4 > init.size) return null
        return when (init[payload].toInt() and 0xFF) {
            1 -> if (payload + 24 <= init.size) {
                readInt(init, payload + 20).toLong() and 0xFFFFFFFFL
            } else {
                null
            }
            else -> if (payload + 16 <= init.size) {
                readInt(init, payload + 12).toLong() and 0xFFFFFFFFL
            } else {
                null
            }
        }
    }

    /**
     * Writes [value] into the first `tfdt` box found in [data], leaving the rest of the segment
     * untouched. Returns null when the segment carries no timeline to rewrite.
     */
    fun setDecodeTime(data: ByteArray, value: Long): ByteArray? {
        val box = findBox(data, 0, data.size, "tfdt") ?: return null
        val payload = box.payloadStart
        if (payload + 4 > data.size) return null
        val version = data[payload].toInt() and 0xFF
        val valueSize = if (version == 1) 8 else 4
        val valueStart = payload + 4
        if (valueStart + valueSize > data.size) return null
        val copy = data.copyOf()
        for (index in 0 until valueSize) {
            val byteIndex = valueStart + index
            copy[byteIndex] = ((value shr ((valueSize - 1 - index) * 8)) and 0xFF).toByte()
        }
        return copy
    }

    /** The base media decode time of the first `tfdt` box in [data]. */
    fun decodeTime(data: ByteArray): Long? {
        val box = findBox(data, 0, data.size, "tfdt") ?: return null
        val payload = box.payloadStart
        if (payload + 4 > data.size) return null
        val version = data[payload].toInt() and 0xFF
        val valueSize = if (version == 1) 8 else 4
        val valueStart = payload + 4
        if (valueStart + valueSize > data.size) return null
        var value = 0L
        for (index in 0 until valueSize) {
            value = (value shl 8) or (data[valueStart + index].toLong() and 0xFF)
        }
        return value
    }

    /**
     * Subtracts [shift] (in the media timescale) from the first `tfdt` box found in [data].
     * Returns null when the segment carries no timeline to shift.
     */
    fun shiftDecodeTime(data: ByteArray, shift: Long): ByteArray? {
        if (shift <= 0L) return null
        val value = decodeTime(data) ?: return null
        val shifted = value - shift
        if (shifted < 0L) return null
        return setDecodeTime(data, shifted)
    }

    /**
     * Strips DASH-specific `sidx` and `prft` boxes when a segment is republished into HLS.
     *
     * Those boxes carry the broadcaster's original byte sizes and absolute timestamps; once CENC
     * boxes are removed or `tfdt` is rebased, stale `sidx` sizes/timestamps can trip strict MSE
     * parsers. Left untouched if any `tfhd` carries an explicit file-relative `base_data_offset`.
     */
    fun stripDashIndexBoxes(data: ByteArray): ByteArray {
        val top = Mp4Boxes.topLevel(data)
        if (top.none { it.type == "sidx" || it.type == "prft" }) return data
        val usesBaseOffset = top.filter { it.type == "moof" }.any { moof ->
            Mp4Boxes.children(data, moof).filter { it.type == "traf" }.any { traf ->
                val tfhd = Mp4Boxes.find(data, traf, "tfhd") ?: return@any false
                val payload = tfhd.payloadStart
                payload + 4 <= tfhd.end && (data[payload + 3].toInt() and 0x1) != 0
            }
        }
        if (usesBaseOffset) return data
        val out = java.io.ByteArrayOutputStream(data.size)
        top.forEach { box ->
            if (box.type != "sidx" && box.type != "prft") {
                out.write(data, box.start, box.size)
            }
        }
        return out.toByteArray()
    }

    private data class Box(
        val type: String,
        val start: Int,
        val payloadStart: Int,
        val end: Int,
    )

    /**
     * Finds a box by type. The search descends into the boxes that hold other boxes, which is
     * where the media timeline (`moof`/`traf`/`tfdt`) and the track header (`moov`/`trak`/`mdia`)
     * live.
     */
    private fun findBox(data: ByteArray, start: Int, end: Int, type: String, depth: Int = 0): Box? {
        var offset = start
        while (offset + 8 <= end) {
            var size = readInt(data, offset).toLong() and 0xFFFFFFFFL
            var headerSize = 8
            if (size == 1L) {
                if (offset + 16 > end) return null
                size = readLong(data, offset + 8)
                headerSize = 16
            } else if (size == 0L) {
                size = (end - offset).toLong()
            }
            if (size < headerSize || offset + size > end) return null
            val boxType = String(data, offset + 4, 4, Charsets.US_ASCII)
            val payloadStart = offset + headerSize
            val boxEnd = (offset + size).toInt()
            if (boxType == type) {
                return Box(boxType, offset, payloadStart, boxEnd)
            }
            if (depth < 6 && boxType in containers) {
                findBox(data, payloadStart, boxEnd, type, depth + 1)?.let { return it }
            }
            offset = boxEnd
        }
        return null
    }

    private fun readInt(data: ByteArray, offset: Int): Int {
        var value = 0
        for (index in 0 until 4) {
            value = (value shl 8) or (data[offset + index].toInt() and 0xFF)
        }
        return value
    }

    private fun readLong(data: ByteArray, offset: Int): Long {
        var value = 0L
        for (index in 0 until 8) {
            value = (value shl 8) or (data[offset + index].toLong() and 0xFF)
        }
        return value
    }
}
