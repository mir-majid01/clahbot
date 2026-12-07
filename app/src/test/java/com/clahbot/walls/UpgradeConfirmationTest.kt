package com.clahbot.walls

import com.clahbot.ocr.OcrBox
import com.clahbot.ocr.OcrLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Confirmation-dialog validation + 2.0 safety (Auto Walls PRD §3.4/§10). These
 * tests model the real dialog: title "Upgrade Wall to Level N?", a CONFIRM
 * caption, the discounted button price directly under it, and a struck-through
 * original above it. They also cover the "You Need More Gold … Buy … Gems"
 * popup, a Wall Ring row, and an unrelated popup.
 */
class UpgradeConfirmationTest {

    private fun line(text: String, left: Int, top: Int, right: Int, bottom: Int) =
        OcrLine(text, OcrBox(left, top, right, bottom), emptyList())

    private fun candidate(level: Int, price: Long, currency: String) =
        WallCandidate(
            id = "row:0",
            level = level,
            price = price,
            currency = currency,
            listIndex = 0,
            confidence = 0.9f
        )

    private fun currencyAtGold(box: OcrBox): String? = if (box.top in 588..630) "gold" else null

    @Test
    fun `a legitimate gold confirmation validates with the discounted price`() {
        val lines = listOf(
            line("Upgrade Wall to Level 17?", 300, 20, 900, 60),
            line("CONFIRM", 760, 560, 880, 590),
            line("2 500 000", 760, 592, 880, 622),
            line("5 500 000", 760, 520, 880, 548)
        )
        val result = UpgradeConfirmation.validate(lines, candidate(17, 2_500_000, "gold")) { currencyAtGold(it) }
        assertTrue(result is UpgradeConfirmation.Result.Confirm)
        val confirm = result as UpgradeConfirmation.Result.Confirm
        assertEquals(17, confirm.level)
        assertEquals(2_500_000L, confirm.price)
        assertEquals("gold", confirm.currency)
    }

    @Test
    fun `a legitimate elixir confirmation validates`() {
        val lines = listOf(
            line("Upgrade Wall to Level 13?", 300, 20, 900, 60),
            line("CONFIRM", 760, 560, 880, 590),
            line("500 000", 760, 592, 880, 622)
        )
        val currencyAt = { box: OcrBox -> if (box.top in 588..630) "elixir" else null }
        val result = UpgradeConfirmation.validate(lines, candidate(13, 500_000, "elixir"), currencyAt)
        assertTrue(result is UpgradeConfirmation.Result.Confirm)
        assertEquals(500_000L, (result as UpgradeConfirmation.Result.Confirm).price)
    }

    @Test
    fun `the discounted confirm price is used, never the struck original`() {
        val lines = listOf(
            line("Upgrade Wall to Level 17?", 300, 20, 900, 60),
            line("CONFIRM", 760, 560, 880, 590),
            line("1 000 000", 760, 592, 880, 622),
            line("2 500 000", 760, 520, 880, 548)
        )
        // Candidate carries the discounted price the wall list showed.
        val result = UpgradeConfirmation.validate(lines, candidate(17, 1_000_000, "gold")) { currencyAtGold(it) }
        assertTrue(result is UpgradeConfirmation.Result.Confirm)
        assertEquals(1_000_000L, (result as UpgradeConfirmation.Result.Confirm).price)
    }

    @Test
    fun `a mismatched cost is refused`() {
        val lines = listOf(
            line("Upgrade Wall to Level 17?", 300, 20, 900, 60),
            line("CONFIRM", 760, 560, 880, 590),
            line("2 500 000", 760, 592, 880, 622)
        )
        val result = UpgradeConfirmation.validate(lines, candidate(17, 3_000_000, "gold")) { currencyAtGold(it) }
        assertTrue(result is UpgradeConfirmation.Result.Refuse)
        assertTrue((result as UpgradeConfirmation.Result.Refuse).reason.contains("cost mismatch"))
    }

    @Test
    fun `a mismatched level is refused`() {
        val lines = listOf(
            line("Upgrade Wall to Level 16?", 300, 20, 900, 60),
            line("CONFIRM", 760, 560, 880, 590),
            line("2 500 000", 760, 592, 880, 622)
        )
        val result = UpgradeConfirmation.validate(lines, candidate(17, 2_500_000, "gold")) { currencyAtGold(it) }
        assertTrue(result is UpgradeConfirmation.Result.Refuse)
        assertTrue((result as UpgradeConfirmation.Result.Refuse).reason.contains("level mismatch"))
    }

    @Test
    fun `a mismatched currency is refused`() {
        val lines = listOf(
            line("Upgrade Wall to Level 17?", 300, 20, 900, 60),
            line("CONFIRM", 760, 560, 880, 590),
            line("2 500 000", 760, 592, 880, 622)
        )
        val currencyAt = { box: OcrBox -> if (box.top in 588..630) "elixir" else null }
        val result = UpgradeConfirmation.validate(lines, candidate(17, 2_500_000, "gold"), currencyAt)
        assertTrue(result is UpgradeConfirmation.Result.Refuse)
        assertTrue((result as UpgradeConfirmation.Result.Refuse).reason.contains("currency mismatch"))
    }

    @Test
    fun `a gem purchase dialog is refused and never purchases`() {
        val lines = listOf(
            line("You Need More Gold", 300, 100, 700, 140),
            line("Buy the missing 805739 Gold?", 300, 200, 800, 240),
            line("218", 400, 350, 470, 390)
        )
        val result = UpgradeConfirmation.validate(lines, candidate(17, 2_500_000, "gold")) { null }
        assertTrue(result is UpgradeConfirmation.Result.Refuse)
        assertTrue((result as UpgradeConfirmation.Result.Refuse).reason.contains("insufficient"))
    }

    @Test
    fun `a wall ring control is refused`() {
        val lines = listOf(
            line("Upgrade Wall to Level 17?", 300, 20, 900, 60),
            line("Wall Ring", 760, 500, 880, 530)
        )
        val result = UpgradeConfirmation.validate(lines, candidate(17, 2_500_000, "gold")) { currencyAtGold(it) }
        assertTrue(result is UpgradeConfirmation.Result.Refuse)
        assertTrue((result as UpgradeConfirmation.Result.Refuse).reason.contains("premium"))
    }

    @Test
    fun `an unrelated popup is not a wall upgrade confirmation`() {
        val lines = listOf(
            line("Are you sure you want to quit?", 300, 100, 700, 140),
            line("Cancel", 300, 300, 450, 340),
            line("Quit", 550, 300, 700, 340)
        )
        val result = UpgradeConfirmation.validate(lines, candidate(17, 2_500_000, "gold")) { null }
        assertTrue(result is UpgradeConfirmation.Result.Refuse)
        assertTrue((result as UpgradeConfirmation.Result.Refuse).reason.contains("not a wall upgrade"))
    }

    // ---- Round 4.8: Live Clash selected-wall action dock & busy/bulk safety ---

    private fun selectedWallDockLines(): List<OcrLine> = listOf(
        line("Buildings & Heroes", 1780, 35, 2240, 85),
        line("Wall x 30", 1740, 365, 1930, 405),
        line("5 000 000", 2040, 415, 2270, 445),
        line("Wall (Level 16)", 630, 600, 1010, 650),
        line("Info", 590, 795, 665, 830),
        line("Select ROW", 770, 775, 895, 835),
        line("Upgrade MORE", 955, 765, 1100, 835),
        line("5 000 000", 545, 862, 685, 890),
        line("Upgrade", 560, 960, 695, 995),
        line("5 000 000", 755, 862, 895, 890),
        line("Upgrade", 768, 960, 905, 995),
        line("5", 1020, 835, 1065, 875),
        line("Upgrade", 975, 960, 1110, 995),
    )

    private fun dockCurrencyAt(box: OcrBox): String? = when {
        box.left in 520..700 && box.top in 850..905 -> "gold"
        box.left in 730..920 && box.top in 850..905 -> "elixir"
        else -> null
    }

    @Test
    fun `live selected-wall action dock validates exact elixir upgrade button against target level badge`() {
        val result = UpgradeConfirmation.validate(
            selectedWallDockLines(),
            candidate(17, 5_000_000L, "elixir"),
            ::dockCurrencyAt,
        )
        assertTrue(result.toString(), result is UpgradeConfirmation.Result.Confirm)
        val confirm = result as UpgradeConfirmation.Result.Confirm
        assertEquals(16, confirm.level)
        assertEquals(5_000_000L, confirm.price)
        assertEquals("elixir", confirm.currency)
        assertEquals(755, confirm.priceBox?.left)
    }

    @Test
    fun `live selected-wall action dock refuses mismatched level or cost or missing currency`() {
        val wrongLevel = UpgradeConfirmation.validate(
            selectedWallDockLines(),
            candidate(18, 5_000_000L, "elixir"),
            ::dockCurrencyAt,
        )
        assertTrue(wrongLevel is UpgradeConfirmation.Result.Refuse)
        assertTrue((wrongLevel as UpgradeConfirmation.Result.Refuse).reason.contains("level mismatch"))

        val wrongCost = UpgradeConfirmation.validate(
            selectedWallDockLines(),
            candidate(17, 4_000_000L, "elixir"),
            ::dockCurrencyAt,
        )
        assertTrue(wrongCost is UpgradeConfirmation.Result.Refuse)
        assertTrue((wrongCost as UpgradeConfirmation.Result.Refuse).reason.contains("cost mismatch"))

        val ringOnly = UpgradeConfirmation.validate(
            selectedWallDockLines(),
            candidate(17, 5_000_000L, "elixir"),
        ) { null }
        assertTrue(ringOnly is UpgradeConfirmation.Result.Refuse)
        assertTrue((ringOnly as UpgradeConfirmation.Result.Refuse).reason.contains("currency"))
    }

    @Test
    fun `builders busy gem popup and multi-wall bulk selection are refused`() {
        val busyPopup = listOf(
            line("All builders are BUSY!", 930, 260, 1440, 360),
            line("Complete the previous building and free up a builder?", 840, 420, 1520, 510),
            line("314", 1080, 595, 1190, 660),
        )
        val busyResult = UpgradeConfirmation.validate(busyPopup, candidate(17, 5_000_000L, "elixir")) { null }
        assertTrue(busyResult is UpgradeConfirmation.Result.Refuse)
        assertTrue((busyResult as UpgradeConfirmation.Result.Refuse).reason.contains("builders busy"))

        val bulkDock = listOf(
            line("Wall (Level 16) x 1", 620, 600, 1020, 650),
            line("Remove Wall", 550, 780, 700, 840),
            line("Add Wall", 760, 780, 910, 840),
            line("5 000 000", 755, 862, 895, 890),
            line("Upgrade", 768, 960, 905, 995),
        )
        val bulkDockResult = UpgradeConfirmation.validate(bulkDock, candidate(17, 5_000_000L, "elixir"), ::dockCurrencyAt)
        assertTrue(bulkDockResult is UpgradeConfirmation.Result.Refuse)
        assertTrue((bulkDockResult as UpgradeConfirmation.Result.Refuse).reason.contains("multi-wall bulk"))

        val bulkModal = listOf(
            line("Upgrade Walls", 980, 270, 1420, 340),
            line("Do you really want to upgrade the selected Walls for 25000000 Elixir?", 830, 420, 1570, 510),
            line("Cancel", 860, 595, 1140, 690),
            line("Okay", 1260, 595, 1540, 690),
        )
        val bulkModalResult = UpgradeConfirmation.validate(bulkModal, candidate(17, 5_000_000L, "elixir")) { null }
        assertTrue(bulkModalResult is UpgradeConfirmation.Result.Refuse)
        assertTrue((bulkModalResult as UpgradeConfirmation.Result.Refuse).reason.contains("multi-wall bulk"))
    }

    @Test
    fun `stacked Wall and Level 15 tooltip validates selected dock and distinguishes Gold Elixir and Wall Ring`() {
        // Reproduces v1 recording where "Wall (Level 15)" caption was occluded while floating "Wall" + "Level 15"
        // appeared stacked on two lines, with L16 (next level) on the right-hand Buildings & Heroes list.
        val stackedDockLines = listOf(
            line("Wall", 780, 390, 880, 425),
            line("Level 15", 750, 430, 910, 468),
            line("Info", 550, 720, 680, 790),
            line("Select Row", 740, 720, 900, 790),
            line("Upgrade More", 940, 720, 1110, 790),
            line("4 000 000", 535, 865, 695, 895),
            line("Upgrade", 545, 920, 685, 975),
            line("4 000 000", 745, 865, 905, 895),
            line("Upgrade", 755, 920, 895, 975),
            line("4", 980, 860, 1020, 895),
            line("Upgrade", 955, 920, 1095, 975),
            // Right-hand panel kept open: shows Wall x 240 next upgrade level 16
            line("Buildings & Heroes", 1600, 30, 2100, 85),
            line("16", 1590, 620, 1640, 655),
            line("Wall x 240", 1720, 560, 2000, 600),
            line("4 000 000", 2050, 610, 2280, 650),
        )
        val res = UpgradeConfirmation.validate(stackedDockLines, candidate(16, 4_000_000L, "elixir"), ::dockCurrencyAt)
        assertTrue("expected dock Confirm, got $res", res is UpgradeConfirmation.Result.Confirm)
        val confirm = res as UpgradeConfirmation.Result.Confirm
        assertTrue(confirm.isSelectedWallDock)
        assertEquals(15, confirm.currentLevel)
        assertEquals(16, confirm.nextUpgradeLevel)
        assertEquals("elixir", confirm.currency)
        assertEquals(OcrBox(755, 920, 895, 975), confirm.buttonBox)

        // Gold choice selects ONLY Gold button box, never Elixir or Wall Ring.
        val goldRes = UpgradeConfirmation.validate(stackedDockLines, candidate(16, 4_000_000L, "gold"), ::dockCurrencyAt)
        assertTrue(goldRes is UpgradeConfirmation.Result.Confirm)
        assertEquals(OcrBox(545, 920, 685, 975), (goldRes as UpgradeConfirmation.Result.Confirm).buttonBox)
    }
}
