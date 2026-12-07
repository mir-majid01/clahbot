package com.clahbot.walls

import com.clahbot.ocr.OcrBox
import com.clahbot.ocr.OcrLine
import com.clahbot.ocr.ResourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The geometry here is measured from the user's own screenshots: the plain
 * village puts the gold digits near 85 % of the width, and the same digits move
 * to about 55 % as soon as the Buildings & Heroes panel is open — which is
 * exactly when a wall macro needs the numbers.
 */
class WallCountersTest {

    private val width = 1000
    private val height = 500

    private fun line(text: String, centerX: Float, centerY: Float) = OcrLine(
        text = text,
        box = OcrBox(
            left = (centerX * width - 60).toInt(),
            top = (centerY * height - 12).toInt(),
            right = (centerX * width + 60).toInt(),
            bottom = (centerY * height + 12).toInt()
        ),
        elements = emptyList()
    )

    /** Icons in the same order the frames arrive, so the test pins the pairing. */
    private fun classifier(vararg kinds: ResourceKind?): (OcrBox) -> ResourceKind? {
        var index = 0
        return { _ -> kinds.getOrElse(index++) { null } }
    }

    @Test
    fun `reads the plain village counters by their icons`() {
        val page = listOf(
            line("4 212 343", 0.89f, 0.06f),
            line("4 234 695", 0.89f, 0.12f),
            line("29 139", 0.89f, 0.18f)
        )

        val reading = WallCounters.read(page, width, height, classifier(ResourceKind.GOLD, ResourceKind.ELIXIR, ResourceKind.DARK))

        assertEquals(4_212_343L, reading.gold)
        assertEquals(4_234_695L, reading.elixir)
        assertEquals(3, reading.rows)
        assertEquals(2, reading.classified)
    }

    @Test
    fun `reads the counters shifted left by the build panel`() {
        val page = listOf(
            line("4 501 599", 0.55f, 0.06f),
            line("8 009 367", 0.55f, 0.12f)
        )

        val reading = WallCounters.read(page, width, height, classifier(ResourceKind.GOLD, ResourceKind.ELIXIR))

        assertEquals(4_501_599L, reading.gold)
        assertEquals(8_009_367L, reading.elixir)
    }

    @Test
    fun `a village without a dark row still gives gold and elixir`() {
        val page = listOf(
            line("1 250 000", 0.89f, 0.06f),
            line("1 300 000", 0.89f, 0.12f)
        )

        val reading = WallCounters.read(page, width, height, classifier(ResourceKind.GOLD, ResourceKind.ELIXIR))

        assertEquals(1_250_000L, reading.gold)
        assertEquals(1_300_000L, reading.elixir)
    }

    @Test
    fun `row order never decides which resource a number is`() {
        val page = listOf(
            line("7 000 000", 0.89f, 0.12f),
            line("1 000 000", 0.89f, 0.06f)
        )

        val reading = WallCounters.read(page, width, height, classifier(ResourceKind.ELIXIR, ResourceKind.GOLD))

        assertEquals(1_000_000L, reading.gold)
        assertEquals(7_000_000L, reading.elixir)
    }

    @Test
    fun `upgrade prices lower on the screen are not counters`() {
        val page = listOf(
            line("1 500 000", 0.66f, 0.78f),
            line("1 500 000", 0.76f, 0.78f)
        )

        val reading = WallCounters.read(page, width, height, classifier(ResourceKind.GOLD, ResourceKind.ELIXIR))

        assertFalse(reading.anything)
        assertEquals(0, reading.rows)
    }

    @Test
    fun `numbers in the left half are not counters`() {
        val page = listOf(line("213", 0.10f, 0.05f))

        val reading = WallCounters.read(page, width, height, classifier(ResourceKind.GOLD))

        assertFalse(reading.anything)
    }

    @Test
    fun `an unclassified icon is reported rather than guessed`() {
        val page = listOf(line("4 501 599", 0.55f, 0.06f))

        val reading = WallCounters.read(page, width, height, classifier(null))

        assertFalse(reading.anything)
        assertEquals(1, reading.rows)
        assertEquals("counters unreadable", reading.describe())
    }

    @Test
    fun `an empty frame says so`() {
        val reading = WallCounters.read(emptyList(), width, height, classifier())

        assertEquals("no counters on screen", reading.describe())
        assertEquals(0, reading.rows)
    }

    @Test
    fun `a frame with no size cannot produce a reading`() {
        val reading = WallCounters.read(listOf(line("1 000", 0.5f, 0.05f)), 0, 0, classifier(ResourceKind.GOLD))

        assertFalse(reading.anything)
    }

    @Test
    fun `the status line names the resource that is missing`() {
        val goldOnly = WallCounters.Reading(gold = 1_500_000L)
        assertTrue(goldOnly.describe(), goldOnly.describe().contains("elixir not read"))

        val both = WallCounters.Reading(gold = 1_500_000L, elixir = 2_000_000L)
        assertEquals("gold 1M · elixir 2M", both.describe())
    }

    @Test
    fun `a panel price in a right-hand column is never read as a counter`() {
        val page = listOf(
            line("4 501 599", 0.55f, 0.06f),
            line("16 000 000", 0.82f, 0.10f)
        )

        val reading = WallCounters.read(
            page, width, height,
            classifier(ResourceKind.GOLD, ResourceKind.GOLD)
        )

        assertEquals(4_501_599L, reading.gold)
    }

    @Test
    fun `two digit noise is rejected instead of shown as a balance`() {
        val page = listOf(
            line("90", 0.55f, 0.06f),
            line("56", 0.55f, 0.12f)
        )

        val reading = WallCounters.read(
            page, width, height,
            classifier(ResourceKind.GOLD, ResourceKind.ELIXIR)
        )

        assertFalse(reading.anything)
        assertEquals(2, reading.rows)
        assertEquals("counters unreadable", reading.describe())
    }

    @Test
    fun `the previous balance is kept only with a stale marker`() {
        val previous = WallCounters.Reading(gold = 1_500_000L, elixir = 2_000_000L)
        val page = listOf(line("90", 0.55f, 0.06f))

        val reading = WallCounters.read(
            page, width, height,
            classifier(ResourceKind.GOLD),
            previous = previous
        )

        assertEquals(1_500_000L, reading.gold)
        assertEquals(2_000_000L, reading.elixir)
        assertTrue(reading.goldStale)
        assertTrue(reading.elixirStale)
        assertTrue(reading.describe(), reading.describe().contains("(stale)"))
    }

    @Test
    fun `a fresh valid reading is never marked stale`() {
        val previous = WallCounters.Reading(gold = 2_000_000L)
        val page = listOf(line("1 250 000", 0.55f, 0.06f))

        val reading = WallCounters.read(
            page, width, height,
            classifier(ResourceKind.GOLD),
            previous = previous
        )

        assertEquals(1_250_000L, reading.gold)
        assertFalse(reading.goldStale)
    }

    @Test
    fun `a value above any real storage is rejected`() {
        val page = listOf(line("9 999 999 999", 0.55f, 0.06f))

        val reading = WallCounters.read(page, width, height, classifier(ResourceKind.GOLD))

        assertFalse(reading.anything)
    }

    // ---- 2-of-3 agreement across captures of the same screen --------------

    @Test
    fun `two of three agreeing samples accept the balance`() {
        val readings = listOf(
            WallCounters.Reading(gold = 1_000_000L, elixir = 2_000_000L),
            WallCounters.Reading(gold = 1_000_000L, elixir = 9L),
            WallCounters.Reading(gold = 7L, elixir = 2_000_000L)
        )

        val agreed = WallCounters.agree(readings)

        assertEquals(1_000_000L, agreed.gold)
        assertEquals(2_000_000L, agreed.elixir)
        assertFalse(agreed.goldStale)
        assertFalse(agreed.elixirStale)
    }

    @Test
    fun `three different samples agree on nothing`() {
        val readings = listOf(
            WallCounters.Reading(gold = 1_000_000L),
            WallCounters.Reading(gold = 2_000_000L),
            WallCounters.Reading(gold = 3_000_000L)
        )

        val agreed = WallCounters.agree(readings)

        assertNull("a lone value is not an agreement", agreed.gold)
    }

    @Test
    fun `a value seen once is not accepted as a balance`() {
        val readings = listOf(
            WallCounters.Reading(gold = 1_000_000L),
            WallCounters.Reading(gold = null),
            WallCounters.Reading(gold = null)
        )

        assertNull(WallCounters.agree(readings).gold)
    }

    @Test
    fun `a balance that never agrees falls back to the previous value as stale`() {
        val readings = listOf(
            WallCounters.Reading(gold = 1_000_000L),
            WallCounters.Reading(gold = 2_000_000L),
            WallCounters.Reading(gold = 3_000_000L)
        )
        val previous = WallCounters.Reading(gold = 500_000L)

        val agreed = WallCounters.agree(readings, previous = previous)

        assertEquals(500_000L, agreed.gold)
        assertTrue("a carried value must be marked stale", agreed.goldStale)
    }

    // ---- Round 4.4 Stage 2: honest resource states -------------------------

    @Test
    fun `a single capture is readable but unverified`() {
        val page = listOf(line("4 212 343", 0.89f, 0.06f))

        val reading = WallCounters.read(page, width, height, classifier(ResourceKind.GOLD))

        assertEquals(BalanceState.READABLE_BUT_UNVERIFIED, reading.goldState())
        assertFalse(BalanceState.READABLE_BUT_UNVERIFIED.authorizes)
        assertTrue(
            "the reason must name the real defect",
            reading.goldStateReason().contains("not independently verified")
        )
    }

    @Test
    fun `an agreed balance is readable and verified`() {
        val readings = listOf(
            WallCounters.Reading(gold = 1_000_000L),
            WallCounters.Reading(gold = 1_000_000L),
            WallCounters.Reading(gold = 1_000_000L)
        )

        val agreed = WallCounters.agree(readings)

        assertEquals(BalanceState.READABLE_AND_VERIFIED, agreed.goldState())
        assertTrue(BalanceState.READABLE_AND_VERIFIED.authorizes)
        assertTrue(agreed.goldStateReason().contains("verified"))
    }

    @Test
    fun `a carried balance is stale and never authorizes`() {
        val previous = WallCounters.Reading(gold = 1_500_000L)
        val page = listOf(line("90", 0.55f, 0.06f))

        val reading = WallCounters.read(
            page, width, height,
            classifier(ResourceKind.GOLD),
            previous = previous
        )

        assertEquals(BalanceState.STALE, reading.goldState())
        assertFalse(BalanceState.STALE.authorizes)
        assertTrue(reading.goldStateReason().contains("stale"))
    }

    @Test
    fun `an unreadable balance says so`() {
        val reading = WallCounters.read(emptyList(), width, height, classifier())

        assertEquals(BalanceState.UNREADABLE, reading.goldState())
        assertEquals(BalanceState.UNREADABLE, reading.elixirState())
        assertTrue(reading.goldStateReason().contains("unreadable"))
    }

    @Test
    fun `a stale balance never makes an upgrade look affordable`() {
        val row = WallCandidate(
            id = "wall:wallx177:l18:c177:p5000000:gold",
            level = 18,
            price = 5_000_000L,
            currency = "gold",
            listIndex = 0,
            confidence = 0.9f,
            count = 177,
            title = "Wall x 177",
            state = WallRowState.IDENTIFIED
        )

        val stale = WallAffordability.evaluate(
            row,
            5_000_000L,
            null,
            goldState = BalanceState.STALE
        )

        assertNull("a stale balance is unknown, not affordable", stale.affordable)
        assertTrue(stale.reason.contains("stale"))
    }

    @Test
    fun `an unverified balance never makes an upgrade look affordable`() {
        val row = WallCandidate(
            id = "wall:wallx177:l18:c177:p5000000:gold",
            level = 18,
            price = 5_000_000L,
            currency = "gold",
            listIndex = 0,
            confidence = 0.9f,
            count = 177,
            title = "Wall x 177",
            state = WallRowState.IDENTIFIED
        )

        val unverified = WallAffordability.evaluate(
            row,
            5_000_000L,
            null,
            goldState = BalanceState.READABLE_BUT_UNVERIFIED
        )

        assertNull(unverified.affordable)
        assertTrue(unverified.reason.contains("not independently verified"))
    }

    // ---- Round 4.5: open menu counters not clipped + CURRENCY_UNKNOWN + ResourceReading ----

    @Test
    fun `gold and elixir HUD left of Buildings & Heroes panel are never clipped by header bottom`() {
        val page = listOf(
            com.clahbot.ocr.OcrLine("Buildings & Heroes", com.clahbot.ocr.OcrBox(775, 15, 915, 25), emptyList()),
            com.clahbot.ocr.OcrLine("5 105 597", com.clahbot.ocr.OcrBox(575, 19, 655, 29), emptyList()),
            com.clahbot.ocr.OcrLine("1 029 197", com.clahbot.ocr.OcrBox(580, 51, 655, 61), emptyList()),
            com.clahbot.ocr.OcrLine("Wall x 290", com.clahbot.ocr.OcrBox(762, 286, 832, 294), emptyList()),
            com.clahbot.ocr.OcrLine("2 000 000", com.clahbot.ocr.OcrBox(895, 60, 966, 70), emptyList())
        )
        val wf = WallFrame(
            observation = com.clahbot.game.ScreenObservation(
                state = com.clahbot.game.GameState.UPGRADE_PANEL,
                confidence = 0.9f,
                frameWidth = 1024,
                frameHeight = 460
            ),
            lines = page,
            width = 1024,
            height = 460,
            capturedAtMillis = 42_000L,
            classify = { box ->
                when {
                    box.centerY in 18..32 -> ResourceKind.GOLD
                    box.centerY in 48..64 -> ResourceKind.ELIXIR
                    else -> ResourceKind.GOLD
                }
            }
        )

        val reading = wf.counters()

        assertEquals(5_105_597L, reading.gold)
        assertEquals(1_029_197L, reading.elixir)
        assertEquals("5 105 597", reading.goldDetail?.rawOcrText)
        assertEquals("1 029 197", reading.elixirDetail?.rawOcrText)
        assertEquals(42_000L, reading.goldDetail?.capturedAtMillis)
        assertEquals(BalanceState.READABLE_BUT_UNVERIFIED, reading.goldDetail?.verificationState)
    }

    @Test
    fun `unclassified counter numbers expose CURRENCY_UNKNOWN separately from missing text`() {
        val page = listOf(line("4 501 599", 0.55f, 0.06f))

        val reading = WallCounters.read(page, width, height, classifier(null), capturedAtMillis = 9_999L)

        assertEquals(BalanceState.CURRENCY_UNKNOWN, reading.goldState())
        assertEquals(BalanceState.CURRENCY_UNKNOWN, reading.elixirState())
        assertTrue(reading.goldDetail?.failureReason?.contains("currency") == true)
    }
}
