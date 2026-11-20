package com.clahbot.walls.village

import com.clahbot.game.GameState
import com.clahbot.walls.AutoWallsScan
import com.clahbot.walls.AutoWallsScanReport
import com.clahbot.walls.DryRunDecision
import com.clahbot.walls.WallCandidate
import com.clahbot.walls.WallLogic
import com.clahbot.walls.WallRowState
import com.clahbot.walls.WallTriggerConfig
import java.util.Locale

/** One named precondition of an upgrade authorization. */
data class AuthorizationCheck(
    val name: String,
    val passed: Boolean,
    val detail: String,
)

/**
 * Result of [WallUpgradeAuthorization.authorize].
 *
 * Every precondition is retained, not only the first failure, so the dashboard
 * can show the whole picture and a test can assert one rule without depending
 * on evaluation order. [blockReason] is the first failure in a human sentence.
 */
data class AuthorizationDecision(
    val allowed: Boolean,
    val checks: List<AuthorizationCheck>,
    val blockReason: String?,
) {
    val passedChecks: List<AuthorizationCheck> get() = checks.filter { it.passed }
    val failedChecks: List<AuthorizationCheck> get() = checks.filter { !it.passed }
}

/**
 * Everything the authorization needs, all of it already observed.
 *
 * [buildersConfirmed] is deliberately a manual input: the brief forbids
 * inferring builder availability from timers or helpers, so detection alone
 * never authorizes a tap.
 */
data class UpgradeAuthorizationRequest(
    val report: AutoWallsScanReport,
    /** The exact row the caller intends to tap. */
    val candidate: WallCandidate,
    /** Priority queue computed from the same profile and scan. */
    val plan: WallQueuePlan,
    val verification: ProfileVerification,
    /** Tag of the profile the session was started with (may equal [verification]'s). */
    val sessionProfileTag: String?,
    /** User confirmed a free regular builder; never inferred. */
    val buildersConfirmed: Boolean,
    val reserves: WallTriggerConfig = WallTriggerConfig(),
    /**
     * The screen state the runtime expects for a wall-list tap. `AutoWallsScanReport`
     * stores `GameState.name`, and the Buildings & Heroes list is `UPGRADE_PANEL`.
     */
    val requiredScreenState: String = GameState.UPGRADE_PANEL.name,
)

/**
 * The single upgrade authorization used by both the live path and the dry run
 * (Round 3.5 Stage C, JVM-pure).
 *
 * It verifies, in the brief's terms: row identity, level, cost, resource, live
 * balance, reserve, profile, priority and screen state. It also refuses gems,
 * Goblin-builder offers and any non-gold/elixir row. "Dry run" is not a
 * different rule set — it is this function without a caller that taps.
 *
 * There is no device, no gesture and no Android call in this file; it only
 * compares values that were already captured.
 */
object WallUpgradeAuthorization {

    /** Screen confidence below this is not treated as a known screen. */
    const val MIN_SCREEN_CONFIDENCE = 0.6f

    fun authorize(request: UpgradeAuthorizationRequest): AuthorizationDecision {
        val checks = mutableListOf<AuthorizationCheck>()
        fun check(name: String, passed: Boolean, detail: String) {
            checks += AuthorizationCheck(name, passed, detail)
        }

        val report = request.report
        val row = request.candidate
        val plan = request.plan
        val head = plan.head
        val currency = row.currency.lowercase(Locale.US)

        // --- profile identity -------------------------------------------------
        val activeTag = PlayerTags.normalize(request.verification.activeTag)
        val sessionTag = PlayerTags.normalize(request.sessionProfileTag)
        val planTag = PlayerTags.normalize(plan.villageTag)

        check(
            "profile selected",
            activeTag != null,
            if (activeTag != null) "active profile $activeTag" else "no imported profile selected",
        )
        check(
            "profile verified",
            request.verification.authorizesSession,
            request.verification.label,
        )
        check(
            "profile matches plan",
            activeTag != null && planTag != null && activeTag == planTag,
            if (activeTag == planTag) "active profile is the planned village"
            else "active profile $activeTag is not the planned village $planTag",
        )
        check(
            "session tag matches plan",
            sessionTag != null && planTag != null && sessionTag == planTag,
            if (sessionTag == planTag) "session started on the planned village"
            else "session profile $sessionTag is not the planned village $planTag",
        )

        // --- scan/frame binding ----------------------------------------------
        check(
            "scan binding",
            plan.scanId <= 0L || report.scanId <= 0L || plan.scanId == report.scanId,
            if (plan.scanId <= 0L || report.scanId <= 0L) "no scan id to compare"
            else "plan scan ${plan.scanId} vs report scan ${report.scanId}",
        )
        check(
            "frame captured",
            report.captured,
            if (report.captured) "frame captured ${report.frameWidth}×${report.frameHeight}"
            else "no frame was captured",
        )
        check(
            "game foreground",
            report.foregroundPackage == AutoWallsScan.GAME_PACKAGE,
            "foreground ${report.foregroundPackage ?: "unknown"}",
        )

        // --- screen state -----------------------------------------------------
        val state = GameState.values().firstOrNull { it.name == report.screenState }
        check(
            "screen known and safe",
            state != null && !WallLogic.unsafeDuringRun(state),
            when {
                state == null -> "screen state '${report.screenState}' is not recognised"
                WallLogic.unsafeDuringRun(state) -> "screen ${state.name} is unsafe during a run"
                else -> "screen ${state.name}"
            },
        )
        check(
            "screen matches expectation",
            state != null && state.name == request.requiredScreenState,
            if (state?.name == request.requiredScreenState) "screen is ${request.requiredScreenState}"
            else "screen ${state?.name ?: "unknown"} is not ${request.requiredScreenState}",
        )
        check(
            "screen confidence",
            report.screenConfidence >= MIN_SCREEN_CONFIDENCE,
            "screen confidence ${format(report.screenConfidence)} (minimum ${format(MIN_SCREEN_CONFIDENCE)})",
        )

        // --- priority target --------------------------------------------------
        check(
            "priority target",
            head != null,
            head?.let { "queue head is level ${it.level} → ${it.targetLevel}" }
                ?: "the priority queue has no eligible target",
        )

        // --- row identity -----------------------------------------------------
        check(
            "row identified",
            row.state == WallRowState.IDENTIFIED && row.id.isNotBlank() && row.level > 0,
            "row ${row.id.ifBlank { "?" }} is ${row.state.label} at level ${row.level}",
        )
        check(
            "row is the selected row on the frame",
            report.selected?.id == row.id,
            "authorizing ${row.id} while the frame selected ${report.selected?.id ?: "nothing"}",
        )

        // --- level and priority ----------------------------------------------
        check(
            "level matches queue",
            head != null && row.level == head.level,
            "row level ${row.level} vs queue level ${head?.level}",
        )
        check(
            "priority honoured",
            head != null && row.level == head.level && head.eligible,
            if (head != null && head.eligible) "row is the queue's eligible head"
            else "row is not the queue's eligible head",
        )

        // --- cost and resource ------------------------------------------------
        check(
            "cost matches queue",
            head != null && head.price != null && row.price > 0L && row.price == head.price,
            "row price ${row.price} vs queue price ${head?.price ?: "unknown"}",
        )
        check(
            "resource is gold or elixir",
            currency == "gold" || currency == "elixir",
            "row currency '${row.currency}'",
        )
        check(
            "resource matches queue",
            head != null && head.currency == currency,
            "row currency $currency vs queue currency ${head?.currency ?: "unknown"}",
        )
        check(
            "row confidence",
            row.confidence >= report.minConfidence,
            "confidence ${format(row.confidence)} (minimum ${format(report.minConfidence)})",
        )

        // --- live balance and reserve ----------------------------------------
        val balance = when (currency) {
            "gold" -> report.goldBalance
            "elixir" -> report.elixirBalance
            else -> null
        }
        val stale = when (currency) {
            "gold" -> report.goldStale
            "elixir" -> report.elixirStale
            else -> true
        }
        check(
            "live balance",
            balance != null && !stale,
            when {
                balance == null -> "$currency balance not readable"
                stale -> "$currency balance is stale (not read on this frame)"
                else -> "$currency balance $balance"
            },
        )

        val reserve = if (currency == "gold") {
            request.reserves.goldReserve
        } else {
            request.reserves.elixirReserve
        }
        val threshold = if (currency == "gold") {
            request.reserves.goldThreshold
        } else {
            request.reserves.elixirThreshold
        }
        val gross = balance
        val after = gross?.let { it - row.price }
        check(
            "threshold",
            gross != null && gross >= threshold,
            if (gross == null) "$currency balance not readable"
            else "$currency $gross vs threshold $threshold",
        )
        check(
            "reserve",
            after != null && after >= reserve,
            if (gross == null || after == null) "$currency balance not readable"
            else "$currency $gross - ${row.price} = $after (reserve $reserve)",
        )

        // --- builder and offer safety ---------------------------------------
        check(
            "builder confirmed",
            request.buildersConfirmed,
            if (request.buildersConfirmed) "builder confirmed free by the user"
            else "builder availability not manually confirmed",
        )
        check(
            "no Goblin-builder offer",
            !report.builderGoblinOffer,
            if (report.builderGoblinOffer) "a Goblin-builder offer is on screen; never use it"
            else "no Goblin-builder offer",
        )

        val firstFailure = checks.firstOrNull { !it.passed }
        return AuthorizationDecision(
            allowed = firstFailure == null,
            checks = checks.toList(),
            blockReason = firstFailure?.let { "${it.name}: ${it.detail}" },
        )
    }

    private fun format(value: Float): String = String.format(Locale.US, "%.2f", value)
}

/**
 * The dry run: exactly [WallUpgradeAuthorization.authorize], formatted for the
 * panel, with no tap anywhere in the file.
 *
 * A pass says what the live path *would* do; a failure says why it would do
 * nothing. Because both paths call the same function, the dry run can never
 * advertise an upgrade the runtime would refuse.
 */
object AutoWallsPlannedDryRun {

    fun decide(request: UpgradeAuthorizationRequest): DryRunDecision {
        val decision = WallUpgradeAuthorization.authorize(request)
        if (!decision.allowed) {
            return DryRunDecision(false, "blocked: ${decision.blockReason}")
        }
        val head = request.plan.head
        val target = head?.let {
            "level ${it.level} → ${it.targetLevel} (${it.remaining} piece(s) left) " +
                "at ${it.price} ${it.currency}"
        } ?: "the queue target"
        return DryRunDecision(
            wouldUpgrade = true,
            text = "would upgrade $target — dry run, tap suppressed",
        )
    }

    /** One-line explanation of the first failed check, for logs. */
    fun summary(decision: AuthorizationDecision): String =
        if (decision.allowed) {
            "authorized (${decision.passedChecks.size} checks)"
        } else {
            "refused: ${decision.blockReason}"
        }
}
