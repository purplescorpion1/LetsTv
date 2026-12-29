package com.letstv.app.data.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CastMediaTest {

    @Test
    fun hlsAliasesNormalizeToDefaultReceiverContentType() {
        assertEquals("application/x-mpegURL", castContentType("application/x-mpegURL", "https://example.test/live"))
        assertEquals("application/x-mpegURL", castContentType("application/vnd.apple.mpegurl", "https://example.test/live"))
        assertEquals("application/x-mpegURL", castContentType("audio/mpegurl", "https://example.test/live"))
        assertEquals("application/x-mpegURL", castContentType("application/mpegurl", "https://example.test/live"))
    }

    @Test
    fun adaptiveTypesPassThrough() {
        assertEquals("application/dash+xml", castContentType("application/dash+xml", "https://example.test/live"))
        assertEquals("application/vnd.ms-sstr+xml", castContentType("application/vnd.ms-sstr+xml", "https://example.test/live"))
    }

    @Test
    fun audioAndVideoTypesPassThrough() {
        assertEquals("video/mp4", castContentType("video/mp4", "https://example.test/clip"))
        assertEquals("audio/mpeg", castContentType("audio/mpeg", "https://example.test/song"))
        assertEquals("video/webm", castContentType("video/webm", "https://example.test/clip"))
        assertEquals("video/x-matroska", castContentType("video/x-matroska", "https://example.test/clip"))
    }

    @Test
    fun extensionFallbackCoversUnknownMimeAndQueryStrings() {
        assertEquals("application/x-mpegURL", castContentType(null, "https://example.test/live/index.m3u8?token=abc"))
        assertEquals("application/x-mpegURL", castContentType("text/plain", "https://example.test/feed.m3u"))
        assertEquals("application/dash+xml", castContentType(null, "https://example.test/manifest.mpd?x=1"))
        assertEquals("application/vnd.ms-sstr+xml", castContentType(null, "https://example.test/a.isml"))
        assertEquals("video/mp4", castContentType(null, "https://example.test/movie.mp4"))
        assertEquals("video/webm", castContentType(null, "https://example.test/movie.webm"))
        assertEquals("audio/mpeg", castContentType(null, "https://example.test/radio.mp3"))
        assertEquals("audio/aac", castContentType(null, "https://example.test/radio.aac"))
        assertEquals("video/mp2t", castContentType(null, "https://example.test/live/101.ts?token=1"))
        assertEquals("video/mp2t", castContentType(null, "https://example.test/live/101.m2ts"))
    }

    @Test
    fun unknownTypeNeverReachesTheReceiverAsOctetStream() {
        // The Default Media Receiver answers a content type it does not know with
        // INVALID_REQUEST (2001) and plays nothing, so the phone always sends a known type.
        assertEquals("application/x-mpegURL", castContentType(null, "https://example.test/stream/12345"))
        assertNull(castContentTypeOrNull(null, "https://example.test/stream/12345"))
        assertNull(castContentTypeOrNull("text/plain", "https://example.test/stream/12345"))
    }

    @Test
    fun manifestTypeHintBeatsTheUrlSuffix() {
        assertEquals("application/x-mpegURL", manifestContentType("hls"))
        assertEquals("application/x-mpegURL", manifestContentType("m3u8"))
        assertEquals("application/dash+xml", manifestContentType("mpd"))
        assertEquals("application/dash+xml", manifestContentType("dash"))
        assertEquals("application/vnd.ms-sstr+xml", manifestContentType("ism"))
        assertEquals("application/vnd.ms-sstr+xml", manifestContentType("smoothstreaming"))
        assertNull(manifestContentType(null))
        assertNull(manifestContentType("rtsp"))
    }

    @Test
    fun adaptiveStreamsAreLiveWithoutEpgAndMp4FollowsLiveFlag() {
        assertTrue(isLiveCastStream(false, "application/x-mpegURL", "https://example.test/x"))
        assertTrue(isLiveCastStream(false, "application/vnd.apple.mpegurl", "https://example.test/x"))
        assertTrue(isLiveCastStream(false, "application/dash+xml", "https://example.test/x"))
        assertTrue(isLiveCastStream(false, null, "https://example.test/live/stream.m3u8?token=1"))
        assertTrue(isLiveCastStream(false, null, "https://example.test/live/stream.mpd"))
        assertFalse(isLiveCastStream(false, "video/mp4", "https://example.test/movie.mp4"))
        assertFalse(isLiveCastStream(false, null, "https://example.test/movie.mp4"))
        assertTrue(isLiveCastStream(true, "video/mp4", "https://example.test/movie.mp4"))
    }

    @Test
    fun progressiveSniffingRecognisesMpegTsMp4AndWebm() {
        val tsPrefix = ByteArray(190).also {
            it[0] = 0x47
            it[188] = 0x47
        }
        assertEquals("video/mp2t", detectProgressiveCastContentType("application/octet-stream", tsPrefix))
        assertEquals("video/mp2t", detectProgressiveCastContentType("video/mp2t", ByteArray(0)))
        assertEquals(
            "video/mp4",
            detectProgressiveCastContentType(null, byteArrayOf(0, 0, 0, 24, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())),
        )
        assertEquals(
            "video/webm",
            detectProgressiveCastContentType(null, byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())),
        )
        assertEquals(
            "video/mp4",
            detectProgressiveCastContentType("application/octet-stream", byteArrayOf(0, 0, 0, 16, 'm'.code.toByte(), 'o'.code.toByte(), 'o'.code.toByte(), 'f'.code.toByte())),
        )
        assertEquals(
            "audio/aac",
            detectProgressiveCastContentType("application/octet-stream", byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0x50, 0x80.toByte())),
        )
    }
}
