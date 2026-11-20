package com.clahbot.diag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The coordinate evidence.
 *
 * Round 3 could not say whether the scanner's 0.78 swipe coordinate lands in
 * the list panel, because the code that checks it is true by construction.
 * These tests pin down the mapping the diagnostic records: captured pixels ->
 * screen (gesture) coordinates, through the game window's box.
 */
class DiagCoordinateMapperTest {

    private val window = DiagBox(left = 0, top = 100, right = 2720, bottom = 1324)

    @Test
    fun `a captured pixel maps into the window box`() {
        val point = DiagCoordinateMapper.bitmapToDisplay(
            x = 1360,
            y = 612,
            bitmapWidth = 2720,
            bitmapHeight = 1224,
            windowBounds = window
        )

        assertNotNull(point)
        assertEquals(1360, point!!.x)
        assertEquals(712, point.y)
    }

    @Test
    fun `the mapping matches the production formula`() {
        // GameInput.toScreen: bounds.left + frameX * bounds.width() / bitmap.width
        val frameX = 2122
        val expected = window.left + frameX * window.width / 2720

        val point = DiagCoordinateMapper.bitmapToDisplay(
            x = frameX,
            y = 300,
            bitmapWidth = 2720,
            bitmapHeight = 1224,
            windowBounds = window
        )

        assertEquals(expected, point!!.x)
    }

    @Test
    fun `without window bounds the captured pixels are treated as screen pixels`() {
        val point = DiagCoordinateMapper.bitmapToDisplay(
            x = 100,
            y = 200,
            bitmapWidth = 2720,
            bitmapHeight = 1224,
            windowBounds = null
        )

        assertEquals(DiagPoint(100, 200), point)
    }

    @Test
    fun `an invalid frame size maps to nothing`() {
        val point = DiagCoordinateMapper.bitmapToDisplay(
            x = 10,
            y = 20,
            bitmapWidth = 0,
            bitmapHeight = 0,
            windowBounds = window
        )

        assertNull(point)
    }

    @Test
    fun `a frame fraction maps into the gesture space`() {
        val point = DiagCoordinateMapper.fractionToDisplay(
            xFraction = 0.78,
            yFraction = 0.68,
            bitmapWidth = 2720,
            bitmapHeight = 1224,
            windowBounds = window
        )

        assertNotNull(point)
        assertEquals(2121, point!!.x)
        assertEquals(932, point.y)
    }

    @Test
    fun `the coordinate metadata is preserved exactly`() {
        val space = DiagCoordinateSpace(
            bitmapWidth = 2720,
            bitmapHeight = 1224,
            captureMethod = "window-screenshot",
            windowBounds = window,
            displayWidth = 2720,
            displayHeight = 1224,
            displayRotation = 1,
            physicalWidth = 2720,
            physicalHeight = 1224,
            orientation = "landscape",
            densityDpi = 320
        )

        val description = DiagCoordinateMapper.describe(space)

        assertTrue(description.contains("bitmap=2720x1224"))
        assertTrue(description.contains("rotation=1"))
        assertTrue(description.contains("physical=2720x1224"))
        assertTrue(description.contains("gestureSpace=screen-logical"))
        assertEquals(1f, space.horizontalScale, 0.0001f)
        assertEquals(1f, space.verticalScale, 0.0001f)
    }

    @Test
    fun `the scale is zero when there is no window box`() {
        val space = DiagCoordinateSpace(
            bitmapWidth = 2720,
            bitmapHeight = 1224,
            captureMethod = "display-masked",
            windowBounds = null,
            displayWidth = 2720,
            displayHeight = 1224,
            displayRotation = 0,
            physicalWidth = 2720,
            physicalHeight = 1224,
            orientation = "landscape",
            densityDpi = 320
        )

        assertEquals(0f, space.horizontalScale, 0.0001f)
        assertEquals(0f, space.verticalScale, 0.0001f)
    }
}
