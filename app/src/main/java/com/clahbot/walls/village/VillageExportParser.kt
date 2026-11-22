package com.clahbot.walls.village

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive

/**
 * Parser for Clash of Clans village data exports (the JSON the game's data
 * export produces; see the TH13 `#QP2YG0JRJ` and TH17 `#LGU09RPC9` fixtures in
 * `app/src/test/resources/village/`).
 *
 * Contract:
 * - Never hardcodes values from specific exports; the only game semantics are
 *   the pinned identifiers in [BuildingIds].
 * - Tolerates optional fields and missing sections (a wall-less account is a
 *   valid village), but rejects malformed structure with precise errors.
 * - When a reference clock is supplied, rejects an export timestamp that is
 *   materially in the future; a small clock skew is accepted.
 * - Never mutates the original JSON text; [ParsedVillage.originalJson] is the
 *   input verbatim.
 *
 * The parser is pure (no Android classes) so unit tests need no Robolectric.
 */
object VillageExportParser {

    /** Bump when the normalized representation changes. */
    const val PARSER_VERSION = 1

    /** Clash player tags contain exactly nine letters or digits after '#'. */
    private const val PLAYER_TAG_BODY_LENGTH = 9

    /** Maximum accepted difference between the device clock and export time. */
    const val MAX_FUTURE_CLOCK_SKEW_MILLIS: Long = 5L * 60L * 1_000L

    sealed interface Result {
        data class Success(val village: ParsedVillage) : Result
        data class Failure(val errors: List<String>) : Result
    }

    /** Export sections that hold item objects `{data, lvl?, cnt?, …}`. */
    private val ITEM_ARRAY_SECTIONS = listOf(
        "helpers",
        "buildings", "buildings2",
        "traps", "traps2",
        "decos", "decos2",
        "obstacles", "obstacles2",
        "units", "units2",
        "siege_machines",
        "heroes", "heroes2",
        "spells",
        "pets",
        "equipment",
    )

    /** Export sections that hold bare identifier arrays. */
    private val ID_ARRAY_SECTIONS = listOf(
        "house_parts", "skins", "building_variants", "sceneries", "emotes",
        "skins2", "building_variants2", "sceneries2",
    )

    /** Free-text sections the parser tolerates but does not interpret. */
    private val FREEFORM_SECTIONS = listOf("boosts")

    /**
     * Parses one export. When [nowMillis] is supplied, an export timestamp
     * more than [MAX_FUTURE_CLOCK_SKEW_MILLIS] ahead of that clock is
     * rejected instead of being treated as a fresh snapshot.
     */
    fun parse(raw: String, nowMillis: Long? = null): Result {
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        val root: JsonElement = try {
            JsonParser.parseString(raw)
        } catch (e: Exception) {
            return Result.Failure(listOf("input is not valid JSON: ${e.message?.trim() ?: "parse error"}"))
        }
        if (!root.isJsonObject) {
            return Result.Failure(listOf("expected a JSON object at the root, found ${describe(root)}"))
        }
        val obj = root.asJsonObject

        // --- tag -----------------------------------------------------------------
        val tagRaw = obj.get("tag")
        val tag = when {
            tagRaw == null || tagRaw.isJsonNull -> {
                errors += "required field 'tag' is missing"
                null
            }
            !tagRaw.isJsonPrimitive || !tagRaw.asJsonPrimitive.isString -> {
                errors += "field 'tag' must be a string, found ${describe(tagRaw)}"
                null
            }
            else -> {
                val trimmed = tagRaw.asJsonPrimitive.asString.trim()
                if (!trimmed.startsWith("#") || trimmed.length < 2) {
                    errors += "field 'tag' must be a player tag starting with '#' (got \"$trimmed\")"
                    null
                } else {
                    val canonical = PlayerTags.normalize(trimmed)
                    when {
                        canonical == null -> {
                            errors += "field 'tag' must contain player-tag characters (got \"$trimmed\")"
                            null
                        }
                        canonical.length != PLAYER_TAG_BODY_LENGTH + 1 -> {
                            errors += "field 'tag' must contain exactly $PLAYER_TAG_BODY_LENGTH " +
                                "player-tag characters (got \"$trimmed\")"
                            null
                        }
                        else -> canonical
                    }
                }
            }
        }

        // --- timestamp -----------------------------------------------------------
        val timestampRaw = obj.get("timestamp")
        val timestamp = when {
            timestampRaw == null || timestampRaw.isJsonNull -> {
                errors += "required field 'timestamp' is missing"
                null
            }
            !timestampRaw.isJsonPrimitive || !timestampRaw.asJsonPrimitive.isNumber -> {
                errors += "field 'timestamp' must be a number, found ${describe(timestampRaw)}"
                null
            }
            else -> {
                val value = timestampRaw.asJsonPrimitive.asLong
                if (value <= 0) {
                    errors += "field 'timestamp' must be a positive epoch-seconds value (got $value)"
                    null
                } else {
                    val valueMillis = value.coerceAtMost(Long.MAX_VALUE / 1_000L) * 1_000L
                    val tooFarInFuture = nowMillis != null && valueMillis > nowMillis &&
                        valueMillis - nowMillis > MAX_FUTURE_CLOCK_SKEW_MILLIS
                    if (tooFarInFuture) {
                        errors += "field 'timestamp' is too far in the future (got $value; " +
                            "maximum clock skew ${MAX_FUTURE_CLOCK_SKEW_MILLIS}ms)"
                        null
                    } else value
                }
            }
        }

        // --- item array sections ---------------------------------------------------
        val sections = mutableMapOf<String, List<VillageItemRef>>()
        for (name in ITEM_ARRAY_SECTIONS) {
            val element = obj.get(name) ?: continue
            val items = parseItemSection(name, element, errors) ?: continue
            sections[name] = items
        }

        // --- bare id array sections -------------------------------------------------
        for (name in ID_ARRAY_SECTIONS) {
            val element = obj.get(name) ?: continue
            val items = parseIdSection(name, element, errors) ?: continue
            if (items.isNotEmpty()) sections[name] = items
        }

        for (name in FREEFORM_SECTIONS) {
            val element = obj.get(name) ?: continue
            if (!element.isJsonObject) {
                warnings += "section '$name' is ${describe(element)}; expected an object — section ignored"
            }
        }

        // Unknown top-level sections are tolerated (exports evolve) but surfaced.
        for ((name, element) in obj.entrySet()) {
            if (name !in ITEM_ARRAY_SECTIONS && name !in ID_ARRAY_SECTIONS &&
                name !in FREEFORM_SECTIONS && name != "tag" && name != "timestamp"
            ) {
                warnings += "unknown section '$name' (${describe(element)}) — ignored"
            }
        }

        if (errors.isNotEmpty()) return Result.Failure(errors)

        val buildings = sections["buildings"] ?: emptyList()
        val (townHallLevel, townHallWeapon) = townHallOf(buildings, warnings)
        val walls = wallGroups(buildings, warnings)
        if ("buildings" !in sections) {
            warnings += "section 'buildings' is missing — no wall inventory in this import"
        }

        val summary = VillageSummary(
            sectionCounts = sections.mapValues { (_, items) -> items.sumOf { it.totalCount } },
            sectionIds = sections.mapValues { (_, items) -> items.size },
        )
        val normalized = NormalizedVillage(
            tag = requireNotNull(tag),
            timestamp = requireNotNull(timestamp),
            townHallLevel = townHallLevel,
            townHallWeaponLevel = townHallWeapon,
            walls = walls,
            sections = sections,
            summary = summary,
        )
        return Result.Success(
            ParsedVillage(
                originalJson = raw,
                normalized = normalized,
                parserVersion = PARSER_VERSION,
                warnings = warnings,
            ),
        )
    }

    // --- sections ------------------------------------------------------------------

    private fun parseItemSection(
        name: String,
        element: JsonElement,
        errors: MutableList<String>,
    ): List<VillageItemRef>? {
        if (!element.isJsonArray) {
            errors += "section '$name' must be an array, found ${describe(element)}"
            return null
        }
        val array = element.asJsonArray
        // id -> (level -> count)
        val merged = LinkedHashMap<Long, LinkedHashMap<Int, Int>>()
        val flags = LinkedHashMap<Long, ItemFlags>()
        array.forEachIndexed { index, entry ->
            if (!entry.isJsonObject) {
                errors += "$name[$index] must be an object, found ${describe(entry)}"
                return@forEachIndexed
            }
            val item = entry.asJsonObject
            val id = integerField(item, "data") ?: run {
                errors += "$name[$index].data must be a number, found ${describe(item.get("data"))}"
                return@forEachIndexed
            }
            val level = if (item.has("lvl") && !item.get("lvl").isJsonNull) {
                intField(item, "lvl") ?: run {
                    errors += "$name[$index].lvl must be an integer, found ${describe(item.get("lvl"))}"
                    return@forEachIndexed
                }
            } else VillageItemRef.NO_LEVEL
            if (level < 0) {
                errors += "$name[$index].lvl must not be negative (got $level)"
                return@forEachIndexed
            }
            val count = if (item.has("cnt") && !item.get("cnt").isJsonNull) {
                intField(item, "cnt") ?: run {
                    errors += "$name[$index].cnt must be an integer, found ${describe(item.get("cnt"))}"
                    return@forEachIndexed
                }
            } else 1
            if (count <= 0) {
                errors += "$name[$index].cnt must be a positive count (got $count)"
                return@forEachIndexed
            }
            merged.getOrPut(id) { LinkedHashMap() }.merge(level, count, Int::plus)
            flags.merge(id, ItemFlags(item), ItemFlags::plus)
        }
        return merged.map { (id, byLevel) ->
            VillageItemRef(
                id = id,
                levels = byLevel.map { (lvl, cnt) -> VillageLevelCount(lvl, cnt) }.sortedBy { it.level },
                hasWeapon = flags[id]?.weapon ?: false,
                hasGearUp = flags[id]?.gearUp ?: false,
                hasExtra = flags[id]?.extra ?: false,
                hasTimer = flags[id]?.timer ?: false,
            )
        }
    }

    private fun parseIdSection(
        name: String,
        element: JsonElement,
        errors: MutableList<String>,
    ): List<VillageItemRef>? {
        if (!element.isJsonArray) {
            errors += "section '$name' must be an array, found ${describe(element)}"
            return null
        }
        val counts = LinkedHashMap<Long, Int>()
        element.asJsonArray.forEachIndexed { index, entry ->
            val id = (entry as? JsonPrimitive)?.takeIf { it.isNumber }?.asLong ?: run {
                errors += "$name[$index] must be a number, found ${describe(entry)}"
                return@forEachIndexed
            }
            counts.merge(id, 1, Int::plus)
        }
        return counts.map { (id, cnt) -> VillageItemRef(id, listOf(VillageLevelCount(VillageItemRef.NO_LEVEL, cnt))) }
    }

    private class ItemFlags(
        val weapon: Boolean,
        val gearUp: Boolean,
        val extra: Boolean,
        val timer: Boolean,
    ) {
        constructor(item: JsonObject) : this(
            weapon = truthy(item, "weapon"),
            gearUp = truthy(item, "gear_up"),
            extra = truthy(item, "extra"),
            timer = item.has("timer") && item.get("timer").isJsonPrimitive &&
                item.get("timer").asJsonPrimitive.isNumber,
        )

        operator fun plus(other: ItemFlags) = ItemFlags(
            weapon = weapon || other.weapon,
            gearUp = gearUp || other.gearUp,
            extra = extra || other.extra,
            timer = timer || other.timer,
        )

        private companion object {
            fun truthy(item: JsonObject, field: String): Boolean {
                val element = item.get(field) ?: return false
                val primitive = element as? JsonPrimitive ?: return false
                return when {
                    primitive.isBoolean -> primitive.asBoolean
                    primitive.isNumber -> primitive.asNumber.toInt() != 0
                    else -> false
                }
            }
        }
    }

    // --- town hall / walls ----------------------------------------------------------

    private fun townHallOf(
        buildings: List<VillageItemRef>,
        warnings: MutableList<String>,
    ): Pair<Int?, Int?> {
        val th = buildings.firstOrNull { it.id == BuildingIds.TOWN_HALL }
        if (th == null) {
            warnings += "no town hall entry (data:${BuildingIds.TOWN_HALL}) found in 'buildings' — TH level unavailable"
            return null to null
        }
        val level = th.levels.firstOrNull { it.level != VillageItemRef.NO_LEVEL }?.level
        if (level == null) warnings += "town hall entry has no level — TH level unavailable"
        return level to (if (th.hasWeapon) 1 else null)
    }

    private fun wallGroups(
        buildings: List<VillageItemRef>,
        warnings: MutableList<String>,
    ): List<WallGroup> {
        val wallRefs = buildings.filter { it.id in BuildingIds.WALL_BUILDING_IDS }
        if (wallRefs.isEmpty()) {
            if (buildings.isNotEmpty()) warnings += "no wall entries found in 'buildings' — village has no wall inventory"
            return emptyList()
        }
        return wallRefs
            .flatMap { ref ->
                ref.levels.map { lc ->
                    if (lc.level == VillageItemRef.NO_LEVEL) {
                        // A wall entry without a level cannot be placed in the
                        // inventory; it is dropped and the discrepancy is
                        // surfaced so the user can see exactly what happened.
                        warnings += "wall entry data:${ref.id} has no level — dropped from the wall inventory"
                        null
                    } else WallGroup(lc.level, lc.count)
                }
            }
            .filterNotNull()
            .sortedBy { it.level }
    }

    // --- helpers --------------------------------------------------------------------

    private fun integerField(item: JsonObject, field: String): Long? {
        val element = item.get(field) ?: return null
        if (element.isJsonNull) return null
        val primitive = element as? JsonPrimitive ?: return null
        if (!primitive.isNumber) return null
        val number = primitive.asNumber
        // Exports carry integral values; reject anything fractional.
        val double = number.toDouble()
        return if (double % 1.0 != 0.0) null else double.toLong()
    }

    /** Integral field constrained to Int range, for levels and counts. */
    private fun intField(item: JsonObject, field: String): Int? {
        val value = integerField(item, field) ?: return null
        return if (value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) value.toInt() else null
    }

    private fun describe(element: JsonElement?): String = when {
        element == null || element.isJsonNull -> "null"
        element.isJsonObject -> "an object"
        element.isJsonArray -> "an array"
        element.isJsonPrimitive && element.asJsonPrimitive.isString -> "the string \"${element.asJsonPrimitive.asString.take(24)}\""
        element.isJsonPrimitive && element.asJsonPrimitive.isNumber -> "the number ${element.asJsonPrimitive.asString.take(24)}"
        element.isJsonPrimitive -> "the value ${element.asJsonPrimitive.asString.take(24)}"
        else -> "an unknown value"
    }
}
