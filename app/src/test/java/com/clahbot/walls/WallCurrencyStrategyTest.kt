package com.clahbot.walls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 4.4 Stage 6 — the currency preference and the automatic currency
 * choice.
 *
 * The rules the tests pin down:
 *  - the fixed preference ("Gold first" / "Elixir first") is applied when the
 *    automatic choice is off;
 *  - the automatic choice compares `min(verified balance, storage capacity) -
 *    reserve`, and falls back to "balance minus reserve" when the capacity is
 *    unknown;
 *  - only an independently verified balance counts — a stale or single-sample
 *    reading is not money the planner may plan with;
 *  - the choice is an ORDERING preference only: it never authorizes a spend.
 */
class WallCurrencyStrategyTest {

    private val reserves = WallTriggerConfig(goldReserve = 1_000_000L, elixirReserve = 1_000_000L)

    private fun selection(
        preferred: WallPreferredCurrency = WallPreferredCurrency.BOTH_AUTOMATIC,
        smart: Boolean = false,
        currency: WallCurrency = WallCurrency.BOTH,
    ) = WallSelectionConfig(
        currency = currency,
        preferredCurrency = preferred,
        smartCurrency = smart,
    )

    /** A reading whose gold and elixir values were verified across two captures. */
    private fun verified(gold: Long? = null, elixir: Long? = null) = WallCounters.Reading(
        gold = gold,
        elixir = elixir,
        goldVerified = gold != null,
        elixirVerified = elixir != null,
    )

    // ---- the fixed preference ----------------------------------------------

    @Test
    fun `without the automatic choice the fixed preference decides`() {
        val gold = WallCurrencyStrategy.decide(
            config = selection(WallPreferredCurrency.GOLD_FIRST),
            counters = verified(gold = 1_000_000L, elixir = 9_000_000L),
            reserves = reserves,
        )
        assertEquals(WallCurrency.GOLD, gold.currency)
        assertFalse("a fixed preference is not a verified reading", gold.verified)
        assertTrue(gold.reason.contains("Gold first"))

        val elixir = WallCurrencyStrategy.decide(
            config = selection(WallPreferredCurrency.ELIXIR_FIRST),
            counters = verified(gold = 9_000_000L, elixir = 1_000_000L),
            reserves = reserves,
        )
        assertEquals(WallCurrency.ELIXIR, elixir.currency)
        assertTrue(elixir.reason.contains("Elixir first"))
    }

    @Test
    fun `automatic without a fixed preference leaves the currencies equal`() {
        val decision = WallCurrencyStrategy.decide(
            config = selection(WallPreferredCurrency.BOTH_AUTOMATIC, smart = false),
            counters = verified(gold = 5_000_000L, elixir = 5_000_000L),
            reserves = reserves,
        )
        assertNull("no fixed and no automatic choice means no preference", decision.currency)
        assertTrue(decision.reason.contains("no currency preference"))
    }

    // ---- the automatic choice ----------------------------------------------

    @Test
    fun `the automatic choice picks the currency with more room after the reserve`() {
        val decision = WallCurrencyStrategy.decide(
            config = selection(WallPreferredCurrency.BOTH_AUTOMATIC, smart = true),
            counters = verified(gold = 5_000_000L, elixir = 2_000_000L),
            reserves = reserves,
        )
        // Gold: 5M - 1M = 4M. Elixir: 2M - 1M = 1M.
        assertEquals(WallCurrency.GOLD, decision.currency)
        assertTrue(decision.verified)
        assertTrue(decision.reason.contains("4,000,000"))
        assertTrue(decision.reason.contains("1,000,000"))
    }

    @Test
    fun `an unknown storage capacity falls back to the balance minus the reserve`() {
        val decision = WallCurrencyStrategy.decide(
            config = selection(WallPreferredCurrency.BOTH_AUTOMATIC, smart = true),
            counters = verified(gold = 5_000_000L, elixir = 5_000_000L),
            reserves = reserves,
        )
        // Both spend 4M, so there is no automatic winner...
        assertNull(decision.currency)
        // ...and the reason says that the capacity was unknown.
        assertTrue(decision.reason.contains("capacity unknown"))
        assertTrue(decision.reason.contains("4,000,000"))
    }

    @Test
    fun `a known storage capacity caps what the balance may spend`() {
        val decision = WallCurrencyStrategy.decide(
            config = selection(WallPreferredCurrency.BOTH_AUTOMATIC, smart = true),
            counters = verified(gold = 9_000_000L, elixir = 2_000_000L),
            reserves = reserves,
            goldCapacity = 2_000_000L,
            elixirCapacity = 9_000_000L,
        )
        // Gold: min(9M, 2M) - 1M = 1M. Elixir: min(2M, 9M) - 1M = 1M.
        assertNull("both currencies have the same room", decision.currency)
        assertTrue(decision.reason.contains("capacity"))

        val goldWins = WallCurrencyStrategy.decide(
            config = selection(WallPreferredCurrency.BOTH_AUTOMATIC, smart = true),
            counters = verified(gold = 9_000_000L, elixir = 2_000_000L),
            reserves = reserves,
            goldCapacity = 6_000_000L,
            elixirCapacity = 9_000_000L,
        )
        // Gold: min(9M, 6M) - 1M = 5M beats elixir's 1M.
        assertEquals(WallCurrency.GOLD, goldWins.currency)
    }

    @Test
    fun `only the verified currency counts when the other one could not be read`() {
        val decision = WallCurrencyStrategy.decide(
            config = selection(WallPreferredCurrency.BOTH_AUTOMATIC, smart = true),
            counters = WallCounters.Reading(elixir = 3_000_000L, elixirVerified = true),
            reserves = reserves,
        )
        assertEquals(WallCurrency.ELIXIR, decision.currency)
        assertTrue(decision.verified)
        assertTrue(decision.reason.contains("gold is not verified"))
    }

    @Test
    fun `an unverified balance never becomes spendable money`() {
        // A single-sample reading (read once, never confirmed).
        val single = WallCounters.Reading(gold = 5_000_000L, elixir = 5_000_000L)
        val decision = WallCurrencyStrategy.decide(
            config = selection(WallPreferredCurrency.BOTH_AUTOMATIC, smart = true),
            counters = single,
            reserves = reserves,
        )
        assertNull("no verified balance means no automatic choice", decision.currency)
        assertFalse(decision.verified)
        assertTrue(decision.reason.contains("no verified balance"))
    }

    @Test
    fun `a stale balance never becomes spendable money`() {
        val stale = WallCounters.Reading(
            gold = 5_000_000L,
            goldStale = true,
            elixir = 5_000_000L,
            elixirStale = true,
        )
        val decision = WallCurrencyStrategy.decide(
            config = selection(WallPreferredCurrency.BOTH_AUTOMATIC, smart = true),
            counters = stale,
            reserves = reserves,
        )
        assertNull(decision.currency)
        assertFalse(decision.verified)
        assertTrue(decision.reason.contains("stale"))
    }

    @Test
    fun `without a verified balance the fixed preference still decides`() {
        val decision = WallCurrencyStrategy.decide(
            config = selection(WallPreferredCurrency.ELIXIR_FIRST, smart = true),
            counters = WallCounters.Reading(gold = 5_000_000L),
            reserves = reserves,
        )
        assertEquals(WallCurrency.ELIXIR, decision.currency)
        assertFalse(decision.verified)
        assertTrue(decision.reason.contains("preference decides"))
    }

    @Test
    fun `equal room falls back to the fixed preference`() {
        val decision = WallCurrencyStrategy.decide(
            config = selection(WallPreferredCurrency.GOLD_FIRST, smart = true),
            counters = verified(gold = 3_000_000L, elixir = 3_000_000L),
            reserves = reserves,
        )
        assertEquals(WallCurrency.GOLD, decision.currency)
        assertTrue(decision.verified)
        assertTrue(decision.reason.contains("preference decides"))
    }

    // ---- the spendable helper ---------------------------------------------

    @Test
    fun `the spendable amount never goes below zero`() {
        val spendable = WallCurrencyStrategy.spendable(
            currency = WallCurrency.GOLD,
            balance = 500_000L,
            state = BalanceState.READABLE_AND_VERIFIED,
            capacity = null,
            reserve = 1_000_000L,
        )
        assertEquals(0L, spendable.amount)
        assertTrue(spendable.verified)
    }

    @Test
    fun `the currency choice never says that a spend is allowed`() {
        // The decision carries no permission: it only names a currency and the
        // reason. Affordability is a separate, fail-closed fact.
        val decision = WallCurrencyStrategy.decide(
            config = selection(WallPreferredCurrency.GOLD_FIRST, smart = true),
            counters = verified(gold = 5_000_000L),
            reserves = reserves,
        )
        assertEquals(WallCurrency.GOLD, decision.currency)
        assertTrue(decision.verified)
        assertFalse(
            "the decision must not carry an authorization flag",
            decision::class.java.declaredFields.any {
                it.name.contains("allow", ignoreCase = true) ||
                    it.name.contains("author", ignoreCase = true)
            }
        )
    }
}
