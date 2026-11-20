# Round 3.5 — Builder authority: imported-JSON interface request

Status: **proposed, not implemented.** The Village Planner owns the JSON parser,
repository, profile management, builder calculation, inventory reconciliation and
persistence (`app/src/main/java/com/clahbot/walls/village/`). This document is the
coordination boundary: the Auto Walls scanner/panel consumes the numbers, it does
not compute or re-parse them.

## Why this exists

The device tests showed the builder strip can be read correctly on one frame and
misread on the next. OCR of that strip was therefore never a safe authority for
"may I start a wall upgrade". The agreed rule is:

- **Authority** = an imported, validated village profile from the planner.
- **OCR** = device evidence for the log only. It can never authorise a tap.
- **Unknown** = the only honest answer when the profile is absent, stale,
  unparseable, or does not carry builder data. Unknown blocks upgrades.

## What the current exports actually contain

Inspected fixtures:

- `app/src/test/resources/village/th13-QP2YG0JRJ.json`
- `app/src/test/resources/village/th17-LGU09RPC9.json`

Findings:

| Fact | TH13 | TH17 | Meaning |
|------|------|------|---------|
| `buildings[data=1000003]` | `lvl 13 cnt 1`, `lvl 14 cnt 3` | `lvl 18 cnt 4` | Builder hut; 4 regular builders in both exports |
| `buildings[data=1000008]` | `lvl 17 gear_up 1`, `cnt 6` | — | Not a builder hut |
| Explicit regular-builder count | none | none | Must be derived from the hut pieces |
| Explicit free-builder count | none | none | **Not present in the export** |
| `helpers` | `93000001`, `93000002` | `93000000/1/2` | Helper entries, not regular builder slots |
| `timer` fields | none | `1000020`, `1000019`×3, `1000106` | Active work, but no builder-slot id |

Consequences:

1. The regular builder **total** can be validated from the builder-hut piece
   count (`1000003`), pinned by live export evidence.
2. The **free** count cannot be read directly. It must be `total − active
   regular jobs`. Deriving "active regular jobs" from every `timer` in the export
   is the unrelated-timer inference the brief forbids: `1000020` (Army Camp?) and
   `1000106` are not proven builder-base jobs, and a hero/spell/pet timer must
   never reduce the builder pool.
3. `helpers` (including the Builder's Apprentice) and B.O.B must stay separate
   from the regular count. Neither may satisfy a regular upgrade slot.
4. A Goblin-builder offer is a separate, never-used path.

## Proposed interface (planner-owned; scanner consumes only)

```kotlin
// app/src/main/java/com/clahbot/walls/village/  (planner-owned)
interface BuilderAvailabilitySource {
    /**
     * Builder availability for the ACTIVE profile, or Unknown with a user-safe
     * reason. Must not fall back to OCR, timers from unrelated buildings, or a
     * stale profile without saying so.
     */
    suspend fun activeBuilderAvailability(): BuilderAvailability
}
```

`BuilderAvailability` is already defined on the consumer side in
`app/src/main/java/com/clahbot/walls/WallBuilderAuthority.kt`:

```kotlin
sealed class BuilderAvailability {
    data class Unknown(val reason: String) : BuilderAvailability()
    data class Known(
        val totalRegular: Int,
        val freeRegular: Int,
        val busyRegular: Int,
        val source: String,              // profile tag + import time
        val goblinAvailable: Boolean,
        val apprentice: String,          // separate, never a regular slot
        val bob: String,                 // separate, never a regular slot
    ) : BuilderAvailability()
}
```

Required planner behaviour:

- `totalRegular` comes from validated builder-hut pieces, never a Town Hall
  constant.
- `freeRegular + busyRegular == totalRegular`; any other arithmetic returns
  `Unknown` rather than clamping silently.
- `freeRegular == 0` is a valid, authorising-false answer.
- No active profile, corrupt file, failed parse, stale import, or export without
  builder evidence → `Unknown(reason)`.
- `source` must identify the profile tag and import time so the panel/log can
  show provenance.
- The method is read-only and cheap enough to call when the panel refreshes.

## Consumer behaviour today

`WallBuilderAuthority.canAuthoriseUpgrade` accepts only `Known` with a
consistent, positive free count. The floating panel currently passes
`unknownNoImportedProfile`, so it renders:

```
Builders: unknown (no imported profile with builder data) · upgrades blocked · screen reading (not authority): <OCR line>
```

`WallUpgradeAuthorization.buildersConfirmed` (planner-owned) remains manual-only
and defaults to "not confirmed". When the interface lands, that boolean should be
replaced by the `BuilderAvailability` value so the dry run and the live path use
one source.

## Deliberate non-goals in this change set

- No JSON parsing or builder arithmetic added outside the planner package.
- No edits to planner files or planner tests (boundary rule).
- No Town Hall-specific builder count.
- No inference from `timer` fields that are not proven builder-base jobs.
- No deletion of the existing OCR detection path until the planner interface is
  verified independently; it stays diagnostic-only and cannot authorise a tap.
