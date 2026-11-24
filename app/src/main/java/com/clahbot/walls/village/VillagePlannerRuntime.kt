package com.clahbot.walls.village

import com.clahbot.walls.AutoWallsScanReport
import com.clahbot.walls.TargetFollowReport
import com.clahbot.walls.TargetFollowStatus
import com.clahbot.walls.TargetMode
import com.clahbot.walls.WallSelectionConfig
import com.clahbot.walls.WallSelectionStrategy

/**
 * Opaque, process-session identity for one live wall scan.
 *
 * The repository creates this token immediately before the current read-only
 * scan. A report captured before the session started, or published with a
 * superseded token, cannot become current live evidence.
 */
data class VillageLiveScanSession internal constructor(
    val id: String,
    val startedAtMillis: Long,
)

/**
 * One live scan together with the session and selection that produced it.
 *
 * The wrapper is created only when the repository accepts a report. Keeping
 * the report and session in one value prevents a report from one session
 * being paired later with a plan or reconciliation from another session.
 */
/**
 * A target the user explicitly pinned before scanning. It carries only the
 * identity the profile can honestly know (level and expected piece count);
 * price/currency are learned from the scan when visible.
 */
data class ExplicitTarget(
    val level: Int,
    val count: Int?,
    val selectedAtMillis: Long,
) {
    val label: String get() = "L$level" + (count?.let { " x$it" } ?: "")
}

data class VillageLiveScanEvidence internal constructor(
    val session: VillageLiveScanSession,
    val report: AutoWallsScanReport,
    val selection: WallSelectionConfig,
)

/**
 * Result of the dry-run target re-acquisition for the current live scan.
 *
 * This is session evidence, not authorization: it records whether the planned
 * row was found again on a FRESH frame and which post-identity checks blocked
 * it. It is shown in diagnostics and never enables a tap.
 */
data class ReacquisitionDiagnostic(
    val sessionId: String,
    val scanId: Long,
    val profileTag: String,
    val atMillis: Long,
    /** True when the planned row was found exactly once with unchanged identity. */
    val acquired: Boolean,
    /** True only when the row identity and every affordability/builder check passed. */
    val ready: Boolean,
    val level: Int?,
    val rowId: String?,
    val rowCount: Int?,
    val price: Long?,
    val currency: String?,
    val detail: String,
    /** Exact refusal reason when [acquired] is false. */
    val refusal: String? = null,
    val blockers: List<String> = emptyList(),
    /** EXPLICIT or PRIORITY; null for legacy diagnostics. */
    val mode: TargetMode? = null,
    /** Follow status that produced the fresh frame (FOUND on any acquisition). */
    val discovery: TargetFollowStatus? = null,
    /** True when the traversal stopped before the bottom to follow the row. */
    val stoppedEarly: Boolean = false,
    /** Viewport where the target was proven. */
    val viewport: Int? = null,
    /** False in every current build; no re-acquisition path taps. */
    val tapped: Boolean = false,
)

/**
 * Session-only planner state derived from the active village profile and the
 * latest read-only scan. It is deliberately not persisted with the profile:
 * imported JSON is a snapshot, while scan and authorization evidence belongs
 * to the current session.
 */
data class VillagePlannerRuntime(
    val liveScanSession: VillageLiveScanSession? = null,
    val sessionSpend: UpgradeSessionSpendLedger? = null,
    val scanEvidence: VillageLiveScanEvidence? = null,
    val reconciliation: VillageReconciliation? = null,
    val plan: WallQueuePlan? = null,
    val authorization: AuthorizationDecision? = null,
    /** Target the user pinned for the next scan, cleared on profile switch. */
    val explicitTarget: ExplicitTarget? = null,
    /** Evidence of the last target-following traversal (explicit or priority). */
    val targetFollow: TargetFollowReport? = null,
    /** Dry-run fresh-frame re-acquisition of the plan's head row, when run. */
    val reacquisition: ReacquisitionDiagnostic? = null,
    val lastRefusal: String? = null,
    val updatedAtMillis: Long = 0L,
) {
    val liveScanSessionId: String? get() = liveScanSession?.id
    val scan: AutoWallsScanReport? get() = scanEvidence?.report
    val selection: WallSelectionConfig get() = scanEvidence?.selection ?: WallSelectionConfig()
}

/** Compact controller-facing status derived from the shared repository flow. */
data class VillagePlannerStatus(
    val profile: String,
    val verification: String,
    val scan: String,
    val priority: String,
    val targeting: String,
    val refusal: String,
)

/**
 * Converts the one shared repository state into short labels for the dashboard
 * and floating controller. Both surfaces must use this presenter so they cannot
 * disagree about the selected profile, verification, priority or last refusal.
 */
object VillagePlannerPresenter {

    /**
     * Returns the level order shown by both planner surfaces.
     *
     * Before a live scan exists, the saved per-profile custom order is shown so
     * the user can edit it without inventing prices. Once a scan exists, the
     * shared queue's exact runtime order is shown instead; it already applies
     * the custom order to eligible levels and the configured strategy to the
     * remainder.
     */
    fun priorityOrder(state: VillageProfileRepository.State): List<Int> {
        val profile = state.profiles.firstOrNull { it.tag == state.activeTag } ?: return emptyList()
        val expectedLevels = WallInventoryMath
            .expectedAfterVerified(profile.village, profile.progress)
            .counts
            .keys
            .sorted()
        val preferred = profile.priorityOrder.filter { it in expectedLevels }
        val runtimeOrder = state.runtime.plan
            ?.items
            ?.map { it.level }
            ?.filter { it in expectedLevels }
            ?.distinct()
        return if (state.runtime.scan != null && runtimeOrder != null) {
            runtimeOrder + expectedLevels.filter { it !in runtimeOrder }
        } else {
            preferred + expectedLevels.filter { it !in preferred }
        }
    }

    fun status(state: VillageProfileRepository.State): VillagePlannerStatus {
        val runtime = state.runtime
        val scanText = runtime.scan?.let { scan ->
            val coverage = if (scan.bottomReached) "complete" else "incomplete"
            buildString {
                append(scan.candidates.size)
                append(" wall row(s) · ")
                append(coverage)
                append(" scan")
                scan.reason?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
            }
        } ?: "no live scan"

        val head = runtime.plan?.head
        val reacquisition = runtime.reacquisition
        val progressUncertain = state.profiles
            .firstOrNull { it.tag == state.activeTag }
            ?.progress
            ?.uncertain == true
        val priorityText = when {
            progressUncertain ->
                "blocked · profile progress is uncertain"
            runtime.reconciliation?.uncertain == true ->
                "blocked · live inventory is stale or inconsistent"
            head != null && reacquisition == null ->
                "L${head.level} → ${head.targetLevel} · awaiting dry-run re-acquisition"
            head != null && reacquisition?.acquired == true && reacquisition?.ready == true ->
                "L${head.level} → ${head.targetLevel} · row re-acquired (dry run)"
            head != null && reacquisition?.acquired == true ->
                "L${head.level} → ${head.targetLevel} · not ready: " +
                    (reacquisition?.blockers?.firstOrNull() ?: "blocked")
            head != null ->
                "L${head.level} → ${head.targetLevel} · re-acquisition refused: " +
                    (reacquisition?.refusal ?: "unknown")
            else -> "no eligible live target"
        }

        val refusal = runtime.lastRefusal
            ?: sessionRefusalReason(state.verification)
            ?: "not blocked"

        return VillagePlannerStatus(
            profile = state.activeTag ?: "no profile selected",
            verification = state.verification.label,
            scan = scanText,
            priority = priorityText,
            targeting = targetingText(state),
            refusal = refusal,
        )
    }

    /**
     * Targeting mode, strategy, follow state and the dry-run banner, in one
     * compact line shared by the controller and dashboard.
     */
    fun targetingText(state: VillageProfileRepository.State): String {
        val runtime = state.runtime
        val follow = runtime.targetFollow
        val mode = runtime.reacquisition?.mode ?: follow?.mode
        val explicit = runtime.explicitTarget
        val strategy = strategyLabel(runtime.selection.strategy)
        return buildString {
            when {
                mode == com.clahbot.walls.TargetMode.EXPLICIT ->
                    append("EXPLICIT ").append(follow?.let { "L${it.level}" } ?: explicit?.label ?: "target")
                mode == com.clahbot.walls.TargetMode.PRIORITY ->
                    append("PRIORITY ").append(strategy)
                explicit != null ->
                    append("EXPLICIT ").append(explicit.label).append(" queued for next scan")
                else -> append("PRIORITY ").append(strategy).append(" (next complete scan)")
            }
            runtime.scan?.let { scan ->
                append(if (scan.bottomReached) " · list complete" else " · stopped early")
            }
            follow?.let { report ->
                append(" · ").append(followLabel(report.status))
                if (report.viewport > 0) append(" at viewport ").append(report.viewport)
            }
            append(" · DRY RUN — NO WALL TAPS")
        }
    }

    private fun strategyLabel(strategy: WallSelectionStrategy): String = when (strategy) {
        WallSelectionStrategy.CHEAPEST_FIRST -> "cheapest first"
        WallSelectionStrategy.HIGHEST_LEVEL_FIRST -> "highest level"
        WallSelectionStrategy.LOWEST_LEVEL_FIRST -> "lowest level"
        WallSelectionStrategy.FIRST_IN_LIST -> "list order"
        WallSelectionStrategy.CUSTOM -> "custom order"
    }

    private fun followLabel(status: TargetFollowStatus): String = when (status) {
        TargetFollowStatus.SEARCHING -> "searching"
        TargetFollowStatus.FOUND -> "target found"
        TargetFollowStatus.AMBIGUOUS -> "target ambiguous"
        TargetFollowStatus.IDENTITY_CHANGED -> "target identity changed"
        TargetFollowStatus.LOST -> "target lost"
        TargetFollowStatus.NOT_FOUND -> "target not found"
        TargetFollowStatus.UNREADABLE -> "target not proven (unreadable)"
    }
}
