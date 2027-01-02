package com.letstv.app.ui.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitlePlacementTest {

    @Test
    fun fullFrameUsesTenPercentBottomMargin() {
        assertEquals(
            0.10f,
            SubtitlePlacement.bottomPaddingFraction(
                viewHeight = 1080,
                frameTop = 0,
                frameBottom = 1080,
                frameHeight = 1080,
            ),
            0.0001f,
        )
    }

    @Test
    fun stretchedFillUsesTenPercentBottomMargin() {
        assertEquals(
            0.10f,
            SubtitlePlacement.bottomPaddingFraction(
                viewHeight = 1920,
                frameTop = 0,
                frameBottom = 1920,
                frameHeight = 1920,
            ),
            0.0001f,
        )
    }

    @Test
    fun letterboxed239FilmStaysInsidePictureAndAboveTitleSafeLine() {
        // 2.39:1 frame fit into 1920x1080: active picture is 1920x804, centered at y=138..942.
        val fraction = SubtitlePlacement.bottomPaddingFraction(
            viewHeight = 1080,
            frameTop = 138,
            frameBottom = 942,
            frameHeight = 804,
        )
        assertEquals(0.10f, fraction, 0.0001f)

        val captionBottom = 942f - fraction * 804f
        val bottomBar = 1080f - 942f
        val screenMargin = 1080f - captionBottom
        // The lowest caption line is 10% above the active picture edge, not in the letterbox bar.
        assertEquals(80.4f, 942f - captionBottom, 0.01f)
        assertTrue(screenMargin > bottomBar)
        assertTrue(screenMargin >= 1080f * 0.10f)
    }

    @Test
    fun zoomCropCompensatesForFrameOverflowBelowViewport() {
        // 4:3 frame zoomed to fill 1920x1080: frame becomes 1920x1440, overflowing 180px top/bottom.
        val fraction = SubtitlePlacement.bottomPaddingFraction(
            viewHeight = 1080,
            frameTop = -180,
            frameBottom = 1260,
            frameHeight = 1440,
        )
        assertEquals(0.20f, fraction, 0.0001f)

        // Caption bottom lands 10% of the visible 1080px viewport above its bottom edge.
        val captionBottom = 1260f - fraction * 1440f
        assertEquals(972f, captionBottom, 0.01f)
        assertEquals(108f, 1080f - captionBottom, 0.01f)
    }

    @Test
    fun wideZoomCropHasNoVerticalOverflowAndUsesTenPercent() {
        assertEquals(
            0.10f,
            SubtitlePlacement.bottomPaddingFraction(
                viewHeight = 1080,
                frameTop = 0,
                frameBottom = 1080,
                frameHeight = 1080,
            ),
            0.0001f,
        )
    }

    @Test
    fun missingFrameFallsBackToTitleSafeMargin() {
        assertEquals(
            SubtitlePlacement.BOTTOM_MARGIN_FRACTION,
            SubtitlePlacement.bottomPaddingFraction(
                viewHeight = 0,
                frameTop = 0,
                frameBottom = 0,
                frameHeight = 0,
            ),
            0.0001f,
        )
    }
}
