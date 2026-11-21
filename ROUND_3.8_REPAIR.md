# Round 3.8 — UI Acceptance Repair and Engineering Discipline

Branch: `round3.5-next-update`
Base commit inspected: `e503108` (Round 3.7B planner + controller integration)
Working tree at inspection: tracked files clean, untracked diagnostics/logs present.

This document records only defects found by reading the committed source, the
smallest coherent change made for each, and how it was verified. Nothing here is
a claim about physical-device behaviour beyond what the device checks at the end
of the round record.

## Defects found in `e503108`

| ID | Defect | Evidence |
|----|--------|----------|
| D1 | Planner root was a non-scrolling `Column` wrapping a `LazyColumn`; content clipped on portrait phones. | `VillagePlannerScreen.kt` (pre-change) |
| D2 | `verificationFor()` mapped "progress not uncertain" to `VERIFIED_OCR` and rendered "verified (tag match)" although no tag is read anywhere. | `VillagePlannerViewModel.kt` (pre-change) |
| D3 | Neither the scan report nor the stored scan carried account identity, so a scan could not be tied to a profile. | `AutoWallsScan.kt`, `AutoWallsPersistence.kt` |
| D4 | `refresh()` applied the last persisted scan regardless of age. | `VillagePlannerViewModel.loadLatestScan()` |
| D5 | `recomputePlan()` rebuilt the plan from `parseScanRowsFromUi()`, which always returned an empty list, overwriting the just-loaded scan. | `VillagePlannerViewModel.kt` |
| D6 | `deleteProfile()` only flagged progress uncertain; the UI said "Delete" but the dialog said "Disable". | `VillageProfileRepository.kt`, dialog copy |
| D7 | No rename, no JSON replacement, no file import (paste only). | Planner screen |
| D8 | Import success/error text was rendered inside every profile card. | Planner screen |
| D9 | Aborted/partial scans were presented like a normal last scan. | Planner screen |
| D10 | "Maxed" count was derived from the wrong set. | Planner screen |
| D11 | Import dialog closed before the async import finished and had no progress state. | Planner screen |
| D12 | Closing the planner called `finish()`, dropping to the launcher when the dashboard task existed. | `MainActivity.kt` |
| D13 | The only planner entry sat inside the Walls page panel, invisible from the default page. | `overlay_controller.xml` |

Not a defect: builder authority stays `Unknown`, so upgrade execution remains
blocked. That is the designed safety state, not a UI bug.

## Changes made (file level)

1. `walls/village/PlannerScanEvidence.kt` *(new)* — pure gate over one stored
   scan: account identity (normalized tag equality), completeness (captured +
   bottom proven + conclusive outcome), freshness (15-minute window). Returns a
   user-facing refusal reason. No Android, no device, no authorization to tap.
2. `walls/AutoWallsScan.kt` — optional `profileTag` on `AutoWallsScanReport`
   (default `null`, source-compatible with every constructor).
3. `walls/AutoWallsPersistence.kt` — `profileTag` on `StoredScan`, written on
   save and read back on load; absent in older files → `null`.
4. `walls/AutoWallsScanner.kt` — `profileTag: () -> String?` supplier, stamped on
   both the gate-refused and the normal saved report.
5. `service/FloatingMenuService.kt` — supplies the active tag from
   `VillageProfileRepository`; binds the new header planner button.
6. `walls/village/VillageProfileRepository.kt` — `renameProfile`, `deleteProfile`
   (real removal, selection moves to the first remaining profile or clears),
   `setVerification`/`clearVerification`, persisted `displayName` and per-profile
   verification. Re-import keeps the name, always clears verification.
7. `ui/villageplanner/VillagePlannerViewModel.kt` — rewritten around
   `PlannerScanEvidence`; the loaded scan is no longer overwritten; manual
   confirmation is the only confirmation path and is labelled manual; mismatch
   from scan identity overrides any stored verification; real rename/delete/edit,
   SAF import with a 2 MB cap, loading and message state.
8. `ui/villageplanner/VillagePlannerScreen.kt` — rewritten as one `LazyColumn`
   with Material 3 cards: header, message banner, active account + verification,
   account list, scan evidence (identity/completeness/freshness chips), compact
   inventory, priority, plan preview and safety footer. Dialogs: import (paste or
   file), rename, delete, priority, replace JSON. 44–48 dp touch targets, no
   fixed-width tables, system back closes the planner.
9. `ui/MainActivity.kt` — the planner closes back to the dashboard in the same
   activity instead of finishing; removed the unused `onPublishScan` stub.
10. `res/layout/overlay_controller.xml` — always-visible `btnHeaderPlanner` in the
    controller header.
11. Tests — `PlannerScanEvidenceTest` (identity/completeness/freshness),
    repository rename/delete/verification tests, scan-tag persistence round-trip.

## Publication model (scanner → planner)

The scanner writes one report through the existing `AutoWallsRepository.saveScan`.
The planner reads that same file on creation, on resume and on "Re-read last
scan". A plan is produced only when:

1. the scan names the active profile (normalized tag equality),
2. the scan is captured, proved the bottom and ended `ROWS_DETECTED` or
   `VERIFIED_EMPTY`,
3. the scan is younger than 15 minutes.

Anything else is displayed with its reason and produces no plan rows. The planner
never writes scan data, never selects a wall and never taps.

Verification is separate: no player-tag OCR reader exists in this build, so the
only confirmation is an explicit manual action, labelled "manual — tag not
machine-read". A scan naming a different account forces `MISMATCH` regardless of
stored verification.

## Verification discipline

- Focused JVM tests first, full suite once at integration, then lint.
- APK built only from the final committed source; size and SHA-256 recorded.
- Physical-device checks listed separately and only marked done when observed.
