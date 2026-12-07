package com.clahbot.gesture

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.PathMeasure
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import com.clahbot.game.GameState
import com.clahbot.game.ScreenBox
import com.clahbot.game.ScreenObservation
import com.clahbot.service.ClahAccessibilityService
import com.clahbot.walls.AutoWallsDevice
import com.clahbot.walls.WallDiscovery
import com.clahbot.walls.WallListTraversal
import com.clahbot.ocr.OcrBox
import com.clahbot.ocr.OcrLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GestureDispatchReasonTest {

    private class TestAccessibilityService : AccessibilityService() {
        override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
        override fun onInterrupt() = Unit
    }

    private fun scanSwipeCommand(
        owner: String = GestureAuthority.SCAN_SCROLL_OWNER,
        reason: String = "scan-scroll",
    ): GestureCommand {
        val now = System.currentTimeMillis()
        return GestureCommand(
            kind = GestureCommand.Kind.Swipe(
                fromX = 780,
                fromY = 680,
                toX = 780,
                toY = 380,
                durationMs = 300L
            ),
            sessionId = 0L,
            transactionId = 101L,
            frameHash = "scan",
            captureTimestampMillis = now,
            expiresAtMillis = now + 5_000L,
            priority = GesturePriority.SHARED,
            screenOwnership = ScreenOwnership.SHARED,
            cancelToken = CancelToken(),
            owner = owner,
            reason = reason
        )
    }

    private fun observation() = ScreenObservation(
        state = GameState.HOME,
        confidence = 0.9f,
        hash = "scan"
    )

    @Test
    fun `unbound service reports accessibility service unavailable`() = runBlocking {
        val authority = GestureAuthority()
        val result = authority.enqueueAndAwait(scanSwipeCommand(), observation())
        assertTrue("expected Failed, was $result", result is GestureResult.Failed)
        assertEquals(
            "accessibility service unavailable",
            (result as GestureResult.Failed).reason
        )
    }

    @Test
    fun `dispatchGesture returning false reports exact busy or unsupported reason`() = runBlocking {
        val service = Robolectric.setupService(TestAccessibilityService::class.java)
        Shadows.shadowOf(service).setCanDispatchGestures(false)
        val authority = GestureAuthority().apply { bind(service) }

        val result = authority.enqueueAndAwait(scanSwipeCommand(), observation())
        assertTrue("expected Failed, was $result", result is GestureResult.Failed)
        val reason = (result as GestureResult.Failed).reason
        assertTrue("unexpected reason: $reason", reason.contains("dispatchGesture returned false"))
    }

    @Test
    fun `GestureResultCallback onCancelled reports exact callback cancellation reason`() = runBlocking {
        val service = Robolectric.setupService(TestAccessibilityService::class.java)
        val shadow = Shadows.shadowOf(service)
        shadow.setCanDispatchGestures(true)
        val authority = GestureAuthority().apply { bind(service) }

        val pending = async(Dispatchers.Default) {
            authority.enqueueAndAwait(scanSwipeCommand(), observation())
        }
        val deadline = System.currentTimeMillis() + 3_000L
        while (shadow.gesturesDispatched.isEmpty() && System.currentTimeMillis() < deadline) {
            delay(10L)
        }
        assertEquals(1, shadow.gesturesDispatched.size)
        val dispatched = shadow.gesturesDispatched.single()
        dispatched.callback().onCancelled(dispatched.description())

        val result = pending.await()
        assertTrue("expected Failed, was $result", result is GestureResult.Failed)
        assertEquals(
            "accessibility GestureResultCallback.onCancelled",
            (result as GestureResult.Failed).reason
        )
    }

    @Test
    fun `GestureResultCallback onCompleted succeeds`() = runBlocking {
        val service = Robolectric.setupService(TestAccessibilityService::class.java)
        val shadow = Shadows.shadowOf(service)
        shadow.setCanDispatchGestures(true)
        val authority = GestureAuthority().apply { bind(service) }

        val pending = async(Dispatchers.Default) {
            authority.enqueueAndAwait(scanSwipeCommand(), observation())
        }
        val deadline = System.currentTimeMillis() + 3_000L
        while (shadow.gesturesDispatched.isEmpty() && System.currentTimeMillis() < deadline) {
            delay(10L)
        }
        assertEquals(1, shadow.gesturesDispatched.size)
        val dispatched = shadow.gesturesDispatched.single()
        dispatched.callback().onCompleted(dispatched.description())

        assertEquals(GestureResult.Completed, pending.await())
    }

    @Test
    fun `swipe builds single valid non-continuing stroke preserving endpoints and duration`() = runBlocking {
        val service = Robolectric.setupService(TestAccessibilityService::class.java)
        val shadow = Shadows.shadowOf(service)
        shadow.setCanDispatchGestures(true)
        val authority = GestureAuthority().apply { bind(service) }
        val command = scanSwipeCommand().copy(
            kind = GestureCommand.Kind.Swipe(
                fromX = 1860,
                fromY = 740,
                toX = 1860,
                toY = 414,
                durationMs = AutoWallsDevice.SCROLL_SWIPE_MS
            )
        )

        val pending = async(Dispatchers.Default) {
            authority.enqueueAndAwait(command, observation())
        }
        val deadline = System.currentTimeMillis() + 3_000L
        while (shadow.gesturesDispatched.isEmpty() && System.currentTimeMillis() < deadline) {
            delay(10L)
        }
        assertEquals(1, shadow.gesturesDispatched.size)
        val description = shadow.gesturesDispatched.single().description()
        assertEquals("swipe must contain exactly one stroke", 1, description.strokeCount)
        val stroke = description.getStroke(0)
        assertFalse("single swipe stroke must not require continuation", stroke.willContinue())
        assertEquals(0L, stroke.startTime)
        assertEquals(AutoWallsDevice.SCROLL_SWIPE_MS, stroke.duration)
        assertStrokeEndpoints(stroke, 1860f, 740f, 1860f, 414f)

        shadow.gesturesDispatched.single().callback().onCompleted(description)
        assertEquals(GestureResult.Completed, pending.await())
    }

    @Test
    fun `reverse scroll swipe uses reversed top-to-bottom endpoints in single stroke`() = runBlocking {
        val frame = ClahAccessibilityService.GameFrame(
            bitmap = android.graphics.Bitmap.createBitmap(2400, 1080, android.graphics.Bitmap.Config.ARGB_8888),
            windowBounds = Rect(0, 0, 2400, 1080),
            windowPackage = "com.supercell.clashofclans"
        )
        val lines = listOf(
            OcrLine("Buildings & Heroes", OcrBox(1350, 40, 2380, 90), emptyList()),
            OcrLine("Wall x 240", OcrBox(1450, 500, 2100, 540), emptyList()),
        )
        val panel = requireNotNull(WallListTraversal.measurePanel(lines, 2400, 1080))
        val forward = requireNotNull(AutoWallsDevice.swipeEndpoints(panel, frame, reverse = false))
        val reverse = requireNotNull(AutoWallsDevice.swipeEndpoints(panel, frame, reverse = true))

        val service = Robolectric.setupService(TestAccessibilityService::class.java)
        val shadow = Shadows.shadowOf(service)
        shadow.setCanDispatchGestures(true)
        val authority = GestureAuthority().apply { bind(service) }
        val command = scanSwipeCommand(reason = "scan-scroll-restore").copy(
            kind = GestureCommand.Kind.Swipe(
                fromX = reverse.start.x,
                fromY = reverse.start.y,
                toX = reverse.end.x,
                toY = reverse.end.y,
                durationMs = AutoWallsDevice.SCROLL_SWIPE_MS
            )
        )

        val pending = async(Dispatchers.Default) {
            authority.enqueueAndAwait(command, observation())
        }
        val deadline = System.currentTimeMillis() + 3_000L
        while (shadow.gesturesDispatched.isEmpty() && System.currentTimeMillis() < deadline) {
            delay(10L)
        }
        assertEquals(1, shadow.gesturesDispatched.size)
        val description = shadow.gesturesDispatched.single().description()
        assertEquals(1, description.strokeCount)
        val stroke = description.getStroke(0)
        assertFalse(stroke.willContinue())
        assertTrue("reverse swipe must travel downward (top -> bottom)", reverse.start.y < reverse.end.y)
        assertEquals(forward.start.y, reverse.end.y)
        assertEquals(forward.end.y, reverse.start.y)
        assertStrokeEndpoints(
            stroke,
            reverse.start.x.toFloat(),
            reverse.start.y.toFloat(),
            reverse.end.x.toFloat(),
            reverse.end.y.toFloat()
        )

        shadow.gesturesDispatched.single().callback().onCompleted(description)
        assertEquals(GestureResult.Completed, pending.await())
    }

    @Test
    fun `authorization rejection prevents accessibility service dispatch`() = runBlocking {
        val service = Robolectric.setupService(TestAccessibilityService::class.java)
        val shadow = Shadows.shadowOf(service)
        shadow.setCanDispatchGestures(true)
        val authority = GestureAuthority().apply {
            bind(service)
            setAllowWallTapping(false)
        }
        val forbiddenTap = scanSwipeCommand(
            owner = GestureAuthority.WALL_TXN_OWNER,
            reason = GestureAuthority.WALL_SELECTION_REASON
        ).copy(kind = GestureCommand.Kind.Tap(ScreenBox(1600, 400, 1900, 480)))

        val result = authority.enqueueAndAwait(forbiddenTap, observation())

        assertTrue("unauthorized command must fail blocked, was $result", result is GestureResult.Failed)
        assertTrue((result as GestureResult.Failed).reason.contains("blocked"))
        assertTrue("blocked command must never reach dispatchGesture", shadow.gesturesDispatched.isEmpty())
    }

    @Test
    fun `gesture dispatch timeout reports exact timeout reason`() = runBlocking {
        val service = Robolectric.setupService(TestAccessibilityService::class.java)
        val shadow = Shadows.shadowOf(service)
        shadow.setCanDispatchGestures(true)
        val authority = GestureAuthority().apply { bind(service) }
        val timedCmd = scanSwipeCommand().copy(extraTimeoutMs = -1_950L)

        val result = authority.enqueueAndAwait(timedCmd, observation())

        assertTrue("expected Failed timeout, was $result", result is GestureResult.Failed)
        assertTrue(
            "expected timeout message, was ${(result as GestureResult.Failed).reason}",
            result.reason.contains("gesture timed out")
        )
    }

    private fun assertStrokeEndpoints(
        stroke: GestureDescription.StrokeDescription,
        expectedStartX: Float,
        expectedStartY: Float,
        expectedEndX: Float,
        expectedEndY: Float,
    ) {
        val measure = PathMeasure(stroke.path, false)
        assertTrue("swipe stroke path must have positive length", measure.length > 0f)
        val start = FloatArray(2)
        val end = FloatArray(2)
        measure.getPosTan(0f, start, null)
        measure.getPosTan(measure.length, end, null)
        assertEquals(expectedStartX, start[0], 0.5f)
        assertEquals(expectedStartY, start[1], 0.5f)
        assertEquals(expectedEndX, end[0], 0.5f)
        assertEquals(expectedEndY, end[1], 0.5f)
    }
}
