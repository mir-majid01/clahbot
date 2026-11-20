package com.clahbot.walls

import com.clahbot.ocr.OcrBox
import com.clahbot.ocr.OcrLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 3.5 Stage D — the traversal rules that replaced the OCR-signature
 * movement and bottom detection.
 *
 * Every test here encodes one rule the old implementation got wrong:
 *  - an unreadable frame is neither movement nor proof of the bottom;
 *  - a frame that reads the same rows at the same positions did not move, even
 *    when one line of text was dropped by OCR;
 *  - a frame where nothing is readable proves nothing at all;
 *  - repeated identical rows still move when the pixels say so;
 *  - the swipe provably starts and ends inside the measured list panel.
 */
class WallListTraversalTest {

    private fun line(text: String, left: Int, top: Int, right: Int, bottom: Int) =
        OcrLine(text, OcrBox(left, top, right, bottom), emptyList())

    private fun profile(vararg bands: Int) = WallListTraversal.WallVisualProfile(bands.toList())

    /** The real panel shape measured on the TH13 device frame: 2720x1224. */
    private fun panelLines(
        rows: List<Pair<String, Int>>,
        headerText: String = "Buildings & Heroes",
    ): List<OcrLine> {
        val lines = mutableListOf(line(headerText, 1600, 33, 2450, 65))
        rows.forEach { (text, top) ->
            lines += line(text, 1620, top, 2400, top + 40)
            lines += line("7 000 000", 2300, top, 2650, top + 40)
        }
        return lines
    }

    private fun anchorsOf(lines: List<OcrLine>, listTop: Int? = 65) =
        WallListTraversal.anchors(lines, listTop)

    private fun rows(vararg rows: Pair<String, Int>) = rows.toList()

    // ---------- panel geometry -------------------------------------------------

    @Test
    fun `the measured panel comes from the header box and excludes the builder strip`() {
        val panel = WallListTraversal.measurePanel(panelLines(emptyList()), 2720, 1224)!!

        assertEquals(65, panel.listTop)
        // The builder strip starts at 0.68 of the frame height, so the swipe
        // must never travel into it.
        assertEquals(832, panel.listBottom)
        assertEquals(1600, panel.leftX)
        assertEquals(2450, panel.rightX)
        assertTrue(panel.headerDetected)
    }

    @Test
    fun `the swipe arc starts and ends inside the measured panel`() {
        val panel = WallListTraversal.measurePanel(panelLines(emptyList()), 2720, 1224)!!
        val arc = WallListTraversal.swipeArc(panel, 2720, 1224)

        assertTrue("the swipe must go upwards", arc.fromY > arc.toY)
        assertTrue("start must stay in the list: ${arc.fromY}", arc.fromY <= panel.listBottom)
        assertTrue("start must stay in the list: ${arc.fromY}", arc.fromY > panel.listTop)
        assertTrue("end must stay in the list: ${arc.toY}", arc.toY >= panel.listTop)
        assertTrue("end must stay in the list: ${arc.toY}", arc.toY < panel.listBottom)
        assertTrue("x must be inside the panel", arc.x in panel.leftX..panel.rightX)
        assertTrue(arc.insideMeasuredPanel)
        // The old fixed fractions started the drag on the strip's top edge.
        assertTrue("the drag must not start on the builder strip", arc.fromY < 832)
    }

    @Test
    fun `a wall title anchors the panel even when the header did not read`() {
        // `WallMenu.inspect` treats a readable wall title as proof the list is
        // open, and the panel can still be measured from that row's box.
        val panel = WallListTraversal.measurePanel(
            listOf(line("Wall x 298", 1620, 400, 2400, 440)),
            2720,
            1224
        )!!

        assertEquals(360, panel.listTop)
        // The wall title anchored the panel; the caption itself was unreadable.
        assertFalse(panel.headerDetected)
        assertTrue(panel.detail.contains("header=measured"))
    }

    @Test
    fun `a frame with no list evidence at all is never swiped`() {
        val lines = listOf(line("Suggested upgrades", 1620, 400, 2400, 440))
        assertNull(WallListTraversal.measurePanel(lines, 2720, 1224))
    }

    @Test
    fun `a degenerate panel is refused instead of swiped`() {
        // A header box that leaves no room above the builder strip: measuring
        // this "panel" would put the swipe on the strip.
        val lines = listOf(
            line("Buildings & Heroes", 1600, 700, 2450, 740),
            line("Wall x 298", 1620, 760, 2400, 800),
        )
        assertNull(WallListTraversal.measurePanel(lines, 2720, 1224))
    }

    @Test
    fun `without a measured panel the documented fractions are still used`() {
        val arc = WallListTraversal.swipeArc(null, 2720, 1224)

        assertFalse(arc.insideMeasuredPanel)
        assertEquals((2720 * 0.78).toInt(), arc.x)
        assertEquals((1224 * 0.68).toInt(), arc.fromY)
        assertEquals((1224 * 0.38).toInt(), arc.toY)
    }

    // ---------- anchors -------------------------------------------------------

    @Test
    fun `empty OCR is never evidence`() {
        val verdict = WallListTraversal.compareMovement(emptyList(), emptyList())

        assertEquals(WallListTraversal.Movement.NO_EVIDENCE, verdict.movement)
        assertFalse(verdict.isEvidence)
        assertEquals(WallListTraversal.TraversalEvidence.NONE, verdict.evidence)
    }

    @Test
    fun `a capture where nothing was read is not a successful scroll`() {
        // The old rule compared text signatures: previous had text, next was
        // blank, so the lists differed and the scan counted a scroll that never
        // happened.
        val before = anchorsOf(
            panelLines(rows("Hidden Tesla x 5" to 100, "Mortar x 4" to 260))
        )
        val verdict = WallListTraversal.compareMovement(before, emptyList())

        assertEquals(WallListTraversal.Movement.NO_EVIDENCE, verdict.movement)
        assertFalse(verdict.isEvidence)
    }

    @Test
    fun `the list standing still is unchanged even when OCR drops a line`() {
        // One line of text disappears between two captures of the same static
        // screen. The shared rows sit at the same bands, so nothing moved.
        val before = anchorsOf(
            panelLines(
                rows("Hidden Tesla x 5" to 100, "Mortar x 4" to 260, "Air Bomb" to 420)
            )
        )
        val after = anchorsOf(panelLines(rows("Hidden Tesla x 5" to 100, "Air Bomb" to 420)))

        val verdict = WallListTraversal.compareMovement(before, after)

        assertEquals(WallListTraversal.Movement.UNCHANGED, verdict.movement)
        assertTrue(verdict.isEvidence)
    }

    // ---------- the independent visual signal ---------------------------------

    @Test
    fun `visual noise at the true bottom cannot overrule still anchors`() {
        // Device recording `857735`: at the true bottom the rows stayed at the
        // same positions while one pixel band changed (an animation). The old
        // rule let the visual signal force MOVED, which reset the no-movement
        // counter and kept the scan swiping to its attempt cap. The anchors are
        // authoritative; the disagreement is reported, not obeyed.
        val repeated = (0 until 9).map { "Seeking Air Mine x 7" to (100 + it * 90) }
        val before = anchorsOf(panelLines(repeated))
        val after = anchorsOf(
            panelLines(repeated.map { (text, top) -> text to (top + 4) })
        )
        assertEquals(
            WallListTraversal.Movement.UNCHANGED,
            WallListTraversal.compareAnchors(before, after).movement
        )

        val verdict = WallListTraversal.compareMovement(
            before,
            after,
            profile(30, 30, 30, 60, 90, 120),
            profile(30, 45, 80, 110, 120, 60),
        )

        assertEquals(WallListTraversal.Movement.UNCHANGED, verdict.movement)
        assertEquals(WallListTraversal.TraversalEvidence.VISUAL_AND_ANCHORS, verdict.evidence)
        assertTrue("the log must name the disagreement: ${verdict.detail}", verdict.detail.contains("visual disagreed"))
    }

    @Test
    fun `an unreadable capture stays no evidence even when the pixels changed`() {
        // Pixels alone can never prove the list moved or stopped: a blank OCR
        // pass with a changed panel profile is still NO_EVIDENCE.
        val verdict = WallListTraversal.compareMovement(
            emptyList(),
            emptyList(),
            profile(10, 20, 30, 40),
            profile(90, 90, 90, 90),
        )

        assertEquals(WallListTraversal.Movement.NO_EVIDENCE, verdict.movement)
        assertFalse(verdict.isEvidence)
    }

    @Test
    fun `anchor movement wins over static pixels`() {
        // The safe direction: if the rows provably moved, the panel pixels not
        // changing cannot veto a real scroll.
        val verdict = WallListTraversal.compareMovement(
            anchorsOf(panelLines(rows("Hidden Tesla x 5" to 100, "Mortar x 4" to 260))),
            anchorsOf(
                panelLines(
                    rows("Wizard Tower x 5" to 100, "Hidden Tesla x 5" to 340, "Mortar x 4" to 500)
                )
            ),
            profile(10, 20, 30, 40),
            profile(10, 20, 30, 40),
        )

        assertEquals(WallListTraversal.Movement.MOVED, verdict.movement)
        assertTrue(verdict.detail.contains("visual disagreed"))
    }

    @Test
    fun `a viewport replaced with different rows is movement`() {
        // One coincidentally shared price line ("7 000 000" on every row) is
        // NOT an overlap: a comparison needs most of the rows to match, or a
        // completely different part of the list would read as "unchanged".
        val verdict = WallListTraversal.compareMovement(
            anchorsOf(panelLines(rows("Hidden Tesla x 5" to 100, "Mortar x 4" to 260))),
            anchorsOf(panelLines(rows("Wizard Tower x 5" to 100, "Spring Trap x 2" to 260)))
        )

        assertEquals(WallListTraversal.Movement.MOVED, verdict.movement)
        assertTrue(verdict.detail.contains("replaced"))
    }

    @Test
    fun `a real scroll is movement with a measured shift`() {
        val verdict = WallListTraversal.compareMovement(
            anchorsOf(panelLines(rows("Hidden Tesla x 5" to 100, "Mortar x 4" to 260))),
            anchorsOf(
                panelLines(
                    rows("Wizard Tower x 5" to 100, "Hidden Tesla x 5" to 340, "Mortar x 4" to 500)
                )
            )
        )

        assertEquals(WallListTraversal.Movement.MOVED, verdict.movement)
        assertTrue(verdict.detail.contains("median"))
    }

    @Test
    fun `both signals agreeing is unchanged with the strongest evidence`() {
        val rows = rows("Hidden Tesla x 5" to 100, "Mortar x 4" to 260)
        val verdict = WallListTraversal.compareMovement(
            anchorsOf(panelLines(rows)),
            anchorsOf(panelLines(rows)),
            profile(10, 20, 30, 40),
            profile(12, 21, 31, 41)
        )

        assertEquals(WallListTraversal.Movement.UNCHANGED, verdict.movement)
        assertEquals(WallListTraversal.TraversalEvidence.VISUAL_AND_ANCHORS, verdict.evidence)
        assertTrue(verdict.isEvidence)
    }

    @Test
    fun `a missing visual profile degrades the evidence instead of inventing one`() {
        val rows = rows("Hidden Tesla x 5" to 100)
        val verdict = WallListTraversal.compareMovement(
            anchorsOf(panelLines(rows)),
            anchorsOf(panelLines(rows)),
            null,
            null
        )

        assertEquals(WallListTraversal.Movement.UNCHANGED, verdict.movement)
        assertEquals(WallListTraversal.TraversalEvidence.ANCHORS_ONLY, verdict.evidence)
    }

    @Test
    fun `an unsampled visual profile degrades to the anchors instead of inventing one`() {
        val rows = rows("Hidden Tesla x 5" to 100, "Mortar x 4" to 260)
        val verdict = WallListTraversal.compareMovement(
            anchorsOf(panelLines(rows)),
            anchorsOf(panelLines(rows)),
            profile(1, 2, 3),
            WallListTraversal.WallVisualProfile(emptyList())
        )

        assertEquals(WallListTraversal.Movement.UNCHANGED, verdict.movement)
        assertEquals(WallListTraversal.TraversalEvidence.ANCHORS_ONLY, verdict.evidence)
        assertTrue(verdict.isEvidence)
    }
}