package com.clahbot.walls

import android.graphics.Rect
import com.clahbot.game.GameInput
import com.clahbot.service.ClahAccessibilityService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Round 3.5 Stage D — coordinate spaces of the wall-list swipe.
 *
 * The reported defect could not be judged for a long time because the four
 * coordinate spaces involved were never pinned in a test: the captured frame,
 * the accessibility screen space the gesture is dispatched in, the display the
 * frame came from and the panel the list lives in. Round 3's real evidence
 * (`.diag-evidence/.../manifest.json`) shows a frame of 2720x1224 with window
 * bounds of the same size, so the mapping is the identity there — but a full
 * screen capture fallback, a window that does not fill the display, or a
 * rotated display would make it a scale, and a wrong scale lands the swipe
 * outside the list panel without any error anywhere.
 *
 * Robolectric supplies the real `android.graphics` point/rect arithmetic.
 */
@RunWith(RobolectricTestRunner::class)
class WallScrollGeometryTest {

    private fun frame(width: Int, height: Int, bounds: Rect?) =
        ClahAccessibilityService.GameFrame(
            bitmap = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888),
            windowBounds = bounds,
            windowPackage = AutoWallsScan.GAME_PACKAGE
        )

    @Test
    fun `frame pixels map to screen pixels and back without drift`() {
        val frame = frame(2720, 1224, Rect(0, 0, 2720, 1224))

        val screen = GameInput.toScreen(2121, 832, frame)
        val back = GameInput.fromScreen(screen.x, screen.y, frame)

        assertEquals(2121, screen.x)
        assertEquals(832, screen.y)
        assertEquals(2121, back.x)
        assertEquals(832, back.y)
    }

    @Test
    fun `a window smaller than the display scales the frame pixel correctly`() {
        // The frame is half the display: a frame pixel must land in the middle
        // of the window on screen, and the inverse must undo it.
        val frame = frame(1360, 612, Rect(100, 40, 1460, 652))

        val screen = GameInput.toScreen(680, 306, frame)
        assertEquals(780, screen.x)
        assertEquals(346, screen.y)

        val back = GameInput.fromScreen(780, 346, frame)
        assertEquals(680, back.x)
        assertEquals(306, back.y)
    }

    @Test
    fun `a frame without window bounds maps through unchanged`() {
        val frame = frame(2720, 1224, null)

        val screen = GameInput.toScreen(2121, 832, frame)

        assertEquals(2121, screen.x)
        assertEquals(832, screen.y)
    }

    @Test
    fun `the measured swipe arc lands inside the panel in screen space`() {
        // The arc the production scroll now uses, mapped into the gesture space.
        val lines = listOf(
            com.clahbot.ocr.OcrLine(
                "Buildings & Heroes",
                com.clahbot.ocr.OcrBox(1600, 33, 2450, 65),
                emptyList()
            ),
            com.clahbot.ocr.OcrLine(
                "Wall x 298",
                com.clahbot.ocr.OcrBox(1620, 400, 2400, 440),
                emptyList()
            )
        )
        val panel = requireNotNull(WallListTraversal.measurePanel(lines, 2720, 1224))
        val arc = WallListTraversal.swipeArc(panel, 2720, 1224)
        val frame = frame(2720, 1224, Rect(0, 0, 2720, 1224))

        val from = GameInput.toScreen(arc.x, arc.fromY, frame)
        val to = GameInput.toScreen(arc.x, arc.toY, frame)

        assertTrue("the swipe must go up the panel", from.y > to.y)
        assertTrue("the start must stay inside the panel", from.y in panel.listTop..panel.listBottom)
        assertTrue("the end must stay inside the panel", to.y in panel.listTop..panel.listBottom)
        assertTrue("the column must stay inside the panel", from.x in panel.leftX..panel.rightX)
        // The builder strip (where the drag used to start) must not be touched.
        val strip = WallDiscovery.builderStripRegion(2720, 1224)
        assertTrue("the drag must start above the strip", from.y < strip.top)
    }

    @Test
    fun `a swipe outside the panel is detectable`() {
        val frame = frame(2720, 1224, Rect(0, 0, 2720, 1224))
        val panel = Rect(1600, 65, 2450, 832)

        val inside = GameInput.toScreen(2025, 400, frame)
        val outside = GameInput.toScreen(800, 400, frame)

        assertTrue(panel.contains(inside.x, inside.y))
        assertFalse("the village map side is outside the panel", panel.contains(outside.x, outside.y))
    }

    @Test
    fun `controlled swipe travel stays bounded to guarantee viewport overlap`() {
        val lines = listOf(
            com.clahbot.ocr.OcrLine(
                "Buildings & Heroes",
                com.clahbot.ocr.OcrBox(1350, 40, 2380, 90),
                emptyList()
            ),
            com.clahbot.ocr.OcrLine(
                "Wall x 240",
                com.clahbot.ocr.OcrBox(1450, 500, 2100, 540),
                emptyList()
            )
        )
        val panel = requireNotNull(WallListTraversal.measurePanel(lines, 2400, 1080))
        val arc = WallListTraversal.swipeArc(panel, 2400, 1080)
        val travel = arc.fromY - arc.toY
        assertTrue("travel ($travel) must not fling past half the panel (${panel.height})", travel <= (panel.height * 0.42f).toInt())
        assertTrue("travel ($travel) must cover meaningful row pitch", travel >= (panel.height * 0.30f).toInt())
    }

    @Test
    fun `reverse scrollUp and scrollBack vectors swipe opposite downward direction to scroll`() {
        val lines = listOf(
            com.clahbot.ocr.OcrLine(
                "Buildings & Heroes",
                com.clahbot.ocr.OcrBox(1350, 40, 2380, 90),
                emptyList()
            ),
            com.clahbot.ocr.OcrLine(
                "Wall x 240",
                com.clahbot.ocr.OcrBox(1450, 500, 2100, 540),
                emptyList()
            )
        )
        val panel = requireNotNull(WallListTraversal.measurePanel(lines, 2400, 1080))
        val frame = frame(2400, 1080, Rect(0, 0, 2400, 1080))

        val forward = requireNotNull(AutoWallsDevice.swipeEndpoints(panel, frame, reverse = false))
        val reversed = requireNotNull(AutoWallsDevice.swipeEndpoints(panel, frame, reverse = true))

        assertTrue("forward scroll drags upward (bottom -> top)", forward.start.y > forward.end.y)
        assertTrue("reverse restore/scrollUp drags downward (top -> bottom)", reversed.start.y < reversed.end.y)
        assertEquals(forward.start.y, reversed.end.y)
        assertEquals(forward.end.y, reversed.start.y)
    }
}