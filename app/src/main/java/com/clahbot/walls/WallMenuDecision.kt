package com.clahbot.walls

import com.clahbot.game.GameState
import com.clahbot.game.ScreenObservation

/**
 * The ONE decision for "the Buildings & Heroes upgrade menu is considered
 * open", used by Round 3.5 menu navigation (open-menu checks, close actions
 * and the entry point for row scanning).
 *
 * Conflict C5: two classifiers can judge the same frame and disagree —
 * `GameScreenEngine.upgradePanelState` scores full-frame normalized text
 * (weight ≥ 0.50) while [WallMenu.inspect] reads the top-30% header band with
 * split-line and OCR-tolerant matching plus the `Wall x N` fallback. Both stay
 * in place (the engine classifies the whole screen; WallMenu remains the
 * row/header source for scanning — it is strictly more tolerant and matches
 * the device's OCR evidence, including the recorded "Buildigs HeROes" miss),
 * but navigation must not re-implement or re-weigh either. This hook combines
 * their verdicts, takes [WallMenu]'s when it accepts (it has the evidence
 * trail), and names the deciding source plus a diagnostic detail so a device
 * log can show exactly which classifier decided.
 */
object WallMenuDecision {

    /** [Decision.source] value when [WallMenu.inspect] detected the menu. */
    const val SOURCE_WALL_MENU = "wall-menu"

    /** [Decision.source] value when only the engine's panel anchors saw the menu. */
    const val SOURCE_ENGINE_PANEL = "engine-panel"

    data class Decision(
        val menuOpen: Boolean,
        /** Which classifier decided: [SOURCE_WALL_MENU] or [SOURCE_ENGINE_PANEL]. */
        val source: String,
        /** Diagnostic trail (header detail or the disagreement itself). */
        val detail: String
    )

    /**
     * @param observation the engine's classification of the same frame (null
     *   when the frame was never inspected by the engine)
     * @param wallMenu [WallMenu.inspect]'s verdict on the frame's OCR lines
     */
    fun decide(observation: ScreenObservation?, wallMenu: WallMenu.State): Decision {
        // WallMenu accepts on ANY strong evidence (caption, wall titles, row
        // cards, close control), not only on a readable caption: the Next
        // Update explicitly separates "OCR title unreadable" from "menu
        // genuinely closed". Its accept verdict is therefore the source, and a
        // wall-title-only anchor must not fall through to the engine.
        val headerSaysOpen = wallMenu.scanEnabled
        val engineSaysOpen = observation?.state == GameState.UPGRADE_PANEL
        return when {
            headerSaysOpen ->
                Decision(
                    menuOpen = true,
                    source = SOURCE_WALL_MENU,
                    detail = wallMenu.headerDetail
                )
            engineSaysOpen ->
                Decision(
                    menuOpen = true,
                    source = SOURCE_ENGINE_PANEL,
                    detail = "engine says UPGRADE_PANEL (confidence " +
                        "${observation!!.confidence}) but the header reader did not: " +
                        (wallMenu.reason ?: "[${wallMenu.headerDetail}]")
                )
            else ->
                Decision(
                    menuOpen = false,
                    source = SOURCE_WALL_MENU,
                    detail = wallMenu.reason ?: wallMenu.headerDetail
                )
        }
    }
}
