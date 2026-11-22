package com.clahbot.walls.village

import com.clahbot.walls.WallCandidate
import com.clahbot.walls.WallCurrency
import com.clahbot.walls.WallRowState
import com.clahbot.walls.WallSelectionConfig
import com.clahbot.walls.WallSelectionStrategy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM-pure tests for [WallPriorityQueue] against the two canonical exports.
 * No Robolectric and no device: the queue only sorts numbers and observed
 * prices, which is exactly what makes it safe to build before the physical
 * verification of Stage R3.5-B is finished.
 */
class WallPriorityQueueTest {

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("village/$name")!!
            .readBytes().toString(Charsets.UTF_8)

    private fun village(name: String): NormalizedVillage =
        (VillageExportParser.parse(fixture(name)) as VillageExportParser.Result.Success).village.normalized

    private val th13: NormalizedVillage by lazy { village("th13-QP2YG0JRJ.json") }
    private val th17: NormalizedVillage by lazy { village("th17-LGU09RPC9.json") }

    private fun row(
        level: Int,
        price: Long,
        currency: String = "gold",
        count: Int? = null,
        listIndex: Int = 0,
        confidence: Float = 0.9f,
        state: WallRowState = WallRowState.IDENTIFIED,
        id: String = "row-$level-$listIndex",
    ) = WallCandidate(
        id = id,
        level = level,
        price = price,
        currency = currency,
        listIndex = listIndex,
        confidence = confidence,
        count = count,
        title = "Wall x ${count ?: "?"}",
        state = state,
    )

    private fun plan(
        village: NormalizedVillage = th13,
        progress: WallProgress = WallProgress(),
        rows: List<WallCandidate> = emptyList(),
        selection: WallSelectionConfig = WallSelectionConfig(),
        preferredLevels: List<Int> = emptyList(),
        scanId: Long = 0L,
    ) = WallPriorityQueue.plan(
        village = village,
        progress = progress,
        scanRows = rows,
        selection = selection,
        scanId = scanId,
        preferredLevels = preferredLevels,
    )

    // --- inventory math -----------------------------------------------------------

    @Test
    fun `fresh th13 queues both levels with the full 300 pieces and no head`() {
        val plan = plan()

        assertEquals(listOf(13, 14), plan.items.map { it.level })
        assertEquals(298, plan.items.first { it.level == 13 }.remaining)
        assertEquals(2, plan.items.first { it.level == 14 }.remaining)
        assertEquals(300, plan.totalRemaining)
        assertNull(plan.head)
        assertEquals(0, plan.eligibleCount)
        assertTrue(plan.notes.any { it.contains("no live rows") })
    }

    @Test
    fun `verified upgrades move pieces from one level to the next`() {
        val plan = plan(progress = WallProgress(verifiedUpgrades = mapOf(13 to 1)))

        assertEquals(297, plan.items.first { it.level == 13 }.remaining)
        assertEquals(3, plan.items.first { it.level == 14 }.remaining)
        assertEquals(300, plan.totalRemaining)
    }

    @Test
    fun `th17 single level queues 325 pieces`() {
        val plan = plan(village = th17, rows = listOf(row(18, 5_000_000, count = 325)))

        assertEquals(listOf(18), plan.items.map { it.level })
        assertEquals(325, plan.items.single().remaining)
        assertEquals(18, plan.head?.level)
        assertEquals(325, plan.head?.remaining)
    }

    // --- ranking ------------------------------------------------------------------

    @Test
    fun `cheapest first chooses the lower priced level`() {
        val rows = listOf(
            row(13, 4_000_000, count = 298, listIndex = 0),
            row(14, 8_000_000, count = 2, listIndex = 1),
        )
        val head = plan(
            rows = rows,
            selection = WallSelectionConfig(strategy = WallSelectionStrategy.CHEAPEST_FIRST),
        ).head

        assertEquals(13, head?.level)
        assertEquals(4_000_000L, head?.price)
        assertEquals(2, plan(rows = rows).eligibleCount)
    }

    @Test
    fun `highest level first chooses the top level`() {
        val rows = listOf(
            row(13, 4_000_000, count = 298, listIndex = 0),
            row(14, 8_000_000, count = 2, listIndex = 1),
        )
        val head = plan(
            rows = rows,
            selection = WallSelectionConfig(strategy = WallSelectionStrategy.HIGHEST_LEVEL_FIRST),
        ).head

        assertEquals(14, head?.level)
    }

    @Test
    fun `lowest level first chooses the bottom level`() {
        val rows = listOf(
            row(13, 4_000_000, count = 298, listIndex = 0),
            row(14, 8_000_000, count = 2, listIndex = 1),
        )
        val head = plan(
            rows = rows,
            selection = WallSelectionConfig(strategy = WallSelectionStrategy.LOWEST_LEVEL_FIRST),
        ).head

        assertEquals(13, head?.level)
    }

    @Test
    fun `pay-with gold excludes an elixir level but keeps the gold one`() {
        val rows = listOf(
            row(13, 4_000_000, currency = "elixir", count = 298, listIndex = 0),
            row(14, 8_000_000, currency = "gold", count = 2, listIndex = 1),
        )
        val plan = plan(
            rows = rows,
            selection = WallSelectionConfig(currency = WallCurrency.GOLD),
        )

        assertEquals(14, plan.head?.level)
        val level13 = plan.items.first { it.level == 13 }
        assertFalse(level13.eligible)
        assertTrue(level13.reasons.any { it.contains("pay-with") })
    }

    @Test
    fun `explicit preferred levels override the strategy`() {
        val rows = listOf(
            row(13, 4_000_000, count = 298, listIndex = 0),
            row(14, 8_000_000, count = 2, listIndex = 1),
        )
        val plan = plan(
            rows = rows,
            selection = WallSelectionConfig(strategy = WallSelectionStrategy.CHEAPEST_FIRST),
            preferredLevels = listOf(14),
        )

        assertEquals(14, plan.head?.level)
        assertTrue(plan.notes.any { it.contains("user priority order") })
    }

    // --- eligibility gates --------------------------------------------------------

    @Test
    fun `uncertain profile progress produces no eligible head`() {
        val plan = plan(
            rows = listOf(row(13, 4_000_000, count = 298)),
            progress = WallProgress(uncertain = true),
        )

        assertNull(plan.head)
        assertEquals(0, plan.eligibleCount)
        assertTrue(plan.items.all { !it.eligible })
        assertTrue(plan.items.all { item -> item.reasons.any { it.contains("uncertain") } })
    }

    @Test
    fun `impossible verified history produces no eligible head`() {
        val plan = plan(
            rows = listOf(row(14, 4_000_000, count = 301)),
            progress = WallProgress(verifiedUpgrades = mapOf(13 to 299)),
        )

        assertNull(plan.head)
        assertEquals(0, plan.eligibleCount)
        assertTrue(plan.items.all { !it.eligible })
        assertTrue(plan.items.all { item -> item.reasons.any { it.contains("history") } })
    }

    @Test
    fun `a partial row is queued but ineligible`() {
        val plan = plan(rows = listOf(row(13, 4_000_000, state = WallRowState.PARTIAL)))
        val level13 = plan.items.first { it.level == 13 }

        assertFalse(level13.eligible)
        assertTrue(level13.reasons.any { it.contains("partial") })
        assertNull(plan.head)
    }

    @Test
    fun `low confidence is ineligible`() {
        val plan = plan(
            rows = listOf(row(13, 4_000_000, confidence = 0.3f)),
            selection = WallSelectionConfig(minConfidence = 0.6f),
        )

        assertFalse(plan.items.first { it.level == 13 }.eligible)
        assertTrue(plan.items.first { it.level == 13 }.reasons.any { it.contains("confidence") })
    }

    @Test
    fun `unreadable price is never estimated`() {
        val plan = plan(rows = listOf(row(13, 0, count = 298)))
        val level13 = plan.items.first { it.level == 13 }

        assertNull(level13.price)
        assertFalse(level13.eligible)
        assertTrue(level13.reasons.any { it.contains("price not readable") })
    }

    @Test
    fun `a live level missing from the import is noted but never queued`() {
        val rows = listOf(
            row(12, 2_000_000, listIndex = 0),
            row(13, 4_000_000, count = 298, listIndex = 1),
        )
        val plan = plan(rows = rows)

        assertEquals(listOf(12), plan.unexpectedLevels)
        assertTrue(plan.items.none { it.level == 12 })
        assertTrue(plan.notes.any { it.contains("not in the imported inventory") })
        assertEquals(13, plan.head?.level)
    }

    @Test
    fun `scan id and village tag bind the plan`() {
        val plan = plan(rows = listOf(row(13, 4_000_000, count = 298)), scanId = 42)

        assertEquals(42L, plan.scanId)
        assertEquals("#QP2YG0JRJ", plan.villageTag)
    }

    @Test
    fun `summary names the next target or the absence of one`() {
        val unpriced = plan()
        assertTrue(WallPriorityQueue.summary(unpriced).contains("no eligible target"))

        val priced = plan(rows = listOf(row(13, 4_000_000, count = 298)))
        val summary = WallPriorityQueue.summary(priced)
        assertTrue(summary, summary.contains("L13→14"))
        // Both TH13 levels still count: 298 at 13 + 2 at 14.
        assertTrue(summary, summary.contains("300 piece(s) left"))
    }
}
