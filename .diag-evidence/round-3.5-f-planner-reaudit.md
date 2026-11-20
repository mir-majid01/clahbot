# Round 3.5 — Task F: re-audit of Village Planner defects A1–A9

Date: 2026-11-19
Method: read-only inspection of the current working tree (branch
`round3.5-next-update`, HEAD `7717a46` + uncommitted work), then a line-by-line
comparison with the defects recorded in
`.diag-evidence/round-3.5-c-adversarial-review.md`.

**Boundary:** `app/src/main/java/com/clahbot/walls/village/` and
`app/src/test/java/com/clahbot/walls/village/` are owned by the Village Planner
agent. They were **not edited, moved, duplicated or reformatted** by this
change set. No planner test was added or changed. Everything below is a
finding for that owner plus the exact integration gate this agent applies.

**Result: none of A1–A9 is fixed in the current tree.** Every defect still
reproduces against the source as it stands. Nothing in this round may treat the
planner as authorising a tap.

| # | Defect | Current source | Status |
|---|--------|----------------|--------|
| A1 | Verified history invents pieces | `WallReconciliation.kt:115-136` | **open** |
| A2 | Aggregation overwrites a live row's status | `WallReconciliation.kt:213-251` | **open** |
| A3 | Unreadable count becomes one fake piece | `WallReconciliation.kt:187-195` | **open** |
| A4 | Verified event can decrement twice | `VillageProfileRepository.kt:173-193` | **open** |
| A5 | Scan binding fails open when an id is 0 | `WallUpgradeAuthorization.kt:120-125` | **open** |
| A6 | Authorization ignores reconciliation/coverage/uncertain | `WallUpgradeAuthorization.kt`, `WallPriorityQueue.kt:101-103` | **open** |
| A7 | No freshness / cumulative-spend / latest-scan check | `WallUpgradeAuthorization.kt:126-159` | **open** |
| A8 | Row identity can collide between equal rows | `WallDiscovery.kt:289-301` | **open** |
| A9 | Dry-run/live parity gap for the tap gate | `WallUpgradeAuthorization.kt:295-311` | **open** |

---

## A1 — `expectedAfterVerified` can exceed the imported inventory

Current code still computes per level:

```kotlin
val raw = from - promotedAway + promotedIn
if (raw < 0) notes += "...clamped to 0"
val clamped = raw.coerceAtLeast(0)
```

The clamp is local to the source level, while the same `promotedAway` is still
added as `promotedIn` to `level + 1`. Reproduction unchanged: TH13 fixture
(300 pieces) with `verifiedUpgrades = mapOf(13 to 400)` yields
`mapOf(14 to 402)`. `expectedTotal = 402` exceeds the import.

Required before integration: either clamp `promotedAway` to `from` **before**
computing `promotedIn`, or return `Unknown/uncertain` instead of counts when
`verified > imported`. `expectedTotal` must never exceed
`importedByLevel(...).values.sum()`.

Suggested owner tests (not added here):
- `verified history beyond the import never invents pieces`
- `expected total never exceeds the imported total`

## A2 — Aggregation absorbs a level that has its own live row

Current code still does:

```kotlin
if (excess == 0 && covered.isNotEmpty()) { aggregated += level; absorbed += covered }
...
for (level in absorbed) raw[level] = LevelStatus.ABSORBED_BY_AGGREGATION
```

`absorbed` is never filtered by `liveByLevel.containsKey(level)`, and the final
assignment overwrites whatever status that level had (`LIVE_LOWER`,
`UNEXPECTED_LEVEL`, …). The TH13 reproduction (row 13 count 12 + row 14 count 1
against expected 10@13 + 2@14) still turns level 14's observed shortfall into
"absorbed".

Required: absorb only a level with no independent live row; never overwrite a
status derived from an observed count; absorbed levels keep `liveDetected = null`.

Suggested owner tests:
- `an aggregated row never absorbs a level that has its own live row`
- `aggregation does not overwrite an observed shortfall`

## A3 — An unreadable count is converted into one piece

Current code still does:

```kotlin
if (count == null) { coverageComplete = false; notes += "...counted as one piece" }
val pieces = (count ?: 1).coerceAtLeast(1)
liveByLevel[row.level] = (liveByLevel[row.level] ?: 0) + pieces
```

A `Wall x N` row whose count OCR failed is still counted as exactly one piece,
which can produce a false `MATCH` at a level that genuinely holds one piece.
Zero counts are still coerced to 1 as well.

Required: an unreadable count contributes nothing to `liveByLevel` /
`liveDetectedTotal` and cannot produce `MATCH`; carry it as uncounted evidence
with `coverageComplete = false`. Do not coerce a zero count to 1.

Suggested owner tests:
- `an unreadable count never confirms a per-level match`
- `a zero count is not turned into one piece`

## A4 — A verified upgrade can be counted twice

`recordUpgrade` still appends a record and unconditionally increments
`verifiedUpgrades[fromLevel]` for every `verified:` verdict. There is no attempt
id, no "already recorded" check and no re-derivation from `history`. A retried
verification callback or a replayed record moves two pieces.

Required: a stable attempt/event id per verified upgrade, with a repeat record
being a no-op (and `verifiedUpgrades` derivable from history so the two cannot
drift).

Suggested owner tests:
- `recording the same verified attempt twice advances progress once`
- `verified counters match the verified history entries`

## A5 — Scan binding still fails open when either id is 0

```kotlin
check("scan binding",
    plan.scanId <= 0L || report.scanId <= 0L || plan.scanId == report.scanId, ...)
```

A default-built plan (`scanId = 0`) or an old persisted report (`scanId = 0`)
still passes. Required: `plan.scanId > 0 && report.scanId > 0 &&
plan.scanId == report.scanId`.

Suggested owner tests:
- `a plan without a scan id cannot authorize`
- `a report without a scan id cannot authorize`
- `two different scan ids cannot authorize`

## A6 — Authorization ignores reconciliation, coverage and uncertainty

`UpgradeAuthorizationRequest` still has no reconciliation/coverage field;
`authorize` never consults `VillageReconciliation`, `report.bottomReached`,
`report.scanNote` or the partial-row counts. `WallPriorityQueue.plan` still only
adds a note for `progress.uncertain` and still produces an eligible `head`.

Required: add the reconciliation verdict (or at least `uncertain`,
`coverageComplete`, `bottomReached`) to the request and refuse on any of them;
make `head` ineligible when progress is uncertain.

Suggested owner tests:
- `authorization refuses an uncertain reconciliation`
- `authorization refuses an incomplete scan`
- `an uncertain profile produces no eligible head`

## A7 — No freshness, latest-scan or cumulative-spend check

`report.at` is still never compared with now; nothing proves the report is the
latest scan; the reserve is recomputed from the same frozen balance on every
authorization. Two authorizations from one captured balance both pass.

Required: an explicit freshness input (observation time + age budget), a
per-session spend ledger decremented per authorized upgrade, and the scan-id
binding from A5.

Suggested owner tests:
- `a stale observation cannot authorize`
- `two authorizations cannot spend the same balance twice`

## A8 — Row identity is a content hash

`WallCandidate.id` still appends `:I$rowIndex` only when `level == null`;
otherwise it is title + level + count + price + currency. Two identical wall
groups therefore share an id, and `report.selected?.id == row.id` cannot tell
them apart.

Required: include list position (viewport + listIndex) in the identity, or
compare the full candidate (level, price, count, listIndex), before any tap.

Suggested owner tests:
- `two identical rows have different identities`
- `authorizing a different row with equal content is refused`

## A9 — Dry-run/live parity gap for the tap gate

`AutoWallsPlannedDryRun.decide` still calls `authorize`, and `authorize` still
takes no `allowWallTapping` input. Today the dry run is truthful only because
real taps are globally disabled. The file's claim that the dry run "can never
advertise an upgrade the runtime would refuse" is therefore conditional on
that global switch.

Required: make the tap-enabled gate an input of `authorize` (single source of
truth for both paths), not only of the dispatch layer.

Suggested owner tests:
- `the dry run refuses exactly what the live tap gate refuses`
- `tap gate off blocks authorization even when every other check passes`

---

## Integration gate this agent applies meanwhile

- `WallBuilderAuthority.canAuthoriseUpgrade` accepts only planner-`Known`
  regular-builder numbers; today the runtime passes `Unknown`, so the panel
  says "upgrades blocked" and no upgrade path is eligible.
- The scanner remains scan-only: no wall-row, piece, quantity, upgrade or
  confirm tap exists in this change set, and `allowTapping` is never turned on
  by the new code.
- `WallUpgradeAuthorization.buildersConfirmed` cannot be satisfied from OCR or
  from a guessed JSON count; it stays a manual planner/user input.
- `AutoWallsPlannedDryRun` is not wired to the UI, so its parity gap cannot
  advertise anything to a user in this build.

## Cross-agent requests

1. Correct A1–A5 first (inventory model + scan binding); they are the ones that
   corrupt data. A6–A9 are cheap once the request object grows reconciliation,
   freshness and tap-gate inputs.
2. Supply the `BuilderAvailabilitySource` described in
   `round-3.5-builder-json-interface.md`.
3. Give `WallUpgradeRecord` the idempotent event id required by A4 and by the
   stage-9 update in `round-3.5-upgrade-workflow-design.md`.
4. When those land, this agent will re-run the boundary tests and only then
   remove the OCR-as-authority presentation path.
