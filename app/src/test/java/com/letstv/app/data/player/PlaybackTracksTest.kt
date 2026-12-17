package com.letstv.app.data.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackTracksTest {

    private fun videoFormat(
        width: Int,
        height: Int,
        bitrate: Int,
        frameRate: Float = 25f,
        mime: String = MimeTypes.VIDEO_H264,
    ): Format = Format.Builder()
        .setWidth(width)
        .setHeight(height)
        .setAverageBitrate(bitrate)
        .setFrameRate(frameRate)
        .setSampleMimeType(mime)
        .build()

    private fun textFormat(language: String?, label: String?): Format = Format.Builder()
        .setSampleMimeType(MimeTypes.TEXT_VTT)
        .setLanguage(language)
        .setLabel(label)
        .build()

    private fun audioFormat(
        language: String?,
        label: String?,
        channels: Int = 2,
        bitrate: Int = 128_000,
        mime: String = MimeTypes.AUDIO_AAC,
    ): Format = Format.Builder()
        .setSampleMimeType(mime)
        .setLanguage(language)
        .setLabel(label)
        .setChannelCount(channels)
        .setAverageBitrate(bitrate)
        .build()

    private fun group(vararg formats: Format, selected: IntArray = IntArray(0)): Tracks.Group {
        val support = IntArray(formats.size) { C.FORMAT_HANDLED }
        val isSelected = BooleanArray(formats.size) { index -> selected.contains(index) }
        return Tracks.Group(
            TrackGroup(*formats),
            /* adaptiveSupported = */ formats.size > 1,
            support,
            isSelected,
        )
    }

    @Test
    fun readerListsSupportedVideoTracksHighestQualityFirst() {
        val tracks = PlaybackTrackReader.read(
            Tracks(
                listOf(
                    group(
                        videoFormat(640, 360, 800_000),
                        videoFormat(1920, 1080, 6_000_000),
                        videoFormat(1280, 720, 3_000_000),
                    ),
                ),
            ),
        )

        assertEquals(listOf("1080p", "720p", "360p"), tracks.videoOptions.map { it.label })
        assertEquals(1920, tracks.videoOptions.first().width)
        assertEquals(1080, tracks.videoOptions.first().height)
    }

    @Test
    fun readerSkipsTracksTheDeviceCannotDecode() {
        val supported = Tracks.Group(
            TrackGroup(videoFormat(1920, 1080, 6_000_000), videoFormat(854, 480, 1_200_000)),
            /* adaptiveSupported = */ true,
            intArrayOf(C.FORMAT_HANDLED, C.FORMAT_UNSUPPORTED_SUBTYPE),
            booleanArrayOf(false, false),
        )

        val tracks = PlaybackTrackReader.read(Tracks(listOf(supported)))

        assertEquals(1, tracks.videoOptions.size)
        assertEquals("1080p", tracks.videoOptions.single().label)
    }

    @Test
    fun readerHidesVideoRenditionsWithoutDimensions() {
        // An HLS master can carry audio-only and I-frame-only variants beside the real video
        // ladder; both arrive as video tracks with no width or height.
        val tracks = PlaybackTrackReader.read(
            Tracks(
                listOf(
                    group(
                        videoFormat(1920, 1080, 6_000_000),
                        videoFormat(0, 0, 669_000),
                        videoFormat(0, 0, 339_000),
                    ),
                ),
            ),
        )

        assertEquals(listOf("1080p"), tracks.videoOptions.map { it.label })
    }

    @Test
    fun readerKeepsDimensionlessRenditionsWhenNothingHasDimensions() {
        val tracks = PlaybackTrackReader.read(
            Tracks(listOf(group(videoFormat(0, 0, 900_000), videoFormat(0, 0, 400_000)))),
        )

        assertEquals(listOf("900 kbps", "400 kbps"), tracks.videoOptions.map { it.label })
    }

    @Test
    fun readerExposesSubtitleTracksAndMarksTheSelectedOne() {
        val tracks = PlaybackTrackReader.read(
            Tracks(
                listOf(
                    group(textFormat("en", "English")),
                    group(textFormat("ga", "Irish"), selected = intArrayOf(0)),
                ),
            ),
        )

        assertEquals(listOf("English", "Irish"), tracks.subtitleOptions.map { it.label })
        assertTrue(tracks.subtitleOptions[1].isSelected)
        assertEquals("ga", tracks.subtitleOptions[1].language)
    }

    @Test
    fun readerDoesNotRepeatALanguageTheManifestLabelAlreadyCarries() {
        val tracks = PlaybackTrackReader.read(
            Tracks(
                listOf(
                    group(textFormat("en", "English (Forced)")),
                    group(textFormat("fr", "Français")),
                ),
            ),
        )

        assertEquals(
            listOf("English (Forced)", "French · Français"),
            tracks.subtitleOptions.map { it.label },
        )
    }

    @Test
    fun readerExposesAudioTracksAndMarksTheSelectedOne() {
        val tracks = PlaybackTrackReader.read(
            Tracks(
                listOf(
                    group(audioFormat("en", "English", channels = 2), selected = intArrayOf(0)),
                    group(audioFormat("ga", "Irish", channels = 6, bitrate = 384_000)),
                ),
            ),
        )

        assertEquals(listOf("English", "Irish"), tracks.audioOptions.map { it.label })
        assertTrue(tracks.audioOptions[0].isSelected)
        assertEquals("en", tracks.audioOptions[0].language)
        assertTrue(tracks.audioOptions[0].detail.orEmpty().contains("AAC"))
        assertTrue(tracks.audioOptions[0].detail.orEmpty().contains("Stereo"))
        assertTrue(tracks.audioOptions[1].detail.orEmpty().contains("6 channels"))
    }

    @Test
    fun readerLabelsAudioTracksWithoutMetadata() {
        val tracks = PlaybackTrackReader.read(
            Tracks(listOf(group(audioFormat(null, null, bitrate = Format.NO_VALUE)))),
        )

        assertEquals(listOf("Track 1"), tracks.audioOptions.map { it.label })
        assertNull(tracks.audioOptions.single().language)
    }

    @Test
    fun readerGivesIdenticalAudioRenditionsDistinctKeys() {
        val tracks = PlaybackTrackReader.read(
            Tracks(
                listOf(
                    group(audioFormat("en", "English", bitrate = Format.NO_VALUE)),
                    group(audioFormat("en", "English", bitrate = Format.NO_VALUE)),
                ),
            ),
        )

        assertEquals(2, tracks.audioOptions.size)
        assertEquals(2, tracks.audioOptions.map { it.key }.toSet().size)
    }

    @Test
    fun playbackSpeedLabelsStayCompact() {
        assertEquals("0.5x", playbackSpeedLabel(0.5f))
        assertEquals("0.75x", playbackSpeedLabel(0.75f))
        assertEquals("1x", playbackSpeedLabel(1f))
        assertEquals("1.25x", playbackSpeedLabel(1.25f))
        assertEquals("2x", playbackSpeedLabel(2f))
    }

    @Test
    fun preferredSubtitleMatchesLanguageIgnoringRegion() {
        val tracks = PlaybackTracks(
            subtitleOptions = listOf(
                subtitleOption("en-US", "English (US)", key = "en-us"),
                subtitleOption("ga", "Irish", key = "ga"),
            ),
        )

        val chosen = tracks.preferredSubtitle(language = "en-GB", label = null)

        assertEquals("en-us", chosen?.key)
    }

    @Test
    fun preferredSubtitleFallsBackToLabelThenFirstTrack() {
        val tracks = PlaybackTracks(
            subtitleOptions = listOf(
                subtitleOption("de", "Deutsch", key = "de"),
                subtitleOption(null, "Commentary", key = "commentary"),
            ),
        )

        assertEquals("commentary", tracks.preferredSubtitle(null, "Commentary")?.key)
        assertEquals("de", tracks.preferredSubtitle(null, "Missing")?.key)
        assertEquals("de", tracks.preferredSubtitle("fr", null)?.key)
        assertNull(PlaybackTracks().preferredSubtitle("en", null))
    }

    @Test
    fun frameRateAndBitrateLabelsAreCompact() {
        assertEquals("25 fps", frameRateLabel(25f))
        assertEquals("29.97 fps", frameRateLabel(29.97f))
        assertEquals("Not provided", frameRateLabel(0f))
        assertEquals("8.0 Mbps", bitrateLabel(8_000_000))
        assertEquals("128 kbps", bitrateLabel(128_000))
        assertEquals("Not provided", bitrateLabel(Format.NO_VALUE))
    }

    @Test
    fun qualityLabelPrefersHeightThenBitrate() {
        assertEquals("1080p", qualityLabel(1920, 1080, 6_000_000))
        assertEquals("720p", qualityLabel(1280, 720, Format.NO_VALUE))
        assertEquals("900 kbps", qualityLabel(0, 0, 900_000))
        assertEquals("Variant", qualityLabel(0, 0, Format.NO_VALUE))
    }

    @Test
    fun streamInfoReportsLiveResolutionFrameRateAndUrl() {
        val video = videoFormat(1920, 1080, 6_000_000, frameRate = 50f)
        val audio = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_AAC)
            .setChannelCount(2)
            .setSampleRate(48_000)
            .build()

        val info = buildPlaybackStreamInfo(
            videoFormat = video,
            audioFormat = audio,
            videoSize = VideoSize.UNKNOWN,
            playbackUrl = "https://media.example/live/master.m3u8",
            sourceUrl = "https://media.example/live/master.m3u8",
            mimeType = MimeTypes.APPLICATION_M3U8,
        )

        assertEquals("1920 × 1080", info.resolution)
        assertEquals("50 fps", info.frameRate)
        assertEquals("HLS", info.streamType)
        assertEquals("https://media.example/live/master.m3u8", info.streamUrl)
        assertNull(info.sourceUrl)
        assertTrue(info.audioDetail.contains("AAC"))
        assertTrue(info.audioDetail.contains("Stereo"))
    }

    @Test
    fun streamInfoPrefersTheSelectedRenditionOverTheSurfaceSize() {
        val video = Format.Builder()
            .setWidth(1280)
            .setHeight(720)
            .setFrameRate(25f)
            .setSampleMimeType(MimeTypes.VIDEO_H264)
            .build()

        val info = buildPlaybackStreamInfo(
            videoFormat = video,
            audioFormat = null,
            // Still the previous 1080p surface for a moment after the quality switch.
            videoSize = VideoSize(1920, 1080),
            playbackUrl = "https://media.example/live/master.m3u8",
            sourceUrl = "https://media.example/live/master.m3u8",
            mimeType = MimeTypes.APPLICATION_M3U8,
        )

        assertEquals("1280 × 720", info.resolution)
    }

    @Test
    fun streamInfoFallsBackToTheSurfaceSizeWhenTheFormatOmitsDimensions() {
        val info = buildPlaybackStreamInfo(
            videoFormat = Format.Builder()
                .setSampleMimeType(MimeTypes.VIDEO_H264)
                .build(),
            audioFormat = null,
            videoSize = VideoSize(854, 480),
            playbackUrl = "https://media.example/live/master.m3u8",
            sourceUrl = "https://media.example/live/master.m3u8",
            mimeType = MimeTypes.APPLICATION_M3U8,
        )

        assertEquals("854 × 480", info.resolution)
    }

    @Test
    fun streamInfoKeepsSourceUrlWhenResolverRewroteThePlaybackUrl() {
        val info = buildPlaybackStreamInfo(
            videoFormat = null,
            audioFormat = null,
            videoSize = VideoSize.UNKNOWN,
            playbackUrl = "https://cdn.example/clear/manifest.mpd",
            sourceUrl = "https://origin.example/protected/manifest.m3u8",
            mimeType = MimeTypes.APPLICATION_MPD,
        )

        assertEquals("Not provided", info.resolution)
        assertEquals("Not provided", info.frameRate)
        assertEquals("DASH", info.streamType)
        assertEquals("https://origin.example/protected/manifest.m3u8", info.sourceUrl)
    }

    @Test
    fun codecLabelNamesCommonVideoCodecs() {
        assertEquals("H.264", codecLabel(videoFormat(1920, 1080, 1, mime = MimeTypes.VIDEO_H264)))
        assertEquals("H.265", codecLabel(videoFormat(1920, 1080, 1, mime = MimeTypes.VIDEO_H265)))
        assertEquals("AV1", codecLabel(videoFormat(1920, 1080, 1, mime = MimeTypes.VIDEO_AV1)))
        assertEquals("Not provided", codecLabel(null))
    }

    private fun subtitleOption(language: String?, label: String, key: String) = SubtitleOption(
        key = key,
        group = TrackGroup(textFormat(language, label)),
        trackIndex = 0,
        label = label,
        detail = language,
        language = language,
        rawLabel = label,
        isSelected = false,
    )
}
