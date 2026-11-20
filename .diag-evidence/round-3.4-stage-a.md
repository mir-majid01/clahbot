# Round 3.4 — Stage A: six-state `WallScreenPhase` + popup pre-emption fix + honest abort classification

Implements the approved plan in `round-3.3-investigation.md`, Stage A only.
No commits, no tags, no pushes. Stages B/C are NOT implemented.

Branch `round2-scan-only`, HEAD `7717a46` (plus the still-uncommitted Round 3.1 work already in the tree).

---

## 1. Exact files changed (Stage A only)

**New (3):**
| File | Content |
|---|---|
| `app/src/main/java/com/clahbot/game/WallScreenPhase.kt` | New six-value enum `WallScreenPhase` (package `com.clahbot.game`) with full KDoc. |
| `app/src/main/java/com/clahbot/walls/WallScreenPhases.kt` | Pure classifier `WallScreenPhases`: `classify(...)`, `afterScan(...)`, `isAnchored(...)`. Knows nothing about devices/gestures. |
| `app/src/test/java/com/clahbot/walls/WallScreenPhasesTest.kt` | 9 classifier tests (incl. the required 8 scenarios + "no empty from header alone"). |

**Edited (5):**
| File | Change |
|---|---|
| `app/src/main/java/com/clahbot/walls/WallDiscovery.kt` | Added public `isWallTitleLine(text)` delegating to the private `isWallTitle(text, Config())` — single source for the `Wall x N` identity, no regex copy. (The `STRIP_*_FRACTION` visibility change in the same file's diff is the pre-existing uncommitted Round 3.1 work, not Stage A.) |
| `app/src/main/java/com/clahbot/game/GameScreenEngine.kt` | `dialogPopupKind`: `hasAny("offer","deal")` now fires `SHOP_OR_OFFER` only when the frame is **not** menu-anchored (`menuAnchored` = any line contains `buildingsheroes` or starts with `wallx` — the exact predicate `upgradePanelState` already uses, L148/L153). |
| `app/src/main/java/com/clahbot/walls/AutoWallsScanner.kt` | `scanList`: per-capture phase classification + transition logging; state-change check reordered **before** the header check (behaviour-neutral: any state change aborts either way, and all existing test frames are `UPGRADE_PANEL`); state-change note now carries the phase; header-fail note split into two branches (see §4); `afterScan` final-phase logged (Stage A only — no report/persistence schema change). |
| `app/src/test/java/com/clahbot/game/GameScreenEngineTest.kt` | +2 tests (offer words in menu; genuine offer popup). |
| `app/src/test/java/com/clahbot/walls/AutoWallsScannerTest.kt` | +3 tests (no-traversal stop wording; genuine transition note; header gone after proven traversal keeps the abort wording). `frameWithoutHeader` gained a `state` parameter. |

Not touched: builder arithmetic, face thresholds, Goblin detection, resource OCR, swipe geometry, scroll durations, scan coordinator, macros, game data, signing, versions, dependencies. Nothing committed/tagged/pushed.

---

## 2. State-transition table (classifier rule order — first match wins)

Inputs: `scanEnabled` (header detected), `wallRowCount` (lines matching the real `Wall x N` identity), `ocrLineCount`, `changedSinceLastCapture` (screen state changed), `previouslyAnchored`.

| # | `changed` | `previouslyAnchored` | `scanEnabled` | `wallRowCount` | `ocrLineCount` | → Phase |
|---|---|---|---|---|---|---|
| 1 | true | any | false | any | any | `TRANSITIONING` |
| 2 | false | true | false | any | any | `WALL_LIST_UNREADABLE` |
| 3 | any | any | true | > 0 | any | `WALL_LIST_VISIBLE` |
| 4 | any | any | true | 0 | > 0 | `BUILDINGS_HEROES_MENU` |
| 5 | any | any | false | 0 | 0 | `WALL_LIST_NOT_VISIBLE` |
| 6 | any | any | false | 0 | > 0 | `WALL_LIST_UNREADABLE` |

**Anchored set** (`isAnchored`): `{BUILDINGS_HEROES_MENU, WALL_LIST_VISIBLE, WALL_LIST_EMPTY}` — only these may keep a scan running.

**Traversal summary** (`afterScan(headerSeen, rowsFound, bottomReached)`):

| headerSeen | rowsFound | bottomReached | → Phase |
|---|---|---|---|
| true | false | true | `WALL_LIST_EMPTY` (the only path to EMPTY) |
| true | true | any | `WALL_LIST_VISIBLE` |
| true | false | false | `WALL_LIST_NOT_VISIBLE` |
| false | false | any | `WALL_LIST_UNREADABLE` |
| false | true | any | `WALL_LIST_VISIBLE` |

No empty-list state is ever inferred from the menu header alone (tested).

---

## 3. Before/after classification examples

**Popup pre-emption (B&H text with `offer`/`deal`):**
- Before: frame `["Buildings & Heroes", "Wall x 254", "Goblin Builder Offer"]` → OCR hits the offer rule first → `POPUP / SHOP_OR_OFFER` → the scan treats the open list as a popup to close (pre-empts and poisons the frame).
- After: `menuAnchored` is true (`buildingsheroes` + line starting `wallx`) → offer rule skipped → `UPGRADE_PANEL` (score 0.75), `popupKind = null`.

**First-viewport "header-disappeared" abort (the 10:52:55-style failure):**
- Before: viewport 1 has no wall row, the scroll does not move the list (already at bottom), the next header read misses → note `wall list no longer on screen; … (safety abort: header disappeared)` — misleading: nothing was ever traversed, and the wording reads like a real screen change.
- After: `unchangedScrolls (1) >= scrolled (1)` → note `wall list header unreadable after 1 scroll(s) that did not move the list; … (safety stop: no list traversal demonstrated)` — same stop, honest reason.
- Genuine traversal preserved: list provably moved (2 different viewports), then header lost → `unchangedScrolls (0) >= scrolled (2)` is false → old wording `… (safety abort: header disappeared)` kept, safety stop intact.

**Real screen transition:**
- Note is now `screen changed mid-scan (POPUP, phase=TRANSITIONING); stopped at viewport 2 (safety abort)` — the phase names what happened, and the transition log line `phase WALL_LIST_VISIBLE -> TRANSITIONING at viewport=2` precedes it. The stop itself is unchanged.

---

## 4. Scanner behaviour details

- The state-change check moved **before** the header check; both still abort. In the current loop the checks are equivalent in effect (any state change aborts), so existing note substrings (`screen changed mid-scan`, `safety abort`) are intact; the note only gains `, phase=X`.
- Header-fail note is two-branch on `unchangedScrolls >= scrolled` (no list movement ever demonstrated → "no list traversal demonstrated" stop; otherwise → existing "header disappeared" abort). `scrolled == 0` is unreachable in the current flow (entry frame is header-verified) and falls into the first branch defensively.
- Per-capture phase + transitions are logged (`auto-walls-2.0 phase A -> B at viewport=N`); the final `afterScan` phase is logged at the end (`final phase=…`). Existing note substrings relied on by tests (`no wall rows readable`, `scrolled to its bottom`, `screen capture failed after scrolling`, `could not scroll`, `did not move the list`) are untouched.

---

## 5. Verification

| Step | Result |
|---|---|
| Focused tests (`WallScreenPhasesTest`, `AutoWallsScannerTest`, `GameScreenEngineTest`) | 45 tests, **0 failures** (9 + 16 + 20) |
| Full `:app:testDebugUnitTest` | **839 tests, 89 suites, 0 failures/errors**, exit 0 |
| `:app:lintDebug` | exit 0 |
| `:app:assembleDebug` | exit 0 |

**New tests cover all 8 required scenarios:**
1. B&H with wall rows → `WALL_LIST_VISIBLE` ✔
2. B&H with no eligible wall rows → `BUILDINGS_HEROES_MENU` ✔
3. B&H with insufficient list evidence → `WALL_LIST_NOT_VISIBLE` (no text) / `WALL_LIST_UNREADABLE` (text, no anchors) ✔
4. Ordinary offer words in menu OCR → `UPGRADE_PANEL`, not popup (engine) ✔
5. Genuine shop/offer popup → `POPUP / SHOP_OR_OFFER` (engine) ✔
6. Real screen transition → `TRANSITIONING`, "screen changed mid-scan" note with phase ✔
7. Header missing before first scroll → `WALL_LIST_UNREADABLE`, stop wording "no list traversal demonstrated" ✔
8. Header disappearing after a genuine screen transition → `TRANSITIONING` (classifier) / "safety abort: header disappeared" after a proven traversal (scanner) ✔
9. (extra, required) No empty-list state from the menu header alone ✔

---

## 6. Remaining known defects (deferred / accepted)

1. **Popup-over-menu suppression (accepted, documented):** a *genuine* offer popup drawn over the open B&H menu is now suppressed by the same `menuAnchored` guard. The engine would need colour/geometry evidence to separate them; deferred to a later round.
2. **Classifier flap risk POPUP ↔ UPGRADE_PANEL:** between captures, a borderline frame can flip once. The scanner's `changed` check compares against the *first* frame's state, so a single flap that keeps the state `UPGRADE_PANEL` does not abort; a real flap to `POPUP` aborts once — safe direction.
3. **Keyword-only remaining popup rules:** the `gem`, `rateus`, `season/specialoffer/leagueoffer` text rules are still keyword-only. "Special Offer" normalizes to `specialoffer` → `RATE_OR_SEASON` fires even over the menu (not guarded). A menu-caption collision there remains possible.
4. **`menuAnchored` predicate is deliberately the same weak one as `upgradePanelState`:** OCR variants like `wal1x254` do not start with `wallx`. Shared with the existing panel rule so both drift together, not separately.
5. **Elixir/goblin fixes deferred to Stage B** per plan; no builder/face/OCR arithmetic touched.
6. **`afterScan` headerSeen is currently constant `true`** in the scanner (scanList is only entered after a verified header read). Correct today; revisit if scanList entry conditions ever change.

---

## 7. Build artifact

- APK: `app/build/outputs/apk/debug/app-debug.apk` (62,642,528 bytes, built 2026-11-17 10:49)
- SHA-256: `6bf70fecdaa6258e1703f3469e62c58787343122995d7ddf8dc45fdceccf6216`

## 8. Physical device

- `adb devices` at verification time: **no devices attached** (phone has been offline since Round 3.2). No on-device or physical verification this round; the diag-session pull (`run-as com.clahbot tar …`) remains blocked for the same reason. All verification above is JVM-level.
