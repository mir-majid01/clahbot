# AutoClash — Round 4.8 Verification & Status Report

**Status**: **Implemented, linted, unit-tested, and APK-built in `.worktrees/integration`; physical validation BLOCKED (target device disconnected).**  
**Diagnosis companion**: [ROUND_4.8_DIAGNOSIS.md](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/ROUND_4.8_DIAGNOSIS.md)  
Nothing was committed, reset, cleaned, stashed, rebased, or merged. Root checkout `C:\Users\HP\Desktop\clahBOT` (`round3.5-next-update`) was not modified.

---

## 1. Changes Implemented (Round 4.8)

Within `C:\Users\HP\Desktop\clahBOT\.worktrees\integration` (`integration/ui-scanner-planner`), Round 4.8 modified **10 production files** and **5 test files**, plus created `ROUND_4.8_DIAGNOSIS.md` and `ROUND_4.8_STATUS.md`:

- **Production files (`10`)**:
  - [app/src/main/java/com/clahbot/walls/WallMenu.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/walls/WallMenu.kt) — raised `MAX_VIEWPORTS` (`12 -> 24`) to match `40%` scroll strides.
  - [app/src/main/java/com/clahbot/walls/AutoWallsScanner.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/walls/AutoWallsScanner.kt) — raised `MAX_SCROLL_ATTEMPTS` (`26 -> 36`) and `MAX_DISCOVERY_SCROLLS` (`10 -> 14`); replaced viewport `2+` single-frame counter overwrite (`next.counters(counters)`) with multi-viewport accumulation into `WallCounters.agree(...)`; fixed `readBuilders` recapture termination so `[UNCERTAIN, DECISIVE]` takes its confirming recapture up to `BUILDER_RECAPTURES`; ensured `EVIDENCE_LIVE` readings supersede stale `EVIDENCE_RETAINED` baselines.
  - [ocr/src/main/java/com/clahbot/ocr/BuilderFaceSearch.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/ocr/src/main/java/com/clahbot/ocr/BuilderFaceSearch.kt) — expanded `PORTRAIT_SCALES` with `1.6f, 1.9f, 2.25f, 2.6f` gated by `PORTRAIT_MID_MIN_FACE_SIDE = 70` for `< 3.0f` (`LEGACY_PORTRAIT_MIN_SCALE`), bridging the `1.15f..3.0f` dead zone on `2400x1080` strip badges while preserving `1024x460` and `185x95` ambiguous-slot behavior.
  - [app/src/main/java/com/clahbot/walls/AutoWallsRuntime.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/walls/AutoWallsRuntime.kt) — fixed `readBuilderEvidence` recapture termination identically to `readBuilders`, and raised `APPROVED_MAX_SCROLLS` (`6 -> 12`) and `APPROVED_TOTAL_SCROLLS` (`14 -> 30`).
  - [app/src/main/java/com/clahbot/walls/WallInventory.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/walls/WallInventory.kt) — required `BalanceState.READABLE_AND_VERIFIED` for gold/elixir `maxAffordable` computation so unverified balances report `affordability unknown` cleanly instead of `"can buy N"`.
  - [app/src/main/java/com/clahbot/service/FloatingMenuService.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/service/FloatingMenuService.kt) — replaced broken `→` with ASCII `->`, omitted affordable wall counts when balance is unverified/stale/null, and scoped `wallDiagScroll` parent touch disallowance to `canScrollVertically`.
  - [app/src/main/java/com/clahbot/ui/dashboard/DashboardAutoWalls2.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/ui/dashboard/DashboardAutoWalls2.kt) — aligned `balancesText()` with ASCII `->` and verified-only wall-count rendering.
  - [app/src/main/res/layout/overlay_controller.xml](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/res/layout/overlay_controller.xml) — increased `wallDiagScroll` height (`120dp -> 190dp`).
  - [app/src/main/java/com/clahbot/walls/AutoWallsSafety.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/walls/AutoWallsSafety.kt) and [app/src/main/java/com/clahbot/walls/UpgradeConfirmation.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/main/java/com/clahbot/walls/UpgradeConfirmation.kt) — added explicit guards for `"All builders are BUSY!"` / gem free-builder prompts and multi-wall bulk controls (`Add Wall`, `Remove Wall`, `Upgrade Walls`, `Level L x N`), plus support for Clash's live `Wall (Level L)` selected-wall bottom action dock (`L == expected.level || L == expected.level - 1`, exact expected price + currency button, excluding right-hand `Buildings & Heroes` rows and Wall Ring options).

- **Test files (`5`)**:
  - [app/src/test/java/com/clahbot/walls/AutoWallsScannerTest.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/test/java/com/clahbot/walls/AutoWallsScannerTest.kt) — added 15-viewport completion + cross-viewport balance verification test and `[UNCERTAIN, DECISIVE, DECISIVE]` builder recapture test.
  - [app/src/test/java/com/clahbot/ocr/BuilderFaceSearchTest.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/test/java/com/clahbot/ocr/BuilderFaceSearchTest.kt) — added intermediate `1.6x..2.6x` scale-band regression test (`4.2x` upscaled fixture with padded `badgeHeight = 38`).
  - [app/src/test/java/com/clahbot/walls/WallInventoryTest.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/test/java/com/clahbot/walls/WallInventoryTest.kt) — updated test `report()` helper for `READABLE_AND_VERIFIED` defaults and added regression test ensuring unverified balances never claim `can buy`.
  - [app/src/test/java/com/clahbot/walls/UpgradeConfirmationTest.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/test/java/com/clahbot/walls/UpgradeConfirmationTest.kt) — added tests for `Wall (Level 16)` dock approval matching (`Wall x 30`, badge `17`, `5,000,000` elixir), mismatched level/cost/missing currency, `All builders are BUSY!`, and multi-wall bulk refusal.
  - [app/src/test/java/com/clahbot/walls/AutoWallsRuntimeTest.kt](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/src/test/java/com/clahbot/walls/AutoWallsRuntimeTest.kt) — added end-to-end `runOnce` test exercising `[UNCERTAIN, REGULAR, REGULAR]` builder recovery, `Wall x 30` row tap, and `Wall (Level 16)` dock validation stopping safely at `SAFETY_BLOCKED` with `allowFinalConfirmation = false`.

---

## 2. Automated Verification Results (Post-Final Edit)

Executed inside `C:\Users\HP\Desktop\clahBOT\.worktrees\integration` after all code and test edits completed:

| Check | Command | Observed Result |
|---|---|---|
| Full `:app` debug unit suite | `.\gradlew.bat :app:cleanTestDebugUnitTest :app:testDebugUnitTest` | **BUILD SUCCESSFUL** (exit `0`) — **1514 tests: 1512 passed, 0 failed, 0 errors, 2 skipped** |
| Full `:ocrlab` debug & release suites | `.\gradlew.bat :ocrlab:cleanTest :ocrlab:test` | **BUILD SUCCESSFUL** (exit `0`) — **50 debug passed + 50 release passed (100/100 passed, 0 failed, 0 errors, 0 skipped)** |
| Android Lint | `.\gradlew.bat :app:lintDebug` | **BUILD SUCCESSFUL** (exit `0`) — **`lint-results-debug.xml`: `0` errors, `224` warnings** (`224` total issues) |
| Debug APK build | `.\gradlew.bat :app:assembleDebug` | **BUILD SUCCESSFUL** (exit `0`) |

### Skipped Tests (Pre-Existing Env-Gated Assumptions)
- `com.clahbot.data.RealDataMigrationTest::sessionsNeverRewriteTheAttacksFile`
- `com.clahbot.data.RealDataMigrationTest::realMacrosLoadWithoutLosingGestures`

---

## 3. Safety & Build Verification

- **Upgrade confirmation lock**: `WallConfirmPolicy.FINAL_CONFIRMATION_ENABLED = false` (`FloatingMenuService.kt:2760` passes `allowFinalConfirmation = WallConfirmPolicy.FINAL_CONFIRMATION_ENABLED`).
- **Gesture boundary**: `GestureAuthority.kt:701` (plus `ClahAccessibilityService.kt:467` accessibility bridge) remains the only `dispatchGesture()` surface in production code.
- **APK artifact**: [app-debug.apk](file:///C:/Users/HP/Desktop/clahBOT/.worktrees/integration/app/build/outputs/apk/debug/app-debug.apk)
  - `applicationId`: `com.clahbot`, `versionCode`: `40`, `versionName`: `2.12.7`
  - Size: `63,117,063` bytes
  - SHA-256: `61F8987333E3CEF4835905EAE8D041F6FB0BB8A7745DF433A4802CED71A4D1A2`
- **Git hygiene**:
  - `git -C .worktrees\integration diff --check`: exit `0`
  - `C:\Users\HP\Desktop\clahBOT\.worktrees\integration` (`integration/ui-scanner-planner`): `61` modified tracked files across Rounds 4.2–4.8 plus untracked reports/logs/fixtures; zero commits/resets/stashes/merges performed.
  - `C:\Users\HP\Desktop\clahBOT` (`round3.5-next-update`): `0` modified tracked files.

---

## 4. Physical Device Status (Unverified on Hardware)

- **ADB check**: `C:\adb\adb.exe devices -l` returned `List of devices attached` (empty) before and after build completion (`Infinix_X6876`, serial `1541831584021235` not attached).
- **Still requires physical-device verification once reconnected** (`adb -s 1541831584021235 install -r app\build\outputs\apk\debug\app-debug.apk`, keeping app data):
  1. Full scan through viewport `>= 12` to confirmed list bottom (`Bomb 40,000` / `Crafting Station` / `Town Hall`) without `viewport-cap` failure.
  2. Live HUD balance confirmation across viewports (`READABLE_AND_VERIFIED` for Gold & Elixir, clean ASCII `-> N walls`, no `(unverified)` or `'n` / `null`).
  3. Live bottom-strip builder face recognition (`0/5` vs free builders) on `2400x1080` Clash overlay without `Builders: uncertain`.
  4. Nested `wallDiagScroll` (`190dp`) touch scrolling inside the floating overlay panel.
  5. End-to-end `Approve one wall` test stopping cleanly on the live `Wall (Level 16)` selected-wall action dock with zero Gold/Elixir/Gem/Wall-Ring expenditure (`FINAL_CONFIRMATION_ENABLED = false`).
