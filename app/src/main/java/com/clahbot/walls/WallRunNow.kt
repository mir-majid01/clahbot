package com.clahbot.walls

import com.clahbot.game.GameState

/**
 * The explicit Run-now state machine (Round 3.5 Next Update).
 *
 * Run now is no longer "scan whatever happens to be on screen": it decides
 * which state the screen is in, opens the Build menu itself when needed, waits
 * for the panel to be visually confirmed, scans it, verifies the bottom and
 * only then analyses. Every transition has a bounded wait and a recorded
 * reason, and an ambiguous screen aborts instead of guessing.
 *
 * The pure decisions live here so the whole table can be unit-tested without a
 * device; [AutoWallsScanner] only performs the captures and gestures.
 */
enum class RunNowPhase {
    HOME,
    OPENING_BUILD_MENU,
    BUILD_MENU_STABLE,
    /** The menu is open; scrolling it to find the Wall entry. */
    DISCOVERING_WALL_ROWS,
    /** The wall list (or the Wall navigation row) was positively identified. */
    WALL_LIST_CONFIRMED,
    SCANNING_LIST,
    VERIFYING_BOTTOM,
    ANALYSING_WALL_ROWS,
    COMPLETE,
    ABORTED;

    /** Short label for the floating panel's active-scan line. */
    fun label(): String = when (this) {
        HOME -> "checking the screen"
        OPENING_BUILD_MENU -> "opening Build menu"
        BUILD_MENU_STABLE -> "Build menu ready"
        DISCOVERING_WALL_ROWS -> "finding the Wall entry"
        WALL_LIST_CONFIRMED -> "wall list confirmed"
        SCANNING_LIST -> "scanning the wall list"
        VERIFYING_BOTTOM -> "verifying the list bottom"
        ANALYSING_WALL_ROWS -> "reading wall rows"
        COMPLETE -> "done"
        ABORTED -> "stopped"
    }
}

object WallRunNow {

    /**
     * How long the Build menu may take to appear before Run now gives up. The
     * opening animation is well under a second on the device; the margin covers
     * a slow frame, never an indefinite wait.
     */
    const val MENU_TIMEOUT_MS = 6_000L

    /** Pause between captures while waiting for the panel. */
    const val MENU_POLL_MS = 700L

    /** Hard cap on captures while waiting (an injected clock may not advance). */
    const val MENU_ATTEMPTS = 8

    /**
     * Confidence the engine needs before its HOME/POPUP verdict may steer the
     * run. Below this the screen is ambiguous and the run stops: tapping Build
     * on an unknown screen could open the wrong thing.
     */
    const val MIN_STATE_CONFIDENCE = 0.6f

    sealed class Entry {
        /** The panel is already open; scanning can start without a tap. */
        object AlreadyOpen : Entry()

        /** The village is on screen and the Build hammer may be tapped. */
        object OpenMenu : Entry()

        /** Nothing safe to do; [reason] is persisted as the scan note. */
        data class Abort(val reason: String) : Entry()
    }

    /**
     * Decides what Run now should do with the first captured frame.
     *
     * Visual/structural menu evidence always wins over the engine's state: a
     * weak HOME reading must never make the run tap Build while the panel is
     * already in front of it. Only when no panel evidence exists does the
     * engine's confidence decide between opening the menu and aborting.
     */
    fun entry(
        menu: WallMenu.State,
        state: GameState,
        confidence: Float,
        popup: Boolean = false,
    ): Entry {
        if (menu.scanEnabled) return Entry.AlreadyOpen
        if (popup || state == GameState.POPUP) {
            return Entry.Abort(
                "a popup is on screen; Run now will not tap through it " +
                    "(dismiss it and press Run now again)"
            )
        }
        if (confidence < MIN_STATE_CONFIDENCE) {
            return Entry.Abort(
                "screen state unknown (${state.name} at " +
                    "confidence ${format(confidence)}); Run now needs the village " +
                    "or the open Build menu before it taps anything"
            )
        }
        return when (state) {
            GameState.HOME -> Entry.OpenMenu
            // The engine only reports UPGRADE_PANEL with the Buildings & Heroes
            // caption, so it is safe structural evidence even when this frame's
            // own OCR missed the caption.
            GameState.UPGRADE_PANEL -> Entry.AlreadyOpen
            GameState.NOT_CLASH -> Entry.Abort(
                "Clash of Clans is not on screen; Run now did not tap anything"
            )
            GameState.POPUP -> Entry.Abort(
                "a popup is on screen; Run now will not tap through it"
            )
            else -> Entry.Abort(
                "screen is ${state.name}; Run now only starts on the village or " +
                    "the open Build menu"
            )
        }
    }

    sealed class Opening {
        /** The panel is confirmed; the frame that proved it is ready to scan. */
        data class Ready(val reason: String) : Opening()

        /** Still waiting; capture again after the poll pause. */
        object Wait : Opening()

        /** The bounded wait ended (or the screen turned into something else). */
        data class Abort(val reason: String) : Opening()
    }

    /**
     * Classifies one capture taken after the Build tap.
     *
     * @param elapsedMs time since the tap was dispatched.
     * @param attempts captures taken so far, 1-based.
     */
    fun afterOpeningCapture(
        menu: WallMenu.State,
        state: GameState,
        confidence: Float,
        popup: Boolean,
        elapsedMs: Long,
        attempts: Int,
    ): Opening {
        if (menu.scanEnabled) {
            return Opening.Ready(
                "menu visually confirmed (${menu.evidence.describe()}, " +
                    "confidence ${format(menu.menuConfidence)})"
            )
        }
        if (popup || state == GameState.POPUP) {
            return Opening.Abort(
                "a popup opened instead of the Build menu; Run now stopped without " +
                    "tapping it"
            )
        }
        // A confident, different screen after the tap is a real navigation
        // (battle, another app), not a slow menu. Stop before another gesture.
        if (confidence >= MIN_STATE_CONFIDENCE &&
            state != GameState.HOME &&
            state != GameState.UNKNOWN &&
            state != GameState.UPGRADE_PANEL) {
            return Opening.Abort(
                "screen became ${state.name} after tapping Build; stopped at " +
                    "attempt $attempts"
            )
        }
        if (attempts >= MENU_ATTEMPTS || elapsedMs >= MENU_TIMEOUT_MS) {
            return Opening.Abort(
                "Build menu did not open within ${MENU_TIMEOUT_MS}ms " +
                    "(${attempts} capture(s), last state ${state.name} at " +
                    "confidence ${format(confidence)}); ${menu.headerDetail}"
            )
        }
        return Opening.Wait
    }

    /**
     * Final phase for a finished list scan. A scan that did not demonstrate a
     * traversal and did not prove the bottom is INCOMPLETE — it is never
     * reported as a successful empty list.
     */
    fun finalPhase(
        rowsDetected: Boolean,
        bottomReached: Boolean,
        traversalDemonstrated: Boolean,
        aborted: Boolean,
    ): RunNowPhase = when {
        aborted -> RunNowPhase.ABORTED
        // Only a proven bottom is a completed traversal. An empty list that
        // never moved is unverified, not a success.
        bottomReached && (rowsDetected || traversalDemonstrated) -> RunNowPhase.COMPLETE
        else -> RunNowPhase.ABORTED
    }

    private fun format(value: Float): String =
        String.format(java.util.Locale.US, "%.2f", value.coerceIn(0f, 1f))
}
