# Current-inventory snapshot export — proposal

Status: implemented as a pure generator (`VillageInventorySnapshot`), one
repository method (`currentInventorySnapshot`) and tests. **Not wired to a UI
button and not re-importable.**

## Problem

The planner has three inventory states:

1. **Original imported JSON** — immutable source snapshot (`originalJson`).
2. **Expected inventory** — source counts adjusted by the verified progress
   ledger (`WallInventoryMath.expectedAfterVerified`).
3. **Live detected inventory** — the latest complete scan
   (`VillageReconciliation`).

The existing *Export JSON* action intentionally returns state 1. That is the
right behaviour for a source-of-truth backup, but it cannot express state 2, so
external tools and support reports cannot see what the app believes the village
looks like after confirmed upgrades.

## Design

- Schema `clahbot-inventory-snapshot/1`, generated on demand.
- Contains `source` (imported/export timestamps and the byte size of the
  original JSON, never its content), `expected` (per-level pieces after verified
  upgrades, total, max wall level, pieces already at max, remaining) and
  `ledger` (verified map, total, history events with `source` = automated or
  manual).
- Derived only: no write to `village_profiles.json`, no change to
  `originalJson`, no device access.
- Not accepted by `VillageExportParser`, so re-importing it fails validation and
  cannot replace the source or reset the ledger.

## Implementation proposal (UI)

1. Add a second overflow item, **Export current inventory**, next to
   **Export JSON** (the latter stays labelled as the original source).
2. Use the same `CreateDocument("application/json")` launcher with the text
   from `repository.currentInventorySnapshot(tag)`.
3. Show the derivation timestamp and `remaining` in the success notice.
4. Keep the two files distinct by name, e.g. `#TAG-inventory-<date>.json`.

This keeps the source export untouched and gives support/archival flows a
readable, non-authoritative view. Enabling the button is a UI-only change; the
model and its tests already exist.