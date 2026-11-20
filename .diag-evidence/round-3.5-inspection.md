# Round 3.5 — Pre-implementation architecture inspection (read-only)

Date: 2026-11-18. Branch `round2-scan-only`, all work uncommitted. This report precedes any
Round 3.5 code changes, per the brief ("report any important architectural conflicts before
changing them"). Nothing in the tree was modified during this inspection.

## 1. Component map (what exists today)

### Auto Walls pipeline (`app/src/main/java/com/clahbot/walls/`)
| File | Role | Key facts |
|---|---|---|
| `AutoWallsMachine.kt` | Pure execution state machine | 17 states (`DISABLED…MANUAL_INTERVENTION_REQUIRED`); `allowTapping=false` default; stops to `SAFETY_BLOCKED` on any tap action when off |
| `AutoWallsRuntime.kt` | Drives machine against `WallDevice` | Builder evidence captured only on automatic runs at HOME (`:229–243`); manual run branch skips observation (`:220–225`) → taps structurally unreachable from "Run now" |
| `AutoWallsDevice.kt` | Real device: capture, OCR enrich, tap, scroll | Tap → `GameInput.tapBox` → GestureAuthority (WALL_UPGRADE/EXCLUSIVE). One fallback: `dispatchScanSwipe` `:399–406` calls `ClahAccessibilityService.swipeOnScreen` when `gestureAuthority == null` (direct `dispatchGesture`) |
| `AutoWallsScanner.kt` | Read-only scan loop | `ScanGate.begin(scanId)` failure at `:60–67` logs "gate unavailable" and **proceeds un-gated**; scan id (`AtomicLong`) not persisted into the report; Stage A phase tracking retained |
| `AutoWallsScan.kt` | `AutoWalsScanReport` shape + analysis | report has `at: Long` but no scan id |
| `AutoWalsPersistence.kt` | `AutoWallsRepository` + `AutoWallsSession` | 5 Gson JSON files (`auto_walls_{config,run,history,trigger,scan}.json`), schemaVersion envelope, temp+rename, corrupt quarantine, max-200 history. Established local-persistence pattern |
| `AutoWallsDryRun.kt` | Display-only "would upgrade?" decision | checks builderFree FIRST, then price/balance/reserve; pure |
| `WallSelection.kt` | Eligibility + 5 ranking strategies | only `IDENTIFIED` rows above confidence floor |
| `WallMenu.kt` | Header detection (tolerant OCR) + viewport merge + list signature | header via top-30% band, split-match `building(s)/hero(es)` variants + `Wall x N` fallback anchor; merge identity = title+level+count+price+currency, never position |
| `WallDiscovery.kt` | Visual row clustering, level/price/currency regions | `IDENTIFIED/PARTIAL/UNCERTAIN`; strict `Wall x N` regex (duplicated in WallMenu by design) |
| `WallCounters.kt` | Live resource balance strip reader | 2-of-3 agreement, stale flags, plausibility window |
| `BuilderDetection.kt` / `BuilderEvidence.kt` | Builder availability reading + certified evidence | `MIN_CONFIDENCE_TO_AUTHORIZE=0.70`; `BuilderValidationGate.realFrameValidationEnabled=false` and **nothing in main sources ever sets it true** |
| `UpgradeConfirmation.kt` / `UpgradeVerification.kt` | Confirm-dialog validation / post-upgrade proof | verification matches by level+currency count deltas, never position |
| `AutoWalsTrigger.kt` | Attack-count / resource-threshold trigger | pure; counters persisted |

### Screen / gesture infrastructure
| File | Role | Key facts |
|---|---|---|
| `game/GameScreenEngine.kt` | Screen classification | HOME via `battle` bottom-left + `build` bottom-right OCR (fractions, L113–116); UPGRADE_PANEL via `buildingsheroes`/`upgrademore`/`selectrow`/`wallx…` score ≥0.50; `dialogPopupKind` with `menuAnchored` offer/deal suppression; blob detectors (red X, green confirm, scrim, blue Wall Ring); forbidden captions incl. `wallring` |
| `game/WallScreenPhase.kt` + `walls/WallScreenPhases.kt` | Stage A classifier (to retain) | rule order documented; anchored set = {BUILDINGS_HEROES_MENU, WALL_LIST_VISIBLE, WALL_LIST_EMPTY} |
| `game/GameInput.kt` | All taps/swipes as GestureCommands | `tapBox` always stamps WALL_UPGRADE + EXCLUSIVE ownership; maps frame→screen via window bounds (`:135–143`) |
| `gesture/GestureAuthority.kt` | Single dispatch authority (singleton) | preflight: cancellation → expiry (2s) → frame-hash → **allowWallTapping (default false)** → exclusive ownership → ScanGate → gateHeld/paused (dead) → Clash-screen → forbidden regions. Wall txn = persistent exclusive ownership |
| `gesture/ScanGate.kt` | Scan exclusivity mutex | only `begin/end/isActive/ownedBy` — **no fail()** |
| `execution/MacroPlayer.kt` | Macro playback | wall macros: per-gesture txn + fresh observation + authority. Attack macros: **direct `service.dispatchGesture`** (`:457–513`), ScanGate check only (`:453`) |
| `service/ClahAccessibilityService.kt` | Screenshot backend + dispatch | window screenshot (API 34+) preferred; display fallback masks overlay; `swipeOnScreen` `:369–442` = deliberate direct-dispatch path |
| `service/FloatingMenuService.kt` | Overlay controller | Auto Walls panel (`:993–1061`): enabled switch, currency, two-step allowTapping confirm, Scan, Run, Diag; `startAutoWallsRun` parks playback, runs `AutoWallsSession.start(allowTapping)` + runtime `run(manual=true)` |
| `ui/dashboard/DashboardAutoWalls2.kt` | Dashboard Auto Walls card | "SCAN ONLY" lab; constructs its own scanner instance; loads config once and never observes overlay changes |

### OCR stack (`:ocr` module, namespace `com.clahbot.ocr`)
- Full-page OCR: **ML Kit** (`text-recognition:16.0.0`). Number crops: consensus of **Tesseract 4.9**, **RapidOCR PP-OCRv4 (ONNX)**, digit-template engine via `RowCropReader`.
- Visual primitives: `BitmapIconColorSampler` (gold/elixir/dark by HSV histogram), `BuilderFaceMatcher/Search` (12×12 NCC template match, decisive = score≥0.62 + margin≥0.12), `NumberParser`, `BalanceMath`.
- OCR module deps: ML Kit + Tesseract + ONNX Runtime (native, arm64-only APK filter).

### Data layer / persistence pattern (to reuse for profiles)
`MacroRepository`/`SessionRepository`/`AttackRepository`/`AutoWallsRepository`: Gson + JSON file in
`context.filesDir`, Mutex + Dispatchers.IO, temp-write + atomic rename, `.corrupt-<ts>` quarantine,
schemaVersion envelope, StateFlow publication. Gson 2.10.1 is the only JSON library. JUnit4 +
Robolectric 4.14.1 tests; no truth/mockk.

### Manifest / permissions
`FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE`, `SYSTEM_ALERT_WINDOW`, `POST_NOTIFICATIONS`,
`VIBRATE`, `INTERNET`, `REQUEST_INSTALL_PACKAGES`. **No storage permissions** — village-JSON file
import must use the SAF `OpenDocument` precedent (MainActivity `:391–420`, `:459–479`).

## 2. Building-ID verification (`data:1000010`)

No game-data files exist in the repository (no assets dir; grep for `1000010`/buildingId across
*.kt: zero matches). Web search was unavailable (HTTP 402). Verification therefore rests on live
project evidence cross-checks:

1. TH13 export `#QP2YG0JRJ`: `data:1000001 lvl:13 weapon:1` → Town Hall 13 with weapon slot;
   TH17 `#LGU09RPC9`: `data:1000001 lvl:17 weapon:1` → Town Hall 17. Consistent.
2. TH13 export walls: `data:1000010 lvl:13 cnt:298` + `lvl:14 cnt:2` → total **300**.
3. Live recording (2026-11-18 10:54, same account): Buildings & Heroes list shows exactly one wall
   row, **"Wall x 300"**, cost **2 000 000** (elixir), while a Level-13 wall is selected on the map —
   the live list count matches the JSON `buildings` `data:1000010` total exactly.
4. During the recording the user upgraded 2 level-13 walls for 4 000 000 elixir (2M each; balance
   5 223 304 → 1 223 304) — cost per piece matches the row's displayed cost.

Conclusion: `data:1000010` inside `buildings` = **home-village wall** (verified by cross-check).
`data:1000033` inside `buildings2` (cnt 56/73/9/2 ≈140 TH13; 150+30=180 TH17) is hypothesized as
**builder-base wall** — NOT mapped; the parser must treat `buildings2` as a separate section and
never mix it into home-village wall inventory. All other IDs (1000002…1000097) stay **unmapped**;
the parser must not assign building types to unmapped IDs. Mapping is pinned in code as
`WALL_BUILDING_IDS = {1000010}` with parser version + this evidence trail documented in code and
tests. If the user later supplies an official game-data dump, the table can be extended without
changing parser logic.

## 3. Live-screen evidence from the recording (2400×1080, frames extracted at 1 fps)

- Build button: yellow, hammer icon + "Build" text, real coords ≈ **x 2020–2295, y 860–1070**;
  builder badge "5/5" and apprentice badge "1/2" directly above (y≈780–850). Engine's existing
  HOME detection (`build` OCR bottom-right, fraction >0.70/>0.72) matches this position.
- B&H panel: right side ≈ x 1690–2400, list below header y≈90–905, row pitch ≈133 px, tab strip
  (5/5, 1/2, anvil, lock) below the list; header has filter button + red X.
- Wall row: title "Wall x 300" (aggregated across levels!), cost + resource icon, small level
  badge on the icon appears to read "14" — badge semantics (current vs target level) unresolved;
  the single row aggregates 298×lvl13 + 2×lvl14. **Live row counts will not match per-level JSON
  counts one-to-one; reconciliation must tolerate aggregation.**
- A mixed selection showed two Upgrade buttons with different costs (3 000 000 gold / 2 000 000
  elixir) — cost depends on the specific selected wall piece level, not just the row.
- Menu order in this viewport: Crafting Stations → Wall → Grand Warden → Elixir Collector → mines
  → traps; scrolling reveals Wizard Tower/Mortar/Archer Tower/Cannon — many non-wall rows between
  wall entries; wall rows are not guaranteed adjacent to the top or bottom.

## 4. Architectural conflicts (must be addressed before/while building Round 3.5)

### C1 — ScanGate.begin failure does NOT stop the scan (violates the brief)
`AutoWallsScanner.kt:60–67`: on failure logs "scan gate unavailable: another scan holds the
screen" and proceeds un-gated, still assigning `device.scanOwnerId = scanId`; `ScanGate.end` only
runs `if (gated)` (`:131`); `scanOwnerId=0` reset is unconditional. Two concurrent scans could
scroll the list simultaneously (today only the single `autoWallsScanJob` field in
FloatingMenuService prevents it).
**Proposed**: fail-closed — a failed `begin` aborts the scan and the report is published as
`refused("scan gate unavailable")`, mirroring `AutoWalsScan.refused`. + regression test.

### C2 — Recovery taps permanently claim the wall-transaction slot (near-deadlock)
`RecoveryWatchdog.kt:51–58` creates a **fresh `GameInput` per access** with
`sessionId = System.currentTimeMillis()`; `GameInput.tapBox` stamps EXCLUSIVE ownership, which
preflight (`GestureAuthority.kt:286–290`) promotes to the persistent wall txn; nothing ever calls
`endWallTxn` for recovery (`dispatchGlobalBack` clears only `exclusiveOwner`, `:503–505`).
After one recovery tap, all EXCLUSIVE commands from other sessions (including the next recovery
tap and `AutoWallsDevice.startWallTxn`) are refused "screen owned by wall transaction" until the
user presses Stop (`cancelAll`).
**Proposed**: recovery uses one stable sessionId; authority gains `endWallTxn(sessionId)`;
RecoveryAgent releases after each recovery gesture. + regression test.

### C3 — Recovery taps are silently gated by the wall-tap gate
Recovery taps dispatch via `GameInput.tapBox` (WALL_UPGRADE priority) →
`isWallPipeline(priority==WALL_UPGRADE)=true` → **blocked whenever `allowWallTapping=false`
(the default)** — i.e. with default settings, RecoveryWatchdog cannot dispatch recovery taps at
all, while attack-macro strokes (direct path, MacroPlayer `:457–513`) are unaffected. Behavioral
asymmetry; needs a decision (see Questions Q1).

### C4 — Direct-dispatch paths outside GestureAuthority
1. Attack macros: `MacroPlayer.kt:457–513` calls `service.dispatchGesture` directly (documented,
   logged `route=direct`); protected only by the ScanGate check + ResultCaptureGate; the
   authority's expiry/frame-hash/forbidden-region/ownership checks do not apply.
2. Scan-swipe fallback: `AutoWallsDevice.kt:399–406` → `ClahAccessibilityService.swipeOnScreen`
   (direct `dispatchGesture`, `ClahAccessibilityService.kt:425`) whenever the injected authority
   is null. Production wiring normally passes the shared authority, but `sharedGestureAuthority`
   is a nullable var assigned in `onCreate` (`:169,333`) — construction order decides.
**Proposed**: (a) make the AutoWallsDevice fallback impossible (authority required at
construction); (b) attack-macro path — needs decision (Q2).

### C5 — Duplicate Buildings & Heroes classification
`GameScreenEngine.upgradePanelState` (full-frame normalized text, score ≥0.50) vs
`WallMenu.inspect` (top-30% band, split-line OCR-tolerant match + `Wall x N` fallback) can
disagree on the same frame. Round 3.5 menu navigation must define one source of truth.
**Proposed**: keep both but add an explicit cross-check diagnostic + a single decision function
for "menu considered open" used by navigation; WallMenu remains the row/header source for
scanning (it is strictly more tolerant and matches the device's OCR evidence, including the
recorded "Buildigs HeROes" header miss).

### C6 — Two sources of truth for `allowTapping`
`StoredConfig.toConfig()` restores the persisted value ("user preference") while
`AutoWallsSession.start(allowTapping)` overwrites it ("never restored from disk") — net effect
works only because the controller reads disk and passes it back. A caller passing `false`
silently discards a persisted `true`.
**Proposed**: persistence layer stops claiming to restore it; single source = session parameter
(documented); config file keeps the field for UI display only. NOTE: Round 3.5 keeps the upgrade
execution gate **disabled-by-default with no settings path to enable it** — this flag's persisted
`true` must no longer be able to enable tapping once the new gate lands (see §6).

### C7 — Wall-macro validation compares coordinate spaces
`MacroPlayer.kt:536–545` scales recorded fractions by screen size (service window), while
`observation.forbidden` boxes are in captured-frame pixels (`GameState.kt:49–50`); on windowed
captures (API 34+) these differ, so the forbidden-overlap check (`:421`) compares mismatched
boxes. Also wall-macro swipes are replayed as taps (`:433–434` builds `Tap` unconditionally).
**Proposed**: map targetBox via `GameInput.toScreen`-equivalent frame mapping; support Swipe kind
for wall macros.

### C8 — Session identity is fragmented; scan reports carry no scan id
Three identity systems (scan id AtomicLong → device.scanOwnerId → GestureCommand.sessionId;
wall txn sessionId; builder provenance timestamp). `AutoWallsScanReport` has only `at: Long` — a
persisted report cannot be tied to the scan that produced it, so an older scan can overwrite a
newer one's report in `auto_walls_scan.json` with nothing detectable.
**Proposed**: add `scanId` (+ session/profile context) to the report and the stored file; Round
3.5 sessions get a unique id that all state updates are tied to.

### C9 — Dashboard and overlay are two disconnected UIs over one store
`DashboardAutoWalls2` loads config once (`remember{}`, never observes), renders its own report
wording, constructs its own scanner; the overlay has a second, richer panel. Same repository but
no shared state observation; duplicated balance/report formatting (`balancesText` vs
`balanceLine`). The brief requires one shared Village Planner + consistent UI state.
**Proposed**: single `WallsUiState` StateFlow from the repository layer consumed by both
surfaces; one report formatter.

### C10 — Manual "Run now" path structurally can never tap
`AutoWallsRuntime.kt:220–225` (manual branch) never observes a frame → `lastBuilderEvidence`
stays null → `TapRow` always refuses. Combined with `BuilderValidationGate=false` (never enabled
in main sources), production taps are unreachable today — which is *correct* for the Round 3.5
dry-run phase, but the machine/manual-path contradiction must be resolved when the execution
gate is reviewed: per the brief, builder availability becomes **manual user confirmation**, so
the automatic builder-evidence authorization will be replaced by a manual gate, not repaired
toward automation.

### C11 — Dead/vestigial code (no action required for 3.5, listed for the record)
`ui/SettingsV2.kt` (referenced nowhere); `AutoWallsState.EVALUATING_CONDITIONS/OPENING_UPGRADE_LIST/
PAUSED/MANUAL_INTERVENTION_REQUIRED` never entered; `GestureAuthority.setGateHeld/setPaused`
never called; `WallMenu.EMPTY_VIEWPORT_WARNING` diagnostic-only; stray `STATE_IDENTIFIED=""`
(`AutoWallsScanner.kt:589`); MacroRepository `KIND_WALL` macro association survives from the
legacy phase without UI.

### C12 — Known accepted defects carried from Stage A (unchanged, tracked in round-3.4-stage-a.md §6)
Offer-popup-over-open-menu suppression; POPUP↔UPGRADE_PANEL flap risk; keyword-only gem/season
rules; weak `menuAnchored` predicate; device-evidence header OCR-variant miss ("Buildigs HeROes").

## 5. Open questions resolvable only on-device (needed before execution-gate review)
1. Wall-row badge semantics (current vs target level) and whether "Wall x N" aggregates multiple
   JSON levels (evidence above says yes for 298+2).
2. Same-row gold-vs-elixir cost difference observed (3M gold / 2M elixir on one selection).
3. Scroll behavior of the real list panel (safe swipe area within x 1690–2400, y 90–905) versus
   the current constants (`SCROLL_X_FRACTION 0.78, SCROLL_FROM 0.68, SCROLL_TO 0.38`) — the
   fractions map to x=1872, y 734/410 which is inside the panel; needs live confirmation.
4. Player-tag visibility on the in-game profile screen for OCR verification.

## 5.5 User decisions (2026-11-18)

- **C3**: Recovery taps are exempt from the `allowWallTapping` gate (all other preflight checks
  still apply). The C2 stuck-ownership bug is fixed regardless.
- **C4**: Attack-macro strokes are routed through GestureAuthority with a new non-wall priority.
  Preflight for that priority must NOT apply the wall-tap gate, must NOT apply the
  forbidden-region check (legitimate attack macros tap captions like "End Battle" which are
  forbidden boxes), but MUST keep the ScanGate refusal and the Clash-screen requirement.

## 6. Round 3.5 implementation plan (proposed)

**Stage R3.5-A — Foundation (pure, testable, no device behavior change)**
1. `com.clahbot.walls.village`: `VillageExportParser` (Gson; strict validation with precise
   reasons; optional-field tolerance: `weapon, gear_up, timer, extra, cnt, types/modules,
   helper_cooldown`; sections: tag, timestamp, helpers, buildings, buildings2, traps, decos,
   obstacles, units, heroes, spells, pets, equipment, siege_machines, house_parts, skins,
   sceneries, emotes, boosts). Normalized `VillageInventory`; `WallInventory` from `buildings`
   via pinned `WALL_BUILDING_IDS={1000010}`; `PARSER_VERSION`; originals never mutated.
2. TH13/TH17 exports saved verbatim as test fixtures (`app/src/test/resources/village/`) +
   malformed/missing-field/unsupported fixture cases.
3. `VillageProfileRepository` (`village_profiles.json`, schemaVersion envelope, same atomic
   write/quarantine pattern): profiles keyed by tag; original JSON + normalized inventory +
   import timestamp + parser version + TH info + summary; per-profile priority order + upgrade
   history; failed import never destroys a valid profile.
4. `ProfileSession` model: active tag, verification state {UNVERIFIED, VERIFIED_OCR,
   VERIFIED_MANUAL, MISMATCH}; verification per-session; `PlayerTagReader` (independent OCR of
   the profile screen, bounded).

**Stage R3.5-B — Conflict repairs C1, C2, C4(a), C6, C7, C8 (+ C5 decision hook)**
- **STATUS: COMPLETE (2026-11-18). All conflicts C1–C8 compiled, tested: 918 tests, 0 failures (891 before + 27 new).**
  - GestureAuthority: RECOVERY priority + tap-gate exemption (C3, every other preflight check still applies); session-scoped `endWallTxn(sessionId)` (C2); ATTACK_MACRO exempt from forbidden-region overlap but still gated by ScanGate + Clash-screen check (C4); `extraTimeoutMs` on GestureCommand; internal `isWallPipeline` + test accessors.
  - GameInput: `tapBox`/`swipe` take an optional priority; new `fromScreen` (inverse of `toScreen`, identity fallback) for the C7 display→frame mapping.
  - RecoveryWatchdog: stable sessionId (`SESSION_SEQ` AtomicLong), RECOVERY-priority taps, `releaseOwnership()` after every gesture in try/finally (C2).
  - MacroPlayer: wall-macro validation boxes mapped display→frame via `fromScreen`, swipes replay as `Kind.Swipe` (`reason=wall-macro-swipe` vs `wall-macro-tap`) (C7); attack path routes through GestureAuthority with ATTACK_MACRO priority + fresh ScreenObservation (C4); `testObservedFrame` test seam (frame + observation pair).
  - AutoWallsScanner: fail-closed ScanGate — refusal → `AutoWallsScan.gateRefused(...)` report persisted, device never touched (C1); report stamped with `scanId` and stored (C8).
  - AutoWallsPersistence: `clearTappingOnProcessStart()` wired into the first repository `get()` of the process (C6 — covers dashboard + floating service; unit test calls the internal method directly; `get()` wiring device-verified).
  - AutoWallsDevice: authority mandatory (no direct-dispatch fallback) (C4a); FloatingMenuService passes `GestureAuthority.shared()` at all 3 sites.
  - C5 decision hook: `WallMenuDecision.decide(observation, WallMenu.State)` — one function for "menu considered open"; WallMenu verdict wins (evidence trail), engine UPGRADE_PANEL verdict opens the menu with the disagreement named in the detail; WallMenu remains the row/header source.
  - New regression suites: `ConflictRepairs35Test` (11 — C2/C3/C4 preflight), `MacroPlayerWallMappingTest` (5, Robolectric — C7 mapping + swipe replay + C4 attack routing incl. forbidden-overlap pass), `WallMenuDecisionTest` (5 — C5), C1/C8 scanner tests (2), C6/C8 persistence tests (3); legacy `MacroPlayerWallSafetyTest` still green after fixing the `Point.equals`-not-mocked issue (component-wise comparison in MacroPlayer).
  - Deviation from the original C6 plan (approved refinement): `toConfig()` round-trips truthfully; the clear happens once per process in the repository's first `get()`, so the same-session two-step switch still works.

**Stage R3.5-C — Reconciliation, priority queue, dry-run**
- **STATUS: JVM-PURE PORTION COMPLETE (2026-11-18); device-dependent items DEFERRED.**
  Full suite after this stage: **976 tests, 98 suites, 0 failures, 0 errors** (2 skipped,
  pre-existing), verified from `app/build/test-results/testDebugUnitTest/*.xml`. Stage B left
  918 tests; this stage adds 58 across 3 new pure suites.
  - `WallReconciliation.kt` — expected inventory (import adjusted by verified upgrades) vs live
    rows, per-level status, aggregation tolerance for the observed `Wall x 300` case, stale-export
    and coverage marking, progress totals (expected / live / verified). `WallInventoryMath` is the
    shared expected-inventory math so reconciliation and the queue cannot disagree.
  - `WallPriorityQueue.kt` — per-profile level queue. Eligibility and ordering delegate to the
    real `WallSelection` comparator (its `matchesCurrency` is now public for exactly this reuse);
    prices/currencies are observed-only and never estimated; plan is bound to `villageTag` +
    `scanId`; user `preferredLevels` override the strategy. No random or first-row selection.
  - `WallUpgradeAuthorization.kt` + `AutoWallsPlannedDryRun` — one authorization for the live path
    and the dry run: profile selection/verification/identity, session tag, scan binding, frame,
    foreground package, safe + expected screen state, screen confidence, priority head, row
    identity + selection, level, priority, cost, resource (gold/elixir only), row confidence,
    live balance (non-stale), threshold, reserve, manual builder confirmation, no Goblin offer.
    Dry run is the same function with no tap; the passing text says "dry run, tap suppressed".
  - New suites: `WallReconciliationTest` (16), `WallPriorityQueueTest` (14),
    `WallUpgradeAuthorizationTest` (28). All use the verbatim TH13/TH17 fixtures; pure JVM.
  - Working-tree APK rebuilt after this stage: **62,707,586 bytes, SHA-256
    `898390A85D197ADF9FD98E0EBC53F5CD78BB4015B068B1514421AFD8A80A2335`**. It is **not installed**:
    the phone dropped off USB during Stage B verification and has not returned. The installed
    build remains the Stage B APK (62,679,903 bytes,
    `A8467691172678A2D0410F4CFF82CFD04C95B4DA562E00DF09CA7A09B314FFAE`). Installation of the
    Stage C build stays pending until the device is available.
  - **Deferred (device-dependent, blocked by Stage R3.5-B physical checks):** Build-button/menu
    navigation, per-row confidences (row/level/cost/resource/button), verified scrolling on real
    panel bounds. These stay untouched until the phone is available and the pending Stage B
    checks are completed.
- Reconciliation of live rows vs expected inventory with aggregation tolerance; stale-JSON
  discrepancy marking; progress data (expected vs live-detected vs verified).
- Priority queue per profile (wall-level order), no random/first-row selection.
- Dry-run decision extends `AutoWallsDryRun` with profile identity + evidence, reusing the same
  reconciliation/authorization logic minus the tap; clear "execution disabled" status.
- Menu navigation: visual Build-button identification + GestureAuthority tap + verified menu
  open (user-initiated single navigation during validation; chained navigation only behind the
  later execution-gate review). Improved row detection (per-row confidences: row/level/cost/
  resource/button) and verified scrolling on the real panel bounds (recorded swipe ledger).

**Stage R3.5-D — UI integration**: dashboard Village Planner (import paste + file picker,
profiles, progress, priority, history) + floating-controller status (profile, verification,
scan state, priority, last refusal), one shared StateFlow repository.
- **STATUS: DASHBOARD/REPOSITORY SAFETY HARDENING COMPLETE (2026-11-19); CONTROLLER WIRING AND PHYSICAL CHECKS DEFERRED.**
  - `VillageProfileRepository` is the one process-wide store for multiple canonicalized profiles, explicit active selection, verbatim JSON, separate progress/history, per-profile priorities, parser warnings, safe deletion, session-only verification and session-only scan/reconciliation/plan/refusal state.
  - `DashboardVillagePlanner.kt` provides paste + SAF import, saved-profile select/delete/clear, stale/incomplete/uncertain labels, imported/expected/live/verified inventory, expandable history, priority reordering, OCR/manual verification, and shared planner status. It contains no upgrade action.
  - The planner reuses `WallReconciliation`, `WallPriorityQueue` and `WallUpgradeAuthorization`; imported JSON is never treated as live evidence, builder availability remains manual, and repository authorization is computed with `buildersConfirmed = false`.
  - Final-review safety fixes are included: impossible verified history remains uncertain and queue/authorization-ineligible; only executed+verified records advance progress; materially future exports are rejected (small clock skew accepted); multiple distinct OCR tags are typed as ambiguous and cannot be manually confirmed; live scans require a current process-session token and fresh positive scan id, with reconciliation bound to profile, scan id and session id.
  - The final adversarial-review corrections are included: scan ids/timestamps are monotonic within one live session and reused ids with changed content are rejected; malformed persisted progress/history is validated and fails closed (no queue/authorization/write path may treat it as consistent); complete persisted history is validated before bounded-history eviction; same-tag re-import preserves malformed history only with an explicit uncertainty warning and marker; and report, selection and session identity travel together in repository-owned `VillageLiveScanEvidence` through authorization. The final adversarial re-review found no remaining Critical, High, or Medium issues.
  - Floating-controller wiring is deliberately left to its owner; `ROUND_3_5_D_CONTROLLER_INTEGRATION.md` gives the exact shared-singleton, presenter, session-bound scan-publication, verification and execution-boundary contract. `FloatingMenuService.kt` and `overlay_controller.xml` were not edited by Round 3.5-D.
  - Final isolated-worktree verification: focused village suites **8 suites / 173 tests / 0 failures / 0 errors / 0 skipped**; full app unit suite **100 suites / 1,039 tests / 0 failures / 0 errors / 2 pre-existing skipped**; `:app:lintDebug` passed with 0 errors and 0 R3.5-D-related findings (185 warnings overall); `:app:assembleDebug` passed. No Gradle or app dependencies were added.
  - Debug APK: `app/build/outputs/apk/debug/app-debug.apk`, 62,406,134 bytes, SHA-256 `8251B9A2861FD9B5DEB8260213291A5FB43AEE41870CA08433B8F3029CDF58F5`. It was **not installed**.
  - At final verification, the SDK `adb devices -l` list was empty; the current APK was not installed and app data was not changed. SAF import, profile-screen OCR, persistence across a real process restart, floating-overlay rendering and live reconciliation remain unverified on this build.

**Stage R3.5-E — Full test suite (incl. regression tests for every known defect), lint,
assembleDebug, APK SHA-256, `adb install -r`, device report with separated verification
sections.**

Execution gate: real upgrade taps stay **disabled by default with no settings path to enable**
during Round 3.5; the existing `allowTapping` machinery remains but the new gate binds it to a
separate review after both devices validate dry-run.

## 4. Stage C adversarial review (completed 2026-11-18)

Report: `.diag-evidence/round-3.5-c-adversarial-review.md`.

Confirmed defects in the Stage C components (no production callers yet):

| id | where | defect |
|----|-------|--------|
| A1 | `WallReconciliation.kt:124-134` | verified history beyond the import creates phantom pieces (`mapOf(14 to 402)` for a 300-wall village); the per-level clamp does not cap `promotedIn` |
| A2 | `WallReconciliation.kt:217-251` | aggregation absorbs a level that has its own live row and overwrites `LIVE_LOWER`/`UNEXPECTED_LEVEL` with `ABSORBED_BY_AGGREGATION` |
| A3 | `WallReconciliation.kt:188-192` | an unreadable count is converted into a fake one-piece count that can read as `MATCH` |
| A4 | `VillageProfileRepository.kt:173-193` | `recordUpgrade` has no idempotency key: one verified event can decrement the inventory twice |
| A5 | `WallUpgradeAuthorization.kt:120-125` | scan binding fails open when either id is 0 (default plans and pre-C8 persisted reports) |
| A6 | `WallUpgradeAuthorization.kt` | reconciliation, scan coverage and `progress.uncertain` are never consulted |
| A7 | `WallUpgradeAuthorization.kt` | no freshness check on the observation; the same report can authorise repeated taps, reserve is not cumulative |
| A8 | `WallDiscovery.kt:289-301` | row identity is a content hash, so two identical rows satisfy "row is the selected row" |
| A9 | `WallUpgradeAuthorization.kt:295-311` | dry-run parity gap: the tap gate is not an input of `authorize` |

Verdict: integrate into the UI only after A1-A5 are corrected; A6-A9 should be closed at
the same time. Two existing test expectations (A1, A3) must be corrected deliberately.
No production code was changed during that review.

## 5. Stage D scrolling investigation and repair (completed 2026-11-18)

Report: `.diag-evidence/round-3.5-d-scrolling-investigation.md`.

The installed APK's scrolling defect had three confirmed causes (mid-traversal abort on
a `GameScreenEngine` UNKNOWN flake; movement and bottom derived from a single OCR text
signature; swipe geometry fixed to screen fractions and never derived from the panel)
plus one diagnostic defect (the generic `reason` masked the real abort note). Repaired
at the source level with a new `WallListTraversal` core, a panel-aware swipe, a
confidence-gated abort, evidence-based bottom detection and a read-only scroll trace in
the diagnostic system. Full suite: 101 suites / 1007 tests / 0 failures. APK built,
SHA-256 `F1BC576D0B4EBDF654BB0573A3CD96932E47AAA1DDD288B72AE463EE7043A570` - **not
installed**, and scrolling is **not yet verified in Clash** (the device is offline).

## 6. Next Update — "Run now" Build-menu → wall-list scan (2026-11-19)

Report: `.diag-evidence/round-3.5-next-update-report.md`.

Stage D's repairs were correct at the source level but did **not** fix the failures the
device showed: a run still aborted mid-traversal on a low-confidence engine reading,
"bottom" rested on one OCR signature, and the swipe began on the builder strip. The
Next Update supersedes Stage D's behaviour rather than patching it:

- `WallRunNow` is an explicit state machine (`HOME`, `OPENING_BUILD_MENU`,
  `BUILD_MENU_STABLE`, `SCANNING_LIST`, `VERIFYING_BOTTOM`, `ANALYSING_WALL_ROWS`,
  `COMPLETE`, `ABORTED`), every transition bounded, every stop carrying a reason.
- Run now taps the Build hammer once through the new one-shot
  `GestureAuthority` **scan-navigation** grant (navigation permission kept separate
  from upgrade permission), then waits for *visual/structural* confirmation; an OCR
  caption miss can never close the menu, and an unknown/popup screen aborts without a
  gesture.
- While a scan runs, `Run now` and `Scan screen` share one slot: both buttons are
  disabled, the phase is shown, and duplicate gestures are refused (C1 `ScanGate.begin`
  failure persists `gateRefused` and touches nothing).
- Menu detection is multi-evidence (`WallMenu.Evidence`), so "OCR title unreadable",
  "menu visually confirmed" and "menu genuinely closed" are now different outcomes.
- Bottom detection needs an unchanged verdict *twice*, with real movement observed and
  captures that prove something; a single unreadable capture is never the bottom and
  `NO_MOVEMENT` alone is never success.
- Builder evidence is folded into the last validated reading (`WallBuilderState`):
  scrolling or an unreadable follow-up never replaces a good count with "uncertain";
  the Apprentice and BOB stay separate from regular builders and from the Goblin
  (whose availability is never inferred from OCR text).
- Affordability (`WallAffordability`) is separate from detection and planner selection;
  an unreadable balance is `null`, never zero and never "affordable".

Verification on this branch: full app unit suite **104 suites / 1052 tests / 0 failures /
0 errors / 2 pre-existing skipped** (focused `com.clahbot.walls.*`: **533 tests, 0
failures**), `:app:lintDebug` **0 errors / 186 warnings**, `:app:assembleDebug` passed.
Debug APK SHA-256 `1EAD0A467C31D530CE4C95088EBC292E31A57D8727902B8ECB0C8ABEE50584AB`.

The APK was **not installed** (`adb devices -l` empty at report time): no action was
taken on the device and app data was not changed, so none of the above is
device-verified. Stage C integration stays blocked on defects A1-A9; the JSON
importer's inventory is still never used as live evidence.
