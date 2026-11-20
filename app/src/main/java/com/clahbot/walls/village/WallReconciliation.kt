package com.clahbot.walls.village

import com.clahbot.walls.WallCandidate
import com.clahbot.walls.WallRowState

/**
 * Expected-vs-live wall reconciliation (Round 3.5 Stage C, JVM-pure).
 *
 * The planner's "expected" inventory is the imported export adjusted by the
 * profile's VERIFIED upgrade history: a verified upgrade moves one piece from
 * level L to level L+1. Unverified attempts never move a piece (see
 * [WallProgress]).
 *
 * "Live-detected" comes from one controlled scan's rows ([WallCandidate]).
 * A scan row may carry an aggregated count (the device showed `Wall x 300` for
 * a 298×13 + 2×14 inventory), so an exact per-level count is not required:
 * a row whose count is exactly explained by itself plus the following level's
 * expected pieces is accepted as [LevelStatus.AGGREGATED] and the absorbed
 * level is marked [LevelStatus.ABSORBED_BY_AGGREGATION]. Everything that
 * cannot be explained that way is a discrepancy and makes the progress
 * [uncertain] — the display must never pretend to know which side is right.
 *
 * This file touches no Android API, no device and no gesture: it only compares
 * numbers, so it is safe to build before physical verification completes.
 */
enum class LevelStatus {
    /** Live count equals the expected count for this level. */
    MATCH,

    /** Live count is lower: pieces are missing from the imported inventory. */
    LIVE_LOWER,

    /** Live count is higher and aggregation does not explain the excess. */
    LIVE_HIGHER,

    /** The row's count covers this level plus the following level(s). */
    AGGREGATED,

    /** Absorbed into a neighbouring [AGGREGATED] row; not a contradiction. */
    ABSORBED_BY_AGGREGATION,

    /** Expected pieces exist but the scan never saw this level. */
    NOT_SEEN,

    /** Live pieces at a level the expected inventory says is exhausted. */
    UNEXPECTED_LEVEL,
}

data class LevelReconciliation(
    val level: Int,
    /** Pieces the profile model says should exist at this level now. */
    val expected: Int,
    /** Pieces the scan read at this level, or null when the level was not seen. */
    val liveDetected: Int?,
    /** Verified upgrades recorded FROM this level since the import. */
    val verifiedUpgrades: Int,
    val status: LevelStatus,
)

data class VillageReconciliation(
    val levels: List<LevelReconciliation>,
    val expectedTotal: Int,
    val liveDetectedTotal: Int,
    val verifiedTotal: Int,
    /** False when any row was unreadable, uncounted, or the scan did not finish. */
    val coverageComplete: Boolean,
    /** True when the imported export is older than the stale threshold. */
    val staleImport: Boolean,
    /**
     * True when the planner must display progress as uncertain: a stale
     * export, incomplete coverage, or a live/expected disagreement that
     * aggregation does not explain.
     */
    val uncertain: Boolean,
    /** Human-readable trail for the dashboard and device logs. */
    val notes: List<String>,
) {
    val hasDiscrepancy: Boolean
        get() = levels.any {
            it.status == LevelStatus.LIVE_LOWER ||
                it.status == LevelStatus.LIVE_HIGHER ||
                it.status == LevelStatus.UNEXPECTED_LEVEL ||
                it.status == LevelStatus.NOT_SEEN
        }
}

/**
 * Shared expected-inventory math used by reconciliation and the priority
 * queue, so the two can never disagree about how many pieces remain.
 */
object WallInventoryMath {

    /** Imported pieces per level, merging duplicate wall groups. */
    fun importedByLevel(village: NormalizedVillage): Map<Int, Int> =
        village.walls
            .filter { it.level >= 1 && it.count > 0 }
            .groupingBy { it.level }
            .fold(0) { acc, group -> acc + group.count }

    /** Verified upgrade counts per source level, ignoring non-positive entries. */
    fun verifiedFrom(progress: WallProgress): Map<Int, Int> =
        progress.verifiedUpgrades.filter { it.key >= 1 && it.value > 0 }

    data class Expected(
        /** Number of pieces expected now per level; zero-count levels are omitted. */
        val counts: Map<Int, Int>,
        val notes: List<String>,
    )

    /**
     * Imported inventory minus verified upgrades away from a level, plus
     * verified upgrades arriving from the level below. Results are clamped at
     * zero and the clamp is explained in [Expected.notes].
     */
    fun expectedAfterVerified(
        village: NormalizedVillage,
        progress: WallProgress,
    ): Expected {
        val imported = importedByLevel(village)
        val verified = verifiedFrom(progress)
        val levels = (imported.keys + verified.keys + verified.keys.map { it + 1 }).toSortedSet()
        val notes = mutableListOf<String>()
        val counts = linkedMapOf<Int, Int>()
        for (level in levels) {
            val from = imported[level] ?: 0
            val promotedAway = verified[level] ?: 0
            val promotedIn = verified[level - 1] ?: 0
            val raw = from - promotedAway + promotedIn
            if (raw < 0) {
                notes += "verified history exceeds the imported inventory at level $level; clamped to 0"
            }
            val clamped = raw.coerceAtLeast(0)
            if (clamped > 0) counts[level] = clamped
        }
        return Expected(counts, notes)
    }
}

object WallReconciliation {

    /** An export older than this is displayed as stale/uncertain. */
    const val DEFAULT_STALE_AFTER_MILLIS: Long = 24L * 60L * 60L * 1000L

    /**
     * Reconciles one finished scan against the profile model.
     *
     * @param scanComplete true only when the scan reached the bottom of the
     *   list (the scanner's verified bottom detection), false for partial
     *   scans and safety aborts.
     */
    fun reconcile(
        village: NormalizedVillage,
        progress: WallProgress,
        scanRows: List<WallCandidate>,
        importedAtMillis: Long,
        nowMillis: Long,
        scanComplete: Boolean,
        staleAfterMillis: Long = DEFAULT_STALE_AFTER_MILLIS,
    ): VillageReconciliation {
        val expected = WallInventoryMath.expectedAfterVerified(village, progress)
        val notes = expected.notes.toMutableList()

        val stale = staleAfterMillis >= 0 && nowMillis - importedAtMillis > staleAfterMillis
        if (stale) {
            notes += "imported export is stale (age ${ageLabel(nowMillis - importedAtMillis)}; " +
                "threshold ${ageLabel(staleAfterMillis)})"
        }

        var coverageComplete = scanComplete
        if (!scanComplete) {
            notes += "scan did not demonstrate that it reached the bottom of the wall list"
        }

        val liveByLevel = sortedMapOf<Int, Int>()
        var liveTotal = 0
        for (row in scanRows) {
            if (row.state != WallRowState.IDENTIFIED) {
                coverageComplete = false
                notes += "row '${row.id}' is ${row.state.label}; it cannot be counted"
                continue
            }
            if (row.level < 1) {
                coverageComplete = false
                notes += "row '${row.id}' has no readable wall level"
                continue
            }
            val count = row.count
            if (count == null) {
                coverageComplete = false
                notes += "row at level ${row.level} has no wall count; counted as one piece"
            }
            val pieces = (count ?: 1).coerceAtLeast(1)
            liveByLevel[row.level] = (liveByLevel[row.level] ?: 0) + pieces
            liveTotal += pieces
        }

        // First pass: raw comparisons.
        val raw = mutableMapOf<Int, LevelStatus>()
        for ((level, expectedCount) in expected.counts) {
            val live = liveByLevel[level]
            raw[level] = when {
                live == null -> if (expectedCount > 0) LevelStatus.NOT_SEEN else LevelStatus.MATCH
                live < expectedCount -> LevelStatus.LIVE_LOWER
                live == expectedCount -> LevelStatus.MATCH
                expectedCount == 0 -> LevelStatus.UNEXPECTED_LEVEL
                else -> LevelStatus.LIVE_HIGHER
            }
        }
        for (level in liveByLevel.keys) {
            if (expected.counts[level] == null) raw[level] = LevelStatus.UNEXPECTED_LEVEL
        }

        // Second pass: aggregation tolerance. A row whose count exceeds this
        // level by exactly the following level's expected pieces covers both.
        val absorbed = mutableSetOf<Int>()
        val aggregated = mutableSetOf<Int>()
        for ((level, status) in raw.toList()) {
            if (status != LevelStatus.LIVE_HIGHER) continue
            val expectedHere = expected.counts[level] ?: continue
            val live = liveByLevel[level] ?: continue
            var excess = live - expectedHere
            if (excess <= 0) continue
            val covered = mutableListOf<Int>()
            var cursor = level + 1
            while (excess > 0) {
                val nextExpected = expected.counts[cursor] ?: break
                if (absorbed.contains(cursor)) break
                when {
                    nextExpected == excess -> {
                        covered += cursor
                        excess = 0
                    }
                    nextExpected < excess -> {
                        covered += cursor
                        excess -= nextExpected
                    }
                    else -> break
                }
                cursor++
            }
            if (excess == 0 && covered.isNotEmpty()) {
                aggregated += level
                absorbed += covered
                notes += "row count $live at level $level covers level $level" +
                    covered.joinToString("") { " + $it" } + " (aggregated row)"
            }
        }
        for (level in absorbed) raw[level] = LevelStatus.ABSORBED_BY_AGGREGATION
        for (level in aggregated) {
            if (raw[level] == LevelStatus.LIVE_HIGHER) raw[level] = LevelStatus.AGGREGATED
        }

        val levels = (expected.counts.keys + liveByLevel.keys).sorted().map { level ->
            LevelReconciliation(
                level = level,
                expected = expected.counts[level] ?: 0,
                liveDetected = liveByLevel[level],
                verifiedUpgrades = progress.verifiedUpgrades[level] ?: 0,
                status = raw[level] ?: LevelStatus.MATCH,
            )
        }

        val expectedTotal = expected.counts.values.sum()
        val hardIssues = levels.any {
            it.status == LevelStatus.LIVE_LOWER ||
                it.status == LevelStatus.LIVE_HIGHER ||
                it.status == LevelStatus.UNEXPECTED_LEVEL ||
                it.status == LevelStatus.NOT_SEEN
        }
        if (liveTotal != expectedTotal) {
            notes += "total pieces differ: expected $expectedTotal, live $liveTotal"
        }
        if (scanRows.isEmpty()) {
            notes += "the scan read no wall rows"
        }
        val uncertain = !coverageComplete || stale || hardIssues ||
            liveTotal != expectedTotal || scanRows.isEmpty()

        return VillageReconciliation(
            levels = levels,
            expectedTotal = expectedTotal,
            liveDetectedTotal = liveTotal,
            verifiedTotal = progress.totalVerifiedUpgrades,
            coverageComplete = coverageComplete,
            staleImport = stale,
            uncertain = uncertain,
            notes = notes.toList(),
        )
    }

    /** Compact one-line status for logs and the planner header. */
    fun summary(reconciliation: VillageReconciliation): String {
        val expected = reconciliation.expectedTotal
        val live = reconciliation.liveDetectedTotal
        val verified = reconciliation.verifiedTotal
        val state = if (reconciliation.uncertain) "uncertain" else "consistent"
        return "$state: expected $expected · live $live · verified upgrades $verified" +
            if (reconciliation.staleImport) " · stale export" else ""
    }

    private fun ageLabel(millis: Long): String {
        val safe = millis.coerceAtLeast(0)
        val minutes = safe / 60_000
        val hours = minutes / 60
        val days = hours / 24
        return when {
            days > 0 -> "$days d"
            hours > 0 -> "$hours h"
            minutes > 0 -> "$minutes min"
            else -> "under a minute"
        }
    }
}
