package com.clahbot.walls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WallBudgetTest {

    private fun wall(
        level: Int = 16,
        price: Long = 4_000_000L,
        currency: String = "elixir",
        count: Int = 240,
        listIndex: Int = 0,
    ) = WallCandidate(
        id = "wall:wallx$count:L$level:P$price:$currency",
        level = level,
        price = price,
        currency = currency,
        listIndex = listIndex,
        confidence = 0.95f,
        count = count,
        title = "Wall x $count",
        state = WallRowState.IDENTIFIED,
    )

    private fun verifiedCounters(gold: Long?, elixir: Long?) = WallCounters.Reading(
        gold = gold,
        elixir = elixir,
        goldVerified = gold != null,
        elixirVerified = elixir != null,
    )

    @Test
    fun `default config uses ONE_WALL mode`() {
        val config = AutoWallsConfig()
        assertEquals(WallUpgradeMode.ONE_WALL, config.upgradeMode)
        val policy = WallSpendingPolicy.from(config, WallTriggerConfig())
        assertEquals(WallUpgradeMode.ONE_WALL, policy.upgradeMode)
        assertEquals(1, policy.maxWallsPerRun)
    }

    @Test
    fun `reserves and unverified balances are never breached or fabricated`() {
        val config = AutoWallsConfig(enabled = true, upgradeMode = WallUpgradeMode.BUDGET_MODE)
        val trigger = WallTriggerConfig(goldReserve = 2_000_000L, elixirReserve = 2_000_000L)

        // Single-sample unverified balance cannot authorize spending.
        val unverified = WallBudget.snapshot(
            config = config,
            trigger = trigger,
            counters = WallCounters.Reading(gold = 10_000_000L, elixir = 10_000_000L),
        )
        assertNull(unverified.remainingGoldBudget)
        assertNull(unverified.remainingElixirBudget)
        val denied = WallBudget.canAfford(unverified, wall(price = 4_000_000L, currency = "elixir"))
        assertFalse(denied.allowed)
        assertTrue(denied.reason!!.contains("unverified"))

        // Reserve protection: 5,000,000 balance minus 2,000,000 reserve leaves 3,000,000 < 4,000,000.
        val verifiedShort = WallBudget.snapshot(
            config = config,
            trigger = trigger,
            counters = verifiedCounters(gold = 5_000_000L, elixir = 5_000_000L),
        )
        assertEquals(3_000_000L, verifiedShort.remainingElixirBudget)
        val reserveBlocked = WallBudget.canAfford(verifiedShort, wall(price = 4_000_000L, currency = "elixir"))
        assertFalse(reserveBlocked.allowed)
        assertTrue(reserveBlocked.reason!!.contains("reserve"))
    }

    @Test
    fun `smart currency selection picks verified higher spendable budget without guessing capacity`() {
        val config = AutoWallsConfig(
            enabled = true,
            upgradeMode = WallUpgradeMode.BUDGET_MODE,
            selection = WallCurrencyPolicy.SMART_SELECTION.toSelectionConfig(WallSelectionConfig()),
        )
        val trigger = WallTriggerConfig(goldReserve = 1_000_000L, elixirReserve = 1_000_000L)
        val snapshot = WallBudget.snapshot(
            config = config,
            trigger = trigger,
            counters = verifiedCounters(gold = 8_320_855L, elixir = 13_800_155L),
        )
        assertEquals(7_320_855L, snapshot.remainingGoldBudget)
        assertEquals(12_800_155L, snapshot.remainingElixirBudget)

        val goldWall = wall(level = 16, price = 4_000_000L, currency = "gold", count = 240, listIndex = 0)
        val elixirWall = wall(level = 16, price = 4_000_000L, currency = "elixir", count = 240, listIndex = 1)
        val (picked, blocker) = WallBudget.selectNextUpgrade(
            candidates = listOf(goldWall, elixirWall),
            selectionConfig = config.selection,
            snapshot = snapshot,
        )
        assertNull(blocker)
        assertEquals("elixir", picked!!.currency)
    }

    @Test
    fun `budget mode enforces per-currency caps, total spend cap, max walls, and useAllAboveReserves`() {
        val triggerCapped = WallTriggerConfig(
            goldReserve = 1_000_000L,
            elixirReserve = 1_000_000L,
            maxElixirSpendPerRun = 8_000_000L,
            maxTotalSpendPerRun = 10_000_000L,
            maxUpgradesPerRun = 3,
            useAllAvailableAboveReserves = false,
        )
        val config = AutoWallsConfig(enabled = true, upgradeMode = WallUpgradeMode.BUDGET_MODE)
        val snapshot1 = WallBudget.snapshot(
            config = config,
            trigger = triggerCapped,
            counters = verifiedCounters(gold = 12_000_000L, elixir = 20_000_000L),
            goldSpentSoFar = 4_000_000L,
            elixirSpentSoFar = 4_000_000L,
            upgradesCompleted = 2,
        )
        // Total spend so far = 8M out of 10M cap -> 2M remaining total budget blocks 4M wall!
        assertEquals(2_000_000L, snapshot1.remainingTotalBudget)
        assertEquals(1, snapshot1.remainingWalls)
        val blockedByTotal = WallBudget.canAfford(snapshot1, wall(price = 4_000_000L, currency = "elixir"))
        assertFalse(blockedByTotal.allowed)
        assertTrue(blockedByTotal.reason!!.contains("total run spend limit"))

        // Switching useAllAvailableAboveReserves ignores per-currency maxElixirSpendPerRun (8M) while respecting reserves & maxTotalSpendPerRun.
        val triggerAll = triggerCapped.copy(
            useAllAvailableAboveReserves = true,
            maxTotalSpendPerRun = null,
            maxUpgradesPerRun = null,
        )
        val snapshot2 = WallBudget.snapshot(
            config = config,
            trigger = triggerAll,
            counters = verifiedCounters(gold = 12_000_000L, elixir = 20_000_000L),
            elixirSpentSoFar = 8_000_000L,
            upgradesCompleted = 2,
        )
        assertEquals(19_000_000L, snapshot2.remainingElixirBudget)
        assertTrue(WallBudget.canAfford(snapshot2, wall(price = 4_000_000L, currency = "elixir")).allowed)
    }

    @Test
    fun `gold only and elixir only policies strictly exclude opposite currency`() {
        val goldOnly = AutoWallsConfig(
            enabled = true,
            upgradeMode = WallUpgradeMode.BUDGET_MODE,
            selection = WallCurrencyPolicy.GOLD_ONLY.toSelectionConfig(WallSelectionConfig()),
        )
        val snapshot = WallBudget.snapshot(
            config = goldOnly,
            trigger = WallTriggerConfig(goldReserve = 1_000_000L, elixirReserve = 1_000_000L),
            counters = verifiedCounters(gold = 10_000_000L, elixir = 20_000_000L),
        )
        assertEquals(0L, snapshot.remainingElixirBudget)
        assertEquals(9_000_000L, snapshot.remainingGoldBudget)
        val elixirCheck = WallBudget.canAfford(snapshot, wall(currency = "elixir"))
        assertFalse(elixirCheck.allowed)
        assertTrue(elixirCheck.reason!!.contains("disabled by Gold only"))
    }
}
