package com.clahbot.walls

import com.clahbot.game.WallScreenPhase

/**
 * Pure classifier for [WallScreenPhase] (Round 3.4 Stage A).
 *
 * It knows nothing about devices, bitmaps or gestures: it maps the evidence a
 * capture already produced — header presence, wall-row count, OCR line count,
 * whether the screen state changed since the last capture and whether the
 * previous capture was anchored on the list — onto exactly one phase. Every
 * rule is listed in evaluation order below; the first match wins.
 *
 * The phases stay decoupled from the safety decisions: the scanner still owns
 * when to stop. The classifier only names what is on screen so scan notes and
 * logs stop guessing between "the screen changed", "the header did not read"
 * and "there are no walls".
 */
object WallScreenPhases {

    /**
     * Classifies one capture. Rule order matters and is deliberate:
     *
     * 1. A screen-state change that also removed the header is a genuine
     *    transition — this outranks the anchored rule below so a real
     *    navigation is never downgraded to "unreadable list".
     * 2. A previously anchored screen that lost its header without any state
     *    change is an OCR miss, not a navigation.
     * 3. Header detected plus at least one wall row is the working state.
     * 4. Header detected with no wall row is the ordinary menu viewport
     *    (suggested upgrades) — never an empty list.
     * 5. Zero OCR lines means nothing at all was readable.
     * 6. Anything else is text the pipeline could not anchor.
     */
    fun classify(
        scanEnabled: Boolean,
        wallRowCount: Int,
        ocrLineCount: Int,
        changedSinceLastCapture: Boolean,
        previouslyAnchored: Boolean
    ): WallScreenPhase = when {
        changedSinceLastCapture && !scanEnabled -> WallScreenPhase.TRANSITIONING
        previouslyAnchored && !scanEnabled -> WallScreenPhase.WALL_LIST_UNREADABLE
        scanEnabled && wallRowCount > 0 -> WallScreenPhase.WALL_LIST_VISIBLE
        scanEnabled -> WallScreenPhase.BUILDINGS_HEROES_MENU
        ocrLineCount == 0 -> WallScreenPhase.WALL_LIST_NOT_VISIBLE
        else -> WallScreenPhase.WALL_LIST_UNREADABLE
    }

    /**
     * The phase at the END of a scan, summarised from the whole traversal.
     *
     * [WallScreenPhase.WALL_LIST_EMPTY] requires all four: the header was
     * seen, the scan provably reached the bottom, zero rows were found, and the
     * traversal demonstrated movement. An empty list is never inferred from
     * the menu header alone, nor from a traversal that never moved.
     */
    fun afterScan(
        headerSeen: Boolean,
        rowsFound: Boolean,
        bottomReached: Boolean,
        /**
         * True when the traversal actually demonstrated movement. A scan that
         * never moved the list cannot honestly report "a readable empty list":
         * it may simply have failed to scroll. Such a scan stays in the menu
         * phase, and the scan note says the bottom is unverified.
         */
        traversalDemonstrated: Boolean = true
    ): WallScreenPhase = when {
        rowsFound -> WallScreenPhase.WALL_LIST_VISIBLE
        headerSeen && bottomReached && traversalDemonstrated -> WallScreenPhase.WALL_LIST_EMPTY
        headerSeen && bottomReached -> WallScreenPhase.BUILDINGS_HEROES_MENU
        headerSeen -> WallScreenPhase.WALL_LIST_NOT_VISIBLE
        else -> WallScreenPhase.WALL_LIST_UNREADABLE
    }

    /**
     * Phases on which the scanner may keep scanning: the list is anchored,
     * either by its header or by a wall row. Everything else ends the scan.
     */
    private val ANCHORED_PHASES = setOf(
        WallScreenPhase.BUILDINGS_HEROES_MENU,
        WallScreenPhase.WALL_LIST_VISIBLE,
        WallScreenPhase.WALL_LIST_EMPTY
    )

    fun isAnchored(phase: WallScreenPhase): Boolean = phase in ANCHORED_PHASES
}
