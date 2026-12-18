package com.letstv.app.data.cast

import com.letstv.app.data.player.ClearKey
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The phone has to undo what the packager did: the television cannot decrypt anything, so every
 * box of the protection and every byte of the sample has to come out right, or the receiver
 * plays noise.
 */
class CencDecryptorTest {

    private val key = ByteArray(16) { index -> (index * 7 + 1).toByte() }
    private val kid = ByteArray(16) { index -> (0xA0 + index).toByte() }
    private val iv = ByteArray(8) { index -> (index + 1).toByte() }

    @Test
    fun theInitSegmentLosesItsProtectionAndKeepsItsFormat() {
        val clear = CencDecryptor.decryptInit(protectedInit())
        assertNotNull(clear)
        val text = String(clear!!, Charsets.ISO_8859_1)
        assertFalse(text.contains("pssh"))
        assertFalse(text.contains("sinf"))
        assertFalse(text.contains("tenc"))
        assertTrue(text.contains("avc1"))
        // The sample description still holds exactly one entry.
        assertEquals(1, countBoxes(clear, "avc1"))
    }

    @Test
    fun theKeyIdIsReadFromTheTrackEncryptionBox() {
        assertArrayEquals(kid, CencDecryptor.defaultKeyId(protectedInit()))
        assertArrayEquals(kid, CencDecryptor.defaultKeyId(protectedInit(tencVersion = 1)))
    }

    @Test
    fun theBlockPatternIsReadFromTheTrackEncryptionBox() {
        assertNull(CencDecryptor.tencPattern(protectedInit()))
        assertEquals(1 to 9, CencDecryptor.tencPattern(protectedInit(tencVersion = 1)))
    }

    @Test
    fun theKeyThatMatchesTheKeyIdIsChosen() {
        val other = ClearKey(ByteArray(16), ByteArray(16) { 9 })
        val mine = ClearKey(kid, key)
        assertArrayEquals(key, CencDecryptor.selectKey(listOf(other, mine), kid))
        assertArrayEquals(other.key, CencDecryptor.selectKey(listOf(other, mine), ByteArray(16)))
    }

    @Test
    fun theProtectionOfATrackCarriesTheKeyAndTheScheme() {
        val protection = CencDecryptor.protection(
            protectedInit(tencVersion = 1),
            listOf(ClearKey(kid, key)),
            CencDecryptor.Scheme.CBCS,
        )
        assertNotNull(protection)
        assertArrayEquals(key, protection!!.key)
        assertEquals(CencDecryptor.Scheme.CBCS, protection.scheme)
        assertEquals(1 to 9, protection.pattern)
    }

    @Test
    fun anEncryptedSampleComesOutInTheClear() {
        val plain = ByteArray(32) { index -> (index * 3 + 5).toByte() }
        val segment = protectedSegment(plain, iv, key)
        val protection = CencDecryptor.Protection(key, CencDecryptor.Scheme.CENC)
        val clear = CencDecryptor.decryptSegment(segment, protection)
        assertNotNull(clear)
        assertArrayEquals(plain, mediaData(clear!!))
        assertFalse(String(clear, Charsets.ISO_8859_1).contains("senc"))
    }

    @Test
    fun theFragmentKeepsItsTimelineAndItsSampleOffsets() {
        val plain = ByteArray(32) { index -> (index * 11 + 2).toByte() }
        val segment = protectedSegment(plain, iv, key)
        val protection = CencDecryptor.Protection(key, CencDecryptor.Scheme.CENC)
        val clear = CencDecryptor.decryptSegment(segment, protection)!!

        assertEquals(90_000L, Mp4MediaTime.decodeTime(clear))

        // The run's data offset has to point at the media data again after the boxes came out.
        val moof = Mp4Boxes.topLevel(clear).first { it.type == "moof" }
        val mdat = Mp4Boxes.topLevel(clear).first { it.type == "mdat" }
        val traf = Mp4Boxes.children(clear, moof).first { it.type == "traf" }
        val trun = Mp4Boxes.children(clear, traf).first { it.type == "trun" }
        val dataOffset = Mp4Boxes.readInt(clear, trun.payloadStart + 8)
        assertEquals(mdat.payloadStart, moof.start + dataOffset)
    }

    @Test
    fun aPatternedSchemeIsUndoneWithItsPattern() {
        val plain = ByteArray(64) { index -> (index * 5 + 1).toByte() }
        val segment = protectedSegment(plain, iv, key, patterned = true)
        val protection = CencDecryptor.Protection(key, CencDecryptor.Scheme.CBCS, 1 to 9)
        val clear = CencDecryptor.decryptSegment(segment, protection)
        assertNotNull(clear)
        assertArrayEquals(plain, mediaData(clear!!))
    }

    @Test
    fun signedCompositionOffsetTrunVersionOneAnd16ByteIvDecryptCleanly() {
        val plain = ByteArray(32) { index -> (index * 9 + 3).toByte() }
        val iv16 = ByteArray(16) { index -> (index + 17).toByte() }
        val cipherText = ctrEncrypt(plain, iv16, key)
        val senc = fullBox(
            "senc",
            version = 0,
            flags = 0x2,
            payload = intBytes(1) + iv16 + shortBytes(1) + shortBytes(0) + intBytes(plain.size),
        )
        val tfhd = fullBox("tfhd", version = 0, flags = 0, payload = ByteArray(4))
        val tfdt = fullBox("tfdt", version = 1, flags = 0, payload = longBytes(90_000L))
        fun moofWithOffset(dataOffset: Int): ByteArray {
            val trun = fullBox(
                "trun",
                version = 1,
                flags = 0x1 or 0x100 or 0x200 or 0x800,
                payload = intBytes(1) + intBytes(dataOffset) +
                    intBytes(3000) + intBytes(plain.size) + intBytes(-1000),
            )
            val traf = box("traf", tfhd + tfdt + trun + senc)
            return box("moof", box("mfhd", intBytes(1)) + traf)
        }
        val moof = moofWithOffset(0)
        val segment = moofWithOffset(moof.size + 8) + box("mdat", cipherText)
        val protection = CencDecryptor.Protection(key, CencDecryptor.Scheme.CENC, ivSize = 16)
        val clear = CencDecryptor.decryptSegment(segment, protection)
        assertNotNull(clear)
        assertArrayEquals(plain, mediaData(clear!!))
    }

    @Test
    fun schmBoxOverridesSchemeAndConstantIvCbcsDecryptsMultiSubsamples() {
        val constIv = ByteArray(16) { index -> (0x30 + index).toByte() }
        val pssh = box("pssh", ByteArray(24))
        val tenc = fullBox(
            "tenc",
            version = 1,
            flags = 0,
            payload = byteArrayOf(0, ((1 shl 4) or 9).toByte(), 1, 0) +
                kid + byteArrayOf(constIv.size.toByte()) + constIv,
        )
        val schm = fullBox("schm", version = 0, flags = 0, payload = "cbcs".toByteArray(Charsets.US_ASCII) + intBytes(0x10000))
        val schi = box("schi", tenc)
        val frma = box("frma", "avc1".toByteArray(Charsets.US_ASCII))
        val sinf = box("sinf", frma + schm + schi)
        val encv = box("encv", ByteArray(16) + sinf)
        val stsd = box("stsd", byteArrayOf(0, 0, 0, 0) + intBytes(1) + encv)
        val init = pssh + box("moov", box("trak", box("mdia", box("minf", box("stbl", stsd)))))

        val protection = CencDecryptor.protection(init, listOf(ClearKey(kid, key)), CencDecryptor.Scheme.CENC)!!
        assertEquals(CencDecryptor.Scheme.CBCS, protection.scheme)
        assertEquals(1 to 9, protection.pattern)
        assertEquals(0, protection.ivSize)
        assertArrayEquals(constIv, protection.constantIv)

        // Two subsamples in one sample: each resets CBC chain to constIv per ISO/IEC 23001-7 §10.4.2.
        val part1 = ByteArray(20) { index -> (index + 1).toByte() }
        val part2 = ByteArray(32) { index -> (index + 50).toByte() }
        val plain = ByteArray(4) + part1 + ByteArray(4) + part2
        val cipher = ByteArray(4) + cbcEncrypt(part1, constIv, key, 1 to 9) +
            ByteArray(4) + cbcEncrypt(part2, constIv, key, 1 to 9)
        val senc = fullBox(
            "senc",
            version = 0,
            flags = 0x2,
            payload = intBytes(1) +
                shortBytes(2) +
                shortBytes(4) + intBytes(part1.size) +
                shortBytes(4) + intBytes(part2.size),
        )
        val tfhd = fullBox("tfhd", version = 0, flags = 0, payload = ByteArray(4))
        val tfdt = fullBox("tfdt", version = 1, flags = 0, payload = longBytes(90_000L))
        fun moofWithOffset(dataOffset: Int): ByteArray {
            val trun = fullBox(
                "trun",
                version = 0,
                flags = 0x1 or 0x200,
                payload = intBytes(1) + intBytes(dataOffset) + intBytes(plain.size),
            )
            return box("moof", box("mfhd", intBytes(1)) + box("traf", tfhd + tfdt + trun + senc))
        }
        val moof = moofWithOffset(0)
        val segment = moofWithOffset(moof.size + 8) + box("mdat", cipher)
        val clear = CencDecryptor.decryptSegment(segment, protection)!!
        assertArrayEquals(plain, mediaData(clear))
    }

    @Test
    fun chunkedSegmentWithMultipleMoofsDecryptsAllFragments() {
        val plain1 = ByteArray(32) { index -> (index + 1).toByte() }
        val plain2 = ByteArray(32) { index -> (index + 40).toByte() }
        val seg1 = protectedSegment(plain1, iv, key)
        val seg2 = protectedSegment(plain2, iv, key)
        val protection = CencDecryptor.Protection(key, CencDecryptor.Scheme.CENC)
        val clear = CencDecryptor.decryptSegment(seg1 + seg2, protection)!!
        val mdats = Mp4Boxes.topLevel(clear).filter { it.type == "mdat" }
        assertEquals(2, mdats.size)
        assertArrayEquals(plain1, clear.copyOfRange(mdats[0].payloadStart, mdats[0].end))
        assertArrayEquals(plain2, clear.copyOfRange(mdats[1].payloadStart, mdats[1].end))
        assertFalse(String(clear, Charsets.ISO_8859_1).contains("senc"))
    }

    @Test
    fun clearKeysParsesUuidHyphensSemicolonsAndJsonFormats() {
        val uuidStyle = "00000000-0000-0000-0000-00000000000a:5ce85f1a-a577-1900-b952-f0ba58857d7a"
        val parsedUuid = com.letstv.app.data.player.ClearKeys.parse(uuidStyle)
        assertNotNull(parsedUuid)
        assertEquals(1, parsedUuid!!.size)
        assertEquals(0x0a.toByte(), parsedUuid[0].kid[15])

        val jwk = """{"keys":[{"kty":"oct","kid":"AAAAAAAAAAAAAAAABjNC","k":"XOhfGqV3GQC5UvC6WIV9eg"}]}"""
        val parsedJwk = com.letstv.app.data.player.ClearKeys.parse(jwk)
        assertNotNull(parsedJwk)
        assertEquals(1, parsedJwk!!.size)
        assertEquals(16, parsedJwk[0].kid.size)
        assertEquals(16, parsedJwk[0].key.size)

        val mapJson = """{"0000000000000000000000000063340a":"5ce85f1aa5771900b952f0ba58857d7a"}"""
        val parsedMap = com.letstv.app.data.player.ClearKeys.parse(mapJson)
        assertNotNull(parsedMap)
        assertEquals(0x63.toByte(), parsedMap!![0].kid[13])
    }

    @Test
    fun seigSampleGroupBoxesAreStrippedWhileOtherGroupsRemainAndOffsetsStayExact() {
        val plain = ByteArray(32) { index -> (index * 3 + 7).toByte() }
        val cipherText = ctrEncrypt(plain, iv, key)
        val senc = fullBox(
            "senc",
            version = 0,
            flags = 0x2,
            payload = intBytes(1) + iv + shortBytes(1) + shortBytes(0) + intBytes(plain.size),
        )
        val sbgpSeig = fullBox(
            "sbgp",
            version = 0,
            flags = 0,
            payload = "seig".toByteArray(Charsets.US_ASCII) + intBytes(1) + intBytes(1) + intBytes(0x10001),
        )
        val sgpdSeig = fullBox(
            "sgpd",
            version = 1,
            flags = 0,
            payload = "seig".toByteArray(Charsets.US_ASCII) + intBytes(20) + intBytes(1) +
                byteArrayOf(0, 0, 1, 8) + kid,
        )
        val sbgpRoll = fullBox(
            "sbgp",
            version = 0,
            flags = 0,
            payload = "roll".toByteArray(Charsets.US_ASCII) + intBytes(1) + intBytes(1) + intBytes(1),
        )
        val tfhd = fullBox("tfhd", version = 0, flags = 0x20000, payload = intBytes(1))
        val tfdt = fullBox("tfdt", version = 1, flags = 0, payload = longBytes(90_000L))
        fun moofWithOffset(dataOffset: Int): ByteArray {
            val trun = fullBox(
                "trun",
                version = 0,
                flags = 0x1 or 0x200,
                payload = intBytes(1) + intBytes(dataOffset) + intBytes(plain.size),
            )
            val traf = box("traf", tfhd + tfdt + trun + senc + sbgpSeig + sgpdSeig + sbgpRoll)
            return box("moof", box("mfhd", intBytes(1)) + traf)
        }
        val moof = moofWithOffset(0)
        val segment = moofWithOffset(moof.size + 8) + box("mdat", cipherText)
        val clear = CencDecryptor.decryptSegment(
            segment,
            CencDecryptor.Protection(key, CencDecryptor.Scheme.CENC),
        )!!

        val clearText = String(clear, Charsets.ISO_8859_1)
        assertFalse(clearText.contains("seig"))
        assertFalse(clearText.contains("sgpd"))
        assertTrue(clearText.contains("roll"))
        assertArrayEquals(plain, mediaData(clear))

        val outMoof = Mp4Boxes.topLevel(clear).first { it.type == "moof" }
        val outMdat = Mp4Boxes.topLevel(clear).first { it.type == "mdat" }
        val outTraf = Mp4Boxes.children(clear, outMoof).first { it.type == "traf" }
        val outTrun = Mp4Boxes.children(clear, outTraf).first { it.type == "trun" }
        val dataOffset = Mp4Boxes.readInt(clear, outTrun.payloadStart + 8)
        assertEquals(outMdat.payloadStart, outMoof.start + dataOffset)
    }

    @Test
    fun muxedMultiTrackInitResolvesPerTrackClearKeys() {
        val kid2 = ByteArray(16) { index -> (0xB0 + index).toByte() }
        val key2 = ByteArray(16) { index -> (index * 11 + 3).toByte() }
        fun trakWithId(id: Int, trackKid: ByteArray): ByteArray {
            val tkhd = fullBox("tkhd", version = 0, flags = 7, payload = intBytes(0) + intBytes(0) + intBytes(id) + ByteArray(72))
            val tenc = fullBox("tenc", version = 0, flags = 0, payload = byteArrayOf(0, 0, 1, 8) + trackKid)
            val sinf = box("sinf", box("frma", "avc1".toByteArray(Charsets.US_ASCII)) + box("schi", tenc))
            val encv = box("encv", ByteArray(16) + sinf)
            val stsd = box("stsd", byteArrayOf(0, 0, 0, 0) + intBytes(1) + encv)
            return box("trak", tkhd + box("mdia", box("minf", box("stbl", stsd))))
        }
        val init = box("moov", trakWithId(1, kid) + trakWithId(2, kid2))
        val protection = CencDecryptor.protection(
            init,
            listOf(ClearKey(kid, key), ClearKey(kid2, key2)),
            CencDecryptor.Scheme.CENC,
        )!!
        assertEquals(2, protection.byTrackId.size)
        assertArrayEquals(key, protection.byTrackId[1]?.key)
        assertArrayEquals(key2, protection.byTrackId[2]?.key)
    }

    @Test
    fun aClearSegmentIsLeftAlone() {
        val segment = box("moof", box("mfhd", ByteArray(4))) + box("mdat", ByteArray(16))
        val protection = CencDecryptor.Protection(key, CencDecryptor.Scheme.CENC)
        assertArrayEquals(segment, CencDecryptor.decryptSegment(segment, protection))
    }

    @Test
    fun theSchemeComesFromTheManifestDeclaration() {
        assertEquals(CencDecryptor.Scheme.CENC, CencDecryptor.Scheme.from("cenc"))
        assertEquals(CencDecryptor.Scheme.CBCS, CencDecryptor.Scheme.from("cbcs"))
        assertEquals(CencDecryptor.Scheme.CBC1, CencDecryptor.Scheme.from("cbc1"))
        assertEquals(CencDecryptor.Scheme.CENC, CencDecryptor.Scheme.from(null))
    }

    // ------------------------------------------------------------------ fixtures

    /**
     * An init segment with a protected video track: a key system box, a protected sample entry
     * and the track encryption box that names the key id.
     */
    private fun protectedInit(tencVersion: Int = 0): ByteArray {
        val pssh = box("pssh", ByteArray(24) { index -> index.toByte() })
        val tenc = if (tencVersion == 1) {
            fullBox(
                "tenc",
                version = 1,
                flags = 0,
                payload = byteArrayOf(0, ((1 shl 4) or 9).toByte(), 1, 8) + kid,
            )
        } else {
            fullBox(
                "tenc",
                version = 0,
                flags = 0,
                payload = byteArrayOf(0, 0, 1, 8) + kid,
            )
        }
        val schi = box("schi", tenc)
        val frma = box("frma", "avc1".toByteArray(Charsets.US_ASCII))
        val sinf = box("sinf", frma + schi)
        val encv = box("encv", ByteArray(16) + sinf)
        val stsd = box("stsd", byteArrayOf(0, 0, 0, 0) + intBytes(1) + encv)
        val stbl = box("stbl", stsd)
        val minf = box("minf", stbl)
        val mdia = box("mdia", minf)
        val trak = box("trak", mdia)
        val moov = box("moov", trak)
        return pssh + moov
    }

    /**
     * A media segment with one protected sample: the fragment carries the sample table, the
     * encryption box and the initialisation vector, and the media data holds the cipher text.
     */
    private fun protectedSegment(
        plain: ByteArray,
        iv: ByteArray,
        key: ByteArray,
        patterned: Boolean = false,
    ): ByteArray {
        val cipherText = if (patterned) {
            cbcEncrypt(plain, iv, key, 1 to 9)
        } else {
            ctrEncrypt(plain, iv, key)
        }

        val senc = fullBox(
            "senc",
            version = 0,
            flags = 0x2,
            payload = intBytes(1) + iv + shortBytes(1) + shortBytes(0) + intBytes(plain.size),
        )
        val tfhd = fullBox("tfhd", version = 0, flags = 0, payload = ByteArray(4))
        val tfdt = fullBox("tfdt", version = 1, flags = 0, payload = longBytes(90_000L))

        fun moofWithOffset(dataOffset: Int): ByteArray {
            // The run holds the sample count, then the data offset, then the sample size.
            val trun = fullBox(
                "trun",
                version = 0,
                flags = 0x1 or 0x200,
                payload = intBytes(1) + intBytes(dataOffset) + intBytes(plain.size),
            )
            val traf = box("traf", tfhd + tfdt + trun + senc)
            return box("moof", box("mfhd", intBytes(1)) + traf)
        }

        val moof = moofWithOffset(0)
        // The run's offset is counted from the fragment, so the samples sit after the media box.
        val dataOffset = moof.size + 8
        return moofWithOffset(dataOffset) + box("mdat", cipherText)
    }

    /** The bytes of the media data box of a segment. */
    private fun mediaData(segment: ByteArray): ByteArray {
        val mdat = Mp4Boxes.topLevel(segment).first { it.type == "mdat" }
        return segment.copyOfRange(mdat.payloadStart, mdat.end)
    }

    /** How many boxes of a type a byte string carries. */
    private fun countBoxes(data: ByteArray, type: String): Int {
        var count = 0
        var offset = 0
        while (offset + 4 <= data.size) {
            if (String(data, offset, 4, Charsets.US_ASCII) == type) count++
            offset += 1
        }
        return count
    }

    // ------------------------------------------------------------------ encryption

    private fun ctrEncrypt(input: ByteArray, iv: ByteArray, key: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        val block = if (iv.size >= 16) iv.copyOf(16) else iv.copyOf(8) + ByteArray(8)
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key, "AES"),
            IvParameterSpec(block),
        )
        return cipher.doFinal(input)
    }

    /** The mirror of the decryptor: cipher block chaining with a crypt and skip pattern. */
    private fun cbcEncrypt(
        input: ByteArray,
        iv: ByteArray,
        key: ByteArray,
        pattern: Pair<Int, Int>,
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        val output = ByteArray(input.size)
        var chain = if (iv.size >= 16) iv.copyOf(16) else iv.copyOf(8) + ByteArray(8)
        val period = pattern.first + pattern.second
        var offset = 0
        var blockIndex = 0
        while (offset + 16 <= input.size) {
            if (blockIndex % period >= pattern.first) {
                System.arraycopy(input, offset, output, offset, 16)
            } else {
                val plain = ByteArray(16)
                for (index in 0 until 16) {
                    plain[index] = (input[offset + index].toInt() xor chain[index].toInt()).toByte()
                }
                val cipherBlock = cipher.doFinal(plain)
                System.arraycopy(cipherBlock, 0, output, offset, 16)
                System.arraycopy(cipherBlock, 0, chain, 0, 16)
            }
            offset += 16
            blockIndex++
        }
        if (offset < input.size) {
            System.arraycopy(input, offset, output, offset, input.size - offset)
        }
        return output
    }

    // ------------------------------------------------------------------ byte helpers

    private fun box(type: String, payload: ByteArray): ByteArray =
        intBytes(8 + payload.size) + type.toByteArray(Charsets.US_ASCII) + payload

    private fun fullBox(type: String, version: Int, flags: Int, payload: ByteArray): ByteArray =
        box(type, byteArrayOf(version.toByte()) + shortFlags(flags) + payload)

    /** The three flag bytes of a full box. */
    private fun shortFlags(value: Int): ByteArray = byteArrayOf(
        ((value shr 16) and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte(),
    )

    private fun intBytes(value: Int): ByteArray = byteArrayOf(
        ((value shr 24) and 0xFF).toByte(),
        ((value shr 16) and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte(),
    )

    private fun shortBytes(value: Int): ByteArray = byteArrayOf(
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
}
