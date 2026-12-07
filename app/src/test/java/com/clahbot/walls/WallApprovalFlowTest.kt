package com.clahbot.walls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 4.4 Stage 3: the explicit approval state machine.
 *
 * The tests pin the behaviour the old controller could not express: a run that
 * ended never locks the controller, a stale callback cannot touch the current
 * session, and one approval can never start two runs.
 */
class WallApprovalFlowTest {

    private fun row(level: Int = 17, price: Long = 2_500_000L, count: Int? = 317) = WallCandidate(
        id = "wall:wallx$count:l$level:p$price:gold",
        level = level,
        price = price,
        currency = "gold",
        listIndex = 0,
        confidence = 0.9f,
        count = count,
        title = "Wall x $count",
        state = WallRowState.IDENTIFIED
    )

    @Test
    fun `a fresh flow is idle and free`() {
        val flow = WallApprovalFlow()

        assertEquals(WallApprovalPhase.IDLE, flow.phase)
        assertFalse(flow.isBusy)
        assertFalse(flow.canApprove)
    }

    @Test
    fun `a scan offers its row for approval`() {
        val flow = WallApprovalFlow()
        val selected = row()

        assertTrue(flow.startScan(1L) is WallApprovalFlow.Result.Accepted)
        assertEquals(WallApprovalPhase.SCANNING, flow.phase)
        assertTrue(flow.isBusy)

        assertTrue(flow.scanCompleted(1L, selected) is WallApprovalFlow.Result.Accepted)
        assertEquals(WallApprovalPhase.SCAN_COMPLETE, flow.phase)

        assertTrue(flow.prepareApproval(selected) is WallApprovalFlow.Result.Accepted)
        assertEquals(WallApprovalPhase.READY_FOR_APPROVAL, flow.phase)
        assertTrue(flow.canApprove)
    }

    @Test
    fun `a second approval tap while the dialog is open is ignored`() {
        val flow = WallApprovalFlow()
        val selected = row()
        flow.startScan(1L)
        flow.scanCompleted(1L, selected)
        flow.prepareApproval(selected)
        flow.requestApproval(1L)

        val second = flow.prepareApproval(selected)

        assertTrue(second is WallApprovalFlow.Result.Ignored)
        assertTrue((second as WallApprovalFlow.Result.Ignored).reason.contains("already waiting"))
        assertEquals(WallApprovalPhase.AWAITING_USER_APPROVAL, flow.phase)
    }

    @Test
    fun `the grant is bound to the exact row that was offered`() {
        val flow = WallApprovalFlow()
        val selected = row()
        flow.startScan(1L)
        flow.scanCompleted(1L, selected)
        flow.prepareApproval(selected)
        flow.requestApproval(1L)

        val other = row(level = 14, price = 500_000L, count = 230)
        val refused = flow.grantApproval(1L, other)

        assertTrue(refused is WallApprovalFlow.Result.Ignored)
        assertEquals(WallApprovalPhase.AWAITING_USER_APPROVAL, flow.phase)
    }

    @Test
    fun `a duplicate grant cannot start a second run`() {
        val flow = WallApprovalFlow()
        val selected = row()
        flow.startScan(1L)
        flow.scanCompleted(1L, selected)
        flow.prepareApproval(selected)
        flow.requestApproval(1L)

        assertTrue(flow.grantApproval(1L, selected, runSession = 2L) is WallApprovalFlow.Result.Accepted)
        assertEquals(WallApprovalPhase.WALL_SELECTION, flow.phase)

        val second = flow.grantApproval(1L, selected, runSession = 3L)
        assertTrue(second is WallApprovalFlow.Result.Ignored)
        assertEquals(WallApprovalPhase.WALL_SELECTION, flow.phase)
    }

    @Test
    fun `a stale callback cannot move the current session`() {
        val flow = WallApprovalFlow()
        val selected = row()
        flow.startScan(1L)
        flow.scanCompleted(1L, selected)
        flow.prepareApproval(selected)
        flow.requestApproval(1L)
        flow.grantApproval(1L, selected, runSession = 2L)

        // A late callback of the scan session must not touch the run.
        val stale = flow.runtimePhase(1L, WallApprovalPhase.VERIFYING_UPGRADE)
        assertTrue(stale is WallApprovalFlow.Result.Ignored)
        assertEquals(WallApprovalPhase.WALL_SELECTION, flow.phase)

        val current = flow.runtimePhase(2L, WallApprovalPhase.VERIFYING_UPGRADE)
        assertTrue(current is WallApprovalFlow.Result.Accepted)
        assertEquals(WallApprovalPhase.VERIFYING_UPGRADE, flow.phase)
    }

    @Test
    fun `a finished run never locks the controller`() {
        val flow = WallApprovalFlow()
        val selected = row()
        flow.startScan(1L)
        flow.scanCompleted(1L, selected)
        flow.prepareApproval(selected)
        flow.requestApproval(1L)
        flow.grantApproval(1L, selected, runSession = 2L)

        assertTrue(flow.block(2L, "the row was not found") is WallApprovalFlow.Result.Accepted)
        assertEquals(WallApprovalPhase.BLOCKED, flow.phase)
        assertFalse(flow.isBusy)

        // A new scan may start right away.
        assertTrue(flow.startScan(3L) is WallApprovalFlow.Result.Accepted)
        assertEquals(WallApprovalPhase.SCANNING, flow.phase)
    }

    @Test
    fun `cancelled failed and completed runs are all terminal and free`() {
        val flow = WallApprovalFlow()
        flow.startScan(1L)

        assertTrue(flow.cancel(1L, "user pressed stop") is WallApprovalFlow.Result.Accepted)
        assertTrue(flow.phase.isTerminal)
        assertFalse(flow.isBusy)

        flow.startScan(2L)
        assertTrue(flow.fail(2L, "screen changed") is WallApprovalFlow.Result.Accepted)
        assertTrue(flow.phase.isTerminal)
        assertFalse(flow.isBusy)

        flow.startScan(3L)
        assertTrue(flow.complete(3L, "one wall upgraded and verified") is WallApprovalFlow.Result.Accepted)
        assertTrue(flow.phase.isTerminal)
        assertFalse(flow.isBusy)
    }

    @Test
    fun `a scan cannot start while another run is busy`() {
        val flow = WallApprovalFlow()
        flow.startScan(1L)

        val second = flow.startScan(2L)

        assertTrue(second is WallApprovalFlow.Result.Ignored)
        assertEquals(WallApprovalPhase.SCANNING, flow.phase)
        assertEquals(1L, flow.sessionId)
    }

    @Test
    fun `the runtime phases name the real step`() {
        val flow = WallApprovalFlow()
        val selected = row()
        flow.startScan(1L)
        flow.scanCompleted(1L, selected)
        flow.prepareApproval(selected)
        flow.requestApproval(1L)
        flow.grantApproval(1L, selected, runSession = 2L)

        flow.runtimePhase(2L, WallApprovalPhase.TARGET_REACQUISITION)
        assertEquals(WallApprovalPhase.TARGET_REACQUISITION, flow.phase)
        flow.runtimePhase(2L, WallApprovalPhase.WALL_SELECTION)
        assertEquals(WallApprovalPhase.WALL_SELECTION, flow.phase)
        flow.runtimePhase(2L, WallApprovalPhase.AWAITING_GAME_CONFIRMATION)
        assertEquals(WallApprovalPhase.AWAITING_GAME_CONFIRMATION, flow.phase)
        flow.runtimePhase(2L, WallApprovalPhase.VERIFYING_UPGRADE)
        assertEquals(WallApprovalPhase.VERIFYING_UPGRADE, flow.phase)
        assertTrue(flow.isBusy)
    }

    @Test
    fun `cancelling awaiting approval leaves flow idle-ready for next action`() {
        val flow = WallApprovalFlow()
        val selected = row()
        flow.startScan(1L)
        flow.scanCompleted(1L, selected)
        flow.prepareApproval(selected)
        flow.requestApproval(1L)
        assertEquals(WallApprovalPhase.AWAITING_USER_APPROVAL, flow.phase)

        assertTrue(flow.cancel(1L, "approval cancelled") is WallApprovalFlow.Result.Accepted)
        assertEquals(WallApprovalPhase.CANCELLED, flow.phase)
        assertFalse(flow.isBusy)
        assertTrue(flow.startScan(2L) is WallApprovalFlow.Result.Accepted)
    }
}
