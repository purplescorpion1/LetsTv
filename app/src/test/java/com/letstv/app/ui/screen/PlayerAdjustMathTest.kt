package com.letstv.app.ui.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerAdjustMathTest {

    @Test
    fun zoneSplitsScreenAtHalfWidth() {
        assertEquals(AdjustZone.VOLUME, PlayerAdjustMath.zoneFor(0f, 1000f))
        assertEquals(AdjustZone.VOLUME, PlayerAdjustMath.zoneFor(499f, 1000f))
        assertEquals(AdjustZone.BRIGHTNESS, PlayerAdjustMath.zoneFor(500f, 1000f))
        assertEquals(AdjustZone.BRIGHTNESS, PlayerAdjustMath.zoneFor(999f, 1000f))
    }

    @Test
    fun dragUpIncreasesAndClampsToRange() {
        assertEquals(0.5f, PlayerAdjustMath.draggedFraction(0.5f, 0f, 600f), 0.0001f)
        assertEquals(0.75f, PlayerAdjustMath.draggedFraction(0.25f, 300f, 600f), 0.0001f)
        assertEquals(0f, PlayerAdjustMath.draggedFraction(0.1f, -300f, 600f), 0.0001f)
        assertEquals(1f, PlayerAdjustMath.draggedFraction(0.9f, 300f, 600f), 0.0001f)
    }

    @Test
    fun volumeFractionAndLevelRoundTripIntegerSteps() {
        assertEquals(0f, PlayerAdjustMath.volumeFraction(0, 0, 14), 0.0001f)
        assertEquals(0.5f, PlayerAdjustMath.volumeFraction(7, 0, 14), 0.0001f)
        assertEquals(1f, PlayerAdjustMath.volumeFraction(14, 0, 14), 0.0001f)
        assertEquals(0, PlayerAdjustMath.volumeLevel(-1f, 0, 14))
        assertEquals(7, PlayerAdjustMath.volumeLevel(0.5f, 0, 14))
        assertEquals(14, PlayerAdjustMath.volumeLevel(2f, 0, 14))
    }

    @Test
    fun volumeWithNonZeroDeviceMinimumStartsEmptyAtMin() {
        assertEquals(0f, PlayerAdjustMath.volumeFraction(3, 3, 15), 0.0001f)
        assertEquals(3, PlayerAdjustMath.volumeLevel(0f, 3, 15))
        assertEquals(15, PlayerAdjustMath.volumeLevel(1f, 3, 15))
    }

    @Test
    fun brightnessBarEmptyLandsOnSafeFloorNotBlack() {
        assertEquals(
            PlayerAdjustMath.MIN_WINDOW_BRIGHTNESS,
            PlayerAdjustMath.windowBrightnessFor(0f),
            0.0001f,
        )
        assertEquals(1f, PlayerAdjustMath.windowBrightnessFor(1f), 0.0001f)
        assertTrue(PlayerAdjustMath.MIN_WINDOW_BRIGHTNESS > 0f)
        assertEquals(
            0f,
            PlayerAdjustMath.fractionForWindowBrightness(PlayerAdjustMath.MIN_WINDOW_BRIGHTNESS),
            0.0001f,
        )
        assertEquals(1f, PlayerAdjustMath.fractionForWindowBrightness(1f), 0.0001f)
    }

    @Test
    fun brightnessFractionRoundTripsThroughWindowValue() {
        val mid = 0.42f
        assertEquals(
            mid,
            PlayerAdjustMath.fractionForWindowBrightness(PlayerAdjustMath.windowBrightnessFor(mid)),
            0.0002f,
        )
    }

    @Test
    fun systemBrightnessNormalisesAgainstRawCeiling() {
        assertEquals(0f, PlayerAdjustMath.systemBrightnessFraction(0), 0.0001f)
        assertEquals(0.5f, PlayerAdjustMath.systemBrightnessFraction(128, 256), 0.0001f)
        assertEquals(1f, PlayerAdjustMath.systemBrightnessFraction(255), 0.0001f)
        assertEquals(1f, PlayerAdjustMath.systemBrightnessFraction(300), 0.0001f)
    }
}
