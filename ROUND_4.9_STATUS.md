# AutoClash — Round 4.9 Verification & Status Report

**Status**: **Implemented, linted, unit-tested, and APK-built in `.worktrees/integration`; physical validation BLOCKED (target device disconnected).**  
**Diagnosis companion**: [ROUND_4.9_DIAGNOSIS.md](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/ROUND_4.9_DIAGNOSIS.md)  
Nothing was committed, reset, cleaned, stashed, rebased, or merged. Root checkout `C:\Users\HP\Desktop\clahBOT` (`round3.5-next-update`) was not modified.

---

## 1. Changes Implemented (Round 4.9)

Within `C:\Users\HP\Desktop\clahBOT\.worktrees\integration` (`integration/ui-scanner-planner`), Round 4.9 modified **7 production files** and **6 test files**, plus created `ROUND_4.9_DIAGNOSIS.md` and `ROUND_4.9_STATUS.md`:

- **Production files (`7`)**:
  - [app/src/main/java/com/clahbot/walls/AutoWallsPersistence.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/walls/AutoWallsPersistence.kt) — persisted and restored `outcome: ScanOutcome` in `StoredScan` (additive under `SCHEMA_VERSION = 1`), with deterministic inference matching `AutoWallsScan.computeOutcome` when loading legacy files without `outcome` so `ROWS_DETECTED` never reverts to `BOTTOM_UNCONFIRMED`.
  - [ocr/src/main/java/com/clahbot/ocr/BuilderFaceSearch.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/ocr/src/main/java/com/clahbot/ocr/BuilderFaceSearch.kt) — added a tightly centered strip-pill search band (`STRIP_PILL_SCALES = [1.35f, 1.55f, 1.80f, 2.10f, 2.40f]`, `STRIP_PILL_DX_FACTOR = 0.35f`, `dy` above `badgeTop` between `-1.80x` and `-0.45x` badge height) before broad `PORTRAIT_SCALES`, covering real `2400x1080` `0/5` and `3/6` pill buttons while keeping `builder-ambiguous` uncertain.
  - [app/src/main/java/com/clahbot/walls/BuilderDetection.kt](file:///C:/Users/HP/Desktop/clahbot/.worktrees/integration/app/src/main/java/com/clahbot/walls/BuilderDetection.kt) — added strip-scoped digit confusion normalization (`O/o -> 0`, `I/l -> 1`, `S/s -> 5`, `B -> 8`, `G -> 6`) strictly within `BOTTOM_REGION`/`RIGHT_REGION`, enforced `MIN_REGULAR_BUILDERS = 2` in `regularSlot` and blocked `total <= 1` helper badges from impersonating Goblin offers in `goblinSlot`, and exposed `hasRegularStripFraction(...)`.
  - [app/src/main/java/com/clahbot/walls/AutoWallsDevice.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/walls/AutoWallsDevice.kt) — triggered the `3x` builder-strip OCR reread whenever `BuilderDetection.hasRegularStripFraction(...)` is false (so `0/1 + 0/1` never skips reading `0/5`), reused valid cached `BUILDER_STRIP` lines on scrolled frames when the strip pixels are unchanged, and tuned `SCROLL_SWIPE_MS` (`750L -> 550L`) and restore `SCROLL_SETTLE_MS` (`500L -> 250L`).
  - [app/src/main/java/com/clahbot/walls/AutoWallsScanner.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/walls/AutoWallsScanner.kt) — removed rapid pre-/post-swipe `device.fingerprint()` burst captures around `observeAfterScroll()` that triggered Android's `1,050 ms` `ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT` cooldown, and tuned `SCROLL_SETTLE_MS` (`800L -> 450L`).
  - [app/src/main/java/com/clahbot/service/FloatingMenuService.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/service/FloatingMenuService.kt) — synchronized `syncApprovalFlowAfterScan` with `autoWallsRepository.loadScan() ?: scanned` and updated the post-scan toast in `launchAutoWallsScan()` to report live gate readiness/blockers (`ready for approval` or `locked: ...`).
  - [app/src/main/java/com/clahbot/ui/dashboard/DashboardAutoWalls2.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/ui/dashboard/DashboardAutoWalls2.kt) — updated `scanSummary()` so `rows == 0` with `viewports > 0` (`VERIFIED_EMPTY` / open non-wall menu) displays honest warning headlines instead of `"Scan failed — wall list not detected"`.

- **Test files (`6`)**:
  - [app/src/test/java/com/clahbot/walls/AutoWallsPersistenceTest.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/test/java/com/clahbot/walls/AutoWallsPersistenceTest.kt) — round-trip tests for all `ScanOutcome` values (including `Wall x 240` L16 / `3/6` free builders passing `WallApprovalGate` in live-only mode) and legacy-file outcome inference.
  - [app/src/test/java/com/clahbot/ocr/BuilderFaceSearchTest.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/test/java/com/clahbot/ocr/BuilderFaceSearchTest.kt) — `2400x1080` strip pill-capsule `0/5` face recognition test.
  - [app/src/test/java/com/clahbot/walls/BuilderDetectionTest.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/test/java/com/clahbot/walls/BuilderDetectionTest.kt) — strip-scoped `O/5` & `0/S` normalization tests, merged `"O/S 0/1"` handling, `hasRegularStripFraction` checks, and `0/1` non-builder exclusion for both regular and goblin slots.
  - [app/src/test/java/com/clahbot/walls/WallApprovalGateTest.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/test/java/com/clahbot/walls/WallApprovalGateTest.kt) — full `AutoWallsRepository` round-trip test for `Wall x 240` L16 (`4,000,000` elixir, `3/6` free, `12` viewports) verifying `WallApprovalPhase.READY_FOR_APPROVAL`.
  - [app/src/test/java/com/clahbot/walls/ScreenshotFixturesTest.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/test/java/com/clahbot/walls/ScreenshotFixturesTest.kt) — verified `fixture_b_wall30` stays `UNCERTAIN` with `goblinBuilderOffer = false` and `hasRegularStripFraction = false` when `0/5` is omitted and only `0/1` helper badges are present.
  - [app/src/test/java/com/clahbot/walls/WallPanelPresentationTest.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/test/java/com/clahbot/walls/WallPanelPresentationTest.kt) — verified `VERIFIED_EMPTY` live scan headline and warning severity.

---

## 2. Automated Verification Results (Post-Final Edit)

Executed cleanly inside `C:\Users\HP\Desktop\clahBOT\.worktrees\integration` (`--no-daemon --console=plain`) after all code and test edits completed:

| Check | Command | Observed Result |
|---|---|---|
| Full `:app` debug unit suite | `.\gradlew.bat :app:clean :ocrlab:clean :app:testDebugUnitTest :ocrlab:test :app:lintDebug :app:assembleDebug --no-daemon --console=plain` | **BUILD SUCCESSFUL** — **1520 tests: 1518 passed, 0 failed, 0 errors, 2 skipped** |
| Full `:ocrlab` debug & release suites | Included in clean Gradle run above | **50 debug passed + 50 release passed (100/100 passed, 0 failed, 0 errors, 0 skipped)** |
| Android Lint | Included in clean Gradle run above | **`lint-results-debug.xml`: `0` errors, `224` warnings** (`224` total issues) |
| Debug APK build | Included in clean Gradle run above | **BUILD SUCCESSFUL** |

### Skipped Tests (Pre-Existing Env-Gated Assumptions)
- `com.clahbot.data.RealDataMigrationTest::sessionsNeverRewriteTheAttacksFile`
- `com.clahbot.data.RealDataMigrationTest::realMacrosLoadWithoutLosingGestures`

---

## 3. Safety & Build Verification

- **Upgrade confirmation lock**: `WallConfirmPolicy.FINAL_CONFIRMATION_ENABLED = false` (`WallConfirmPolicy.kt:40`; `FloatingMenuService.kt:2771` passes `allowFinalConfirmation = WallConfirmPolicy.FINAL_CONFIRMATION_ENABLED`).
- **Gesture boundary**: `GestureAuthority.kt:701` (plus `ClahAccessibilityService.kt:467` accessibility bridge) remains the only `dispatchGesture()` surface in production code.
- **APK artifact**: [app-debug.apk](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/build/outputs/apk/debug/app-debug.apk)
  - `applicationId`: `com.clahbot`, `versionCode`: `40`, `versionName`: `2.12.7`
  - Size: `62,127,333` bytes
  - SHA-256: `95603E23D86C187EB5F9A9F3F6FDFE544E78CA472E0FA2D214DB11C79C25075D`
- **Git hygiene**:
  - `git -C .worktrees\integration diff --check`: exit `0`
  - `C:\Users\HP\Desktop\clahBOT\.worktrees\integration` (`integration/ui-scanner-planner`): preserves all Round 4.2–4.8 work plus Round 4.9 changes; zero commits, resets, cleanups, stashes, rebases, or merges performed.
  - `C:\Users\HP\Desktop\clahBOT` (`round3.5-next-update`): `0` modified tracked files.

---

## 4. Physical Device Status (Unverified on Hardware)

- **ADB check**: `C:\adb\adb.exe devices -l` returned `List of devices attached` (empty) — `Infinix_X6876` (serial `1541831584021235`) is disconnected.
- **Remaining physical-device verification once reconnected** (`adb -s 1541831584021235 install -r app\build\outputs\apk\debug\app-debug.apk`, preserving app data):
  1. **V1 (`3/6` free builders, `Wall x 240` L16, `4,000,000` elixir)**: Confirm completed scan reloads with `ScanOutcome.ROWS_DETECTED` and unlocks `Approve one wall` without any `BOTTOM_UNCONFIRMED, bottom=true` blocker.
  2. **V2 (`0/5` busy builders, `Wall x 30` L17, `5,000,000` elixir)**: Confirm bottom strip reports `Builders: 0/5 free · 5 busy (live screen)` (never `uncertain`) across the scan, post-scan toast states gate lock honestly, and `Approve one wall` stays locked cleanly on `0/5` builders.
  3. **Scan & restore timing**: Confirm eliminating screenshot-interval polling bursts and tuning swipe/settle durations substantially reduces per-viewport scan and upward restore durations without inertia overshoot or missed rows.
  4. **One-wall stop safety**: After approving one eligible wall on `3/6` free builders, confirm the app taps the exact approved wall row, opens Clash's selected-wall action dock, and stops without confirming expenditure (`FINAL_CONFIRMATION_ENABLED = false`).
