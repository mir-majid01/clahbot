# Round 4.2 — Delivery status report

**Wall-list discovery, scoped permissions, and the one-wall approval**

Worktree: `.worktrees/integration` — branch `integration/ui-scanner-planner`
@ `effe9c2` (descends from `63ad781`). Root worktree and the other worktrees are
untouched. Nothing is committed yet — every change below is uncommitted in the
integration worktree.

This report separates five different claims, because they are not the same thing:

- **Implemented** — the code exists.
- **Connected to production** — the code is on the path the app actually takes.
- **Unit-tested** — a JVM test exercises it.
- **Physically validated** — it was observed on a real Infinix X6876 running Clash.
- **Not yet implemented** — it does not exist, by design or by omission.

---

## 1. Summary

| Area | Implemented | Connected to production | Unit-tested | Physically validated |
|---|---|---|---|---|
| Bounded wall-list discovery (Stage B) | yes | yes (`Run now`) | yes | **no** |
| Profile identity without OCR gate (Stage C) | yes | yes | yes | **no** |
| Scoped, one-shot gesture grants (Stage D) | yes | yes | yes | **no** |
| One-wall approval → single upgrade (Stage D) | yes | yes | yes | **no** |
| Walls-panel footer / diagnostics layout (Stage E) | yes | yes | yes | **no** |
| Honest safety label (Stage E) | yes | yes | yes | **no** |
| Unattended / bulk / Gems / Wall Ring upgrades | **not implemented** | no | no | no |

**Physically validated: nothing.** `adb devices -l` reports no attached device
(the Infinix X6876 repeatedly drops USB). Every claim above is a code claim and a
JVM claim only.

---

## 2. Stage B — wall-list discovery (the scan deadlock)

### 2.1 Root cause fixed

`AutoWallsScanner.scanInternal()` ran `WallListVerifier.verify(...)` on the
post-open entry frame. The *Buildings & Heroes* panel lists traps and buildings
above the wall groups, so the entry frame is not a wall list, the verifier
refused with `WRONG_SCREEN`, `scanList()` was never called, and the list was
never scrolled — zero swipes, zero rows.

`BUILD_MENU_CONFIRMED` is now separated from `WALL_LIST_CONFIRMED`. A positively
identified Build menu earns a **bounded discovery scroll** (at most
`MAX_DISCOVERY_SCROLLS = 6`, stopping after `DISCOVERY_UNCHANGED_SCROLLS = 2`
proven no-movement swipes) instead of an instant refusal.

### 2.2 What is implemented

- `WallScreenScope` / `WALL_NAVIGATION` restrict wall-list proof to the
  right-hand panel (`app/src/main/java/com/clahbot/walls/WallListIdentity.kt`).
- New phases `DISCOVERING_WALL_ROWS` and `WALL_LIST_CONFIRMED` are emitted only
  when discovery actually scrolls or navigates.
- Both known Wall-row forms are handled: a strict `Wall x N` group row and a
  plain `Wall` / `Walls` navigation row. The latter is a **distinct scoped
  grant** (`tapWallEntry` / `WALL_ENTRY_NAVIGATION_REASON` /
  `beginWallEntryNavigation`) that cannot tap a wall row, Upgrade or Confirm.
- A refusal names `WALL_ENTRY_NOT_FOUND` (not `WRONG_SCREEN`), restores the menu
  with `scrollBack(2)`, and reaches `AutoWallsScan.wrongScreen(...)` so the
  reason survives into `scanNote`.
- Discovery scrolling applies to `runNow()` only. The manual `scan()` stays
  strict and read-only: it refuses a non-wall screen without a single swipe.
- Discovery adds **zero** swipes when the entry frame already holds a strict
  `Wall x N` row, so the existing scroll counts (`[2]`, `2`, `3`) and phase
  sequences are unchanged.

### 2.3 CoC_Bot adaptation (selective)

`m24842/CoC_Bot` (MIT) was studied and **only four ideas were adapted**:
scroll-until-found, row-boundary profiling, the resource-colour affordability
check, and confirm-then-verify. Its Python / ADB / emulator coordinate machinery
was **not** ported: the existing Android architecture and `GestureAuthority` stay
the only execution path. The scanner was **extended**, never replaced.

---

## 3. Stage C — profile identity without the OCR gate

### 3.1 What changed

- `WallUpgradeAuthorization` now authorizes on the **internal profile identity**
  (`profile.tag`), not on an OCR-verified player tag.
- `ProfileVerification` survives as an **optional "last tag check" telemetry**:
  it is displayed, it is re-checkable, and it no longer blocks profile use.
- `profileRefusalReason(activeTag)` replaced `sessionRefusalReason(verification)`
  in the repository and the runtime. Only the *selected profile* gates a session.
- The controller chips were reworded: `NONE` → `not checked (optional)`,
  `MISMATCH` → `tag mismatch (check only)`. The planner card shows
  `LAST TAG CHECK (OPTIONAL)` and a `Re-check player tag` button.

### 3.2 What was preserved

Internal profile ids, active selection, sessions, the **original imported JSON**,
expected inventory, upgrade history, event ids and baseline transitions are
untouched. Verification fields are never silently dropped — they are demoted to
telemetry and still shown. Expected inventory is only updated after a **positive
verification**; an unverified attempt stays pending and never increments
progress; event ids keep the flow idempotent.

---

## 4. Stage D — scoped permissions and the one-wall approval

### 4.1 The permission model

`GestureAuthority` remains the **sole production dispatch point**. There is no
second dispatcher anywhere in this round. The permissions are now four separate
scopes, and none of them implies another:

| Permission | Mechanism | Owner / reason |
|---|---|---|
| Build-menu navigation | one-shot `beginScanNavigation` | `AutoWallsDevice` / `scan-open-build-menu` |
| Wall-entry navigation | one-shot `beginWallEntryNavigation` | `AutoWallsDevice` / `scan-open-wall-list` |
| Read-only list scroll | recognised by owner + reason | `AutoWallsDevice` / `scan-scroll*` |
| Wall-row selection | one-shot `beginWallSelection` | `AutoWallsRuntime` / `wall-select-row` |
| Upgrade confirmation | one-shot `beginWallConfirm` | `AutoWallsRuntime` / `wall-confirm-upgrade` |

Selection and confirmation are deliberately **separate** tokens: approving the row
is not approving the spend. Each grant is consumed by its dispatch, is scoped to
one session, and dies on `cancelAll()` / `revokeWallGrants()`.

### 4.2 The production flow (connected)

`FloatingMenuService` gained a distinct **"Approve one wall"** action in the
Walls panel:

1. The user presses the button. The controller reads the persisted
   `autoWallsRepository.loadScan()` and refuses — with a named reason — before
   anything is touched when the scan is missing or stale (> 120 s), the selected
   row is not `IDENTIFIED`, the price is unreadable or zero, the payment is not
   Gold/Elixir, affordability is unknown or false, the builder count is unknown
   or zero, or the active profile does not match the scan's profile.
2. A confirmation dialog names the exact wall (level, count) and its cost.
3. On confirm, a memory-only `WallApproval` token is created (scan id, profile
   tag, grant time, expiry). It dies on **use, cancel, profile change, service
   teardown or expiry**.
4. The dispatch gate is opened **for that run only** and closed in the `finally`
   block; the one-shot grants are revoked with it.
5. `AutoWallsRuntime.runOnce(approved, scan)` runs the upgrade. It re-reads the
   open wall list, **re-locates the approved row by identity** (level, price,
   currency, count) with at most `APPROVED_MAX_SCROLLS = 6` read-only scrolls,
   and refuses if the row cannot be found — it never substitutes a different
   wall.
6. The run stops after **one** wall, verified or not. Repeats are disabled in
   this path even when the automatic run has repeats enabled.

**Scan screen** and **Run now** remain **scan-only**: neither selects a row,
confirms an upgrade, spends Gems or opens the Wall Ring path.

### 4.3 Builder evidence

A wall upgrade needs a free builder, so the approved flow reads the builder
strip from the live wall-list frame (re-read + majority, the same strategy the
scanner uses) and falls back to the **live** builder reading of the scan the
approval came from when the open panel hides the strip. The fallback is
rejected when it is missing, undecided or stale. Imported JSON is never used as
builder evidence.

`BuilderEvidence.authorizesApprovedUpgrade()` deliberately does **not** consult
the global `BuilderValidationGate.realFrameValidationEnabled` flag: that flag
guards the *unattended* run, whose builder reading was never validated against
real screenshots. The approved flow is bound to one row the user saw, and a
wrong builder reading can only cause a refusal — Clash itself refuses an
upgrade without a free builder, so it can never make the bot spend the wrong
resource. `authorizesUpgrade()` (the automatic run) is unchanged: HOME only,
plus the global gate.

### 4.4 Game rules

Grounded against the Clash of Clans wiki (`/wiki/Wall`): a wall upgrade needs
enough resources **and a free Builder**; walls have no upgrade time but occupy
a builder, so builder evidence stays required. Only Gold and Elixir are in
scope for the first production flow; a dark/Gem payment is refused **before**
any tap.

---

## 5. Stage E — the Walls panel

### 5.1 What changed

- The **primary actions are anchored in a footer outside the scroll area**
  (`Open Village Planner`, `Scan screen`, `Run now`). A long scan report can no
  longer push them off the panel or under the game controls.
- **Scan and Run share one row** with the same width, the same height and equal
  weight, so they cannot drift apart.
- The **diagnostics have their own scroll container** (`wallDiagScroll`), so a
  long trace scrolls inside the report card instead of growing the panel.
- The misleading **"Upgrade taps permitted — ON"** label and the standing
  "Allow upgrade taps" switch are **gone**. The card now states the grant
  honestly: `No wall approved` / `One wall approved`, with a `LOCKED` / `1 WALL`
  chip, and the **Approve one wall** button plus the refusal reason.
- The dashboard (`DashboardAutoWalls2`) now says
  `Wall upgrades need your approval` / `ONE WALL PER APPROVAL` instead of
  `Upgrade taps locked` / `allowTapping=false`.
- `Village` opens the **Village Planner**; `Import JSON` is a **separate**
  control (already in place from Round 4.1, pinned by `PlannerNavigationTest`).
- `Macros` stays on one line (`OverlayTabLayoutTest`).
- The **Walls header is minimal**: one 30 dp row (`Auto Walls` + the `OFF`
  chip + the on/off switch) and one status line. Everything else moved into the
  scroll area or the footer.
- The **planner is asynchronous**: `VillageProfileRepository.get(...)` builds the
  repository with `deferInitialLoad = true`, publishes a `loading` state and
  reads the profile file on `Dispatchers.IO`; every mutating operation and the
  plan/reconciliation recompute run inside `withContext(Dispatchers.IO)`.
  Nothing in the planner path blocks the controller's main thread.
- Responsiveness is unchanged and still runtime-driven: the panel width and
  height are computed per orientation and capped against the screen
  (`controllerPanelWidthPx` / `controllerPanelHeightPx`).

### 5.2 The standing switch and `config.allowTapping`

The brief lists exactly four permissions (build-menu navigation, scan scrolling,
wall-row selection, upgrade confirmation) and requires a fresh one-time token
for upgrades. The standing "Allow upgrade taps" switch was a fifth, permanent
permission whose label claimed a live capability it did not have, so it was
removed rather than relabelled. `AutoWallsConfig.allowTapping` remains as the
**machine** gate: `AutoWallsSession.start(allowTapping = true)` opens it for the
approved run only, and the persisted flag stays `false`.

This is **not** a regression for the Village Planner: a persisted scan report
never carries `allowTapping` (it is forced to `false` on save), so
`WallUpgradeAuthorization` was already blocked for the planner path before this
change.

---

## 6. Stage F — verification

All commands were run in `.worktrees/integration`.

| Check | Command | Result |
|---|---|---|
| Focused Stage D suites | `:app:testDebugUnitTest --tests "com.clahbot.gesture.*" --tests "com.clahbot.walls.AutoWallsRuntimeTest" --tests "com.clahbot.walls.AutoWallsMachineTest" --tests "com.clahbot.walls.WallScreenGateTest" --tests "com.clahbot.walls.village.*"` | **BUILD SUCCESSFUL** (`build-r42-stageD-focused2.log`) |
| Full unit suite | `:app:testDebugUnitTest` | **BUILD SUCCESSFUL** — 123 suites, 1331 tests, 0 failures, 0 errors, 2 skipped (`build-r42-fullstageD.log`) |
| Lint | `:app:lintDebug` | **0 errors**, 210 warnings (pre-existing hardcoded-text / small-text classes) |
| Debug APK | `:app:assembleDebug` | **BUILD SUCCESSFUL** → `app/build/outputs/apk/debug/app-debug.apk` (59.9 MB) |
| Whitespace | `git diff --check` | **clean** (only LF→CRLF notices) |
| Physical device | `adb devices -l` | **no devices attached** → NOT TESTED |

### 6.1 New regressions added this round

- `AutoWallsRuntimeTest` — 13 new tests for the approved path: no approval
  refuses and never taps; exactly one wall is upgraded and the run stops; the
  run never repeats even with repeats enabled; a mismatched approval is refused;
  a stale scan is refused; a Gem payment is refused; an unreadable price is
  refused; missing builder evidence is refused; the fresh scan's builder
  reading is accepted as a fallback; a closed wall list is refused; the approved
  wall is re-located by identity after a read-only scroll; an absent approved
  wall is never substituted; tapping-disabled still refuses.
- `GestureAuthorityTest` — 6 new tests: a scan grant never authorises a row tap;
  a navigation grant never authorises a confirm; a selection grant is one-shot
  and cannot be replayed; selection and confirmation grants are separate; a
  grant from another session is refused; `cancelAll()` revokes every wall grant.
- `AllowTappingGateTest` — the allow-tapping gate for the new wall reasons.
- `OverlayWallsLayoutTest` (new file) — 7 tests that parse the real layout XML
  and pin the anchored footer, the aligned Scan/Run row, the independently
  scrolling diagnostics, the absence of the standing switch and of the
  misleading label, the presence of the approval button, and the separate
  Village / Import controls.
- `WallScreenGateTest`, `AutoWallsScannerTest`, `WallListIdentityTest`,
  `ProfileVerificationTest`, `WallUpgradeAuthorizationTest`,
  `VillagePlannerStageDTest` — extended for Stage B/C.

### 6.2 The 44-test list

The Round 4.2 brief's list of 44 named tests is **not present in this
workspace**, so the test names above are not invented from it. Coverage is
mapped **by area** instead: discovery and screen gating, scanner navigation and
restore, profile identity and telemetry, the four scoped grants, the one-wall
runtime path, the persistence and idempotency rules, and the Walls panel
layout. Any test in the brief that has no matching area here is therefore
**not yet implemented**.

---

## 7. Not yet implemented

1. **Physical validation of anything.** No device is attached. The scanner, the
   discovery scroll, the wall-entry navigation, the row tap, the confirm tap
   and the re-scan verification have **never** run against a real Clash screen.
2. **The exact Wall-row form on the real Build menu.** No captured frame of the
   open Build menu exists in `device-r41/`. Both known forms are handled
   (`Wall x N` and plain `Wall` / `Walls`), but which one the device shows is
   unverified.
3. **The builder strip on the open wall-list panel.** Unverified on device; the
   panel may cover the strip. The approved flow therefore falls back to the
   scan's live builder reading, which is a real capture but not a reading of
   the screen at the moment of the tap.
4. **An intermediate "Upgrade" button step.** The flow assumes that tapping the
   wall row opens the confirmation dialog directly, as the existing JVM-proven
   flow does. If the real game shows an intermediate Upgrade button, the
   confirmation validation will **refuse** rather than tap the wrong thing — the
   upgrade would simply not complete.
5. **Unattended, bulk, Gems and Wall Ring upgrades.** Deliberately out of
   scope for the first production flow.
6. **The Village Planner's own upgrade path** remains blocked, as it was before
   this round (a persisted scan never carries `allowTapping`).

---

## 8. Files touched

| File | Change |
|---|---|
| `walls/WallListIdentity.kt` | `WallScreenScope`, `WALL_NAVIGATION`, `WALL_ENTRY_NOT_FOUND` |
| `walls/AutoWallsScanner.kt` | bounded discovery, wall-entry navigation, new phases, honest refusal |
| `walls/WallRunNow.kt` | discovery phases in the run-now flow |
| `walls/AutoWallsRuntime.kt` | `runOnce(approved, scan)`, approved-row location, builder evidence, single-shot stop |
| `walls/AutoWallsMachine.kt` | `onApprovedRow(rows, row)` |
| `walls/AutoWallsDevice.kt` | `tapRow` / `tapConfirm` with scoped grants, public `gestureSessionId` |
| `walls/BuilderEvidence.kt` | `authorizesApprovedUpgrade()` |
| `gesture/GestureAuthority.kt` | the four scoped grants, preflight 4.6, `revokeWallGrants()` |
| `walls/village/WallUpgradeAuthorization.kt` | internal profile identity |
| `walls/village/ProfileVerification.kt` | optional telemetry |
| `walls/village/VillageProfileRepository.kt` | `profileRefusalReason(activeTag)` |
| `walls/village/VillagePlannerRuntime.kt` | optional tag check in the planner card |
| `ui/dashboard/DashboardVillagePlanner.kt` | `LAST TAG CHECK (OPTIONAL)` |
| `ui/dashboard/DashboardAutoWalls2.kt` | honest approval wording |
| `service/FloatingMenuService.kt` | the one-wall approval, the cancel paths, the honest safety card |
| `res/layout/overlay_controller.xml` | anchored footer, scrolling diagnostics, approval button, no standing switch |
| `test/java/com/clahbot/ui/OverlayWallsLayoutTest.kt` | **new** — parses the real layout and pins the Stage E layout contract |
