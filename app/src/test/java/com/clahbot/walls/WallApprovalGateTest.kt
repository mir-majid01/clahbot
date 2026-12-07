package com.clahbot.walls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 4.3 Stage 4 — the approval button's reason must be the gate's first
 * real failure, not a separate UI guess, and every unknown must fail closed.
 */
class WallApprovalGateTest {

    private val now = 10_000_000L

    private fun selectedRow(
        level: Int = 13,
        price: Long = 4_000_000L,
        currency: String = "gold",
        state: WallRowState = WallRowState.IDENTIFIED,
    ) = WallCandidate(
        id = "row-$level",
        level = level,
        price = price,
        currency = currency,
        listIndex = 0,
        confidence = 0.95f,
        count = 10,
        title = "Wall x 10",
        state = state,
    )

    private fun scan(
        row: WallCandidate? = selectedRow(),
        builderFree: Int? = 2,
        builderTotal: Int? = 4,
        builderEvidence: String = WallBuilderState.EVIDENCE_LIVE,
        builderConfidence: Float = 0.9f,
        builderDetected: Boolean = true,
        affordable: Boolean? = true,
        profileTag: String? = "#TAG",
        at: Long = now,
    ) = AutoWallsScanReport(
        at = at,
        candidates = listOfNotNull(row),
        eligible = listOfNotNull(row),
        selected = row,
        allowTapping = true,
        builderDetected = builderDetected,
        builderFree = builderFree,
        builderTotal = builderTotal,
        builderBusy = builderFree?.let { free -> builderTotal?.minus(free) },
        builderConfidence = builderConfidence,
        builderEvidence = builderEvidence,
        selectedAffordable = affordable,
        profileTag = profileTag,
    )

    private fun evaluate(
        report: AutoWallsScanReport?,
        autoWallsEnabled: Boolean = true,
        running: Boolean = false,
        profileTag: String? = "#TAG",
    ) = WallApprovalGate.evaluate(
        scan = report,
        nowMillis = now,
        activeProfileTag = profileTag,
        autoWallsEnabled = autoWallsEnabled,
        running = running,
    )

    @Test
    fun `a fully verified scan is allowed`() {
        val readiness = evaluate(scan())

        assertTrue(readiness.reason, readiness.allowed)
        assertNull(readiness.reason)
        assertTrue(readiness.failed.isEmpty())
    }

    @Test
    fun `no scan names the scan as the blocker`() {
        val readiness = evaluate(null)

        assertFalse(readiness.allowed)
        assertTrue(readiness.reason!!.startsWith("scan available"))
    }

    @Test
    fun `auto walls off is the first named failure`() {
        val readiness = evaluate(scan(), autoWallsEnabled = false)

        assertFalse(readiness.allowed)
        assertTrue(readiness.reason!!.startsWith("auto walls enabled"))
    }

    @Test
    fun `a stale scan is refused with its age`() {
        val readiness = evaluate(scan(at = now - WallApprovalGate.MAX_SCAN_AGE_MS - 1_000L))

        assertFalse(readiness.allowed)
        assertTrue(readiness.reason!!.startsWith("scan fresh"))
        assertTrue(readiness.reason!!.contains("scan again"))
    }

    @Test
    fun `an unknown builder reading names the builder, not a faded symptom`() {
        val readiness = evaluate(
            scan(
                builderFree = null,
                builderTotal = null,
                builderEvidence = WallBuilderState.EVIDENCE_NONE,
            )
        )

        assertFalse(readiness.allowed)
        val reason = readiness.reason!!
        assertTrue(reason.startsWith("builder confirmed by scan"))
        assertTrue(reason.contains("no live builder reading"))
    }

    @Test
    fun `a busy builder strip names the exact count`() {
        val readiness = evaluate(scan(builderFree = 0, builderTotal = 4))

        assertFalse(readiness.allowed)
        assertTrue(readiness.reason!!.contains("no free regular builder (0/4 free)"))
    }

    @Test
    fun `an unaffordable row names affordability, not the builder`() {
        val readiness = evaluate(scan(affordable = false))

        assertFalse(readiness.allowed)
        assertTrue(readiness.reason!!.startsWith("affordability verified"))
        assertTrue(readiness.reason!!.contains("cannot cover this wall"))
    }

    @Test
    fun `an unknown affordability fails closed`() {
        val readiness = evaluate(scan(affordable = null))

        assertFalse(readiness.allowed)
        assertTrue(readiness.reason!!.startsWith("affordability verified"))
        assertTrue(readiness.reason!!.contains("unknown"))
    }

    @Test
    fun `a scan from another profile is refused`() {
        val readiness = evaluate(scan(profileTag = "#OTHER"))

        assertFalse(readiness.allowed)
        assertTrue(readiness.reason!!.startsWith("scan belongs to the active profile"))
    }

    @Test
    fun `an unreadable row is refused before affordability`() {
        val readiness = evaluate(
            scan(
                row = selectedRow(state = WallRowState.PARTIAL),
                affordable = true,
            )
        )

        assertFalse(readiness.allowed)
        assertTrue(readiness.reason!!.startsWith("row fully identified"))
    }

    @Test
    fun `the same physical wall requires level price currency and count`() {
        val approved = selectedRow()
        assertTrue(WallApprovalGate.sameApprovedWall(approved, selectedRow()))
        assertFalse(
            "a different price is a different row",
            WallApprovalGate.sameApprovedWall(
                approved,
                approved.copy(price = approved.price + 1)
            )
        )
        assertFalse(
            "a different group count is a different wall group",
            WallApprovalGate.sameApprovedWall(
                approved,
                approved.copy(count = 9)
            )
        )
        assertFalse(
            "an unreadable count on either side does not prove the identity",
            WallApprovalGate.sameApprovedWall(approved, approved.copy(count = null))
        )
        assertFalse(
            "a different level is never the same wall",
            WallApprovalGate.sameApprovedWall(
                approved,
                approved.copy(level = approved.level + 1)
            )
        )
    }

    @Test
    fun `only a fully identified row can be the approved wall`() {
        val approved = selectedRow()
        assertFalse(
            "an unreadable row on the fresh frame is never the approved wall",
            WallApprovalGate.sameApprovedWall(
                approved,
                approved.copy(state = WallRowState.PARTIAL)
            )
        )
        assertFalse(
            "an unreadable approved row is never accepted",
            WallApprovalGate.sameApprovedWall(
                approved.copy(state = WallRowState.UNCERTAIN),
                approved
            )
        )
    }

    private fun liveScan(
        row: WallCandidate? = selectedRow(),
        builderFree: Int? = 6,
        builderTotal: Int? = 6,
        builderEvidence: String = WallBuilderState.EVIDENCE_LIVE,
        builderConfidence: Float = 0.9f,
        builderDetected: Boolean = true,
        gold: Long? = 10_000_000L,
        elixir: Long? = 12_000_000L,
        goldState: BalanceState = BalanceState.READABLE_AND_VERIFIED,
        elixirState: BalanceState = BalanceState.READABLE_AND_VERIFIED,
        goldStale: Boolean = false,
        elixirStale: Boolean = false,
        affordable: Boolean? = true,
        captured: Boolean = true,
        viewports: Int = 2,
        bottomReached: Boolean = true,
        outcome: ScanOutcome = ScanOutcome.ROWS_DETECTED,
        profileTag: String? = null,
        at: Long = now,
    ) = AutoWallsScanReport(
        at = at,
        captured = captured,
        viewports = viewports,
        bottomReached = bottomReached,
        outcome = outcome,
        candidates = listOfNotNull(row),
        eligible = listOfNotNull(row),
        selected = row,
        allowTapping = true,
        goldBalance = gold,
        elixirBalance = elixir,
        goldState = goldState,
        elixirState = elixirState,
        goldStale = goldStale,
        elixirStale = elixirStale,
        builderDetected = builderDetected,
        builderStatus = if ((builderFree ?: 0) > 0) "AVAILABLE" else "ALL_BUSY",
        builderFree = builderFree,
        builderTotal = builderTotal,
        builderBusy = builderFree?.let { free -> builderTotal?.minus(free) },
        builderConfidence = builderConfidence,
        builderEvidence = builderEvidence,
        selectedAffordable = affordable,
        profileTag = profileTag,
    )

    @Test
    fun `every check is retained for the panel to explain`() {
        val readiness = evaluate(scan(builderFree = 0, builderTotal = 4))

        assertNotNull(readiness.reason)
        assertTrue(readiness.checks.size >= 8)
        assertEquals(1, readiness.failed.size)
        assertEquals("builder confirmed by scan", readiness.failed.single().name)
    }

    // ---- Round 4.7 Issue P1 #3: Mode A vs Mode B (Live screen only) -------

    @Test
    fun `live screen only mode allows approval with complete verified live evidence`() {
        val readiness = evaluate(liveScan(profileTag = null), profileTag = null)

        assertTrue(readiness.reason, readiness.allowed)
        assertNull(readiness.reason)
        assertTrue(readiness.failed.isEmpty())
    }

    @Test
    fun `live screen only mode refuses a scan bound to an imported profile`() {
        val readiness = evaluate(liveScan(profileTag = "#IMPORTED"), profileTag = null)

        assertFalse(readiness.allowed)
        assertTrue(readiness.reason!!.contains("#IMPORTED"))
        assertTrue(readiness.reason!!.contains("Live screen only"))
    }

    @Test
    fun `imported profile mode refuses a scan captured in live screen only mode`() {
        val readiness = evaluate(liveScan(profileTag = null), profileTag = "#IMPORTED")

        assertFalse(readiness.allowed)
        assertTrue(readiness.reason!!.startsWith("scan belongs to the active profile"))
    }

    @Test
    fun `live screen only mode refuses missing badge level, quantity, price, or unknown currency`() {
        val missingLevel = evaluate(
            liveScan(row = selectedRow(level = 0)),
            profileTag = null
        )
        assertFalse(missingLevel.allowed)
        assertTrue(missingLevel.reason!!.startsWith("row fully identified"))

        val missingQuantity = evaluate(
            liveScan(row = selectedRow().copy(count = null)),
            profileTag = null
        )
        assertFalse(missingQuantity.allowed)
        assertTrue(missingQuantity.reason!!.startsWith("quantity readable"))

        val missingPrice = evaluate(
            liveScan(row = selectedRow(price = 0L)),
            profileTag = null
        )
        assertFalse(missingPrice.allowed)
        assertTrue(missingPrice.reason!!.startsWith("price readable"))

        val darkCurrency = evaluate(
            liveScan(row = selectedRow(currency = "dark")),
            profileTag = null
        )
        assertFalse(darkCurrency.allowed)
        assertTrue(darkCurrency.reason!!.startsWith("gold or elixir only"))
    }

    @Test
    fun `live screen only mode refuses unverified or stale live balances`() {
        val unverified = evaluate(
            liveScan(
                row = selectedRow(currency = "elixir"),
                elixirState = BalanceState.READABLE_BUT_UNVERIFIED
            ),
            profileTag = null
        )
        assertFalse(unverified.allowed)
        assertTrue(unverified.reason!!.startsWith("live balance verified"))

        val stale = evaluate(
            liveScan(
                row = selectedRow(currency = "gold"),
                goldState = BalanceState.STALE,
                goldStale = true
            ),
            profileTag = null
        )
        assertFalse(stale.allowed)
        assertTrue(stale.reason!!.startsWith("live balance verified"))
    }

    @Test
    fun `live screen only mode refuses incomplete scans, stale scans, busy or retained builders`() {
        val incomplete = evaluate(
            liveScan(bottomReached = false, outcome = ScanOutcome.PARTIAL_SCAN),
            profileTag = null
        )
        assertFalse(incomplete.allowed)
        assertTrue(incomplete.reason!!.startsWith("completed live scan"))

        val staleScan = evaluate(
            liveScan(at = now - WallApprovalGate.MAX_SCAN_AGE_MS - 1_000L),
            profileTag = null
        )
        assertFalse(staleScan.allowed)
        assertTrue(staleScan.reason!!.startsWith("scan fresh"))

        val busyBuilder = evaluate(
            liveScan(builderFree = 0, builderTotal = 6),
            profileTag = null
        )
        assertFalse(busyBuilder.allowed)
        assertTrue(busyBuilder.reason!!.contains("0/6 free"))

        val retainedBuilder = evaluate(
            liveScan(builderEvidence = WallBuilderState.EVIDENCE_RETAINED),
            profileTag = null
        )
        assertFalse(retainedBuilder.allowed)
        assertTrue(retainedBuilder.reason!!.contains("live builder strip"))

        val unknownBuilder = evaluate(
            liveScan(builderFree = null, builderTotal = null, builderEvidence = WallBuilderState.EVIDENCE_NONE),
            profileTag = null
        )
        assertFalse(unknownBuilder.allowed)
        assertTrue(unknownBuilder.reason!!.startsWith("builder confirmed by scan"))
    }

    @Test
    fun `live screen only scan with Wall x 240 L16 elixir 4M and 3 of 6 builders unlocks approval without BOTTOM_UNCONFIRMED contradiction`() {
        val dir = java.nio.file.Files.createTempDirectory("clahbot-gate-round49").toFile()
        try {
            val repo = AutoWallsRepository(
                java.io.File(dir, "config.json"),
                java.io.File(dir, "run.json"),
                java.io.File(dir, "history.json"),
                java.io.File(dir, "trigger.json"),
                java.io.File(dir, "scan.json")
            )
            val wall240 = WallCandidate(
                id = "wall:wallx240:l16:p4000000:elixir",
                level = 16,
                price = 4_000_000L,
                currency = "elixir",
                listIndex = 0,
                confidence = 0.94f,
                count = 240,
                title = "Wall x 240",
                state = WallRowState.IDENTIFIED,
            )
            val report = liveScan(
                row = wall240,
                builderFree = 3,
                builderTotal = 6,
                gold = 9_282_733L,
                elixir = 15_274_691L,
                affordable = true,
                viewports = 12,
                bottomReached = true,
                outcome = ScanOutcome.ROWS_DETECTED,
                profileTag = null,
            )
            repo.saveScan(report)
            val reloaded = repo.loadScan()!!
            val flow = WallApprovalFlow().apply { startScan(77L) }
            val readiness = WallPanelPresentation.syncApprovalFlowAfterScan(
                flow = flow,
                session = 77L,
                report = reloaded,
                nowMillis = now,
                activeProfileTag = null,
                autoWallsEnabled = true,
            )

            assertEquals(ScanOutcome.ROWS_DETECTED, reloaded.outcome)
            assertTrue(readiness.reason ?: "expected allowed", readiness.allowed)
            assertEquals(WallApprovalPhase.READY_FOR_APPROVAL, flow.phase)
            assertEquals("Ready for approval", WallPanelPresentation.approvalStatusLine(flow.phase, "", readiness))
        } finally {
            dir.deleteRecursively()
        }
    }
}
