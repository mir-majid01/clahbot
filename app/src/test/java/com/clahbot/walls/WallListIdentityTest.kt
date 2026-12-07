package com.clahbot.walls

import com.clahbot.ocr.OcrBox
import com.clahbot.ocr.OcrLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 4.1: the Wall list must be positively identified before it is scanned.
 *
 * The reported defect was Run now scrolling the ordinary build menu (traps,
 * buildings, heroes) to its bottom and reporting "bottom reached, 8 viewports,
 * zero wall rows". These tests pin the identity rule the scanner now requires:
 * a strict `Wall x N` row inside the right-hand list panel, and nothing less.
 */
class WallListIdentityTest {

    private fun line(text: String, left: Int, top: Int, right: Int, bottom: Int) =
        OcrLine(text, OcrBox(left, top, right, bottom), emptyList())

    private fun header() = line("Buildings & Heroes", 300, 100, 800, 140)

    /** Right-hand panel geometry: the list starts at ~55 % of a 1080 px frame. */
    private fun rightPanelRow(title: String, price: String, top: Int): List<OcrLine> = listOf(
        line("12", 620, top, 660, top + 34),
        line(title, 700, top, 900, top + 34),
        line(price, 920, top, 1040, top + 34),
    )

    @Test
    fun `the buildings and heroes menu is not the wall list`() {
        val lines = listOf(header()) +
            rightPanelRow("Cannon", "1,800,000", 300) +
            rightPanelRow("Archer Tower", "2,000,000", 360) +
            rightPanelRow("Barbarian King", "25,000", 420)

        val identity = WallListVerifier.verify(lines, 1080, 2400)

        assertFalse("a buildings menu must never confirm the wall list", identity.confirmed)
        assertEquals(0, identity.wallRows)
        assertTrue(
            "the refusal must name what the menu actually lists: " + identity.detail,
            identity.detail.contains("Cannon")
        )
    }

    @Test
    fun `trap and building rows are not mistaken for wall rows`() {
        // Every one of these contains "wall" in some form but is not a wall
        // upgrade group; the price must not turn them into walls either.
        val lines = listOf(header()) +
            rightPanelRow("Wall Wrecker", "5,000,000", 300) +
            rightPanelRow("Wall Ring", "1,500,000", 360) +
            rightPanelRow("Wallbreaker", "900,000", 420) +
            rightPanelRow("Walls", "1,000,000", 480) +
            rightPanelRow("Spring Trap", "850,000", 540)

        val identity = WallListVerifier.verify(lines, 1080, 2400)

        assertFalse(identity.confirmed)
        assertEquals("none of these is a Wall x N group", 0, identity.wallRows)
    }

    @Test
    fun `the wall list is confirmed by a wall row inside the panel`() {
        val lines = listOf(header()) +
            rightPanelRow("Wall x 30", "2,000,000", 300) +
            rightPanelRow("Wall x 25", "4,000,000", 360)

        val identity = WallListVerifier.verify(lines, 1080, 2400)

        assertTrue(identity.confirmed)
        assertEquals(2, identity.wallRows)
        assertTrue(identity.detail.contains("Wall x 30"))
    }

    @Test
    fun `an empty or unreadable wall list is not confirmed`() {
        assertFalse(WallListVerifier.verify(emptyList(), 1080, 2400).confirmed)
        assertFalse(WallListVerifier.verify(listOf(header()), 1080, 2400).confirmed)
        // Unreadable text only: no identity either.
        val noise = listOf(
            line("Il||l", 700, 300, 900, 334),
            line("3,000,000", 920, 300, 1040, 334),
        )
        assertFalse(WallListVerifier.verify(noise, 1080, 2400).confirmed)
    }

    @Test
    fun `a plain Wall navigation row confirms the Build menu, not the wall list`() {
        val lines = listOf(header()) +
            rightPanelRow("Cannon", "1,800,000", 300) +
            rightPanelRow("Walls", "1,000,000", 480)

        val wallList = WallListVerifier.verify(lines, 1080, 2400, WallScreenScope.WALL_LIST)
        assertFalse("the wall list itself still needs Wall x N", wallList.confirmed)
        assertFalse("a WALL_LIST frame never exposes a navigation row", wallList.navigationRow)

        val buildMenu = WallListVerifier.verify(lines, 1080, 2400, WallScreenScope.BUILD_MENU)
        assertFalse("a navigation row is not a confirmed wall list", buildMenu.confirmed)
        assertTrue("the Build menu exposes a Wall entry", buildMenu.navigationRow)
        assertNotNull("the row box is needed to tap it", buildMenu.navigationBox)
        assertTrue(
            "the detail must name the navigation row: " + buildMenu.detail,
            buildMenu.detail.contains("wall navigation row")
        )
    }

    @Test
    fun `the refusal detail is one bounded, honest line`() {
        val identity = WallListVerifier.verify(listOf(header()) + rightPanelRow("Cannon", "1,800,000", 300), 1080, 2400)

        assertTrue(identity.detail.startsWith("no wall row was readable"))
        assertTrue(identity.detail.length < 200)
        assertFalse(identity.detail.contains("\n"))
    }

    @Test
    fun `left-side timers, Pet Upgrades, Suggested upgrades, and right-panel durations are excluded`() {
        // Reproduces Screen_Recording_20261205_174253.mp4 (2400x1080) where
        // left-map timers & Pet Upgrades leaked into open-menu diagnostics.
        val lines = listOf(
            line("Buildings & Heroes", 1720, 34, 2190, 82),
            // Left village map overlays (outside right panel):
            line("19H 57M", 440, 85, 560, 115),
            line("19H 57M", 440, 120, 560, 150),
            line("Pet Upgrades", 620, 230, 820, 265),
            // Right-panel headers, timers, and real building cards:
            line("Suggested upgrades", 1720, 110, 2100, 140),
            line("Crafting Station", 1740, 180, 2060, 220),
            line("8H", 2140, 180, 2200, 210),
            line("Grand Warden", 1740, 310, 2040, 350),
            line("6d", 2140, 310, 2200, 340),
            line("Town Hall", 1740, 440, 2000, 480),
            line("8d 12H", 2120, 440, 2240, 470),
            line("30m 0s", 2120, 560, 2240, 590),
            line("Other upgrades", 1720, 610, 2050, 640),
        )

        val identity = WallListVerifier.verify(lines, 2400, 1080)

        assertFalse(identity.confirmed)
        assertEquals(
            listOf("Crafting Station", "Grand Warden", "Town Hall"),
            identity.observedTitles
        )
        assertFalse(identity.detail.contains("19H 57M"))
        assertFalse(identity.detail.contains("Pet Upgrades"))
        assertFalse(identity.detail.contains("Suggested upgrades"))
        assertFalse(identity.detail.contains("8d 12H"))
        assertFalse(identity.detail.contains("30m 0s"))
        assertTrue(identity.detail.contains("Crafting Station, Grand Warden, Town Hall"))
    }
}
