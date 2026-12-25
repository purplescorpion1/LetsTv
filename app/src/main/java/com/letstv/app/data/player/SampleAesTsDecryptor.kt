package com.letstv.app.data.player

import java.io.ByteArrayOutputStream

/**
 * Apple SAMPLE-AES decryption for HLS transport streams, following "MPEG-2 Stream Encryption
 * Format for HTTP Live Streaming".
 *
 * Video: NAL units of type 1 and 5 longer than 48 bytes carry an unencrypted 32-byte leader
 * (type byte + 31 bytes) and then AES-128-CBC blocks at offsets 32, 192, 352, ... (16 encrypted
 * bytes out of every 160), chained across the encrypted blocks of the NAL with the IV reset per
 * NAL. Emulation-prevention bytes are applied around the ciphertext, so they are discarded before
 * decrypting and the recovered bitstream is already in its original byte-stream form.
 *
 * Audio: ADTS frames inside the PES payload are decrypted in place by [SampleAesAdtsDecryptor].
 *
 * The ES payloads change length when emulation-prevention bytes are removed, so each PES packet is
 * rebuilt with its original PTS/DTS header, adaptation flags and continuity, and repacketised into
 * 188-byte transport packets. PAT/PMT and unrelated PIDs pass through untouched.
 */
internal object SampleAesTsDecryptor {

    private const val PACKET_SIZE = 188
    private const val SYNC_BYTE = 0x47

    private enum class Kind { VIDEO_H264, AUDIO_ADTS }

    private sealed interface Event {
        val order: Int
    }

    private class RawEvent(override val order: Int, val packet: ByteArray) : Event

    private class PesEvent(
        override val order: Int,
        val pid: Int,
        val kind: Kind,
        val payload: ByteArray,
        val firstAdaptation: ByteArray?,
        val firstCc: Int,
    ) : Event

    fun decrypt(ts: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        if (key.size != 16 || iv.size != 16) return ts
        if (ts.size < PACKET_SIZE || ts.size % PACKET_SIZE != 0) return ts
        var offset = 0
        while (offset < ts.size) {
            if ((ts[offset].toInt() and 0xFF) != SYNC_BYTE) return ts
            offset += PACKET_SIZE
        }
        // The PMT is normalised in place (private FairPlay stream types -> standard H.264/AAC
        // types), so work on a copy and hand the caller a fresh segment.
        val working = ts.copyOf()
        val kinds = classifyPids(working)
        val events = collectEvents(working, kinds)
        val out = ByteArrayOutputStream(ts.size + 4096)
        val nextCc = HashMap<Int, Int>()
        for (event in events) {
            when (event) {
                is RawEvent -> out.write(event.packet)
                is PesEvent -> {
                    val rebuilt = rebuildPes(event, key, iv)
                    emitPes(
                        out = out,
                        pes = rebuilt.bytes,
                        pid = event.pid,
                        firstAdaptation = rebuilt.firstAdaptation,
                        firstCc = rebuilt.firstCc,
                        nextCc = nextCc,
                    )
                }
            }
        }
        return out.toByteArray()
    }

    // ------------------------------------------------------------------ PID classification

    private fun classifyPids(ts: ByteArray): MutableMap<Int, Kind> {
        val kinds = HashMap<Int, Kind>()
        var pmtPid = -1
        var offset = 0
        while (offset < ts.size) {
            val packet = offset
            offset += PACKET_SIZE
            val pusi = (ts[packet + 1].toInt() and 0x40) != 0
            if (!pusi) continue
            val pid = ((ts[packet + 1].toInt() and 0x1F) shl 8) or (ts[packet + 2].toInt() and 0xFF)
            val afc = (ts[packet + 3].toInt() ushr 4) and 0x03
            if ((afc and 0x01) == 0) continue
            var start = packet + 4
            if ((afc and 0x02) != 0) start += 1 + (ts[packet + 4].toInt() and 0xFF)
            if (start >= packet + PACKET_SIZE) continue
            val section = start + 1 + (ts[start].toInt() and 0xFF)
            if (section + 8 > packet + PACKET_SIZE) continue
            val tableId = ts[section].toInt() and 0xFF
            if (pid == 0 && tableId == 0x00) {
                val sectionLength = ((ts[section + 1].toInt() and 0x0F) shl 8) or
                    (ts[section + 2].toInt() and 0xFF)
                val end = minOf(packet + PACKET_SIZE, section + 3 + sectionLength - 4)
                var entry = section + 8
                while (entry + 4 <= end) {
                    val program = ((ts[entry].toInt() and 0xFF) shl 8) or (ts[entry + 1].toInt() and 0xFF)
                    val mapPid = ((ts[entry + 2].toInt() and 0x1F) shl 8) or (ts[entry + 3].toInt() and 0xFF)
                    if (program != 0) {
                        pmtPid = mapPid
                        break
                    }
                    entry += 4
                }
            } else if (pid == pmtPid && tableId == 0x02 && section + 12 <= packet + PACKET_SIZE) {
                val sectionLength = ((ts[section + 1].toInt() and 0x0F) shl 8) or
                    (ts[section + 2].toInt() and 0xFF)
                val end = minOf(packet + PACKET_SIZE, section + 3 + sectionLength - 4)
                val programInfoLength = ((ts[section + 10].toInt() and 0x0F) shl 8) or
                    (ts[section + 11].toInt() and 0xFF)
                var stream = section + 12 + programInfoLength
                var sectionChanged = false
                while (stream + 5 <= end) {
                    val streamType = ts[stream].toInt() and 0xFF
                    val elementaryPid = ((ts[stream + 1].toInt() and 0x1F) shl 8) or
                        (ts[stream + 2].toInt() and 0xFF)
                    val esInfoLength = ((ts[stream + 3].toInt() and 0x0F) shl 8) or
                        (ts[stream + 4].toInt() and 0xFF)
                    val descriptorStart = stream + 5
                    val descriptorEnd = minOf(end, descriptorStart + esInfoLength)
                    val kind = classifyStream(streamType, ts, descriptorStart, descriptorEnd)
                    if (kind != null) {
                        kinds[elementaryPid] = kind
                        // Media3's TS payload reader factory only knows standard stream types.
                        // Unified Streaming's FairPlay TS labels them 0xDB/'zavc' etc., so declare
                        // the elementary stream for what it actually is.
                        val standardType = when (kind) {
                            Kind.VIDEO_H264 -> 0x1B
                            Kind.AUDIO_ADTS -> 0x0F
                        }
                        if (streamType != standardType) {
                            ts[stream] = standardType.toByte()
                            sectionChanged = true
                        }
                    }
                    stream += 5 + esInfoLength
                }
                if (sectionChanged && section + 3 + sectionLength <= packet + PACKET_SIZE) {
                    refreshSectionCrc(ts, section, sectionLength)
                }
            }
        }
        return kinds
    }

    /** Rewrites the four CRC bytes at the end of an MPEG-2 section (ISO/IEC 13818-1 Annex A). */
    private fun refreshSectionCrc(data: ByteArray, section: Int, sectionLength: Int) {
        val sectionEnd = section + 3 + sectionLength
        val crcOffset = sectionEnd - 4
        if (sectionLength < 4 || crcOffset < section || sectionEnd > data.size) return
        var crc = 0xFFFFFFFF.toInt()
        for (index in section until crcOffset) {
            crc = crc xor ((data[index].toInt() and 0xFF) shl 24)
            repeat(8) {
                crc = if ((crc and 0x80000000.toInt()) != 0) {
                    (crc shl 1) xor 0x04C11DB7
                } else {
                    crc shl 1
                }
            }
        }
        data[crcOffset] = ((crc ushr 24) and 0xFF).toByte()
        data[crcOffset + 1] = ((crc ushr 16) and 0xFF).toByte()
        data[crcOffset + 2] = ((crc ushr 8) and 0xFF).toByte()
        data[crcOffset + 3] = (crc and 0xFF).toByte()
    }

    private fun classifyStream(
        streamType: Int,
        data: ByteArray,
        descriptorStart: Int,
        descriptorEnd: Int,
    ): Kind? = when (streamType) {
        0x1B -> Kind.VIDEO_H264
        0x0F -> Kind.AUDIO_ADTS
        // Unified Streaming's FairPlay TS puts AVC/AAC in a private stream with a registration
        // descriptor: 'zavc' for H.264, 'zaac'/'zach'/'zacp' for AAC-LC/HE-AAC v1/v2.
        0xDB, 0x06 -> {
            var kind: Kind? = null
            var cursor = descriptorStart
            while (cursor + 2 <= descriptorEnd) {
                val tag = data[cursor].toInt() and 0xFF
                val length = data[cursor + 1].toInt() and 0xFF
                if (tag == 0x0F && length >= 4 && cursor + 6 <= descriptorEnd) {
                    val format = String(data, cursor + 2, 4, Charsets.US_ASCII).lowercase()
                    when (format) {
                        "zavc", "zav1" -> kind = Kind.VIDEO_H264
                        "zaac", "zach", "zacp" -> kind = Kind.AUDIO_ADTS
                    }
                }
                cursor += 2 + length
            }
            kind
        }
        else -> null
    }

    // ------------------------------------------------------------------ PES assembly

    private class PendingPes(
        val pid: Int,
        val kind: Kind,
        val firstPacket: ByteArray,
        payloadStart: Int,
        val startOrder: Int,
    ) {
        val payload = ByteArrayOutputStream(PACKET_SIZE * 4)
        val firstAdaptation: ByteArray? = adaptationContent(firstPacket)
        val firstCc: Int = firstPacket[3].toInt() and 0x0F

        init {
            payload.write(firstPacket, payloadStart, PACKET_SIZE - payloadStart)
        }

        fun append(packet: ByteArray, start: Int) {
            payload.write(packet, start, PACKET_SIZE - start)
        }

        fun toEvent(): PesEvent = PesEvent(
            order = startOrder,
            pid = pid,
            kind = kind,
            payload = payload.toByteArray(),
            firstAdaptation = firstAdaptation,
            firstCc = firstCc,
        )
    }

    private fun adaptationContent(packet: ByteArray): ByteArray? {
        val afc = (packet[3].toInt() ushr 4) and 0x03
        if ((afc and 0x02) == 0) return null
        val length = packet[4].toInt() and 0xFF
        // Length 0 carries no flags; a nearly full adaptation field leaves no useful payload room.
        if (length == 0 || length > 182 || 5 + length > PACKET_SIZE) return null
        return packet.copyOfRange(5, 5 + length)
    }

    private fun collectEvents(ts: ByteArray, kinds: MutableMap<Int, Kind>): List<Event> {
        val events = ArrayList<Event>()
        val pending = HashMap<Int, PendingPes>()
        var ordinal = 0
        var offset = 0
        while (offset < ts.size) {
            val packet = ts.copyOfRange(offset, offset + PACKET_SIZE)
            offset += PACKET_SIZE
            val pusi = (packet[1].toInt() and 0x40) != 0
            val pid = ((packet[1].toInt() and 0x1F) shl 8) or (packet[2].toInt() and 0xFF)
            val afc = (packet[3].toInt() ushr 4) and 0x03
            var payloadStart = 4
            if ((afc and 0x02) != 0) payloadStart += 1 + (packet[4].toInt() and 0xFF)
            val hasPayload = (afc and 0x01) != 0 && payloadStart < PACKET_SIZE
            if (pusi && hasPayload && pid != 0 && pid !in kinds) {
                // A PMT-less or private stream: the PES stream id still names the payload.
                val streamId = if (payloadStart + 3 < PACKET_SIZE &&
                    packet[payloadStart].toInt() == 0 &&
                    packet[payloadStart + 1].toInt() == 0 &&
                    packet[payloadStart + 2].toInt() == 1
                ) {
                    packet[payloadStart + 3].toInt() and 0xFF
                } else {
                    -1
                }
                when (streamId) {
                    in 0xE0..0xEF -> kinds[pid] = Kind.VIDEO_H264
                    in 0xC0..0xDF -> kinds[pid] = Kind.AUDIO_ADTS
                }
            }
            val kind = kinds[pid]
            if (kind == null || pid == 0) {
                events.add(RawEvent(ordinal, packet))
            } else if (pusi) {
                pending.remove(pid)?.let { events.add(it.toEvent()) }
                if (hasPayload) {
                    pending[pid] = PendingPes(pid, kind, packet, payloadStart, ordinal)
                } else {
                    events.add(RawEvent(ordinal, packet))
                }
            } else {
                val current = pending[pid]
                if (current != null && hasPayload) {
                    current.append(packet, payloadStart)
                } else {
                    events.add(RawEvent(ordinal, packet))
                }
            }
            ordinal++
        }
        pending.values.forEach { events.add(it.toEvent()) }
        events.sortBy { it.order }
        return events
    }

    // ------------------------------------------------------------------ PES decryption

    private class RebuiltPes(
        val bytes: ByteArray,
        val firstAdaptation: ByteArray?,
        val firstCc: Int,
    )

    private fun rebuildPes(event: PesEvent, key: ByteArray, iv: ByteArray): RebuiltPes {
        val pesBytes = event.payload
        val unchanged = RebuiltPes(pesBytes, event.firstAdaptation, event.firstCc)
        if (pesBytes.size < 9) return unchanged
        if (pesBytes[0].toInt() != 0 || pesBytes[1].toInt() != 0 || pesBytes[2].toInt() != 1) return unchanged
        if ((pesBytes[6].toInt() and 0xC0) != 0x80) return unchanged // not an MPEG-2 PES header
        val pesLength = ((pesBytes[4].toInt() and 0xFF) shl 8) or (pesBytes[5].toInt() and 0xFF)
        val headerDataLength = pesBytes[8].toInt() and 0xFF
        val esStart = 9 + headerDataLength
        if (esStart > pesBytes.size) return unchanged
        val esEnd = if (pesLength > 0) minOf(pesBytes.size, 6 + pesLength) else pesBytes.size
        if (esEnd < esStart) return unchanged
        val es = pesBytes.copyOfRange(esStart, esEnd)
        val decrypted = when (event.kind) {
            Kind.VIDEO_H264 -> decryptH264(es, key, iv)
            Kind.AUDIO_ADTS -> SampleAesAdtsDecryptor.decrypt(es, key, iv)
        }
        if (decrypted === es || decrypted.contentEquals(es)) return unchanged
        val newLength = esStart - 6 + decrypted.size
        if (pesLength > 0 && newLength > 0xFFFF) return unchanged
        val out = ByteArray(esStart + decrypted.size)
        System.arraycopy(pesBytes, 0, out, 0, esStart)
        if (pesLength > 0) {
            out[4] = ((newLength ushr 8) and 0xFF).toByte()
            out[5] = (newLength and 0xFF).toByte()
        }
        System.arraycopy(decrypted, 0, out, esStart, decrypted.size)
        return RebuiltPes(out, event.firstAdaptation, event.firstCc)
    }

    private fun decryptH264(es: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        if (es.isEmpty()) return es
        val output = ByteArrayOutputStream(es.size)
        var changed = false
        var cursor = 0
        while (cursor < es.size) {
            val startCodeLength = startCodeLength(es, cursor)
            if (startCodeLength == 0) {
                output.write(es[cursor].toInt())
                cursor++
                continue
            }
            var next = cursor + startCodeLength
            while (next < es.size && startCodeLength(es, next) == 0) next++
            val nal = es.copyOfRange(cursor + startCodeLength, next)
            val decoded = decryptNal(nal, key, iv)
            if (decoded !== nal) changed = true
            output.write(es, cursor, startCodeLength)
            output.write(decoded)
            cursor = next
        }
        return if (changed) output.toByteArray() else es
    }

    private fun startCodeLength(data: ByteArray, index: Int): Int {
        if (index + 3 < data.size &&
            data[index].toInt() == 0 && data[index + 1].toInt() == 0 &&
            data[index + 2].toInt() == 0 && data[index + 3].toInt() == 1
        ) {
            return 4
        }
        if (index + 2 < data.size &&
            data[index].toInt() == 0 && data[index + 1].toInt() == 0 &&
            data[index + 2].toInt() == 1
        ) {
            return 3
        }
        return 0
    }

    private fun decryptNal(nal: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        if (nal.size <= 48) return nal
        val type = nal[0].toInt() and 0x1F
        if (type != 1 && type != 5) return nal
        val body = discardEmulationPrevention(nal)
        if (body.size <= 48) return nal
        // Encrypted blocks at offsets 32, 192, 352, ... while a full block plus one trailing byte
        // remains (bytes_remaining() > 16 in the format description).
        val positions = ArrayList<Int>()
        var position = 32
        while (position + 16 < body.size) {
            positions.add(position)
            position += 160
        }
        if (positions.isEmpty()) return nal
        val cipher = ByteArray(positions.size * 16)
        positions.forEachIndexed { index, offset ->
            System.arraycopy(body, offset, cipher, index * 16, 16)
        }
        val plain = SampleAesAdtsDecryptor.decryptCbc(cipher, 0, cipher.size, key, iv) ?: return nal
        positions.forEachIndexed { index, offset ->
            System.arraycopy(plain, index * 16, body, offset, 16)
        }
        return body
    }

    /**
     * Removes start-code emulation prevention (00 00 03 -> 00 00) from the NAL unit. This is the
     * outer pass applied after encryption, so the result is the raw ciphertext and, after
     * decryption, the original Annex B byte stream with its own emulation prevention intact.
     */
    private fun discardEmulationPrevention(nal: ByteArray): ByteArray {
        val out = ByteArray(nal.size)
        var read = 0
        var write = 0
        while (read < nal.size) {
            if (read + 3 < nal.size &&
                nal[read].toInt() == 0 &&
                nal[read + 1].toInt() == 0 &&
                (nal[read + 2].toInt() and 0xFF) == 3
            ) {
                out[write++] = nal[read]
                out[write++] = nal[read + 1]
                read += 3
            } else {
                out[write++] = nal[read]
                read++
            }
        }
        return out.copyOf(write)
    }

    // ------------------------------------------------------------------ TS packetisation

    private fun emitPes(
        out: ByteArrayOutputStream,
        pes: ByteArray,
        pid: Int,
        firstAdaptation: ByteArray?,
        firstCc: Int,
        nextCc: MutableMap<Int, Int>,
    ) {
        if (pes.isEmpty()) return
        var cc = nextCc[pid] ?: firstCc
        var offset = 0
        var isFirst = true
        while (offset < pes.size) {
            val remaining = pes.size - offset
            val packet = ByteArray(PACKET_SIZE)
            val adaptation: ByteArray?
            val payloadSize: Int
            if (isFirst && firstAdaptation != null && firstAdaptation.size <= 182) {
                val capacity = 183 - firstAdaptation.size
                if (remaining < capacity) {
                    val extra = capacity - remaining
                    adaptation = ByteArray(firstAdaptation.size + extra).also { content ->
                        System.arraycopy(firstAdaptation, 0, content, 0, firstAdaptation.size)
                        for (i in firstAdaptation.size until content.size) content[i] = 0xFF.toByte()
                    }
                    payloadSize = remaining
                } else {
                    adaptation = firstAdaptation
                    payloadSize = capacity
                }
            } else if (remaining < 184) {
                val length = 183 - remaining
                adaptation = ByteArray(length).also { content ->
                    for (i in 1 until content.size) content[i] = 0xFF.toByte()
                }
                payloadSize = remaining
            } else {
                adaptation = null
                payloadSize = 184
            }
            packet[0] = SYNC_BYTE.toByte()
            packet[1] = ((if (isFirst) 0x40 else 0x00) or ((pid ushr 8) and 0x1F)).toByte()
            packet[2] = (pid and 0xFF).toByte()
            val payloadStart: Int
            if (adaptation != null) {
                packet[3] = (0x30 or (cc and 0x0F)).toByte()
                packet[4] = adaptation.size.toByte()
                System.arraycopy(adaptation, 0, packet, 5, adaptation.size)
                payloadStart = 5 + adaptation.size
            } else {
                packet[3] = (0x10 or (cc and 0x0F)).toByte()
                payloadStart = 4
            }
            System.arraycopy(pes, offset, packet, payloadStart, payloadSize)
            out.write(packet)
            offset += payloadSize
            isFirst = false
            cc = (cc + 1) and 0x0F
        }
        nextCc[pid] = cc
    }
}
