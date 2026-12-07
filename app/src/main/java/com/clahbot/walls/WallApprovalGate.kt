package com.clahbot.walls

import java.util.Locale

/** One named pre-run precondition of a one-wall approval. */
data class ApprovalCheck(
    val name: String,
    val passed: Boolean,
    val detail: String,
)

/**
 * The result of evaluating whether the persisted scan can start an approved
 * one-wall run. [allowed] is the only thing the controller may use to enable
 * the button; [reason] is the exact first failure, not a UI guess.
 */
data class ApprovalReadiness(
    val allowed: Boolean,
    val reason: String?,
    val checks: List<ApprovalCheck>,
) {
    val failed: List<ApprovalCheck> get() = checks.filter { !it.passed }
}

/**
 * Round 4.3 Stage 4 — one shared gate for the approval button and the run.
 *
 * Before this file the controller had its own short `approvalRefusal()` list
 * while `AutoWallsRuntime.runOnce` enforced a different one, so the button
 * could name a symptom that was not the real blocker (and could miss a blocker
 * entirely). The rules that can be evaluated before the run starts now live
 * here and are used by both sides:
 *
 *  - `AutoWallsRuntime` uses [sameApprovedWall] and [builderAvailable] so the
 *    row identity and builder rules cannot drift;
 *  - the controller renders [reason] verbatim and enables the button only when
 *    [allowed] is true.
 *
 * Everything is fail-closed: an unreadable field, a stale scan, another
 * profile, an unknown affordability or an unconfirmed builder refuses. This
 * file is pure JVM — no device, no gesture, no Android call.
 */
object WallApprovalGate {

    /** How old the scan behind an approval may be. */
    const val MAX_SCAN_AGE_MS = 120_000L

    /**
     * Evaluates the pre-run facts for [scan] at [nowMillis].
     *
     * [autoWallsEnabled] and [running] are passed in by the caller because the
     * gate has no repository or job. They are still checks, so the reason the
     * button is disabled is the same list the run will honour.
     */
    fun evaluate(
        scan: AutoWallsScanReport?,
        nowMillis: Long,
        activeProfileTag: String?,
        autoWallsEnabled: Boolean,
        running: Boolean,
    ): ApprovalReadiness {
        val checks = mutableListOf<ApprovalCheck>()
        fun check(name: String, passed: Boolean, detail: String) {
            checks += ApprovalCheck(name, passed, detail)
        }

        check(
            "auto walls enabled",
            autoWallsEnabled,
            if (autoWallsEnabled) "Auto Walls is on" else "Auto Walls is off",
        )
        check(
            // Round 4.4 Stage 3: the old pair ("no run active" / "a scan or an
            // upgrade is already running") read as a contradiction and stayed
            // on screen after a finished run. The check now says what it is
            // and what the user can do about it.
            "no other run active",
            !running,
            if (running) {
                "another scan or upgrade is running - wait for it to finish"
            } else {
                "no other run is active"
            },
        )

        if (scan == null) {
            check("scan available", false, "no scan yet — open the wall list and tap Scan screen")
            return decision(checks)
        }

        val age = nowMillis - scan.at
        check(
            "scan fresh",
            age in 0..MAX_SCAN_AGE_MS,
            when {
                age < 0L -> "the scan timestamp is in the future"
                age > MAX_SCAN_AGE_MS -> "the last scan is ${age / 1000}s old (maximum ${MAX_SCAN_AGE_MS / 1000}s) — scan again"
                else -> "scan is ${age / 1000}s old"
            },
        )

        val profileTag = activeProfileTag?.takeIf { it.isNotBlank() }
        val scanProfileTag = scan.profileTag?.takeIf { it.isNotBlank() }
        val isLiveOnlyMode = profileTag == null

        val row = scan.selected
        check(
            "row selected",
            row != null,
            row?.let { "selected ${it.id}" }
                ?: (scan.reason?.takeIf { it.isNotBlank() } ?: "no wall was selected in the last scan"),
        )

        if (row != null) {
            check(
                "row fully identified",
                row.state == WallRowState.IDENTIFIED &&
                    row.level in 1..WallDiscovery.MAX_WALL_LEVEL &&
                    row.levelConflict == null,
                when {
                    row.levelConflict != null -> row.levelConflict
                    row.state == WallRowState.IDENTIFIED && row.level in 1..WallDiscovery.MAX_WALL_LEVEL ->
                        "row ${row.id} is identified at level ${row.level}"
                    else ->
                        "the selected wall was not read clearly (${row.state.label}) — scan again"
                },
            )
            check(
                "quantity readable",
                row.count != null && row.count > 0,
                if (row.count != null && row.count > 0) {
                    "quantity x${row.count}"
                } else {
                    "the selected wall's group count (Wall x N) is unreadable — scan again"
                },
            )
            check(
                "price readable",
                row.price > 0L,
                if (row.price > 0L) {
                    "price ${format(row.price)} ${row.currency}"
                } else {
                    "the selected wall's price is unreadable — scan again"
                },
            )
            val currency = row.currency.lowercase(Locale.US)
            check(
                "gold or elixir only",
                currency == "gold" || currency == "elixir",
                if (currency == "gold" || currency == "elixir") {
                    "payment is $currency"
                } else {
                    "only gold or elixir walls can be approved (read '$currency')"
                },
            )
            if (isLiveOnlyMode && (currency == "gold" || currency == "elixir")) {
                val balance = if (currency == "gold") scan.goldBalance else scan.elixirBalance
                val stale = if (currency == "gold") scan.goldStale else scan.elixirStale
                val balanceState = if (currency == "gold") scan.goldState else scan.elixirState
                val stateReason = if (currency == "gold") scan.goldStateReason else scan.elixirStateReason
                val balanceVerified = balance != null &&
                    !stale &&
                    balanceState == BalanceState.READABLE_AND_VERIFIED
                check(
                    "live balance verified",
                    balanceVerified,
                    if (balanceVerified) {
                        "$currency ${format(balance!!)} verified across live captures"
                    } else {
                        stateReason.takeIf { it.isNotBlank() }
                            ?: "live $currency balance is ${balanceState.label} — scan again"
                    },
                )
            }
            check(
                "affordability verified",
                scan.selectedAffordable == true,
                when (scan.selectedAffordable) {
                    true -> "affordable against the verified balance and reserve"
                    false -> "the verified balance after reserve cannot cover this wall"
                    null -> scan.selectedAffordability.takeIf { it.isNotBlank() }
                        ?: "affordability is unknown: the balance, price or reserve was not verified"
                },
            )
        }

        if (profileTag != null) {
            check(
                "active profile",
                true,
                "active profile $profileTag",
            )
            check(
                "scan belongs to the active profile",
                scanProfileTag != null && profileTag.equals(scanProfileTag, ignoreCase = true),
                when {
                    scanProfileTag == null -> "the last scan has no profile tag — scan again"
                    !profileTag.equals(scanProfileTag, ignoreCase = true) ->
                        "the last scan belongs to $scanProfileTag — scan again"
                    else -> "scan belongs to $profileTag"
                },
            )
        } else {
            check(
                "active profile",
                true,
                "Live screen only (no imported profile)",
            )
            check(
                "scan belongs to live mode",
                scanProfileTag == null,
                if (scanProfileTag == null) {
                    "scan ran in Live screen only mode"
                } else {
                    "the last scan belongs to $scanProfileTag — scan again in Live screen only mode"
                },
            )
            val completedLiveScan = scan.captured &&
                scan.viewports > 0 &&
                scan.bottomReached &&
                scan.outcome == ScanOutcome.ROWS_DETECTED
            check(
                "completed live scan",
                completedLiveScan,
                if (completedLiveScan) {
                    "live scan completed (${scan.viewports} viewport(s), bottom confirmed)"
                } else {
                    "the live scan did not complete (${scan.outcome.name}, bottom=${scan.bottomReached}) — complete a full scan first"
                },
            )
        }

        if (isLiveOnlyMode) {
            val builderModel = BuilderModels.from(scan, nowMillis)
            val liveBuilderAvailable =
                scan.builderEvidence == WallBuilderState.EVIDENCE_LIVE &&
                    builderModel.state == BuilderReadiness.AVAILABLE
            check(
                "builder confirmed by scan",
                liveBuilderAvailable,
                when {
                    scan.builderEvidence != WallBuilderState.EVIDENCE_LIVE ->
                        "Live screen only mode requires a live builder strip reading (found ${scan.builderEvidence.ifBlank { WallBuilderState.EVIDENCE_NONE }}) — scan again"
                    else -> builderModel.reason
                },
            )
        } else {
            check(
                "builder confirmed by scan",
                builderAvailable(scan, nowMillis),
                builderReason(scan, nowMillis),
            )
        }

        return decision(checks)
    }

    /**
     * Builder availability for the approved flow, from the scan alone. The
     * live frame wins in [AutoWallsRuntime]; this is the fallback rule and the
     * pre-run rule, so both use the same model.
     */
    fun builderAvailable(scan: AutoWallsScanReport, nowMillis: Long): Boolean =
        BuilderModels.from(scan, nowMillis).canUpgrade

    /** The exact builder refusal reason, for the panel hint. */
    fun builderReason(scan: AutoWallsScanReport, nowMillis: Long): String =
        BuilderModels.from(scan, nowMillis).reason

    /**
     * Two rows are the same physical wall ONLY when every known identity field
     * agrees — and the group count must be known on BOTH sides.
     *
     * Round 4.4 Stage 4: the row is re-acquired by its exact identity, so a
     * row may never be substituted for the approved one. The rules are:
     *
     *  - both rows must be [WallRowState.IDENTIFIED] — a partial or uncertain
     *    row has an unknown field and therefore an unknown identity;
     *  - the level must be equal and known (level alone is never an identity);
     *  - the price must be equal and known;
     *  - the currency must be equal;
     *  - the group count ("Wall x N") must be known on both sides and equal.
     *
     * The count rule is strict on purpose. An unreadable count on either side
     * means the row's identity is NOT proven, and an unproven identity may not
     * be treated as the approved wall: the run stops instead of tapping a row
     * that might be a different wall. The same rule applies to a count that
     * changed between the scan and the re-acquisition — that is a different
     * group, not the approved one.
     */
    fun sameApprovedWall(approved: WallCandidate, scanned: WallCandidate): Boolean =
        identityDifference(approved, scanned) == null

    /**
     * The exact reason why [approved] and [scanned] are not the same wall, or
     * null when they are.
     *
     * The controller and the runtime show this text instead of a generic
     * "not the same row", so the user can see WHICH identity field changed:
     * the level, the price, the currency, the group count or the row's own
     * completeness.
     */
    fun identityDifference(approved: WallCandidate, scanned: WallCandidate): String? {
        // The missing field is named before the row state, so the refusal says
        // WHAT was unreadable instead of a generic "not fully read".
        if (approved.price <= 0L) return "the approved wall price was not readable"
        if (scanned.price <= 0L) return "the wall list price was not readable"
        if (approved.level <= 0) return "the approved wall has no known level"
        if (scanned.level <= 0) return "the wall list row has no known level"
        if (approved.state != WallRowState.IDENTIFIED) {
            return "the approved row is ${approved.state.label}: its identity is not fully read"
        }
        if (scanned.state != WallRowState.IDENTIFIED) {
            return "the wall list row is ${scanned.state.label}: its identity is not fully read"
        }
        if (approved.level != scanned.level) {
            return "the approved wall is level ${approved.level} but the list shows level ${scanned.level}"
        }
        if (approved.price != scanned.price) {
            return "the approved wall costs ${format(approved.price)} but the list shows " +
                format(scanned.price)
        }
        if (!approved.currency.equals(scanned.currency, ignoreCase = true)) {
            return "the approved wall is paid in ${approved.currency} but the list shows ${scanned.currency}"
        }
        if (approved.count == null) return "the approved wall has no readable group count"
        if (scanned.count == null) return "the wall list row has no readable group count"
        if (approved.count != scanned.count) {
            return "the approved wall is in a group of ${approved.count} but the list shows " +
                "a group of ${scanned.count}"
        }
        return null
    }

    private fun decision(checks: List<ApprovalCheck>): ApprovalReadiness {
        val firstFailure = checks.firstOrNull { !it.passed }
        return ApprovalReadiness(
            allowed = firstFailure == null,
            reason = firstFailure?.let { "${it.name}: ${it.detail}" },
            checks = checks.toList(),
        )
    }

    private fun format(value: Long): String = String.format(Locale.US, "%,d", value)
}
