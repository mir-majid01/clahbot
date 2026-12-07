# Round 4.4 — One-wall upgrade through explicit approval: identity, OCR, state machine, reacquisition, currency, scan history

Status: **Stages 0–7 implemented, unit-tested, linted and built in `.worktrees/integration`; Stage 8 (physical device validation) NOT performed — the device was not connected.**
Nothing was committed, reset, cleaned, stashed, rebased or merged. All Round 4.2 / 4.3 / 4.4 uncommitted work was preserved.

> **This round does not claim a working upgrade.** The final game confirmation tap is disabled by a production kill switch and has never been dispatched. The one-wall path is implemented and proven at the JVM level only. See §6 and §7.

---

## 1. What changed, by stage

### Stage 0 — Root-cause analysis (before any production edit)
`ROUND_4.4_DIAGNOSIS.md` records the three root causes, each grounded in the supplied recording
(`WhatsApp Video 2026-11-17 at 12.36.54 AM.mp4`, 48 s, 1280×576) and the screenshots in
`secreenrecording coc.zip`:

1. **Wall level is mis-associated** — the list rows carry only `Wall x N` + price + currency icon;
   the "Wall (Level N)" label exists only on the *selected* wall. The level was being inferred
   from badge-shaped OCR boxes and neighbouring numbers, so a row could inherit another row's level.
2. **Resource OCR reports unknown / stale balances** — a single HUD read was treated as a balance,
   and the "stale" marker had no independent verification behind it, so the panel could claim a
   balance it had not proved.
3. **The run-state message contradicted itself** — "no run active" and "a scan or an upgrade is
   already running" were shown together, and the scan slot was not released on every exit path, so
   the controller could stay locked after a finished, failed or cancelled run.

### Stage 1 — Row boundaries and level identity
- New pure `walls/WallLevelResolver.kt`: resolves a level **only** from the row's own `x N`
  quantity, via the imported village profile's per-level counts (`data:1000010`).
  - Empty profile ⇒ `null`.
  - A quantity that matches no level ⇒ `null`.
  - A quantity shared by two levels ⇒ `null` (ambiguous, not guessed).
  - Never falls back to a badge when a resolver is supplied.
- `WallDiscovery.discover` / `tapBox` / `incompleteRows` / `rowCandidate` gained an optional
  `levelForQuantity: ((Int) -> Int?)?`. With no resolver (tests, profile-less accounts) the legacy
  badge heuristic still applies.
- Resolver plumbing: `AutoWallsDevice` → `AutoWallsScanner` → all six `AutoWallsDevice`
  construction sites in `FloatingMenuService`.
- The identity key for a row is **level + price + currency + quantity**, all read from the same
  row band. An unknown level ⇒ the row is `UNIDENTIFIED` and is never a target.
- No duplicate categories across frames; identity is re-validated after every scroll.

### Stage 2 — Resource OCR states
- New pure `walls/BalanceState.kt`: `READABLE_AND_VERIFIED / READABLE_BUT_UNVERIFIED / STALE /
  UNREADABLE / CURRENCY_UNKNOWN`.
- `WallCounters.Reading` gained `goldVerified` / `elixirVerified` and `goldState()` /
  `elixirState()` / `goldStateReason()` / `elixirStateReason()`. `WallCounters.agree` marks a value
  verified only when two independent captures agree (2-of-N); otherwise the previous value is
  carried and marked stale.
- `WallAffordability.evaluate` / `evaluateRows` take the two states and **fail closed**: a
  `STALE`, `READABLE_BUT_UNVERIFIED` or `CURRENCY_UNKNOWN` balance yields `affordable = null`
  (unknown) with the real reason — never `true`.
- `AutoWallsScan.analyzeScan` passes the states through; persisted scans store `goldState` /
  `elixirState` and their reasons. **Legacy scan files load as `READABLE_BUT_UNVERIFIED`** (fail
  closed) and any stored `selectedAffordable` is discarded on load.
- No threshold was lowered; the failure mode changed from "wrong number" to "honestly unknown".

### Stage 3 — Explicit approval state machine
- New pure `walls/WallApprovalFlow.kt` with `WallApprovalPhase`:
  `IDLE / SCANNING / SCAN_COMPLETE / TARGET_REACQUISITION / READY_FOR_APPROVAL /
  AWAITING_USER_APPROVAL / WALL_SELECTION / AWAITING_GAME_CONFIRMATION / VERIFYING_UPGRADE /
  COMPLETED / BLOCKED / CANCELLED / FAILED`.
  - Every callback names its session; a callback from an older session is ignored
    (`"stale callback for session N"`).
  - An approval is granted **once**; a second tap is ignored
    (`"an approval is already waiting for you"`).
  - A terminal phase never locks: a new scan or approval may start immediately.
- `FloatingMenuService` owns the flow and mints a fresh session id per scan/run.
- `WallApprovalGate`'s contradictory check was renamed **"no other run active"** with a
  non-contradictory reason (`"another scan or an upgrade is running - wait for it to finish"`).
  The old text `"no run active: a scan or an upgrade is already running"` is gone.
- The scan slot is released in a `finally` block on **every** exit path (success, cancellation,
  exception). The controller renders the real phase and reason via `wallApprovalStatusLine()`.

### Stage 4 — Re-acquisition by exact identity
- `WallApprovalGate.sameApprovedWall` now requires **all** of: both rows `IDENTIFIED`, equal known
  level (> 0), equal known price (> 0), equal currency (case-insensitive), and a group count known
  on **both** sides and equal. Level alone is never an identity.
- `WallApprovalGate.identityDifference(approved, scanned): String?` returns the human-readable
  mismatch — it names the field that differs (price, level, row state, currency, group count) and is
  consumed by the runtime, the scan-mismatch path and the approval flow.
- Re-acquisition uses a fresh frame, never a stale screenshot, and leaves the selected row visible.

### Stage 5 — The controlled one-wall path
- **The final game confirmation tap is disabled by a production kill switch**:
  `walls/WallConfirmPolicy.kt` → `FINAL_CONFIRMATION_ENABLED = false`.
  `FloatingMenuService` passes that constant to `AutoWallsRuntime`; `AutoWallsRuntime`'s own
  constructor default is also `false`.
  The machine still **validates** the game's confirmation panel, then emits
  `CONFIRMATION_VALIDATED` followed by `SAFETY_STOPPED` — never `ATTEMPTED`. The user sees the
  exact wall and the exact cost and confirms the spend by hand.
- Selection and final-confirmation grants stay **separate** one-shot grants; the selection grant
  is bound to the exact approved wall.
- **Pre-tap re-check**: before the row is selected, the runtime reads the live counters
  (`BALANCE_SAMPLES = 2`, agreeing captures via `WallCounters.agree`) and re-evaluates
  `WallAffordability` against that live reading. A stale, unreadable or insufficient balance stops
  the run **before the row tap** with the reason `"affordability re-check failed before the row
  tap: …"`.
- The builder is re-checked immediately before the tap as well (fail-closed).
- Success is recorded only after a **positive** re-scan verification (`VERIFYING_UPGRADE` →
  `COMPLETED`). An uncertain result is never retried.
- The run stops at any intermediate panel. No unattended, bulk or Gem upgrading was added.

### Stage 6 — Currency strategy
- New pure `walls/WallCurrencyStrategy.kt` with `WallPreferredCurrency`
  (`GOLD_FIRST / ELIXIR_FIRST / BOTH_AUTOMATIC`) and a `smartCurrency` flag.
- `WallSelectionConfig` gained `preferredCurrency` / `smartCurrency` (appended after
  `minConfidence`, so existing positional construction still compiles).
- **The rule**:
  - Smart **off** → the fixed preference decides.
  - Smart **on** → smart decides and the fixed preference is only the fallback. The reason always
    names which rule decided, so the panel never hides that smart overrode the order.
  - Smart compares what each currency can actually spend:
    `min(verified balance, storage capacity) − reserve`.
  - When the storage capacity is unknown the spendable falls back to
    `verified balance − reserve`, and the reason says **"storage capacity unknown"**.
  - Only `READABLE_AND_VERIFIED` balances count. A stale or single-sample reading is not money the
    planner may plan with.
  - When smart cannot decide and there is no fixed preference → **"no automatic choice"**
    (`currencyPreference = null`), never a silent default.
- **The decision is an ORDERING preference only.** `WallSelection.rank` / `select` take an optional
  `preferred: WallCurrency?` used as the **first** comparator key; the "Pay with" filter still
  decides eligibility, so a preference can never bring back a currency the user excluded. The
  decision carries no authorization flag at all (asserted by test).
- **No storage-capacity data source exists in this codebase**, so `analyzeScan` takes optional
  `goldCapacity` / `elixirCapacity` parameters that default to `null`. In practice smart always
  runs with the capacity unknown → the documented `balance − reserve` fallback.
- UI: the controller gained a "PREFERRED CURRENCY" segmented control (`btnWallPrefGold` /
  `btnWallPrefElixir` / `btnWallPrefAuto`), a "Smart currency selection" switch
  (`switchWallSmartCurrency`) and a chosen-currency line (`tvWallCurrencyChoice`); the Auto Walls
  dashboard gained a "CURRENCY ORDER" segmented control, an `AcSwitchRow` for smart selection and
  the same chosen-currency line, with an explicit note that it **"only ranks the rows, never
  authorizes a spend"**.

### Stage 7 — Clear scan history
- `AutoWallsRepository.clearScanHistory(): ClearedScanHistory` removes the **scan report file**,
  the **history file**, the **retained builder baseline** and the **run snapshot**. Removing the
  run file prevents `recover()` from resurrecting a `FAILED` outcome into the freshly cleared
  history. The returned flags say what was actually there, so the UI can report honestly instead
  of claiming a clean-up that had nothing to clean.
- **Preserved**: the configuration (including the currency preference and the smart flag), the
  trigger settings and their counters (macro data), and the imported village profiles (a different
  repository, never touched here).
- **Latest-scan handling**: after clearing there is no last scan, so the panel shows the
  "no scan yet" state and the approval gate refuses with "no scan yet — open the wall list and tap
  Scan screen".
- **Controller** (`FloatingMenuService`): `btnWallClearHistory` → `clearWallScanHistory()` → a
  confirmation dialog (`showOpenAppConfirm(..., negative = "Keep")`) → `performClearWallScanHistory()`,
  which clears the repository, **resets the approval flow, drops the pending approval and revokes
  the wall grants** (no stale grant may survive a cleared history), logs and refreshes.
- **Dashboard** (`DashboardAutoWalls2`): a destructive "Clear scan history" action inside the Scan
  history section with an `AlertDialog` confirmation, disabled while `scanning || ScanGate.isActive()`
  (so a scan started from the *other* surface also blocks it).
- Both surfaces disable the action while a scan is actually running.

### Stage 8 — Physical device validation — **NOT PERFORMED**
See §6. The device (`1541831584021235`, Infinix GT 30 / X6876) was absent from the machine for
the whole attempt: `adb devices -l` was empty, `adb kill-server` / `adb start-server` did not
recover it, no Android/MTP/ADB node existed in Windows PnP, and the device was not reachable over
the LAN (only the router appeared in the ARP table). The validation therefore did not happen and
no result is claimed for it.

---

## 2. Files

**Created (Round 4.4):**
- `app/src/main/java/com/clahbot/walls/BalanceState.kt`
- `app/src/main/java/com/clahbot/walls/WallApprovalFlow.kt`
- `app/src/main/java/com/clahbot/walls/WallConfirmPolicy.kt`
- `app/src/main/java/com/clahbot/walls/WallCurrencyStrategy.kt`
- `app/src/main/java/com/clahbot/walls/WallLevelResolver.kt`
- `app/src/test/java/com/clahbot/walls/WallApprovalFlowTest.kt`
- `app/src/test/java/com/clahbot/walls/WallCurrencyStrategyTest.kt`
- `app/src/test/java/com/clahbot/walls/WallConfirmPolicyTest.kt`
- `ROUND_4.4_DIAGNOSIS.md` (Stage 0), `ROUND_4.4_STATUS.md` (this report)

**Created (Round 4.3, still uncommitted, preserved):**
- `walls/WallInventory.kt`, `walls/WallApprovalGate.kt`, `walls/WallFrameFingerprint.kt`,
  `walls/BuilderReadiness.kt`
- `test/.../WallInventoryTest.kt`, `WallApprovalGateTest.kt`, `WallFrameFingerprintTest.kt`,
  `BuilderReadinessTest.kt`, `village/WallPriorityAffordabilityTest.kt`

**Modified in Round 4.4 (Round 4.2 / 4.3 edits remain in the same working tree):**
- `walls/AutoWallsDevice.kt`, `walls/WallDiscovery.kt`, `walls/AutoWallsMachine.kt`,
  `walls/AutoWallsPersistence.kt`, `walls/AutoWallsRuntime.kt`,
  `walls/AutoWallsScan.kt`, `walls/AutoWallsScanner.kt`, `walls/WallAffordability.kt`,
  `walls/WallCounters.kt`, `walls/WallSelection.kt`
- `service/FloatingMenuService.kt`, `ui/dashboard/DashboardAutoWalls2.kt`
- `res/layout/overlay_controller.xml`
- `test/.../AutoWallsMachineTest.kt`, `AutoWallsPersistenceTest.kt`, `AutoWallsRuntimeTest.kt`,
  `AutoWallsScanTest.kt`, `WallAffordabilityTest.kt`, `WallCountersTest.kt`, `WallDiscoveryTest.kt`,
  `WallSelectionTest.kt`

**One pre-existing test was corrected (not a regression in production code):**
`WallAffordabilityTest."a currency with no counter is unknown"` still expected the pre-Stage-2
reason string `"currency balance unreadable"`. Stage 2 gave an unknown payment currency its own
state, so the reason is now `"payment currency is unknown"`. The **assertion** was updated to the
new (more specific) reason; two further tests were added for the stale and unverified cases.

---

## 3. Verification (this working tree)

- `:app:testDebugUnitTest` — **BUILD SUCCESSFUL**
  - **131 suites, 1445 tests, 0 failures, 0 errors, 2 skipped** (the two pre-existing skips).
  - Round 4.4 suites, each green on its own:
    | Suite | Tests |
    |---|---|
    | `WallCurrencyStrategyTest` (new) | 12 |
    | `WallConfirmPolicyTest` (new) | 6 |
    | `WallApprovalFlowTest` | 10 |
    | `WallApprovalGateTest` | 13 |
    | `WallDiscoveryTest` | 37 |
    | `WallCountersTest` | 25 |
    | `WallAffordabilityTest` | 11 |
    | `WallSelectionTest` | 16 |
    | `AutoWallsScanTest` | 30 |
    | `AutoWallsPersistenceTest` | 34 |
    | `AutoWallsRuntimeTest` | 40 |
    | `AutoWallsMachineTest` | 44 |
- `:app:lintDebug` — **BUILD SUCCESSFUL**, **0 errors, 220 warnings**.
  The warning count dropped from 224 to 220 after the new controller labels were raised above the
  `11sp` floor. The new controller views now produce **zero** lint findings of their own; no new
  warning class was introduced.
- `:app:assembleDebug` — **BUILD SUCCESSFUL** → `app/build/outputs/apk/debug/app-debug.apk`,
  **62,811,425 bytes** (~59.9 MiB).
- `git diff --check` — **exit 0** (only the repository's usual LF→CRLF notices).
- Gradle tasks were run **one at a time**.

---

## 4. The safety switch, and why it is guarded

`WallConfirmPolicy.FINAL_CONFIRMATION_ENABLED` is the only place in the app where a tap spends
real resources without a second human tap. It is `false`, and `WallConfirmPolicyTest` now fails
loudly if anyone flips it or bypasses it:

- the constant must be `false`;
- `FloatingMenuService` must pass **the constant**, never a literal `true`;
- `AutoWallsRuntime`'s constructor default must be `false`;
- no production file under `walls/` may set `allowFinalConfirmation = true` or
  `allowFinalTap = true`;
- with the tap withheld, the machine must emit `CONFIRMATION_VALIDATED` + `SAFETY_STOPPED` and
  **never** `ATTEMPTED`.

The source checks strip comments and string literals first, so a mention inside a comment or a
string cannot cause a false failure.

---

## 5. What is proven and what is not

**Proven by the JVM suite (1445 tests):** the identity rules, the balance-state machine, the
fail-closed affordability, the approval state machine and its stale-callback rejection, the
one-shot grant semantics, the currency strategy and its ordering-only nature, the persistence
round-trip of the new fields, the clear-history file semantics, and the production wiring of the
kill switch.

**Not proven (no device evidence exists):** everything that depends on the real screen — the OCR
of a live wall list, the row-band boundaries on a real frame, the settle timing, the reacquisition
after a real scroll, the panel UI on a phone, the builder strip as it actually renders, and the
game's own confirmation dialog.

---

## 6. Stage 8 — the validation that was NOT done

The required order was: open Buildings & Heroes → scan → compare rows / levels / quantities /
prices / currencies → balances → builders → priority → reacquisition → button gating →
cancel/stale → clear history in **both** UIs → currency selection without upgrade.

**None of it was executed**, because the device was not connected to the machine:

```
> adb devices -l
List of devices attached
        (empty)

> adb kill-server; adb start-server; adb devices -l
List of devices attached
        (empty)

> adb connect 1541831584021235
cannot resolve host '1541831584021235' and port 5555: No such host is known. (11001)

> Get-CimInstance Win32_PnPEntity | ? { $_.Name -match "Android|ADB|MTP|Infinix|GT 30|X6876" }
        (no output)
```

The USB vendor ids are still registered in `%USERPROFILE%\.android\adb_usb.ini` (`0x0E8D`,
`0x2717`), and the LAN neighbour table contains only the router, so the phone was neither
plugged in nor on the network.

**No final confirmation tap was authorized and none was dispatched.** The kill switch makes that
impossible in the build under test, independently of the device being absent.

---

## 7. Limitations / remaining blockers

1. **The one-wall upgrade path is NOT physically validated.** The whole point of the round is a
   working explicit-approval upgrade, and that remains unproven. The kill switch is deliberately
   still off.
2. **The final confirmation tap cannot be enabled yet.** Turning it on requires a device validation
   report proving (a) the row selection lands on the **approved** wall (the "Wall (Level N)" label
   matches) and (b) the intermediate confirmation panel is detected reliably (question, cost and
   currency read from the game's own panel). Neither has been observed.
3. **Smart currency selection always runs with the capacity unknown.** No storage-capacity source
   exists in this codebase, so the rule always takes the `balance − reserve` fallback. This is
   documented in the code and in every reason string, but it means the capacity branch is
   currently exercised only by unit tests, never by a live scan.
4. **The OCR quantity is still unstable** on real frames (`Wall x 177` vs `x 181`). Stage 1 turned
   that instability into an *unidentified* row rather than a wrong level, which is the correct
   fail-closed behaviour, but the underlying OCR error rate is not fixed. A quantity that is
   misread will now refuse the row instead of silently upgrading the wrong wall.
5. **A level that cannot be resolved from the profile stays unidentified.** Accounts without an
   imported village profile get no level from the list at all (the list does not show one), so such
   rows are never targets.
6. **`AutoWallsRepository.loadConfig()` still reads its small file on the controller refresh path**
   (pre-existing). It was not refactored in this round; the broader main-thread read concern
   remains open.
7. **The 110-second recording referenced in the request was never found.** The newest available
   recording is 48 s (`WhatsApp Video 2026-11-17 at 12.36.54 AM.mp4`); `secreenrecording coc.zip`
   contains older 25 s / 47 s / 66 s / 58 s clips plus screenshots. The Stage 0 analysis is based
   on what exists.
8. **Physical device validation and any ToS / account-safety claim remain outstanding.**

---

## 8. Safety state

- `GestureAuthority` remains the only gesture-dispatch point. **No direct `dispatchGesture()`, ADB,
  pyminitouch, extra AccessibilityService, parallel queue or alternative dispatcher was added.**
  The one direct `service.dispatchGesture()` in the tree is in
  `service/ClahAccessibilityService.kt` — a **pre-existing, unmodified** Round 2 scan-scroll path
  that logs its own `GESTURE` trace line; it is not in this round's diff and is not a wall path.
  Every wall tap and scroll in `AutoWallsDevice` goes through
  `gestureAuthority.enqueueAndAwait(...)`.
- **No unattended, bulk or Gem upgrading was added or enabled.** Gems and Wall Rings are never
  touched.
- One wall per approval; an uncertain result is never retried; the run stops at any intermediate
  panel; all fail-closed rules are preserved.
- The final spend tap is disabled by a guarded production kill switch (§4).
- User data and the immutable imported JSON were not modified.
- No cloud service, paid API or key was introduced.
- The approval button can only be enabled by `WallApprovalGate`, and its reason is that gate's
  first real failure.
- Nothing was committed.
