package com.letstv.app.data.recording

/** One media description of an SDP document, with its chosen RTP payload format. */
internal data class SdpTrack(
    val media: String,
    val payloadType: Int,
    val encoding: String,
    val clockRate: Int,
    val channels: Int,
    val fmtp: Map<String, String>,
    val control: String?,
)

internal data class SdpSession(
    val sessionControl: String?,
    val range: String?,
    val tracks: List<SdpTrack>,
)

/** Minimal SDP reader for RTSP: media sections, rtpmap, fmtp, control URLs and range. */
internal object SdpParser {

    private class MediaSection(val media: String, val payloadTypes: List<Int>) {
        var control: String? = null
        var range: String? = null
        val rtpmaps = HashMap<Int, Triple<String, Int, Int>>()
        val fmtps = HashMap<Int, Map<String, String>>()

        fun applyRtpmap(raw: String) {
            val parts = raw.trim().split(' ', limit = 2)
            val pt = parts.getOrNull(0)?.trim()?.toIntOrNull() ?: return
            val spec = parts.getOrNull(1)?.trim().orEmpty()
            val tokens = spec.split('/')
            val encoding = tokens.getOrNull(0)?.trim().orEmpty()
            if (encoding.isEmpty()) return
            val clockRate = tokens.getOrNull(1)?.trim()?.toIntOrNull() ?: 90_000
            val channels = tokens.getOrNull(2)?.trim()?.toIntOrNull() ?: 1
            rtpmaps[pt] = Triple(encoding, clockRate, channels)
        }

        fun applyFmtp(raw: String) {
            val parts = raw.trim().split(' ', limit = 2)
            val pt = parts.getOrNull(0)?.trim()?.toIntOrNull() ?: return
            val params = LinkedHashMap<String, String>()
            parts.getOrNull(1)?.split(';')?.forEach { entry ->
                val kv = entry.trim().split('=', limit = 2)
                if (kv.size == 2) {
                    params[kv[0].trim().lowercase()] = kv[1].trim()
                }
            }
            fmtps[pt] = params
        }
    }

    fun parse(text: String): SdpSession {
        var sessionControl: String? = null
        var sessionRange: String? = null
        val sections = ArrayList<MediaSection>()
        var current: MediaSection? = null

        text.lineSequence().forEach { rawLine ->
            val line = rawLine.trimEnd('\r')
            if (line.isEmpty()) return@forEach
            if (line.startsWith("m=")) {
                val section = parseMediaLine(line)
                sections.add(section)
                current = section
                return@forEach
            }
            when {
                line.startsWith("a=control:") -> {
                    val control = line.substringAfter("a=control:").trim().takeIf { it.isNotEmpty() && it != "*" }
                    val active = current
                    if (active == null) {
                        if (sessionControl == null) sessionControl = control
                    } else {
                        active.control = control
                    }
                }
                line.startsWith("a=range:") -> {
                    val range = line.substringAfter("a=range:").trim().takeIf { it.isNotEmpty() }
                    val active = current
                    if (active == null) {
                        if (sessionRange == null) sessionRange = range
                    } else {
                        active.range = active.range ?: range
                    }
                }
                line.startsWith("a=rtpmap:") -> current?.applyRtpmap(line.substringAfter("a=rtpmap:"))
                line.startsWith("a=fmtp:") -> current?.applyFmtp(line.substringAfter("a=fmtp:"))
            }
        }

        val tracks = ArrayList<SdpTrack>()
        sections.forEach { section ->
            section.payloadTypes.forEach { pt ->
                val rtp = section.rtpmaps[pt] ?: staticRtpMap(pt) ?: return@forEach
                tracks.add(
                    SdpTrack(
                        media = section.media,
                        payloadType = pt,
                        encoding = rtp.first,
                        clockRate = rtp.second,
                        channels = rtp.third,
                        fmtp = section.fmtps[pt].orEmpty(),
                        control = section.control,
                    ),
                )
            }
        }
        return SdpSession(sessionControl, sessionRange, tracks)
    }

    private fun parseMediaLine(line: String): MediaSection {
        val parts = line.substringAfter("m=").trim().split(Regex("\\s+"))
        val media = parts.getOrNull(0)?.lowercase().orEmpty()
        val payloadTypes = parts.drop(3).mapNotNull { it.trim().toIntOrNull() }
        return MediaSection(media, payloadTypes)
    }

    private fun staticRtpMap(pt: Int): Triple<String, Int, Int>? = when (pt) {
        14 -> Triple("MPA", 90_000, 1)
        33 -> Triple("MP2T", 90_000, 1)
        else -> null
    }
}
