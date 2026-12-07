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
    /** Report and live-session identity accepted together by the repository. */
    val evidence: VillageLiveScanEvidence,
    /**
     * Internal, stable identity of the selected imported profile (the stored
     * normalized tag). This — not the optional OCR check — is what binds the
     * request to the planned village.
     */
    val profileId: String,
    /** The exact row the caller intends to tap. */
    val candidate: WallCandidate,
    /** Priority queue computed from the same profile and scan. */
    val plan: WallQueuePlan,
    /** Live-vs-profile reconciliation computed from the same scan. */
    val reconciliation: VillageReconciliation? = null,
    /**
     * Optional "last tag check" telemetry for the profile card. It is retained
     * so a mismatch can be shown, but it never authorizes or blocks a tap.
     */
    val verification: ProfileVerification,
    /** Tag of the profile the session was started with (telemetry only). */
    val sessionProfileTag: String?,
    /** User confirmed a free regular builder; never inferred. */
    val buildersConfirmed: Boolean,
    /** Actual Allow Wall Tapping setting for this request; never inferred here. */
    val tappingEnabled: Boolean = false,
    /**
     * Wall-clock reference at the moment authorization is evaluated. It is
     * required so an observation that was current when first published cannot
     * authorize a later, stale screen state.
     */
    val observedAtMillis: Long? = null,
    /** Cumulative spend ledger for this live session; absent means refuse. */
    val sessionSpend: UpgradeSessionSpendLedger? = null,
    /** Stable idempotency identifier for the upgrade event being authorized. */
    val upgradeEventId: String? = null,
    /** User-pinned level order; when set, a pinned level may be authorized even if the frame selected another row. */
    val preferredLevels: List<Int> = emptyList(),
    val reserves: WallTriggerConfig = WallTriggerConfig(),
    /**
     * The screen state the runtime expects for a wall-list tap. `AutoWallsScanReport`
     * stores `GameState.name`, and the Buildings & Heroes list is `UPGRADE_PANEL`.
     */
    val requiredScreenState: String = GameState.UPGRADE_PANEL.name,
) {
    val report: AutoWallsScanReport get() = evidence.report
}

/**
 * The single upgrade authorization used by both the live path and the dry run
 * (Round 3.5 Stage C, JVM-pure).
 *
 * It verifies, in the brief's terms: row identity, level, cost, resource, live
 * balance, cumulative session reserve, profile, priority and screen state. It also refuses gems,
 * Goblin-builder offers and any non-gold/elixir row. "Dry run" is not a
 * different rule set — it is this function without a caller that taps, including
 * the Allow Wall Tapping gate.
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
        // Round 4.2: identity is the internal profile id, not the optional
        // player-tag OCR. A failed or mismatched tag check is display telemetry
        // and must never authorize or block a tap.
        val profileId = PlayerTags.normalize(request.profileId)
        val planTag = PlayerTags.normalize(plan.villageTag)

        check(
            "profile selected",
            profileId != null,
            if (profileId != null) "active profile $profileId" else "no imported profile selected",
        )
        check(
            "profile matches plan",
            profileId != null && planTag != null && profileId == planTag,
            if (profileId == planTag) "active profile is the planned village"
            else "active profile $profileId is not the planned village $planTag",
        )

        // --- scan/frame binding ----------------------------------------------
        check(
            "scan binding",
            plan.scanId > 0L && report.scanId > 0L && plan.scanId == report.scanId,
            if (plan.scanId <= 0L || report.scanId <= 0L) "a positive scan id is required"
            else "plan scan ${plan.scanId} vs report scan ${report.scanId}",
        )
        val liveSessionId = request.evidence.session.id.takeIf { it.isNotBlank() }
        check(
            "live scan session binding",
            liveSessionId != null && plan.sessionId == liveSessionId,
            when {
                liveSessionId == null -> "no live-scan session identity was supplied"
                plan.sessionId != liveSessionId -> "plan session ${plan.sessionId} vs live session $liveSessionId"
                else -> "plan is bound to live session $liveSessionId"
            },
        )
        val evidenceSession = request.evidence.session
        check(
            "live scan report session binding",
            report.at >= evidenceSession.startedAtMillis,
            "report timestamp ${report.at} vs session start ${evidenceSession.startedAtMillis}",
        )
        val observedAtMillis = request.observedAtMillis
        check(
            "observation fresh",
            observedAtMillis != null &&
                report.at <= observedAtMillis + VillageExportParser.MAX_FUTURE_CLOCK_SKEW_MILLIS &&
                observedAtMillis - report.at <= VillageProfileRepository.MAX_LIVE_SCAN_AGE_MILLIS,
            when {
                observedAtMillis == null -> "no observation reference time was supplied"
                report.at > observedAtMillis + VillageExportParser.MAX_FUTURE_CLOCK_SKEW_MILLIS ->
                    "observation is too far in the future"
                else ->
                    "observation is ${observedAtMillis - report.at}ms old (maximum " +
                        "${VillageProfileRepository.MAX_LIVE_SCAN_AGE_MILLIS}ms)"
            },
        )
        val reconciliation = request.reconciliation
        check(
            "reconciliation available",
            reconciliation != null,
            if (reconciliation == null) "no live-versus-profile reconciliation was supplied"
            else "live inventory was reconciled against the imported profile",
        )
        val reconciliationTag = PlayerTags.normalize(reconciliation?.villageTag)
        check(
            "reconciliation profile binding",
            reconciliation != null && reconciliationTag != null && reconciliationTag == planTag,
            if (reconciliationTag == planTag) "reconciliation belongs to the planned village"
            else "reconciliation profile ${reconciliation?.villageTag ?: "unknown"} is not the planned village $planTag",
        )
        check(
            "reconciliation scan binding",
            reconciliation != null && reconciliation.scanId > 0L &&
                reconciliation.scanId == plan.scanId && reconciliation.scanId == report.scanId,
            if (reconciliation == null) "no reconciliation is available"
            else "reconciliation scan ${reconciliation.scanId} vs plan ${plan.scanId} and report ${report.scanId}",
        )
        check(
            "reconciliation session binding",
            reconciliation != null && liveSessionId != null && reconciliation.sessionId == liveSessionId,
            if (reconciliation == null) "no reconciliation is available"
            else "reconciliation session ${reconciliation.sessionId ?: "unknown"} vs live session ${liveSessionId ?: "unknown"}",
        )
        check(
            "reconciliation complete",
            reconciliation?.coverageComplete == true,
            if (reconciliation?.coverageComplete == true) "scan covered the wall list"
            else "scan coverage is incomplete",
        )
        check(
            "reconciliation consistent",
            reconciliation != null && !reconciliation.staleImport && !reconciliation.uncertain,
            when {
                reconciliation == null -> "no reconciliation is available"
                reconciliation.staleImport -> "imported export is stale"
                reconciliation.uncertain -> "live inventory disagrees with the imported profile"
                else -> "live inventory matches the imported profile"
            },
        )
        check(
            "profile progress consistent",
            reconciliation?.profileProgressUncertain == false,
            if (reconciliation?.profileProgressUncertain == true) {
                "persisted profile progress is uncertain"
            } else {
                "persisted profile progress is consistent"
            },
        )
        check(
            "upgrade history consistent",
            reconciliation?.historyConsistent == true,
            if (reconciliation?.historyConsistent == true) {
                "verified upgrade history fits the imported inventory"
            } else {
                "verified upgrade history exceeds the imported inventory"
            },
        )
        check(
            "scan reached bottom",
            report.bottomReached,
            if (report.bottomReached) "scan proved that it reached the bottom of the wall list"
            else "scan did not prove that it reached the bottom of the wall list",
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
        // Row identity must be complete, not merely an id string: two rows can print
        // the same visible values, so position travels with the identity too.
        val selected = report.selected
        val frameSelected = selected != null &&
            selected.id == row.id &&
            selected.listIndex == row.listIndex &&
            selected.level == row.level &&
            selected.price == row.price &&
            selected.currency == row.currency &&
            selected.count == row.count &&
            selected.state == row.state
        val preferred = request.preferredLevels.any { it == row.level }
        check(
            "row is the selected row on the frame",
            frameSelected || preferred,
            when {
                frameSelected && selected != null -> "authorizing ${row.id} at list ${row.listIndex} while the frame selected " +
                    "${selected.id} at list ${selected.listIndex}"
                preferred -> "authorizing preferred level ${row.level} (${row.id}) the user pinned over the strategy selection"
                selected == null -> "the frame selected no wall row"
                else -> "authorizing ${row.id} at list ${row.listIndex} while the frame selected " +
                    "${selected.id} at list ${selected.listIndex}"
            },
        )
        check(
            "candidate is the planned source row",
            head != null &&
                head.sourceCandidateId == row.id &&
                head.sourceListIndex == row.listIndex &&
                head.sourceCount == row.count &&
                row.count != null &&
                row.count > 0,
            if (head?.sourceCandidateId != row.id) {
                "planned row ${head?.sourceCandidateId ?: "unknown"} vs candidate ${row.id}"
            } else if (head.sourceListIndex != row.listIndex || head.sourceCount != row.count) {
                "planned row ${head.sourceCandidateId} identity is not candidate ${row.id}"
            } else {
                "candidate wall count is unknown; the row cannot be authorized"
            },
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

        // --- session spend ledger -------------------------------------------------
        val ledger = request.sessionSpend
        val upgradeEventId = request.upgradeEventId?.trim()
        check(
            "session spend ledger available",
            ledger != null,
            "no live-session spend ledger was supplied",
        )
        check(
            "session spend ledger binding",
            ledger != null && liveSessionId != null && ledger.id == liveSessionId,
            if (ledger == null) {
                "no live-session spend ledger was supplied"
            } else if (liveSessionId == null) {
                "the spend ledger is not bound to a live-scan session"
            } else {
                "spend ledger session ${ledger.id} vs live session $liveSessionId"
            },
        )
        check(
            "upgrade event id present",
            !upgradeEventId.isNullOrEmpty(),
            if (upgradeEventId.isNullOrEmpty()) "no stable upgrade event id was supplied" else "event $upgradeEventId",
        )
        val alreadySpent = upgradeEventId?.let { ledger?.spentFor(it) }
        check(
            "upgrade event not already spent",
            alreadySpent == null,
            when {
                upgradeEventId == null -> "no stable upgrade event id was supplied"
                alreadySpent == null -> "event $upgradeEventId has not been spent in this session"
                alreadySpent != row.price ->
                    "event $upgradeEventId already spent $alreadySpent, not ${row.price}"
                else -> "event $upgradeEventId was already processed in this session"
            },
        )

        // --- live balance and cumulative reserve --------------------------------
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
        val sessionSpent = ledger?.totalSpent(currency) ?: 0L
        val availableUpgrades = balance?.minus(sessionSpent)
        val cumulativeAfter = availableUpgrades?.minus(row.price)
        val liveBalance: Long = balance ?: 0L
        check(
            "threshold",
            availableUpgrades != null && availableUpgrades >= threshold,
            if (availableUpgrades == null) "$currency balance not readable"
            else "$currency $availableUpgrades after $sessionSpent session spend vs threshold $threshold",
        )
        check(
            "reserve",
            ledger?.canSpendWithinReserve(liveBalance, currency, row.price, reserve) ?: false,
            if (availableUpgrades == null || cumulativeAfter == null) {
                "$currency balance not readable"
            } else {
                "$currency $availableUpgrades - ${row.price} = $cumulativeAfter " +
                    "(reserve $reserve; cumulative session spend $sessionSpent)"
            },
        )
        val sessionLimit = request.reserves.maxUpgradesPerSession
        check(
            "session upgrade limit",
            ledger != null && (sessionLimit == null || ledger.sessionUpgradeCount() < sessionLimit),
            if (ledger == null) {
                "no live-session spend ledger was supplied"
            } else {
                "session upgrade limit ${sessionLimit} reached (${ledger.sessionUpgradeCount()} spent)"
            },
        )
        val runLimit = request.reserves.maxUpgradesPerRun
        check(
            "run upgrade limit",
            ledger != null && (runLimit == null || ledger.runUpgradeCount() < runLimit),
            if (ledger == null) {
                "no live-session spend ledger was supplied"
            } else {
                "run upgrade limit ${runLimit} reached (${ledger.runUpgradeCount()} spent)"
            },
        )

        // --- builder and offer safety ---------------------------------------
        check(
            "wall tapping allowed",
            request.tappingEnabled,
            if (request.tappingEnabled) {
                "Allow Wall Tapping is enabled"
            } else {
                "Allow Wall Tapping is disabled"
            },
        )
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
