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
 * expected pieces is accepted as [LevelStatus.AGGREGATED] and a level with no
 * independent row is marked [LevelStatus.ABSORBED_BY_AGGREGATION]. Everything
 * that cannot be explained that way is a discrepancy and makes the progress
 * [uncertain] — the display must never pretend to know which side is right.
 *
 * An unreadable `Wall x N` count is *not* converted into one piece. It stays
 * [LevelStatus.COUNT_UNREADABLE], contributes no live pieces, and breaks
 * coverage until a readable count is observed.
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

    /**
     * An independently observed row exists at this level, but its `Wall x N`
     * count was unreadable. The observed quantity is unknown: it contributes no
     * pieces and must never be converted into a fabricated count.
     */
    COUNT_UNREADABLE,
}

data class LevelReconciliation(
    val level: Int,
    /** Pieces the profile model says should exist at this level now. */
    val expected: Int,
    /** Pieces the scan read at this level; null when the level was not seen or its count was unreadable. */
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
    /** False when verified history exceeds the available source inventory. */
    val historyConsistent: Boolean = true,
    /** True when the persisted profile progress is not trustworthy. */
    val profileProgressUncertain: Boolean = false,
    /** Canonical profile tag this reconciliation was computed for. */
    val villageTag: String? = null,
    /** Exact live scan id this reconciliation was computed from. */
    val scanId: Long = 0L,
    /** Process-session identity of the live scan that produced the evidence. */
    val sessionId: String? = null,
    /** Human-readable trail for the dashboard and device logs. */
    val notes: List<String>,
) {
    val hasDiscrepancy: Boolean
        get() = levels.any {
            it.status == LevelStatus.LIVE_LOWER ||
                it.status == LevelStatus.LIVE_HIGHER ||
                it.status == LevelStatus.UNEXPECTED_LEVEL ||
                it.status == LevelStatus.NOT_SEEN ||
                it.status == LevelStatus.COUNT_UNREADABLE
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

    /** Result of validating persisted progress and upgrade-history records. */
    data class ProgressValidation(
        val valid: Boolean,
        val notes: List<String>,
    )

    /**
     * Validates persisted progress instead of silently discarding malformed
     * entries. Invalid source levels or counts and malformed history records
     * make the profile fail closed: progress becomes uncertain, the queue has
     * no eligible head and authorization is refused.
     */
    fun validateProgress(
        progress: WallProgress,
        history: List<WallUpgradeRecord> = emptyList(),
    ): ProgressValidation {
        val notes = mutableListOf<String>()
        for ((level, count) in progress.verifiedUpgrades) {
            if (level < 1) {
                notes += "persisted verified-upgrade level $level is invalid; expected a level of at least 1"
            }
            if (count <= 0) {
                notes += "persisted verified-upgrade count for level $level is invalid; expected a positive count"
            }
        }
        val seenEventIds = mutableSetOf<String>()
        history.forEachIndexed { index, record ->
            // Event ids are canonicalized before duplicate comparison so padded
            // or whitespace-variant ids cannot bypass idempotency.
            val eventId = record.eventId?.trim()
            if (eventId.isNullOrBlank()) {
                notes += "persisted upgrade history item ${index + 1} has no stable event id"
            } else if (!seenEventIds.add(eventId)) {
                notes += "persisted upgrade history item ${index + 1} repeats event id $eventId"
            }
            if (record.fromLevel < 1) {
                notes += "persisted upgrade history item ${index + 1} has invalid source level ${record.fromLevel}"
            }
            if (record.cost < 0L) {
                notes += "persisted upgrade history item ${index + 1} has a negative cost"
            }
            val currency: String? = record.currency
            if (record.source == UpgradeSource.AUTOMATED && currency != "gold" && currency != "elixir") {
                notes += "persisted upgrade history item ${index + 1} has unsupported currency '$currency'"
            }
            if (record.source == UpgradeSource.MANUAL &&
                currency != "gold" && currency != "elixir" && currency != "unknown"
            ) {
                notes += "persisted manual history item ${index + 1} has unsupported currency '$currency'"
            }
            if (record.count < 1) {
                notes += "persisted upgrade history item ${index + 1} has invalid piece count ${record.count}"
            }
            if (record.atMillis < 0L) {
                notes += "persisted upgrade history item ${index + 1} has a negative timestamp"
            }
            val verification: String? = record.verification
            if (
                verification.isNullOrBlank() ||
                (!verification.startsWith(WallUpgradeRecord.VERIFIED_PREFIX) &&
                    !verification.startsWith(WallUpgradeRecord.UNVERIFIED_PREFIX))
            ) {
                notes += "persisted upgrade history item ${index + 1} has an invalid verification verdict"
            }
        }
        return ProgressValidation(notes.isEmpty(), notes.toList())
    }

    data class Expected(
        /** Number of pieces expected now per level; zero-count levels are omitted. */
        val counts: Map<Int, Int>,
        val notes: List<String>,
        /**
         * False when verified history claims more upgrades away from a level
         * than the imported inventory plus arrivals from the level below can
         * supply. The bounded counts never exceed the imported total, and this
         * state is never treated as consistent.
         */
        val historyConsistent: Boolean,
    )

    /**
     * Imported inventory minus verified upgrades away from a level, plus
     * verified upgrades arriving from the level below. Verified history is
     * bounded by the pieces actually available at each level: an impossible
     * upgrade never promotes a phantom piece into the next level. The result is
     * therefore never larger than the imported wall total, and any impossible
     * history is explicitly marked inconsistent instead of being normalized
     * into an apparently valid inventory.
     */
    fun expectedAfterVerified(
        village: NormalizedVillage,
        progress: WallProgress,
    ): Expected {
        val imported = importedByLevel(village)
        val verified = verifiedFrom(progress)
        val levels = (imported.keys + verified.keys + verified.keys.map { it + 1 }).toSortedSet()
        val validation = validateProgress(progress)
        val notes = validation.notes.toMutableList()
        val counts = linkedMapOf<Int, Int>()
        var historyConsistent = validation.valid
        // Upgrades actually applied by the bounded model. Only these can become
        // "arrivals" for the next level, so impossible upgrades cannot create
        // extra pieces higher in the village.
        val boundedAway = linkedMapOf<Int, Int>()
        var incoming = 0
        for (level in levels) {
            val from = imported[level] ?: 0
            val requestedAway = verified[level] ?: 0
            val available = from.toLong() + incoming.toLong()
            if (requestedAway > available) {
                historyConsistent = false
                notes += "verified history exceeds the imported inventory at level $level; " +
                    "impossible upgrades are not counted as arrivals"
            }
            val applied =
                if (available < requestedAway.toLong()) available.toInt() else requestedAway
            boundedAway[level] = applied
            val raw = from - applied + incoming
            incoming = applied
            if (raw > 0) counts[level] = raw
        }
        return Expected(counts, notes, historyConsistent)
    }

    /**
     * True when one more verified upgrade away from [fromLevel] is physically
     * possible. The source level must actually have at least one piece left in
     * the bounded expected inventory.
     */
    fun canApplyVerifiedUpgrade(
        village: NormalizedVillage,
        progress: WallProgress,
        fromLevel: Int,
        count: Int = 1,
    ): Boolean {
        if (fromLevel < 1) return false
        if (count < 1) return false
        val expected = expectedAfterVerified(village, progress)
        if (!expected.historyConsistent) return false
        return (expected.counts[fromLevel] ?: 0) >= count
    }

    /** Pieces still below the maximum wall level for the village's town hall. */
    data class Remaining(
        /** Maximum wall level allowed by the imported town hall, or null if unknown. */
        val maxWallLevel: Int?,
        /** Expected pieces per level after verified upgrades. */
        val counts: Map<Int, Int>,
        /** Expected pieces in total, at every level. */
        val total: Int,
        /** Pieces not yet at [maxWallLevel]; the planner's "remaining" number. */
        val remaining: Int,
        /** Pieces already at the maximum level. */
        val atMaxLevel: Int,
    )

    /**
     * Recomputes the "remaining" figure after verified upgrades: every expected
     * piece below the town hall's maximum wall level. This is the number the
     * dashboard shows (imported total minus pieces already at max), derived only
     * from the immutable source snapshot plus the progress ledger.
     */
    fun remainingBelowMax(
        village: NormalizedVillage,
        progress: WallProgress,
        maxWallLevel: Int? = village.townHallLevel?.let { maxWallLevelForTownHall(it) },
    ): Remaining {
        val expected = expectedAfterVerified(village, progress)
        val total = expected.counts.values.sum()
        val atMax = maxWallLevel?.let { expected.counts[it] ?: 0 } ?: 0
        return Remaining(
            maxWallLevel = maxWallLevel,
            counts = expected.counts,
            total = total,
            remaining = (total - atMax).coerceAtLeast(0),
            atMaxLevel = atMax,
        )
    }

    /**
     * Maximum wall level for a given Town Hall level, based on validated
     * Clash of Clans game data. Returns null when the TH level is unknown or
     * outside the supported range. Never hardcodes TH17 values for every
     * account — the account's own imported TH level is used.
     */
    fun maxWallLevelForTownHall(townHallLevel: Int): Int? = when (townHallLevel) {
        1 -> 1
        2 -> 2
        3 -> 3
        4 -> 4
        5 -> 5
        6 -> 6
        7 -> 7
        8 -> 8
        9 -> 9
        10 -> 10
        11 -> 11
        12 -> 12
        13 -> 14
        14 -> 15
        15 -> 16
        16 -> 17
        17 -> 18
        else -> null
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
     * @param importedAtMillis retained for source compatibility. Staleness is
     *   derived from the export's own timestamp, never from local import time.
     */
    @Suppress("UNUSED_PARAMETER")
    fun reconcile(
        village: NormalizedVillage,
        progress: WallProgress,
        scanRows: List<WallCandidate>,
        importedAtMillis: Long,
        nowMillis: Long,
        scanComplete: Boolean,
        staleAfterMillis: Long = DEFAULT_STALE_AFTER_MILLIS,
        villageTag: String? = null,
        scanId: Long = 0L,
        sessionId: String? = null,
    ): VillageReconciliation {
        val expected = WallInventoryMath.expectedAfterVerified(village, progress)
        val notes = expected.notes.toMutableList()

        val exportedAtMillis = village.exportTimestampMillis
        val exportAgeMillis = nowMillis - exportedAtMillis
        val futureTimestamp = exportAgeMillis < -VillageExportParser.MAX_FUTURE_CLOCK_SKEW_MILLIS
        val stale = futureTimestamp || (staleAfterMillis >= 0 && exportAgeMillis > staleAfterMillis)
        if (futureTimestamp) {
            notes += "imported export timestamp is in the future (${ageLabel(-exportAgeMillis)} ahead)"
        } else if (stale) {
            notes += "imported export is stale (age ${ageLabel(exportAgeMillis)}; " +
                "threshold ${ageLabel(staleAfterMillis)})"
        }

        var coverageComplete = scanComplete
        if (!scanComplete) {
            notes += "scan did not demonstrate that it reached the bottom of the wall list"
        }

        val liveByLevel = sortedMapOf<Int, Int>()
        val observedLevels = sortedSetOf<Int>()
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
            observedLevels += row.level
            val count = row.count
            if (count == null) {
                // Unknown is not one. The row is observed evidence, but it
                // contributes no piece to the live inventory.
                coverageComplete = false
                notes += "row '${row.id}' at level ${row.level} has no wall count; the live quantity is unknown"
                continue
            }
            if (count <= 0) {
                // A zero/negative OCR count cannot be coerced to one either.
                coverageComplete = false
                notes += "row '${row.id}' at level ${row.level} has an invalid wall count ($count); the live quantity is unknown"
                continue
            }
            liveByLevel[row.level] = (liveByLevel[row.level] ?: 0) + count
            liveTotal += count
        }

        // First pass: raw comparisons.
        val raw = mutableMapOf<Int, LevelStatus>()
        for ((level, expectedCount) in expected.counts) {
            val live = liveByLevel[level]
            raw[level] = when {
                live != null && live < expectedCount -> LevelStatus.LIVE_LOWER
                live != null && live == expectedCount -> LevelStatus.MATCH
                live != null && expectedCount == 0 -> LevelStatus.UNEXPECTED_LEVEL
                live != null -> LevelStatus.LIVE_HIGHER
                expectedCount > 0 -> LevelStatus.NOT_SEEN
                else -> LevelStatus.MATCH
            }
        }
        for (level in liveByLevel.keys) {
            if (expected.counts[level] == null) raw[level] = LevelStatus.UNEXPECTED_LEVEL
        }
        // A level with an observed row but no readable count stays unknown.
        for (level in observedLevels) {
            if (liveByLevel.containsKey(level)) continue
            raw[level] = if (expected.counts.containsKey(level)) {
                LevelStatus.COUNT_UNREADABLE
            } else {
                LevelStatus.UNEXPECTED_LEVEL
            }
        }

        // Second pass: aggregation tolerance. A row whose count exceeds this
        // level by exactly the following level's expected pieces covers both,
        // but only a level with no independently observed row may be absorbed.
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
                val nextExpected = expected.counts[cursor]
                if (nextExpected == null || nextExpected <= 0) break
                if (absorbed.contains(cursor) || observedLevels.contains(cursor)) break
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

        val levels = (expected.counts.keys + observedLevels).sorted().map { level ->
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
                it.status == LevelStatus.NOT_SEEN ||
                it.status == LevelStatus.COUNT_UNREADABLE
        }
        if (liveTotal != expectedTotal) {
            notes += "total pieces differ: expected $expectedTotal, live $liveTotal"
        }
        if (scanRows.isEmpty()) {
            notes += "the scan read no wall rows"
        }
        val uncertain = !coverageComplete || stale || hardIssues || progress.uncertain ||
            !expected.historyConsistent || liveTotal != expectedTotal || scanRows.isEmpty()

        return VillageReconciliation(
            levels = levels,
            expectedTotal = expectedTotal,
            liveDetectedTotal = liveTotal,
            verifiedTotal = progress.totalVerifiedUpgrades,
            coverageComplete = coverageComplete,
            staleImport = stale,
            uncertain = uncertain,
            historyConsistent = expected.historyConsistent,
            profileProgressUncertain = progress.uncertain,
            villageTag = villageTag,
            scanId = scanId,
            sessionId = sessionId,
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
