package com.clahbot.walls

import com.clahbot.game.GameState
import com.clahbot.game.ScreenObservation
import com.clahbot.ocr.OcrBox
import com.clahbot.ocr.OcrLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 3.5 conflict C5: one decision function for "the Buildings & Heroes
 * menu is considered open". WallMenu stays the row/header source for
 * scanning; the engine's full-frame panel anchors may also declare the menu
 * open, and a disagreement must be visible in the decision's detail.
 */
class WallMenuDecisionTest {

    private fun line(text: String, left: Int, top: Int, right: Int, bottom: Int) =
        OcrLine(text, OcrBox(left, top, right, bottom), emptyList())

    private fun panelObservation(confidence: Float = 0.9f) = ScreenObservation(
        state = GameState.UPGRADE_PANEL,
        confidence = confidence
    )

    private fun homeObservation() = ScreenObservation(
        state = GameState.HOME,
        confidence = 0.9f
    )

    @Test
    fun `C5 the header reader accepting decides with its detail`() {
        val lines = listOf(
            line("Buildings", 300, 100, 620, 140),
            line("Heroes", 640, 100, 800, 140)
        )
        val menu = WallMenu.inspect(lines, 2400)
        val decision = WallMenuDecision.decide(homeObservation(), menu)

        assertTrue(decision.menuOpen)
        assertEquals(WallMenuDecision.SOURCE_WALL_MENU, decision.source)
        assertTrue(decision.detail.contains("header read at y="))
    }

    @Test
    fun `C5 the engine's panel anchors can open the menu when the header is missed`() {
        // Device evidence: the header OCR'd as "Buildigs HeROes" (missed)
        // while the engine's panel anchors (e.g. "Upgrade More", "filtered")
        // saw the panel. No header and no wall title here, so WallMenu
        // refuses — navigation must still consider the menu open, decided by
        // the engine, with the disagreement named.
        val lines = listOf(line("Upgrade More", 200, 300, 500, 340))
        val menu = WallMenu.inspect(lines, 2400)
        val decision = WallMenuDecision.decide(panelObservation(), menu)

        assertTrue(
            "an engine UPGRADE_PANEL verdict opens the menu: $decision",
            decision.menuOpen
        )
        assertEquals(WallMenuDecision.SOURCE_ENGINE_PANEL, decision.source)
        assertTrue(
            "the disagreement must be in the detail: $decision",
            decision.detail.contains("header reader did not")
        )
    }

    @Test
    fun `C5 the wall-title fallback decides as the wall-menu source`() {
        // A strict `Wall x N` title anchors WallMenu even without a header;
        // that is the row/header source deciding, not the engine.
        val lines = listOf(line("Wall x 300", 200, 300, 500, 340))
        val menu = WallMenu.inspect(lines, 2400)
        val decision = WallMenuDecision.decide(null, menu)

        assertTrue(decision.menuOpen)
        assertEquals(WallMenuDecision.SOURCE_WALL_MENU, decision.source)
        assertTrue(
            decision.detail.contains("menu visually confirmed by structure")
        )
    }

    @Test
    fun `C5 both classifiers refusing keep the menu closed`() {
        val lines = listOf(line("Suggested upgrades", 200, 300, 600, 340))
        val menu = WallMenu.inspect(lines, 2400)
        val decision = WallMenuDecision.decide(homeObservation(), menu)

        assertFalse(decision.menuOpen)
        assertEquals(WallMenuDecision.SOURCE_WALL_MENU, decision.source)
        assertTrue(
            "the refusal reason travels with the decision: $decision",
            decision.detail.contains("list not detected")
        )
    }

    @Test
    fun `C5 no engine observation changes nothing`() {
        val lines = listOf(
            line("Buildings", 300, 100, 620, 140),
            line("Heroes", 640, 100, 800, 140)
        )
        val menu = WallMenu.inspect(lines, 2400)
        val decision = WallMenuDecision.decide(null, menu)

        assertTrue(decision.menuOpen)
        assertEquals(WallMenuDecision.SOURCE_WALL_MENU, decision.source)
    }
}
