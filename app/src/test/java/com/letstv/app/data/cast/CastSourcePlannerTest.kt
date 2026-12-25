package com.letstv.app.data.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The source planner decides what the receiver is handed, and what it is told it cannot play. */
class CastSourcePlannerTest {

    private val headers = mapOf("User-Agent" to "LetsTv/1.0 (Android)")

    @Test
    fun rtspIsRefusedBecauseTheReceiverCannotPlayIt() {
        val plan = CastSourcePlanner.plan(
            mimeType = "application/rtsp",
            url = "rtsp://feed.example/live/1",
            manifestHeaders = emptyMap(),
            segmentHeaders = emptyMap(),
            origin = null,
        )
        assertTrue(plan is CastSourcePlan.Rejected)
        assertTrue((plan as CastSourcePlan.Rejected).reason.contains("RTSP"))
    }

    @Test
    fun plainHlsGoesStraightToTheReceiver() {
        val plan = CastSourcePlanner.plan(
            mimeType = "application/x-mpegURL",
            url = "https://feed.example/live/chunklist.m3u8",
            manifestHeaders = emptyMap(),
            segmentHeaders = emptyMap(),
            origin = null,
        )
        assertTrue(plan is CastSourcePlan.Direct)
    }

    @Test
    fun dashIsRepublishedThroughThePhone() {
        val origin = CastOrigin(okhttp3.OkHttpClient(), { }, "127.0.0.1")
        assertTrue(origin.start())
        try {
            val plan = CastSourcePlanner.plan(
                mimeType = "application/dash+xml",
                url = "https://feed.example/live/service.mpd",
                manifestHeaders = headers,
                segmentHeaders = headers,
                origin = origin,
            )
            assertTrue(plan is CastSourcePlan.Relayed)
            val relayed = plan as CastSourcePlan.Relayed
            assertEquals(CastOriginKind.DASH, relayed.kind)
            assertTrue(relayed.url.startsWith("http://127.0.0.1:"))
            assertTrue(relayed.url.contains("/dash/"))
        } finally {
            origin.stop()
        }
    }

    @Test
    fun headerCarryingHlsIsRelayedSoTheHeadersTravel() {
        val origin = CastOrigin(okhttp3.OkHttpClient(), { }, "127.0.0.1")
        assertTrue(origin.start())
        try {
            val plan = CastSourcePlanner.plan(
                mimeType = "application/x-mpegURL",
                url = "https://feed.example/live/chunklist.m3u8",
                manifestHeaders = headers,
                segmentHeaders = headers,
                origin = origin,
            )
            assertTrue(plan is CastSourcePlan.Relayed)
            assertEquals(CastOriginKind.HLS, (plan as CastSourcePlan.Relayed).kind)
        } finally {
            origin.stop()
        }
    }

    @Test
    fun smoothStreamingIsLeftToTheReceiver() {
        val plan = CastSourcePlanner.plan(
            mimeType = "application/vnd.ms-sstr+xml",
            url = "https://feed.example/live/manifest",
            manifestHeaders = headers,
            segmentHeaders = headers,
            origin = null,
        )
        assertTrue(plan is CastSourcePlan.Direct)
    }

    @Test
    fun relayedContentTypeRewritesDashToHlsAndKeepsBytesType() {
        assertEquals(
            "application/x-mpegURL",
            CastSourcePlanner.relayedMimeType(
                CastOriginKind.DASH,
                "application/dash+xml",
                "https://feed.example/live.mpd",
            ),
        )
        assertEquals(
            "application/x-mpegURL",
            CastSourcePlanner.relayedMimeType(
                CastOriginKind.HLS,
                "application/vnd.apple.mpegurl",
                "https://feed.example/live.m3u8",
            ),
        )
        assertEquals(
            "video/mp4",
            CastSourcePlanner.relayedMimeType(
                CastOriginKind.BYTES,
                null,
                "https://feed.example/movie.mp4",
            ),
        )
        assertEquals(
            "application/x-mpegURL",
            CastSourcePlanner.relayedMimeType(
                CastOriginKind.MPEGTS,
                "video/mp2t",
                "https://feed.example/live/123",
            ),
        )
    }

    @Test
    fun mpegTsStreamsAlwaysSegmentToHlsThroughTheOrigin() {
        val origin = CastOrigin(okhttp3.OkHttpClient(), { }, "127.0.0.1")
        assertTrue(origin.start())
        try {
            val withHeaders = CastSourcePlanner.plan(
                mimeType = "video/mp2t",
                url = "https://portal.example/123?play_token=abc",
                manifestHeaders = headers,
                segmentHeaders = headers,
                origin = origin,
            )
            assertTrue(withHeaders is CastSourcePlan.Relayed)
            assertEquals(CastOriginKind.MPEGTS, (withHeaders as CastSourcePlan.Relayed).kind)
            assertTrue(withHeaders.url.contains("/ts/"))

            val withoutHeaders = CastSourcePlanner.plan(
                mimeType = null,
                url = "https://feed.example/live/channel.ts",
                manifestHeaders = emptyMap(),
                segmentHeaders = emptyMap(),
                origin = origin,
            )
            assertTrue(withoutHeaders is CastSourcePlan.Relayed)
            assertEquals(CastOriginKind.MPEGTS, (withoutHeaders as CastSourcePlan.Relayed).kind)
        } finally {
            origin.stop()
        }
    }

    @Test
    fun sampleAesKeyMaterialRelaysHlsWithoutExternalHeaders() {
        val origin = CastOrigin(okhttp3.OkHttpClient(), { }, "127.0.0.1")
        assertTrue(origin.start())
        try {
            val plan = CastSourcePlanner.plan(
                mimeType = "application/x-mpegURL",
                url = "https://feed.example/live/master.m3u8",
                manifestHeaders = emptyMap(),
                segmentHeaders = emptyMap(),
                origin = origin,
                clearKeys = listOf(com.letstv.app.data.player.ClearKey(ByteArray(16), ByteArray(16))),
                sampleAesKiv = ByteArray(16) { 1 },
            )
            assertTrue(plan is CastSourcePlan.Relayed)
            assertEquals(CastOriginKind.HLS, (plan as CastSourcePlan.Relayed).kind)
        } finally {
            origin.stop()
        }
    }
}
