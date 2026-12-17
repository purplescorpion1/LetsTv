package com.letstv.app.data.cast

/**
 * The box tree of an ISO base media file.
 *
 * The decryption work needs to read the structure, take pieces out of it and put it back
 * together with the sizes corrected, so the boxes are parsed into a tree that can be rewritten
 * rather than scanned byte by byte.
 */
internal data class Mp4Box(
    val type: String,
    /** The offset of the size field. */
    val start: Int,
    /** 8 for a normal box, 16 for one with a 64 bit size. */
    val headerSize: Int,
    /** The first byte of the box's payload. */
    val payloadStart: Int,
    /** The first byte after the box. */
    val end: Int,
) {
    val size: Int get() = end - start
}

internal object Mp4Boxes {

    /** The boxes that sit directly inside [parent]. */
    fun children(data: ByteArray, parent: Mp4Box): List<Mp4Box> =
        children(data, parent.payloadStart + prefixSize(parent.type), parent.end)

    /** The boxes that sit at the top level of a file. */
    fun topLevel(data: ByteArray): List<Mp4Box> = children(data, 0, data.size)

    /** The first child of [parent] with the given type. */
    fun find(data: ByteArray, parent: Mp4Box, type: String): Mp4Box? =
        children(data, parent).firstOrNull { it.type == type }

    /**
     * Finds a child box of [parent] by scanning its bytes for the box header.
     *
     * A sample entry keeps a fixed block of its own fields before its child boxes: a video entry
     * carries seventy-eight bytes of picture information before the protection box that follows
     * it. Those bytes are not boxes, so the tree walk cannot simply start at the payload; the
     * header is looked for instead.
     */
    fun findScanned(data: ByteArray, parent: Mp4Box, type: String): Mp4Box? {
        var offset = parent.end - 8
        while (offset >= parent.payloadStart) {
            val size = readInt(data, offset).toLong() and 0xFFFFFFFFL
            if (size in 8..(parent.end - offset).toLong() && type(data, offset + 4) == type) {
                return Mp4Box(
                    type = type,
                    start = offset,
                    headerSize = 8,
                    payloadStart = offset + 8,
                    end = (offset + size).toInt(),
                )
            }
            offset -= 1
        }
        return null
    }

    /**
     * The bytes a full box keeps before its children: the version and flags, plus the entry
     * count for a sample description box.
     */
    fun prefixSize(type: String): Int = if (type == "stsd") 8 else 0

    private fun children(data: ByteArray, start: Int, end: Int): List<Mp4Box> {
        val result = ArrayList<Mp4Box>()
        var offset = start
        while (offset + 8 <= end) {
            var size = readInt(data, offset).toLong() and 0xFFFFFFFFL
            var headerSize = 8
            if (size == 1L) {
                if (offset + 16 > end) break
                size = readLong(data, offset + 8)
                headerSize = 16
            } else if (size == 0L) {
                size = (end - offset).toLong()
            }
            if (size < headerSize || offset + size > end) break
            result.add(
                Mp4Box(
                    type = type(data, offset + 4),
                    start = offset,
                    headerSize = headerSize,
                    payloadStart = offset + headerSize,
                    end = (offset + size).toInt(),
                ),
            )
            offset = (offset + size).toInt()
        }
        return result
    }

    fun type(data: ByteArray, offset: Int): String =
        if (offset + 4 > data.size) "" else String(data, offset, 4, Charsets.US_ASCII)

    fun readInt(data: ByteArray, offset: Int): Int {
        var value = 0
        for (index in 0 until 4) {
            value = (value shl 8) or (data[offset + index].toInt() and 0xFF)
        }
        return value
    }

    fun readLong(data: ByteArray, offset: Int): Long {
        var value = 0L
        for (index in 0 until 8) {
            value = (value shl 8) or (data[offset + index].toLong() and 0xFF)
        }
        return value
    }

    fun intBytes(value: Int): ByteArray = byteArrayOf(
        ((value shr 24) and 0xFF).toByte(),
        ((value shr 16) and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte(),
    )

    fun longBytes(value: Long): ByteArray {
        val bytes = ByteArray(8)
        for (index in 0 until 8) {
            bytes[index] = ((value shr ((7 - index) * 8)) and 0xFF).toByte()
        }
        return bytes
    }
}
