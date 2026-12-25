package com.letstv.app.data.player

import java.io.ByteArrayOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Test-side implementation of the encryption side of Apple's SAMPLE-AES format. */
internal object SampleAesTestCrypto {

    fun cbcEncrypt(input: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(input)
    }

    fun addEpb(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size + 16)
        var zeros = 0
        for (byte in data) {
            val value = byte.toInt() and 0xFF
            if (zeros >= 2 && value <= 3) {
                out.write(3)
                zeros = 0
            }
            out.write(value)
            zeros = if (value == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    fun stripEpb(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size)
        var index = 0
        while (index < data.size) {
            if (index + 3 < data.size &&
                data[index].toInt() == 0 && data[index + 1].toInt() == 0 &&
                (data[index + 2].toInt() and 0xFF) == 3
            ) {
                out.write(0)
                out.write(0)
                index += 3
            } else {
                out.write(data[index].toInt() and 0xFF)
                index++
            }
        }
        return out.toByteArray()
    }

    // ------------------------------------------------------------------ H.264

    fun encryptedPositions(length: Int): List<Int> {
        val positions = ArrayList<Int>()
        var pos = 32
        while (pos + 16 < length) {
            positions.add(pos)
            pos += 160
        }
        return positions
    }

    fun encryptNal(clearNal: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        if (clearNal.size <= 48) return clearNal
        val type = clearNal[0].toInt() and 0x1F
        if (type != 1 && type != 5) return clearNal
        val positions = encryptedPositions(clearNal.size)
        if (positions.isEmpty()) return clearNal
        val cipher = clearNal.copyOf()
        val plain = ByteArray(positions.size * 16)
        positions.forEachIndexed { index, pos -> System.arraycopy(clearNal, pos, plain, index * 16, 16) }
        val encrypted = cbcEncrypt(plain, key, iv)
        positions.forEachIndexed { index, pos ->
            System.arraycopy(encrypted, index * 16, cipher, pos, 16)
        }
        // Apple's format re-applies start-code emulation prevention to the whole NAL after
        // encryption. Decryption is: strip that outer pass, decrypt, done.
        return addEpb(cipher)
    }

    fun encryptAnnexB(clearEs: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(clearEs.size + 32)
        var cursor = 0
        while (cursor < clearEs.size) {
            val scLength = when {
                cursor + 3 < clearEs.size && clearEs[cursor].toInt() == 0 &&
                    clearEs[cursor + 1].toInt() == 0 && clearEs[cursor + 2].toInt() == 0 &&
                    clearEs[cursor + 3].toInt() == 1 -> 4
                cursor + 2 < clearEs.size && clearEs[cursor].toInt() == 0 &&
                    clearEs[cursor + 1].toInt() == 0 && clearEs[cursor + 2].toInt() == 1 -> 3
                else -> 0
            }
            if (scLength == 0) {
                out.write(clearEs[cursor].toInt() and 0xFF)
                cursor++
                continue
            }
            var next = cursor + scLength
            while (next < clearEs.size) {
                val atNext = (next + 3 < clearEs.size && clearEs[next].toInt() == 0 &&
                    clearEs[next + 1].toInt() == 0 && clearEs[next + 2].toInt() == 0 &&
                    clearEs[next + 3].toInt() == 1) ||
                    (next + 2 < clearEs.size && clearEs[next].toInt() == 0 &&
                        clearEs[next + 1].toInt() == 0 && clearEs[next + 2].toInt() == 1)
                if (atNext) break
                next++
            }
            val nal = clearEs.copyOfRange(cursor + scLength, next)
            out.write(clearEs, cursor, scLength)
            out.write(encryptNal(nal, key, iv))
            cursor = next
        }
        return out.toByteArray()
    }

    // ------------------------------------------------------------------ ADTS

    fun encryptAdts(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val out = data.copyOf()
        var index = SampleAesAdtsDecryptor.skipId3(out, 0)
        while (index + 6 < out.size) {
            if (SampleAesAdtsDecryptor.isAdtsSync(out, index)) {
                val headerLength = if ((out[index + 1].toInt() and 0x01) == 1) 7 else 9
                val frameLength = ((out[index + 3].toInt() and 0x03) shl 11) or
                    ((out[index + 4].toInt() and 0xFF) shl 3) or
                    ((out[index + 5].toInt() and 0xE0) ushr 5)
                val encryptedBytes = ((frameLength - headerLength - 16) / 16) * 16
                if (encryptedBytes > 0 && index + frameLength <= out.size) {
                    val start = index + headerLength + 16
                    val plain = out.copyOfRange(start, start + encryptedBytes)
                    val encrypted = cbcEncrypt(plain, key, iv)
                    System.arraycopy(encrypted, 0, out, start, encryptedBytes)
                }
                index += frameLength
            } else {
                index++
            }
        }
        return out
    }

    /** Builds a minimal ADTS frame with `payloadSize` payload bytes (7- or 9-byte header). */
    fun adtsFrame(payloadSize: Int, seed: Int, nineByteHeader: Boolean = false): ByteArray {
        val headerLength = if (nineByteHeader) 9 else 7
        val frameLength = headerLength + payloadSize
        val frame = ByteArray(frameLength)
        frame[0] = 0xFF.toByte()
        // Sync 0xFFF, MPEG-4, layer 00, protection_absent = !nineByteHeader.
        frame[1] = if (nineByteHeader) 0xF0.toByte() else 0xF1.toByte()
        // Profile AAC-LC (01), sampling 48 kHz (index 3), private 0, channel config 2.
        frame[2] = 0x4C.toByte()
        frame[3] = (0x80 or ((frameLength ushr 11) and 0x03)).toByte()
        frame[4] = ((frameLength ushr 3) and 0xFF).toByte()
        frame[5] = (((frameLength and 0x07) shl 5) or 0x1F).toByte()
        frame[6] = 0xFC.toByte()
        if (nineByteHeader) {
            frame[7] = 0x00
            frame[8] = 0x00
        }
        for (i in headerLength until frameLength) {
            frame[i] = ((seed * 31 + i * 7 + 0x21) and 0xFF).toByte()
        }
        return frame
    }

    fun id3Tag(payloadSize: Int = 24): ByteArray {
        val tag = ByteArray(10 + payloadSize)
        tag[0] = 'I'.code.toByte()
        tag[1] = 'D'.code.toByte()
        tag[2] = '3'.code.toByte()
        tag[3] = 4
        tag[6] = ((payloadSize ushr 21) and 0x7F).toByte()
        tag[7] = ((payloadSize ushr 14) and 0x7F).toByte()
        tag[8] = ((payloadSize ushr 7) and 0x7F).toByte()
        tag[9] = (payloadSize and 0x7F).toByte()
        for (i in 10 until tag.size) tag[i] = (0x40 + i).toByte()
        return tag
    }
}

/** Builds and parses the small transport streams the SAMPLE-AES tests run on. */
internal object SampleAesTestTs {

    const val PMT_PID = 0x20
    const val VIDEO_PID = 0x21
    const val AUDIO_PID = 0x22

    fun patSection(pmtPid: Int): ByteArray {
        val section = ByteArray(16)
        section[0] = 0x00
        section[1] = 0xB0.toByte()
        section[2] = 0x0D
        section[3] = 0x00
        section[4] = 0x01
        section[5] = 0xC1.toByte()
        section[6] = 0x00
        section[7] = 0x00
        section[8] = 0x00
        section[9] = 0x01
        section[10] = (0xE0 or ((pmtPid ushr 8) and 0x1F)).toByte()
        section[11] = (pmtPid and 0xFF).toByte()
        return section
    }

    fun pmtSection(
        pmtPid: Int,
        streamType: Int,
        elementaryPid: Int,
        registration: String? = null,
    ): ByteArray {
        val descriptors = if (registration != null) {
            byteArrayOf(0x0F, 0x04) + registration.toByteArray(Charsets.US_ASCII)
        } else {
            ByteArray(0)
        }
        val sectionLength = 9 + 5 + descriptors.size + 4
        val section = ByteArray(3 + sectionLength)
        section[0] = 0x02
        section[1] = (0xB0 or ((sectionLength ushr 8) and 0x0F)).toByte()
        section[2] = (sectionLength and 0xFF).toByte()
        section[3] = 0x00
        section[4] = 0x01
        section[5] = 0xC1.toByte()
        section[6] = 0x00
        section[7] = 0x00
        section[8] = (0xE0 or ((elementaryPid ushr 8) and 0x1F)).toByte()
        section[9] = (elementaryPid and 0xFF).toByte()
        section[10] = 0xF0.toByte()
        section[11] = 0x00
        section[12] = streamType.toByte()
        section[13] = (0xE0 or ((elementaryPid ushr 8) and 0x1F)).toByte()
        section[14] = (elementaryPid and 0xFF).toByte()
        section[15] = (0xF0 or ((descriptors.size ushr 8) and 0x0F)).toByte()
        section[16] = (descriptors.size and 0xFF).toByte()
        System.arraycopy(descriptors, 0, section, 17, descriptors.size)
        return section
    }

    fun patAndPmt(
        streamType: Int,
        registration: String? = null,
        elementaryPid: Int = VIDEO_PID,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(sectionPacket(0, patSection(PMT_PID), 0))
        out.write(
            sectionPacket(
                PMT_PID,
                pmtSection(PMT_PID, streamType, elementaryPid, registration),
                0,
            ),
        )
        return out.toByteArray()
    }

    fun sectionPacket(pid: Int, section: ByteArray, cc: Int = 0): ByteArray {
        val packet = ByteArray(188) { 0xFF.toByte() }
        packet[0] = 0x47
        packet[1] = (0x40 or ((pid ushr 8) and 0x1F)).toByte()
        packet[2] = (pid and 0xFF).toByte()
        packet[3] = (0x10 or (cc and 0x0F)).toByte()
        packet[4] = 0x00 // pointer_field
        System.arraycopy(section, 0, packet, 5, section.size)
        return packet
    }

    fun pesBytes(streamId: Int, es: ByteArray, pts: Long = 90000L, bounded: Boolean = true): ByteArray {
        val headerLength = 5
        val pesLength = if (bounded) 3 + headerLength + es.size else 0
        val out = ByteArrayOutputStream(9 + headerLength + es.size)
        out.write(0)
        out.write(0)
        out.write(1)
        out.write(streamId)
        out.write((pesLength ushr 8) and 0xFF)
        out.write(pesLength and 0xFF)
        out.write(0x80)
        out.write(0x80)
        out.write(headerLength)
        out.write(((0x21L or ((pts ushr 29) and 0x0EL) or 1L)).toInt())
        out.write(((pts ushr 22) and 0xFF).toInt())
        out.write((((pts ushr 14) and 0xFE) or 1).toInt())
        out.write(((pts ushr 7) and 0xFF).toInt())
        out.write((((pts shl 1) and 0xFE) or 1).toInt())
        out.write(es)
        return out.toByteArray()
    }

    fun packetize(pid: Int, pes: ByteArray, startCc: Int = 0): List<ByteArray> {
        val packets = ArrayList<ByteArray>()
        var cc = startCc and 0x0F
        var offset = 0
        var first = true
        while (offset < pes.size) {
            val remaining = pes.size - offset
            val packet = ByteArray(188)
            val payloadSize: Int
            if (remaining < 184) {
                val adaptationLength = 183 - remaining
                packet[3] = (0x30 or cc).toByte()
                packet[4] = adaptationLength.toByte()
                payloadSize = remaining
                System.arraycopy(pes, offset, packet, 5 + adaptationLength, payloadSize)
            } else {
                packet[3] = (0x10 or cc).toByte()
                payloadSize = 184
                System.arraycopy(pes, offset, packet, 4, payloadSize)
            }
            packet[0] = 0x47
            packet[1] = ((if (first) 0x40 else 0x00) or ((pid ushr 8) and 0x1F)).toByte()
            packet[2] = (pid and 0xFF).toByte()
            packets.add(packet)
            offset += payloadSize
            first = false
            cc = (cc + 1) and 0x0F
        }
        return packets
    }

    class ParsedPes(val header: ByteArray, val es: ByteArray, val firstAdaptation: ByteArray?)

    fun extractPes(ts: ByteArray, pid: Int): List<ParsedPes> {
        val result = ArrayList<ParsedPes>()
        var current = ByteArrayOutputStream()
        var pendingAdaptation: ByteArray? = null
        var started = false
        var offset = 0
        while (offset + 188 <= ts.size) {
            val packet = ts.copyOfRange(offset, offset + 188)
            offset += 188
            val packetPid = ((packet[1].toInt() and 0x1F) shl 8) or (packet[2].toInt() and 0xFF)
            if (packetPid != pid) continue
            val pusi = (packet[1].toInt() and 0x40) != 0
            val afc = (packet[3].toInt() ushr 4) and 0x03
            var payloadStart = 4
            var adaptation: ByteArray? = null
            if ((afc and 0x02) != 0) {
                val afLength = packet[4].toInt() and 0xFF
                if (afLength > 0 && 5 + afLength <= 188) {
                    adaptation = packet.copyOfRange(5, 5 + afLength)
                }
                payloadStart = 5 + afLength
            }
            if ((afc and 0x01) == 0 || payloadStart >= 188) continue
            if (pusi) {
                if (started) result.add(decodePes(current.toByteArray(), pendingAdaptation))
                current = ByteArrayOutputStream()
                pendingAdaptation = adaptation
                started = true
            }
            if (started) current.write(packet, payloadStart, 188 - payloadStart)
        }
        if (started) result.add(decodePes(current.toByteArray(), pendingAdaptation))
        return result
    }

    private fun decodePes(bytes: ByteArray, adaptation: ByteArray?): ParsedPes {
        val headerDataLength = bytes[8].toInt() and 0xFF
        val esStart = 9 + headerDataLength
        val pesLength = ((bytes[4].toInt() and 0xFF) shl 8) or (bytes[5].toInt() and 0xFF)
        val esEnd = if (pesLength > 0) minOf(bytes.size, 6 + pesLength) else bytes.size
        return ParsedPes(
            header = bytes.copyOfRange(0, esStart),
            es = bytes.copyOfRange(esStart, esEnd),
            firstAdaptation = adaptation,
        )
    }

    fun readStreamType(ts: ByteArray, pmtPid: Int = PMT_PID): Int {
        var offset = 0
        while (offset + 188 <= ts.size) {
            val packet = ts.copyOfRange(offset, offset + 188)
            offset += 188
            val pid = ((packet[1].toInt() and 0x1F) shl 8) or (packet[2].toInt() and 0xFF)
            if (pid != pmtPid) continue
            val afc = (packet[3].toInt() ushr 4) and 0x03
            var start = 4
            if ((afc and 0x02) != 0) start = 5 + (packet[4].toInt() and 0xFF)
            val section = start + 1 + (packet[start].toInt() and 0xFF)
            val programInfoLength = ((packet[section + 10].toInt() and 0x0F) shl 8) or
                (packet[section + 11].toInt() and 0xFF)
            return packet[section + 12 + programInfoLength].toInt() and 0xFF
        }
        return -1
    }

    fun allSyncValid(ts: ByteArray): Boolean {
        if (ts.isEmpty() || ts.size % 188 != 0) return false
        var offset = 0
        while (offset < ts.size) {
            if ((ts[offset].toInt() and 0xFF) != 0x47) return false
            offset += 188
        }
        return true
    }
}
