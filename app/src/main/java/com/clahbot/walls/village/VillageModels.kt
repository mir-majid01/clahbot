package com.clahbot.walls.village

/**
 * Normalized, parser-owned representation of a Clash of Clans village export.
 *
 * The parser never mutates the original JSON text; [ParsedVillage.originalJson]
 * is stored verbatim and every field here is a read-only copy of the useful
 * data. Optional export fields (`weapon`, `gear_up`, `timer`, `extra`, `cnt`,
 * `types`/`modules`, `helper_cooldown`) are tolerated and may be absent.
 */
data class VillageLevelCount(val level: Int, val count: Int)

/**
 * One building/unit/trap/… identifier as seen in an export section, with its
 * pieces merged across duplicate `(data, lvl)` rows.
 *
 * [levels] is sorted ascending by level. Entries without a `lvl` field (for
 * example decorations) use [NO_LEVEL]. Entries without `cnt` count as one
 * piece (heroes, units, traps without count, …).
 */
data class VillageItemRef(
    val id: Long,
    val levels: List<VillageLevelCount>,
    val hasWeapon: Boolean = false,
    val hasGearUp: Boolean = false,
    val hasExtra: Boolean = false,
    val hasTimer: Boolean = false,
) {
    val totalCount: Int get() = levels.sumOf { it.count }

    companion object {
        const val NO_LEVEL = 0
    }
}

/** One wall level inside the home village, e.g. level 13 with 298 pieces. */
data class WallGroup(val level: Int, val count: Int)

/** Coarse inventory summary stored with every import for quick display. */
data class VillageSummary(
    /** Section name → piece count, e.g. "buildings" → 300, "buildings2" → 140. */
    val sectionCounts: Map<String, Int>,
    /** Distinct identifiers seen per section. */
    val sectionIds: Map<String, Int>,
) {
    val totalPieces: Int get() = sectionCounts.values.sum()
}

/**
 * The full normalized village. [walls] contains only home-village wall
 * identifiers ([BuildingIds.WALL_BUILDING_IDS]) sorted ascending by level.
 * `buildings2` and every other section are kept as opaque
 * [VillageItemRef]s — they must never be mixed into the home-village wall
 * inventory.
 */
data class NormalizedVillage(
    val tag: String,
    val timestamp: Long,
    val townHallLevel: Int?,
    val townHallWeaponLevel: Int?,
    val walls: List<WallGroup>,
    val sections: Map<String, List<VillageItemRef>>,
    val summary: VillageSummary,
) {
    val totalWallCount: Int get() = walls.sumOf { it.count }

    /** Export time converted from epoch seconds to epoch milliseconds. */
    val exportTimestampMillis: Long
        get() = timestamp.coerceAtMost(Long.MAX_VALUE / 1_000L) * 1_000L
}

/** A successfully parsed export, ready to be stored by the profile repository. */
data class ParsedVillage(
    val originalJson: String,
    val normalized: NormalizedVillage,
    val parserVersion: Int,
    val warnings: List<String>,
)
