package com.clahbot.diag

/**
 * Round 3.1 — the read-only diagnostic capture.
 *
 * These types describe ONE temporary evidence-gathering mode whose only job is
 * to record what the camera actually saw, so the open questions of Round 3 can
 * be closed with pixels instead of inference:
 *
 *  - what the builder counters in the bottom strip really mean;
 *  - whether the builder-face templates (cut from 1360x612 frames) still match
 *    on a live 2720x1224 frame;
 *  - why an open Buildings & Heroes menu is sometimes reported as POPUP;
 *  - where the list panel really is relative to the 0.78 swipe coordinate.
 *
 * Nothing in this package changes a decision. The detector, the classifier, the
 * thresholds and the selection logic are all still the production ones; the
 * diagnostic only *records* what they saw and what they decided. The models are
 * plain data so they can be unit-tested on the JVM without an Android device.
 */

/** An axis-aligned box in captured-frame pixels. */
data class DiagBox(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val isEmpty: Boolean get() = width <= 0 || height <= 0

    fun format(): String = "($left,$top)-($right,$bottom)"
}

/** A point in one coordinate space. */
data class DiagPoint(val x: Int, val y: Int) {
    fun format(): String = "($x,$y)"
}

/**
 * The measured relationship between the four coordinate spaces involved in a
 * capture. Round 3 could not say whether the 0.78 swipe coordinate lands in the
 * list panel, because the mapping was never measured; this records the raw
 * numbers so the question can be answered from evidence.
 *
 * `bitmapWidth`/`bitmapHeight` are the captured pixels. `windowBounds` is the
 * game window in *screen* coordinates (`getBoundsInScreen`). The accessibility
 * gesture space is that same screen space, which is why the production mapping
 * (`GameInput.toScreen`) is a plain scale of the window box.
 */
data class DiagCoordinateSpace(
    val bitmapWidth: Int,
    val bitmapHeight: Int,
    /** "window-screenshot" on Android 14+, "display-masked" otherwise. */
    val captureMethod: String,
    val windowBounds: DiagBox?,
    /** Logical display size the window bounds are expressed in. */
    val displayWidth: Int,
    val displayHeight: Int,
    /** `Surface.ROTATION_0..3`. */
    val displayRotation: Int,
    /** Physical panel size, when the display mode is readable. */
    val physicalWidth: Int,
    val physicalHeight: Int,
    /** `landscape` / `portrait` / `unknown`. */
    val orientation: String,
    val densityDpi: Int
) {
    /** Pixels of screen per captured pixel, horizontally. */
    val horizontalScale: Float
        get() = if (bitmapWidth <= 0 || windowBounds == null || windowBounds.width <= 0) {
            0f
        } else {
            windowBounds.width.toFloat() / bitmapWidth.toFloat()
        }

    /** Pixels of screen per captured pixel, vertically. */
    val verticalScale: Float
        get() = if (bitmapHeight <= 0 || windowBounds == null || windowBounds.height <= 0) {
            0f
        } else {
            windowBounds.height.toFloat() / bitmapHeight.toFloat()
        }
}

/** One OCR line with its box in captured-frame pixels. */
data class DiagOcrLine(
    val text: String,
    /** Text reduced to letters and digits, the way the menu detector compares it. */
    val normalized: String,
    val box: DiagBox?
)

/**
 * One `free/total`-shaped token found in the frame, with the box it occupies.
 *
 * The diagnostic lists EVERY candidate, not just the one the detector picked,
 * because the question "which badge did the app choose, and what else was on
 * screen next to it" is exactly what the contradictory readings turn on.
 */
data class DiagFractionCandidate(
    val rawText: String,
    /** First number of the fraction as it was read. */
    val first: Int,
    /** Second number of the fraction as it was read. */
    val second: Int,
    val box: DiagBox?,
    /** True when the box sits in the bottom-right region the detector prefers. */
    val inBuilderStrip: Boolean,
    /** True when the box sits inside the builder-strip crop region. */
    val inStripRegion: Boolean,
    /** The face above this badge, when the classifier answered. */
    val face: DiagFaceSample? = null
)

/**
 * The builder-face classifier's answer for one badge.
 *
 * `kind` is the production decision (`REGULAR`, `GOBLIN`, or null when the
 * classifier did not answer). The three raw scores and the margin are recorded
 * so the thresholds can be judged against real pixels later — they are NOT
 * changed by this diagnostic.
 */
data class DiagFaceSample(
    val badgeLabel: String,
    val kind: String?,
    val normalScore: Float,
    val goblinScore: Float,
    val labScore: Float,
    val margin: Float,
    val decisive: Boolean,
    /** The geometry string the matcher produced (side, scale, dx, dy). */
    val geometry: String,
    /** File name of the saved face crop, or null when no crop was written. */
    val cropFile: String? = null,
    /** Why no crop was written. Never a fabricated crop. */
    val cropUnavailableReason: String? = null
)

/**
 * The screen-state classification plus the anchors that were visible.
 *
 * The production classifier does not expose its reasoning, so the diagnostic
 * re-derives *which* anchors were present. That is evidence about the frame,
 * not a second classifier: it never changes the recorded state.
 */
data class DiagScreenState(
    val state: String,
    val confidence: Float,
    val popupKind: String?,
    val closeButton: DiagBox?,
    val confirmButton: DiagBox?,
    val meanValue: Float,
    val meanSaturation: Float,
    /** Anchors that were present in the frame, e.g. "keyword:buildingsheroes". */
    val contributing: List<String>
)

/**
 * The list panel: where the production menu detector thinks the list starts and
 * ends, what it anchored on, and where the scanner's scroll coordinates land.
 *
 * The swipe fractions are recorded as *hypotheses under test*. The diagnostic
 * does not assert that 0.78 is inside the panel; it records the coordinate it
 * maps to so the claim can be checked against the pixels.
 */
data class DiagListPanel(
    val headerDetected: Boolean,
    val scanEnabled: Boolean,
    val reason: String?,
    val listTop: Int,
    val listBottom: Int,
    val headerDetail: String,
    /** The builder-strip crop region used for the second OCR pass. */
    val stripRegion: DiagBox,
    /** The production list signature (normalised text below the header). */
    val listSignature: List<String>,
    /** Fraction of the frame width where the panel is assumed to start. */
    val panelStartXFraction: Double,
    /** Fraction of the frame width the scanner swipes at. */
    val swipeXFraction: Double,
    val swipeFromYFraction: Double,
    val swipeToYFraction: Double,
    /** The swipe start in captured-frame pixels. */
    val swipeStartBitmap: DiagPoint?,
    /** The swipe start mapped into screen (gesture) coordinates. */
    val swipeStartDisplay: DiagPoint?,
    /** The assumed panel start mapped into screen (gesture) coordinates. */
    val panelStartDisplay: DiagPoint?,
    /**
     * The panel's measured horizontal band in captured-frame pixels, taken
     * from the header row the frame actually read. Null when the inspection
     * anchored on a wall title or on nothing at all.
     */
    val panelLeftX: Int? = null,
    val panelRightX: Int? = null,
    /**
     * The swipe the CURRENT geometry dispatches (Round 3.5 Stage D): derived
     * from the measured panel, not from the fractions above. Recorded next to
     * the fractions on purpose, so a manifest shows both hypotheses.
     */
    val measuredSwipeFrom: DiagPoint? = null,
    val measuredSwipeTo: DiagPoint? = null,
    /** The panel the measured swipe would travel inside, when measurable. */
    val measuredPanel: DiagBox? = null,
    /** Wall-title lines that act as list anchors, with their boxes. */
    val anchors: List<DiagOcrLine>
)

/** One saved image inside a diagnostic session. */
data class DiagImageRef(
    val name: String,
    val bytes: Long,
    val width: Int,
    val height: Int,
    /** What the image shows: "frame", "builder-strip", "list-panel", "face-N". */
    val region: String
)

/**
 * One captured frame and everything that was read from it.
 *
 * A failed capture is still an observation: `success` is false and
 * `failureReason` says why. A missing crop is represented by a null file name
 * plus a reason — never by an invented image.
 */
data class DiagObservation(
    val index: Int,
    val capturedAtMillis: Long,
    val success: Boolean,
    val failureReason: String? = null,
    val foregroundPackage: String? = null,
    val coordinateSpace: DiagCoordinateSpace? = null,
    val ocrLines: List<DiagOcrLine> = emptyList(),
    val fractions: List<DiagFractionCandidate> = emptyList(),
    /** What the production builder detector decided on this frame. */
    val productionBuilderReading: String? = null,
    val screenState: DiagScreenState? = null,
    val listPanel: DiagListPanel? = null,
    /** This viewport's place in a scroll trace, when one is running. */
    val scrollStep: DiagScrollStep? = null,
    val images: List<DiagImageRef> = emptyList(),
    /** Anything the diagnostic had to skip or refuse, e.g. an image over budget. */
    val notes: List<String> = emptyList()
)

/**
 * One step of a wall-list scroll trace (Round 3.5 Stage D).
 *
 * The trace exists because the ordinary three-frame capture could never answer
 * "does the list actually move, and where does the swipe land": it never
 * scrolled. A trace step records what was read on this viewport, the swipe the
 * production scroll geometry dispatched for it, and the movement verdict the
 * production rules computed between the previous viewport and this one.
 *
 * It is a *read-only list* trace: the only gesture it may dispatch is the
 * scanner's own `scan-scroll` swipe through the shared GestureAuthority. There
 * is no selection, no upgrade and no confirmation tap anywhere in this type.
 */
data class DiagScrollStep(
    val index: Int,
    /** The panel measured on this viewport, or null when it could not be measured. */
    val panelTop: Int?,
    val panelBottom: Int?,
    val panelLeft: Int?,
    val panelRight: Int?,
    /** The swipe dispatched after this viewport, or null on the last one. */
    val swipeFromX: Int?,
    val swipeFromY: Int?,
    val swipeToX: Int?,
    val swipeToY: Int?,
    val swipeInsideMeasuredPanel: Boolean,
    /** Result of the swipe dispatch: "completed", "rejected", "not dispatched". */
    val swipeResult: String,
    /** Movement verdict from the previous viewport to this one. */
    val movement: String,
    /** What the verdict was based on (anchors only, visual + anchors, none). */
    val evidence: String,
    /** Consecutive viewports the rules consider unmoved. */
    val unchangedStreak: Int,
    /** True when the trace established that the list actually moved at all. */
    val movementObserved: Boolean,
    /** Why the trace stopped, or null while it is still running. */
    val stopReason: String? = null,
    /** Exact rejection detail when [swipeResult] == "rejected", or null otherwise. */
    val rejectionReason: String? = null
) {
    /** True when the trace reached a terminal stop reason (rejection, panel loss, bottom, or cap). */
    val traceComplete: Boolean
        get() = stopReason != null
}

/** One diagnostic session: three captures and the evidence they produced. */
data class DiagSession(
    val id: String,
    val startedAtMillis: Long,
    val finishedAtMillis: Long,
    val imagesEnabled: Boolean,
    val observations: List<DiagObservation>,
    val notes: List<String> = emptyList()
) {
    val successfulCaptures: Int get() = observations.count { it.success }
    val failedCaptures: Int get() = observations.count { !it.success }

    /** The scroll-trace steps this session recorded, in order. */
    val scrollTrace: List<DiagScrollStep>
        get() = observations.mapNotNull { it.scrollStep }

    /** True when the trace established that the list really moves. */
    val scrollMovementObserved: Boolean get() = scrollTrace.any { it.movementObserved }
}
