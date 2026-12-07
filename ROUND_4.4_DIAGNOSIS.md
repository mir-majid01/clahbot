# Round 4.4 — Stage 0 root-cause analysis

Evidence base: `WhatsApp Video 2026-11-17 at 12.36.54 AM.mp4` (48 s, 1280×576),
the `secreenrecording coc.zip` videos (25/47/66/58 s) and screenshots, the
`th17-LGU09RPC9.json` / `th13-QP2YG0JRJ.json` village exports, and the current
`integration/ui-scanner-planner` tree (`effe9c2` + uncommitted Round 4.2/4.3
work). No production file was edited before this analysis.

---

## 1. Wall level is mis-associated

### What the recording shows

* Every Buildings & Heroes wall row is `Wall x N` + a price + a currency icon.
  **There is no level number in the row.** The only level the game shows is
  `Wall (Level 14)` inside the panel that opens *after* a row is selected.
* The list mixes walls with buildings, traps and heroes; several rows contain
  unrelated 1–2 digit numbers (counts, badges, neighbour fragments).
* Across frames the same row's `x N` changes (`x 177` → `x 181`, `x 143` →
  `x 139`). OCR is not stable on the quantity either.

### Root cause in code

`WallDiscovery.pickLevel` (`WallDiscovery.kt:397-425`) accepts **any** 1–2 digit
number in the visual row that is not the price and not the count, then picks the
one nearest the title's centre-Y. It has no geometry that ties the number to a
level badge, and the game has no badge to begin with. So:

* a neighbouring row's small number, a badge, or a stray OCR fragment can become
  `level`;
* the true level is never read from the row, yet `WallRowState.IDENTIFIED`
  requires `level != null` (`WallDiscovery.kt:347-351`);
* a wrong level then flows into the approval identity
  (`WallApprovalGate.sameApprovedWall`) and the priority planner, so a wall can
  be shown/approved as the wrong level.

The village export already carries the authoritative level: walls are stored
under building `data:1000010` as `(level, count)` groups
(`VillageExportParser.wallGroups()`, `VillageModels.WallGroup`). For example
`th17-LGU09RPC9.json` has `lvl:18, cnt:325`; `th13-QP2YG0JRJ.json` has
`lvl:13, cnt:298` + `lvl:14, cnt:2`.

### Correct model (implemented in Stage 1)

1. Group OCR lines into visual rows **before** any field association (already
   done by `visualRows`; keep it).
2. Read the quantity from the row's own title (`Wall x N`).
3. Resolve the level **from the active profile by exact quantity match**:
   a quantity that maps to exactly one `WallGroup` gives that level; zero or
   multiple matches give *unknown*.
4. Never infer a level from an unrelated number, a badge, a neighbour, or stale
   OCR. When the profile cannot resolve the quantity, the row stays
   `UNCERTAIN` and is never a target.
5. Re-validate identity after every scroll (the merged row keeps title + level +
   count + price + currency).

Inline badge reading is retained only for profile-less callers/tests; when a
profile is present it is ignored so the old heuristic cannot reintroduce the
bug.

---

## 2. Resource OCR reports unknown / stale balances

### What the recording shows

* The top HUD balances are frequently reported "not read" or "stale", and the
  panel then refuses affordability with an unhelpful reason.
* The build panel puts upgrade prices in a column to the right of the HUD, so a
  price can be mistaken for a balance.
* A single capture can mis-read a counter (banner, animation, icon over a
  digit).

### Root cause in code

* `WallCounters.read` scopes to the top 26 % and left-most icon-classified
  column and rejects < 100 — correct in principle — but a single frame is
  accepted as a live reading (`read` returns it directly).
* `AutoWallsScanner.readBalances` takes up to `BALANCE_SAMPLES` captures and
  `WallCounters.agree` requires 2-of-3 agreement — good — **but** the merged
  reading only carries `gold/elixir + stale`; there is no explicit
  verified/unverified state, so the UI cannot say *why* a value is untrusted.
* **The real authorization bug:** `AutoWallsScan.analyzeScan` evaluates
  affordability with `counters.gold` / `counters.elixir` **even when the value
  is carried over and flagged stale** (`AutoWallsScan.kt:205`). A stale balance
  can therefore authorize an upgrade. This violates "never authorize from stale
  balance".

### Correct model (implemented in Stage 2)

* Keep the five states explicit:
  `READABLE_AND_VERIFIED` (2-of-3 agreement), `READABLE_BUT_UNVERIFIED`
  (single live read), `STALE` (carried value), `UNREADABLE` (no value),
  `CURRENCY_UNKNOWN` (value present but the icon did not classify).
* Expose a real reason string per currency.
* Affordability receives **null** for a stale or unverified balance, so it stays
  unknown (fail-closed) instead of authorizing.
* Do not lower the acceptance thresholds; fix the scoping and the state
  propagation.

---

## 3. Contradictory run-state message / no permanent recovery

### What the recording shows

The controller can display the literal sentence

> no run active: a scan or an upgrade is already running

which contradicts itself and gives the user no actionable next step.

### Root cause in code

`WallApprovalGate.evaluate` builds `reason` as
`"${check.name}: ${check.detail}"` (`WallApprovalGate.kt:196-200`). The
running check is named **"no run active"** and its failing detail is
**"a scan or an upgrade is already running"** (`WallApprovalGate.kt:72-76`).
When `running == true` the two halves contradict. The controller renders the
reason verbatim (`FloatingMenuService.kt:1242-1245`) and the approval toast
repeats a separate sentence (`FloatingMenuService.kt:2182-2184`).

A second problem: `startApprovedWallRun` never clears `autoWallsRunJob` in its
`finally` block, and the approval/status lifecycle is spread across ad-hoc
strings, so a failed/completed/cancelled/timeout run has no single state that
proves it returned to idle.

### Correct model (implemented in Stage 3)

* Rename the check so name + detail agree (`run idle` / `another scan or upgrade
  is already running`) and give the running case an actionable sentence.
* Introduce the explicit approval state machine:
  `IDLE → SCANNING → SCAN_COMPLETE → TARGET_REACQUISITION →
  READY_FOR_APPROVAL → AWAITING_USER_APPROVAL → WALL_SELECTION →
  AWAITING_GAME_CONFIRMATION → VERIFYING_UPGRADE → COMPLETED`, with
  `BLOCKED`, `CANCELLED`, `FAILED` as recoverable exits.
* Every terminal state returns to `IDLE` (or `READY_FOR_APPROVAL` when a fresh
  scan exists); duplicate approval taps are ignored; stale callbacks are
  session-scoped so they cannot mutate the current session.

---

## Secondary defects confirmed in the same inspection

* `WallAffordability` ignores the reserve entirely
  (`WallAffordability.kt:40-76`), while the approval gate claims "verified
  balance and reserve". The planner's `village.WallAffordability` does use the
  reserve; the two must agree.
* No "Clear scan history" UI exists. `AutoWallsRepository.clearHistory()`
  (`AutoWallsPersistence.kt:188-191`) only deletes the history file and leaves
  the persisted scan/summary behind.
* Currency is a hard Gold/Elixir/Both filter only; there is no preferred-currency
  or smart-currency strategy, and the balance/capacity inputs are not used to
  choose between two otherwise eligible rows.

These are addressed in Stages 6 and 7; the physical one-wall path (Stage 5/8)
remains unvalidated until the device checks below are run.
