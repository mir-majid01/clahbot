# AutoClash Round 4.5 — OCR Failure, Scanner Recovery, and Approval State Repair

Status: **Implemented, unit-tested, linted, and built in `.worktrees/integration` (`integration/ui-scanner-planner`). Physical-device validation NOT performed (`adb devices -l` reported no connected device).**

Nothing was committed, reset, cleaned, stashed, rebased, or merged. The active root checkout at `c:\Users\HP\Desktop\clahBOT` (`round3.5-next-update`) remains untouched. `WallConfirmPolicy.FINAL_CONFIRMATION_ENABLED` remains `false`, and all gestures remain routed through `GestureAuthority`.

---

## 1. Root Causes Verified (`ROUND_4.5_DIAGNOSIS.md`)

1. **Test A `Wall × 290` reported `L13` / `L23` instead of badge `14`**:
   - Live icon corner badges (`14` in Test A, `17` in Test B) are the 1-based current wall level.
   - `WallDiscovery.rowCandidate` skipped badge OCR whenever `levelForQuantity` was supplied (silent profile override), `visualRows()` grouped across the full frame width (picking up village upgrade timers like `"23"` at the same Y-band), `levelBadgeRegion()` missed the icon's bottom-left corner, and `Config.maxLevel` was `99` instead of `19`.
2. **Test B `Wall × 30` reported `"Level unknown ×30 · price unknown"`**:
   - `Wall × 30` lacks an intermediate timer line, causing `ROW_EDGE_GAP_FACTOR = 0.5f` to split `"Wall x 30"` from `"5 000 000"` and `"17"`.
   - `priceRegion()` was too narrow (`3.4f * h`) and shallow (`0.75f * h`) for `"5 000 000"` below short `"Wall x 30"`, `levelBadgeRegion()` missed `"17"`, and `BitmapIconColorSampler` HSV thresholds confused tan card backgrounds with Gold and dark brown borders with Dark Elixir.
3. **Visible HUD Gold/Elixir counters reported unreadable or stale**:
   - `WallFrame.counters()` filtered the entire screen width by `box.bottom <= menuTop` (`~25 px` on `1024×460` or `0.12f = 55 px`), clipping Elixir (`y=51..59`) and borderline Gold (`y=19..27`) that sit left of the Buildings & Heroes panel.
   - `AutoWallsDevice.observe()` shared a single coarse `lastOcrCache` across all screen regions without per-region invalidation, age tracking, or `observeAgain()` cache bypass, and `Bitmap.createScaledBitmap(..., true)` Skia bilinear subsampling skipped small `7 px` digit changes (such as `2/5` -> `0/5` in the builder strip).
4. **List swipe rejected (`"the list swipe was rejected by the dispatch point"`)**:
   - `FloatingMenuService.autoWallsTraceDevice()` supplied an un-observed `AutoWallsDevice` (`lastFrame == null`), causing `AutoWallsDevice.scroll()` to return `false` before reaching `GestureAuthority`, while `dispatchScanSwipe()` collapsed `GestureResult` failures into boolean `false`.
5. **Trace reported `"moved=yes"` despite dispatch rejection**:
   - `DiagScrollStep.traceComplete` previously excluded rejection stops, and `WallScrollTraceSource.observe()` could mark `movementObserved = true` on subsequent un-swiped viewports after a rejected swipe.
6. **Approval card showed `"Ready for approval"` alongside `"LOCKED"` and `"another scan or upgrade is running"`**:
   - Inside `launchAutoWallsScan()`'s `finally` block (and `startApprovedWallRun()`'s `finally` block), `refreshAutoWalls()` ran before `autoWallsScanJob` / `autoWallsRunJob` was cleared, so `isActive` stayed `true` during evaluation.
   - `wallApprovalFlow.prepareApproval(row)` entered `READY_FOR_APPROVAL` unconditionally whenever `selected != null` even when blocked by affordability or builder count, `onPhase` could race via unguarded `scope.launch`, `showConfirmDialog` Cancel left `AWAITING_USER_APPROVAL` stuck, and `WallInventoryRow.label()` displayed bare `"eligible"` on blocked/unaffordable rows.
7. **Completed/failed scans kept `"Clear scan history - a run is active"` disabled**:
   - `historyBusy` (`wallScanActive() || ScanGate.isActive() || running`) was evaluated during `refreshAutoWalls()` before coroutine job references were cleared.
8. **Builders remained `"unknown"` / `"uncertain"` despite visible `2/5` and `0/5` tabs**:
   - `WallDiscovery.STRIP_LEFT_FRACTION = 0.70f` cut into the left-most builder tab (`0.694..0.762`), `BuilderFaceSearch` rejected `baseSide = (7 * 1.33).toInt() = 9 < MIN_FACE_SIDE (10)` before running multi-scale `PORTRAIT_SCALES` for `35–45 px` strip portraits, and coarse stride `side / 12` missed `0.62` peak alignment on Test B `0/5`.

---

## 2. Repairs Implemented

### Row Parsing, Card Boundaries, Badge Cross-Check, and Currency HSV
- `ocr/src/main/java/com/clahbot/ocr/BitmapIconColorSampler.kt`: Tuned HSV acceptance bands for Gold (`H 36..65, S >= 0.56, V >= 0.52`), Elixir (`H 270..330, S >= 0.38, V >= 0.38`), and Dark Elixir (`H 250..325, S >= 0.22, V < 0.38`) to prevent tan card backgrounds and dark wood borders from false-matching currency icons.
- `app/src/main/java/com/clahbot/walls/WallSelection.kt` & `WallDiscovery.kt`:
  - Added `MAX_WALL_LEVEL = 19`, panel-left scoping (`panelLeftBound(...)`), card-divider & card-header splitting (`detectCardDividerYs`), relaxed card row grouping (`ROW_EDGE_GAP_FACTOR = 1.45f`), and wider `levelBadgeRegion` / `priceRegion` crops.
  - Kept badge OCR active alongside `levelForQuantity` so badge vs profile conflicts refuse identification (`levelConflict`, `UNCERTAIN`) instead of silently overriding live screen evidence; preserved `PARTIAL` rows with readable quantity or price cleanly; widened `STRIP_LEFT_FRACTION = 0.65f`.
- `app/src/main/java/com/clahbot/walls/AutoWallsDevice.kt`, `AutoWallsRuntime.kt`, `AutoWallsScanner.kt`: Wired `cardDividerYs`, `frameWidth`, `levelConflict`, and `identityDetail` across the device/scanner boundary.

### HUD Counters, Builder Strip Detection, and Per-Region Caching
- `app/src/main/java/com/clahbot/walls/WallCounters.kt`: Added `ResourceReading` provenance fields (`currency`, `parsedBalance`, `rawOcrText`, `confidence`, `capturedAtMillis`, `regionBounds`, `verificationState`, `failureReason`), `TOP_LIMIT_FRACTION = 0.26f`, and `CURRENCY_UNKNOWN` mapping.
- `app/src/main/java/com/clahbot/walls/AutoWallsRuntime.kt`: Scoped `WallFrame.counters()` horizontally via `panelLeft > 0` on landscape frames so Gold/Elixir HUD counters left of the open panel are retained while preserving `0.12f` portrait bounds for synthetic/portrait tests.
- `app/src/main/java/com/clahbot/walls/WallFrameFingerprint.kt` & `AutoWallsDevice.kt`: Replaced global `lastOcrCache` with `RegionOcrCache` partitioned by `RegionId` (`WALL_LIST`, `RESOURCE_BAR`, `BUILDER_STRIP`, `SCREEN_IDENTITY`), added per-region metadata (`capturedAtMillis`, `screenshotId`, `confidence`, `maxAgeMs`, `authorizationEligible`), enforced fresh capture on `observeAgain()`, replaced bilinear `createScaledBitmap` with true block-mean luminance in `sampleRegionFingerprint`, and fixed `panelProfile()` RGB bitwise precedence.
- `ocr/src/main/java/com/clahbot/ocr/BuilderFaceSearch.kt` & `BuilderFaceSampler.kt`: Preserved `hudHit` (`SCALES`) untouched while allowing `PORTRAIT_SCALES` (`3.0f..5.2f`) to run for low-height strip badges (`MIN_BADGE_HEIGHT = 6`, gating `MIN_FACE_SIDE` against max portrait scale instead of `baseSide`) with strict containment (`requireContained = true`, `maxBottomDy = maxOf(4, badgeHeight / 2)`) and local 1-px refinement only inside the portrait band.
- `app/src/main/java/com/clahbot/service/FloatingMenuService.kt`: Clarified `builderReportText()` when an active profile carries no builder schedule.

### Gesture Rejection Propagation, Scroll Trace Integrity, and ScanGate
- `app/src/main/java/com/clahbot/gesture/GestureAuthority.kt`: Distinguished `dispatchGesture returned false`, `GestureResultCallback.onCancelled`, and timeout messages in `dispatchLocked()`.
- `app/src/main/java/com/clahbot/walls/AutoWallsRuntime.kt` & `AutoWallsDevice.kt`: Added `WallDevice.ScrollDispatchResult` + `lastScrollFailureReason()` + `scrollDetailed()`, added live-frame capture fallback in `scroll()` when `lastFrame == null`, logged full `REQUESTED`/`COMPLETED`/`REJECTED` gesture states, and preserved exact `GestureResult` failure messages.
- `app/src/main/java/com/clahbot/walls/AutoWallsScanner.kt`, `WallScrollTraceSource.kt`, `diag/DiagModels.kt`: Set `DiagScrollStep.traceComplete` on any terminal `stopReason != null`, prevented `movementObserved` from flipping after rejected or un-dispatched swipes, and surfaced exact rejection reasons in `stopReason`, `rejectionReason`, and the controller UI trace status/toast.
- `app/src/main/java/com/clahbot/service/FloatingMenuService.kt`: Acquired and released `ScanGate` + `device.scanOwnerId` around `startDiagnosticScrollTrace()` while keeping `com.clahbot.diag` free of gesture/tap/ScanGate identifiers (`DiagIsolationTest`).

### Approval State Synchronization, Controller Lifecycle, Inventory Clarity, and Lint Fix
- `app/src/main/java/com/clahbot/walls/WallPanelPresentation.kt`: Added pure-JVM `syncApprovalFlowAfterScan`, `approvalStatusLine`, `compactScanHeadline`, `scanHeadlineSeverity`, and `isHistoryClearLocked`.
- `app/src/main/java/com/clahbot/walls/WallInventory.kt`: Added optional `approvalBlocker` on `WallInventoryRow` / `WallInventoryBuilder.build` so blocked rows render `"target identified — blocked"` with explicit explanation rather than misleading bare `"eligible"`, while ready rows render `"ready for approval"`.
- `app/src/main/java/com/clahbot/walls/AutoWallsScan.kt`: Distinguished `"Buildings & Heroes menu open — no wall rows found in N scanned viewport(s)"` from missing-list frames when `viewports > 0`.
- `app/src/main/java/com/clahbot/service/FloatingMenuService.kt`:
  - Cleared `autoWallsScanJob = null` / `autoWallsRunJob = null` / `diagJob = null` **before** calling `refreshAutoWalls()` in `finally` blocks, unlocking `"Clear scan history"` and clearing `"another scan or upgrade is running"` immediately on completion/failure/cancellation.
  - Guarded async `onPhase` updates against finished/stale sessions.
  - Synced `wallApprovalFlow` via `WallPanelPresentation.syncApprovalFlowAfterScan` and wired `showConfirmDialog` `onCancel` + orphan `AWAITING_USER_APPROVAL` recovery.
- `app/src/main/res/layout/overlay_controller.xml`: Added `android:nestedScrollingEnabled="true"` and `tools:ignore="NestedScrolling"` on `wallDiagScroll` (plus touch parent-disallow interception in `FloatingMenuService`) while keeping `<ScrollView>` required by `OverlayWallsLayoutTest`.

---

## 3. Verification Results (Latest Runs After Final Edit)

- **Physical device check**: `adb devices -l` -> `List of devices attached` (no device connected; on-device run not performed).
- **Full unit tests (`.\gradlew.bat --no-daemon --stacktrace testDebugUnitTest`)**: **PASSED** (`BUILD SUCCESSFUL`).
  - `:app:testDebugUnitTest`: `134` suites, `1473` tests run, `0` failures, `0` errors, `2` pre-existing environment-gated skips in `com.clahbot.data.RealDataMigrationTest` (`sessionsNeverRewriteTheAttacksFile`, `realMacrosLoadWithoutLosingGestures`).
  - `:ocrlab:testDebugUnitTest`: `6` suites, `50` tests run, `0` failures, `0` errors, `0` skipped.
  - `:ocr:testDebugUnitTest`: `NO-SOURCE` (verified through `:app` unit and screenshot fixture suites).
  - Includes new/updated suites:
    - `ScreenshotFixturesTest` (decodes all 9 distinct unmodified `1024×460` JPEGs in `app/src/test/resources/screenshots/`, verifying Fixtures A, A-timer, B, C, `BitmapIconColorSampler`, `BitmapBuilderFaceSampler`, `detectCardDividerYs`, profile conflicts, and per-region fingerprint invalidation)
    - `GestureDispatchReasonTest`
    - `WallPanelPresentationTest`
    - `WallScrollTraceSourceTest`, `WallDiscoveryTest`, `WallCountersTest`, `WallFrameFingerprintTest`, `WallInventoryTest`, `WallApprovalFlowTest`, `WallApprovalGateTest`, `OverlayWallsLayoutTest`, `DiagIsolationTest`, `AutoWallsRuntimeTest`, `AutoWallsScanTest`, `AutoWallsScannerTest`, `BitmapIconColorSamplerTest`, `BuilderFaceSearchTest`, `BuilderDetectionTest`
- **Lint (`.\gradlew.bat --no-daemon :app:lintDebug`)**: **PASSED** (`0` Errors/Fatal issues, `NestedScrolling=0` in `app/build/reports/lint-results-debug.xml`).
- **Builds (`.\gradlew.bat --no-daemon :app:assembleDebug :ocrlab:assembleDebug :ocrlab:assembleDebugAndroidTest`)**: **PASSED** (`BUILD SUCCESSFUL`).
- **Git hygiene (`git -C .worktrees/integration diff --check`)**: **PASSED** (exit code `0`).
