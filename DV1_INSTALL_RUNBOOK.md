# DV-1 installation runbook — CLEAN INSTALL (Android 16, X6876), v1 → v2 signing

**Status:** DRAFT FOR REVIEW — **nothing below has been executed.**
**Local artifact — never commit** (same rule as `DEVICE_PASS.md`).

## Strategy change (user decision, 2026-11-13)

Clean install. **Existing AutoClash app data is NOT preserved.** Uninstalling the
installed app permanently destroys all of its local data — this is explicitly
accepted by the user. Consequently the previous plan's backup, staging APK,
restore procedure, hash-restoration checks and restore-based rollback are
**removed** and are not executed at any point. No new backup is created.

Device: Infinix GT 30 (X6876), serial `1541831584021235`, 1224×2720, Android 16,
no root. In Git Bash, `adb` =
`C:/Users/HP/AppData/Local/Android/Sdk/platform-tools/adb.exe`,
`aapt`/`apksigner` =
`C:/Users/HP/AppData/Local/Android/Sdk/build-tools/35.0.0/aapt` / `apksigner.bat`.

## Ground rules binding this runbook

- The six local commits (`363605e`, `1806b39`, `6e6b900`, `a70b717`, `69bae04`,
  `ff241be`) stay exactly as they are. No push, no rebase, no force-push, no
  history rewrite, no new commits.
- **Signing credentials stay untouched and secure:** they live only in gitignored
  `local.properties` (v2 keystore at `C:/Users/HP/.android/autoclash/
  autoclash-release-v2.jks`, alias `autoclash`, cert
  `C7:FB:89:3D:…:01:C1:D6:79`) and in the already-configured GitHub Actions
  secrets. Nothing in this runbook prints, copies, moves or edits them. Builds
  read them; no command below echoes their values.
- **No Android security protections are disabled:** Play Protect and the package
  verifier stay ON. No `settings put global verifier_*` or
  `package_verifier_enable 0` anywhere. If Play Protect shows a scan warning for
  the sideloaded APK, STOP and let the user decide on-screen — never silence the
  verifier to get past it.
- Every section after the approval gate waits for that approval.
- Never tap while the user is using the phone; check
  `dumpsys window | grep mCurrentFocus` before any interaction.

---

## 1. Build the final release APK (no device contact)

Built in the **main tree** at `ff241be` — no worktree, no temporary edits, no
staging APK (the clean-install strategy needs no debuggable variant at all).

```bash
./gradlew :app:testDebugUnitTest      # gate: expect ~409 tests / 0 failures / 2 pre-existing skips
./gradlew :app:assembleRelease        # needs JDK17; signs with the v2 key from gitignored local.properties
cp app/build/outputs/apk/release/app-release.apk .release/dv1-final-v2.apk
sha256sum .release/dv1-final-v2.apk   # record — this hash is the artifact's identity
```

Note: no version bump is authorized, so the build still reports
`versionCode 40 / versionName 2.12.7` — the **same** numbers as the installed
app. That is harmless for a clean install (fresh install after uninstall), but it
means version numbers cannot distinguish old from new; the **signing
certificate** and the recorded sha256 do. Both are captured in section 2.

## 2. Pre-uninstall verification (all green BEFORE anything is destroyed)

```bash
# 2.1 Package identity of the new APK
aapt dump badging .release/dv1-final-v2.apk | grep -E "package:|sdkVersion|native-code"
#   expect: package: name='com.clahbot' versionCode='40' versionName='2.12.7'

# 2.2 Signing certificate — must be the rotated v2 cert, must NOT be the retired v1 cert
apksigner.bat verify --print-certs .release/dv1-final-v2.apk | grep SHA-256
#   expect: C7:FB:89:3D:59:1D:78:1C:29:14:C6:F8:73:35:08:CD:7F:32:17:5C:74:97:B9:77:7F:CD:19:4C:01:C1:D6:79
apksigner.bat verify --verbose .release/dv1-final-v2.apk | head -5   # expect: Verifying / true

# 2.3 Device readiness
adb devices                                            # expect: 1541831584021235  device
adb -s 1541831584021235 shell df -h /data | tail -1     # expect: well over ~200 MB free for a ~51 MB APK
adb -s 1541831584021235 shell dumpsys window | grep mCurrentFocus
adb -s 1541831584021235 shell dumpsys package com.clahbot \
  | grep -E "versionCode|versionName|flags|lastUpdateTime"
#   record the installed state (expect: 40 / 2.12.7, no DEBUGGABLE) — evidence
#   of what is about to be removed.
```

**Verification checklist (all must be ticked before the approval gate):**

- [ ] Unit gate green (section 1)
- [ ] Package name `com.clahbot`, versionCode 40, versionName 2.12.7
- [ ] Signer = v2 cert `C7:FB:…:D679`; retired cert `67:19:86:75:…` absent
- [ ] `apksigner verify` = true; APK sha256 recorded
- [ ] Device connected; enough free space; current focus known
- [ ] Installed state recorded (versionCode, flags, lastUpdateTime)

---

## ★ APPROVAL GATE A — the exact point where approval is required

**Everything above is reversible; everything below is not.**

> **STOP HERE. Do not run section 3 until the user explicitly approves the
> uninstall in a reply, with the section-2 checklist results in front of them.**
>
> The approval must acknowledge, in particular, that section 3 permanently
> destroys all local app data — macros, attack records, sessions, taught
> recoveries, image triggers, unknown-screen captures, preferences and the
> on-device copy of legacy `walls.json` (with its 17 archived history entries) —
> and that **no new backup will be made**. The only surviving copies are the
> historical PC-side pulls already in `device-backup/` (unchanged; still the
> archive of record per `DV1_PLAN.md` §1).

---

## 3. Post-approval: force-stop and uninstall (DESTRUCTIVE — only after Gate A)

```bash
adb -s 1541831584021235 shell am force-stop com.clahbot
adb -s 1541831584021235 uninstall com.clahbot           # expect: Success
adb -s 1541831584021235 shell pm path com.clahbot       # expect: (no output)
```

## 4. Install the new APK

```bash
adb -s 1541831584021235 install .release/dv1-final-v2.apk     # expect: Success
adb -s 1541831584021235 shell dumpsys package com.clahbot \
  | grep -E "versionCode|versionName|flags|ceDataInode|deDataInode|lastUpdateTime"
#   expect: 40 / 2.12.7, NO DEBUGGABLE flag, fresh inodes, new lastUpdateTime.
#   If Play Protect shows a scan warning on first launch: STOP, do not disable
#   any verifier, let the user decide on-screen.
```

## 5. Re-grant permissions (fresh install ⇒ all grants reset)

```bash
D=1541831584021235

# Overlay (SYSTEM_ALERT_WINDOW):
adb -s $D shell appops set com.clahbot SYSTEM_ALERT_WINDOW allow
adb -s $D shell appops get com.clahbot SYSTEM_ALERT_WINDOW          # expect: allow

# Notifications (runtime permission on 13+):
adb -s $D shell pm grant com.clahbot android.permission.POST_NOTIFICATIONS

# Accessibility — MERGE, never overwrite (fix requested: existing enabled
# services of OTHER apps must be preserved):
SVC=com.clahbot/com.clahbot.service.ClahAccessibilityService
CUR=$(adb -s $D shell settings get secure enabled_accessibility_services | tr -d '\r')
case "$CUR" in
  null|"") NEW="$SVC" ;;                # nothing enabled yet → just ours
  *"$SVC"*) NEW="$CUR" ;;               # already present → leave untouched
  *)        NEW="$CUR:$SVC" ;;          # append ours to the existing list
esac
adb -s $D shell settings put secure enabled_accessibility_services "$NEW"
adb -s $D shell settings put secure accessibility_enabled 1
adb -s $D shell settings get secure enabled_accessibility_services   # verify: list contains ours AND any pre-existing entries
adb -s $D shell dumpsys accessibility | grep -A2 clahbot             # expect: service bound

# Battery-optimization exemption:
adb -s $D shell dumpsys deviceidle whitelist +com.clahbot
adb -s $D shell dumpsys deviceidle whitelist | grep clahbot
```

**Shizuku (manual UI step):** Shizuku's own pairing survives the reinstall, but
per-app authorization does not — open the Shizuku app → Authorized applications
→ tick AutoClash. Verify inside AutoClash that gesture input works before any
automation testing.

## 6. Launch and smoke tests (then scan-only Auto Walls)

```bash
adb -s 1541831584021235 shell monkey -p com.clahbot -c android.intent.category.LAUNCHER 1
sleep 5
adb -s 1541831584021235 logcat -d -s AutoClashEventLog:I AutoClashResults:I > logs/dv1-clean-launch.txt
#   expect: no FATAL / AndroidRuntime; normal first-run load lines
#   ("walls: no file yet, using defaults" is CORRECT on a clean install).
adb exec-out screencap -p > shots/dv1-clean-dashboard.png
```

**Basic smoke (UI, no automation):** dashboard renders; Macros screen opens
(expected **empty** — data loss accepted); Settings opens; floating controller
starts and the overlay shows (overlay grant working); accessibility shows bound
in-app; Shizuku input responds.

**Scan-only Auto Walls testing** (tapping stays disabled everywhere; `allowTapping`
is never restored from disk and must remain false):

1. Auto Walls 2.0 card: confirm it comes up **OFF with defaults** (clean
   install — no migrated state; this is the expected result, not a defect).
2. Open Clash on the device screen, then **Scan game screen (12 s)** from the
   card. Watch it complete without any tap from the app other than your own
   scan-button press.
3. Expected: a real frame is captured, OCR runs, the scan report is shown and
   `auto_walls_scan.json` is created — the **first** Auto Walls file to exist.
   This is the corrected-T5 rule in action: before the scan, absence of all five
   `auto_walls_*` files is a **PASS**; files appear only from genuine use. No
   run/history state is fabricated to make them exist.
4. Optional second scan with a different screen (e.g. village) to confirm the
   report updates and stays read-only.
5. Capture: `adb logcat -d -s AutoClashEventLog:I > logs/dv1-scan.txt` and a
   screenshot of the scan report.

**Exit condition:** smoke + scan-only tests recorded in `logs/` and `shots/`;
release gate verdict then reported back for the ten-item report flow.

## 7. If anything fails

- **Failure before Gate A:** nothing destroyed — fix and re-verify.
- **Failure after Gate A** (install failure, crash on launch, Play Protect
  block): there is no data-restoration rollback by design. Recovery is
  diagnostic only: keep the logs/screenshots, and if the build itself is
  defective, rebuild from the untouched tree (six commits unchanged) and repeat
  from section 2 with a new sha256. Re-installing the old v40 APK
  (`.release/AutoClash-2.12.7.apk`) is possible as a fallback **but its local
  data is gone regardless** — state that plainly if it is ever chosen.
