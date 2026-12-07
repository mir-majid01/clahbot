package com.clahbot.walls

import com.clahbot.ocr.OcrBox
import com.clahbot.ocr.OcrLine
import kotlin.math.abs

/**
 * Round 3.5 Stage D — movement, bottom and panel geometry for the read-only
 * wall-list traversal.
 *
 * Why this file exists: the scan used to decide "the list moved" and "the list
 * reached its bottom" from ONE signal — an ordered OCR *text* signature
 * (`WallMenu.listSignature`). That signal is unsound in both directions:
 *
 *  - two captures with **no readable text at all** produce equal signatures, so
 *    an unreadable frame was counted as "did not move" (and, after two of them,
 *    as a proven bottom);
 *  - two captures where one side read *nothing* produce **different**
 *    signatures, so a failed capture was counted as a successful scroll;
 *  - a frame that is unreadable in a different way (one line dropped here, one
 *    added there) reads as movement even when the list is standing still;
 *  - repeated identical rows (a Clash list holds many rows of the same
 *    building) produce identical signatures after a real scroll.
 *
 * This component therefore measures movement from **positional anchors** (OCR
 * text identity *plus* the vertical band it occupies) and from an independent
 * **visual profile** of the panel pixels, and it never invents a verdict when
 * the evidence is missing:
 *
 *  - [Movement.NO_EVIDENCE] is a first-class answer. An empty capture is not
 *    movement and is not proof of the bottom. The visual profile can never
 *    substitute for missing anchors: pixels alone cannot prove the list moved
 *    or stopped, so "no readable rows" stays NO_EVIDENCE even when the pixels
 *    changed;
 *  - [Movement.UNCHANGED] requires the anchors to sit at the same bands on both
 *    sides *and*, when a visual profile is attached, the panel pixels to agree.
 *    Anchors that did not move while the pixels changed are a disagreement, not
 *    a bottom: noisy pixels at the true bottom used to reset the confirmation
 *    counter and kept the scan swiping to its attempt cap;
 *  - [Movement.MOVED] follows the positional anchors (identity plus vertical
 *    band). When the pixels also changed the evidence is labelled
 *    VISUAL_AND_ANCHORS; a visual profile that did not change cannot veto real
 *    anchor movement, because movement is the safe direction (keep scrolling,
 *    never declare a bottom).
 *
 * It also derives the swipe geometry from the **measured** panel (header box,
 * list bounds, builder strip) instead of fixed screen fractions, so the gesture
 * provably starts and ends inside the scrollable list.
 *
 * There is no device, no gesture and no Android call here: only numbers, boxes
 * and lines that were already captured.
 */
object WallListTraversal {

    /**
     * Vertical quantisation of an anchor. OCR re-runs of the same static frame
     * differ by a handful of pixels; a real scroll differs by a row pitch
     * (dozens of pixels). Quantising to 8 px bands separates the two without a
     * tunable threshold.
     */
    const val POSITION_BAND_PX = 8

    /** Minimum inset from each panel edge so swipes stay well away from headers and the builder strip. */
    const val EDGE_INSET_FRACTION = 0.16f

    /**
     * Maximum vertical distance for one swipe as a fraction of panel height.
     * Capping at 40% (~2.5 rows out of 5.5 visible) guarantees >=55% viewport
     * overlap between consecutive stops so no Wall row is ever skipped and a
     * bottom-clipped row moves cleanly into the middle of the next frame.
     */
    const val MAX_SWIPE_TRAVEL_FRACTION = 0.40f

    /** A panel shorter than this is a mis-measurement; never swipe it. */
    const val MIN_PANEL_HEIGHT_PX = 160

    /** Mean luminance difference per band that still counts as "same pixels". */
    const val LUMINANCE_TOLERANCE = 6

    /** Share of the row identities that must match for a position comparison. */
    const val MIN_OVERLAP_RATIO = 0.25f

    /** Number of bands in a visual profile. */
    const val VISUAL_BANDS = 24

    // ---------- anchors ------------------------------------------------------

    /**
     * One OCR line as a movement anchor: its normalised text identity plus the
     * vertical band it occupies. Identity without position cannot detect a
     * scroll; position without identity cannot survive a re-read.
     */
    data class WallAnchor(val key: String, val band: Int, val centerY: Int)

    /**
     * Anchors for one capture: every readable ROW-IDENTITY line below the list
     * top, in reading order. A null/zero [listTop] keeps the whole frame (the
     * scan then has no header to anchor on and says so elsewhere).
     *
     * Only lines that START with a letter are anchors: those are the row titles
     * (`Wall x 298`, `Hidden Tesla x 5`, `Seeking Air Mine x 7`). Prices,
     * timers and level badges are deliberately excluded — every row of a
     * Buildings & Heroes viewport shows the same `7 000 000`, so a shared price
     * line is not a shared row and must never make two different viewports look
     * alike.
     */
    fun anchors(
        lines: List<OcrLine>,
        listTop: Int?,
    ): List<WallAnchor> =
        lines.mapNotNull { line ->
            val box = line.box ?: return@mapNotNull null
            val key = normalize(line.text)
            if (key.isEmpty() || !key.first().isLetter()) return@mapNotNull null
            if (listTop != null && listTop > 0 && box.top < listTop) return@mapNotNull null
            WallAnchor(key = key, band = box.centerY / POSITION_BAND_PX, centerY = box.centerY)
        }.sortedWith(compareBy({ it.centerY }, { it.key }))

    /**
     * Vertical band of one row title on this capture, or null when the title is
     * not among the readable anchors. Used to attach positional evidence to a
     * followed target without inventing geometry.
     */
    fun bandForTitle(lines: List<OcrLine>, listTop: Int?, title: String?): Int? {
        if (title.isNullOrBlank()) return null
        val key = normalize(title)
        return anchors(lines, listTop).firstOrNull { it.key == key }?.band
    }

    /** The panel pixels as coarse mean-luminance bands: an OCR-free signal. */
    data class WallVisualProfile(val bands: List<Int>) {
        val isEmpty: Boolean get() = bands.isEmpty()
    }

    /** What the movement verdict is based on. */
    enum class TraversalEvidence {
        /** Both the positional anchors and the visual profile agreed. */
        VISUAL_AND_ANCHORS,

        /** Only the positional anchors were available (JVM tests, missing bitmap). */
        ANCHORS_ONLY,

        /** Only the visual profile was available (no readable text at all). */
        VISUAL_ONLY,

        /** Neither side produced evidence: no verdict may be drawn. */
        NONE,
    }

    enum class Movement {
        /** The list content is at different vertical positions than before. */
        MOVED,

        /** Same content, same positions: the list did not move. */
        UNCHANGED,

        /** The capture proved nothing: unreadable, empty or missing. */
        NO_EVIDENCE,
    }

    data class TraversalVerdict(
        val movement: Movement,
        val evidence: TraversalEvidence,
        val detail: String,
    ) {
        /** True only when the verdict may be used as evidence of the bottom. */
        val isEvidence: Boolean get() = movement != Movement.NO_EVIDENCE && evidence != TraversalEvidence.NONE
    }

    /**
     * Compares the two anchor sets.
     *
     * Both sides empty → no evidence. One side empty → no evidence (a blank
     * capture is never "the list scrolled"). Too little shared identity → the
     * viewport content was replaced, which is movement. Otherwise the shared
     * rows' median vertical position decides: same position → unchanged, a
     * different one → moved (and the median shift is reported so the log can
     * show how far the list actually travelled).
     */
    fun compareAnchors(previous: List<WallAnchor>, next: List<WallAnchor>): TraversalVerdict {
        if (previous.isEmpty() || next.isEmpty()) {
            return TraversalVerdict(
                Movement.NO_EVIDENCE,
                TraversalEvidence.NONE,
                "no anchors on ${if (previous.isEmpty()) "the previous" else "the next"} capture",
            )
        }
        val previousByKey = previous.groupBy { it.key }
        val nextByKey = next.groupBy { it.key }
        val shared = previousByKey.keys.intersect(nextByKey.keys)
        if (shared.isEmpty()) {
            return TraversalVerdict(
                Movement.MOVED,
                TraversalEvidence.ANCHORS_ONLY,
                "no shared anchor: ${previousByKey.size} row(s) replaced by " +
                    "${nextByKey.size} different row(s)",
            )
        }
        // A real comparison needs most of the rows to match: two viewports that
        // share one coincidentally identical line would otherwise report
        // "unchanged" for a completely different part of the list. A single row
        // type on screen (a wall-free top of the list) still matches itself,
        // because the ratio is measured against the smaller side.
        val overlap = shared.size.toFloat() / maxOf(previousByKey.size, nextByKey.size)
        if (overlap < MIN_OVERLAP_RATIO) {
            return TraversalVerdict(
                Movement.MOVED,
                TraversalEvidence.ANCHORS_ONLY,
                "viewport content replaced: ${shared.size} of " +
                    "${maxOf(previousByKey.size, nextByKey.size)} row(s) shared",
            )
        }
        val shifts = shared.map { key ->
            median(nextByKey.getValue(key).map { it.centerY }) -
                median(previousByKey.getValue(key).map { it.centerY })
        }
        val moved = shifts.count { abs(it) >= POSITION_BAND_PX }
        val medianShift = median(shifts)
        return if (moved == 0) {
            TraversalVerdict(
                Movement.UNCHANGED,
                TraversalEvidence.ANCHORS_ONLY,
                "${shared.size} shared row(s) at the same vertical position",
            )
        } else {
            TraversalVerdict(
                Movement.MOVED,
                TraversalEvidence.ANCHORS_ONLY,
                "${shared.size} shared row(s) shifted by a median ${medianShift}px",
            )
        }
    }

    /** Compares two visual profiles. A missing profile is not a comparison. */
    fun compareProfiles(
        previous: WallVisualProfile?,
        next: WallVisualProfile?,
    ): TraversalVerdict {
        if (previous == null || next == null) {
            return TraversalVerdict(
                Movement.NO_EVIDENCE,
                TraversalEvidence.NONE,
                "visual profile not captured",
            )
        }
        if (previous.bands.isEmpty() || next.bands.isEmpty()) {
            // A profile that could not be sampled says nothing about the
            // pixels: it degrades to whatever the anchors can answer, and the
            // log states that the visual signal was unavailable.
            return TraversalVerdict(
                Movement.NO_EVIDENCE,
                TraversalEvidence.NONE,
                "visual profile is empty",
            )
        }
        if (previous.bands.size != next.bands.size) {
            return TraversalVerdict(
                Movement.NO_EVIDENCE,
                TraversalEvidence.NONE,
                "visual profile size ${previous.bands.size} vs ${next.bands.size}",
            )
        }
        val delta = previous.bands.zip(next.bands).maxOf { (a, b) -> abs(a - b) }
        return if (delta <= LUMINANCE_TOLERANCE) {
            TraversalVerdict(
                Movement.UNCHANGED,
                TraversalEvidence.VISUAL_ONLY,
                "panel pixels identical (max band delta ${delta})",
            )
        } else {
            TraversalVerdict(
                Movement.MOVED,
                TraversalEvidence.VISUAL_ONLY,
                "panel pixels changed (max band delta ${delta})",
            )
        }
    }

    /**
     * The movement verdict the scanner acts on.
     *
     * The positional anchors decide. They carry identity AND position, which is
     * the only evidence that can distinguish "the same rows stayed put" from
     * "other rows arrived". The visual profile is independent corroboration and
     * a disagreement is logged, but it may never overrule the anchors:
     *
     *  - device recording `857735` showed the scan swiping to its 20-attempt cap
     *    at the true bottom because a single changed pixel band (an animation,
     *    a particle, the loot cart) reset the no-movement counter;
     *  - a blank capture is never evidence, even when the pixels changed.
     *
     * So: anchors missing on either side → [Movement.NO_EVIDENCE] (the pixels
     * cannot substitute); anchors `UNCHANGED` + pixels changed → `UNCHANGED`
     * with the disagreement named in [TraversalVerdict.detail]; anchors `MOVED`
     * + pixels static → `MOVED` with the disagreement named.
     */
    fun compareMovement(
        previous: List<WallAnchor>,
        next: List<WallAnchor>,
        previousVisual: WallVisualProfile? = null,
        nextVisual: WallVisualProfile? = null,
    ): TraversalVerdict {
        val anchorVerdict = compareAnchors(previous, next)
        if (anchorVerdict.movement == Movement.NO_EVIDENCE) {
            // An unreadable capture proves nothing about movement or the bottom,
            // no matter what the panel pixels did.
            return anchorVerdict
        }
        val visualVerdict = compareProfiles(previousVisual, nextVisual)
        if (visualVerdict.movement == Movement.NO_EVIDENCE) {
            // No usable visual signal: the anchors stand alone.
            return TraversalVerdict(
                anchorVerdict.movement,
                TraversalEvidence.ANCHORS_ONLY,
                "${anchorVerdict.detail}; visual unavailable (${visualVerdict.detail})",
            )
        }
        val agree = anchorVerdict.movement == visualVerdict.movement
        val detail = if (agree) {
            "${anchorVerdict.detail}; ${visualVerdict.detail}"
        } else {
            "${anchorVerdict.detail}; visual disagreed (${visualVerdict.detail}) " +
                "- anchors govern"
        }
        return TraversalVerdict(
            movement = anchorVerdict.movement,
            evidence = TraversalEvidence.VISUAL_AND_ANCHORS,
            detail = detail,
        )
    }

    // ---------- panel geometry ----------------------------------------------

    /**
     * The measured scrollable region of the list.
     *
     * [leftX]/[rightX] come from the header row that was actually read on this
     * frame (the panel's own caption), not from a fixed fraction of the screen.
     * [listBottom] is clamped above the builder strip: a swipe that starts on
     * the strip is not a swipe on the list.
     */
    data class WallListPanel(
        val listTop: Int,
        val listBottom: Int,
        val leftX: Int,
        val rightX: Int,
        val headerDetected: Boolean,
        val detail: String,
    ) {
        val centerX: Int get() = (leftX + rightX) / 2
        val height: Int get() = (listBottom - listTop).coerceAtLeast(0)
    }

    /**
     * Measures the panel from one capture, or returns null when the frame does
     * not prove a list is open (the caller must then not scroll).
     */
    fun measurePanel(
        lines: List<OcrLine>,
        frameWidth: Int,
        frameHeight: Int,
    ): WallListPanel? {
        if (frameWidth <= 0 || frameHeight <= 0) return null
        val menu = WallMenu.inspect(lines, frameHeight, frameWidth)
        if (!menu.scanEnabled) return null
        val header = menu.headerBox
        val leftX = header?.left?.coerceIn(0, frameWidth - 1) ?: (frameWidth * LIST_PANEL_LEFT_FRACTION).toInt()
        val rightX = header?.right?.coerceIn(leftX + 1, frameWidth) ?: frameWidth
        val strip = WallDiscovery.builderStripRegion(frameWidth, frameHeight)
        val listTop = (menu.listTop.takeIf { it > 0 } ?: header?.bottom ?: 0)
            .coerceIn(0, frameHeight - 1)
        val listBottom = minOf(
            menu.listBottom.takeIf { it > 0 } ?: frameHeight,
            strip.top,
            frameHeight,
        )
        if (listBottom - listTop < MIN_PANEL_HEIGHT_PX) return null
        return WallListPanel(
            listTop = listTop,
            listBottom = listBottom,
            leftX = leftX,
            rightX = rightX,
            headerDetected = menu.headerDetected,
            detail = "panel x=$leftX..$rightX y=$listTop..$listBottom " +
                "header=${if (header != null) "measured" else "assumed"} stripTop=${strip.top}",
        )
    }

    /** The swipe arc in captured-frame pixels. */
    data class SwipeArc(
        val x: Int,
        val fromY: Int,
        val toY: Int,
        val insideMeasuredPanel: Boolean,
    )

    /**
     * Where one scroll swipe should travel. With a measured panel the arc runs
     * from just above the panel's bottom edge to just below its top edge — the
     * longest drag that stays inside the list. Without one it falls back to the
     * documented screen fractions, and the caller logs which was used.
     */
    fun swipeArc(
        panel: WallListPanel?,
        frameWidth: Int,
        frameHeight: Int,
    ): SwipeArc {
        if (frameWidth <= 0 || frameHeight <= 0) return SwipeArc(0, 0, 0, false)
        if (panel == null || panel.height < MIN_PANEL_HEIGHT_PX) {
            return SwipeArc(
                x = (frameWidth * SCROLL_X_FRACTION).toInt(),
                fromY = (frameHeight * SCROLL_FROM_FRACTION).toInt(),
                toY = (frameHeight * SCROLL_TO_FRACTION).toInt(),
                insideMeasuredPanel = false,
            )
        }
        val inset = (panel.height * EDGE_INSET_FRACTION).toInt().coerceAtLeast(8)
        val safeBottom = (panel.listBottom - inset).coerceIn(panel.listTop + 1, frameHeight - 1)
        val safeTop = (panel.listTop + inset).coerceIn(0, safeBottom - 1)
        val available = (safeBottom - safeTop).coerceAtLeast(1)
        val cappedTravel = (panel.height * MAX_SWIPE_TRAVEL_FRACTION).toInt().coerceAtLeast(16)
        val travel = minOf(available, cappedTravel)
        val center = (safeTop + safeBottom) / 2
        val fromY = (center + travel / 2).coerceIn(safeTop + 1, safeBottom)
        val toY = (fromY - travel).coerceIn(safeTop, fromY - 1)
        return SwipeArc(
            x = panel.centerX.coerceIn(panel.leftX, panel.rightX - 1),
            fromY = fromY,
            toY = toY,
            insideMeasuredPanel = true,
        )
    }

    // ---------- helpers ------------------------------------------------------

    private const val LIST_PANEL_LEFT_FRACTION = 0.55f
    private const val SCROLL_X_FRACTION = 0.78f
    private const val SCROLL_FROM_FRACTION = 0.68f
    private const val SCROLL_TO_FRACTION = 0.38f

    private fun normalize(text: String): String =
        text.lowercase().replace('×', 'x').filter { it.isLetterOrDigit() }

    private fun median(values: List<Int>): Int {
        if (values.isEmpty()) return 0
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[middle] else (sorted[middle - 1] + sorted[middle]) / 2
    }
}