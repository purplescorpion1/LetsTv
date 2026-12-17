package com.letstv.app.data.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import java.util.Locale

internal data class VideoQualityOption(
    val key: String,
    val group: TrackGroup,
    val trackIndex: Int,
    val label: String,
    val detail: String,
    val width: Int,
    val height: Int,
    val bitrate: Int,
    val frameRate: Float,
    val isSelected: Boolean,
) {
    val pixelCount: Long get() = width.toLong() * height.toLong()
}

internal data class SubtitleOption(
    val key: String,
    val group: TrackGroup,
    val trackIndex: Int,
    val label: String,
    val detail: String?,
    val language: String?,
    val rawLabel: String?,
    val isSelected: Boolean,
)

internal data class AudioTrackOption(
    val key: String,
    val group: TrackGroup,
    val trackIndex: Int,
    val label: String,
    val detail: String?,
    val language: String?,
    val isSelected: Boolean,
)

internal data class PlaybackTracks(
    val videoOptions: List<VideoQualityOption> = emptyList(),
    val subtitleOptions: List<SubtitleOption> = emptyList(),
    val audioOptions: List<AudioTrackOption> = emptyList(),
) {
    fun preferredSubtitle(language: String?, label: String?): SubtitleOption? {
        val wantedLanguage = language?.takeIf { it.isNotBlank() }
        val wantedLabel = label?.takeIf { it.isNotBlank() }
        if (wantedLanguage != null) {
            subtitleOptions.firstOrNull {
                it.language?.let { current -> languagesMatch(current, wantedLanguage) } == true
            }?.let { return it }
        }
        if (wantedLabel != null) {
            subtitleOptions.firstOrNull {
                it.rawLabel?.equals(wantedLabel, ignoreCase = true) == true
            }?.let { return it }
        }
        return subtitleOptions.firstOrNull()
    }
}

/** `en`, `en-GB` and `en_US` all describe the same preferred language for track matching. */
private fun languagesMatch(first: String, second: String): Boolean {
    val left = first.trim().lowercase(Locale.ROOT)
    val right = second.trim().lowercase(Locale.ROOT)
    return left == right ||
        left.substringBefore('-') == right.substringBefore('-') ||
        left.substringBefore('_') == right.substringBefore('_')
}

/**
 * Reads Media3's live track list into the small, stable shapes the player UI renders. Only supported
 * tracks are exposed, so a quality the device cannot decode never becomes a dead menu choice.
 */
internal object PlaybackTrackReader {

    fun read(tracks: Tracks): PlaybackTracks {
        val videos = ArrayList<VideoQualityOption>()
        val subtitles = ArrayList<SubtitleOption>()
        val audios = ArrayList<AudioTrackOption>()

        tracks.groups.forEachIndexed { groupIndex, group ->
            when (group.getType()) {
                C.TRACK_TYPE_VIDEO -> {
                    for (trackIndex in 0 until group.length) {
                        if (!group.isTrackSupported(trackIndex)) continue
                        val format = group.getTrackFormat(trackIndex)
                        val width = positiveOrZero(format.width)
                        val height = positiveOrZero(format.height)
                        val bitrate = format.bitrate.takeIf { it > 0 } ?: Format.NO_VALUE
                        val detail = listOfNotNull(
                            resolutionLabel(width, height).takeUnless { it == UNKNOWN },
                            codecLabel(format),
                            bitrateLabel(bitrate),
                            frameRateLabel(format.frameRate).takeUnless { it == UNKNOWN },
                        ).joinToString(" · ")
                        videos.add(
                            VideoQualityOption(
                                // Keyed by the rendition itself, not the group index: a live
                                // stream may refresh its track list and the indices can move while
                                // the chosen rendition stays the same.
                                key = "video:${width}x${height}:${bitrate}:" +
                                    "${format.codecs.orEmpty()}:${format.frameRate}",
                                group = group.getMediaTrackGroup(),
                                trackIndex = trackIndex,
                                label = qualityLabel(width, height, bitrate),
                                detail = detail,
                                width = width,
                                height = height,
                                bitrate = bitrate,
                                frameRate = format.frameRate,
                                isSelected = group.isTrackSelected(trackIndex),
                            ),
                        )
                    }
                }

                C.TRACK_TYPE_TEXT -> {
                    for (trackIndex in 0 until group.length) {
                        if (!group.isTrackSupported(trackIndex)) continue
                        val format = group.getTrackFormat(trackIndex)
                        val label = subtitleLabel(format, trackIndex + 1)
                        subtitles.add(
                            SubtitleOption(
                                key = "text:$groupIndex:$trackIndex",
                                group = group.getMediaTrackGroup(),
                                trackIndex = trackIndex,
                                label = label,
                                detail = subtitleDetail(format),
                                language = format.language?.takeIf { it.isNotBlank() },
                                rawLabel = format.label?.takeIf { it.isNotBlank() },
                                isSelected = group.isTrackSelected(trackIndex),
                            ),
                        )
                    }
                }

                C.TRACK_TYPE_AUDIO -> {
                    for (trackIndex in 0 until group.length) {
                        if (!group.isTrackSupported(trackIndex)) continue
                        val format = group.getTrackFormat(trackIndex)
                        val language = format.language?.takeIf { it.isNotBlank() }
                        val detail = listOfNotNull(
                            codecLabel(format).takeUnless { it == UNKNOWN },
                            channelLabel(format.channelCount).takeUnless { it == UNKNOWN },
                            bitrateLabel(format.bitrate).takeUnless { it == UNKNOWN },
                        ).joinToString(" · ").ifEmpty { null }
                        audios.add(
                            AudioTrackOption(
                                // Keyed by position within the current list: two renditions can
                                // share language, codec, channel count, and bitrate while differing
                                // only by label (BipBop Audio 1 vs 2), and the key drives the radio.
                                key = "audio:$groupIndex:$trackIndex",
                                group = group.getMediaTrackGroup(),
                                trackIndex = trackIndex,
                                label = audioLabel(format, trackIndex + 1),
                                detail = detail,
                                language = language,
                                isSelected = group.isTrackSelected(trackIndex),
                            ),
                        )
                    }
                }
            }
        }

        // HLS masters can expose dimension-less video renditions: audio-only variants and
        // I-frame-only playlists both surface as video tracks with no width or height. They are
        // not resolution choices and selecting one would drop the picture, so they are hidden
        // whenever a real video rendition exists. A stream whose every rendition omits RESOLUTION
        // keeps them, because then the bitrate is the only thing to choose by.
        if (videos.any { it.width > 0 && it.height > 0 }) {
            videos.removeAll { it.width <= 0 || it.height <= 0 }
        }

        videos.sortWith(
            compareByDescending<VideoQualityOption> { it.pixelCount }
                .thenByDescending { it.bitrate }
                .thenByDescending { it.frameRate },
        )
        return PlaybackTracks(
            videoOptions = videos,
            subtitleOptions = subtitles,
            audioOptions = audios,
        )
    }

    private fun subtitleDetail(format: Format): String? {
        val forced = format.selectionFlags and C.SELECTION_FLAG_FORCED != 0
        val language = format.language?.takeIf { it.isNotBlank() }
        return when {
            forced && language != null -> "Forced · $language"
            forced -> "Forced"
            language != null -> language
            else -> null
        }
    }

    private fun subtitleLabel(format: Format, ordinal: Int): String {
        val language = format.language?.takeIf { it.isNotBlank() }?.let(::languageName)
        val rawLabel = format.label?.takeIf { it.isNotBlank() }
        return when {
            // HLS labels are often the language name again ("English (Forced)"), so the prefix is
            // only added when the manifest label actually says something else.
            rawLabel != null && language != null &&
                !rawLabel.startsWith(language, ignoreCase = true) -> "$language · $rawLabel"
            rawLabel != null -> rawLabel
            language != null -> language
            else -> "Track $ordinal"
        }
    }

    /** Same shape as subtitle labels: language first, manifest label only when it adds something. */
    private fun audioLabel(format: Format, ordinal: Int): String {
        val language = format.language?.takeIf { it.isNotBlank() }?.let(::languageName)
        val rawLabel = format.label?.takeIf { it.isNotBlank() }
        return when {
            rawLabel != null && language != null &&
                !rawLabel.startsWith(language, ignoreCase = true) -> "$language · $rawLabel"
            rawLabel != null -> rawLabel
            language != null -> language
            else -> "Track $ordinal"
        }
    }

    private fun languageName(tag: String): String {
        val display = runCatching { Locale.forLanguageTag(tag).displayLanguage }.getOrNull()
        return display?.takeIf { it.isNotBlank() } ?: tag.uppercase(Locale.ROOT)
    }
}

/** Applies a track choice to the live player without rebuilding or interrupting the stream. */
internal class PlaybackTrackController(private val player: Player) {

    fun readTracks(): PlaybackTracks = PlaybackTrackReader.read(player.currentTracks)

    fun selectMaxVideoQuality() {
        update {
            clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            setForceLowestBitrate(false)
            setForceHighestSupportedBitrate(true)
        }
    }

    fun selectVideoQuality(option: VideoQualityOption) {
        update {
            clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            setForceHighestSupportedBitrate(false)
            setForceLowestBitrate(false)
            setOverrideForType(TrackSelectionOverride(option.group, option.trackIndex))
        }
    }

    fun setSubtitlesEnabled(enabled: Boolean) {
        update {
            setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !enabled)
            if (!enabled) clearOverridesOfType(C.TRACK_TYPE_TEXT)
        }
    }

    fun selectSubtitle(option: SubtitleOption) {
        update {
            setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            setOverrideForType(TrackSelectionOverride(option.group, option.trackIndex))
        }
    }

    fun selectAudioTrack(option: AudioTrackOption) {
        update {
            clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            setOverrideForType(TrackSelectionOverride(option.group, option.trackIndex))
        }
    }

    private inline fun update(block: TrackSelectionParameters.Builder.() -> Unit) {
        val builder = player.trackSelectionParameters.buildUpon()
        builder.block()
        player.trackSelectionParameters = builder.build()
    }
}

internal data class PlaybackStreamInfo(
    val resolution: String = UNKNOWN,
    val frameRate: String = UNKNOWN,
    val videoDetail: String = UNKNOWN,
    val audioDetail: String = UNKNOWN,
    val streamType: String = UNKNOWN,
    val streamUrl: String = "",
    val sourceUrl: String? = null,
)

internal fun buildPlaybackStreamInfo(
    videoFormat: Format?,
    audioFormat: Format?,
    videoSize: VideoSize,
    playbackUrl: String,
    sourceUrl: String,
    mimeType: String?,
): PlaybackStreamInfo {
    // The selected rendition's format is the truth about what is streaming: the surface size flips
    // a moment later, when the first frame of the new rendition lands. Reading the surface first
    // showed "1080p" next to a 1.0 Mbps 720p track for a second after a quality switch.
    val width = positiveOrZero(videoFormat?.width ?: 0).takeIf { it > 0 }
        ?: positiveOrZero(videoSize.width)
    val height = positiveOrZero(videoFormat?.height ?: 0).takeIf { it > 0 }
        ?: positiveOrZero(videoSize.height)
    val video = listOfNotNull(
        codecLabel(videoFormat).takeUnless { it == UNKNOWN },
        bitrateLabel(videoFormat?.bitrate ?: Format.NO_VALUE)
            .takeUnless { it == UNKNOWN },
    ).joinToString(" · ").ifEmpty { UNKNOWN }
    val audio = listOfNotNull(
        codecLabel(audioFormat).takeUnless { it == UNKNOWN },
        channelLabel(audioFormat?.channelCount ?: Format.NO_VALUE)
            .takeUnless { it == UNKNOWN },
        sampleRateLabel(audioFormat?.sampleRate ?: Format.NO_VALUE)
            .takeUnless { it == UNKNOWN },
    ).joinToString(" · ").ifEmpty { UNKNOWN }

    return PlaybackStreamInfo(
        resolution = resolutionLabel(width, height),
        frameRate = frameRateLabel(videoFormat?.frameRate ?: 0f),
        videoDetail = video,
        audioDetail = audio,
        streamType = streamTypeLabel(mimeType),
        streamUrl = playbackUrl,
        sourceUrl = sourceUrl.takeIf { it.isNotBlank() && it != playbackUrl },
    )
}

/** Speeds offered by the player controls, matching the Media3 cog menu's ladder. */
internal val PLAYBACK_SPEEDS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)

internal fun playbackSpeedLabel(speed: Float): String {
    val value = String.format(Locale.US, "%.2f", speed).trimEnd('0').trimEnd('.')
    return "${value}x"
}

private const val UNKNOWN = "Not provided"

private fun positiveOrZero(value: Int): Int = if (value > 0) value else 0

internal fun resolutionLabel(width: Int, height: Int): String =
    if (width > 0 && height > 0) "$width × $height" else UNKNOWN

internal fun qualityLabel(width: Int, height: Int, bitrate: Int): String = when {
    height > 0 -> "${height}p"
    bitrate > 0 -> bitrateLabel(bitrate)
    else -> "Variant"
}

internal fun frameRateLabel(frameRate: Float): String {
    if (frameRate <= 0f || !frameRate.isFinite()) return UNKNOWN
    val value = String.format(Locale.US, "%.3f", frameRate)
        .trimEnd('0')
        .trimEnd('.')
    return "$value fps"
}

internal fun bitrateLabel(bitrate: Int): String = when {
    bitrate <= 0 -> UNKNOWN
    bitrate >= 1_000_000 -> String.format(Locale.US, "%.1f Mbps", bitrate / 1_000_000.0)
    bitrate >= 1_000 -> "${bitrate / 1_000} kbps"
    else -> "$bitrate bps"
}

private fun channelLabel(channels: Int): String = when (channels) {
    1 -> "Mono"
    2 -> "Stereo"
    in 3..Int.MAX_VALUE -> "$channels channels"
    else -> UNKNOWN
}

private fun sampleRateLabel(sampleRate: Int): String {
    if (sampleRate <= 0) return UNKNOWN
    val value = String.format(Locale.US, "%.1f", sampleRate / 1_000.0)
        .trimEnd('0')
        .trimEnd('.')
    return "$value kHz"
}

internal fun codecLabel(format: Format?): String {
    format ?: return UNKNOWN
    val mime = format.sampleMimeType?.lowercase(Locale.ROOT).orEmpty()
    val name = when {
        "avc" in mime -> "H.264"
        "hevc" in mime -> "H.265"
        "av01" in mime -> "AV1"
        "vp09" in mime || "vp9" in mime -> "VP9"
        "vp08" in mime || "vp8" in mime -> "VP8"
        "mp4v" in mime -> "MPEG-4"
        "mp4a" in mime -> "AAC"
        "mpeg" == mime.substringBefore('/') && "audio" in mime -> "MP3"
        "ac3" in mime -> "AC-3"
        "eac3" in mime -> "E-AC-3"
        "opus" in mime -> "Opus"
        "flac" in mime -> "FLAC"
        "vorbis" in mime -> "Vorbis"
        "raw" in mime -> "PCM"
        else -> null
    }
    return name
        ?: format.codecs?.takeIf { it.isNotBlank() }
        ?: format.sampleMimeType?.substringAfter('/')?.takeIf { it.isNotBlank() }
        ?: UNKNOWN
}

private fun streamTypeLabel(mimeType: String?): String = when (mimeType) {
    MimeTypes.APPLICATION_M3U8 -> "HLS"
    MimeTypes.APPLICATION_MPD -> "DASH"
    MimeTypes.APPLICATION_SS -> "SmoothStreaming"
    MimeTypes.APPLICATION_MP4 -> "MP4"
    MimeTypes.APPLICATION_WEBM -> "WebM"
    MimeTypes.APPLICATION_RTSP -> "RTSP"
    null -> UNKNOWN
    else -> mimeType.substringAfter('/').uppercase(Locale.ROOT)
}
