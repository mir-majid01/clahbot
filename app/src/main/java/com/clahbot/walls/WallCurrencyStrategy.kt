package com.clahbot.walls

import java.util.Locale

/**
 * Round 4.4 Stage 6 — the currency preference of the Auto Walls planner.
 *
 * The existing "Pay with" filter ([WallSelectionConfig.currency]) says which
 * currencies MAY be used at all. The preference below says which one is spent
 * FIRST when both are eligible. The two are independent: a "Gold only" filter
 * with an "Elixir first" preference can still only pick gold, because elixir
 * rows never become eligible.
 *
 * This is an ORDERING preference only. It never says that a spend is allowed:
 * affordability is a separate fact ([WallAffordability]) and the approved run
 * re-checks it against a live, verified balance before the row is selected.
 */
enum class WallPreferredCurrency {
    /** Gold rows are ranked before elixir rows. */
    GOLD_FIRST,

    /** Elixir rows are ranked before gold rows. */
    ELIXIR_FIRST,

    /** No fixed order: the automatic choice decides (see [WallCurrencyStrategy]). */
    BOTH_AUTOMATIC;

    /** Short, human name for the panel and the log. */
    val label: String
        get() = when (this) {
            GOLD_FIRST -> "Gold first"
            ELIXIR_FIRST -> "Elixir first"
            BOTH_AUTOMATIC -> "Both (automatic)"
        }
}

/**
 * The outcome of the currency strategy: WHICH currency is preferred now and
 * WHY.
 *
 * [currency] is null when nothing could be decided (for example: the automatic
 * choice is on, but no balance was independently verified). It never means
 * "spend nothing" — it means "no currency is preferred over the other".
 */
data class WallCurrencyDecision(
    /** The preferred currency, or null when nothing could be decided. */
    val currency: WallCurrency?,
    /** Why that currency was chosen (or why none was). */
    val reason: String,
    /** True when the choice was made from a verified live balance. */
    val verified: Boolean,
) {
    /** Human name of the chosen currency. */
    val label: String
        get() = when (currency) {
            WallCurrency.GOLD -> "Gold"
            WallCurrency.ELIXIR -> "Elixir"
            WallCurrency.BOTH -> "Both"
            null -> "No preference"
        }
}

/**
 * Round 4.4 Stage 6 — decides which currency the planner spends first.
 *
 * Rules:
 *  - the fixed preference ("Gold first" / "Elixir first") is applied when the
 *    automatic choice is off;
 *  - when the automatic choice is ON it decides, and the fixed preference is
 *    only the fallback (the reason always names which rule decided, so the
 *    panel never hides that smart overrode the order);
 *  - the automatic choice compares what each currency can actually spend:
 *    `min(verified balance, storage capacity) - reserve`;
 *  - when the storage capacity is unknown the spendable amount falls back to
 *    `verified balance - reserve` and the reason says so;
 *  - only a balance that was read AND independently verified
 *    ([BalanceState.READABLE_AND_VERIFIED]) counts — a stale or single-sample
 *    reading is not money the planner may plan with;
 *  - when the automatic choice cannot be made the fixed preference decides,
 *    and when there is none the answer is "no preference" with the reason.
 *
 * The decision is an ordering preference only. It authorizes no spend: the
 * affordability check and the pre-tap re-check remain separate and fail
 * closed.
 *
 * Pure JVM: no device, no gesture, no Android call.
 */
object WallCurrencyStrategy {

    /**
     * What one currency can contribute after its reserve.
     *
     * [amount] is 0 when the balance is not verified — "nothing proven" is not
     * the same as "zero money", so [verified] carries the difference.
     */
    data class Spendable(
        val currency: WallCurrency,
        /** The amount that may be spent after the reserve. */
        val amount: Long,
        /** The verified balance, or null when it could not be verified. */
        val balance: Long?,
        /** The storage capacity, or null when it is unknown. */
        val capacity: Long?,
        /** The reserve that must remain. */
        val reserve: Long,
        /** True when the balance was read AND independently verified. */
        val verified: Boolean,
    ) {
        val capacityKnown: Boolean get() = capacity != null
    }

    /**
     * Decides the preferred currency.
     *
     * @param config the user's selection settings (preference + smart flag).
     * @param counters the live counter reading of this scan.
     * @param reserves the reserves that must remain after a spend.
     * @param goldCapacity the gold storage capacity, or null when unknown.
     * @param elixirCapacity the elixir storage capacity, or null when unknown.
     */
    fun decide(
        config: WallSelectionConfig,
        counters: WallCounters.Reading,
        reserves: WallTriggerConfig,
        goldCapacity: Long? = null,
        elixirCapacity: Long? = null,
    ): WallCurrencyDecision {
        val fixed = when (config.preferredCurrency) {
            WallPreferredCurrency.GOLD_FIRST -> WallCurrency.GOLD
            WallPreferredCurrency.ELIXIR_FIRST -> WallCurrency.ELIXIR
            WallPreferredCurrency.BOTH_AUTOMATIC -> null
        }
        if (!config.smartCurrency) {
            return WallCurrencyDecision(
                currency = fixed,
                reason = when (fixed) {
                    WallCurrency.GOLD -> "preference is Gold first"
                    WallCurrency.ELIXIR -> "preference is Elixir first"
                    else -> "no currency preference - gold and elixir are treated equally"
                },
                verified = false,
            )
        }

        val gold = spendable(
            currency = WallCurrency.GOLD,
            balance = counters.gold,
            state = counters.goldState(),
            capacity = goldCapacity,
            reserve = reserves.goldReserve,
        )
        val elixir = spendable(
            currency = WallCurrency.ELIXIR,
            balance = counters.elixir,
            state = counters.elixirState(),
            capacity = elixirCapacity,
            reserve = reserves.elixirReserve,
        )

        return when {
            gold.verified && elixir.verified -> {
                when {
                    gold.amount > elixir.amount -> WallCurrencyDecision(
                        currency = WallCurrency.GOLD,
                        reason = "smart: gold ${describe(gold)} beats elixir ${describe(elixir)}",
                        verified = true,
                    )
                    elixir.amount > gold.amount -> WallCurrencyDecision(
                        currency = WallCurrency.ELIXIR,
                        reason = "smart: elixir ${describe(elixir)} beats gold ${describe(gold)}",
                        verified = true,
                    )
                    fixed != null -> WallCurrencyDecision(
                        currency = fixed,
                        reason = "smart: gold ${describe(gold)} equals elixir ${describe(elixir)} - " +
                            "the preference decides",
                        verified = true,
                    )
                    else -> WallCurrencyDecision(
                        currency = null,
                        reason = "smart: gold ${describe(gold)} equals elixir ${describe(elixir)} - " +
                            "no automatic choice",
                        verified = true,
                    )
                }
            }
            gold.verified -> WallCurrencyDecision(
                currency = WallCurrency.GOLD,
                reason = "smart: gold ${describe(gold)}; elixir is not verified",
                verified = true,
            )
            elixir.verified -> WallCurrencyDecision(
                currency = WallCurrency.ELIXIR,
                reason = "smart: elixir ${describe(elixir)}; gold is not verified",
                verified = true,
            )
            fixed != null -> WallCurrencyDecision(
                currency = fixed,
                reason = "smart: no verified balance (${unverifiedReason(counters)}) - " +
                    "the preference decides",
                verified = false,
            )
            else -> WallCurrencyDecision(
                currency = null,
                reason = "smart: no verified balance (${unverifiedReason(counters)}) - " +
                    "no automatic choice",
                verified = false,
            )
        }
    }

    /**
     * The amount one currency may spend after its reserve.
     *
     * A balance that was not independently verified yields a spendable of 0
     * with [Spendable.verified] false: "nothing proven" never becomes "money
     * available".
     */
    fun spendable(
        currency: WallCurrency,
        balance: Long?,
        state: BalanceState,
        capacity: Long?,
        reserve: Long,
    ): Spendable {
        val safeReserve = reserve.coerceAtLeast(0L)
        if (balance == null || state != BalanceState.READABLE_AND_VERIFIED) {
            return Spendable(
                currency = currency,
                amount = 0L,
                balance = balance,
                capacity = capacity,
                reserve = safeReserve,
                verified = false,
            )
        }
        val usable = if (capacity != null) {
            minOf(balance, capacity.coerceAtLeast(0L))
        } else {
            balance
        }
        return Spendable(
            currency = currency,
            amount = (usable - safeReserve).coerceAtLeast(0L),
            balance = balance,
            capacity = capacity,
            reserve = safeReserve,
            verified = true,
        )
    }

    /** One readable clause about a spendable amount. */
    private fun describe(spendable: Spendable): String {
        val balance = format(spendable.balance)
        val reserve = format(spendable.reserve)
        return if (spendable.capacityKnown) {
            "${format(spendable.amount)} spendable (balance $balance, capacity " +
                "${format(spendable.capacity)}, reserve $reserve)"
        } else {
            "${format(spendable.amount)} spendable (balance $balance minus reserve $reserve; " +
                "storage capacity unknown)"
        }
    }

    /** Why no currency could be verified from this reading. */
    private fun unverifiedReason(counters: WallCounters.Reading): String {
        val gold = counters.goldState()
        val elixir = counters.elixirState()
        return when {
            gold == BalanceState.UNREADABLE && elixir == BalanceState.UNREADABLE ->
                "both counters are unreadable"
            gold == BalanceState.STALE || elixir == BalanceState.STALE ->
                "a counter is stale"
            else -> "a counter was read only once"
        }
    }

    private fun format(value: Long?): String =
        value?.let { String.format(Locale.US, "%,d", it) } ?: "not read"
}
