# Round 3.6 Final Report — Wall-row recognition and screen-state continuity

**Branch:** `round3.5-next-update` (HEAD `7717a46`), all work uncommitted, not pushed.
**Date:** Fri Nov 20 2026

---

## 1. Exact root cause(s)

### Root cause 1 — Wall-row recognition failure (split / symbol-variant titles)

`WallDiscovery.wallRowsOf()` tested each OCR line independently against the strict
title regex `^wa[l1i]{1,3}x(\d{1,4})$`. When OCR split a wall title across two
lines (e.g. `"Wall x"` + `"317"`), neither fragment matched on its own and the
entire row was dropped. The same applied to the multiplication symbol `×`:
`normalize()` strips non-letter/digit characters, so `"Wall × 317"` became
`"wall317"` — no `x` between `"wall"` and the digits — and the regex rejected it.
A visibly present row such as `"Wall x 30"`, level 17, 5,000,000 elixir was
therefore missed entirely by the discovery pass.

The device evidence confirms the pipeline can see trap/building rows but miss
wall rows: the diag manifest `diag-20261117-134852-693` frame-1 OCR lists
Hidden Tesla x5, Mortar x4, Spring Trap x2, Giant Bomb x5, Air Bomb, etc., but
no `Wall x N` row, while the corresponding screenshot shows `Wall x 317` plainly
visible at the bottom of the Buildings & Heroes panel.

### Root cause 2 — False `UPGRADE_PANEL` screen-state abort

`AutoWallsScanner.scanList()` computed `confidentChange` as:

```kotlin
frame.observation.state != first.observation.state &&
frame.observation.confidence >= CONFIDENT_SCREEN_STATE
```

This treated **any** state label change as a transition. `HOME` and
`UPGRADE_PANEL` are compatible descriptions of the same open Buildings & Heroes
panel — the engine may label one frame `HOME` and the next `UPGRADE_PANEL`
(or vice versa) depending on OCR quality. A confident re-classification between
these two states aborted the scan with `"screen changed mid-scan
(UPGRADE_PANEL phase=WALL_LIST_VISIBLE)"` even though the frame's own evidence
(header + wall rows) proved `WALL_LIST_VISIBLE`.

### Root cause 3 — No explicit scan-outcome reporting

`AutoWallsScanReport` had no `ScanOutcome` field, so callers could not
distinguish rows detected / verified-empty / wall-like-but-uncertain / partial /
screen-abort / bottom-unconfirmed / unreadable. A failed recognition could
report zero rows without saying why.

---

## 2. Files / methods changed

| File | Change |
|------|--------|
| `app/src/main/java/com/clahbot/walls/WallDiscovery.kt` | `wallRowsOf()` now falls back to combining split title fragments: finds the line containing `"wall"`, extends forward/backward with continuation lines (short digit count, `"x"`, `"xN"`) only when spatially consistent (continuation lines are not to the left of the title, where level badges live), and tests the combined string against `WALL_TITLE`. Excluded titles (`wallring`, `wallbreaker`, `wallwrecker`, `walls`) still reject because `isWallTitle` applies the excluded-titles check to the combined string too. `normalize()` now converts `×` → `x` before lowercasing+filtering, so `"Wall × 30"` normalizes to `"wallx30"` and matches. |
| `app/src/main/java/com/clahbot/walls/WallMenu.kt` | `normalize()` also converts `×` → `x`, keeping `wallTitles` counting and header inspection in step with `WallDiscovery`. |
| `app/src/main/java/com/clahbot/walls/AutoWallsScanner.kt` | `confidentChange` now additionally requires `frame.observation.state !in LIST_COMPATIBLE_STATES` where `LIST_COMPATIBLE_STATES = {HOME, UPGRADE_PANEL}`. A label change between those two compatible states no longer aborts; genuine transitions (POPUP, BATTLE, RESULTS, LOADING, NOT_CLASH) still abort. `analyzeScan()` call site now passes `movementObserved` and `stopReason`. |
| `app/src/main/java/com/clahbot/walls/AutoWallsScan.kt` | Added `ScanOutcome` enum (`ROWS_DETECTED`, `PARTIAL_SCAN`, `WALL_LIKE_UNCERTAIN`, `VERIFIED_EMPTY`, `UNREADABLE`, `SCREEN_ABORT`, `BOTTOM_UNCONFIRMED`). Added `outcome` field to `AutoWallsScanReport`. Added private `computeOutcome()` with priority-ordered evaluation: screen-abort first, then identified-rows (complete vs partial), then wall-like-but-uncertain, then verified-empty, then unreadable, then bottom-unconfirmed. `analyzeScan()` accepts `movementObserved` and `stopReason` parameters (both defaulted). |
| `app/src/test/java/com/clahbot/walls/WallDiscoveryTest.kt` | Added 6 tests: split title across two lines (`"Wall x"` + `"317"`), split with `x` on the count line (`"Wall"` + `"x 317"`), merged double title rejected, multiplication symbol `×` accepted, lowercase OCR confusion (`wa11`), excluded titles still excluded with combined lines. |
| `app/src/test/java/com/clahbot/walls/AutoWallsScannerTest.kt` | Added 8 tests: HOME→UPGRADE_PANEL does not abort, UPGRADE_PANEL→HOME does not abort, genuine POPUP still aborts, plus 5 ScanOutcome tests (ROWS_DETECTED, PARTIAL_SCAN, WALL_LIKE_UNCERTAIN, VERIFIED_EMPTY, BOTTOM_UNCONFIRMED). |
| `app/src/test/resources/walls/` | 6 real device wall-capture images copied from `newimages/wall-captures/` as image-based fixtures. |

No files in `app/src/main/java/com/clahbot/walls/village/` (Agent 2's planner package) were modified.

---

## 3. Why the fix generalises without special cases

### Split titles
The fix does not hardcode any particular split pattern. It works for any visual
row where OCR emits the `"wall"` word on one line and continuation fragments
(count, `"x"`, `"xN"`) on adjacent lines in the same row, regardless of how many
fragments or their order (forward and backward extension). The spatial filter
(badge lines on the left are never folded into the title) prevents level badges
from being mistaken for counts. Merged double titles (`"Wall x 317 Wall x 50"`)
still fail `WALL_TITLE` on the combined string and are rejected.

### `×` / `x` variants
Converting `×` → `x` in `normalize()` handles every OCR rendering of the
multiplication symbol without touching the regex. `"Wall × 30"`, `"Wall x 30"`,
`"WallX30"`, `"wal1 × 12"` all reduce to the same normalized form and match or
reject consistently.

### Excluded titles
`isWallTitle()` applies `excludedTitles` to the normalized text before the
regex. Combined split fragments of excluded titles (e.g. `"Wall Ring"` split as
`"Wall"` + `"Ring"`) normalize to `"wallring"` and are rejected by the
contains-check, so exclusions hold for split lines too.

### Screen-state continuity
`HOME` and `UPGRADE_PANEL` are declared compatible once, in `LIST_COMPATIBLE_STATES`.
Any future OCR variant that causes the engine to flip between these two labels
on the same open panel is automatically non-aborting. Genuine transitions to
POPUP/BATTLE/RESULTS/LOADING/NOT_CLASH remain aborting. No per-frame or
per-threshold special-casing.

---

## 4. Fixtures / scenarios

### Image-based fixtures (`app/src/test/resources/walls/`)
Six real device wall-capture images copied from `newimages/wall-captures/`:
- `WhatsApp Image 2026-11-10 at 9.23.15 AM.jpeg` — shows `Wall x 317` at level 17, 2,500,000 gold
- `WhatsApp Image 2026-11-10 at 9.23.15 AM (1).jpeg`
- `WhatsApp Image 2026-11-10 at 9.23.16 AM.jpeg` and variants
- `WhatsApp Image 2026-11-10 at 9.29.35 AM.jpeg` and variants

These are documentation/reference fixtures. The automated tests use synthetic
OCR lines (not image OCR), per the requirement that synthetic tests do not prove
real-device accuracy.

### Device evidence (`.diag-evidence/device-pull/files/diag/diag-20261117-134852-693/`)
`manifest.json` with 3 captures showing:
- frame-1: `state=UPGRADE_PANEL conf=0.5`, header `"BuildiNgs HeROes"`, trap/building rows but no wall row in OCR
- frame-2: `state=UPGRADE_PANEL conf=0.5`, header `"Buildings �,� HeRoes"`
- frame-3: `state=UNKNOWN conf=0.1`, header `"Buildigs HeROes"` unreadable

These frames exercise OCR header variants, low-confidence engine classifications,
and the missing-wall-row scenario.

### Synthetic test matrix (in WallDiscoveryTest + AutoWallsScannerTest)
- Split titles: `"Wall x"` + `"317"`, `"Wall"` + `"x 317"`
- Symbol variants: `"Wall × 317"`, `"wa11 x 317"`
- Merged titles: `"Wall x 317 Wall x 50"` (rejected)
- Excluded titles: `"Wall Ring"`, `"Wallbreaker"`, `"Wall Wrecker"`, `"Walls"`
- Compatible screen states: HOME↔UPGRADE_PANEL (no abort), POPUP (abort)
- Scan outcomes: ROWS_DETECTED, PARTIAL_SCAN, WALL_LIKE_UNCERTAIN, VERIFIED_EMPTY, BOTTOM_UNCONFIRMED, SCREEN_ABORT

---

## 5. Focused tests

All focused wall tests pass:

- `WallDiscoveryTest`: 25 tests including the 6 new split-title / symbol-variant / exclusion tests
- `AutoWallsScannerTest`: includes 8 new screen-state continuity + scan-outcome tests
- `WallMenuScanTest`, `WallMenuDecisionTest`, `WallListTraversalTest`, `WallScreenPhasesTest`, `WallSelectionTest`, `WallBuilderAuthorityTest`, `WallCountersTest`, `WallAffordabilityTest`, `WallRunNowTest`, etc.

---

## 6. Full tests

```
1081 tests completed, 0 failed, 2 skipped
```

The 2 pre-existing skips are unchanged. All 1079 non-skipped tests pass,
including all wall, scanner, menu, traversal, phases, selection, affordability,
builder authority, and planner tests. Agent 2's planner package
(`app/src/main/java/com/clahbot/walls/village/`) and its tests were not modified.

---

## 7. Lint

`:app:lintDebug` — **BUILD SUCCESSFUL**, 0 errors, 183 warnings (unchanged from
Round 3.5 baseline). No new lint issues introduced.

---

## 8. APK result / size / SHA-256

`:app:assembleDebug` — **BUILD SUCCESSFUL**

- APK: `app/build/outputs/apk/debug/app-debug.apk`
- Size: 62,898,892 bytes (59.99 MB)
- SHA-256: `BF3315CE508F2DF6F1B58850635274D9F32C22758552EB058E36485D464DDE24`

---

## 9. Confirmation Agent 2 work untouched

Agent 2's planner package (`app/src/main/java/com/clahbot/walls/village/`) and
its tests (`app/src/test/java/com/clahbot/walls/village/`) were not modified.
The builder authority (`WallBuilderAuthority`) remains `Unknown` at runtime and
upgrades remain blocked, per the agreed interface requirement. No planner files
(A1–A9) were touched; no tap path was authorised.

---

## 10. Remaining limitations and physical tests needed

### Limitations
- **No physical device verification**: The corrected APK has not been
  device-tested. All validation is JVM unit-test based on synthetic OCR lines.
  Real-device OCR behavior (especially for split titles and `×` symbols) may
  differ from the synthetic model.
- **Image fixtures are not executed**: The images in `app/src/test/resources/walls/`
  are reference fixtures only; no test runs OCR against them.
- **WallMenu duplicate WALL_TITLE regex**: `WallMenu` maintains its own copy of
  the `WALL_TITLE` regex (documented as intentional belt-and-braces). It was
  updated for `×` handling but any future regex change must be mirrored in both
  files.
- **Screen compatibility list**: `LIST_COMPATIBLE_STATES = {HOME, UPGRADE_PANEL}`
  assumes these two engine labels always describe the same open panel. If a
  future engine version distinguishes them semantically, this set would need
  review.

### Physical tests needed
1. Install the corrected APK on Infinix X6876 (`1541831584021235`) and run a
   wall scan with `Wall x 30` / `Wall x 317` rows visible at various scroll
   positions; confirm rows are detected where they were previously missed.
2. Verify no false `"screen changed mid-scan"` abort when the engine flips
   between `HOME` and `UPGRADE_PANEL` mid-scan.
3. Verify genuine transitions (popup, battle, loading) still abort with
   `"screen changed mid-scan"`.
4. Verify bottom confirmation still latches correctly (no swipe after bottom).
5. Verify overlay remains clean (no Diag 3 Shots / Save Images controls).
6. Confirm builder panel still shows `"Builders: unknown … upgrades blocked"`.

No physical-verification claim is made in this report; items 1–6 remain
outstanding until a device run is performed.