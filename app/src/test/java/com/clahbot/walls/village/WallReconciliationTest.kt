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
 * JVM-pure tests for [WallReconciliation] and [WallInventoryMath].
 *
 * The cases mirror the live evidence gathered in Stage R3.5-B: the game shows
 * an aggregated `Wall x 300` row for a 298×13 + 2×14 inventory, which must be
 * tolerated as an aggregated row rather than reported as a contradiction.
 */
class WallReconciliationTest {

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("village/$name")!!
            .readBytes().toString(Charsets.UTF_8)

    private val th13: NormalizedVillage by lazy {
        (VillageExportParser.parse(fixture("th13-QP2YG0JRJ.json")) as VillageExportParser.Result.Success)
            .village.normalized
    }

    private fun row(
        level: Int,
        count: Int?,
        state: WallRowState = WallRowState.IDENTIFIED,
        id: String = "row-$level-$count",
    ) = WallCandidate(
        id = id,
        level = level,
        price = 4_000_000,
        currency = "gold",
        listIndex = level,
        confidence = 0.9f,
        count = count,
        title = "Wall x ${count ?: "?"}",
        state = state,
    )

    private fun reconcile(
        rows: List<WallCandidate>,
        progress: WallProgress = WallProgress(),
        scanComplete: Boolean = true,
        importedAt: Long = th13.timestamp * 1_000L,
        now: Long = th13.timestamp * 1_000L + 1_000L,
        staleAfter: Long = WallReconciliation.DEFAULT_STALE_AFTER_MILLIS,
        village: NormalizedVillage = th13,
    ) = WallReconciliation.reconcile(
        village = village,
        progress = progress,
        scanRows = rows,
        importedAtMillis = importedAt,
        nowMillis = now,
        scanComplete = scanComplete,
        staleAfterMillis = staleAfter,
    )

    // --- consistent reads ---------------------------------------------------------

    @Test
    fun `a complete scan matching the import is consistent`() {
        val result = reconcile(listOf(row(13, 298), row(14, 2)))

        assertFalse(result.uncertain)
        assertFalse(result.hasDiscrepancy)
        assertEquals(300, result.expectedTotal)
        assertEquals(300, result.liveDetectedTotal)
        assertEquals(0, result.verifiedTotal)
        assertEquals(2, result.levels.size)
        assertTrue(result.levels.all { it.status == LevelStatus.MATCH })
    }

    @Test
    fun `verified upgrades shift the expected inventory`() {
        val result = reconcile(
            rows = listOf(row(13, 297), row(14, 3)),
            progress = WallProgress(verifiedUpgrades = mapOf(13 to 1)),
        )

        assertFalse(result.uncertain)
        assertEquals(1, result.verifiedTotal)
        assertEquals(LevelStatus.MATCH, result.levels.first { it.level == 13 }.status)
        assertEquals(LevelStatus.MATCH, result.levels.first { it.level == 14 }.status)
        assertEquals(1, result.levels.first { it.level == 13 }.verifiedUpgrades)
    }

    // --- aggregation tolerance ----------------------------------------------------

    @Test
    fun `an aggregated 300 row at level 13 covers both levels`() {
        val result = reconcile(listOf(row(13, 300)))

        assertFalse(result.uncertain)
        assertFalse(result.hasDiscrepancy)
        assertEquals(300, result.liveDetectedTotal)
        assertEquals(LevelStatus.AGGREGATED, result.levels.first { it.level == 13 }.status)
        assertEquals(
            LevelStatus.ABSORBED_BY_AGGREGATION,
            result.levels.first { it.level == 14 }.status,
        )
        assertTrue(result.notes.any { it.contains("aggregated row") })
    }

    @Test
    fun `an aggregate that does not exactly cover the next level is a discrepancy`() {
        // 299 at level 13 leaves one unexplained piece at 14 (expected 2).
        val result = reconcile(listOf(row(13, 299), row(14, 2)))

        assertTrue(result.uncertain)
        assertTrue(result.hasDiscrepancy)
        assertEquals(LevelStatus.LIVE_HIGHER, result.levels.first { it.level == 13 }.status)
    }

    // --- discrepancies ------------------------------------------------------------

    @Test
    fun `fewer live pieces are a discrepancy`() {
        val result = reconcile(listOf(row(13, 297), row(14, 2)))

        assertTrue(result.uncertain)
        assertTrue(result.hasDiscrepancy)
        assertEquals(LevelStatus.LIVE_LOWER, result.levels.first { it.level == 13 }.status)
    }

    @Test
    fun `a live level missing from the import is unexpected`() {
        val result = reconcile(listOf(row(12, 1), row(13, 298), row(14, 2)))

        assertTrue(result.uncertain)
        assertTrue(result.hasDiscrepancy)
        assertEquals(LevelStatus.UNEXPECTED_LEVEL, result.levels.first { it.level == 12 }.status)
    }

    @Test
    fun `an expected level that was never seen is a discrepancy`() {
        val result = reconcile(listOf(row(13, 298)))

        assertTrue(result.uncertain)
        assertTrue(result.hasDiscrepancy)
        assertEquals(LevelStatus.NOT_SEEN, result.levels.first { it.level == 14 }.status)
    }

    // --- coverage, staleness, empty ----------------------------------------------

    @Test
    fun `an incomplete scan is uncertain`() {
        val result = reconcile(listOf(row(13, 298), row(14, 2)), scanComplete = false)

        assertTrue(result.uncertain)
        assertFalse(result.coverageComplete)
        assertTrue(result.notes.any { it.contains("did not demonstrate") })
    }

    @Test
    fun `a partial row breaks coverage and is noted`() {
        val result = reconcile(
            listOf(row(13, 298, state = WallRowState.PARTIAL), row(14, 2))
        )

        assertTrue(result.uncertain)
        assertFalse(result.coverageComplete)
        assertTrue(result.notes.any { it.contains("partial") })
    }

    @Test
    fun `an unreadable count is unknown and is never fabricated as one piece`() {
        val result = reconcile(listOf(row(13, null), row(14, 2)))

        assertTrue(result.uncertain)
        assertFalse(result.coverageComplete)
        assertTrue(result.notes.any { it.contains("has no wall count") })

        val level13 = result.levels.first { it.level == 13 }
        assertEquals(LevelStatus.COUNT_UNREADABLE, level13.status)
        assertNull(level13.liveDetected)

        // Only the readable level-14 pair contributes live evidence.
        assertEquals(2, result.liveDetectedTotal)
        assertEquals(300, result.expectedTotal)
        assertTrue(result.hasDiscrepancy)
    }

    @Test
    fun `invalid negative and zero counts are not fabricated or aggregated over`() {
        val negative = reconcile(listOf(row(13, -3), row(14, 2)))
        assertTrue(negative.uncertain)
        assertFalse(negative.coverageComplete)
        assertEquals(LevelStatus.COUNT_UNREADABLE, negative.levels.first { it.level == 13 }.status)
        assertNull(negative.levels.first { it.level == 13 }.liveDetected)
        assertEquals(2, negative.liveDetectedTotal)
        assertTrue(
            negative.levels.none { it.status == LevelStatus.ABSORBED_BY_AGGREGATION },
        )

        val zero = reconcile(listOf(row(13, 300), row(14, 0)))
        assertTrue(zero.uncertain)
        assertFalse(zero.coverageComplete)
        assertEquals(LevelStatus.LIVE_HIGHER, zero.levels.first { it.level == 13 }.status)
        assertEquals(LevelStatus.COUNT_UNREADABLE, zero.levels.first { it.level == 14 }.status)
        assertNull(zero.levels.first { it.level == 14 }.liveDetected)
        assertTrue(
            zero.levels.none { it.status == LevelStatus.ABSORBED_BY_AGGREGATION },
        )
        assertEquals(300, zero.liveDetectedTotal)
    }

    @Test
    fun `an independent live row is never erased by an aggregated neighbour row`() {
        // Level 13 shows 300 pieces, the exact aggregate that covers the two
        // expected level-14 pieces. The independent level-14 row must remain a
        // LIVE_LOWER observation, not an ABSORBED_BY_AGGREGATION overwrite.
        val result = reconcile(listOf(row(13, 300), row(14, 1)))

        val level13 = result.levels.first { it.level == 13 }
        val level14 = result.levels.first { it.level == 14 }
        assertEquals(LevelStatus.LIVE_HIGHER, level13.status)
        assertEquals(LevelStatus.LIVE_LOWER, level14.status)
        assertTrue(
            result.levels.none { it.status == LevelStatus.ABSORBED_BY_AGGREGATION },
        )
        assertTrue(result.hasDiscrepancy)
        assertTrue(result.uncertain)
        assertEquals(301, result.liveDetectedTotal)
    }

    @Test
    fun `an independent unreadable row also prevents aggregation overwrite`() {
        val result = reconcile(listOf(row(13, 300), row(14, null)))

        val level13 = result.levels.first { it.level == 13 }
        val level14 = result.levels.first { it.level == 14 }
        assertEquals(LevelStatus.LIVE_HIGHER, level13.status)
        assertEquals(LevelStatus.COUNT_UNREADABLE, level14.status)
        assertTrue(
            result.levels.none { it.status == LevelStatus.ABSORBED_BY_AGGREGATION },
        )
        assertFalse(result.coverageComplete)
        assertTrue(result.uncertain)
        assertNull(level14.liveDetected)
        assertEquals(300, result.liveDetectedTotal)
    }

    @Test
    fun `an aggregate row is still tolerated when the next level has no independent row`() {
        val result = reconcile(listOf(row(13, 300)))

        assertFalse(result.uncertain)
        assertTrue(result.coverageComplete)
        assertEquals(LevelStatus.AGGREGATED, result.levels.first { it.level == 13 }.status)
        assertEquals(
            LevelStatus.ABSORBED_BY_AGGREGATION,
            result.levels.first { it.level == 14 }.status,
        )
        assertEquals(300, result.liveDetectedTotal)
    }

    @Test
    fun `a stale export is uncertain even when it was imported just now`() {
        val day = 24L * 60L * 60L * 1000L
        val exportAt = th13.timestamp * 1_000L
        val result = reconcile(
            rows = listOf(row(13, 298), row(14, 2)),
            importedAt = exportAt + 2 * day,
            now = exportAt + 2 * day,
        )

        assertTrue(result.staleImport)
        assertTrue(result.uncertain)
        assertTrue(result.notes.any { it.contains("stale") })
    }

    @Test
    fun `a stale threshold of zero still treats a one millisecond old export as stale`() {
        val exportAt = th13.timestamp * 1_000L
        val result = reconcile(
            rows = listOf(row(13, 298), row(14, 2)),
            now = exportAt + 1L,
            staleAfter = 0L,
        )

        assertTrue(result.staleImport)
    }

    @Test
    fun `a materially future export timestamp is stale and uncertain`() {
        val futureVillage = th13.copy(timestamp = th13.timestamp + 3_600L)
        val result = reconcile(
            rows = listOf(row(13, 298), row(14, 2)),
            now = th13.timestamp * 1_000L,
            village = futureVillage,
        )

        assertTrue(result.staleImport)
        assertTrue(result.uncertain)
        assertTrue(result.notes.any { it.contains("future") })
    }

    @Test
    fun `an empty scan is uncertain and never claims the walls are gone`() {
        val result = reconcile(emptyList())

        assertTrue(result.uncertain)
        assertEquals(0, result.liveDetectedTotal)
        assertEquals(300, result.expectedTotal)
        assertTrue(result.notes.any { it.contains("read no wall rows") })
        assertTrue(result.levels.all { it.status == LevelStatus.NOT_SEEN })
    }

    // --- clamping -----------------------------------------------------------------

    @Test
    fun `impossible cumulative history cannot create inventory beyond the imported total`() {
        val progress = WallProgress(verifiedUpgrades = mapOf(13 to 299))
        val expected = WallInventoryMath.expectedAfterVerified(th13, progress)

        // The impossible 299th upgrade is not promoted as an extra piece: the
        // bounded model still contains exactly the imported 300 pieces.
        assertEquals(mapOf(14 to 300), expected.counts)
        assertEquals(300, expected.counts.values.sum())
        assertEquals(300, WallInventoryMath.importedByLevel(th13).values.sum())
        assertFalse(expected.historyConsistent)
        assertTrue(expected.notes.any { it.contains("exceeds the imported inventory") })

        // Matching the bounded counts can never launder an impossible history into
        // a consistent profile or an eligible target.
        val result = reconcile(
            rows = listOf(row(14, 300)),
            progress = progress,
        )
        assertTrue(result.uncertain)
        assertFalse(result.historyConsistent)
        assertEquals(300, result.expectedTotal)
        assertEquals(300, result.liveDetectedTotal)
        assertNull(
            WallPriorityQueue.plan(
                village = th13,
                progress = progress,
                scanRows = listOf(row(14, 300)),
                selection = WallSelectionConfig(),
                scanId = 77L,
            ).head,
        )
    }

    // --- summary ------------------------------------------------------------------

    @Test
    fun `summary reports the state and totals`() {
        val consistent = WallReconciliation.summary(reconcile(listOf(row(13, 298), row(14, 2))))
        assertTrue(consistent, consistent.startsWith("consistent:"))
        assertTrue(consistent, consistent.contains("expected 300"))
        assertTrue(consistent, consistent.contains("live 300"))
        assertTrue(consistent, consistent.contains("verified upgrades 0"))

        val uncertain = WallReconciliation.summary(reconcile(listOf(row(13, 297), row(14, 2))))
        assertTrue(uncertain, uncertain.startsWith("uncertain:"))
    }

    @Test
    fun `imported inventory merges duplicate wall groups`() {
        val merged = WallInventoryMath.importedByLevel(th13)

        assertEquals(mapOf(13 to 298, 14 to 2), merged)
    }
}
