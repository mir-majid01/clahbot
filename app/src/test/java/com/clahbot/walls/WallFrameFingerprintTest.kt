package com.clahbot.walls

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Round 4.3 Stage 2 — the reuse guard must be conservative. */
class WallFrameFingerprintTest {

    private fun grid(value: Int = 100): IntArray =
        IntArray(WallFrameFingerprint.GRID_WIDTH * WallFrameFingerprint.GRID_HEIGHT) { value }

    @Test
    fun `identical grids are the same screen`() {
        assertTrue(WallFrameFingerprint.same(grid(100), grid(100)))
    }

    @Test
    fun `a missing fingerprint is never the same screen`() {
        assertFalse(WallFrameFingerprint.same(null, grid()))
        assertFalse(WallFrameFingerprint.same(grid(), null))
        assertFalse(WallFrameFingerprint.same(null, null))
    }

    @Test
    fun `different sizes are never the same screen`() {
        assertFalse(WallFrameFingerprint.same(grid(), grid().copyOf(10)))
        assertFalse(WallFrameFingerprint.same(IntArray(0), IntArray(0)))
    }

    @Test
    fun `small dithering noise is tolerated`() {
        val before = grid(100)
        val after = grid(100)
        after[0] = 100 + WallFrameFingerprint.MAX_CELL_DELTA
        after[1] = 100 - WallFrameFingerprint.MAX_CELL_DELTA
        after[2] = 104

        assertTrue(WallFrameFingerprint.same(before, after))
    }

    @Test
    fun `a single strong cell jump is a different screen`() {
        val before = grid(100)
        val after = grid(100)
        after[0] = 100 + WallFrameFingerprint.MAX_CELL_JUMP + 1

        assertFalse(WallFrameFingerprint.same(before, after))
    }

    @Test
    fun `more than the changed-cell budget is a different screen`() {
        val before = grid(100)
        val after = grid(100)
        repeat(WallFrameFingerprint.MAX_CHANGED_CELLS + 1) { index ->
            after[index] = 160
        }

        assertFalse(WallFrameFingerprint.same(before, after))
    }

    @Test
    fun `a popup covering many cells is a different screen`() {
        val before = grid(60)
        val after = grid(60)
        for (index in 0 until after.size / 3) after[index] = 200

        assertFalse(WallFrameFingerprint.same(before, after))
    }

    @Test
    fun `independent regions track tighter tolerances and freshness metadata`() {
        val resSpec = WallFrameFingerprint.REGIONS.getValue(WallFrameFingerprint.RegionId.RESOURCE_BAR)
        val resA = IntArray(resSpec.gridWidth * resSpec.gridHeight) { 100 }
        val resB = resA.copyOf().apply {
            this[0] = 100 + resSpec.maxCellDelta + 1
            this[1] = 100 + resSpec.maxCellDelta + 1
        }
        assertFalse(
            "two changed cells in resource bar must invalidate resource cache even if wall list is unchanged",
            WallFrameFingerprint.sameRegion(WallFrameFingerprint.RegionId.RESOURCE_BAR, resA, resB)
        )

        val meta = WallFrameFingerprint.RegionCacheMeta(
            capturedAtMillis = 1_000L,
            region = WallFrameFingerprint.RegionId.RESOURCE_BAR,
            screenshotId = 7L,
            confidence = 0.9f,
            maxAgeMs = resSpec.maxCacheAgeMs,
            authorizationEligible = true
        )
        assertTrue(meta.isFresh(1_000L + resSpec.maxCacheAgeMs))
        assertFalse(meta.isFresh(1_000L + resSpec.maxCacheAgeMs + 1L))
    }
}
