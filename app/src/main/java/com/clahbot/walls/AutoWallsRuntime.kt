package com.clahbot.walls

import com.clahbot.execution.MacroTimeline
import com.clahbot.game.GameState
import com.clahbot.game.ScreenBox
import com.clahbot.game.ScreenObservation
import com.clahbot.gesture.GestureAuthority
import com.clahbot.gesture.ScanGate
import com.clahbot.ocr.BuilderFaceKind
import com.clahbot.ocr.OcrBox
import com.clahbot.ocr.OcrLine
import com.clahbot.ocr.ResourceKind

/**
 * One captured game frame plus everything the wall pipeline reads from it: the
 * classified screen, the OCR lines, the frame geometry and the resource-icon
 * classifier. The classifier is injected so the whole pipeline stays JVM-testable
 * with a fake; the Android adapter supplies the real icon sampler.
 */
class WallFrame(
    val observation: ScreenObservation,
    val lines: List<OcrLine>,
    val width: Int,
    val height: Int,
    /** System.currentTimeMillis() when the source frame was captured. */
    val capturedAtMillis: Long = 0L,
    val classify: (OcrBox) -> ResourceKind?
) {
    /** Monotonic capture identifier assigned by the real device adapter (0 in synthetic tests). */
    var captureId: Long = 0L

    /** True when the primary pass reused cached OCR lines rather than running a fresh OCR read. */
    var fromCache: Boolean = false

    /** Names of regions whose OCR came from cache on this frame. */
    var cachedRegions: Set<String> = emptySet()

    /** Fast bitmap digest identifying distinct underlying screenshot pixels. */
    var screenshotDigest: Long = 0L
    /**
     * Reads the builder face above a fraction badge. The real adapter installs
     * a bitmap sampler; tests can pass a stub. The default returns null, which
     * makes [BuilderDetection] report UNCERTAIN rather than guess a slot.
     */
    var builderFaceAt: (OcrBox) -> BuilderFaceKind? = { null }

    /**
     * Optional diagnostic of the face sampler (template scores and geometry).
     * Only the Android adapter installs it; it is used for the persistent scan
     * log so a wrong builder count can be explained from the log alone.
     */
    var builderFaceDetail: () -> String = { "" }

    /** Currency of a price box, derived from the same icon classifier. */
    val currencyAt: (OcrBox) -> String? = { box ->
        when (classify(box)) {
            ResourceKind.GOLD -> "gold"
            ResourceKind.ELIXIR -> "elixir"
            ResourceKind.DARK -> "dark"
            null -> null
        }
    }

    fun counters(previous: WallCounters.Reading? = null): WallCounters.Reading {
        // Gold and Elixir counters sit in the top HUD left of the open Buildings
        // & Heroes panel (`x < panelLeft`). Filtering the entire screen width by
        // `box.bottom <= menu.listTop` previously clipped the Elixir counter (which
        // sits ~10–14% down the screen, strictly below the ~5% panel caption).
        // Instead, exclude only lines INSIDE the right-hand list panel that fall
        // below its header (`box.centerX >= panelLeft && box.bottom > menuTop`),
        // keeping all left-of-panel HUD counters intact across the top HUD band.
        val menu = if (width > 0 && height > 0) WallMenu.inspect(lines, height, width) else null
        val panelLeft = if (menu != null && menu.scanEnabled && width > height) {
            WallDiscovery.panelLeftBound(lines, width, height)
        } else {
            0
        }
        val menuTop = menu?.takeIf { it.headerDetected }?.listTop?.takeIf { it > 0 } ?: 0
        val stripFraction = if (width > height) COUNTER_STRIP_FRACTION else PORTRAIT_COUNTER_STRIP_FRACTION
        val stripLimit = (height * stripFraction).toInt()
        val scoped = if (height <= 0) {
            lines
        } else {
            lines.filter { line ->
                val box = line.box ?: return@filter false
                if (panelLeft > 0) {
                    val insidePanelBelowHeader = box.centerX >= panelLeft &&
                        (menuTop <= 0 || box.bottom > menuTop)
                    !insidePanelBelowHeader && box.centerY <= stripLimit
                } else if (menu != null && menu.scanEnabled && menuTop > 0) {
                    box.bottom <= menuTop && box.centerY <= stripLimit
                } else {
                    box.centerY <= stripLimit
                }
            }
        }
        return WallCounters.read(scoped, width, height, classify, previous, capturedAtMillis)
    }

    /**
     * Round 4.4 Stage 1: resolves a wall level from the row's `x N` quantity
     * using the active imported village profile. Null means "no profile is
     * active"; the legacy badge heuristic then applies. When non-null it is
     * the only source of a level for a list row — the live list has no badge.
     */
    var wallLevelResolver: ((Int) -> Int?)? = null

    /** Horizontal card-divider Y coordinates detected inside the list panel bitmap. */
    var cardDividerYs: List<Int> = emptyList()

    fun candidates(): List<WallCandidate> =
        WallDiscovery.discover(
            lines = lines,
            frameHeight = height,
            levelForQuantity = wallLevelResolver,
            frameWidth = width,
            cardDividerYs = cardDividerYs,
            currencyAt = currencyAt
        )

    /**
     * Optional OCR-free view of the list panel, attached by the Android adapter
     * (Round 3.5 Stage D). Movement detection may never rest on OCR alone: a
     * frame where OCR reads nothing proves nothing, and a frame where OCR reads
     * the same repeated rows proves nothing either. The profile is coarse mean
     * luminance bands over the panel region, so a scroll changes it even when
     * every line of text is identical. Tests and headless callers leave it null
     * and the verdict degrades to anchors-only, which the log states.
     */
    var visualProfile: (() -> WallListTraversal.WallVisualProfile?)? = null

    private companion object {
        /** Share of the frame height the top resource HUD occupies (matches [WallCounters.TOP_LIMIT_FRACTION]). */
        const val COUNTER_STRIP_FRACTION = WallCounters.TOP_LIMIT_FRACTION

        /** Portrait / full-width test layouts place HUD counters in the top 12% above wall rows (top >= 300). */
        const val PORTRAIT_COUNTER_STRIP_FRACTION = 0.12f
    }
}

/**
 * The thin device seam the runtime drives. The real adapter wraps the shared
 * capture/OCR/classify pass, the accessibility gesture dispatcher and a scroll;
 * a fake serves frames and records taps so every stage is testable on the JVM.
 */
interface WallDevice {
    suspend fun observe(): WallFrame?

    /**
     * Round 4.3 Stage 2: an OCR-free fingerprint of the current screen, used by
     * the scroll-settle poll. Waiting for a scroll to finish must never pay for
     * a full OCR pass, so the poll samples this cheap grid instead of [observe].
     *
     * The default is null, which means "this device cannot fingerprint"; the
     * scanner then falls back to the documented fixed settle. JVM fakes keep
     * the old deterministic timing, so no scripted test changes behaviour.
     */
    suspend fun fingerprint(): IntArray? = null

    /**
     * Captures the SAME screen again, for a re-read of a field that did not come
     * out cleanly (the builder strip's fraction, a level badge, a price).
     *
     * A re-read is a fresh screenshot of the frame already on screen: it must not
     * advance a scripted sequence of screens. That is why it is a separate seam —
     * a JVM fake serves a queue of screens to model the scan, and a re-read that
     * silently consumed the next entry would make every scripted test lie about
     * what the scanner saw.
     */
    suspend fun observeAgain(): WallFrame? = observe()

    suspend fun tap(box: ScreenBox): Boolean

    /**
     * Taps one wall row to open its confirmation dialog (Round 4.2).
     *
     * A distinct seam from [tap] so the Android device can require its own
     * one-shot selection grant and reason. The default keeps every existing
     * fake and caller working by delegating to [tap]; production overrides it.
     */
    suspend fun tapRow(box: ScreenBox): Boolean = tap(box)

    /**
     * Taps the confirmation dialog's Confirm button (Round 4.2).
     *
     * A distinct seam from [tap] so the Android device can require its own
     * one-shot confirmation grant, separate from the row-selection grant.
     */
    suspend fun tapConfirm(box: ScreenBox): Boolean = tap(box)

    /**
     * The one-shot Build-hammer navigation tap Run now may send while
     * "Allow tapping" is off. It is a distinct permission from the upgrade tap
     * in [tap] (a dedicated gesture reason and a scoped navigation grant), it
     * never starts a wall transaction, and it must only ever target the
     * village Build button. Returning false means the gesture was not
     * dispatched; the run then aborts without a fallback.
     */
    suspend fun tapBuildButton(box: ScreenBox): Boolean = false

    /**
     * The one-shot `Wall` / `Walls` navigation-row tap that opens the wall
     * screen from the Buildings & Heroes menu.
     *
     * It is a distinct permission from [tapBuildButton] (a different gesture
     * reason and a different scoped grant), it never starts a wall transaction,
     * and it must only ever target a navigation row that was read on the
     * current frame. Returning false means the gesture was not dispatched; the
     * run then aborts without a fallback.
     */
    suspend fun tapWallEntry(box: ScreenBox): Boolean = false

    /**
     * One scroll swipe. [panel] is the list region the scanner measured on the
     * current frame; when it is null the device falls back to its documented
     * screen fractions and the dispatch log says so. The swipe is only ever a
     * read-only list move: no selection, upgrade or confirmation here.
     */
    data class ScrollDispatchResult(
        val completed: Boolean,
        val reason: String? = null
    )

    suspend fun scroll(panel: WallListTraversal.WallListPanel? = null): Boolean

    /** Exact failure reason for the last rejected/failed scroll, if any. */
    fun lastScrollFailureReason(): String? = null

    /** Dispatches one scroll swipe and returns both completion and exact rejection reason. */
    suspend fun scrollDetailed(panel: WallListTraversal.WallListPanel? = null): ScrollDispatchResult {
        val ok = scroll(panel)
        return ScrollDispatchResult(
            completed = ok,
            reason = if (ok) null else (lastScrollFailureReason() ?: "rejected at dispatch point")
        )
    }

    /**
     * Scrolls the list back up by at most [steps] controlled swipes to restore
     * the position the scan started from. Returns how many reverse swipes were
     * actually performed. Cancellation-safe callers invoke this from a
     * NonCancellable finally block.
     */
    suspend fun scrollBack(
        steps: Int,
        panel: WallListTraversal.WallListPanel? = null,
    ): Int = 0

    /**
     * One corrective upward swipe inside the list panel, used when the
     * post-restore signature does not match the pre-scan top signature.
     * Returns false when the gesture could not be dispatched.
     *
     * The scanner goes through this seam instead of calling the accessibility
     * service directly, so the JVM tests can drive the restore path.
     */
    suspend fun scrollUp(panel: WallListTraversal.WallListPanel? = null): Boolean =
        scrollBack(1, panel) > 0

    suspend fun wait(ms: Long)
    fun now(): Long
    /** Release exclusive wall-upgrade ownership, if any. Safe to call when idle. */
    fun endWallTxn()

    /**
     * Id of the scan that currently owns the screen.
     *
     * The scanner sets it right after it takes the [ScanGate]; the device uses
     * it as the gesture session id so the shared [GestureAuthority] recognises
     * the scan's own swipe while the gate is held and refuses every other
     * automation surface.
     */
    var scanOwnerId: Long
}

/**
 * The reserve re-check immediately before the confirm tap (PRD §5.4). It uses the
 * actual discounted confirmation price, never the list price, and refuses an
 * unreadable balance or price rather than guessing.
 */
object AutoWallsReserve {
    data class Result(val ok: Boolean, val reason: String)

    fun recheck(balance: Long?, reserve: Long, actualCost: Long, currency: String): Result {
        if (balance == null) return Result(false, "$currency balance not readable before confirm")
        if (actualCost <= 0L) return Result(false, "confirm price not readable")
        val remaining = balance - actualCost
        return if (remaining >= reserve) {
            Result(true, "$currency keeps $remaining after cost $actualCost (reserve $reserve)")
        } else {
            Result(false, "$currency $balance minus cost $actualCost breaks reserve $reserve")
        }
    }
}

/**
 * Drives [AutoWallsMachine] against a live [WallDevice] (Auto Walls 2.0 runtime,
 * PRD §3–§9). The machine remains the single execution authority: this class only
 * captures frames, relocates the selected wall on the current scan, dispatches the
 * gestures the machine asks for, re-checks the reserve against the confirmed price,
 * and feeds the post-upgrade re-scan back for verification.
 *
 * Safety is never bypassed here:
 *  - with [AutoWallsConfig.allowTapping] false the machine stops at SAFETY_BLOCKED
 *    before any tap, so production runs discover and select but never upgrade;
 *  - a successful gesture is never treated as an upgrade — only
 *    [UpgradeVerification] may mark one verified, and only a verified upgrade
 *    feeds the counters;
 *  - an unsafe screen, a never-press overlap, a stale row or an unreadable balance
 *    stops the run before the corresponding tap.
 */
class AutoWallsRuntime(
    private val session: AutoWallsSession,
    private val device: WallDevice,
    private val speed: Float = 1f,
    private val allowRepeat: Boolean = false,
    private val maxRepeats: Int = DEFAULT_MAX_REPEATS,
    private val log: (String) -> Unit = {},
    /**
     * Round 4.4 Stage 5: reports the machine's phase for every step, so the
     * controller can name the real phase ("selecting the row", "waiting for
     * the game's confirmation", "verifying") instead of guessing from a
     * running-job flag. It carries no decision and no permission.
     */
    private val onPhase: (AutoWallsState) -> Unit = {},
    /**
     * Round 4.4 Stage 5: may the runtime dispatch the FINAL game confirmation
     * tap?
     *
     * Default is FALSE: the last tap spends real resources, and it may only be
     * enabled once a device validation has proved that the row selection lands
     * on the approved wall and that the intermediate confirmation panel is
     * detected. Until then the run stops at the validated dialog, the row stays
     * selected and the user confirms the spend by hand.
     */
    private val allowFinalConfirmation: Boolean = false
) {

    data class Outcome(val state: AutoWallsState, val reason: String, val verifiedUpgrades: Int)

    private var verified = 0
    private var sessionUpgrades = 0
    private var repeats = 0
    private var lastVerified = false

    /** §5.6 execution speed: scale every inter-action delay like a macro gap. */
    fun delayMs(baseMs: Long): Long = MacroTimeline.gapMillis(baseMs, speed)

    /** A genuinely completed attack (results-screen record) feeds the trigger counter. */
    fun onAttackCompleted() {
        val state = session.loadTriggerState()
        session.saveTriggerState(state.copy(counters = state.counters.onAttackCompleted()))
    }

    private fun feedVerifiedUpgrade(now: Long) {
        val state = session.loadTriggerState()
        session.saveTriggerState(state.copy(counters = state.counters.onVerifiedUpgrade(now)))
        sessionUpgrades++
    }

    suspend fun run(manual: Boolean = false): Outcome =
        execute(manual = manual, approved = null, singleShot = false, scan = null)

    /**
     * Round 4.2 production flow: **exactly one wall per explicit user
     * approval**, and then stop.
     *
     * [approved] is the row the user saw and approved in the controller. The
     * runtime still re-reads the wall list and re-locates that row (coordinates
     * are never replayed), but the row it finds must match the approved level,
     * price, currency and group count before the row tap; otherwise the run
     * stops without touching the screen. Repeats are disabled, so a verified
     * upgrade ends the run instead of scanning for a second wall.
     *
     * [scan] is the scan report the approval was based on. It is used for two
     * things only: proving that the approved row really is the row that scan
     * selected, and carrying the scan's builder reading as a fallback when the
     * open wall-list panel hides the builder strip. The builder reading is
     * always a LIVE capture — never imported JSON.
     *
     * Nothing here starts a loop, selects in bulk, pays Gems, or takes the Wall
     * Ring path: only gold/elixir rows with a readable positive price can reach
     * the two scoped taps.
     */
    suspend fun runOnce(
        approved: WallCandidate?,
        scan: AutoWallsScanReport? = null,
    ): Outcome {
        // No approval, no gesture. A caller that cannot name the row the user
        // approved must run a scan and ask again; it may never fall back to
        // "whichever row the machine likes".
        if (approved == null) {
            return Outcome(
                AutoWallsState.SAFETY_BLOCKED,
                "no approved wall: one explicit approval is required",
                verified
            )
        }
        return execute(manual = true, approved = approved, singleShot = true, scan = scan)
    }

    private suspend fun execute(
        manual: Boolean,
        approved: WallCandidate?,
        singleShot: Boolean,
        scan: AutoWallsScanReport? = null,
    ): Outcome {
        val machine = session.machine
            ?: return Outcome(AutoWallsState.DISABLED, "session not started", verified)
        if (machine.state == AutoWallsState.DISABLED) {
            return Outcome(AutoWallsState.DISABLED, "Auto Walls is switched off", verified)
        }

        var action: AutoWallsMachine.Action = AutoWallsMachine.Action.WaitForTrigger
        var lastScan: WallFrame? = null
        var beforeResources: WallCounters.Reading? = null
        var lastBuilderEvidence: BuilderEvidence? = null
        // The approved single-wall run captures the wall list ONCE and reuses
        // that frame for the builder reading and the row discovery.
        var firstFrame: WallFrame? = null

        while (true) {
            // Round 4.4 Stage 3: the phase of the step that is about to run.
            onPhase(machine.state)
            action = when (action) {
                is AutoWallsMachine.Action.WaitForTrigger -> {
                    val evaluation: TriggerEvaluation
                    if (singleShot) {
                        // The approved flow starts on the OPEN wall list: the user
                        // scanned it and approved one row. One capture serves
                        // both the builder reading and the row discovery.
                        val approvedRow = approved
                            ?: return finish(machine, "no approved wall: one explicit approval is required")
                        // The approval must be the row the last scan selected,
                        // and that scan must still be fresh: an old approval may
                        // not spend today's resources on yesterday's row.
                        if (scan != null) {
                            val selected = scan.selected
                            if (selected == null || !sameApprovedWall(approvedRow, selected)) {
                                // Round 4.4 Stage 4: the refusal names the
                                // identity field that changed, so the user sees
                                // WHY the approved wall is not the scanned row.
                                val detail = selected?.let {
                                    WallApprovalGate.identityDifference(approvedRow, it)
                                }
                                return finish(
                                    machine,
                                    "the approved wall is not the wall the last scan selected" +
                                        (detail?.let { ": $it" } ?: "")
                                )
                            }
                            val age = System.currentTimeMillis() - scan.at
                            if (age < 0L || age > APPROVED_SCAN_MAX_AGE_MS) {
                                return finish(
                                    machine,
                                    "the scan behind this approval is too old (${age}ms); scan again"
                                )
                            }
                        }
                        var frame = device.observe()
                            ?: return finish(machine, "no frame to read the wall list")
                        var panel = WallListTraversal.measurePanel(
                            frame.lines, frame.width, frame.height
                        )
                        if (panel == null && frame.observation.state == GameState.HOME) {
                            val buildTarget = BuildButtonLocator.locate(
                                frame.lines, frame.width, frame.height
                            )
                            if (device.tapBuildButton(buildTarget.box)) {
                                for (attempt in 0 until WallRunNow.MENU_ATTEMPTS) {
                                    device.wait(delayMs(WallRunNow.MENU_POLL_MS))
                                    val opened = device.observe() ?: break
                                    val measured = WallListTraversal.measurePanel(
                                        opened.lines, opened.width, opened.height
                                    )
                                    frame = opened
                                    panel = measured
                                    if (measured != null) break
                                }
                            }
                        }
                        firstFrame = frame
                        if (panel == null) {
                            return finish(machine, "the wall list is not open")
                        }
                        lastBuilderEvidence = readBuilderEvidence(frame)
                        evaluation = TriggerEvaluation(
                            listOf(TriggerCondition("approved", true, "one approved wall requested"))
                        )
                    } else if (manual) {
                        // A manual "Run now" bypasses the trigger counters; the
                        // machine's own enabled guard still applies above.
                        evaluation = TriggerEvaluation(
                            listOf(TriggerCondition("manual", true, "manual run requested"))
                        )
                    } else {
                        val frame = device.observe()
                            ?: return finish(machine, "no frame to evaluate the trigger")
                        // Phase 5C: capture builder evidence on the village (HOME)
                        // screen before any upgrade attempt begins.
                        if (frame.observation.state == GameState.HOME) {
                            lastBuilderEvidence = readBuilderEvidence(frame)
                        }
                        val evidence = TriggerEvidence(
                            enabled = machine.state != AutoWallsState.DISABLED,
                            resources = frame.counters(),
                            now = device.now(),
                            upgradesThisSession = sessionUpgrades
                        )
                        evaluation = session.evaluateTrigger(evidence)
                    }
                    val next = machine.onTrigger(evaluation)
                    if (!evaluation.pass) {
                        device.endWallTxn()
                        return Outcome(
                            AutoWallsState.WAITING_FOR_TRIGGER,
                            machine.waitingReason ?: "waiting for the trigger",
                            verified
                        )
                    }
                    next
                }

                is AutoWallsMachine.Action.ScanRows -> {
                    if (singleShot) {
                        val approvedRow = approved
                            ?: return finish(machine, "no approved wall: one explicit approval is required")
                        val located = locateApprovedWall(approvedRow, firstFrame)
                            ?: return finish(
                                machine,
                                "the approved wall was not found on the wall list"
                            )
                        firstFrame = null
                        lastScan = located.frame
                        beforeResources = located.frame.counters()
                        machine.onApprovedRow(located.rows, located.row)
                    } else {
                        val frame = device.observe() ?: return finish(machine, "no frame to scan")
                        lastScan = frame
                        beforeResources = frame.counters()
                        // Builder evidence is captured on the HOME screen in
                        // WaitForTrigger; do not overwrite it here (this may be the
                        // wall-list screen). Keep existing evidence for TapRow.
                        machine.onRows(frame.candidates())
                    }
                }

                is AutoWallsMachine.Action.ScrollAndScan -> {
                    if (!device.scroll()) return finish(machine, "scroll failed")
                    device.wait(delayMs(SETTLE_MS))
                    val frame = device.observe() ?: return finish(machine, "no frame after scroll")
                    lastScan = frame
                    beforeResources = frame.counters()
                    // Builder evidence already captured on HOME screen in
                    // WaitForTrigger; keep it for TapRow.
                    machine.onRows(frame.candidates())
                }

                is AutoWallsMachine.Action.TapRow -> {
                    val frame = lastScan ?: return finish(machine, "no scan to locate the wall")
                    if (!isSafeTapFrame(frame)) {
                        return finish(machine, "screen changed before the row tap")
                    }
                    // Round 4.2: the production flow is bound to the row the
                    // user approved. A re-scan may re-locate the row, but it may
                    // never silently substitute a different wall.
                    if (approved != null && !sameApprovedWall(approved, action.candidate)) {
                        val detail = WallApprovalGate.identityDifference(
                            approved, action.candidate
                        ) ?: "the row identity changed"
                        return finish(
                            machine,
                            "the approved wall is no longer the scanned row: $detail"
                        )
                    }
                    // A row whose price was not read has no known cost: the tap
                    // is refused before anything is touched. This is checked
                    // before the currency because a row with no readable price
                    // has no readable currency either, and "the price is
                    // unreadable" is the honest reason.
                    if (action.candidate.price <= 0L) {
                        return finish(machine, "wall price was not readable; refusing the row tap")
                    }
                    // Only Gold/Elixir are in scope for the first production flow.
                    if (action.candidate.currency != "gold" && action.candidate.currency != "elixir") {
                        return finish(
                            machine,
                            "wall payment is ${action.candidate.currency}; only gold or elixir is allowed"
                        )
                    }
                    // Round 4.4 Stage 5: re-check affordability on the LIVE
                    // frame before the row is selected. A stale or unreadable
                    // balance never authorizes a spend, and a balance that
                    // cannot cover the price stops the run before the tap.
                    val funds = readVerifiedCounters(frame)
                    val affordability = WallAffordability.evaluate(
                        action.candidate,
                        funds.gold,
                        funds.elixir,
                        goldState = funds.goldState(),
                        elixirState = funds.elixirState()
                    )
                    if (affordability.affordable != true) {
                        return finish(
                            machine,
                            "affordability re-check failed before the row tap: " +
                                affordability.reason
                        )
                    }
                    // Phase 5C: builder availability re-check right before the tap.
                    // Fail-closed: if the gate is off or evidence is stale/uncertain, stop.
                    // The approved single-wall flow may read the strip from the
                    // wall-list frame it started on, and may fall back to the
                    // builder reading of the scan the approval came from (a
                    // live capture, never imported JSON). The automatic run
                    // keeps the stricter HOME-only rule.
                    var builderOk = if (singleShot) {
                        approvedBuilderAvailable(lastBuilderEvidence, scan)
                    } else {
                        lastBuilderEvidence?.authorizesUpgrade() == true
                    }
                    if (!builderOk && lastBuilderEvidence?.reading?.isDecisive != true) {
                        // Refresh live builder strip on the current open-panel frame before refusing,
                        // preventing false "builder not available" when earlier capture missed the strip.
                        val liveBuilder = readBuilderEvidence(frame)
                        if (liveBuilder != null) {
                            lastBuilderEvidence = liveBuilder
                            builderOk = if (singleShot) {
                                approvedBuilderAvailable(liveBuilder, scan)
                            } else {
                                liveBuilder.authorizesUpgrade()
                            }
                        }
                    }
                    if (!builderOk) {
                        val liveReading = lastBuilderEvidence?.reading
                        val reason = when {
                            liveReading != null &&
                                (liveReading.status == BuilderDetection.Status.NONE_AVAILABLE ||
                                    liveReading.status == BuilderDetection.Status.BUSY ||
                                    (liveReading.isDecisive && (liveReading.freeBuilders ?: 0) <= 0)) ->
                                "no free builder available (${liveReading.freeBuilders ?: 0}/${liveReading.totalBuilders} free)"
                            else -> "builder not available or validation disabled"
                        }
                        return finish(machine, reason)
                    }
                    val box = WallDiscovery.tapBox(
                        candidate = action.candidate,
                        lines = frame.lines,
                        frameHeight = frame.height,
                        levelForQuantity = frame.wallLevelResolver,
                        frameWidth = frame.width,
                        cardDividerYs = frame.cardDividerYs,
                        currencyAt = frame.currencyAt
                    )?.let { ScreenBox.fromOcr(it, frame.width, frame.height) }
                        ?: return finish(machine, "wall row not located on the current scan")
                    if (frame.observation.forbidden.any { it.intersects(box) }) {
                        return finish(machine, "wall row overlaps a never-press box")
                    }
                    device.wait(delayMs(STEP_MS))
                    machine.onRowTapResult(device.tapRow(box))
                }

                is AutoWallsMachine.Action.ReadConfirmation -> {
                    device.wait(delayMs(SETTLE_MS))
                    val frame = device.observe() ?: return finish(machine, "no confirmation frame")
                    // Round 4.4 Stage 5: the final spend tap is withheld until
                    // device validation proves the selection and the panel. The
                    // dialog is still validated, so the run proves where it
                    // stopped instead of dying silently.
                    machine.onConfirmation(
                        frame.lines,
                        allowFinalTap = allowFinalConfirmation,
                        currencyAt = frame.currencyAt
                    )
                }

                is AutoWallsMachine.Action.TapConfirm -> {
                    val frame = device.observe() ?: return finish(machine, "no frame before confirm")
                    if (!isSafeConfirmFrame(frame)) {
                        return finish(machine, "screen changed before confirm")
                    }
                    // Re-validate the dock or dialog on the freshest frame right before tapping.
                    val confirmed = UpgradeConfirmation.validate(frame.lines, action.candidate, frame.currencyAt)
                    if (confirmed !is UpgradeConfirmation.Result.Confirm) {
                        return finish(machine, (confirmed as UpgradeConfirmation.Result.Refuse).reason)
                    }
                    val config = session.loadTriggerState().config
                    // The dialog's own price line is not a balance; exclude it so the
                    // reserve is checked against the live counter strip only.
                    val balanceLines = frame.lines.filter { it.box != confirmed.priceBox }
                    val reading = WallCounters.read(balanceLines, frame.width, frame.height, frame.classify)
                    val gold = action.candidate.currency == "gold"
                    val balance = if (gold) reading.gold else reading.elixir
                    val reserve = if (gold) config.goldReserve else config.elixirReserve
                    val check = AutoWallsReserve.recheck(balance, reserve, confirmed.price, action.candidate.currency)
                    if (!check.ok) return finish(machine, check.reason)
                    val target = when {
                        confirmed.isSelectedWallDock ->
                            confirmed.buttonBox?.let { ScreenBox.fromOcr(it, frame.width, frame.height) }
                        else ->
                            confirmTarget(frame)
                                ?: confirmed.buttonBox?.let { ScreenBox.fromOcr(it, frame.width, frame.height) }
                    } ?: return finish(machine, "confirm button not located")
                    if (frame.observation.forbidden.any { it.intersects(target) }) {
                        return finish(machine, "confirm button overlaps a never-press box")
                    }
                    device.wait(delayMs(STEP_MS))
                    var tapped = device.tapConfirm(target)
                    if (tapped && confirmed.isSelectedWallDock) {
                        // Selected-wall dock resource button tapped: check whether a secondary
                        // classic confirmation modal opened or Clash completed the upgrade directly.
                        device.wait(delayMs(SETTLE_MS))
                        val followUp = device.observe()
                        if (followUp != null) {
                            val followValidation = UpgradeConfirmation.validate(
                                followUp.lines, action.candidate, followUp.currencyAt
                            )
                            if (followValidation is UpgradeConfirmation.Result.Confirm &&
                                !followValidation.isSelectedWallDock
                            ) {
                                val modalTarget = followValidation.buttonBox?.let {
                                    ScreenBox.fromOcr(it, followUp.width, followUp.height)
                                } ?: confirmTarget(followUp)
                                    ?: return finish(machine, "confirm button not located")
                                if (followUp.observation.forbidden.any { it.intersects(modalTarget) }) {
                                    return finish(machine, "confirm button overlaps a never-press box")
                                }
                                device.wait(delayMs(STEP_MS))
                                tapped = device.tapConfirm(modalTarget)
                            } else if (followValidation is UpgradeConfirmation.Result.Refuse) {
                                val postMsg = AutoWallsSafety.normalize(followValidation.reason)
                                val unsafeAfterResourceTap = postMsg.contains("busy") ||
                                    postMsg.contains("insufficient") ||
                                    postMsg.contains("premium") ||
                                    postMsg.contains("bulk")
                                if (unsafeAfterResourceTap) {
                                    return finish(machine, followValidation.reason)
                                }
                            }
                        }
                    }
                    machine.onConfirmTapResult(tapped)
                }

                is AutoWallsMachine.Action.Verify -> {
                    device.wait(delayMs(SETTLE_MS))
                    val frame = device.observe() ?: return finish(machine, "no frame to verify")
                    val next = machine.onVerification(frame.candidates(), beforeResources, frame.counters())
                    if (machine.events.lastOrNull()?.status == WallEventStatus.VERIFIED) {
                        verified++
                        lastVerified = true
                        feedVerifiedUpgrade(device.now())
                    } else {
                        lastVerified = false
                    }
                    next
                }

                is AutoWallsMachine.Action.Cooldown -> {
                    if (singleShot) {
                        // One wall per approval. A verified upgrade ends the run;
                        // so does an unverified attempt (which never counts).
                        machine.onCooldownElapsed()
                        device.endWallTxn()
                        val reason = if (lastVerified) {
                            "single-wall run complete: upgrade verified"
                        } else {
                            "single-wall run complete: attempt unverified (not counted)"
                        }
                        log("auto-walls stop: $reason")
                        return Outcome(machine.state, reason, verified)
                    }
                    val config = session.loadTriggerState().config
                    device.wait(delayMs(config.cooldownMillis))
                    if (WallLogic.mayRepeatUpgrade("ran", allowRepeat, lastVerified, repeats, maxRepeats)) {
                        repeats++
                        machine.onRepeatUpgrade()
                    } else {
                        machine.onCooldownElapsed()
                    }
                }

                is AutoWallsMachine.Action.Stop -> {
                    device.endWallTxn()
                    return Outcome(action.state, action.reason, verified)
                }
            }
        }
    }

    /**
     * Allows a tap only on a safe list frame. Genuine interruptions (blocking
     * popups like connection lost, gem free-builder, surrender, exit, battle,
     * NOT_CLASH) always stop the run, whereas UNKNOWN or generic false-positives
     * stay valid when [WallMenu] independently proves the list panel is open
     * without any unsafe blocking prompt.
     */
    private fun isSafeTapFrame(frame: WallFrame): Boolean {
        if (!WallLogic.unsafeDuringRun(frame.observation.state)) return true
        val state = frame.observation.state
        val potentiallyMisclassified = state == GameState.UNKNOWN ||
            (state == GameState.POPUP && frame.observation.popupKind == com.clahbot.game.PopupKind.GENERIC)
        if (!potentiallyMisclassified) return false
        val hasUnsafePrompt = frame.lines.any { line ->
            AutoWallsSafety.isBuildersBusyPrompt(line.text) ||
                AutoWallsSafety.isInsufficientResources(line.text) ||
                AutoWallsSafety.isBulkWallSelection(line.text) ||
                AutoWallsSafety.isPremiumControl(line.text)
        }
        if (hasUnsafePrompt) return false
        return WallMenu.inspect(frame.lines, frame.height, frame.width).scanEnabled
    }

    private fun isSafeConfirmFrame(frame: WallFrame): Boolean {
        if (!WallLogic.unsafeDuringRun(frame.observation.state)) return true
        val state = frame.observation.state
        if (state == GameState.UNKNOWN ||
            (state == GameState.POPUP && frame.observation.popupKind == com.clahbot.game.PopupKind.GENERIC)
        ) {
            return true
        }
        return false
    }

    private fun confirmTarget(frame: WallFrame): ScreenBox? {
        frame.observation.confirmButton?.let { return it }
        val line = frame.lines.firstOrNull { AutoWallsSafety.normalize(it.text).contains("confirm") }
            ?: return null
        val box = line.box ?: return null
        return ScreenBox.fromOcr(box, frame.width, frame.height)
    }

    /**
     * Reads the builder strip from ONE live frame.
     *
     * The strip is small and a banner can cover it, so an undecided reading is
     * re-read on the SAME screen (the device's `observeAgain` seam) and the
     * samples are merged. This is the same strategy the scanner uses, so the
     * runtime and the scan report cannot disagree about the builder count.
     */
    private suspend fun readBuilderEvidence(frame: WallFrame): BuilderEvidence? {
        val readings = mutableListOf(
            BuilderDetection.detect(frame.lines, frame.width, frame.height, frame.builderFaceAt)
        )
        var attempt = 1
        while (!(readings.size == 1 && readings.first().isDecisive) &&
            !BuilderDetection.majority(readings).isDecisive &&
            attempt <= BUILDER_RECAPTURES
        ) {
            device.wait(BUILDER_RECAPTURE_WAIT_MS)
            val again = device.observeAgain() ?: break
            attempt++
            readings += BuilderDetection.detect(
                again.lines, again.width, again.height, again.builderFaceAt
            )
        }
        val merged = BuilderDetection.majority(readings)
        log(
            "auto-walls builders samples=${readings.size} status=${merged.status} " +
                "free=${merged.freeBuilders ?: "-"} conf=${merged.confidence}"
        )
        return BuilderEvidence.Validated.fromFrame(
            reading = merged,
            wallFrame = frame,
            screenState = frame.observation.state
        )
    }

    /**
     * Reads the resource counters of the CURRENT screen and only accepts a
     * value that two captures of the unchanged screen agree on.
     *
     * The builder reading uses the same 2-of-N rule ([BuilderDetection.majority]),
     * so a single lucky OCR frame can never authorize a spend. A reading that
     * never agrees stays unverified or stale, and the affordability re-check
     * then fails closed.
     */
    private suspend fun readVerifiedCounters(frame: WallFrame): WallCounters.Reading {
        val readings = mutableListOf(frame.counters())
        var attempt = 1
        while (attempt < BALANCE_SAMPLES) {
            val again = device.observeAgain() ?: break
            attempt++
            readings += again.counters()
        }
        val merged = WallCounters.agree(readings)
        log(
            "auto-walls balances samples=${readings.size} gold=${merged.gold ?: "-"} " +
                "goldState=${merged.goldState().name} elixir=${merged.elixir ?: "-"} " +
                "elixirState=${merged.elixirState().name}"
        )
        return merged
    }

    /**
     * Finds the APPROVED row on the open wall list.
     *
     * The scan restores the list to where it started, so the approved row may
     * be below the first viewport. The list is therefore re-read after a
     * bounded number of read-only scrolls — never more than the scanner's own
     * budget — and the row is matched by identity (level, price, currency and
     * group count), not by a replayed coordinate. A row that cannot be found
     * stops the run before any tap.
     */
    /**
     * Finds the already-approved row on the live list frame, searching the
     * current viewport first and then scrolling cleanly down toward the bottom
     * before automatically reversing upward via [WallDevice.scrollUp] if the
     * downward pass reaches the bottom stop without seeing the row.
     */
    private suspend fun locateApprovedWall(
        approved: WallCandidate,
        first: WallFrame?
    ): LocatedWall? {
        var frame = first
        var totalScrolls = 0
        var searchingUp = false
        var unchangedInDirection = 0
        var prevAnchors: List<WallListTraversal.WallAnchor>? = null
        var prevProfile: WallListTraversal.WallVisualProfile? = null
        while (true) {
            val current = frame ?: device.observe() ?: return null
            val rows = current.candidates()
            val row = rows.firstOrNull { sameApprovedWall(approved, it) }
            if (row != null) return LocatedWall(current, rows, row)
            val menu = WallMenu.inspect(current.lines, current.height, current.width)
            val anchors = WallListTraversal.anchors(
                current.lines, menu.listTop.takeIf { it > 0 }
            )
            val profile = current.visualProfile?.invoke()
            if (prevAnchors != null) {
                val verdict = WallListTraversal.compareMovement(
                    prevAnchors, anchors, prevProfile, profile
                )
                when (verdict.movement) {
                    WallListTraversal.Movement.MOVED -> unchangedInDirection = 0
                    WallListTraversal.Movement.UNCHANGED -> unchangedInDirection++
                    WallListTraversal.Movement.NO_EVIDENCE -> unchangedInDirection++
                }
            }
            prevAnchors = anchors
            prevProfile = profile
            val panel = WallListTraversal.measurePanel(
                current.lines, current.width, current.height
            ) ?: return null
            val atBottomRow = anchors.any { it.key.startsWith("townhall") }
            val downStalled = !searchingUp && (
                unchangedInDirection >= 2 || (atBottomRow && unchangedInDirection >= 1)
                )
            if (downStalled) {
                searchingUp = true
                unchangedInDirection = 0
                log("auto-walls approved locate reached bottom; switching search direction upward")
            } else if (searchingUp && unchangedInDirection >= 2) {
                return null
            }
            if (totalScrolls >= APPROVED_TOTAL_SCROLLS) return null
            val scrolledOk = if (searchingUp) {
                device.scrollUp(panel)
            } else {
                val downOk = device.scroll(panel)
                if (!downOk && !searchingUp) {
                    searchingUp = true
                    unchangedInDirection = 0
                    device.scrollUp(panel)
                } else {
                    downOk
                }
            }
            if (!scrolledOk) return null
            totalScrolls++
            device.wait(delayMs(SCROLL_SETTLE_MS))
            frame = null
        }
    }

    /**
     * Builder availability for the approved single-wall flow.
     *
     * The live reading on the current frame wins. When the open wall-list panel
     * hides the builder strip, the scan the approval came from is used: that
     * reading is a LIVE capture of the same village, never the imported
     * profile JSON, and it is only accepted while it is fresh. A missing,
     * undecided or stale reading means no builder evidence, and the run stops
     * before any tap.
     */
    private fun approvedBuilderAvailable(
        evidence: BuilderEvidence?,
        scan: AutoWallsScanReport?,
    ): Boolean {
        if (evidence?.authorizesApprovedUpgrade() == true) return true
        val report = scan ?: return false
        if (report.profileTag.isNullOrBlank() &&
            report.builderEvidence != WallBuilderState.EVIDENCE_LIVE
        ) {
            return false
        }
        return WallApprovalGate.builderAvailable(report, System.currentTimeMillis())
    }

    /** The frame, its rows and the approved row found on that frame. */
    private data class LocatedWall(
        val frame: WallFrame,
        val rows: List<WallCandidate>,
        val row: WallCandidate,
    )

    private fun sameApprovedWall(approved: WallCandidate, scanned: WallCandidate): Boolean =
        WallApprovalGate.sameApprovedWall(approved, scanned)

    private fun finish(machine: AutoWallsMachine, reason: String): Outcome {
        device.endWallTxn()
        val stop = machine.onTimeout(reason)
        val state = (stop as? AutoWallsMachine.Action.Stop)?.state ?: machine.state
        log("auto-walls stop: $reason")
        return Outcome(state, reason, verified)
    }

    companion object {
        /** Pause for a screen transition to settle before reading it. */
        const val SETTLE_MS = 1200L

        /** Pause between locating a target and tapping it. */
        const val STEP_MS = 350L

        /** Pause after a list scroll before the next capture. */
        const val SCROLL_SETTLE_MS = 900L

        /** Re-reads of the same screen allowed for one builder reading. */
        const val BUILDER_RECAPTURES = 3

        /**
         * Captures of the unchanged screen used for one balance reading. Two
         * agreeing samples are the minimum for a VERIFIED balance; a value
         * that only one sample saw is never treated as spendable.
         */
        const val BALANCE_SAMPLES = 2

        /** Pause between two builder re-reads. */
        const val BUILDER_RECAPTURE_WAIT_MS = 250L

        /**
         * Read-only scrolls the approved flow may use in a single direction to
         * re-locate the approved row. Combined with upward reversal from the
         * bottom, [APPROVED_TOTAL_SCROLLS] caps the entire bidirectional search.
         */
        const val APPROVED_MAX_SCROLLS = 12

        /** Total bounded bidirectional (down + up) scrolls when re-acquiring a row. */
        const val APPROVED_TOTAL_SCROLLS = 30

        /**
         * How old the scan behind an approval may be. The user approves right
         * after the scan; an older report may describe a row that has already
         * changed, so it must be scanned again.
         */
        const val APPROVED_SCAN_MAX_AGE_MS = 120_000L

        const val DEFAULT_MAX_REPEATS = 5
    }
}