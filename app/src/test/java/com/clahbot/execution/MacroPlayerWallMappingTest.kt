package com.clahbot.execution

import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log
import com.clahbot.game.GameState
import com.clahbot.game.ScreenBox
import com.clahbot.game.ScreenObservation
import com.clahbot.gesture.GestureAuthority
import com.clahbot.service.ClahAccessibilityService
import com.clahbot.data.models.RecordedGesture
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLog

/**
 * Round 3.5 conflict C7: wall-macro validation must compare boxes in the SAME
 * coordinate space. The recorded path is in screen (display) pixels while the
 * observation's forbidden boxes are in captured-frame pixels; on windowed
 * captures (API 34+) these differ. The fix maps display→frame through
 * [GameInput.fromScreen] and replays swipes as swipes (previously every
 * wall-macro gesture was built as a tap).
 *
 * The frame seam ([MacroPlayer.testObservedFrame]) supplies a frame whose
 * window bounds are OFFSET from origin, so an identity mapping would produce
 * different numbers than the display→frame mapping and the assertions are
 * meaningful either way.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MacroPlayerWallMappingTest {

    /**
     * Frame 200x100 captured from a window at screen (100,0): screen
     * (150,50) is frame (50,50), NOT (150,50).
     */
    private fun frame(): ClahAccessibilityService.GameFrame {
        val bitmap = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888)
        return ClahAccessibilityService.GameFrame(
            bitmap = bitmap,
            windowBounds = Rect(100, 0, 300, 100),
            windowPackage = "com.supercell.clashofclans",
            capturedAtMillis = 1L
        )
    }

    /** A tap whose only point sits at display (150,50) → frame (50,50). */
    private fun tapAtDisplay150x50() = RecordedGesture(
        id = 1,
        timestampMs = 100,
        gestureType = "tap",
        durationMs = 80,
        normalizedStartX = 150 / 1080f,
        normalizedStartY = 50 / 2400f,
        normalizedEndX = 150 / 1080f,
        normalizedEndY = 50 / 2400f,
        points = emptyList()
    )

    /** A swipe across display (150,50)→(180,50) → frame (50,50)→(80,50). */
    private fun swipeAcrossDisplay() = RecordedGesture(
        id = 1,
        timestampMs = 100,
        gestureType = "swipe",
        durationMs = 300,
        normalizedStartX = 150 / 1080f,
        normalizedStartY = 50 / 2400f,
        normalizedEndX = 180 / 1080f,
        normalizedEndY = 50 / 2400f,
        points = emptyList()
    )

    private fun observation(forbidden: List<ScreenBox>) = ScreenObservation(
        state = GameState.HOME,
        confidence = 0.9f,
        forbidden = forbidden
    )

    private fun player(frame: ClahAccessibilityService.GameFrame?, obs: ScreenObservation) =
        MacroPlayer(
            1080, 2400,
            resultGate = null,
            onGesturePath = null,
            resultsReader = null,
            gameEngine = null,
            testScreenObservation = null,
            testObservedFrame = frame to obs,
            gestureAuthority = GestureAuthority()
        )

    @Before
    fun setUp() {
        ShadowLog.setupLogging()
        ShadowLog.clear()
    }

    private fun gestureLines() = ShadowLog.getLogs()
        .filter { it.tag == "GESTURE" }
        .map { it.msg }

    private fun eventLines() = ShadowLog.getLogs()
        .filter { it.tag == "AutoClashEventLog" }
        .map { it.msg }

    // ---- C7: the forbidden check compares frame-pixel boxes ----------------

    @Test
    fun `C7 a forbidden box in frame pixels blocks a stroke that lands in it on screen`() = runBlocking {
        // Forbidden (40,40)-(60,60) in FRAME pixels. The stroke lands at
        // frame (50,50). With the OLD behaviour (scaling by screen size) the
        // validation box would have been (150*1080, 50*2400) — far away — and
        // the stroke would have passed.
        val p = player(frame(), observation(listOf(ScreenBox(40, 40, 60, 60, kind = "test"))))
        val result = p.dispatch(service = null, gesture = tapAtDisplay150x50(), speed = 1f, isWallMacro = true)

        assertFalse(result)
        assertTrue(
            "the skip must be logged: " + eventLines(),
            eventLines().any { it.contains("wall macro: skipped forbidden gesture") }
        )
        assertTrue(
            "a forbidden skip must never enqueue a gesture: " + gestureLines(),
            gestureLines().isEmpty()
        )
    }

    @Test
    fun `C7 a forbidden box off the stroke's frame position does not block it`() = runBlocking {
        // Forbidden area sits at frame (180,80); the stroke lands at frame
        // (50,50). The stroke reaches the authority (which refuses only
        // because no accessibility service is bound in the test).
        val p = player(frame(), observation(listOf(ScreenBox(180, 80, 200, 100, kind = "test"))))
        val result = p.dispatch(service = null, gesture = tapAtDisplay150x50(), speed = 1f, isWallMacro = true)

        assertFalse(result)
        assertFalse(
            "no forbidden skip may be logged: " + eventLines(),
            eventLines().any { it.contains("wall macro: skipped forbidden gesture") }
        )
        assertTrue(
            "the tap must be enqueued as wall-macro-tap: " + gestureLines(),
            gestureLines().any {
                it.contains("reason=wall-macro-tap") &&
                    it.contains("type=tap") &&
                    it.contains("coords=(150,50)")
            }
        )
    }

    // ---- C7: swipes replay as swipes ---------------------------------------

    @Test
    fun `C7 a wall-macro swipe is enqueued as a swipe not a tap`() = runBlocking {
        val p = player(frame(), observation(emptyList()))
        val result = p.dispatch(service = null, gesture = swipeAcrossDisplay(), speed = 1f, isWallMacro = true)

        assertFalse(result)
        assertTrue(
            "the swipe must be enqueued as wall-macro-swipe: " + gestureLines(),
            gestureLines().any {
                it.contains("reason=wall-macro-swipe") &&
                    it.contains("type=swipe") &&
                    it.contains("coords=(150,50)->(180,50)")
            }
        )
    }

    // ---- C4: attack macros route through the authority ----------------------

    @Test
    fun `C4 an attack stroke is routed through the authority with its own reason`() = runBlocking {
        val p = player(frame(), observation(emptyList()))
        val result = p.dispatch(service = null, gesture = tapAtDisplay150x50(), speed = 1f, isWallMacro = false)

        assertFalse(result)
        assertTrue(
            "the attack stroke must be logged as macro-playback: " + gestureLines(),
            gestureLines().any {
                it.contains("reason=macro-playback") &&
                    it.contains("type=tap") &&
                    // resultName(Failed("accessibility service unavailable"))
                    it.contains("failed:accessibility service unavailable")
            }
        )
    }

    @Test
    fun `C4 an attack stroke overlapping a forbidden region is still dispatched`() = runBlocking {
        // Recorded attack taps legitimately press captions inside forbidden
        // boxes ("End Battle"); the forbidden check must not refuse them.
        val p = player(
            frame(),
            observation(listOf(ScreenBox(40, 40, 60, 60, kind = "caption:endbattle")))
        )
        val result = p.dispatch(service = null, gesture = tapAtDisplay150x50(), speed = 1f, isWallMacro = false)

        assertFalse(result)
        assertTrue(
            "the stroke must reach the dispatcher (refused only for the unbound service): " +
                gestureLines(),
            gestureLines().any {
                it.contains("reason=macro-playback") &&
                    it.contains("failed:accessibility service unavailable")
            }
        )
    }
}
