package com.letstv.app.ui.components

import android.content.Context
import android.graphics.Rect
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import com.letstv.app.ui.util.SubtitlePlacement

/**
 * PlayerView that keeps subtitles inside the bottom title-safe margin of the visible video frame.
 *
 * PlayerView's SubtitleView is match_parent inside the video-sized AspectRatioFrameLayout, so its
 * bounds track the displayed picture (already above letterbox bars in FIT mode) and can extend
 * past the viewport when the user picks ZOOM or STRETCH. The placement is recalculated whenever
 * the view or video frame changes size, so rotation, resizing, a new stream's aspect ratio and
 * resize-mode switches all land on the same 10% bottom margin.
 */
@UnstableApi
class SubtitleSafePlayerView(context: Context) : PlayerView(context) {

    private val subtitleRect = Rect()
    private var appliedFraction = Float.NaN

    init {
        getSubtitleView()?.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            applySubtitlePlacement()
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        applySubtitlePlacement()
    }

    private fun applySubtitlePlacement() {
        val subtitles = getSubtitleView() ?: return
        if (width <= 0 || height <= 0 || subtitles.width <= 0 || subtitles.height <= 0) return
        subtitleRect.set(0, 0, subtitles.width, subtitles.height)
        offsetDescendantRectToMyCoords(subtitles, subtitleRect)
        val fraction = SubtitlePlacement.bottomPaddingFraction(
            viewHeight = height,
            frameTop = subtitleRect.top,
            frameBottom = subtitleRect.bottom,
            frameHeight = subtitleRect.height(),
        )
        if (fraction != appliedFraction) {
            appliedFraction = fraction
            subtitles.setBottomPaddingFraction(fraction)
        }
    }
}
