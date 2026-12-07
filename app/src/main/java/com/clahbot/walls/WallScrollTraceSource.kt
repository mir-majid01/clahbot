package com.clahbot.walls

import com.clahbot.diag.DiagCoordinateSpace
import com.clahbot.diag.DiagListPanel
import com.clahbot.diag.DiagObservation
import com.clahbot.diag.DiagObservationSource
import com.clahbot.diag.DiagOcrLine
import com.clahbot.diag.DiagPoint
import com.clahbot.diag.DiagScrollStep


import com.clahbot.walls.WallDevice
import com.clahbot.walls.WallListTraversal

/**
 * A read-only traversal of the wall list that records the evidence the
 * ordinary three-frame capture could never produce (Round 3.5 Stage D).
 *
 * Why it exists: the reported defect was that the scan did not reach or
 * recognise the bottom of the list, and the diagnostic only ever captured three
 * frames of one static screen — it never scrolled, so it could not show whether
 * the list moved, where the swipe landed, or why the bottom was declared.
 *
 * What it is allowed to do:
 *  - capture a frame per viewport through the wrapped [DiagObservationSource]
 *    (the production OCR, screen classification and image saving);
 *  - dispatch the scanner's own read-only list swipe through the
 *    [WallDevice] seam — which is the shared `GestureAuthority`, the single
 *    dispatch point, with the `scan-scroll` reason that stays legal while
 *    "Allow Wall Tapping" is off.
 *
 * What it can never do: select a row, tap an upgrade, confirm a dialog, spend
 * a resource or enable tapping. The device seam exposes no tap to this class,
 * and every swipe is logged by the authority as a GESTURE line.
 *
 * The verdict recorded per step is the production movement rule
 * ([WallListTraversal]), not a second implementation.
 */
class WallScrollTraceSource(
    private val capture: DiagObservationSource,
    private val device: WallDevice,
    private val maxSteps: Int = DEFAULT_MAX_STEPS,
    private val settleMs: Long = DEFAULT_SETTLE_MS,
    private val wait: suspend (Long) -> Unit = {}
) : DiagObservationSource {

    private var previousAnchors: List<WallListTraversal.WallAnchor> = emptyList()
    private var unchangedStreak = 0
    private var movementObserved = false
    private var awaitMovementFromCompletedSwipe = false
    private var lastRejectionReason: String? = null
    private var stopped: String? = null

    override suspend fun observe(index: Int): DiagObservation {
        val observation = capture.observe(index)
        val panel = observation.panel()
        val anchors = WallListTraversal.anchors(
            lines = observation.ocrLines.mapNotNull { line ->
                line.box?.let { box ->
                    com.clahbot.ocr.OcrLine(
                        text = line.text,
                        box = com.clahbot.ocr.OcrBox(box.left, box.top, box.right, box.bottom),
                        elements = emptyList()
                    )
                }
            },
            listTop = panel?.listTop?.takeIf { it > 0 } ?: observation.listPanel?.listTop
        )

        val verdict = when {
            index <= 1 -> null
            !awaitMovementFromCompletedSwipe -> null
            else -> WallListTraversal.compareAnchors(previousAnchors, anchors)
        }
        if (verdict != null) {
            when (verdict.movement) {
                WallListTraversal.Movement.MOVED -> {
                    unchangedStreak = 0
                    movementObserved = true
                }

                WallListTraversal.Movement.UNCHANGED -> unchangedStreak++
                WallListTraversal.Movement.NO_EVIDENCE -> unchangedStreak = 0
            }
        }

        // The swipe runs AFTER this viewport is recorded, so the last step of a
        // trace is a viewport with no gesture.
        val frameWidth = observation.coordinateSpace?.bitmapWidth ?: 0
        val frameHeight = observation.coordinateSpace?.bitmapHeight ?: 0
        val isLast = index >= maxSteps
        val swipeFrom = if (isLast || stopped != null || panel == null) {
            null
        } else {
            arc(panel, frameWidth, frameHeight)
        }
        var rejectionReason: String? = null
        val swipeResult = when {
            stopped != null || isLast -> "not dispatched"
            panel == null -> "not dispatched"
            else -> {
                val dispatch = device.scrollDetailed(panel)
                if (dispatch.completed) {
                    "completed"
                } else {
                    rejectionReason = dispatch.reason ?: "dispatch point refused"
                    lastRejectionReason = rejectionReason
                    "rejected"
                }
            }
        }
        awaitMovementFromCompletedSwipe = (swipeFrom != null && swipeResult == "completed")
        if (awaitMovementFromCompletedSwipe) {
            wait(settleMs)
        }

        val stopReason = resolveStop(index, panel, swipeResult, rejectionReason)
        previousAnchors = anchors

        val step = DiagScrollStep(
            index = index,
            panelTop = panel?.listTop,
            panelBottom = panel?.listBottom,
            panelLeft = panel?.leftX,
            panelRight = panel?.rightX,
            swipeFromX = swipeFrom?.x,
            swipeFromY = swipeFrom?.fromY,
            swipeToX = swipeFrom?.x,
            swipeToY = swipeFrom?.toY,
            swipeInsideMeasuredPanel = swipeFrom?.insideMeasuredPanel == true,
            swipeResult = swipeResult,
            movement = when {
                index <= 1 -> "first viewport"
                !awaitMovementFromCompletedSwipe && verdict == null -> "not swiped"
                else -> verdict?.movement?.name ?: "first viewport"
            },
            evidence = verdict?.evidence?.name ?: "none",
            unchangedStreak = unchangedStreak,
            movementObserved = movementObserved,
            stopReason = stopReason,
            rejectionReason = rejectionReason ?: lastRejectionReason
        )
        return observation.copy(scrollStep = step)
    }

    private fun arc(
        panel: WallListTraversal.WallListPanel,
        frameWidth: Int,
        frameHeight: Int,
    ): WallListTraversal.SwipeArc =
        WallListTraversal.swipeArc(panel, frameWidth, frameHeight)

    private fun resolveStop(
        index: Int,
        panel: WallListTraversal.WallListPanel?,
        swipeResult: String,
        rejectionReason: String? = null
    ): String? {
        if (stopped != null) return stopped
        if (index >= maxSteps) {
            stopped = "reached the step limit of $maxSteps viewports"
            return stopped
        }
        if (panel == null) {
            stopped = "the panel is no longer measurable from this frame"
            return stopped
        }
        if (swipeResult == "rejected") {
            val detail = rejectionReason?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
            stopped = "the list swipe was rejected by the dispatch point$detail"
            return stopped
        }
        if (unchangedStreak >= BOTTOM_UNCHANGED_STEPS && movementObserved) {
            stopped = "two consecutive swipes left the list in place " +
                "after a traversal that moved"
            return stopped
        }
        if (unchangedStreak >= BOTTOM_UNCHANGED_STEPS && !movementObserved) {
            stopped = "two consecutive swipes left the list in place " +
                "without any movement: the bottom is unverified"
            return stopped
        }
        return null
    }

    private fun DiagObservation.panel(): WallListTraversal.WallListPanel? {
        val listPanel = listPanel ?: return null
        if (!listPanel.scanEnabled) return null
        if (listPanel.listBottom - listPanel.listTop < WallListTraversal.MIN_PANEL_HEIGHT_PX) return null
        if (listPanel.panelLeftX == null || listPanel.panelRightX == null) return null
        return WallListTraversal.WallListPanel(
            listTop = listPanel.listTop,
            listBottom = listPanel.listBottom,
            leftX = listPanel.panelLeftX,
            rightX = listPanel.panelRightX,
            headerDetected = listPanel.headerDetected,
            detail = "measured from the diagnostic capture"
        )
    }

    companion object {
        /** How many viewports a trace may read before it must stop. */
        const val DEFAULT_MAX_STEPS = 8

        /** Two unmoved viewports is the production bottom rule. */
        const val BOTTOM_UNCHANGED_STEPS = 2

        /** Pause for the list to settle before the next capture. */
        const val DEFAULT_SETTLE_MS = 800L
    }
}