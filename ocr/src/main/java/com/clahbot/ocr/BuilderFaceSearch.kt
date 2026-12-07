package com.clahbot.ocr

/**
 * The bitmap-independent half of the builder-strip face classifier.
 *
 * [BitmapBuilderFaceSampler] only extracts a small pixel region from the frame;
 * every geometric and scoring decision lives here, over a plain ARGB buffer.
 * That split exists so the decision can be unit-tested against pixels decoded
 * from real game screenshots on the JVM, without an Android graphics device.
 *
 * Geometry is derived from the `free/total` badge, never from absolute pixels:
 * the icon is a square whose side is a multiple of the badge text height and
 * whose bottom edge overlaps the top of the badge. A small search window absorbs
 * sub-pixel drift between the OCR box and the drawn icon, and three scale
 * variants cover the slightly different icon sizes of the village HUD and the
 * building list.
 */
object BuilderFaceSearch {

    /** The decision for one badge: the icon, its scores and the geometry used. */
    data class Hit(
        val kind: BuilderFaceKind?,
        val scores: BuilderFaceMatcher.Scores,
        val geometry: String
    )

    /**
     * Scores the icon above a badge.
     *
     * [pixels] is a row-major ARGB buffer of [width] x [height]; the badge is
     * given in the same coordinates. Returns null only when the badge is too
     * small to locate an icon, which the caller must treat as uncertain.
     */
    fun search(
        pixels: IntArray,
        width: Int,
        height: Int,
        badgeCentreX: Int,
        badgeTop: Int,
        badgeHeight: Int,
        badgeLabel: String = ""
    ): Hit? {
        if (width < 6 || height < 6) return null
        if (pixels.size < width * height) return null
        if (badgeHeight < MIN_BADGE_HEIGHT) return null

        val baseSide = (badgeHeight * FACE_SIDE_FACTOR).toInt()
        if ((baseSide * PORTRAIT_SCALES.last()).toInt() < MIN_FACE_SIDE) return null
        val hudHit = searchScaleBand(
            pixels = pixels,
            width = width,
            height = height,
            badgeCentreX = badgeCentreX,
            badgeTop = badgeTop,
            badgeHeight = badgeHeight,
            baseSide = baseSide,
            scales = SCALES,
            search = (baseSide * SEARCH_FRACTION).toInt().coerceAtLeast(2),
            stepForSide = { SEARCH_STEP },
            badgeLabel = badgeLabel
        )
        if (hudHit.kind != null) return hudHit

        // Buildings & Heroes bottom-strip buttons place the `free/total` digits inside
        // a tall rounded pill capsule, leaving a clear gap between badgeTop and the icon
        // chin while the face sits centered right above the digits (~1.35x..2.4x baseSide).
        // Checking this tight strip-pill window before broad portrait scales captures real
        // 2400x1080 slots (`0/5`, `3/6`) cleanly without picking up row chrome above.
        val pillHit = searchScaleBand(
            pixels = pixels,
            width = width,
            height = height,
            badgeCentreX = badgeCentreX,
            badgeTop = badgeTop,
            badgeHeight = badgeHeight,
            baseSide = baseSide,
            scales = STRIP_PILL_SCALES,
            search = maxOf(4, (badgeHeight * STRIP_PILL_DX_FACTOR).toInt()),
            stepForSide = { _ -> maxOf(SEARCH_STEP, badgeHeight / 10) },
            badgeLabel = badgeLabel,
            requireContained = true,
            minDy = -maxOf(12, (badgeHeight * STRIP_PILL_MAX_DY_FACTOR).toInt()),
            maxBottomDy = -maxOf(4, (badgeHeight * STRIP_PILL_MIN_DY_FACTOR).toInt()),
            bottomAtBadgeTop = true,
            refine = true,
            midBandMinSide = MIN_STRIP_PILL_FACE_SIDE
        )
        if (pillHit.kind != null) return pillHit

        val portraitHit = searchScaleBand(
            pixels = pixels,
            width = width,
            height = height,
            badgeCentreX = badgeCentreX,
            badgeTop = badgeTop,
            badgeHeight = badgeHeight,
            baseSide = baseSide,
            scales = PORTRAIT_SCALES,
            search = (baseSide * PORTRAIT_SEARCH_FACTOR).toInt().coerceAtLeast(4),
            stepForSide = { side -> maxOf(SEARCH_STEP, side / 20) },
            badgeLabel = badgeLabel,
            requireContained = true,
            maxBottomDy = maxOf(4, badgeHeight / 2),
            refine = true,
            midBandMinSide = PORTRAIT_MID_MIN_FACE_SIDE
        )
        return listOf(hudHit, pillHit, portraitHit).maxWithOrNull(
            compareBy<Hit>({ it.kind != null }, { it.scores.best })
        ) ?: hudHit
    }

    private fun searchScaleBand(
        pixels: IntArray,
        width: Int,
        height: Int,
        badgeCentreX: Int,
        badgeTop: Int,
        badgeHeight: Int,
        baseSide: Int,
        scales: FloatArray,
        search: Int,
        stepForSide: (Int) -> Int,
        badgeLabel: String,
        requireContained: Boolean = false,
        minDy: Int = -search,
        maxBottomDy: Int = Int.MAX_VALUE,
        bottomAtBadgeTop: Boolean = false,
        refine: Boolean = false,
        midBandMinSide: Int = MIN_FACE_SIDE
    ): Hit {
        val bottom = if (bottomAtBadgeTop) {
            badgeTop
        } else {
            badgeTop + (badgeHeight * FACE_BOTTOM_OVERLAP).toInt()
        }
        var bestWin: BuilderFaceMatcher.Scores? = null
        var bestSide = baseSide
        var bestDx = 0
        var bestDy = 0
        var fallbackScores = BuilderFaceMatcher.Scores(-2f, -2f, -2f)
        var fallbackSide = baseSide
        var fallbackDx = 0
        var fallbackDy = 0
        var fallbackMinSide = MIN_FACE_SIDE

        for (scale in scales) {
            val side = (baseSide * scale).toInt()
            val requiredMinSide = if (scale < LEGACY_PORTRAIT_MIN_SCALE) midBandMinSide else MIN_FACE_SIDE
            if (side < requiredMinSide) continue
            val step = stepForSide(side)
            var dy = minDy
            while (dy <= minOf(search, maxBottomDy).let { cap -> if (bottomAtBadgeTop) maxBottomDy else cap }) {
                var dx = -search
                while (dx <= search) {
                    val patchLeft = badgeCentreX - side / 2 + dx
                    val patchTop = bottom - side + dy
                    if (requireContained &&
                        (patchLeft < 0 || patchTop < 0 ||
                            patchLeft + side > width ||
                            patchTop + side > height)
                    ) {
                        dx += step
                        continue
                    }
                    val patch = BuilderFaceMatcher.averagePatch(
                        pixels, width, height, patchLeft, patchTop, side
                    )
                    val scores = BuilderFaceMatcher.score(patch)
                    if (scores.best > fallbackScores.best) {
                        fallbackScores = scores
                        fallbackSide = side
                        fallbackDx = dx
                        fallbackDy = dy
                        fallbackMinSide = requiredMinSide
                    }
                    if (scores.isDecisive && (bestWin == null || scores.best > bestWin.best)) {
                        bestWin = scores
                        bestSide = side
                        bestDx = dx
                        bestDy = dy
                    }
                    dx += step
                }
                dy += step
            }
        }

        if (refine && bestWin == null && fallbackScores.best >= 0.50f) {
            val refineDyCap = if (bottomAtBadgeTop) maxBottomDy else minOf(fallbackDy + 2, maxBottomDy)
            for (s in intArrayOf(fallbackSide - 2, fallbackSide, fallbackSide + 2)) {
                if (s < fallbackMinSide) continue
                for (rdy in maxOf(minDy, fallbackDy - 2)..minOf(fallbackDy + 2, refineDyCap)) {
                    for (rdx in (fallbackDx - 2)..(fallbackDx + 2)) {
                        val patchLeft = badgeCentreX - s / 2 + rdx
                        val patchTop = bottom - s + rdy
                        if (requireContained &&
                            (patchLeft < 0 || patchTop < 0 ||
                                patchLeft + s > width ||
                                patchTop + s > height)
                        ) {
                            continue
                        }
                        val patch = BuilderFaceMatcher.averagePatch(
                            pixels, width, height, patchLeft, patchTop, s
                        )
                        val scores = BuilderFaceMatcher.score(patch)
                        if (scores.best > fallbackScores.best) {
                            fallbackScores = scores
                            fallbackSide = s
                            fallbackDx = rdx
                            fallbackDy = rdy
                        }
                        if (scores.isDecisive && (bestWin == null || scores.best > bestWin.best)) {
                            bestWin = scores
                            bestSide = s
                            bestDx = rdx
                            bestDy = rdy
                        }
                    }
                }
            }
        }

        val chosen = bestWin ?: fallbackScores
        val chosenSide = if (bestWin != null) bestSide else fallbackSide
        val chosenDx = if (bestWin != null) bestDx else fallbackDx
        val chosenDy = if (bestWin != null) bestDy else fallbackDy
        val geometry = "side=${chosenSide}px scaleOf=${
            String.format(java.util.Locale.US, "%.2f", chosenSide.toFloat() / baseSide)
        } dx=$chosenDx dy=$chosenDy badge=$badgeLabel".trim()
        return Hit(BuilderFaceMatcher.decide(chosen), chosen, geometry)
    }

    /** The icon square is this multiple of the badge text height. */
    const val FACE_SIDE_FACTOR = 1.33f

    /** The icon's bottom edge reaches this far down into the badge text. */
    const val FACE_BOTTOM_OVERLAP = 0.15f

    /** Search drift around the expected icon centre, as a share of its side. */
    const val SEARCH_FRACTION = 0.35f

    /** Search step in pixels; icon features are several pixels wide. */
    const val SEARCH_STEP = 2

    /** A badge shorter than this cannot locate an icon reliably. */
    const val MIN_BADGE_HEIGHT = 6

    /** An icon smaller than this has too little shape to correlate. */
    const val MIN_FACE_SIDE = 10

    /** Largest scale variant in the compact HUD band; preserved for existing contract tests. */
    const val MAX_SCALE = 1.15f

    /** Maximum portrait scale factor used by [BitmapBuilderFaceSampler] when cropping the bottom button strip. */
    const val SEARCH_REGION_MAX_SCALE = 5.2f

    /** Scale variants: the list view draws slightly smaller icons than the HUD. */
    val SCALES = floatArrayOf(0.85f, 1.0f, 1.15f)

    /**
     * Scales for Buildings & Heroes bottom-strip builder buttons, bridging the
     * 1.15x..3.0x gap up to 5.2x tiny OCR digit height across device DPIs.
     */
    val PORTRAIT_SCALES = floatArrayOf(1.6f, 1.9f, 2.25f, 2.6f, 3.0f, 3.4f, 3.8f, 4.2f, 4.6f, 5.0f, 5.2f)

    /** Scale variants for bottom-strip rounded-pill buttons (`3/6`, `0/5`). */
    val STRIP_PILL_SCALES = floatArrayOf(1.35f, 1.55f, 1.80f, 2.10f, 2.40f)

    /** Lower bound of original >=3.0x portrait scales (works on low-res 1024x460 captures too). */
    private const val LEGACY_PORTRAIT_MIN_SCALE = 3.0f

    /** Minimum icon side allowed in the tight strip-pill band across 1024x460 and 2400x1080 frames. */
    private const val MIN_STRIP_PILL_FACE_SIDE = 14

    /** Sub-3.0x portrait button scales only apply to full-size >=70px strip icons, never 1x HUD chips. */
    private const val PORTRAIT_MID_MIN_FACE_SIDE = 70

    private const val PORTRAIT_SEARCH_FACTOR = 0.90f
    private const val STRIP_PILL_DX_FACTOR = 0.35f
    private const val STRIP_PILL_MIN_DY_FACTOR = 0.45f
    private const val STRIP_PILL_MAX_DY_FACTOR = 1.80f
}
