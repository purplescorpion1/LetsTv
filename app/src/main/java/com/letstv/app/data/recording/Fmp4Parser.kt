package com.letstv.app.data.recording

import com.letstv.app.data.cast.Mp4Box
import com.letstv.app.data.cast.Mp4Boxes

/**
 * ISO BMFF knowledge needed to record fragmented MP4 streams (DASH, SmoothStreaming, HLS fMP4):
 *
 *  - [Fmp4Boxes] walks a box tree from arbitrary offsets (sample entries keep fixed fields before
 *    their children, so those children start past the entry's payload).
 *  - [Fmp4InitParser] reads an initialization segment (`moov`): track kind, timescale, sample entry
 *    and the codec configuration the TS remuxer needs (avcC/hvcC parameter sets, esds AudioSpecific
 *    Config, AC-3 sample entry).
 *  - [Fmp4FragmentParser] reads `moof`/`mdat` pairs: per-track base decode time (`tfdt`) and samples
 *    with size, duration, composition offset and sync flag.
 *  - [AscParser] reads an AudioSpecificConfig (from `esds` or a SmoothStreaming CodecPrivateData).
 */
internal object Fmp4Boxes {

    fun children(data: ByteArray, start: Int, end: Int): List<Mp4Box> {
        val result = ArrayList<Mp4Box>()
        var offset = start
        while (offset + 8 <= end) {
            var size = Mp4Boxes.readInt(data, offset).toLong() and 0xFFFFFFFFL
            var headerSize = 8
            if (size == 1L) {
                if (offset + 16 > end) break
                size = Mp4Boxes.readLong(data, offset + 8)
                headerSize = 16
            } else if (size == 0L) {
                size = (end - offset).toLong()
            }
            if (size < headerSize || offset + size > end) break
            val type = Mp4Boxes.type(data, offset + 4)
            if (type.any { it.code !in 0x20..0x7E }) break
            result.add(
                Mp4Box(
                    type = type,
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

    fun topLevel(data: ByteArray): List<Mp4Box> = children(data, 0, data.size)

    fun child(data: ByteArray, parent: Mp4Box, type: String): Mp4Box? =
        children(data, parent.payloadStart, parent.end).firstOrNull { it.type == type }

    fun readShort(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    fun readUInt(data: ByteArray, offset: Int): Long =
        Mp4Boxes.readInt(data, offset).toLong() and 0xFFFFFFFFL

    fun read24(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 16) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            (data[offset + 2].toInt() and 0xFF)
}

internal enum class MediaKind { VIDEO, AUDIO }

internal sealed class Fmp4Codec {
    data class Avc(val lengthSize: Int, val parameterSets: List<ByteArray>) : Fmp4Codec()
    data class Hevc(val lengthSize: Int, val parameterSets: List<ByteArray>) : Fmp4Codec()
    data class Aac(
        val audioObjectType: Int,
        val sampleRateIndex: Int,
        val sampleRate: Int,
        val channelConfig: Int,
    ) : Fmp4Codec()

    data class Ac3(val enhanced: Boolean) : Fmp4Codec()
    data class Mp3(val mpeg2: Boolean) : Fmp4Codec()
}

internal val Fmp4Codec.streamType: Int
    get() = when (this) {
        is Fmp4Codec.Avc -> 0x1B
        is Fmp4Codec.Hevc -> 0x24
        is Fmp4Codec.Aac -> 0x0F
        is Fmp4Codec.Ac3 -> if (enhanced) 0x87 else 0x81
        is Fmp4Codec.Mp3 -> 0x03
    }

/** One track the recorder can pull samples from and write into an MPEG-TS program. */
internal data class Fmp4TrackConfig(
    val kind: MediaKind,
    val timescale: Long,
    val codec: Fmp4Codec,
    val sampleRate: Int = 0,
    val channels: Int = 0,
    val trackId: Int = 0,
    val defaultSampleDuration: Long = 0L,
    val defaultSampleSize: Int = 0,
    val defaultSampleFlags: Int = 0,
)

internal data class AudioSpecificConfig(
    val audioObjectType: Int,
    val sampleRateIndex: Int,
    val sampleRate: Int,
    val channelConfig: Int,
)

internal object AscParser {

    val SAMPLE_RATES = intArrayOf(
        96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350,
    )

    fun parse(bytes: ByteArray): AudioSpecificConfig? {
        if (bytes.isEmpty()) return null
        val reader = BitReader(bytes)
        var objectType = reader.read(5) ?: return null
        if (objectType == 31) {
            val ext = reader.read(6) ?: return null
            objectType = 32 + ext
        }
        if (objectType <= 0 || objectType > 30) return null
        var rateIndex = reader.read(4) ?: return null
        val rate: Int
        if (rateIndex == 15) {
            rate = reader.read(24) ?: return null
            rateIndex = SAMPLE_RATES.indexOf(rate).takeIf { it >= 0 } ?: return null
        } else {
            rate = SAMPLE_RATES.getOrNull(rateIndex) ?: return null
        }
        val channels = reader.read(4) ?: return null
        if (objectType == 5 || objectType == 29) {
            // HE-AAC signals SBR: ADTS carries the AAC-LC core with the output sample rate.
            val extIndex = reader.read(4) ?: return null
            val extRate: Int
            val resolvedIndex: Int
            if (extIndex == 15) {
                extRate = reader.read(24) ?: return null
                resolvedIndex = SAMPLE_RATES.indexOf(extRate).takeIf { it >= 0 } ?: rateIndex
            } else {
                extRate = SAMPLE_RATES.getOrNull(extIndex) ?: rate
                resolvedIndex = if (SAMPLE_RATES.getOrNull(extIndex) != null) extIndex else rateIndex
            }
            val extObjectType = reader.read(5) ?: 2
            return AudioSpecificConfig(
                audioObjectType = if (extObjectType in 1..4) extObjectType else 2,
                sampleRateIndex = resolvedIndex,
                sampleRate = extRate,
                channelConfig = channels,
            )
        }
        return AudioSpecificConfig(objectType, rateIndex, rate, channels)
    }

    fun sampleRateIndex(sampleRate: Int): Int =
        SAMPLE_RATES.indexOf(sampleRate).takeIf { it >= 0 } ?: 4

    fun buildConfig(sampleRate: Int, channels: Int): ByteArray {
        val index = sampleRateIndex(sampleRate)
        val value = (2 shl 11) or (index shl 7) or ((channels and 0x0F) shl 3)
        return byteArrayOf(((value ushr 8) and 0xFF).toByte(), (value and 0xFF).toByte())
    }

    private class BitReader(private val data: ByteArray) {
        private var bit = 0
        private val totalBits = data.size * 8

        fun read(count: Int): Int? {
            if (bit + count > totalBits) return null
            var value = 0
            repeat(count) {
                val byteIndex = bit ushr 3
                val bitIndex = 7 - (bit and 7)
                value = (value shl 1) or ((data[byteIndex].toInt() ushr bitIndex) and 1)
                bit++
            }
            return value
        }
    }
}

internal object Fmp4InitParser {

    private val videoEntryTypes = setOf("avc1", "avc3", "hev1", "hvc1", "encv", "vp09", "av01")
    private val audioEntryTypes = setOf("mp4a", "ac-3", "ec-3", "enca", "Opus", "fLaC")

    /** The media tracks declared by an initialization segment (`moov`). */
    fun parse(init: ByteArray): List<Fmp4TrackConfig> {
        val moov = Fmp4Boxes.topLevel(init).firstOrNull { it.type == "moov" } ?: return emptyList()
        val defaults = parseTrex(init, moov)
        val result = ArrayList<Fmp4TrackConfig>()
        Fmp4Boxes.children(init, moov.payloadStart, moov.end)
            .filter { it.type == "trak" }
            .forEach { trak ->
                parseTrack(init, trak, defaults)?.let(result::add)
            }
        return result
    }

    private class TrexDefaults(
        val duration: Long,
        val size: Int,
        val flags: Int,
    )

    private fun parseTrex(data: ByteArray, moov: Mp4Box): Map<Int, TrexDefaults> {
        val mvex = Fmp4Boxes.child(data, moov, "mvex") ?: return emptyMap()
        val result = HashMap<Int, TrexDefaults>()
        Fmp4Boxes.children(data, mvex.payloadStart, mvex.end)
            .filter { it.type == "trex" }
            .forEach { trex ->
                val p = trex.payloadStart
                if (p + 24 > trex.end) return@forEach
                val trackId = Mp4Boxes.readInt(data, p + 4)
                val duration = Fmp4Boxes.readUInt(data, p + 12)
                val size = Mp4Boxes.readInt(data, p + 16)
                val flags = Mp4Boxes.readInt(data, p + 20)
                result[trackId] = TrexDefaults(duration, size, flags)
            }
        return result
    }

    private fun parseTrack(
        data: ByteArray,
        trak: Mp4Box,
        defaults: Map<Int, TrexDefaults>,
    ): Fmp4TrackConfig? {
        val tkhd = Fmp4Boxes.child(data, trak, "tkhd") ?: return null
        val trackId = parseTkhdId(data, tkhd)
        val mdia = Fmp4Boxes.child(data, trak, "mdia") ?: return null
        val mdhd = Fmp4Boxes.child(data, mdia, "mdhd") ?: return null
        val timescale = parseMdhdTimescale(data, mdhd) ?: return null
        val hdlr = Fmp4Boxes.child(data, mdia, "hdlr") ?: return null
        val handler = if (hdlr.payloadStart + 12 <= hdlr.end) {
            String(data, hdlr.payloadStart + 8, 4, Charsets.US_ASCII)
        } else {
            ""
        }
        val minf = Fmp4Boxes.child(data, mdia, "minf") ?: return null
        val stbl = Fmp4Boxes.child(data, minf, "stbl") ?: return null
        val stsd = Fmp4Boxes.child(data, stbl, "stsd") ?: return null
        val entry = Fmp4Boxes.children(data, stsd.payloadStart + 8, stsd.end).firstOrNull() ?: return null
        val trex = defaults[trackId]
        val base = when {
            handler == "vide" || entry.type in videoEntryTypes -> parseVideo(data, entry, timescale)
            handler == "soun" || entry.type in audioEntryTypes -> parseAudio(data, entry, timescale)
            else -> null
        } ?: return null
        return base.copy(
            trackId = trackId,
            defaultSampleDuration = trex?.duration ?: 0L,
            defaultSampleSize = trex?.size ?: 0,
            defaultSampleFlags = trex?.flags ?: 0,
        )
    }

    private fun parseTkhdId(data: ByteArray, tkhd: Mp4Box): Int {
        val p = tkhd.payloadStart
        if (p + 4 > tkhd.end) return 0
        val version = data[p].toInt() and 0xFF
        val offset = p + if (version == 1) 20 else 12
        return if (offset + 4 <= tkhd.end) Mp4Boxes.readInt(data, offset) else 0
    }

    private fun parseMdhdTimescale(data: ByteArray, mdhd: Mp4Box): Long? {
        val p = mdhd.payloadStart
        if (p + 4 > mdhd.end) return null
        val version = data[p].toInt() and 0xFF
        val offset = p + if (version == 1) 20 else 12
        if (offset + 4 > mdhd.end) return null
        return Fmp4Boxes.readUInt(data, offset).takeIf { it > 0L }
    }

    private fun parseVideo(data: ByteArray, entry: Mp4Box, timescale: Long): Fmp4TrackConfig? {
        val childrenStart = entry.payloadStart + 78
        val children = if (childrenStart < entry.end) {
            Fmp4Boxes.children(data, childrenStart, entry.end)
        } else {
            emptyList()
        }
        val avcC = children.firstOrNull { it.type == "avcC" }
            ?: Mp4Boxes.findScanned(data, entry, "avcC")
        if (avcC != null) {
            val codec = parseAvcC(data, avcC.payloadStart, avcC.end) ?: return null
            return Fmp4TrackConfig(MediaKind.VIDEO, timescale, codec)
        }
        val hvcC = children.firstOrNull { it.type == "hvcC" }
            ?: Mp4Boxes.findScanned(data, entry, "hvcC")
        if (hvcC != null) {
            val codec = parseHvcC(data, hvcC.payloadStart, hvcC.end) ?: return null
            return Fmp4TrackConfig(MediaKind.VIDEO, timescale, codec)
        }
        return null
    }

    private fun parseAudio(data: ByteArray, entry: Mp4Box, timescale: Long): Fmp4TrackConfig? {
        val p = entry.payloadStart
        if (p + 28 > entry.end) return null
        val version = Fmp4Boxes.readShort(data, p + 8)
        val channels = Fmp4Boxes.readShort(data, p + 16)
        val sampleRate = Mp4Boxes.readInt(data, p + 24) ushr 16
        val fixed = when (version) {
            1 -> 28 + 16
            2 -> 28 + 36
            else -> 28
        }
        val childrenStart = p + fixed
        val children = if (childrenStart < entry.end) {
            Fmp4Boxes.children(data, childrenStart, entry.end)
        } else {
            emptyList()
        }
        val esds = children.firstOrNull { it.type == "esds" }
            ?: Mp4Boxes.findScanned(data, entry, "esds")
        val entryType = entry.type
        if (entryType == "ac-3" || entryType == "ec-3" || children.any { it.type == "dec3" || it.type == "dac3" }) {
            return Fmp4TrackConfig(
                kind = MediaKind.AUDIO,
                timescale = timescale,
                codec = Fmp4Codec.Ac3(enhanced = entryType == "ec-3" || children.any { it.type == "dec3" }),
                sampleRate = sampleRate,
                channels = channels,
            )
        }
        if (esds != null) {
            val info = parseEsds(data, esds)
            if (info != null) {
                if (info.objectType in setOf(0x69, 0x6B)) {
                    return Fmp4TrackConfig(
                        kind = MediaKind.AUDIO,
                        timescale = timescale,
                        codec = Fmp4Codec.Mp3(mpeg2 = info.objectType == 0x69),
                        sampleRate = sampleRate,
                        channels = channels,
                    )
                }
                val asc = info.audioSpecificConfig?.let(AscParser::parse)
                if (asc != null) {
                    return Fmp4TrackConfig(
                        kind = MediaKind.AUDIO,
                        timescale = timescale,
                        codec = Fmp4Codec.Aac(
                            audioObjectType = asc.audioObjectType,
                            sampleRateIndex = asc.sampleRateIndex,
                            sampleRate = asc.sampleRate,
                            channelConfig = asc.channelConfig,
                        ),
                        sampleRate = asc.sampleRate,
                        channels = if (asc.channelConfig > 0) asc.channelConfig else channels,
                    )
                }
                if (info.objectType in setOf(0x40, 0x66, 0x67, 0x68)) {
                    val config = AscParser.buildConfig(sampleRate, channels)
                    val parsed = AscParser.parse(config) ?: return null
                    return Fmp4TrackConfig(
                        kind = MediaKind.AUDIO,
                        timescale = timescale,
                        codec = Fmp4Codec.Aac(
                            audioObjectType = parsed.audioObjectType,
                            sampleRateIndex = parsed.sampleRateIndex,
                            sampleRate = parsed.sampleRate,
                            channelConfig = parsed.channelConfig,
                        ),
                        sampleRate = parsed.sampleRate,
                        channels = channels,
                    )
                }
            }
        }
        // Unknown audio entry with a sensible sample rate: assume AAC-LC if channels are declared.
        if (channels > 0 && sampleRate > 0) {
            val config = AscParser.buildConfig(sampleRate, channels)
            val parsed = AscParser.parse(config) ?: return null
            return Fmp4TrackConfig(
                kind = MediaKind.AUDIO,
                timescale = timescale,
                codec = Fmp4Codec.Aac(
                    audioObjectType = parsed.audioObjectType,
                    sampleRateIndex = parsed.sampleRateIndex,
                    sampleRate = parsed.sampleRate,
                    channelConfig = parsed.channelConfig,
                ),
                sampleRate = parsed.sampleRate,
                channels = channels,
            )
        }
        return null
    }

    internal fun parseAvcC(data: ByteArray, start: Int, end: Int): Fmp4Codec.Avc? {
        if (start + 7 > end) return null
        val lengthSize = (data[start + 4].toInt() and 0x03) + 1
        var pos = start + 5
        val sets = ArrayList<ByteArray>()
        val numSps = data[pos++].toInt() and 0x1F
        repeat(numSps) {
            if (pos + 2 > end) return null
            val len = Fmp4Boxes.readShort(data, pos)
            pos += 2
            if (len <= 0 || pos + len > end) return null
            sets.add(data.copyOfRange(pos, pos + len))
            pos += len
        }
        if (pos + 1 > end) return null
        val numPps = data[pos++].toInt() and 0xFF
        repeat(numPps) {
            if (pos + 2 > end) return null
            val len = Fmp4Boxes.readShort(data, pos)
            pos += 2
            if (len <= 0 || pos + len > end) return null
            sets.add(data.copyOfRange(pos, pos + len))
            pos += len
        }
        // `avc3` carries SPS/PPS in-band inside mdat instead of the init avcC box, so empty sets are valid.
        return Fmp4Codec.Avc(lengthSize, sets)
    }

    internal fun parseHvcC(data: ByteArray, start: Int, end: Int): Fmp4Codec.Hevc? {
        if (start + 23 > end) return null
        val lengthSize = (data[start + 21].toInt() and 0x03) + 1
        val numArrays = data[start + 22].toInt() and 0xFF
        var pos = start + 23
        val sets = ArrayList<ByteArray>()
        repeat(numArrays) {
            if (pos + 3 > end) return null
            val nalType = data[pos].toInt() and 0x3F
            val count = Fmp4Boxes.readShort(data, pos + 1)
            pos += 3
            repeat(count) {
                if (pos + 2 > end) return null
                val len = Fmp4Boxes.readShort(data, pos)
                pos += 2
                if (len <= 0 || pos + len > end) return null
                if (nalType == 32 || nalType == 33 || nalType == 34) {
                    sets.add(data.copyOfRange(pos, pos + len))
                }
                pos += len
            }
        }
        // `hev1` carries parameter sets in-band inside mdat instead of hvcC, so empty sets are valid.
        return Fmp4Codec.Hevc(lengthSize, sets)
    }

    private class EsdsInfo(
        val objectType: Int,
        val audioSpecificConfig: ByteArray?,
    )

    private fun parseEsds(data: ByteArray, esds: Mp4Box): EsdsInfo? {
        var pos = esds.payloadStart + 4
        while (pos + 2 <= esds.end) {
            val tag = data[pos].toInt() and 0xFF
            val length = readDescriptorLength(data, pos + 1, esds.end) ?: return null
            val contentStart = length.second
            val contentEnd = minOf(esds.end, contentStart + length.first)
            when (tag) {
                0x03 -> return parseEsDescriptor(data, contentStart, contentEnd)
                0x04 -> return parseDecoderConfig(data, contentStart, contentEnd)
                else -> Unit
            }
            if (contentEnd <= pos) return null
            pos = contentEnd
        }
        return null
    }

    private fun parseEsDescriptor(data: ByteArray, start: Int, end: Int): EsdsInfo? {
        if (start + 3 > end) return null
        val flags = data[start + 2].toInt() and 0xFF
        var pos = start + 3
        if (flags and 0x80 != 0) pos += 2
        if (flags and 0x40 != 0) {
            if (pos >= end) return null
            pos += 1 + (data[pos].toInt() and 0xFF)
        }
        if (flags and 0x20 != 0) pos += 2
        if (pos + 2 > end) return null
        val tag = data[pos].toInt() and 0xFF
        val length = readDescriptorLength(data, pos + 1, end) ?: return null
        val cstart = length.second
        val cend = minOf(end, cstart + length.first)
        if (tag == 0x04) return parseDecoderConfig(data, cstart, cend)
        return null
    }

    private fun parseDecoderConfig(data: ByteArray, start: Int, end: Int): EsdsInfo? {
        if (start + 13 > end) return null
        val objectType = data[start].toInt() and 0xFF
        var pos = start + 13
        var asc: ByteArray? = null
        while (pos + 2 <= end) {
            val tag = data[pos].toInt() and 0xFF
            val length = readDescriptorLength(data, pos + 1, end) ?: break
            val cstart = length.second
            val cend = minOf(end, cstart + length.first)
            if (tag == 0x05) {
                asc = data.copyOfRange(cstart, cend)
                break
            }
            if (cend <= pos) break
            pos = cend
        }
        return EsdsInfo(objectType, asc)
    }

    private fun readDescriptorLength(data: ByteArray, offset: Int, end: Int): Pair<Int, Int>? {
        var pos = offset
        var length = 0
        var count = 0
        while (pos < end && count < 4) {
            val b = data[pos++].toInt() and 0xFF
            length = (length shl 7) or (b and 0x7F)
            count++
            if (b and 0x80 == 0) return length to pos
        }
        return null
    }
}

internal data class Fmp4Sample(
    val offset: Int,
    val size: Int,
    val duration: Long,
    val compositionOffset: Long,
    val isSync: Boolean,
)

internal data class Fmp4TrackFragment(
    val trackId: Int,
    val baseDecodeTime: Long?,
    val samples: List<Fmp4Sample>,
)

internal object Fmp4FragmentParser {

    /** Parses every `moof`/`mdat` pair in a segment, grouped by track fragment. */
    fun parse(data: ByteArray, defaultConfig: Fmp4TrackConfig? = null): List<Fmp4TrackFragment> {
        val top = Fmp4Boxes.topLevel(data)
        val result = ArrayList<Fmp4TrackFragment>()
        var lastMdat: Mp4Box? = null
        for (box in top) {
            if (box.type == "mdat") lastMdat = box
        }
        top.forEachIndexed { index, box ->
            if (box.type != "moof") return@forEachIndexed
            val mdat = top.drop(index + 1).firstOrNull { it.type == "mdat" }
                ?: lastMdat
                ?: return@forEachIndexed
            parseMoof(data, box, mdat, defaultConfig, result)
        }
        return result
    }

    private fun parseMoof(
        data: ByteArray,
        moof: Mp4Box,
        mdat: Mp4Box,
        defaultConfig: Fmp4TrackConfig?,
        out: MutableList<Fmp4TrackFragment>,
    ) {
        val trafs = Fmp4Boxes.children(data, moof.payloadStart, moof.end)
            .filter { it.type == "traf" }
        var cursor = -1
        trafs.forEach { traf ->
            val children = Fmp4Boxes.children(data, traf.payloadStart, traf.end)
            val tfhd = children.firstOrNull { it.type == "tfhd" } ?: return@forEach
            val tfhdPos = tfhd.payloadStart
            if (tfhdPos + 8 > tfhd.end) return@forEach
            val tfFlags = Fmp4Boxes.read24(data, tfhdPos + 1)
            val trackId = Mp4Boxes.readInt(data, tfhdPos + 4)
            val trex = defaultConfig?.takeIf { it.trackId == 0 || it.trackId == trackId }
            var pos = tfhdPos + 8
            var baseDataOffset: Long? = null
            var defaultDuration = trex?.defaultSampleDuration ?: 0L
            var hasDefaultDuration = defaultDuration > 0L
            var defaultSize = trex?.defaultSampleSize ?: 0
            var hasDefaultSize = defaultSize > 0
            var defaultFlags = trex?.defaultSampleFlags ?: 0
            var hasDefaultFlags = defaultFlags != 0
            if (tfFlags and 0x000001 != 0) {
                if (pos + 8 > tfhd.end) return@forEach
                baseDataOffset = Mp4Boxes.readLong(data, pos)
                pos += 8
            }
            if (tfFlags and 0x000002 != 0) pos += 4
            if (tfFlags and 0x000008 != 0) {
                if (pos + 4 > tfhd.end) return@forEach
                defaultDuration = Fmp4Boxes.readUInt(data, pos)
                hasDefaultDuration = true
                pos += 4
            }
            if (tfFlags and 0x000010 != 0) {
                if (pos + 4 > tfhd.end) return@forEach
                defaultSize = Mp4Boxes.readInt(data, pos)
                hasDefaultSize = true
                pos += 4
            }
            if (tfFlags and 0x000020 != 0) {
                if (pos + 4 > tfhd.end) return@forEach
                defaultFlags = Mp4Boxes.readInt(data, pos)
                hasDefaultFlags = true
                pos += 4
            }

            val tfdt = children.firstOrNull { it.type == "tfdt" }
            var baseDecodeTime: Long? = null
            if (tfdt != null && tfdt.payloadStart + 8 <= tfdt.end) {
                val version = data[tfdt.payloadStart].toInt() and 0xFF
                baseDecodeTime = if (version == 1 && tfdt.payloadStart + 12 <= tfdt.end) {
                    Mp4Boxes.readLong(data, tfdt.payloadStart + 4)
                } else {
                    Fmp4Boxes.readUInt(data, tfdt.payloadStart + 4)
                }
            }

            val samples = ArrayList<Fmp4Sample>()
            children.filter { it.type == "trun" }.forEach { trun ->
                val tp = trun.payloadStart
                if (tp + 8 > trun.end) return@forEach
                val version = data[tp].toInt() and 0xFF
                val flags = Fmp4Boxes.read24(data, tp + 1)
                val count = Mp4Boxes.readInt(data, tp + 4)
                if (count <= 0) return@forEach
                var to = tp + 8
                var dataOffset: Int? = null
                if (flags and 0x000001 != 0) {
                    if (to + 4 > trun.end) return@forEach
                    dataOffset = Mp4Boxes.readInt(data, to)
                    to += 4
                }
                var firstSampleFlags: Int? = null
                if (flags and 0x000004 != 0) {
                    if (to + 4 > trun.end) return@forEach
                    firstSampleFlags = Mp4Boxes.readInt(data, to)
                    to += 4
                }
                val sampleStart = resolveSampleStart(dataOffset, baseDataOffset, moof, mdat, cursor)
                var samplePos = sampleStart
                repeat(count) {
                    var duration = if (hasDefaultDuration) defaultDuration else 0L
                    if (flags and 0x000100 != 0) {
                        if (to + 4 > trun.end) return@repeat
                        duration = Fmp4Boxes.readUInt(data, to)
                        to += 4
                    }
                    var size = if (hasDefaultSize) defaultSize else 0
                    if (flags and 0x000200 != 0) {
                        if (to + 4 > trun.end) return@repeat
                        size = Mp4Boxes.readInt(data, to)
                        to += 4
                    }
                    var sampleFlags = when {
                        it == 0 && firstSampleFlags != null -> firstSampleFlags
                        hasDefaultFlags -> defaultFlags
                        else -> 0
                    }
                    if (flags and 0x000400 != 0) {
                        if (to + 4 > trun.end) return@repeat
                        sampleFlags = Mp4Boxes.readInt(data, to)
                        to += 4
                    }
                    var compositionOffset = 0L
                    if (flags and 0x000800 != 0) {
                        if (to + 4 > trun.end) return@repeat
                        val raw = Mp4Boxes.readInt(data, to)
                        compositionOffset = if (version == 0) raw.toLong() and 0xFFFFFFFFL else raw.toLong()
                        to += 4
                    }
                    if (size > 0 && samplePos >= mdat.payloadStart && samplePos + size <= mdat.end) {
                        samples.add(
                            Fmp4Sample(
                                offset = samplePos,
                                size = size,
                                duration = duration,
                                compositionOffset = compositionOffset,
                                isSync = (sampleFlags and 0x00010000) == 0,
                            ),
                        )
                        samplePos += size
                    }
                }
                cursor = samplePos
            }
            if (samples.isNotEmpty()) {
                out.add(Fmp4TrackFragment(trackId, baseDecodeTime, samples))
            }
        }
    }

    private fun resolveSampleStart(
        dataOffset: Int?,
        baseDataOffset: Long?,
        moof: Mp4Box,
        mdat: Mp4Box,
        cursor: Int,
    ): Int {
        if (dataOffset != null) {
            val base = baseDataOffset?.toInt() ?: moof.start
            val candidate = base + dataOffset
            if (candidate in mdat.payloadStart..mdat.end) return candidate
            val alt = moof.start + dataOffset
            if (alt in mdat.payloadStart..mdat.end) return alt
            if (cursor >= mdat.payloadStart && cursor <= mdat.end) return cursor
            return mdat.payloadStart
        }
        if (cursor >= mdat.payloadStart && cursor <= mdat.end) return cursor
        return mdat.payloadStart
    }
}
