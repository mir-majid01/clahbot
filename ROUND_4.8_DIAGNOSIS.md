# AutoClash — Round 4.8 Physical-Video Diagnosis & Root-Cause Analysis

- **Evidence inspected**: `C:\Users\HP\Desktop\clahBOT\recordings\Screen_Recording_20261206_132122.mp4` (`343.90s`, `2400x1080`, `59.38 fps`, `aac 48kHz mono`) including direct audio narration and full-resolution (`2400x1080`) frame inspection (`h_018.png` through `h_310.png`).
- **Workspace audited**: `C:\Users\HP\Desktop\clahBOT\.worktrees\integration` (`branch: integration/ui-scanner-planner`).

---

## 1. What Worked on Physical Device (`Infinix_X6876`, Android 16)

1. `Run now` successfully classified `HOME`, tapped the `Build` button (`00:18`), and entered `Buildings & Heroes`.
2. Single-stroke gesture scrolling from Round 4.7 worked reliably on hardware: the scanner scrolled down smoothly past `Wall x 30` (target badge `17`, `5,000,000` elixir) all the way to the bottom (`Bomb 40,000` / `Crafting Station`), then scrolled back up cleanly without `GestureResultCallback.onCancelled`.

---

## 2. Defects Observed & Root Causes Traced

### Issue 1 — Scan stopped at viewport 12 even at the real list bottom (`Approve one wall` stayed `LOCKED`)
- **Symptom (`01:23..01:41`)**: Scrolling reached the real bottom (`Bomb 40,000` / `Crafting Station`), then stopped immediately and reported `"Scan incomplete — bottom not confirmed / stopped after 12 viewports without reaching the bottom"`.
- **Root cause**:
  - `WallMenu.MAX_VIEWPORTS` was still `12` (`WallMenu.kt:31`), whereas Round 4.6 reduced scroll travel to `WallListTraversal.MAX_SWIPE_TRAVEL_FRACTION = 0.40f`.
  - At `40%` travel per swipe, a long `Buildings & Heroes` list reaches the bottom around viewport 12–15, leaving no budget for the `2` unchanged-position confirmation checks (`BOTTOM_UNCHANGED_SCROLLS = 2`).
  - `AutoWallsScanner.scanList()` checked `if (viewports >= WallMenu.MAX_VIEWPORTS)` (`viewport-cap`) before confirming the bottom.
  - Closely related budgets (`AutoWallsScanner.MAX_SCROLL_ATTEMPTS = 26`, `MAX_DISCOVERY_SCROLLS = 10`, `AutoWallsRuntime.APPROVED_MAX_SCROLLS = 6`, `APPROVED_TOTAL_SCROLLS = 14`) were also undersized for `40%` scroll strides.

### Issue 2 — Multi-viewport scan erased verified balances back to `"read once - not independently verified"`
- **Symptom (`01:41..04:15`)**: Despite capturing 12 distinct viewports with crisp HUD balances (`Gold 21,353,247`, `Elixir 26,000,000`), the overlay reported both as `(unverified)` and `WallApprovalGate` blocked with `"Blocked — live balance verified: elixir 26,000,000 read once - not independently verified"`.
- **Root cause**:
  - `AutoWallsScanner.scanList()` initially verified balances on viewport 1 via `readBalances()`, then on every scrolled viewport `2..N` executed `counters = next.counters(counters)` (`AutoWallsScanner.kt:1253`).
  - `next.counters(counters)` invokes single-frame `WallCounters.read(...)` followed by `WallCounters.carry(current, previous)` (`WallCounters.kt:378-387`), where `current.goldVerified` and `current.elixirVerified` are always `false` — unconditionally overwriting `READABLE_AND_VERIFIED` back to `READABLE_BUT_UNVERIFIED` on any scan with `viewports >= 2`.
  - Additionally, `AutoWallsScanner.scanList()` did not accumulate non-cached live counter readings across viewports `2..N` into `WallCounters.agree(...)`.

### Issue 3 — Live builder count (`0/5`) reported `"Builders: uncertain · Goblin offer: unknown"` on every viewport
- **Symptom (`00:20..01:41`)**: Bottom-right `0/5` regular builder slot (plus `0/1` helper and `0/1`) was clearly visible in `strip_042.png` (`2400x1080`), yet the scanner reported `Builders: uncertain`.
- **Root causes**:
  1. **Scale gap in `BuilderFaceSearch.kt`**: `SCALES = [0.85, 1.0, 1.15]` and `PORTRAIT_SCALES` previously started at `3.0f` (`[3.0..5.2]`). On `2400x1080` frames, when padded OCR `badgeHeight >= 30` (`baseSide >= 39`), `1.15x` capped at `~45 px` while `3.0x` started at `~117–135 px`, skipping right over the actual `~108–120 px` portrait builder face icon.
  2. **Premature recapture stop in `AutoWallsScanner.readBuilders` and `AutoWallsRuntime.readBuilderEvidence`**: Both used `while (!readings.last().isDecisive && attempt <= BUILDER_RECAPTURES)`. When sample 1 was `UNCERTAIN` and sample 2 was `DECISIVE`, the loop exited immediately with `[UNCERTAIN, DECISIVE]` (`1` decisive sample `< 2`), which `BuilderDetection.majority` rejects back to `UNCERTAIN` without taking sample 3.
  3. **Stale baseline precedence in `AutoWallsScanner.scanList`**: Updating `builder` from viewport `2..N` required `nextBuilder.confidence >= builder.confidence`, allowing a higher-confidence `EVIDENCE_RETAINED` baseline to block a genuine lower-confidence `EVIDENCE_LIVE` reading.

### Issue 4 — Row summary (`can buy 5`), balance summary (`'n` / `null`), and gate blockers contradicted each other; tiny nested details scroll
- **Symptom (`01:41..04:15`)**:
  - Row summary showed `can buy 5` alongside `"affordability unknown (elixir 26000000 read once - not independently verified)"`.
  - `FloatingMenuService.balanceLine()` rendered `"Gold 21,353,247 (unverified) 'n 0 walls"` (`→` `U+2192` rendered corruptly on the device font and interpolated `null` verbatim as `null walls`). `DashboardAutoWalls2.balancesText()` had the same `→` + unverified wall-count display issue.
  - `wallDiagScroll` in `overlay_controller.xml` was only `120dp` tall inside an outer `ScrollView`, making touch scrolling difficult on `2400x1080`.

### Issue 5 — Live Clash selected-wall action dock vs assumed confirmation modal (critical end-of-flow mismatch)
- **Evidence (`04:21..05:20`, `h_262.png`, `h_290.png`, `h_302.png`, `h_310.png`)**:
  - Tapping `Wall x 30` (list badge `17` = **target upgrade level**, `5,000,000` elixir) in `Buildings & Heroes` does **not** immediately open an `"Upgrade Wall to Level 17?"` modal with `"CONFIRM"`.
  - Instead, Clash keeps `Buildings & Heroes` open on the right (`Wall x 30` highlighted) and opens a bottom-left **selected-wall action dock** titled **`Wall (Level 16)`** (current level = `expected.level - 1`), showing `Info`, `Select ROW`, `Upgrade MORE`, and three bottom action buttons:
    - `5 000 000` [Gold] `Upgrade`
    - `5 000 000` [Elixir] `Upgrade`
    - `5` [Wall Ring] `Upgrade`
  - Tapping `Upgrade MORE` transitions to **`Wall (Level 16) x 1`** (`Remove Wall`, `Add Wall`) -> **`Upgrade Walls`** (`Cancel` / `Okay`); tapping `Upgrade` when `0/5` builders are free opens **`All builders are BUSY!`** (`Complete the previous building and free up a builder? 314 [Gems]`).
- **Root cause**:
  - `UpgradeConfirmation.validate()` (`UpgradeConfirmation.kt`) only matched modal titles containing `"upgrade"` + `"wall"` + exact `level == expected.level` + `"CONFIRM"` caption, so `AutoWallsMachine.onConfirmation` would fail (`not a wall upgrade dialog`) immediately after `TapRow` on hardware instead of validating the selected-wall dock and stopping at `SAFETY_STOPPED` (`WallConfirmPolicy.FINAL_CONFIRMATION_ENABLED = false`).
  - `AutoWallsSafety` did not explicitly reject `"All builders are BUSY!"` / `"free up a builder"` gem prompts or multi-wall bulk controls (`"Add Wall"`, `"Remove Wall"`, `"Upgrade Walls"`, `"Level L x N"`).
