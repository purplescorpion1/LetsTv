package com.letstv.app.data.recording

import com.letstv.app.data.cast.DashPlanner
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.w3c.dom.Node

/** One QualityLevel of a SmoothStreaming StreamIndex. */
internal data class SmoothQuality(
    val index: String,
    val bitrate: Long,
    val fourCC: String,
    val codecPrivateData: ByteArray?,
    val samplingRate: Int,
    val channels: Int,
    val maxWidth: Int,
    val maxHeight: Int,
)

/** A run of fragments sharing one start time and duration. `count` matches the MS-SSTR repeat count. */
internal data class SmoothRepeat(val startTime: Long, val duration: Long, val count: Long)

internal data class SmoothChunk(val index: Long, val startTime: Long, val duration: Long)

/** One StreamIndex (video or audio) with its timeline kept compact so huge live repeat counts stay cheap. */
internal data class SmoothStream(
    val type: String,
    val timeScale: Long,
    val urlTemplate: String?,
    val qualities: List<SmoothQuality>,
    val repeats: List<SmoothRepeat>,
    val totalChunks: Long,
) {
    fun chunkAt(index: Long): SmoothChunk? {
        if (index < 0 || index >= totalChunks) return null
        var remaining = index
        for (repeat in repeats) {
            if (remaining < repeat.count) {
                return SmoothChunk(
                    index = index,
                    startTime = repeat.startTime + remaining * repeat.duration,
                    duration = repeat.duration,
                )
            }
            remaining -= repeat.count
        }
        return null
    }

    fun chunksFrom(startIndex: Long, max: Int): List<SmoothChunk> {
        if (max <= 0 || startIndex >= totalChunks) return emptyList()
        val result = ArrayList<SmoothChunk>()
        var index = startIndex.coerceAtLeast(0L)
        while (index < totalChunks && result.size < max) {
            result.add(chunkAt(index) ?: break)
            index++
        }
        return result
    }

    /** Chunks whose start time is strictly after [lastStartTime], oldest first. */
    fun chunksAfter(lastStartTime: Long, max: Int): List<SmoothChunk> {
        if (max <= 0) return emptyList()
        val result = ArrayList<SmoothChunk>()
        var baseIndex = 0L
        for (repeat in repeats) {
            if (repeat.count <= 0L) continue
            if (repeat.duration <= 0L) {
                baseIndex += repeat.count
                continue
            }
            val repeatEnd = repeat.startTime + repeat.count * repeat.duration
            if (repeatEnd <= lastStartTime) {
                baseIndex += repeat.count
                continue
            }
            val offset = if (lastStartTime < repeat.startTime) {
                0L
            } else {
                (lastStartTime - repeat.startTime) / repeat.duration + 1L
            }.coerceAtLeast(0L)
            var i = offset
            while (i < repeat.count && result.size < max) {
                result.add(
                    SmoothChunk(
                        index = baseIndex + i,
                        startTime = repeat.startTime + i * repeat.duration,
                        duration = repeat.duration,
                    ),
                )
                i++
            }
            baseIndex += repeat.count
            if (result.size >= max) break
        }
        return result
    }
}

internal data class SmoothManifest(
    val sourceUrl: String,
    val duration: Long,
    val isLive: Boolean,
    val isProtected: Boolean,
    val streams: List<SmoothStream>,
)

internal object SmoothManifestParser {

    fun parse(xml: String, manifestUrl: String): SmoothManifest? {
        val document = try {
            val factory = DocumentBuilderFactory.newInstance()
            factory.isNamespaceAware = false
            runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            factory.isExpandEntityReferences = false
            factory.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray()))
        } catch (_: Exception) {
            return null
        }
        val root = document.documentElement ?: return null
        if (!root.tagName.substringAfter(':').equals("SmoothStreamingMedia", ignoreCase = true)) return null
        val timeScale = root.getAttribute("TimeScale").toLongOrNull()?.takeIf { it > 0L } ?: 10_000_000L
        val duration = root.getAttribute("Duration").toLongOrNull() ?: 0L
        val isLive = root.getAttribute("IsLive").equals("TRUE", ignoreCase = true)
        val isProtected = children(root, "Protection").isNotEmpty()
        val streams = children(root, "StreamIndex").mapNotNull { parseStream(it, timeScale) }
        return SmoothManifest(manifestUrl, duration, isLive, isProtected, streams)
    }

    private fun parseStream(element: Element, manifestScale: Long): SmoothStream? {
        val type = element.getAttribute("Type").trim().lowercase()
        if (type != "video" && type != "audio") return null
        val timeScale = element.getAttribute("TimeScale").toLongOrNull()?.takeIf { it > 0L } ?: manifestScale
        val url = element.getAttribute("Url").trim().ifBlank { null }
        val qualities = children(element, "QualityLevel").map { quality ->
            SmoothQuality(
                index = quality.getAttribute("Index"),
                bitrate = quality.getAttribute("Bitrate").toLongOrNull() ?: 0L,
                fourCC = quality.getAttribute("FourCC").trim(),
                codecPrivateData = hexToBytes(quality.getAttribute("CodecPrivateData")),
                samplingRate = quality.getAttribute("SamplingRate").toIntOrNull() ?: 0,
                channels = quality.getAttribute("Channels").toIntOrNull() ?: 0,
                maxWidth = quality.getAttribute("MaxWidth").toIntOrNull() ?: 0,
                maxHeight = quality.getAttribute("MaxHeight").toIntOrNull() ?: 0,
            )
        }
        val repeats = ArrayList<SmoothRepeat>()
        var total = 0L
        var cursor = 0L
        var lastDuration = 0L
        children(element, "c").forEach { c ->
            val explicitStart = if (c.hasAttribute("t")) c.getAttribute("t").toLongOrNull() else null
            val explicitDuration = if (c.hasAttribute("d")) c.getAttribute("d").toLongOrNull() else null
            val repeatCount = if (c.hasAttribute("r")) c.getAttribute("r").toLongOrNull() else null
            val start = explicitStart ?: cursor
            var duration = explicitDuration ?: lastDuration
            if (duration <= 0L) duration = 2_000L * timeScale / 1000L
            val count = (repeatCount ?: 1L).coerceAtLeast(1L)
            repeats.add(SmoothRepeat(start, duration, count))
            cursor = start + count * duration
            lastDuration = duration
            total += count
        }
        return SmoothStream(type, timeScale, url, qualities, repeats, total)
    }

    private fun children(parent: Element, tag: String): List<Element> {
        val result = ArrayList<Element>()
        val nodes = parent.childNodes
        for (index in 0 until nodes.length) {
            val node = nodes.item(index)
            if (node.nodeType != Node.ELEMENT_NODE) continue
            val element = node as Element
            if (element.tagName.substringAfter(':').equals(tag, ignoreCase = true)) result.add(element)
        }
        return result
    }

    private fun hexToBytes(hex: String?): ByteArray? {
        val clean = hex?.trim()?.removePrefix("0x")?.removePrefix("0X") ?: return null
        if (clean.isEmpty() || clean.length % 2 != 0) return null
        return runCatching {
            ByteArray(clean.length / 2) { index ->
                clean.substring(index * 2, index * 2 + 2).toInt(16).toByte()
            }
        }.getOrNull()
    }
}

/** Builds the same codec configuration the fMP4 init parser produces, from SmoothStreaming attributes. */
internal object SmoothCodecs {

    private val aacFourCCs = setOf("AAC", "AACL", "AACH", "AACP", "")

    fun isAac(fourCC: String): Boolean = fourCC.trim().uppercase() in aacFourCCs

    fun videoConfig(quality: SmoothQuality, timeScale: Long): Fmp4TrackConfig? {
        return when (quality.fourCC.trim().uppercase()) {
            "H264", "X264", "AVC1", "DAVC" -> {
                val codec = avcFromPrivate(quality.codecPrivateData) ?: return null
                Fmp4TrackConfig(MediaKind.VIDEO, timeScale, codec)
            }
            "HEVC", "H265", "HVC1", "HEV1" -> {
                val codec = hevcFromPrivate(quality.codecPrivateData) ?: return null
                Fmp4TrackConfig(MediaKind.VIDEO, timeScale, codec)
            }
            else -> null
        }
    }

    fun audioConfig(quality: SmoothQuality, timeScale: Long): Fmp4TrackConfig? {
        return when (quality.fourCC.trim().uppercase()) {
            "AAC", "AACL", "AACH", "AACP" -> aacFromPrivate(quality, timeScale)
            "AC-3", "DAC3" -> Fmp4TrackConfig(
                kind = MediaKind.AUDIO,
                timescale = timeScale,
                codec = Fmp4Codec.Ac3(enhanced = false),
                sampleRate = quality.samplingRate,
                channels = quality.channels,
            )
            "EC-3", "DEC3" -> Fmp4TrackConfig(
                kind = MediaKind.AUDIO,
                timescale = timeScale,
                codec = Fmp4Codec.Ac3(enhanced = true),
                sampleRate = quality.samplingRate,
                channels = quality.channels,
            )
            else -> null
        }
    }

    private fun aacFromPrivate(quality: SmoothQuality, timeScale: Long): Fmp4TrackConfig? {
        var asc = quality.codecPrivateData?.let(AscParser::parse)
        if (asc == null && quality.samplingRate > 0 && quality.channels > 0) {
            asc = AscParser.parse(AscParser.buildConfig(quality.samplingRate, quality.channels))
        }
        val resolved = asc ?: return null
        return Fmp4TrackConfig(
            kind = MediaKind.AUDIO,
            timescale = timeScale,
            codec = Fmp4Codec.Aac(
                audioObjectType = resolved.audioObjectType,
                sampleRateIndex = resolved.sampleRateIndex,
                sampleRate = resolved.sampleRate,
                channelConfig = resolved.channelConfig,
            ),
            sampleRate = resolved.sampleRate,
            channels = if (resolved.channelConfig > 0) resolved.channelConfig else quality.channels,
        )
    }

    private fun avcFromPrivate(data: ByteArray?): Fmp4Codec.Avc? {
        if (data == null || data.size < 5) return null
        if (data[0].toInt() == 1) {
            Fmp4InitParser.parseAvcC(data, 0, data.size)?.let { return it }
        }
        val nals = splitAnnexB(data)
        if (nals.isEmpty()) return null
        val sps = nals.filter { (it[0].toInt() and 0x1F) == 7 }
        val pps = nals.filter { (it[0].toInt() and 0x1F) == 8 }
        val sets = sps + pps
        if (sets.isEmpty()) return null
        return Fmp4Codec.Avc(lengthSize = 4, parameterSets = sets)
    }

    private fun hevcFromPrivate(data: ByteArray?): Fmp4Codec.Hevc? {
        if (data == null || data.size < 23) return null
        val nals = splitAnnexB(data)
        if (nals.isNotEmpty()) {
            val vps = nals.filter { ((it[0].toInt() ushr 1) and 0x3F) == 32 }
            val sps = nals.filter { ((it[0].toInt() ushr 1) and 0x3F) == 33 }
            val pps = nals.filter { ((it[0].toInt() ushr 1) and 0x3F) == 34 }
            val sets = vps + sps + pps
            if (sets.isNotEmpty()) return Fmp4Codec.Hevc(lengthSize = 4, parameterSets = sets)
        }
        return Fmp4InitParser.parseHvcC(data, 0, data.size)
    }

    private fun splitAnnexB(data: ByteArray): List<ByteArray> {
        val nals = ArrayList<ByteArray>()
        var nalStart = -1
        var i = 0
        while (i + 3 <= data.size) {
            val four = i + 4 <= data.size &&
                data[i].toInt() == 0 && data[i + 1].toInt() == 0 &&
                data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1
            val three = !four &&
                data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1
            if (four || three) {
                if (nalStart >= 0 && i > nalStart) nals.add(data.copyOfRange(nalStart, i))
                i += if (four) 4 else 3
                nalStart = i
            } else {
                i++
            }
        }
        if (nalStart >= 0 && nalStart < data.size) nals.add(data.copyOfRange(nalStart, data.size))
        return nals
    }
}
