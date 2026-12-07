# Round 4.3 — Stage 0 diagnosis

Two defects were investigated on the real worktree before any edit. Every claim
below cites the code that produces it; nothing here is inferred from a
screenshot alone.

Worktree: `.worktrees/integration` (`integration/ui-scanner-planner` @ `effe9c2`).
Round 4.2 work is uncommitted and was not touched during this inspection.

---

## Diagnosis 1 — why "Approve one wall" is faded, and why the reason is wrong

### What the user sees

The button is dimmed (alpha `0.55`) and the hint under it gives a reason that
does not always match the real blocker. In the reported case it said the Gold
and Elixir counters were unreadable and that builders were unknown, while the
scan itself had found no eligible target.

### The actual control flow

`FloatingMenuService.refreshAutoWalls()` (line ~1214) reads the persisted scan
and enables the button only when **three** independent conditions hold:

```
isEnabled = config.enabled && !running && approvalRefusal(scan) == null
alpha     = if (isEnabled) 1f else 0.55f
```

`approvalRefusal()` (line ~2116) is a **UI-side reimplementation** of the
authorization rules. It refuses on, in order:

1. no scan;
2. scan age `< 0` or `> AutoWallsRuntime.APPROVED_SCAN_MAX_AGE_MS` (120 s);
3. no `selected` row (then it falls back to `report.reason`);
4. `selected.state != IDENTIFIED`;
5. `selected.price <= 0`;
6. currency not `gold`/`elixir`;
7. `selectedAffordable != true` — note this collapses **unknown** and **false**
   into one message: "not affordable (or its cost is unknown)";
8. no active profile, or `report.profileTag` mismatch;
9. `builderFree == null`, then `builderFree <= 0`.

The run that actually taps does **not** use this list. It builds an
`UpgradeAuthorizationRequest` and calls
`WallUpgradeAuthorization.authorize()` (`WallUpgradeAuthorization.kt:109`),
which evaluates **30+** checks, including things `approvalRefusal` never looks
at:

- scan id and live-session binding (`scan binding`, `live scan session binding`);
- report/session timestamp binding and freshness against
  `VillageProfileRepository.MAX_LIVE_SCAN_AGE_MILLIS`;
- reconciliation presence, tag, scan id, session id, coverage completeness,
  stale import and uncertain inventory;
- `profile progress consistent` and `upgrade history consistent`;
- `scan reached bottom`, `frame captured`, `game foreground`;
- known and safe screen state plus the expected `UPGRADE_PANEL`;
- the row being the **planned source row** (id + list index + count) and the
  queue's eligible head;
- `cost matches queue`, `resource matches queue`, row confidence;
- the session spend ledger, its session binding, a stable upgrade event id, and
  idempotency (`upgrade event not already spent`);
- live balance **and staleness**, threshold, cumulative reserve, session and run
  upgrade limits;
- `wall tapping allowed`, `builder confirmed`, `no Goblin-builder offer`.

### Root cause

There are two different rule sets:

- the **hint** is derived from a short, UI-local guess;
- the **tap** is gated by the long, authoritative decision.

So the hint can be silent about the true blocker (e.g. "scan did not prove that
it reached the bottom", "no live-session spend ledger was supplied",
"reconciliation incomplete") while naming a symptom that is merely the first
item the local list happens to check. It also cannot distinguish "not
affordable" from "affordability unknown", and it never shows the actual
`blockReason` the authorization produced.

The fade itself is therefore **not a rendering bug**: the button is correctly
disabled when the pipeline is not ready. The defect is that the *explanation*
is not the authorization result, so the user cannot tell what to fix.

### Fix direction (Stage 4)

Compute one readiness object from the **same** `WallUpgradeAuthorization`
inputs the approved run will use, and render its `blockReason` (plus the names
of failed checks) in `tvWallApproveHint`. Enable the button only when that
decision is `allowed`. If the inputs cannot be assembled, stay disabled and say
which input is missing (fail-closed). One wall per approval, no retry after an
uncertain result, and no new dispatch path — `GestureAuthority` stays the only
dispatcher.

---

## Diagnosis 2 — the scan popup, slow OCR, and how the end of the list is decided

### What the user sees

The result surface is a dense paragraph: list state, row counts, viewport
count, the planner pick, an affordability word, a Gold/Elixir line, target and
reacquire lines, then raw diagnostics behind "View details". A user cannot see
which wall levels were found, which are eligible, where they rank, or how many
of each the current balance could actually buy. Unknown fields are counted
(`identified/partial/uncertain`) but not shown per row.

### Where the text comes from

`scanReportText()` (`FloatingMenuService.kt:1449`) concatenates:

- `tvWallReport` = `compactScanHeadline(scan)` — one line;
- `tvWallBuilders` = `builderReportText(scan)`;
- `tvWallDiag` = the full `scanReportText` paragraph, only when details are
  open.

There is no per-level inventory model between `AutoWallsScanReport` and the
view. `affordableGold`/`affordableElixir` are **counts of affordable walls**
(`AutoWallsScan.affordableWalls`), not a per-row "max affordable" value, and
`selectedAffordable` is nullable (unknown ≠ zero) but is rendered as one of
three words without the reserve inputs that produced it.

### Why the scan is slow (measured structure, not a guess)

`AutoWallsDevice.observe()` runs, on **every** capture:

1. `ClahAccessibilityService.captureGameFrame()`;
2. a full-frame `reader.page(bitmap)` OCR pass;
3. `engine.inspect(...)` (screen classification);
4. `enrichLines(...)`: up to `MAX_FIELD_REREADS = 6` extra **3× upscaled**
   OCR passes for missing level/price fields, plus a builder-strip re-read when
   fewer than 2 fractions were read;
5. a `panelProfile(...)` bitmap downsample for movement.

The scanner then calls `observeAgain()` on the **same unchanged screen**:

- `readBalances()` takes up to `BALANCE_SAMPLES` captures (line ~1430);
- `readBuilders()` takes up to `BUILDER_RECAPTURES` captures (line ~1387);
- the dry-run re-acquisition takes another (`AutoWallsRuntime` ~598).

Each duplicate capture repeats steps 2–4 in full, even though the frame did not
change. That repeated OCR is the dominant latency, not the gesture.

### How the bottom is decided today

The traversal is already multi-indicator and conservative
(`WallListTraversal.kt`, `AutoWallsScanner.scanList`):

- movement is decided by **positional anchors** (normalised row text + 8 px
  band) with the **visual profile** (24 mean-luminance bands of the panel) as
  independent corroboration; anchors govern on disagreement
  (`compareMovement`, line ~289);
- `NO_EVIDENCE` (blank/unreadable capture) never counts as movement **and**
  never counts toward the bottom (line ~1167);
- bottom requires `unchangedScrolls >= 2` **and** a measured panel (line
  ~1218), then latches `TraversalState.BOTTOM_CONFIRMED` and refuses any
  further swipe (line ~1099);
- the restore swipe runs in `NonCancellable` (`finally`, line ~1256).

So the previous "two empty frames = bottom" defect is already fixed. What is
still weak:

1. **Fixed settle sleep.** Every scroll calls `device.wait(SCROLL_SETTLE_MS)`
   (500 ms, `AutoWallsDevice` line ~722). It is an arbitrary constant, paid on
   every scroll, and it is neither measured nor adapted to when the list
   actually stopped.
2. **No retry on `NO_EVIDENCE`.** A single blurry frame after a scroll is
   recorded as "no evidence" and the loop moves on; the scan may then need an
   extra full swipe (and another 500 ms) to recover the same position.
3. **Two indicators only.** If anchors say "unchanged" and pixels disagree
   (animation, loot cart, particle), anchors govern and the bottom is
   accepted. There is no third, independent signal (e.g. the scrollbar thumb at
   the panel's end) to corroborate or veto.
4. **No frame reuse.** Identical consecutive captures re-run OCR (see above).

### Fix direction (Stage 2)

- Pure, testable `FrameFingerprint` / stable-row cache: identical frames reuse
  the previous OCR lines; changed frames re-read only changed row bands, within
  a bounded budget.
- Replace the fixed settle with a bounded **settle poll** driven by frame
  comparison, and allow exactly one bounded re-capture when a post-scroll frame
  yields `NO_EVIDENCE`.
- Add a third bottom indicator (scrollbar thumb at the measured panel's end) to
  `BottomEvidence`; `BOTTOM_CONFIRMED` still requires a measured panel and at
  least two agreeing indicators, and `NO_EVIDENCE` still proves nothing.
- Log real measurements (`ocrMs`, `reused`, `settleMs`, indicator values) so
  the report can state what improved on device instead of inventing it.

---

## Constraints carried into implementation

- `GestureAuthority` remains the only gesture dispatch point; no ADB, no
  pyminitouch, no second AccessibilityService, no parallel queue.
- Unknown OCR stays `Unknown`; it is never coerced to `0` or to "affordable".
- Different levels are never merged by price; a level alone is never an
  identity.
- Disabled modules must not dispatch anything, and their saved data is kept.
- No new unattended/bulk/Gem upgrading; upgrade taps stay off during this
  validation phase.
- No physical-device validation has been performed yet; this document only
  diagnoses code.
