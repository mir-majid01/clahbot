package com.clahbot.walls.village

import com.clahbot.walls.WallCandidate
import com.clahbot.walls.WallRowState
import com.clahbot.walls.WallSelectionConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 4.3 Stage 5 — the planner may only put a verified, affordable row at the
 * head. An unknown balance is never zero and never affordable.
 */
class WallPriorityAffordabilityTest {

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("village/$name")!!
            .readBytes().toString(Charsets.UTF_8)

    private val th13: NormalizedVillage by lazy {
        (VillageExportParser.parse(fixture("th13-QP2YG0JRJ.json")) as VillageExportParser.Result.Success)
            .village.normalized
    }

    private fun row(level: Int, price: Long, currency: String = "gold") = WallCandidate(
        id = "row-$level-$price",
        level = level,
        price = price,
        currency = currency,
        listIndex = level,
        confidence = 0.95f,
        count = 10,
        title = "Wall x 10",
        state = WallRowState.IDENTIFIED,
    )

    private val rows = listOf(
        row(13, 4_000_000L),
        row(14, 6_000_000L),
    )

    private fun plan(affordability: WallAffordability?) = WallPriorityQueue.plan(
        village = th13,
        progress = WallProgress(),
        scanRows = rows,
        selection = WallSelectionConfig(),
        affordability = affordability,
    )

    @Test
    fun `without affordability input the planner keeps its detection behavior`() {
        val plan = plan(null)

        assertEquals(2, plan.eligibleCount)
        assertEquals(13, plan.head?.level)
        assertNull(plan.items.first().maxAffordable)
    }

    @Test
    fun `a verified balance and reserve make both levels affordable`() {
        val plan = plan(
            WallAffordability(
                goldBalance = 9_000_000L,
                goldReserve = 1_000_000L,
            )
        )

        assertEquals(2, plan.eligibleCount)
        assertEquals(13, plan.head?.level)
        assertEquals(2L, plan.items.first { it.level == 13 }.maxAffordable)
        assertEquals(1L, plan.items.first { it.level == 14 }.maxAffordable)
    }

    @Test
    fun `an unknown balance makes every gold level ineligible`() {
        val plan = plan(WallAffordability(goldBalance = null))

        assertNull(plan.head)
        assertEquals(0, plan.eligibleCount)
        assertTrue(
            plan.items.all { item ->
                item.reasons.any { it.contains("affordability unknown") }
            }
        )
        assertTrue(plan.notes.any { it.contains("no verified balance") })
    }

    @Test
    fun `a stale balance is unknown, not zero`() {
        val plan = plan(
            WallAffordability(
                goldBalance = 9_000_000L,
                goldStale = true,
                goldReserve = 1_000_000L,
            )
        )

        assertNull(plan.head)
        assertNull(plan.items.first().maxAffordable)
        assertTrue(plan.items.first().reasons.any { it.contains("not verified") })
    }

    @Test
    fun `a balance that cannot cover the price is ineligible with the exact amount`() {
        val plan = plan(
            WallAffordability(
                goldBalance = 4_500_000L,
                goldReserve = 1_000_000L,
            )
        )

        assertNull(plan.head)
        assertEquals(0L, plan.items.first().maxAffordable)
        assertTrue(
            plan.items.first().reasons.any {
                it.contains("gold after reserve (3500000) cannot cover 4000000")
            }
        )
    }

    @Test
    fun `gold and elixir are judged independently`() {
        val mixed = listOf(
            row(13, 4_000_000L, currency = "gold"),
            row(14, 6_000_000L, currency = "elixir"),
        )
        val plan = WallPriorityQueue.plan(
            village = th13,
            progress = WallProgress(),
            scanRows = mixed,
            affordability = WallAffordability(
                goldBalance = 9_000_000L,
                elixirBalance = null,
                goldReserve = 1_000_000L,
            ),
        )

        val gold = plan.items.first { it.level == 13 }
        val elixir = plan.items.first { it.level == 14 }
        assertTrue(gold.eligible)
        assertFalse(elixir.eligible)
        assertEquals(2L, gold.maxAffordable)
        assertNull(elixir.maxAffordable)
        assertEquals(13, plan.head?.level)
    }

    @Test
    fun `the same inputs always produce the same head`() {
        val affordability = WallAffordability(goldBalance = 9_000_000L, goldReserve = 1_000_000L)
        val first = plan(affordability)
        val second = plan(affordability)

        assertEquals(first.head?.level, second.head?.level)
        assertEquals(first.items.map { it.level }, second.items.map { it.level })
    }

    @Test
    fun `an affordable level is still excluded when its row is partial`() {
        val partial = rows.map {
            it.copy(state = WallRowState.PARTIAL)
        }
        val plan = WallPriorityQueue.plan(
            village = th13,
            progress = WallProgress(),
            scanRows = partial,
            affordability = WallAffordability(goldBalance = 9_000_000L, goldReserve = 1_000_000L),
        )

        assertNull(plan.head)
        assertFalse(plan.items.first().eligible)
        assertTrue(plan.items.first().reasons.any { it.contains("partial") })
    }
}
