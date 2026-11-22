package com.clahbot.walls.village

import com.clahbot.walls.AutoWallsScanReport
import com.clahbot.walls.WallSelectionConfig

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
data class VillageLiveScanEvidence internal constructor(
    val session: VillageLiveScanSession,
    val report: AutoWallsScanReport,
    val selection: WallSelectionConfig,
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
        val progressUncertain = state.profiles
            .firstOrNull { it.tag == state.activeTag }
            ?.progress
            ?.uncertain == true
        val priorityText = when {
            progressUncertain ->
                "blocked · profile progress is uncertain"
            runtime.reconciliation?.uncertain == true ->
                "blocked · live inventory is stale or inconsistent"
            head != null ->
                "L${head.level} → ${head.targetLevel} · ${head.remaining} piece(s) left"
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
            refusal = refusal,
        )
    }
}
