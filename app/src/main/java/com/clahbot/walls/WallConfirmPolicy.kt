package com.clahbot.walls

/**
 * Round 4.4 Stage 5: the single switch that decides whether the bot may
 * dispatch the FINAL game confirmation tap.
 *
 * The one-wall flow has two taps:
 *
 *  1. **the row selection** — it opens the wall's own panel. It spends nothing;
 *  2. **the game confirmation** — it spends the resource.
 *
 * The first tap is safe to automate once the user approved one exact wall:
 * the row is re-acquired by its full identity on a fresh frame, the price and
 * the currency are re-read from that same row, the affordability and the
 * builder are re-checked, and the runtime stops at the game's own dialog.
 *
 * The second tap is different: it is the spend. It may only be automated once
 * a physical device validation has proved BOTH of these:
 *
 *  - the row selection lands on the APPROVED wall (the "Wall (Level N)" label
 *    of the selected wall matches the approved row), and
 *  - the intermediate confirmation panel is detected reliably (the upgrade
 *    question, the cost and the currency are read from the game's own panel).
 *
 * Until that validation exists, the flag below stays **false**. The flow then
 * ends at the validated dialog: the row stays selected, the user sees the
 * exact wall and the exact cost, and the user performs the spend by hand.
 *
 * Turning it on is a one-line change with a real consequence: it is the only
 * place in the app where a tap spends resources without a second human tap.
 */
object WallConfirmPolicy {

    /**
     * May the runtime dispatch the final game confirmation tap?
     *
     * FALSE until a device validation report proves the row selection and the
     * intermediate panel. See the class comment for what has to be proven.
     */
    const val FINAL_CONFIRMATION_ENABLED: Boolean = false

    /** The reason shown when the flow stops at the validated dialog. */
    const val FINAL_CONFIRMATION_DISABLED_REASON: String =
        "the final confirmation tap is disabled until device validation proves the " +
            "row selection and the confirmation panel"
}
