# AutoClash — Round 4.7 Diagnosis & Root-Cause Report

**Target worktree**: `C:\Users\HP\Desktop\clahBOT\.worktrees\integration` (branch `integration/ui-scanner-planner`)  
**Package / Build**: `com.clahbot`, `versionCode = 40`, `versionName = "2.12.7"`

This report documents the four physical-device failures observed in Round 4.6 evidence ([Screen_Recording_20261205_174253.mp4](file:///c:/Users/HP/Desktop/clahBOT/recordings/Screen_Recording_20261205_174253.mp4)), their underlying code root causes, why prior offline unit tests missed them, the Round 4.7 repairs implemented, and remaining limitations while hardware validation is blocked.

---

## 1. Evidence Observed

Primary evidence reviewed:
- Physical-device recording: `recordings/Screen_Recording_20261205_174253.mp4` (`215.44s`, `2400×1080`, Android `16` on `Infinix_X6876`) and extracted keyframes (`frame_rec3_0017.png`, `frame_rec3_0149.png`, `frame_rec3_0226.png`, `frame_rec3_0324.png`).
- Round 4.6 handoff report: [report.md](file:///c:/Users/HP/Desktop/clahBOT/report.md) and Round 4.2–4.5 status/diagnosis reports in `.worktrees/integration/`.

Four blocking failures appeared in the recording even though wall row `L16 ×240 · 4,000,000 elixir`, balances, and `Builders: 6/6 free · 0 busy (live screen)` now read accurately:

1. **P0 — Every list scroll cancelled by Android (`00:21–00:36` and `02:05–02:29`)**:
   - After opening `Buildings & Heroes` or scanning `Wall x 240`, every scroll attempt failed immediately with zero pixel movement:
     - `WALL_ENTRY_NOT_FOUND: could not scroll the Build menu after 0 scroll(s) (accessibility GestureResultCallback.onCancelled)`
     - `could not scroll the list (accessibility GestureResultCallback.onCancelled); scanned 1 viewport(s)`
2. **P0 — Intermittent `Run now` abort on visible Home village (`00:15–00:20` and `03:18–03:28`)**:
   - Tapping **Run now** while `Battle!` and `Build` were visible on the village screen aborted immediately with:
     - `Scan failed — wall list not detected / screen state unknown (HOME at confidence 0.45); Run now needs the village or the open Build menu before it taps anything`
3. **P1 — `"Live screen only (no profile)"` permanently locked out of `Approve one wall` (`02:05–02:58`)**:
   - Even after scanning `L16 ×240 · 4,000,000 elixir` (`can buy 3`) and reading `6/6` live free builders under `"Live screen only (no profile)"`, **Approve one wall** stayed `LOCKED` with:
     - `Blocked — active profile: select a village profile first`
4. **P1 — Open `Buildings & Heroes` reported as `WRONG_SCREEN` leaking village timers (`01:35`)**:
   - Tapping **Scan screen** while `Buildings & Heroes` was open near the bottom (`Crafting Station`, `Grand Warden`, `Town Hall` — no wall row in that viewport) reported:
     - `WRONG_SCREEN: the open menu is not the Wall list (no wall row was readable; visible list entries: 19H 57M, 19H 57M, Pet Upgrades); no traversal was attempted and the bottom was not checked`

---

## 2. Actual Code Root Causes

### Issue P0 #1 — Malformed `StrokeDescription.continueStroke()` in `GestureAuthority`
- **Root cause**: In Round 4.6, `AutoWallsDevice.kt` added `SCROLL_HOLD_MS` (`holdAtEndMs`) to `GestureCommand.Kind.Swipe`, and `GestureAuthority.toGestureDescription()` constructed:
  - `drag = GestureDescription.StrokeDescription(path, 0L, dragMs, true)` (`willContinue = true`), then
  - `hold = drag.continueStroke(holdPath, dragMs, holdMs, false)` with a stationary zero-length point path, and
  - added **only `hold`** (`builder.addStroke(hold)`) to `GestureDescription.Builder` without ever dispatching `drag` via a preceding `dispatchGesture()` call.
- **Effect**: Android's `AccessibilityService.dispatchGesture()` validator rejects an un-dispatched `continueStroke(...)` (and stationary point paths on Android 14–16), immediately invoking `GestureResultCallback.onCancelled` so every Build-menu discovery scroll and list scroll failed with `0` movement.

### Issue P0 #2 — Single-anchor `0.45f` cliff on `GameState.HOME` + zero retry in `AutoWallsScanner`
- **Root cause**:
  1. `GameScreenEngine.classify()` scored `GameState.HOME` exclusively from two strings — `"battle"` (`left < 0.30f && top > 0.72f`, `+0.45f`) and `"build"` (`left > 0.70f && top > 0.72f`, `+0.45f`). Meanwhile `WallRunNow` requires `MIN_STATE_CONFIDENCE = 0.60f`. Whenever ML Kit dropped either `"Battle!"` or `"Build"` (for example due to overlay chrome or fading toast contrast in `frame_rec3_0017.png` / `frame_rec3_0324.png`), confidence dropped directly from `0.90f` to `0.45f`.
  2. Visible corroborated Home landmarks (`Shop` at `left > 0.72f && top in 0.45f..0.78f` and builder fraction `0/5` / `6/6` above `Build` at `left > 0.70f && top > 0.65f`) were ignored, and `GameScreenEngine.normalize()` stripped `/` so `"6/6"` became `"66"`.
  3. `AutoWallsScanner` called `WallRunNow.entry(...)` on a single capture and aborted immediately without attempting a fresh recapture when `GameState.HOME` landed below `MIN_STATE_CONFIDENCE`.

### Issue P1 #3 — Unconditional `activeProfileTag != null` gate blocking Mode B live-screen approval
- **Root cause**: `WallApprovalGate.evaluate(...)` required `activeProfileTag != null` and matching `scan.profileTag` on every code path, even though Rounds 4.5–4.6 eliminated profile requirements for badge-verified wall identity (`1..MAX_WALL_LEVEL`), `READABLE_AND_VERIFIED` balances, and live `BuilderReadiness.AVAILABLE`. Additionally, `AutoWallsRuntime.approvedBuilderAvailable()` allowed `EVIDENCE_RETAINED` fallback without guarding `report.profileTag.isNullOrBlank()`, and `FloatingMenuService` lacked a fresh `WallApprovalGate.evaluate(...)` re-check at modal confirmation time (`approveOneWall()`) plus full profile-switch cleanup in `startVillageProfileState()` / `invalidateApprovalOnProfileChange()`.

### Issue P1 #4 — Whole-screen `otherTitles` sampling and `WRONG_SCREEN` labeling on open `Buildings & Heroes`
- **Root cause**:
  1. `WallListIdentity.otherTitles(...)` collected text across the entire horizontal frame without scoping to the right-hand panel (`panelLeft`) or excluding bottom-strip / village-map duration overlays (`19H 57M`) and section headings (`Suggested upgrades`, `Other upgrades`, `Pet Upgrades`).
  2. `AutoWallsScanner` in manual `Scan screen` (`autoOpen == false`) lumped a positively confirmed open `Buildings & Heroes` menu (`menu.headerDetected || menu.evidence.structurallyOpen || state == UPGRADE_PANEL`) without visible `Wall` rows into `WallListVerifier.WRONG_SCREEN`, which `WallPanelPresentation` rendered as `Scan failed — wall list not detected`.

---

## 3. Why Prior Tests Did Not Catch These Physical Defects

1. **Gesture cancellation (`onCancelled`)**: Prior `GestureAuthorityTest` mocked/stubbed `AccessibilityService.dispatchGesture()` and tested command routing and timeout contracts; Android's framework validation of `GestureDescription` and `StrokeDescription.continueStroke()` was never exercised until `GestureDispatchReasonTest` added `@GraphicsMode(NATIVE)` structural assertions (`strokeCount == 1`, `!willContinue()`, `PathMeasure` endpoints).
2. **`HOME` confidence `0.45f`**: All synthetic `homeFrame()` test fixtures in `GameScreenEngineTest` and `AutoWallsScannerTest` always included both `"Battle!"` and `"Build"` OCR lines cleanly (`0.90f`), never simulating real single-label ML Kit drops or raw `/` stripping on `"6/6"`.
3. **Mode B live-screen gating**: `WallApprovalGateTest` originally encoded an imported-profile-only requirement (`"select a village profile first"`) before `"Live screen only (no profile)"` was introduced in the overlay switcher.
4. **Open-menu diagnostics & timer leak**: Synthetic fixtures in `WallScreenGateTest` and `AutoWallsScannerTest` did not populate left-side village map timers (`x < 0.50f`), and Round 4.1 explicitly pinned `WRONG_SCREEN` as the expected message even on `frame(...)` fixtures containing `"Buildings & Heroes"` and `"Suggested upgrades"`.

---

## 4. Changes Made (Round 4.7)

### Production Code (9 modified files)
1. [GestureAuthority.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/gesture/GestureAuthority.kt): Removed `holdAtEndMs` from `GestureCommand.Kind.Swipe` and `dispatchLocked()` timeout; made `toGestureDescription()` `internal`; replaced broken `drag.continueStroke(...)` with a single non-continuing `GestureDescription.StrokeDescription(path, 0L, dragMs)` (`willContinue = false`). Preserved `GestureAuthority` as the sole mandatory gesture dispatch boundary.
2. [AutoWallsDevice.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/walls/AutoWallsDevice.kt): Removed `SCROLL_HOLD_MS` and `holdAtEndMs = SCROLL_HOLD_MS`; set `SCROLL_SWIPE_MS = 750L`.
3. [GameScreenEngine.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/game/GameScreenEngine.kt): Extracted raw `HOME_BUILDER_FRACTION` (`(?<!\d)\d\s*/\s*\d(?!\d)`) inside `inspect()` before `/` normalization; passed `hasHomeBuilderFraction` to `classify()`; added bounded corroboration (`+0.20f` for right-edge `shop` in `left > 0.72f && top in 0.45f..0.78f` and `+0.20f` for `hasHomeBuilderFraction`, capped at `0.9f`) only when at least one primary Home anchor (`battle` or `build`, `0.45f`) matched (`home > 0f`).
4. [AutoWallsScanner.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/walls/AutoWallsScanner.kt):
   - Added bounded `HOME` recapture retry (`HOME_RECAPTURES = 2`, `HOME_RECAPTURE_WAIT_MS = 550L`) via cache-bypassing `device.observeAgain()` when `WallRunNow.entry` encounters `GameState.HOME` below `MIN_STATE_CONFIDENCE`; aborts without tapping `Build` if confidence remains `< 0.60f`.
   - Updated manual `scan()` (`autoOpen == false`) so positively confirmed `Buildings & Heroes` without visible walls emits `BUILD_MENU_NO_WALL_IN_VIEWPORT` (`"Buildings & Heroes is open, but no Wall row is visible in this viewport. Scroll to your Wall row or use Run now to locate it..."`) with `0` scrolls/taps instead of `WRONG_SCREEN`, while genuine non-Build screens still emit `WRONG_SCREEN`.
5. [WallApprovalGate.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/walls/WallApprovalGate.kt): Split readiness checks into **Mode A** (`activeProfileTag != null` — strict profile binding preserved) and **Mode B** (`activeProfileTag == null` — allows live-screen approval only when `scan.profileTag == null`, `scan.captured && scan.viewports > 0 && scan.bottomReached && scan.outcome == ScanOutcome.ROWS_DETECTED`, `row.state == IDENTIFIED`, badge level `1..MAX_WALL_LEVEL` with `levelConflict == null`, `row.count > 0`, `row.price > 0L`, gold/elixir currency, `BalanceState.READABLE_AND_VERIFIED` non-null/non-stale, `selectedAffordable == true`, and live builder readiness `EVIDENCE_LIVE` + `BuilderReadiness.AVAILABLE`). Refuses imported-profile scans when Mode B is active (`"scan belongs to live mode"`).
6. [AutoWallsRuntime.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/walls/AutoWallsRuntime.kt): Updated `approvedBuilderAvailable()` to reject `EVIDENCE_RETAINED` fallback when `report.profileTag.isNullOrBlank()`. Preserved `WallConfirmPolicy.FINAL_CONFIRMATION_ENABLED = false` check.
7. [FloatingMenuService.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/service/FloatingMenuService.kt): Updated `startVillageProfileState()` to call `refreshAutoWalls()`, updated `invalidateApprovalOnProfileChange()` to cancel `AWAITING_USER_APPROVAL` and dismiss inline card (`dismissInlineCard(invokeCancel = false)`), and re-evaluated `WallApprovalGate.evaluate(...)` inside `approveOneWall()`'s modal confirmation callback.
8. [WallListIdentity.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/walls/WallListIdentity.kt): Updated `otherTitles(lines, frameWidth, frameHeight)` to restrict candidates to `panelLeft` (`maxOf((frameWidth * 0.50f).toInt(), WallDiscovery.panelLeftBound(...))`), exclude bottom builder strip (`>= frameHeight * 0.855f`), exclude durations (`DURATION_TEXT`: `^\d+\s*[dhms](?:\s+\d+\s*[dhms])*$`), and exclude `EXCLUDED_MENU_CAPTIONS`.
9. [WallPanelPresentation.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/walls/WallPanelPresentation.kt): Updated `compactScanHeadline` and `scanHeadlineSeverity` so open-panel non-wall manual scan diagnostics (`"Buildings & Heroes is open..."` at `viewports <= 0`) display `"Buildings & Heroes open — no Wall row in this viewport"` (`WARN`) rather than `"Scan failed — wall list not detected"` (`ERROR`).

### Unit Tests Updated/Added (8 modified test files)
- [GestureDispatchReasonTest.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/test/java/com/clahbot/gesture/GestureDispatchReasonTest.kt): `@GraphicsMode(NATIVE)` single-stroke geometry, direction, authorization gate, and timeout regressions.
- [GameScreenEngineTest.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/test/java/com/clahbot/game/GameScreenEngineTest.kt): 6 tests covering Battle+Shop, Build+Builder fraction, auxiliary-only non-HOME rejection, Shop popup & Battle/Panel precedence, and single-anchor `0.45f`.
- [AutoWallsScannerTest.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/test/java/com/clahbot/walls/AutoWallsScannerTest.kt): `HOME` bounded retry pass/abort tests plus open-menu `BUILD_MENU_NO_WALL_IN_VIEWPORT` vs genuine `WRONG_SCREEN` tests (and updated 6 legacy Round 4.1 assertions on synthetic `"Suggested upgrades"` Build-menu fixtures where `WRONG_SCREEN` was previously expected).
- [WallApprovalGateTest.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/test/java/com/clahbot/walls/WallApprovalGateTest.kt): Mode B pass and fail-closed refusal matrix (profile mismatch, missing badge/quantity/price/currency, unverified/stale balances, incomplete scan, busy/retained/unknown builder).
- [AutoWallsRuntimeTest.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/test/java/com/clahbot/walls/AutoWallsRuntimeTest.kt): Live Mode B runtime execution test confirming target selection and clean stop with `FINAL_CONFIRMATION_ENABLED = false` plus `EVIDENCE_RETAINED` refusal.
- [WallListIdentityTest.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/test/java/com/clahbot/walls/WallListIdentityTest.kt), [WallScreenGateTest.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/test/java/com/clahbot/walls/WallScreenGateTest.kt), [WallPanelPresentationTest.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/test/java/com/clahbot/walls/WallPanelPresentationTest.kt): Right-panel scoping, duration exclusion, open-menu diagnostic checks (with 2 legacy `WallScreenGateTest` `WRONG_SCREEN` assertions updated), and `WARN` headline severity verification.

---

## 5. Risks & Remaining Limitations

- **Physical device offline (`Infinix_X6876`, `1541831584021235` disconnected)**: Offline Robolectric/JVM tests cannot prove live Android OS behavior. Until physical Tests A–E run against Clash of Clans on `1541831584021235`:
  1. Single-stroke `750 ms` `40%`-travel drag smoothness and post-swipe settle deceleration without `holdAtEndMs` are unverified on the live phone.
  2. Live ML Kit OCR detection of `Shop` and `\d/\d` builder fractions across village themes/toasts is unverified beyond extracted keyframes.
  3. Full Mode B live approval-to-confirm-dialog end-to-end execution (row tap stopping cleanly at Clash's unconfirmed upgrade panel) is unverified on hardware.
  4. Manual `Scan screen` banner text and `otherTitles` scoping on live off-wall `Buildings & Heroes` viewports remain unverified on hardware.
- **Safety posture preserved**: `WallConfirmPolicy.FINAL_CONFIRMATION_ENABLED` remains `false`; `GestureAuthority` remains the sole gesture dispatch boundary.
