# Round 3.5 — Tasks A–G: implementation and verification report

Date: 2026-11-19
Branch: `round3.5-next-update` (HEAD `7717a46`, work uncommitted, not pushed)
Scope: Auto Walls scanner correctness (bottom latch, Run-now acknowledgement),
builder authority from imported JSON, diagnostics simplification, upgrade-workflow
design, Village Planner A1–A9 re-audit.

This report separates, deliberately:
1. source changes,
2. automated test results,
3. physical device results,
4. behaviour that is **not** verified,
5. blockers.

No physical-fix claim is made below. A physical device was **not attached** during
this verification run (`adb devices` returned an empty list), so nothing in this
round has been re-tested on hardware.

---

## 1. Source changes

### A. Bottom detection and scrolling (`AutoWallsScanner.kt`, `WallListTraversal.kt`)

- `compareMovement` now treats **positional anchors as authoritative**:
  - both captures lack anchors → `NO_EVIDENCE`;
  - visual profile unavailable → `ANCHORS_ONLY`;
  - anchors and pixels disagree → `VISUAL_AND_ANCHORS` with the text
    "visual disagreed - anchors govern".
  - `NO_EVIDENCE` never produces movement and never feeds the bottom.
- `scanList` has a terminal `TraversalState` latch:
  - on `unchangedScrolls >= BOTTOM_UNCHANGED_SCROLLS` (2) and a measured panel it
    sets `BOTTOM_CONFIRMED`, `bottom = true`, `stopReason = "bottom-confirmed"`
    and **breaks on the same iteration**;
  - a guard before every swipe increments `gesturesAfterBottom` and logs
    `BUG scroll suppressed after BOTTOM_CONFIRMED` if the loop ever reached it.
    Tests assert `gesturesAfterBottom=0` and that the guard line never appears.
- `NO_EVIDENCE` no longer resets `unchangedScrolls`; a separate
  `MAX_UNREADABLE_CAPTURES = 3` stops an all-unreadable scan with
  `stopReason=unreadable-cap` and an unproven bottom.
- Every stop sets an exact reason: `bottom-confirmed`, `viewport-cap`,
  `scroll-attempt-cap`, `scroll-failed`, `capture-failed`,
  `header-unreadable-unmoved`, `header-disappeared`, `unmoved-unmeasurable-panel`,
  `unreadable-cap`, `screen-changed`.
- The restore log carries `stopReason`, `lastViewport`, `bottom`, `movement`,
  `gesturesAfterBottom`.
- Existing pinned scanner log substrings were preserved (asserted by existing
  tests).

### B. Run Now acknowledgement (`FloatingMenuService.kt`, `AutoWallsScanner.kt`, `AutoWallsDevice.kt`)

- `launchAutoWallsScan` sets `autoWallsScanStarting = true` and calls
  `setWallScanBusy(true, "Starting scan...")` **synchronously on the click**,
  before the coroutine, capture or gesture. Both scan buttons are disabled in
  that same call.
- Timing landmarks are logged against the click:
  `click-received`, `starting-displayed`, `scan-lock-acquired`,
  `scan-lock-refused`, `build-gesture-dispatch`, `build-menu-ready`,
  `capture-requested` / `capture-completed` (with `captureIndex`).
- No arbitrary sleep was added for acknowledgement.
- The one-shot Build-nav permission remains separate from upgrade permission;
  Build is not double-tapped when the panel is already open; a menu-open failure
  aborts with the observed reason and no list scan.

### C. Builder authority = imported JSON (`WallBuilderAuthority.kt` new, `FloatingMenuService.kt`)

- New consumer-side contract:
  - `BuilderAvailability.Unknown(reason)` — cannot authorise;
  - `BuilderAvailability.Known(totalRegular, freeRegular, busyRegular, source,
    goblinAvailable, apprentice, bob)` — authorises only when the arithmetic is
    consistent and `freeRegular > 0`.
- Goblin, Builder's Apprentice and B.O.B are separate fields; none can satisfy a
  regular builder slot.
- The floating panel now renders:
  `Builders: unknown (no imported profile with builder data) · upgrades blocked`
  and appends any OCR reading as `screen reading (not authority): …`.
- The XML placeholder was changed to the same truthful wording.
- No JSON parser or builder arithmetic was added outside the planner package. No
  planner file or planner test was edited.
- The OCR detection path (`BuilderDetection`, `WallBuilderState`) remains in the
  code and in the scan report as device evidence, but cannot authorise anything.
- Interface request for the planner owner:
  `.diag-evidence/round-3.5-builder-json-interface.md`.

### D. Diagnostics (`overlay_controller.xml`, `FloatingMenuService.kt`)

- `btnWallDiag` and `wallDiagImagesSwitch` were removed from the normal overlay.
- The status line (`tvWallDiagStatus`) is now the entry point:
  - tap → read-only scroll trace (`DiagCaptureRunner.runTrace`);
  - long-press → 3-frame capture, **debug builds only** (`BuildConfig.DEBUG`).
- `diagImagesEnabled` defaults to `false`; there is no continuous capture.
- Lightweight event logging and the wall-scroll trace remain.

### E. Upgrade workflow design (no implementation)

`.diag-evidence/round-3.5-upgrade-workflow-design.md` documents the nine stages:
full scan → reconcile with imported JSON → eligible plan + dry-run preview →
return via visual anchors → re-read/confirm identity, level, count, price →
(separately authorised future stage) one upgrade tap → classify the next screen
(wall detail / quantity / confirm / running / shop-offer / unknown) → verify state
and resource change → record exactly one idempotent verified event.
It states explicitly that a row tap is **not** an upgrade and that gems,
speed-ups, the Goblin offer, the Apprentice and B.O.B are outside the path.

### F. Planner re-audit

`.diag-evidence/round-3.5-f-planner-reaudit.md` re-checks A1–A9 against the
current source. **All nine remain open**; none may be assumed fixed. The document
gives the current line references, reproductions and the tests the planner owner
should add. Planner files were not modified.

### G. Safety

- No wall-row, piece, quantity, upgrade or confirm tap was added.
- `allowWallTapping` is never enabled by the new code; Run Now remains scan-only.
- The shared `GestureAuthority` is preserved; there is no direct-dispatch
  fallback.
- Nothing was uninstalled, cleared or re-signed.

---

## 2. Automated verification

| Check | Result |
|-------|--------|
| Focused walls suite (after Task A/B/C changes) | 30 suites, **548 tests, 0 failures, 0 skipped** |
| Full JVM unit suite | 105 suites, **1067 tests, 0 failures, 0 errors, 2 pre-existing skips** |
| `:app:lintDebug` | **0 errors, 183 warnings** |
| `:app:assembleDebug` | **BUILD SUCCESSFUL** |

New/updated tests of note:

- `WallBuilderAuthorityTest` (new, 9 tests): unknown refuses, stale reason is
  named, inconsistent planner numbers refused, Goblin never fills a regular slot,
  Apprentice/B.O.B stay separate, OCR is labelled diagnostic-only.
- `AutoWallsScannerTest` additions:
  - noisy pixels at the true bottom cannot restart the swipe loop
    (asserts `stopReason=bottom-confirmed`, `gesturesAfterBottom=0`, no
    suppressed-swipe guard line);
  - three consecutive unreadable captures stop the scan honestly;
  - an incomplete traversal never emits `COMPLETE`;
  - Run-now timing landmarks are measured from the click and ordered
    lock → gesture → menu-ready.

### Build artefact

```
app/build/outputs/apk/debug/app-debug.apk
size:   62,149,009 bytes (59.27 MB)
sha256: 2D46967889492A5F98787FEA70ED2FEA123DD150DB7B8B967ED3D77D8FE85195
```

The APK was **not installed** in this run because no device was attached. Use
`adb install -r app/build/outputs/apk/debug/app-debug.apk` on a connected device.

---

## 3. Physical device results

**None in this run.** `adb devices -l` listed no attached device after the build
finished, so:

- the bottom latch has not been observed on the Infinix X6876;
- the "Starting scan..." acknowledgement has not been timed on hardware;
- the simplified overlay has not been visually inspected on the device;
- the builder line has not been seen rendering the planner-`Unknown` text.

The earlier installed build
(`SHA-256 1EAD0A467C31D530CE4C95088EBC292E31A57D8727902B8ECB0C8ABEE50584AB`)
predates these changes and is **not** evidence for them.

### Device test script for the next attached run (tapping OFF)

1. Install with `adb install -r …`; keep app data.
2. Confirm Auto Walls is on and **Allow Wall Tapping is off**.
3. Tap **Run Now** and immediately verify:
   - both scan buttons are disabled and `tvWallRunStatus` shows
     `SCAN ACTIVE - Starting scan...`;
   - logcat contains `click-received` then `starting-displayed` with a small
     `sinceClickMs`.
4. Watch the list: it must stop at the bottom and not keep swiping. Verify
   `auto-walls-2.0 scan restore … stopReason=bottom-confirmed … gesturesAfterBottom=0`.
5. Repeat on a village whose wall list is short, and once with the game paused
   so captures fail: the scan must stop with `capture-failed` or
   `unreadable-cap`, never with a false bottom.
6. Verify the overlay shows no Diag 3 Shots button and no Save Images switch;
   tap the status line to run the scroll trace.
7. Verify the builder line says `Builders: unknown … upgrades blocked` and any
   OCR text is prefixed `screen reading (not authority)`.

---

## 4. Not verified / unverified behaviour

- No physical-device confirmation of anything above.
- The builder interface is **not implemented**: the panel always reports
  `Unknown` because no planner source exists yet. That is intentional, not a
  regression.
- The upgrade workflow is design-only; no screen-transition classifier or
  idempotent event id exists.
- A1–A9 are open; the planner must not authorise taps yet.
- No device test of the debug-only long-press capture path.

---

## 5. Blockers

1. **Builder authority interface** — blocked on the Village Planner owner
   supplying validated regular-builder totals/free counts and active jobs,
   with Goblin/Apprentice/B.O.B kept separate. Until then upgrades stay blocked
   (by design).
2. **A1–A5 (planner-owned)** corrupt inventory / fail open on scan binding;
   A6–A9 weaken the gate. No planner file was edited per the boundary rule.
3. **No attached device** — physical verification of A/B/D and the overlay
   remains outstanding. No physical-fix claim is made until it is done.
4. Registry/planner authorization should remain off until A1–A9 are corrected
   and the boundary tests are re-run.

---

## 6. Files touched in this round

Source:
- `app/src/main/java/com/clahbot/walls/WallBuilderAuthority.kt` (new)
- `app/src/main/java/com/clahbot/walls/AutoWallsScanner.kt`
- `app/src/main/java/com/clahbot/walls/WallListTraversal.kt`
- `app/src/main/java/com/clahbot/walls/AutoWallsDevice.kt`
- `app/src/main/java/com/clahbot/service/FloatingMenuService.kt`
- `app/src/main/res/layout/overlay_controller.xml`

Tests:
- `app/src/test/java/com/clahbot/walls/WallBuilderAuthorityTest.kt` (new)
- `app/src/test/java/com/clahbot/walls/AutoWallsScannerTest.kt`

Documents:
- `.diag-evidence/round-3.5-builder-json-interface.md` (new)
- `.diag-evidence/round-3.5-upgrade-workflow-design.md` (new)
- `.diag-evidence/round-3.5-f-planner-reaudit.md` (new)
- `.diag-evidence/round-3.5-final-report.md` (this file)
