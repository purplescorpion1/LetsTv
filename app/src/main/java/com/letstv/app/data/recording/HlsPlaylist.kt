package com.letstv.app.data.recording

import com.letstv.app.data.player.HlsAttributes
import java.time.OffsetDateTime
import kotlin.math.roundToLong
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** One `#EXT-X-KEY` state that applies to the segments after it. */
internal data class HlsKeySpec(
    val method: String,
    val uri: String?,
    val keyFormat: String?,
    val ivHex: String?,
)

internal data class HlsByteRange(val length: Long, val offset: Long)

internal data class HlsSegment(
    val url: String,
    val sequence: Long,
    val durationSeconds: Double,
    val key: HlsKeySpec?,
    val mapUrl: String?,
    val byteRange: HlsByteRange? = null,
    val programDateTimeMs: Long? = null,
)

internal data class HlsMediaPlaylist(
    val mediaSequence: Long,
    val targetDurationSeconds: Double,
    val endList: Boolean,
    val segments: List<HlsSegment>,
)

internal data class HlsVariant(
    val url: String,
    val bandwidth: Long,
    val audioGroup: String?,
    val codecs: String?,
)

internal data class HlsAudioRendition(
    val url: String,
    val groupId: String,
    val isDefault: Boolean,
    val name: String?,
)

internal data class HlsMasterPlaylist(
    val variants: List<HlsVariant>,
    val audioRenditions: List<HlsAudioRendition>,
) {
    fun bestVariant(): HlsVariant? = variants.maxByOrNull { it.bandwidth }

    fun audioFor(variant: HlsVariant): HlsAudioRendition? {
        val group = variant.audioGroup ?: return null
        val inGroup = audioRenditions.filter { it.groupId == group }
        return inGroup.firstOrNull { it.isDefault } ?: inGroup.firstOrNull()
    }
}

/**
 * Recorder-side HLS parser. It extracts only what a capture needs: variants, renditions, the
 * per-segment key/map state, byte ranges and media sequence numbers. Unlike Media3's parser it
 * keeps the encryption tags themselves, because the recorder decrypts the bytes itself.
 */
internal object HlsPlaylistParser {

    fun isMaster(body: String): Boolean = body.lineSequence().any { raw ->
        raw.trim().startsWith("#EXT-X-STREAM-INF", ignoreCase = true)
    }

    fun parseMaster(body: String, baseUrl: String): HlsMasterPlaylist {
        val variants = ArrayList<HlsVariant>()
        val audio = ArrayList<HlsAudioRendition>()
        var pendingBandwidth = 0L
        var pendingAudioGroup: String? = null
        var pendingCodecs: String? = null
        var expectVariant = false

        body.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty()) return@forEach
            when {
                line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true) -> {
                    val attrs = HlsAttributes.of(line)
                    pendingBandwidth = attrs["BANDWIDTH"]?.toLongOrNull()
                        ?: attrs["AVERAGE-BANDWIDTH"]?.toLongOrNull() ?: 0L
                    pendingAudioGroup = attrs["AUDIO"]?.trim()?.takeIf { it.isNotBlank() }
                    pendingCodecs = attrs["CODECS"]?.trim()?.takeIf { it.isNotBlank() }
                    expectVariant = true
                }
                line.startsWith("#EXT-X-MEDIA:", ignoreCase = true) -> {
                    val attrs = HlsAttributes.of(line)
                    if (attrs["TYPE"]?.equals("AUDIO", ignoreCase = true) == true) {
                        val uri = attrs["URI"]?.trim().orEmpty()
                        val group = attrs["GROUP-ID"]?.trim().orEmpty()
                        val resolved = resolveUrl(baseUrl, uri)
                        if (resolved != null && group.isNotEmpty()) {
                            audio.add(
                                HlsAudioRendition(
                                    url = resolved,
                                    groupId = group,
                                    isDefault = attrs["DEFAULT"]?.equals("YES", ignoreCase = true) == true,
                                    name = attrs["NAME"],
                                ),
                            )
                        }
                    }
                }
                line.startsWith("#") -> Unit
                expectVariant -> {
                    val resolved = resolveUrl(baseUrl, line)
                    if (resolved != null) {
                        variants.add(HlsVariant(resolved, pendingBandwidth, pendingAudioGroup, pendingCodecs))
                    }
                    expectVariant = false
                }
            }
        }
        return HlsMasterPlaylist(variants, audio)
    }

    fun parseMedia(body: String, baseUrl: String): HlsMediaPlaylist {
        var mediaSequence = 0L
        var targetDuration = 6.0
        var endList = false
        var key: HlsKeySpec? = null
        var mapUrl: String? = null
        var pendingDuration = 0.0
        var pendingRange: HlsByteRange? = null
        var pendingRangeExplicit = false
        var expectSegment = false
        var segmentIndex = 0L
        var runningPdtMs: Long? = null
        val rangeEndByUrl = HashMap<String, Long>()
        val segments = ArrayList<HlsSegment>()

        body.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty()) return@forEach
            if (line.startsWith("#")) {
                when {
                    line.startsWith("#EXT-X-MEDIA-SEQUENCE:", ignoreCase = true) -> {
                        mediaSequence = line.substringAfter(':').substringBefore(',').trim().toLongOrNull()
                            ?: mediaSequence
                    }
                    line.startsWith("#EXT-X-TARGETDURATION:", ignoreCase = true) -> {
                        targetDuration = line.substringAfter(':').trim().toDoubleOrNull() ?: targetDuration
                    }
                    line.startsWith("#EXT-X-ENDLIST", ignoreCase = true) -> endList = true
                    line.startsWith("#EXT-X-PROGRAM-DATE-TIME:", ignoreCase = true) -> {
                        val rawPdt = line.substringAfter(':').trim()
                        runCatching { OffsetDateTime.parse(rawPdt).toInstant().toEpochMilli() }.getOrNull()
                            ?.let { runningPdtMs = it }
                    }
                    line.startsWith("#EXT-X-KEY:", ignoreCase = true) -> {
                        val attrs = HlsAttributes.of(line)
                        val method = attrs["METHOD"]?.trim()?.uppercase().orEmpty()
                        if (method == "NONE" || method.isEmpty()) {
                            key = null
                        } else {
                            val keyFormat = attrs["KEYFORMAT"]?.trim()?.takeIf { it.isNotBlank() }
                            if (method.startsWith("SAMPLE-AES") && isIgnorableDrmKeyFormat(keyFormat)) {
                                // Another DRM's alternative key tag: ignore it and keep ours.
                                return@forEach
                            }
                            val uriRaw = attrs["URI"]?.trim().orEmpty()
                            val uri = when {
                                uriRaw.isEmpty() -> null
                                uriRaw.startsWith("skd:", ignoreCase = true) ||
                                    uriRaw.startsWith("data:", ignoreCase = true) -> uriRaw
                                else -> resolveUrl(baseUrl, uriRaw) ?: uriRaw
                            }
                            key = HlsKeySpec(method, uri, keyFormat, attrs["IV"]?.trim()?.takeIf { it.isNotBlank() })
                        }
                    }
                    line.startsWith("#EXT-X-MAP:", ignoreCase = true) -> {
                        val attrs = HlsAttributes.of(line)
                        val uriRaw = attrs["URI"]?.trim().orEmpty()
                        mapUrl = resolveUrl(baseUrl, uriRaw) ?: uriRaw.takeIf { it.isNotEmpty() }
                    }
                    line.startsWith("#EXT-X-BYTERANGE:", ignoreCase = true) -> {
                        val spec = line.substringAfter(':').trim()
                        val length = spec.substringBefore('@').trim().toLongOrNull()
                        val explicit = spec.contains('@')
                        val explicitOffset = if (explicit) spec.substringAfter('@').trim().toLongOrNull() else null
                        if (length != null && length > 0) {
                            pendingRange = HlsByteRange(length, explicitOffset ?: 0L)
                            pendingRangeExplicit = explicit && explicitOffset != null
                        }
                    }
                    line.startsWith("#EXTINF:", ignoreCase = true) -> {
                        pendingDuration = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                        expectSegment = true
                    }
                }
                return@forEach
            }
            if (expectSegment || pendingDuration > 0.0) {
                val resolved = resolveUrl(baseUrl, line) ?: return@forEach
                var range = pendingRange
                if (range != null) {
                    if (!pendingRangeExplicit) {
                        range = HlsByteRange(range.length, rangeEndByUrl[resolved] ?: 0L)
                    }
                    rangeEndByUrl[resolved] = range.offset + range.length
                }
                segments.add(
                    HlsSegment(
                        url = resolved,
                        sequence = mediaSequence + segmentIndex,
                        durationSeconds = pendingDuration,
                        key = key,
                        mapUrl = mapUrl,
                        byteRange = range,
                        programDateTimeMs = runningPdtMs,
                    ),
                )
                runningPdtMs = runningPdtMs?.let { it + (pendingDuration * 1000.0).roundToLong() }
                segmentIndex++
                pendingDuration = 0.0
                pendingRange = null
                pendingRangeExplicit = false
                expectSegment = false
            }
        }
        return HlsMediaPlaylist(mediaSequence, targetDuration, endList, segments)
    }

    private fun isIgnorableDrmKeyFormat(keyFormat: String?): Boolean {
        val format = keyFormat?.lowercase().orEmpty()
        return format.contains("edef8ba9") || format.contains("widevine") ||
            format.contains("9a04f079") || format.contains("playready")
    }

    private fun resolveUrl(baseUrl: String, raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        return baseUrl.toHttpUrlOrNull()?.resolve(value)?.toString()
    }
}
