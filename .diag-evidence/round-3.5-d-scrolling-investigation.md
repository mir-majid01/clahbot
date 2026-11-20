# Round 3.5 Stage D — live wall-list scrolling: investigation and repair

Date: 2026-11-18
Branch: `round2-scan-only` (HEAD `7717a46`, work uncommitted)
Device `1541831584021235` (Infinix X6876, 2720×1224 landscape): **OFFLINE** at every
attempt during this stage (`adb devices` → empty). No install, no Clash run.

---

## 1. What was actually wrong

### 1.1 Confirmed root cause #1 — the scan aborted on a *classification flake*, mid-traversal

`AutoWallsScanner.scanList` decided "the screen changed" from the raw
`GameScreenEngine` state:

```kotlin
if (frame.observation.state != first.observation.state) {
    note = "screen changed mid-scan (...); stopped at viewport $viewports (safety abort)"; break
}
```

`GameScreenEngine` is the **macro-safety** classifier, not a wall-list classifier. Its
UPGRADE_PANEL rule (`GameScreenEngine.kt:145-157`) needs the exact substring
`buildingsheroes` (0.50) plus combinations: `upgrademore`/`selectrow` 0.35,
`walllevel` 0.40, `wallx…` 0.25, `filtered` 0.20 — and anything under 0.50 falls
through to UNKNOWN at 0.1. Therefore:

* a header OCR variant (`BuildiNgs HeROes`, `Buildigs HeROes`) is tolerated by
  `WallMenu.isBuildings/isHeroes` but **not** by the engine;
* a viewport that shows **only wall rows** scores 0.25 → UNKNOWN;
* a panel whose header is a single unreadable line → UNKNOWN.

Real evidence, from the physical diagnostic bundle on this device
(`.diag-evidence/device-pull/files/diag/diag-20261117-134852-693/manifest.json`,
observation 3): the frame is fully readable — OCR read `Buildigs HeROes`,
`Elixir Collector x7`, `Elixir Storage x4`, `Air Defense x3`, `Wizard Tower x5`,
`Bomb Tower x2`, the gold/elixir/dark counters and the whole price column — and the
engine answered `screen=UNKNOWN conf=0.1`. Under the old rule that frame ended the
scan with "screen changed mid-scan (UNKNOWN)" after it had already scrolled.

That is exactly the live symptom of the installed Stage B build
(`.diag-evidence/round-3.5-b-device/REPORT.md` §3.3):

```
... viewports=2 rows=0 ... reason=no wall rows found on this frame ...
... viewports=5 rows=0 bottom=false ...
```

The list is long (the B&H panel is alphabetical; from "Air Bomb" the walls are ~10
rows down), so the scan needs 3–4 viewports to reach them. One flaky classification
inside that window kills the traversal before any wall row is seen, and the scan
never reaches the bottom.

The swipe itself is *not* the failing part: the same run logged
`GESTURE … component=AutoWallsDevice reason=scan-scroll-correct-restore
type=swipe coords=(2121,465)->(2121,832) 350ms result=completed elapsed=356ms`, so
GestureAuthority authorises and the accessibility service executes the gesture.

### 1.2 Confirmed root cause #2 — movement and bottom came from one OCR text signature

`WallMenu.framesUnchanged(previous, next)` = `previous == next && previous.isNotEmpty()`,
over `WallMenu.listSignature` (normalised OCR text below the header, **no positions**).
This is unsound in both directions:

| situation | old verdict | truth |
|---|---|---|
| both captures unreadable (empty signature) | "unchanged" → counted toward the bottom | nothing is known |
| one side unreadable | "changed" → counted as a successful scroll | nothing is known |
| same text, different positions | "unchanged" | the list moved |
| OCR drops/adds one line on a static screen | "changed" | the list did not move |

Two unreadable captures therefore produced a **proven bottom** (and a report saying
the village holds no walls); a failed capture produced a **successful scroll**. The
brief forbids exactly this: OCR may support movement detection but cannot be the
only signal, an empty signature is not movement, a changed signature is not proof of
scrolling.

### 1.3 Confirmed root cause #3 — the swipe geometry ignored the panel it was given

`AutoWallsDevice.scroll()` computed the arc from fixed screen fractions
(`SCROLL_X_FRACTION 0.78`, `SCROLL_FROM 0.68`, `SCROLL_TO 0.38`). On the real frame
in the evidence bundle that is `x=2121, y 832→465`, and the same bundle records the
builder strip as `stripRegion {top: 832, left: 1904, right: 2720, bottom: 1224}` —
i.e. **the drag started on the strip's top edge**, and neither the header box, the
measured `listTop`/`listBottom` (which `WallMenu.State` already carried) nor any row
bound was used. The diagnostic manifest even documents this as an open question
("where the list panel really is relative to the 0.78 swipe coordinate"). Nothing
could detect a swipe that landed outside the panel, and nothing could detect a
stale screenshot: the authority's frame-hash/age checks are skipped for scan swipes
by design (`frameHash = ""`, `captureTimestampMillis = 0`).

### 1.4 Confirmed defect #4 — the report hid the reason it failed

`AutoWallsScan.analyzeScan` sets `reason = "no wall rows found on this frame"`
whenever the scan ends with zero rows, and the scanner's summary line printed
`reason=${stored.reason ?: stored.scanNote ?: "ok"}`. An aborted scan therefore
looked like a scan that simply found no walls. This is why the live evidence could
not say what happened, and it is why the defect survived one whole round.

---

## 2. What was changed

New:

* `app/src/main/java/com/clahbot/walls/WallListTraversal.kt` — the traversal rules:
  positional anchors (row-identity lines with vertical bands), the independent
  visual profile comparison, `NO_EVIDENCE` as a first-class verdict, panel
  measurement from the frame's own header box, and the swipe arc derived from it.
  Pure: no Android, no device, no gesture.
* `app/src/main/java/com/clahbot/walls/WallScrollTraceSource.kt` — the read-only
  scroll trace (walk the list viewport by viewport, record panel + arc + dispatch
  result + movement verdict per step). It lives in the **wall** package on purpose:
  `com.clahbot.diag` must stay read-only and `DiagIsolationTest` enforces that
  structurally.
* `app/src/main/java/com/clahbot/walls/…` tests: `WallListTraversalTest` (15),
  `WallScrollGeometryTest` (5, Robolectric), `WallScrollTraceSourceTest` (6).

Changed:

* `AutoWallsScanner.kt`
  - the screen-change abort is now gated by confidence: a state change aborts only
    when the new state is confidently something else (`!= UNKNOWN`, confidence ≥
    `CONFIDENT_SCREEN_STATE = 0.6f`); an UNKNOWN read of a valid panel no longer
    ends a traversal that still shows its header and rows (root cause #1);
  - movement = `WallListTraversal.compareMovement(anchors, visual profile)`:
    `NO_EVIDENCE` advances neither the unchanged streak nor the movement flag;
  - bottom = two consecutive `UNCHANGED` verdicts **with evidence**, and the scan
    records whether movement was ever demonstrated — a list that never moved cannot
    report "this village holds no walls" (root cause #2);
  - the swipe is derived from the panel measured on the current frame
    (root cause #3);
  - the summary line prints `reason` **and** `note` (defect #4);
  - a wall-less-but-unverified scan says so, in words, in `scanNote`.
* `AutoWallsDevice.kt` — `scroll`/`scrollBack`/`scrollUp` take the measured panel;
  every dispatch logs the panel bounds, the strip overlap and which geometry was
  used; `observe()` attaches the OCR-free panel profile.
* `AutoWallsRuntime.kt` — `WallDevice` seam gains the panel parameter (defaulted, so
  fakes keep working) and `WallFrame.visualProfile`.
* `WallMenu.kt` — `State.headerBox`: the measured panel band, the only horizontal
  evidence of the panel on a frame.
* `WallScreenPhases.kt` — `afterScan(..., traversalDemonstrated)`;
  `WALL_LIST_EMPTY` now requires a demonstrated traversal.
* `diag/DiagModels.kt`, `diag/DiagCaptureCoordinator.kt` (`stopWhen`),
  `diag/DiagCaptureRunner.kt` (`runTrace`), `diag/AndroidDiagObservationSource.kt`
  (records the measured panel and the derived arc next to the legacy fractions).
* `service/FloatingMenuService.kt` — the diagnostic status line is the scroll-trace
  trigger; the trace dispatches only `scan-scroll` swipes through the shared
  authority and never taps.

Not touched: `GestureAuthority`, `ScanGate`, the tap gate, `allowWallTapping`, the
runtime's real-tap path, app id/signing, permissions, settings, user data.

---

## 3. Tests

`:app:testDebugUnitTest` — **101 suites, 1007 tests, 0 failures, 0 errors, 2 skipped**
(counted from `app/build/test-results/testDebugUnitTest/*.xml`; the Gradle exit code
is not trusted). Session start was 98 suites / 976 tests.

Coverage added against the brief's list:

| brief requirement | test |
|---|---|
| incorrect coordinate mapping | `WallScrollGeometryTest` (identity, scaled window, no-bounds, round-trip) |
| swipe outside the list panel | `WallScrollGeometryTest.a swipe outside the panel is detectable`, `WallListTraversalTest` panel/arc tests |
| failed gesture dispatch | `AutoWallsScannerTest.a failed scroll stops the scan without a restore`, `WallScrollTraceSourceTest.a rejected swipe stops the trace` |
| stale screenshots | swipe freshness stays a dispatch-point concern; `WallScrollTraceSourceTest` records the capture timestamp and the dispatch result per step |
| empty OCR | `WallListTraversalTest.empty OCR is never evidence`, `a capture where nothing was read is not a successful scroll` |
| unchanged viewport | `WallListTraversalTest` (static screen with a dropped OCR line) |
| genuine movement | `WallListTraversalTest` (measured shift; pixels move when anchors cannot) |
| wall-less lists | `AutoWallsScannerTest.a wall-free top still scrolls towards the real bottom`, `wall-free viewports do not stop the scan before the real bottom`, `a capture that proves nothing is neither movement nor the bottom` |
| bottom detection | `AutoWallsScannerTest.the bottom is declared when two scrolls stop moving the list`, `a list that never moves cannot claim a wall-less bottom` |
| maximum retry handling | `AutoWallsScannerTest.a capture that proves nothing…` (viewport limit + honest note), `WallScrollTraceSourceTest.a trace stops at its step limit` |

Two existing expectations were **corrected, not weakened**, both because the new
rules are stricter:

1. `an unreadable duplicate followed by two unmoved lists still ends honestly` now
   expects 2 scrolls instead of 3: the A→B pair (only one price field became
   unreadable, rows at the same positions) is now correctly an *unchanged* viewport,
   so the bottom is confirmed after the second unchanged scroll. The rule itself —
   never fewer than two consecutive unmoved scrolls — is unchanged.
2. `a list that never moves cannot claim a wall-less bottom` and the "unproven empty
   scan" assertions assert the *stricter* outcome (no bottom claim, "the bottom is
   unverified" in the note).

No safety gate was removed: the header aborts, the scan gate, the `scan-scroll`
exemption, the `Allow Wall Tapping` gate and `GestureAuthority` are untouched.

---

## 4. Build result

* `gradlew :app:assembleDebug` → **BUILD SUCCESSFUL**
* APK: `app/build/outputs/apk/debug/app-debug.apk`
* Size: **62,727,429 bytes**
* SHA-256: **F1BC576D0B4EBDF654BB0573A3CD96932E47AAA1DDD288B72AE463EE7043A570**

## 5. Physical installation and Clash verification

* **Not installed.** `adb devices` returns no device; the phone has not been on USB
  at any point in this stage. The installed build is still the Stage B APK
  (`A846…FFAE`), which carries the scrolling defect.
* **Scrolling was NOT verified in Clash of Clans.** Nothing below is a claim that
  the defect is fixed on the device; the unit tests only prove the rules.

Evidence used (all real, none synthetic): the Stage B device report and logcat
excerpt, and the physical diagnostic bundle
`.diag-evidence/device-pull/files/diag/diag-20261117-134852-693/` (frames, panel
crops, OCR lines with boxes, coordinate spaces, strip region). Extracted for
analysis to `C:\Users\HP\AppData\Local\Temp\opencode\scroll-evidence`.

## 6. What to do the moment the phone is connected

1. `adb install -r app-debug.apk` (install over data; never uninstall, never clear).
2. Confirm the gate is still closed: `files/auto_walls_config.json` must read
   `"allowTapping":false`, and the controller must show "scan only (list scroll,
   tapping off)".
3. Open Build → Buildings & Heroes in Clash, then run a scan and capture:
   `adb logcat -d -v time -s AutoClashEventLog:V GESTURE:V`
   Expected now: `header attempt=… detected=true`, per-viewport
   `scroll=N moved the list (… shifted by a median …px, evidence=VISUAL_AND_ANCHORS)`,
   `scroll=N <panel x=…y=…>` and either the wall rows or an honest
   "never moved" / "proved nothing" note — never a bare "screen changed mid-scan
   (UNKNOWN)".
4. Tap the Walls-tab diagnostic status line once to run the scroll trace, then pull
   `files/diag/<session>/manifest.json` and check `measuredSwipeFrom/To`,
   `measuredPanel`, and each `scrollStep`'s movement verdict against the
   `panel-N.jpg` crops.
5. Only when a trace shows repeated `MOVED` verdicts and then two `UNCHANGED`
   verdicts at the real bottom is Stage C/D integration of the JSON planner safe.