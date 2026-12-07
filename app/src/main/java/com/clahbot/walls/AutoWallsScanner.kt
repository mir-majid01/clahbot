package com.clahbot.walls

import com.clahbot.data.AppEventLog
import com.clahbot.game.GameState
import com.clahbot.game.ScreenBox
import com.clahbot.game.WallScreenPhase
import com.clahbot.gesture.ScanGate
import com.clahbot.service.ClahAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Runs one read-only scan for the Phase 1 UI: check the game is on screen,
 * capture a frame, verify the `Buildings & Heroes` list is actually open, then
 * read the list viewport by viewport from top to bottom.
 *
 * Scrolling is deliberately controlled:
 *  - the first frame must show the list header, otherwise the scan refuses and
 *    never scrolls blindly;
 *  - the header is re-verified on every viewport, so a popup (Goblin offer) or
 *    a screen change stops the scan instead of reading the wrong content;
 *  - each viewport is read independently, so a row's price can only come from
 *    that same row;
 *  - overlapping rows are merged by wall-group identity, not by screen
 *    position;
 *  - a safety abort fires if the header disappears mid-scan or a building
 *    info/selection screen appears — this prevents gestures after a popup;
 *  - "bottom" is only declared when the list provably stopped moving (equal
 *    list signatures across a scroll attempt) or when two viewports in a row
 *    added nothing to a list that did move;
 *  - a couple of wall-free viewports are tolerated (the list starts with
 *    suggested upgrades), but a longer run of empty captures stops the scan
 *    instead of being mistaken for a long list.
 *
 * While the scan runs it holds [ScanGate], so no other automation may inject
 * competing gestures. When the loop ends — normally, on a failed scroll, on a
 * popup, or on cancellation — the list is scrolled back to the position the
 * scan started from, and the recovery is logged.
 *
 * It never taps, opens a dialog, evaluates a trigger or starts
 * [AutoWallsRuntime]. The only device calls are [WallDevice.observe], the list
 * scroll and the restore scroll. Persisted reports keep `allowTapping` false
 * on reload.
 */
class AutoWallsScanner(
    private val repository: AutoWallsRepository,
    private val device: WallDevice,
    private val now: () -> Long = System::currentTimeMillis,
    private val foreground: () -> String? = { ClahAccessibilityService.currentForegroundPackage() },
    private val log: (String) -> Unit = {},
    /**
     * Wall-clock time the user pressed the button. Used only for the timing
     * log that proves the acknowledgement and the first capture really
     * happened when the panel said they did; 0 means "unknown".
     */
    private val startedAtMillis: Long = 0L,
    /**
     * The player tag of the profile selected when the scan runs. Persisted with
     * the report so the planner can refuse to apply a scan from another
     * account. A label only — it authorizes nothing.
     */
    private val profileTag: () -> String? = { null },
    /**
     * Optional read-only target to follow. When set, the traversal stops as
     * soon as the row is proven on screen and leaves the list in place; it
     * never selects, taps or upgrades anything.
     */
    private val target: WallTargetSpec? = null,
    private val onPhase: (RunNowPhase, String) -> Unit = { _, _ -> }
) {

    /**
     * The manual diagnostic: read the wall list as it is. It never navigates,
     * never taps and never scrolls unless the list is already open.
     */
    suspend fun scan(): AutoWallsScanReport = scanInternal(autoOpen = false)

    /**
     * Run now: an automated Build-menu-to-wall-list scan.
     *
     * It detects the screen state, opens the Buildings & Heroes panel with the
     * one navigation tap Run now is allowed (only when it is not already open),
     * waits for the panel to be visually confirmed, then scans the list with the
     * same controlled traversal as [scan]. It still never taps a wall row,
     * upgrades, confirms a dialog, spends Gems or accepts an offer.
     */
    suspend fun runNow(): AutoWallsScanReport = scanInternal(autoOpen = true)

    private fun emit(phase: RunNowPhase, detail: String) {
        log("auto-walls-2.0 phase=${phase.name} $detail")
        runCatching { onPhase(phase, detail) }
    }

    private suspend fun scanInternal(autoOpen: Boolean): AutoWallsScanReport {
        val config = repository.loadConfig()
        // Round 4.4 Stage 6: the reserves feed the automatic currency choice.
        // They are the user's own settings, not a screen reading.
        val reserves = repository.loadTrigger().config
        val foregroundPackage = foreground()
        // Only the scanner scrolls while a scan runs; other automation holds
        // its gestures until the gate is released in finally.
        //
        // Fail-closed (Round 3.5 conflict C1): when another scan already holds
        // the gate this scan must not observe or scroll the list at all —
        // previously the failure was only logged and the scan ran un-gated,
        // letting two scans scroll the same list concurrently.
        val scanId = SCAN_IDS.incrementAndGet()
        if (!ScanGate.begin(scanId)) {
            log("auto-walls-2.0 scan gate unavailable: another scan holds the screen")
            log(
                "auto-walls-timing scan-lock-refused scanId=$scanId at=${now()} " +
                    "sinceClickMs=${elapsedSinceClick(now())}"
            )
            val report = AutoWallsScan.gateRefused(foregroundPackage, config, now(), scanId)
                .copy(profileTag = profileTag())
            repository.saveScan(report)
            log(
                "auto-walls-2.0 scan pkg=${foregroundPackage ?: "-"} rows=0 " +
                    "eligible=0 selected=- viewports=0 bottom=false " +
                    "reason=${report.reason}"
            )
            return report
        }
        // The device uses this id as the gesture session id, so the shared
        // authority recognises the scan's own swipe (and its one navigation
        // tap) while the gate is held and refuses every other surface.
        device.scanOwnerId = scanId
        val lockedAt = now()
        log(
            "auto-walls-timing scan-lock-acquired scanId=$scanId at=$lockedAt " +
                "sinceClickMs=${elapsedSinceClick(lockedAt)}"
        )
        // The last validated builder reading survives scans: one unreadable
        // follow-up frame must never erase a good count. It is folded into
        // this scan's own reading below.
        val previousBuilder = repository.loadBuilderBaseline()
        emit(
            if (autoOpen) RunNowPhase.HOME else RunNowPhase.SCANNING_LIST,
            if (autoOpen) "checking the screen" else "reading the open wall list"
        )
        val report = try {
            if (!AutoWallsScan.isGameForeground(foregroundPackage)) {
                AutoWallsScan.refused(foregroundPackage, config, now())
            } else {
                val first = device.observe()
                if (first == null) {
                    AutoWallsScan.captureFailed(foregroundPackage, config, now())
                } else {
                    var frame: WallFrame = first
                    var menu = WallMenu.inspect(frame.lines, frame.height, frame.width)
                    var abortReason: String? = null

                    // ---- Run now: decide the screen, open the panel if needed --
                    if (autoOpen && !menu.scanEnabled) {
                        var entry = WallRunNow.entry(
                            menu,
                            frame.observation.state,
                            frame.observation.confidence
                        )
                        var homeRetries = 0
                        while (entry is WallRunNow.Entry.Abort &&
                            frame.observation.state == GameState.HOME &&
                            frame.observation.confidence < WallRunNow.MIN_STATE_CONFIDENCE &&
                            homeRetries < HOME_RECAPTURES
                        ) {
                            homeRetries++
                            log(
                                "auto-walls-2.0 run home-retry=$homeRetries " +
                                    "state=${frame.observation.state.name} " +
                                    "conf=${"%.2f".format(Locale.US, frame.observation.confidence)}"
                            )
                            device.wait(HOME_RECAPTURE_WAIT_MS)
                            val retryFrame = device.observeAgain()
                            if (retryFrame == null) {
                                log("auto-walls-2.0 run home-retry=$homeRetries capture failed")
                                break
                            }
                            frame = retryFrame
                            menu = WallMenu.inspect(frame.lines, frame.height, frame.width)
                            entry = WallRunNow.entry(
                                menu,
                                frame.observation.state,
                                frame.observation.confidence
                            )
                        }
                        log(
                            "auto-walls-2.0 run entry state=${frame.observation.state.name} " +
                                "conf=${"%.2f".format(Locale.US, frame.observation.confidence)} " +
                                "retries=$homeRetries menu=${menu.headerDetail} decision=" +
                                when (entry) {
                                    WallRunNow.Entry.AlreadyOpen -> "already-open"
                                    WallRunNow.Entry.OpenMenu -> "open-menu"
                                    is WallRunNow.Entry.Abort -> "abort"
                                }
                        )
                        when (entry) {
                            WallRunNow.Entry.AlreadyOpen -> {
                                // The engine saw the panel caption even though
                                // this frame's own OCR missed it. Do NOT tap
                                // Build; recapture and let the structural
                                // evidence decide.
                                log(
                                    "auto-walls-2.0 run panel already open per engine; " +
                                        "no Build tap sent"
                                )
                            }
                            WallRunNow.Entry.OpenMenu -> {
                                emit(RunNowPhase.OPENING_BUILD_MENU, "tapping Build")
                                val target = BuildButtonLocator.locate(
                                    frame.lines, frame.width, frame.height
                                )
                                log(
                                    "auto-walls-2.0 run build target source=${target.source} " +
                                        target.detail
                                )
                                log(
                                    "auto-walls-timing build-gesture-dispatch at=${now()} " +
                                        "sinceClickMs=${elapsedSinceClick(now())} " +
                                        "target=${target.source}"
                                )
                                if (!device.tapBuildButton(target.box)) {
                                    abortReason = "could not tap Build (${target.source}: " +
                                        "${target.detail}); no fallback gesture was sent"
                                } else {
                                    val opened = awaitBuildMenu()
                                    val openedFrame = opened.frame
                                    val openedMenu = opened.menu
                                    if (opened.ready && openedFrame != null && openedMenu != null) {
                                        frame = openedFrame
                                        menu = openedMenu
                                        emit(
                                            RunNowPhase.BUILD_MENU_STABLE,
                                            opened.reason ?: "menu ready"
                                        )
                                    } else {
                                        abortReason = opened.reason ?: "Build menu did not open"
                                    }
                                }
                            }
                            is WallRunNow.Entry.Abort -> abortReason = entry.reason
                        }
                    }

                    if (abortReason != null) {
                        emit(RunNowPhase.ABORTED, abortReason)
                        log("auto-walls-2.0 run aborted: $abortReason")
                        AutoWallsScan.listNotDetected(
                            foregroundPackage,
                            config,
                            now(),
                            abortReason,
                            frame = frame,
                            builderBaseline = previousBuilder
                        )
                    } else {
                        // The header read is a single OCR pass and can miss on
                        // a good frame. Take a couple more read-only captures
                        // — never scrolling — before refusing.
                        var recaptures = 0
                        log(
                            "auto-walls-2.0 header attempt=0 detected=${menu.scanEnabled} " +
                                "confidence=${"%.2f".format(Locale.US, menu.menuConfidence)} " +
                                "headerText=${menu.headerDetected} evidence=[${menu.evidence.describe()}] " +
                                "band=${menu.headerDetail}"
                        )
                        while (!menu.scanEnabled && recaptures < HEADER_RECAPTURES) {
                            device.wait(HEADER_RECAPTURE_WAIT_MS)
                            val again = device.observe()
                            if (again == null) {
                                log("auto-walls-2.0 header attempt=${recaptures + 1} capture failed")
                                break
                            }
                            frame = again
                            menu = WallMenu.inspect(frame.lines, frame.height, frame.width)
                            recaptures++
                            log(
                                "auto-walls-2.0 header attempt=$recaptures " +
                                    "detected=${menu.scanEnabled} " +
                                    "confidence=${"%.2f".format(Locale.US, menu.menuConfidence)} " +
                                    "headerText=${menu.headerDetected} " +
                                    "evidence=[${menu.evidence.describe()}] band=${menu.headerDetail}"
                            )
                        }
                        if (!menu.scanEnabled) {
                            val reason = menu.reason ?: "wall list not detected"
                            emit(RunNowPhase.ABORTED, reason)
                            log("auto-walls-2.0 header refused: ${menu.headerDetail}")
                            AutoWallsScan.listNotDetected(
                                foregroundPackage,
                                config,
                                now(),
                                reason,
                                frame = frame,
                                builderBaseline = previousBuilder
                            )
                        } else if (autoOpen) {
                            // RUN NOW DISCOVERY (Round 4.2): the open panel is
                            // the Buildings & Heroes menu, not necessarily the
                            // wall list. The Wall entry can sit below the fold,
                            // and on the real device it may be a plain `Wall` /
                            // `Walls` navigation row that opens a separate wall
                            // screen. Discovery scrolls the menu with a bounded
                            // budget and opens that row when it is read, then
                            // hands the positively-confirmed wall frame to the
                            // same traversal. It never taps a wall group,
                            // Upgrade or Confirm.
                            val discovery = discoverWallEntry(frame, menu)
                            if (!discovery.confirmed) {
                                val reason = if (discovery.detail.startsWith(
                                        WallListVerifier.WALL_ENTRY_NOT_FOUND
                                    )
                                ) {
                                    discovery.detail
                                } else {
                                    WallListVerifier.WRONG_SCREEN + ": " +
                                        discovery.detail
                                }
                                log(
                                    "auto-walls-2.0 discovery refused: $reason " +
                                        "evidence=[${menu.evidence.describe()}] " +
                                        "band=${menu.headerDetail}"
                                )
                                if (!discovery.navigated && discovery.scrolls > 0) {
                                    // Discovery scrolled the Build menu before it
                                    // refused; put it back where the user left it.
                                    // The traversal never ran, so this is the only
                                    // restore and it runs even on cancellation.
                                    withContext(NonCancellable) {
                                        device.scrollBack(
                                            discovery.scrolls,
                                            WallListTraversal.measurePanel(
                                                discovery.frame.lines,
                                                discovery.frame.width,
                                                discovery.frame.height
                                            )
                                        )
                                    }
                                }
                                emit(RunNowPhase.ABORTED, reason)
                                // A readable Build menu that holds no Wall entry
                                // is still a wrong screen: nothing was traversed
                                // and the bottom was never checked, so the report
                                // carries the same honest note as the manual gate.
                                AutoWallsScan.wrongScreen(
                                    foregroundPackage,
                                    config,
                                    now(),
                                    reason,
                                    frame = discovery.frame,
                                    builderBaseline = previousBuilder
                                )
                            } else {
                                if (discovery.scrolls > 0 || discovery.navigated) {
                                    emit(RunNowPhase.WALL_LIST_CONFIRMED, discovery.detail)
                                }
                                log(
                                    "auto-walls-2.0 wall list confirmed " +
                                        "rows=${discovery.rows.size} scrolls=${discovery.scrolls} " +
                                        "navigated=${discovery.navigated} (${discovery.detail})"
                                )
                                // A wall screen opened from the `Wall` row is a
                                // different screen from the Build menu, so its
                                // own frame anchors the counters, the builder
                                // strip and the restore signature. An inline
                                // wall list keeps the menu entry frame for those
                                // and continues from the frame that proved it.
                                val scanEntry = if (discovery.navigated) discovery.frame else frame
                                val seed = if (!discovery.navigated && discovery.scrolls > 0) {
                                    ScanSeed(
                                        startFrame = discovery.frame,
                                        rows = discovery.rows,
                                        viewports = discovery.viewports,
                                        scrolls = discovery.scrolls,
                                        movementObserved = discovery.movementObserved,
                                    )
                                } else {
                                    null
                                }
                                emit(
                                    RunNowPhase.SCANNING_LIST,
                                    if (discovery.navigated) {
                                        "wall screen opened from the Wall entry"
                                    } else if (discovery.scrolls > 0) {
                                        "wall rows found after ${discovery.scrolls} " +
                                            "Build-menu scroll(s)"
                                    } else if (menu.headerDetected) {
                                        "menu confirmed by header and a wall row"
                                    } else {
                                        "menu confirmed by a wall row without a header read " +
                                            "(${menu.evidence.describe()})"
                                    }
                                )
                                scanList(scanEntry, config, previousBuilder, target, seed, reserves)
                            }
                        } else {
                            // SCREEN IDENTITY (Round 4.1): the manual diagnostic
                            // is read-only. An open list panel is not necessarily
                            // the WALL list, and `scan()` must never scroll to
                            // find out. Only a strict `Wall x N` row proves the
                            // Wall screen; without it the scan refuses before a
                            // single swipe.
                            val identity = WallListVerifier.verify(
                                frame.lines, frame.width, frame.height
                            )
                            if (!identity.confirmed) {
                                val buildMenuConfirmed = menu.headerDetected ||
                                    menu.evidence.structurallyOpen ||
                                    frame.observation.state == GameState.UPGRADE_PANEL
                                val reason = if (buildMenuConfirmed) {
                                    val visibleSuffix = identity.observedTitles
                                        .takeIf { it.isNotEmpty() }
                                        ?.joinToString(", ")
                                        ?.let { " (visible entries: $it)" }
                                        .orEmpty()
                                    "Buildings & Heroes is open, but no Wall row is visible in this " +
                                        "viewport. Scroll to your Wall row or use Run now to locate it.$visibleSuffix"
                                } else {
                                    WallListVerifier.WRONG_SCREEN +
                                        ": the open screen is not the Wall list (" +
                                        identity.detail + "); no traversal was attempted " +
                                        "and the bottom was not checked"
                                }
                                log(
                                    "auto-walls-2.0 " +
                                        (if (buildMenuConfirmed) "BUILD_MENU_NO_WALL_IN_VIEWPORT" else WallListVerifier.WRONG_SCREEN) +
                                        " ${identity.detail} " +
                                        "evidence=[${menu.evidence.describe()}] " +
                                        "band=${menu.headerDetail}"
                                )
                                emit(RunNowPhase.ABORTED, reason)
                                AutoWallsScan.wrongScreen(
                                    foregroundPackage,
                                    config,
                                    now(),
                                    reason,
                                    frame = frame,
                                    builderBaseline = previousBuilder
                                )
                            } else {
                                log(
                                    "auto-walls-2.0 wall list confirmed " +
                                        "rows=${identity.wallRows} (${identity.detail})"
                                )
                                emit(
                                    RunNowPhase.SCANNING_LIST,
                                    if (menu.headerDetected) {
                                        "menu confirmed by header and a wall row"
                                    } else {
                                        "menu confirmed by a wall row without a header read " +
                                            "(${menu.evidence.describe()})"
                                    }
                                )
                                scanList(frame, config, previousBuilder, target, reserves = reserves)
                            }
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            // Any viewport already scrolled is restored by scanList's finally.
            throw e
        } catch (e: Exception) {
            AutoWallsScan.captureFailed(
                foregroundPackage,
                config,
                now(),
                "scan failed: ${e.message ?: e.javaClass.simpleName}"
            )
        } finally {
            ScanGate.end(scanId)
            device.scanOwnerId = 0L
        }
        // Persist the scan identity with the report so a stored report can be
        // tied back to the session that produced it (conflict C8).
        val stored = report.copy(scanId = scanId, profileTag = profileTag())
        repository.saveScan(stored)
        log(
            "auto-walls-2.0 scan pkg=${foregroundPackage ?: "-"} rows=${stored.candidates.size} " +
                "eligible=${stored.eligible.size} selected=" +
                (stored.selected?.let { "L${it.level}/${it.currency}/${it.price}" } ?: "-") +
                " viewports=${stored.viewports} bottom=${stored.bottomReached} " +
                "builders=${stored.builderStatus} builderEvidence=${stored.builderEvidence} " +
                "affordable=${stored.selectedAffordable ?: "unknown"} " +
                "reason=${stored.reason ?: "-"} note=${stored.scanNote ?: "-"} " +
                "tapping=${stored.allowTapping}"
        )
        return stored
    }

    /** The result of waiting for the Build menu to be visually confirmed. */
    private data class MenuWait(
        val frame: WallFrame?,
        val menu: WallMenu.State?,
        val reason: String?,
        /** True only when the panel was actually confirmed. An abort keeps the
         * last capture for diagnostics but must never be treated as ready. */
        val ready: Boolean
    )

    /**
     * Discovery state carried into the traversal so coverage, viewport count
     * and the restore count stay truthful across the hand-off.
     */
    private data class ScanSeed(
        /** The frame the traversal continues from (may be a later viewport). */
        val startFrame: WallFrame,
        /** Rows already read during discovery, in list order. */
        val rows: List<WallCandidate>,
        /** Distinct positions already captured, including the entry frame. */
        val viewports: Int,
        /** Swipes already sent; the restore must undo them too. */
        val scrolls: Int,
        /** True when discovery already proved the list moved. */
        val movementObserved: Boolean,
    )

    /** Outcome of the bounded search for the Wall entry in the Build menu. */
    private data class Discovery(
        /** The frame that proved the wall list (or the last frame on failure). */
        val frame: WallFrame,
        /** Rows read during discovery, in list order. */
        val rows: List<WallCandidate>,
        /** Distinct positions captured during discovery. */
        val viewports: Int,
        /** Swipes sent during discovery. */
        val scrolls: Int,
        /** True when discovery proved the menu moved. */
        val movementObserved: Boolean,
        /** True only when a strict `Wall x N` row proved the wall list. */
        val confirmed: Boolean,
        /** True when the wall screen was opened from a `Wall` navigation row. */
        val navigated: Boolean,
        /** One-line evidence description for the log and the refusal note. */
        val detail: String,
    )

    /**
     * Bounded wait for the Buildings & Heroes panel after the Build tap.
     *
     * A menu is only "open" when independent evidence says so
     * ([WallMenu.State.scanEnabled]); a popup or a confidently different screen
     * aborts immediately, and the timeout is a hard capture count so an
     * injected clock in tests cannot spin forever.
     */
    private suspend fun awaitBuildMenu(): MenuWait {
        val started = now()
        var attempts = 0
        var lastFrame: WallFrame? = null
        var lastMenu: WallMenu.State? = null
        var lastReason = "Build menu not opened yet"
        while (attempts < WallRunNow.MENU_ATTEMPTS) {
            device.wait(WallRunNow.MENU_POLL_MS)
            val captured = device.observe()
            if (captured == null) {
                attempts++
                log("auto-walls-2.0 run opening attempt=$attempts capture failed")
                continue
            }
            attempts++
            lastFrame = captured
            val inspected = WallMenu.inspect(captured.lines, captured.height, captured.width)
            lastMenu = inspected
            val decision = WallRunNow.afterOpeningCapture(
                menu = inspected,
                state = captured.observation.state,
                confidence = captured.observation.confidence,
                popup = captured.observation.state == GameState.POPUP,
                elapsedMs = now() - started,
                attempts = attempts
            )
            log(
                "auto-walls-2.0 run opening attempt=$attempts " +
                    "state=${captured.observation.state.name} " +
                    "conf=${"%.2f".format(Locale.US, captured.observation.confidence)} " +
                    "menu=${inspected.scanEnabled} " +
                    "confidence=${"%.2f".format(Locale.US, inspected.menuConfidence)} " +
                    "headerText=${inspected.headerDetected} " +
                    "evidence=[${inspected.evidence.describe()}] " +
                    "decision=${decision::class.simpleName} band=${inspected.headerDetail}"
            )
            when (decision) {
                is WallRunNow.Opening.Ready -> {
                    log(
                        "auto-walls-timing build-menu-ready attempt=$attempts " +
                            "at=${now()} sinceClickMs=${elapsedSinceClick(now())}"
                    )
                    return MenuWait(captured, inspected, decision.reason, ready = true)
                }
                is WallRunNow.Opening.Abort -> {
                    return MenuWait(captured, inspected, decision.reason, ready = false)
                }
                WallRunNow.Opening.Wait -> {
                    lastReason = "Build menu not confirmed yet: " +
                        "state=${captured.observation.state.name} " +
                        "menu=${inspected.headerDetail}"
                }
            }
        }
        return MenuWait(lastFrame, lastMenu, lastReason, ready = false)
    }

    /**
     * Bounded search for the Wall entry in the open Buildings & Heroes menu
     * (Round 4.2).
     *
     * Round 4.1 asked the strict wall-list question on the entry frame and
     * refused before scrolling, so a Wall entry below the fold was never
     * reached. Discovery keeps that strict question but asks it in the right
     * order:
     *
     *  1. If the entry frame already shows a strict `Wall x N` row, the list is
     *     confirmed with **zero** swipes — the existing Run-now behaviour and
     *     its scroll counts are preserved.
     *  2. If the frame shows a plain `Wall` / `Walls` navigation row, that row
     *     is opened with its own one-shot grant, then the wall screen must
     *     prove itself with a strict `Wall x N` row.
     *  3. Otherwise the menu is scrolled at most [MAX_DISCOVERY_SCROLLS] times,
     *     re-checking both forms on every viewport, until the wall list is
     *     confirmed or the menu provably stops moving.
     *
     * It never taps a wall group, Upgrade, Confirm, Gem or Goblin offer: the
     * only gesture beyond the read-only scroll is the dedicated wall-entry
     * navigation tap.
     */
    private suspend fun discoverWallEntry(
        entry: WallFrame,
        entryMenu: WallMenu.State,
    ): Discovery {
        // 1. The entry frame may already be the wall list.
        val entryIdentity = WallListVerifier.verify(
            entry.lines, entry.width, entry.height, WallScreenScope.WALL_LIST
        )
        var rows = entry.candidates()
        if (entryIdentity.confirmed) {
            log(
                "auto-walls-2.0 discovery: wall list already confirmed on the entry frame " +
                    "(${entryIdentity.detail})"
            )
            return Discovery(
                frame = entry,
                rows = rows,
                viewports = 1,
                scrolls = 0,
                movementObserved = false,
                confirmed = true,
                navigated = false,
                detail = entryIdentity.detail,
            )
        }

        // 2. The entry frame may expose a plain `Wall` / `Walls` navigation row.
        val entryNav = WallListVerifier.verify(
            entry.lines, entry.width, entry.height, WallScreenScope.BUILD_MENU
        )
        if (entryNav.navigationRow) {
            return navigateToWallScreen(entry, entryNav, rows)
        }

        // 3. Scroll the menu a bounded number of times.
        var frame = entry
        var menu = entryMenu
        var scrolls = 0
        var viewports = 1
        var movementObserved = false
        var unchanged = 0
        var previousAnchors = WallListTraversal.anchors(
            frame.lines, menu.listTop.takeIf { it > 0 }
        )
        var previousProfile = frame.visualProfile?.invoke()
        // Last readable description of the menu, quoted in a refusal so the
        // note says what the menu actually listed instead of a bare code.
        var lastDetail = entryNav.detail
        var announced = false
        while (scrolls < MAX_DISCOVERY_SCROLLS) {
            if (!announced) {
                emit(
                    RunNowPhase.DISCOVERING_WALL_ROWS,
                    "scrolling the Build menu for the Wall entry"
                )
                announced = true
            }
            val panel = WallListTraversal.measurePanel(frame.lines, frame.width, frame.height)
            if (panel == null) {
                return Discovery(
                    frame, rows, viewports, scrolls, movementObserved,
                    confirmed = false, navigated = false,
                    detail = WallListVerifier.WALL_ENTRY_NOT_FOUND +
                        ": the Build menu panel could not be measured, so discovery " +
                        "stopped after $scrolls scroll(s)"
                )
            }
            val swipe = device.scrollDetailed(panel)
            if (!swipe.completed) {
                log("auto-walls-2.0 discovery scroll=$scrolls rejected reason=\"${swipe.reason ?: "unknown"}\"")
                return Discovery(
                    frame, rows, viewports, scrolls, movementObserved,
                    confirmed = false, navigated = false,
                    detail = WallListVerifier.WALL_ENTRY_NOT_FOUND +
                        ": could not scroll the Build menu after $scrolls scroll(s)" +
                        (swipe.reason?.let { " ($it)" } ?: "")
                )
            }
            scrolls++
            device.wait(SCROLL_SETTLE_MS)
            val next = device.observe() ?: return Discovery(
                frame, rows, viewports, scrolls, movementObserved,
                confirmed = false, navigated = false,
                detail = WallListVerifier.WALL_ENTRY_NOT_FOUND +
                    ": screen capture failed after $scrolls Build-menu scroll(s)"
            )
            val nextMenu = WallMenu.inspect(next.lines, next.height, next.width)
            if (!nextMenu.scanEnabled) {
                return Discovery(
                    next, rows, viewports, scrolls, movementObserved,
                    confirmed = false, navigated = false,
                    detail = WallListVerifier.WALL_ENTRY_NOT_FOUND +
                        ": the Build menu closed while looking for the Wall entry " +
                        "(after $scrolls scroll(s))"
                )
            }
            rows = WallMenu.merge(rows, next.candidates()).rows
            val nextAnchors = WallListTraversal.anchors(
                next.lines, nextMenu.listTop.takeIf { it > 0 }
            )
            val nextProfile = next.visualProfile?.invoke()
            val verdict = WallListTraversal.compareMovement(
                previousAnchors, nextAnchors, previousProfile, nextProfile
            )
            when (verdict.movement) {
                WallListTraversal.Movement.MOVED -> {
                    movementObserved = true
                    viewports++
                    unchanged = 0
                }
                WallListTraversal.Movement.UNCHANGED -> unchanged++
                WallListTraversal.Movement.NO_EVIDENCE -> Unit
            }
            log(
                "auto-walls-2.0 discovery scroll=$scrolls movement=${verdict.movement} " +
                    "positions=$viewports unchanged=$unchanged (${verdict.detail})"
            )
            val identity = WallListVerifier.verify(
                next.lines, next.width, next.height, WallScreenScope.WALL_LIST
            )
            if (identity.confirmed) {
                return Discovery(
                    next, rows, viewports, scrolls, movementObserved,
                    confirmed = true, navigated = false,
                    detail = "wall rows found after $scrolls Build-menu scroll(s): " +
                        identity.detail
                )
            }
            val nav = WallListVerifier.verify(
                next.lines, next.width, next.height, WallScreenScope.BUILD_MENU
            )
            lastDetail = nav.detail
            if (nav.navigationRow) {
                return navigateToWallScreen(next, nav, rows)
            }
            if (unchanged >= DISCOVERY_UNCHANGED_SCROLLS) {
                return Discovery(
                    next, rows, viewports, scrolls, movementObserved,
                    confirmed = false, navigated = false,
                    detail = WallListVerifier.WALL_ENTRY_NOT_FOUND +
                        ": the Build menu reached its bottom after $scrolls scroll(s) " +
                        "without a Wall entry ($lastDetail)"
                )
            }
            frame = next
            menu = nextMenu
            previousAnchors = nextAnchors
            previousProfile = nextProfile
        }
        return Discovery(
            frame, rows, viewports, scrolls, movementObserved,
            confirmed = false, navigated = false,
            detail = WallListVerifier.WALL_ENTRY_NOT_FOUND +
                ": no Wall entry was found in $scrolls Build-menu scroll(s) ($lastDetail)"
        )
    }

    /**
     * Taps the plain `Wall` / `Walls` navigation row and waits for the wall
     * screen to prove itself with a strict `Wall x N` row.
     *
     * The tap is a dedicated navigation grant ([WallDevice.tapWallEntry]); it
     * cannot select a wall group, Upgrade, Confirm or spend Gems. If the tap is
     * refused or the wall screen never proves itself, discovery fails closed —
     * there is no fallback gesture and no optimistic "the list is probably
     * open".
     */
    private suspend fun navigateToWallScreen(
        from: WallFrame,
        nav: WallListIdentity,
        rowsSoFar: List<WallCandidate>,
    ): Discovery {
        val box = nav.navigationBox
        if (box == null) {
            return Discovery(
                from, rowsSoFar, 1, 0, false,
                confirmed = false, navigated = false,
                detail = WallListVerifier.WALL_ENTRY_NOT_FOUND +
                    ": the Wall navigation row was read but its box was not measured"
            )
        }
        // The identity layer reads OCR boxes; the device seam speaks screen
        // boxes. The conversion is geometry only — the tap still targets the
        // exact row that was read on this frame.
        val tapBox = ScreenBox(box.left, box.top, box.right, box.bottom)
        emit(RunNowPhase.DISCOVERING_WALL_ROWS, "opening the Wall screen")
        log(
            "auto-walls-2.0 discovery tapping Wall entry at " +
                "(${tapBox.centerX},${tapBox.centerY}) box=(${tapBox.left},${tapBox.top}).." +
                "(${tapBox.right},${tapBox.bottom})"
        )
        if (!device.tapWallEntry(tapBox)) {
            return Discovery(
                from, rowsSoFar, 1, 0, false,
                confirmed = false, navigated = false,
                detail = WallListVerifier.WALL_ENTRY_NOT_FOUND +
                    ": could not tap the Wall entry; no fallback gesture was sent"
            )
        }
        var lastFrame = from
        var attempts = 0
        while (attempts < WallRunNow.MENU_ATTEMPTS) {
            device.wait(WallRunNow.MENU_POLL_MS)
            val captured = device.observe()
            if (captured == null) {
                attempts++
                log("auto-walls-2.0 discovery wall-screen attempt=$attempts capture failed")
                continue
            }
            attempts++
            lastFrame = captured
            val identity = WallListVerifier.verify(
                captured.lines, captured.width, captured.height, WallScreenScope.WALL_LIST
            )
            log(
                "auto-walls-2.0 discovery wall-screen attempt=$attempts " +
                    "confirmed=${identity.confirmed} (${identity.detail})"
            )
            if (identity.confirmed) {
                return Discovery(
                    frame = captured,
                    rows = captured.candidates(),
                    viewports = 1,
                    scrolls = 0,
                    movementObserved = false,
                    confirmed = true,
                    navigated = true,
                    detail = "wall screen opened from the Wall entry: " + identity.detail
                )
            }
        }
        return Discovery(
            lastFrame, rowsSoFar, 1, 0, false,
            confirmed = false, navigated = false,
            detail = WallListVerifier.WALL_ENTRY_NOT_FOUND +
                ": the Wall entry was tapped but no Wall x N row appeared on the wall " +
                "screen after $attempts capture(s)"
        )
    }

    /**
     * Controlled top-to-bottom read of the open list. The first frame is
     * already captured; each iteration reads it, then scrolls one controlled
     * amount and captures again. When the loop ends for any reason the list is
     * scrolled back up (cancellation included), so the user finds the list
     * where they left it.
     *
     * Safety: after every capture the frame is checked for the Buildings &
     * Heroes header. If any screen change (popup, building info panel, a tap
     * on a row or village) caused the header to disappear, the scan stops
     * immediately and never issues another gesture.
     */
    private suspend fun scanList(
        first: WallFrame,
        config: AutoWallsConfig,
        previousBuilder: BuilderBaseline?,
        target: WallTargetSpec? = null,
        seed: ScanSeed? = null,
        reserves: WallTriggerConfig = WallTriggerConfig(),
    ): AutoWallsScanReport {
        var rows = seed?.rows ?: emptyList<WallCandidate>()
        val tracking = target?.let { WallTargetTracking(it) }
        var targetReport: TargetFollowReport? = null
        var leaveListInPlace = false
        var lastMovement = WallListTraversal.Movement.NO_EVIDENCE
        val balanceStartedAt = now()
        val balanceSamples = readBalanceSamples(first, viewport = 1).toMutableList()
        val seedFrame = seed?.startFrame
        if (seedFrame != null && seedFrame !== first && !seedFrame.fromCache) {
            balanceSamples += seedFrame.counters()
        }
        var counters = WallCounters.agree(balanceSamples)
        logBalanceDecision(viewport = 1, samples = balanceSamples.size, merged = counters, startedAt = balanceStartedAt)
        // The builder reading is folded into the last VALIDATED baseline: this
        // scan may not have a clean read, but that must not erase a good count.
        val firstBuilder = readBuilders(first, viewport = 1)
        val foldedBuilder = WallBuilderState.fold(firstBuilder, previousBuilder, now())
        var builder = foldedBuilder.reading
        var builderEvidence = foldedBuilder.evidence
        var builderAge = foldedBuilder.age
        if (foldedBuilder.evidence == WallBuilderState.EVIDENCE_LIVE) {
            repository.saveBuilderBaseline(foldedBuilder.baseline)
        }
        log(
            "auto-walls-2.0 builders state evidence=${foldedBuilder.evidence} " +
                "age=${foldedBuilder.age.ifEmpty { "-" }} line=\"${builder.panelLine()}\""
        )
        var frame = seed?.startFrame ?: first
        // Distinct viewport POSITIONS captured, not swipe attempts: a swipe that
        // produced no new position does not advance this counter.
        var viewports = seed?.viewports ?: 1
        var bottom = false
        var note: String? = null
        var emptyViewports = 0
        var scrolled = seed?.scrolls ?: 0
        // Consecutive scrolls that left the list provably in place. Two of them
        // in a row is the only trustworthy "the list is at its bottom" signal:
        // "no new rows appeared" is not, because a wall-free viewport adds
        // nothing while the list keeps moving, and that mistake is why a scan
        // whose first viewport held no walls refused to scroll at all.
        //
        // "Provably in place" means two independent signals agreed (the
        // positional anchors and the panel's visual profile), and the swipe was
        // derived from a MEASURED panel. A capture that proved nothing does NOT
        // count towards the bottom; a swipe that never reached the list is
        // recorded as NO_MOVEMENT, not as the bottom.
        var unchangedScrolls = 0
        // Captures after a scroll that produced no usable evidence at all.
        var unreadableViewports = 0
        // True once the traversal demonstrated real movement. A scan that never
        // moved the list cannot honestly claim it reached the bottom of it.
        var movementObserved = seed?.movementObserved ?: false
        // ---- terminal traversal latch -------------------------------------
        // Once the bottom is confirmed the traversal is over for this scan.
        // The device recording showed the loop continuing to swipe after a
        // bottom had already been proven because a later visual-noise frame
        // reset the counter. The latch is checked before EVERY gesture.
        var traversal = TraversalState.TRAVERSING
        // A scroll dispatched after BOTTOM_CONFIRMED would be a bug; the
        // counter must stay 0 and is logged with the stop reason so a test (and
        // the field log) proves the latch held.
        var gesturesAfterBottom = 0
        // Machinery reason for the stop, written together with the human note.
        var stopReason = "running"
        // Pre-scan list signature for restore verification.
        val preScanSignature = WallMenu.listSignature(first.lines, first.height)

        // The entry frame is header-verified (scanList is only reached after
        // the header read succeeded), so the scan starts anchored. Every
        // capture's phase is classified from the same evidence the safety
        // checks use, so an abort note names what the frame actually was
        // instead of guessing (Round 3.3).
        var phase: WallScreenPhase = WallScreenPhases.classify(
            scanEnabled = true,
            wallRowCount = first.lines.count { WallDiscovery.isWallTitleLine(it.text) },
            ocrLineCount = first.lines.size,
            changedSinceLastCapture = false,
            previouslyAnchored = true
        )
        // Whether the previous capture was anchored on the list. The entry
        // frame is header-verified, so it starts anchored.
        var previouslyAnchored = true

        // Log every candidate row with per-field diagnostics.
        logCandidates("viewport=1", first)

        try {
            while (true) {
                // SAFETY: verify the list is still on screen before every capture.
                val menu = WallMenu.inspect(frame.lines, frame.height, frame.width)
                // PHASE: classify this capture before acting on it. A state
                // change that also removed the header is TRANSITIONING; a
                // header miss on an unchanged screen is an OCR miss, not a
                // navigation.
                //
                // The raw engine state is deliberately NOT the abort signal any
                // more (Round 3.5 Stage D): `GameScreenEngine` is a strict,
                // macro-safety classifier that returns UNKNOWN for many valid
                // Buildings & Heroes frames — a header OCR variant
                // ("BuildiNgs"/"Buildigs") or a viewport that shows only wall
                // rows scores below its UPGRADE_PANEL threshold — and one such
                // frame used to abort the whole scan with "screen changed
                // mid-scan" after the scan had already scrolled.
                //
                // HOME and UPGRADE_PANEL are compatible descriptions of the same
                // open Buildings & Heroes panel: the engine may label one frame
                // HOME and the next UPGRADE_PANEL (or vice versa) depending on
                // OCR quality. Only a change to a genuinely incompatible state
                // (popup, battle, loading, not Clash) is a transition. UNKNOWN
                // is never confident, so it is excluded too.
                val confidentChange = scrolled > 0 &&
                    frame.observation.state != first.observation.state &&
                    frame.observation.state != GameState.UNKNOWN &&
                    frame.observation.confidence >= CONFIDENT_SCREEN_STATE &&
                    frame.observation.state !in LIST_COMPATIBLE_STATES
                val changed = confidentChange
                val nextPhase = WallScreenPhases.classify(
                    scanEnabled = menu.scanEnabled,
                    wallRowCount = frame.lines.count { WallDiscovery.isWallTitleLine(it.text) },
                    ocrLineCount = frame.lines.size,
                    changedSinceLastCapture = changed,
                    previouslyAnchored = previouslyAnchored
                )
                if (nextPhase != phase) {
                    log(
                        "auto-walls-2.0 phase ${phase.name} -> ${nextPhase.name} " +
                            "at viewport=$viewports"
                    )
                    phase = nextPhase
                }
                if (confidentChange) {
                    log(
                        "auto-walls-2.0 screen state changed viewport=$viewports " +
                            "${first.observation.state.name} -> " +
                            "${frame.observation.state.name} " +
                            "conf=${"%.2f".format(frame.observation.confidence)} " +
                            "header=${menu.scanEnabled} phase=${phase.name}"
                    )
                }

                if (confidentChange) {
                    // A confidently different screen is a real navigation (a
                    // popup, a building panel, another app) and the scan must
                    // stop before it issues another gesture. An UNKNOWN or
                    // low-confidence read is not: the capture's own evidence
                    // (header + rows) still decides, and one flaky
                    // classification must not kill a traversal that is
                    // demonstrably still on the list.
                    note = "screen changed mid-scan (${frame.observation.state.name}, " +
                        "phase=${phase.name}); stopped at viewport $viewports (safety abort)"
                    stopReason = "screen-changed"
                    break
                }
                if (!menu.scanEnabled) {
                    // The multi-evidence menu check refused: no caption, no wall
                    // title, no row cards and no close control were read. This
                    // is "menu genuinely closed / screen unreadable", not a
                    // single OCR miss — a visible panel is accepted by
                    // structure before we get here.
                    log(
                        "auto-walls-2.0 menu closed at viewport=$viewports " +
                            "confidence=${"%.2f".format(Locale.US, menu.menuConfidence)} " +
                            "headerText=${menu.headerDetected} " +
                            "evidence=[${menu.evidence.describe()}] band=${menu.headerDetail}"
                    )
                    // Two different stories hide behind "the header is gone":
                    // a scroll that never moved the list (no traversal was
                    // demonstrated, so nothing was traversed) and a header
                    // loss after the list provably moved. The first is an
                    // OCR-miss safety stop, the second a real abort.
                    note = if (unchangedScrolls >= scrolled) {
                        "wall list header unreadable after $scrolled scroll(s) that did not " +
                            "move the list; stopped at viewport $viewports " +
                            "(safety stop: no list traversal demonstrated)"
                    } else {
                        "wall list no longer on screen; stopped at viewport $viewports " +
                            "(safety abort: header disappeared)"
                    }
                    stopReason = if (unchangedScrolls >= scrolled) "header-unreadable-unmoved" else "header-disappeared"
                    break
                }
                // This capture was anchored, so the next one starts anchored.
                previouslyAnchored = WallScreenPhases.isAnchored(phase)

                val found = frame.candidates()
                if (tracking != null) {
                    val decision = tracking.observe(
                        rows = found,
                        viewport = viewports,
                        // A list frame that read at least one line is readable;
                        // an empty capture is not proof the target was passed.
                        readable = frame.lines.isNotEmpty(),
                        moved = lastMovement == WallListTraversal.Movement.MOVED,
                        bottom = false,
                        anchorBand = WallListTraversal.bandForTitle(
                            frame.lines,
                            menu.listTop.takeIf { it > 0 },
                            target?.title,
                        ),
                    )
                    val stopped = decision as? TargetDecision.Stop
                    val aborted = decision as? TargetDecision.Abort
                    if (stopped != null) {
                        targetReport = stopped.report
                        // Leave the list exactly where the row was proven: a
                        // restore swipe here would move the target off screen
                        // before the fresh-frame re-acquisition.
                        leaveListInPlace = true
                        note = "target followed at viewport $viewports " +
                            "(${stopped.report.detail}); no further swipe sent"
                        stopReason = "target-found"
                        log(
                            "auto-walls-2.0 TARGET_FOUND mode=${stopped.report.mode} " +
                                "level=${stopped.report.level} row=${stopped.report.rowId} " +
                                "viewport=$viewports index=${stopped.report.listIndex} " +
                                "anchor=${stopped.report.anchorBand}; list left in place"
                        )
                        break
                    }
                    if (aborted != null) {
                        targetReport = aborted.report
                        note = aborted.report.detail
                        stopReason = when (aborted.report.status) {
                            TargetFollowStatus.AMBIGUOUS -> "target-ambiguous"
                            TargetFollowStatus.IDENTITY_CHANGED -> "target-identity-changed"
                            TargetFollowStatus.LOST -> "target-lost"
                            else -> "target-refused"
                        }
                        log("auto-walls-2.0 TARGET_REFUSED ${aborted.report.status}: ${aborted.report.detail}")
                        break
                    }
                }
                if (found.isEmpty()) {
                    emptyViewports++
                    val warning = if (emptyViewports > WallMenu.EMPTY_VIEWPORT_WARNING) {
                        " unreadable-streak"
                    } else {
                        ""
                    }
                    log(
                        "auto-walls-2.0 viewport=$viewports empty (streak=$emptyViewports)" +
                            "$warning unchangedScrolls=$unchangedScrolls scrolled=$scrolled"
                    )
                } else {
                    emptyViewports = 0
                }

                val previousAnchors = WallListTraversal.anchors(
                    frame.lines,
                    menu.listTop.takeIf { it > 0 }
                )
                val previousProfile = frame.visualProfile?.invoke()
                val merge = WallMenu.merge(rows, found)
                rows = merge.rows

                if (viewports >= WallMenu.MAX_VIEWPORTS) {
                    note = "stopped after ${WallMenu.MAX_VIEWPORTS} viewports without reaching the bottom"
                    stopReason = "viewport-cap"
                    break
                }
                if (scrolled >= MAX_SCROLL_ATTEMPTS) {
                    note = "stopped after $MAX_SCROLL_ATTEMPTS scroll attempts " +
                        "($viewports distinct viewport(s)) without proving the bottom"
                    stopReason = "scroll-attempt-cap"
                    break
                }
                if (traversal == TraversalState.BOTTOM_CONFIRMED) {
                    // TERMINAL LATCH. A bottom that is already proven must never
                    // be followed by another swipe; the loop exits on the same
                    // iteration that confirms it, and this guard makes that
                    // structural rather than incidental.
                    gesturesAfterBottom++
                    log(
                        "auto-walls-2.0 BUG scroll suppressed after BOTTOM_CONFIRMED " +
                            "at viewport=$viewports"
                    )
                    break
                }
                // The swipe geometry comes from the panel measured on THIS
                // frame (header box, list bounds, builder strip), so the gesture
                // provably starts and ends inside the scrollable list instead of
                // at a fixed fraction of the screen that was never verified
                // against the real panel.
                val panel = WallListTraversal.measurePanel(frame.lines, frame.width, frame.height)
                if (panel == null) {
                    log(
                        "auto-walls-2.0 scroll=$scrolled panel not measurable from this " +
                            "frame; falling back to the documented swipe fractions"
                    )
                } else {
                    log("auto-walls-2.0 scroll=$scrolled ${panel.detail}")
                }
                val swipe = device.scrollDetailed(panel)
                if (!swipe.completed) {
                    val reasonDetail = swipe.reason ?: "dispatch rejected"
                    log("auto-walls-2.0 scroll=$scrolled rejected at viewport=$viewports reason=\"$reasonDetail\"")
                    note = "could not scroll the list ($reasonDetail); scanned $viewports viewport(s)"
                    stopReason = "scroll-rejected"
                    break
                }
                scrolled++
                val next = (observeAfterScroll() ?: run {
                    // Retry once after settle cooldown when an OS screenshot throttle
                    // dropped the immediate post-scroll capture right at the bottom.
                    device.wait(SCROLL_SETTLE_MS)
                    device.observe()
                }) ?: run {
                    note = "screen capture failed after scrolling"
                    stopReason = "capture-failed"
                    null
                } ?: break
                val nextMenu = WallMenu.inspect(next.lines, next.height, next.width)
                val nextAnchors = WallListTraversal.anchors(
                    next.lines,
                    nextMenu.listTop.takeIf { it > 0 }
                )
                val nextProfile = next.visualProfile?.invoke()
                val verdict = WallListTraversal.compareMovement(
                    previousAnchors, nextAnchors, previousProfile, nextProfile
                )
                when (verdict.movement) {
                    WallListTraversal.Movement.MOVED -> {
                        unchangedScrolls = 0
                        unreadableViewports = 0
                        movementObserved = true
                        log(
                            "auto-walls-2.0 scroll=$scrolled moved the list " +
                                "(${verdict.detail}, evidence=${verdict.evidence})"
                        )
                    }

                    WallListTraversal.Movement.UNCHANGED -> {
                        unchangedScrolls++
                        unreadableViewports = 0
                        log(
                            "auto-walls-2.0 scroll=$scrolled did not move the list " +
                                "(unchangedScrolls=$unchangedScrolls, " +
                                "evidence=${verdict.evidence}: ${verdict.detail})"
                        )
                    }

                    WallListTraversal.Movement.NO_EVIDENCE -> {
                        // An unreadable capture is neither movement nor proof
                        // of the bottom. It must not advance a counter toward
                        // a verdict, and it must not erase a no-movement
                        // sequence that was already proven: the old reset here
                        // meant a noisy unreadable frame restarted the two-swipe
                        // confirmation forever.
                        unreadableViewports++
                        log(
                            "auto-walls-2.0 scroll=$scrolled viewport=$viewports produced no " +
                                "usable evidence (streak=$unreadableViewports): ${verdict.detail}"
                        )
                    }
                }
                frame = next
                // A viewport is a POSITION, not a swipe attempt: only real
                // movement adds one.
                if (verdict.movement == WallListTraversal.Movement.MOVED) {
                    viewports++
                } else {
                    log(
                        "auto-walls-2.0 scroll=$scrolled produced no new viewport " +
                            "(positions=$viewports, verdict=${verdict.movement})"
                    )
                }
                // Log candidates on every viewport.
                logCandidates("viewport=$viewports after scroll=$scrolled", frame)
                // Accumulate every live non-cached counter reading across viewports
                // so scrolling from viewport 1 to viewport 2+ never resets a
                // verified balance back to single-frame unverified, and a single
                // throttled viewport-1 recapture can be confirmed on later frames.
                if (!next.fromCache) {
                    val previousGoldState = counters.goldState()
                    val previousElixirState = counters.elixirState()
                    balanceSamples += next.counters()
                    counters = WallCounters.agree(balanceSamples, previous = counters)
                    if (counters.goldState() != previousGoldState ||
                        counters.elixirState() != previousElixirState
                    ) {
                        log(
                            "auto-walls-2.0 balances updated viewport=$viewports samples=${balanceSamples.size} " +
                                "gold=${counters.gold ?: "-"} goldState=${counters.goldState().name} " +
                                "elixir=${counters.elixir ?: "-"} elixirState=${counters.elixirState().name}"
                        )
                    }
                }
                // The builder strip does not move with the list, so the extra
                // re-captures in readBuilders happened at the first viewport.
                // Later viewports only contribute a single sample — and ONLY a
                // usable one. An uncertain sample never overwrites a validated
                // count that was already read before scrolling.
                val nextBuilder = BuilderDetection.detect(
                    next.lines, next.width, next.height, next.builderFaceAt
                )
                if (WallBuilderState.isUsable(nextBuilder) &&
                    (builderEvidence != WallBuilderState.EVIDENCE_LIVE ||
                        nextBuilder.confidence >= builder.confidence)
                ) {
                    builder = nextBuilder
                    builderEvidence = WallBuilderState.EVIDENCE_LIVE
                    builderAge = ""
                    repository.saveBuilderBaseline(WallBuilderState.baselineOf(nextBuilder, now()))
                }
                // The list is at its true bottom only when two scrolls left it
                // provably in place: the swipe came from a MEASURED panel and
                // the positional anchors agreed both times. A completed-but-
                // unmoved gesture on an unmeasurable panel is NO_MOVEMENT, not
                // bottom. Confirming the bottom latches the traversal: no
                // further gesture may be sent in this scan.
                if (unchangedScrolls >= BOTTOM_UNCHANGED_SCROLLS && panel != null) {
                    traversal = TraversalState.BOTTOM_CONFIRMED
                    bottom = true
                    stopReason = "bottom-confirmed"
                    if (tracking != null && targetReport == null) {
                        targetReport = tracking.end(
                            viewports,
                            "the list reached its bottom without a row matching ${target?.label}",
                        )
                        note = targetReport?.detail
                    }
                    log(
                        "auto-walls-2.0 BOTTOM_CONFIRMED positions=$viewports " +
                            "scrolls=$scrolled unchangedScrolls=$unchangedScrolls " +
                            "movement=$movementObserved evidence=${verdict.evidence} " +
                            "lastAnchors=${nextAnchors.size}; traversal latched, no further swipe"
                    )
                    break
                }
                if (unchangedScrolls >= BOTTOM_UNCHANGED_SCROLLS) {
                    // Two proven no-movement scrolls but no measured panel: the
                    // list may be at its bottom, but the evidence cannot prove
                    // it. Stop instead of swiping to the attempt cap.
                    note = "the list did not move across $unchangedScrolls scroll(s) but the " +
                        "list panel could not be measured, so the bottom is not proven; " +
                        "stopped at viewport $viewports"
                    stopReason = "unmoved-unmeasurable-panel"
                    break
                }
                if (unreadableViewports >= MAX_UNREADABLE_CAPTURES) {
                    // Repeated unreadable captures will never prove a bottom.
                    // Stop honestly instead of consuming the swipe budget.
                    note = "$unreadableViewports capture(s) after a scroll proved nothing; " +
                        "stopped at viewport $viewports without proving the bottom"
                    stopReason = "unreadable-cap"
                    break
                }
            }
        } finally {
            // Restore the list position. The swipe itself runs inside
            // NonCancellable so a cancelled scan still puts the list back where
            // it was; nothing else in the restore path may block the caller.
            val restorePanel = WallListTraversal.measurePanel(frame.lines, frame.width, frame.height)
            val restored = if (scrolled > 0 && !leaveListInPlace) {
                withContext(NonCancellable) { device.scrollBack(scrolled, restorePanel) }
            } else {
                0
            }
            log(
                "auto-walls-2.0 scan restore scrolled=$scrolled restored=$restored " +
                    "panel=${restorePanel?.detail ?: "fallback"} " +
                    "stopReason=$stopReason lastViewport=$viewports " +
                    "bottom=$bottom movement=$movementObserved " +
                    "gesturesAfterBottom=$gesturesAfterBottom"
            )
            // The signature verification is best-effort: it runs OUTSIDE
            // NonCancellable so a cancelled scan never waits for the list to
            // settle and the JVM tests are never stuck in a non-cancellable
            // wait.
            try {
                if (!leaveListInPlace) verifyRestore(scrolled, preScanSignature)
            } catch (e: CancellationException) {
                log("auto-walls-2.0 restore verify skipped (scan cancelled)")
                throw e
            }
        }

        if (tracking != null && targetReport == null) {
            val unreadable = stopReason == "unreadable-cap" || stopReason == "capture-failed"
            targetReport = tracking.end(
                viewports,
                note ?: "traversal ended ($stopReason) before the target was proven",
                unreadable = unreadable,
            )
        }
        if (rows.isEmpty() && note == null) {
            note = "no wall rows readable in $viewports viewport(s); " +
                if (bottom) {
                    if (movementObserved) {
                        "the list was scrolled to its bottom, so it likely holds no walls"
                    } else {
                        "the list never moved during the traversal, so neither the bottom " +
                            "nor the emptiness of the list is verified — check that the " +
                            "scroll swipe reaches the list panel"
                    }
                } else {
                    "the rows could not be read before the viewport limit"
                }
        }
        if (note != null && unreadableViewports > 0) {
            note += " ($unreadableViewports capture(s) after a scroll proved nothing " +
                "and were not counted as movement or as the bottom)"
        }

        // Stage A: the final phase is only logged. The persisted report schema
        // stays untouched until Stage B reviews it.
        val finalPhase = WallScreenPhases.afterScan(
            headerSeen = true, // scanList is reached only after the entry header read
            rowsFound = rows.isNotEmpty(),
            bottomReached = bottom,
            // An empty verdict is only "a readable empty list" when the scan
            // actually demonstrated a traversal of it.
            traversalDemonstrated = movementObserved
        )
        log(
            "auto-walls-2.0 final phase=${finalPhase.name} rows=${rows.size} " +
                "bottom=$bottom note=${note ?: "none"}"
        )
        // Run-now phases: verifying the bottom is part of the traversal, then
        // the rows are analysed and the run ends honestly. A scan that did not
        // prove the bottom is ABORTED/partial, never a completed empty list.
        emit(
            RunNowPhase.VERIFYING_BOTTOM,
            "bottom=$bottom positions=$viewports scrolls=$scrolled " +
                "movement=$movementObserved"
        )
        emit(RunNowPhase.ANALYSING_WALL_ROWS, "rows=${rows.size}")

        val report = AutoWallsScan.analyzeScan(
            rows = rows,
            frame = first,
            config = config,
            counters = counters,
            builder = builder,
            viewports = viewports,
            bottomReached = bottom,
            scanNote = note,
            movementObserved = movementObserved,
            stopReason = stopReason,
            at = now(),
            builderEvidence = builderEvidence,
            builderAge = builderAge,
            reserves = reserves
        )
        val runPhase = WallRunNow.finalPhase(
            rowsDetected = rows.isNotEmpty(),
            bottomReached = bottom,
            traversalDemonstrated = movementObserved,
            aborted = false
        )
        emit(
            runPhase,
            if (runPhase == RunNowPhase.COMPLETE) {
                "scan complete"
            } else {
                note ?: "scan incomplete: the bottom was not proven"
            }
        )
        return report.copy(target = targetReport)
    }

    /**
     * Reads builder availability from the first viewport, capturing again when
     * the first frame is not decisive.
     *
     * The badge or the icon can be hidden by a banner or a floating panel on any
     * single frame, so up to [BUILDER_RECAPTURES] fresh captures are taken (no
     * scroll: the strip does not move) and the readings are folded with
     * [BuilderDetection.majority]. A lone decisive reading is not a majority, so
     * an ambiguous strip still ends as "uncertain" instead of a guessed count.
     */
    private suspend fun readBuilders(
        first: WallFrame,
        viewport: Int
    ): BuilderDetection.Reading {
        val readings = mutableListOf(
            BuilderDetection.detect(first.lines, first.width, first.height, first.builderFaceAt)
        )
        logBuilders(viewport, attempt = 1, readings.last(), first)
        var attempt = 1
        // Fast path: a decisive first capture needs no extra wait/recapture.
        // When the first capture is uncertain, keep recapturing until majority()
        // actually becomes decisive (>=2 agreeing decisive captures), rather
        // than stopping on the very first decisive recapture [UNCERTAIN, DECISIVE].
        while (!(readings.size == 1 && readings.first().isDecisive) &&
            !BuilderDetection.majority(readings).isDecisive &&
            attempt <= BUILDER_RECAPTURES
        ) {
            device.wait(BUILDER_RECAPTURE_WAIT_MS)
            val frame = device.observeAgain()
            if (frame == null) {
                log("auto-walls-2.0 builders attempt=${attempt + 1} capture failed")
                break
            }
            if (frame.fromCache) {
                log("auto-walls-2.0 builders attempt=${attempt + 1} rejected cached capture (id=${frame.captureId})")
                break
            }
            attempt++
            readings += BuilderDetection.detect(
                frame.lines, frame.width, frame.height, frame.builderFaceAt
            )
            logBuilders(viewport, attempt, readings.last(), frame)
        }
        val merged = BuilderDetection.majority(readings)
        log(
            "auto-walls-2.0 builders decision viewport=$viewport samples=${readings.size} " +
                "status=${merged.status} free=${merged.freeBuilders ?: "-"} " +
                "total=${merged.totalBuilders ?: "-"} " +
                "busy=${merged.busyBuilders ?: "-"} " +
                "goblin=${merged.goblinBuilderOffer}/${merged.goblinOfferKnown} " +
                "conf=${"%.2f".format(Locale.US, merged.confidence)} line=\"${merged.panelLine()}\""
        )
        return merged
    }

    /**
     * Reads the top resource counters from the first viewport, taking up to
     * [BALANCE_SAMPLES] fresh captures of the same unchanged screen.
     *
     * The HUD does not move during a scan (no upgrade happens), so a value that
     * only one capture saw is exactly the kind of mis-read a passing banner or
     * an animation causes. [WallCounters.agree] accepts a currency only when two
     * samples agree, otherwise it stays unread/uncertain. Each sample is logged
     * with its OCR timing so a slow scan can be explained from the log.
     */
    private suspend fun readBalances(
        first: WallFrame,
        viewport: Int
    ): WallCounters.Reading {
        val startedAt = now()
        val readings = readBalanceSamples(first, viewport)
        val merged = WallCounters.agree(readings)
        logBalanceDecision(viewport, readings.size, merged, startedAt)
        return merged
    }

    private suspend fun readBalanceSamples(
        first: WallFrame,
        viewport: Int
    ): List<WallCounters.Reading> {
        val readings = mutableListOf(first.counters())
        logBalances(viewport, attempt = 1, readings.last())
        var attempt = 1
        while (attempt < BALANCE_SAMPLES) {
            val frame = device.observeAgain()
            if (frame == null) {
                log("auto-walls-2.0 balances attempt=${attempt + 1} capture failed")
                break
            }
            if (frame.fromCache) {
                log("auto-walls-2.0 balances attempt=${attempt + 1} rejected cached capture (id=${frame.captureId})")
                break
            }
            attempt++
            readings += frame.counters()
            logBalances(viewport, attempt, readings.last())
        }
        return readings
    }

    private fun logBalanceDecision(
        viewport: Int,
        samples: Int,
        merged: WallCounters.Reading,
        startedAt: Long,
    ) {
        log(
            "auto-walls-2.0 balances decision viewport=$viewport samples=$samples " +
                "gold=${merged.gold ?: "-"} goldRaw=\"${merged.goldDetail?.rawOcrText ?: "-"}\" " +
                "goldStale=${merged.goldStale} goldState=${merged.goldState().name} " +
                "goldReason=\"${merged.goldStateReason()}\" " +
                "elixir=${merged.elixir ?: "-"} elixirRaw=\"${merged.elixirDetail?.rawOcrText ?: "-"}\" " +
                "elixirStale=${merged.elixirStale} elixirState=${merged.elixirState().name} " +
                "elixirReason=\"${merged.elixirStateReason()}\" " +
                "ocrMs=${now() - startedAt} line=\"${merged.describe()}\""
        )
    }

    private fun logBalances(viewport: Int, attempt: Int, reading: WallCounters.Reading) {
        log(
            "auto-walls-2.0 balances viewport=$viewport sample=$attempt " +
                "gold=${reading.gold ?: "-"} elixir=${reading.elixir ?: "-"} " +
                "rows=${reading.rows} classified=${reading.classified} " +
                "line=\"${reading.describe()}\""
        )
    }

    /**
     * Wait for the list animation to settle once after a controlled swipe and
     * then capture a single fresh frame.
     *
     * Avoiding burst `device.fingerprint()` capture polls inside the ~1000ms
     * Android accessibility screenshot interval prevents triggering the OS
     * `ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT` cooldown across the scan.
     */
    private suspend fun observeAfterScroll(): WallFrame? {
        device.wait(SCROLL_SETTLE_MS)
        return device.observe()
    }

    private fun logBuilders(
        viewport: Int,
        attempt: Int,
        reading: BuilderDetection.Reading,
        frame: WallFrame
    ) {
        val detail = runCatching { frame.builderFaceDetail() }.getOrDefault("")
        log(
            "auto-walls-2.0 builders viewport=$viewport attempt=$attempt " +
                "status=${reading.status} free=${reading.freeBuilders ?: "-"} " +
                "total=${reading.totalBuilders ?: "-"} face=${reading.face ?: "none"} " +
                "conf=${"%.2f".format(Locale.US, reading.confidence)} " +
                "faceDetail=\"$detail\""
        )
    }

    /**
     * Logs the per-field diagnostic for every discovered wall candidate.
     * This reveals whether a row is PARTIAL or UNCERTAIN because the level was
     * missing, the price was unreadable, the currency was unknown, or the
     * title did not match.
     */
    private fun logCandidates(label: String, frame: WallFrame) {
        if (frame.lines.isEmpty()) return
        val candidates = WallDiscovery.discover(
            lines = frame.lines,
            frameHeight = frame.height,
            levelForQuantity = frame.wallLevelResolver,
            frameWidth = frame.width,
            cardDividerYs = frame.cardDividerYs,
            currencyAt = frame.currencyAt
        )
        val headerOk = WallMenu.inspect(frame.lines, frame.height, frame.width).scanEnabled
        log("auto-walls-2.0 $label header=$headerOk raw=${frame.lines.size} candidates=${candidates.size}")
        for (c in candidates) {
            val missing = buildList {
                if (c.levelConflict != null) add("conflict=\"${c.levelConflict}\"")
                if (c.level <= 0) add("level=$levelUnknown")
                if (c.price <= 0L) add("price=$priceUnknown")
                if (c.currency == "unknown" || c.currency.isBlank()) add("currency=$currencyUnknown")
                if (c.confidence < 0.6f) add("confidence=${String.format(Locale.US, "%.2f", c.confidence)}")
            }
            log(
                "auto-walls-2.0   candidate id=${c.id} title=\"${c.title ?: "-"}\" " +
                    "level=${c.level} price=${c.price} currency=${c.currency} " +
                    "count=${c.count ?: "-"} conf=${"%.2f".format(c.confidence)} " +
                    "state=${c.state} ${if (missing.isEmpty()) "ok" else "missing:${missing.joinToString(",")}"} " +
                    (c.identityDetail?.let { "detail=\"$it\"" } ?: "")
            )
        }
    }

    /**
     * Verifies that the list really is back at the position the scan started
     * from, and corrects it when it is not.
     *
     * The swipe count is NOT proof: a completed gesture does not mean the list
     * moved. So the pre-scan signature (header + first rows) is compared with
     * the signature of a fresh capture after the restore, and up to
     * [RESTORE_RETRIES] corrective upward swipes are attempted until the
     * signatures match. Every step is logged.
     */
    private suspend fun verifyRestore(scrolled: Int, preScanSignature: List<String>) {
        if (scrolled <= 0) return
        // Verify the list returned to the top: capture a fresh frame and
        // compare the pre-scan and post-restore signatures.
        device.wait(SCROLL_SETTLE_MS)
        val fresh = device.observe()
        if (fresh == null) {
            log("auto-walls-2.0 restore verify capture failed — position unknown")
            return
        }
        val postSignature = WallMenu.listSignature(fresh.lines, fresh.height)
        // Limit the comparison to the first few rows; long lists differ.
        val targetRows = preScanSignature.take(3)
        val actualRows = postSignature.take(3)
        val match = targetRows == actualRows
        if (match) {
            log("auto-walls-2.0 restore verify signature matches top $targetRows")
            return
        }
        log("auto-walls-2.0 restore verify MISMATCH pre=$targetRows post=$actualRows — applying corrective swipes")
        // Apply up to RESTORE_RETRIES corrective up-swipes.
        var tries = 0
        var currentFrame: WallFrame = fresh
        while (tries < RESTORE_RETRIES) {
            tries++
            val ok = device.scrollUp()
            if (!ok) {
                log("auto-walls-2.0 restore corrective swipe $tries failed")
                return
            }
            device.wait(SCROLL_SETTLE_MS)
            currentFrame = device.observe() ?: return
            val checkSig = WallMenu.listSignature(currentFrame.lines, currentFrame.height)
            if (checkSig.take(3) == targetRows) {
                log("auto-walls-2.0 restore corrective swipe $tries succeeded")
                return
            }
            log("auto-walls-2.0 restore corrective swipe $tries still mismatched")
        }
        log("auto-walls-2.0 restore corrective swipes exhausted — position may be wrong")
    }

    /** Milliseconds between the button press and [at], or -1 when unknown. */
    private fun elapsedSinceClick(at: Long): Long =
        if (startedAtMillis > 0L) at - startedAtMillis else -1L

    /**
     * Terminal state of one traversal. `BOTTOM_CONFIRMED` is a latch: the scan
     * leaves the loop on the same iteration that confirms the bottom and never
     * dispatches another swipe.
     */
    private enum class TraversalState {
        TRAVERSING,
        BOTTOM_CONFIRMED,
    }

    companion object {
        /** Pause for the list to settle after a controlled scroll before reading again. */
        const val SCROLL_SETTLE_MS = 450L
        /** Extra read-only captures before declaring the header missing. */
        const val HEADER_RECAPTURES = 2
        /** Pause between header re-captures, enough for one OCR pass to differ. */
        const val HEADER_RECAPTURE_WAIT_MS = 500L
        /** Bounded fresh captures before aborting a weak HOME reading at 0.45 confidence. */
        const val HOME_RECAPTURES = 2
        /** Pause before retrying a weak HOME capture so transient UI overlays settle without tight polling. */
        const val HOME_RECAPTURE_WAIT_MS = 550L
        /** Max retries for corrective restore swipes. */
        private const val RESTORE_RETRIES = 3
        /** Extra read-only captures when the builder strip is not decisive. */
        private const val BUILDER_RECAPTURES = 2
        /** Pause between builder re-captures, long enough for one OCR pass. */
        private const val BUILDER_RECAPTURE_WAIT_MS = 400L
        /** Captures of the unchanged HUD used for the 2-of-3 balance agreement. */
        private const val BALANCE_SAMPLES = 3
        /**
         * Consecutive scrolls with an unchanged list signature before the scan
         * declares the real bottom. Two is the minimum that proves the list is
         * not merely late to load.
         */
        private const val BOTTOM_UNCHANGED_SCROLLS = 2

        /**
         * Consecutive captures after a scroll that prove nothing before the
         * scan stops. An unreadable frame is never evidence of the bottom, so
         * the only honest answer after a run of them is "not proven".
         */
        private const val MAX_UNREADABLE_CAPTURES = 3

        /**
         * Hard cap on scroll ATTEMPTS. The position cap ([WallMenu.MAX_VIEWPORTS])
         * counts distinct viewports, so a swipe that never reaches the list would
         * otherwise loop forever.
         */
        private const val MAX_SCROLL_ATTEMPTS = 36

        /**
         * Hard cap on Build-menu swipes spent looking for the Wall entry. Scaled
         * to controlled 40% overlapping swipes so deep hero/building lists still
         * reach the Wall row without timing out early.
         */
        private const val MAX_DISCOVERY_SCROLLS = 14

        /** Consecutive proven no-movement swipes that end discovery early. */
        private const val DISCOVERY_UNCHANGED_SCROLLS = 2

        private val SCAN_IDS = AtomicLong()

        /**
         * Confidence the raw screen classifier must have before its state is
         * allowed to abort a scan. `GameScreenEngine` answers UNKNOWN at 0.1 for
         * many valid Buildings & Heroes frames (a header OCR variant, or a
         * viewport that shows only wall rows), and those frames must not end a
         * traversal that is demonstrably still on the list. A confident state
         * that differs from the entry state still aborts immediately.
         */
        private const val CONFIDENT_SCREEN_STATE = 0.6f

        /**
         * Screen states that are compatible with the Buildings & Heroes panel
         * being open. The engine may label one frame HOME and the next
         * UPGRADE_PANEL (or vice versa) depending on OCR quality; those are not
         * transitions. Only a change to a genuinely incompatible state aborts.
         */
        private val LIST_COMPATIBLE_STATES = setOf(GameState.HOME, GameState.UPGRADE_PANEL)
    }
}

/** Sentinel used in candidate diagnostics for missing values. */
private const val levelUnknown = -1
private const val priceUnknown = -1L
private const val currencyUnknown = ""
private const val STATE_IDENTIFIED = ""