package com.letstv.app.data.player

import androidx.media3.common.MimeTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StreamTypeDetectorTest {

    @Test
    fun appleHlsContentTypeMapsToMedia3CanonicalHlsMime() {
        assertEquals(
            MimeTypes.APPLICATION_M3U8,
            StreamTypeDetector.classify("application/vnd.apple.mpegurl", byteArrayOf()),
        )
    }

    @Test
    fun legacyHlsContentTypeMapsToMedia3CanonicalHlsMime() {
        assertEquals(
            MimeTypes.APPLICATION_M3U8,
            StreamTypeDetector.classify("audio/x-mpegurl; charset=utf-8", byteArrayOf()),
        )
    }

    @Test
    fun genericContentTypeUsesPlaylistPrefix() {
        assertEquals(
            MimeTypes.APPLICATION_M3U8,
            StreamTypeDetector.classify(
                "application/octet-stream",
                "#EXTM3U\n#EXT-X-TARGETDURATION:5\n".toByteArray(),
            ),
        )
    }

    @Test
    fun utf8BomDoesNotHidePlaylistSignature() {
        assertEquals(
            MimeTypes.APPLICATION_M3U8,
            StreamTypeDetector.classify(
                null,
                byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
                    "#EXTM3U".toByteArray(),
            ),
        )
    }

    @Test
    fun dashContentTypeMapsToMedia3CanonicalDashMime() {
        assertEquals(
            MimeTypes.APPLICATION_MPD,
            StreamTypeDetector.classify("application/dash+xml", byteArrayOf()),
        )
    }

    @Test
    fun smoothStreamingPrefixMapsToMedia3CanonicalSmoothStreamingMime() {
        assertEquals(
            MimeTypes.APPLICATION_SS,
            StreamTypeDetector.classify(
                "application/octet-stream",
                "<SmoothStreamingMedia MajorVersion=\"2\">".toByteArray(),
            ),
        )
    }

    @Test
    fun unknownResponseIsNotForcedIntoAnAdaptiveSource() {
        assertNull(
            StreamTypeDetector.classify(
                "video/mp2t",
                byteArrayOf(0x47, 0x40, 0x00, 0x1A),
            ),
        )
    }
}
