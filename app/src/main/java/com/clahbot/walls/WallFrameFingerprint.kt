package com.clahbot.walls

/**
 * Round 4.3 Stage 2 — a cheap, OCR-free fingerprint used to decide whether two
 * captures show the same screen.
 *
 * The expensive part of a wall scan is not the screenshot; it is the full-frame
 * OCR pass plus the upscaled field re-reads in [AutoWallsDevice.observe]. The
 * scanner re-captures the SAME screen several times (builder samples, balance
 * samples, the dry-run re-acquisition). When the pixels have not changed, the
 * OCR result cannot change either, so the previous result is reused and the
 * second pass is skipped.
 *
 * The fingerprint is a coarse grid of mean luminance. It is deliberately not a
 * hash of the full bitmap:
 *
 *  - a full-resolution hash changes on a single anti-aliased pixel and would
 *    almost never match, so it would never save an OCR pass;
 *  - a coarse grid still changes on anything that can affect OCR (a popup, a
 *    banner, a row moving, the loot cart crossing the list), because those
 *    cover many cells.
 *
 * A small per-cell tolerance and a small changed-cell budget absorb compression
 * and dithering noise without hiding a real screen change. This class is pure
 * JVM: the Android adapter samples the bitmap into the grid, and the tests
 * compare arrays directly.
 */
object WallFrameFingerprint {

    /** Grid width in cells. */
    const val GRID_WIDTH = 24

    /** Grid height in cells. */
    const val GRID_HEIGHT = 14

    /** A cell this much brighter/darker than the same cell before counts as changed. */
    const val MAX_CELL_DELTA = 12

    /**
     * A single cell jump beyond this is never noise: a real UI element appeared
     * or disappeared. This is checked before the changed-cell budget, so one
     * bright badge cannot slip through as "same screen".
     */
    const val MAX_CELL_JUMP = 40

    /** Up to this many changed cells are treated as noise. */
    const val MAX_CHANGED_CELLS = 4

    /**
     * True when [before] and [after] describe the same screen. A missing or
     * mismatched fingerprint is never "the same": reuse must be conservative,
     * because a false positive would reuse stale OCR on a changed screen.
     */
    enum class RegionId {
        WALL_LIST,
        RESOURCE_BAR,
        BUILDER_STRIP,
        SCREEN_IDENTITY
    }

    data class RegionSpec(
        val id: RegionId,
        val leftFraction: Float,
        val topFraction: Float,
        val rightFraction: Float,
        val bottomFraction: Float,
        val gridWidth: Int,
        val gridHeight: Int,
        val maxCellDelta: Int,
        val maxCellJump: Int,
        val maxChangedCells: Int,
        val maxCacheAgeMs: Long
    )

    data class RegionCacheMeta(
        val capturedAtMillis: Long,
        val region: RegionId,
        val screenshotId: Long,
        val confidence: Float,
        val maxAgeMs: Long,
        val authorizationEligible: Boolean
    ) {
        fun validationAgeMs(nowMillis: Long): Long = (nowMillis - capturedAtMillis).coerceAtLeast(0L)
        fun isFresh(nowMillis: Long): Boolean = validationAgeMs(nowMillis) <= maxAgeMs
    }

    /**
     * Independent fingerprint parameters per logical HUD/menu region (Part D).
     * Resource balances and builder badges use tighter tolerances and shorter
     * cache lifetimes than the scrolling wall list so unchanged list pixels
     * can never keep stale balance or builder OCR alive.
     */
    val REGIONS: Map<RegionId, RegionSpec> = mapOf(
        RegionId.WALL_LIST to RegionSpec(
            id = RegionId.WALL_LIST,
            leftFraction = 0.55f,
            topFraction = 0.08f,
            rightFraction = 1.0f,
            bottomFraction = 0.86f,
            gridWidth = 12,
            gridHeight = 10,
            maxCellDelta = 12,
            maxCellJump = 35,
            maxChangedCells = 2,
            maxCacheAgeMs = 4_000L
        ),
        RegionId.RESOURCE_BAR to RegionSpec(
            id = RegionId.RESOURCE_BAR,
            leftFraction = 0.40f,
            topFraction = 0.0f,
            rightFraction = 0.98f,
            bottomFraction = 0.25f,
            gridWidth = 14,
            gridHeight = 6,
            maxCellDelta = 5,
            maxCellJump = 18,
            maxChangedCells = 1,
            maxCacheAgeMs = 2_000L
        ),
        RegionId.BUILDER_STRIP to RegionSpec(
            id = RegionId.BUILDER_STRIP,
            leftFraction = 0.65f,
            topFraction = 0.855f,
            rightFraction = 1.0f,
            bottomFraction = 1.0f,
            gridWidth = 14,
            gridHeight = 5,
            maxCellDelta = 4,
            maxCellJump = 16,
            maxChangedCells = 1,
            maxCacheAgeMs = 3_000L
        ),
        RegionId.SCREEN_IDENTITY to RegionSpec(
            id = RegionId.SCREEN_IDENTITY,
            leftFraction = 0.55f,
            topFraction = 0.0f,
            rightFraction = 1.0f,
            bottomFraction = 0.12f,
            gridWidth = 10,
            gridHeight = 3,
            maxCellDelta = 10,
            maxCellJump = 30,
            maxChangedCells = 1,
            maxCacheAgeMs = 4_000L
        )
    )

    fun same(before: IntArray?, after: IntArray?): Boolean =
        same(before, after, MAX_CELL_DELTA, MAX_CELL_JUMP, MAX_CHANGED_CELLS)

    fun sameRegion(region: RegionId, before: IntArray?, after: IntArray?): Boolean {
        val spec = REGIONS[region] ?: return false
        return same(before, after, spec.maxCellDelta, spec.maxCellJump, spec.maxChangedCells)
    }

    private fun same(
        before: IntArray?,
        after: IntArray?,
        maxCellDelta: Int,
        maxCellJump: Int,
        maxChangedCells: Int
    ): Boolean {
        if (before == null || after == null) return false
        if (before.isEmpty() || before.size != after.size) return false
        var changed = 0
        for (index in before.indices) {
            val delta = before[index] - after[index]
            if (delta > maxCellJump || delta < -maxCellJump) return false
            if (delta > maxCellDelta || delta < -maxCellDelta) {
                changed++
                if (changed > maxChangedCells) return false
            }
        }
        return true
    }
}
