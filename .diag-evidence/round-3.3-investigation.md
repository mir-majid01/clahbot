# Round 3.3 — Source-Level Investigation Report

**Scope:** investigation and plan only. **No production code was changed.** No game gestures,
macros or scans were dispatched; no AI-provider requests or image uploads; no changes to builder
formulas, OCR thresholds or swipe geometry; no signing/version/config changes; no commits, tags or
pushes.

**Date:** 2026-11-17 · Branch `round2-scan-only` · HEAD `7717a46` (Round 3.1 changes still uncommitted)

---

## Deliverable 1 — Exact source files and line references

| Concern | File | Key lines |
|---|---|---|
| Screen classifier (popup-first ordering) | `app/src/main/java/com/clahbot/game/GameScreenEngine.kt` | `classify` starts with popup check at **L80** (`dialogPopupKind(lines)?.let { … }`); `dialogPopupKind` **L187**; "offer" keyword → `SHOP_OR_OFFER` 0.75 conf **L210**; `upgradePanelState` needs a `buildingsheroes` OCR line (score +0.50) **L148** |
| Game state enum | `app/src/main/java/com/clahbot/game/GameState.kt` | enum **L6–24** — `HOME, UPGRADE_PANEL, ATTACK_MENU, SEARCHING, BATTLE, RESULTS, POPUP, LOADING, NOT_CLASH, UNKNOWN`. **No Buildings & Heroes state exists.** |
| Wall-list header detection + refusal | `app/src/main/java/com/clahbot/walls/WallMenu.kt` | `inspect` **L63–139**; header requires "Buildings"+"Heroes" tokens in the top band (`HEADER_TOP_FRACTION = 0.30f` **L251**); exact refusal string **L125**; `MAX_VIEWPORTS = 12` **L30**; `EMPTY_VIEWPORT_WARNING = 2` **L43**; `listSignature` **L231** |
| Scan loop + safety aborts | `app/src/main/java/com/clahbot/walls/AutoWallsScanner.kt` | `scan()` gate acquire **L59–62** (does **not** abort when the gate is unavailable); header re-captures **L80–99**; `scanList` **L157–305**; "header disappeared" abort **L186–190** (checked on the *first* viewport, before any scroll); state-flap abort **L191–195**; `readBuilders` **L317+** (3-sample majority); `readBalances` **L361+**; `repository.saveScan(report)` **L133** |
| Builder detector | `app/src/main/java/com/clahbot/walls/BuilderDetection.kt` | keyword scan **L130–132** (`goblinText = normalized.any { it.contains("goblin") }`, `GOBLIN = "goblin"` **L414**); keyword-only path → `NONE_AVAILABLE` + `goblinOfferKnown=true`, conf 0.90 **L155–162**; `majority()` **L219–237** (needs ≥2 agreeing decisive answers, else forces UNCERTAIN **L230–236**); `regularSlot` **L252–275**; `goblinSlot` (`total − 1`) **L285–310** (`MIN_GOBLIN_REGULAR_TOTAL = 2` **L426**); leftmost-slot search **L331–390** (`BOTTOM_REGION = 0.66f` **L433**, `RIGHT_REGION = 0.55f` **L436**); `panelLine` **L190–209** |
| Builder evidence gate | `app/src/main/java/com/clahbot/walls/BuilderEvidence.kt` | fail-closed `Validated` (no public constructor), 2 s freshness; gate currently off in production dispatch |
| Face classifier | `ocr/src/main/java/com/clahbot/ocr/BuilderFaceSampler.kt` (kind enum **L9**), `BuilderFaceSearch.kt`, `BuilderFaceMatcher.kt` (`MIN_SCORE = 0.62f`, `MIN_MARGIN = 0.12f` **L19–22**), `BuilderFaceTemplates.kt` (12×12 NCC templates cut from 1360×612 frames, **L1–21**) |
| Resource counters | `app/src/main/java/com/clahbot/walls/WallCounters.kt` | `read()` **L69–100**; `leftMostIconColumn` **L142–162** — **returns `columns.firstOrNull()` only (L161)**; `COLUMN_GAP = 0.08f` **L189**; `TOP_LIMIT = 0.26f` **L180**; `LEFT_LIMIT = 0.40f` **L186**; `MIN/MAX_PLAUSIBLE = 100 … 999,999,999` **L195–198**; `agree()` 2-of-3 fold **L113–125**; `carry()` stale logic **L165–175** |
| Frame scoping of counters | `app/src/main/java/com/clahbot/walls/AutoWallsRuntime.kt` | `WallFrame.counters()` **L53–70**: when the B&H header is **not** detected, only lines above `height × 0.12` (`COUNTER_STRIP_FRACTION`, **L77**) are considered |
| Report builders | `app/src/main/java/com/clahbot/walls/AutoWallsScan.kt` | `analyzeScan` **L130–175**; `listNotDetected` **L184–228** — **single-frame counters at L195, no `agree()`**; `refused` **L231–246**; `captureFailed` **L249–264**; `affordableWalls` **L298–309** |
| Overlay publication | `app/src/main/java/com/clahbot/service/FloatingMenuService.kt` | `refreshAutoWalls` **L1073+**; report text **L1116–1119**; `builderReportText` **L1127–1137**; `scanReportText` **L1139–1170** (`listState` **L1157–1161**); `balanceLine` **L1176–1183** ("Elixir unreadable → null walls"); scan guard **L1193–1196** ("A scan is already running"); `autoWallsScanJob` field **L293**; `diagJob` field **L190**, diag guard **L1240–1241** |
| Second scan entry point | `app/src/main/java/com/clahbot/ui/dashboard/DashboardAutoWalls2.kt` | `startScan()` **L155–195**; its own `scanning` flag **L104/156/195**; constructs its own `AutoWallsScanner` **L169–180** |
| Exclusive scan gate | `app/src/main/java/com/clahbot/gesture/ScanGate.kt` | `begin` **L24–28**; released in scanner `finally` (`AutoWallsScanner.kt:130`) |
| Gesture authority | `app/src/main/java/com/clahbot/gesture/GestureAuthority.kt` | preflight **L229–333**; Allow-Tapping gate **L267–276**; scan-scroll exemption **L162–166**; ScanGate exclusivity **L301–305** ("wall-list scan owns the screen"); shared instance **L543–547** |
| Diag evidence pipeline | `app/src/main/java/com/clahbot/diag/DiagFractionScanner.kt` (all fraction candidates **L40–68**), `AndroidDiagObservationSource.kt` (production builder reading **L125–128, 192–196**; face crops per candidate **L208–269**; list-panel record **L143–166**) |
| Persistence | `app/src/main/java/com/clahbot/walls/AutoWallsPersistence.kt` | `saveScan` **L186–188** (single `auto_walls_scan.json`, no scan identity), `loadScan` **L180–183**; `builderGoblinOffer`/`builderGoblinKnown` fields **L450–452, 491–492** |
| Runtime state machine | `app/src/main/java/com/clahbot/walls/AutoWallsMachine.kt` | states **L7–24**; `onRows` scroll-limit refusal → `SAFETY_BLOCKED "no eligible wall after scanning"` **L160–184** |
| Row discovery | `app/src/main/java/com/clahbot/walls/WallDiscovery.kt` | `isWallTitle` **L377–382**; `WALL_TITLE = ^wa[l1i]{1,3}x(\d{1,4})$` **L391**; `rowCandidate` **L251–305**; strip region **L176–181** (`STRIP_LEFT_FRACTION = 0.70f` **L408**, `STRIP_TOP_FRACTION = 0.68f` **L411**) |
| Number parser | `ocr/src/main/java/com/clahbot/ocr/NumberParser.kt` | fraction-shaped tokens are **rejected** for balances (`FRACTION` guard **L95**), digits-only with confusables **L92–197** |
| Icon colour classifier | `ocr/src/main/java/com/clahbot/ocr/BitmapIconColorSampler.kt` | `classify` **L14–64**; gold hue 25–70 sat ≥0.40 val ≥0.35 **L43**; elixir hue 275–325 sat ≥0.40 val ≥0.42 **L44**; **≥12** matching pixels **L52** and winner must beat runner-up by 3 **L58** or returns null |
| Test fixtures | `app/src/test/resources/builder/` | `builder-normal(.rgb/.png)`, `builder-normal2`, `builder-goblin`, `builder-goblin2`, `builder-ambiguous`, `builder-normal-2x`; `BuilderFaceSearchTest.kt`, `BuilderFaceMatcherTest.kt`, `BuilderDetectionTest.kt`, `AutoWallsMachineTest.kt`, `AutoWallsRuntimeTest.kt`, `AutoWallsPersistenceTest.kt`, `AutoWallsTriggerTest.kt` |

---

## Deliverable 2 — Root-cause analysis (confirmed vs hypotheses)

### Problem 1 — B&H visibly open, overlay reports "list not detected · 0 row(s)"

**CONFIRMED — structural mechanisms (all in code):**

1. **The classifier cannot name the B&H screen.** `GameState` (GameState.kt:6–24) has no
   Buildings & Heroes state. The open B&H screen can only land in `UPGRADE_PANEL` (needs an OCR
   line containing `buildingsheroes` to pass `upgradePanelState`, GameScreenEngine.kt:148),
   `POPUP`, or `UNKNOWN`.
2. **Popup check runs before everything.** `classify()` evaluates `dialogPopupKind` first
   (GameScreenEngine.kt:80). `dialogPopupKind` maps lines containing "offer"/"deal"-family
   keywords to `SHOP_OR_OFFER` at 0.75 confidence (L187, L210). A B&H frame whose OCR emits an
   "offer"-bearing line (the Goblin-builder offer row/badge text visible on the device recording)
   classifies as `POPUP` even though the only open surface is the wall list.
3. **The refusal path matches the recording exactly.** `WallMenu.inspect` refuses with
   `"Buildings & Heroes list not detected - open the wall list, then tap Scan screen again"`
   (WallMenu.kt:125) — the identical string shown by the overlay in the 48.31 s recording.
   The refusal branch therefore executed; the header check failed on every capture.
4. **Refusal → overlay wording.** `AutoWallsScan.listNotDetected` (AutoWallsScan.kt:184–228)
   produces a report with `viewports = 0`, which `FloatingMenuService.scanReportText` renders as
   `"list not detected · N row(s)"` (FloatingMenuService.kt:1157–1162). Mechanism confirmed.

**HYPOTHESES (need device manifests to decide which fired):**

- H1a: the header title was OCR-split ("Buildings" and "Heroes" on separate lines beyond
  `HEADER_LINE_GAP = 2.5` line-heights, WallMenu.kt:254) or OCR-mangled beyond the accepted
  variants, so `headerDetected` stayed false. The `headerDetail` field (WallMenu.kt, recorded in
  the diag list-panel record at AndroidDiagObservationSource.kt:149) will answer this directly.
- H1b: the whole-frame OCR pass dropped/merged the header tokens, while `upgradePanelState`'s
  `buildingsheroes` line never appeared (GameScreenEngine.kt:148), leaving the state at
  `UNKNOWN`/`POPUP` — consistent with the recording's scan-line stamps running while the screen
  was static.
- H1c (why the *abort* wording also appeared): see Problem 2 — the abort is checked per capture
  and can fire with zero scrolls.

### Problem 2 — "safety abort: header disappeared" with no demonstrated traversal

**CONFIRMED:**

- `scanList` checks `WallMenu.inspect(frame.lines, frame.height)` at the top of every iteration
  **including the first** (AutoWallsScanner.kt:184–190). If the first frame already failed the
  header check *after* the recapture loop (AutoWallsScanner.kt:80–116 uses `menu.scanEnabled`),
  the loop body breaks immediately with
  `"wall list no longer on screen; stopped at viewport $viewports (safety abort: header disappeared)"`
  — `viewports` is still 1, no scroll ever happened. This matches the recording: 725 frames,
  zero scroll motion, abort stamped ~60 s after start.
- Additionally the state-flap abort (AutoWallsScanner.kt:191–195) fires when
  `frame.observation.state != first.observation.state`. With Problem 1's classifier flapping
  between `POPUP` (an "offer" line caught by the popup check) and `UPGRADE_PANEL`/`UNKNOWN`
  (the `buildingsheroes` line appearing on one capture and not the next), the abort can fire on
  an unchanged screen.

The aborts themselves are **correct safety design and are not to be removed**; the defect is that
the classifier cannot name the screen, so a stable B&H screen *reads* as a change/not-detected.

### Problem 3 — Builder status flips between "0/5 free · 5 busy" and "uncertain · unknown"

**CONFIRMED mechanisms:**

- `readBuilders` folds up to 3 recaptures with `BuilderDetection.majority()`
  (AutoWallsScanner.kt:317+, BuilderDetection.kt:219–237). `majority` requires **≥2 decisive
  readings that agree on the same `answerKey`** (`free/total/goblin`, L244–245). One decisive
  sample plus one indecisive sample → the result is forced to `UNCERTAIN` with null counts
  (L230–236). Two scans on the *same* screen can therefore legitimately differ whenever the face
  sampler's decisiveness varies frame-to-frame (e.g., a floating panel/banner over the strip, or
  the NCC winner/runner-up margin straddling `MIN_MARGIN = 0.12`).
- The "0/5 free · 5 busy" figure itself: a slot read `0/6` with a GOBLIN face →
  `goblinSlot` derives `regularTotal = total − 1 = 5` (BuilderDetection.kt:285–310) and
  `busy = total − free = 6`... rendered from the goblin-slot reading as
  `0/5 free · 5 busy` (the arithmetic in `goblinSlot`/`panelLine`). This is the detector's
  designed interpretation of a goblin-faced leftmost slot — **not** necessarily the game's truth;
  the HUD screenshot showing "1/6" and "1/2" (Round 3.2) suggests the slot identity or fraction
  was misread. Whether the leftmost slot on the device frame really showed a goblin face is
  **hypothesis pending diag manifests** (`fractions[].face`, per-candidate NCC scores, are already
  recorded by `AndroidDiagObservationSource`).
- Cross-scan inconsistency also follows from `listNotDetected` vs `scanList` producing builder
  readings from *different frames* of the *same* screen (single sample each), so the panel line
  oscillates between the last scan's decisive frame and the latest single-frame uncertain one.

### Problem 4 — "Goblin offer: yes" without any visible offer interface

**CONFIRMED defect (exact code path):**

`BuilderDetection.detect` (BuilderDetection.kt:130, 155–162):

```kotlin
val goblinText = normalized.any { it.contains(GOBLIN) }      // L130 — ANY line
…
if (goblinText && !apprentice && !bob) {                     // L155 — no slot needed
    return Reading(status = NONE_AVAILABLE,
        goblinBuilderOffer = true, goblinOfferKnown = true,  // L158–159
        confidence = 0.90f)
}
```

Any OCR line on the whole frame containing "goblin" — including a list row, a shop banner behind
a scrim, or the B&H menu's own Goblin-related text — sets
`goblinBuilderOffer = true, goblinOfferKnown = true, confidence = 0.90` when no fraction slot was
found. This is precisely the recording's "uncertain · Goblin offer: yes" line. Worse, on some
frames the *same* keyword path combined with a fraction slot produced the decisive-looking
`0/5 · 5 busy · Goblin offer: yes` line, so the two contradictory panel lines come from the same
keyword assumption.

Also confirmed: `AutoWallsScan.analyzeScan`/`listNotDetected` treat `goblinBuilderOffer` as
`builderDetected = true` (AutoWallsScan.kt:164–166, 215–219), so the panel shows a builder verdict
that was never visually established.

**Per the Round 3.3 constraints: a Goblin keyword elsewhere in OCR must not establish that an
offer is visible.** The required visual anchor is: a shop/offer surface identified on screen (its
own header/anchor) **or** a face-classified GOBLIN slot in the builder strip (existing NCC
templates). Nothing else may set `goblinOfferKnown`.

### Problem 5 — "Elixir unreadable → null walls" while the HUD shows a readable balance

**CONFIRMED defect (exact code path):**

1. `WallCounters.leftMostIconColumn` (WallCounters.kt:142–162) clusters icon-classified numbers
   into columns separated by `COLUMN_GAP = 0.08 × frameWidth` and returns **only the first
   (left-most) column** (`columns.firstOrNull().orEmpty()`, L161). On the device frame the gold
   counter sits in the first column and the elixir counter sits further right — beyond the 8 %
   gap — so **elixir is never read whenever it forms a second column.** `read()` then extracts
   only `byKind[ELIXIR]` from that single column (L88–92) → null.
2. On the refused-scan path (`listNotDetected`) the report takes a **single frame's** counters
   (`frame?.counters()`, AutoWallsScan.kt:195) — `WallCounters.agree()` (2-of-3, L113–125) is
   never applied there, so one unlucky frame is published as-is.
3. Additional scoping risk: `WallFrame.counters()` (AutoWallsRuntime.kt:53–70) restricts to lines
   above `height × 0.12` when the header is not detected. If the counters' OCR lines sit below
   12 % of frame height on that capture, *both* counters fail; the recording's pattern (gold
   readable, elixir not) matches defect 1 as the primary cause, with 3 as a secondary.

`FloatingMenuService.balanceLine` (FloatingMenuService.kt:1176–1183) renders
`Elixir $elixir → ${report.affordableElixir} walls`; with `elixirBalance == null` and
`affordableElixir == null` this prints "Elixir unreadable → null walls". Rendering is faithful;
the unreadability originates in WallCounters.

**HYPOTHESES (secondary, need frames):**

- H5a: `BitmapIconColorSampler` fails the elixir icon on the B&H screen (hue window 275–325,
  sat ≥ 0.40, val ≥ 0.42, L44; or the ≥12-pixel / +3-margin floors at L52/L58). The
  `templates_debug` elixir crops show the classifier *has* passed on other screens; whether it
  fails on this screen is not yet evidenced. **No threshold may be lowered without that
  evidence.**
- H5b: `NumberParser.parseBalance` mis-tokenised the elixir digits (label overlap, FRACTION guard
  at NumberParser.kt:95). `hasLabelOverlap`/token rules are strict; possible but not evidenced.

### Problem 6 — Overlay displays contradictory scan states

**CONFIRMED:** see Deliverable 6. Summary: two independent scan entry points, one shared
`saveScan` file with last-writer-wins semantics, and a scanner that *proceeds read-only* after
failing to acquire `ScanGate` (AutoWallsScanner.kt:59–62) — so two scans can publish two
different reports for the same screen within seconds, and the overlay (which renders only the
latest `loadScan()`) can oscillate between them across `refreshAutoWalls()` calls.

---

## Deliverable 3 — Proposed screen-state transition table

### New explicit state model (proposed `WallScreenPhase`, walls-package enum; no existing state is deleted)

| State | Meaning | Established by (independent visual anchors) |
|---|---|---|
| `BUILDINGS_HEROES_MENU` | The B&H surface is open; wall rows not yet proven | B&H header anchors (existing `WallMenu.inspect`: "Buildings"+"Heroes" tokens in top band, WallMenu.kt:63–139) **on a game frame**; no claim about rows |
| `WALL_LIST_VISIBLE` | Menu open **and** ≥1 real wall row on the current viewport | Header anchors **+** ≥1 `WallDiscovery.isWallTitle` row (`^wa[l1i]{1,3}x(\d{1,4})$`, WallDiscovery.kt:377–391) inside the list panel |
| `WALL_LIST_EMPTY` | Menu open, full traversal done, zero wall rows | Header anchors **+** zero wall titles on every viewport **+** `bottomReached` (two unchanged-scroll signature match, AutoWallsScanner.kt:170–176, 232–241, 258–261) **+** panel OCR non-empty |
| `WALL_LIST_UNREADABLE` | Game frame captured, OCR produced lines, but neither header nor rows can be anchored | `headerDetail` present (WallMenu.kt:18–19) and/or panel OCR lines exist that classify as neither header nor wall titles |
| `WALL_LIST_NOT_VISIBLE` | A game frame with none of the above anchors | No header tokens, no wall titles, no list-panel OCR |
| `TRANSITIONING` | Screen is changing; reading is unreliable | State/hash change between consecutive captures, classifier confidence below the existing floor, or a frame captured within the settle window |

**Rules:** a B&H header alone is never proof that wall rows exist (only `WALL_LIST_VISIBLE`
makes that claim, and only from `isWallTitle` rows). `WALL_LIST_EMPTY` is only claimable after
traversal evidence; before that, header + zero rows stays `BUILDINGS_HEROES_MENU` (rows unknown).
`WALL_LIST_UNREADABLE` vs `WALL_LIST_NOT_VISIBLE` are distinct so "we could not read" is never
reported as "it is not there".

### Transition table (current → next, per capture)

| From \ Event | Header anchors | Header + wall row | Header + no wall rows (viewport 1) | OCR lines, no anchors | No OCR anchors | Capture fails / conf low |
|---|---|---|---|---|---|---|
| *(start)* | `BUILDINGS_HEROES_MENU` | `WALL_LIST_VISIBLE` | `BUILDINGS_HEROES_MENU` | `WALL_LIST_UNREADABLE` | `WALL_LIST_NOT_VISIBLE` | `TRANSITIONING` |
| `BUILDINGS_HEROES_MENU` | `BUILDINGS_HEROES_MENU` (scroll → same) | `WALL_LIST_VISIBLE` | `BUILDINGS_HEROES_MENU` | `WALL_LIST_UNREADABLE` | `TRANSITIONING` (anchors just lost) or `WALL_LIST_NOT_VISIBLE` | `TRANSITIONING` |
| `WALL_LIST_VISIBLE` | `WALL_LIST_VISIBLE` | `WALL_LIST_VISIBLE` | `WALL_LIST_VISIBLE` (row only on this viewport) | `TRANSITIONING` (list just left / unreadable) | `TRANSITIONING` | `TRANSITIONING` |
| `WALL_LIST_UNREADABLE` | `BUILDINGS_HEROES_MENU`/`WALL_LIST_VISIBLE` | `WALL_LIST_VISIBLE` | `BUILDINGS_HEROES_MENU` | `WALL_LIST_UNREADABLE` | `WALL_LIST_NOT_VISIBLE` | `TRANSITIONING` |
| `WALL_LIST_NOT_VISIBLE` | `BUILDINGS_HEROES_MENU` | `WALL_LIST_VISIBLE` | `BUILDINGS_HEROES_MENU` | `WALL_LIST_UNREADABLE` | `WALL_LIST_NOT_VISIBLE` | `TRANSITIONING` |
| `TRANSITIONING` | per anchors above (after settle) | … | … | … | … | stays `TRANSITIONING` until anchors or expiry |

Terminal post-traversal overlays (scan-result level, not per-frame): `WALL_LIST_EMPTY` is
assigned only when a scan ends with `bottomReached == true && rows.isEmpty()`
(AutoWallsScanner.kt:258–292 already produces exactly these two facts).

### Mapping onto existing consumers (smallest change)

- `GameScreenEngine` gains the phase as a *derived field* of `ScreenObservation` (or `WallMenu`
  gains a `phase` on its `State`) built from anchors it already computes — **no new OCR, no new
  thresholds, no new keyword rules.** `POPUP`/`SHOP_OR_OFFER` classification itself is unchanged;
  it simply no longer wins on a frame whose only "offer" evidence is B&H list text (the popup
  check must require its own surface anchors, see Plan step 1b).
- `AutoWallsScanner` consumers of `frame.observation.state` (L191–195) and
  `WallMenu.inspect` (L185–190) switch to the phase: "header disappeared" abort wording splits
  into `WALL_LIST_UNREADABLE` (could not read) vs `WALL_LIST_NOT_VISIBLE`/`TRANSITIONING`
  (screen actually left/changed) — abort behaviour unchanged, wording truthful.
- `FloatingMenuService.scanReportText` `listState` (L1157–1161) renders the phase per report.

---

## Deliverable 4 — Builder and Goblin evidence table

### Concept separation (required by Round 3.3)

| Concept | Evidence that may establish it | Today's code | Proposed source of truth |
|---|---|---|---|
| Regular builder **availability** (free count) | Leftmost-slot fraction + REGULAR face (NCC ≥ 0.62, margin ≥ 0.12) | `regularSlot` (BuilderDetection.kt:252–275) | Keep — already visual |
| Regular builder **occupancy** (busy count) | Derived `total − free` from the same validated slot | `busy = total − free` (L260) | Keep, same evidence |
| Goblin Builder offer **visible** (an offer surface is on screen) | Offer/shopping surface anchors on the frame (its own header text or the offer dialog), independent of builder-strip text | **Broken**: any "goblin" OCR line (L130) + no slot → `known=true, conf=0.90` (L155–162) | Require offer-surface anchor; otherwise `unknown` |
| Goblin Builder **available** (offer can be acted on) | Offer surface visible **and** a GOBLIN-classified slot in the strip | `goblinSlot` on face=GOBLIN (L138, 285–310) | Keep face requirement; add surface gate |
| Goblin Builder **currently working** | GOBLIN face slot with free = 0 in its fraction | implied by `goblinSlot` NONE_AVAILABLE | Explicit flag only when face=GOBLIN slot fraction read |
| Unknown / insufficient evidence | Everything else | partially exists (`goblinOfferKnown=false` → "unknown") | Default for all unanchored claims; keyword-only text **never** sets `known` |

### Frame-level evidence table template (to fill from diag manifests once the device returns)

| Obs. | Frame | Fraction(s) in strip (DiagFractionScanner) | Picked slot | Face kind + NCC scores (normal/goblin/lab, margin, decisive) | Production reading | Consistent? |
|---|---|---|---|---|---|---|
| pending | `diag-20261117-134852-693/frame-N.jpg` | pending device pull | pending | pending | pending | pending |

The diag pipeline already records every fraction candidate with its face crop and NCC scores
(AndroidDiagObservationSource.kt:118, 208–269), so **no new diagnostic code is required** — only
the device pull (blocked; phone offline since Round 3.2).

### Known-explained readings from the recording

| Panel line seen | Production explanation | Status |
|---|---|---|
| `Builders: 0/5 free · 5 busy · Goblin offer: yes` | goblin-faced leftmost slot read `0/6` → `goblinSlot` arithmetic `total−1` → 0/5, busy 5; "Goblin offer: yes" from the same slot's face or the keyword path | Confirmed as mechanism; slot truth pending manifests |
| `Builders: uncertain · Goblin offer: unknown` | No decisive 2-of-2 majority in `readBuilders` (`majority` L230–236), or slot face unclassifiable → UNCERTAIN; `goblinOfferKnown=false` when no goblin text that frame | Confirmed as mechanism |
| `uncertain · Goblin offer: yes` | keyword-only path L155–162 (`known=true, conf=0.90`) | Confirmed defect |
| HUD truth per screenshot: badges "1/6" and "1/2" | Game shows 1 free of 6 (incl. goblin/apprentice slot?) and 1/2 lab — contradicts app "0/5"/"0/6" | Fraction semantics **not inferred**; to be confirmed only from diag frames/templates |

**Never to be used as evidence (per constraints):** plausibility of fraction semantics; a
"Goblin" string anywhere in OCR; laboratory (`1/2`) or B.O.B./apprentice counters as regular
builder slots (the leftmost-slot rule already protects this; keep it).

---

## Deliverable 5 — Resource OCR failure analysis

**Exact failure path (confirmed):**

```
Frame (B&H screen, counters visible)
→ WallFrame.counters()                      [AutoWallsRuntime.kt:53–70]
   header not detected → scoped to top 12%  (hypothesis: may drop counters entirely)
→ WallCounters.read(...)                    [WallCounters.kt:69–100]
   candidates: centerY ≤ 0.26·H, centerX ≥ 0.40·W, NumberParser.parseBalance ≠ null, icon classified
→ leftMostIconColumn(...)                   [WallCounters.kt:142–162]
   columns split at gap > 0.08·W            [COLUMN_GAP, L189]
   RETURN first column only                 [L161]  ← gold column; elixir never considered
→ byKind[ELIXIR] == null → Reading(elixir = null)
→ (refused path) AutoWallsScan.listNotDetected L195: single frame, no WallCounters.agree
→ report.elixirBalance = null, affordableElixir = null
→ FloatingMenuService.balanceLine           [FloatingMenuService.kt:1176–1183]
   "Elixir unreadable → null walls"
```

- Region (`TOP_LIMIT = 0.26`, `LEFT_LIMIT = 0.40`) and plausibility windows (100…999,999,999)
  are **not** implicated in the elixir miss: gold passes the same gates in the recording.
- Currency association is per-column-by-icon; the association itself is sound; the *selection*
  of only the first column is the defect.
- `NumberParser.parseBalance` rejects fraction/clock tokens (NumberParser.kt:95) — irrelevant to
  the HUD counters but worth a test for the `1/6`-style badge strings that must never become
  balances.
- Secondary hypotheses (H5a sampler hue/margin, H5b parser tokenisation) remain open and require
  frame evidence; **no confidence threshold may be lowered without it** (constraint honoured).
- The scanner's own scan path (`readBalances`, AutoWallsScanner.kt:361+) already applies the
  3-sample `agree()` fold; the *refused* path does not — that asymmetry is a defect of the
  refused path only.

---

## Deliverable 6 — Overlay concurrency analysis

**Publication model today:**

- The overlay renders exactly one source: `autoWallsRepository.loadScan()`
  (FloatingMenuService.kt:1117, 1119) formatted by `scanReportText`/`builderReportText`.
- `AutoWallsScanner.scan()` writes that file in `finally` (AutoWallsScanner.kt:133) — for the
  scan it produced.
- **Entry point 1:** overlay controller → `startAutoWallsScan()` (FloatingMenuService.kt:1192)
  guarded by `autoWallsScanJob?.isActive` (L293, L1193–1196).
- **Entry point 2:** dashboard → `DashboardAutoWalls2.startScan()` (DashboardAutoWalls2.kt:155)
  guarded by its own `scanning` remember-state (L104, L156, L195) and its own scanner instance
  (L169–180).
- The two guards are **not shared**; only `ScanGate` is shared — and a scanner that fails to
  acquire it does **not** abort (AutoWallsScanner.kt:59–62: it logs and continues read-only),
  then still publishes its report.

**Confirmed consequences:**

1. **Concurrent scans across entry points are possible.** Overlay scan running + dashboard scan
   started: `ScanGate.begin` fails for the second, which proceeds with captures only (its scroll
   would be refused by preflight "wall-list scan owns the screen", GestureAuthority.kt:301–305),
   and its `finally` overwrites `auto_walls_scan.json` with its own — possibly earlier-consistency
   — report. Last-writer-wins, no scan identity.
2. **Stale-field combination.** Because the overlay always renders the single latest report, a
   refusal report (viewports=0, single-frame counters, keyword builder line) overwrites a good
   traversal report a few seconds later (and vice versa). The recording's oscillating
   "list not detected · 0 row(s)" vs builder numbers is consistent with successive reports, each
   internally honest, replacing one another.
3. **No versioning.** `StoredScan` (AutoWallsPersistence.kt:420–533) has `at` (wall-clock) but no
   scanId/startedAt, so a slower *older* scan can also overwrite a *newer* one (device clock is
   ~+13 h vs PC; within-device ordering is what matters, but without an id even that cannot be
   audited from the file).

**Proposed single authoritative scan-result state (minimal):**

1. A tiny shared coordinator (`AutoWallsScanCoordinator`, object or singleton) owning the single
   "is a scan running" flag + the current `scanId`. Both entry points must go through it;
   second caller gets "A scan is already running" (reusing today's toast words). This replaces
   the two separate guards; `ScanGate` remains the gesture-level authority underneath.
2. If a caller still races, `ScanGate.begin` failure becomes an **abort-with-refusal-report**
   (not silent read-only continue) — the second scan never publishes.
3. `AutoWallsScanReport` gains `scanId: Long` (+ `startedAt`); `saveScan` keeps the report only
   if `scanId >= stored.scanId` (monotonic; the coordinator allocates ids from the existing
   `SCAN_IDS` AtomicLong). Overlay therefore can never mix fields from two scans — it renders
   exactly one report, atomically swapped.

---

## Deliverable 7 — Minimal implementation plan (ordered by dependency; no formula/threshold/geometry changes)

| # | Change | Files | Depends on | Risk |
|---|---|---|---|---|
| 1a | Introduce `WallScreenPhase` (six states) derived from existing anchors (header check + `isWallTitle` + capture/settle facts); expose on `WallMenu.State`/`ScreenObservation` | `WallMenu.kt`, `GameScreenEngine.kt`, `GameState.kt` (add enum only) | — | Low; pure classification naming |
| 1b | Popup pre-emption fix: `dialogPopupKind`'s SHOP_OR_OFFER hit must require offer-surface anchors, not a bare "offer"-family keyword that also occurs in B&H list text; B&H-anchored frames classify as `BUILDINGS_HEROES_MENU` | `GameScreenEngine.kt` (L80, L187–210), `WallMenu.kt` | 1a | Medium; touches classifier order (no new thresholds — reuses existing anchors) |
| 1c | Scanner consumers switch to the phase; abort wording splits `UNREADABLE` vs `NOT_VISIBLE`/`TRANSITIONING`; abort *behaviour unchanged* | `AutoWallsScanner.kt` (L184–195), `AutoWallsScan.kt` | 1a | Low |
| 2 | Goblin evidence gate: delete keyword→`NONE_AVAILABLE`+`known=true` path (BuilderDetection.kt:155–162); keyword-only text → `UNCERTAIN` + `goblinOfferKnown=false`; `goblinOfferKnown=true` only with (a) face-classified GOBLIN slot or (b) offer-surface anchor from 1b; separate offer-visible/available/working flags in `Reading` and `StoredScan` | `BuilderDetection.kt`, `AutoWallsScan.kt`, `AutoWallsPersistence.kt` (schema-aware fields, versioned) | 1b (for the surface anchor) | Medium; changes panel semantics (intended) |
| 3 | Elixir fix: `leftMostIconColumn` → fold **all** icon-classified columns by `ResourceKind` (per-kind earliest centerY, plausibility unchanged, `agree()` unchanged); keep column split logic to exclude unclassified panel prices | `WallCounters.kt` (L142–162, L87–92) | — | Low; unit-testable |
| 4 | Refused-path counters: route `listNotDetected` counters through the same sampling fold the scan path uses (or annotate `singleSample=true` and render "(single frame)") | `AutoWallsScan.kt` (L195), optionally `FloatingMenuService.kt` | 3 | Low |
| 5 | Overlay authority: `AutoWallsScanCoordinator` + `scanId` on `AutoWallsScanReport`/`StoredScan` + `ScanGate` failure → refusal report instead of silent continue | `FloatingMenuService.kt` (L1192), `DashboardAutoWalls2.kt` (L155), `AutoWallsScan.kt`, `AutoWallsPersistence.kt`, `AutoWallsScanner.kt` (L59–62) | — (independent of 1–4) | Low-medium |
| 6 | (After device returns, evidence-gated) only if manifests prove sampler/parser secondary failure, consider targeted fixes — **never** threshold lowering without evidence | `BitmapIconColorSampler.kt` / `NumberParser.kt` | device evidence | n/a now |

Everything above leaves the OCR confidence thresholds, the builder NCC constants, the swipe
geometry (`SCROLL_X_FRACTION` etc.), all safety aborts, and signing/version/config untouched.

---

## Deliverable 8 — Tests required before device validation

Existing suites to extend: `BuilderDetectionTest`, `BuilderFaceSearchTest`,
`BuilderFaceMatcherTest` (fixtures in `app/src/test/resources/builder/`),
`AutoWallsMachineTest`, `AutoWallsRuntimeTest`, `AutoWallsPersistenceTest`.

| # | Scenario | Test (JVM, pure) | Key assertions |
|---|---|---|---|
| 1 | **B&H menu with wall rows** | Feed synthetic `OcrLine`s: header tokens in top band + ≥1 `Wall x 317` row → phase assertion | Phase = `WALL_LIST_VISIBLE`; header alone never claims rows |
| 2 | **B&H menu without eligible walls** | Header + non-wall rows ("Barbarian King", "Crafting station") + zero wall titles, pre-traversal | Phase = `BUILDINGS_HEROES_MENU` (not `WALL_LIST_EMPTY`); post-traversal (`bottomReached`, 0 rows) → `WALL_LIST_EMPTY` |
| 3 | **Unreadable list** | Game frame lines with `headerDetail` set, no anchors | Phase = `WALL_LIST_UNREADABLE`, distinct from `NOT_VISIBLE`; scanNote wording matches the new split |
| 4 | **Menu transition** | Frame N anchored, frame N+1 no anchors, capture within settle | Phase = `TRANSITIONING`; abort message uses transition wording; abort still fires (behaviour unchanged) |
| 5 | **False popup classification** | B&H frame containing "offer"-bearing list text | State ≠ `POPUP`; phase = `BUILDINGS_HEROES_MENU`/`WALL_LIST_VISIBLE`; genuine offer dialog (with its anchors) still classifies `POPUP` |
| 6 | **Builder fractions & face ambiguity** | (a) existing fixture matrix still green; (b) decisive+indecisive recapture fold | `majority` of 1 decisive + 1 indecisive → UNCERTAIN with null counts (current contract, pinned); ambiguous fixture → null kind |
| 7 | **Goblin offer absent / visible / unknown** | (a) no goblin text, no slot → `goblinOfferKnown=false`, offer "unknown"; (b) list text contains "goblin", no slot → **`known=false` (never "yes")**, status UNCERTAIN; (c) GOBLIN face slot (goblin fixture) → offer known via face; (d) offer-surface anchor + goblin text → known via surface; (e) keyword + `builderDetected` in report | Keyword-only line can never produce `Goblin offer: yes`; `panelLine` renders "unknown" |
| 8 | **Elixir visible / unreadable** | (a) two classified columns (gold left, elixir right, gap > 0.08·W) → both read; (b) single frame on refused path → annotated/uncertain rather than silently published; (c) fraction-shaped token never parsed as balance | Elixir read from second column; `balanceLine` never prints "unreadable" for a column that classified |
| 9 | **Concurrent scans & stale UI** | (a) second `startScan` while first runs (coordinator) → refused "A scan is already running"; (b) scanner with failed `ScanGate.begin` → refusal report, **no** `saveScan`; (c) `saveScan` with older `scanId` rejected; (d) overlay text built from exactly one report | No last-writer-wins regression; `ScanGate` semantics unchanged |
| 10 | **State flap abort regression** | Same-screen frames classified with flapping old states (POPUP/UPGRADE_PANEL), new phase stable | No spurious mid-scan abort on unchanged B&H screen; real screen change still aborts |
| 11 | **Persistence compatibility** | Old `auto_walls_scan.json` (schemaVersion 1) without `scanId` | Loads; treated as older report, overwritten by any new scan |

Device validation (only after JVM tests green, and only when the phone is back): reinstall-free
diag capture on the B&H screen; pull `files/diag` sessions `diag-20261117-134709-946` and
`diag-20261117-134852-693`
(`adb -s 1541831584021235 exec-out run-as com.clahbot tar -cf - files/diag`), hash them, and fill
the Deliverable-4 manifest table plus the H1a/H1b/H5a/H5b hypotheses.

---

## Open items / blocked evidence

- Device `1541831584021235` still offline (adb empty, no USB PnP) — diag manifests remain
  unpulled; all per-frame confirmations (H1a/H1b, goblin slot truth, H5a/H5b) stay hypotheses
  until that pull.
- Face-template generation script not located in-repo (templates say "generated offline",
  BuilderFaceTemplates.kt:21); reference crops exist under `.ocr-work/reference*`,
  `.ocr-work/templates_debug`, `app/src/test/resources/builder/`. Not a blocker for this plan.
- Round 3.1 changes remain uncommitted on `round2-scan-only` (HEAD `7717a46`); nothing was
  committed, tagged, or pushed in Round 3.3.

**Report complete. Stopping here for review — no production code has been changed.**
