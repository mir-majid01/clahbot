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
    ) = WallCandidate(
        id = id,
        level = level,
        price = price,
        currency = currency,
        listIndex = 0,
        confidence = confidence,
        count = count,
        title = "Wall x ${count ?: "?"}",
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
    )

    private fun planFor(row: WallCandidate, scanId: Long = 7L): WallQueuePlan =
        WallPriorityQueue.plan(
            village = th13,
            progress = WallProgress(),
            scanRows = listOf(row),
            selection = WallSelectionConfig(),
            scanId = scanId,
        )

    private fun verified() = ProfileVerification(
        activeTag = "#QP2YG0JRJ",
        state = ProfileVerification.State.VERIFIED_OCR,
        observedTag = "#QP2YG0JRJ",
    )

    private fun request(
        candidate: WallCandidate = candidate(),
        report: AutoWallsScanReport = report(candidate),
        plan: WallQueuePlan = planFor(candidate),
        verification: ProfileVerification = verified(),
        sessionProfileTag: String? = "#QP2YG0JRJ",
        buildersConfirmed: Boolean = true,
        reserves: WallTriggerConfig = WallTriggerConfig(
            goldThreshold = 5_000_000,
            elixirThreshold = 5_000_000,
            goldReserve = 1_000_000,
            elixirReserve = 1_000_000,
        ),
    ) = UpgradeAuthorizationRequest(
        report = report,
        candidate = candidate,
        plan = plan,
        verification = verification,
        sessionProfileTag = sessionProfileTag,
        buildersConfirmed = buildersConfirmed,
        reserves = reserves,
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
    fun `a mismatched tag blocks`() {
        val mismatch = ProfileVerification(
            activeTag = "#QP2YG0JRJ",
            state = ProfileVerification.State.MISMATCH,
            observedTag = "#LGU09RPC9",
        )

        val decision = authorize(request(verification = mismatch))

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "profile verified" })
    }

    @Test
    fun `an unverified profile blocks`() {
        val none = ProfileVerification(
            activeTag = "#QP2YG0JRJ",
            state = ProfileVerification.State.NONE,
        )

        val decision = authorize(request(verification = none))

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "profile verified" })
    }

    @Test
    fun `a silently changed active profile blocks`() {
        val other = ProfileVerification(
            activeTag = "#LGU09RPC9",
            state = ProfileVerification.State.VERIFIED_OCR,
            observedTag = "#LGU09RPC9",
        )

        val decision = authorize(request(verification = other))

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "profile matches plan" })
    }

    @Test
    fun `a session tag that differs from the plan blocks`() {
        val decision = authorize(request(sessionProfileTag = "#LGU09RPC9"))

        assertFalse(decision.allowed)
        assertTrue(decision.failedChecks.any { it.name == "session tag matches plan" })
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
