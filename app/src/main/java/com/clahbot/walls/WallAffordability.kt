package com.clahbot.walls

import java.util.Locale

/**
 * Affordability is a SEPARATE question from detection and from planner
 * eligibility.
 *
 * The real device recording shows the panel claiming "would pick L17 gold
 * 5,000,000" while the live gold counter read 1,775,794. The row was detected
 * and the planner would choose it, but the account cannot pay for it. Those
 * three facts must stay distinct:
 *
 *  - **detected** — a wall upgrade row was read ([WallCandidate]);
 *  - **planner-selected** — it passes pay-with and minimum confidence
 *    ([WallSelection.rank]);
 *  - **affordable** — the live balance covers its displayed price (this file).
 *
 * An unreadable balance is `null` (unknown), never `0`, and never "affordable".
 */
object WallAffordability {

    data class Result(
        /** True when the known balance covers the price; null when not knowable. */
        val affordable: Boolean?,
        /** How many of this upgrade the known balance can pay for; null when unknown. */
        val units: Long?,
        /** One-line explanation for the panel and the log. */
        val reason: String,
    )

    /**
     * Evaluates one selected candidate against the live balances.
     *
     * @param candidate the planner-selected row, or null when nothing is
     *   eligible (then affordability is not a property of anything).
     * @param gold live gold counter, or null when it could not be read.
     * @param elixir live elixir counter, or null when it could not be read.
     */
    fun evaluate(candidate: WallCandidate?, gold: Long?, elixir: Long?): Result {
        if (candidate == null) {
            return Result(null, null, "no candidate selected")
        }
        if (candidate.price <= 0L) {
            return Result(null, null, "price unreadable - affordability unknown")
        }
        val currency = candidate.currency
        val balance = when (currency) {
            "gold" -> gold
            "elixir" -> elixir
            else -> null
        }
        if (balance == null) {
            val label = if (currency == "gold" || currency == "elixir") currency else "currency"
            return Result(
                null,
                null,
                "$label balance unreadable - affordability unknown, not assumed free"
            )
        }
        if (balance < 0L) {
            return Result(null, null, "negative balance read - affordability unknown")
        }
        val units = balance / candidate.price
        val affordable = balance >= candidate.price
        return Result(
            affordable = affordable,
            units = units,
            reason = if (affordable) {
                "needs ${price(candidate.price)} $currency, has ${price(balance)} - affordable"
            } else {
                "needs ${price(candidate.price)} $currency, has ${price(balance)} - " +
                    "not affordable (short ${price(candidate.price - balance)})"
            }
        )
    }

    /** Per-row affordability for the whole discovered list, for diagnostics. */
    fun evaluateRows(
        rows: List<WallCandidate>,
        gold: Long?,
        elixir: Long?,
    ): Map<String, Result> = rows.associate { row ->
        row.id to evaluate(row, gold, elixir)
    }

    private fun price(value: Long): String = String.format(Locale.US, "%,d", value)
}
