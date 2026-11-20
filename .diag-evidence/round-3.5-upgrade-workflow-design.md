# Round 3.5 — Wall-upgrade workflow: design and dry-run contract

Status: **design only. Nothing here is implemented, and Run Now stays scan-only.**
No wall row, piece, quantity, upgrade or confirm button is tapped in this change
set. Allow Wall Tapping stays OFF for every test in it.

This document describes the sequence a future, separately authorised stage must
follow. It exists so the scan/reconcile work can be reviewed against the real
transition model instead of an assumption that "tapping a row upgrades it".

## What the game actually does (observed / documented model)

Tapping a wall row is **not** an upgrade. The observed transition is:

1. Row tap → a wall detail/confirmation surface for that wall level appears.
   It offers a quantity selector (one piece or a batch) and shows the price per
   piece and the total.
2. Choosing a quantity and pressing the upgrade control starts construction and
   consumes the displayed resource.
3. A running upgrade shows a timer; gems can speed it up, and unrelated controls
   (speed-up, shop, offers, Goblin builder) sit on the same surfaces.

Therefore the workflow must classify the screen after **every** tap, and must
never treat "the tap landed" as "the wall was upgraded". Gems, speed-ups,
quantity-max controls, the Goblin offer, the Builder's Apprentice and B.O.B are
outside the allowed path.

## The nine stages

### 1. Full scan (`Run Now`, unchanged)

- Open the Build menu only if it is not already open (one navigation tap,
  one-shot permission, never a double-tap).
- Traverse the wall list with the controlled loop: measured panel, positional
  anchors authoritative, visual pixels corroborating, terminal bottom latch.
- A scan that does not prove the bottom is **incomplete**, never "no walls".

Output: a persisted `AutoWallsScanReport` with `scanId`, rows, balances,
`bottomReached`, `scanNote`, per-row confidence and currency.

### 2. Reconcile with the imported JSON (planner-owned)

- Call the planner's reconciliation with the scan rows, the active profile and
  `scanComplete = report.bottomReached`.
- Reconciliation decides: expected inventory per level, live-detected per level,
  `coverageComplete`, `staleImport`, `uncertain`.
- A discrepancy, stale import or incomplete coverage makes the plan **uncertain**;
  an uncertain plan may be *previewed* but may not authorise an upgrade.
- A builder count of `Unknown` blocks the plan here (see
  `round-3.5-builder-json-interface.md`).

### 3. Eligible plan + dry-run preview

- Build the priority queue from the reconciled inventory and the user's order.
- Produce the dry-run decision with the **same** authorization function the live
  path will call, plus the tap-gate input:
  - `allowWallTapping` (must be true for a live step, false for a dry run),
  - `builderAvailability` (Known with a free regular builder),
  - scan freshness, cumulative spend, and the reconciliation verdict.
- The preview names the target row, level→level, pieces, price and currency, or
  the first blocking check. It never claims an upgrade will happen when the tap
  gate is closed.

### 4. Return to the exact row via visual anchors

- Re-scan or scroll back using the same measured panel and the anchor identity
  recorded for the target row.
- Position is accepted only when the anchor set matches the recorded identity at
  the expected vertical band. Pixel similarity corroborates but never overrules
  the anchors.
- No row is tapped on a "looks close" match.

### 5. Re-read the row and confirm identity

Immediately before the authorised tap, re-capture and require all of:

- row identity (title + level + count + price + currency) matches the planned
  row, including the list index/position so two identical rows cannot be
  confused (see A8);
- level and count match the plan and the reconciled inventory;
- price and currency match the plan and are affordable against the **live**
  balance read on this capture (not a stale report);
- confidence meets `report.minConfidence`;
- screen is the expected `UPGRADE_PANEL` at ≥ `MIN_SCREEN_CONFIDENCE`;
- profile verification still authorises the session;
- builder availability is `Known` with at least one free regular builder;
- `allowWallTapping` is true and the one-shot permission covers this tap.

Any mismatch aborts with the failed check named. Nothing is tapped.

### 6. Select the upgrade (future stage, separately authorised)

- One tap only, on the row's upgrade control.
- The tap carries the same exclusive `GestureAuthority` session and the specific
  wall-upgrade reason; no direct-dispatch fallback.
- The tap is **not** an upgrade yet. Continue to stage 7 before recording
  anything.

### 7. Classify the next screen

After the tap, capture and classify into exactly one of:

| Class | Evidence | Action |
|-------|----------|--------|
| `WALL_DETAIL` | wall detail with quantity/price, no running timer | select one piece; never "max"; re-check price; one confirm tap |
| `QUANTITY_PROMPT` | quantity selector only | choose exactly one piece; never gems/speed-up |
| `CONFIRM` | explicit confirm control | one confirm tap, only if the price matches the plan |
| `RUNNING` | a construction timer for this wall level | treat as started; go to stage 8 |
| `SHOP_OR_OFFER` | shop/offer/Goblin/Apprentice/B.O.B surface | **abort**, close nothing automatically, record unverified |
| `UNKNOWN` | insufficient evidence | **abort**, no further tap |

Tapping a row that produces `SHOP_OR_OFFER` or `UNKNOWN` is a failed attempt that
must not be retried in the same session.

### 8. Verify the state and resource change

- Re-read the wall list row: the piece count at the source level must decrease by
  exactly one and the destination level must increase by exactly one (or the row
  must show the expected running state), and the resource balance must decrease by
  the confirmed price.
- If the list row still looks unchanged and the balance did not move, the outcome
  is **unverified** — record it, do not retry, do not advance progress.
- If the balance moved but the row cannot be read, the outcome is unverified with
  the observed balance delta named.

### 9. Update the repository exactly once

- Persist a single verified event per confirmed upgrade, carrying an idempotent
  event id (profile tag + wall level + piece ordinal + scan/batch id + verified
  timestamp) so a retry or a repeated callback cannot decrement the inventory
  twice (see A4).
- Only a `verified:` verdict advances `WallProgress`.
- The import snapshot (`originalJson`) is never mutated.

## Explicit non-goals

- Run Now does not tap a wall row, choose a quantity, confirm, speed up, or spend
  gems in this round.
- No assumption that a row tap upgrades the wall; the transition table above is
  the contract.
- No automatic recovery from `SHOP_OR_OFFER`; that is a hard abort.
- No second profile store and no JSON parsing outside the planner.

## Open planner-owned prerequisites

1. `BuilderAvailability` interface (see the interface request).
2. `WallUpgradeRecord` needs the idempotent event id used in stage 9.
3. `WallUpgradeAuthorization` needs the reconciliation/coverage/uncertain,
   freshness/cumulative-spend and `allowWallTapping` inputs (A5–A7, A9).
4. Reconciliation must stop inventing pieces and stop overwriting live rows
   (A1–A3).
