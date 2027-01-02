package com.letstv.app.ui.util

/**
 * Title-safe subtitle placement shared by the mobile and Android TV players.
 *
 * Media3 lays its SubtitleView over the displayed video frame (AspectRatioFrameLayout), which in
 * FIT mode already sits above any letterbox bar. The default bottom padding is 8% of that frame,
 * which leaves captions close to the bottom edge and inside the overscan crop of older sets. A 10%
 * bottom margin keeps the lowest line on the traditional 80% title-safe boundary while staying
 * inside the active picture for 2.39:1 films letterboxed into 16:9.
 */
object SubtitlePlacement {

    /** Bottom margin of the visible video frame: 10% = traditional 80% title-safe boundary. */
    const val BOTTOM_MARGIN_FRACTION = 0.10f

    /** Leaves at least half the frame for captions even under an extreme zoom crop. */
    private const val MAX_BOTTOM_PADDING_FRACTION = 0.50f

    /**
     * Converts the title-safe bottom margin into the bottom padding fraction Media3 expects on
     * SubtitleView (a fraction of the SubtitleView height).
     *
     * [frameTop] and [frameBottom] are the SubtitleView bounds in the PlayerView's coordinate
     * space. FIT and FILL keep the frame inside the view, so the margin is 10% of the frame. ZOOM
     * crops the frame beyond the viewport; the frame's overflow below the viewport is added to the
     * padding first, otherwise the bottom of the caption lands in the cropped strip off screen.
     */
    fun bottomPaddingFraction(
        viewHeight: Int,
        frameTop: Int,
        frameBottom: Int,
        frameHeight: Int,
    ): Float {
        if (viewHeight <= 0 || frameHeight <= 0) return BOTTOM_MARGIN_FRACTION

        val visibleTop = frameTop.coerceAtLeast(0)
        val visibleBottom = frameBottom.coerceAtMost(viewHeight)
        val visibleHeight = (visibleBottom - visibleTop).coerceAtLeast(1)
        val overflowBelowViewport = (frameBottom - viewHeight).coerceAtLeast(0)
        val paddingPx = overflowBelowViewport + BOTTOM_MARGIN_FRACTION * visibleHeight
        return (paddingPx / frameHeight).coerceIn(BOTTOM_MARGIN_FRACTION, MAX_BOTTOM_PADDING_FRACTION)
    }
}
