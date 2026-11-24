package com.clahbot.walls.village

import com.clahbot.ocr.OcrBox
import com.clahbot.ocr.OcrLine
import com.clahbot.walls.WallAffordability
import com.clahbot.walls.WallDiscovery
import com.clahbot.walls.WallRowState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * OCR-level resource sampling: a readable price with an unreadable resource
 * stays unknown. It must never become gold, elixir, affordable or free.
 */
class WallResourceSamplingTest {

    private fun line(text: String, left: Int, top: Int, right: Int, bottom: Int) =
        OcrLine(text, OcrBox(left, top, right, bottom), emptyList())

    private fun wallRow(currency: String?) = WallDiscovery.discover(
        lines = listOf(
            line("13", 40, 100, 80, 140),
            line("Wall x 30", 100, 100, 300, 140),
            line("5,000,000", 300, 110, 500, 150),
        ),
        frameHeight = 1000,
        currencyAt = { currency },
    ).single()

    @Test
    fun `a price with an unreadable resource is partial and unknown, not gold`() {
        val row = wallRow(null)

        assertEquals(WallRowState.PARTIAL, row.state)
        assertEquals("unknown", row.currency)
        assertEquals(13, row.level)
        assertEquals(5_000_000L, row.price)
        assertEquals(30, row.count)
    }

    @Test
    fun `an unknown resource is never queued eligible`() {
        val row = wallRow(null)
        val village = NormalizedVillage(
            tag = "#RESOURCE",
            timestamp = System.currentTimeMillis() / 1_000L,
            townHallLevel = 13,
            townHallWeaponLevel = null,
            walls = listOf(WallGroup(13, 30)),
            sections = emptyMap(),
            summary = VillageSummary(emptyMap(), emptyMap()),
        )
        val plan = WallPriorityQueue.plan(
            village = village,
            progress = WallProgress(),
            scanRows = listOf(row),
            scanId = 1L,
        )

        assertNull(plan.head)
        assertFalse(plan.items.single().eligible)
        assertTrue(plan.items.single().reasons.any { it.contains("currency") })
    }

    @Test
    fun `an unknown resource is never affordable`() {
        val row = wallRow(null)
        val result = WallAffordability.evaluate(row, gold = 9_000_000, elixir = 9_000_000)

        assertNull(result.affordable)
        assertNull(result.units)
        assertTrue(result.reason.contains("unknown", ignoreCase = true))
    }

    @Test
    fun `a readable purple icon is elixir at the OCR level`() {
        val row = wallRow("elixir")
        assertEquals(WallRowState.IDENTIFIED, row.state)
        assertEquals("elixir", row.currency)
        // Gold alone cannot pay an elixir row: affordability stays unknown.
        assertNull(WallAffordability.evaluate(row, gold = 9_000_000, elixir = null).affordable)
        assertEquals(true, WallAffordability.evaluate(row, gold = null, elixir = 9_000_000).affordable)
    }
}