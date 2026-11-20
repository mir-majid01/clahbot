# Next Update — "Run now" Build-menu → wall-list scan (report)

Branch `round3.5-next-update` (from `round2-scan-only`), everything uncommitted.
Date: 2026-11-19. Safety posture throughout: **Allow Wall Tapping OFF**; Run now may
only open the Build menu and scroll the list. It never taps a wall row, never
upgrades, never confirms a dialog, never spends Gems, never accepts an offer, and
there is no unattended/overnight path.

## 1. What Run now does now

`AutoWallsScanner.runNow()` = `scanInternal(autoOpen = true)`:

1. **Detects the screen** (`WallRunNow.entry`): any structural menu evidence wins,
   so an already-open panel is recognized without re-tapping. With no menu evidence,
   the engine confidence decides: `HOME` (≥0.6) → tap Build; anything low-confidence,
   `POPUP`, `NOT_CLASH` or a popup flag → abort with a recorded reason, no gesture.
2. **Taps the Build hammer once** through `WallDevice.tapBuildButton`, which routes a
   `GestureAuthority` **scan-navigation** grant (one-shot, `SCAN_NAVIGATION_REASON`,
   same scan session id as the scroll grant). There is no direct-dispatch fallback;
   if the tap fails, the run aborts without any other gesture.
3. **Waits a bounded time** (`awaitBuildMenu`, ≤ `MENU_ATTEMPTS=8` captures /
   `MENU_TIMEOUT_MS=6000`, poll 700 ms). Each capture is classified by
   `WallRunNow.afterOpeningCapture`: structural/visual confirmation → ready; a popup
   or a confidently different screen → abort; otherwise keep polling.
4. **Scans the list** with the same controlled traversal as the manual scan
   (panel-derived swipe geometry, positional anchors + visual profile, distinct
   viewport *positions*, two consecutive unchanged scrolls for the bottom).
5. **Ends honestly**: `WallRunNow.finalPhase` is `COMPLETE` only with a proven bottom
   *and* (rows detected OR a demonstrated traversal). An empty list that never moved
   is reported as incomplete — never as "no walls in this village".

`Scan screen` remains the separate manual diagnostic (it never navigates, never taps).

## 2. Explicit state machine (RunNowPhase)

`HOME → OPENING_BUILD_MENU → BUILD_MENU_STABLE → SCANNING_LIST → VERIFYING_BOTTOM →
ANALYSING_WALL_ROWS → COMPLETE`, with `ABORTED` reachable from every transition. Each
transition has a bounded wait, a recorded reason, and a safe outcome (no gesture).
Phases are emitted to the floating panel (`tvWallRunStatus`) while the scan slot is
held, so `Run now` and `Scan screen` are both disabled while a scan is active and the
"A scan is already running" toast is replaced by the current phase label.

## 3. Source changes (this branch, uncommitted)

| File | Change |
|---|---|
| `walls/WallRunNow.kt` (new) | pure Run-now state machine + `RunNowPhase.label()` |
| `walls/WallMenu.kt` | multi-evidence menu state (header text, wall titles, ≥2 row cards, close control); `scanEnabled` true on ANY strong evidence; header read no longer required; median-height fallback for boxless lines |
| `walls/WallMenuDecision.kt` | one decision; WallMenu accept verdict wins over the engine |
| `walls/BuildButtonLocator.kt` (new) | Build button by OCR `Build` label in the bottom-right band, else documented fractions `0.934, 0.905`; `source=ocr|fraction` logged; no other fallback |
| `walls/WallBuilderState.kt` (new) | last validated builder reading folded + persisted; uncertain follow-up ⇒ `retained` with age, never `uncertain`; contradiction ⇒ uncertain |
| `walls/WallAffordability.kt` (new) | affordability as a separate verdict; unknown balance/price ⇒ `null`, never zero |
| `walls/AutoWallsScanner.kt` | Run-now entry/opening/abort paths, phase emissions, distinct viewport positions, unchanged/unreadable scroll accounting, restore scroll always |
| `walls/AutoWallsScan.kt` | report fields: builder baseline/apprentice/BOB/evidence/age, balances, `selectedAffordable`, `selectedAffordability`, `scanId` |
| `walls/AutoWallsPersistence.kt` | `auto_walls_builder.json` baseline round-trip; old files default to none |
| `walls/AutoWallsDevice.kt` | `tapBuildButton` via the scan-navigation grant (authority mandatory) |
| `walls/BuilderDetection.kt` | text-only Goblin ⇒ offer unknown (never "yes"); apprentice/BOB never degrade a visible regular fraction |
| `walls/WallListTraversal.kt` (new, Stage D) | panel measurement, swipe arc, anchor/visual movement verdicts |
| `gesture/GestureAuthority.kt` | `beginScanNavigation/endScanNavigation` one-shot permission (Tap + `AutoWallsDevice` owner + exact reason + session); `DispatchPreflight` allows it when tapping is OFF. The scan-scroll exception and the wall-tap gate were **not** weakened |
| `service/FloatingMenuService.kt` | single scan slot `launchAutoWallsScan(runNow)`; both buttons locked + phase line while active; ASCII-only report lines (the `'n` font fragments are gone); old manual-run loop removed |
| `res/layout/overlay_controller.xml` | `tvWallRunStatus` phase line |

Fix found by the new tests: `awaitBuildMenu` used to hand the last capture back for
both `Ready` and `Abort`, so a popup that opened after the Build tap was mis-read as
"menu ready" and the abort reason was replaced by the generic "list not detected"
message. `MenuWait` now carries a `ready` flag; an opening abort ends the run with
its real reason and no scan.

## 4. Tests (this branch)

New suites: `WallRunNowTest` 15, `WallBuilderStateTest` 10, `WallAffordabilityTest` 9,
plus 10 added Run-now + retention cases in `AutoWallsScannerTest` — **44 new tests**:

- run-now: home/menu closed, menu already open (no second tap), delayed opening,
  OCR miss with the menu open (structural evidence), popup after the tap, unknown
  screen (no tap), failed Build tap (no fallback gesture), already-at-bottom, bottom
  after several moves, stable final entries, unreadable captures never prove the
  bottom, overlapping rows deduped, no upgradeable row, detection ≠ affordability.
- builder: validated baseline survives uncertain/low-confidence follow-ups, retained
  with its age, contradiction degrades to uncertain, apprentice/BOB stay separate.
- affordability: unknown is never zero, gold and elixir independent.
- existing expectations updated where the run-now model legitimately changed the
  meaning (viewport *positions*, not swipe attempts; `headerDetected` vs
  `scanEnabled`).

Results (read from `app/build/test-results/testDebugUnitTest/*.xml`):

| scope | tests | failures | errors |
|---|---|---|---|
| `com.clahbot.walls.*` (focused run) | 533 | 0 | 0 |
| full app unit suite | 1052 | 0 | 0 (2 pre-existing skipped) |

## 5. Build / lint / artifact

- `:app:testDebugUnitTest`, `:app:lintDebug`, `:app:assembleDebug` all passed
  (log `build-fullnext.log`).
- Lint: **0 errors, 186 warnings** (`app/build/reports/lint-results-debug.txt`).
- APK: `app/build/outputs/apk/debug/app-debug.apk`, 62,140,117 bytes,
  SHA-256 `1EAD0A467C31D530CE4C95088EBC292E31A57D8727902B8ECB0C8ABEE50584AB`.

## 6. Device status — NOT verified

At report time `adb devices -l` returns an **empty list**. The new APK was therefore
**not installed**, app data was not changed, and **nothing in this report is
device-verified**. In particular: scrolling, menu auto-open, bottom confirmation and
wall-row detection are proven only by JVM tests — they are **not** proof of behaviour
in Clash of Clans. The installed build on the phone is still the Stage D build.

## 7. Required physical evidence when the phone returns

1. `adb install -r app-debug.apk` (data preserved, no uninstall/clear, same signing
   key), `allowTapping` still `false`.
2. TH16 and TH17 cases: menu auto-open source (`ocr` vs `fraction`), actual viewport
   movements (positions, not swipes), bottom confirmation reason, detected wall rows
   (quantity/level/cost/currency/bounds/confidence), gold and elixir readings with
   separate confidence, builder evidence before/after, completion/abort reason for
   each run.
3. Overlapping-row and no-upgradeable-wall cases on the real list.
4. Concurrency: second `Run now`/`Scan screen` press while a scan runs (locked,
   phase shown, no duplicate gestures).