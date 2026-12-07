package com.clahbot.walls.village

import com.clahbot.game.GameState
import com.clahbot.walls.AutoWallsScan
import com.clahbot.walls.AutoWallsScanReport
import com.clahbot.walls.WallCandidate
import com.clahbot.walls.WallRowState
import com.clahbot.walls.WallSelectionConfig
import com.clahbot.walls.WallTriggerConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM-pure tests for [WallUpgradeAuthorization] and the dry-run wrapper.
 *
 * The base request passes every check; each test changes exactly one input and
 * asserts that the matching named check fails. That keeps the "dry run reuses
 * the same authorization" contract honest: both paths call the same function.
 */
class WallUpgradeAuthorizationTest {

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("village/$name")!!
            .readBytes().toString(Charsets.UTF_8)

    private val th13: NormalizedVillage by lazy {
        (VillageExportParser.parse(fixture("th13-QP2YG0JRJ.json")) as VillageExportParser.Result.Success)
            .village.normalized
    }

    private fun candidate(
        level: Int = 13,
        price: Long = 4_000_000,
        currency: String = "gold",
        id: String = "row-13",
        count: Int? = 298,
        confidence: Float = 0.9f,
        state: WallRowState = WallRowState.IDENTIFIED,
        listIndex: Int = 0,
        title: String? = null,
    ) = WallCandidate(
        id = id,
        level = level,
        price = price,
        currency = currency,
        listIndex = listIndex,
        confidence = confidence,
        count = count,
        title = title ?: "Wall x ${count ?: "?"}",
        state = state,
    )

    private fun report(
        selected: WallCandidate,
        screenState: String = GameState.UPGRADE_PANEL.name,
        screenConfidence: Float = 0.9f,
        captured: Boolean = true,
        foregroundPackage: String? = AutoWallsScan.GAME_PACKAGE,
        gold: Long? = 20_000_000,
        elixir: Long? = 20_000_000,
        goldStale: Boolean = false,
        elixirStale: Boolean = false,
        scanId: Long = 7L,
        goblin: Boolean = false,
        minConfidence: Float = 0.6f,
        bottomReached: Boolean = true,
    ) = AutoWallsScanReport(
        at = 1L,
        foregroundPackage = foregroundPackage,
        gameForeground = foregroundPackage == AutoWallsScan.GAME_PACKAGE,
        captured = captured,
        frameWidth = 2720,
        frameHeight = 1224,
        screenState = screenState,
        screenConfidence = screenConfidence,
        candidates = listOf(selected),
        eligible = listOf(selected),
        selected = selected,
        goldBalance = gold,
        elixirBalance = elixir,
        goldStale = goldStale,
        elixirStale = elixirStale,
        builderDetected = true,
        builderGoblinOffer = goblin,
        builderGoblinKnown = true,
        scanId = scanId,
        minConfidence = minConfidence,
        bottomReached = bottomReached,
    )

    private fun planFor(
        row: WallCandidate,
        scanId: Long = 7L,
        sessionId: String = "live-session-1",
    ): WallQueuePlan =
        WallPriorityQueue.plan(
            village = th13,
            progress = WallProgress(),
            scanRows = listOf(row),
            selection = WallSelectionConfig(),
            scanId = scanId,
            sessionId = sessionId,
        )

    private fun verified() = ProfileVerification(
        activeTag = "#QP2YG0JRJ",
        state = ProfileVerification.State.VERIFIED_OCR,
        observedTag = "#QP2YG0JRJ",
    )

    private fun consistentReconciliation() = VillageReconciliation(
        levels = listOf(
            LevelReconciliation(13, expected = 298, liveDetected = 298, verifiedUpgrades = 0, status = LevelStatus.MATCH),
            LevelReconciliation(14, expected = 2, liveDetected = 2, verifiedUpgrades = 0, status = LevelStatus.MATCH),
        ),
        expectedTotal = 300,
        liveDetectedTotal = 300,
        verifiedTotal = 0,
        coverageComplete = true,
        staleImport = false,
        uncertain = false,
        historyConsistent = true,
        villageTag = "#QP2YG0JRJ",
        scanId = 7L,
        sessionId = "live-session-1",
        notes = emptyList(),
    )

    private fun request(
        candidate: WallCandidate = candidate(),
        report: AutoWallsScanReport = report(candidate),
        plan: WallQueuePlan = planFor(candidate),
        profileId: String = "#QP2YG0JRJ",
        verification: ProfileVerification = verified(),
        sessionProfileTag: String? = "#QP2YG0JRJ",
        buildersConfirmed: Boolean = true,
        tappingEnabled: Boolean = true,
        sessionSpend: UpgradeSessionSpendLedger? = UpgradeSessionSpendLedger("live-session-1"),
        upgradeEventId: String? = "planned-event",
        reconciliation: VillageReconciliation? = consistentReconciliation(),
        evidenceSessionId: String = "live-session-1",
        evidenceStartedAtMillis: Long = 1L,
        observedAtMillis: Long = 1L,
        reserves: WallTriggerConfig = WallTriggerConfig(
            goldThreshold = 5_000_000,
            elixirThreshold = 5_000_000,
            goldReserve = 1_000_000,
            elixirReserve = 1_000_000,
        ),
        preferredLevels: List<Int> = emptyList(),
    ) = UpgradeAuthorizationRequest(
        evidence = VillageLiveScanEvidence(
            session = VillageLiveScanSession(
                id = evidenceSessionId,
                startedAtMillis = evidenceStartedAtMillis,
            ),
            report = report,
            selection = WallSelectionConfig(),
        ),
        candidate = candidate,
        plan = plan,
        profileId = profileId,
        verification = verification,
        sessionProfileTag = sessionProfileTag,
        buildersConfirmed = buildersConfirmed,
        tappingEnabled = tappingEnabled,
        sessionSpend = sessionSpend,
        upgradeEventId = upgradeEventId,
        observedAtMillis = observedAtMillis,
        reconciliation = reconciliation,
        reserves = reserves,
        preferredLevels = preferredLevels,
    )

    private fun authorize(request: UpgradeAuthorizationRequest): AuthorizationDecision =
        WallUpgradeAuthorization.authorize(request)

    /** Fails with the real reasons instead of a bare boolean. */
    private fun assertAllowed(decision: AuthorizationDecision) {
        assertTrue(
            "expected allowed but failed: " + decision.failedChecks.joinToString { "${it.name}=${it.detail}" },
            decision.allowed,
        )
        assertNull(decision.blockReason)
    }

    // --- the passing baseline -----------------------------------------------------

    @Test
    fun `a fully verified request is authorized`() {
        val decision = authorize(request())

        assertAllowed(decision)
        assertTrue(decision.checks.size >= 20)
        assertTrue(decision.failedChecks.isEmpty())
    }

    @Test
    fun `manual confirmation authorizes with the unverified label`() {
        val manual = ProfileVerification(
            activeTag = "#QP2YG0JRJ",
            state = ProfileVerification.State.VERIFIED_MANUAL,
        )

        val decision = authorize(request(verification = manual))

        assertAllowed(decision)
        assertEquals("unverified (manually confirmed)", manual.label)
    }

    // --- profile gates ------------------------------------------------------------

    @Test
    fun `a mismatched tag check is telemetry and does not block`() {
        // Round 4.2: the OCR check is optional. A mismatch is shown on the
        // profile card, but the internal profile id still authorizes the
        // planned village.
        val mismatch = ProfileVerification(
            activeTag = "#QP2YG0JRJ",
            state = ProfileVerification.State.MISMATCH,
            observedTag = "#LGU09RPC9",
        )

        val decision = authorize(request(verification = mismatch))

        assertAllowed(decision)
        assertTrue(
            "authorization must not contain the old OCR gate",
            decision.checks.none { it.name == "profile verified" }
        )
    }

    @Test
    fun `an unchecked tag does not block`() {
        val none = ProfileVerification(
            activeTag = "#QP2YG0JRJ",
            state = ProfileVerification.State.NONE,
        )

        val decision = authorize(request(verification = none))

        assertAllowed(decision)
        assertTrue(decision.checks.none { it.name == "profile verified" })
    }

    @Test
    fun `a silently changed active profile blocks`() {
        val decision = authorize(request(profileId = "#LGU09RPC9"))

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "profile matches plan" })
    }

    @Test
    fun `a missing profile id blocks`() {
        val decision = authorize(request(profileId = ""))

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "profile selected" })
    }

    // --- frame and screen gates ---------------------------------------------------

    @Test
    fun `a stale plan cannot authorize a later scan`() {
        val row = candidate()
        val decision = authorize(
            request(
                candidate = row,
                report = report(row, scanId = 99L),
                plan = planFor(row, scanId = 7L),
            )
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "scan binding" })
    }

    @Test
    fun `a plan without a scan id cannot authorize`() {
        val row = candidate()
        val decision = authorize(
            request(
                candidate = row,
                report = report(row, scanId = 0L),
                plan = planFor(row, scanId = 0L),
            )
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "scan binding" })
    }

    @Test
    fun `a missing reconciliation blocks authorization`() {
        val decision = authorize(request(reconciliation = null))

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "reconciliation available" })
    }

    @Test
    fun `a scan that did not reach the list bottom blocks authorization`() {
        val row = candidate()
        val decision = authorize(
            request(candidate = row, report = report(row, bottomReached = false))
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "scan reached bottom" })
    }

    @Test
    fun `an uncertain reconciliation blocks authorization`() {
        val row = candidate()
        val reconciliation = WallReconciliation.reconcile(
            village = th13,
            progress = WallProgress(),
            scanRows = emptyList(),
            importedAtMillis = th13.timestamp * 1_000L,
            nowMillis = th13.timestamp * 1_000L + 1_000L,
            scanComplete = true,
        )

        val decision = authorize(request(candidate = row, reconciliation = reconciliation))

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "reconciliation consistent" })
    }

    @Test
    fun `a reconciliation for another profile blocks authorization`() {
        val row = candidate()
        val decision = authorize(
            request(
                candidate = row,
                reconciliation = consistentReconciliation().copy(villageTag = "#LGU09RPC9"),
            )
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "reconciliation profile binding" })
    }

    @Test
    fun `a reconciliation from another scan blocks authorization`() {
        val row = candidate()
        val decision = authorize(
            request(
                candidate = row,
                reconciliation = consistentReconciliation().copy(scanId = 99L),
            )
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "reconciliation scan binding" })
    }

    @Test
    fun `a reconciliation from another live session blocks authorization`() {
        val row = candidate()
        val decision = authorize(
            request(
                candidate = row,
                reconciliation = consistentReconciliation().copy(sessionId = "other-session"),
            )
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "reconciliation session binding" })
    }

    @Test
    fun `a plan from another live session blocks authorization`() {
        val row = candidate()
        val decision = authorize(
            request(
                candidate = row,
                report = report(row),
                plan = planFor(row, sessionId = "other-session"),
            )
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "live scan session binding" })
    }

    @Test
    fun `a report evidence from another live session blocks authorization`() {
        val row = candidate()
        val decision = authorize(
            request(
                candidate = row,
                report = report(row),
                plan = planFor(row, sessionId = "live-session-1"),
                reconciliation = consistentReconciliation().copy(sessionId = "live-session-1"),
                evidenceSessionId = "other-session",
            )
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "live scan session binding" })
    }

    @Test
    fun `uncertain persisted profile progress blocks authorization`() {
        val row = candidate()
        val decision = authorize(
            request(
                candidate = row,
                reconciliation = consistentReconciliation().copy(
                    uncertain = true,
                    profileProgressUncertain = true,
                ),
            )
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "profile progress consistent" })
    }

    @Test
    fun `a stale observation blocks authorization even when it matches the session`() {
        val decision = authorize(
            request(
                observedAtMillis = 1L + VillageProfileRepository.MAX_LIVE_SCAN_AGE_MILLIS + 1L,
            ),
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "observation fresh" })
    }

    @Test
    fun `a future observation blocks authorization`() {
        val decision = authorize(
            request(
                observedAtMillis = 1L - VillageExportParser.MAX_FUTURE_CLOCK_SKEW_MILLIS - 1L,
            ),
        )

        assertFalse(decision.allowed)
        assertTrue(
            decision.failedChecks.any {
                it.name == "observation fresh" && it.detail.contains("too far in the future")
            },
        )
    }

    @Test
    fun `a report older than its evidence session blocks authorization`() {
        val row = candidate()
        val decision = authorize(
            request(
                candidate = row,
                report = report(row),
                plan = planFor(row, sessionId = "live-session-1"),
                reconciliation = consistentReconciliation().copy(sessionId = "live-session-1"),
                evidenceStartedAtMillis = 2L,
            )
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "live scan report session binding" })
    }

    @Test
    fun `an inconsistent upgrade history blocks authorization`() {
        val row = candidate()
        val decision = authorize(
            request(
                candidate = row,
                reconciliation = consistentReconciliation().copy(historyConsistent = false),
            )
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "upgrade history consistent" })
    }

    @Test
    fun `a different row at the queue head level is not the planned source row`() {
        val planned = candidate(id = "planned-row")
        val altered = planned.copy(id = "different-row")
        val decision = authorize(
            request(
                candidate = altered,
                report = report(altered),
                plan = planFor(planned),
            )
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "candidate is the planned source row" })
    }

    @Test
    fun `a planned head without a source row cannot authorize a candidate`() {
        val row = candidate()
        val plan = planFor(row)
        val unboundPlan = plan.copy(
            head = plan.head?.copy(sourceCandidateId = null),
        )

        val decision = authorize(
            request(candidate = row, report = report(row), plan = unboundPlan)
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "candidate is the planned source row" })
    }

    @Test
    fun `unsafe screens block`() {
        val row = candidate()
        val decision = authorize(
            request(candidate = row, report = report(row, screenState = GameState.POPUP.name))
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "screen known and safe" })
    }

    @Test
    fun `the wrong safe screen blocks`() {
        val row = candidate()
        val decision = authorize(
            request(candidate = row, report = report(row, screenState = GameState.HOME.name))
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "screen matches expectation" })
    }

    @Test
    fun `an unrecognised screen state blocks`() {
        val row = candidate()
        val decision = authorize(
            request(candidate = row, report = report(row, screenState = "SOMETHING_NEW"))
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "screen known and safe" })
    }

    @Test
    fun `an uncaptured frame blocks`() {
        val row = candidate()
        val decision = authorize(
            request(candidate = row, report = report(row, captured = false))
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "frame captured" })
    }

    @Test
    fun `a different foreground package blocks`() {
        val row = candidate()
        val decision = authorize(
            request(candidate = row, report = report(row, foregroundPackage = "com.example.other"))
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "game foreground" })
    }

    // --- row identity, level, cost ------------------------------------------------

    @Test
    fun `a row that is not the frame's selected row blocks`() {
        val shown = candidate(id = "row-13")
        val other = candidate(id = "row-99")

        val decision = authorize(
            request(candidate = shown, report = report(selected = other), plan = planFor(shown))
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "row is the selected row on the frame" })
    }

    @Test
    fun `a user pinned priority level may authorize over the frame strategy selection`() {
        val pinned = candidate(id = "row-14", level = 14, price = 8_000_000, count = 2, listIndex = 1)
        val strategyRow = candidate(id = "row-13", level = 13, price = 4_000_000, count = 298, listIndex = 0)

        val decision = authorize(
            request(
                candidate = pinned,
                report = report(selected = strategyRow),
                plan = planFor(pinned, sessionId = "live-session-1"),
                preferredLevels = listOf(14),
            ),
        )

        assertTrue(decision.allowed)
    }

    @Test
    fun `a row that is not the queue head blocks`() {
        val row13 = candidate(level = 13, price = 4_000_000, id = "r13", count = 298)
        val row14 = candidate(level = 14, price = 8_000_000, id = "r14", count = 2)
        val plan = WallPriorityQueue.plan(
            village = th13,
            progress = WallProgress(),
            scanRows = listOf(row13, row14),
            selection = WallSelectionConfig(),
            scanId = 7L,
        )
        assertEquals(13, plan.head?.level)

        val decision = authorize(
            request(candidate = row14, report = report(row14), plan = plan)
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "level matches queue" })
        assertTrue(decision.failedChecks.any { it.name == "priority honoured" })
    }

    @Test
    fun `a price that differs from the authorized cost blocks`() {
        val planned = candidate(price = 4_000_000)
        val altered = planned.copy(price = 5_000_000)

        val decision = authorize(
            request(candidate = altered, report = report(altered), plan = planFor(planned))
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "cost matches queue" })
    }

    @Test
    fun `a built but ineligible queue blocks`() {
        val row = candidate()
        val plan = WallPriorityQueue.plan(
            village = th13,
            progress = WallProgress(),
            scanRows = emptyList(),
            selection = WallSelectionConfig(),
            scanId = 7L,
        )
        assertNull(plan.head)

        val decision = authorize(request(candidate = row, report = report(row), plan = plan))

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "priority target" })
    }

    @Test
    fun `an unidentified row blocks`() {
        val row = candidate(state = WallRowState.PARTIAL, id = "partial")

        val decision = authorize(
            request(candidate = row, report = report(row), plan = planFor(row))
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "row identified" })
    }

    @Test
    fun `low row confidence blocks`() {
        val row = candidate(confidence = 0.3f)

        val decision = authorize(
            request(candidate = row, report = report(row, minConfidence = 0.6f), plan = planFor(row))
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "row confidence" })
    }

    // --- resource, balance, reserve ----------------------------------------------

    @Test
    fun `a non gold or elixir row blocks`() {
        val planned = candidate()
        val dark = planned.copy(currency = "dark")

        val decision = authorize(
            request(candidate = dark, report = report(dark), plan = planFor(planned))
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "resource is gold or elixir" })
        assertTrue(decision.failedChecks.any { it.name == "resource matches queue" })
    }

    @Test
    fun `a stale balance blocks`() {
        val row = candidate()

        val decision = authorize(
            request(candidate = row, report = report(row, goldStale = true))
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "live balance" })
    }

    @Test
    fun `an unreadable balance blocks`() {
        val row = candidate()

        val decision = authorize(
            request(candidate = row, report = report(row, gold = null))
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "live balance" })
    }

    @Test
    fun `breaking the reserve blocks`() {
        val row = candidate(price = 4_000_000)

        val decision = authorize(
            request(candidate = row, report = report(row, gold = 4_000_000))
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "reserve" })
    }

    @Test
    fun `cumulative session spend cannot break the configured reserve`() {
        val ledger = UpgradeSessionSpendLedger("live-session-1")
        val limits = WallTriggerConfig(
            goldThreshold = 5_000_000,
            elixirThreshold = 5_000_000,
            goldReserve = 2_000_000,
            elixirReserve = 2_000_000,
        )
        val first = authorize(
            request(
                report = report(candidate(), gold = 8_000_000),
                sessionSpend = ledger,
                upgradeEventId = "session-event-1",
                reserves = limits,
            ),
        )
        assertAllowed(first)

        assertTrue(ledger.commit("session-event-1", "gold", 4_000_000))

        val second = authorize(
            request(
                report = report(candidate(), gold = 8_000_000),
                sessionSpend = ledger,
                upgradeEventId = "session-event-2",
                reserves = limits,
            ),
        )

        assertFalse(second.allowed)
        assertTrue(second.failedChecks.any { it.name == "reserve" })
        assertTrue(
            second.failedChecks.any {
                it.name == "reserve" && it.detail.contains("cumulative session spend 4000000")
            },
        )
    }

    @Test
    fun `a replayed session spend event cannot authorize or commit twice`() {
        val ledger = UpgradeSessionSpendLedger("live-session-1")
        assertTrue(ledger.commit("session-event-1", "gold", 4_000_000))

        val decision = authorize(
            request(sessionSpend = ledger, upgradeEventId = "session-event-1"),
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "upgrade event not already spent" })
        assertFalse(ledger.commit("session-event-1", "gold", 4_000_000))
        assertFalse(ledger.commit("session-event-1", "gold", 4_100_000))
    }

    @Test
    fun `a new session ledger with mismatched older evidence still refuses authorization`() {
        val firstLedger = UpgradeSessionSpendLedger("live-session-1")
        assertTrue(firstLedger.commit("session-event-1", "gold", 4_000_000))

        val resetLedger = UpgradeSessionSpendLedger("live-session-2")
        val decision = authorize(
            request(
                sessionSpend = resetLedger,
                upgradeEventId = "session-event-1",
                evidenceSessionId = "live-session-2",
            ),
        )

        // A rebuilt ledger cannot launder a report/plan still bound to the old
        // session: session binding must fail before any spend is considered.
        assertFalse(decision.allowed)
        assertTrue(
            decision.failedChecks.any {
                it.name == "live scan session binding" ||
                    it.name == "live scan report session binding"
            },
        )
    }

    @Test
    fun `a session ledger reset permits a fresh session with the same event id`() {
        val ledger = UpgradeSessionSpendLedger("live-session-1")
        assertTrue(ledger.commit("session-event-1", "gold", 4_000_000))
        ledger.reset()
        assertNull(ledger.spentFor("session-event-1"))

        val decision = authorize(
            request(
                candidate = candidate(price = 2_000_000, count = 298),
                report = report(candidate(price = 2_000_000, count = 298)),
                plan = planFor(candidate(price = 2_000_000, count = 298)),
                sessionSpend = ledger,
                upgradeEventId = "session-event-1",
            ),
        )

        assertAllowed(decision)
        assertTrue(ledger.commit("session-event-1", "gold", 2_000_000))
    }

    @Test
    fun `a visually identical wall at another list position cannot authorize`() {
        val selected = candidate(id = "wall:wallx298:L13:C298:P4000000:gold:I0", listIndex = 0)
        val duplicate = candidate(id = "wall:wallx298:L13:C298:P4000000:gold:I1", listIndex = 1)

        val decision = authorize(
            request(
                candidate = duplicate,
                report = report(duplicate),
                plan = planFor(selected),
            ),
        )

        assertFalse(decision.allowed)
        assertTrue(
            decision.failedChecks.any {
                it.name == "row is the selected row on the frame" ||
                    it.name == "candidate is the planned source row"
            },
        )
    }

    @Test
    fun `an unreadable wall count cannot authorize an otherwise identified row`() {
        val unknownCount = candidate(count = null, title = "Wall x ?")

        val decision = authorize(
            request(
                candidate = unknownCount,
                report = report(unknownCount),
                plan = planFor(unknownCount),
            ),
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "candidate is the planned source row" })
    }

    @Test
    fun `allow wall tapping disabled blocks the dry run exactly like the live request`() {
        val decision = authorize(request(tappingEnabled = false))
        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "wall tapping allowed" })

        val dryRun = AutoWallsPlannedDryRun.decide(request(tappingEnabled = false))
        assertFalse(dryRun.wouldUpgrade)
        assertTrue(dryRun.text.contains("Allow Wall Tapping is disabled"))
    }

    @Test
    fun `a balance under the threshold blocks`() {
        val row = candidate(price = 4_000_000)

        val decision = authorize(
            request(candidate = row, report = report(row, gold = 4_000_000))
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "threshold" })
        assertEquals("threshold", decision.failedChecks.first().name)
    }

    // --- builder and offer safety -------------------------------------------------

    @Test
    fun `an unconfirmed builder blocks`() {
        val decision = authorize(request(buildersConfirmed = false))

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "builder confirmed" })
    }

    @Test
    fun `a Goblin-builder offer blocks`() {
        val row = candidate()

        val decision = authorize(
            request(candidate = row, report = report(row, goblin = true))
        )

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "no Goblin-builder offer" })
    }

    // --- dry-run wrapper ----------------------------------------------------------

    @Test
    fun `the dry run reports the authorized action without tapping`() {
        val dry = AutoWallsPlannedDryRun.decide(request())

        assertTrue(dry.wouldUpgrade)
        assertTrue(dry.text, dry.text.contains("dry run"))
        assertTrue(dry.text, dry.text.contains("tap suppressed"))
        assertTrue(dry.text, dry.text.contains("level 13 → 14"))
    }

    @Test
    fun `the dry run reports the first blocked check`() {
        val dry = AutoWallsPlannedDryRun.decide(request(buildersConfirmed = false))

        assertFalse(dry.wouldUpgrade)
        assertTrue(dry.text, dry.text.startsWith("blocked:"))
        assertTrue(dry.text, dry.text.contains("builder confirmed"))
    }

    @Test
    fun `the authorization summary is one honest line`() {
        val allowed = AutoWallsPlannedDryRun.summary(authorize(request()))
        assertTrue(allowed, allowed.startsWith("authorized"))

        val refused = AutoWallsPlannedDryRun.summary(
            authorize(request(buildersConfirmed = false))
        )
        assertTrue(refused, refused.contains("refused: builder confirmed"))
    }
}
