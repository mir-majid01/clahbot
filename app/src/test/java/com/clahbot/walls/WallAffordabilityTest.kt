package com.clahbot.walls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Affordability is its own verdict (Round 3.5 Next Update).
 *
 * A row can be detected and planner-selected while the account cannot pay for
 * it. An unreadable balance is UNKNOWN: never zero, never "affordable", and
 * never the same fact as "nothing detected".
 */
class WallAffordabilityTest {

    private fun candidate(
        price: Long = 5_000_000L,
        currency: String = "gold",
    ) = WallCandidate(
        id = "wall-17-gold",
        level = 17,
        targetLevel = 18,
        price = price,
        currency = currency,
        listIndex = 0,
        confidence = 0.9f,
        count = 317,
        title = "Wall x 317",
    )

    @Test
    fun `a detected and selected row can be unaffordable`() {
        // Device recording: planner would pick the 5,000,000 gold wall while
        // the live gold counter read 1,775,794.
        val result = WallAffordability.evaluate(candidate(), gold = 1_775_794L, elixir = null)

        assertEquals(false, result.affordable)
        assertEquals(0L, result.units)
        assertTrue(result.reason.contains("not affordable"))
        assertTrue(result.reason.contains("5,000,000"))
        assertTrue(result.reason.contains("1,775,794"))
    }

    @Test
    fun `an affordable row reports how many upgrades the balance covers`() {
        val result = WallAffordability.evaluate(
            candidate(price = 2_000_000L),
            gold = 5_000_000L,
            elixir = null,
        )

        assertEquals(true, result.affordable)
        assertEquals(2L, result.units)
        assertTrue(result.reason.contains("affordable"))
    }

    @Test
    fun `an unreadable balance is unknown, never zero and never affordable`() {
        val result = WallAffordability.evaluate(candidate(), gold = null, elixir = null)

        assertNull(result.affordable)
        assertNull(result.units)
        assertTrue(result.reason.contains("unknown"))
        assertFalse(result.affordable == false)
        assertFalse(result.affordable == true)
    }

    @Test
    fun `gold and elixir are judged independently`() {
        val goldWall = candidate(price = 3_000_000L, currency = "gold")
        val elixirWall = candidate(price = 3_000_000L, currency = "elixir")

        // Gold is known and short; elixir is unreadable. The gold verdict must
        // not leak into the elixir question.
        assertEquals(
            false,
            WallAffordability.evaluate(goldWall, gold = 1_000_000L, elixir = null).affordable
        )
        assertNull(
            WallAffordability.evaluate(elixirWall, gold = 1_000_000L, elixir = null).affordable
        )
        assertEquals(
            true,
            WallAffordability.evaluate(elixirWall, gold = null, elixir = 4_000_000L).affordable
        )
    }

    @Test
    fun `an unreadable price leaves affordability unknown`() {
        val result = WallAffordability.evaluate(candidate(price = 0L), gold = 9_000_000L, elixir = null)

        assertNull(result.affordable)
        assertNull(result.units)
        assertTrue(result.reason.contains("price unreadable"))
    }

    @Test
    fun `a currency with no counter is unknown`() {
        val result = WallAffordability.evaluate(
            candidate(currency = "dark"),
            gold = 9_000_000L,
            elixir = 9_000_000L,
        )

        assertNull(result.affordable)
        // Round 4.4 Stage 2: an unknown payment currency has its own state,
        // so the reason names the currency instead of claiming the counter
        // could not be read.
        assertTrue(result.reason.contains("payment currency is unknown"))
    }

    @Test
    fun `a stale balance is unknown and says so`() {
        val result = WallAffordability.evaluate(
            candidate(),
            gold = 9_000_000L,
            elixir = null,
            goldState = BalanceState.STALE,
        )

        assertNull("a stale balance never authorizes a spend", result.affordable)
        assertTrue(result.reason.contains("stale"))
    }

    @Test
    fun `an unverified balance is unknown and says so`() {
        val result = WallAffordability.evaluate(
            candidate(),
            gold = 9_000_000L,
            elixir = null,
            goldState = BalanceState.READABLE_BUT_UNVERIFIED,
        )

        assertNull("a single-sample balance never authorizes a spend", result.affordable)
        assertTrue(result.reason.contains("not independently verified"))
    }

    @Test
    fun `a negative balance read is unknown, not affordable`() {
        val result = WallAffordability.evaluate(candidate(), gold = -1L, elixir = null)

        assertNull(result.affordable)
        assertTrue(result.reason.contains("negative balance"))
    }

    @Test
    fun `no candidate means no affordability verdict`() {
        val result = WallAffordability.evaluate(null, gold = 9_000_000L, elixir = 9_000_000L)

        assertNull(result.affordable)
        assertNull(result.units)
        assertEquals("no candidate selected", result.reason)
    }

    @Test
    fun `per-row affordability keeps each verdict separate`() {
        val rows = listOf(
            candidate(price = 1_000_000L, currency = "gold"),
            candidate(price = 9_000_000L, currency = "gold"),
            candidate(price = 1_000_000L, currency = "elixir"),
        ).mapIndexed { index, row -> row.copy(id = "row-$index") }

        val verdicts = WallAffordability.evaluateRows(
            rows,
            gold = 2_000_000L,
            elixir = null,
        )

        assertEquals(true, verdicts["row-0"]!!.affordable)
        assertEquals(false, verdicts["row-1"]!!.affordable)
        assertNull(verdicts["row-2"]!!.affordable)
    }
}
