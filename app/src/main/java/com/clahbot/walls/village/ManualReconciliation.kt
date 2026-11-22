package com.clahbot.walls.village

/**
 * A reviewable proposal that explains a live/expected difference as N manual
 * upgrades at one level, observed between two complete scans.
 *
 * The proposal carries no authorization: nothing is written to the progress
 * ledger until the user confirms it, and even then it is stored as a MANUAL
 * event, never as a machine-verified automated one.
 */
data class ManualUpgradeProposal(
    val fromLevel: Int,
    val targetLevel: Int,
    /** Number of pieces that moved; at least one. */
    val count: Int,
    /** Expected/live pieces at [fromLevel] before the difference. */
    val fromExpected: Int,
    val fromLive: Int,
    /** Expected/live pieces at [targetLevel] before the difference. */
    val toExpected: Int,
    val toLive: Int,
    val villageTag: String?,
    val scanId: Long,
    val sessionId: String?,
    val notes: List<String>,
) {
    /**
     * Stable idempotency id for this exact observation. Confirming the same
     * proposal twice can never double-count the pieces.
     */
    val eventId: String
        get() = "manual:${villageTag ?: "unknown"}:$scanId:$fromLevel:$count"

    val summary: String
        get() = "$count piece(s) at level $fromLevel appear upgraded to $targetLevel " +
            "($fromLive live vs $fromExpected expected, $toLive vs $toExpected)"
}

/**
 * Turns one [VillageReconciliation] into a manual-upgrade proposal, or refuses.
 *
 * The difference is only explainable when it is exactly "N pieces left level L
 * and N arrived at L+1" and every other level still matches. Anything else —
 * two independent transfers, a drop that never arrived, an unreadable count, an
 * incomplete scan, a stale import, an inconsistent history — is ambiguous and
 * produces no proposal. Ambiguity never mutates the ledger.
 */
object ManualReconciliation {

    sealed interface Result {
        data class Proposal(val proposal: ManualUpgradeProposal) : Result
        data class None(val reason: String) : Result
        data class Ambiguous(val reason: String, val levels: List<Int> = emptyList()) : Result
    }

    fun propose(reconciliation: VillageReconciliation?): Result {
        reconciliation ?: return Result.None("no completed scan to reconcile against")
        if (!reconciliation.coverageComplete) {
            return Result.None("the scan did not cover the whole wall list; a manual difference cannot be trusted")
        }
        if (reconciliation.staleImport) {
            return Result.None("the imported export is stale; re-import before reconciling")
        }
        if (!reconciliation.historyConsistent) {
            return Result.None("verified history exceeds the imported inventory; fix the ledger first")
        }
        if (reconciliation.profileProgressUncertain) {
            return Result.None("persisted profile progress is uncertain; re-import before reconciling")
        }
        val levels = reconciliation.levels
        if (levels.isEmpty()) return Result.None("the scan read no wall rows")

        val unexplained = levels.filter { level ->
            level.status in setOf(
                LevelStatus.NOT_SEEN,
                LevelStatus.UNEXPECTED_LEVEL,
                LevelStatus.COUNT_UNREADABLE,
            )
        }
        if (unexplained.isNotEmpty()) {
            return Result.Ambiguous(
                "levels ${unexplained.joinToString(", ") { it.level.toString() }} were not read reliably; " +
                    "the difference is ambiguous",
                unexplained.map { it.level },
            )
        }

        val lower = levels.filter { it.status == LevelStatus.LIVE_LOWER }
        val higher = levels.filter { it.status == LevelStatus.LIVE_HIGHER }

        if (lower.isEmpty() && higher.isEmpty()) {
            return Result.None("live inventory matches the expected inventory")
        }
        if (lower.isEmpty() || higher.isEmpty()) {
            return Result.Ambiguous(
                "pieces disappeared or appeared without a matching transfer between levels",
                (lower + higher).map { it.level },
            )
        }
        if (lower.size > 1 || higher.size > 1) {
            return Result.Ambiguous(
                "more than one level changed; a manual upgrade cannot be inferred from this scan",
                (lower + higher).map { it.level },
            )
        }

        val from = lower.single()
        val to = higher.single()
        if (to.level != from.level + 1) {
            return Result.Ambiguous(
                "level ${from.level} lost pieces but level ${to.level} gained them; " +
                    "only an adjacent L→L+1 transfer is a wall upgrade",
                listOf(from.level, to.level),
            )
        }
        val left = from.expected - (from.liveDetected ?: return Result.None("level ${from.level} has no readable count"))
        val arrived = (to.liveDetected ?: return Result.None("level ${to.level} has no readable count")) - to.expected
        if (left != arrived || left <= 0) {
            return Result.Ambiguous(
                "level ${from.level} lost $left piece(s) but level ${to.level} gained $arrived; " +
                    "the difference is not a clean transfer",
                listOf(from.level, to.level),
            )
        }
        if (reconciliation.liveDetectedTotal != reconciliation.expectedTotal) {
            return Result.Ambiguous(
                "totals differ (live ${reconciliation.liveDetectedTotal} vs expected " +
                    "${reconciliation.expectedTotal}); pieces may be missing",
                listOf(from.level, to.level),
            )
        }

        val notes = listOf(
            "scan ${reconciliation.scanId} shows $left piece(s) moved from level ${from.level} to ${to.level}",
            "confirming stores a MANUAL event; the imported JSON is never modified",
        )
        return Result.Proposal(
            ManualUpgradeProposal(
                fromLevel = from.level,
                targetLevel = to.level,
                count = left,
                fromExpected = from.expected,
                fromLive = from.liveDetected ?: from.expected,
                toExpected = to.expected,
                toLive = to.liveDetected ?: to.expected,
                villageTag = reconciliation.villageTag,
                scanId = reconciliation.scanId,
                sessionId = reconciliation.sessionId,
                notes = notes,
            )
        )
    }
}