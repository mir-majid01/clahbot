# Round 3.2 — Evidence Report (AutoClash diagnostics)

Date: 2026-11-17. Evidence-analysis round only. **No source code modified, no gestures sent by this round's tooling, no new scans, no commits.**

Device `1541831584021235` (Infinix X6876) was **offline for this entire round** — `adb devices` empty, no Android USB device in Windows PnP, retried after `kill-server`/`start-server`. The two diagnostic sessions could therefore **not be pulled or hashed**; every device-file deliverable below is marked BLOCKED. All evidence in this report comes from two user-supplied artifacts recorded on the same device minutes after the sessions.

> Standing disclosure (from the reinstall step, before this round): one stray `input tap 1200 320` was sent while the floating controller was NOT running, landing as a harmless single tap inside Clash of Clans. No other game inputs were ever sent; all interactions in the recording are the user's own hands.

---

## 0. Evidence sources actually possessed

| Artifact | Identity | SHA-256 |
|---|---|---|
| Screen recording, 48.31 s, 1280×576, h264+aac | `WhatsApp Video 2026-11-17 at 12.36.54 AM.mp4` (upload dir) | `1427808C2B35C2F1BF55FA03EE749BD86AA9036F8A8820E5930EC48D0C7C0B27` |
| Screenshot (overlay + game HUD), 210 308 B | `WhatsApp Image 2026-11-17 at 12.36.55 AM.jpeg` | `62D4C96CB70DAAA02515E0D3501619B714CB4C100B3419601D090A257724019C` |
| Pre-reinstall app-data backup (restore source) | `appdata.tar`, 4 555 264 B | `3281FC43…AAC4CC` (full hash recorded at backup time) |
| Installed diagnostic build | `app-debug.apk`, APK SHA-256 `419EC5A3C9B53C2FF34103FC01F4529048A3D4538F19040530A75B983F69158D`, cert `65175c19…cc2c60` | — |
| Device diag folders `files/diag/diag-20261117-134709-946/`, `files/diag/diag-20261117-134852-693/` | **BLOCKED — device offline** | — |

Method: motion analysis with ffmpeg+numpy (vertical and horizontal shift search over all frame pairs, 15 fps); PC-side OCR using the app's own PP-OCRv4 rec model (`.ocr-work/RecSweep.java`, onnxruntime, offline) over 2 fps full frames, 2×/3×/4× region crops, and a dedicated scan-line strip at 12 sample times. Raw outputs: `coc-rec/digest.txt`, `coc-rec/crops.txt`, `coc-rec/scanline.txt`.

Clock note: device clock ≈ +13 h vs PC. Session names decode exactly per `DiagCaptureRunner.kt:95-96` (`diag-yyyyMMdd-HHmmss-ms%1000`): session 1 start **13:47:09.946**, session 2 start **13:48:52.693** device time (= 00:47:09 / 00:48:52 PC).

---

## 1. Timeline of observed events

Recording time (t) is video time; device time is given where a stamp is visible. Recording start maps to device ≈ 13:48:5x (±1 min; see §6 caveat).

| t (video) | Event | Evidence |
|---|---|---|
| 0.0 | Overlay already shows: last scan stamp **"13:48:56 · com.supercell.clashofclans"**, result "1 row(s) (1 identified · 0 partial · 0 uncertain)", "Gold 2,847,743 · 0 walls · Elixir unreadable · null walls", "Builders: uncertain · Goblin offer: unknown", banner **"DIAG DONE — 3/3 usable · /data/user/0/com.clahbot/files/diag/ diag-20261117-134852-693"** | left-crop OCR t=0 (13:48:56 stamp < 3.3 s after session-2 start 13:48:52.693) |
| 0–16 | Village view (Walls-tab help text visible). Status text cycles; ≈2.5 s a scan starts ("Scanning the walls…") | digest t=0–16 |
| 16–17.5 | Overlay shows **"Buildings & Heroes list not detected — open the wall list, then tap Scan screen again"** AND "scan is already running" (double-state message) | digest t=17.0 |
| 21.4–21.6 | **Buildings & Heroes menu opens** (scene change; right side thereafter reads "Buildings & Heroes" header) | motion analysis + right-crop OCR t=22, 32 |
| 22–32 | Overlay: **"list not detected · 0 row(s) · nothing eligible"**, "Gold 2,847,743 · 0 walls · Elixir unreadable · null walls", **"Builders: 0/5 free · 5 busy · Goblin offer: yes"** — while the B&H list is open and no shop is open | left-crop OCR t=22, 32 |
| 31–41 | B&H list content readable: rows "Barbarian King", "Crafting statio…", "…Defensed", "…Acquired", "suggested upgrade" — **building rows, no wall rows**; small scene events (user taps) | digest t=31–41 |
| 42–46 | Overlay: "0 row(s) … nothing eligible", "no wall rows found on this frame", **"Builders: uncertain · Goblin offer: unknown"**; scan stamp now reads 13:5?:21 (OCR ambiguous, monotonic advance) | left-crop OCR t=42, 46; scanline t=44 |
| 20→44 | Scan-line stamp advances monotonically: **13:48:56 (t≤16) → 13:49:56 (t=20–40) → 13:5?:21 (t=44)** ⇒ at least two further scan runs during the recording | scanline OCR sweep |
| 45.3–46.9 | Screen transition; 46.93 s: +40 px global shift = **notification shade pulled down** (clock 00:48/00:49, "USB debugging connected 11m", "AutoClash 3m", "Tue Nov 17", WhatsApp voice message) | motion + digest t=47–48 |

**Swipes: none.** Over all 725 frames, both vertical and horizontal shift searches found **zero list-scroll runs** (720/724 pairs at shift 0; the only motion is the 40 px shade pull). So: first swipe — **never occurs in this recording**; swipe followed by reverse swipe — **not observed**; the viewport never moves. "Safety abort · stopped at viewport" text appears in the overlay (t≈42–46) without any actual scroll having happened in the video.

Session correlation: the recording displays session 2's completed banner and contains the 13:48:56 scan (3.3 s after session-2 start). Session 1 (13:47:09.946) is not visible in the recording. The recording therefore documents the end of session 2 plus at least two post-diagnostic scans of the **same static screen**.

---

## 2. Builder-detection evidence table

Device manifests (per-observation fractions, boxes, face scores/margins) — **BLOCKED** until reconnect. What the recording + screenshot prove:

| # | Source | Overlay builder line | Game HUD (ground truth) | Contradiction |
|---|---|---|---|---|
| B1 | Screenshot (t≈0 state) | "Builders: 0/5 free · 5 busy · Goblin offer: yes" | Badges **"1/6"** and **"1/2"** bottom-right; "Free!" offer label | App says 0/5 free; HUD says 1 of 6 free. App also says 5 busy — denominator wrong (5 vs 6) |
| B2 | Recording t=0 | "Builders: uncertain · Goblin offer: unknown" | (village view) | — |
| B3 | Recording t=22–32 | "Builders: 0/5 free · 5 busy · Goblin offer: yes" | B&H list open; no shop open | "Goblin offer: yes" with no offer UI on screen |
| B4 | Recording t=42–46 | "Builders: uncertain · Goblin offer: unknown" | **same screen state** as t=22–32 | Same screen → different builder verdict across consecutive scans |
| B5 | Elixir (same table scope) | "Elixir unreadable · null walls" | HUD elixir ≈ 2 599 380 / 2 699 380 (both readings nonzero) | Resource is visibly readable; reported unreadable |

Findings the evidence *does* support (no formula inference):
- The displayed **0/5 free · 5 busy** is not supported by the visible HUD badges (1/6, 1/2) — the result is wrong on screen, independent of code.
- The builder verdict **oscillates between "0/5 free · 5 busy" and "uncertain"** across scans of the same screen state within one 48 s window — instability in the detection pipeline, not a stable screen property.
- **Goblin offer "yes" appears with no shop/offer screen open** (B&H list open, t=22–32) — it cannot be an actual visible offer indicator; it is consistent with an OCR-keyword false positive. When it reports "unknown", the same screen again. Mechanism confirmation needs the manifest's OCR text (BLOCKED).
- Badge-region OCR from the recording fails (graphical badges), so the HUD ground truth comes from the user's own screenshot, which is high-resolution and unambiguous.

## 3. Wall-panel / scrolling evidence table

| # | Question | Observed | Evidence |
|---|---|---|---|
| W1 | Visible panel boundaries/header | "Buildings & Heroes" header readable in right-crop OCR at t=22, 32, 42, 46 | crops.txt |
| W2 | Is the captured screen the expected wall-upgrade list? | **No — it is the Buildings & Heroes menu.** Rows visible are building rows ("Barbarian King", "Crafting statio…", "suggested upgrade"); no wall rows anywhere in 48 s | digest t=31–41 |
| W3 | Does the list contain wall rows? | None visible; overlay itself states "no wall rows found on this frame" (t=42–46) | left-crop OCR |
| W4 | Does list-panel geometry match production swipe coordinates? | **Not verifiable without the device** (manifest geometry + `uiautomator` both unavailable). No scrolling occurred, so no coordinate evidence exists in the recording | — |
| W5 | Does the header disappear due to real transition or detection failure? | Header stays visible; the overlay nevertheless reports **"Buildings & Heroes list not detected · 0 row(s)"** for the whole time the list is open ⇒ **detection failure, not screen transition** | digest t=17–46 |
| W6 | Scrolling during the workflow | **Zero scroll** (vertical and horizontal motion runs = 0 over 725 frames); "stopped at viewport (safety abort)" appears anyway | motion analysis |

## 4. Artifact hashes — see §0 table. Device diag files remain to be pulled (`adb -s 1541831584021235 exec-out run-as com.clahbot tar -cf - files/diag`) and hashed on reconnection. ≤3 sessions are retained with eviction, and both named sessions were confirmed created after the 13:42:28 reinstall (old APK contains zero `com/clahbot/diag` entries), so they should still exist unless a third session evicted session 1.

## 5. Confirmed defects vs unresolved hypotheses

Confirmed (screen-visible, code-independent):
1. **Builder result contradicts HUD** — "0/5 free · 5 busy" vs badges "1/6", "1/2".
2. **Builder verdict unstable** — "0/5 free" ↔ "uncertain" across consecutive scans of the same screen state.
3. **Goblin offer flagged "yes" with no offer UI open** — false positive signal; flips to "unknown" on the same screen.
4. **Wall-list detector misses the open Buildings & Heroes menu** — header visible, overlay reports "list not detected · 0 row(s)" continuously.
5. **"Safety abort · stopped at viewport" reported with zero scrolling having occurred.**
6. **Elixir reported "unreadable · null walls"** while the HUD displays a readable six-digit elixir value.
7. Overlay shows **conflicting simultaneous states** ("Buildings & Heroes list not detected… tap Scan again" + "scan is already running", t≈16–17.5).

Unresolved (need the device manifests/logs):
- Which candidate text/boxes fed the builder fraction (lone-slot trust) and the Goblin keyword match — POPUP-first classification mechanics.
- Why elixir OCR fails at this HUD scale/density while gold succeeds.
- Exact list-panel geometry vs production swipe coordinates (requires manifest + one supervised capture).
- Precise device-clock mapping of the recording (±1 min; scan stamps 13:49:56 / 13:5?:21 read under motion blur).

## 6. Smallest recommended next repair

**Fix the wall-list detector's first failure point: it never recognizes the open Buildings & Heroes screen.** Everything downstream (0 rows, no swipes, viewport abort, null walls) follows from that single miss, and it is fully evidenced (W5).

Smallest evidence-backed change: in the list detection path, accept the B&H screen by its own header signature ("Buildings & Heroes", which OCRs reliably at recording resolution and certainly at native 1224×2720) instead of requiring a wall-row signature first — i.e., classify the open B&H list as a *valid but wall-less* list rather than "list not detected". That single change would (a) stop the misleading "open the wall list" message, (b) produce a truthful "0 wall rows visible — scroll required" state, which then legitimately gates any future scrolling step.

Second-smallest, equally evidenced: gate the "Goblin offer: yes" flag on a shop-screen-visible condition (it currently fires with no shop open). Both are detection-state changes, not formula/geometry changes, and neither has been applied here — this report only recommends.

Before any repair, pull and diff the two sessions' manifests (one reconnect away) to confirm which candidate the detector actually scored — that step is still BLOCKED.
