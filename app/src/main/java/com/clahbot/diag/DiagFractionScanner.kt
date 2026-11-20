package com.clahbot.diag

import com.clahbot.ocr.OcrBox
import com.clahbot.ocr.OcrLine
import com.clahbot.walls.BuilderDetection

/**
 * Lists every `free/total`-shaped token in a frame.
 *
 * The production detector picks ONE slot — the left-most fraction in the
 * bottom strip — and the contradictory builder readings of Round 3 come from
 * that choice being made on an incomplete line set. The diagnostic therefore
 * records every candidate it can see, with the boxes, so the next device run
 * can show exactly which badges were present and which one the detector
 * picked.
 *
 * The region test uses the production constants ([BuilderDetection.BOTTOM_REGION]
 * and [BuilderDetection.RIGHT_REGION]) so the label means the same thing here
 * as it does in the detector.
 */
object DiagFractionScanner {

    /** `n/n`, tolerating the OCR slash variants (`/`, `|`, `\`) and stray spaces. */
    private val FRACTION = Regex("(\\d{1,2})\\s*[/|\\\\]\\s*(\\d{1,2})")

    /**
     * Every fraction-shaped token in [lines], with its box.
     *
     * The OCR engine reports a line and, usually, its elements. When the
     * elements carry fractions they are the precise boxes and are used
     * directly; the line text is only scanned when no element holds a
     * fraction. Doing it the other way round would report each badge twice,
     * because the line text repeats what its elements say.
     *
     * When the engine merged several badges into one line without per-token
     * elements, the line box is split evenly between them, exactly the way the
     * production slot search does, so the boxes line up with what the detector
     * saw.
     */
    fun scan(
        lines: List<OcrLine>,
        frameWidth: Int,
        frameHeight: Int,
        stripRegion: DiagBox
    ): List<DiagFractionCandidate> {
        val found = ArrayList<DiagFractionCandidate>()
        for (line in lines) {
            val elements = line.elements.filter { it.box != null && FRACTION.containsMatchIn(it.text) }
            if (elements.isNotEmpty()) {
                for (element in elements) {
                    add(found, element.text, element.box, frameWidth, frameHeight, stripRegion)
                }
                continue
            }
            val matches = FRACTION.findAll(line.text).toList()
            matches.forEachIndexed { index, match ->
                add(
                    found,
                    match.value,
                    subBox(line.box, index, matches.size),
                    frameWidth,
                    frameHeight,
                    stripRegion
                )
            }
        }
        return found
    }

    /** Adds one candidate when [text] really holds a fraction. */
    private fun add(
        out: MutableList<DiagFractionCandidate>,
        text: String,
        box: OcrBox?,
        frameWidth: Int,
        frameHeight: Int,
        stripRegion: DiagBox
    ) {
        val match = FRACTION.find(text) ?: return
        val first = match.groupValues[1].toIntOrNull() ?: return
        val second = match.groupValues[2].toIntOrNull() ?: return
        val diagBox = box?.let { DiagBox(it.left, it.top, it.right, it.bottom) }
        val inStrip = diagBox != null &&
            frameWidth > 0 && frameHeight > 0 &&
            diagBox.centerY >= frameHeight * BuilderDetection.BOTTOM_REGION &&
            diagBox.centerX >= frameWidth * BuilderDetection.RIGHT_REGION
        val inRegion = diagBox != null &&
            diagBox.centerX >= stripRegion.left &&
            diagBox.centerY >= stripRegion.top &&
            diagBox.right <= stripRegion.right &&
            diagBox.bottom <= stripRegion.bottom
        out += DiagFractionCandidate(
            rawText = match.value.trim(),
            first = first,
            second = second,
            box = diagBox,
            inBuilderStrip = inStrip,
            inStripRegion = inRegion
        )
    }

    /** Even split of one OCR line box between the fractions it contains. */
    private fun subBox(box: OcrBox?, index: Int, count: Int): OcrBox? {
        box ?: return null
        if (count <= 1) return box
        val slot = box.width / count
        val left = box.left + slot * index
        val right = if (index == count - 1) box.right else left + slot
        return OcrBox(left, box.top, right, box.bottom)
    }
}
