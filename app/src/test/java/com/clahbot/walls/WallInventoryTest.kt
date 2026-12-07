package com.clahbot.walls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 4.3 Stage 1 — the inventory must be readable on its own and must never
 * turn an unreadable field into a zero, a price or an affordable row.
 */
class WallInventoryTest {

    private fun row(
        id: String,
        level: Int,
        price: Long,
        currency: String = "gold",
        count: Int? = null,
        listIndex: Int = 0,
        confidence: Float = 0.9f,
        state: WallRowState = WallRowState.IDENTIFIED,
        title: String? = "Wall x ${count ?: "?"}",
    ) = WallCandidate(
        id = id,
        level = level,
        price = price,
        currency = currency,
        listIndex = listIndex,
        confidence = confidence,
        count = count,
        title = title,
        state = state,
    )

    private fun report(
        rows: List<WallCandidate>,
        eligible: List<WallCandidate> = emptyList(),
        gold: Long? = null,
        elixir: Long? = null,
        goldStale: Boolean = false,
        elixirStale: Boolean = false,
        goldState: BalanceState = when {
            goldStale -> BalanceState.STALE
            gold != null -> BalanceState.READABLE_AND_VERIFIED
            else -> BalanceState.UNREADABLE
        },
        elixirState: BalanceState = when {
            elixirStale -> BalanceState.STALE
            elixir != null -> BalanceState.READABLE_AND_VERIFIED
            else -> BalanceState.UNREADABLE
        },
    ) = AutoWallsScanReport(
        at = 1_000L,
        candidates = rows,
        eligible = eligible,
        selected = eligible.firstOrNull(),
        goldBalance = gold,
        elixirBalance = elixir,
        goldState = goldState,
        elixirState = elixirState,
        goldStale = goldStale,
        elixirStale = elixirStale,
    )

    @Test
    fun `two levels at the same price are two rows, never merged`() {
        val inventory = WallInventoryBuilder.build(
            report(
                listOf(
                    row("a", level = 12, price = 4_000_000L, listIndex = 0),
                    row("b", level = 13, price = 4_000_000L, listIndex = 1),
                )
            )
        )

        assertEquals(2, inventory.rows.size)
        assertEquals(setOf(12, 13), inventory.rows.mapNotNull { it.level }.toSet())
    }

    @Test
    fun `rows with an unreadable level are never merged with each other`() {
        val inventory = WallInventoryBuilder.build(
            report(
                listOf(
                    row("a", level = 0, price = 4_000_000L, listIndex = 0, state = WallRowState.UNCERTAIN),
                    row("b", level = 0, price = 4_000_000L, listIndex = 1, state = WallRowState.UNCERTAIN),
                )
            )
        )

        assertEquals(2, inventory.rows.size)
        assertEquals(2, inventory.unknownRows)
        assertTrue(inventory.rows.all { it.level == null })
    }

    @Test
    fun `an unreadable price stays unknown, never zero and never affordable`() {
        val inventory = WallInventoryBuilder.build(
            report(
                rows = listOf(row("a", level = 13, price = 0L, state = WallRowState.PARTIAL)),
                gold = 9_000_000L,
            )
        )
        val only = inventory.rows.single()

        assertNull(only.price)
        assertNull(only.maxAffordable)
        assertEquals("price unknown", only.affordabilityUnknown)
        assertFalse(only.eligible)
        assertTrue(only.label().contains("price unknown"))
        assertFalse(only.label().contains("can buy 0"))
    }

    @Test
    fun `an unreadable balance is unknown, not zero`() {
        val inventory = WallInventoryBuilder.build(
            report(
                rows = listOf(row("a", level = 13, price = 4_000_000L)),
                eligible = listOf(row("a", level = 13, price = 4_000_000L)),
            )
        )
        val only = inventory.rows.single()

        assertNull(only.maxAffordable)
        assertEquals("gold balance unknown or stale", only.affordabilityUnknown)
    }

    @Test
    fun `a stale balance is unknown even when the number is present`() {
        val inventory = WallInventoryBuilder.build(
            report(
                rows = listOf(row("a", level = 13, price = 4_000_000L)),
                gold = 9_000_000L,
                goldStale = true,
            )
        )

        assertNull(inventory.rows.single().maxAffordable)
        assertTrue(inventory.rows.single().affordabilityUnknown!!.contains("stale"))
    }

    @Test
    fun `max affordable subtracts the reserve before dividing`() {
        val wall = row("a", level = 13, price = 4_000_000L)
        val inventory = WallInventoryBuilder.build(
            report(
                rows = listOf(wall),
                eligible = listOf(wall),
                gold = 9_000_000L,
            ),
            goldReserve = 1_000_000L,
        )

        assertEquals(2L, inventory.rows.single().maxAffordable)
        assertNull(inventory.rows.single().explanation())
    }

    @Test
    fun `a known zero affordable is a real answer with a reason`() {
        val inventory = WallInventoryBuilder.build(
            report(
                rows = listOf(row("a", level = 13, price = 4_000_000L)),
                eligible = listOf(row("a", level = 13, price = 4_000_000L)),
                gold = 4_500_000L,
            ),
            goldReserve = 1_000_000L,
        )
        val only = inventory.rows.single()

        assertEquals(0L, only.maxAffordable)
        assertEquals("balance after reserve cannot buy one piece", only.explanation())
    }

    @Test
    fun `planner priority position is carried onto the row`() {
        val first = row("a", level = 13, price = 4_000_000L, listIndex = 0)
        val second = row("b", level = 14, price = 6_000_000L, listIndex = 1)
        val inventory = WallInventoryBuilder.build(
            report(
                rows = listOf(first, second),
                eligible = listOf(second, first),
            )
        )

        assertEquals(1, inventory.rows.first { it.level == 14 }.priority)
        assertEquals(2, inventory.rows.first { it.level == 13 }.priority)
        assertEquals(2, inventory.eligibleRows)
    }

    @Test
    fun `a low confidence row is verified-but-ineligible with a reason`() {
        val low = row("a", level = 13, price = 4_000_000L, confidence = 0.2f)
        val inventory = WallInventoryBuilder.build(report(listOf(low)))

        val only = inventory.rows.single()
        assertFalse(only.verified)
        assertFalse(only.eligible)
        assertNotNull(only.exclusion)
        assertTrue(only.exclusion!!.contains("confidence"))
    }

    @Test
    fun `the headline reports levels, eligibility and unknown rows`() {
        val inventory = WallInventoryBuilder.build(
            report(
                listOf(
                    row("a", level = 13, price = 4_000_000L),
                    row("b", level = 0, price = 0L, state = WallRowState.UNCERTAIN),
                )
            )
        )

        assertTrue(inventory.headline().contains("1 level(s)"))
        assertTrue(inventory.headline().contains("1 unknown"))
    }

    @Test
    fun `eligible row with unknown balance or external blocker is labeled blocked, never bare eligible`() {
        val wall = row("a", level = 14, price = 2_000_000L, count = 290)
        val unknownBalance = WallInventoryBuilder.build(
            report(rows = listOf(wall), eligible = listOf(wall))
        ).rows.single()
        assertTrue(unknownBalance.label().contains("target identified — blocked"))
        assertTrue(unknownBalance.label().contains("affordability unknown"))
        assertEquals("gold balance unknown or stale", unknownBalance.explanation())

        val builderBlocked = WallInventoryBuilder.build(
            report(rows = listOf(wall), eligible = listOf(wall), gold = 5_105_597L),
            selectedBlocker = "builder confirmed by scan: 0/5 free",
        ).rows.single()
        assertTrue(builderBlocked.label().contains("target identified — blocked"))
        assertTrue(builderBlocked.label().contains("can buy 2"))
        assertEquals("builder confirmed by scan: 0/5 free", builderBlocked.explanation())

        val ready = WallInventoryBuilder.build(
            report(rows = listOf(wall), eligible = listOf(wall), gold = 5_105_597L),
            selectedBlocker = null,
        ).rows.single()
        assertTrue(ready.label().contains("ready for approval"))
        assertNull(ready.explanation())
    }

    @Test
    fun `an unverified balance never claims can buy on inventory rows`() {
        val wall = row(id = "wall-17", level = 17, price = 5_000_000L, currency = "elixir", count = 30, listIndex = 0)
        val unverified = WallInventoryBuilder.build(
            report(
                rows = listOf(wall),
                eligible = listOf(wall),
                gold = 21_353_247L,
                elixir = 26_000_000L,
                goldState = BalanceState.READABLE_BUT_UNVERIFIED,
                elixirState = BalanceState.READABLE_BUT_UNVERIFIED,
            ),
            selectedBlocker = "live balance verified: elixir 26,000,000 read once",
        ).rows.single()

        assertNull(unverified.maxAffordable)
        assertTrue(unverified.label().contains("affordability unknown"))
        assertFalse(unverified.label().contains("can buy"))
    }
}
