# Round 3.5 Stage C — adversarial review (reconciliation, priority queue, authorization)

Date: 2026-11-18
Scope: `WallReconciliation.kt`, `WallPriorityQueue.kt`, `WallUpgradeAuthorization.kt` +
`AutoWallsPlannedDryRun`, their consumers (`VillageProfileRepository.recordUpgrade`,
`WallSelection`, `AutoWallsScanReport`, `ProfileVerification`, `PlayerTags`) and the three
Stage C test suites.
Method: full source read + call-site grep + test-suite read. No production code was changed
during this review. Nothing was installed, uninstalled, committed or pushed.

Structural fact that frames everything below: **the three Stage C components have no
production callers yet** (grep over `app/src/main` finds only the definitions themselves and
`WallSelection`'s doc comment). They are correct or incorrect in isolation; the integration
preconditions in section 4 must hold before the UI wires them in.

---

## 1. Confirmed defects

### A1 — Verified history beyond the import invents wall pieces (HIGH)
`WallReconciliation.kt:124-134` (`WallInventoryMath.expectedAfterVerified`)

```kotlin
val raw = from - promotedAway + promotedIn
if (raw < 0) notes += "...clamped to 0"
val clamped = raw.coerceAtLeast(0)
```
The clamp is applied **per level and independently**. When `promotedAway` exceeds the pieces
imported at that level, the level clamps to 0 but the *same* upgrades are still added as
`promotedIn` to `level + 1`, so the planner's expectation grows past the whole village.

Reproduction (arithmetic, no device): TH13 fixture (`298×13 + 2×14` = 300 pieces) with
`WallProgress(verifiedUpgrades = mapOf(13 to 400))`:
`expectedAfterVerified(...).counts == mapOf(14 to 402)` — 402 expected pieces for a village
that owns 300. `expectedTotal` (402) > import (300), and the note is only "clamped to 0".
This is not hypothetical: `WallReconciliationTest.kt:218-225` *asserts* it as intended
behaviour, and `recordUpgrade` (see A4) can produce that state.

Path to a real tap: `WallPriorityQueue` consumes the same math, so the queue lists level 14
with `remaining = 402`; `WallUpgradeAuthorization` only checks the queue's level/price/currency,
never the reconciliation, so a level-14 row is authorizable with an impossible inventory.

Correction: cap `promotedIn` by the pieces actually available (`promotedAway` clamped to
`from`), or refuse to plan when `verifiedUpgrades > imported` and mark the profile uncertain
instead of producing counts. Either way the result must never exceed the imported total.

### A2 — Aggregation absorbs a level that has its own live row, erasing its discrepancy (MEDIUM-HIGH)
`WallReconciliation.kt:217-251`

```kotlin
for ((level, status) in raw.toList()) {
    if (status != LevelStatus.LIVE_HIGHER) continue
    ...
    var cursor = level + 1
    while (excess > 0) { val nextExpected = expected.counts[cursor] ?: break ... }
}
for (level in absorbed) raw[level] = LevelStatus.ABSORBED_BY_AGGREGATION
```
Absorption never checks whether the absorbed level has an **independent live row**, and it
overwrites whatever status that row had — including `LIVE_LOWER` and `UNEXPECTED_LEVEL`.

Reproduction (from the TH13 fixture): expected 10@13 + 2@14; rows `13 with count 12` and
`14 with count 1`. Level 13's excess (2) exactly equals level 14's expectation, so
`absorbed = {14}` and `raw[14]` is overwritten from `LIVE_LOWER` to
`ABSORBED_BY_AGGREGATION`. `hasDiscrepancy` becomes false; the note says "covers level 13 +
14 (aggregated row)" — i.e. the display claims a distribution the live screen did not show,
and a genuinely missing piece is silently confirmed. (`uncertain` stays true only because the
*total* 13 ≠ 12 happens to differ; a scan can be constructed where totals match, e.g.
13→12 + 14→0-as-unreadable-count… and the level status is still a lie either way.)
The same overwrite erases `UNEXPECTED_LEVEL` for a live level that also happens to equal the
next level's expectation.

Correction: only absorb a level whose `liveByLevel` entry is absent (no independent row), and
never overwrite a status derived from an observed count. Absorbed levels must keep
`liveDetected = null` in `LevelReconciliation`.

### A3 — An unreadable count is converted into a fake per-level piece count (MEDIUM)
`WallReconciliation.kt:187-192`

```kotlin
val count = row.count
if (count == null) { coverageComplete = false; notes += "..." }
val pieces = (count ?: 1).coerceAtLeast(1)
liveByLevel[row.level] = (liveByLevel[row.level] ?: 0) + pieces
```
A row whose `Wall x N` label was unreadable is counted as **exactly one piece** and is then
compared against the expected count. For a level that truly holds one piece the comparison
yields `LevelStatus.MATCH` — a per-level confirmation the screen never gave.
`WallReconciliationTest.kt:169-178` pins this ("The unreadable row still counts as one piece").
The requirement is that an aggregate/unreadable row must never invent or silently confirm a
per-level distribution.

Correction: keep the row as *uncounted evidence*: record `liveDetected = null` (or a
distinct `COUNT_UNREADABLE` status), contribute nothing to `liveByLevel`/`liveTotal`, and let
`coverageComplete = false` carry the uncertainty. Zero-count rows must also not be coerced to
1 (`coerceAtLeast(1)` on line 192).

### A4 — One verified upgrade event can decrement the inventory twice (HIGH)
`VillageProfileRepository.kt:173-193`

```kotlin
val progress = if (record.verification.startsWith(VERIFIED_PREFIX)) {
    profile.progress.copy(
        verifiedUpgrades = ...plus(record.fromLevel to (... + 1)), ...)
```
`recordUpgrade` appends `+1` for every verified record. There is no idempotency key, no
"already recorded" check and no link between the `history` entry and the counter. Retrying a
verification callback, replaying a persisted record after a crash, or a double tap in the UI
records two identical `WallUpgradeRecord`s and moves **two** pieces. The history list is
capped at `MAX_HISTORY = 200` (line 63) but the counter is never re-derived from it, so the
two can also drift apart (counter > history).

Correction: derive `verifiedUpgrades` from the history (or give each record a stable
attempt id) so a single event can never be counted twice; a re-record of the same attempt must
be a no-op.

### A5 — Scan binding fails open when either id is 0 (MEDIUM)
`WallUpgradeAuthorization.kt:120-125`

```kotlin
check("scan binding",
      plan.scanId <= 0L || report.scanId <= 0L || plan.scanId == report.scanId, ...)
```
Two ways to reach the permissive branch in production: a plan built with the default
`scanId = 0` (`WallPriorityQueue.plan` signature, `WallPriorityQueue.kt:91`) and any report
loaded from disk written by an older build (C8 defaults `scanId` to 0,
`AutoWallsScan.kt:58`, `AutoWallsPersistence.kt:480`). Either one lets a stale plan authorize
a tap against a newer scan.

Correction: require both ids to be present and equal — `plan.scanId > 0 && report.scanId > 0
&& plan.scanId == report.scanId`. A missing id is "cannot prove this is the same scan", which
must refuse, not pass.

### A6 — Authorization ignores reconciliation, coverage and the uncertain flag (MEDIUM)
`WallUpgradeAuthorization.kt` (no reconciliation input at all), `WallPriorityQueue.kt:101-103`

The request carries `report`, `candidate`, `plan`, `verification` — no
`VillageReconciliation` and no scan-completeness signal. `WallPriorityQueue.plan` merely
*notes* `progress.uncertain` (line 101-103) while still producing an eligible `head`, and the
report's own `bottomReached` / `scanNote` / partial-row counts are never consulted. So a scan
that aborted early, read no wall rows, came from a stale import, or contradicted the imported
inventory can still authorize an upgrade on that row.

Correction: pass the reconciliation (or at least `uncertain`, `coverageComplete` and
`report.bottomReached`) into `UpgradeAuthorizationRequest` and refuse on any of them; make
`head` ineligible when `progress.uncertain` rather than only noting it.

### A7 — No freshness/identity check on the observation itself (MEDIUM)
`WallUpgradeAuthorization.kt:126-159`

`report.at` is never compared to now, and the only thing tying `candidate` to the frame is
`report.selected?.id == row.id`. Consequences: (a) the same captured report can authorize
repeated taps minutes later while the live screen has moved on; (b) the cumulative spend is
never tracked, so two authorizations from one frozen balance both pass the reserve check;
(c) there is no check that the report is the *latest* scan rather than an old stored one.

Correction: add an explicit freshness input (observation timestamp + an age budget) and a
per-session spend ledger that is decremented per authorized upgrade; require `report.scanId`
(A5) to bind the plan to the current scan.

### A8 — Row identity is a content hash, so two different rows can satisfy it (LOW-MEDIUM)
`WallDiscovery.kt:289-301`, checked at `WallUpgradeAuthorization.kt:175-179`

`WallCandidate.id` is built from title + level + count + price + currency; `":I$rowIndex"` is
appended **only when `level == null`**. Two identical wall groups further down the list
(common in Clash: repeated buildings, or repeated `Wall x N` groups at the same level) share
an id, so "row is the selected row on the frame" passes for a row that is not the one the
frame selected.

Correction: include the row's list position (viewport + listIndex) in the identity, or compare
the full candidate (level, price, count, listIndex) instead of the id alone.

### A9 — Dry-run parity gap for the tap gate (MEDIUM, conditional)
`AutoWallsPlannedDryRun.decide` (`WallUpgradeAuthorization.kt:295-311`) calls the same
`authorize`, which is correct today *because* real taps are globally disabled. `authorize`
takes no `allowTapping`/`allowWallTapping` input, so the moment the UI enables tapping the dry
run will say "would upgrade …" on a request the live path refuses at `GestureAuthority`
(`isScanScroll`/Allow-Tapping gate, `GestureAuthority.kt:307-313`). The file comment claims
the dry run "can never advertise an upgrade the runtime would refuse".

Correction: make the tap-enabled gate an input of `authorize` (single source of truth for both
paths), not only of the dispatch layer.

---

## 2. Test-suite findings

* `WallReconciliationTest.kt:218-225` **asserts the A1 phantom-inventory behaviour** as
  expected (`mapOf(14 to 402)`). Fixing A1 requires changing this test; that is a deliberate
  correction of an incorrect expectation, not a weakening of a gate.
* `WallReconciliationTest.kt:169-178` asserts A3 ("counted as one piece"). Same treatment.
* No test covers: duplicate verified records (A4), `scanId == 0` (A5), `preferredLevels`
  pointing at an ineligible level, two aggregates competing for the same absorbed level, an
  aggregated row plus an independent row at the absorbed level (A2), cross-scan plan reuse
  (A5/A7).
* `WallUpgradeAuthorizationTest` is otherwise strong: one-check-per-test, every failure path
  named, dry-run parity asserted.

---

## 3. Hypothetical risks (not confirmed defects)

* With no production callers, a UI wiring mistake (e.g. passing a user-editable
  `requiredScreenState`) could bypass the screen check. Pin the constant at the call site.
* `WallSelection.rank` returns an empty list when nothing is eligible; `WallPriorityQueue`
  already filters to eligible items before ranking, so no item can be silently dropped — but
  the ordering is only as deterministic as `listIndex`, which the scanner renumbers on merge
  (`WallMenu.merge`), so an ordering tie between two levels with equal price is resolved by
  the *pre-merge* index. Deterministic, but worth pinning in a test.
* Constructor-provided `WallTriggerConfig` reserves are per-request; nothing prevents the
  caller from reusing one request object for several upgrades (see A7).

---

## 4. Verdict and integration preconditions

**Stage C is safe to integrate into the UI only after A1, A2, A3, A4 and A5 are corrected.**
A1/A4 corrupt the inventory model itself, A2/A3 make the display confirm a distribution the
live screen never showed, and A5 is an open door on the scan-binding rule the design relies on.
A6–A9 should be closed at the same time because they are all cheap once the request object
grows a reconciliation + freshness + spend input.

Required before UI integration:
1. `expectedAfterVerified` never exceeds the imported inventory; clamp is symmetric.
2. Aggregation only absorbs levels with no independent live row; observed statuses are never
   overwritten.
3. Unreadable counts contribute no per-level pieces.
4. Verified records are idempotent per attempt.
5. Scan binding requires equal, non-zero ids.
6. `authorize` refuses on `VillageReconciliation.uncertain`/incomplete coverage.
7. One call site per screen, one plan per scan, `requiredScreenState` pinned to
   `GameState.UPGRADE_PANEL.name`.

Nothing in this review required touching a device, GestureAuthority, the tap gate or any
safety abort.