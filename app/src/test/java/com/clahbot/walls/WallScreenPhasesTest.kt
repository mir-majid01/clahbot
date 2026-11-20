package com.clahbot.walls

import com.clahbot.game.WallScreenPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The six-state screen-phase classifier (Round 3.4 Stage A). Every test feeds
 * the same evidence tuple the scanner produces per capture, so the rule order
 * in [WallScreenPhases.classify] is pinned: a genuine transition outranks the
 * anchored-header-miss rule, and an empty list is only ever the final verdict
 * of a proven traversal, never the menu header alone.
 */
class WallScreenPhasesTest {

    // ---- Buildings & Heroes evidence ---------------------------------------

    @Test
    fun `buildings and heroes with wall rows is wall list visible`() {
        val phase = WallScreenPhases.classify(
            scanEnabled = true,
            wallRowCount = 5,
            ocrLineCount = 12,
            changedSinceLastCapture = false,
            previouslyAnchored = true
        )
        assertEquals(WallScreenPhase.WALL_LIST_VISIBLE, phase)
    }

    @Test
    fun `buildings and heroes without wall rows is the menu, not an empty list`() {
        // The ordinary top of the list: the header read fine but the viewport
        // shows only suggested upgrades.
        val phase = WallScreenPhases.classify(
            scanEnabled = true,
            wallRowCount = 0,
            ocrLineCount = 8,
            changedSinceLastCapture = false,
            previouslyAnchored = true
        )
        assertEquals(WallScreenPhase.BUILDINGS_HEROES_MENU, phase)
        assertNotEquals(WallScreenPhase.WALL_LIST_EMPTY, phase)
    }

    @Test
    fun `a capture with no readable text at all is wall list not visible`() {
        val phase = WallScreenPhases.classify(
            scanEnabled = false,
            wallRowCount = 0,
            ocrLineCount = 0,
            changedSinceLastCapture = false,
            previouslyAnchored = false
        )
        assertEquals(WallScreenPhase.WALL_LIST_NOT_VISIBLE, phase)
    }

    @Test
    fun `text without anchors on an unanchored frame is wall list unreadable`() {
        // Insufficient list evidence: lines exist, but neither the header nor
        // a wall row can be recognised and nothing was anchored before.
        val phase = WallScreenPhases.classify(
            scanEnabled = false,
            wallRowCount = 0,
            ocrLineCount = 6,
            changedSinceLastCapture = false,
            previouslyAnchored = false
        )
        assertEquals(WallScreenPhase.WALL_LIST_UNREADABLE, phase)
    }

    // ---- transition vs header miss -----------------------------------------

    @Test
    fun `a genuine screen transition outranks the anchored header miss`() {
        // The screen state changed and the header is gone: that is a real
        // navigation, even though the previous capture was anchored.
        val phase = WallScreenPhases.classify(
            scanEnabled = false,
            wallRowCount = 0,
            ocrLineCount = 3,
            changedSinceLastCapture = true,
            previouslyAnchored = true
        )
        assertEquals(WallScreenPhase.TRANSITIONING, phase)
    }

    @Test
    fun `a header miss before any scroll on an anchored screen is unreadable not a transition`() {
        // Same screen, no state change, header simply did not read: an OCR
        // miss, never described as "the screen changed".
        val phase = WallScreenPhases.classify(
            scanEnabled = false,
            wallRowCount = 0,
            ocrLineCount = 3,
            changedSinceLastCapture = false,
            previouslyAnchored = true
        )
        assertEquals(WallScreenPhase.WALL_LIST_UNREADABLE, phase)
        assertNotEquals(WallScreenPhase.TRANSITIONING, phase)
    }

    // ---- empty is only a traversal verdict ---------------------------------

    @Test
    fun `no empty list state is inferred from the menu header alone`() {
        val headerOnly = WallScreenPhases.classify(
            scanEnabled = true,
            wallRowCount = 0,
            ocrLineCount = 4,
            changedSinceLastCapture = false,
            previouslyAnchored = true
        )
        assertEquals(WallScreenPhase.BUILDINGS_HEROES_MENU, headerOnly)

        val noText = WallScreenPhases.classify(
            scanEnabled = false,
            wallRowCount = 0,
            ocrLineCount = 0,
            changedSinceLastCapture = false,
            previouslyAnchored = true
        )
        // Even a blank capture with a prior anchor is "unreadable", not "empty".
        assertEquals(WallScreenPhase.WALL_LIST_UNREADABLE, noText)

        // And the traversal summary needs a proven bottom, not just a header.
        assertNotEquals(
            WallScreenPhase.WALL_LIST_EMPTY,
            WallScreenPhases.afterScan(headerSeen = true, rowsFound = false, bottomReached = false)
        )
    }

    @Test
    fun `wall list empty requires header seen, bottom reached and zero rows`() {
        assertEquals(
            WallScreenPhase.WALL_LIST_EMPTY,
            WallScreenPhases.afterScan(headerSeen = true, rowsFound = false, bottomReached = true)
        )
        // Rows found: the list was readable, whatever else happened.
        assertEquals(
            WallScreenPhase.WALL_LIST_VISIBLE,
            WallScreenPhases.afterScan(headerSeen = true, rowsFound = true, bottomReached = true)
        )
        // Header never seen: the scan cannot vouch for anything.
        assertEquals(
            WallScreenPhase.WALL_LIST_UNREADABLE,
            WallScreenPhases.afterScan(headerSeen = false, rowsFound = false, bottomReached = true)
        )
    }

    // ---- anchored set -------------------------------------------------------

    @Test
    fun `the anchored set is exactly menu, visible and empty`() {
        assertTrue(WallScreenPhases.isAnchored(WallScreenPhase.BUILDINGS_HEROES_MENU))
        assertTrue(WallScreenPhases.isAnchored(WallScreenPhase.WALL_LIST_VISIBLE))
        assertTrue(WallScreenPhases.isAnchored(WallScreenPhase.WALL_LIST_EMPTY))
        assertFalse(WallScreenPhases.isAnchored(WallScreenPhase.TRANSITIONING))
        assertFalse(WallScreenPhases.isAnchored(WallScreenPhase.WALL_LIST_NOT_VISIBLE))
        assertFalse(WallScreenPhases.isAnchored(WallScreenPhase.WALL_LIST_UNREADABLE))
    }
}
