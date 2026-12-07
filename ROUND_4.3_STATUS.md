# Round 4.3 — Structured results, faster scan, optional modules, accurate approval, builder/priority milestone

Status: **implemented, unit-tested, linted and built in `.worktrees/integration`; NOT validated against a live Clash screen.**
Nothing was committed, reset, cleaned, stashed, rebased or merged. All Round 4.2 uncommitted work was preserved.

## 1. What changed, by stage

### Stage 1 — Structured wall inventory (primary result UI)
- New pure model `app/src/main/java/com/clahbot/walls/WallInventory.kt`:
  - `WallInventoryRow` carries level, quantity, price, currency, readable/verified/eligible,
    1-based planner priority, `maxAffordable`, the exact affordability-unknown reason and the
    exact exclusion reason.
  - Identity key is **level + price + currency + normalised title**. Two levels that cost the
    same are two rows. A row with an unreadable level falls back to its candidate id, so unknown
    rows never merge with each other.
  - `maxAffordable` is only computed from verified balance (not stale) + verified price +
    currency + reserve. Otherwise it is `null` with a reason; `0` is only a real known answer.
- `overlay_controller.xml`: new `wallInventory` container.
- `FloatingMenuService.renderWallInventory` renders the structured rows (max 8, then
  "+N more row(s) in details"); the raw OCR trace stays behind **View details**.
- Reserves are read once per new scan id (`inventoryReserves`), not on every panel refresh.

### Stage 2 — Faster OCR / bottom detection
- New pure `WallFrameFingerprint` (24×14 mean-luminance grid): same-screen detection with a
  per-cell tolerance, a changed-cell budget and a hard single-cell jump guard.
- `AutoWallsDevice.observe()` fingerprints the frame first. When the fingerprint matches the
  previous OCR result, it reuses the lines/observation and skips the full-frame OCR plus the
  upscaled field re-reads. The timing log now distinguishes `capture-reused ... ocrMs=0` from
  `capture-completed ... ocrMs=<real>`.
- `WallDevice.fingerprint()` is a new default-null seam; JVM fakes keep the old deterministic
  timing.
- `AutoWallsScanner.observeAfterScroll` replaces the blind fixed sleep with a bounded poll:
  wait for the screen to differ from the pre-swipe fingerprint (movement started), then until
  two consecutive fingerprints agree (settled), all within the old `SCROLL_SETTLE_MS` budget.
  It logs `waitedMs`, `moved` and `settled`. Only then does it run the single OCR pass.
- Bottom detection still requires proven no-movement; `NO_EVIDENCE` never advances the counter,
  and `BOTTOM_CONFIRMED` still latches and stops further swipes. Movement uses **two
  independent indicators** (positional OCR anchors + panel visual profile). The optional
  scrollbar-thumb indicator was **not** added (see Limitations).

### Stage 3 — Independent optional modules
- `SettingsStore.AppSettings` gains `villagePlannerEnabled`, `screenRulesEnabled`,
  `imageTriggersEnabled`; all default **false**; persisted under
  `module_village_planner` / `module_screen_rules` / `module_image_triggers`.
- Settings UI: "Optional modules" section with three switches.
- Dashboard cards are gated by the same settings.
- Floating controller hides `vpCard` / `btnOpenPlanner` when the planner is off
  (`applyModuleVisibility`, called from `refreshUi` and `refreshAutoWalls`); `openPlannerAction`
  is a guarded no-op with an explicit toast.
- `RecoveryWatchdog`/`RecoveryAgent` gate only user-learned Screen Rules; built-in popup recovery
  stays core and always runs. The check is read every tick, so a live toggle applies without a
  restart.
- Image Triggers gate `onTriggerTick` the same way.
- The existing `settingsStore.settings.collect` ends in `refreshUi()`, so toggles apply live with
  no restart and no stale cached visibility. Turning a module off never deletes saved data.

### Stage 4 — Accurate approval-block explanation
- New pure `WallApprovalGate` is the single pre-run rule set. It returns `ApprovalReadiness`
  with every named check and the **first real failure** as `reason`.
- `FloatingMenuService` renders `readiness.reason` verbatim and enables the button only when
  `readiness.allowed`; the old `approvalRefusal()` guess was removed.
- `AutoWallsRuntime` delegates `sameApprovedWall` and builder availability to the gate, so the
  button and the run cannot drift.
- Fail-closed behaviour is preserved: stale scan, wrong profile, unreadable row, unknown
  affordability, unknown/stale builder, goblin-only or no free regular builder all refuse.

### Stage 5 — Builder model and priority planner
- New pure `BuilderReadiness.kt`: explicit `AVAILABLE / BUSY / UNKNOWN / STALE`.
  - `AVAILABLE` is the only state that authorizes an upgrade.
  - `UNKNOWN` and `STALE` are fail-closed.
  - Goblin Builder, Builder's Apprentice and BOB are carried as named helpers and are never
    added to the regular count (`helpersExcluded()` is for the explanation only).
  - The existing planner-owned `BuilderAvailability` sealed class in `WallBuilderAuthority.kt`
    was left intact; the new enum was renamed to avoid a collision.
- `WallApprovalGate.builderAvailable` / `builderReason` now come from this model.
- `village/WallPriorityQueue.kt` gains `WallAffordability` (verified balance + reserve + price +
  currency) and `WallQueueItem.maxAffordable`. When affordability is supplied, an
  unaffordable or unknown level is queued but **ineligible** with the exact reason
  (`affordability unknown: ...`, `not affordable: ...`). `VillageProfileRepository` passes the
  live scan balances and reserves. Deterministic ordering and `preferredLevels` (Custom) are
  unchanged.

### Stage 6 — Validation honesty
- No claim of physical validation. Upgrade taps were not exercised against a live screen.
- Nothing in this round enables unattended, bulk or Gem upgrading.

## 2. Files

Created:
- `app/src/main/java/com/clahbot/walls/WallInventory.kt`
- `app/src/main/java/com/clahbot/walls/WallApprovalGate.kt`
- `app/src/main/java/com/clahbot/walls/WallFrameFingerprint.kt`
- `app/src/main/java/com/clahbot/walls/BuilderReadiness.kt`
- `app/src/test/java/com/clahbot/walls/WallInventoryTest.kt`
- `app/src/test/java/com/clahbot/walls/WallApprovalGateTest.kt`
- `app/src/test/java/com/clahbot/walls/WallFrameFingerprintTest.kt`
- `app/src/test/java/com/clahbot/walls/BuilderReadinessTest.kt`
- `app/src/test/java/com/clahbot/walls/village/WallPriorityAffordabilityTest.kt`
- `ROUND_4.3_DIAGNOSIS.md` (Stage 0), `ROUND_4.3_STATUS.md` (this report)

Modified (Round 4.3 additions; Round 4.2 edits remain in the same working tree):
- `data/SettingsStore.kt`, `ui/SettingsV2.kt`, `ui/MainActivity.kt`
- `recovery/RecoveryWatchdog.kt`
- `service/FloatingMenuService.kt`
- `walls/AutoWallsDevice.kt`, `walls/AutoWallsRuntime.kt`, `walls/AutoWallsScanner.kt`
- `walls/village/WallPriorityQueue.kt`, `walls/village/VillageProfileRepository.kt`
- `res/layout/overlay_controller.xml`
- `test/java/com/clahbot/data/SettingsStoreTest.kt`
- `test/java/com/clahbot/walls/village/VillageLedgerIntegrityTest.kt` (fixture now includes the
  balances the scan fixture always implied; the re-acquisition assertion is unchanged)

## 3. Verification (this working tree)

- `:app:testDebugUnitTest` — **BUILD SUCCESSFUL**
  - 128 suites, **1381 tests, 0 failures, 0 errors, 2 skipped** (the two pre-existing skips).
  - Focused new suites also pass on their own: inventory, fingerprint, approval gate, builder
    readiness, priority affordability, SettingsStore module toggles.
- `:app:lintDebug` — **BUILD SUCCESSFUL**, **0 errors, 210 warnings** (same warning count as
  Round 4.2).
- `:app:assembleDebug` — **BUILD SUCCESSFUL** → `app/build/outputs/apk/debug/app-debug.apk`,
  62,787,689 bytes (~59.9 MiB).
- `git diff --check` — exit 0 (only the repository's usual LF→CRLF notices).
- Gradle tasks were run one at a time.

## 4. Limitations / not validated

- **Physical validation was not performed.** No live Clash screen was scanned or upgraded in
  this round. The 1381 JVM tests prove the rules and pure models, not the device OCR, the
  settle poll timing, the frame fingerprint on real frames, or the panel/approval UI on a phone.
- The scrollbar-thumb-at-end indicator was **not** implemented. Bottom detection still uses two
  independent indicators (anchors + visual profile); `NO_EVIDENCE` still proves nothing and the
  bottom latch is unchanged. Adding a third pixel indicator without device frames would be an
  unvalidated guess, which this round explicitly avoids.
- The OCR-reuse saving is only observed through the new timing log (`ocrMs`, `reused`,
  `waitedMs`, `moved`, `settled`). No before/after device measurement is claimed.
- The inventory affordability line depends on the trigger-file reserves. They are cached per
  scan id; editing reserves in the dashboard is reflected on the next scan, not mid-panel.
- `AutoWallsRepository.loadConfig()` still reads its small file on the controller refresh path
  (pre-existing behaviour). The new inventory reserve read is cached per scan to avoid adding a
  second read on every refresh, but the broader main-thread read was not refactored in this
  round.

## 5. Safety state

- `GestureAuthority` remains the only gesture-dispatch point. No direct `dispatchGesture()`,
  ADB, pyminitouch, extra AccessibilityService, parallel queue or alternative dispatcher was
  added.
- No unattended, bulk or Gem upgrading was added or enabled.
- One wall per approval is unchanged; an uncertain result is not retried; the run stops at any
  intermediate panel; fail-closed rules are preserved.
- User data and immutable imported JSON were not modified by this round.
- No cloud, paid API or key was introduced.
- The approval button can only be enabled by `WallApprovalGate`, and its reason is the gate's
  first real failure.
- Physical device validation and any ToS/account-safety claim remain **outstanding**.
