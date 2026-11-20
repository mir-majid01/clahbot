package com.clahbot.walls.village

/**
 * Pinned game-data identifiers used by the village export parser.
 *
 * No official game-data dump exists in this repository and no external lookup
 * was available when Round 3.5 was designed, so every identifier below is
 * pinned together with the live evidence that justifies it. The parser must
 * never guess a building type for an identifier that is not listed here; new
 * identifiers may only be added with equivalent evidence.
 */
object BuildingIds {
    /**
     * Home-village Town Hall. Evidence: the TH13 export `#QP2YG0JRJ` carries
     * `data:1000001, lvl:13, weapon:1` and the TH17 export `#LGU09RPC9` carries
     * `data:1000001, lvl:17, weapon:1` — the level matches the advertised TH
     * level of each export.
     */
    const val TOWN_HALL = 1000001L

    /**
     * Home-village wall. Evidence (see `.diag-evidence/round-3.5-inspection.md`
     * §2): the TH13 export `#QP2YG0JRJ` holds `data:1000010, lvl:13, cnt:298`
     * plus `data:1000010, lvl:14, cnt:2` (300 pieces total), and the live
     * 2026-11-18 recording of the same account shows the Buildings & Heroes
     * list rendering exactly one wall row "Wall x 300" costing 2 000 000
     * (elixir) while a level-13 wall piece is selected; two pieces were
     * upgraded during the recording for 4 000 000 elixir (2 000 000 each),
     * matching the row's displayed per-piece cost.
     *
     * `data:1000033` inside `buildings2` is NOT mapped (hypothesized
     * builder-base wall; unverified), and no other identifier is mapped.
     */
    const val WALL = 1000010L

    /** Identifiers the parser is allowed to treat as walls inside `buildings`. */
    val WALL_BUILDING_IDS: Set<Long> = setOf(WALL)
}
