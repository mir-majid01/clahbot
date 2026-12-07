package com.clahbot.walls

import com.clahbot.game.ScreenBox
import com.clahbot.diag.DiagBox
import com.clahbot.diag.DiagCaptureCoordinator
import com.clahbot.diag.DiagCoordinateSpace
import com.clahbot.diag.DiagListPanel
import com.clahbot.diag.DiagObservation
import com.clahbot.diag.DiagObservationSource
import com.clahbot.diag.DiagOcrLine
import com.clahbot.diag.DiagPoint
import com.clahbot.diag.DiagScrollStep
import com.clahbot.diag.DiagSession
import com.clahbot.diag.DiagSessionSink
import com.clahbot.diag.DiagWriteResult
import com.clahbot.walls.WallDevice
import com.clahbot.walls.WallFrame
import com.clahbot.walls.WallListTraversal
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 3.5 Stage D — the read-only wall-list scroll trace.
 *
 * The trace is the only place that dispatches a gesture outside the scan, so
 * these tests pin what it may and may not do:
 *  - it walks the list viewport by viewport and records the measured panel, the
 *    swipe arc, the dispatch result and the movement verdict per step;
 *  - it never selects a row, taps an upgrade or confirms anything (the device
 *    seam it is given exposes no tap, and the fake records any that happen);
 *  - a rejected swipe stops the trace instead of scrolling on blindly;
 *  - it stops at its step limit rather than scrolling forever;
 *  - a panel it cannot measure ends the trace with a precise reason.
 */
class WallScrollTraceSourceTest {

    private fun line(text: String, left: Int, top: Int, right: Int, bottom: Int) =
        com.clahbot.ocr.OcrLine(
            text,
            com.clahbot.ocr.OcrBox(left, top, right, bottom),
            emptyList()
        )

    /** The real panel shape measured on a TH13 device frame. */
    private fun viewport(rows: List<Pair<String, Int>>): DiagObservation {
        val lines = mutableListOf(line("Buildings & Heroes", 1600, 33, 2450, 65))
        rows.forEach { (text, top) ->
            lines += line(text, 1620, top, 2400, top + 40)
            lines += line("7 000 000", 2300, top, 2650, top + 40)
        }
        return DiagObservation(
            index = 1,
            capturedAtMillis = 0L,
            success = true,
            coordinateSpace = DiagCoordinateSpace(
                bitmapWidth = 2720,
                bitmapHeight = 1224,
                captureMethod = "window-screenshot",
                windowBounds = DiagBox(0, 0, 2720, 1224),
                displayWidth = 2603,
                displayHeight = 1177,
                displayRotation = 1,
                physicalWidth = 1224,
                physicalHeight = 2720,
                orientation = "landscape",
                densityDpi = 480
            ),
            listPanel = DiagListPanel(
                headerDetected = true,
                scanEnabled = true,
                reason = null,
                listTop = 65,
                listBottom = 832,
                headerDetail = "matched at y=33..65",
                stripRegion = DiagBox(1904, 832, 2720, 1224),
                listSignature = lines.map { it.text.lowercase().filter { c -> c.isLetterOrDigit() } },
                panelStartXFraction = 0.55,
                swipeXFraction = 0.78,
                swipeFromYFraction = 0.68,
                swipeToYFraction = 0.38,
                swipeStartBitmap = DiagPoint(2121, 832),
                swipeStartDisplay = DiagPoint(2121, 832),
                panelStartDisplay = DiagPoint(1496, 0),
                panelLeftX = 1600,
                panelRightX = 2450,
                anchors = emptyList()
            ),
            ocrLines = lines.map { line ->
                DiagOcrLine(
                    text = line.text,
                    normalized = line.text.lowercase().filter { c -> c.isLetterOrDigit() },
                    box = DiagBox(
                        line.box!!.left, line.box!!.top, line.box!!.right, line.box!!.bottom
                    )
                )
            }
        )
    }

    /** A capture source that serves scripted viewports and records re-reads. */
    private class FakeCapture(private val viewports: List<DiagObservation>) : DiagObservationSource {
        var index = 0
        override suspend fun observe(index: Int): DiagObservation {
            this.index = index
            return viewports.getOrNull(index - 1) ?: viewports.last()
        }
    }

    private class FakeDevice(
        var scrollResult: Boolean = true,
        var failureReason: String? = null,
    ) : WallDevice {
        val scrolls = mutableListOf<WallListTraversal.WallListPanel?>()
        val taps = mutableListOf<ScreenBox>()

        override var scanOwnerId: Long = 0L

        override suspend fun observe(): WallFrame? = null
        override suspend fun observeAgain(): WallFrame? = null
        override suspend fun tap(box: ScreenBox): Boolean {
            taps += box
            return true
        }

        override suspend fun scroll(panel: WallListTraversal.WallListPanel?): Boolean {
            scrolls += panel
            return scrollResult
        }

        override fun lastScrollFailureReason(): String? = failureReason

        override suspend fun wait(ms: Long) = Unit
        override fun now(): Long = 0L
        override fun endWallTxn() = Unit
    }

    private val top = viewport(listOf("Hidden Tesla x 5" to 100, "Mortar x 4" to 260))
    private val next = viewport(
        listOf("Wizard Tower x 5" to 100, "Hidden Tesla x 5" to 340, "Mortar x 4" to 500)
    )
    private val bottom = viewport(listOf("Wizard Tower x 5" to 100))

    @Test
    fun `the trace records one step per viewport with its panel and swipe`() = runBlocking {
        val capture = FakeCapture(listOf(top, next, bottom))
        val device = FakeDevice()
        val source = WallScrollTraceSource(capture, device, maxSteps = 2)

        val first = source.observe(1)
        val second = source.observe(2)

        // Only the panels measured by the trace itself are recorded per step.
        val step1 = requireNotNull(first.scrollStep)
        assertEquals(65, step1.panelTop)
        assertEquals(832, step1.panelBottom)
        assertEquals(1600, step1.panelLeft)
        assertEquals(2450, step1.panelRight)
        assertEquals("first viewport", step1.movement)
        // The swipe runs after the viewport, inside the measured panel.
        assertTrue(step1.swipeInsideMeasuredPanel)
        assertTrue("the swipe must travel upwards", step1.swipeToY!! < step1.swipeFromY!!)
        assertEquals("completed", step1.swipeResult)

        val step2 = requireNotNull(second.scrollStep)
        assertEquals("MOVED", step2.movement)
        assertTrue(step2.movementObserved)
    }

    @Test
    fun `a trace never taps`() = runBlocking {
        val capture = FakeCapture(listOf(top, next, bottom))
        val device = FakeDevice()

        val source = WallScrollTraceSource(capture, device, maxSteps = 3)
        source.observe(1)
        source.observe(2)
        source.observe(3)

        assertTrue("the trace must not tap anything", device.taps.isEmpty())
        assertEquals(
            "every step but the last dispatched exactly one list swipe",
            2,
            device.scrolls.size
        )
    }

    @Test
    fun `a rejected swipe stops the trace with a precise reason`() = runBlocking {
        val capture = FakeCapture(listOf(top, next, bottom))
        val device = FakeDevice(scrollResult = false)

        val source = WallScrollTraceSource(capture, device, maxSteps = 4)
        val observation = source.observe(1)

        assertEquals("rejected", observation.scrollStep!!.swipeResult)
        assertNotNull(observation.scrollStep!!.stopReason)
        assertTrue(observation.scrollStep!!.stopReason!!.contains("rejected"))
        // The next viewport is still read (the screen is never assumed), but
        // no further gesture is dispatched.
        source.observe(2)
        assertEquals(1, device.scrolls.size)
    }

    @Test
    fun `a trace stops at its step limit instead of scrolling forever`() = runBlocking {
        val capture = FakeCapture(listOf(top, next, bottom))
        val device = FakeDevice()

        val source = WallScrollTraceSource(capture, device, maxSteps = 3)
        source.observe(1)
        source.observe(2)
        val last = source.observe(3)

        assertNotNull(last.scrollStep!!.stopReason)
        assertTrue(last.scrollStep!!.stopReason!!.contains("step limit"))
        assertEquals(2, device.scrolls.size)
    }

    @Test
    fun `a viewport without a measurable panel ends the trace`() = runBlocking {
        val unreadable = viewport(listOf("Suggested upgrades" to 300))
            .copy(listPanel = null)
        val capture = FakeCapture(listOf(top, unreadable))
        val device = FakeDevice()

        val source = WallScrollTraceSource(capture, device, maxSteps = 5)
        source.observe(1)
        val second = source.observe(2)

        assertNotNull(second.scrollStep!!.stopReason)
        assertTrue(second.scrollStep!!.stopReason!!.contains("no longer measurable"))
        assertEquals(1, device.scrolls.size)
    }

    @Test
    fun `two unmoved viewports end the trace and say whether it ever moved`() = runBlocking {
        // A viewport that reads the same rows at the same positions twice.
        val capture = FakeCapture(listOf(next, next, next))
        val device = FakeDevice()

        val source = WallScrollTraceSource(capture, device, maxSteps = 5)
        source.observe(1)
        source.observe(2)
        val third = source.observe(3)

        assertNotNull(third.scrollStep!!.stopReason)
        // No movement was demonstrated, so the bottom is not claimed.
        assertTrue(third.scrollStep!!.stopReason!!.contains("unverified"))
        assertFalse(third.scrollStep!!.movementObserved)
    }

    @Test
    fun `rejected swipe surfaces exact detail and never reports moved=yes even if anchors shift`() = runBlocking {
        val capture = FakeCapture(listOf(top, next, bottom))
        val device = FakeDevice(
            scrollResult = false,
            failureReason = "accessibility GestureResultCallback.onCancelled"
        )

        val source = WallScrollTraceSource(capture, device, maxSteps = 5)
        val first = source.observe(1)
        val step1 = requireNotNull(first.scrollStep)
        assertEquals("rejected", step1.swipeResult)
        assertTrue(step1.traceComplete)
        assertEquals("accessibility GestureResultCallback.onCancelled", step1.rejectionReason)
        assertTrue(step1.stopReason!!.contains("accessibility GestureResultCallback.onCancelled"))
        assertFalse(step1.movementObserved)

        // Even if observed again manually and anchors happen to differ (for example
        // a floating panel or screen animation shifted), a rejected swipe must never
        // count as scroll movement.
        val second = source.observe(2)
        val step2 = requireNotNull(second.scrollStep)
        assertEquals("not dispatched", step2.swipeResult)
        assertFalse(step2.movementObserved)
        assertEquals(1, device.scrolls.size)
    }

    @Test
    fun `coordinator stops after rejected step 1 with moved=no`() = runBlocking {
        val capture = FakeCapture(listOf(top, next, bottom))
        val device = FakeDevice(
            scrollResult = false,
            failureReason = "accessibility dispatchGesture returned false (service busy or unsupported)"
        )
        val source = WallScrollTraceSource(capture, device, maxSteps = 5)
        var captured: DiagSession? = null
        val coordinator = DiagCaptureCoordinator(
            source = source,
            sink = object : DiagSessionSink {
                override fun write(session: DiagSession): DiagWriteResult {
                    captured = session
                    return DiagWriteResult("", "", 0, 0L)
                }
            },
            captureCount = 5,
            settleDelayMs = 0L,
            stopWhen = { it.scrollStep?.traceComplete == true }
        )

        val session = coordinator.run("diag-test", 0L, imagesEnabled = false)
        assertNotNull(captured)
        assertEquals(1, session.observations.size)
        assertFalse(session.scrollMovementObserved)
        assertEquals(
            "accessibility dispatchGesture returned false (service busy or unsupported)",
            session.scrollTrace.single().rejectionReason
        )
    }
}