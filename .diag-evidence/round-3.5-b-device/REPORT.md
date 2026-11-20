# Round 3.5 Stage B — Physical device verification report

Date: 2026-11-18
Device: Infinix X6876, serial 1541831584021235, 2722×1224 landscape (physical 1224×2720)
APK: app/build/outputs/apk/debug/app-debug.apk
APK SHA-256: A8467691172678A2D0410F4CFF82CFD04C95B4DA562E00DF09CA7A09B314FFAE
APK size: 62,679,903 bytes
Version: 2.12.7 (versionCode 40)

## 1. Source-level results (this session)

- Stage R3.5-B conflict repairs C1, C2, C3, C4, C4(a), C5, C6, C7, C8 implemented.
- Automated suite: **918 tests, 0 failures, 0 errors** (95 suites), verified from
  `app/build/test-results/testDebugUnitTest/*.xml` (never from the Gradle exit code).
- Lint: not run this stage (Stage R3.5-E).

## 2. Installation results (performed)

- Pre-install data snapshot pulled to `pre-install-data.tar`
  (config, run, history, scan, sessions, overlay prefs).
- Pre-install SHA-256:
  - `files/auto_walls_config.json` — 36d2156b172e5fc0b525b3c773a261e1909e239301218d289a29db562aec55f7
  - `files/sessions.json` — 6c4d20d6f15e6c3f8adc1105b2dadb4b6ee2661388036fb5c71c78eb365255a8
  - `files/autoclash_events.log` — 2a4a79a8b188315d95fec9598222cef6fd6ff1e922ee0dfbf40c6d5e5ce50f6e
- `adb install -r app-debug.apk` → **Success** (no uninstall, no data clear).
- Post-install / pre-launch hashes: **identical to the pre-install values** (all three files).
- No `macros.json` exists on this device at either point — there were no saved macros to preserve.
- Package identity unchanged: com.clahbot 2.12.7 (40); signing configuration untouched.

## 3. Live observations (actually performed)

### 3.1 C6 — tapping confirmation cleared on process restart: **VERIFIED LIVE**

- Persisted config before launch still had `"allowTapping":true` (legacy state).
- After force-stop + `am start .ui.MainActivity`:
  `{"allowTapping":false,"currency":"BOTH","customOrder":[],"enabled":true,...}`
  Everything else (enabled, currency, strategy, scroll/confidence settings) preserved byte-for-byte except the flag.
- logcat: `I/AutoClashEventLog: auto-walls-2.0 restart: tapping confirmation cleared, re-confirm the switch to enable taps`
  (the persistent event-log file did not receive this line because the file logger was not yet
  initialised at that instant; logcat is the evidence).
- The floating controller then showed: **"On · scan only (list scroll, tapping off)"** and the
  Allow tapping switch visually OFF.

### 3.2 Accessibility / setup

- Accessibility service was OFF at start (`settings get secure enabled_accessibility_services` = null).
  Enabled for testing via:
  `settings put secure enabled_accessibility_services com.clahbot/com.clahbot.service.ClahAccessibilityService`
  and `settings put secure accessibility_enabled 1`.
- `dumpsys accessibility` confirmed: bound service label AutoClash,
  eventTypes=TYPE_WINDOW_STATE_CHANGED, enabled.
- Note: the dashboard "Setup needs attention / Accessibility is off" card did not refresh after
  the adb enable (UI state stale); the service was functionally bound and capture worked.

### 3.3 Read-only scan run with tapping OFF: **OBSERVED**

A read-only Auto Walls run was active while tapping was off (start trigger not identified —
controller was open on its Walls tab and the run loop polled for results). Observed live:

- `auto-walls-2.0 scan pkg=com.supercell.clashofclans rows=0 eligible=0 selected=- viewports=2
  bottom=false builders=UNCERTAIN reason=no wall rows found on this frame tapping=false`
- `... viewports=5 ... reason=no wall rows found on this frame tapping=false`
- `... viewports=0 ... reason=Buildings & Heroes list not detected - open the wall list, then tap
  Scan screen again tapping=false`
- `auto-walls run: UNKNOWN_SCREEN scroll failed verified=0`
- The run keeps retrying (approximately every 30 s); the device disconnected before it could be
  observed reaching wall rows. It is read-only: `tapping=false` on every scan log line.

### 3.4 GestureAuthority ownership for scan scrolls: **OBSERVED**

Every scan scroll and restore swipe in the captured window was routed through the single
dispatch point:

```
I/GESTURE: t=1794986659050 route=authority auth=200765258 component=AutoWallsDevice
  reason=scan-scroll-correct-restore type=swipe coords=(2121,465)->(2121,832) 350ms
  result=completed elapsed=356ms
```

and mirrored into `AutoClashEventLog`. The command shape matches the C1/C4 design
(component + reason + authority hash + result).

### 3.5 Build-menu (Buildings & Heroes) recognition: **PARTIALLY VERIFIED**

- With the real panel open, the header reader detected it on the true device frame:
  `auto-walls-2.0 header attempt=0 detected=true band=matched at y=33..65 from
  [Request | BuildiNgs HeROes | 9 080 1O | 20 444 574 | Hidde Tesla | BH 36M | K-A-SH-M--R |
  Hidden Tesla | 141971 | 23H 40M | Hidden Tesla | i811]`
  This is the recorded OCR-tolerance case (`BuildiNgs HeROes`) succeeding on live output.
- The game was left on the B&H panel from a previous session; a deliberate Build-button tap
  (device 2540,1108) was issued but the device disconnected before the resulting screen could be
  captured. A clean full scan (rows detected, scrolling, bottom) on the panel was **not**
  completed.

### 3.6 Overlay interference (live finding)

With the floating controller panel open, screen capture falls back to the display
(`window screenshot failed id=21327 code=3`) and the overlay is inside the capture, so the
screen state reads `UNKNOWN` / `TRANSITIONING` and the scan safety-aborts. This is a real
operational issue for scans started from the floating controller: the controller should be
minimised/hidden for the duration of a scan, or the scanner should restrict capture to the game
window. Recorded as an open item for Stage R3.5-C/D.

## 4. Checks NOT completed (pending — device disconnected at ~12:56)

The phone dropped off USB during the Build-menu tap and did not come back after 6 reconnect
attempts; no further physical checks were possible.

| Check | Status |
|---|---|
| Attack-macro playback through GestureAuthority (ATTACK_MACRO, fresh observation) | **NOT PERFORMED** — no macro exists on the device (`0 saved`) |
| Recovery gestures with Allow Wall Tapping OFF (C3 live) | **NOT PERFORMED** — requires an active attack / popup |
| Scan-gate refusal live (C1) | **NOT PERFORMED** — needs two concurrent scan attempts |
| Concurrent scan refusal live | **NOT PERFORMED** |
| Gesture ownership across a row tap (C2 live) | **NOT PERFORMED** — no wall taps permitted |
| Clean full scan: row detection, verified scrolling, bottom detection | **NOT COMPLETED** — device disconnected |
| No wall-upgrade tap bypassing GestureAuthority | Partially evidenced: `tapping=false` on all scan lines and no wall-upgrade GESTURE lines in the captured window; **not proven by a row-tap-negative test** |
| Build-menu tap from the Build button | **NOT CONFIRMED** — tap issued, screen not captured |
| Real wall-upgrade taps | **KEPT DISABLED** throughout (config `allowTapping:false`; no upgrade tap issued) |

## 5. Evidence files

- `pre-install-data.tar` — app data snapshot before install
- `state-01.png` — app after restart (accessibility off card)
- `state-02-accessibility-on.png` — after adb accessibility enable
- `state-03-game.png` — "Welcome Back Chief" popup
- `state-04-home.png` — dashboard with Auto Walls panel (old scan 00:44:47)
- `state-05-game-resumed.png` — floating controller on Walls tab, game loading
- `state-06-game-loaded.png` — real B&H panel + controller + scan result 12:53:48
- `state-07-overlay-closed.png` — controller main page: "scan only (list scroll, tapping off)"
- `state-08-controller-closed.png` — clean home village
- `logcat-live.txt` — empty (continuous capture produced no file before the device dropped);
  the log lines quoted above are from in-session `adb logcat -d -v time -s AutoClashEventLog:V GESTURE:V`
  output and are reproduced verbatim in this report.

## 6. Verdict

Stage R3.5-B foundation is **partially physically verified**:

- Install-over-data integrity: verified.
- C6 restart clear: verified live, with the new log line.
- Read-only scanning with tapping OFF: observed; scans gate and scroll through
  GestureAuthority; no upgrade taps.
- Live header recognition (including OCR-tolerant case): observed.
- Attack macros, recovery gestures, scan-gate refusal, concurrent-scan refusal, ownership
  release and full row/scroll verification remain **pending**.

Per the instruction, Stage R3.5-C work in this session is restricted to JVM-pure reconciliation,
profile-priority queue and dry-run decision components. Live menu navigation, scrolling and any
gesture-execution change stay deferred until the phone is available and the pending checks are
completed.
