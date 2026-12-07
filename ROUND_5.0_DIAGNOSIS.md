# AutoClash — Round 5.0 Diagnosis Report

**Scope & Workspace**: `C:\Users\HP\Desktop\clahBOT\.worktrees\integration` (branch `integration/ui-scanner-planner`)  
**Evidence Reviewed**: Physical-device screen recordings `902350.mp4` (`v1`, 46.3s), `902349.mp4` (`v2`, 70.4s), `902346.mp4` (`v3`, 52.9s), and `902348.mp4` (`v4`, 32.8s), prior Round 4.7–4.9 reports, and the source codebase.

---

## 1. Root-Cause Findings from Physical Recordings (`v1`–`v4`) & Source Audit

### 1.1 Contradictory Approval & Status Surface (`v1`, `v2`)
- **Symptom**: The panel displayed `"No wall approved · LOCKED"` alongside `"Selecting the approved wall · Approved: wall level 16"` or contradicted `"Ready"` vs disabled button state across separate status views.
- **Root Cause**: Approval gating, run status, and target display were split across independent views and an extra manual `"Approve one wall"` confirmation stage, allowing UI states to drift out of sync with the live scan/execution phase.
- **Fix**:
  - Replaced the fragmented manual approval workflow with a unified phase-driven controller (`AutoWallsOpPhase`: `IDLE`, `SCANNING`, `SELECTING`, `UPGRADING`, `VERIFYING`, `COMPLETED`, `STOPPED`, `FAILED`) in [`AutoWallsCoordinator.kt`](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/walls/AutoWallsCoordinator.kt).
  - Centralized overlay and dashboard presentation in [`WallPanelPresentation.kt`](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/walls/WallPanelPresentation.kt), `FloatingMenuService`, and `DashboardAutoWalls2` (`tvWallOpPhase`, `tvWallOpStatus`, `tvWallTargetLine`, `tvWallBalanceReserveLine`, `tvWallBudgetLine`).

### 1.2 False `"not a wall upgrade dialog"` on Live Selected-Wall Dock (`v1`, `v2`)
- **Symptom**: Tapping `Wall x 240` (listed as next level `16`, cost `4,000,000`) opened Clash of Clans' bottom-left selected-wall dock showing stacked `"Wall"` / `"Level 15"`, `Info`, `Select Row`, `Upgrade More`, `4 000 000 Gold Upgrade`, `4 000 000 Elixir Upgrade`, and `4 Ring Upgrade`, but AutoClash rejected it as `"not a wall upgrade dialog"`.
- **Root Cause**:
  - Clash's Buildings & Heroes row badge shows the **next** upgrade level (`16`), whereas the selected-wall dock displays the **current** wall level (`Wall (Level 15)`).
  - `UpgradeConfirmation` only handled single-line `"Wall (Level L)"` titles and classic modal layouts, failing whenever OCR split `"Wall"` and `"Level 15"` onto stacked vertical lines or when dock controls sat next to excluded `Info`/`Select Row`/`Upgrade More`/Wall Ring elements.
- **Fix**:
  - Updated [`UpgradeConfirmation.kt`](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/walls/UpgradeConfirmation.kt) (`findDockWallLevel`, `Result.Confirm.buttonBox`, `isSelectedWallDock`, `currentLevel`, `nextUpgradeLevel`) to accept both single-line `"Wall (Level L)"` and vertically stacked `"Wall"` + `"Level L"`, exclude right-panel content, `Info`/`Select Row`/`Upgrade More`, and single-digit Wall Ring options, and target only the allowed Gold or Elixir `Upgrade` button box.
  - Updated `AutoWallsRuntime` and `WallPanelPresentation.targetWallSummary` to format `Lv curLvl -> nextLvl` clearly.

### 1.3 Duplicate `L16 x 240` Rows (`4M` vs `40M` Elixir totaling `480` Pieces) (`v3`)
- **Symptom**: Scanning reported `480` total wall pieces (`2 row(s) · 2 identified`), showing `#1 L16 x240 4,000,000 elixir` and `#2 L16 x240 40,000,000 elixir`.
- **Root Cause**:
  - OCR appended trailing Elixir/Gold icon glyph noise as `O`/`0` after spaced digits (`"4 000 000 O"` parsed into `40,000,000`), and Home Village single wall costs were not sanity-bounded.
  - `WallMenu.merge` / group matching treated rows with identical `(level, title, count, currency)` as separate groups whenever one viewport produced a corrupted price.
- **Fix**:
  - Updated [`WallDiscovery.kt`](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/walls/WallDiscovery.kt) with `MAX_WALL_UPGRADE_PRICE` (`15_000_000L`), `cleanPriceArtifact()` stripping isolated trailing icon noise after 3-digit spaced groups, and `rowCandidate()` marking implausible prices `UNCERTAIN` (`price = 0L`) even when another price appears on the row.
  - Updated [`WallMenu.kt`](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/walls/WallMenu.kt) (`merge()`, `sameGroup()`, `reconcileSameGroup()`) to reconcile duplicate `(level, title, count, currency)` rows across viewports without inflating piece counts to `480`.

### 1.4 False `"screen changed before the row tap"` & Generic `POPUP` Misclassification (`v1`)
- **Symptom**: Attempt 1 aborted with `"screen changed before the row tap"` while the `Buildings & Heroes` wall list remained visibly open, and red close `[X]` detection or slight header OCR typos (`"Buildigs & Heroes"`) could route open menus/docks into `GameState.POPUP` (`PopupKind.GENERIC`).
- **Root Cause**:
  - `GameScreenEngine` and `AutoWallsRuntime` (`isSafeTapFrame`, `isSafeConfirmFrame`) strictly rejected frames unless classified as `HOME` or `UPGRADE_PANEL`, even when the frame clearly contained the open `Buildings & Heroes` wall list or selected-wall dock without any unsafe store/gem/surrender prompt.
- **Fix**:
  - Widened `GameScreenEngine` (`upgradePanelState()`, `dialogPopupKind`) using tolerant `WallMenu.looksLikeHeader` / `looksLikeBuildingsPart` / split `"Wall x" + N` / stacked `"Wall" + "Level"` detection while narrowing gem-popup triggers (`gems`, `moregems`, `gem`, `allbuildersarebusy`, `freeupabuilder`).
  - Updated `AutoWallsRuntime.isSafeTapFrame` / `isSafeConfirmFrame` to accept verified open-list / dock frames lacking unsafe prompts, and fixed `WallDiscovery.tapBox()` to match unique known-count (`count != null`) row identities even when `listIndex` shifts across viewports.

### 1.5 Stale Scans, False `"builder not available"`, and Excessive Multi-Pass Scrolling (`v2`, `v4`)
- **Symptom**:
  - Live `3/6` free builders on open list still aborted with `"builder not available or validation disabled"` or ran against `137s`-old scans (exceeding `120s`).
  - Running required multi-stage workflows (scan down -> rewind all the way up -> wait for manual approval -> re-open -> re-scan -> tap).
- **Root Cause**:
  - Builder evidence relied on stale/missing earlier scan state instead of recapturing the visible strip on the live frame; scanning rewound blindly to top before re-acquiring rows later.
- **Fix**:
  - Raised `BUILDER_RECAPTURES = 3` and added live open-panel builder recapture fallback in [`AutoWallsRuntime.kt`](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/walls/AutoWallsRuntime.kt) and [`AutoWallsCoordinator.kt`](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/walls/AutoWallsCoordinator.kt).
  - Implemented single-click `AutoWallsCoordinator.run()` with live pre-flight builder & balance verification before scrolling, single-pass downward scan recording `(groupKey -> viewport)`, targeted revisit without full rewind, optional modal vs instant dock upgrade handling, and strict post-tap `UpgradeVerification` before counting or repeating in `BUDGET_MODE`.

### 1.6 Instant Stop Responsiveness, Spending Controls & Layout Integrity
- Implemented [`WallBudget.kt`](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/walls/WallBudget.kt) supporting `ONE_WALL` (default) and `BUDGET_MODE` sequential multi-wall runs, `GOLD_ONLY` / `ELIXIR_ONLY` / `SMART_SELECTION`, Gold/Elixir reserves, per-currency run limits, `useAllAvailableAboveReserves`, total spend cap, and max walls/run, persisted additively in [`AutoWallsTrigger.kt`](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/walls/AutoWallsTrigger.kt) and [`AutoWallsPersistence.kt`](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/walls/AutoWallsPersistence.kt).
- Added [`GestureAuthority.cancelWallWork()`](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/gesture/GestureAuthority.kt#L375) so `Stop Run` / `Stop Scan` cancels queued wall commands, releases exclusive wall ownership, disables `allowWallTapping`, and revokes all one-shot wall grants immediately.
- Removed a duplicate hidden `@+id/tvWallBuilders` element in [`overlay_controller.xml`](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/res/layout/overlay_controller.xml) caught by `:app:lintDebug` `[DuplicateIds]`.
