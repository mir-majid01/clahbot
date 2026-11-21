package com.clahbot.walls.village

import com.clahbot.walls.AutoWallsScanReport
import com.clahbot.walls.ScanOutcome

/**
 * What the planner is allowed to believe about one stored scan.
 *
 * The planner consumes a scan produced by the floating controller, not by this
 * screen. Three facts decide whether that scan may be applied to the active
 * profile:
 *
 *  1. **Identity** — the scan carries the player tag that was active when it
 *     ran, and that tag must equal the active profile. A report without an
 *     identity (written before identity tracking, or produced with no profile
 *     selected) never matches: the planner cannot know whose village it read.
 *  2. **Completeness** — only a captured scan that provably reached the bottom
 *     and concluded as detected/verified-empty counts. Partial scans, safety
 *     aborts, unreadable frames and unconfirmed bottoms are displayed but never
 *     authorize a plan.
 *  3. **Freshness** — a scan older than [STALE_AFTER_MILLIS] is stale. The
 *     inventory may have changed since; re-scan instead of applying it.
 *
 * This type is pure: no Android, no device, no authorization to tap. Even when
 * [authorizesPlan] is true the planner remains a read-only preview — builder
 * authority is separate and stays `Unknown` without validated evidence.
 */
data class PlannerScanEvidence(
    val scanId: Long,
    val atMillis: Long,
    val profileTag: String?,
    val outcome: ScanOutcome,
    val captured: Boolean,
    val bottomReached: Boolean,
    val rows: Int,
    val identifiedRows: Int,
) {

    /** True only when the scan names a profile and it is the active one. */
    fun profileMatches(activeTag: String?): Boolean {
        val scanTag = profileTag?.let(PlayerTags::normalize) ?: return false
        val active = activeTag?.let(PlayerTags::normalize) ?: return false
        return scanTag == active
    }

    /** A missing timestamp is treated as stale, never as brand new. */
    fun isStale(nowMillis: Long): Boolean =
        atMillis <= 0L || nowMillis - atMillis > STALE_AFTER_MILLIS

    /** Only a captured, bottom-proven scan with a conclusive outcome counts. */
    val isComplete: Boolean
        get() = captured &&
            bottomReached &&
            (outcome == ScanOutcome.ROWS_DETECTED || outcome == ScanOutcome.VERIFIED_EMPTY)

    /**
     * The single gate the planner uses before building a plan. Identity,
     * completeness and freshness must all hold; anything else is a refusal.
     */
    fun authorizesPlan(activeTag: String?, nowMillis: Long): Boolean =
        profileMatches(activeTag) && isComplete && !isStale(nowMillis)

    /** Short, user-facing reason the scan cannot be applied, or null when it can. */
    fun refusalReason(activeTag: String?, nowMillis: Long): String? = when {
        profileTag == null ->
            "This scan has no recorded account identity, so it cannot be applied to any profile. Run a new scan with the profile selected."
        !profileMatches(activeTag) ->
            "This scan belongs to $profileTag, not to the active profile " +
                "${activeTag ?: "(none selected)"}. Nothing from it will be applied."
        isStale(nowMillis) ->
            "This scan is ${ageLabel(atMillis, nowMillis)} old. The wall list may have changed — run a new scan."
        !captured ->
            "The scan did not capture the wall list, so it holds no usable rows."
        !bottomReached ->
            "The scan did not prove it reached the bottom of the wall list, so it is incomplete."
        outcome != ScanOutcome.ROWS_DETECTED && outcome != ScanOutcome.VERIFIED_EMPTY ->
            "The scan ended as ${outcome.label.lowercase()}, which cannot authorize a plan."
        else -> null
    }

    fun identityLabel(activeTag: String?): String = when {
        profileTag == null -> "Unknown account"
        activeTag == null -> "No active profile"
        profileMatches(activeTag) -> "Matches active profile"
        else -> "Different account"
    }

    val completenessLabel: String
        get() = when {
            isComplete -> "Complete — bottom reached"
            !captured -> "Incomplete — no capture"
            !bottomReached -> "Incomplete — bottom not proven"
            else -> "Incomplete — ${outcome.label}"
        }

    companion object {
        /**
         * A scan older than this is marked stale. Scans are cheap and the wall
         * list changes after every upgrade, so the window is deliberately short.
         */
        const val STALE_AFTER_MILLIS: Long = 15L * 60L * 1000L

        fun from(report: AutoWallsScanReport): PlannerScanEvidence = PlannerScanEvidence(
            scanId = report.scanId,
            atMillis = report.at,
            profileTag = report.profileTag,
            outcome = report.outcome,
            captured = report.captured,
            bottomReached = report.bottomReached,
            rows = report.candidates.size,
            identifiedRows = report.identifiedRows,
        )

        /** `just now`, `42s ago`, `3m ago`, `2h ago`, `4d ago`. */
        fun ageLabel(atMillis: Long, nowMillis: Long): String {
            if (atMillis <= 0L) return "unknown"
            val age = (nowMillis - atMillis).coerceAtLeast(0L)
            return when {
                age < 5_000L -> "just now"
                age < 60_000L -> "${age / 1_000L}s ago"
                age < 3_600_000L -> "${age / 60_000L}m ago"
                age < 86_400_000L -> "${age / 3_600_000L}h ago"
                else -> "${age / 86_400_000L}d ago"
            }
        }
    }
}

/** Human-readable scan outcome (kept out of the persistence enum). */
val ScanOutcome.label: String
    get() = when (this) {
        ScanOutcome.ROWS_DETECTED -> "Rows detected"
        ScanOutcome.VERIFIED_EMPTY -> "Verified empty"
        ScanOutcome.WALL_LIKE_UNCERTAIN -> "Wall-like rows unconfirmed"
        ScanOutcome.UNREADABLE -> "Unreadable viewport"
        ScanOutcome.PARTIAL_SCAN -> "Partial scan"
        ScanOutcome.SCREEN_ABORT -> "Screen changed — aborted"
        ScanOutcome.BOTTOM_UNCONFIRMED -> "Bottom unconfirmed"
    }
