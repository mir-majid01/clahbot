package com.clahbot.walls

import com.clahbot.game.GameState
import com.clahbot.game.PopupKind
import com.clahbot.game.ScreenBox
import com.clahbot.gesture.GestureAuthority
import com.clahbot.gesture.ScanGate
import com.clahbot.service.ClahAccessibilityService
import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Distinct, non-contradictory visible phases of AutoClash Wall Automation.
 */
enum class AutoWallsOpPhase {
    IDLE,
    SCANNING,
    SELECTING,
    UPGRADING,
    VERIFYING,
    COMPLETED,
    STOPPED,
    FAILED;

    val isActive: Boolean
        get() = this == SCANNING || this == SELECTING || this == UPGRADING || this == VERIFYING

    val label: String
        get() = when (this) {
            IDLE -> "Idle"
            SCANNING -> "Scanning"
            SELECTING -> "Selecting"
            UPGRADING -> "Upgrading"
            VERIFYING -> "Verifying"
            COMPLETED -> "Completed"
            STOPPED -> "Stopped"
            FAILED -> "Failed"
        }
}

/** Snapshot pushed to UI surfaces whenever run/scan state changes. */
data class AutoWallsRunProgress(
    val phase: AutoWallsOpPhase = AutoWallsOpPhase.IDLE,
    val isScanOnly: Boolean = false,
    val detail: String = "",
    val targetWall: WallCandidate? = null,
    val dockCurrentLevel: Int? = null,
    val dockNextLevel: Int? = null,
    val budget: WallBudgetSnapshot? = null,
    val builders: BuilderDetection.Reading? = null,
    val completedUpgrades: Int = 0,
    val goldSpent: Long = 0L,
    val elixirSpent: Long = 0L,
    val refusalReason: String? = null,
)

/**
 * Coherent single-click Run AutoClash coordinator:
 *  1. Pre-flight check on live HUD (foreground, builders >= 1, live counters) BEFORE scrolling.
 *  2. Opens Build menu when on HOME via [GestureAuthority] navigation grant.
 *  3. Performs a single-pass scan recording wall identities AND viewport positions (no full round-trip rewind).
 *  4. Revisits only the selected wall's viewport, re-verifies identity/builders/balances/budget.
 *  5. Selects the wall row -> validates selected-wall dock (`Wall (Level L)` / stacked label) ->
 *     selects ONLY allowed Gold or Elixir `Upgrade` button (never Wall Ring, bulk controls, or Gems).
 *  6. Enforces [allowFinalConfirmation] (`WallConfirmPolicy.FINAL_CONFIRMATION_ENABLED = false`) safety guard.
 *  7. When allowed, completes optional game modal -> independently verifies resource spend & wall delta ->
 *     recalculates remaining budget and loops 1-by-1 in [WallUpgradeMode.BUDGET_MODE].
 *  8. Supports instant non-blocking cancellation (`requestStop`) without sending further gestures.
 */
class AutoWallsCoordinator(
    private val repository: AutoWallsRepository,
    private val device: WallDevice,
    private val gestureAuthority: GestureAuthority,
    private val allowFinalConfirmation: Boolean = WallConfirmPolicy.FINAL_CONFIRMATION_ENABLED,
    private val now: () -> Long = System::currentTimeMillis,
    private val foreground: () -> String? = { ClahAccessibilityService.currentForegroundPackage() },
    private val profileTag: () -> String? = { null },
    private val levelForQuantity: ((Int) -> Int?)? = null,
    private val log: (String) -> Unit = {},
    private val onProgress: (AutoWallsRunProgress) -> Unit = {},
) {

    @Volatile
    private var stopRequested = false

    @Volatile
    private var activeSessionId: Long = 0L

    private var lastProgress = AutoWallsRunProgress()

    fun requestStop(reason: String = "stopped by user") {
        stopRequested = true
        val sid = activeSessionId.takeIf { it != 0L }
        gestureAuthority.cancelWallWork(sid)
        publish(
            lastProgress.copy(
                phase = AutoWallsOpPhase.STOPPED,
                detail = reason,
                refusalReason = reason,
            )
        )
    }

    private fun publish(next: AutoWallsRunProgress): AutoWallsRunProgress {
        lastProgress = next
        onProgress(next)
        return next
    }

    private fun isStopped(): Boolean = stopRequested

    suspend fun run(): AutoWallsRunProgress {
        stopRequested = false
        val sessionId = SESSION_IDS.incrementAndGet()
        activeSessionId = sessionId
        val config = repository.loadConfig()
        var triggerState = repository.loadTrigger()
        var triggerConfig = triggerState.config

        if (!config.enabled) {
            return publish(
                AutoWallsRunProgress(
                    phase = AutoWallsOpPhase.FAILED,
                    detail = "Turn Auto Walls on first",
                    refusalReason = "Auto Walls is turned off",
                )
            )
        }
        val fg = foreground()
        if (!AutoWallsScan.isGameForeground(fg)) {
            return publish(
                AutoWallsRunProgress(
                    phase = AutoWallsOpPhase.FAILED,
                    detail = "Clash of Clans is not in the foreground",
                    refusalReason = "foreground=${fg ?: "unknown"}",
                )
            )
        }
        if (!ScanGate.begin(sessionId)) {
            return publish(
                AutoWallsRunProgress(
                    phase = AutoWallsOpPhase.FAILED,
                    detail = "Another scan or run is currently active",
                    refusalReason = "scan gate held",
                )
            )
        }

        device.scanOwnerId = sessionId
        var completedUpgrades = 0
        var goldSpent = 0L
        var elixirSpent = 0L
        var currentBuilders: BuilderDetection.Reading? = null
        var currentTarget: WallCandidate? = null
        var lastBudget: WallBudgetSnapshot? = null

        try {
            publish(
                AutoWallsRunProgress(
                    phase = AutoWallsOpPhase.SCANNING,
                    detail = "Checking builders and balances",
                )
            )
            ensureRunning()

            var frame = device.observe()
                ?: return publish(
                    AutoWallsRunProgress(
                        phase = AutoWallsOpPhase.FAILED,
                        detail = "Screen capture unavailable",
                        refusalReason = "could not capture game frame",
                    )
                )

            // 1. Pre-flight builder & balance check BEFORE scrolling the Build menu.
            val preflightBuilders = readBuildersConsensus(frame)
            currentBuilders = preflightBuilders
            if (preflightBuilders.isDecisive && (preflightBuilders.freeBuilders ?: 0) <= 0) {
                val total = preflightBuilders.totalBuilders ?: 0
                val reason = "No free builders (0/$total free)"
                return publish(
                    AutoWallsRunProgress(
                        phase = AutoWallsOpPhase.FAILED,
                        detail = reason,
                        builders = preflightBuilders,
                        refusalReason = reason,
                    )
                )
            }
            val preflightCounters = refreshVerifiedCounters(frame, null)
            val preflightBudget = WallBudget.snapshot(
                config = config,
                trigger = triggerConfig,
                counters = preflightCounters,
                goldSpentSoFar = goldSpent,
                elixirSpentSoFar = elixirSpent,
                upgradesCompleted = completedUpgrades,
            )
            lastBudget = preflightBudget
            val goldBlocked = !preflightBudget.policyAllowsCurrency("gold") ||
                preflightBudget.remainingGoldBudget == 0L
            val elixirBlocked = !preflightBudget.policyAllowsCurrency("elixir") ||
                preflightBudget.remainingElixirBudget == 0L
            val anyVerifiedZero =
                (preflightBudget.goldState == BalanceState.READABLE_AND_VERIFIED ||
                    !preflightBudget.policyAllowsCurrency("gold")) &&
                    (preflightBudget.elixirState == BalanceState.READABLE_AND_VERIFIED ||
                        !preflightBudget.policyAllowsCurrency("elixir"))
            if (anyVerifiedZero && goldBlocked && elixirBlocked) {
                val reason = "No spendable budget above configured reserves or run caps"
                return publish(
                    AutoWallsRunProgress(
                        phase = AutoWallsOpPhase.FAILED,
                        detail = reason,
                        budget = preflightBudget,
                        builders = currentBuilders,
                        refusalReason = reason,
                    )
                )
            }

            // 2. Open Buildings & Heroes menu if starting from HOME.
            val initialMenu = WallMenu.inspect(frame.lines, frame.height, frame.width)
            if (!initialMenu.scanEnabled) {
                val opened = openBuildMenuIfNeeded(frame, initialMenu)
                val openedFrame = opened.first
                if (openedFrame != null) {
                    frame = openedFrame
                } else {
                    val abortReason = opened.third ?: "Build menu did not open"
                    return publish(
                        AutoWallsRunProgress(
                            phase = AutoWallsOpPhase.FAILED,
                            detail = abortReason,
                            builders = currentBuilders,
                            refusalReason = abortReason,
                        )
                    )
                }
            }

            // Re-check builder strip once menu settled if pre-flight was still uncertain.
            if (!currentBuilders.isDecisive) {
                val refreshedBuilders = readBuildersConsensus(frame)
                currentBuilders = refreshedBuilders
                if (refreshedBuilders.isDecisive && (refreshedBuilders.freeBuilders ?: 0) <= 0) {
                    val total = refreshedBuilders.totalBuilders ?: 0
                    val reason = "No free builders (0/$total free)"
                    return publish(
                        AutoWallsRunProgress(
                            phase = AutoWallsOpPhase.FAILED,
                            detail = reason,
                            builders = currentBuilders,
                            refusalReason = reason,
                        )
                    )
                }
            }

            // 3. Single-pass downward scan: records merged wall groups AND each group's viewport.
            ensureRunning()
            val scanPass = scanSinglePass(
                initialFrame = frame,
                initialBuilders = currentBuilders,
            ) ?: return publish(
                AutoWallsRunProgress(
                    phase = AutoWallsOpPhase.STOPPED,
                    detail = "Run stopped by user",
                    refusalReason = "stopped by user",
                )
            )
            frame = scanPass.lastFrame
            currentBuilders = scanPass.builders
            var mergedRows = scanPass.rows
            var rowViewports = scanPass.rowViewports
            var currentViewport = scanPass.currentViewport
            var counters = scanPass.counters

            // Persist honest single-pass scan report immediately so dashboard/overlay agree.
            val scanReport = AutoWallsScan.analyzeScan(
                rows = mergedRows,
                frame = scanPass.firstFrame,
                config = config,
                counters = counters,
                builder = currentBuilders ?: BuilderDetection.Reading(BuilderDetection.Status.UNCERTAIN),
                viewports = scanPass.distinctViewports,
                bottomReached = scanPass.bottomReached,
                scanNote = scanPass.note,
                movementObserved = scanPass.movementObserved,
                stopReason = scanPass.stopReason,
                at = now(),
                builderEvidence = if (currentBuilders?.isDecisive == true) {
                    WallBuilderState.EVIDENCE_LIVE
                } else {
                    WallBuilderState.EVIDENCE_NONE
                },
                reserves = triggerConfig,
            ).copy(scanId = sessionId, profileTag = profileTag())
            repository.saveScan(scanReport)

            if (scanPass.abortedReason != null) {
                return publish(
                    AutoWallsRunProgress(
                        phase = AutoWallsOpPhase.FAILED,
                        detail = scanPass.abortedReason,
                        builders = currentBuilders,
                        refusalReason = scanPass.abortedReason,
                    )
                )
            }

            val initialBuilderCheck = currentBuilders
            if (initialBuilderCheck?.isAvailable != true) {
                val reason = if (initialBuilderCheck != null && initialBuilderCheck.isDecisive) {
                    "No free builders (${initialBuilderCheck.freeBuilders ?: 0}/${initialBuilderCheck.totalBuilders ?: "?"} free)"
                } else {
                    "Builder availability could not be verified on the live screen"
                }
                return publish(
                    AutoWallsRunProgress(
                        phase = AutoWallsOpPhase.FAILED,
                        detail = reason,
                        builders = currentBuilders,
                        refusalReason = reason,
                    )
                )
            }

            // 4. Loop: upgrade one individual wall per iteration according to mode & remaining budget.
            val effectivePolicy = effectiveSelectionConfig(config)
            while (true) {
                ensureRunning()
                counters = refreshVerifiedCounters(frame, counters)
                val budget = WallBudget.snapshot(
                    config = config,
                    trigger = triggerConfig,
                    counters = counters,
                    goldSpentSoFar = goldSpent,
                    elixirSpentSoFar = elixirSpent,
                    upgradesCompleted = completedUpgrades,
                )
                lastBudget = budget

                if (!budget.canCompleteAnotherWall()) {
                    val doneMsg = "Completed $completedUpgrades wall upgrade(s)"
                    return publish(
                        AutoWallsRunProgress(
                            phase = AutoWallsOpPhase.COMPLETED,
                            detail = doneMsg,
                            budget = budget,
                            builders = currentBuilders,
                            completedUpgrades = completedUpgrades,
                            goldSpent = goldSpent,
                            elixirSpent = elixirSpent,
                        )
                    )
                }

                val (candidate, selectionBlocker) = WallBudget.selectNextUpgrade(
                    candidates = mergedRows,
                    selectionConfig = effectivePolicy,
                    snapshot = budget,
                )
                if (candidate == null) {
                    return if (completedUpgrades > 0) {
                        publish(
                            AutoWallsRunProgress(
                                phase = AutoWallsOpPhase.COMPLETED,
                                detail = "Completed $completedUpgrades upgrade(s) · ${selectionBlocker ?: "budget reached"}",
                                budget = budget,
                                builders = currentBuilders,
                                completedUpgrades = completedUpgrades,
                                goldSpent = goldSpent,
                                elixirSpent = elixirSpent,
                            )
                        )
                    } else {
                        val reason = selectionBlocker ?: "No affordable wall matches spending policy"
                        publish(
                            AutoWallsRunProgress(
                                phase = AutoWallsOpPhase.FAILED,
                                detail = reason,
                                budget = budget,
                                builders = currentBuilders,
                                refusalReason = reason,
                            )
                        )
                    }
                }
                currentTarget = candidate

                publish(
                    AutoWallsRunProgress(
                        phase = AutoWallsOpPhase.SELECTING,
                        detail = "Locating Wall Lv ${(candidate.level - 1).coerceAtLeast(1)} -> ${candidate.level} (${AutoWallsScan.priceLabel(candidate.price)} ${candidate.currency})",
                        targetWall = candidate,
                        dockCurrentLevel = (candidate.level - 1).takeIf { it > 0 },
                        dockNextLevel = candidate.level,
                        budget = budget,
                        builders = currentBuilders,
                        completedUpgrades = completedUpgrades,
                        goldSpent = goldSpent,
                        elixirSpent = elixirSpent,
                    )
                )

                // Targeted revisit: never rewind blindly to top when target is visible or closer above.
                val targetViewport = rowViewports[groupKey(candidate)] ?: currentViewport
                val located = relocateTargetRow(frame, candidate, currentViewport, targetViewport)
                if (located == null) {
                    val reason = "Target Wall Lv ${candidate.level} was not found cleanly on the list"
                    return publish(
                        AutoWallsRunProgress(
                            phase = if (completedUpgrades > 0) AutoWallsOpPhase.COMPLETED else AutoWallsOpPhase.FAILED,
                            detail = reason,
                            targetWall = candidate,
                            budget = budget,
                            builders = currentBuilders,
                            completedUpgrades = completedUpgrades,
                            goldSpent = goldSpent,
                            elixirSpent = elixirSpent,
                            refusalReason = reason,
                        )
                    )
                }
                frame = located.frame
                val rowCandidate = located.row
                currentTarget = rowCandidate
                val beforeRows = frame.candidates()
                val beforeResources = refreshVerifiedCounters(frame, counters)

                // Re-check live builders & budget right on the target frame before tapping.
                val liveBuilderCheck = readBuildersConsensus(frame)
                if (liveBuilderCheck.isDecisive) currentBuilders = liveBuilderCheck
                if (currentBuilders?.isAvailable != true) {
                    val reason = "No free builders before row tap"
                    return publish(
                        AutoWallsRunProgress(
                            phase = if (completedUpgrades > 0) AutoWallsOpPhase.COMPLETED else AutoWallsOpPhase.FAILED,
                            detail = reason,
                            targetWall = rowCandidate,
                            budget = budget,
                            builders = currentBuilders,
                            completedUpgrades = completedUpgrades,
                            goldSpent = goldSpent,
                            elixirSpent = elixirSpent,
                            refusalReason = reason,
                        )
                    )
                }
                val liveBudget = WallBudget.snapshot(
                    config = config,
                    trigger = triggerConfig,
                    counters = beforeResources,
                    goldSpentSoFar = goldSpent,
                    elixirSpentSoFar = elixirSpent,
                    upgradesCompleted = completedUpgrades,
                )
                lastBudget = liveBudget
                val liveAfford = WallBudget.canAfford(liveBudget, rowCandidate)
                if (!liveAfford.allowed) {
                    val reason = liveAfford.reason ?: "Budget or reserve blocked upgrade"
                    return publish(
                        AutoWallsRunProgress(
                            phase = if (completedUpgrades > 0) AutoWallsOpPhase.COMPLETED else AutoWallsOpPhase.FAILED,
                            detail = reason,
                            targetWall = rowCandidate,
                            budget = liveBudget,
                            builders = currentBuilders,
                            completedUpgrades = completedUpgrades,
                            goldSpent = goldSpent,
                            elixirSpent = elixirSpent,
                            refusalReason = reason,
                        )
                    )
                }

                // Dispatch scoped WALL_SELECTION tap on the matched Wall row card.
                ensureRunning()
                val rowBox = WallDiscovery.tapBox(
                    candidate = rowCandidate,
                    lines = frame.lines,
                    frameHeight = frame.height,
                    levelForQuantity = levelForQuantity ?: frame.wallLevelResolver,
                    frameWidth = frame.width,
                    cardDividerYs = frame.cardDividerYs,
                    currencyAt = frame.currencyAt,
                )?.let { ScreenBox.fromOcr(it, frame.width, frame.height) }
                    ?: return publish(
                        AutoWallsRunProgress(
                            phase = AutoWallsOpPhase.FAILED,
                            detail = "Could not locate tap bounds for Wall Lv ${rowCandidate.level}",
                            targetWall = rowCandidate,
                            budget = liveBudget,
                            builders = currentBuilders,
                            completedUpgrades = completedUpgrades,
                            goldSpent = goldSpent,
                            elixirSpent = elixirSpent,
                            refusalReason = "row tap box not located",
                        )
                    )
                if (frame.observation.forbidden.any { it.intersects(rowBox) }) {
                    val reason = "Wall row overlaps a protected region"
                    return publish(
                        AutoWallsRunProgress(
                            phase = AutoWallsOpPhase.FAILED,
                            detail = reason,
                            targetWall = rowCandidate,
                            budget = liveBudget,
                            builders = currentBuilders,
                            completedUpgrades = completedUpgrades,
                            goldSpent = goldSpent,
                            elixirSpent = elixirSpent,
                            refusalReason = reason,
                        )
                    )
                }

                gestureAuthority.setAllowWallTapping(true)
                val rowTapped = try {
                    device.wait(AutoWallsRuntime.STEP_MS)
                    ensureRunning()
                    device.tapRow(rowBox)
                } finally {
                    if (!allowFinalConfirmation) {
                        gestureAuthority.setAllowWallTapping(false)
                    }
                }
                if (!rowTapped) {
                    val reason = "Wall row tap did not complete"
                    return publish(
                        AutoWallsRunProgress(
                            phase = AutoWallsOpPhase.FAILED,
                            detail = reason,
                            targetWall = rowCandidate,
                            budget = liveBudget,
                            builders = currentBuilders,
                            completedUpgrades = completedUpgrades,
                            goldSpent = goldSpent,
                            elixirSpent = elixirSpent,
                            refusalReason = reason,
                        )
                    )
                }

                // Observe selected-wall action dock & validate.
                publish(
                    AutoWallsRunProgress(
                        phase = AutoWallsOpPhase.UPGRADING,
                        detail = "Validating selected Wall dock",
                        targetWall = rowCandidate,
                        dockCurrentLevel = (rowCandidate.level - 1).takeIf { it > 0 },
                        dockNextLevel = rowCandidate.level,
                        budget = liveBudget,
                        builders = currentBuilders,
                        completedUpgrades = completedUpgrades,
                        goldSpent = goldSpent,
                        elixirSpent = elixirSpent,
                    )
                )
                device.wait(AutoWallsRuntime.SETTLE_MS)
                ensureRunning()
                val dockFrame = device.observe()
                    ?: return publish(
                        AutoWallsRunProgress(
                            phase = AutoWallsOpPhase.FAILED,
                            detail = "No screen frame after selecting wall row",
                            targetWall = rowCandidate,
                            budget = liveBudget,
                            builders = currentBuilders,
                            completedUpgrades = completedUpgrades,
                            goldSpent = goldSpent,
                            elixirSpent = elixirSpent,
                            refusalReason = "no confirmation frame",
                        )
                    )

                val dockCheck = UpgradeConfirmation.validate(
                    dockFrame.lines, rowCandidate, dockFrame.currencyAt
                )
                if (dockCheck is UpgradeConfirmation.Result.Refuse) {
                    val reason = dockCheck.reason
                    return publish(
                        AutoWallsRunProgress(
                            phase = AutoWallsOpPhase.FAILED,
                            detail = reason,
                            targetWall = rowCandidate,
                            budget = liveBudget,
                            builders = currentBuilders,
                            completedUpgrades = completedUpgrades,
                            goldSpent = goldSpent,
                            elixirSpent = elixirSpent,
                            refusalReason = reason,
                        )
                    )
                }
                val confirmedDock = dockCheck as UpgradeConfirmation.Result.Confirm

                if (!allowFinalConfirmation) {
                    // Safety guard intentionally pauses before resource expenditure until physical validation passes.
                    val lvlText = confirmedDock.currentLevel?.let { "Lv $it -> ${confirmedDock.nextUpgradeLevel}" }
                        ?: "Lv ${confirmedDock.nextUpgradeLevel}"
                    val guardDetail = "Validated $lvlText dock (${AutoWallsScan.priceLabel(confirmedDock.price)} ${confirmedDock.currency}) · ${WallConfirmPolicy.FINAL_CONFIRMATION_DISABLED_REASON}"
                    return publish(
                        AutoWallsRunProgress(
                            phase = AutoWallsOpPhase.STOPPED,
                            detail = guardDetail,
                            targetWall = rowCandidate,
                            dockCurrentLevel = confirmedDock.currentLevel,
                            dockNextLevel = confirmedDock.nextUpgradeLevel,
                            budget = liveBudget,
                            builders = currentBuilders,
                            completedUpgrades = completedUpgrades,
                            goldSpent = goldSpent,
                            elixirSpent = elixirSpent,
                            refusalReason = WallConfirmPolicy.FINAL_CONFIRMATION_DISABLED_REASON,
                        )
                    )
                }

                // Re-verify live reserve & execute allowed Gold/Elixir button tap.
                val resourceTarget = confirmedDock.buttonBox?.let {
                    ScreenBox.fromOcr(it, dockFrame.width, dockFrame.height)
                } ?: confirmButtonBox(dockFrame)
                    ?: return publish(
                        AutoWallsRunProgress(
                            phase = AutoWallsOpPhase.FAILED,
                            detail = "Could not locate ${rowCandidate.currency} Upgrade button on dock",
                            targetWall = rowCandidate,
                            budget = liveBudget,
                            builders = currentBuilders,
                            completedUpgrades = completedUpgrades,
                            goldSpent = goldSpent,
                            elixirSpent = elixirSpent,
                            refusalReason = "resource button not located",
                        )
                    )
                if (dockFrame.observation.forbidden.any { it.intersects(resourceTarget) }) {
                    return publish(
                        AutoWallsRunProgress(
                            phase = AutoWallsOpPhase.FAILED,
                            detail = "Resource button overlaps protected Wall Ring / gem control",
                            targetWall = rowCandidate,
                            budget = liveBudget,
                            builders = currentBuilders,
                            completedUpgrades = completedUpgrades,
                            goldSpent = goldSpent,
                            elixirSpent = elixirSpent,
                            refusalReason = "forbidden overlap",
                        )
                    )
                }

                val resourceTapped = try {
                    device.wait(AutoWallsRuntime.STEP_MS)
                    ensureRunning()
                    device.tapConfirm(resourceTarget)
                } finally {
                    if (config.upgradeMode == WallUpgradeMode.ONE_WALL) {
                        gestureAuthority.setAllowWallTapping(false)
                    }
                }
                if (!resourceTapped) {
                    return publish(
                        AutoWallsRunProgress(
                            phase = AutoWallsOpPhase.FAILED,
                            detail = "Upgrade button tap failed",
                            targetWall = rowCandidate,
                            budget = liveBudget,
                            builders = currentBuilders,
                            completedUpgrades = completedUpgrades,
                            goldSpent = goldSpent,
                            elixirSpent = elixirSpent,
                            refusalReason = "confirm tap failed",
                        )
                    )
                }

                device.wait(AutoWallsRuntime.SETTLE_MS)
                ensureRunning()
                var afterFrame = device.observe()
                    ?: return publish(
                        AutoWallsRunProgress(
                            phase = AutoWallsOpPhase.FAILED,
                            detail = "Lost frame after tapping Upgrade",
                            targetWall = rowCandidate,
                            budget = liveBudget,
                            builders = currentBuilders,
                            completedUpgrades = completedUpgrades,
                            goldSpent = goldSpent,
                            elixirSpent = elixirSpent,
                            refusalReason = "post-upgrade frame unavailable",
                        )
                    )

                // Handle optional secondary confirmation modal if Clash displays one after dock Upgrade tap.
                if (confirmedDock.isSelectedWallDock) {
                    val modalCheck = UpgradeConfirmation.validate(
                        afterFrame.lines, rowCandidate, afterFrame.currencyAt
                    )
                    if (modalCheck is UpgradeConfirmation.Result.Confirm && !modalCheck.isSelectedWallDock) {
                        val modalBtn = modalCheck.buttonBox?.let {
                            ScreenBox.fromOcr(it, afterFrame.width, afterFrame.height)
                        } ?: confirmButtonBox(afterFrame)
                            ?: return publish(
                                AutoWallsRunProgress(
                                    phase = AutoWallsOpPhase.FAILED,
                                    detail = "Secondary confirmation button not located",
                                    targetWall = rowCandidate,
                                    budget = liveBudget,
                                    builders = currentBuilders,
                                    completedUpgrades = completedUpgrades,
                                    goldSpent = goldSpent,
                                    elixirSpent = elixirSpent,
                                    refusalReason = "confirm button not located",
                                )
                            )
                        device.wait(AutoWallsRuntime.STEP_MS)
                        ensureRunning()
                        if (!device.tapConfirm(modalBtn)) {
                            return publish(
                                AutoWallsRunProgress(
                                    phase = AutoWallsOpPhase.FAILED,
                                    detail = "Final game confirmation tap failed",
                                    targetWall = rowCandidate,
                                    budget = liveBudget,
                                    builders = currentBuilders,
                                    completedUpgrades = completedUpgrades,
                                    goldSpent = goldSpent,
                                    elixirSpent = elixirSpent,
                                    refusalReason = "modal confirm failed",
                                )
                            )
                        }
                        device.wait(AutoWallsRuntime.SETTLE_MS)
                        ensureRunning()
                        afterFrame = device.observe() ?: afterFrame
                    } else if (modalCheck is UpgradeConfirmation.Result.Refuse) {
                        val norm = AutoWallsSafety.normalize(modalCheck.reason)
                        if (norm.contains("busy") || norm.contains("insufficient") ||
                            norm.contains("premium") || norm.contains("bulk")
                        ) {
                            return publish(
                                AutoWallsRunProgress(
                                    phase = AutoWallsOpPhase.FAILED,
                                    detail = modalCheck.reason,
                                    targetWall = rowCandidate,
                                    budget = liveBudget,
                                    builders = currentBuilders,
                                    completedUpgrades = completedUpgrades,
                                    goldSpent = goldSpent,
                                    elixirSpent = elixirSpent,
                                    refusalReason = modalCheck.reason,
                                )
                            )
                        }
                    }
                }

                // 5. Independent verification of resource delta + wall count delta.
                publish(
                    AutoWallsRunProgress(
                        phase = AutoWallsOpPhase.VERIFYING,
                        detail = "Verifying wall count and resource deduction",
                        targetWall = rowCandidate,
                        dockCurrentLevel = confirmedDock.currentLevel,
                        dockNextLevel = confirmedDock.nextUpgradeLevel,
                        budget = liveBudget,
                        builders = currentBuilders,
                        completedUpgrades = completedUpgrades,
                        goldSpent = goldSpent,
                        elixirSpent = elixirSpent,
                    )
                )
                val afterResources = refreshVerifiedCounters(afterFrame, null)
                val afterRows = afterFrame.candidates()
                val verification = UpgradeVerification.verify(
                    before = beforeRows,
                    attempted = rowCandidate,
                    after = afterRows,
                    resourcesBefore = beforeResources,
                    resourcesAfter = afterResources,
                )
                if (verification !is UpgradeVerification.Result.Verified) {
                    val unverifiedReason = (verification as UpgradeVerification.Result.Unverified).reason
                    repository.record(
                        WallEvent(
                            status = WallEventStatus.FAILED,
                            level = rowCandidate.level,
                            price = rowCandidate.price,
                            currency = rowCandidate.currency,
                            detail = "attempted but unverified: $unverifiedReason",
                        ),
                        at = now(),
                    )
                    return publish(
                        AutoWallsRunProgress(
                            phase = AutoWallsOpPhase.FAILED,
                            detail = "Upgrade unverified: $unverifiedReason",
                            targetWall = rowCandidate,
                            budget = liveBudget,
                            builders = currentBuilders,
                            completedUpgrades = completedUpgrades,
                            goldSpent = goldSpent,
                            elixirSpent = elixirSpent,
                            refusalReason = unverifiedReason,
                        )
                    )
                }

                // Strictly verified! Record upgrade and spend.
                completedUpgrades++
                if (rowCandidate.currency == "gold") goldSpent += rowCandidate.price else elixirSpent += rowCandidate.price
                repository.record(
                    WallEvent(
                        status = WallEventStatus.VERIFIED,
                        level = rowCandidate.level,
                        price = rowCandidate.price,
                        currency = rowCandidate.currency,
                        detail = verification.detail,
                    ),
                    at = now(),
                )
                triggerState = triggerState.copy(
                    counters = triggerState.counters.onVerifiedUpgrade(now())
                )
                repository.saveTrigger(triggerState)

                frame = afterFrame
                counters = afterResources
                mergedRows = mergeAfterUpgrade(mergedRows, afterRows, rowCandidate)
                val updatedBudget = WallBudget.snapshot(
                    config = config,
                    trigger = triggerConfig,
                    counters = counters,
                    goldSpentSoFar = goldSpent,
                    elixirSpentSoFar = elixirSpent,
                    upgradesCompleted = completedUpgrades,
                )
                lastBudget = updatedBudget

                if (config.upgradeMode == WallUpgradeMode.ONE_WALL || !updatedBudget.canCompleteAnotherWall()) {
                    val doneDetail = "Completed $completedUpgrades wall upgrade(s) · ${verification.detail}"
                    return publish(
                        AutoWallsRunProgress(
                            phase = AutoWallsOpPhase.COMPLETED,
                            detail = doneDetail,
                            targetWall = rowCandidate,
                            dockCurrentLevel = confirmedDock.currentLevel,
                            dockNextLevel = confirmedDock.nextUpgradeLevel,
                            budget = updatedBudget,
                            builders = currentBuilders,
                            completedUpgrades = completedUpgrades,
                            goldSpent = goldSpent,
                            elixirSpent = elixirSpent,
                        )
                    )
                }

                // Refresh live builder reading before starting the next wall in Budget mode.
                val nextBuilders = readBuildersConsensus(frame)
                if (nextBuilders.isDecisive) currentBuilders = nextBuilders
                if (!currentBuilders.isAvailable) {
                    return publish(
                        AutoWallsRunProgress(
                            phase = AutoWallsOpPhase.COMPLETED,
                            detail = "Completed $completedUpgrades upgrade(s) · no free builders remaining",
                            targetWall = rowCandidate,
                            budget = updatedBudget,
                            builders = currentBuilders,
                            completedUpgrades = completedUpgrades,
                            goldSpent = goldSpent,
                            elixirSpent = elixirSpent,
                        )
                    )
                }
            }
        } catch (e: CancellationException) {
            publish(
                AutoWallsRunProgress(
                    phase = AutoWallsOpPhase.STOPPED,
                    detail = "Run stopped (${completedUpgrades} completed)",
                    targetWall = currentTarget,
                    budget = lastBudget,
                    builders = currentBuilders,
                    completedUpgrades = completedUpgrades,
                    goldSpent = goldSpent,
                    elixirSpent = elixirSpent,
                    refusalReason = "stopped by user",
                )
            )
            throw e
        } finally {
            gestureAuthority.setAllowWallTapping(false)
            gestureAuthority.revokeWallGrants()
            gestureAuthority.endWallTxn()
            ScanGate.end(sessionId)
            device.scanOwnerId = 0L
            activeSessionId = 0L
        }
    }

    private suspend fun ensureRunning() {
        coroutineContext.ensureActive()
        if (stopRequested) {
            throw CancellationException("Auto Walls stopped by user")
        }
    }

    private fun effectiveSelectionConfig(
        config: AutoWallsConfig,
    ): WallSelectionConfig {
        val policy = WallCurrencyPolicy.fromSelection(config.selection)
        return when (policy) {
            WallCurrencyPolicy.GOLD_ONLY,
            WallCurrencyPolicy.ELIXIR_ONLY -> policy.toSelectionConfig(config.selection)
            WallCurrencyPolicy.SMART_SELECTION -> config.selection.copy(
                currency = WallCurrency.BOTH,
                smartCurrency = true,
            )
        }
    }

    private suspend fun openBuildMenuIfNeeded(
        initialFrame: WallFrame,
        initialMenu: WallMenu.State,
    ): Triple<WallFrame?, WallMenu.State?, String?> {
        var frame = initialFrame
        var menu = initialMenu
        var entry = WallRunNow.entry(menu, frame.observation.state, frame.observation.confidence)
        if (entry is WallRunNow.Entry.Abort &&
            frame.observation.state == GameState.HOME &&
            frame.observation.confidence < WallRunNow.MIN_STATE_CONFIDENCE
        ) {
            device.wait(AutoWallsScanner.HOME_RECAPTURE_WAIT_MS)
            ensureRunning()
            device.observeAgain()?.let { retry ->
                frame = retry
                menu = WallMenu.inspect(frame.lines, frame.height, frame.width)
                entry = WallRunNow.entry(menu, frame.observation.state, frame.observation.confidence)
            }
        }
        return when (entry) {
            WallRunNow.Entry.AlreadyOpen -> Triple(frame, menu, null)
            is WallRunNow.Entry.Abort -> Triple(null, null, (entry as WallRunNow.Entry.Abort).reason)
            WallRunNow.Entry.OpenMenu -> {
                val buildTarget = BuildButtonLocator.locate(frame.lines, frame.width, frame.height)
                if (!device.tapBuildButton(buildTarget.box)) {
                    Triple(null, null, "Could not tap Build button")
                } else {
                    var attempts = 0
                    while (attempts < WallRunNow.MENU_ATTEMPTS) {
                        ensureRunning()
                        device.wait(WallRunNow.MENU_POLL_MS)
                        val candidate = device.observe() ?: continue
                        val cMenu = WallMenu.inspect(candidate.lines, candidate.height, candidate.width)
                        if (cMenu.scanEnabled) {
                            return Triple(candidate, cMenu, null)
                        }
                        attempts++
                    }
                    Triple(null, null, "Build menu did not open cleanly")
                }
            }
        }
    }

    private data class SinglePassScan(
        val firstFrame: WallFrame,
        val lastFrame: WallFrame,
        val rows: List<WallCandidate>,
        val rowViewports: Map<String, Int>,
        val currentViewport: Int,
        val distinctViewports: Int,
        val bottomReached: Boolean,
        val movementObserved: Boolean,
        val counters: WallCounters.Reading,
        val builders: BuilderDetection.Reading?,
        val note: String?,
        val stopReason: String,
        val abortedReason: String?,
    )

    private suspend fun scanSinglePass(
        initialFrame: WallFrame,
        initialBuilders: BuilderDetection.Reading?,
    ): SinglePassScan? {
        var frame = initialFrame
        val firstFrame = initialFrame
        var merged = emptyList<WallCandidate>()
        val rowViewports = LinkedHashMap<String, Int>()
        val balanceSamples = mutableListOf(firstFrame.counters())
        var counters = refreshVerifiedCounters(firstFrame, null)
        var builders = initialBuilders
        var scrolled = 0
        var viewports = 1
        var unchanged = 0
        var unreadable = 0
        var bottom = false
        var moved = false
        var stopReason: String
        var note: String? = null
        var aborted: String? = null

        while (true) {
            if (isStopped()) return null
            ensureRunning()

            val menu = WallMenu.inspect(frame.lines, frame.height, frame.width)
            if (!menu.scanEnabled) {
                aborted = "Buildings & Heroes closed unexpectedly during scan"
                stopReason = "menu-closed"
                break
            }
            val found = frame.candidates()
            val beforeMergeIds = merged.map { groupKey(it) }.toSet()
            val mergeResult = WallMenu.merge(merged, found)
            merged = mergeResult.rows
            for (c in found) {
                val key = groupKey(c)
                if (key !in beforeMergeIds || key !in rowViewports) {
                    rowViewports.putIfAbsent(key, scrolled)
                }
            }

            if (!frame.fromCache && scrolled > 0) {
                balanceSamples += frame.counters()
                counters = WallCounters.agree(balanceSamples, previous = counters)
            }
            val nextBuilder = BuilderDetection.detect(
                frame.lines, frame.width, frame.height, frame.builderFaceAt
            )
            if (WallBuilderState.isUsable(nextBuilder) &&
                (builders == null || !builders.isDecisive || nextBuilder.confidence >= builders.confidence)
            ) {
                builders = nextBuilder
            }

            if (viewports >= WallMenu.MAX_VIEWPORTS || scrolled >= MAX_SINGLE_PASS_SCROLLS) {
                stopReason = "viewport-cap"
                note = "stopped after $viewports viewport(s) before confirming bottom"
                break
            }

            val panel = WallListTraversal.measurePanel(frame.lines, frame.width, frame.height)
            val prevAnchors = WallListTraversal.anchors(frame.lines, menu.listTop.takeIf { it > 0 })
            val prevProfile = frame.visualProfile?.invoke()

            val swipe = device.scrollDetailed(panel)
            if (!swipe.completed) {
                stopReason = "scroll-rejected"
                note = swipe.reason ?: "scroll rejected"
                break
            }
            scrolled++
            device.wait(AutoWallsScanner.SCROLL_SETTLE_MS)
            if (isStopped()) return null
            ensureRunning()

            var nextFrame = device.observe()
            if (nextFrame == null) {
                device.wait(AutoWallsScanner.SCROLL_SETTLE_MS)
                nextFrame = device.observe()
            }
            if (nextFrame == null) {
                aborted = "Screen capture failed during scan"
                stopReason = "capture-failed"
                break
            }

            val nextMenu = WallMenu.inspect(nextFrame.lines, nextFrame.height, nextFrame.width)
            val nextAnchors = WallListTraversal.anchors(nextFrame.lines, nextMenu.listTop.takeIf { it > 0 })
            val nextProfile = nextFrame.visualProfile?.invoke()
            val verdict = WallListTraversal.compareMovement(prevAnchors, nextAnchors, prevProfile, nextProfile)
            when (verdict.movement) {
                WallListTraversal.Movement.MOVED -> {
                    moved = true
                    unchanged = 0
                    unreadable = 0
                    viewports++
                }
                WallListTraversal.Movement.UNCHANGED -> {
                    unchanged++
                    unreadable = 0
                }
                WallListTraversal.Movement.NO_EVIDENCE -> unreadable++
            }
            frame = nextFrame
            if (unchanged >= 2 && panel != null) {
                bottom = true
                stopReason = "bottom-confirmed"
                break
            }
            if (unreadable >= 3) {
                stopReason = "unreadable-cap"
                note = "repeated unreadable frames while scanning"
                break
            }
        }

        return SinglePassScan(
            firstFrame = firstFrame,
            lastFrame = frame,
            rows = merged,
            rowViewports = rowViewports,
            currentViewport = scrolled,
            distinctViewports = viewports,
            bottomReached = bottom,
            movementObserved = moved,
            counters = counters,
            builders = builders,
            note = note,
            stopReason = stopReason,
            abortedReason = aborted,
        )
    }

    private data class LocatedRow(val frame: WallFrame, val row: WallCandidate)

    private suspend fun relocateTargetRow(
        startFrame: WallFrame,
        target: WallCandidate,
        currentViewport: Int,
        targetViewport: Int,
    ): LocatedRow? {
        var frame = startFrame
        frame.candidates().firstOrNull { sameIdentity(target, it) }?.let { match ->
            return LocatedRow(frame, match)
        }
        val maxSteps = (currentViewport + 6).coerceAtLeast(10)
        var goingUp = targetViewport <= currentViewport
        var steps = 0
        var reversed = false
        var unchanged = 0
        var prevAnchors: List<WallListTraversal.WallAnchor>? = null
        var prevProfile: WallListTraversal.WallVisualProfile? = null

        while (steps < maxSteps) {
            ensureRunning()
            val menu = WallMenu.inspect(frame.lines, frame.height, frame.width)
            val panel = WallListTraversal.measurePanel(frame.lines, frame.width, frame.height) ?: return null
            val anchors = WallListTraversal.anchors(frame.lines, menu.listTop.takeIf { it > 0 })
            val profile = frame.visualProfile?.invoke()
            if (prevAnchors != null) {
                val verdict = WallListTraversal.compareMovement(prevAnchors, anchors, prevProfile, profile)
                if (verdict.movement == WallListTraversal.Movement.MOVED) unchanged = 0 else unchanged++
            }
            prevAnchors = anchors
            prevProfile = profile

            if (unchanged >= 2) {
                if (reversed) return null
                goingUp = !goingUp
                unchanged = 0
                reversed = true
            }
            val scrolled = if (goingUp) device.scrollUp(panel) else device.scroll(panel)
            if (!scrolled) return null
            steps++
            device.wait(AutoWallsRuntime.SCROLL_SETTLE_MS)
            ensureRunning()
            frame = device.observe() ?: return null
            frame.candidates().firstOrNull { sameIdentity(target, it) }?.let { match ->
                return LocatedRow(frame, match)
            }
        }
        return null
    }

    private suspend fun readBuildersConsensus(frame: WallFrame): BuilderDetection.Reading {
        val readings = mutableListOf(
            BuilderDetection.detect(frame.lines, frame.width, frame.height, frame.builderFaceAt)
        )
        var attempt = 1
        while (!(readings.size == 1 && readings.first().isDecisive) &&
            !BuilderDetection.majority(readings).isDecisive &&
            attempt <= BUILDER_RECAPTURE_COUNT
        ) {
            ensureRunning()
            device.wait(AutoWallsRuntime.BUILDER_RECAPTURE_WAIT_MS)
            val again = device.observeAgain() ?: break
            attempt++
            readings += BuilderDetection.detect(again.lines, again.width, again.height, again.builderFaceAt)
        }
        return BuilderDetection.majority(readings)
    }

    private suspend fun refreshVerifiedCounters(
        frame: WallFrame,
        previous: WallCounters.Reading?,
    ): WallCounters.Reading {
        val samples = mutableListOf(frame.counters())
        var attempt = 1
        while (attempt < 2) {
            ensureRunning()
            val again = device.observeAgain() ?: break
            attempt++
            samples += again.counters()
        }
        return WallCounters.agree(samples, previous = previous)
    }

    private fun confirmButtonBox(frame: WallFrame): ScreenBox? {
        frame.observation.confirmButton?.let { return it }
        val box = frame.lines.firstOrNull {
            AutoWallsSafety.normalize(it.text).contains("confirm")
        }?.box ?: return null
        return ScreenBox.fromOcr(box, frame.width, frame.height)
    }

    private fun sameIdentity(expected: WallCandidate, actual: WallCandidate): Boolean {
        if (actual.state != WallRowState.IDENTIFIED) return false
        if (expected.level != actual.level || expected.currency != actual.currency) return false
        if (expected.price > 0L && actual.price > 0L && expected.price != actual.price) return false
        if (expected.count != null && actual.count != null) {
            // In Budget mode a wall stack count may decrease by 1 between walls of the same level.
            if (actual.count > expected.count) return false
        }
        return true
    }

    private fun mergeAfterUpgrade(
        existing: List<WallCandidate>,
        afterRows: List<WallCandidate>,
        upgraded: WallCandidate,
    ): List<WallCandidate> {
        if (afterRows.isEmpty()) return existing
        val updated = existing.toMutableList()
        val oldCount = upgraded.count
        val idx = updated.indexOfFirst {
            it.level == upgraded.level && it.currency == upgraded.currency &&
                (oldCount == null || it.count == oldCount)
        }
        val replacement = afterRows.firstOrNull {
            it.level == upgraded.level && it.currency == upgraded.currency
        }
        if (idx >= 0) {
            if (replacement != null) {
                updated[idx] = replacement.copy(listIndex = updated[idx].listIndex)
            } else if (oldCount != null && oldCount <= 1) {
                updated.removeAt(idx)
            }
        }
        return WallMenu.merge(updated, afterRows).rows
    }

    private fun groupKey(c: WallCandidate): String = "L${c.level}|${c.currency}|C${c.count ?: -1}"

    companion object {
        private val SESSION_IDS = AtomicLong(1000L)
        private const val BUILDER_RECAPTURE_COUNT = 3
        private const val MAX_SINGLE_PASS_SCROLLS = 30
    }
}
