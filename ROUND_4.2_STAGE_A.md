# Round 4.2 — Stage A

**Architecture comparison, device root cause, and implementation plan**

Status: **Stage A gate. No production code has been edited for this milestone.**
Worktree: `.worktrees/integration` — branch `integration/ui-scanner-planner` @ `effe9c2`
(descends from `63ad781`). Root worktree and the other worktrees are untouched.

---

## 1. Executive summary

1. **The scan deadlock is a gate ordering bug, not a vision bug.** Round 4.1 put a strict
   `Wall x N` identity check *before* the first swipe. Run now opens the
   *Buildings & Heroes* panel, whose first viewport is the top of the list; the wall
   groups sit lower down. The verifier therefore refuses with `WRONG_SCREEN` on the
   entry frame and `scanList()` is never called, so the list is never scrolled. The
   check that was meant to protect discovery now prevents it.
2. **The upgrade engine exists but is not connected.** `AutoWallsRuntime.run()` implements
   row tap → confirmation read → confirm tap → re-scan verification, but production
   only calls `onAttackCompleted()`. The controller's **Run now** button calls
   `AutoWallsScanner.runNow()`, which is a *scan* — it never selects or upgrades a wall.
   That is why the UI can honestly be described as "scanning only", and why the current
   "Upgrade taps permitted" label is misleading.
3. **The verification gate is in the wrong layer.** `sessionRefusalReason()` refuses
   Auto Walls entry until the player tag is OCR-verified or manually confirmed, and
   `WallUpgradeAuthorization` requires `verification.authorizesSession`. That directly
   conflicts with Part 3. The profile, scan and planner already work from the internal
   profile identity; only the gate and the authorization request need to be decoupled.

The fix is therefore **extend, do not replace**: add a bounded discovery phase to
`AutoWallsScanner`, connect the existing `AutoWallsRuntime` as a single-shot execution
path, replace the OCR gate with the internal profile id, and split the one global
"Allow tapping" switch into scoped, expiring grants at `GestureAuthority`.

---

## 2. What the device actually shows

Evidence available in `device-r41/` (2026-11-24, before this milestone):

| Evidence | What it proves |
|---|---|
| `00-start-small.png` | Profile `#QVR0P2YC0` (TH14, 325 walls) is imported but **NOT ACTIVE**. The app says verification/live reconciliation/priority need an explicitly selected profile. |
| `03-clash-resumed-small.png` | Clash is open on the device; the frame is the Supercell loading screen, not the Build menu. |
| `02-caseA-wrongscreen-small.png`, `04-village-small.png` | Chat screenshots, not game frames. They do not prove the Build-menu layout. |
| Round 4.1 commit `effe9c2` message | Pre-4.1, Run now "scrolled the ordinary Buildings & Heroes menu to its bottom and reported eight viewports with zero wall rows". 4.1's response was to refuse earlier, not to fix discovery. |

**Not available:** a captured frame of the open Build menu, and any current device
(ADB reports no attached devices). The exact position and label form of the Wall row
therefore cannot be re-measured from this workspace. The plan below handles both
known forms (a `Wall x N` group row and a plain `Wall` navigation row) so it does not
depend on that unknown.

---

## 3. Root cause

### 3.1 The hard gate before discovery

`AutoWallsScanner.scanInternal()` (Run now path):

- `AutoWallsScanner.kt:153-215` — when the Build panel is not already open, it taps the
  Build hammer and waits for `WallMenu` to confirm the panel (`BUILD_MENU_STABLE`).
- `AutoWallsScanner.kt:257-317` — **on that same frame**, it calls
  `WallListVerifier.verify(...)`. If `!identity.confirmed`, it emits `ABORTED` with
  `WRONG_SCREEN` and calls `AutoWallsScan.wrongScreen(...)`. `scanList(...)` is only
  reached in the `else` branch at line 315.

`WallListVerifier.verify()` (`WallListIdentity.kt:56-87`) confirms only when at least
one OCR line matches `WallDiscovery.isWallTitleLine()`. That predicate is the strict
regex in `WallDiscovery.kt:450-465`:

```
^wa[l1i]{1,3}x(\d{1,4})$
```

It requires the `x N` count. A plain `Wall` row, a level badge, a price line, or a
suggested-upgrade card cannot satisfy it. So:

```
Build tap → panel confirmed (WallMenu) → strict Wall x N check on entry frame
          → no wall row at the top of the list → WRONG_SCREEN → no swipe
```

The scanner is refusing to discover because it has not yet discovered. This is the
user-visible "stopped / wrong screen" behaviour.

### 3.2 Why the pre-4.1 traversal found nothing

Before 4.1, the same entry frame was accepted as "a list panel" and `scanList()` ran.
The commit records eight viewports with zero wall rows. Two mechanisms can produce
that, and the repair must close both:

- **The swipe did not reach the list.** `WallListTraversal.measurePanel()` derives the
  x-band from the header box; when the header OCR misses, the geometry can fall back
  to screen fractions that miss the right-hand panel. `AutoWallsScanner` already
  distinguishes `NO_MOVEMENT` from "bottom" (`AutoWallsScanner.kt:479-499`), but a
  scan that never moves still ends with an empty report.
- **The wall rows are not on the Build menu at all.** In Clash, tapping the `Wall` row
  opens the wall upgrade screen where the `Wall x N` groups live. If that is the case
  on this device, no amount of Build-menu scrolling can produce a `Wall x N` title,
  and the flow needs an explicit Wall-row tap before the wall-list scan.

`m24842/CoC_Bot` uses the second model: `_scroll_locate_upgrade()` scrolls the
Buildings & Heroes list, taps the wall row, then `_click_upgrade()` taps the Upgrade
button. Its `home_specified_upgrade()` filters candidate rows with `y > y_sug`, i.e.
the wall entry is below the suggested upgrades. Either way, the wall entry is **not
at the top**, and a first-viewport-only check is invalid.

### 3.3 Why Run is not an upgrade

`FloatingMenuService`:

- `btnWallScan` → `startAutoWallsScan()` → `launchAutoWallsScan(runNow = false)` →
  `AutoWallsScanner.scan()`.
- `btnWallRun` → `startAutoWallsRun()` → `launchAutoWallsScan(runNow = true)` →
  `AutoWallsScanner.runNow()`.
- `AutoWallsRuntime` is created only by `ensureAutoWallsRuntime()`, and its only
  production caller is `noteAutoWallsAttack()` → `onAttackCompleted()`
  (`FloatingMenuService.kt:7165-7184`).

So `AutoWallsRuntime.run()` is dead code in production. The machine is real
(`WaitForTrigger → ScanRows/ScrollAndScan → TapRow → ReadConfirmation → TapConfirm →
Verify → Cooldown`), but it assumes the wall list is already open and that a row tap
opens the confirmation dialog directly. It has no Build-menu navigation and no
intermediate Upgrade-button step.

---

## 4. Component map

| Component | Role | Production wiring | Tests | Verdict |
|---|---|---|---|---|
| `GestureAuthority` | Single dispatch point; serialises gestures; scan scroll + one-shot Build navigation + wall transaction ownership | Yes (148 refs / 24 files) | `GestureAuthorityTest`, `AllowTappingGateTest`, `ConflictRepairs35Test` | **Extend** with scoped selection/confirm grants |
| `AutoWallsScanner` | Capture, menu wait, traversal, discovery, report | Yes (`scan`, `runNow`) | `AutoWallsScannerTest`, `AutoWallsScannerTargetTest`, `WallRunNowTest` | **Extend** with discovery phase |
| `WallMenu` | Buildings & Heroes panel detection (header + structural evidence) | Yes | `WallMenuDecisionTest`, `WallMenuScanTest` | Reuse; add explicit "wall list" evidence mode |
| `WallListVerifier` / `WallListIdentity` | Strict `Wall x N` confirmation | Yes, but as an entry gate | `WallListIdentityTest` | **Re-scope**: confirmation after discovery, not before |
| `WallListTraversal` | Movement verdict, panel measurement, swipe arc | Yes | `WallListTraversalTest`, `WallScrollGeometryTest` | Reuse |
| `AutoWallsRuntime` | Upgrade state machine (row → confirm → verify) | **No** (only `onAttackCompleted`) | `AutoWallsRuntimeTest`, `AutoWallsMachineTest` | **Connect** as single-shot path |
| `AutoWallsDevice` | Device seam; scan swipe, Build tap, upgrade tap | Yes (scan/nav) | via scanner/runtime tests | Extend with grant-aware tap reasons |
| `WallUpgradeAuthorization` | Pure precondition table | Yes (planner dry-run via `recomputeRuntimeLocked`) | `WallUpgradeAuthorizationTest` | **Refactor** off OCR verification |
| `ProfileVerification` | OCR tag state + `sessionRefusalReason` | Yes (gate) | `ProfileVerificationTest` | **Demote** to optional diagnostic |
| `VillageProfileRepository` | Profiles, selection, sessions, scan publication, ledger | Yes | 10+ village tests | Extend; keep schema |
| `VillagePlannerRuntime` | Planner runtime state/refusal | Yes | `VillagePlannerStageDTest` | Update refusal source |
| `UpgradeConfirmation` | Validates the confirm dialog | Only via `AutoWallsRuntime` (dead) | `UpgradeConfirmationTest` | Reuse |
| `UpgradeVerification` | Fresh re-scan proof | Only via `AutoWallsRuntime` (dead) | `UpgradeVerificationTest` | Reuse |
| `WallTargetReacquisition` | Re-finds a proven row on a fresh frame | Yes (controller/scan follow) | `WallTargetReacquisitionTest` | Reuse for the single-shot path |
| `PlannerRoutes` | One navigation contract (open/switch/rename/edit/export/delete/import/verify) | Yes | `PlannerRoutesTest`, `PlannerNavigationTest` | Reuse |
| `FloatingMenuService` | Controller, scan/run wiring, status text | Yes | `FloatingMenuServiceRecordingTest` | Extend with approval + one-shot |
| `overlay_controller.xml` | Walls panel layout | Yes | `OverlayTabLayoutTest` | Rework footer/diagnostics |

---

## 5. CoC_Bot comparison (what to adapt, what to reject)

Repository studied: `m24842/CoC_Bot` @ `51b0aa5` (MIT, Copyright 2026 m24842).

| Capability | CoC_Bot | AutoClash today | Decision |
|---|---|---|---|
| Open Build menu | Fraction taps `(0.95,-0.05)`, `(0.77,-0.05)` via ADB/pyminitouch | `BuildButtonLocator` + one-shot `GestureAuthority` navigation tap | **Reject coordinates**; keep AutoClash's located tap |
| Scroll list | `_scroll_to_menu_bottom()` stops when frame diff `< 0.01` | `WallListTraversal` movement verdict (anchors + visual profile) + `ScanGate` | **Reject frame-diff-only**; keep two-signal verdict |
| Find upgrade row | `_scroll_locate_upgrade()` up to 20 swipes; white/green row profile + `gaussian_filter1d` | `WallDiscovery` OCR rows + `WallListVerifier` | **Adapt the idea** (bounded scroll-until-found), not the colour heuristics |
| Affordability | Absence of red `(255,123,114)` | `WallAffordability` + live counters + reserves | **Reject colour-only**; keep numeric checks |
| Tap row / Upgrade / Confirm | Template match, then tap | `AutoWallsRuntime` row tap → dialog read → confirm tap | **Adapt**: add the missing Upgrade-button step if the panel requires it |
| Post-upgrade proof | None | `UpgradeVerification` (group count moved) | **Keep AutoClash's proof**; this is strictly better |
| Builder availability | Not modelled per-tap | `WallBuilderAuthority` / manual confirmation | **Keep**; never infer from JSON |
| Payment choice | Gold/Elixir rows | `WallSelectionConfig` Gold/Elixir/Both | Keep; still no Gems |
| Execution surface | Emulator + ADB + pyminitouch | Accessibility + `GestureAuthority` | **Reject the transport entirely** |

Net: adapt **bounded scroll-until-found**, **row-boundary profiling**, and
**confirm-then-verify ordering**. Do not port ADB, coordinates, template files, or the
Python loop.

---

## 6. Requirement gaps by part

| Part | Requirement | Current state | Gap |
|---|---|---|---|
| 2 | Repair scan/navigation on device | Strict gate before discovery | **Blocking** |
| 3 | No mandatory player-tag OCR/matching | `sessionRefusalReason` + authorization gate | **Blocking** |
| 4 | One controlled single-wall upgrade | Engine implemented, not connected; no Upgrade-button step | **Blocking** |
| 5 | Separate navigation/scroll/selection/confirm permissions; one-time expiring token | Scan scroll + Build nav + exclusive txn exist; selection/confirm share the global switch | **Major** |
| 6A | Walls header minimal | Header is "Auto Walls" + chip + switch | OK |
| 6B | Report/diagnostics independently scrollable | One shared `ScrollView` | **Major** |
| 6C | Primary footer anchored at bottom | Scan/Run sit above status, hint and planner button | **Major** |
| 6D | Scan/Run not overlapping game controls | Fixed 300/440 dp panel, no inset padding | **Major** |
| 6E | Responsive portrait/landscape/narrow/wide | 340×300 landscape, 320×440 portrait, 0.86 cap | Needs verification |
| 6F | "Macros" one line | 4.1 auto-size fix | OK; add layout test |
| 6G | Village opens Planner, import separate | `btnOpenPlanner` → `plannerIntent()`; `vpImportJson` → `import` | OK; add regression test |
| 6H | Planner async | `Dispatchers.IO` + loading state | OK; add regression test |
| 6I | No misleading "Upgrade taps permitted — ON" | Shows "Upgrade taps permitted" + ON whenever `allowTapping` | **Major** |
| 7 | JSON immutable; progress only after verification; event idempotency | `originalJson`, `progress`, `UpgradeSessionSpendLedger`, `recordEvent` | Mostly OK; add pending-attempt tests |
| 8 | 44 regression tests, no weakening | Existing suites are broad | Map and extend |
| 9 | Focused → full → lint → APK → `git diff --check` | — | Pending |
| 10 | Physical device tests | No device attached | **NOT TESTED** |
| 11 | Honest status report | This document | Ongoing |

---

## 7. Implementation plan

### Stage B — Discovery and navigation repair (blocking)

**Goal:** Build menu confirmed → bounded discovery scroll → wall list confirmed →
full traversal, with no duplicate engine.

1. `WallListIdentity.kt`
   - Add `enum class Scope { BUILD_MENU, WALL_LIST }` and
     `verify(lines, scope)`:
     - `BUILD_MENU`: confirmed by a `Wall x N` **or** a plain `Wall` row with a level
       badge/price; also report `navigationRow: Boolean`.
     - `WALL_LIST`: the existing strict `Wall x N` rule.
   - Keep `WRONG_SCREEN` only for the end of discovery (no wall row after the list
     bottom), never for the entry frame.
2. `AutoWallsScanner.kt`
   - Split `BUILD_MENU_STABLE` from `WALL_LIST_CONFIRMED` in `RunNowPhase`.
   - Add `discoverWallRows(first, menu, config): DiscoveryResult`:
     - Starts from the confirmed Build-menu frame.
     - Up to `DISCOVERY_MAX_SWIPES` (proposed 6) using the existing
       `device.scroll(panel)`; after each swipe, `WallMenu.inspect` +
       `WallListIdentity.verify(scope = BUILD_MENU)`.
     - Stops on the first wall row; if a plain `Wall` navigation row is found, tap it
       with a dedicated **selection grant** (Stage D) and re-confirm with
       `scope = WALL_LIST`.
     - Stops honestly when two independent signals prove the list bottom and no wall
       row was ever read → `WRONG_SCREEN` with the sample titles.
     - Records every viewport frame, so no frame is re-captured and coverage is
       complete from the top.
   - `scanList(...)` gains `initialViewports: List<WallFrame>` and merges them before
     continuing downward. `viewports`, `movementObserved`, and `bottomReached` are
     seeded from discovery, so the report is truthful.
   - Do not reset or re-open the menu between discovery and traversal.
3. `WallRunNow.kt`
   - Add `RunNowPhase.DISCOVERING_WALL_ROWS` and `WALL_LIST_CONFIRMED` labels.
   - Entry decision stays as-is; only the post-open phase changes.
4. Tests (RED first):
   - `WallListIdentityTest`: entry frame with no wall row but a plain `Wall` row is
     accepted for `BUILD_MENU`; strict `WALL_LIST` still refuses.
   - `WallRunNowTest`: a scripted Build menu with walls only on viewport 3 discovers
     them and never emits `WRONG_SCREEN`.
   - `AutoWallsScannerTest`: discovery frames are merged exactly once; a list that is
     genuinely not a wall menu refuses after the bottom.
   - `WallScrollGeometryTest`: header-miss geometry still lands inside the panel.

### Stage C — Profile identity and verification decoupling

1. `ProfileVerification.kt`
   - Keep the state machine and persisted fields.
   - Replace `sessionRefusalReason(verification)` with
     `profileRefusalReason(activeTag: String?)`: only "select an imported village
     profile" remains. Do **not** silently delete verification data; it becomes
     `lastTagCheck` for display.
2. `WallUpgradeAuthorization.kt`
   - `UpgradeAuthorizationRequest`: add `profileId: String` (internal, stable), keep
     `verification` as optional telemetry.
   - Remove the `profile verified` check; replace the active/session/plan tag equality
     checks with `profileId == plan.profileId` (and keep the scan/session binding).
   - Keep every other check: row identity, level, price, currency, live balance,
     reserve, builders, screen state, Gems/Goblin refusal.
3. `VillageProfileRepository.kt`
   - `recomputeRuntimeLocked`: stop using `sessionRefusalReason` as a gate; pass the
     internal profile id; keep `verification` in state for the card.
   - `VillagePlannerRuntime.kt`: same refusal source.
4. UI: verification card becomes "Last tag check (optional)" with a Re-check button;
   no `PENDING` blocker and no "verification needed" sentence in the profile card.
5. Tests: `ProfileVerificationTest` (no gate), `WallUpgradeAuthorizationTest` (authorizes
   without OCR, still refuses a profile mismatch), `VillageProfileRepositoryTest`
   (selection works with `NONE`/`MISMATCH` state), `VillageProfileSchemaMigrationTest`
   (fields preserved).

### Stage D — One-wall execution and scoped permissions

1. `GestureAuthority.kt`
   - Add `data class WallGrant(sessionId, scanId, profileId, eventId, stage, expiresAtMillis, consumed)`.
   - `beginWallSelection(...)` / `beginWallConfirmation(...)`; `invalidateWallGrants(reason)`.
   - `isWallSelection(command)` / `isWallConfirmation(command)` require the exact reason,
     owner, session, scan id and an unexpired unconsumed grant.
   - Preflight refuses a selection command without a selection grant and a confirmation
     command without a confirm grant. A scan grant never implies either.
   - Invalidate on `setActiveTag`, `cancelAll`, scan end, profile change, app restart
     (grants are memory-only), expiry (proposed 20 s), and any confident screen change.
2. `AutoWallsDevice.kt`
   - New reasons: `wall-select-tap`, `wall-upgrade-tap`, `wall-confirm-tap`; each maps
     to its own grant. Keep the Build tap and scan swipe unchanged.
3. `AutoWallsRuntime.kt`
   - Add `suspend fun runOnce(target: WallCandidate, eventId: String): Outcome`.
   - Reuse the existing `TapRow → ReadConfirmation → TapConfirm → Verify` handlers.
   - If the panel exposes an **Upgrade** button before the confirm dialog, add a
     `TapUpgrade` action covered by the same confirm grant, re-validated on a fresh
     frame (max two taps in the chain).
   - Never loop; one target, one attempt, then stop.
4. `FloatingMenuService.kt`
   - Replace the global "Allow upgrade taps" switch with **Approve one wall upgrade**:
     requires an active profile, a fresh accepted scan and a selected candidate; issues
     one selection grant + one confirm grant; shows "One wall approved — expires in Ns";
     returns to locked after use, cancel, profile change or expiry.
   - `btnWallRun` stays a scan (rename the label if needed) or becomes the approved
     single-shot action; do not silently change its meaning without the label.
5. Tests: `GestureAuthorityTest` (grant expiry, cross-scan replay, scan→upgrade
   escalation refused), `AutoWallsRuntimeTest` (single shot, no loop, verified-only
   counter), `UpgradeConfirmationTest`/`UpgradeVerificationTest` (unchanged rules),
   `VillageInventorySynchronizationTest` (unverified attempt does not advance).

### Stage E — Controller UI

1. `overlay_controller.xml`
   - Make `wallsPanel` a vertical container: header (minimal), `ScrollView` settings
     (weight 1), a diagnostics region with its **own** `ScrollView` (weight 1, toggled
     by "View details"), then a **bottom-anchored** footer with Scan/Run.
   - Move `tvWallRunStatus` and `tvScanHint` into the settings scroll (compact) so they
     no longer lift the footer.
   - Move `btnOpenPlanner` to the header (icon/text) or above the footer; keep it out of
     the primary action row.
   - Add bottom inset padding (`fitsSystemWindows`, `clipToPadding=false`) and keep the
     panel within the 0.86 height cap so the footer never sits under the game's bottom
     bar.
2. `FloatingMenuService.kt`
   - Update the safety card text to the grant state, never a bare "permitted — ON".
   - Keep the footer enabled/disabled state in sync with the scan/approval state.
3. Tests: `OverlayTabLayoutTest` ("Macros" single line, footer last child, diagnostics
   independently scrollable), `PlannerNavigationTest` (Village → planner, import
   separate).

### Stage F — Verification

1. Focused suites for every touched file.
2. Full JVM suite.
3. `lintDebug`.
4. `assembleDebug`.
5. `git diff --check`.
6. Device checklist (only if a device is attached):
   - Build menu opens from the village; discovery scrolls and finds the wall row.
   - Scan reaches the bottom and reports a complete coverage.
   - Approve one wall → one row tap → confirm → verified re-scan.
   - A second approval is required for a second wall.
   - Profile switch / app restart / cancel / expiry invalidates the grant.
   - No gesture is dispatched without a grant (check the GESTURE log).
   - Footer visible in portrait, landscape, narrow and wide; no overlap with game
     controls.

---

## 8. Test mapping

The brief's 44 cases are not restated here (the source list lives in the brief). Stage B
will map each case to one of these existing suites and add it there rather than creating
parallel test files:

- Discovery/navigation: `WallListIdentityTest`, `WallRunNowTest`, `WallMenuDecisionTest`,
  `WallMenuScanTest`, `AutoWallsScannerTest`, `AutoWallsScannerTargetTest`,
  `WallScreenGateTest`, `WallScrollGeometryTest`, `WallScrollTraceSourceTest`.
- Profile/verification: `ProfileVerificationTest`, `VillageProfileRepositoryTest`,
  `VillagePlannerStageDTest`, `VillageLiveScanSessionTest`, `PlannerScanEvidenceTest`,
  `VillagePlannerLoadTest`.
- Execution/authorization: `WallUpgradeAuthorizationTest`, `AutoWallsRuntimeTest`,
  `AutoWallsMachineTest`, `UpgradeConfirmationTest`, `UpgradeVerificationTest`,
  `VillageLedgerIntegrityTest`, `VillageInventorySynchronizationTest`,
  `WallBuilderAuthorityTest`.
- Permissions: `GestureAuthorityTest`, `AllowTappingGateTest`, `ConflictRepairs35Test`.
- UI/navigation: `OverlayTabLayoutTest`, `PlannerNavigationTest`, `PlannerRoutesTest`,
  `FloatingMenuServiceRecordingTest`.

Rules: no existing assertion is weakened; a failing case is fixed in production code,
not by relaxing the test; a physical-device claim is only made after a device run.

---

## 9. Risks and unknowns

1. **Build-menu layout is unverified.** The plan handles both `Wall x N` group rows and a
   plain `Wall` navigation row, but the exact form must be confirmed on the next device
   session. If the wall groups only exist on a secondary screen, Stage B's
   `navigationRow` branch is the path.
2. **Header-miss geometry.** If discovery scrolls but the list does not move, the panel
   measurement is the next suspect. The existing `WallScrollGeometryTest` and the
   `NO_MOVEMENT` verdict give the diagnostic; do not "fix" it by increasing swipes.
3. **Two-tap confirmation.** If the game requires row → Upgrade → Confirm, the runtime
   needs the `TapUpgrade` action. The confirm grant must cover the chain without
   becoming a general tap permission.
4. **Panel height.** 320×440 portrait with two scroll areas is tight. If the diagnostics
   scroll cannot fit, use a bottom sheet for diagnostics rather than shrinking the
   primary controls.
5. **No device attached.** All device items remain **NOT TESTED** until ADB shows a
   device; JVM tests cannot prove navigation or gesture placement.

---

## 10. Status table

| Item | Implemented | Connected to production | Unit-tested | Physically validated |
|---|---|---|---|---|
| Strict wall-screen identity check | Yes | Yes | Yes | Failing (Round 4.1 evidence) |
| Bounded discovery scroll | No | No | No | No |
| Build-menu navigation tap | Yes | Yes | Yes | NOT TESTED this milestone |
| Scan scroll / traversal | Yes | Yes | Yes | NOT TESTED this milestone |
| One-wall upgrade engine | Yes (`AutoWallsRuntime`) | **No** | Yes | No |
| Upgrade confirmation validation | Yes | No (only dead engine) | Yes | No |
| Upgrade result verification | Yes | No (only dead engine) | Yes | No |
| Scoped selection/confirm grants | Partial (scan nav/scroll only) | Partial | Partial | No |
| Verification-free profile use | **No** | **No** | Partial | No |
| Footer anchored / diagnostics scroll | **No** | **No** | Partial (layout tests) | No |
| Village → Planner routing | Yes | Yes | Yes | NOT TESTED this milestone |
| Planner async load | Yes | Yes | Yes | NOT TESTED this milestone |
| Original JSON immutable / event idempotency | Yes | Yes | Yes | NOT TESTED this milestone |

---

**Stage A conclusion:** the blocking defects are (1) discovery gated on a check that
can only pass after discovery, (2) an upgrade engine that exists but is not wired, and
(3) an OCR verification gate in the authorization layer. The repair is a controlled
extension of the existing scanner, runtime and authority — no second scanner, no
second gesture path, no port of CoC_Bot's transport.

Awaiting sign-off before Stage B.
