# AutoClash — Round 4.9 Physical-Video Diagnosis & Root-Cause Analysis

- **Evidence inspected**:
  1. `C:\Users\HP\Desktop\clahBOT\recordings\WhatsApp Video 2026-12-06 at 8.20.47 AM.mp4` (**V1**, `99.14s`, `1280x576`, `aac`) — direct audio listening + frame/strip inspection (`f_001.png`, `f_005.png`, `f_017.png`, `f_068.png`, `f_073.png`, `strip_v1_3of6.png`, sheets `01..05`).
  2. `C:\Users\HP\Desktop\clahBOT\recordings\WhatsApp Video 2026-12-06 at 8.23.06 AM.mp4` (**V2**, `218.34s`, `1280x576`, `aac`) — direct audio listening + frame/strip inspection (`f_001.png`, `f_194.png`, `f_203.png`, `f_214.png`, `strip_v2_0of5.png`, `strip_v2_home.png`, sheets `01..11`).
- **Workspace audited**: `C:\Users\HP\Desktop\clahBOT\.worktrees\integration` (`branch: integration/ui-scanner-planner`).

---

## 1. What Worked in V1 & V2 (Round 4.8 Gains Confirmed on Hardware)

1. Multi-viewport scan completion worked across long lists in both recordings: **V1** completed **12 viewports** with **`bottom confirmed`**, and **V2** completed **13 viewports** from `HOME -> Build` through the list bottom (`Crafting Station`) and restored back to top.
2. Live HUD resource counter agreement worked cleanly across viewports: **V1** read `Gold 9,282,733 -> 0 walls · Elixir 15,274,691 -> 3 walls`, and **V2** read `Gold 20,493,910 -> 0 walls · Elixir 25,011,272 -> 5 walls`, with clean ASCII `->` rendering.
3. Wall row identification matched the visible list card accurately: **V1** matched `L16 x240 · 4,000,000 elixir · #1` (matching visible `Wall x 240`, badge `16`, `4 000 000` elixir), and **V2** matched `L17 x30 · 5,000,000 elixir · #1` (matching visible `Wall x 30`, badge `17`, `5 000 000` elixir).
4. **V1** read `Builders: 3/6 free · 3 busy (live screen)`.

---

## 2. Defects Observed & Root Causes Traced

### Issue 1 (Critical — V1 & V2): Complete live scans locked behind `BOTTOM_UNCONFIRMED, bottom=true`
- **Symptoms**:
  - **V1**: Scan reported `Scan completed — 240 wall piece(s)`, `1 row(s) · 1 identified · 0 uncertain`, `Scan covered 12 viewport(s) · bottom confirmed`, and `3/6 free` builders, yet `Approve one wall` stayed `LOCKED` with `Blocked — completed live scan: the live scan did not complete (BOTTOM_UNCONFIRMED, bottom=true) — complete a full scan first`.
  - **V2**: Same internal contradiction (`Scan covered 13 viewport(s) · bottom confirmed` alongside `BOTTOM_UNCONFIRMED, bottom=true` and `Scan done - pick L17 x30 elixir 5,000,000 (affordable)` toast while locked).
- **Root cause**:
  - `AutoWallsScan.analyzeScan()` sets `outcome = ScanOutcome.ROWS_DETECTED` when `identified && bottomReached`, and `AutoWallsScanner.scan()` persists the report via `repository.saveScan(stored)`.
  - `AutoWallsPersistence.StoredScan`, `StoredScan.from()`, and `StoredScan.toReport()` omitted the `outcome` field completely. Reloading from `auto_walls_scan.json` constructed `AutoWallsScanReport(...)` without setting `outcome`, falling back to the default `ScanOutcome.BOTTOM_UNCONFIRMED` while retaining `bottomReached = true`, `viewports = 12/13`, and `candidates`.
  - `FloatingMenuService.launchAutoWallsScan()` synchronized `wallApprovalFlow` using the in-memory `scanned` report (`ROWS_DETECTED`), and immediately called `refreshAutoWalls()`, which reloaded the disk copy (`BOTTOM_UNCONFIRMED`), failed `WallApprovalGate.evaluate()` (`scan.outcome == ScanOutcome.ROWS_DETECTED`), and forced `wallApprovalFlow.block(...)`.
  - In addition, `FloatingMenuService` toasted `"Scan done - pick ... (affordable)"` in live-only mode without reflecting gate readiness blockers (such as `0/5` busy/uncertain builders), and `DashboardAutoWalls2.scanSummary()` displayed `"Scan failed — wall list not detected"` on `VERIFIED_EMPTY` (`rows == 0 && bottomReached`).

### Issue 2 (Critical — V2): `0/5` regular builders reported `Builders: uncertain · Goblin offer: unknown` across all 13 viewports
- **Symptoms**:
  - On **V2**, the bottom-right builder strip clearly displayed the regular builder icon above `0/5` (`strip_v2_0of5.png`) alongside `0/1` (Barbarian + potion) and `0/1` (Pet paw), yet `tvWallBuilders` reported `Builders: uncertain · Goblin offer: unknown` across all 13 viewports.
- **Root causes**:
  1. **Scale & pill-gap blind spot in `BuilderFaceSearch.kt`**:
     - At `2400x1080`, `0/5` and `3/6` digits (`bh ≈ 18–22 px`, `baseSide ≈ 23–29 px`) sit inside a tall grey pill capsule separated by `~24 px` below the `~35–42 px` regular face icon.
     - `hudHit` (`SCALES = [0.85, 1.0, 1.15]`, `dy >= -0.35 * baseSide`) stayed too small (`22–30 px`) and could not reach `dy = -24 px`.
     - `portraitHit` (`PORTRAIT_SCALES`) gated `< 3.0f` scales with `PORTRAIT_MID_MIN_FACE_SIDE = 70`, skipping `1.6x..2.6x` (`41..67 px`) and jumping to `side >= 78–115 px`. Direct RGB NCC checks against the real frames measured **V1 `3/6`** barely passing at `side = 115` (`n = 0.638`, threshold `0.62`), while **V2 `0/5`** (with `Minion Prince` text and highlighted row background right above the slot card) dropped to `n = 0.575, margin = 0.082` (`UNCERTAIN`). In contrast, at the actual icon size & pill offset (`side ≈ 35–39 px`, centered `dx ≈ 0`, `dy ≈ -24..-26 px`), RGB NCC scores **`n = 0.924, margin = 0.433`** on **V1** and **`n = 0.925, margin = 0.434`** on **V2**, while keeping `builder-ambiguous.rgb` `null`.
  2. **Strip reread bypass in `AutoWallsDevice.kt` (`0/1 + 0/1`)**:
     - `MIN_STRIP_FRACTIONS = 2` skipped the `3x` upscaled strip OCR pass whenever full-frame 1x OCR read both `0/1` slots (`stripFractions == 2`) even if `0/5` was dropped or misread (`O/5`, `0/S`).
  3. **Strip OCR noise & helper-slot guard in `BuilderDetection.kt`**:
     - `FRACTION` rejected strip digit confusions like `O/5` or `0/S`, and `regularSlot` / `goblinSlot` did not block `total == 1` (`0/1` / `1/1`) non-builder slots before reporting counts or Goblin offers (`PAW 0/1` correlates `~0.72` with `GOBLIN` at `side = 33–35` if ever evaluated alone).

### Issue 3 (V2 Audio & Runtime Performance): Slow traversal & ~2-minute round-trip scan/restore
- **Symptoms**:
  - **V2** spent ~53s scanning down 13 viewports and ~62s restoring upward (~2 minutes total), with the user questioning why scanning and scrolling back up took so long.
- **Root causes**:
  - On each forward scroll, `AutoWallsScanner` captured `device.fingerprint()` before the swipe (`line 1182`) and polled `device.fingerprint()` every `180 ms` inside `observeAfterScroll` before calling `device.observe()`. That burst of 3–4 accessibility screenshot calls inside `< 1,000 ms` triggered Android 16 `ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT`, locking `ScreenshotCooldown` into `1,050 ms` backoff intervals across subsequent captures for `60 s`.
  - Uncached full-frame passes on scrolled viewports `2..N` also discarded unchanged `BUILDER_STRIP` cache lines and could re-run `3x` strip OCR repeatedly; `AutoWallsScanner.SCROLL_SETTLE_MS = 800L` and `AutoWallsDevice.SCROLL_SWIPE_MS = 750L` / restore settle `500L` added avoidable wait time between swipes.
