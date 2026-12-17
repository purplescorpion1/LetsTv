package com.letstv.app.data.cast

import com.letstv.app.data.player.ClearKey
import java.io.ByteArrayOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Common Encryption surgery: the phone decrypts what the television cannot.
 *
 * The Default Media Receiver has no DRM support at all, so a ClearKey channel can only reach the
 * television as clear media. The phone holds the key, so it decrypts the stream on the way
 * through the origin: the init segment loses its protection boxes and its sample entries go back
 * to their clear form, and every media segment is decrypted with the key the channel declares.
 *
 * The decryption follows the Common Encryption rules:
 *
 *  - `cenc` encrypts with AES-128 in counter mode, one initialisation vector per sample, with
 *    the counter running across the encrypted parts of that sample;
 *  - `cbcs` encrypts with AES-128 in cipher block chaining and a crypt/skip pattern, the pattern
 *    being read from the track encryption box;
 *  - `cbc1` encrypts with cipher block chaining over the whole protected range.
 */
object CencDecryptor {

    /** The encryption schemes the phone can undo. */
    enum class Scheme {
        /** Counter mode. */
        CENC,

        /** Cipher block chaining with a crypt/skip pattern. */
        CBCS,

        /** Cipher block chaining over the whole protected range. */
        CBC1;

        companion object {
            /** The scheme a manifest declares, defaulting to counter mode. */
            fun from(value: String?): Scheme = when (value?.trim()?.lowercase()) {
                "cbcs" -> CBCS
                "cbc1" -> CBC1
                else -> CENC
            }
        }
    }

    /** What a track's protection looks like: the key, the scheme and the block pattern. */
    data class Protection(
        val key: ByteArray,
        val scheme: Scheme,
        /** The crypt and skip block counts of a patterned scheme, in 16 byte blocks. */
        val pattern: Pair<Int, Int>? = null,
        /** Per-sample initialisation vector size declared by `tenc` (8 or 16 bytes). */
        val ivSize: Int = 8,
    ) {
        override fun equals(other: Any?): Boolean =
            other is Protection && key.contentEquals(other.key) && scheme == other.scheme &&
                pattern == other.pattern && ivSize == other.ivSize

        override fun hashCode(): Int =
            (31 * ((31 * (31 * key.contentHashCode() + scheme.hashCode())) + (pattern?.hashCode() ?: 0))) + ivSize
    }

    /** The sample entry types a protected track uses. */
    private val protectedEntries = setOf("encv", "enca", "encs", "enct", "encm", "encf")

    /** The boxes that only make sense while the media is protected. */
    private val protectionBoxes = setOf("pssh", "senc", "saiz", "saio")

    /**
     * The clear form of an init segment: the protection boxes are gone and the protected sample
     * entries carry their original format again.
     */
    fun decryptInit(init: ByteArray): ByteArray? {
        val top = Mp4Boxes.topLevel(init)
        if (top.isEmpty()) return null
        val output = ByteArrayOutputStream()
        var changed = false
        top.forEach { box ->
            when {
                box.type == "pssh" -> changed = true
                box.type == "moov" -> {
                    val rebuilt = rebuildContainer(init, box)
                    if (rebuilt.size != box.size) changed = true
                    output.write(rebuilt)
                }
                else -> output.write(init, box.start, box.size)
            }
        }
        return if (changed) output.toByteArray() else init
    }

    /** The default key id carried by the track encryption box of an init segment. */
    fun defaultKeyId(init: ByteArray): ByteArray? {
        val tenc = findTenc(init) ?: return null
        val payload = tenc.payloadStart
        // ISO/IEC 23001-7 `tenc` FullBox: 4 bytes version+flags, 1 reserved, 1 reserved/(crypt|skip),
        // 1 default_isProtected, 1 default_Per_Sample_IV_Size, 16 default_KID.
        val kidStart = payload + 8
        if (kidStart + 16 > tenc.end) return null
        return init.copyOfRange(kidStart, kidStart + 16)
    }

    /** The per-sample IV size carried by the track encryption box (8 or 16 bytes). */
    fun defaultIvSize(init: ByteArray): Int {
        val tenc = findTenc(init) ?: return 8
        val payload = tenc.payloadStart
        if (payload + 8 > tenc.end) return 8
        val ivSize = init[payload + 7].toInt() and 0xFF
        return if (ivSize == 16) 16 else 8
    }

    /** The crypt and skip block counts of a patterned scheme, read from the track encryption box. */
    fun tencPattern(init: ByteArray): Pair<Int, Int>? {
        val tenc = findTenc(init) ?: return null
        val payload = tenc.payloadStart
        if (payload + 6 > tenc.end) return null
        val version = init[payload].toInt() and 0xFF
        if (version < 1) return null
        val patternByte = init[payload + 5].toInt() and 0xFF
        val crypt = (patternByte ushr 4) and 0x0F
        val skip = patternByte and 0x0F
        return crypt to skip
    }

    /** The key that matches the key id the stream asks for. */
    fun selectKey(keys: List<ClearKey>, kid: ByteArray?): ByteArray? {
        if (keys.isEmpty()) return null
        if (kid != null) {
            keys.firstOrNull { it.kid.contentEquals(kid) }?.let { return it.key }
        }
        return keys.first().key
    }

    /** The protection of a track: the key the channel declares, with the scheme it uses. */
    fun protection(
        init: ByteArray,
        keys: List<ClearKey>,
        scheme: Scheme,
    ): Protection? {
        if (keys.isEmpty()) return null
        val key = selectKey(keys, defaultKeyId(init)) ?: return null
        val pattern = if (scheme == Scheme.CBCS) tencPattern(init) else null
        return Protection(key, scheme, pattern, defaultIvSize(init))
    }

    /**
     * The clear form of a media segment: the samples are decrypted and the boxes that described
     * their protection are taken out, with the fragment's own offsets corrected so the samples
     * still sit where the fragment says they do.
     */
    fun decryptSegment(segment: ByteArray, protection: Protection): ByteArray? {
        val top = Mp4Boxes.topLevel(segment)
        val moof = top.firstOrNull { it.type == "moof" } ?: return segment
        val trafs = Mp4Boxes.children(segment, moof).filter { it.type == "traf" }
        if (trafs.isEmpty()) return segment
        val mdat = top.firstOrNull { it.type == "mdat" }

        val working = segment.copyOf()
        var decrypted = false
        trafs.forEach { traf ->
            val senc = Mp4Boxes.find(working, traf, "senc") ?: return@forEach
            val encryption = parseSenc(working, senc, protection.ivSize) ?: return@forEach
            val header = parseTfhd(working, traf) ?: return@forEach
            val runs = parseRuns(working, traf, header.defaultSampleSize)
            if (runs.isEmpty()) return@forEach
            val layout = sampleLayout(working, moof, mdat, header, runs)
            if (layout.sizes.size < encryption.ivs.size) return@forEach

            encryption.ivs.forEachIndexed { index, iv ->
                val size = layout.sizes.getOrNull(index) ?: return@forEachIndexed
                val offset = layout.offsets.getOrNull(index)?.toInt() ?: return@forEachIndexed
                val subsamples = encryption.subsamples.getOrNull(index).orEmpty()
                val plain = decryptSample(
                    data = working,
                    offset = offset,
                    size = size,
                    subsamples = subsamples,
                    iv = iv,
                    key = protection.key,
                    scheme = protection.scheme,
                    pattern = protection.pattern,
                )
                if (plain) decrypted = true
            }
        }
        if (!decrypted) return segment
        return rebuildSegment(working, moof)
    }

    // ------------------------------------------------------------------ init segment

    /** The track encryption box of an init segment. */
    private fun findTenc(init: ByteArray): Mp4Box? {
        val moov = Mp4Boxes.topLevel(init).firstOrNull { it.type == "moov" } ?: return null
        val traks = Mp4Boxes.children(init, moov).filter { it.type == "trak" }
        traks.forEach { trak ->
            val mdia = Mp4Boxes.find(init, trak, "mdia") ?: return@forEach
            val minf = Mp4Boxes.find(init, mdia, "minf") ?: return@forEach
            val stbl = Mp4Boxes.find(init, minf, "stbl") ?: return@forEach
            val stsd = Mp4Boxes.find(init, stbl, "stsd") ?: return@forEach
            Mp4Boxes.children(init, stsd).forEach { entry ->
                val sinf = Mp4Boxes.findScanned(init, entry, "sinf") ?: return@forEach
                val schi = Mp4Boxes.find(init, sinf, "schi") ?: return@forEach
                val tenc = Mp4Boxes.find(init, schi, "tenc") ?: return@forEach
                return tenc
            }
        }
        return null
    }

    /** Rebuilds a container box with its children rewritten. */
    private fun rebuildContainer(data: ByteArray, box: Mp4Box): ByteArray {
        val children = Mp4Boxes.children(data, box)
        val payload = ByteArrayOutputStream()
        payload.write(data, box.payloadStart, Mp4Boxes.prefixSize(box.type))
        children.forEach { child ->
            when {
                child.type in protectionBoxes -> Unit
                child.type == "trak" || child.type == "mdia" || child.type == "minf" ||
                    child.type == "stbl" -> payload.write(rebuildContainer(data, child))
                child.type == "stsd" -> payload.write(rebuildStsd(data, child))
                else -> payload.write(data, child.start, child.size)
            }
        }
        val body = payload.toByteArray()
        return Mp4Boxes.intBytes(8 + body.size) + box.type.toByteArray(Charsets.US_ASCII) + body
    }

    /** Rebuilds a sample description box with every protected entry restored. */
    private fun rebuildStsd(data: ByteArray, box: Mp4Box): ByteArray {
        val children = Mp4Boxes.children(data, box)
        val payload = ByteArrayOutputStream()
        payload.write(data, box.payloadStart, 8)
        children.forEach { child -> payload.write(restoreSampleEntry(data, child)) }
        val body = payload.toByteArray()
        return Mp4Boxes.intBytes(8 + body.size) + "stsd".toByteArray(Charsets.US_ASCII) + body
    }

    /**
     * The clear form of one sample entry: the original format comes back and the protection
     * information goes away.
     */
    private fun restoreSampleEntry(data: ByteArray, entry: Mp4Box): ByteArray {
        if (entry.type !in protectedEntries) return data.copyOfRange(entry.start, entry.end)
        val sinf = Mp4Boxes.findScanned(data, entry, "sinf")
            ?: return data.copyOfRange(entry.start, entry.end)
        val frma = Mp4Boxes.find(data, sinf, "frma") ?: return data.copyOfRange(entry.start, entry.end)
        // ISO/IEC 14496-12 `frma` is a regular Box whose 4-byte payload is `data_format`.
        val original = Mp4Boxes.type(data, frma.payloadStart)
        val payload = data.copyOfRange(entry.payloadStart, entry.end)
        val from = sinf.start - entry.payloadStart
        val to = sinf.end - entry.payloadStart
        val clear = payload.copyOfRange(0, from) + payload.copyOfRange(to, payload.size)
        return Mp4Boxes.intBytes(8 + clear.size) + original.toByteArray(Charsets.US_ASCII) + clear
    }

    // ------------------------------------------------------------------ media segment

    private class SampleEncryption(
        val ivs: List<ByteArray>,
        val subsamples: List<List<IntArray>>,
    )

    private class FragmentHeader(
        val baseDataOffset: Long?,
        val defaultSampleSize: Int?,
    )

    private class FragmentRun(
        val dataOffset: Int?,
        val sampleSizes: List<Int>,
    )

    private class SampleLayout(
        val sizes: List<Int>,
        val offsets: List<Long>,
    )

    private fun parseSenc(data: ByteArray, box: Mp4Box, defaultIvSize: Int): SampleEncryption? {
        val payload = box.payloadStart
        if (payload + 8 > data.size) return null
        val version = data[payload].toInt() and 0xFF
        val flags = ((data[payload + 1].toInt() and 0xFF) shl 16) or
            ((data[payload + 2].toInt() and 0xFF) shl 8) or
            (data[payload + 3].toInt() and 0xFF)
        val count = Mp4Boxes.readInt(data, payload + 4)
        val ivSize = if (version == 0) defaultIvSize else 16
        var offset = payload + 8
        val ivs = ArrayList<ByteArray>()
        val subsamples = ArrayList<List<IntArray>>()
        repeat(count) {
            if (offset + ivSize > data.size) return null
            ivs.add(data.copyOfRange(offset, offset + ivSize))
            offset += ivSize
            if (flags and 0x2 != 0) {
                if (offset + 2 > data.size) return null
                // The subsample count is a sixteen bit field, not a thirty two bit one.
                val subCount = ((data[offset].toInt() and 0xFF) shl 8) or
                    (data[offset + 1].toInt() and 0xFF)
                offset += 2
                val list = ArrayList<IntArray>()
                repeat(subCount) {
                    if (offset + 4 > data.size) return null
                    // Both counts are sixteen bit fields.
                    val clear = readShort(data, offset)
                    val encrypted = readShort(data, offset + 2)
                    offset += 4
                    list.add(intArrayOf(clear, encrypted))
                }
                subsamples.add(list)
            } else {
                subsamples.add(emptyList())
            }
        }
        return SampleEncryption(ivs, subsamples)
    }

    private fun parseTfhd(data: ByteArray, traf: Mp4Box): FragmentHeader? {
        val tfhd = Mp4Boxes.find(data, traf, "tfhd") ?: return null
        val payload = tfhd.payloadStart
        if (payload + 8 > data.size) return null
        val flags = ((data[payload + 1].toInt() and 0xFF) shl 16) or
            ((data[payload + 2].toInt() and 0xFF) shl 8) or
            (data[payload + 3].toInt() and 0xFF)
        var offset = payload + 8
        var base: Long? = null
        if (flags and 0x1 != 0) {
            if (offset + 8 > data.size) return null
            base = Mp4Boxes.readLong(data, offset)
            offset += 8
        }
        if (flags and 0x2 != 0) offset += 4
        if (flags and 0x8 != 0) offset += 4
        var defaultSize: Int? = null
        if (flags and 0x10 != 0) {
            if (offset + 4 > data.size) return null
            defaultSize = Mp4Boxes.readInt(data, offset)
        }
        return FragmentHeader(base, defaultSize)
    }

    private fun parseRuns(
        data: ByteArray,
        traf: Mp4Box,
        defaultSampleSize: Int?,
    ): List<FragmentRun> {
        val runs = ArrayList<FragmentRun>()
        Mp4Boxes.children(data, traf).filter { it.type == "trun" }.forEach { trun ->
            val payload = trun.payloadStart
            if (payload + 8 > data.size) return@forEach
            val version = data[payload].toInt() and 0xFF
            val flags = ((data[payload + 1].toInt() and 0xFF) shl 16) or
                ((data[payload + 2].toInt() and 0xFF) shl 8) or
                (data[payload + 3].toInt() and 0xFF)
            val count = Mp4Boxes.readInt(data, payload + 4)
            var offset = payload + 8
            var dataOffset: Int? = null
            if (flags and 0x1 != 0) {
                if (offset + 4 > data.size) return@forEach
                dataOffset = Mp4Boxes.readInt(data, offset)
                offset += 4
            }
            if (flags and 0x4 != 0) offset += 4
            val sizes = ArrayList<Int>()
            repeat(count) {
                if (flags and 0x100 != 0) offset += 4
                if (flags and 0x200 != 0) {
                    if (offset + 4 > data.size) return@forEach
                    sizes.add(Mp4Boxes.readInt(data, offset))
                    offset += 4
                }
                if (flags and 0x400 != 0) offset += 4
                if (flags and 0x800 != 0) offset += 4
            }
            if (sizes.isEmpty() && defaultSampleSize != null) {
                repeat(count) { sizes.add(defaultSampleSize) }
            }
            runs.add(FragmentRun(dataOffset, sizes))
        }
        return runs
    }

    /**
     * Where each sample of a fragment sits.
     *
     * The run's data offset is counted from the fragment's base, which is the base data offset
     * when the header names one and the fragment itself when it does not. A run without a data
     * offset follows the samples of the run before it, and the first such run follows the media
     * data box.
     */
    private fun sampleLayout(
        data: ByteArray,
        moof: Mp4Box,
        mdat: Mp4Box?,
        header: FragmentHeader,
        runs: List<FragmentRun>,
    ): SampleLayout {
        val sizes = ArrayList<Int>()
        val offsets = ArrayList<Long>()
        val base = header.baseDataOffset ?: moof.start.toLong()
        var cursor = mdat?.payloadStart?.toLong() ?: moof.end.toLong()
        runs.forEach { run ->
            var position = run.dataOffset?.let { base + it } ?: cursor
            run.sampleSizes.forEach { size ->
                sizes.add(size)
                offsets.add(position)
                position += size
            }
            cursor = position
        }
        return SampleLayout(sizes, offsets)
    }

    /** Decrypts one sample's encrypted parts with its own initialisation vector. */
    private fun decryptSample(
        data: ByteArray,
        offset: Int,
        size: Int,
        subsamples: List<IntArray>,
        iv: ByteArray,
        key: ByteArray,
        scheme: Scheme,
        pattern: Pair<Int, Int>?,
    ): Boolean {
        if (offset < 0 || size <= 0 || offset + size > data.size) return false
        val ranges = ArrayList<IntArray>()
        if (subsamples.isEmpty()) {
            ranges.add(intArrayOf(offset, size))
        } else {
            var position = offset
            subsamples.forEach { pair ->
                position += pair[0]
                ranges.add(intArrayOf(position, pair[1]))
                position += pair[1]
            }
        }
        val total = ranges.sumOf { it[1] }
        if (total <= 0) return false
        val input = ByteArray(total)
        var cursor = 0
        ranges.forEach { range ->
            if (range[0] < 0 || range[0] + range[1] > data.size) return@forEach
            System.arraycopy(data, range[0], input, cursor, range[1])
            cursor += range[1]
        }
        val plain = when (scheme) {
            Scheme.CENC -> ctrDecrypt(input, iv, key)
            Scheme.CBC1 -> cbcDecrypt(input, iv, key, null)
            Scheme.CBCS -> cbcDecrypt(input, iv, key, pattern)
        } ?: return false
        var write = 0
        ranges.forEach { range ->
            if (range[0] < 0 || range[0] + range[1] > data.size) return@forEach
            System.arraycopy(plain, write, data, range[0], range[1])
            write += range[1]
        }
        return true
    }

    /** AES-128 in counter mode: the counter runs across the encrypted parts of the sample. */
    private fun ctrDecrypt(input: ByteArray, iv: ByteArray, key: ByteArray): ByteArray? = try {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            IvParameterSpec(counterBlock(iv)),
        )
        cipher.doFinal(input)
    } catch (_: Exception) {
        null
    }

    /**
     * AES-128 in cipher block chaining, with the crypt and skip pattern of a patterned scheme.
     *
     * The blocks the pattern leaves clear are copied as they are and do not take part in the
     * chain, so the cipher state only moves over the protected blocks.
     */
    private fun cbcDecrypt(
        input: ByteArray,
        iv: ByteArray,
        key: ByteArray,
        pattern: Pair<Int, Int>?,
    ): ByteArray? = try {
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
        val output = ByteArray(input.size)
        var chain = counterBlock(iv)
        val cryptBlocks = pattern?.first ?: 0
        val skipBlocks = pattern?.second ?: 0
        val period = cryptBlocks + skipBlocks
        var offset = 0
        var blockIndex = 0
        while (offset + 16 <= input.size) {
            val skip = period > 0 && blockIndex % period >= cryptBlocks
            if (skip) {
                System.arraycopy(input, offset, output, offset, 16)
            } else {
                // Cipher block chaining: the cipher block is the plain block chained with the
                // cipher text of the block before it.
                val cipherBlock = cipher.doFinal(input, offset, 16)
                for (index in 0 until 16) {
                    output[offset + index] =
                        (cipherBlock[index].toInt() xor chain[index].toInt()).toByte()
                }
                System.arraycopy(input, offset, chain, 0, 16)
            }
            offset += 16
            blockIndex++
        }
        if (offset < input.size) {
            // A trailing partial block is never encrypted.
            System.arraycopy(input, offset, output, offset, input.size - offset)
        }
        output
    } catch (_: Exception) {
        null
    }

    /** A sixteen bit field, most significant byte first. */
    private fun readShort(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    /** The counter block a CENC initialisation vector starts from. */
    private fun counterBlock(iv: ByteArray): ByteArray = when {
        iv.size >= 16 -> iv.copyOf(16)
        else -> iv.copyOf(8) + ByteArray(8)
    }

    /**
     * Takes the protection boxes out of the fragment and corrects the offsets the fragment's own
     * tables carry, so the samples keep the positions the fragment describes.
     */
    private fun rebuildSegment(data: ByteArray, moof: Mp4Box): ByteArray {
        val children = Mp4Boxes.children(data, moof)
        val payload = ByteArrayOutputStream()
        var removed = 0
        children.forEach { child ->
            when {
                child.type in protectionBoxes -> removed += child.size
                child.type == "traf" -> {
                    val rebuilt = rebuildTraf(data, child)
                    removed += child.size - rebuilt.size
                    payload.write(rebuilt)
                }
                else -> payload.write(data, child.start, child.size)
            }
        }
        if (removed == 0) return data
        val body = payload.toByteArray()
        val rebuiltMoof =
            Mp4Boxes.intBytes(8 + body.size) + "moof".toByteArray(Charsets.US_ASCII) + body

        // The fragment is now shorter, so everything after it moved forward by the bytes that
        // were taken out. The sample offsets inside it have to move with the samples.
        val base = fragmentBase(data, moof)
        val baseMoved = base != null && base > moof.start
        val corrected = correctOffsets(
            data = data,
            moof = moof,
            rebuiltMoof = rebuiltMoof,
            removed = removed,
            baseMoved = baseMoved,
            base = base,
        )

        val output = ByteArrayOutputStream()
        Mp4Boxes.topLevel(data).forEach { box ->
            if (box.type == "moof") {
                output.write(corrected)
            } else {
                output.write(data, box.start, box.size)
            }
        }
        return output.toByteArray()
    }

    /** Rebuilds a track fragment box without the boxes that described its protection. */
    private fun rebuildTraf(data: ByteArray, traf: Mp4Box): ByteArray {
        val children = Mp4Boxes.children(data, traf)
        val payload = ByteArrayOutputStream()
        var removed = 0
        children.forEach { child ->
            if (child.type in protectionBoxes) {
                removed += child.size
            } else {
                payload.write(data, child.start, child.size)
            }
        }
        if (removed == 0) return data.copyOfRange(traf.start, traf.end)
        val body = payload.toByteArray()
        return Mp4Boxes.intBytes(8 + body.size) + "traf".toByteArray(Charsets.US_ASCII) + body
    }

    /** The absolute offset the fragment's base sits at, when the header names one. */
    private fun fragmentBase(data: ByteArray, moof: Mp4Box): Long? {
        val traf = Mp4Boxes.children(data, moof).firstOrNull { it.type == "traf" } ?: return null
        return parseTfhd(data, traf)?.baseDataOffset
    }

    /**
     * Moves the offsets of a rebuilt fragment by the number of bytes the rebuild removed.
     *
     * The data offset in a run is counted from the fragment's base. When the base is the fragment
     * itself the samples moved by the removed bytes, so the offset shrinks with them; when the
     * base is an absolute offset that lies after the fragment, the base moved instead and the
     * offset stays as it is.
     */
    private fun correctOffsets(
        data: ByteArray,
        moof: Mp4Box,
        rebuiltMoof: ByteArray,
        removed: Int,
        baseMoved: Boolean,
        base: Long?,
    ): ByteArray {
        val rebuiltMoofBox = Mp4Boxes.topLevel(rebuiltMoof).firstOrNull() ?: return rebuiltMoof
        val traf = Mp4Boxes.children(rebuiltMoof, rebuiltMoofBox).firstOrNull { it.type == "traf" }
            ?: return rebuiltMoof
        if (baseMoved && base != null) {
            val tfhd = Mp4Boxes.find(rebuiltMoof, traf, "tfhd")
            if (tfhd != null) {
                val field = tfhd.payloadStart + 8
                if (field + 8 <= rebuiltMoof.size) {
                    System.arraycopy(
                        Mp4Boxes.longBytes(base - removed),
                        0,
                        rebuiltMoof,
                        field,
                        8,
                    )
                }
            }
            return rebuiltMoof
        }
        Mp4Boxes.children(rebuiltMoof, traf).filter { it.type == "trun" }.forEach { trun ->
            val payload = trun.payloadStart
            val flags = ((rebuiltMoof[payload + 1].toInt() and 0xFF) shl 16) or
                ((rebuiltMoof[payload + 2].toInt() and 0xFF) shl 8) or
                (rebuiltMoof[payload + 3].toInt() and 0xFF)
            if (flags and 0x1 == 0) return@forEach
            val field = payload + 8
            if (field + 4 > rebuiltMoof.size) return@forEach
            val value = Mp4Boxes.readInt(rebuiltMoof, field) - removed
            System.arraycopy(Mp4Boxes.intBytes(value), 0, rebuiltMoof, field, 4)
        }
        return rebuiltMoof
    }
}
