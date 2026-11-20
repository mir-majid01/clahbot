package com.clahbot.game

/**
 * What the wall scanner believes it is looking at, computed per capture from
 * cheap evidence (header presence, wall-row count, screen-state change)
 * instead of from one all-or-nothing header read.
 *
 * The phases exist to name failures honestly (Round 3.3): a header OCR miss on
 * a screen that never changed is not "the screen changed", and a real
 * transition must not be described as an unreadable list. The classification
 * is total — [com.clahbot.walls.WallScreenPhases.classify] returns a phase for
 * every evidence combination, so a scan note can always name its phase.
 */
enum class WallScreenPhase {
    /**
     * The screen state changed and the list header is gone: a genuine
     * transition (popup, building panel, navigation). The scan must stop and
     * never issue another gesture until the screen is re-verified.
     */
    TRANSITIONING,

    /** The list header is detected and at least one wall row is readable. */
    WALL_LIST_VISIBLE,

    /**
     * The list header is detected but the viewport shows no wall row. This is
     * the ordinary top-of-list state (suggested upgrades) — it is never
     * "empty": an empty list is only ever concluded from a proven traversal,
     * never from the menu header alone.
     */
    BUILDINGS_HEROES_MENU,

    /** No list evidence at all: the capture produced zero OCR lines. */
    WALL_LIST_NOT_VISIBLE,

    /**
     * Text exists but neither the header nor a wall row is recognisable, or a
     * previously anchored list lost its header without any screen change (an
     * OCR miss, not a navigation).
     */
    WALL_LIST_UNREADABLE,

    /**
     * Final state only, never a per-capture one: the header was seen, the list
     * provably reached its bottom, and not a single wall row was found in the
     * whole traversal.
     */
    WALL_LIST_EMPTY
}
