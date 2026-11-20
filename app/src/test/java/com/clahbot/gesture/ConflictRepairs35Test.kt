package com.clahbot.gesture

import com.clahbot.game.GameState
import com.clahbot.game.ScreenBox
import com.clahbot.game.ScreenObservation
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Regression tests for the Round 3.5 conflict repairs that live at the
 * single dispatch point:
 *
 *  - C2: recovery releases only its own wall transaction (session-scoped
 *    [GestureAuthority.endWallTxn]).
 *  - C3: a RECOVERY tap is exempt from the Allow-Tapping-OFF rule while
 *    every other preflight check still applies.
 *  - C4: ATTACK_MACRO strokes are exempt from the forbidden-region check,
 *    still refused while a wall-list scan owns the screen (ScanGate), and
 *    still refused off a Clash screen.
 */
class ConflictRepairs35Test {

    private lateinit var authority: GestureAuthority

    @Before
    fun setUp() {
        authority = GestureAuthority()
        // Production default: the wall-tapping switch is OFF. These tests
        // prove the exemptions individually; the plain wall tap is the
        // blocked baseline.
    }

    @After
    fun tearDown() {
        ScanGate.end(1L)
    }

    private fun tapCommand(
        priority: GesturePriority,
        owner: String,
        box: ScreenBox = ScreenBox(100, 100, 200, 200),
        ownership: ScreenOwnership = ScreenOwnership.SHARED,
        sessionId: Long = 42L
    ) = GestureCommand(
        kind = GestureCommand.Kind.Tap(box),
        sessionId = sessionId,
        transactionId = 1L,
        frameHash = "",
        captureTimestampMillis = 0L,
        expiresAtMillis = System.currentTimeMillis() + 10_000,
        priority = priority,
        screenOwnership = ownership,
        cancelToken = CancelToken(),
        owner = owner,
        reason = "test"
    )

    private fun homeObservation(
        forbidden: List<ScreenBox> = emptyList()
    ) = ScreenObservation(
        state = GameState.HOME,
        confidence = 0.9f,
        forbidden = forbidden
    )

    // ---- C3: recovery taps are exempt from the wall-tapping switch ----

    @Test
    fun `C3 recovery tap passes the tapping gate while wall taps stay blocked`() = runBlocking {
        val recovery = tapCommand(GesturePriority.RECOVERY, "RecoveryWatchdog")
        assertEquals(
            PreflightResult.Allowed,
            authority.preflightCheck(recovery, homeObservation())
        )

        val wall = tapCommand(GesturePriority.WALL_UPGRADE, "RecoveryWatchdog")
        assertTrue(
            authority.preflightCheck(wall, homeObservation())
                is PreflightResult.Blocked
        )
    }

    @Test
    fun `C3 recovery tap is still refused while a scan owns the screen`() = runBlocking {
        ScanGate.begin(1L)
        try {
            val recovery = tapCommand(GesturePriority.RECOVERY, "RecoveryWatchdog")
            val result = authority.preflightCheck(recovery, homeObservation())
            assertTrue("scan gate must still refuse recovery taps", result is PreflightResult.Blocked)
        } finally {
            ScanGate.end(1L)
        }
    }

    @Test
    fun `C3 recovery tap is still refused off a Clash screen`() = runBlocking {
        val recovery = tapCommand(GesturePriority.RECOVERY, "RecoveryWatchdog")
        val result = authority.preflightCheck(
            recovery,
            ScreenObservation(state = GameState.NOT_CLASH, confidence = 0.9f)
        )
        assertTrue("off-Clash screens must still refuse recovery taps", result is PreflightResult.Blocked)
    }

    @Test
    fun `C3 recovery tap is still refused on a forbidden region`() = runBlocking {
        val recovery = tapCommand(
            GesturePriority.RECOVERY, "RecoveryWatchdog",
            box = ScreenBox(100, 100, 200, 200)
        )
        val result = authority.preflightCheck(
            recovery,
            homeObservation(forbidden = listOf(ScreenBox(150, 150, 250, 250, kind = "caption:gem")))
        )
        assertTrue(
            "recovery taps must respect forbidden regions",
            result is PreflightResult.Blocked
        )
    }

    // ---- C2: session-scoped wall transaction release ----

    @Test
    fun `C2 endWallTxn releases only its own session`() {
        val recoverySession = 777L
        val upgradeSession = 42L
        assertTrue(authority.startWallTxn(upgradeSession))
        // A foreign release must not free the upgrader's ownership.
        assertFalse(authority.endWallTxn(recoverySession))
        assertEquals(
            "the wall transaction must still be held",
            upgradeSession,
            authority.wallTxnSessionId()
        )
        // The owning session releases cleanly.
        assertTrue(authority.endWallTxn(upgradeSession))
        assertFalse("ownership must be free again", authority.isOwned())
    }

    @Test
    fun `C2 releasing a foreign session never frees ownership held by another`() {
        val upgradeSession = 42L
        val recoverySession = 777L
        assertTrue(authority.startWallTxn(recoverySession))
        assertFalse(authority.endWallTxn(upgradeSession))
        assertTrue(authority.endWallTxn(recoverySession))
        assertFalse(authority.isOwned())
    }

    // ---- C4: attack macro preflight semantics ----

    @Test
    fun `C4 attack stroke may overlap a forbidden region`() = runBlocking {
        val attack = GestureCommand(
            kind = GestureCommand.Kind.Tap(ScreenBox(150, 150, 250, 250)),
            sessionId = 999L,
            transactionId = 1L,
            frameHash = "",
            captureTimestampMillis = 0L,
            expiresAtMillis = System.currentTimeMillis() + 10_000,
            priority = GesturePriority.ATTACK_MACRO,
            screenOwnership = ScreenOwnership.SHARED,
            cancelToken = CancelToken(),
            owner = "MacroPlayer",
            reason = "macro-playback"
        )
        assertEquals(
            PreflightResult.Allowed,
            authority.preflightCheck(
                attack,
                homeObservation(forbidden = listOf(ScreenBox(140, 140, 260, 260, kind = "caption:endbattle")))
            )
        )
    }

    @Test
    fun `C4 wall tap overlapping the same forbidden region stays blocked`() = runBlocking {
        val wall = tapCommand(
            GesturePriority.WALL_UPGRADE, "AutoWallsRuntime",
            box = ScreenBox(150, 150, 250, 250)
        )
        assertTrue(
            authority.preflightCheck(
                wall,
                homeObservation(forbidden = listOf(ScreenBox(140, 140, 260, 260, kind = "caption:gem")))
            ) is PreflightResult.Blocked
        )
    }

    @Test
    fun `C4 attack stroke is refused while a scan owns the screen`() = runBlocking {
        ScanGate.begin(1L)
        try {
            val attack = tapCommand(GesturePriority.ATTACK_MACRO, "MacroPlayer")
            val result = authority.preflightCheck(attack, homeObservation())
            assertTrue(
                "a wall-list scan must refuse macro strokes",
                result is PreflightResult.Blocked
            )
        } finally {
            ScanGate.end(1L)
        }
    }

    @Test
    fun `C4 attack stroke is refused off a Clash screen`() = runBlocking {
        val attack = tapCommand(GesturePriority.ATTACK_MACRO, "MacroPlayer")
        val result = authority.preflightCheck(
            attack,
            ScreenObservation(state = GameState.UNKNOWN, confidence = 0.1f)
        )
        assertTrue("the Clash-screen check must still apply to macro strokes", result is PreflightResult.Blocked)
    }

    @Test
    fun `C4 attack strokes never claim wall-tapping ownership`() {
        assertFalse(
            "ATTACK_MACRO must not be classified as the wall pipeline",
            authority.isWallPipeline(tapCommand(GesturePriority.ATTACK_MACRO, "MacroPlayer"))
        )
    }

    @Test
    fun `C2 recovery priority is not classified as the wall pipeline either`() {
        assertFalse(
            authority.isWallPipeline(tapCommand(GesturePriority.RECOVERY, "RecoveryWatchdog"))
        )
    }
}
