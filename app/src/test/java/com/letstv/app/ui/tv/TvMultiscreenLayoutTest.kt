package com.letstv.app.ui.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class TvMultiscreenLayoutTest {

    private fun area(cell: MultiCell): Float = cell.w * cell.h

    @Test
    fun singleScreenIsShrunkAndCentredAboveTheInstructions() {
        val cells = TvMultiLayout.equalLayout(listOf(7))
        assertEquals(1, cells.size)
        val cell = cells.single()
        assertEquals(0.25f, cell.x, 0.0001f)
        assertEquals(0.5f, cell.w, 0.0001f)
        assertEquals(0.5f, cell.h, 0.0001f)
        // Bottom edge sits near 0.685 so the two instruction lines underneath stay clear.
        assertEquals(0.685f, cell.y + cell.h, 0.005f)
        assertEquals(0.5f, cell.centerX, 0.0001f)
    }

    @Test
    fun twoScreensSitSideBySideWithEqualAreas() {
        val cells = TvMultiLayout.equalLayout(listOf(1, 2))
        assertEquals(2, cells.size)
        assertEquals(listOf(1, 2), cells.map { it.id })
        val left = cells[0]
        val right = cells[1]
        assertEquals(0.5f, left.w, 0.0001f)
        assertEquals(0.5f, right.w, 0.0001f)
        assertEquals(left.h, right.h, 0.0001f)
        assertEquals(left.y, right.y, 0.0001f)
        assertTrue(left.x < right.x)
        assertEquals(area(left), area(right), 0.0001f)
    }

    @Test
    fun gridKeepsAspectAndCentresTheLastRow() {
        val cells = TvMultiLayout.equalLayout(listOf(1, 2, 3))
        assertEquals(3, cells.size)
        cells.forEach { cell ->
            // On the 16:9 canvas a 16:9 cell has identical normalised width and height.
            assertEquals(cell.w, cell.h, 0.0001f)
        }
        assertEquals(cells[0].y, cells[1].y, 0.0001f)
        assertTrue(cells[0].x < cells[1].x)
        val last = cells[2]
        assertTrue(last.y > cells[0].y)
        assertEquals(0.5f, last.centerX, 0.0001f)
    }

    @Test
    fun enlargedScreenIsLargerAndEveryIdSurvives() {
        val ids = listOf(4, 5, 6, 7)
        val equal = TvMultiLayout.equalLayout(ids)
        val enlarged = TvMultiLayout.enlargedLayout(ids, 6)
        assertEquals(ids, enlarged.map { it.id })
        val equalArea = area(equal.first())
        val big = enlarged.first { it.id == 6 }
        val small = enlarged.first { it.id == 4 }
        assertTrue(area(big) > equalArea)
        assertTrue(area(big) > area(small))
        enlarged.forEach { cell ->
            assertTrue(cell.x >= 0f && cell.y >= 0f)
            assertTrue(cell.x + cell.w <= 1.0001f)
            assertTrue(cell.y + cell.h <= 1.0001f)
        }
    }

    @Test
    fun cornerModeFloatsSelectedScreenOverTheMaximisedOther() {
        val cells = TvMultiLayout.layout(
            ids = listOf(10, 20),
            enlargedId = null,
            cornerMode = true,
            corner = MultiCorner.BOTTOM_RIGHT,
            cornerStreamId = 20,
        )
        assertEquals(2, cells.size)
        // Maximised stream first so the corner stream is drawn on top of it.
        val full = cells[0]
        assertEquals(10, full.id)
        assertEquals(0f, full.x, 0.0001f)
        assertEquals(0f, full.y, 0.0001f)
        assertEquals(1f, full.w, 0.0001f)
        assertEquals(1f, full.h, 0.0001f)
        val corner = cells[1]
        assertEquals(20, corner.id)
        assertEquals(0.3f, corner.w, 0.0001f)
        assertEquals(0.3f, corner.h, 0.0001f)
        assertEquals(1f - (20f + 576f) / 1920f, corner.x, 0.0001f)
        assertEquals(1f - (20f + 324f) / 1080f, corner.y, 0.0001f)
    }

    @Test
    fun cornerRotationFollowsClockwiseOrder() {
        assertEquals(MultiCorner.BOTTOM_LEFT, MultiCorner.BOTTOM_RIGHT.nextClockwise())
        assertEquals(MultiCorner.TOP_LEFT, MultiCorner.BOTTOM_LEFT.nextClockwise())
        assertEquals(MultiCorner.TOP_RIGHT, MultiCorner.TOP_LEFT.nextClockwise())
        assertEquals(MultiCorner.BOTTOM_RIGHT, MultiCorner.TOP_RIGHT.nextClockwise())
    }

    @Test
    fun cornerOnlyAppliesWithTwoScreensAndEnlargedOnlyWithoutCorner() {
        val three = TvMultiLayout.layout(
            ids = listOf(1, 2, 3),
            enlargedId = null,
            cornerMode = true,
            corner = MultiCorner.BOTTOM_RIGHT,
            cornerStreamId = 2,
        )
        assertEquals(3, three.size)
        // With three screens corner mode falls back to the equal grid, so none fills the canvas.
        assertTrue(three.none { abs(it.w - 1f) < 0.0001f && abs(it.h - 1f) < 0.0001f && it.w == it.h })

        val cornerBeatsEnlarged = TvMultiLayout.layout(
            ids = listOf(1, 2),
            enlargedId = 1,
            cornerMode = true,
            corner = MultiCorner.TOP_RIGHT,
            cornerStreamId = 2,
        )
        assertEquals(1f, cornerBeatsEnlarged[0].w, 0.0001f)
        assertEquals(2, cornerBeatsEnlarged[1].id)
    }

    @Test
    fun moveFocusFollowsTheScreenGeometry() {
        val sideBySide = TvMultiLayout.equalLayout(listOf(1, 2))
        assertEquals(2, TvMultiLayout.moveFocus(sideBySide, 1, MultiDirection.RIGHT))
        assertEquals(1, TvMultiLayout.moveFocus(sideBySide, 2, MultiDirection.LEFT))
        assertNull(TvMultiLayout.moveFocus(sideBySide, 1, MultiDirection.UP))

        val grid = TvMultiLayout.equalLayout(listOf(1, 2, 3))
        assertEquals(2, TvMultiLayout.moveFocus(grid, 1, MultiDirection.RIGHT))
        assertEquals(3, TvMultiLayout.moveFocus(grid, 1, MultiDirection.DOWN))
        assertEquals(1, TvMultiLayout.moveFocus(grid, 2, MultiDirection.LEFT))
        assertEquals(2, TvMultiLayout.moveFocus(grid, 3, MultiDirection.RIGHT))
        assertNotNull(TvMultiLayout.moveFocus(grid, 3, MultiDirection.LEFT))
        assertNull(TvMultiLayout.moveFocus(grid, 1, MultiDirection.LEFT))
    }
}
