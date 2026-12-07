package com.clahbot.walls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WallPanelPresentationTest {

    private fun selectedWall() = WallCandidate(
        id = "wall:wallx290:l14:p2000000:gold",
        level = 14,
        price = 2_000_000L,
        currency = "gold",
        listIndex = 0,
        confidence = 0.92f,
        count = 290,
        title = "Wall x 290",
        state = WallRowState.IDENTIFIED,
    )

    private fun report(
        selected: WallCandidate? = selectedWall(),
        candidates: List<WallCandidate> = listOfNotNull(selected),
        affordable: Boolean? = true,
        builderFree: Int? = 2,
        builderTotal: Int? = 5,
        viewports: Int = 1,
        bottomReached: Boolean = true,
        outcome: ScanOutcome = ScanOutcome.ROWS_DETECTED,
        captured: Boolean = true,
    ): AutoWallsScanReport {
        val eligible = if (selected != null) listOf(selected) else emptyList()
        return AutoWallsScanReport(
            at = 1_000L,
            captured = captured,
            candidates = candidates,
            eligible = eligible,
            selected = selected,
            goldBalance = if (affordable == true) 5_105_597L else 100_000L,
            goldState = if (affordable == null) BalanceState.UNREADABLE else BalanceState.READABLE_AND_VERIFIED,
            elixirBalance = 1_029_197L,
            elixirState = BalanceState.READABLE_AND_VERIFIED,
            builderDetected = builderFree != null && builderTotal != null,
            builderStatus = if ((builderFree ?: 0) > 0) "AVAILABLE" else "ALL_BUSY",
            builderFree = builderFree,
            builderTotal = builderTotal,
            builderBusy = if (builderFree != null && builderTotal != null) builderTotal - builderFree else null,
            builderConfidence = 0.9f,
            builderEvidence = WallBuilderState.EVIDENCE_LIVE,
            selectedAffordable = affordable,
            selectedAffordability = if (affordable == null) "gold balance unreadable" else "",
            profileTag = "#TAG1",
            viewports = viewports,
            bottomReached = bottomReached,
            outcome = outcome,
        )
    }

    @Test
    fun `blocked affordability never enters READY_FOR_APPROVAL or claims Ready for approval`() {
        val flow = WallApprovalFlow()
        flow.startScan(10L)

        val readiness = WallPanelPresentation.syncApprovalFlowAfterScan(
            flow = flow,
            session = 10L,
            report = report(affordable = null),
            nowMillis = 2_000L,
            activeProfileTag = "#TAG1",
            autoWallsEnabled = true,
        )

        assertFalse(readiness.allowed)
        assertEquals(WallApprovalPhase.BLOCKED, flow.phase)
        assertFalse(flow.isBusy)
        assertFalse(flow.canApprove)

        val status = WallPanelPresentation.approvalStatusLine(flow.phase, "", readiness)
        assertFalse("must not claim Ready for approval when blocked: $status", status.contains("Ready for approval"))
        assertTrue(status.contains("Blocked"))
    }

    @Test
    fun `zero free builders blocks approval flow without contradictory ready status`() {
        val flow = WallApprovalFlow()
        flow.startScan(11L)

        val readiness = WallPanelPresentation.syncApprovalFlowAfterScan(
            flow = flow,
            session = 11L,
            report = report(affordable = true, builderFree = 0, builderTotal = 5),
            nowMillis = 2_000L,
            activeProfileTag = "#TAG1",
            autoWallsEnabled = true,
        )

        assertFalse(readiness.allowed)
        assertEquals(WallApprovalPhase.BLOCKED, flow.phase)
        val status = WallPanelPresentation.approvalStatusLine(flow.phase, "", readiness)
        assertTrue(status.contains("Blocked"))
        assertFalse(status.contains("Ready for approval"))
    }

    @Test
    fun `ready scan transitions to READY_FOR_APPROVAL and downgrades when readiness later expires`() {
        val flow = WallApprovalFlow()
        flow.startScan(12L)
        val readyScan = report(affordable = true, builderFree = 2, builderTotal = 5)

        val readiness = WallPanelPresentation.syncApprovalFlowAfterScan(
            flow = flow,
            session = 12L,
            report = readyScan,
            nowMillis = 2_000L,
            activeProfileTag = "#TAG1",
            autoWallsEnabled = true,
        )

        assertTrue(readiness.reason, readiness.allowed)
        assertEquals(WallApprovalPhase.READY_FOR_APPROVAL, flow.phase)
        assertEquals(
            "Ready for approval",
            WallPanelPresentation.approvalStatusLine(flow.phase, "", readiness)
        )

        // Two minutes later the scan expires: approvalStatusLine never says "Ready for approval".
        val expiredReadiness = WallApprovalGate.evaluate(
            scan = readyScan,
            nowMillis = readyScan.at + WallApprovalGate.MAX_SCAN_AGE_MS + 1_000L,
            activeProfileTag = "#TAG1",
            autoWallsEnabled = true,
            running = false,
        )
        assertFalse(expiredReadiness.allowed)
        val staleStatus = WallPanelPresentation.approvalStatusLine(flow.phase, "", expiredReadiness)
        assertTrue(staleStatus.startsWith("Blocked"))
    }

    @Test
    fun `open menu with zero wall rows on scanned viewport is distinguished from missing list`() {
        val openMenuEmpty = report(
            selected = null,
            candidates = emptyList(),
            viewports = 2,
            bottomReached = false,
            outcome = ScanOutcome.BOTTOM_UNCONFIRMED,
        )
        val missingList = report(
            selected = null,
            candidates = emptyList(),
            viewports = 0,
            bottomReached = false,
            outcome = ScanOutcome.UNREADABLE,
        )

        val openText = WallPanelPresentation.compactScanHeadline(openMenuEmpty)
        val missingText = WallPanelPresentation.compactScanHeadline(missingList)

        assertTrue(openText.contains("Open menu visible"))
        assertEquals(
            WallPanelPresentation.HeadlineSeverity.WARN,
            WallPanelPresentation.scanHeadlineSeverity(openMenuEmpty)
        )
        assertTrue(missingText.contains("wall list not detected"))
        assertEquals(
            WallPanelPresentation.HeadlineSeverity.ERROR,
            WallPanelPresentation.scanHeadlineSeverity(missingList)
        )

        val openMenuNoWallsInViewport = report(
            selected = null,
            candidates = emptyList(),
            viewports = 0,
            bottomReached = false,
            outcome = ScanOutcome.BOTTOM_UNCONFIRMED,
        ).copy(
            reason = "Buildings & Heroes is open, but no Wall row is visible in this viewport. Scroll to your Wall row or use Run now to locate it."
        )
        val openNoWallsText = WallPanelPresentation.compactScanHeadline(openMenuNoWallsInViewport)
        assertTrue(openNoWallsText.contains("Buildings & Heroes open"))
        assertFalse(openNoWallsText.contains("wall list not detected"))
        assertEquals(
            WallPanelPresentation.HeadlineSeverity.WARN,
            WallPanelPresentation.scanHeadlineSeverity(openMenuNoWallsInViewport)
        )
    }

    @Test
    fun `partial row count is included in scan headline`() {
        val partialRow = selectedWall().copy(
            id = "wall:partial",
            price = 0L,
            currency = "unknown",
            state = WallRowState.PARTIAL,
        )
        val text = WallPanelPresentation.compactScanHeadline(
            report(
                selected = null,
                candidates = listOf(selectedWall(), partialRow),
                bottomReached = false,
                outcome = ScanOutcome.PARTIAL_SCAN,
            )
        )
        assertTrue(text.contains("1 partial"))
        assertTrue(text.contains("1 identified"))
    }

    @Test
    fun `history clear unlocks once active scan gate and upgrade are released`() {
        assertTrue(WallPanelPresentation.isHistoryClearLocked(true, false, false))
        assertTrue(WallPanelPresentation.isHistoryClearLocked(false, true, false))
        assertTrue(WallPanelPresentation.isHistoryClearLocked(false, false, true))
        assertFalse(WallPanelPresentation.isHistoryClearLocked(false, false, false))
    }

    @Test
    fun `approveHintLine suppresses duplicate blocker text and avoids Ready contradiction after stop`() {
        val flow = WallApprovalFlow()
        flow.startScan(20L)
        val staleScan = report()
        val readyReadiness = WallPanelPresentation.syncApprovalFlowAfterScan(
            flow = flow,
            session = 20L,
            report = staleScan,
            nowMillis = 2_000L,
            activeProfileTag = "#TAG1",
            autoWallsEnabled = true,
        )
        assertTrue(readyReadiness.allowed)

        // Two minutes later, the scan expires while flow was READY_FOR_APPROVAL.
        val staleReadiness = WallApprovalGate.evaluate(
            scan = staleScan,
            nowMillis = staleScan.at + WallApprovalGate.MAX_SCAN_AGE_MS + 5_000L,
            activeProfileTag = "#TAG1",
            autoWallsEnabled = true,
            running = false,
        )
        assertEquals(
            "must not duplicate readiness.reason under tvWallApproval",
            "",
            WallPanelPresentation.approveHintLine(flow.phase, "", staleReadiness)
        )

        val blockedHint = WallPanelPresentation.approveHintLine(
            phase = WallApprovalPhase.BLOCKED,
            detail = "Upgrade stopped - the wall list is not open",
            readiness = readyReadiness,
        )
        assertFalse("must not say Ready after a stop: $blockedHint", blockedHint.contains("Ready"))
        val blockedStatus = WallPanelPresentation.approvalStatusLine(
            phase = WallApprovalPhase.BLOCKED,
            detail = "Upgrade stopped - the wall list is not open",
            readiness = readyReadiness,
        )
        assertEquals("Upgrade stopped - the wall list is not open", blockedStatus)
    }

    @Test
    fun `builderSummaryLine avoids upgrades blocked when live OCR detects builders`() {
        val line = WallPanelPresentation.builderSummaryLine(
            report = report(builderFree = 6, builderTotal = 6),
            activeTag = "#QP2YG0JRJ",
            plannerEnabled = true,
        )
        assertTrue(line.contains("6/6 free"))
        assertFalse("must not say upgrades blocked when live builders are free: $line", line.contains("upgrades blocked"))
    }

    @Test
    fun `verified empty live scan headline never claims wall list not detected`() {
        val emptyReport = AutoWallsScanReport(
            at = 5_000L,
            captured = true,
            viewports = 12,
            bottomReached = true,
            outcome = ScanOutcome.VERIFIED_EMPTY,
            candidates = emptyList(),
        )
        val headline = WallPanelPresentation.compactScanHeadline(emptyReport)
        assertTrue("expected verified empty headline, got: $headline", headline.contains("no walls in list"))
        assertEquals(WallPanelPresentation.HeadlineSeverity.WARN, WallPanelPresentation.scanHeadlineSeverity(emptyReport))
    }

    @Test
    fun `targetWallSummary distinguishes current wall level from next upgrade level`() {
        val target = WallCandidate(
            id = "wall:L16:C240:P4000000:elixir",
            level = 16,
            price = 4_000_000L,
            currency = "elixir",
            listIndex = 0,
            confidence = 0.9f,
            count = 240,
            title = "Wall x 240",
            state = WallRowState.IDENTIFIED,
        )
        val summary = WallPanelPresentation.targetWallSummary(
            target = target,
            dockCurrentLevel = 15,
            dockNextLevel = 16,
        )
        assertTrue("expected Lv 15 -> 16, got: $summary", summary.contains("Lv 15 -> 16"))
        assertTrue("expected x240, got: $summary", summary.contains("x240"))
        assertTrue("expected 4,000,000 elixir, got: $summary", summary.contains("4,000,000 elixir"))
        assertEquals("Target: none", WallPanelPresentation.targetWallSummary(null))
    }

    @Test
    fun `spendingPolicySummary and balanceReserveLine surface reserves caps and live balances`() {
        val config = AutoWallsConfig(
            enabled = true,
            upgradeMode = WallUpgradeMode.BUDGET_MODE,
            selection = WallSelectionConfig(
                currency = WallCurrency.BOTH,
                preferredCurrency = WallPreferredCurrency.BOTH_AUTOMATIC,
                smartCurrency = true,
            ),
        )
        val trigger = WallTriggerConfig(
            goldReserve = 2_000_000L,
            elixirReserve = 1_500_000L,
            useAllAvailableAboveReserves = true,
            maxTotalSpendPerRun = 20_000_000L,
            maxUpgradesPerRun = 4,
        )
        val summary = WallPanelPresentation.spendingPolicySummary(config, trigger)
        assertTrue("expected Budget mode, got: $summary", summary.contains("Budget mode"))
        assertTrue("expected Smart selection, got: $summary", summary.contains("Smart selection"))
        assertTrue("expected All above reserve, got: $summary", summary.contains("All above reserve"))
        assertTrue("expected Total cap, got: $summary", summary.contains("Total <= 20,000,000"))
        assertTrue("expected Max 4 walls, got: $summary", summary.contains("Max 4 walls"))

        val report = AutoWallsScanReport(
            at = 10_000L,
            captured = true,
            viewports = 3,
            bottomReached = true,
            outcome = ScanOutcome.ROWS_DETECTED,
            candidates = emptyList(),
            goldBalance = 12_000_000L,
            elixirBalance = 26_000_000L,
            goldState = BalanceState.READABLE_AND_VERIFIED,
            elixirState = BalanceState.READABLE_AND_VERIFIED,
        )
        val balanceLine = WallPanelPresentation.balanceReserveLine(report, trigger)
        assertTrue("expected Gold 12,000,000 (res 2,000,000), got: $balanceLine",
            balanceLine.contains("12,000,000 (res 2,000,000)"))
        assertTrue("expected Elixir 26,000,000 (res 1,500,000), got: $balanceLine",
            balanceLine.contains("26,000,000 (res 1,500,000)"))
    }

    @Test
    fun `budgetProgressLine awaits live scan before fabricating budget and shows remaining after snapshot`() {
        val config = AutoWallsConfig(enabled = true, upgradeMode = WallUpgradeMode.BUDGET_MODE)
        val trigger = WallTriggerConfig(
            goldReserve = 1_000_000L,
            elixirReserve = 1_000_000L,
            useAllAvailableAboveReserves = true,
            maxUpgradesPerRun = 3,
        )
        val idleProgress = AutoWallsRunProgress(phase = AutoWallsOpPhase.IDLE, completedUpgrades = 0)
        val awaiting = WallPanelPresentation.budgetProgressLine(idleProgress, report = null, config = config, trigger = trigger)
        assertTrue("must not fabricate budget without live report, got: $awaiting", awaiting.contains("awaiting live scan"))

        val snapshot = WallBudget.snapshot(
            config = config,
            trigger = trigger,
            counters = WallCounters.Reading(
                gold = 11_000_000L,
                elixir = 9_000_000L,
                goldStale = false,
                elixirStale = false,
            ),
            upgradesCompleted = 1,
            goldSpentSoFar = 4_000_000L,
        )
        val live = WallPanelPresentation.budgetProgressLine(
            AutoWallsRunProgress(
                phase = AutoWallsOpPhase.UPGRADING,
                budget = snapshot,
                completedUpgrades = 1,
                goldSpent = 4_000_000L,
            ),
            report = null,
            config = config,
            trigger = trigger,
        )
        assertTrue("expected Done 1, got: $live", live.contains("Done 1"))
    }
}
