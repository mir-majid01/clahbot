package com.clahbot.diag

import com.clahbot.ocr.OcrBox
import com.clahbot.ocr.OcrElement
import com.clahbot.ocr.OcrLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The fraction scanner.
 *
 * Round 3's contradictory builder readings came from the detector choosing ONE
 * badge out of several. This scanner exists so the evidence file lists every
 * badge, its box, and whether it fell in the bottom-right builder strip — the
 * facts needed to see which badge the app picked and which it ignored.
 */
class DiagFractionScannerTest {

    /** The 2720x1224 landscape frame the device produces. */
    private val frameWidth = 2720
    private val frameHeight = 1224

    /** The production strip region for that frame. */
    private val strip = DiagBox(
        left = (frameWidth * 0.70f).toInt(),
        top = (frameHeight * 0.68f).toInt(),
        right = frameWidth,
        bottom = frameHeight
    )

    private fun line(
        text: String,
        box: OcrBox?,
        elements: List<OcrElement> = emptyList()
    ) = OcrLine(text = text, box = box, elements = elements)

    @Test
    fun `every badge in one merged line is reported`() {
        val lines = listOf(
            line(
                text = "1/7 1/2 5/5",
                box = OcrBox(2000, 900, 2600, 940),
                elements = listOf(
                    OcrElement("1/7", OcrBox(2000, 900, 2100, 940)),
                    OcrElement("1/2", OcrBox(2200, 900, 2300, 940)),
                    OcrElement("5/5", OcrBox(2400, 900, 2500, 940))
                )
            )
        )

        val found = DiagFractionScanner.scan(lines, frameWidth, frameHeight, strip)

        assertEquals(3, found.size)
        assertEquals(listOf("1/7", "1/2", "5/5"), found.map { it.rawText })
        assertEquals(listOf(1, 1, 5), found.map { it.first })
        assertEquals(listOf(7, 2, 5), found.map { it.second })
        assertEquals(DiagBox(2000, 900, 2100, 940), found[0].box)
        assertEquals(DiagBox(2200, 900, 2300, 940), found[1].box)
        assertEquals(DiagBox(2400, 900, 2500, 940), found[2].box)
    }

    @Test
    fun `a badge in the bottom-right corner is marked as the builder strip`() {
        val lines = listOf(
            line("1/7", OcrBox(2000, 900, 2100, 940), listOf(OcrElement("1/7", OcrBox(2000, 900, 2100, 940))))
        )

        val found = DiagFractionScanner.scan(lines, frameWidth, frameHeight, strip)

        assertTrue("expected the badge in the builder strip", found[0].inBuilderStrip)
        assertTrue("expected the badge inside the strip region", found[0].inStripRegion)
    }

    @Test
    fun `a badge at the top of the frame is not the builder strip`() {
        val lines = listOf(
            line("3/4", OcrBox(100, 100, 200, 140), listOf(OcrElement("3/4", OcrBox(100, 100, 200, 140))))
        )

        val found = DiagFractionScanner.scan(lines, frameWidth, frameHeight, strip)

        assertEquals(1, found.size)
        assertFalse(found[0].inBuilderStrip)
        assertFalse(found[0].inStripRegion)
    }

    @Test
    fun `merged badges without elements are split evenly across the line box`() {
        val lines = listOf(line("1/2 3/4", OcrBox(100, 100, 300, 140)))

        val found = DiagFractionScanner.scan(lines, frameWidth, frameHeight, strip)

        assertEquals(2, found.size)
        assertEquals(DiagBox(100, 100, 200, 140), found[0].box)
        assertEquals(DiagBox(200, 100, 300, 140), found[1].box)
    }

    @Test
    fun `a line without a fraction is ignored`() {
        val lines = listOf(
            line("Wall x 254", OcrBox(100, 100, 300, 140)),
            line("Upgrade", OcrBox(100, 200, 300, 240))
        )

        assertTrue(DiagFractionScanner.scan(lines, frameWidth, frameHeight, strip).isEmpty())
    }

    @Test
    fun `OCR slash variants and stray spaces are accepted`() {
        val lines = listOf(
            line("1 | 7", OcrBox(2000, 900, 2100, 940)),
            line("2 / 5", OcrBox(2100, 900, 2200, 940))
        )

        val found = DiagFractionScanner.scan(lines, frameWidth, frameHeight, strip)

        assertEquals(2, found.size)
        assertEquals(1 to 7, found[0].first to found[0].second)
        assertEquals(2 to 5, found[1].first to found[1].second)
    }

    @Test
    fun `two-digit fractions are read`() {
        val lines = listOf(line("10/10", OcrBox(2000, 900, 2100, 940)))

        val found = DiagFractionScanner.scan(lines, frameWidth, frameHeight, strip)

        assertEquals(1, found.size)
        assertEquals(10, found[0].first)
        assertEquals(10, found[0].second)
    }

    @Test
    fun `a fraction with no box is still reported but has no geometry`() {
        val lines = listOf(line("1/7", null))

        val found = DiagFractionScanner.scan(lines, frameWidth, frameHeight, strip)

        assertEquals(1, found.size)
        assertEquals(null, found[0].box)
        assertFalse(found[0].inBuilderStrip)
        assertFalse(found[0].inStripRegion)
    }

    @Test
    fun `the strip test uses the production constants`() {
        // 0.66 of 1224 is the production bottom edge; a badge just below it is
        // in the strip, one just above it is not.
        val below = line(
            "1/7",
            OcrBox(2000, (frameHeight * 0.66f).toInt() + 4, 2100, (frameHeight * 0.66f).toInt() + 44)
        )
        val aboveBox = OcrBox(2000, 100, 2100, 140)

        val belowFound = DiagFractionScanner.scan(listOf(below), frameWidth, frameHeight, strip)
        val aboveFound = DiagFractionScanner.scan(listOf(line("1/7", aboveBox)), frameWidth, frameHeight, strip)

        assertTrue(belowFound[0].inBuilderStrip)
        assertFalse(aboveFound[0].inBuilderStrip)
    }
}
