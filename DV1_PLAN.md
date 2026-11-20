# DV-1 corrected plan — signing transition via CLEAN INSTALL (v1 → v2)

**Status:** DRAFT FOR REVIEW. No device operations, no builds, no pushes.
**Local artifact — never commit** (same rule as `DEVICE_PASS.md`).
**Strategy (user decision, 2026-11-13):** CLEAN INSTALL. Existing AutoClash app
data is **not** preserved; its permanent loss is explicitly accepted. All backup,
staging-APK, restore and hash-restoration machinery from earlier drafts is
**retired** — it is not executed anywhere in this plan.

---

## 0. Commit-integrity note

`origin/main..HEAD` contains **six** local, unpushed commits — the five Phase 0/1
commits **plus** the sixth DV-1 signing-separation commit:

```
ff241be build: separate debug signing from release signing for DV-1   (2026-11-13)
69bae04 execution: report failed gesture delivery instead of silently continuing
a70b717 walls: reset the per-run upgrade counter at run start and version the walls files
6e6b900 Auto Walls 2.0: consolidate legacy wall pipeline into AutoWalls package
1806b39 build: retire compromised signing key - externalize credentials
363605e chore: ignore local artifacts, logs, and device backups
```

All six stay intact and unpushed. Nothing pushes, rewrites, reverts, amends or
rebases them. `ff241be` is what makes DV-1 necessary, so it is treated as part
of the protected set. Under the clean-install strategy it also means **no
debuggable staging build is needed at all** — the only artifact is the normal
minified release APK signed with the rotated v2 key.

## 1. Legacy `walls.json` — archived, not migrated

**Finding, verified in the tree at `ff241be`:**

- `WallsRepository.kt` — the only code that ever read `walls.json` — was
  **deleted** in commit `6e6b900`. No file under `app/src/main` references
  `walls.json` or `WallsRepository` any more (grep-verified 2026-11-13).
- Auto Walls 2.0 persists to five **new** files (`AutoWallsPersistence.kt`,
  companion object): `auto_walls_config.json`, `auto_walls_run.json`,
  `auto_walls_history.json`, `auto_walls_trigger.json`, `auto_walls_scan.json`.

**Conclusion:** the legacy `walls.json` — its settings block (`enabled`,
`wallMacroId`, `costPerWall 750000`, `priority GOLD_FIRST`, `resourceMode BOTH`,
`testedWallMacroId -1`) and its **17 historical run entries** (confirmed: exactly
17 `"at":` records in
`device-backup/current-before-auto-walls/files/walls.json`, 3,044 bytes) — is
**intentionally unsupported by Auto Walls 2.0**. The data is **archived, not
migrated**:

- The **PC-side archive is the surviving copy of record**:
  `device-backup/current-before-auto-walls/files/walls.json`, sha256
  `37ff5172e8521c7dfd9d9c81f8d81016d3cc6367d62ab67ff2ce77b7f77c0311`. It is
  **not deleted**, and nothing in this plan touches it.
- Under the clean install, the **on-device copy of `walls.json` is destroyed by
  the uninstall** — accepted by the user. The archived copy is the only thing
  that survives; no migration path is built.
- Consequences after the clean install:
  - Auto Walls 2.0 comes up **OFF** with defaults (`StoredConfig.enabled`
    defaults to `false`; `allowTapping` is never restored from disk);
  - the legacy wall-macro link (`wallMacroId`) is gone with the data — the user
    must **re-record or re-select** a wall macro in the new install;
  - the 17 history entries are **not imported** into
    `auto_walls_history.json`; they remain readable only from the archived file.
- Nothing deletes the PC-side archives, ever.

## 2. Corrected DV-1 T5 — must-exist vs legitimately-absent

Reframed for a clean install (no restore; the fresh app data directory starts
empty).

### T5a — Legacy files that must exist on PC after the uninstall (archive integrity)

The canonical PC-side archive set in
`device-backup/current-before-auto-walls/` (all of it recorded with sha256 in
`hashes.txt`, `data.tgz` in `data.tgz.sha256`) must remain present and
byte-identical after the transition. Nothing in the plan writes to or deletes
these. `files/walls.json` (sha256 `37ff5172…`) is the notable member.

### T5b — Files that LEGITIMATELY remain absent until first save (clean install)

Absent on a fresh install. **Absence is a PASS**, not a failure and not a defect:

| File | First created by | Note |
|---|---|---|
| `auto_walls_config.json` | first Auto Walls settings save | enable toggle, priority, pay-with, min-confidence |
| `auto_walls_trigger.json` | first trigger-state save | combined-trigger settings/counters |
| `auto_walls_scan.json` | first completed 12-s scan | read-only diagnostics |
| `auto_walls_history.json` | first recorded wall event | bounded to 200 entries |
| `auto_walls_run.json` | first live run transition | **also deleted at rest by design** — `clearRun()` removes it when the machine ends a run or is DISABLED, and `recover()` clears it after recording an interruption; its presence at rest means an interrupted run, which is legitimate exactly once |

### T5c — Schema-version rule for whichever auto_walls_* files exist

For any of the five files that exists (only because the user genuinely used the
feature), per `AutoWallsPersistence.readChecked`:

- `schemaVersion ≤ 1` → accepted; older files are upgraded on next save
  (log: `auto walls <file>: legacy schema 0, upgraded on next save`).
- `schemaVersion > 1` → file is quarantined as `<name>.corrupt-<ts>` and the
  state is treated as absent (log: `… schema N > 1, quarantined`). The bytes are
  preserved — never destroyed.

### T5d — What is FORBIDDEN

**No run/history state is fabricated to satisfy a schema-version check**: no
scan is run, no macro is played, no upgrade is simulated, no file is hand-written
into `/data/data/com.clahbot/files` just so "all five files exist". Absence
(T5b) is a PASS; fabrication would violate the DEVICE_PASS hard constraint
against creating fake user data and would prove nothing about the loaders.

**Pass criteria for corrected T5 = T5a (PC archives untouched, hashes match) ∧
T5b (absent files absent on the fresh install) ∧ T5c (any existing file passes
`readChecked`) ∧ T5d (nothing fabricated).**

## 3. Retired strategy sections — explicitly out of scope

The following earlier-draft machinery is **retired and not executed anywhere**:

- ~~App data backup and restoration~~ (`device-backup/restore.sh`, fresh-backup
  refresh, `--yes` live restore, member-hash restoration checks) — the PC-side
  `device-backup/` **archive directories remain untouched as historical
  evidence**, but no restore step runs.
- ~~Temporary debuggable staging APK~~ (debuggable release-variant build in a
  worktree) — obsolete; a clean install needs only the final APK.
- ~~Data-migration and file-hash restoration checks~~ (G6–G10 of the old
  runbook) — replaced by T5a/b and the smoke/scan-only tests.
- ~~Restore-based rollback~~ — there is no data to restore. Post-approval
  failure recovery is diagnostic only (runbook §7).
- ~~`adb backup` / `adb restore`~~ — excluded (unreliable for third-party app
  data on modern Android, and it crossed the v1→v2 signature boundary anyway).
- ~~Root / Shizuku file writes into `/data/data/<pkg>`~~ — excluded; Shizuku's
  role is gesture input only.

## 4. User-visible state after the transition (clean install)

- Macros, attack records, sessions, taught recoveries, image triggers,
  unknown-screen captures, preferences, floating-menu positions: **gone** with
  the uninstall — permanently lost (accepted).
- Legacy Auto Walls history (17 stopped entries): **survives only in the
  PC-side archive**, not on the device, not in any UI.
- Auto Walls 2.0: **OFF**, defaults (priority `CHEAPEST_FIRST`, currency `BOTH`,
  min confidence 0.6, max scrolls 4, trigger defaults
  `attacksBetweenUpgrades=10`, thresholds 5,000,000, reserves 1,000,000).
- Wall macro selection: **empty** — user records/selects a wall macro afresh.
- The installed signer becomes the rotated v2 cert
  (`C7:FB:89:3D:…:01:C1:D6:79`); the retired v1 cert (`67:19:86:75:…`) is gone
  from the device.

## 5. Constraints honored by this plan

- Six commits (`363605e`…`ff241be`): intact, unpushed, unmodified. No push,
  rebase, force-push, history rewrite, or new commit.
- Signing credentials, CI secrets and `local.properties`: read-only, never
  printed or moved; builds read them silently.
- PC-side archives (`device-backup/`, `.release/` artifacts, `.scratch/`,
  temp_* files): untouched; no scratch files removed.
- Android security protections (Play Protect, package verifier): stay ON.
- No device operation has been executed. The uninstall/install sequence runs
  only after **Approval Gate A** in `DV1_INSTALL_RUNBOOK.md`.
