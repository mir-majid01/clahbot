package com.clahbot.walls

import com.clahbot.ocr.OcrBox
import com.clahbot.ocr.OcrLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Dynamic wall discovery over OCR lines (Auto Walls 2.0 PRD §3.2/§3.3).
 *
 * The geometry mirrors the real Buildings & Heroes list: one visual row holds
 * the level badge on the left, the `Wall x N` label in the middle and the price
 * on the right. Adjacent rows are separated by a field of other buildings, and
 * those buildings have their own prices. The tests prove the scanner attaches
 * only same-row lines, never a neighbour's price, refuses ambiguous rows, and
 * only treats a real `Wall x N` title as a wall.
 */
class WallDiscoveryTest {

    private var currencyByTop: Map<IntRange, String> = emptyMap()

    private fun line(
        text: String,
        top: Int,
        bottom: Int,
        left: Int = 100,
        right: Int = 260
    ) = OcrLine(text, OcrBox(left, top, right, bottom), emptyList())

    private fun currencyAt(box: OcrBox): String? =
        currencyByTop.entries.firstOrNull { box.top in it.key }?.value

    /** One list row at [top]: level badge, label and price all on the same line. */
    private fun wallRow(
        top: Int,
        level: String,
        label: String,
        price: String,
        currency: String
    ): List<OcrLine> {
        currencyByTop = currencyByTop + ((top..top + 30) to currency)
        return listOf(
            line(level, top, top + 30, 20, 60),
            line(label, top, top + 30),
            line(price, top, top + 30, 560, 760)
        )
    }

    // ---- identity ----------------------------------------------------------

    @Test
    fun `a wall row yields an identified candidate with level price and currency`() {
        val lines = wallRow(100, "8", "Wall x 317", "50,000", "gold") +
            listOf(line("Cannon", 300, 330))

        val found = WallDiscovery.discover(lines, 600) { currencyAt(it) }

        assertEquals(1, found.size)
        val wall = found.single()
        assertEquals(8, wall.level)
        assertEquals(50_000L, wall.price)
        assertEquals("gold", wall.currency)
        assertEquals(317, wall.count)
        assertEquals("Wall x 317", wall.title)
        assertEquals(WallRowState.IDENTIFIED, wall.state)
        assertTrue("complete row must be confident", wall.confidence >= 0.6f)
    }

    @Test
    fun `spring trap rows are not walls even with the same shape`() {
        val lines = wallRow(50, "17", "Wall x 317", "2 500 000", "gold") +
            wallRow(200, "9", "Spring Trap", "1 500 000", "gold") +
            wallRow(400, "8", "Spring Trap x 4", "1 000 000", "gold")

        val found = WallDiscovery.discover(lines, 612) { currencyAt(it) }

        assertEquals(1, found.size)
        assertEquals(17, found.single().level)
        assertEquals(2_500_000L, found.single().price)
    }

    @Test
    fun `wall-like names are excluded explicitly`() {
        val lines = listOf(
            wallRow(50, "5", "Wall Ring", "1 000 000", "elixir"),
            wallRow(150, "5", "Wallbreaker", "1 000 000", "elixir"),
            wallRow(250, "5", "Wall Wrecker", "1 000 000", "elixir"),
            wallRow(350, "5", "Walls", "1 000 000", "elixir"),
            wallRow(450, "5", "Wall x 5", "1 000 000", "elixir")
        ).flatten()

        val found = WallDiscovery.discover(lines, 700) { currencyAt(it) }

        assertEquals(1, found.size)
        assertEquals("Wall x 5", found.single().title)
    }

    @Test
    fun `ocr confusions in the word wall still identify a wall`() {
        val lines = listOf(
            line("4", 50, 80, 20, 60),
            line("Wal1 x 12", 50, 80),
            line("1 000 000", 50, 80, 560, 760)
        )
        currencyByTop = mapOf((50..80) to "elixir")

        val found = WallDiscovery.discover(lines, 612) { currencyAt(it) }

        assertEquals(1, found.size)
        assertEquals(12, found.single().count)
        assertEquals(4, found.single().level)
    }

    @Test
    fun `non-wall rows are ignored`() {
        val lines = listOf(
            line("Cannon", 100, 130),
            line("Archer Queen", 300, 330),
            line("Bomb", 500, 530)
        )
        assertTrue(WallDiscovery.discover(lines, 600) { null }.isEmpty())
    }

    @Test
    fun `a bare wall label is no longer a wall row`() {
        // OCR often drops the "x N" group; a title without the count is not
        // enough identity to select or tap a row.
        val lines = listOf(
            line("8", 100, 130, 20, 60),
            line("Wall", 100, 130),
            line("50,000", 100, 130, 560, 760)
        )
        currencyByTop = mapOf((100..130) to "gold")

        assertTrue(WallDiscovery.discover(lines, 600) { currencyAt(it) }.isEmpty())
    }

    // ---- list order --------------------------------------------------------

    @Test
    fun `two wall rows at different positions both yield candidates with list order`() {
        val lines = wallRow(100, "8", "Wall x 5", "50,000", "gold") +
            wallRow(300, "9", "Wall x 6", "80,000", "elixir")

        val found = WallDiscovery.discover(lines, 600) { currencyAt(it) }

        assertEquals(2, found.size)
        assertEquals(listOf(8, 9), found.map { it.level })
        assertEquals(0, found[0].listIndex)
        assertEquals(1, found[1].listIndex)
        assertEquals(listOf("gold", "elixir"), found.map { it.currency })
    }

    @Test
    fun `multiple wall levels are discovered with the badge level not the wall count`() {
        val lines = wallRow(50, "16", "Wall x 12", "1 000 000", "elixir") +
            wallRow(190, "14", "Wall x 83", "750 000", "elixir") +
            wallRow(330, "13", "Wall x 230", "500 000", "elixir")

        val found = WallDiscovery.discover(lines, 612) { currencyAt(it) }

        assertEquals(3, found.size)
        assertEquals(listOf(16, 14, 13), found.map { it.level })
        assertEquals(listOf(1_000_000L, 750_000L, 500_000L), found.map { it.price })
        assertTrue(found.all { it.currency == "elixir" && it.state == WallRowState.IDENTIFIED })
    }

    @Test
    fun `discovery follows the wall after the list scrolls`() {
        val scrolled = wallRow(300, "8", "Wall x 12", "50,000", "gold")

        val found = WallDiscovery.discover(scrolled, 600) { currencyAt(it) }

        assertEquals(1, found.size)
        assertEquals(8, found.single().level)
        assertEquals(50_000L, found.single().price)
    }

    // ---- row boundaries ----------------------------------------------------

    @Test
    fun `a neighbouring building price is never attached to the wall row`() {
        // The building row above has a 16,000,000 price; the wall row has no
        // readable price of its own. The old fixed-gap grouping merged them and
        // reported the building's price as the wall price.
        val lines = listOf(
            line("16", 40, 70, 20, 60),
            line("Cannon", 40, 70),
            line("16 000 000", 40, 70, 560, 760),
            line("17", 140, 170, 20, 60),
            line("Wall x 317", 140, 170)
        )
        currencyByTop = mapOf((40..70) to "gold")

        val found = WallDiscovery.discover(lines, 612) { currencyAt(it) }

        assertEquals(1, found.size)
        val wall = found.single()
        assertEquals(17, wall.level)
        assertEquals(0L, wall.price)
        assertEquals(WallRowState.PARTIAL, wall.state)
        assertTrue("unreadable price must stay uncertain", wall.confidence < 0.6f)
    }

    @Test
    fun `two competing prices in one row are ambiguous and never guessed`() {
        val lines = listOf(
            line("17", 100, 130, 20, 60),
            line("Wall x 317", 100, 130),
            line("2 500 000", 100, 130, 560, 760),
            line("25 000 000", 100, 130, 800, 980)
        )
        currencyByTop = mapOf((100..130) to "gold")

        val found = WallDiscovery.discover(lines, 612) { currencyAt(it) }

        val wall = found.single()
        assertEquals(17, wall.level)
        assertEquals(0L, wall.price)
        assertEquals(WallRowState.UNCERTAIN, wall.state)
        assertEquals(0.1f, wall.confidence, 0.0001f)
        assertNull(WallSelection.select(found, WallSelectionConfig()))
    }

    @Test
    fun `a wall row missing its price is partial and never selected`() {
        val lines = listOf(
            line("8", 100, 130, 20, 60),
            line("Wall x 12", 100, 130)
        )

        val found = WallDiscovery.discover(lines, 600) { "gold" }

        assertEquals(1, found.size)
        assertEquals(WallRowState.PARTIAL, found.single().state)
        assertTrue(found.single().confidence < 0.6f)
        assertNull(WallSelection.select(found, WallSelectionConfig()))
    }

    // ---- selection ---------------------------------------------------------

    @Test
    fun `the wall count is read from the x label for later verification`() {
        val lines = wallRow(50, "17", "Wall x 317", "2 500 000", "gold")

        val found = WallDiscovery.discover(lines, 612) { currencyAt(it) }

        assertEquals(317, found.single().count)
    }

    @Test
    fun `discovery feeds the configured selection strategy`() {
        val lines = wallRow(100, "9", "Wall x 4", "80,000", "gold") +
            wallRow(400, "7", "Wall x 5", "20,000", "gold")

        val found = WallDiscovery.discover(lines, 600) { currencyAt(it) }

        assertEquals(
            7,
            WallSelection.select(
                found,
                WallSelectionConfig(WallSelectionStrategy.CHEAPEST_FIRST)
            )?.level
        )
        assertEquals(
            9,
            WallSelection.select(
                found,
                WallSelectionConfig(WallSelectionStrategy.HIGHEST_LEVEL_FIRST)
            )?.level
        )
    }

    // ---- fresh tap-box relocation (runtime stage 3) ------------------------

    @Test
    fun `tapBox returns the fresh wall label box for the selected candidate`() {
        val lines = wallRow(100, "8", "Wall x 12", "50,000", "gold") +
            listOf(line("Cannon", 300, 330))
        val found = WallDiscovery.discover(lines, 600) { currencyAt(it) }
        val selected = WallSelection.select(found, WallSelectionConfig())!!

        val box = WallDiscovery.tapBox(selected, lines, 600) { currencyAt(it) }

        assertEquals(OcrBox(100, 100, 260, 130), box)
    }

    @Test
    fun `tapBox follows the wall to its new box after a scroll`() {
        val before = wallRow(100, "8", "Wall x 12", "50,000", "gold")
        val candidate = WallDiscovery.discover(before, 600) { currencyAt(it) }.single()
        // Same wall, now 200 px lower; the price icon moved with it.
        val scrolled = wallRow(300, "8", "Wall x 12", "50,000", "gold")

        val box = WallDiscovery.tapBox(candidate, scrolled, 600) { currencyAt(it) }

        assertEquals(OcrBox(100, 300, 260, 330), box)
    }

    @Test
    fun `tapBox refuses when the row no longer matches the candidate identity`() {
        val lines = wallRow(100, "8", "Wall x 12", "50,000", "gold")
        val candidate = WallDiscovery.discover(lines, 600) { currencyAt(it) }.single()
        // Same row index, but a different wall now sits there.
        val changed = wallRow(100, "9", "Wall x 12", "80,000", "gold")

        assertNull(WallDiscovery.tapBox(candidate, changed, 600) { currencyAt(it) })
    }

    @Test
    fun `tapBox refuses a row that is not a wall`() {
        val lines = wallRow(100, "8", "Wall x 12", "50,000", "gold")
        val candidate = WallDiscovery.discover(lines, 600) { currencyAt(it) }.single()
        val nonWall = listOf(
            line("Cannon", 100, 130),
            line("8", 100, 130, 20, 60),
            line("50,000", 100, 130, 560, 760)
        )

        assertNull(WallDiscovery.tapBox(candidate, nonWall, 600) { currencyAt(it) })
    }

    @Test
    fun `tapBox refuses an index outside the current list`() {
        val candidate = WallCandidate(
            id = "row:9", level = 8, price = 50_000L, currency = "gold",
            listIndex = 9, confidence = 0.9f
        )
        val lines = wallRow(100, "8", "Wall x 12", "50,000", "gold")

        assertNull(WallDiscovery.tapBox(candidate, lines, 600) { "gold" })
    }

    // ---- the round-2 defects: partial rows and the fields that failed ------

    @Test
    fun `a row with an unreadable level is reported as a gap that needs the level`() {
        // Device recording: the row read fine but the level badge was missed, so
        // it sat at PARTIAL and never reached IDENTIFIED. The gap tells the device
        // exactly which field to re-read from the bitmap.
        val lines = listOf(
            line("Wall x 230", 100, 130),
            line("500,000", 100, 130, 560, 760)
        )
        currencyByTop = mapOf((100..130) to "elixir")

        val gaps = WallDiscovery.incompleteRows(lines, 600) { currencyAt(it) }

        assertEquals(1, gaps.size)
        val gap = gaps.single()
        assertEquals("Wall x 230", gap.title)
        assertTrue(gap.needLevel)
        assertTrue(!gap.needPrice)
        assertTrue(!gap.needCurrency)
        assertEquals(100, gap.titleBox.top)
    }

    @Test
    fun `a row with no readable price needs the price field`() {
        val lines = wallRow(100, "12", "Wall x 254", "2,000,000", "gold")
            .filter { !it.text.contains("2,000,000") }

        val gaps = WallDiscovery.incompleteRows(lines, 600) { currencyAt(it) }

        assertEquals(1, gaps.size)
        assertTrue(gaps.single().needPrice)
        assertTrue(!gaps.single().needLevel)
    }

    @Test
    fun `a complete row is not a gap`() {
        val lines = wallRow(100, "12", "Wall x 12", "1,000,000", "elixir")

        val gaps = WallDiscovery.incompleteRows(lines, 600) { currencyAt(it) }

        assertTrue(gaps.isEmpty())
    }

    @Test
    fun `the level badge region sits left of the title and vertically centred on it`() {
        val title = OcrBox(200, 300, 500, 340)

        val region = WallDiscovery.levelBadgeRegion(title)

        assertTrue("badge must be left of the title", region.right <= title.left)
        assertTrue("badge must be near the title", region.right >= title.left - 20)
        assertTrue("badge must be centred on the row", title.centerY in region.top..region.bottom)
        assertTrue("badge must be tall enough to hold a digit", region.height >= 20)
    }

    @Test
    fun `the price region sits right of the title and is wide enough for a group separator`() {
        val title = OcrBox(200, 300, 500, 340)

        val region = WallDiscovery.priceRegion(title)

        assertTrue("price must be right of the title", region.left >= title.right)
        assertTrue("price region must be wide", region.width >= 100)
        assertTrue("price region must be centred on the row", title.centerY in region.top..region.bottom)
    }

    @Test
    fun `the builder strip region covers the bottom right corner only`() {
        val strip = WallDiscovery.builderStripRegion(1360, 612)

        assertEquals((1360 * WallDiscovery.STRIP_LEFT_FRACTION).toInt(), strip.left)
        assertEquals((612 * WallDiscovery.STRIP_TOP_FRACTION).toInt(), strip.top)
        assertEquals(1360, strip.right)
        assertEquals(612, strip.bottom)
    }

    @Test
    fun `a spring trap row is never a wall even when it looks like one`() {
        // Round-2 frame: "Spring Trap x 6" with level 6 and a 500,000 price.
        val lines = listOf(
            line("6", 100, 130, 20, 60),
            line("Spring Trap x 6", 100, 130),
            line("500,000", 100, 130, 560, 760)
        )
        currencyByTop = mapOf((100..130) to "gold")

        assertTrue(WallDiscovery.discover(lines, 600) { currencyAt(it) }.isEmpty())
    }

    @Test
    fun `a real wall x 254 row with gold is identified`() {
        // Round-2 frame: the list was refused as "not detected" while this row
        // was plainly on screen with a gold price.
        val lines = listOf(
            line("16", 100, 130, 20, 60),
            line("Wall x 254", 100, 130),
            line("2,000,000", 100, 130, 560, 760)
        )
        currencyByTop = mapOf((100..130) to "gold")

        val found = WallDiscovery.discover(lines, 600) { currencyAt(it) }

        assertEquals(1, found.size)
        assertEquals(WallRowState.IDENTIFIED, found.single().state)
        assertEquals(16, found.single().level)
        assertEquals(254, found.single().count)
    }

    // ---- split / merged OCR lines -------------------------------------------

    @Test
    fun `a split wall title across two OCR lines is still recognized`() {
        // OCR may emit "Wall x" on one line and "317" on the next within the
        // same visual row. Neither line matches the title regex alone, but the
        // combined text does.
        val lines = listOf(
            line("8", 100, 130, 20, 60),
            line("Wall x", 100, 130),
            line("317", 100, 130, 300, 340),
            line("50,000", 100, 130, 560, 760)
        )
        currencyByTop = mapOf((100..130) to "gold")

        val found = WallDiscovery.discover(lines, 600) { currencyAt(it) }

        assertEquals(1, found.size)
        val wall = found.single()
        assertEquals(WallRowState.IDENTIFIED, wall.state)
        assertEquals(8, wall.level)
        assertEquals(317, wall.count)
        assertEquals(50_000L, wall.price)
        assertEquals("gold", wall.currency)
    }

    @Test
    fun `a split wall title with x on the count line is recognized`() {
        // OCR may emit "Wall" on one line and "x 317" on the next.
        val lines = listOf(
            line("8", 100, 130, 20, 60),
            line("Wall", 100, 130),
            line("x 317", 100, 130, 300, 340),
            line("50,000", 100, 130, 560, 760)
        )
        currencyByTop = mapOf((100..130) to "gold")

        val found = WallDiscovery.discover(lines, 600) { currencyAt(it) }

        assertEquals(1, found.size)
        val wall = found.single()
        assertEquals(WallRowState.IDENTIFIED, wall.state)
        assertEquals(317, wall.count)
        assertEquals(50_000L, wall.price)
    }

    @Test
    fun `a merged double wall title is rejected`() {
        // Two wall titles merged into one OCR line must not be trusted.
        val lines = listOf(
            line("8", 100, 130, 20, 60),
            line("Wall x 317 Wall x 50", 100, 130),
            line("50,000", 100, 130, 560, 760)
        )
        currencyByTop = mapOf((100..130) to "gold")

        assertTrue(WallDiscovery.discover(lines, 600) { currencyAt(it) }.isEmpty())
    }

    @Test
    fun `multiplication symbol variants are accepted`() {
        // OCR may read "x" as "×" or drop it entirely; normalize removes
        // non-letter/digit characters so both forms reduce to "wallx317".
        val lines = listOf(
            line("8", 100, 130, 20, 60),
            line("Wall × 317", 100, 130),
            line("50,000", 100, 130, 560, 760)
        )
        currencyByTop = mapOf((100..130) to "gold")

        val found = WallDiscovery.discover(lines, 600) { currencyAt(it) }

        assertEquals(1, found.size)
        assertEquals(WallRowState.IDENTIFIED, found.single().state)
        assertEquals(317, found.single().count)
    }

    @Test
    fun `wall variants with lowercase ocr confusion are accepted`() {
        val lines = listOf(
            line("8", 100, 130, 20, 60),
            line("wa11 x 317", 100, 130),
            line("50,000", 100, 130, 560, 760)
        )
        currencyByTop = mapOf((100..130) to "gold")

        val found = WallDiscovery.discover(lines, 600) { currencyAt(it) }

        assertEquals(1, found.size)
        assertEquals(WallRowState.IDENTIFIED, found.single().state)
        assertEquals(317, found.single().count)
    }

    @Test
    fun `excluded titles remain excluded even with combined lines`() {
        // A merged line that happens to spell "wallx" plus digits of an
        // excluded title must not become a wall.
        val lines = listOf(
            line("5", 100, 130, 20, 60),
            line("Wall Ring", 100, 130),
            line("1 000 000", 100, 130, 560, 760)
        )
        currencyByTop = mapOf((100..130) to "elixir")

        assertTrue(WallDiscovery.discover(lines, 600) { currencyAt(it) }.isEmpty())
    }

    // ---- badge vs profile independence & conflict detection (Round 4.5) ---

    @Test
    fun `badge and matching profile confirm the level together`() {
        val lines = wallRow(100, "18", "Wall x 177", "5,000,000", "gold")

        val found = WallDiscovery.discover(
            lines,
            600,
            currencyAt = { currencyAt(it) },
            levelForQuantity = { quantity -> if (quantity == 177) 18 else null }
        )

        assertEquals(1, found.size)
        val wall = found.single()
        assertEquals(18, wall.level)
        assertEquals(177, wall.count)
        assertNull(wall.levelConflict)
        assertEquals(WallRowState.IDENTIFIED, wall.state)
    }

    @Test
    fun `disagreement between badge OCR and profile mapping records a conflict and refuses to identify`() {
        // Test A evidence: screen badge reads 14 while stale profile says L13 for x 290.
        // The profile must never silently override live screen badge evidence.
        val lines = wallRow(100, "14", "Wall x 290", "2,000,000", "gold")

        val found = WallDiscovery.discover(
            lines,
            600,
            currencyAt = { currencyAt(it) },
            levelForQuantity = { quantity -> if (quantity == 290) 13 else null }
        )

        assertEquals(1, found.size)
        val wall = found.single()
        assertEquals(0, wall.level)
        assertEquals(290, wall.count)
        assertEquals(2_000_000L, wall.price)
        assertEquals("gold", wall.currency)
        assertTrue(wall.levelConflict!!.contains("L14"))
        assertTrue(wall.levelConflict!!.contains("L13"))
        assertEquals(WallRowState.UNCERTAIN, wall.state)
        assertNull(WallSelection.select(found, WallSelectionConfig()))
    }

    @Test
    fun `unmatched profile quantity never erases a clearly readable screen badge`() {
        // Test B evidence: profile lacks count=30, but live badge reads 17 and price reads 5,000,000 elixir.
        val lines = wallRow(100, "17", "Wall x 30", "5,000,000", "elixir")

        val found = WallDiscovery.discover(
            lines,
            600,
            currencyAt = { currencyAt(it) },
            levelForQuantity = { _ -> null }
        )

        assertEquals(1, found.size)
        val wall = found.single()
        assertEquals(17, wall.level)
        assertEquals(30, wall.count)
        assertEquals(5_000_000L, wall.price)
        assertEquals("elixir", wall.currency)
        assertEquals(WallRowState.IDENTIFIED, wall.state)
    }

    @Test
    fun `unreadable screen badge keeps level unknown even when profile suggests a mapping`() {
        val lines = listOf(
            line("Wall x 290", 100, 130),
            line("2,000,000", 100, 130, 560, 760)
        )
        currencyByTop = mapOf((100..130) to "gold")

        val found = WallDiscovery.discover(
            lines,
            600,
            currencyAt = { currencyAt(it) },
            levelForQuantity = { quantity -> if (quantity == 290) 13 else null }
        )

        assertEquals(1, found.size)
        val wall = found.single()
        assertEquals(0, wall.level)
        assertEquals(290, wall.count)
        assertEquals(WallRowState.PARTIAL, wall.state)
        assertNull(WallSelection.select(found, WallSelectionConfig()))
    }

    @Test
    fun `partial wall row preserves readable quantity and price unknown status`() {
        val lines = listOf(
            line("Wall x 30", 179, 189, 762, 825)
        )

        val found = WallDiscovery.discover(lines, 460, frameWidth = 1024) { null }

        assertEquals(1, found.size)
        val wall = found.single()
        assertEquals(30, wall.count)
        assertEquals(0L, wall.price)
        assertEquals("unknown", wall.currency)
        assertEquals(WallRowState.PARTIAL, wall.state)
        assertTrue(wall.identityDetail!!.contains("price unknown"))
    }

    @Test
    fun `stacked card layout without timer associates badge title price and currency cleanly`() {
        // Reproduces Test B physical layout (1024x460): Crafting Station 3M above,
        // Wall x 30 stacked with 5 000 000 elixir and badge 17, Grand Warden 18M below.
        val lines = listOf(
            line("Buildings & Heroes", 15, 25, 775, 915),
            line("Crafting Station", 133, 141, 762, 870),
            line("Hero Hunter Damage", 149, 157, 762, 870),
            line("3 000 000", 149, 157, 897, 966),
            line("Wall x 30", 179, 187, 762, 825),
            line("5 000 000", 195, 203, 897, 966),
            line("17", 198, 206, 721, 732),
            line("Grand Warden", 225, 233, 762, 850),
            line("18 000 000", 240, 248, 892, 966)
        )
        currencyByTop = mapOf(
            (145..160) to "elixir",
            (190..208) to "elixir",
            (236..250) to "elixir"
        )

        val found = WallDiscovery.discover(
            lines = lines,
            frameHeight = 460,
            frameWidth = 1024,
            cardDividerYs = listOf(169, 213)
        ) { currencyAt(it) }

        assertEquals(1, found.size)
        val wall = found.single()
        assertEquals(17, wall.level)
        assertEquals(30, wall.count)
        assertEquals(5_000_000L, wall.price)
        assertEquals("elixir", wall.currency)
        assertEquals(WallRowState.IDENTIFIED, wall.state)
    }

    @Test
    fun `village timer in the same horizontal band never becomes wall level`() {
        // Reproduces Test A (1358a6c0): background village timer "23" at same Y band as Wall x 290.
        val lines = listOf(
            line("Buildings & Heroes", 15, 25, 775, 915),
            line("23", 286, 294, 510, 528),
            line("Wall x 290", 286, 294, 762, 832),
            line("2 000 000", 300, 308, 895, 966),
            line("14", 304, 314, 721, 732)
        )
        currencyByTop = mapOf((295..312) to "gold")

        val found = WallDiscovery.discover(
            lines = lines,
            frameHeight = 460,
            frameWidth = 1024,
            cardDividerYs = listOf(275, 325)
        ) { currencyAt(it) }

        assertEquals(1, found.size)
        val wall = found.single()
        assertEquals(14, wall.level)
        assertEquals(290, wall.count)
        assertEquals(2_000_000L, wall.price)
        assertEquals("gold", wall.currency)
        assertEquals(WallRowState.IDENTIFIED, wall.state)
    }

    @Test
    fun `impossible wall level above max CoC cap is rejected`() {
        val lines = listOf(
            line("Buildings & Heroes", 15, 25, 775, 915),
            line("23", 304, 314, 721, 732),
            line("Wall x 290", 286, 294, 762, 832),
            line("2 000 000", 300, 308, 895, 966)
        )
        currencyByTop = mapOf((295..312) to "gold")

        val found = WallDiscovery.discover(lines, 460, frameWidth = 1024) { currencyAt(it) }

        assertEquals(1, found.size)
        assertEquals(0, found.single().level)
        assertEquals(WallRowState.PARTIAL, found.single().state)
    }

    @Test
    fun `a quantity shared by two profile levels is never resolved`() {
        val walls = listOf(
            com.clahbot.walls.village.WallGroup(level = 13, count = 10),
            com.clahbot.walls.village.WallGroup(level = 14, count = 10)
        )
        val resolver = WallLevelResolver.fromWalls(walls)

        assertNull(resolver?.invoke(10))
        assertEquals(13, WallLevelResolver.resolve(listOf(walls[0]), 10))
    }

    @Test
    fun `tapBox revalidates the level with the same profile resolver`() {
        val lines = wallRow(100, "18", "Wall x 177", "5,000,000", "gold")
        val resolver: (Int) -> Int? = { quantity -> if (quantity == 177) 18 else null }
        val found = WallDiscovery.discover(
            lines,
            600,
            currencyAt = { currencyAt(it) },
            levelForQuantity = resolver
        )
        val candidate = found.single()

        val box = WallDiscovery.tapBox(
            candidate,
            lines,
            600,
            currencyAt = { currencyAt(it) },
            levelForQuantity = resolver
        )

        assertTrue(box != null)
        // A conflicting resolver must refuse the row.
        assertNull(
            WallDiscovery.tapBox(
                candidate,
                lines,
                600,
                currencyAt = { currencyAt(it) },
                levelForQuantity = { quantity -> if (quantity == 177) 17 else null }
            )
        )
    }

    @Test
    fun `trailing icon glyph artifact on 4_000_000 elixir cleans properly and 40M spike stays uncertain`() {
        val withArtifact = listOf(
            line("16", 100, 130, 20, 60),
            line("Wall x 240", 100, 130),
            line("4 000 000 O", 100, 130, 560, 760),
        )
        currencyByTop = mapOf((100..130) to "elixir")
        val cleaned = WallDiscovery.discover(withArtifact, 612) { currencyAt(it) }.single()
        assertEquals(WallRowState.IDENTIFIED, cleaned.state)
        assertEquals(4_000_000L, cleaned.price)
        assertEquals(240, cleaned.count)

        // Implausible 40,000,000 (e.g. unseparated trailing digit) must stay UNCERTAIN and never emit 40M identified row.
        val inflated = listOf(
            line("16", 100, 130, 20, 60),
            line("Wall x 240", 100, 130),
            line("40 000 000", 100, 130, 560, 760),
        )
        val rejected = WallDiscovery.discover(inflated, 612) { currencyAt(it) }.single()
        assertEquals(WallRowState.UNCERTAIN, rejected.state)
        assertEquals(0L, rejected.price)
    }

    @Test
    fun `tapBox finds known-count candidate even when its merged listIndex differs from current viewport`() {
        val mergedCandidate = WallCandidate(
            id = "wall:wallx240:L16:C240:P4000000:elixir",
            level = 16,
            price = 4_000_000L,
            currency = "elixir",
            listIndex = 4, // Came from a multi-viewport merged report
            confidence = 0.9f,
            count = 240,
            title = "Wall x 240",
            state = WallRowState.IDENTIFIED,
        )
        val viewportLines = wallRow(220, "16", "Wall x 240", "4 000 000", "elixir")
        currencyByTop = mapOf((220..250) to "elixir")

        val box = WallDiscovery.tapBox(mergedCandidate, viewportLines, 600) { currencyAt(it) }
        assertEquals(OcrBox(100, 220, 260, 250), box)
    }
}
