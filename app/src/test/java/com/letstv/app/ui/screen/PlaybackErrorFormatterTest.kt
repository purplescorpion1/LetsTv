package com.letstv.app.ui.screen

import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackErrorFormatterTest {

    @Test
    fun sampleQueueMappingErrorGetsFairPlayGuidance() {
        val error = IllegalStateException(
            "Source error: Unable to bind a sample queue to TrackGroup with MIME type video/avc.",
            IllegalStateException(
                "Unable to bind a sample queue to TrackGroup with MIME type video/avc.",
            ),
        )

        val message = PlaybackErrorFormatter.describe("ERROR_CODE_IO_UNSPECIFIED", error)

        assertTrue(message.contains("FairPlay/SAMPLE-AES"))
        assertTrue(message.contains("Widevine/ClearKey"))
    }

    @Test
    fun explicitSampleAesMarkerGetsSpecificGuidance() {
        val error = IllegalStateException(
            "HLS key uses METHOD=SAMPLE-AES with com.apple.streamingkeydelivery",
        )

        val message = PlaybackErrorFormatter.describe("ERROR_CODE_IO_UNSPECIFIED", error)

        assertTrue(message.startsWith("Unsupported Apple FairPlay/SAMPLE-AES"))
    }

    @Test
    fun ordinaryPlaybackErrorRetainsMedia3CodeAndDetail() {
        val error = IllegalStateException("Connection reset")

        val message = PlaybackErrorFormatter.describe(
            "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
            error,
        )

        assertTrue(message.contains("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED"))
        assertTrue(message.contains("Connection reset"))
    }
}
