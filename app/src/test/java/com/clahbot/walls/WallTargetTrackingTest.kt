package com.clahbot.walls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Target following is evidence-based: first viewport, after a scroll, not
 * found, duplicate rows, changed identity, lost evidence and unreadable frames.
 * No device and no gesture are involved.
 */
class WallTargetTrackingTest {

    private fun row(
        level: Int = 13,
        count: Int = 297,
        price: Long = 2_000_000,
        currency: String = "gold",
        index: Int = 0,
        id: String = "wall:L$level:C$count:P$price:$currency",
        state: WallRowState = WallRowState.IDENTIFIED,
    ) = WallCandidate(
        id = id,
        level = level,
        price = price,
        currency = currency,
        listIndex = index,
        confidence = 0.9f,
        count = count,
        title = "Wall x $count",
        state = state,
    )

    private fun spec(
        mode: TargetMode = TargetMode.EXPLICIT,
        level: Int = 13,
        count: Int? = 297,
        price: Long? = 2_000_000,
        currency: String? = "gold",
    ) = WallTargetSpec(mode, level, count, price, currency)

    @Test
    fun `explicit target in the first viewport stops immediately`() {
        val tracking = WallTargetTracking(spec())
        val decision = tracking.observe(
            rows = listOf(row()),
            viewport = 1,
            readable = true,
            moved = false,
            bottom = false,
            anchorBand = 25,
        )

        val stop = decision as TargetDecision.Stop
        assertEquals(TargetFollowStatus.FOUND, stop.report.status)
        assertTrue(stop.report.found)
        assertTrue(stop.report.stoppedEarly)
        assertEquals(1, stop.report.viewport)
        assertEquals(25, stop.report.anchorBand)
        assertEquals(listOf(row().id), stop.report.rowKeys)
        assertNull(stop.report.refusal)
    }

    @Test
    fun `explicit target found after a real scroll is found, not ambiguous`() {
        val tracking = WallTargetTracking(spec())
        assertTrue(
            tracking.observe(listOf(row(level = 12, count = 100)), 1, true, false, false) is
                TargetDecision.Continue
        )
        val decision = tracking.observe(listOf(row()), 2, true, true, false)

        val stop = decision as TargetDecision.Stop
        assertEquals(2, stop.report.viewport)
        assertEquals(TargetFollowStatus.FOUND, stop.report.status)
    }

    @Test
    fun `a target absent at the proven bottom is refused as not found`() {
        val tracking = WallTargetTracking(spec())
        tracking.observe(listOf(row(level = 12, count = 100)), 1, true, false, false)
        val decision = tracking.observe(listOf(row(level = 12, count = 100)), 2, true, true, true)

        val abort = decision as TargetDecision.Abort
        assertEquals(TargetFollowStatus.NOT_FOUND, abort.report.status)
        assertTrue(abort.report.detail.contains("bottom"))
    }

    @Test
    fun `duplicate matching rows are ambiguous and refused`() {
        val tracking = WallTargetTracking(spec())
        val decision = tracking.observe(
            listOf(row(index = 0), row(index = 1, id = "dup")),
            1,
            true,
            false,
            false,
        )

        val abort = decision as TargetDecision.Abort
        assertEquals(TargetFollowStatus.AMBIGUOUS, abort.report.status)
        assertTrue(abort.report.detail.contains("refusing to pick one"))
    }

    @Test
    fun `a same-level row whose identity changed is refused, not treated as missing`() {
        val tracking = WallTargetTracking(spec())
        val decision = tracking.observe(
            listOf(row(count = 296)),
            1,
            true,
            false,
            false,
        )

        val abort = decision as TargetDecision.Abort
        assertEquals(TargetFollowStatus.IDENTITY_CHANGED, abort.report.status)
        assertTrue(abort.report.detail.contains("changed identity"))
    }

    @Test
    fun `captured target lost after a scroll is refused`() {
        val tracking = WallTargetTracking(spec())
        tracking.observe(listOf(row()), 1, true, false, false)
        val decision = tracking.observe(
            listOf(row(level = 12, count = 100)),
            2,
            true,
            true,
            false,
        )

        val abort = decision as TargetDecision.Abort
        assertEquals(TargetFollowStatus.LOST, abort.report.status)
        assertTrue(abort.report.detail.contains("moved out from under"))
    }

    @Test
    fun `the same identity on two viewports is ambiguous positional evidence`() {
        val tracking = WallTargetTracking(spec())
        tracking.observe(listOf(row()), 1, true, false, false)
        val decision = tracking.observe(listOf(row()), 2, true, true, false)

        val abort = decision as TargetDecision.Abort
        assertEquals(TargetFollowStatus.AMBIGUOUS, abort.report.status)
    }

    @Test
    fun `a level-only spec matching two rows is ambiguous`() {
        val tracking = WallTargetTracking(
            WallTargetSpec(TargetMode.EXPLICIT, level = 13)
        )
        val decision = tracking.observe(
            listOf(row(count = 200, index = 0, id = "a"), row(count = 100, index = 1, id = "b")),
            1,
            true,
            false,
            false,
        )

        assertEquals(
            TargetFollowStatus.AMBIGUOUS,
            (decision as TargetDecision.Abort).report.status,
        )
    }

    @Test
    fun `an unreadable frame proves nothing and is not a miss`() {
        val tracking = WallTargetTracking(spec())
        val decision = tracking.observe(emptyList(), 2, readable = false, moved = true, bottom = false)

        assertTrue(decision is TargetDecision.Continue)
        assertEquals(TargetFollowStatus.UNREADABLE, tracking.status)
        assertTrue(tracking.end(2, "capture failed").detail.contains("capture failed"))
    }

    @Test
    fun `an unreadable frame never becomes not found`() {
        val tracking = WallTargetTracking(spec())
        val decision = tracking.observe(emptyList(), 1, readable = false, moved = false, bottom = true)

        assertTrue(decision is TargetDecision.Continue)
        assertEquals(TargetFollowStatus.UNREADABLE, tracking.status)
    }

    @Test
    fun `end without a match reports not found with the reason`() {
        val tracking = WallTargetTracking(spec())
        val report = tracking.end(4, "stopped after the viewport cap")

        assertEquals(TargetFollowStatus.NOT_FOUND, report.status)
        assertFalse(report.found)
        assertEquals("stopped after the viewport cap", report.detail)
        assertEquals(TargetMode.EXPLICIT, report.mode)
    }

    @Test
    fun `a partially read row is never a target`() {
        val tracking = WallTargetTracking(spec())
        val partial = row(state = WallRowState.PARTIAL)
        val decision = tracking.observe(listOf(partial), 1, true, false, false)

        assertTrue(decision is TargetDecision.Continue)
    }

    @Test
    fun `priority specs keep their mode on the report`() {
        val report = WallTargetTracking(
            WallTargetSpec(TargetMode.PRIORITY, level = 13, count = 297, price = 2_000_000, currency = "gold")
        ).let { tracking ->
            val stop = tracking.observe(listOf(row()), 3, true, true, false) as TargetDecision.Stop
            stop.report
        }

        assertNotNull(report.rowId)
        assertEquals(TargetMode.PRIORITY, report.mode)
        assertEquals(3, report.viewport)
    }
}
