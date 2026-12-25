package com.letstv.app.data.player

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SampleAesDecryptorTest {

    private val key = ByteArray(16) { (0x10 + it).toByte() }
    private val iv = ByteArray(16) { (0xA0 + it * 3).toByte() }

    private fun clearNal(type: Int, size: Int, seed: Int = 1): ByteArray {
        val nal = ByteArray(size)
        nal[0] = ((type and 0x1F) or 0x60).toByte()
        for (i in 1 until size) {
            nal[i] = ((seed * 13 + i * 29 + (if (i % 41 == 0) 0x90 else 0)) and 0xFF).toByte()
        }
        if (size > 100) {
            nal[60] = 0
            nal[61] = 0
            nal[62] = 0
            nal[63] = 3
            nal[64] = 0x55
        }
        return nal
    }

    private fun annexB(vararg nals: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        nals.forEach { nal ->
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(nal)
        }
        return out.toByteArray()
    }

    private fun videoTs(clearEsList: List<ByteArray>, streamType: Int = 0xDB): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(SampleAesTestTs.sectionPacket(0, SampleAesTestTs.patSection(SampleAesTestTs.PMT_PID), 0))
        out.write(
            SampleAesTestTs.sectionPacket(
                SampleAesTestTs.PMT_PID,
                SampleAesTestTs.pmtSection(
                    SampleAesTestTs.PMT_PID,
                    streamType,
                    SampleAesTestTs.VIDEO_PID,
                    registration = if (streamType == 0xDB) "zavc" else null,
                ),
                0,
            ),
        )
        var cc = 0
        clearEsList.forEachIndexed { index, es ->
            val encrypted = SampleAesTestCrypto.encryptAnnexB(es, key, iv)
            val pes = SampleAesTestTs.pesBytes(
                streamId = 0xE0,
                es = encrypted,
                pts = 90_000L * (index + 1),
                bounded = false,
            )
            SampleAesTestTs.packetize(SampleAesTestTs.VIDEO_PID, pes, startCc = cc).forEach {
                out.write(it)
                cc = (cc + 1) and 0x0F
            }
        }
        return out.toByteArray()
    }

    @Test
    fun decryptsH264TransportStreamAndNormalisesPmt() {
        val frame0Clear = annexB(
            clearNal(9, 12, seed = 3),      // AUD, untouched
            clearNal(7, 24, seed = 4),      // SPS, untouched
            clearNal(8, 10, seed = 5),      // PPS, untouched
            clearNal(5, 420, seed = 6),     // IDR, SAMPLE-AES encrypted
        )
        val frame1Clear = annexB(
            clearNal(9, 12, seed = 7),
            clearNal(1, 360, seed = 8),     // P slice, encrypted
            clearNal(1, 40, seed = 9),      // short slice, left clear
        )
        val ts = videoTs(listOf(frame0Clear, frame1Clear))
        val decrypted = SampleAesTsDecryptor.decrypt(ts, key, iv)

        assertTrue(SampleAesTestTs.allSyncValid(decrypted))
        assertEquals(0x1B, SampleAesTestTs.readStreamType(decrypted, SampleAesTestTs.PMT_PID))

        val pes = SampleAesTestTs.extractPes(decrypted, SampleAesTestTs.VIDEO_PID)
        assertEquals(2, pes.size)
        assertArrayEquals(frame0Clear, pes[0].es)
        assertArrayEquals(frame1Clear, pes[1].es)

        // PTS/DTS headers survive the repacketisation untouched.
        val original = SampleAesTestTs.extractPes(ts, SampleAesTestTs.VIDEO_PID)
        assertEquals(2, original.size)
        for (i in pes.indices) {
            assertArrayEquals(original[i].header, pes[i].header)
        }
        // PAT and PMT are passed through at the start of the segment.
        assertEquals(0, ((decrypted[1].toInt() and 0x1F) shl 8) or (decrypted[2].toInt() and 0xFF))
        val pmtPid = ((decrypted[188 + 1].toInt() and 0x1F) shl 8) or (decrypted[188 + 2].toInt() and 0xFF)
        assertEquals(SampleAesTestTs.PMT_PID, pmtPid)
    }

    @Test
    fun keepsContinuityCountersSequentialOnRebuiltPackets() {
        val clear = annexB(clearNal(5, 900, seed = 11))
        val ts = videoTs(listOf(clear, clear))
        val decrypted = SampleAesTsDecryptor.decrypt(ts, key, iv)
        var expectedCc = 0
        var counted = 0
        var offset = 0
        while (offset + 188 <= decrypted.size) {
            val packet = decrypted.copyOfRange(offset, offset + 188)
            offset += 188
            val pid = ((packet[1].toInt() and 0x1F) shl 8) or (packet[2].toInt() and 0xFF)
            if (pid != SampleAesTestTs.VIDEO_PID) continue
            val afc = (packet[3].toInt() ushr 4) and 0x03
            if ((afc and 0x01) == 0) continue
            assertEquals(expectedCc, packet[3].toInt() and 0x0F)
            expectedCc = (expectedCc + 1) and 0x0F
            counted++
        }
        assertTrue(counted > 0)
    }

    @Test
    fun decryptsNalWhoseCiphertextNeedsOuterEmulationPrevention() {
        var clear: ByteArray? = null
        for (seed in 1..5_000) {
            val candidate = clearNal(1, 320, seed = seed)
            val encrypted = SampleAesTestCrypto.encryptNal(candidate, key, iv)
            if (encrypted.size > candidate.size) {
                clear = candidate
                break
            }
        }
        assertNotNull("test vector with emulation-prevention bytes in ciphertext", clear)
        val es = annexB(clear!!)
        val ts = videoTs(listOf(es))
        val decrypted = SampleAesTsDecryptor.decrypt(ts, key, iv)
        val pes = SampleAesTestTs.extractPes(decrypted, SampleAesTestTs.VIDEO_PID)
        assertEquals(1, pes.size)
        assertArrayEquals(es, pes[0].es)
    }

    @Test
    fun decryptsAdtsAudioInsideTransportStream() {
        val frame = { seed: Int -> SampleAesTestCrypto.adtsFrame(payloadSize = 180 + (seed % 3) * 20, seed = seed) }
        val firstHalf = frame(1) + frame(2)
        val secondHalf = frame(3) + frame(4)
        val out = ByteArrayOutputStream()
        out.write(SampleAesTestTs.sectionPacket(0, SampleAesTestTs.patSection(SampleAesTestTs.PMT_PID), 0))
        out.write(
            SampleAesTestTs.sectionPacket(
                SampleAesTestTs.PMT_PID,
                SampleAesTestTs.pmtSection(SampleAesTestTs.PMT_PID, 0x0F, SampleAesTestTs.AUDIO_PID),
                0,
            ),
        )
        var cc = 0
        listOf(firstHalf, secondHalf).forEachIndexed { index, clearEs ->
            val encrypted = SampleAesTestCrypto.encryptAdts(clearEs, key, iv)
            assertFalse(encrypted.contentEquals(clearEs))
            val pes = SampleAesTestTs.pesBytes(0xC0, encrypted, pts = 90_000L * (index + 1), bounded = true)
            SampleAesTestTs.packetize(SampleAesTestTs.AUDIO_PID, pes, startCc = cc).forEach {
                out.write(it)
                cc = (cc + 1) and 0x0F
            }
        }
        val decrypted = SampleAesTsDecryptor.decrypt(out.toByteArray(), key, iv)
        assertTrue(SampleAesTestTs.allSyncValid(decrypted))
        val pes = SampleAesTestTs.extractPes(decrypted, SampleAesTestTs.AUDIO_PID)
        assertEquals(2, pes.size)
        assertArrayEquals(firstHalf, pes[0].es)
        assertArrayEquals(secondHalf, pes[1].es)
    }

    @Test
    fun decryptsPackedAdtsSegmentPreservingId3Prefix() {
        val id3 = SampleAesTestCrypto.id3Tag(24)
        val frames = ByteArrayOutputStream()
        frames.write(SampleAesTestCrypto.adtsFrame(payloadSize = 200, seed = 1))
        frames.write(SampleAesTestCrypto.adtsFrame(payloadSize = 160, seed = 2, nineByteHeader = true))
        frames.write(SampleAesTestCrypto.adtsFrame(payloadSize = 96, seed = 3))
        frames.write(SampleAesTestCrypto.adtsFrame(payloadSize = 240, seed = 4))
        val clear = id3 + frames.toByteArray()

        val encrypted = SampleAesTestCrypto.encryptAdts(clear, key, iv)
        assertFalse(encrypted.contentEquals(clear))
        assertArrayEquals(id3, encrypted.copyOfRange(0, id3.size))

        val decrypted = SampleAesAdtsDecryptor.decrypt(encrypted, key, iv)
        assertArrayEquals(clear, decrypted)

        val wrongKey = ByteArray(16) { (it + 1).toByte() }
        val wrong = SampleAesAdtsDecryptor.decrypt(encrypted, wrongKey, iv)
        assertFalse(wrong.contentEquals(clear))
        assertArrayEquals(id3, wrong.copyOfRange(0, id3.size))
    }
}
