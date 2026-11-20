package com.clahbot.walls

import com.clahbot.game.GameState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Run-now state table (Round 3.5 Next Update).
 *
 * Run now decides whether the Build menu is already open, may tap the hammer
 * once on the village, waits a bounded time for the panel and never guesses on
 * an ambiguous screen. These are the pure rules; [AutoWallsScannerTest] drives
 * the same rules through captures and a fake device.
 */
class WallRunNowTest {

    private fun openMenu(
        header: Boolean = true,
        enabled: Boolean = true,
        detail: String = "",
        confidence: Float = 0.9f,
        evidence: WallMenu.Evidence = WallMenu.Evidence(headerText = header, wallTitles = 3),
    ) = WallMenu.State(
        headerDetected = header,
        scanEnabled = enabled,
        headerDetail = detail,
        evidence = evidence,
        menuConfidence = confidence,
    )

    private val closedMenu = WallMenu.State(headerDetected = false, scanEnabled = false)

    // ---- entry -------------------------------------------------------------

    @Test
    fun `a confident village frame opens the Build menu`() {
        assertEquals(
            WallRunNow.Entry.OpenMenu,
            WallRunNow.entry(closedMenu, GameState.HOME, 0.9f)
        )
    }

    @Test
    fun `a weak HOME verdict never taps Build while the panel is visible`() {
        // The engine can score a wall-only viewport as HOME-ish; the panel's
        // own structural evidence wins and no second tap may be sent.
        assertEquals(
            WallRunNow.Entry.AlreadyOpen,
            WallRunNow.entry(openMenu(header = false), GameState.HOME, 0.2f)
        )
    }

    @Test
    fun `the engine panel verdict is structural evidence even without an OCR read`() {
        assertEquals(
            WallRunNow.Entry.AlreadyOpen,
            WallRunNow.entry(closedMenu, GameState.UPGRADE_PANEL, 0.9f)
        )
    }

    @Test
    fun `an unknown screen aborts instead of tapping`() {
        val entry = WallRunNow.entry(closedMenu, GameState.UNKNOWN, 0.1f)
        assertTrue(entry is WallRunNow.Entry.Abort)
        assertTrue(
            (entry as WallRunNow.Entry.Abort).reason.contains("screen state unknown")
        )
    }

    @Test
    fun `a popup aborts instead of tapping through it`() {
        val entry = WallRunNow.entry(closedMenu, GameState.POPUP, 0.9f)
        assertTrue(entry is WallRunNow.Entry.Abort)
        assertTrue((entry as WallRunNow.Entry.Abort).reason.contains("popup"))
    }

    @Test
    fun `a non-Clash foreground aborts without a gesture`() {
        val entry = WallRunNow.entry(closedMenu, GameState.NOT_CLASH, 0.9f)
        assertTrue(entry is WallRunNow.Entry.Abort)
        assertTrue((entry as WallRunNow.Entry.Abort).reason.contains("not on screen"))
    }

    // ---- waiting for the menu ---------------------------------------------

    @Test
    fun `a structurally confirmed panel is ready without a caption read`() {
        val decision = WallRunNow.afterOpeningCapture(
            menu = openMenu(
                header = false,
                detail = "menu visually confirmed by structure",
                evidence = WallMenu.Evidence(wallTitles = 3, rowCards = 2),
            ),
            state = GameState.HOME,
            confidence = 0.3f,
            popup = false,
            elapsedMs = 100L,
            attempts = 1,
        )
        assertTrue(decision is WallRunNow.Opening.Ready)
        assertTrue(
            (decision as WallRunNow.Opening.Ready).reason.contains("menu visually confirmed")
        )
    }

    @Test
    fun `a delayed opening keeps waiting and then becomes ready`() {
        val waiting = WallRunNow.afterOpeningCapture(
            closedMenu, GameState.HOME, 0.9f, false, elapsedMs = 700L, attempts = 1
        )
        assertEquals(WallRunNow.Opening.Wait, waiting)

        val ready = WallRunNow.afterOpeningCapture(
            openMenu(), GameState.UPGRADE_PANEL, 0.9f, false, elapsedMs = 1_400L, attempts = 2
        )
        assertTrue(ready is WallRunNow.Opening.Ready)
    }

    @Test
    fun `a popup after the Build tap aborts immediately`() {
        val decision = WallRunNow.afterOpeningCapture(
            closedMenu, GameState.POPUP, 0.9f, popup = true, elapsedMs = 700L, attempts = 1
        )
        assertTrue(decision is WallRunNow.Opening.Abort)
        assertTrue(
            (decision as WallRunNow.Opening.Abort).reason.contains("popup opened instead")
        )
    }

    @Test
    fun `a confidently different screen after the tap aborts`() {
        val decision = WallRunNow.afterOpeningCapture(
            closedMenu, GameState.BATTLE, 0.95f, popup = false, elapsedMs = 700L, attempts = 1
        )
        assertTrue(decision is WallRunNow.Opening.Abort)
        assertTrue(
            (decision as WallRunNow.Opening.Abort).reason.contains("screen became BATTLE")
        )
    }

    @Test
    fun `the bounded wait ends after the capture cap`() {
        val decision = WallRunNow.afterOpeningCapture(
            closedMenu,
            GameState.UNKNOWN,
            0.1f,
            popup = false,
            elapsedMs = WallRunNow.MENU_TIMEOUT_MS + 1,
            attempts = WallRunNow.MENU_ATTEMPTS,
        )
        assertTrue(decision is WallRunNow.Opening.Abort)
        assertTrue(
            (decision as WallRunNow.Opening.Abort).reason.contains("did not open within")
        )
    }

    // ---- completion --------------------------------------------------------

    @Test
    fun `a proven bottom with detected rows completes the run`() {
        assertEquals(
            RunNowPhase.COMPLETE,
            WallRunNow.finalPhase(
                rowsDetected = true,
                bottomReached = true,
                traversalDemonstrated = true,
                aborted = false
            )
        )
    }

    @Test
    fun `an empty list that never moved is not a completed scan`() {
        assertEquals(
            RunNowPhase.ABORTED,
            WallRunNow.finalPhase(
                rowsDetected = false,
                bottomReached = false,
                traversalDemonstrated = false,
                aborted = false
            )
        )
    }

    @Test
    fun `a traversal with no readable rows is complete only once the bottom is proven`() {
        assertEquals(
            RunNowPhase.COMPLETE,
            WallRunNow.finalPhase(
                rowsDetected = false,
                bottomReached = true,
                traversalDemonstrated = true,
                aborted = false
            )
        )
        assertEquals(
            RunNowPhase.ABORTED,
            WallRunNow.finalPhase(
                rowsDetected = false,
                bottomReached = false,
                traversalDemonstrated = true,
                aborted = false
            )
        )
    }

    @Test
    fun `every phase has a non-empty label`() {
        RunNowPhase.entries.forEach { assertTrue(it.name, it.label().isNotBlank()) }
    }
}
