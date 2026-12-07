package com.clahbot.walls

/**
 * Pure presentation and synchronization helpers for the Auto Walls floating
 * panel (Round 4.5 Stage 4).
 *
 * Keeping the controller's headline, approval-status synchronization and
 * history-lock rules in pure Kotlin lets JVM unit tests exercise the exact
 * transitions that used to race or contradict inside Android coroutines.
 */
object WallPanelPresentation {

    enum class HeadlineSeverity {
        MUTED,
        ERROR,
        WARN,
        OK,
    }

    /** Single-line current target summary distinguishing current wall level vs next upgrade level. */
    fun targetWallSummary(
        target: WallCandidate?,
        dockCurrentLevel: Int? = null,
        dockNextLevel: Int? = null,
    ): String {
        if (target == null) return "Target: none"
        val nextLvl = dockNextLevel ?: target.targetLevel ?: target.level
        val curLvl = dockCurrentLevel ?: (nextLvl - 1).takeIf { it > 0 }
        val levelPart = if (curLvl != null) "Lv $curLvl -> $nextLvl" else "Lv $nextLvl"
        val qtyPart = target.count?.let { " · x$it" }.orEmpty()
        val costPart = "${AutoWallsScan.priceLabel(target.price)} ${target.currency}"
        return "Target: $levelPart$qtyPart · $costPart"
    }

    /** Readable policy summary for compact overlay display. */
    fun spendingPolicySummary(config: AutoWallsConfig, trigger: WallTriggerConfig): String {
        val policy = WallSpendingPolicy.from(config, trigger)
        val resPart = "Res ${AutoWallsScan.priceLabel(policy.goldReserve)}/${AutoWallsScan.priceLabel(policy.elixirReserve)}"
        val modePart = policy.upgradeMode.label
        val curPart = policy.currencyPolicy.label
        val capPart = buildList {
            if (policy.useAllAvailableAboveReserves) {
                add("All above reserve")
            } else {
                policy.maxGoldSpendPerRun?.let { add("Max G ${AutoWallsScan.priceLabel(it)}") }
                policy.maxElixirSpendPerRun?.let { add("Max E ${AutoWallsScan.priceLabel(it)}") }
            }
            policy.maxTotalSpendPerRun?.let { add("Total <= ${AutoWallsScan.priceLabel(it)}") }
            if (policy.upgradeMode == WallUpgradeMode.BUDGET_MODE) {
                policy.maxWallsPerRun?.let { add("Max $it walls") }
            }
        }.joinToString(" · ")
        return listOfNotNull(modePart, curPart, resPart, capPart.ifBlank { null }).joinToString(" · ")
    }

    /** Honest balance + reserve line from live counters or scan report. */
    fun balanceReserveLine(
        report: AutoWallsScanReport?,
        trigger: WallTriggerConfig,
        budget: WallBudgetSnapshot? = null,
    ): String {
        val goldVal = budget?.goldBalance ?: report?.goldBalance
        val goldState = budget?.goldState ?: report?.goldState ?: BalanceState.UNREADABLE
        val elixirVal = budget?.elixirBalance ?: report?.elixirBalance
        val elixirState = budget?.elixirState ?: report?.elixirState ?: BalanceState.UNREADABLE

        fun fmt(value: Long?, state: BalanceState, reserve: Long): String {
            val valStr = when {
                value == null -> "unreadable"
                state == BalanceState.READABLE_AND_VERIFIED -> AutoWallsScan.priceLabel(value)
                else -> "${AutoWallsScan.priceLabel(value)} (${state.label})"
            }
            return "$valStr (res ${AutoWallsScan.priceLabel(reserve)})"
        }
        return "Gold ${fmt(goldVal, goldState, trigger.goldReserve)} · Elixir ${fmt(elixirVal, elixirState, trigger.elixirReserve)}"
    }

    /** Honest remaining-budget + completed-upgrades line. */
    fun budgetProgressLine(
        progress: AutoWallsRunProgress,
        report: AutoWallsScanReport?,
        config: AutoWallsConfig,
        trigger: WallTriggerConfig,
    ): String {
        val snapshot = progress.budget ?: report?.let {
            WallBudget.snapshot(
                config = config,
                trigger = trigger,
                counters = WallCounters.Reading(
                    gold = it.goldBalance,
                    elixir = it.elixirBalance,
                    goldStale = it.goldStale || it.goldState != BalanceState.READABLE_AND_VERIFIED,
                    elixirStale = it.elixirStale || it.elixirState != BalanceState.READABLE_AND_VERIFIED,
                ),
                goldSpentSoFar = progress.goldSpent,
                elixirSpentSoFar = progress.elixirSpent,
                upgradesCompleted = progress.completedUpgrades,
            )
        }
        if (snapshot == null) {
            return "Completed: ${progress.completedUpgrades} · Remaining budget: awaiting live scan"
        }
        return "${snapshot.budgetLine()} · Done ${progress.completedUpgrades}"
    }

    /**
     * Advances [flow] once a scan finishes and synchronizes it with
     * [WallApprovalGate.evaluate]. A blocked scan (`!readiness.allowed`) is
     * never allowed to enter [WallApprovalPhase.READY_FOR_APPROVAL`, preventing
     * the panel from showing "Ready for approval" alongside a disabled button.
     */
    fun syncApprovalFlowAfterScan(
        flow: WallApprovalFlow,
        session: Long,
        report: AutoWallsScanReport?,
        nowMillis: Long,
        activeProfileTag: String?,
        autoWallsEnabled: Boolean,
    ): ApprovalReadiness {
        val selected = report?.selected
        flow.scanCompleted(session, selected)
        val readiness = WallApprovalGate.evaluate(
            scan = report,
            nowMillis = nowMillis,
            activeProfileTag = activeProfileTag,
            autoWallsEnabled = autoWallsEnabled,
            running = false,
        )
        if (selected != null) {
            if (readiness.allowed) {
                flow.prepareApproval(selected)
            } else {
                flow.block(session, readiness.reason ?: "approval blocked")
            }
        }
        return readiness
    }

    /**
     * Derives the `tvWallApproval` status text from both [phase] and live
     * [readiness]. Never claims "Ready for approval" when [readiness] says
     * `!allowed`.
     */
    fun approvalStatusLine(
        phase: WallApprovalPhase,
        detail: String,
        readiness: ApprovalReadiness,
    ): String {
        val cleanDetail = detail.trim()
        if (phase.isBusy || phase == WallApprovalPhase.AWAITING_USER_APPROVAL) {
            return withDetail(phase.label, cleanDetail)
        }
        if (!readiness.allowed) {
            val blocker = readiness.reason?.takeIf { it.isNotBlank() } ?: "requirements not met"
            return when (phase) {
                WallApprovalPhase.IDLE -> "Idle"
                WallApprovalPhase.READY_FOR_APPROVAL,
                WallApprovalPhase.SCAN_COMPLETE,
                WallApprovalPhase.BLOCKED -> "Blocked — $blocker"
                WallApprovalPhase.CANCELLED,
                WallApprovalPhase.FAILED,
                WallApprovalPhase.COMPLETED -> withDetail(phase.label, cleanDetail)
                else -> "Blocked — $blocker"
            }
        }
        return when (phase) {
            WallApprovalPhase.READY_FOR_APPROVAL,
            WallApprovalPhase.SCAN_COMPLETE,
            WallApprovalPhase.IDLE -> "Ready for approval"
            WallApprovalPhase.BLOCKED -> when {
                cleanDetail.isEmpty() -> phase.label
                cleanDetail.startsWith("Upgrade ", ignoreCase = true) ||
                    cleanDetail.startsWith("Blocked", ignoreCase = true) -> cleanDetail
                else -> "Blocked — $cleanDetail"
            }
            else -> withDetail(phase.label, cleanDetail)
        }
    }

    /**
     * Guidance line for `tvWallApproveHint` under the approval button.
     *
     * Never repeats the exact blocker already printed in [approvalStatusLine],
     * and never says "Ready: approve..." when the last upgrade attempt just
     * stopped or failed (`BLOCKED` / `FAILED` / `CANCELLED` with detail).
     */
    fun approveHintLine(
        phase: WallApprovalPhase,
        detail: String,
        readiness: ApprovalReadiness,
        awaitingUserDialog: Boolean = false,
    ): String {
        if (awaitingUserDialog) return "Confirm the dialog to approve this one wall."
        if (phase.isBusy) return phase.label
        if (!readiness.allowed) return ""
        val cleanDetail = detail.trim()
        if ((phase == WallApprovalPhase.BLOCKED ||
                phase == WallApprovalPhase.FAILED ||
                phase == WallApprovalPhase.CANCELLED) &&
            cleanDetail.isNotEmpty()
        ) {
            return "Tap Approve one wall to retry, or scan again."
        }
        return "Ready: approve the wall selected by the last scan."
    }

    /**
     * Overlay builder status line without false "upgrades blocked" phrasing
     * when live screen OCR clearly detected regular builder counts.
     */
    fun builderSummaryLine(
        report: AutoWallsScanReport?,
        activeTag: String?,
        plannerEnabled: Boolean,
    ): String {
        val cleanTag = activeTag?.takeIf { it.isNotBlank() && plannerEnabled }
        if (report != null && report.builderDetected &&
            report.builderFree != null && report.builderTotal != null
        ) {
            val free = report.builderFree
            val total = report.builderTotal
            val busy = report.builderBusy ?: (total - free).coerceAtLeast(0)
            val goblin = if (report.builderGoblinKnown) {
                if (report.builderGoblinOffer) " · Goblin offer: yes" else " · Goblin offer: no"
            } else {
                ""
            }
            val sourceNote = if (cleanTag != null) {
                "live screen; $cleanTag has no planner schedule"
            } else {
                "live screen"
            }
            return "Builders: $free/$total free · $busy busy ($sourceNote)$goblin"
        }
        val ocr = report?.let {
            BuilderDetection.panelLine(
                detected = it.builderDetected,
                free = it.builderFree,
                total = it.builderTotal,
                busy = it.builderBusy,
                goblinOffer = it.builderGoblinOffer,
                goblinKnown = it.builderGoblinKnown
            )
        }
        val availability = if (cleanTag == null) {
            WallBuilderAuthority.unknownNoImportedProfile
        } else {
            BuilderAvailability.Unknown("active profile $cleanTag carries no builder schedule")
        }
        return WallBuilderAuthority.panelLine(
            availability = availability,
            ocrDiagnostic = ocr
        )
    }

    /**
     * Compact headline for `tvWallReport`. Explicitly separates an unfound
     * Buildings & Heroes panel (`viewports <= 0`) from an open Buildings &
     * Heroes menu that currently shows non-wall rows (`viewports > 0`).
     */
    fun compactScanHeadline(report: AutoWallsScanReport?): String {
        if (report == null) return "No scan yet"
        val reasonSuffix = report.reason
            ?.takeIf { it.isNotBlank() }
            ?.let { System.lineSeparator() + it }
            ?: ""
        if (!report.captured) {
            return "Scan failed — screen not captured$reasonSuffix"
        }
        if (report.viewports <= 0) {
            if (isOpenMenuWithoutVisibleWalls(report)) {
                return "Buildings & Heroes open — no Wall row in this viewport$reasonSuffix"
            }
            return "Scan failed — wall list not detected$reasonSuffix"
        }
        if (report.candidates.isEmpty()) {
            return if (report.outcome == ScanOutcome.VERIFIED_EMPTY) {
                "Open menu scanned (${report.viewports} view(s)) — no walls in list"
            } else {
                val note = report.scanNote?.takeIf { it.isNotBlank() }
                    ?: report.reason?.takeIf { it.isNotBlank() }
                val noteSuffix = note?.let { System.lineSeparator() + it } ?: ""
                "Open menu visible — no walls in ${report.viewports} scanned viewport(s)$noteSuffix"
            }
        }
        val partialPart = if (report.partialRows > 0) " · ${report.partialRows} partial" else ""
        val counts = "${report.candidates.size} row(s) · ${report.identifiedRows} identified" +
            "$partialPart · ${report.uncertainRows} uncertain"
        return if (!report.bottomReached) {
            val stopSuffix = report.scanNote?.takeIf { it.isNotBlank() }
                ?.let { System.lineSeparator() + it }
                ?: ""
            "Scan incomplete — bottom not confirmed" + System.lineSeparator() + counts + stopSuffix
        } else {
            val pieces = report.candidates.sumOf { it.count ?: 0 }
            "Scan completed — $pieces wall piece(s)" + System.lineSeparator() + counts
        }
    }

    fun scanHeadlineSeverity(report: AutoWallsScanReport?): HeadlineSeverity = when {
        report == null -> HeadlineSeverity.MUTED
        !report.captured -> HeadlineSeverity.ERROR
        report.viewports <= 0 && isOpenMenuWithoutVisibleWalls(report) -> HeadlineSeverity.WARN
        report.viewports <= 0 -> HeadlineSeverity.ERROR
        report.candidates.isEmpty() -> HeadlineSeverity.WARN
        !report.bottomReached -> HeadlineSeverity.WARN
        else -> HeadlineSeverity.OK
    }

    private fun isOpenMenuWithoutVisibleWalls(report: AutoWallsScanReport): Boolean =
        report.reason?.startsWith("Buildings & Heroes is open", ignoreCase = true) == true

    /** True only while a live scan, gate-holding trace, or approved upgrade is running. */
    fun isHistoryClearLocked(
        wallScanActive: Boolean,
        scanGateActive: Boolean,
        upgradeRunActive: Boolean,
    ): Boolean = wallScanActive || scanGateActive || upgradeRunActive

    private fun withDetail(label: String, detail: String): String = when {
        detail.isEmpty() -> label
        detail.startsWith(label, ignoreCase = true) -> detail
        else -> "$label - $detail"
    }
}
